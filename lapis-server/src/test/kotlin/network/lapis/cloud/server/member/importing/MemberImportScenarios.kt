package network.lapis.cloud.server.member.importing

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.backup.WaveDatabase
import network.lapis.cloud.server.backup.newWaveDatabase
import network.lapis.cloud.server.backup.seedWaveAdmin
import network.lapis.cloud.server.bootstrap.MemberImportWriteException
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MemberStatusHistoryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.member.MemberStatusHistorySource
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MemberImportCheckDto
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.401 -- the database side of the web import, run on H2 and on PostgreSQL. */
internal object MemberImportScenarios {
    private const val HEADER = "Name;E-Mail;Status;Eintrittsdatum;Land;Titel\n"

    private val mapping =
        MemberImportMappingDto(
            columns = suggestMapping(HEADER.trim().split(";")),
            statusValues = mapOf("Mitglied" to MemberStatus.ACTIVE, "Freund" to MemberStatus.FRIEND),
        )

    private fun file(vararg lines: String): ByteArray = (HEADER + lines.joinToString("\n")).toByteArray(Charsets.UTF_8)

    private fun withDatabase(
        postgres: Boolean,
        block: (WaveDatabase, CurrentMember) -> Unit,
    ) {
        val wave = newWaveDatabase(postgres)
        try {
            block(wave, seedWaveAdmin(wave.database))
        } finally {
            wave.close()
        }
    }

    private fun check(
        wave: WaveDatabase,
        bytes: ByteArray,
    ): MemberImportCheckDto = MemberImportService.check(bytes = bytes, dto = mapping, database = wave.database)

    private fun apply(
        wave: WaveDatabase,
        admin: CurrentMember,
        bytes: ByteArray,
        token: String,
    ) = MemberImportService.apply(bytes = bytes, dto = mapping, expectedPlanToken = token, actor = admin, database = wave.database)

    fun happyPathWritesMembersHistoryAndOneValueFreeAudit(postgres: Boolean) =
        withDatabase(postgres = postgres) { wave, admin ->
            val bytes =
                file(
                    "Zora Geheim;zora.geheim@example.org;Mitglied;1.2.2020;Deutschland;Dr.",
                    "Yuri Versteckt;yuri.versteckt@example.org;Freund;3.4.2021;;",
                    "Ohne Mail;;Mitglied;1.1.2020;;",
                )
            val before = transaction(wave.database) { MemberTable.selectAll().where { MemberTable.id eq admin.memberId }.single() }
            val checked = check(wave = wave, bytes = bytes)
            checked.createCount shouldBe 2
            checked.skipCount shouldBe 1

            val outcome = apply(wave = wave, admin = admin, bytes = bytes, token = checked.planToken) as ImportApplyOutcome.Done
            outcome.result.createdCount shouldBe 2

            transaction(wave.database) {
                MemberTable.selectAll().count() shouldBe 3L
                val zora = MemberTable.selectAll().where { MemberTable.email eq "zora.geheim@example.org" }.single()
                zora[MemberTable.status] shouldBe MemberStatus.ACTIVE
                zora[MemberTable.title] shouldBe "Dr."
                zora[MemberTable.countryCode] shouldBe "DE"
                zora[MemberTable.memberNumber] shouldBe null
                val yuri = MemberTable.selectAll().where { MemberTable.email eq "yuri.versteckt@example.org" }.single()
                yuri[MemberTable.friendSince] shouldBe yuri[MemberTable.joinedAt]
                AccountTable.selectAll().count() shouldBe 1L
                MemberStatusHistoryTable
                    .selectAll()
                    .where { MemberStatusHistoryTable.memberId eq zora[MemberTable.id] }
                    .single()[MemberStatusHistoryTable.sourceKind]
                    .toString() shouldBe MemberStatusHistorySource.IMPORT.name
                val after = MemberTable.selectAll().where { MemberTable.id eq admin.memberId }.single()
                MemberTable.columns.forEach { column -> after[column as Column<Any?>] shouldBe before[column] }

                val audit =
                    AuditLogEntryTable
                        .selectAll()
                        .where { AuditLogEntryTable.entityType eq AuditEntityType.MEMBER_IMPORT }
                        .single()
                audit[AuditLogEntryTable.action] shouldBe AuditAction.CREATE
                val snapshot = audit[AuditLogEntryTable.afterSnapshot].orEmpty()
                snapshot shouldContain "\"created\":2"
                listOf("zora", "Geheim", "yuri", "Versteckt", "example.org", "Dr.").forEach { snapshot shouldNotContain it }
            }
        }

    fun secondApplyIsRefusedAndAFreshCheckCreatesNothing(postgres: Boolean) =
        withDatabase(postgres = postgres) { wave, admin ->
            val bytes = file("Anna Eins;anna@example.org;Mitglied;1.2.2020;;")
            val token = check(wave = wave, bytes = bytes).planToken
            apply(wave = wave, admin = admin, bytes = bytes, token = token)
            apply(wave = wave, admin = admin, bytes = bytes, token = token) shouldBe ImportApplyOutcome.PlanChanged
            val again = check(wave = wave, bytes = bytes)
            again.createCount shouldBe 0
            apply(wave = wave, admin = admin, bytes = bytes, token = again.planToken) shouldBe ImportApplyOutcome.NothingToImport
            transaction(wave.database) { MemberTable.selectAll().count() shouldBe 2L }
        }

    fun concurrentAppliesAreSerialised(postgres: Boolean) =
        withDatabase(postgres = postgres) { wave, admin ->
            val bytes = file(*Array(30) { "Person $it;p$it@example.org;Mitglied;1.2.2020;;" })
            val token = check(wave = wave, bytes = bytes).planToken
            val outcomes =
                runBlocking {
                    (1..2).map { async(Dispatchers.IO) { apply(wave = wave, admin = admin, bytes = bytes, token = token) } }.awaitAll()
                }
            outcomes.count { it is ImportApplyOutcome.Done } shouldBe 1
            outcomes.count { it == ImportApplyOutcome.PlanChanged } shouldBe 1
            transaction(wave.database) { MemberTable.selectAll().count() shouldBe 31L }
        }

    /** A NUL-free but impossible write: the audit actor does not exist, so the LAST statement fails and everything rolls back. */
    fun aFailingWriteRollsEverythingBack(postgres: Boolean) =
        withDatabase(postgres = postgres) { wave, admin ->
            val bytes = file("Bert Zwei;bert@example.org;Mitglied;1.2.2020;;")
            val token = check(wave = wave, bytes = bytes).planToken
            val ghost = CurrentMember(memberId = Uuid.random(), role = admin.role, status = admin.status)
            val failure = shouldThrow<Exception> { apply(wave = wave, admin = ghost, bytes = bytes, token = token) }
            failure.message.orEmpty() shouldNotContain "bert@example.org"
            (failure is MemberImportWriteException) shouldBe false
            transaction(wave.database) { MemberTable.selectAll().count() shouldBe 1L }
        }
}
