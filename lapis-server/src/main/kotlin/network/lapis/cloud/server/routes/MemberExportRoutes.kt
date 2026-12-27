package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.member.importing.MemberExportCsv
import network.lapis.cloud.server.rpc.ParsedMemberAdminQuery
import network.lapis.cloud.server.rpc.parseMemberAdminQuery
import network.lapis.cloud.server.rpc.selectMemberExportRows
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.MemberVisibility
import network.lapis.cloud.server.security.isPrivileged
import network.lapis.cloud.server.security.memberVisibility
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MemberExportColumns
import network.lapis.cloud.shared.domain.MemberExportRequestDto
import network.lapis.cloud.shared.rpc.BadRequestException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.URI
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

private const val MAX_EXPORT_BODY_BYTES = 16 * 1024

private sealed interface MemberExportOutcome {
    class Ready(
        val bytes: ByteArray,
        val rowCount: Int,
        val dateStamp: String,
    ) : MemberExportOutcome

    data object TooMany : MemberExportOutcome
}

/**
 * V1.9.401 -- `POST /api/members/export.csv`: the member list as the caller sees it (same filter, same masking), as a CSV file. POST so
 * that search text never appears in a URL or an access log.
 *
 * Order: identity, roster visibility, same-origin check, column check (a column the caller may not see is a 400, never silently dropped),
 * rate limit, then one transaction whose LAST operation is the audit entry. The audit holds counts and shape, never the search text or ids.
 */
internal fun Route.registerMemberExportRoutes(
    baseUrl: String,
    votingPolicy: VotingRightPolicy,
    exportRateLimiter: FederationInboxRateLimiter,
    addressRateLimiter: FederationInboxRateLimiter,
    maxRows: Int = MemberExportColumns.MAX_ROWS,
) {
    val canonicalOrigin = runCatching { URI(baseUrl) }.getOrNull()

    post("/api/members/export.csv") {
        val current = resolveCurrentMember(call)
        val visibility = transaction { current.memberVisibility() }
        if (visibility is MemberVisibility.None) {
            call.respond(HttpStatusCode.Forbidden, "Kein Zugriff.")
            return@post
        }
        if (!isSameOriginRequest(headers = call.request.headers, canonicalOrigin = canonicalOrigin)) {
            call.respond(HttpStatusCode.Forbidden, "Invalid origin")
            return@post
        }
        val body = readCappedBody(call = call, maxBytes = MAX_EXPORT_BODY_BYTES)
        if (body == null) {
            call.respond(HttpStatusCode.PayloadTooLarge, "Payload too large")
            return@post
        }
        val request =
            runCatching { Json.decodeFromString(MemberExportRequestDto.serializer(), body.decodeToString()) }.getOrNull()
        val parsed = request?.let { validated(request = it, current = current, visibility = visibility) }
        if (request == null || parsed == null) {
            call.respond(HttpStatusCode.BadRequest, "Ungültige Anfrage.")
            return@post
        }
        val key = "member:${current.memberId}"
        val limited =
            !exportRateLimiter.checkAndRecord(key) || (request.includeAddress && !addressRateLimiter.checkAndRecord(key))
        if (limited) {
            call.respond(HttpStatusCode.TooManyRequests, "Zu viele Anfragen -- bitte später erneut versuchen.")
            return@post
        }

        val outcome =
            transaction {
                // Visibility is read again inside the exporting transaction: a revoked officer grant takes effect at once.
                val visibilityNow = current.memberVisibility()
                if (visibilityNow != visibility) return@transaction null
                val rows =
                    selectMemberExportRows(
                        current = current,
                        visibility = visibilityNow,
                        query = parsed,
                        sort = request.query.sort,
                        votingPolicy = votingPolicy,
                        limit = maxRows + 1,
                    )
                if (rows.size > maxRows) return@transaction MemberExportOutcome.TooMany
                val bytes = MemberExportCsv.render(rows = rows, columns = request.columns, headerLabels = request.headerLabels)
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.MEMBER_EXPORT,
                    entityId = Uuid.random(),
                    action = AuditAction.CREATE,
                    after =
                        buildJsonObject {
                            put("rowCount", rows.size)
                            putJsonArray("columns") { request.columns.forEach { add(it.name) } }
                            put("address", request.includeAddress)
                            put("chapterScoped", visibilityNow is MemberVisibility.Chapter)
                            putJsonArray("statusFilter") { parsed.statuses.sorted().forEach { add(it.name) } }
                            put("hasSearch", parsed.searchTerm != null)
                            put("chapterFilter", parsed.chapterId != null || parsed.unassignedOnly)
                        }.toString(),
                )
                MemberExportOutcome.Ready(
                    bytes = bytes,
                    rowCount = rows.size,
                    dateStamp = OrganizationTimeZone.dateOf(DbClock.nowLocalDateTime()).toString(),
                )
            }
        when (outcome) {
            null -> call.respond(HttpStatusCode.Forbidden, "Kein Zugriff.")
            MemberExportOutcome.TooMany -> call.respond(HttpStatusCode.Conflict, "Zu viele Einträge für einen Export.")
            is MemberExportOutcome.Ready -> {
                logger.info { "member export by member ${current.memberId}: ${outcome.rowCount} rows" }
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"mitglieder-${outcome.dateStamp}.csv\"")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytes(bytes = outcome.bytes, contentType = ContentType.Text.CSV.withCharset(Charsets.UTF_8))
            }
        }
    }
}

/** `null` = refuse with 400. Never tells which part was wrong. */
private fun validated(
    request: MemberExportRequestDto,
    current: CurrentMember,
    visibility: MemberVisibility,
): ParsedMemberAdminQuery? {
    val chapterScoped = visibility is MemberVisibility.Chapter
    val columns = request.columns
    val allowed = MemberExportColumns.allowed(privileged = current.isPrivileged, chapterScoped = chapterScoped)
    if (columns.isEmpty() || columns.size != columns.toSet().size || columns.any { it !in allowed }) return null
    if (request.includeAddress != columns.any { it in MemberExportColumns.ADDRESS }) return null
    val labelsValid =
        request.headerLabels.values.all { label ->
            label.length <= MemberExportColumns.MAX_HEADER_LABEL_CHARS && label.none { it.isISOControl() }
        }
    if (!labelsValid) return null
    val parsed =
        try {
            parseMemberAdminQuery(request.query)
        } catch (e: BadRequestException) {
            return null
        }
    if (parsed.country != null && !current.isPrivileged) return null
    return parsed
}
