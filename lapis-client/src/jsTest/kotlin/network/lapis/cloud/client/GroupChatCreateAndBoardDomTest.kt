package network.lapis.cloud.client

import io.kvision.panel.vPanel
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupEscalatedReportDto
import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportDto
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.GroupChatOwnedLimitException
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val at = LocalDateTime(2026, 12, 1, 8, 0)

private fun session(
    baseRole: AccountRole? = AccountRole.MEMBER,
    groupChats: Boolean = true,
) = SessionInfoDto(
    memberId = "member-1",
    displayName = "Dana Keller",
    role = AccountRole.MEMBER,
    status = MemberStatus.ACTIVE,
    expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
    groupChatEnabled = groupChats,
    baseRole = baseRole,
)

private class CreateRpc : GroupChatRpc by NoGroupChatRpcForList {
    val names = mutableListOf<String>()
    var refuse = false

    override suspend fun createGroup(name: String): ChatGroupSummaryDto {
        names += name
        if (refuse) throw GroupChatOwnedLimitException()
        return ChatGroupSummaryDto("g-new", name, ChatGroupRole.OWNER, 1, 0, at, false)
    }
}

private class ReportsRpc(
    var open: List<ChatGroupEscalatedReportDto>,
) : GroupChatRpc by NoGroupChatRpcForList {
    val resolved = mutableListOf<String>()
    val groupResolved = mutableListOf<Pair<String, String>>()

    override suspend fun listEscalatedGroupReports() = open

    override suspend fun resolveEscalatedGroupReport(reportId: String) {
        resolved += reportId
        open = open.filterNot { it.id == reportId }
    }

    override suspend fun resolveGroupReport(
        groupId: String,
        reportId: String,
    ) {
        groupResolved += groupId to reportId
    }
}

/** V1.9.382 -- the create form, the organization switch, the board report section and the leadership report panel. */
class GroupChatCreateAndBoardDomTest {
    private fun create(
        id: String,
        rpc: CreateRpc,
        onCreated: (ChatGroupSummaryDto) -> Unit = {},
        onCancel: () -> Unit = {},
        block: suspend (() -> HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            mountedForm(id) { root, element ->
                root.vPanel { groupChatCreateForm(rpc, onCreated, onCancel) }
                block(element)
            }
        }

    @Test
    fun theCreateForm_sendsTheTypedName_andHandsOverTheNewGroup(): Promise<Unit> {
        val rpc = CreateRpc()
        var created: ChatGroupSummaryDto? = null
        return create("gc-ok", rpc, onCreated = { created = it }) { el ->
            el().typeInto("Name des Gruppenchats", "  Vorstand  ")
            el().buttonNamed("Anlegen").click()
            awaitUntil("created") { created != null }
            assertEquals(listOf("Vorstand"), rpc.names)
            assertEquals("g-new", created?.id)
        }
    }

    @Test
    fun theCreateForm_withoutAName_makesNoCall(): Promise<Unit> {
        val rpc = CreateRpc()
        var created = false
        return create("gc-empty", rpc, onCreated = { created = true }) { el ->
            el().buttonNamed("Anlegen").click()
            awaitAppScopeIdle("the click is handled")
            delay(150)
            assertTrue(rpc.names.isEmpty(), "an empty name is not sent")
            assertFalse(created)
        }
    }

    @Test
    fun theCreateForm_answersTheOwnedLimit_withOneSentence_andCancelLeaves(): Promise<Unit> {
        val rpc = CreateRpc().also { it.refuse = true }
        var cancelled = 0
        var created = false
        return create("gc-limit", rpc, onCreated = { created = true }, onCancel = { cancelled++ }) { el ->
            el().typeInto("Name des Gruppenchats", "Noch eine")
            el().buttonNamed("Anlegen").click()
            awaitUntil("refusal") { el().textContent.orEmpty().contains("Sie leiten bereits so viele Gruppenchats, wie möglich sind.") }
            assertFalse(created)
            el().buttonNamed("Abbrechen").click()
            assertEquals(1, cancelled)
        }
    }

    private fun withSwitch(
        id: String,
        initial: Boolean,
        save: suspend (Boolean) -> Boolean,
        toasts: MutableList<String>,
        changed: () -> Unit = {},
        block: suspend (() -> HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            mountedForm(id) { root, element ->
                root.vPanel {
                    renderOrganizationGroupChatSwitch(
                        panel = this,
                        onChanged = changed,
                        initial = { initial },
                        save = save,
                        toastSuccess = { toasts += it },
                    )
                }
                block(element)
            }
        }

    private fun HTMLElement.switch(): HTMLElement = allOf("[role=switch]").single()

    @Test
    fun theOrganizationSwitch_turnsOnWithoutAsking_andSaves(): Promise<Unit> {
        val saved = mutableListOf<Boolean>()
        val toasts = mutableListOf<String>()
        var changed = 0
        return withSwitch("gs-on", initial = false, save = {
            saved += it
            it
        }, toasts = toasts, changed = { changed++ }) { el ->
            awaitUntil("switch") { el().allOf("[role=switch]").isNotEmpty() }
            assertEquals("false", el().switch().getAttribute("aria-checked"))
            el().switch().click()
            awaitUntil("saved") { saved.isNotEmpty() }
            assertEquals(listOf(true), saved)
            awaitUntil("on") { el().switch().getAttribute("aria-checked") == "true" }
            assertEquals(listOf("Gruppenchats sind erlaubt."), toasts)
            assertEquals(1, changed)
        }
    }

    @Test
    fun theOrganizationSwitch_asksBeforeSwitchingOff_andCancelSavesNothing(): Promise<Unit> {
        val saved = mutableListOf<Boolean>()
        val toasts = mutableListOf<String>()
        return withSwitch("gs-off", initial = true, save = {
            saved += it
            it
        }, toasts = toasts) { el ->
            awaitUntil("switch") { el().allOf("[role=switch]").isNotEmpty() }
            el().switch().click()
            awaitUntil("question") { el().textContent.orEmpty().contains("Die Gruppenchats werden für alle ausgeblendet.") }
            assertTrue(saved.isEmpty(), "nothing is saved before the confirmation")
            el().buttonNamed("Abbrechen").click()
            assertTrue(!el().textContent.orEmpty().contains("Fortfahren?"))
            assertTrue(saved.isEmpty())
            assertEquals("true", el().switch().getAttribute("aria-checked"))
            el().switch().click()
            awaitUntil("question again") { el().textContent.orEmpty().contains("Fortfahren?") }
            el().buttonNamed("Ausschalten").click()
            awaitUntil("saved") { saved.isNotEmpty() }
            assertEquals(listOf(false), saved)
            awaitUntil("off") { el().switch().getAttribute("aria-checked") == "false" }
            assertEquals(listOf("Gruppenchats sind ausgeschaltet."), toasts)
        }
    }

    @Test
    fun theBoardReportSection_isVisibleOnlyForTheBoard_andWithTheSwitchOn() {
        AppState.setSession(session(baseRole = AccountRole.BOARD))
        assertTrue(groupChatBoardReportsVisible())
        AppState.setSession(session(baseRole = AccountRole.MEMBER))
        assertFalse(groupChatBoardReportsVisible())
        AppState.setSession(session(baseRole = AccountRole.TREASURER))
        assertFalse(groupChatBoardReportsVisible())
        AppState.setSession(session(baseRole = AccountRole.BOARD, groupChats = false))
        assertFalse(groupChatBoardReportsVisible())
    }

    private val escalated =
        ChatGroupEscalatedReportDto(
            "r1",
            ChatGroupReportReason.SPAM,
            at,
            "Ole Voss",
            "Kaufen Sie jetzt",
            ChatGroupMessageVisibility.VISIBLE,
        )

    @Test
    fun theBoardReportSection_listsTheReports_andClosesOneWithTheCloseButton(): Promise<Unit> {
        val rpc = ReportsRpc(listOf(escalated))
        return formTest {
            AppState.setSession(session(baseRole = AccountRole.BOARD))
            mountedForm("gb-list") { root, el ->
                root.vPanel { groupChatBoardReportsSection(rpc) }
                awaitUntil("listed") { el().textContent.orEmpty().contains("Kaufen Sie jetzt") }
                assertTrue(el().textContent.orEmpty().contains("Ole Voss"))
                el().buttonNamed("Meldung schließen").click()
                awaitUntil("resolved") { rpc.resolved.isNotEmpty() }
                assertEquals(listOf("r1"), rpc.resolved)
                awaitUntil("empty") { el().textContent.orEmpty().contains("Keine offenen Meldungen.") }
            }
        }
    }

    @Test
    fun theLeadershipReportPanel_closesAReport_butOffersNoCloseOnAnEscalatedOne(): Promise<Unit> {
        val rpc = ReportsRpc(emptyList())
        val own =
            ChatGroupReportDto(
                "r-own",
                "m1",
                ChatGroupReportReason.SPAM,
                at,
                "Ole Voss",
                "Eigener Fall",
                ChatGroupMessageVisibility.VISIBLE,
            )
        val up =
            ChatGroupReportDto(
                "r-up",
                "m2",
                ChatGroupReportReason.SPAM,
                at,
                "Eva Lind",
                "Beim Vorstand",
                ChatGroupMessageVisibility.VISIBLE,
                escalated = true,
            )
        var changed = 0
        return formTest {
            AppState.setSession(session())
            mountedForm("gb-panel") { root, el ->
                root.vPanel { groupReportsPanel("g1", listOf(own, up), rpc) { changed++ } }
                assertEquals(
                    1,
                    el().allOf("button").count { it.textContent?.trim() == "Meldung schließen" },
                    "only the own report can be closed",
                )
                assertTrue(el().textContent.orEmpty().contains("Beim Vorstand"))
                el().buttonNamed("Meldung schließen").click()
                awaitUntil("resolved") { rpc.groupResolved.isNotEmpty() }
                assertEquals(listOf("g1" to "r-own"), rpc.groupResolved)
                awaitUntil("changed") { changed > 0 }
            }
        }
    }
}
