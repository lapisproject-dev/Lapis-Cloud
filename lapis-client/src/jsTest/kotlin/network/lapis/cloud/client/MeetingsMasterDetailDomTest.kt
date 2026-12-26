package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AgendaItemDto
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.CommitteeMembershipDto
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MeetingDetailDto
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.QuorumResultDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.IGovernanceService
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** V1.9.192 -- "Sitzungen" as a table plus detail page: order around "now", no actions column, deep link, agenda icon button. */
class MeetingsMasterDetailDomTest {
    private fun session(role: AccountRole) =
        SessionInfoDto(memberId = "caller-1", displayName = "Vera Vorstand", role = role, expiresAt = LocalDateTime(2099, 1, 1, 0, 0))

    private fun meeting(
        id: String,
        title: String,
        at: LocalDateTime,
        status: MeetingStatus = MeetingStatus.PLANNED,
        location: String? = null,
    ) = MeetingDto(
        id = id,
        committeeId = "committee-1",
        committeeName = "Vorstand",
        title = title,
        scheduledAt = at,
        location = location,
        format = MeetingFormat.IN_PERSON,
        status = status,
        calledById = null,
        calledByDisplayName = null,
        calledAt = null,
        chairMemberId = null,
        chairDisplayName = null,
        minuteTakerMemberId = null,
        minuteTakerDisplayName = null,
        protocolDocumentId = null,
        createdAt = LocalDateTime(2026, 1, 1, 0, 0),
    )

    private val committee =
        CommitteeDto(
            id = "committee-1",
            name = "Vorstand",
            type = CommitteeType.EXECUTIVE_BOARD,
            description = "",
            active = true,
            quorumPercent = 50,
            createdAt = LocalDateTime(2026, 1, 1, 0, 0),
        )

    private fun HTMLElement.shows(text: String) = textContent.orEmpty().contains(text)

    // ---- ordering ---------------------------------------------------------------------------------------------------------

    @Test
    fun orderMeetings_upcomingAscending_thenPastDescending_withTheBoundaryAtNow() {
        val now = LocalDateTime(2026, 10, 22, 12, 0)
        val before = meeting("b", "Vorher", LocalDateTime(2026, 10, 22, 11, 59))
        val exactlyNow = meeting("n", "Jetzt", now)
        val later = meeting("l", "Später", LocalDateTime(2026, 11, 1, 18, 0))
        val soon = meeting("s", "Bald", LocalDateTime(2026, 10, 23, 18, 0), status = MeetingStatus.CANCELLED)
        val old = meeting("o", "Alt", LocalDateTime(2026, 1, 1, 18, 0))
        val (upcoming, past) = orderMeetings(listOf(old, later, before, soon, exactlyNow), now)
        assertEquals(listOf("n", "s", "l"), upcoming.map { it.id }, "a cancelled future meeting stays upcoming")
        assertEquals(listOf("b", "o"), past.map { it.id })
    }

    // ---- list -------------------------------------------------------------------------------------------------------------

    @Test
    fun list_isATable_withASeparatorRow_noActionsColumn_andRealLinks(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.MEMBER))
            val list = routeOf { rpcService<IGovernanceService>().listMeetings(null, null) }
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            val members = routeOf { rpcService<IGovernanceService>().listCommitteeMembers("c", true) }
            val meetings =
                listOf(
                    meeting("m-old", "Altsitzung", LocalDateTime(2020, 1, 1, 18, 0)),
                    meeting("m-new", "Zukunft", LocalDateTime(2099, 5, 6, 18, 0), location = "Rathaus"),
                )
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == list -> req.answerWith(jsonOf(ListSerializer(MeetingDto.serializer()), meetings))
                        req.rpcRoute == committees -> req.answerWith(jsonOf(ListSerializer(CommitteeDto.serializer()), listOf(committee)))
                        req.rpcRoute == members -> req.answerWith("[]")
                        else -> req.answerWith("null")
                    }
                },
            ) { _ ->
                mountedForm("meetings-table") { root, element ->
                    renderMeetingsScreen(root)
                    awaitUntil("the table") { element().allOf("a[data-record-id]").size == 2 }
                    assertEquals(
                        listOf("Termin", "Titel", "Gremium", "Art/Ort", "Status"),
                        element().allOf("thead th").map { it.textContent?.trim() },
                    )
                    val rows = element().allOf("tbody tr")
                    assertEquals(3, rows.size, "upcoming row, separator, past row")
                    assertTrue(rows[0].shows("Zukunft") && rows[0].shows("Rathaus"))
                    assertTrue(rows[1].shows("Vergangene Sitzungen"))
                    assertTrue(rows[2].shows("Altsitzung"))
                    assertEquals("#/meetings/m-new", element().allOf("a[data-record-id]").first().getAttribute("href"))
                    assertTrue(element().allOf("tbody button").isEmpty(), "no actions column")
                    assertFalse(element().shows("Sitzung oben auswählen"), "the detail section is gone")
                    // both filters stay
                    assertTrue(element().allOf("select").size >= 2)
                }
            }
        }

    // ---- detail -----------------------------------------------------------------------------------------------------------

    private fun detailOf(agenda: List<AgendaItemDto>) =
        MeetingDetailDto(
            meeting = meeting("m-1", "Haushaltssitzung", LocalDateTime(2099, 5, 6, 18, 0)),
            agenda = agenda,
            attendance = emptyList(),
            resolutions = emptyList(),
            quorum = QuorumResultDto("m-1", 3, 2, 2, 50, met = true),
        )

    @Test
    fun detail_deepLink_hasTheBackButtonAboveTheTitle_andAnIconOnlyAgendaRemoval(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val detail = routeOf { rpcService<IGovernanceService>().getMeetingDetail("m") }
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            val members = routeOf { rpcService<IGovernanceService>().listCommitteeMembers("c", true) }
            val remove = routeOf { rpcService<IGovernanceService>().removeAgendaItem("a") }
            val item = AgendaItemDto("ai-1", "m-1", 1, "Haushalt", null, null, null)
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == detail -> req.answerWith(jsonOf(MeetingDetailDto.serializer(), detailOf(listOf(item))))
                        req.rpcRoute == committees -> req.answerWith(jsonOf(ListSerializer(CommitteeDto.serializer()), listOf(committee)))
                        req.rpcRoute == members -> req.answerWith("[]")
                        req.rpcRoute == remove -> req.answerWith("{}")
                        else -> req.answerWith("null")
                    }
                },
            ) { calls ->
                mountedForm("meeting-detail") { root, element ->
                    renderMeetingDetailScreen(root, "m-1")
                    awaitUntil("the agenda") { element().shows("Haushalt") && element().querySelector("h1") != null }
                    val h1 = assertNotNull(element().querySelector("h1"))
                    assertEquals("Sitzung: Haushaltssitzung", h1.textContent?.trim())
                    val back = element().buttonNamed("Zur Übersicht")
                    assertTrue(back.compareDocumentPosition(h1).toInt() and 4 != 0, "back button above the title")
                    // V1.9.377: the row also carries the "Datei anhängen" button; the removal button is the one named after the point.
                    val removal = "table tbody button[aria-label='Tagesordnungspunkt \"Haushalt\" entfernen']"
                    awaitUntil("the agenda row with its removal button") { element().allOf(removal).size == 1 }
                    val button = element().allOf(removal).single()
                    assertEquals("Tagesordnungspunkt \"Haushalt\" entfernen", button.getAttribute("aria-label"))
                    assertEquals("Tagesordnungspunkt \"Haushalt\" entfernen", button.getAttribute("title"))
                    assertEquals("", button.textContent?.trim(), "icon only")
                    // the add form stays collapsed
                    element().awaitButton("Punkt hinzufügen")
                    button.click()
                    awaitUntil("the confirmation") { lastOpenModal().textContent.orEmpty().contains("\"Haushalt\"") }
                    assertEquals(0, calls.toRoute(remove).size, "nothing is sent before the confirmation")
                    lastOpenModal().buttonNamed("Entfernen").click()
                    awaitUntil("removeAgendaItem") { calls.toRoute(remove).size == 1 }
                }
            }
        }

    @Test
    fun detail_withoutARoleInTheSitzung_showsOnlyTheHint_noQuorum_noProtocolButton(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.MEMBER))
            val hint = "Die Anwesenheit und der Protokollentwurf sind nur für die Mitglieder des Gremiums sichtbar."
            val detail = routeOf { rpcService<IGovernanceService>().getMeetingDetail("m") }
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            val hidden =
                detailOf(emptyList()).copy(attendance = emptyList(), quorum = null, attendanceVisible = false)
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == detail -> req.answerWith(jsonOf(MeetingDetailDto.serializer(), hidden))
                        req.rpcRoute == committees -> req.answerWith(jsonOf(ListSerializer(CommitteeDto.serializer()), listOf(committee)))
                        else -> req.answerWith("[]")
                    }
                },
            ) { _ ->
                mountedForm("meeting-detail-hidden") { root, element ->
                    renderMeetingDetailScreen(root, "m-1")
                    awaitUntil("the hint") { element().shows(hint) }
                    assertTrue(element().allOf("button").none { it.textContent.orEmpty().contains("Protokollentwurf erzeugen") })
                    assertTrue(element().allOf("button").none { it.textContent.orEmpty().contains("Anwesenheit erfassen") })
                    assertFalse(element().shows("Was bedeutet Quorum?"), "no quorum row")
                    assertTrue(element().allOf(".protocol-final").isEmpty(), "no final protocol section")
                }
            }
        }

    @Test
    fun detail_withARoleInTheSitzung_showsTheQuorumAndTheProtocolButton(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val detail = routeOf { rpcService<IGovernanceService>().getMeetingDetail("m") }
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == detail -> req.answerWith(jsonOf(MeetingDetailDto.serializer(), detailOf(emptyList())))
                        req.rpcRoute == committees -> req.answerWith(jsonOf(ListSerializer(CommitteeDto.serializer()), listOf(committee)))
                        else -> req.answerWith("[]")
                    }
                },
            ) { _ ->
                mountedForm("meeting-detail-visible") { root, element ->
                    renderMeetingDetailScreen(root, "m-1")
                    element().awaitButton("Protokollentwurf erzeugen")
                    // the same sentence now sits next to the button (it says who sees the draft); the quorum row is there too
                    assertTrue(element().shows("Was bedeutet Quorum?"), "the quorum row is shown")
                }
            }
        }

    @Test
    fun detail_unknownId_leavesAHint_notABlankPage(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.MEMBER))
            withFetchStub(respond = { req ->
                if (req.isRpc) serviceExceptionResult(req.json.id as Int, NOT_FOUND_EXCEPTION) else StubResponse()
            }) { _ ->
                mountedForm("meeting-detail-unknown") { root, element ->
                    renderMeetingDetailScreen(root, "weg")
                    awaitUntil("the hint") { element().shows("Diese Sitzung wurde nicht gefunden.") }
                    element().buttonNamed("Zur Übersicht")
                }
            }
        }

    @Test
    fun detail_serverError_offersARetry_thatSucceeds(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.MEMBER))
            val detail = routeOf { rpcService<IGovernanceService>().getMeetingDetail("m") }
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            var failures = 1
            withFetchStub(respond = { req ->
                when {
                    !req.isRpc -> StubResponse()
                    req.rpcRoute == detail && failures-- > 0 -> StubResponse(status = 500)
                    req.rpcRoute == detail -> req.answerWith(jsonOf(MeetingDetailDto.serializer(), detailOf(emptyList())))
                    req.rpcRoute == committees -> req.answerWith(jsonOf(ListSerializer(CommitteeDto.serializer()), listOf(committee)))
                    else -> req.answerWith("[]")
                }
            }) { _ ->
                mountedForm("meeting-detail-retry") { root, element ->
                    renderMeetingDetailScreen(root, "m-1")
                    element().awaitButton("Erneut versuchen").click()
                    awaitUntil("the page") { element().shows("Haushaltssitzung") }
                    assertFalse(element().shows("nicht gefunden"))
                }
            }
        }

    /** V1.9.397 (UI-03): saving the attendance rebuilds only its own part; a form being filled elsewhere stays. */
    @Test
    fun detail_savingAttendance_keepsTheOpenAgendaFormAndItsInput(): Promise<Unit> =
        formTest {
            AppState.setSession(session(AccountRole.BOARD))
            val detail = routeOf { rpcService<IGovernanceService>().getMeetingDetail("m") }
            val committees = routeOf { rpcService<IGovernanceService>().listCommittees(false) }
            val members = routeOf { rpcService<IGovernanceService>().listCommitteeMembers("c", true) }
            val batch = routeOf { rpcService<IGovernanceService>().recordAttendanceBatch("m", emptyList()) }
            val roster =
                jsonOf(
                    ListSerializer(CommitteeMembershipDto.serializer()),
                    listOf(
                        CommitteeMembershipDto(
                            "s1",
                            "committee-1",
                            "m1",
                            "Amara Okafor",
                            CommitteeRole.MEMBER,
                            LocalDate(2026, 1, 1),
                            null,
                        ),
                    ),
                )
            withFetchStub(respond = { req ->
                when {
                    !req.isRpc -> StubResponse()
                    req.rpcRoute == detail -> req.answerWith(jsonOf(MeetingDetailDto.serializer(), detailOf(emptyList())))
                    req.rpcRoute == committees -> req.answerWith(jsonOf(ListSerializer(CommitteeDto.serializer()), listOf(committee)))
                    req.rpcRoute == members -> req.answerWith(roster)
                    else -> req.answerWith("[]")
                }
            }) { calls ->
                mountedForm("meeting-regions") { root, element ->
                    MeetingPageFocus.request()
                    renderMeetingDetailScreen(root, "m-1")
                    awaitUntil("the focus on the title") { document.activeElement?.tagName == "H1" }
                    element().awaitButton("Punkt hinzufügen").click()
                    awaitUntil("the agenda form") { element().querySelector("#lapis-create-agenda-item input") != null }
                    val typed = element().querySelector("#lapis-create-agenda-item input:not([type=number])") as HTMLInputElement
                    typed.value = "Halb getippt"

                    element().awaitButton("Anwesenheit erfassen").click()
                    awaitUntil("the table") { element().querySelector(".lapis-attendance-table tbody tr") != null }
                    element().buttonNamed("Alle anwesend").click()
                    val loads = calls.toRoute(detail).size
                    element().awaitButton("Anwesenheit speichern").click()
                    awaitUntil("saved") { calls.toRoute(batch).size == 1 }
                    awaitUntil("reloaded") { calls.toRoute(detail).size == loads + 1 }
                    awaitUntil("folded again") { element().querySelector(".lapis-attendance-table") == null }
                    assertTrue(typed.isConnected, "the agenda form was not rebuilt")
                    assertEquals("Halb getippt", typed.value)
                }
            }
        }
}
