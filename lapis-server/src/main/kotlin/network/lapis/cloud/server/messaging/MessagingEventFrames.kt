package network.lapis.cloud.server.messaging

/**
 * V1.9.382 -- the ONLY things the live signal ever writes. The frames carry no payload: no id, no name, no text, no count. The client reacts to
 * a signal by asking over the normal (authorised) RPC. A tripwire test pins that the route and the stream loop use nothing but these constants.
 *
 * Both events carry a `data:` line: an SSE event without one is silently dropped by `EventSource` and would never reach the client.
 */
internal object MessagingEventFrames {
    const val EVENT_CHANGED = "changed"
    const val EVENT_PING = "ping"
    const val DATA = "{}"
    const val RETRY_MS = 10_000L
}
