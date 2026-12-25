package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import io.kvision.panel.SimplePanel
import kotlinx.browser.document
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ContributionDto
import network.lapis.cloud.shared.domain.ContributionPageDto
import network.lapis.cloud.shared.domain.ContributionStatus
import network.lapis.cloud.shared.domain.DsgvoAuditAction
import network.lapis.cloud.shared.domain.DsgvoAuditLogEntryDto
import network.lapis.cloud.shared.domain.DsgvoSubjectKind
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryPageDto
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.JournalPageQuery
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.domain.PostalDeliveryLogDto
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import network.lapis.cloud.shared.rpc.IAccountingService
import network.lapis.cloud.shared.rpc.IContributionService
import network.lapis.cloud.shared.rpc.IDsgvoService
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService
import network.lapis.cloud.shared.rpc.IPostalMailService
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** V1.9.393 -- "Mehr laden" of the journal, the open contributions, the DSGVO log and the postal log. */
class PagedListsDomTest {
    private fun entry(n: Int) =
        JournalEntryDto(
            id = "e$n",
            entryDate = LocalDate(2026, 5, n),
            description = "Buchung Nummer $n",
            voucherReference = null,
            createdBy = "m",
            createdByDisplayName = "Kasse",
            status = JournalEntryStatus.DRAFT,
            postedAt = null,
            createdAt = LocalDateTime(2026, 5, n, 10, 0),
            postings = emptyList(),
        )

    private fun HTMLElement.moreButton(): HTMLElement? =
        allOf("button").firstOrNull { it.textContent?.trim() == "Mehr laden" && it.getClientRects().length > 0 }

    private fun HTMLElement.text(): String = textContent.orEmpty()

    private fun RecordedRequest.queryOffset(): Int = (rpcParam(0).offset as? Int) ?: 0

    private fun RecordedRequest.queryOldestFirst(): Boolean = (rpcParam(0).oldestFirst as? Boolean) ?: false

    @Test
    fun journal_loadsMore_dropsDuplicates_keepsFocus_andStartsOverOnRefresh(): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            val journal = routeOf { rpcService<IAccountingService>().listJournalPage(JournalPageQuery()) }
            val pages =
                mapOf(
                    0 to listOf(entry(1), entry(2)),
                    2 to listOf(entry(2), entry(3)),
                    3 to emptyList(),
                )
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == journal ->
                            request.answerWith(
                                jsonOf(
                                    JournalEntryPageDto.serializer(),
                                    JournalEntryPageDto(pages[request.queryOffset()].orEmpty(), 5L),
                                ),
                            )
                        else -> request.answerWith("[]")
                    }
                },
            ) { calls ->
                mountedForm("paged-journal") { root, element ->
                    renderLedgerJournalTab(root, false, SimplePanel())
                    awaitUntil("page 1") { element().text().contains("2 von 5 Einträgen geladen") }
                    val button = assertNotNull(element().moreButton(), "the button after page 1")
                    button.focus()
                    button.click()
                    awaitUntil("page 2") { element().text().contains("3 von 5 Einträgen geladen") }
                    assertEquals(3, element().recordLinks().size, "the repeated entry is shown once")
                    assertSame<Any?>(button, document.activeElement, "the focus stays on the button")
                    button.click()
                    awaitUntil("an empty page ends the list") { element().moreButton() == null }
                    assertEquals(listOf(0, 2, 3), calls.toRoute(journal).map { it.queryOffset() })

                    element().buttonNamed("Aktualisieren").click()
                    awaitUntil("page 1 again") { calls.toRoute(journal).size == 4 && element().moreButton() != null }
                    assertEquals(0, calls.toRoute(journal).last().queryOffset())
                    assertTrue(!calls.toRoute(journal).last().queryOldestFirst(), "newest first by default")
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun journal_loadsMore_withTheRangeOfPage1_notWithAnUnappliedDate(): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            val journal = routeOf { rpcService<IAccountingService>().listJournalPage(JournalPageQuery()) }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == journal ->
                            request.answerWith(
                                jsonOf(
                                    JournalEntryPageDto.serializer(),
                                    JournalEntryPageDto(listOf(entry(request.queryOffset() + 1)), 3L),
                                ),
                            )
                        else -> request.answerWith("[]")
                    }
                },
            ) { calls ->
                mountedForm("paged-journal-range") { root, element ->
                    renderLedgerJournalTab(root, false, SimplePanel())
                    awaitUntil("page 1") { element().text().contains("1 von 3 Einträgen geladen") }
                    val from = element().allOf("input[type=date]").first() as HTMLInputElement
                    from.value = "2026-05-02"
                    from.dispatchEvent(Event("input"))
                    from.dispatchEvent(Event("change"))
                    from.dispatchEvent(Event("blur"))
                    assertNotNull(element().moreButton()).click()
                    awaitUntil("page 2") { element().text().contains("2 von 3 Einträgen geladen") }
                    assertEquals(
                        null,
                        calls
                            .toRoute(journal)
                            .last()
                            .rpcParam(0)
                            .from as? String,
                        "page 2 keeps the range of page 1",
                    )
                    assertEquals(1, calls.toRoute(journal).last().queryOffset())

                    element().buttonNamed("Aktualisieren").click()
                    awaitUntil("page 1 with the new range") { calls.toRoute(journal).size == 3 }
                    assertEquals(
                        "2026-05-02",
                        calls
                            .toRoute(journal)
                            .last()
                            .rpcParam(0)
                            .from as? String,
                    )
                }
            }
            AppState.setSession(null)
        }

    /** The test window is narrow (card list, no sort buttons), so the reload rule of the sort is checked as the pure function it is. */
    @Test
    fun onlyAChangeOfTheDateDirection_asksTheServerAgain() {
        val newest = SortState(key = JOURNAL_SORT_DATE, direction = SortDirection.DESC)
        val oldest = SortState(key = JOURNAL_SORT_DATE, direction = SortDirection.ASC)
        val description = SortState(key = "description", direction = SortDirection.ASC)
        assertTrue(journalWantsOldestFirst(oldest))
        assertTrue(!journalWantsOldestFirst(newest) && !journalWantsOldestFirst(description))
        assertTrue(journalSortNeedsReload(oldest, loadedOldestFirst = false))
        assertTrue(journalSortNeedsReload(newest, loadedOldestFirst = true))
        assertTrue(!journalSortNeedsReload(newest, loadedOldestFirst = false))
        assertTrue(!journalSortNeedsReload(description, loadedOldestFirst = true), "the description sort stays client-side")
    }

    @Test
    fun contributions_loadMore_andStartAtPage1AgainAfterAWrite(): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            val settings = routeOf { rpcService<IOrganizationSettingsService>().getOrganizationSettings() }
            val list = routeOf { rpcService<IContributionService>().listContributionsPage(status = ContributionStatus.OPEN) }
            val pay =
                routeOf { rpcService<IContributionService>().markContributionPaid("c1", LocalDateTime(2026, 1, 1, 0, 0), 1.0.toDecimal()) }

            fun contribution(n: Int) =
                ContributionDto(
                    id = "c$n",
                    memberId = "m$n",
                    memberDisplayName = "Person Nummer $n",
                    membershipTierId = "t1",
                    membershipTierName = "Standard",
                    periodStart = LocalDate(2026, n, 1),
                    periodEnd = LocalDate(2026, n, 28),
                    amountDue = 60.0.toDecimal(),
                    status = ContributionStatus.OPEN,
                    paidAt = null,
                    paidAmount = null,
                    note = null,
                    createdAt = LocalDateTime(2026, 1, 1, 10, 0),
                    dueDate = LocalDate(2026, n, 28),
                )
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == settings ->
                            request.answerWith(
                                jsonOf(
                                    OrganizationSettingsDto.serializer(),
                                    OrganizationSettingsDto("o1", "Verein", null, null, null, null, null, null, null, null),
                                ),
                            )
                        request.rpcRoute == list -> {
                            val offset = request.rpcParam(5) as? Int ?: 0
                            request.answerWith(
                                jsonOf(ContributionPageDto.serializer(), ContributionPageDto(listOf(contribution(offset + 1)), 2L)),
                            )
                        }
                        request.rpcRoute == pay -> request.answerWith(jsonOf(ContributionDto.serializer(), contribution(1)))
                        else -> request.answerWith("null")
                    }
                },
            ) { calls ->
                mountedForm("paged-contributions") { root, element ->
                    renderContributionsScreen(root)
                    awaitUntil("page 1") { element().text().contains("1 von 2 Einträgen geladen") }
                    assertNotNull(element().moreButton()).click()
                    awaitUntil("page 2") { element().text().contains("2 von 2 Einträgen geladen") }
                    assertTrue(element().text().contains("Person Nummer 1") && element().text().contains("Person Nummer 2"))
                    assertEquals(null, element().moreButton(), "everything is loaded")
                    element().allOf("button").first { it.textContent?.trim() == "Als bezahlt markieren" }.click()
                    awaitUntil("page 1 again after the write") { calls.toRoute(list).size == 3 }
                    assertEquals(0, calls.toRoute(list).last().rpcParam(5) as? Int ?: 0)
                    awaitUntil("the first page is shown") { element().text().contains("1 von 2 Einträgen geladen") }
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun dsgvoLog_sendsTheCursorOfTheLastRow_andAnEmptyPageHidesTheButton(): Promise<Unit> =
        formTest {
            signIn(AccountRole.ADMIN)
            val list = routeOf { rpcService<IDsgvoService>().listAuditLogPage() }
            val first =
                (1..100).map {
                    DsgvoAuditLogEntryDto(
                        id = "a$it",
                        actorMemberId = "actor",
                        actorRole = null,
                        subjectMemberId = "subject",
                        action = DsgvoAuditAction.EXPORT,
                        legalBasis = null,
                        requestId = null,
                        outcome = emptyList(),
                        occurredAt = LocalDateTime(2026, 1, 1, 10, 0, 59 - it % 60),
                        subjectKind = DsgvoSubjectKind.MEMBER,
                    )
                }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == list ->
                            request.answerWith(
                                jsonOf(
                                    ListSerializer(DsgvoAuditLogEntryDto.serializer()),
                                    if (request.rpcParam(3) == null) first else emptyList(),
                                ),
                            )
                        else -> request.answerWith("[]")
                    }
                },
            ) { calls ->
                mountedForm("paged-dsgvo") { root, element ->
                    renderDsgvoRightsScreen(root)
                    awaitUntil("page 1") { element().text().contains("100 Einträge geladen") }
                    assertNotNull(element().moreButton()).click()
                    awaitUntil("the empty page hides the button") { element().moreButton() == null }
                    val second = calls.toRoute(list).last()
                    assertEquals("a100", second.rpcParam(3) as String)
                    delay(20)
                    assertEquals(2, calls.toRoute(list).size)
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun postalLog_sendsTheCursorOfTheLastRow_andAnEmptyPageHidesTheButton(): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            val list = routeOf { rpcService<IPostalMailService>().listPostalDeliveryLogPage() }
            val first =
                (1..100).map {
                    PostalDeliveryLogDto(
                        id = "p$it",
                        recipientMemberId = "m",
                        recipientDisplayName = "Person",
                        documentReference = "Rechnung $it",
                        dispatchedAt = LocalDateTime(2026, 9, 1, 10, 0),
                        status = PostalDeliveryStatus.SENT,
                        providerReference = null,
                        errorMessage = null,
                    )
                }
            withFetchStub(
                respond = { request ->
                    when {
                        !request.isRpc -> StubResponse()
                        request.rpcRoute == list ->
                            request.answerWith(
                                jsonOf(
                                    ListSerializer(PostalDeliveryLogDto.serializer()),
                                    if (request.rpcParam(1) == null) first else emptyList(),
                                ),
                            )
                        else -> request.answerWith("null")
                    }
                },
            ) { calls ->
                mountedForm("paged-postal") { root, element ->
                    renderPostalMailScreen(root)
                    awaitUntil("page 1") { element().text().contains("100 Einträge geladen") }
                    assertNotNull(element().moreButton()).click()
                    awaitUntil("the empty page hides the button") { element().moreButton() == null }
                    assertEquals("p100", calls.toRoute(list).last().rpcParam(1) as String)
                }
            }
            AppState.setSession(null)
        }
}
