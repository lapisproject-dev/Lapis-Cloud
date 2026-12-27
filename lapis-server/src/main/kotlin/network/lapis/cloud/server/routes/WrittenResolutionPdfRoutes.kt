package network.lapis.cloud.server.routes

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.written.writtenResolutionPdf
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.mayReadGovernance
import network.lapis.cloud.server.security.resolveCurrentMember
import kotlin.time.Duration.Companion.minutes

private val WRITTEN_PDF_RATE_LIMITER = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

/**
 * V1.9.402 -- `GET /api/written-resolutions/{id}/protocol.pdf`: the PDF of a DECIDED written resolution for members of the circle, members of
 * the committee and the board. Unknown, not allowed and still open are one and the same 404.
 */
fun Route.registerWrittenResolutionPdfRoutes(votingRightPolicy: VotingRightPolicy) {
    get("/api/written-resolutions/{id}/protocol.pdf") {
        val current =
            try {
                resolveCurrentMember(call)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
        if (!current.mayReadGovernance) {
            call.respond(HttpStatusCode.Forbidden)
            return@get
        }
        if (!WRITTEN_PDF_RATE_LIMITER.checkAndRecord("member:${current.memberId}")) {
            call.respond(HttpStatusCode.TooManyRequests)
            return@get
        }
        val bytes = writtenResolutionPdf(current = current, rawId = call.parameters["id"].orEmpty(), policy = votingRightPolicy)
        if (bytes == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "Umlaufbeschluss.pdf").toString(),
        )
        call.respondBytes(bytes, contentType = ContentType.Application.Pdf)
    }
}
