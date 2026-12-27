package network.lapis.cloud.server.accounting.audit

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.IsolatedH2Database
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.AccountingService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PostingInput
import network.lapis.cloud.shared.domain.PostingSide
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.uuid.Uuid

/** V1.9.400 -- the database a finance audit scenario owns alone (the settings row and the register are global state). */
internal interface AuditScenarioDb {
    fun activate()

    fun deactivate()
}

internal class AuditPrivateH2 : AuditScenarioDb {
    private var previous: Database? = null
    private var own: Database? = null

    override fun activate() {
        DatabaseConfig.connect()
        previous = TransactionManager.defaultDatabase
        val database = IsolatedH2Database.create()
        own = database
        TransactionManager.defaultDatabase = database
    }

    override fun deactivate() {
        TransactionManager.defaultDatabase = previous
        own?.let { TransactionManager.closeAndUnregister(it) }
    }
}

internal class AuditPrivatePostgres : AuditScenarioDb {
    private val database = TestDatabase.Postgres()

    override fun activate() = database.activate()

    override fun deactivate() = database.deactivate()
}

/** Members, accounts and a call harness for the V1.9.400 scenarios. */
internal class FinanceAuditFixture {
    var bank: Uuid = Uuid.random()
    var income: Uuid = Uuid.random()
    var expense: Uuid = Uuid.random()
    private var action: suspend (ApplicationCall) -> Unit = {}
    private var counter = 0

    fun setUp() {
        bank = account(number = "9901", type = LedgerAccountType.ASSET)
        income = account(number = "9902", type = LedgerAccountType.INCOME)
        expense = account(number = "9903", type = LedgerAccountType.EXPENSE)
        transaction {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[taxExemptionAuthority] = "Musterstadt"
                it[taxExemptionDate] = LocalDate(2024, 1, 1)
                it[paymentBankAccountId] = bank
                it[contributionIncomeAccountId] = income
            }
        }
    }

    fun member(
        role: AccountRole = AccountRole.MEMBER,
        status: MemberStatus = MemberStatus.ACTIVE,
        address: Boolean = true,
        name: String? = null,
    ): Uuid {
        val id = Uuid.random()
        val number = ++counter
        transaction {
            MemberTable.insert {
                it[MemberTable.id] = id
                it[displayName] = name ?: "Person $number ${id.toString().take(8)}"
                it[email] = "audit-$number-${id.toString().take(8)}@example.org"
                it[MemberTable.status] = status
                it[joinedAt] = LocalDate(2020, 1, 1)
                it[membershipTierId] = null
                if (address) {
                    it[street] = "Teststrasse 1"
                    it[postalCode] = "38100"
                    it[city] = "Braunschweig"
                    it[country] = "Deutschland"
                }
            }
            AccountTable.insert {
                it[AccountTable.id] = Uuid.random()
                it[memberId] = id
                it.legacyAccountRole(role = role)
            }
        }
        return id
    }

    private fun account(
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

    fun journalInput(
        date: LocalDate,
        description: String,
        amount: String = "10.00",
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
    )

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
        who: Uuid,
        block: suspend AccountingService.() -> T,
    ): Result<T> = attempt(who = who) { AccountingService(it).block() }
}
