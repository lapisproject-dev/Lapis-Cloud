package network.lapis.cloud.client

import io.kvision.panel.vPanel
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.AgendaItemDto
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MeetingDetailDto
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingLinkDto
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.NextMeetingOutcome
import network.lapis.cloud.shared.domain.QuorumResultDto
import network.lapis.cloud.shared.rpc.IGovernanceService
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** V1.9.386 -- the Sitzungskette in the client: the "Ablauf" group, the chain navigation, the "Sonstiges" item and its actions. */
class MeetingChainDomTest {
    private fun meeting() =
        MeetingDto(
            id = "meeting-9",
            committeeId = "committee-1",
            committeeName = "Vorstand",
            title = "Sitzung",
            scheduledAt = LocalDateTime(2026, 9, 12, 18, 30),
            location = null,
            format = MeetingFormat.IN_PERSON,
            status = MeetingStatus.PLANNED,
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

    private fun detail(
        previous: MeetingLinkDto? = null,
        next: MeetingLinkDto? = null,
        canAppend: Boolean = false,
        canAddNext: Boolean = false,
    ) = MeetingDetailDto(
        meeting = meeting(),
        agenda = emptyList(),
        attendance = emptyList(),
        resolutions = emptyList(),
        quorum = QuorumResultDto("meeting-9", 3, 2, 2, 50, met = true),
        previousMeeting = previous,
        nextMeeting = next,
        canAddNextMeetingItem = canAddNext,
        canAppendOtherBusiness = canAppend,
    )

    private fun committee(otherBusinessDefault: Boolean = true) =
        CommitteeDto(
            id = "committee-1",
            name = "Vorstand",
            type = CommitteeType.EXECUTIVE_BOARD,
            description = "",
            active = true,
            quorumPercent = 50,
            createdAt = LocalDateTime(2026, 1, 1, 0, 0),
            otherBusinessDefault = otherBusinessDefault,
        )

    private fun item(
        n: Int,
        kind: AgendaItemKind = AgendaItemKind.REGULAR,
        title: String = "Punkt $n",
        outcome: NextMeetingOutcome? = null,
    ) = AgendaItemDto("ai-$n", "meeting-9", n, title, null, null, null, kind = kind, nextMeetingOutcome = outcome)

    private fun HTMLElement.checkboxLabelled(text: String): HTMLInputElement =
        allOf("input[type=checkbox]")
            .map { it as HTMLInputElement }
            .first { box ->
                box.labels
                    ?.item(0)
                    ?.textContent
                    .orEmpty()
                    .contains(text)
            }

    @Test
    fun creationForm_hasTheFlowGroup_withTheCommitteeDefault_andARevealingNextMeetingBox(): Promise<Unit> =
        formTest {
            withFetchStub(respond = { StubResponse() }) { _ ->
                mountedForm("meeting-chain-form") { root, element ->
                    renderMeetingCreationForm(panel = root, committees = listOf(committee(otherBusinessDefault = false)), onCreated = {})
                    val legends = element().allOf("legend").map { it.textContent.orEmpty().trim() }
                    assertTrue("Ablauf" in legends, "the Ablauf fieldset: $legends")
                    val other = element().checkboxLabelled("Sonstiges")
                    assertFalse(other.checked, "the committee default (off) is taken over")
                    val next = element().checkboxLabelled("Nächste Sitzung vorschlagen")
                    assertFalse(next.checked)
                    assertEquals("false", next.getAttribute("aria-expanded"))
                    next.click()
                    awaitUntil("aria-expanded follows the box") { next.getAttribute("aria-expanded") == "true" }
                }
            }
        }

    @Test
    fun creationForm_sonstigesIsOnByDefault_whenTheCommitteeSaysSo(): Promise<Unit> =
        formTest {
            withFetchStub(respond = { StubResponse() }) { _ ->
                mountedForm("meeting-chain-form-default") { root, element ->
                    renderMeetingCreationForm(panel = root, committees = listOf(committee(otherBusinessDefault = true)), onCreated = {})
                    assertTrue(element().checkboxLabelled("Sonstiges").checked)
                }
            }
        }

    @Test
    fun chainNav_isAbsentWithoutNeighbours_andShowsOnlyTheLinksTheServerSent(): Promise<Unit> =
        formTest {
            mountedForm("meeting-chain-nav") { root, element ->
                root.vPanel { renderMeetingChainNav(this, detail()) }
                assertTrue(element().allOf("nav").isEmpty(), "no neighbours, no navigation")
            }
            mountedForm("meeting-chain-nav-one") { root, element ->
                root.vPanel {
                    renderMeetingChainNav(this, detail(previous = MeetingLinkDto("p1", "Vorige", LocalDateTime(2026, 8, 1, 18, 0))))
                }
                val nav = assertNotNull(element().allOf("nav").singleOrNull())
                assertEquals("Sitzungskette", nav.getAttribute("aria-label"))
                assertEquals(1, nav.allOf("a").size)
            }
            mountedForm("meeting-chain-nav-two") { root, element ->
                root.vPanel {
                    renderMeetingChainNav(
                        this,
                        detail(
                            previous = MeetingLinkDto("p1", "Vorige", LocalDateTime(2026, 8, 1, 18, 0)),
                            next = MeetingLinkDto("n1", "<b>Nächste</b>", LocalDateTime(2026, 10, 1, 18, 0)),
                        ),
                    )
                }
                val links = element().allOf("nav a")
                assertEquals(2, links.size)
                assertTrue(links.all { it.getAttribute("href").orEmpty().startsWith("#") })
            }
        }

    @Test
    fun agendaTable_marksSonstiges_hasNoAttachButtonThere_andOffersApplyOnlyForOpenNextMeetingItems(): Promise<Unit> =
        formTest {
            withFetchStub(respond = { StubResponse() }) { _ ->
                mountedForm("meeting-chain-agenda") { root, element ->
                    renderAgendaTable(
                        root,
                        listOf(
                            item(1),
                            item(2, kind = AgendaItemKind.NEXT_MEETING, title = "Nächster Termin"),
                            item(3, kind = AgendaItemKind.NEXT_MEETING, title = "Erledigter Termin", outcome = NextMeetingOutcome.CREATED),
                            item(4, kind = AgendaItemKind.OTHER_BUSINESS, title = "Sonstiges (ohne Beschlüsse)"),
                        ),
                        canManage = true,
                        onChanged = {},
                    )
                    awaitUntil("the table") { element().querySelector("table") != null }
                    assertEquals(1, element().allOf(".badge").count { it.textContent.orEmpty().trim() == "ohne Beschlüsse" })
                    val labels = element().allOf("button").map { it.getAttribute("aria-label").orEmpty() }
                    assertEquals(1, labels.count { it.startsWith("Beschluss zu") }, "apply is offered once: $labels")
                    assertFalse(labels.any { it.contains("Sonstiges") && it.contains("anhängen") }, "no attachment on Sonstiges: $labels")
                    assertTrue(labels.any { it.contains("Punkt 1") && it.contains("anhängen") }, "the regular item keeps it: $labels")
                }
            }
        }

    @Test
    fun chainActions_appearOnlyWhenTheServerSaysSo(): Promise<Unit> =
        formTest {
            withFetchStub(respond = { StubResponse() }) { _ ->
                mountedForm("meeting-chain-actions-none") { root, element ->
                    root.vPanel { renderMeetingChainActions(this, detail(), onChanged = {}) }
                    assertTrue(element().allOf("button").isEmpty())
                }
                mountedForm("meeting-chain-actions-both") { root, element ->
                    root.vPanel { renderMeetingChainActions(this, detail(canAppend = true, canAddNext = true), onChanged = {}) }
                    val texts = element().allOf("button").map { it.textContent.orEmpty().trim() }
                    assertTrue("Punkt Sonstiges wieder anfügen" in texts, "$texts")
                    assertTrue("Punkt für die nächste Sitzung hinzufügen" in texts, "$texts")
                }
            }
        }

    @Test
    fun committeeEditForm_carriesTheSonstigesDefault(): Promise<Unit> =
        formTest {
            withFetchStub(respond = { StubResponse() }) { _ ->
                mountedForm("meeting-chain-committee") { root, element ->
                    renderCommitteeEditForm(root, committee(otherBusinessDefault = false), onSaved = {})
                    assertFalse(element().checkboxLabelled("Sonstiges").checked)
                }
            }
        }

    @Test
    fun refusedPrevious_keepsTheChoiceWhileItIsStillThere_andResetsItOnlyWhenItIsGone_orTheLookupFailed(): Promise<Unit> =
        formTest {
            val route = routeOf { rpcService<IGovernanceService>().listPredecessorCandidates("c1", LocalDateTime(2030, 1, 1, 0, 0)) }
            val link = MeetingLinkDto("p1", "Vorige", LocalDateTime(2029, 12, 1, 18, 0))
            var mode = "list"
            var failServed = 0
            val encoded = Json.encodeToString(ListSerializer(MeetingLinkDto.serializer()), listOf(link))
            withFetchStub(respond = { request ->
                if (request.isRpc && request.rpcRoute == route) {
                    when (mode) {
                        "fail" -> {
                            failServed++
                            StubResponse(networkError = true)
                        }
                        "empty" -> request.answerWith("[]")
                        else -> request.answerWith(encoded)
                    }
                } else {
                    StubResponse()
                }
            }) { _ ->
                mountedForm("meeting-chain-refusal") { root, element ->
                    val form = root.lapisForm()
                    val committees = listOf(committee())
                    val committeeField =
                        form.selectField(label = "Gremium", options = committees.map { it.id to it.name }, value = committees.first().id)
                    val at = form.localDateTimeFields(label = "Termin")
                    at.date.setDate(LocalDate(2030, 1, 1))
                    at.time.setTime(LocalTime(19, 0))
                    val flow = renderMeetingFlowFields(form, committees, committeeField, at)
                    val select = element().allOf("select").first { it.textContent.orEmpty().contains("keine") } as HTMLSelectElement
                    awaitUntil("the candidate is offered and preselected") { select.value == "p1" }
                    val status = { element().allOf("[role=status]").joinToString { it.textContent.orEmpty() } }
                    // the chosen one is still there: the choice stays, the hint is the general one
                    flow.refusedPrevious()
                    awaitUntil("general hint") { status().contains("nicht angelegt werden") }
                    assertEquals("p1", select.value)
                    // the lookup itself fails: nothing is known about the choice, it stays too
                    mode = "fail"
                    flow.showHint?.invoke("")
                    awaitUntil("status line cleared") { status().isEmpty() }
                    flow.refusedPrevious()
                    awaitUntil("the failing lookup was served") { failServed > 0 }
                    awaitUntil("general hint after a failed lookup") { status().contains("nicht angelegt werden") }
                    assertEquals("p1", select.value)
                    // the chosen one is gone: reset, and the hint says to choose anew
                    mode = "empty"
                    flow.refusedPrevious()
                    awaitUntil("gone hint") { status().contains("nicht mehr verfügbar") }
                    assertEquals("", select.value)
                }
            }
        }
}
