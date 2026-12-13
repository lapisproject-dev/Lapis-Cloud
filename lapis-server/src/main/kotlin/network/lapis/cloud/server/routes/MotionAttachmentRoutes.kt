package network.lapis.cloud.server.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.attachments.AttachmentUploadClassification
import network.lapis.cloud.server.attachments.attachmentNameKey
import network.lapis.cloud.server.attachments.attachmentStreamFailureCode
import network.lapis.cloud.server.attachments.classifyAttachmentUpload
import network.lapis.cloud.server.attachments.resolveContainedAttachmentFile
import network.lapis.cloud.server.attachments.respondAttachmentDownload
import network.lapis.cloud.server.attachments.respondAttachmentError
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.attachments.MotionAttachmentStore
import network.lapis.cloud.server.governance.attachments.MotionPendingLimits
import network.lapis.cloud.server.rpc.requireActiveMembership
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.shared.domain.AttachmentErrorCode
import network.lapis.cloud.shared.domain.AttachmentRules
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.net.URI
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

private const val MOTION_STORAGE_PREFIX = "motion"

/**
 * V1.9.369 -- attachments on motions. Bytes travel over these dedicated routes, not Kilua RPC; the upload pipeline (streaming size cap,
 * one file part, SHA-256, server-generated storage key, extension whitelist + content sniffing, orphan deletion) is the SAME code as
 * the mailing and direct-message attachments ([classifyAttachmentUpload] etc.), not a copy.
 * - **Pending -> submitted**: an upload is first PENDING (`motion_id` NULL, owned by the uploader) and becomes part of a motion only
 *   through `IGovernanceService.submitMotionWithAttachments`. A submitted attachment is immutable: it can neither be deleted nor
 *   replaced through these routes (DELETE answers 404 for it).
 * - **Who**: an active member may upload (the right to SUBMIT to a committee is checked when submitting). Download: any active member
 *   for a submitted attachment (same audience as the motion text), only the uploader for a pending one. NO role grants access -- a
 *   tripwire pins that this file never reads a role. Unknown id, foreign pending id, malformed id, inactive caller and a missing file
 *   give the SAME 404 (same body, `no-store`); 401 and 429 do not depend on the id either.
 * - **CSRF**: upload and delete require a same-origin request; errors are `{"code": ...}` with a FIXED [AttachmentErrorCode]. These
 *   routes never send `NOT_DRAFT` or `RECIPIENT_UNAVAILABLE`.
 * - Logs carry nothing: no file name, no storage key, no path.
 */
@Suppress("LongMethod")
fun Route.registerMotionAttachmentRoutes(
    storageRoot: File,
    uploadLimiter: FederationInboxRateLimiter,
    downloadLimiter: FederationInboxRateLimiter,
    canonicalOrigin: String,
) {
    val origin = runCatching { URI(canonicalOrigin) }.getOrNull()

    post("/api/motions/attachments") {
        if (!isSameOriginRequest(headers = call.request.headers, canonicalOrigin = origin)) {
            call.respondAttachmentError(AttachmentErrorCode.INVALID_ORIGIN)
            return@post
        }
        val current = resolveCurrentMember(call)
        if (!isActiveMember(current)) {
            call.respondAttachmentError(AttachmentErrorCode.FORBIDDEN)
            return@post
        }
        if (!uploadLimiter.checkAndRecord("member:${current.memberId}")) {
            call.respondAttachmentError(AttachmentErrorCode.RATE_LIMITED)
            return@post
        }

        val attachmentId = Uuid.random()
        val storageKey = "$MOTION_STORAGE_PREFIX/${current.memberId}/$attachmentId.bin"
        val targetFile = storageRoot.resolve(storageKey)
        // Gate BEFORE the file stream (fail fast, not authoritative); remembers its own reason.
        var gateRefusal: AttachmentErrorCode? = null
        val streamed =
            call.streamSingleTravelExpenseFile(
                targetFile = targetFile,
                maxBytes = AttachmentRules.MAX_FILE_BYTES,
                fallbackName = "anhang",
                // The real classification needs the file NAME (extension), known only afterwards.
                classify = { _, _, _ -> FileClassification.Accepted("application/octet-stream") },
                maxFormFields = 0,
                preFileGate = {
                    gateRefusal = transaction { checkPendingMotionUpload(me = current.memberId, newSize = 0L, nameKey = null) }
                    gateRefusal == null
                },
            )
        val stored =
            when (streamed) {
                is StreamedTravelExpenseFile.Stored -> streamed
                else -> {
                    call.respondAttachmentError(gateRefusal ?: attachmentStreamFailureCode(streamed))
                    return@post
                }
            }

        val classification = classifyAttachmentUpload(rawName = stored.rawFileName, file = targetFile)
        if (classification is AttachmentUploadClassification.Refused) {
            targetFile.delete()
            call.respondAttachmentError(classification.code)
            return@post
        }
        val accepted = classification as AttachmentUploadClassification.Ok
        val nameKey = attachmentNameKey(accepted.name)
        val now = DbClock.nowLocalDateTime()

        val refusal: AttachmentErrorCode? =
            try {
                transaction {
                    // The uploader's member row serializes parallel uploads (and the uploader's submits).
                    requireActiveMembership(memberId = current.memberId, forUpdate = true)
                    val check = checkPendingMotionUpload(me = current.memberId, newSize = stored.sizeBytes, nameKey = nameKey)
                    if (check != null) return@transaction check
                    MotionAttachmentStore.insertPendingInTx(
                        attachmentId = attachmentId,
                        uploader = current.memberId,
                        storageKey = storageKey,
                        fileName = accepted.name,
                        nameKey = nameKey,
                        mimeType = accepted.mime,
                        textCharset = accepted.charset,
                        sizeBytes = stored.sizeBytes,
                        sha256 = stored.sha256,
                        createdAt = now,
                    )
                    null
                }
            } catch (_: ForbiddenException) {
                targetFile.delete()
                call.respondAttachmentError(AttachmentErrorCode.FORBIDDEN)
                return@post
            } catch (e: Exception) {
                targetFile.delete()
                throw e
            }
        if (refusal != null) {
            targetFile.delete()
            call.respondAttachmentError(refusal)
            return@post
        }
        call.respond(HttpStatusCode.Created, mapOf("attachmentId" to attachmentId.toString()))
    }

    // The caller's own PENDING uploads, so a rebuilt form (reload, navigation) shows them again.
    get("/api/motions/attachments/pending") {
        val current: CurrentMember =
            try {
                resolveCurrentMember(call)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
        if (!isActiveMember(current)) {
            call.respondAttachmentError(AttachmentErrorCode.FORBIDDEN)
            return@get
        }
        val items = transaction { MotionAttachmentStore.listPendingFor(uploader = current.memberId) }.map { it.toDto() }
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respond(items)
    }

    delete("/api/motions/attachments/{attachmentId}") {
        if (!isSameOriginRequest(headers = call.request.headers, canonicalOrigin = origin)) {
            call.respondAttachmentError(AttachmentErrorCode.INVALID_ORIGIN)
            return@delete
        }
        val current = resolveCurrentMember(call)
        if (!isActiveMember(current)) {
            call.respondAttachmentError(AttachmentErrorCode.FORBIDDEN)
            return@delete
        }
        val attachmentId = runCatching { Uuid.parse(call.parameters["attachmentId"]!!) }.getOrNull()
        val key = attachmentId?.let { transaction { MotionAttachmentStore.deletePendingInTx(id = it, uploader = current.memberId) } }
        if (key == null) {
            call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
            return@delete
        }
        // File removal AFTER the commit.
        MotionAttachmentStore.deleteFiles(root = storageRoot, keys = listOf(key))
        call.respond(HttpStatusCode.NoContent)
    }

    get("/api/motions/attachments/{attachmentId}/download") {
        val current: CurrentMember =
            try {
                resolveCurrentMember(call)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
        if (!downloadLimiter.checkAndRecord("member:${current.memberId}")) {
            call.respondAttachmentError(AttachmentErrorCode.RATE_LIMITED)
            return@get
        }
        val attachmentId = runCatching { Uuid.parse(call.parameters["attachmentId"]!!) }.getOrNull()
        val attachment =
            if (attachmentId == null || !isActiveMember(current)) {
                null
            } else {
                transaction { MotionAttachmentStore.findDownloadableFor(id = attachmentId, viewer = current.memberId) }
            }
        val file = attachment?.let { resolveContainedAttachmentFile(root = storageRoot, storageKey = it.storageKey) }
        if (attachment == null || file == null || !file.isFile) {
            call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
            return@get
        }
        call.respondAttachmentDownload(
            file = file,
            fileName = attachment.fileName,
            mimeType = attachment.mimeType,
            textCharset = attachment.textCharset,
        )
    }
}

/** The membership rule of every motion-attachment route (active organization member), without throwing. */
private fun isActiveMember(current: CurrentMember): Boolean =
    try {
        transaction { requireActiveMembership(memberId = current.memberId) }
        true
    } catch (_: ForbiddenException) {
        false
    }

/**
 * Inside a transaction. The limits of the PENDING uploads of [me] (across every open motion form): [MotionPendingLimits] files/bytes,
 * and the rolling-window budget over pending AND submitted uploads. [newSize]/[nameKey] are checked only when given (the gate does not
 * know them yet). `null` == allowed.
 */
private fun checkPendingMotionUpload(
    me: Uuid,
    newSize: Long,
    nameKey: String?,
): AttachmentErrorCode? {
    val (pendingCount, pendingBytes) = MotionAttachmentStore.pendingForUploader(me)
    if (pendingCount >= MotionPendingLimits.MAX_FILES_PENDING) return AttachmentErrorCode.TOO_MANY
    if (pendingBytes + newSize > MotionPendingLimits.MAX_BYTES_PENDING) return AttachmentErrorCode.TOTAL_TOO_LARGE
    val windowStart =
        (ServerClock.nowInstant() - MotionPendingLimits.ROLLING_WINDOW_HOURS.hours).toLocalDateTime(ServerClock.zone)
    val (windowCount, windowBytes) = MotionAttachmentStore.uploadedSince(uploader = me, since = windowStart)
    if (windowCount >= MotionPendingLimits.MAX_FILES_PER_WINDOW || windowBytes + newSize > MotionPendingLimits.MAX_BYTES_PER_WINDOW) {
        return AttachmentErrorCode.PENDING_LIMIT
    }
    if (nameKey != null && MotionAttachmentStore.pendingNameKeyExists(uploader = me, nameKey = nameKey)) {
        return AttachmentErrorCode.DUPLICATE_NAME
    }
    return null
}
