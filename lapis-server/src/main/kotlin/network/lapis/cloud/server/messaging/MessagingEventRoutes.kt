package network.lapis.cloud.server.messaging

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import network.lapis.cloud.server.groupchat.GroupChatSwitch
import network.lapis.cloud.server.security.SESSION_COOKIE_NAME
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration

/** The path of the live signal. The client uses exactly this string (a tripwire pins both). */
internal const val MESSAGING_EVENTS_PATH = "/api/messaging/events"

/**
 * V1.9.382 -- `GET /api/messaging/events`, a Server-Sent-Events stream that only says "something changed for you"; see [MessagingEventFrames].
 *
 * The checks run in a normal `get {}` BEFORE the first byte (Ktor's `sse {}` writes the 200 status before its handler runs, which would make
 * 401/404/429 impossible); the body is then written with `respondBytesWriter`, so no extra dependency is needed. Authentication: the session
 * COOKIE only (no Bearer: the mobile app does not get this stream), plus `Sec-Fetch-Site` as defence in depth next to `SameSite=Strict`.
 * The session check never writes `last_used_at` ([SessionStore.resolveReadOnlyByHash]).
 *
 * V1.9.392: the check before the first byte stays per request; the check on the heartbeat is normally done for all streams at once by
 * [revalidator], which closes streams through the hub. Only when its last successful sweep is stale does a stream check for itself.
 */
internal fun Route.registerMessagingEventRoutes(
    hub: MessagingEventHub,
    heartbeat: Duration = MESSAGING_HEARTBEAT,
    revalidator: MessagingStreamRevalidator,
) {
    get(MESSAGING_EVENTS_PATH) {
        val fetchSite = call.request.headers["Sec-Fetch-Site"]
        if (fetchSite != null && fetchSite != "same-origin" && fetchSite != "none") {
            call.respond(HttpStatusCode.Forbidden)
            return@get
        }
        val rawToken = call.request.cookies[SESSION_COOKIE_NAME]
        if (rawToken.isNullOrEmpty()) {
            call.respond(HttpStatusCode.Unauthorized)
            return@get
        }
        val tokenHash = SessionTokens.hash(rawToken)
        val (enabled, member) =
            withContext(Dispatchers.IO) {
                transaction {
                    GroupChatSwitch.load() to
                        SessionStore.resolveReadOnlyByHash(tokenHash)
                }
            }
        when {
            !enabled -> call.respond(HttpStatusCode.NotFound)
            member == null -> call.respond(HttpStatusCode.Unauthorized)
            member.status != MemberStatus.ACTIVE -> call.respond(HttpStatusCode.Forbidden)
            else ->
                when (val opened = hub.tryOpen(memberId = member.memberId, sessionTokenHash = tokenHash)) {
                    MessagingEventHub.OpenResult.PerMemberLimit -> call.respond(HttpStatusCode.TooManyRequests)
                    MessagingEventHub.OpenResult.GlobalLimit -> call.respond(HttpStatusCode.ServiceUnavailable)
                    is MessagingEventHub.OpenResult.Opened -> {
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        call.response.header("X-Accel-Buffering", "no")
                        call.suppressCompression()
                        // `respondBytesWriter` may return before the writer lambda ran (it is its own coroutine), so the stream is released by
                        // the loop itself (also when the very first write fails). A lambda that never runs is evicted by the hub.
                        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                            runMessagingStream(
                                preamble = {
                                    writeStringUtf8("retry: ${MessagingEventFrames.RETRY_MS}\n\n")
                                    flush()
                                },
                                hub = hub,
                                stream = opened.stream,
                                send = { event ->
                                    writeStringUtf8("event: $event\ndata: ${MessagingEventFrames.DATA}\n\n")
                                    flush()
                                },
                                stillAllowed = {
                                    revalidator.isFresh() ||
                                        withContext(Dispatchers.IO) {
                                            transaction {
                                                GroupChatSwitch.load() &&
                                                    SessionStore.resolveReadOnlyByHash(tokenHash)?.status == MemberStatus.ACTIVE
                                            }
                                        }
                                },
                                heartbeat = heartbeat,
                            )
                        }
                    }
                }
        }
    }
}
