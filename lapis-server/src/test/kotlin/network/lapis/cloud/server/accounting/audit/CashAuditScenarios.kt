package network.lapis.cloud.server.accounting.audit

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OpenItemSettlementTable
import network.lapis.cloud.server.db.generated.OpenItemTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.db.generated.RegionalChapterTreasurerTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.routes.registerDonationReceiptRoutes
import network.lapis.cloud.server.rpc.AuditLogService
import network.lapis.cloud.server.rpc.CashAuditService
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.AuditLogListQuery
import network.lapis.cloud.shared.domain.CashAuditChainOutcome
import network.lapis.cloud.shared.domain.CashAuditGrantInput
import network.lapis.cloud.shared.domain.CashAuditJournalQuery
import network.lapis.cloud.shared.domain.CashAuditLogQuery
import network.lapis.cloud.shared.domain.CashAuditOpenItemDto
import network.lapis.cloud.shared.domain.CashAuditPageQuery
import network.lapis.cloud.shared.domain.CashAuditRevokeInput
import network.lapis.cloud.shared.domain.CashAuditSignOffInput
import network.lapis.cloud.shared.domain.CashAuditVerdict
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.OpenItemDirection
import network.lapis.cloud.shared.domain.OpenItemSettlementKind
import network.lapis.cloud.shared.domain.OpenItemStatus
import network.lapis.cloud.shared.rpc.CashAuditGrantChangedException
import network.lapis.cloud.shared.rpc.CashAuditGrantExistsException
import network.lapis.cloud.shared.rpc.CashAuditGrantUnavailableException
import network.lapis.cloud.shared.rpc.CashAuditTargetNotEligibleException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.400 -- the cash audit access end to end. Tests run in order against one private database. */
internal abstract class CashAuditScenarios(
    private val database: () -> Unit,
    private val closeDatabase: () -> Unit,
) : FunSpec({
        val fx = FinanceAuditFixture()
        val year = LocalDate(2025, 1, 1).year
        lateinit var board: Uuid
        lateinit var treasurer: Uuid
        lateinit var auditor: Uuid
        lateinit var otherAuditor: Uuid
        lateinit var grantId: String
        lateinit var entryOfYear: String
        lateinit var entryOfOtherYear: String

        beforeSpec {
            database()
            fx.setUp()
            board = fx.member(role = AccountRole.BOARD)
            treasurer = fx.member(role = AccountRole.TREASURER)
            auditor = fx.member(name = "Geheimname Pruefer")
            otherAuditor = fx.member()
        }
        afterSpec { closeDatabase() }

        val progress = CashAuditChainProgress()
        var readLimiter = FederationInboxRateLimiter(maxRequests = 1_000, window = 1.minutes)

        suspend fun <T> ApplicationTestBuilder.cash(
            who: Uuid,
            chainWindow: Long = 10_000L,
            block: suspend CashAuditService.() -> T,
        ): Result<T> =
            with(fx) {
                attempt(who = who) {
                    CashAuditService(
                        call = it,
                        rateLimiter = FederationInboxRateLimiter(maxRequests = 1_000, window = 1.minutes),
                        readRateLimiter = readLimiter,
                        chainRateLimiter = FederationInboxRateLimiter(maxRequests = 1_000, window = 1.minutes),
                        chainProgress = progress,
                        chainWindow = chainWindow,
                    ).block()
                }
            }

        fun today() = OrganizationTimeZone.today()

        fun input(
            member: Uuid,
            fiscalYear: Int = year,
            until: LocalDate = today().plus(DatePeriod(months = 3)),
        ) = CashAuditGrantInput(memberId = member.toString(), fiscalYear = fiscalYear, validUntil = until)

        test("setup: entries of two years") {
            fx.app {
                with(fx) {
                    entryOfYear =
                        accounting(who = treasurer) {
                            postJournalEntry(journalInput(date = LocalDate(year, 3, 1), description = "Im Pruefjahr", amount = "100.00"))
                        }.getOrThrow()
                            .id
                    entryOfOtherYear =
                        accounting(
                            who = treasurer,
                        ) { postJournalEntry(journalInput(date = LocalDate(year - 1, 3, 1), description = "Vorjahr", amount = "50.00")) }
                            .getOrThrow()
                            .id
                }
            }
        }

        test("grant: only eligible members, at most twelve months, one valid grant per year") {
            fx.app {
                cash(treasurer) { grantCashAudit(input(auditor)) }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
                cash(auditor) { grantCashAudit(input(otherAuditor)) }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
                listOf(board, treasurer, fx.member(role = AccountRole.ADMIN)).forEach { officer ->
                    cash(board) { grantCashAudit(input(officer)) }
                        .exceptionOrNull()
                        .shouldBeInstanceOf<CashAuditTargetNotEligibleException>()
                }
                cash(board) { grantCashAudit(input(fx.member(status = MemberStatus.WITHDRAWN))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<CashAuditTargetNotEligibleException>()
                cash(board) { grantCashAudit(input(auditor, until = today().plus(DatePeriod(months = 13)))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FormRefusalException>()
                    .code shouldBe "TOO_LONG"
                cash(board) { grantCashAudit(input(auditor, until = today().minus(DatePeriod(days = 1)))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FormRefusalException>()
                    .code shouldBe "END_BEFORE_START"
                cash(board) { grantCashAudit(input(auditor, until = today())) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FormRefusalException>()
                    .code shouldBe "START_IN_PAST"

                grantId = cash(board) { grantCashAudit(input(auditor)) }.getOrThrow().id
                cash(board) { grantCashAudit(input(auditor)) }.exceptionOrNull().shouldBeInstanceOf<CashAuditGrantExistsException>()
                cash(treasurer) { listCashAuditGrants() }.getOrThrow().map { it.id } shouldContain grantId
                cash(board) { revokeCashAudit(CashAuditRevokeInput(grantId = grantId, version = 7, reason = "veraltet")) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<CashAuditGrantChangedException>()
            }
        }

        test("year scope: only the audited year is visible") {
            fx.app {
                val journal = cash(auditor) { auditJournalPage(grantId = grantId, query = CashAuditJournalQuery()) }.getOrThrow()
                journal.entries.map { it.id } shouldContainExactlyInAnyOrder listOf(entryOfYear)
                cash(auditor) { auditJournalEntry(grantId = grantId, entryId = entryOfOtherYear) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<NotFoundException>()
                cash(auditor) { auditJournalEntry(grantId = grantId, entryId = entryOfYear) }.getOrThrow().description shouldBe
                    "Im Pruefjahr"
                val accounts = cash(auditor) { auditAccounts(grantId) }.getOrThrow().associateBy { it.accountNumber }
                accounts.getValue("9902").openingBalance.toPlainString() shouldBe "50.00"
                accounts.getValue("9902").closingBalance.toPlainString() shouldBe "150.00"
                accounts.getValue("9902").creditTotal.toPlainString() shouldBe "100.00"
                cash(auditor) { auditCostCenters(grantId) }.getOrThrow()
                cash(auditor) { auditBankLines(grantId = grantId, query = CashAuditPageQuery()) }.getOrThrow().lines shouldBe emptyList()
                cash(auditor) { auditOpenItems(grantId = grantId, query = CashAuditPageQuery()) }.getOrThrow().items shouldBe emptyList()
                // The log shows the finance entries written this year, never an actor or a snapshot.
                val log = cash(auditor) { auditLog(grantId = grantId, query = CashAuditLogQuery()) }.getOrThrow()
                log.forEach { (it.entityType != AuditEntityType.CASH_AUDIT_GRANT) shouldBe true }
            }
        }

        test("access: foreign, unknown, expired, not yet valid, office and status") {
            fx.app {
                cash(otherAuditor) { auditAccounts(grantId) }.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
                cash(auditor) { auditAccounts(Uuid.random().toString()) }.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()

                fun window(
                    from: LocalDate,
                    until: LocalDate,
                ) = transaction {
                    CashAuditGrantTable.update({ CashAuditGrantTable.id eq Uuid.parse(grantId) }) {
                        it[validFrom] = from
                        it[validUntil] = until
                    }
                }

                suspend fun reason(): String? =
                    (cash(auditor) { auditAccounts(grantId) }.exceptionOrNull() as? CashAuditGrantUnavailableException)?.reason

                window(today().minus(DatePeriod(days = 10)), today().minus(DatePeriod(days = 1)))
                reason() shouldBe "EXPIRED"
                window(today().plus(DatePeriod(days = 1)), today().plus(DatePeriod(days = 5)))
                reason() shouldBe "NOT_YET_VALID"
                window(today(), today())
                reason().shouldBeNull()

                fun role(value: AccountRole) =
                    transaction { AccountTable.update({ AccountTable.memberId eq auditor }) { it[AccountTable.role] = value } }
                role(AccountRole.TREASURER)
                reason() shouldBe "NO_LONGER_ELIGIBLE"
                role(AccountRole.MEMBER)

                val chapter = Uuid.random()
                transaction {
                    RegionalChapterTable.insert {
                        it[id] = chapter
                        it[name] = "Nord"
                        it[nameKey] = "nord"
                        it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                    }
                    RegionalChapterTreasurerTable.insert {
                        it[id] = Uuid.random()
                        it[memberId] = auditor
                        it[regionalChapterId] = chapter
                        it[grantedAt] = LocalDateTime(2026, 1, 1, 0, 0)
                        it[grantedByMemberId] = null
                        it[revokedAt] = null
                        it[activeKey] = "$auditor:$chapter"
                    }
                }
                reason() shouldBe "NO_LONGER_ELIGIBLE"
                transaction {
                    RegionalChapterTreasurerTable.update({ RegionalChapterTreasurerTable.memberId eq auditor }) {
                        it[revokedAt] = LocalDateTime(2026, 2, 1, 0, 0)
                        it[activeKey] = null
                    }
                    MemberTable.update({ MemberTable.id eq auditor }) { it[status] = MemberStatus.WITHDRAWN }
                }
                reason() shouldBe "NO_LONGER_ELIGIBLE"
                transaction { MemberTable.update({ MemberTable.id eq auditor }) { it[status] = MemberStatus.ACTIVE } }
                window(today(), today().plus(DatePeriod(months = 3)))
                reason().shouldBeNull()
            }
        }

        test("an auditor has no write path and no finance read outside the audit service") {
            fx.app {
                with(fx) {
                    val before = transaction { JournalEntryTable.selectAll().count() }
                    listOf(
                        accounting(who = auditor) { postJournalEntry(journalInput(date = LocalDate(year, 4, 1), description = "boese")) },
                        accounting(who = auditor) { saveDraftEntry(journalInput(date = LocalDate(year, 4, 1), description = "boese")) },
                        accounting(who = auditor) {
                            reverseJournalEntry(
                                JournalEntryReversalInput(entryId = entryOfYear, reversalDate = today(), reason = "gar nicht erlaubt"),
                            )
                        },
                        accounting(who = auditor) { getJournalEntry(entryOfYear) },
                        attempt(who = auditor) { AuditLogService(it).listAuditLog(AuditLogListQuery()) },
                    ).forEach { it.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>() }
                    transaction { JournalEntryTable.selectAll().count() } shouldBe before
                }
            }
        }

        test("chain check over several windows: the cursor carries over, a forged one restarts, the boundary link is checked") {
            fx.app {
                val reviewer = fx.member()
                val id = cash(board) { grantCashAudit(input(reviewer, fiscalYear = today().year)) }.getOrThrow().id

                suspend fun check(cursor: Long?) =
                    cash(who = reviewer, chainWindow = 2L) { verifyCashAuditChainWindow(grantId = id, cursor = cursor) }.getOrThrow()

                val first = check(null)
                first.outcome shouldBe CashAuditChainOutcome.IN_PROGRESS
                first.checked shouldBe 2
                val boundary = requireNotNull(first.nextCursor)
                // An invented cursor starts again at the beginning instead of skipping.
                check(boundary + 3).nextCursor shouldBe boundary

                var window = check(boundary)
                window.checked shouldBe minOf(4, window.total)
                var calls = 2
                while (window.outcome == CashAuditChainOutcome.IN_PROGRESS) {
                    window = check(window.nextCursor)
                    calls++
                }
                window.outcome shouldBe CashAuditChainOutcome.OK
                window.checked shouldBe window.total
                calls shouldBe (window.total + 1) / 2

                // The last entry of window 1 changes after window 1 passed: only the link into window 2 can see it.
                check(null).nextCursor shouldBe boundary

                fun hashAtBoundary(value: String) =
                    transaction {
                        AuditLogEntryTable.update({ AuditLogEntryTable.sequenceNumber eq boundary }) { it[entryHash] = value }
                    }
                val original =
                    transaction {
                        AuditLogEntryTable
                            .selectAll()
                            .where { AuditLogEntryTable.sequenceNumber eq boundary }
                            .single()[AuditLogEntryTable.entryHash]
                    }
                hashAtBoundary("f".repeat(original.length))
                check(boundary).outcome shouldBe CashAuditChainOutcome.BROKEN
                hashAtBoundary(original)
            }
        }

        test("chain check: intact, then broken; the answer never names a sequence number, the audit entry does") {
            fx.app {
                val ok = cash(auditor) { verifyCashAuditChainWindow(grantId = grantId, cursor = null) }.getOrThrow()
                // The audited year is past, but the books were written now: nothing of the log lies in it.
                ok.outcome shouldBe CashAuditChainOutcome.OK

                val current = cash(board) { grantCashAudit(input(otherAuditor, fiscalYear = today().year)) }.getOrThrow()
                val intact = cash(otherAuditor) { verifyCashAuditChainWindow(grantId = current.id, cursor = 123L) }.getOrThrow()
                intact.outcome shouldBe CashAuditChainOutcome.OK
                (intact.total > 0) shouldBe true
                intact.checked shouldBe intact.total

                transaction {
                    val victim =
                        AuditLogEntryTable
                            .selectAll()
                            .orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.ASC)
                            .limit(1)
                            .single()
                    AuditLogEntryTable.update({ AuditLogEntryTable.id eq victim[AuditLogEntryTable.id] }) {
                        it[afterSnapshot] = "{\"manipuliert\":true}"
                    }
                }
                val broken = cash(otherAuditor) { verifyCashAuditChainWindow(grantId = current.id, cursor = null) }.getOrThrow()
                broken.outcome shouldBe CashAuditChainOutcome.BROKEN
                broken.nextCursor.shouldBeNull()
                val recorded =
                    transaction {
                        AuditLogEntryTable
                            .selectAll()
                            .where { AuditLogEntryTable.entityType eq AuditEntityType.CASH_AUDIT_CHAIN_CHECK }
                            .orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.DESC)
                            .limit(1)
                            .single()[AuditLogEntryTable.afterSnapshot]!!
                    }
                recorded.contains("brokenAtSequenceNumber") shouldBe true
            }
        }

        test("the audit note is given exactly once and stays out of the audit log") {
            fx.app {
                val mine = cash(auditor) { listMyCashAuditGrants() }.getOrThrow().single { it.id == grantId }
                val note = "Vertraulicher Vermerktext"
                val input =
                    CashAuditSignOffInput(grantId = grantId, version = mine.version, verdict = CashAuditVerdict.OBJECTIONS, note = note)
                cash(otherAuditor) { submitCashAuditSignOff(input) }.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
                cash(auditor) { submitCashAuditSignOff(input) }.getOrThrow().signOffVerdict shouldBe CashAuditVerdict.OBJECTIONS
                cash(auditor) { submitCashAuditSignOff(input) }.exceptionOrNull().shouldBeInstanceOf<CashAuditGrantChangedException>()
                val snapshots =
                    transaction {
                        AuditLogEntryTable
                            .selectAll()
                            .where { AuditLogEntryTable.entityType eq AuditEntityType.CASH_AUDIT_GRANT }
                            .mapNotNull { it[AuditLogEntryTable.afterSnapshot] }
                    }
                snapshots.joinToString().shouldNotContain(note)
                snapshots.joinToString().shouldNotContain("Geheimname")
            }
        }

        test("auditor reads are throttled per member") {
            fx.app {
                val previous = readLimiter
                readLimiter = FederationInboxRateLimiter(maxRequests = 2, window = 1.minutes)
                try {
                    repeat(2) { cash(auditor) { auditAccounts(grantId) }.getOrThrow() }
                    listOf(
                        cash(auditor) { auditOpenItems(grantId = grantId, query = CashAuditPageQuery()) },
                        cash(auditor) { auditJournalPage(grantId = grantId, query = CashAuditJournalQuery()) },
                        cash(auditor) { auditLog(grantId = grantId, query = CashAuditLogQuery()) },
                    ).forEach { it.exceptionOrNull().shouldBeInstanceOf<RateLimitedException>() }
                } finally {
                    readLimiter = previous
                }
            }
        }

        test("the CSV export is throttled per member") {
            testApplication {
                application {
                    routing {
                        registerDonationReceiptRoutes(
                            storageRoot = File("build/tmp/cash-audit-csv"),
                            exportRateLimiter = FederationInboxRateLimiter(maxRequests = 2, window = 1.minutes),
                        )
                    }
                }
                val path = "/api/cash-audit/$grantId/journal.csv"
                repeat(2) { client.get(path) { header("X-Member-Id", auditor.toString()) }.status shouldBe HttpStatusCode.OK }
                client.get(path) { header("X-Member-Id", auditor.toString()) }.status shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("open items: SQL keyset over earlier years, settled and cancelled items filtered as of 31 December") {
            fx.app {
                fun item(
                    date: LocalDate,
                    settledOn: LocalDate? = null,
                    settledAmount: String = "10.00",
                    cancelled: Boolean = false,
                ): String {
                    val itemId = Uuid.random()
                    transaction {
                        OpenItemTable.insert {
                            it[id] = itemId
                            it[direction] = OpenItemDirection.RECEIVABLE
                            it[counterpartyName] = "Niemand"
                            it[counterpartyKey] = "niemand"
                            it[itemDate] = date
                            it[dueDate] = date
                            it[amount] = BigDecimal("10.00")
                            it[contraAccountId] = fx.income
                            it[sphere] = GemeinnuetzigkeitSphere.IDEELLER_BEREICH
                            it[status] = if (cancelled) OpenItemStatus.CANCELLED else OpenItemStatus.OPEN
                            it[createdByMemberId] = treasurer
                            it[createdAt] = LocalDateTime(2025, 1, 1, 0, 0)
                            if (cancelled) {
                                it[cancelledAt] = LocalDateTime(2025, 1, 2, 0, 0)
                                it[cancellationReason] = "Test"
                            }
                        }
                        if (settledOn != null) {
                            OpenItemSettlementTable.insert {
                                it[id] = Uuid.random()
                                it[openItemId] = itemId
                                it[kind] = OpenItemSettlementKind.PAYMENT
                                it[amount] = BigDecimal(settledAmount)
                                it[OpenItemSettlementTable.settledOn] = settledOn
                                it[createdByMemberId] = treasurer
                                it[createdAt] = LocalDateTime(2025, 1, 1, 0, 0)
                            }
                        }
                    }
                    return itemId.toString()
                }

                val stillOpen = item(LocalDate(year - 2, 5, 1))
                item(LocalDate(year - 2, 6, 1), settledOn = LocalDate(year - 1, 1, 1))
                item(LocalDate(year - 2, 7, 1), cancelled = true)
                val partly = item(LocalDate(year - 1, 5, 1), settledOn = LocalDate(year, 2, 1), settledAmount = "4.00")
                val settledLater = item(LocalDate(year - 1, 6, 1), settledOn = LocalDate(year + 1, 1, 5))
                val inYear = item(LocalDate(year, 5, 1), settledOn = LocalDate(year, 6, 1))
                item(LocalDate(year + 1, 1, 1))

                val seen = mutableListOf<CashAuditOpenItemDto>()
                var query = CashAuditPageQuery(limit = 1)
                do {
                    val page = cash(auditor) { auditOpenItems(grantId = grantId, query = query) }.getOrThrow()
                    seen += page.items
                    query = CashAuditPageQuery(afterDate = page.nextAfterDate, afterId = page.nextAfterId, limit = 1)
                } while (page.nextAfterId != null)
                seen.map { it.id } shouldBe listOf(stillOpen, partly, settledLater, inYear)
                seen.map { it.remainingAmount.toPlainString() } shouldBe listOf("10.00", "6.00", "10.00", "0.00")
            }
        }

        test("revoke is effective on the very next call and keeps the note") {
            fx.app {
                val grant = cash(board) { listCashAuditGrants() }.getOrThrow().single { it.id == grantId }
                cash(board) { revokeCashAudit(CashAuditRevokeInput(grantId = grantId, version = grant.version, reason = "Ende")) }
                    .getOrThrow()
                    .signOffVerdict shouldBe CashAuditVerdict.OBJECTIONS
                (cash(auditor) { auditAccounts(grantId) }.exceptionOrNull() as CashAuditGrantUnavailableException).reason shouldBe "REVOKED"
                cash(auditor) { listMyCashAuditGrants() }.getOrThrow().single { it.id == grantId }.signOffNote shouldBe
                    "Vertraulicher Vermerktext"
            }
        }
    })
