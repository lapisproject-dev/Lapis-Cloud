package network.lapis.cloud.server.accounting

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.accounting.journal.JournalConsistency
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.rpc.AccountingService
import network.lapis.cloud.server.rpc.ContributionPostingBridge
import network.lapis.cloud.server.rpc.FiscalYearCloseService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ContributionPaymentMethod
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.FiscalYearState
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.JournalPageQuery
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PostingInput
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.FiscalPeriodLockedException
import network.lapis.cloud.shared.rpc.FiscalYearFourEyesException
import network.lapis.cloud.shared.rpc.FiscalYearNotClosableException
import network.lapis.cloud.shared.rpc.FiscalYearStateChangedException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.JournalEntryAlreadyReversedException
import network.lapis.cloud.shared.rpc.JournalRequestIdConflictException
import network.lapis.cloud.shared.rpc.ReversalDateInvalidException
import network.lapis.cloud.shared.rpc.ReversalOfReversalException
import network.lapis.cloud.shared.rpc.SourceOwnedJournalEntryException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.uuid.Uuid

/** The database a [FiscalCloseReversalScenarios] run owns alone (the fiscal lock is global state, so never the shared H2). */
interface ScenarioDatabase {
    fun activate()

    fun deactivate()
}

/** V1.9.399: request id, fiscal year close and reversal, end to end against one private database. Tests run in order. */
abstract class FiscalCloseReversalScenarios(
    database: ScenarioDatabase,
    private val concurrency: Boolean,
) : FunSpec({
        lateinit var treasurer: Uuid
        lateinit var second: Uuid
        lateinit var admin: Uuid
        lateinit var bank: Uuid
        lateinit var income: Uuid
        lateinit var expense: Uuid
        var action: suspend (ApplicationCall) -> Unit = {}

        fun member(
            email: String,
            role: AccountRole,
        ): Uuid {
            val id = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[MemberTable.id] = id
                    it[displayName] = email.substringBefore('@')
                    it[MemberTable.email] = email
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2020, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[AccountTable.id] = Uuid.random()
                    it[memberId] = id
                    it.legacyAccountRole(role = role)
                }
            }
            return id
        }

        fun account(
            number: String,
            type: LedgerAccountType,
        ): Uuid {
            val id = Uuid.random()
            transaction {
                LedgerAccountTable.insert {
                    it[LedgerAccountTable.id] = id
                    it[accountNumber] = number
                    it[name] = "Konto $number"
                    it[accountClass] = 0
                    it[LedgerAccountTable.type] = type
                    it[active] = true
                }
            }
            return id
        }

        beforeSpec {
            database.activate()
            treasurer = member("fc-treasurer@example.org", AccountRole.TREASURER)
            second = member("fc-second@example.org", AccountRole.TREASURER)
            admin = member("fc-admin@example.org", AccountRole.ADMIN)
            bank = account("9801", LedgerAccountType.ASSET)
            income = account("9802", LedgerAccountType.INCOME)
            expense = account("9803", LedgerAccountType.EXPENSE)
            transaction {
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[paymentBankAccountId] = bank
                    it[contributionIncomeAccountId] = income
                }
            }
        }

        afterSpec { database.deactivate() }

        fun app(block: suspend ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    routing {
                        post("/run") {
                            action(call)
                            call.respondText("ok")
                        }
                    }
                }
                block()
            }

        suspend fun <T> ApplicationTestBuilder.attempt(
            who: Uuid,
            block: suspend (ApplicationCall) -> T,
        ): Result<T> {
            var out: Result<T>? = null
            action = { call -> out = runCatching { block(call) } }
            client.post("/run") { header("X-Member-Id", who.toString()) }
            return requireNotNull(out)
        }

        suspend fun <T> ApplicationTestBuilder.accounting(
            who: Uuid = treasurer,
            block: suspend AccountingService.() -> T,
        ): Result<T> = attempt(who) { AccountingService(it).block() }

        suspend fun <T> ApplicationTestBuilder.fiscal(
            who: Uuid = treasurer,
            block: suspend FiscalYearCloseService.() -> T,
        ): Result<T> = attempt(who) { FiscalYearCloseService(it).block() }

        fun input(
            date: LocalDate,
            description: String,
            amount: String = "10.00",
            requestId: String? = null,
            donor: Uuid? = null,
        ) = JournalEntryInput(
            entryDate = date,
            description = description,
            postings =
                listOf(
                    PostingInput(
                        ledgerAccountId = bank.toString(),
                        side = PostingSide.DEBIT,
                        amount = BigDecimal(amount),
                        sphere = GemeinnuetzigkeitSphere.IDEELLER_BEREICH,
                    ),
                    PostingInput(
                        ledgerAccountId = income.toString(),
                        side = PostingSide.CREDIT,
                        amount = BigDecimal(amount),
                        sphere = GemeinnuetzigkeitSphere.IDEELLER_BEREICH,
                    ),
                ),
            donorMemberId = donor?.toString(),
            donorCategory = donor?.let { DonorCategory.GERMAN_NATURAL_PERSON },
            requestId = requestId,
        )

        fun reversal(
            entryId: String,
            date: LocalDate = OrganizationTimeZone.today(),
            reason: String = "Falsch gebucht, Korrektur",
            requestId: String? = null,
        ) = JournalEntryReversalInput(entryId = entryId, reversalDate = date, reason = reason, requestId = requestId)

        fun entryCount(description: String): Long =
            transaction { JournalEntryTable.selectAll().where { JournalEntryTable.description eq description }.count() }

        fun rowText(entryId: String): String =
            transaction {
                val id = Uuid.parse(entryId)
                val entry = JournalEntryTable.selectAll().where { JournalEntryTable.id eq id }.single()
                val lines =
                    PostingTable
                        .selectAll()
                        .where { PostingTable.journalEntryId eq id }
                        .map { it.toString() }
                        .sorted()
                JournalEntryTable.columns.joinToString { "${it.name}=${entry[it]}" } + lines.joinToString()
            }

        test("request id: the same content books once, other content or another person is refused") {
            app {
                val id = Uuid.random().toString()
                val first = accounting { postJournalEntry(input(LocalDate(2025, 3, 1), "rid", requestId = id)) }.getOrThrow()
                val again = accounting { postJournalEntry(input(LocalDate(2025, 3, 1), "rid", requestId = id)) }.getOrThrow()
                again.id shouldBe first.id
                entryCount("rid") shouldBe 1L
                accounting { postJournalEntry(input(LocalDate(2025, 3, 1), "rid", "11.00", requestId = id)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<JournalRequestIdConflictException>()
                accounting(second) { postJournalEntry(input(LocalDate(2025, 3, 1), "rid", requestId = id)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<JournalRequestIdConflictException>()
                accounting { postJournalEntry(input(LocalDate(2025, 3, 1), "rid", requestId = "not-a-uuid")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                entryCount("rid") shouldBe 1L
            }
        }

        test("a draft must not carry a zero amount") {
            app {
                accounting { saveDraftEntry(input(LocalDate(2025, 3, 1), "zero", "0.00")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                entryCount("zero") shouldBe 0L
            }
        }

        test("close needs two people, oldest year first; every booking path respects the lock; only an admin reopens") {
            app {
                accounting { postJournalEntry(input(LocalDate(2024, 6, 1), "y2024")) }.getOrThrow()
                val oldDraft = accounting { saveDraftEntry(input(LocalDate(2024, 7, 1), "draft2024")) }.getOrThrow()

                fiscal { requestFiscalYearClose(year = 2025, note = null, expectedVersion = null) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalYearNotClosableException>()
                    .reason shouldBe "NOT_OLDEST_OPEN"
                fiscal { requestFiscalYearClose(year = OrganizationTimeZone.today().year, note = null, expectedVersion = null) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalYearNotClosableException>()
                    .reason shouldBe "YEAR_NOT_ENDED"

                val requested = fiscal { requestFiscalYearClose(year = 2024, note = "bitte prüfen", expectedVersion = null) }.getOrThrow()
                requested.state shouldBe FiscalYearState.CLOSE_REQUESTED
                requested.canConfirm shouldBe false
                requested.canWithdraw shouldBe true
                fiscal { requestFiscalYearClose(year = 2024, note = null, expectedVersion = null) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalYearStateChangedException>()
                fiscal { confirmFiscalYearClose(year = 2024, expectedVersion = requested.version!!) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalYearFourEyesException>()
                fiscal(second) { rejectFiscalYearClose(year = 2024, reason = "kurz", expectedVersion = requested.version!!) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                val preview = fiscal(second) { getFiscalYearClosePreview(2024) }.getOrThrow()
                preview.postedCount shouldBe 1
                preview.draftCount shouldBe 1
                preview.unbalancedPostedCount shouldBe 0
                preview.changedSinceRequest shouldBe false

                val closed = fiscal(second) { confirmFiscalYearClose(year = 2024, expectedVersion = requested.version!!) }.getOrThrow()
                closed.state shouldBe FiscalYearState.CLOSED
                accounting { getFiscalLock() }.getOrThrow().lockedThrough shouldBe LocalDate(2024, 12, 31)
                fiscal(second) { confirmFiscalYearClose(year = 2024, expectedVersion = requested.version!!) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalYearStateChangedException>()

                accounting { postJournalEntry(input(LocalDate(2024, 12, 31), "locked-post")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalPeriodLockedException>()
                    .lockedThrough shouldBe "2024-12-31"
                accounting { saveDraftEntry(input(LocalDate(2024, 12, 31), "locked-draft")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalPeriodLockedException>()
                accounting { postDraftEntry(oldDraft.id) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalPeriodLockedException>()
                    .draft shouldBe true
                runCatching {
                    transaction {
                        ContributionPostingBridge.postContributionPayment(
                            contributionId = Uuid.random(),
                            paidAmount = BigDecimal("5.00"),
                            paidAt = LocalDateTime(2024, 5, 5, 0, 0),
                            source = ContributionPaymentMethod.MANUAL,
                            providerFee = null,
                            actorMemberId = treasurer,
                            actorRole = AccountRole.TREASURER,
                            voucherReference = null,
                        )
                    }
                }.exceptionOrNull().shouldBeInstanceOf<FiscalPeriodLockedException>()
                entryCount("locked-post") shouldBe 0L
                accounting { postJournalEntry(input(LocalDate(2025, 1, 1), "first-open-day")) }.getOrThrow()

                fiscal {
                    reopenFiscalYear(
                        year = 2024,
                        reason = "Nachbuchung erforderlich",
                        typedYear = 2024,
                        expectedVersion = closed.version!!,
                    )
                }.exceptionOrNull()
                    .shouldBeInstanceOf<ForbiddenException>()
                fiscal(
                    admin,
                ) {
                    reopenFiscalYear(
                        year = 2024,
                        reason = "Nachbuchung erforderlich",
                        typedYear = 2023,
                        expectedVersion = closed.version!!,
                    )
                }.exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                val reopened =
                    fiscal(admin) {
                        reopenFiscalYear(
                            year = 2024,
                            reason = "Nachbuchung erforderlich",
                            typedYear = 2024,
                            expectedVersion = closed.version!!,
                        )
                    }.getOrThrow()
                reopened.state shouldBe FiscalYearState.REOPENED
                accounting { getFiscalLock() }.getOrThrow().lockedThrough shouldBe null
                accounting { postDraftEntry(oldDraft.id) }.getOrThrow().status shouldBe JournalEntryStatus.POSTED

                // Close again: request, withdraw, request, confirm by the second person.
                val again = fiscal { requestFiscalYearClose(year = 2024, note = null, expectedVersion = reopened.version) }.getOrThrow()
                val withdrawn = fiscal { withdrawFiscalYearClose(year = 2024, expectedVersion = again.version!!) }.getOrThrow()
                withdrawn.state shouldBe FiscalYearState.OPEN
                val third = fiscal { requestFiscalYearClose(year = 2024, note = null, expectedVersion = withdrawn.version) }.getOrThrow()
                fiscal(second) { confirmFiscalYearClose(year = 2024, expectedVersion = third.version!!) }.getOrThrow()
                accounting { getFiscalLock() }.getOrThrow().lockedThrough shouldBe LocalDate(2024, 12, 31)
                val overview = fiscal { getFiscalYearOverview() }.getOrThrow()
                overview.years.first { it.year == 2025 }.canRequest shouldBe true
            }
        }

        test("reversal mirrors the entry, leaves the original untouched and can happen only once") {
            app {
                // The original lies in the closed year 2024; the reversal is dated in an open one.
                val original =
                    transaction {
                        JournalEntryTable
                            .selectAll()
                            .where { JournalEntryTable.description eq "y2024" }
                            .single()[JournalEntryTable.id]
                            .toString()
                    }
                val before = rowText(original)
                accounting { reverseJournalEntry(reversal(original, LocalDate(2024, 12, 15))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalPeriodLockedException>()
                accounting { reverseJournalEntry(reversal(original, LocalDate(2024, 5, 31))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ReversalDateInvalidException>()
                    .reason shouldBe "BEFORE_ORIGINAL"
                accounting { reverseJournalEntry(reversal(original, LocalDate(2999, 1, 1))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ReversalDateInvalidException>()
                    .reason shouldBe "IN_FUTURE"
                accounting { reverseJournalEntry(reversal(original, reason = "zu kurz")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()

                val id = Uuid.random().toString()
                val result = accounting { reverseJournalEntry(reversal(original, requestId = id)) }.getOrThrow()
                rowText(original) shouldBe before
                result.reversal.reversalOfEntryId shouldBe original
                result.reversal.origin shouldBe "REVERSAL"
                result.reversal.reversible shouldBe false
                result.original.reversedByEntryId shouldBe result.reversal.id
                result.original.notReversibleReason shouldBe "ALREADY_REVERSED"
                result.reversal.postings
                    .map { it.side }
                    .toSet() shouldBe setOf(PostingSide.DEBIT, PostingSide.CREDIT)
                result.reversal.postings
                    .single { it.ledgerAccountId == bank.toString() }
                    .side shouldBe PostingSide.CREDIT
                accounting { reverseJournalEntry(reversal(original, requestId = id)) }.getOrThrow().reversal.id shouldBe
                    result.reversal.id
                accounting { reverseJournalEntry(reversal(original)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<JournalEntryAlreadyReversedException>()
                accounting { reverseJournalEntry(reversal(result.reversal.id)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ReversalOfReversalException>()

                val all = accounting { listJournalPage(JournalPageQuery(limit = 200)) }.getOrThrow()
                val hidden = accounting { listJournalPage(JournalPageQuery(limit = 2, hideReversed = true)) }.getOrThrow()
                hidden.totalCount shouldBe all.totalCount - 2
                hidden.entries.size shouldBe 2
                val hiddenIds =
                    accounting { listJournalPage(JournalPageQuery(limit = 200, hideReversed = true)) }.getOrThrow().entries.map { it.id }
                hiddenIds shouldNotContain original
                hiddenIds shouldNotContain result.reversal.id
                all.entries.map { it.id } shouldContain original
            }
        }

        test("a donation is reversed only in its own year and then leaves the single donation lists") {
            app {
                val donor = member("fc-donor@example.org", AccountRole.MEMBER)
                transaction {
                    OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                        it[isPoliticalParty] = true
                    }
                }
                val old = accounting { postJournalEntry(input(LocalDate(2025, 12, 1), "don-old", donor = donor)) }.getOrThrow()
                accounting { reverseJournalEntry(reversal(old.id)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ReversalDateInvalidException>()
                    .reason shouldBe "OTHER_YEAR_FOR_DONATION"
                val today = OrganizationTimeZone.today()
                val current = accounting { postJournalEntry(input(today, "don-now", "20000.00", donor = donor)) }.getOrThrow()

                suspend fun listed() = accounting { getDonationDutyReport(today.year) }.getOrThrow().toString().contains(donor.toString())
                listed() shouldBe true
                accounting { reverseJournalEntry(reversal(current.id)) }.getOrThrow()
                listed() shouldBe false
            }
        }

        test("entries of other workflows are refused, also old ones recognised by their voucher") {
            app {
                transaction {
                    ContributionPostingBridge.postContributionPayment(
                        contributionId = Uuid.random(),
                        paidAmount = BigDecimal("7.00"),
                        paidAt = LocalDateTime(2025, 5, 5, 0, 0),
                        source = ContributionPaymentMethod.MANUAL,
                        providerFee = null,
                        actorMemberId = treasurer,
                        actorRole = AccountRole.TREASURER,
                        voucherReference = "CONTRIB-${Uuid.random()}",
                    )
                }.shouldNotBeNull().let { bridged ->
                    accounting { reverseJournalEntry(reversal(bridged.toString())) }
                        .exceptionOrNull()
                        .shouldBeInstanceOf<SourceOwnedJournalEntryException>()
                        .origin shouldBe "CONTRIBUTION"
                    transaction { JournalEntryTable.update({ JournalEntryTable.id eq bridged }) { it[origin] = null } }
                    accounting { getJournalEntry(bridged.toString()) }.getOrThrow().origin shouldBe "CONTRIBUTION"
                }
            }
        }

        test("the consistency check reports an unbalanced entry and changes nothing") {
            val id = Uuid.random()
            val before = transaction { JournalConsistency.countUnbalancedPostedEntries() }
            transaction {
                JournalEntryTable.insert {
                    it[JournalEntryTable.id] = id
                    it[entryDate] = LocalDate(2025, 4, 4)
                    it[description] = "broken"
                    it[createdBy] = treasurer
                    it[status] = JournalEntryStatus.POSTED
                    it[createdAt] = LocalDateTime(2025, 4, 4, 0, 0)
                }
            }
            transaction { JournalConsistency.countUnbalancedPostedEntries() } shouldBe before + 1
            transaction { JournalConsistency.countUnbalancedPostedEntries(from = LocalDate(2030, 1, 1)) } shouldBe 0L
            transaction { JournalConsistency.countNonPositivePostings() } shouldBe 0L
            entryCount("broken") shouldBe 1L
        }

        test("parallel calls: one entry per request id, one reversal per entry").config(enabled = concurrency) {
            app {
                val id = Uuid.random().toString()
                // Both calls run inside one request, so they really overlap.
                val ids =
                    accounting {
                        coroutineScope {
                            List(4) { async(Dispatchers.IO) { postJournalEntry(input(LocalDate(2025, 8, 1), "race", requestId = id)) } }
                                .awaitAll()
                        }
                    }.getOrThrow().map { it.id }
                ids.toSet().size shouldBe 1
                entryCount("race") shouldBe 1L
                val outcomes =
                    accounting {
                        coroutineScope {
                            List(4) { async(Dispatchers.IO) { runCatching { reverseJournalEntry(reversal(ids.first())) } } }.awaitAll()
                        }
                    }.getOrThrow()
                outcomes.count { it.isSuccess } shouldBe 1
                outcomes.mapNotNull { it.exceptionOrNull() }.forEach { it.shouldBeInstanceOf<JournalEntryAlreadyReversedException>() }
                transaction {
                    JournalEntryReversalTable
                        .selectAll()
                        .where { JournalEntryReversalTable.reversedEntryId eq Uuid.parse(ids.first()) }
                        .count()
                } shouldBe 1L
            }
        }

        test("confirming while bookings run: nothing dated in the closed year commits after the close").config(enabled = concurrency) {
            app {
                val row = fiscal { requestFiscalYearClose(year = 2025, note = null, expectedVersion = null) }.getOrThrow()
                val bookings =
                    attempt(second) { call ->
                        coroutineScope {
                            val posts =
                                List(8) { n ->
                                    async(Dispatchers.IO) {
                                        runCatching { AccountingService(call).postJournalEntry(input(LocalDate(2025, 9, 1), "close-$n")) }
                                    }
                                }
                            val close =
                                async(
                                    Dispatchers.IO,
                                ) { FiscalYearCloseService(call).confirmFiscalYearClose(year = 2025, expectedVersion = row.version!!) }
                            close.await() to posts.awaitAll()
                        }
                    }.getOrThrow()
                bookings.second.mapNotNull { it.exceptionOrNull() }.forEach { it.shouldBeInstanceOf<FiscalPeriodLockedException>() }
                // The counts of the confirm event include every booking that got through: it was committed before the close.
                val committed = bookings.second.count { it.isSuccess }
                val after = fiscal { getFiscalYearClosePreview(2025) }.getOrThrow()
                after.postedCount shouldBe bookings.first.postedCount
                (committed <= after.postedCount) shouldBe true
                accounting { postJournalEntry(input(LocalDate(2025, 9, 1), "after-close")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FiscalPeriodLockedException>()
                after.postedCount shouldNotBe 0
            }
        }
    })
