package network.lapis.cloud.server.audit

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import network.lapis.cloud.server.backup.WaveDatabase
import network.lapis.cloud.server.backup.newWaveDatabase
import network.lapis.cloud.server.backup.recordAudit
import network.lapis.cloud.server.backup.seedWaveAdmin
import network.lapis.cloud.server.db.generated.AuditLogChainStateTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditChainVerificationResultDto
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/** V1.9.395 (REL-09): the newest entries of the chain are checked against the chain state. */
class AuditChainHeadCheckTest :
    FunSpec({
        fun threeEntries(): Pair<WaveDatabase, CurrentMember> {
            val db = newWaveDatabase(false)
            val admin = seedWaveAdmin(db.database)
            listOf("one", "two", "three").forEach { recordAudit(database = db.database, actor = admin, note = it) }
            return db to admin
        }

        fun verify(
            db: WaveDatabase,
            checkHead: Boolean = true,
        ): AuditChainVerificationResultDto =
            transaction(db.database) {
                val rows = AuditLogEntryTable.selectAll().orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.ASC).toList()
                AuditChainVerifier.verify(rows = rows, headCheck = if (checkHead) AuditChainVerifier.readChainState() else null)
            }

        fun setState(
            db: WaveDatabase,
            sequence: Long,
            hash: String?,
        ) {
            transaction(db.database) {
                AuditLogChainStateTable.update({ AuditLogChainStateTable.id eq AuditLogRecorder.AUDIT_LOG_CHAIN_STATE_ID }) {
                    it[lastSequenceNumber] = sequence
                    it[lastEntryHash] = hash
                }
            }
        }

        test("a matching head is valid; a removed newest entry without a state reset is reported at head + 1") {
            val (db, _) = threeEntries()
            verify(db).valid shouldBe true
            transaction(db.database) { AuditLogEntryTable.deleteWhere { AuditLogEntryTable.sequenceNumber greater 2L } }
            verify(db, checkHead = false).valid shouldBe true
            val result = verify(db)
            result.valid shouldBe false
            result.brokenAtSequenceNumber shouldBe 3L
            result.reason!! shouldContain "newest entries were removed"
        }

        test("a state behind the log, a different hash at the same position and an empty log with a state are invalid") {
            val (db, _) = threeEntries()
            val hashes =
                transaction(db.database) {
                    AuditLogEntryTable.selectAll().associate { it[AuditLogEntryTable.sequenceNumber] to it[AuditLogEntryTable.entryHash] }
                }
            setState(db, 2, hashes[2L])
            verify(db).valid shouldBe false
            setState(db, 3, "0".repeat(64))
            verify(db).reason!! shouldContain "does not match the newest entry"
            transaction(db.database) { AuditLogEntryTable.deleteWhere { AuditLogEntryTable.sequenceNumber greater 0L } }
            verify(db).brokenAtSequenceNumber shouldBe 1L
        }

        test("only a window that reaches the newest entry compares with the chain state") {
            AuditChainVerifier.windowReachesHead(from = null, to = null, newest = 3) shouldBe true
            AuditChainVerifier.windowReachesHead(from = 2, to = 3, newest = 3) shouldBe true
            AuditChainVerifier.windowReachesHead(from = 1, to = 100, newest = 3) shouldBe true
            AuditChainVerifier.windowReachesHead(from = 1, to = 2, newest = 3) shouldBe false
            AuditChainVerifier.windowReachesHead(from = 4, to = null, newest = 3) shouldBe false
            AuditChainVerifier.windowReachesHead(from = null, to = null, newest = null) shouldBe true
        }

        test("documented limit: removing the newest entry AND resetting the chain state is not detectable without an external anchor") {
            val (db, _) = threeEntries()
            val second =
                transaction(db.database) {
                    AuditLogEntryTable.selectAll().where { AuditLogEntryTable.sequenceNumber eq 2L }.single()[AuditLogEntryTable.entryHash]
                }
            transaction(db.database) { AuditLogEntryTable.deleteWhere { AuditLogEntryTable.sequenceNumber greater 2L } }
            setState(db, 2, second)
            verify(db).valid shouldBe true
        }

        test("the paged full walk sees every page and reports a gap") {
            val (db, _) = threeEntries()
            transaction(db.database) { AuditChainVerifier.verifyAll(pageSize = 1).headSequenceNumber } shouldBe 3L
            transaction(db.database) { AuditLogEntryTable.deleteWhere { AuditLogEntryTable.sequenceNumber eq 2L } }
            transaction(db.database) { AuditChainVerifier.verifyAll(pageSize = 1).brokenAtSequenceNumber } shouldBe 3L
        }
    })
