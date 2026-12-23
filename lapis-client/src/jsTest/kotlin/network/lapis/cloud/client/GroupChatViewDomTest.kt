package network.lapis.cloud.client

import io.kvision.panel.vPanel
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupDetailDto
import network.lapis.cloud.shared.domain.ChatGroupMemberDto
import network.lapis.cloud.shared.domain.ChatGroupMessageDto
import network.lapis.cloud.shared.domain.ChatGroupMessageKind
import network.lapis.cloud.shared.domain.ChatGroupMessagePageDto
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import org.w3c.dom.HTMLTextAreaElement
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class ViewStream : MessagingEventStream {
    override var isClosed = false

    override fun close() {
        isClosed = true
    }
}

private class ViewFactory : MessagingEventStreamFactory {
    var signal: () -> Unit = {}

    override fun open(
        url: String,
        onSignal: () -> Unit,
        onPing: () -> Unit,
        onError: () -> Unit,
    ): MessagingEventStream {
        signal = onSignal
        return ViewStream()
    }
}

/** Runs due tasks only when the test says so. */
private class ViewScheduler : MessagingScheduler {
    private val tasks = linkedMapOf<Int, () -> Unit>()
    private var next = 1

    override fun after(
        ms: Int,
        action: () -> Unit,
    ): Int = next++.also { tasks[it] = action }

    override fun every(
        ms: Int,
        action: () -> Unit,
    ): Int = after(ms, action)

    override fun cancel(handle: Int) {
        tasks.remove(handle)
    }

    /** Fires the task scheduled last: after a signal that is the debounce (the watchdog is re-armed first). */
    fun fireLast() {
        val id = tasks.keys.last()
        tasks.remove(id)?.invoke()
    }
}

private fun msg(
    id: String,
    body: String,
    minute: Int,
    mine: Boolean = false,
) = ChatGroupMessageDto(
    mine = mine,
    id = id,
    kind = ChatGroupMessageKind.TEXT,
    senderId = "m2",
    senderDisplayName = "Ole Voss",
    body = body,
    sentAt = LocalDateTime(2026, 12, 1, 9, minute),
)

private class FakeViewRpc(
    var messages: List<ChatGroupMessageDto>,
) : GroupChatRpc by NoGroupChatRpcForList {
    var available = true
    var markReads = 0
    var role = ChatGroupRole.MEMBER
    var olderPage: ChatGroupMessagePageDto? = null
    var olderRequests = 0
    var retractRefused = false
    val reports = mutableListOf<Pair<String, ChatGroupReportReason>>()
    val hidden = mutableListOf<String>()
    val retracted = mutableListOf<String>()

    override suspend fun getGroup(groupId: String): ChatGroupDetailDto {
        if (!available) throw GroupChatUnavailableException()
        return ChatGroupDetailDto(
            id = groupId,
            name = "Vorstand",
            myRole = role,
            createdAt = LocalDateTime(2026, 12, 1, 8, 0),
            muted = false,
            members = listOf(ChatGroupMemberDto("member-1", "Dana Keller", ChatGroupRole.MEMBER, LocalDateTime(2026, 12, 1, 8, 0))),
        )
    }

    override suspend fun listGroupMessages(
        groupId: String,
        beforeSentAt: LocalDateTime?,
        beforeId: String?,
        limit: Int,
    ): ChatGroupMessagePageDto {
        if (!available) throw GroupChatUnavailableException()
        if (beforeId != null) {
            olderRequests++
            return checkNotNull(olderPage)
        }
        return ChatGroupMessagePageDto(
            items = messages.reversed(),
            nextBeforeSentAt = olderPage?.let { messages.first().sentAt },
            nextBeforeId = olderPage?.let { messages.first().id },
        )
    }

    override suspend fun reportGroupMessage(
        groupId: String,
        messageId: String,
        reason: ChatGroupReportReason,
    ) {
        reports += messageId to reason
    }

    override suspend fun hideGroupMessage(
        groupId: String,
        messageId: String,
    ) {
        hidden += messageId
    }

    override suspend fun retractOwnGroupMessage(
        groupId: String,
        messageId: String,
    ) {
        if (retractRefused) throw GroupChatUnavailableException()
        retracted += messageId
    }

    override suspend fun listGroupReports(groupId: String) = emptyList<network.lapis.cloud.shared.domain.ChatGroupReportDto>()

    override suspend fun listGroupPendingInvitations(groupId: String) =
        emptyList<network.lapis.cloud.shared.domain.ChatGroupInvitationDto>()

    override suspend fun markGroupRead(
        groupId: String,
        upToMessageId: String,
    ): Int {
        markReads++
        return 0
    }
}

/** V1.9.382 -- the group chat view: live merge, new-message button, read pointer, unavailable state, and the composer surviving a reload. */
class GroupChatViewDomTest {
    private val factory = ViewFactory()
    private val scheduler = ViewScheduler()

    @AfterTest
    fun reset() {
        UnreadMessages.resetForTest()
        MessagingEvents.resetForTest()
    }

    private fun withView(
        id: String,
        rpc: FakeViewRpc,
        atEnd: Boolean = true,
        visible: Boolean = true,
        block: suspend (() -> org.w3c.dom.HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(
                SessionInfoDto(
                    memberId = "member-1",
                    displayName = "Dana Keller",
                    role = AccountRole.MEMBER,
                    status = MemberStatus.ACTIVE,
                    expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
                    groupChatEnabled = true,
                ),
            )
            UnreadMessages.rpc = UnreadCountRpc { 0 }
            MessagingEvents.resetForTest()
            MessagingEvents.streamFactory = factory
            MessagingEvents.scheduler = scheduler
            MessagingEvents.start()
            mountedForm(id) { root, element ->
                root.vPanel { groupChatView("g1", rpc, onBack = {}, isAtEnd = { atEnd }, isTabVisible = { visible }) }
                block(element)
            }
        }

    private fun liveSignal() {
        factory.signal()
        scheduler.fireLast()
    }

    @Test
    fun aLiveSignal_mergesNewMessages_andKeepsTheTypedText(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-keep", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            val field = el().allOf("textarea").single() as HTMLTextAreaElement
            field.value = "halb getippt"
            rpc.messages = listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2))
            liveSignal()
            awaitUntil("merged") { el().textContent.orEmpty().contains("Zweite") }
            assertEquals("halb getippt", (el().allOf("textarea").single() as HTMLTextAreaElement).value)
            assertTrue(el().allOf("textarea").single() === field, "the composer is the same element, not a rebuilt one")
        }
    }

    @Test
    fun notAtTheEnd_showsTheNewMessagesButton_andDoesNotMarkRead(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-pending", rpc, atEnd = false) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            rpc.messages = listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2))
            liveSignal()
            awaitUntil("button") { el().textContent.orEmpty().contains("1 neue Nachricht") }
            assertEquals(0, rpc.markReads)
        }
    }

    @Test
    fun atTheEndInAVisibleTab_marksRead(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-read", rpc) { el ->
            awaitUntil("marked") { rpc.markReads > 0 }
        }
    }

    @Test
    fun aHiddenTab_doesNotMarkRead(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-hidden", rpc, visible = false) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            assertEquals(0, rpc.markReads)
        }
    }

    @Test
    fun afterRemoval_theViewSaysUnavailable(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-gone", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            rpc.available = false
            liveSignal()
            awaitUntil("unavailable") { el().textContent.orEmpty().contains("Dieser Gruppenchat ist nicht verfügbar.") }
            assertEquals(0, el().allOf("textarea").size)
        }
    }

    private val moreButton = "Aktionen für diese Nachricht"

    @Test
    fun anOpenActionPanel_survivesALiveSignal(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-panel", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            val toggle = el().iconButtonNamed(moreButton)
            toggle.click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Melden" } }
            el().buttonNamed("Melden").click()
            awaitUntil("reasons") { el().textContent.orEmpty().contains("Grund der Meldung") }
            rpc.messages = listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2))
            liveSignal()
            awaitAppScopeIdle("the live reload is done")
            assertTrue(el().textContent.orEmpty().contains("Grund der Meldung"), "the open reason choice is still there")
            assertTrue(el().iconButtonNamed(moreButton) === toggle, "the row of the message was not rebuilt")
            assertEquals("true", toggle.getAttribute("aria-expanded"))
        }
    }

    @Test
    fun afterAReport_theConfirmationStays_butALiveSignalStillShowsNewMessages(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-after-report", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            el().iconButtonNamed(moreButton).click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Melden" } }
            el().buttonNamed("Melden").click()
            awaitUntil("reasons") { el().allOf("button").any { it.textContent?.trim() == "Spam" } }
            el().buttonNamed("Spam").click()
            el().buttonNamed("Meldung senden").click()
            awaitUntil("confirmation") { el().textContent.orEmpty().contains("Die Nachricht wurde gemeldet.") }
            rpc.messages = listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2))
            liveSignal()
            awaitUntil("the new message is drawn") { el().textContent.orEmpty().contains("Zweite") }
            assertTrue(el().textContent.orEmpty().contains("Die Nachricht wurde gemeldet."), "the confirmation of the report is kept")
        }
    }

    @Test
    fun anOpenPanel_hidesNothingForGood_theLogCatchesUpWhenItCloses_andNoHiddenMessageIsMarkedRead(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-catchup", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            awaitUntil("marked") { rpc.markReads > 0 }
            val before = rpc.markReads
            el().iconButtonNamed(moreButton).click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Melden" } }
            rpc.messages = listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2))
            liveSignal()
            awaitAppScopeIdle("the live reload is done")
            assertTrue(!el().textContent.orEmpty().contains("Zweite"), "the open panel is not torn down")
            assertEquals(before, rpc.markReads, "a message that is not on the screen is not marked read")
            el().iconButtonNamed(moreButton).click()
            awaitUntil("caught up") { el().textContent.orEmpty().contains("Zweite") }
            awaitUntil("now read") { rpc.markReads > before }
        }
    }

    @Test
    fun withTwoOpenPanels_closingOneDoesNotTearDownTheReportOfTheOther(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2)))
        return withView("gv-two-panels", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Zweite") }

            fun toggles() = el().allOf("button").filter { it.getAttribute("aria-label") == moreButton }
            toggles()[0].click()
            toggles()[1].click()
            awaitUntil("both open") { toggles().all { it.getAttribute("aria-expanded") == "true" } }
            el().allOf("button").last { it.textContent?.trim() == "Melden" }.click()
            awaitUntil("reasons") { el().allOf("button").any { it.textContent?.trim() == "Spam" } }
            el().buttonNamed("Spam").click()
            rpc.messages = listOf(msg("a", "Erste", 1), msg("b", "Zweite", 2), msg("c", "Dritte", 3))
            liveSignal()
            awaitAppScopeIdle("the live reload is done")
            assertTrue(!el().textContent.orEmpty().contains("Dritte"), "open panels keep the log as it is")
            toggles()[0].click()
            awaitUntil("first closed") { toggles()[0].getAttribute("aria-expanded") == "false" }
            awaitAppScopeIdle("the catch-up had its chance")
            assertTrue(!el().textContent.orEmpty().contains("Dritte"), "another panel is still open: no rebuild yet")
            assertTrue(el().textContent.orEmpty().contains("Grund der Meldung"), "the half-filled report is still there")
            assertEquals("true", toggles()[1].getAttribute("aria-expanded"))
            assertTrue(!el().buttonNamed("Meldung senden").hasAttribute("disabled"), "the chosen reason is kept")
            toggles()[1].click()
            awaitUntil("caught up") { el().textContent.orEmpty().contains("Dritte") }
        }
    }

    @Test
    fun reportingAMessage_sendsTheChosenReason_andConfirmsWithoutNamingARecipient(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-report", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            el().iconButtonNamed(moreButton).click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Melden" } }
            el().buttonNamed("Melden").click()
            awaitUntil("reasons") { el().allOf("button").any { it.textContent?.trim() == "Spam" } }
            assertTrue(el().buttonNamed("Meldung senden").hasAttribute("disabled"), "no reason chosen yet")
            el().buttonNamed("Spam").click()
            el().buttonNamed("Meldung senden").click()
            awaitUntil("reported") { rpc.reports.isNotEmpty() }
            assertEquals(listOf("a" to ChatGroupReportReason.SPAM), rpc.reports)
            awaitUntil("confirmation") { el().textContent.orEmpty().contains("Die Nachricht wurde gemeldet.") }
        }
    }

    @Test
    fun retractingOwnMessage_refusedByTheServer_showsTheOneFixedSentence(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Meine", 1, mine = true)))
        rpc.retractRefused = true
        return withView("gv-retract", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Meine") }
            el().iconButtonNamed(moreButton).click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Zurückziehen" } }
            el().buttonNamed("Zurückziehen").click()
            awaitUntil("confirm") { el().textContent.orEmpty().contains("Möchten Sie diese Nachricht zurückziehen?") }
            el().buttonNamed("Zurückziehen").click()
            awaitUntil("frozen sentence") { el().textContent.orEmpty().contains(groupFrozenText()) }
            assertTrue(rpc.retracted.isEmpty())
        }
    }

    @Test
    fun hiding_isNotOfferedToAPlainMember(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1)))
        return withView("gv-hide-member", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            el().iconButtonNamed(moreButton).click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Melden" } }
            assertTrue(el().allOf("button").none { it.textContent?.trim() == "Ausblenden" })
        }
    }

    @Test
    fun hiding_asTheLeadership_confirmsAndCallsTheServer(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("a", "Erste", 1))).also { it.role = ChatGroupRole.MODERATOR }
        return withView("gv-hide-leader", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Erste") }
            el().iconButtonNamed(moreButton).click()
            awaitUntil("row open") { el().allOf("button").any { it.textContent?.trim() == "Ausblenden" } }
            el().buttonNamed("Ausblenden").click()
            awaitUntil("confirm") { el().textContent.orEmpty().contains("für alle ausblenden") }
            el().buttonNamed("Ausblenden").click()
            awaitUntil("hidden") { rpc.hidden.isNotEmpty() }
            assertEquals(listOf("a"), rpc.hidden)
        }
    }

    @Test
    fun olderMessages_areLoadedWithTheCursor_andPrepended(): Promise<Unit> {
        val rpc = FakeViewRpc(listOf(msg("b", "Neuere", 5)))
        rpc.olderPage = ChatGroupMessagePageDto(items = listOf(msg("a", "Aeltere", 1)))
        return withView("gv-older", rpc) { el ->
            awaitUntil("first page") { el().textContent.orEmpty().contains("Neuere") }
            el().buttonNamed("Ältere Nachrichten laden").click()
            awaitUntil("older page") { el().textContent.orEmpty().contains("Aeltere") }
            assertEquals(1, rpc.olderRequests)
            val text = el().textContent.orEmpty()
            assertTrue(text.indexOf("Aeltere") < text.indexOf("Neuere"), "older messages come first")
            assertEquals(0, el().allOf("button").count { it.textContent?.trim() == "Ältere Nachrichten laden" }, "no further page")
        }
    }
}
