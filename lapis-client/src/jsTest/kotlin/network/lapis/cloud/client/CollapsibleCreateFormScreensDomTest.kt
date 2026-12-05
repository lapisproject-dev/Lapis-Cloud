package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.BoardMembershipDto
import network.lapis.cloud.shared.domain.BoardMembershipInput
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.CommitteeInput
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberSummaryDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.domain.TransparenzregisterReportDto
import network.lapis.cloud.shared.rpc.IBoardMembershipService
import network.lapis.cloud.shared.rpc.IGovernanceService
import network.lapis.cloud.shared.rpc.IMemberService
import org.w3c.dom.HTMLElement
import org.w3c.dom.Node
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V1.9.40 -- the four pilot screens of rule R36B (Committees, Board membership, Meetings, Motions): after the load the create form is
 * collapsed, its button sits in the title row, a press opens exactly that form, and a save folds it back and reloads the list. The
 * request bodies are pinned by the existing body tests (`FormSubmitBodyPart2/3DomTest`), which call the unchanged `render...Form`
 * functions directly.
 */
class CollapsibleCreateFormScreensDomTest {
    private fun session(role: AccountRole) =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Dana Keller",
            role = role,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    private fun committee() =
        CommitteeDto(
            id = "committee-1",
            name = "Vorstand",
            type = CommitteeType.EXECUTIVE_BOARD,
            description = "",
            active = true,
            quorumPercent = 50,
            createdAt = LocalDateTime(2026, 1, 1, 0, 0),
        )

    private fun committeesJson(list: List<CommitteeDto>) = jsonOf(ListSerializer(CommitteeDto.serializer()), list)

    private fun HTMLElement.actionButtons(): List<HTMLElement> = allOf(".lapis-page-header .lapis-page-action button")

    private fun HTMLElement.hasField(label: String): Boolean =
        allOf("label").any {
            it.textContent
                .orEmpty()
                .trim()
                .removeSuffix("*")
                .trim()
                .startsWith(label)
        }

    private fun HTMLElement.shows(text: String): Boolean = textContent.orEmpty().contains(text)

    // ---- Committees ------------------------------------------------------------------------------------------------------

    @Test
    fun committees_theFormIsCollapsed_theButtonIsInTheTitleRow_andASaveFoldsItBackAndReloadsTheList(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val list = routeOf { rpcService<IGovernanceService>().listCommittees(true) }
            val create = routeOf { rpcService<IGovernanceService>().createCommittee(CommitteeInput("n", CommitteeType.OTHER, "d")) }
            val created = committee().copy(id = "committee-2", name = "Finanzausschuss")
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == list -> request.answerWith(committeesJson(listOf(committee())))
                        request.rpcRoute == create -> request.answerWith(jsonOf(CommitteeDto.serializer(), created))
                        else -> request.answerWith("[]")
                    }
                },
            ) { calls ->
                mountedForm("r36b-committees") { root, element ->
                    renderCommitteesScreen(root)
                    awaitUntil("the committee list is shown") { element().shows("Vorstand") }
                    val screen = element()
                    assertEquals(listOf("Neues Gremium"), screen.actionButtons().map { it.textContent?.trim() })
                    assertFalse(screen.hasField("Quorum in %"), "collapsed: no form fields on the page")
                    assertFalse(screen.shows("Neues Gremium anlegen"), "the old always-visible section title is gone")

                    openCreateForm(screen, "lapis-create-committee")
                    assertTrue(screen.hasField("Quorum in %"))
                    screen.typeInto("Name", "Finanzausschuss")
                    screen.buttonNamed("Gremium anlegen").click()
                    awaitUntil("createCommittee") { calls.toRoute(create).size == 1 }
                    awaitUntil("the form folded back") { screen.querySelector("[id='lapis-create-committee'] .lapis-form") == null }
                    awaitUntil("the list was reloaded") { calls.toRoute(list).size == 2 }
                    assertEquals("false", createFormButton(screen, "lapis-create-committee").getAttribute("aria-expanded"))
                }
            }
        }

    @Test
    fun committees_aMemberGetsNoButtonAndNoEmptyActionArea(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.MEMBER))
            val list = routeOf { rpcService<IGovernanceService>().listCommittees(true) }
            withFetchStub(
                respond = { request ->
                    if (request.isRpc && request.rpcRoute == list) request.answerWith("[]") else StubResponse()
                },
            ) { _ ->
                mountedForm("r36b-committees-member") { root, element ->
                    renderCommitteesScreen(root)
                    awaitUntil("the empty state is shown") { element().shows("Noch keine Gremien angelegt.") }
                    assertTrue(element().actionButtons().isEmpty())
                    assertTrue(element().allOf(".lapis-page-action").isEmpty(), "no empty action area")
                }
            }
        }

    @Test
    fun committees_theEmptyStateNamesTheButton(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val list = routeOf { rpcService<IGovernanceService>().listCommittees(true) }
            withFetchStub(
                respond = { request ->
                    if (request.isRpc && request.rpcRoute == list) request.answerWith("[]") else StubResponse()
                },
            ) { _ ->
                mountedForm("r36b-committees-empty") { root, element ->
                    renderCommitteesScreen(root)
                    awaitUntil("the empty state names the button") {
                        element().shows("Noch keine Gremien. Mit \"Neues Gremium\" legen Sie eines an.")
                    }
                }
            }
        }

    // ---- Board membership ------------------------------------------------------------------------------------------------

    @Test
    fun board_theAppointmentFormIsCollapsedBehindNeueBestellung(): Promise<Unit> =
        formTest {
            val members = routeOf { rpcService<IMemberService>().listMembers() }
            val board = routeOf { rpcService<IBoardMembershipService>().listCurrentBoard() }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == members || request.rpcRoute == board -> request.answerWith("[]")
                        else -> request.answerWith("null")
                    }
                },
            ) { _ ->
                mountedForm("r36b-board") { root, element ->
                    renderBoardMembershipScreen(root)
                    val screen = element()
                    awaitUntil("the header button is there") { screen.actionButtons().isNotEmpty() }
                    assertEquals(listOf("Neue Bestellung"), screen.actionButtons().map { it.textContent?.trim() })
                    assertFalse(screen.hasField("Rolle"), "collapsed: no appointment fields")
                    assertFalse(screen.shows("Manuelle Eintragung"), "closed: no section title")
                    assertFalse(screen.shows(MANUAL_APPOINTMENT_CAPTION), "closed: no caption")
                    assertEquals("false", createFormButton(screen, "lapis-create-board-appointment").getAttribute("aria-expanded"))
                    assertEquals(null, screen.querySelector("[id='lapis-create-board-appointment']")?.getAttribute("role"))
                    openCreateForm(screen, "lapis-create-board-appointment")
                    assertTrue(screen.hasField("Rolle"))
                    // Opening does not lose the data-less picker preselection as a "change": Escape closes without a question.
                    delay(200)
                    screen.buttonNamed("Abbrechen").click()
                    awaitUntil("closed without a question") {
                        screen.querySelector("[id='lapis-create-board-appointment'] .lapis-form") ==
                            null
                    }
                }
            }
        }

    private val boardMembers =
        listOf(
            MemberSummaryDto(id = "m1", displayName = "Amara Okafor"),
            MemberSummaryDto(id = "m2", displayName = "Kofi Mensah"),
            MemberSummaryDto(id = "m3", displayName = "Lena Berg"),
        )

    private fun seat(
        id: String,
        memberId: String,
        name: String,
        role: CommitteeRole,
    ) = BoardMembershipDto(
        id = id,
        memberId = memberId,
        memberDisplayName = name,
        committeeRole = role,
        startedAt = LocalDate(2025, 1, 1),
        endedAt = null,
    )

    private class BoardRoutes(
        val members: String,
        val board: String,
        val report: String,
        val reminders: String,
        val appoint: String,
    )

    private suspend fun boardRoutes() =
        BoardRoutes(
            members = routeOf { rpcService<IMemberService>().listMembers() },
            board = routeOf { rpcService<IBoardMembershipService>().listCurrentBoard() },
            report = routeOf { rpcService<IBoardMembershipService>().getTransparenzregisterReport() },
            reminders = routeOf { rpcService<IBoardMembershipService>().listTransparenzregisterReminders(false) },
            appoint =
                routeOf {
                    rpcService<IBoardMembershipService>().appointBoardMember(
                        BoardMembershipInput("m", CommitteeRole.MEMBER, LocalDate(2026, 1, 1)),
                    )
                },
        )

    /** The stub of the board screen; [roster] is asked on every `listCurrentBoard`, so a test can change the answer after a save. */
    private fun boardStub(
        routes: BoardRoutes,
        roster: () -> List<BoardMembershipDto>,
        appointed: BoardMembershipDto? = null,
    ): (RecordedRequest) -> StubResponse =
        { request ->
            when {
                !request.isRpc -> StubResponse()
                request.rpcRoute == routes.members ->
                    request.answerWith(jsonOf(ListSerializer(MemberSummaryDto.serializer()), boardMembers))
                request.rpcRoute == routes.board ->
                    request.answerWith(jsonOf(ListSerializer(BoardMembershipDto.serializer()), roster()))
                request.rpcRoute == routes.report ->
                    request.answerWith(
                        jsonOf(
                            TransparenzregisterReportDto.serializer(),
                            TransparenzregisterReportDto(emptyList(), emptyList(), emptyList()),
                        ),
                    )
                request.rpcRoute == routes.appoint && appointed != null ->
                    request.answerWith(jsonOf(BoardMembershipDto.serializer(), appointed))
                else -> request.answerWith("[]")
            }
        }

    private fun HTMLElement.appointmentHost(): HTMLElement =
        assertNotNull(querySelector("[id='lapis-create-board-appointment']") as? HTMLElement, "no appointment host")

    private fun HTMLElement.rosterHeading(): HTMLElement =
        assertNotNull(allOf("h2").firstOrNull { it.textContent?.trim() == "Aktueller Vorstand" }, "no roster heading")

    private fun assertFollows(
        first: Node,
        second: Node,
        message: String,
    ) = assertTrue(first.compareDocumentPosition(second).toInt() and Node.DOCUMENT_POSITION_FOLLOWING.toInt() != 0, message)

    @Test
    fun board_theFormHostStandsAboveTheRoster(): Promise<Unit> =
        formTest {
            val routes = boardRoutes()
            withFetchStub(respond = boardStub(routes, roster = { emptyList() })) { _ ->
                mountedForm("v358-board-order") { root, element ->
                    renderBoardMembershipScreen(root)
                    val screen = element()
                    awaitUntil("the screen is built") { screen.shows("Aktueller Vorstand") && screen.actionButtons().isNotEmpty() }
                    assertFollows(screen.appointmentHost(), screen.rosterHeading(), "the form host stands above the roster")
                }
            }
        }

    @Test
    fun board_openedHostShowsTitleCaptionFormInOrder(): Promise<Unit> =
        formTest {
            val routes = boardRoutes()
            withFetchStub(respond = boardStub(routes, roster = { emptyList() })) { _ ->
                mountedForm("v358-board-open") { root, element ->
                    renderBoardMembershipScreen(root)
                    val screen = element()
                    awaitUntil("the header button is there") { screen.actionButtons().isNotEmpty() }
                    val host = openCreateForm(screen, "lapis-create-board-appointment")
                    awaitUntil("the host is a labelled group") { host.getAttribute("aria-describedby") != null }
                    assertEquals("group", host.getAttribute("role"))
                    val title = assertNotNull(host.querySelector("h2") as? HTMLElement, "no title")
                    val caption =
                        assertNotNull(
                            host.querySelector("[id='${host.getAttribute("aria-describedby")}']") as? HTMLElement,
                            "aria-describedby does not resolve inside the host",
                        )
                    val form = assertNotNull(host.querySelector(".lapis-form") as? HTMLElement, "no form")
                    assertEquals("Manuelle Eintragung", title.textContent?.trim())
                    assertEquals(title.id, host.getAttribute("aria-labelledby"))
                    assertEquals(MANUAL_APPOINTMENT_CAPTION, caption.textContent?.trim())
                    assertFollows(title, caption, "title before caption")
                    assertFollows(caption, form, "caption before form")

                    screen.buttonNamed("Abbrechen").click()
                    awaitUntil("closed and unlabelled again") {
                        host.querySelector(".lapis-form") == null &&
                            host.getAttribute("role") == null &&
                            host.getAttribute("aria-labelledby") == null &&
                            host.getAttribute("aria-describedby") == null
                    }
                    assertFalse(screen.shows("Manuelle Eintragung"))
                    assertFalse(screen.shows(MANUAL_APPOINTMENT_CAPTION))
                }
            }
        }

    @Test
    fun board_openingFocusesTheFirstField(): Promise<Unit> =
        formTest {
            val routes = boardRoutes()
            withFetchStub(respond = boardStub(routes, roster = { emptyList() })) { _ ->
                mountedForm("v358-board-focus") { root, element ->
                    renderBoardMembershipScreen(root)
                    val screen = element()
                    awaitUntil("the header button is there") { screen.actionButtons().isNotEmpty() }
                    val host = openCreateForm(screen, "lapis-create-board-appointment")
                    awaitUntil("the first field holds the focus") {
                        val first =
                            host.querySelector(
                                "input:not([type=hidden]):not([disabled]), select:not([disabled]), textarea:not([disabled])",
                            )
                        first != null && document.activeElement == first
                    }
                }
            }
        }

    @Test
    fun board_aSuccessfulAppointmentRefreshesAllThreeAndReturnsFocus(): Promise<Unit> =
        formTest {
            val routes = boardRoutes()
            val appointed = seat("bm-new", "m1", "Amara Okafor", CommitteeRole.MEMBER)
            var roster = emptyList<BoardMembershipDto>()
            withFetchStub(respond = boardStub(routes, roster = { roster }, appointed = appointed)) { calls ->
                mountedForm("v358-board-save") { root, element ->
                    renderBoardMembershipScreen(root)
                    val screen = element()
                    awaitUntil("the header button is there") { screen.actionButtons().isNotEmpty() }
                    openCreateForm(screen, "lapis-create-board-appointment")
                    // comboOptionIds ends with Escape, which closes an unfilled create form: wait for the loads first, then read once.
                    awaitAppScopeIdle("the first loads are done")
                    assertEquals(3, screen.comboOptionIds("Mitglied").size)
                    assertEquals(1, calls.toRoute(routes.board).size)
                    assertEquals(1, calls.toRoute(routes.report).size)
                    assertEquals(1, calls.toRoute(routes.reminders).size)

                    roster = listOf(appointed)
                    screen.buttonNamed("Vorstandsmitglied ernennen").click()
                    awaitUntil("the form folded back") { screen.appointmentHost().querySelector(".lapis-form") == null }
                    awaitUntil("the new entry is listed") { screen.shows("Amara Okafor") }
                    awaitAppScopeIdle("the reloads are done")
                    assertEquals(1, calls.toRoute(routes.appoint).size)
                    assertEquals(2, calls.toRoute(routes.board).size)
                    assertEquals(2, calls.toRoute(routes.report).size)
                    assertEquals(2, calls.toRoute(routes.reminders).size)
                    val button = createFormButton(screen, "lapis-create-board-appointment")
                    assertEquals("false", button.getAttribute("aria-expanded"))
                    awaitUntil("the focus returned to the button") { document.activeElement == button }
                }
            }
        }

    @Test
    fun board_displacementStillAsksFirstOnTheScreen(): Promise<Unit> =
        formTest {
            val routes = boardRoutes()
            val incumbent = seat("bm-1", "m1", "Amara Okafor", CommitteeRole.CHAIR)
            withFetchStub(respond = boardStub(routes, roster = { listOf(incumbent) })) { calls ->
                mountedForm("v358-board-displace") { root, element ->
                    renderBoardMembershipScreen(root)
                    val screen = element()
                    awaitUntil("the incumbent is listed") { screen.shows("Amara Okafor") }
                    openCreateForm(screen, "lapis-create-board-appointment")
                    // comboOptionIds ends with Escape, which closes an unfilled create form: wait for the loads first, then read once.
                    awaitAppScopeIdle("the members are loaded")
                    assertEquals(3, screen.comboOptionIds("Mitglied").size)
                    screen.chooseIn("Mitglied", "m2")
                    screen.chooseIn("Rolle", "CHAIR")
                    screen.buttonNamed("Vorstandsmitglied ernennen").click()
                    awaitModalShown("the displacement question")
                    val modal = lastOpenModal()
                    assertTrue(modal.textContent.orEmpty().contains("Amara Okafor"), "the question names the incumbent")
                    assertEquals(0, calls.toRoute(routes.appoint).size, "nothing is sent before the answer")
                    modal.buttonNamed("Abbrechen").click()
                    awaitUntil("the dialog is gone") { document.querySelector(".modal.show") == null }
                    assertEquals(0, calls.toRoute(routes.appoint).size)
                }
            }
        }

    // ---- Meetings --------------------------------------------------------------------------------------------------------

    @Test
    fun meetings_aBoardMemberSeesNeueSitzung_collapsed_andTheEmptyStateNamesIt(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            val members = routeOf { rpcService<IMemberService>().listMembers() }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == committees -> request.answerWith(committeesJson(listOf(committee())))
                        request.rpcRoute == members -> request.answerWith("[]")
                        else -> request.answerWith("[]")
                    }
                },
            ) { _ ->
                mountedForm("r36b-meetings") { root, element ->
                    renderMeetingsScreen(root)
                    val screen = element()
                    awaitUntil("the button appears once the roster rights are known") { screen.actionButtons().isNotEmpty() }
                    assertEquals(listOf("Neue Sitzung"), screen.actionButtons().map { it.textContent?.trim() })
                    assertFalse(screen.hasField("Sitzungsleitung"), "collapsed: no form fields")
                    awaitUntil("the empty state names the button") {
                        screen.shows("Noch keine Sitzungen. Mit \"Neue Sitzung\" legen Sie eine an.")
                    }
                    openCreateForm(screen, "lapis-create-meeting")
                    assertTrue(screen.hasField("Sitzungsleitung"))
                    assertFalse(screen.shows("Neue Sitzung anlegen"), "the old always-visible section title is gone")
                }
            }
        }

    @Test
    fun meetings_aMemberWithoutAChairRole_getsNoButton(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.MEMBER))
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            val roster = routeOf { rpcService<IGovernanceService>().listCommitteeMembers("c", true) }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == committees -> request.answerWith(committeesJson(listOf(committee())))
                        else -> request.answerWith("[]")
                    }
                },
            ) { calls ->
                mountedForm("r36b-meetings-member") { root, element ->
                    renderMeetingsScreen(root)
                    awaitUntil("the empty state is shown") { element().shows("Noch keine Sitzungen vorhanden.") }
                    // The roster check has run (the committee's roster was asked for) and found nothing to manage.
                    awaitUntil("the roster check ran") { calls.toRoute(roster).isNotEmpty() }
                    delay(100)
                    assertTrue(element().actionButtons().isEmpty())
                    assertTrue(element().allOf(".lapis-page-action").isEmpty(), "no empty action area")
                }
            }
        }

    // ---- Motions ---------------------------------------------------------------------------------------------------------

    @Test
    fun motions_aBoardMemberSeesNeuerAntrag_collapsed_andOpeningBuildsTheSubmissionForm(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == committees -> request.answerWith(committeesJson(listOf(committee())))
                        else -> request.answerWith("[]")
                    }
                },
            ) { _ ->
                mountedForm("r36b-motions") { root, element ->
                    renderMotionsScreen(root)
                    val screen = element()
                    awaitUntil("the button appears once the committees are loaded") { screen.actionButtons().isNotEmpty() }
                    assertEquals(listOf("Neuer Antrag"), screen.actionButtons().map { it.textContent?.trim() })
                    assertFalse(screen.hasField("Antragstext"), "collapsed: no form fields")
                    awaitUntil("the empty state names the button") {
                        screen.shows("Noch keine Anträge. Mit \"Neuer Antrag\" reichen Sie einen ein.")
                    }
                    openCreateForm(screen, "lapis-create-motion")
                    assertTrue(screen.hasField("Antragstext"))
                    assertNotNull(screen.querySelector("[id='lapis-create-motion'] textarea"))
                    assertFalse(screen.shows("Neuen Antrag einreichen"), "the old always-visible section title is gone")
                }
            }
        }
}
