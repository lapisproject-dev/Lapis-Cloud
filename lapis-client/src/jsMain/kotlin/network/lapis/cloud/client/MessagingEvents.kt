package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.EventSource
import org.w3c.dom.EventSourceInit

/** The one address of the live signal; a tripwire pins that it is this fixed string (no id, no name, no query). */
internal const val MESSAGING_EVENTS_URL = "/api/messaging/events"

/** Signals within this window are collapsed into one reload. */
internal const val MESSAGING_DEBOUNCE_MS = 500

/** No frame (not even the 25 s ping) for this long: the stream is considered dead. */
internal const val MESSAGING_WATCHDOG_MS = 60_000

/** The fallback poll, only while the tab is visible. */
internal const val MESSAGING_POLL_MS = 60_000

/** What the client needs from an `EventSource` -- an interface so Karma tests can drive it without a server. */
internal interface MessagingEventStream {
    /** `true` once the browser gave up (a 401/404/429 answer or [close]); it does not reconnect on its own then. */
    val isClosed: Boolean

    fun close()
}

internal fun interface MessagingEventStreamFactory {
    fun open(
        url: String,
        onSignal: () -> Unit,
        onPing: () -> Unit,
        onError: () -> Unit,
    ): MessagingEventStream
}

internal object BrowserMessagingEventStreamFactory : MessagingEventStreamFactory {
    override fun open(
        url: String,
        onSignal: () -> Unit,
        onPing: () -> Unit,
        onError: () -> Unit,
    ): MessagingEventStream {
        val source = EventSource(url, EventSourceInit(withCredentials = false))
        source.addEventListener("changed", { onSignal() })
        source.addEventListener("ping", { onPing() })
        source.onerror = { onError() }
        return object : MessagingEventStream {
            override val isClosed: Boolean get() = source.readyState == EventSource.CLOSED

            override fun close() = source.close()
        }
    }
}

/** The only place that talks to timers of the messaging live signal. */
internal interface MessagingScheduler {
    fun after(
        ms: Int,
        action: () -> Unit,
    ): Int

    fun every(
        ms: Int,
        action: () -> Unit,
    ): Int

    fun cancel(handle: Int)
}

internal object BrowserMessagingScheduler : MessagingScheduler {
    override fun after(
        ms: Int,
        action: () -> Unit,
    ): Int = window.setTimeout(action, ms)

    override fun every(
        ms: Int,
        action: () -> Unit,
    ): Int = window.setInterval(action, ms)

    override fun cancel(handle: Int) {
        window.clearTimeout(handle)
        window.clearInterval(handle)
    }
}

/**
 * V1.9.382 -- the live signal of the Nachrichten: ONE `EventSource` per tab on [MESSAGING_EVENTS_URL] (only while the member has a session and
 * the group chats are switched on). A `changed` frame carries nothing; it only makes the screens ask again over the normal, authorised RPC:
 * after [MESSAGING_DEBOUNCE_MS] the unread counter refreshes and every registered listener runs. `ping` and `changed` both feed the watchdog.
 * Silence for [MESSAGING_WATCHDOG_MS], or an `onerror` after which the browser gave up (401/404/429, which also means "not allowed"), switches to
 * a poll every [MESSAGING_POLL_MS] -- only while the tab is visible and with the same action. Coming back to the tab tries the stream again.
 *
 * This is the ONLY file of the messaging that owns timers (the others stay timer-free; a tripwire pins both).
 */
internal object MessagingEvents {
    internal var streamFactory: MessagingEventStreamFactory = BrowserMessagingEventStreamFactory
    internal var scheduler: MessagingScheduler = BrowserMessagingScheduler
    internal var isTabVisible: () -> Boolean = { document.asDynamic().visibilityState == "visible" }

    private enum class Mode { OFF, STREAM, POLLING }

    private var mode = Mode.OFF
    private var stream: MessagingEventStream? = null
    private var debounce: Int? = null
    private var watchdog: Int? = null
    private var poll: Int? = null
    private val listeners = linkedMapOf<String, () -> Unit>()
    private var tabListenerInstalled = false

    /** How many streams were opened over the life of the page (a test seam: there must be exactly one per start). */
    internal var openedStreams = 0
        private set

    internal val isStreaming: Boolean get() = mode == Mode.STREAM
    internal val isPolling: Boolean get() = mode == Mode.POLLING

    /** Follows the session: starts the stream while the group chats are on, stops it otherwise. Idempotent. */
    fun sync(enabled: Boolean) {
        if (enabled) startNow() else stop()
    }

    /** Starts from the session in [AppState]: nothing happens without a session or while the group chats are off. */
    fun start() {
        if (AppState.session?.groupChatEnabled == true) startNow()
    }

    private fun startNow() {
        if (mode != Mode.OFF) return
        installTabReturnListenerOnce()
        openStream()
    }

    fun stop() {
        cancelAll()
        stream?.close()
        stream = null
        mode = Mode.OFF
    }

    fun register(
        key: String,
        onChanged: () -> Unit,
    ) {
        listeners[key] = onChanged
    }

    fun unregister(key: String) {
        listeners.remove(key)
    }

    private fun openStream() {
        mode = Mode.STREAM
        openedStreams++
        stream =
            streamFactory.open(
                url = MESSAGING_EVENTS_URL,
                onSignal = {
                    resetWatchdog()
                    scheduleFire()
                },
                onPing = { resetWatchdog() },
                onError = { if (stream?.isClosed == true) fallBackToPolling() },
            )
        resetWatchdog()
    }

    private fun resetWatchdog() {
        watchdog?.let(scheduler::cancel)
        watchdog = scheduler.after(MESSAGING_WATCHDOG_MS) { fallBackToPolling() }
    }

    private fun scheduleFire() {
        debounce?.let(scheduler::cancel)
        debounce =
            scheduler.after(MESSAGING_DEBOUNCE_MS) {
                debounce = null
                fire()
            }
    }

    private fun fire() {
        UnreadMessages.refresh()
        listeners.values.toList().forEach { it() }
    }

    private fun fallBackToPolling() {
        if (mode != Mode.STREAM) return
        watchdog?.let(scheduler::cancel)
        watchdog = null
        stream?.close()
        stream = null
        mode = Mode.POLLING
        poll = scheduler.every(MESSAGING_POLL_MS) { if (isTabVisible()) fire() }
    }

    private fun installTabReturnListenerOnce() {
        if (tabListenerInstalled) return
        tabListenerInstalled = true
        document.addEventListener("visibilitychange", { onTabReturn() })
    }

    /** Back in the foreground while only polling: try the stream again; the poll interval ends with that. */
    internal fun onTabReturn() {
        if (mode != Mode.POLLING || !isTabVisible()) return
        poll?.let(scheduler::cancel)
        poll = null
        openStream()
        fire()
    }

    private fun cancelAll() {
        debounce?.let(scheduler::cancel)
        watchdog?.let(scheduler::cancel)
        poll?.let(scheduler::cancel)
        debounce = null
        watchdog = null
        poll = null
    }

    internal fun resetForTest() {
        stop()
        listeners.clear()
        openedStreams = 0
        streamFactory = BrowserMessagingEventStreamFactory
        scheduler = BrowserMessagingScheduler
        isTabVisible = { document.asDynamic().visibilityState == "visible" }
    }
}
