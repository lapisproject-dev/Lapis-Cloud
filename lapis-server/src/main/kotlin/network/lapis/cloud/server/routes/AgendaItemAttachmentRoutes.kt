package network.lapis.cloud.server.routes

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
import network.lapis.cloud.server.governance.attachments.AgendaAttachmentLimits
import network.lapis.cloud.server.governance.attachments.AgendaAttachmentLock
import network.lapis.cloud.server.governance.attachments.AgendaItemAttachmentStore
import network.lapis.cloud.server.governance.series.MeetingAudit
import network.lapis.cloud.server.rpc.requireActiveMembership
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.shared.domain.AgendaAttachmentRemovalCause
import network.lapis.cloud.shared.domain.AttachmentErrorCode
import network.lapis.cloud.shared.domain.AttachmentRules
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.net.URI
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

private const val AGENDA_STORAGE_PREFIX = "agenda"

/**
 * V1.9.377 -- attachments on agenda items. Bytes travel over these dedicated routes, not Kilua RPC; the upload pipeline (streaming size
 * cap, one file part, SHA-256, server-generated storage key, extension whitelist + content sniffing, orphan deletion) is the SAME code as
 * the mailing, direct-message and motion attachments ([classifyAttachmentUpload] etc.), not a copy.
 * - **Who writes**: an active organization member who may record for the Sitzung's committee (`canRecordForMeeting`: lead/minutes roles
 *   or BOARD/ADMIN). Any other caller, an unknown item and a foreign committee's item all get the SAME `NOT_FOUND` (no oracle).
 * - **Who reads**: every active organization member (same audience as the agenda). The freeze does not matter for reading.
 * - **Freeze**: once the Sitzung is HELD or its Protokoll is established, upload and delete answer `LOCKED` (409). The check runs under
 *   the Sitzung row lock ([AgendaAttachmentLock]); the pre-stream gate is only a fail-fast copy of it.
 * - **Order in every write**: Sitzung lock, item re-read, right, freeze, counts, row, audit LAST. A file is deleted after the commit only.
 * - **CSRF**: upload and delete require a same-origin request; errors are `{"code": ...}` with a FIXED [AttachmentErrorCode]. These
 *   routes never send `NOT_DRAFT`, `RECIPIENT_UNAVAILABLE` or `PENDING_LIMIT`.
 * - Logs carry nothing: no file name, no storage key, no path. The audit entry carries ids, size and hash, never the name.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
fun Route.registerAgendaItemAttachmentRoutes(
    storageRoot: File,
    uploadLimiter: FederationInboxRateLimiter,
    downloadLimiter: FederationInboxRateLimiter,
    canonicalOrigin: String,
) {
    val origin = runCatching { URI(canonicalOrigin) }.getOrNull()

    post("/api/meetings/agenda-items/{itemId}/attachments") {
        if (!isSameOriginRequest(headers = call.request.headers, canonicalOrigin = origin)) {
            call.respondAttachmentError(AttachmentErrorCode.INVALID_ORIGIN)
            return@post
        }
        val current: CurrentMember =
            try {
                resolveCurrentMember(call)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.Unauthorized)
                return@post
            }
        if (!isActiveOrganizationMember(current)) {
            call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
            return@post
        }
        if (!uploadLimiter.checkAndRecord("member:${current.memberId}")) {
            call.respondAttachmentError(AttachmentErrorCode.RATE_LIMITED)
            return@post
        }
        val itemId = runCatching { Uuid.parse(call.parameters["itemId"]!!) }.getOrNull()
        if (itemId == null) {
            call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
            return@post
        }

        val attachmentId = Uuid.random()
        val storageKey = "$AGENDA_STORAGE_PREFIX/$itemId/$attachmentId.bin"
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
                    gateRefusal = transaction { gateAgendaUpload(current = current, itemId = itemId) }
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
                    requireActiveMembership(memberId = current.memberId)
                    // Sitzung row lock first: serialises against removeAgendaItem, updateMeetingStatus and Protokoll finalise.
                    val locked = AgendaAttachmentLock.lockForItemInTx(itemId)
                    if (locked == null || !current.canRecordForMeeting(locked.committeeId)) return@transaction AttachmentErrorCode.NOT_FOUND
                    if (locked.locked) return@transaction AttachmentErrorCode.LOCKED
                    val (count, bytes) = AgendaItemAttachmentStore.statsForItem(itemId)
                    if (count >= AgendaAttachmentLimits.MAX_FILES_PER_ITEM) return@transaction AttachmentErrorCode.TOO_MANY
                    if (bytes + stored.sizeBytes > AgendaAttachmentLimits.MAX_BYTES_PER_ITEM) {
                        return@transaction AttachmentErrorCode.TOTAL_TOO_LARGE
                    }
                    if (AgendaItemAttachmentStore.nameKeyExistsForItem(itemId = itemId, nameKey = nameKey)) {
                        return@transaction AttachmentErrorCode.DUPLICATE_NAME
                    }
                    if (windowExceeded(
                            me = current.memberId,
                            newSize = stored.sizeBytes,
                        )
                    ) {
                        return@transaction AttachmentErrorCode.RATE_LIMITED
                    }
                    AgendaItemAttachmentStore.insertInTx(
                        attachmentId = attachmentId,
                        itemId = itemId,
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
                    // Audit LAST (it locks the global chain row). Ids, size and hash only -- never the file name.
                    MeetingAudit.record(
                        actor = current,
                        snapshot =
                            MeetingAuditSnapshot(
                                kind = MeetingAuditKind.AGENDA_ATTACHMENT_ADDED,
                                meetingId = locked.meetingId.toString(),
                                committeeId = locked.committeeId.toString(),
                                agendaItemId = itemId.toString(),
                                attachmentId = attachmentId.toString(),
                                attachmentSizeBytes = stored.sizeBytes,
                                attachmentSha256 = stored.sha256,
                            ),
                    )
                    null
                }
            } catch (_: ForbiddenException) {
                targetFile.delete()
                call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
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

    delete("/api/meetings/agenda-attachments/{attachmentId}") {
        if (!isSameOriginRequest(headers = call.request.headers, canonicalOrigin = origin)) {
            call.respondAttachmentError(AttachmentErrorCode.INVALID_ORIGIN)
            return@delete
        }
        val current: CurrentMember =
            try {
                resolveCurrentMember(call)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.Unauthorized)
                return@delete
            }
        if (!isActiveOrganizationMember(current)) {
            call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
            return@delete
        }
        if (!uploadLimiter.checkAndRecord("member:${current.memberId}")) {
            call.respondAttachmentError(AttachmentErrorCode.RATE_LIMITED)
            return@delete
        }
        val attachmentId = runCatching { Uuid.parse(call.parameters["attachmentId"]!!) }.getOrNull()
        if (attachmentId == null) {
            call.respondAttachmentError(AttachmentErrorCode.NOT_FOUND)
            return@delete
        }
        var refusal: AttachmentErrorCode? = null
        val removed =
            try {
                transaction {
                    val row = AgendaItemAttachmentStore.find(attachmentId) ?: return@transaction null
                    requireActiveMembership(memberId = current.memberId)
                    val locked = AgendaAttachmentLock.lockForItemInTx(row.agendaItemId)
                    if (locked == null || !current.canRecordForMeeting(locked.committeeId)) return@transaction null
                    if (locked.locked) {
                        refusal = AttachmentErrorCode.LOCKED
                        return@transaction null
                    }
                    val deleted = AgendaItemAttachmentStore.deleteInTx(id = attachmentId, itemId = locked.itemId) ?: return@transaction null
                    MeetingAudit.record(
                        actor = current,
                        snapshot =
                            MeetingAuditSnapshot(
                                kind = MeetingAuditKind.AGENDA_ATTACHMENT_REMOVED,
                                meetingId = locked.meetingId.toString(),
                                committeeId = locked.committeeId.toString(),
                                agendaItemId = locked.itemId.toString(),
                                attachmentId = attachmentId.toString(),
                                attachmentSizeBytes = deleted.sizeBytes,
                                attachmentSha256 = deleted.sha256,
                                attachmentRemovalCause = AgendaAttachmentRemovalCause.MANUAL,
                            ),
                    )
                    deleted
                }
            } catch (_: ForbiddenException) {
                null
            }
        if (removed == null) {
            call.respondAttachmentError(refusal ?: AttachmentErrorCode.NOT_FOUND)
            return@delete
        }
        // File removal AFTER the commit.
        AgendaItemAttachmentStore.deleteFiles(root = storageRoot, keys = listOf(removed.storageKey))
        call.respond(HttpStatusCode.NoContent)
    }

    get("/api/meetings/agenda-attachments/{attachmentId}/download") {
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
        // No role is read here: every active organization member may read, the freeze is irrelevant for reading.
        val attachment =
            if (attachmentId == null || !isActiveOrganizationMember(current)) {
                null
            } else {
                transaction { AgendaItemAttachmentStore.find(attachmentId) }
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

/** The membership rule of every agenda-attachment route (active organization member), without throwing. */
private fun isActiveOrganizationMember(current: CurrentMember): Boolean =
    try {
        transaction { requireActiveMembership(memberId = current.memberId) }
        true
    } catch (_: ForbiddenException) {
        false
    }

/**
 * The fail-fast copy of the checks that run again under the lock (no lock here, not authoritative): unknown item or no right ->
 * `NOT_FOUND`, frozen -> `LOCKED`, five files already -> `TOO_MANY`, window budget used up -> `RATE_LIMITED`. Inside a transaction.
 */
private fun gateAgendaUpload(
    current: CurrentMember,
    itemId: Uuid,
): AttachmentErrorCode? {
    val peek = AgendaAttachmentLock.peekItem(itemId)
    if (peek == null || !current.canRecordForMeeting(peek.committeeId)) return AttachmentErrorCode.NOT_FOUND
    if (peek.locked) return AttachmentErrorCode.LOCKED
    if (AgendaItemAttachmentStore.statsForItem(itemId).first >=
        AgendaAttachmentLimits.MAX_FILES_PER_ITEM
    ) {
        return AttachmentErrorCode.TOO_MANY
    }
    if (windowExceeded(me = current.memberId, newSize = 0L)) return AttachmentErrorCode.RATE_LIMITED
    return null
}

/** Inside a transaction: would [newSize] more bytes (and one more file) break the rolling-window budget of [me]? */
private fun windowExceeded(
    me: Uuid,
    newSize: Long,
): Boolean {
    val windowStart =
        (ServerClock.nowInstant() - AgendaAttachmentLimits.ROLLING_WINDOW_HOURS.hours).toLocalDateTime(ServerClock.zone)
    val (windowCount, windowBytes) = AgendaItemAttachmentStore.uploadedSince(uploader = me, since = windowStart)
    return windowCount >= AgendaAttachmentLimits.MAX_FILES_PER_WINDOW || windowBytes + newSize > AgendaAttachmentLimits.MAX_BYTES_PER_WINDOW
}
