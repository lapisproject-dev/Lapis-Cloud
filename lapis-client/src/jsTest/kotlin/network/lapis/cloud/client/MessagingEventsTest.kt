package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeMessagingStream : MessagingEventStream {
    override var isClosed = false

    override fun close() {
        isClosed = true
    }
}

private class FakeMessagingFactory : MessagingEventStreamFactory {
    val streams = mutableListOf<FakeMessagingStream>()
    val urls = mutableListOf<String>()
    var signal: () -> Unit = {}
    var ping: () -> Unit = {}
    var error: () -> Unit = {}

    override fun open(
        url: String,
        onSignal: () -> Unit,
        onPing: () -> Unit,
        onError: () -> Unit,
    ): MessagingEventStream {
        urls += url
        signal = onSignal
        ping = onPing
        error = onError
        return FakeMessagingStream().also { streams += it }
    }
}

/** A scheduler the test drives by hand: nothing runs until [advance]. */
private class FakeMessagingScheduler : MessagingScheduler {
    private class Task(
        val id: Int,
        var due: Int,
        val period: Int?,
        val action: () -> Unit,
    )

    private val tasks = mutableListOf<Task>()
    private var nextId = 1
    var now = 0

    val pending: Int get() = tasks.size

    override fun after(
        ms: Int,
        action: () -> Unit,
    ): Int = Task(nextId++, now + ms, null, action).also { tasks += it }.id

    override fun every(
        ms: Int,
        action: () -> Unit,
    ): Int = Task(nextId++, now + ms, ms, action).also { tasks += it }.id

    override fun cancel(handle: Int) {
        tasks.removeAll { it.id == handle }
    }

    fun advance(ms: Int) {
        val end = now + ms
        while (true) {
            val next = tasks.filter { it.due <= end }.minByOrNull { it.due } ?: break
            now = next.due
            if (next.period == null) tasks.remove(next) else next.due += next.period
            next.action()
        }
        now = end
    }
}

/** V1.9.382 -- the live signal client: one stream, debounce, watchdog, visible-tab poll. No server, no real timers. */
class MessagingEventsTest {
    private val factory = FakeMessagingFactory()
    private val scheduler = FakeMessagingScheduler()
    private var fired = 0
    private var visible = true

    @BeforeTest
    fun setUp() {
        MessagingEvents.resetForTest()
        MessagingEvents.streamFactory = factory
        MessagingEvents.scheduler = scheduler
        MessagingEvents.isTabVisible = { visible }
        UnreadMessages.rpc = UnreadCountRpc { 0 }
        MessagingEvents.register("t") { fired++ }
        session(enabled = true)
    }

    @AfterTest
    fun tearDown() {
        MessagingEvents.resetForTest()
        UnreadMessages.resetForTest()
    }

    private fun session(enabled: Boolean) =
        AppState.setSession(
            SessionInfoDto(
                memberId = "member-1",
                displayName = "Dana Keller",
                role = AccountRole.MEMBER,
                status = MemberStatus.ACTIVE,
                expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
                groupChatEnabled = enabled,
            ),
        )

    @Test
    fun start_opensExactlyOneStreamOnTheFixedAddress_andIsIdempotent() {
        MessagingEvents.start()
        MessagingEvents.start()
        MessagingEvents.sync(true)
        assertEquals(1, factory.streams.size)
        assertEquals(listOf("/api/messaging/events"), factory.urls)
        assertTrue(MessagingEvents.isStreaming)
    }

    @Test
    fun start_doesNothingWhileTheGroupChatsAreOff() {
        session(enabled = false)
        MessagingEvents.start()
        assertEquals(0, factory.streams.size)
        MessagingEvents.sync(false)
        assertFalse(MessagingEvents.isStreaming)
    }

    @Test
    fun signals_areDebouncedIntoOneReload() {
        MessagingEvents.start()
        factory.signal()
        scheduler.advance(200)
        factory.signal()
        factory.signal()
        scheduler.advance(499)
        assertEquals(0, fired, "still inside the window")
        scheduler.advance(2)
        assertEquals(1, fired, "one reload for the whole burst")
    }

    @Test
    fun ping_keepsTheWatchdogQuiet_silenceFallsBackToPolling() {
        MessagingEvents.start()
        repeat(5) {
            scheduler.advance(MESSAGING_WATCHDOG_MS - 1_000)
            factory.ping()
        }
        assertTrue(MessagingEvents.isStreaming, "pings keep the stream")
        scheduler.advance(MESSAGING_WATCHDOG_MS + 1)
        assertTrue(MessagingEvents.isPolling)
        assertTrue(factory.streams.single().isClosed)
    }

    @Test
    fun polling_runsOnlyWhileTheTabIsVisible() {
        MessagingEvents.start()
        scheduler.advance(MESSAGING_WATCHDOG_MS + 1)
        assertTrue(MessagingEvents.isPolling)
        scheduler.advance(MESSAGING_POLL_MS)
        assertEquals(1, fired)
        visible = false
        scheduler.advance(MESSAGING_POLL_MS * 3)
        assertEquals(1, fired, "a hidden tab does not poll")
    }

    @Test
    fun aClosedStreamAfterAnError_fallsBackToPolling_aRetryingOneStays() {
        MessagingEvents.start()
        factory.error()
        assertTrue(MessagingEvents.isStreaming, "the browser is still reconnecting")
        factory.streams.single().isClosed = true
        factory.error()
        assertTrue(MessagingEvents.isPolling)
    }

    @Test
    fun comingBackToTheTab_triesTheStreamAgain_andStopCancelsEverything() {
        MessagingEvents.start()
        scheduler.advance(MESSAGING_WATCHDOG_MS + 1)
        assertTrue(MessagingEvents.isPolling)
        MessagingEvents.onTabReturn()
        assertEquals(2, factory.streams.size)
        assertTrue(MessagingEvents.isStreaming)
        MessagingEvents.stop()
        assertEquals(0, scheduler.pending, "no timer survives a stop")
        assertTrue(factory.streams.last().isClosed)
        assertFalse(MessagingEvents.isStreaming || MessagingEvents.isPolling)
    }
}
