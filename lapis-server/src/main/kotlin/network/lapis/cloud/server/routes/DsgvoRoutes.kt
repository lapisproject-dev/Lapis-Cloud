package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.db.generated.DsgvoAuditLogTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.dsgvo.DataSubject
import network.lapis.cloud.server.dsgvo.PersonalDataRegistry
import network.lapis.cloud.server.dsgvo.nowUtc
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.NoOpPrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessNotice
import network.lapis.cloud.server.security.PeerDecision
import network.lapis.cloud.server.security.PeerGuard
import network.lapis.cloud.server.security.peerGuarded
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DsgvoAuditAction
import network.lapis.cloud.shared.domain.DsgvoSubjectKind
import network.lapis.cloud.shared.domain.PeerAction
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** V1.9.388 -- the throttles of the DSGVO export: 10 per hour and administrator for a third party, 5 per hour and member for oneself. Singletons (see `Application.kt`). */
class DsgvoExportRateLimits(
    val thirdParty: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.hours),
    val self: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.hours),
)

/** The audience marker written into the audit entry and the bundle. */
internal const val DSGVO_AUDIENCE_SELF = "DATA_SUBJECT"
internal const val DSGVO_AUDIENCE_THIRD_PARTY = "THIRD_PARTY"
internal const val DSGVO_THIRD_PARTY_NOTICE = "Nachrichteninhalte und private Notizen sind nur in der Selbstauskunft enthalten."

/**
 * The Auskunftsbuendel (Art. 15/20 DSGVO — every registered `PersonalDataContributor`'s full
 * export for one member) travels over this dedicated HTTP route, not Kilua RPC — same reasoning
 * as [registerDocumentRoutes]: the payload can grow large and Kilua RPC is tuned for small typed
 * payloads. [network.lapis.cloud.shared.rpc.IDsgvoService] only exposes the lightweight
 * `ExportManifestDto` (row counts per section) over RPC.
 *
 * Access control mirrors [network.lapis.cloud.server.rpc.DsgvoService]: the subject themselves,
 * or ADMIN — enforced here independently, not only in a UI. Every call writes one
 * [network.lapis.cloud.server.db.generated.DsgvoAuditLogTable] row (metadata/counts only, see that
 * table's KDoc), inside the same transaction as the read, so the log can never diverge from what
 * was actually exported.
 *
 * **Bewusst nicht umgesetzt in dieser Welle**: a `?format=zip` variant that also bundles the
 * subject's authored document *file bytes* (`DocumentPersonalData` only exports metadata about
 * them). See `docs/architecture/dsgvo.adoc` for the rationale — the metadata/structured-JSON
 * export already satisfies Art. 15/20 for every entity added so far; bundling arbitrary file
 * bytes safely (size caps, storage-key-only access, streaming) is left to a follow-up wave.
 */

fun Route.registerDsgvoRoutes(
    exportLimiter: DsgvoExportRateLimits = DsgvoExportRateLimits(),
    notifier: PrivateDataAccessMailer = NoOpPrivateDataAccessMailer,
) {
    get("/api/dsgvo/members/{id}/export") {
        val subjectId = runCatching { Uuid.parse(call.parameters["id"]!!) }.getOrNull()
        if (subjectId == null) {
            call.respond(HttpStatusCode.BadRequest, "Invalid member id")
            return@get
        }
        val current =
            try {
                resolveCurrentMember(call)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
        val self = current.memberId == subjectId
        if (!self && current.role != AccountRole.ADMIN) {
            throw ForbiddenException("Nur das betroffene Mitglied selbst oder ADMIN duerfen diesen Export abrufen")
        }
        // V1.9.388 (SEC-01): an administrator may not export another administrator (PeerGuard, audited on refusal); the actor-keyed limits
        // apply before any data is read.
        val limiter = if (self) exportLimiter.self else exportLimiter.thirdParty
        if (!limiter.checkAndRecord("actor:${current.memberId}")) {
            call.respond(HttpStatusCode.TooManyRequests)
            return@get
        }
        val audience = if (self) DSGVO_AUDIENCE_SELF else DSGVO_AUDIENCE_THIRD_PARTY
        var notifyAddress: String? = null

        val bundle: JsonObject =
            peerGuarded(actor = current) {
                transaction {
                    if (!self) {
                        val (decision, _) =
                            PeerGuard.require(
                                actor = current,
                                targetId = subjectId,
                                action = PeerAction.DSGVO_EXPORT,
                                mailConfigured = false,
                            )
                        if ((decision as? PeerDecision.Allow)?.notifyTarget == true) {
                            notifyAddress =
                                MemberTable
                                    .selectAll()
                                    .where { MemberTable.id eq subjectId }
                                    .singleOrNull()
                                    ?.get(MemberTable.email)
                        }
                    }
                    val sections =
                        buildJsonObject {
                            PersonalDataRegistry.contributors
                                .filter { DsgvoSubjectKind.MEMBER in it.handledSubjects }
                                .forEach { contributor ->
                                    val subject = DataSubject.Member(subjectId)
                                    put(
                                        contributor.sectionKey,
                                        if (self) contributor.export(subject) else contributor.exportForThirdParty(subject),
                                    )
                                }
                        }
                    DsgvoAuditLogTable.insert {
                        it[id] = Uuid.random()
                        it[occurredAt] = nowUtc()
                        it[actorMemberId] = current.memberId
                        it[actorRole] = current.role
                        it[action] = DsgvoAuditAction.EXPORT
                        it[DsgvoAuditLogTable.subjectMemberId] = subjectId
                        it[requestId] = null
                        it[outcomeSummary] = null // JSON array by contract; the audience goes into the legal basis
                        it[legalBasis] = if (self) "Art. 15/20 DSGVO" else "Art. 15/20 DSGVO; audience=$audience"
                        it[subjectKind] = DsgvoSubjectKind.MEMBER
                    }
                    buildJsonObject {
                        put("subjectMemberId", subjectId.toString())
                        put("generatedAt", nowUtc().toString())
                        put("audience", audience)
                        if (!self) put("notice", DSGVO_THIRD_PARTY_NOTICE)
                        put("sections", sections)
                    }
                }
            }

        // After the commit, only for a third party: tell the person (a failure to send never fails the export, only its kind is logged).
        notifyAddress?.takeIf { it.isNotBlank() }?.let { address ->
            runCatching {
                notifier.send(
                    email = address,
                    notice = PrivateDataAccessNotice.DSGVO_EXPORT_ABOUT_YOU,
                    actorName = "",
                    occurredAt = nowUtc(),
                )
            }.onFailure { e -> logger.warn { "dsgvo export notice not sent: ${e::class.simpleName}" } }
        }

        call.response.header("Cache-Control", "no-store")
        call.response.header("Pragma", "no-cache")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respondText(Json.encodeToString(JsonObject.serializer(), bundle), contentType = ContentType.Application.Json)
    }
}
