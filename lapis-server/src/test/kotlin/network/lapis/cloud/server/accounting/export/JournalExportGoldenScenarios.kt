package network.lapis.cloud.server.accounting.export

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Semaphore
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.accounting.datev.DatevBuchungsstapelWriter
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.partg.PartgFixtures
import network.lapis.cloud.server.partg.partgTestApplication
import network.lapis.cloud.server.routes.registerPartgReportExportRoutes
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.PostingSide
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * V1.9.393 -- the DATEV file and the journal CSV of a fixed seed stay byte-identical. The golden files under
 * `src/test/resources/golden/journal-export/` were generated on master e063f4988, BEFORE the bounded-lists change.
 * Every id, date and text of the seed is fixed; the DATEV header fields that depend on the instance (time, names,
 * numbers) are pinned on the request. The year 2002 is used by no other spec.
 */
abstract class JournalExportGoldenScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = PartgFixtures()
        val chapterId = Uuid.parse("0e000000-0000-4000-8000-000000000001")
        val bankId = Uuid.parse("0e000000-0000-4000-8000-000000000002")
        val incomeId = Uuid.parse("0e000000-0000-4000-8000-000000000003")
        val entryIds = (1..6).map { Uuid.parse("0e000000-0000-4000-8000-0000000001%02d".format(it)) }
        var adminId: Uuid? = null

        fun cleanSeed() {
            transaction {
                PostingTable.deleteWhere { PostingTable.journalEntryId inList entryIds }
                JournalEntryTable.deleteWhere { JournalEntryTable.id inList entryIds }
                LedgerAccountTable.deleteWhere { LedgerAccountTable.id inList listOf(bankId, incomeId) }
                RegionalChapterTable.deleteWhere { RegionalChapterTable.id inList listOf(chapterId) }
            }
        }

        fun seed(creator: Uuid) {
            transaction {
                RegionalChapterTable.insert {
                    it[id] = chapterId
                    it[name] = "Golden Gliederung"
                    it[nameKey] = "golden gliederung"
                    it[createdAt] = LocalDateTime(2002, 1, 1, 0, 0)
                }
                listOf(
                    Triple(bankId, "99871", LedgerAccountType.ASSET),
                    Triple(incomeId, "99872", LedgerAccountType.INCOME),
                ).forEach { (accountId, number, accountType) ->
                    LedgerAccountTable.insert {
                        it[id] = accountId
                        it[accountNumber] = number
                        it[name] = "Golden-Konto $number"
                        it[accountClass] = 9
                        it[type] = accountType
                        it[active] = true
                        it[reserveType] = null
                        it[isCashRegister] = false
                    }
                }
                entryIds.forEachIndexed { index, entryId ->
                    // two entries per day: ties on the date, broken by voucher (CSV) and id (DATEV)
                    val date = LocalDate(2002, 3, 1 + index / 2)
                    JournalEntryTable.insert {
                        it[id] = entryId
                        it[entryDate] = date
                        it[description] = "Golden Buchung $index; Müller \"Spende\" =1+1"
                        it[voucherReference] = if (index % 3 == 0) null else "GB-${9 - index}"
                        it[createdBy] = creator
                        it[status] = JournalEntryStatus.POSTED
                        it[postedAt] = LocalDateTime(2002, 3, 10, 9, 0)
                        it[createdAt] = LocalDateTime(2002, 3, 10, 8, index)
                        it[regionalChapterId] = chapterId
                    }
                    listOf(bankId to PostingSide.DEBIT, incomeId to PostingSide.CREDIT).forEachIndexed { line, (account, postingSide) ->
                        PostingTable.insert {
                            it[id] = Uuid.parse("0e000000-0000-4000-8000-000000%02d%04d".format(index + 2, line))
                            it[journalEntryId] = entryId
                            it[ledgerAccountId] = account
                            it[side] = postingSide
                            it[amount] = BigDecimal("${1000 + index}.0$index")
                            it[sphere] = GemeinnuetzigkeitSphere.IDEELLER_BEREICH
                            it[costCenterId] = null
                        }
                    }
                }
            }
        }

        fun golden(name: String): ByteArray =
            checkNotNull(JournalExportGoldenScenarios::class.java.getResourceAsStream("/golden/journal-export/$name")) {
                "golden file $name is missing"
            }.use { it.readBytes() }

        fun assertGolden(
            name: String,
            actual: ByteArray,
        ) {
            java.io
                .File("build/golden-actual")
                .apply { mkdirs() }
                .resolve(name)
                .writeBytes(actual)
            val sha = { bytes: ByteArray -> MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } }
            sha(actual) shouldBe sha(golden(name))
        }

        beforeSpec {
            db.activate()
            if (!db.isPostgres) DevSeedData.seedIfEmpty(force = true)
            fx.setParty(true)
            cleanSeed()
            val admin = fx.member(label = "golden-admin", role = AccountRole.ADMIN)
            adminId = admin
            seed(admin)
        }
        installLaneGuards(db = db, checkDeadlocks = false)
        afterSpec {
            cleanSeed()
            fx.cleanUp()
            db.deactivate()
        }

        test("the DATEV Buchungsstapel of the fixed seed is byte-identical") {
            val bytes =
                transaction {
                    val request =
                        buildJournalExportRequest(
                            from = LocalDate(2002, 1, 1),
                            to = LocalDate(2002, 12, 31),
                            exportedBy = "Golden",
                        ).copy(
                            beraterNummer = 1001,
                            mandantNummer = 1,
                            organizationName = "Golden Verein",
                            generatedAt = LocalDateTime(2003, 1, 2, 3, 4, 5),
                        )
                    val plan = DatevBuchungsstapelWriter.plan(request)
                    plan.blockers shouldBe emptyList()
                    DatevBuchungsstapelWriter.render(request = request, plan = plan)
                }
            assertGolden("datev.csv", bytes)
        }

        test("the PartG journal CSV of the fixed seed is byte-identical") {
            val routes: io.ktor.server.routing.Route.() -> Unit = {
                registerPartgReportExportRoutes(
                    rateLimiter = FederationInboxRateLimiter(maxRequests = 100, window = 60.minutes),
                    concurrency = Semaphore(1),
                )
            }
            partgTestApplication(fixtures = fx, routes = routes) {
                val response =
                    client.get("/api/partg-report/export/journal.csv?year=2002&unit=STATE:$chapterId") {
                        header("X-Member-Id", adminId.toString())
                    }
                response.status shouldBe HttpStatusCode.OK
                assertGolden("journal.csv", response.readRawBytes())
            }
        }
    })
