package network.lapis.cloud.server.routes

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.jvm.javaio.toOutputStream
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.Serializable
import network.lapis.cloud.server.backup.BackupAssetRoots
import network.lapis.cloud.server.backup.BackupContentKeys
import network.lapis.cloud.server.backup.IncompatibleBundleException
import network.lapis.cloud.server.backup.NonEmptyTargetException
import network.lapis.cloud.server.backup.OmittedContentNotAcknowledgedException
import network.lapis.cloud.server.backup.OrganizationExportService
import network.lapis.cloud.server.backup.OrganizationRestoreService
import network.lapis.cloud.server.backup.RestoreIncompleteException
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.NoOpPrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessNotice
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.ops.RestoreBusyException
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.security.StepUpGrants
import network.lapis.cloud.server.security.extractSessionToken
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.StepUpPurpose
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.net.URI
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * Hard cap on an uploaded restore bundle -- DoS guard, enforced while streaming the request body
 * into a temp file, before a single byte of it is ever interpreted as ZIP content. Mirrors
 * [registerDocumentRoutes]'s own `MAX_UPLOAD_BYTES` idiom exactly (byte-counting read loop, abort
 * once the cap is exceeded, delete the partial file). 512 MiB comfortably covers a Verein/Partei-
 * scale organization's full data + document blobs while still bounding worst-case disk usage per
 * concurrent upload; adjust upward per-deployment if a real organization's document corpus grows
 * past this (Review-Pflicht: revisit before a very large deployment).
 */
private const val MAX_RESTORE_BUNDLE_BYTES = 512L * 1024 * 1024

/** Body of the 409 for "a restore is running / background work is still in flight" -- the client maps it to its "server busy" text. */
private const val RESTORE_BUSY_BODY = "RESTORE_BUSY"

/**
 * The successful-restore response body -- MUST be a typed `@Serializable` class, not a raw
 * `mapOf(...)` of heterogeneous value types (`Int`/`Long`/`List<String>` mixed in one map).
 *
 * **Real bug, found and fixed by the V1.0 E2E wave's Scenario 6 (Organization-Snapshot-Konsistenz)
 * -- see `network.lapis.cloud.server.e2e.OrganizationSnapshotJourneyTest`.** The route used to
 * `call.respond(HttpStatusCode.OK, mapOf("tablesRestored" to Int, "totalRowCount" to Long,
 * "blobsRestored" to Int, "warnings" to List<String>))`. Ktor's `kotlinx.serialization`
 * content-negotiation infers a serializer for an untyped `Map`/`List` by inspecting its element
 * type (`SerializerLookupKt.guessSerializer`/`elementSerializer`) -- which only works when every
 * element/value is of the SAME type (see, e.g., `registerDocumentRoutes`' own
 * `mapOf("versionId" to versionId.toString())`, a `Map<String, String>`, which this failure mode
 * does NOT affect). A map whose VALUES span three different types throws
 * `IllegalStateException: Serializing collections of different element types is not yet
 * supported`, mapped by no `StatusPages` handler -- i.e. every genuinely SUCCESSFUL restore over
 * real HTTP crashed with a 500, unconditionally. This had gone completely undetected because every
 * pre-existing test either (a) only exercises the ADMIN-only role-check rejection path (never
 * reaches this `respond` call, see `BackupRoutesAuthorizationTest`) or (b) calls
 * [network.lapis.cloud.server.backup.OrganizationRestoreService.restore] directly as a plain Kotlin
 * method, bypassing this HTTP route entirely (see
 * [network.lapis.cloud.server.backup.OrganizationBackupRoundTripTest]) -- Scenario 6 was the first
 * test in this codebase to drive a genuinely successful restore through the real HTTP surface.
 */
@Serializable
private data class RestoreResultResponse(
    val tablesRestored: Int,
    val totalRowCount: Long,
    val blobsRestored: Int,
    val warnings: List<String>,
    val assetsRestored: Int = 0,
)

/**
 * Full-organization export/restore (V0.5.4 Backup-/Restore-/Datenexport-Garantie) -- ADMIN only,
 * see [OrganizationExportService]/[OrganizationRestoreService] KDoc for the full design. Travels
 * over dedicated HTTP routes, not Kilua RPC -- same reasoning [registerDocumentRoutes]/
 * [registerDsgvoRoutes] already establish: the payload can be arbitrarily large (every table in the
 * organization, plus every document's file bytes) and must stream, not be buffered into one
 * RPC-sized in-memory response. [network.lapis.cloud.shared.rpc.IBackupService] only exposes the
 * lightweight `BackupOperationLogDto` listing (counts/timestamps, no payload) over RPC.
 *
 * **Review-Pflicht**: the export bundle is as sensitive as a full database dump (it includes every
 * member's `account.password_hash`/`oidc_subject` and the DSGVO audit log -- see
 * [OrganizationExportService] KDoc's scope-decision note). This wave's security boundary is HTTPS
 * transport + the ADMIN-only check below; there is no additional at-rest encryption of the
 * downloaded/uploaded bundle file here.
 */
fun Route.registerBackupRoutes(
    database: Database,
    documentStorageRoot: File,
    assetRoots: BackupAssetRoots = BackupAssetRoots.under(documentStorageRoot),
    /** V1.9.388: the key that seals the private texts; `null` = this instance can only write OMITTED bundles and cannot restore ENCRYPTED ones. */
    contentKeys: BackupContentKeys? = BackupContentKeys.load(),
    canonicalOrigin: String? = null,
    grants: StepUpGrants = StepUpGrants.shared,
    notifier: PrivateDataAccessMailer = NoOpPrivateDataAccessMailer,
    exportLimiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 1.hours),
    restoreLimiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 2, window = 24.hours),
    gate: MaintenanceGate = MaintenanceGate.shared,
) {
    val origin = canonicalOrigin?.let { runCatching { URI(it) }.getOrNull() }

    /** Every administrator that can be mailed, read before the operation (a restore replaces the member table). */
    fun adminRecipients(): List<Pair<String, String>> =
        transaction(database) {
            (MemberTable innerJoin AccountTable)
                .selectAll()
                .toList()
                .filter { AccountRights.isAdmin(it) && it[MemberTable.anonymizedAt] == null && it[MemberTable.email].isNotBlank() }
                .map { it[MemberTable.email] to it[MemberTable.displayName] }
                .distinctBy { it.first }
        }

    fun actorDisplayName(memberId: kotlin.uuid.Uuid): String =
        transaction(database) {
            MemberTable
                .selectAll()
                .where { MemberTable.id eq memberId }
                .singleOrNull()
                ?.get(MemberTable.displayName)
        }
            ?: memberId.toString()

    fun tellAdmins(
        recipients: List<Pair<String, String>>,
        notice: PrivateDataAccessNotice,
        actorName: String,
    ) {
        val at =
            network.lapis.cloud.server.dsgvo
                .nowUtc()
        recipients.forEach { (address, _) ->
            runCatching { notifier.send(email = address, notice = notice, actorName = actorName, occurredAt = at) }
        }
    }

    /** The password confirmation of THIS session for [purpose], consumed (single use). Needs a real session: header test auth and API keys have none. */
    fun consumeStepUp(
        call: io.ktor.server.application.ApplicationCall,
        memberId: kotlin.uuid.Uuid,
        purpose: StepUpPurpose,
    ): Boolean {
        val raw = extractSessionToken(call) ?: return false
        return grants.consume(sessionTokenHash = SessionTokens.hash(raw), memberId = memberId, purpose = purpose)
    }

    fun consumeStepUpAny(
        call: io.ktor.server.application.ApplicationCall,
        memberId: kotlin.uuid.Uuid,
        purposes: Set<StepUpPurpose>,
    ): Boolean {
        val raw = extractSessionToken(call) ?: return false
        return grants.consumeAny(sessionTokenHash = SessionTokens.hash(raw), memberId = memberId, purposes = purposes)
    }

    get("/api/backup/export") {
        val current = resolveCurrentMember(call)
        current.requireRole(AccountRole.ADMIN)
        val exportKey = "backup-export:${current.memberId}"
        if (!exportLimiter.checkAndRecord(exportKey)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many backup exports")
            return@get
        }
        // V1.9.395: no export while a restore rewrites the database; neither the confirmation nor the slot is used up.
        if (gate.isClosed) {
            exportLimiter.release(exportKey)
            call.respond(HttpStatusCode.Conflict, RESTORE_BUSY_BODY)
            return@get
        }
        val omit = call.request.queryParameters["privateContent"] == "omit"
        // The two refusals below happen BEFORE the confirmation is consumed: the administrator does not have to type the password again.
        if (contentKeys == null && !omit) {
            exportLimiter.release(exportKey)
            call.respond(HttpStatusCode.Conflict, "BACKUP_CONTENT_KEY_MISSING")
            return@get
        }
        if (contentKeys != null && omit) {
            exportLimiter.release(exportKey)
            call.respond(HttpStatusCode.BadRequest, "A backup without private content is only offered when no content key is configured")
            return@get
        }
        val purpose = if (omit) StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE else StepUpPurpose.BACKUP_EXPORT
        // On a keyless instance the first click already collected a BACKUP_EXPORT confirmation (the server answered 409 without using it up);
        // the follow-up export without private content accepts it, so the administrator is not asked for the password twice.
        val acceptedPurposes =
            if (omit && contentKeys == null) setOf(purpose, StepUpPurpose.BACKUP_EXPORT) else setOf(purpose)
        val confirmed = consumeStepUpAny(call, current.memberId, acceptedPurposes)
        if (!confirmed) {
            exportLimiter.release(exportKey)
            call.respond(HttpStatusCode.Forbidden, "STEP_UP_REQUIRED")
            return@get
        }
        val recipients = adminRecipients()
        val actorName = actorDisplayName(current.memberId)

        val exportService =
            OrganizationExportService(
                database = database,
                documentStorageRoot = documentStorageRoot,
                assetRoots = assetRoots,
                contentKeys = contentKeys,
            )
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.Pragma, "no-cache")
        call.response.header("X-Content-Type-Options", "nosniff")
        val fileName = "lapis-cloud-backup-${Clock.System.now().toEpochMilliseconds()}.zip"
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, fileName).toString(),
        )
        call.respondBytesWriter(contentType = ContentType.Application.Zip) {
            var ok = false
            try {
                exportService.streamExport(actor = current, sink = toOutputStream())
                ok = true
            } finally {
                tellAdmins(
                    recipients,
                    when {
                        omit && ok -> PrivateDataAccessNotice.BACKUP_EXPORTED_OMITTED
                        omit -> PrivateDataAccessNotice.BACKUP_EXPORT_FAILED_OMITTED
                        ok -> PrivateDataAccessNotice.BACKUP_EXPORTED
                        else -> PrivateDataAccessNotice.BACKUP_EXPORT_FAILED
                    },
                    actorName,
                )
            }
        }
    }

    post("/api/backup/restore") {
        val current = resolveCurrentMember(call)
        current.requireRole(AccountRole.ADMIN)
        if (origin != null && !isStrictSameOriginFormPost(headers = call.request.headers, canonicalOrigin = origin)) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        val restoreKey = "backup-restore:${current.memberId}"
        if (!restoreLimiter.checkAndRecord(restoreKey)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many restore attempts")
            return@post
        }
        // V1.9.395: no second restore while one is rewriting the database; refused before the confirmation is used up and before the
        // upload is read. A gate that closes later is still caught below (RestoreBusyException), with the confirmation then consumed.
        if (gate.isClosed) {
            restoreLimiter.release(restoreKey)
            call.respond(HttpStatusCode.Conflict, RESTORE_BUSY_BODY)
            return@post
        }
        // Consumed right after the member is known and BEFORE the body is read: an upload without a fresh confirmation costs nothing.
        // Cheap refusals (no step-up, too large, wrong file, missing acknowledgement, non-empty target) give the slot back: only a restore that
        // really started counts, so a mistaken attempt does not lock the administrator out for 24 hours during a disaster recovery.
        if (!consumeStepUp(call, current.memberId, StepUpPurpose.BACKUP_RESTORE)) {
            restoreLimiter.release(restoreKey)
            call.respond(HttpStatusCode.Forbidden, "STEP_UP_REQUIRED")
            return@post
        }
        val allowNonEmptyTarget = call.request.queryParameters["allowNonEmptyTarget"]?.toBoolean() ?: false
        val acknowledgeOmitted = call.request.queryParameters["acknowledgeOmitted"]?.toBoolean() ?: false
        val recipients = adminRecipients()
        val actorName = actorDisplayName(current.memberId)

        val tempFile = File.createTempFile("lapis-restore-upload-", ".zip")
        var totalBytes = 0L
        var tooLarge = false
        try {
            tempFile.outputStream().use { out ->
                val channel = call.receiveChannel()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = channel.readAvailable(buffer)
                    if (read == -1) break
                    totalBytes += read
                    if (totalBytes > MAX_RESTORE_BUNDLE_BYTES) {
                        tooLarge = true
                        break
                    }
                    out.write(buffer, 0, read)
                }
            }
            if (tooLarge) {
                restoreLimiter.release(restoreKey)
                call.respond(HttpStatusCode.PayloadTooLarge, "Max restore bundle size is $MAX_RESTORE_BUNDLE_BYTES bytes")
                return@post
            }

            val restoreService =
                OrganizationRestoreService(
                    database = database,
                    documentStorageRoot = documentStorageRoot,
                    assetRoots = assetRoots,
                    contentKeys = contentKeys,
                    gate = gate,
                )
            try {
                val result =
                    restoreService.restore(
                        actor = current,
                        bundleFile = tempFile,
                        allowNonEmptyTarget = allowNonEmptyTarget,
                        acknowledgeOmitted = acknowledgeOmitted,
                    )
                tellAdmins(recipients, PrivateDataAccessNotice.RESTORE_DONE, actorName)
                call.respond(
                    HttpStatusCode.OK,
                    RestoreResultResponse(
                        tablesRestored = result.tablesRestored.size,
                        totalRowCount = result.tablesRestored.sumOf { it.rowCount },
                        blobsRestored = result.blobsRestored,
                        warnings = result.warnings,
                        assetsRestored = result.assetsRestored,
                    ),
                )
            } catch (e: RestoreBusyException) {
                // Nothing was written: the attempt does not count.
                restoreLimiter.release(restoreKey)
                call.respond(HttpStatusCode.Conflict, RESTORE_BUSY_BODY)
            } catch (e: OmittedContentNotAcknowledgedException) {
                restoreLimiter.release(restoreKey)
                call.respond(HttpStatusCode.Conflict, "RESTORE_OMITTED_ACK_REQUIRED")
            } catch (e: IncompatibleBundleException) {
                restoreLimiter.release(restoreKey)
                call.respond(HttpStatusCode.BadRequest, (e.message ?: "Incompatible bundle"))
            } catch (e: NonEmptyTargetException) {
                restoreLimiter.release(restoreKey)
                call.respond(HttpStatusCode.Conflict, (e.message ?: "Target database is not empty"))
            } catch (e: RestoreIncompleteException) {
                tellAdmins(recipients, PrivateDataAccessNotice.RESTORE_FAILED, actorName)
                call.respond(HttpStatusCode.UnprocessableEntity, (e.message ?: "Restore did not complete successfully"))
            }
        } finally {
            tempFile.delete()
        }
    }
}
