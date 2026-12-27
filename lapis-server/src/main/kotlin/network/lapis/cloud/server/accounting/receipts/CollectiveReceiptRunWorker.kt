package network.lapis.cloud.server.accounting.receipts

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.server.pdf.CollectiveReceiptLine
import network.lapis.cloud.server.pdf.SammelbestaetigungPdfGenerator
import network.lapis.cloud.server.routes.archiveGeneratedFile
import network.lapis.cloud.server.routes.loadMailmergeMember
import network.lapis.cloud.server.routes.loadOrganizationSettingsDto
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CollectiveReceiptRunAuditSnapshot
import network.lapis.cloud.shared.domain.CollectiveReceiptRunState
import network.lapis.cloud.shared.domain.CollectiveReceiptSkipReason
import network.lapis.cloud.shared.domain.CollectiveReceiptState
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

const val COLLECTIVE_RECEIPT_FOLDER = "Sammelbestätigungen"

/** Aborts the archiving transaction of one receipt; the frozen data no longer matches. */
private class ReceiptChanged : RuntimeException("frozen donations changed", null, false, false)

private data class PendingReceipt(
    val id: Uuid,
    val runId: Uuid,
    val year: Int,
    val donorId: Uuid,
    val startedBy: Uuid?,
    val entries: List<Triple<Uuid, kotlinx.datetime.LocalDate, java.math.BigDecimal>>,
)

/**
 * V1.9.400 -- issues the collective receipts of a RUNNING run, one donor per transaction. A shutdown only interrupts: the next pass continues
 * with the remaining PLANNED rows; `UNIQUE(run_id, donor)` and the register keep a second pass from issuing anything twice. A restored backup
 * turns a RUNNING run into ABORTED, which this worker never touches. Logs only ids and counts.
 */
internal class CollectiveReceiptRunWorker(
    private val documentStorageRoot: File,
    private val interval: Duration = 1.minutes,
) {
    private val scope = pollerScope("CollectiveReceiptRunWorker")
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val liveness = PollerLiveness(name = "CollectiveReceiptRunWorker", expectedInterval = { interval })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "CollectiveReceiptRunWorker", scope = scope, liveness = liveness) { stop() }
    private var loopJob: Job? = null

    fun start() {
        if (loopJob != null) return
        loopJob = scope.launchPollerLoop(liveness = liveness, interval = { interval }, wake = wake) { tick() }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    /** Wakes the loop after a new run was committed. */
    fun signal() {
        wake.trySend(Unit)
    }

    /** One pass over every RUNNING run. Never throws. */
    fun tick() {
        val runs =
            transaction {
                CollectiveReceiptRunTable
                    .selectAll()
                    .where { CollectiveReceiptRunTable.state eq CollectiveReceiptRunState.RUNNING.name }
                    .map { it[CollectiveReceiptRunTable.id] }
            }
        runs.forEach { runId ->
            try {
                processRun(runId)
            } catch (e: Exception) {
                logger.warn { "collective receipt run $runId failed: ${e::class.simpleName}" }
            }
        }
    }

    private fun processRun(runId: Uuid) {
        val pending =
            transaction {
                CollectiveReceiptTable
                    .selectAll()
                    .where {
                        (CollectiveReceiptTable.runId eq runId) and
                            (CollectiveReceiptTable.state eq CollectiveReceiptState.PLANNED.name)
                    }.orderBy(CollectiveReceiptTable.id to SortOrder.ASC)
                    .map { it[CollectiveReceiptTable.id] }
            }
        for (receiptId in pending) {
            try {
                processReceipt(receiptId)
            } catch (e: Exception) {
                // Stays PLANNED and is retried on the next pass.
                logger.warn { "collective receipt $receiptId failed: ${e::class.simpleName}" }
            }
        }
        finishIfDone(runId)
    }

    private fun processReceipt(receiptId: Uuid) {
        val pending = transaction { load(receiptId) } ?: return
        val donor = transaction { loadMailmergeMember(pending.donorId) }
        val organization = transaction { loadOrganizationSettingsDto() }
        val skip = precondition(donor = donor, organization = organization, pending = pending)
        if (skip != null) {
            markSkipped(receiptId = receiptId, reason = skip)
            return
        }
        val bytes =
            SammelbestaetigungPdfGenerator.generate(
                calendarYear = pending.year,
                lines = pending.entries.map { CollectiveReceiptLine(date = it.second, amount = it.third) },
                donor = requireNotNull(donor),
                organization = organization,
            )
        archiveAndIssue(pending = pending, bytes = bytes)
    }

    private fun precondition(
        donor: MemberDto?,
        organization: OrganizationSettingsDto,
        pending: PendingReceipt,
    ): CollectiveReceiptSkipReason? =
        when {
            pending.entries.isEmpty() -> CollectiveReceiptSkipReason.NOTHING_LEFT
            organization.taxExemptionAuthority == null || organization.taxExemptionDate == null ->
                CollectiveReceiptSkipReason.NO_TAX_EXEMPTION
            donor == null || donor.street == null || donor.postalCode == null || donor.city == null || donor.country == null ->
                CollectiveReceiptSkipReason.NO_ADDRESS
            else -> null
        }

    /**
     * The file is written outside any transaction (see [archiveGeneratedFile]); re-check, register and ISSUED happen inside its transaction.
     * On a mismatch everything rolls back and the orphaned file is removed.
     */
    private fun archiveAndIssue(
        pending: PendingReceipt,
        bytes: ByteArray,
    ) {
        val temp = File.createTempFile("collective-receipt-", ".pdf")
        var createdDocument: Uuid? = null
        try {
            temp.writeBytes(bytes)
            val uploader = pending.startedBy ?: pending.donorId
            archiveGeneratedFile(
                storageRoot = documentStorageRoot,
                folderName = COLLECTIVE_RECEIPT_FOLDER,
                fileName = "Sammelbestaetigung-${pending.year}.pdf",
                title = "Sammelbestätigung ${pending.year} ${pending.id}",
                sourceFile = temp,
                mimeType = "application/pdf",
                uploadedBy = uploader,
                accessLevel = DocumentAccessLevel.ADMIN_ONLY,
                folderAccessLevel = DocumentAccessLevel.ADMIN_ONLY,
                changeNote = "Sammelbestätigung (V1.9.400)",
            ) { documentId ->
                createdDocument = documentId
                issueInTx(pending = pending, documentId = documentId)
            }
        } catch (e: ReceiptChanged) {
            createdDocument?.let { documentStorageRoot.resolve(it.toString()).deleteRecursively() }
            markSkipped(receiptId = pending.id, reason = CollectiveReceiptSkipReason.CHANGED)
        } catch (e: Exception) {
            createdDocument?.let { documentStorageRoot.resolve(it.toString()).deleteRecursively() }
            throw e
        } finally {
            temp.delete()
        }
    }

    private fun issueInTx(
        pending: PendingReceipt,
        documentId: Uuid,
    ) {
        val ids = pending.entries.map { it.first }.sortedBy { it.toString() }
        // Row locks in id order: serialises with a reversal and with an individual receipt, and cannot deadlock with another run.
        ids.forEach { id ->
            JournalEntryTable
                .selectAll()
                .where { JournalEntryTable.id eq id }
                .forNonKeyUpdate()
                .singleOrNull() ?: throw ReceiptChanged()
        }
        val current =
            CollectiveReceiptCandidates
                .evaluateEntries(ids)
                .byDonor[pending.donorId]
                .orEmpty()
                .associate { it.entryId to it.amount }
        val frozen = pending.entries.associate { it.first to it.third }
        if (current.keys != frozen.keys || frozen.any { (id, amount) -> current.getValue(id).compareTo(amount) != 0 }) {
            throw ReceiptChanged()
        }
        val now = DbClock.nowLocalDateTime()
        val claimed =
            CollectiveReceiptTable.update({
                (CollectiveReceiptTable.id eq pending.id) and (CollectiveReceiptTable.state eq CollectiveReceiptState.PLANNED.name)
            }) {
                it[state] = CollectiveReceiptState.ISSUED.name
                it[CollectiveReceiptTable.documentId] = documentId
                it[issuedAt] = now
            }
        if (claimed != 1) throw ReceiptChanged()
        val running =
            CollectiveReceiptRunTable
                .selectAll()
                .where {
                    (CollectiveReceiptRunTable.id eq pending.runId) and
                        (CollectiveReceiptRunTable.state eq CollectiveReceiptRunState.RUNNING.name)
                }.count() > 0
        if (!running) throw ReceiptChanged()
        DonationReceiptRegister.registerCollectiveLocked(
            entryIds = ids,
            collectiveReceiptId = pending.id,
            issuedBy = pending.startedBy,
            now = now,
        )
    }

    private fun load(receiptId: Uuid): PendingReceipt? {
        val row =
            CollectiveReceiptTable.selectAll().where { CollectiveReceiptTable.id eq receiptId }.singleOrNull() ?: return null
        if (row[CollectiveReceiptTable.state] != CollectiveReceiptState.PLANNED.name) return null
        val run =
            CollectiveReceiptRunTable
                .selectAll()
                .where { CollectiveReceiptRunTable.id eq row[CollectiveReceiptTable.runId] }
                .single()
        if (run[CollectiveReceiptRunTable.state] != CollectiveReceiptRunState.RUNNING.name) return null
        return PendingReceipt(
            id = receiptId,
            runId = row[CollectiveReceiptTable.runId],
            year = row[CollectiveReceiptTable.calendarYear],
            donorId = row[CollectiveReceiptTable.donorMemberId],
            startedBy = run[CollectiveReceiptRunTable.startedBy],
            entries =
                CollectiveReceiptEntryTable
                    .selectAll()
                    .where { CollectiveReceiptEntryTable.collectiveReceiptId eq receiptId }
                    .orderBy(CollectiveReceiptEntryTable.entryDate to SortOrder.ASC, CollectiveReceiptEntryTable.id to SortOrder.ASC)
                    .map {
                        Triple(
                            it[CollectiveReceiptEntryTable.journalEntryId],
                            it[CollectiveReceiptEntryTable.entryDate],
                            it[CollectiveReceiptEntryTable.amount],
                        )
                    },
        )
    }

    private fun markSkipped(
        receiptId: Uuid,
        reason: CollectiveReceiptSkipReason,
    ) {
        transaction {
            CollectiveReceiptTable.update({
                (CollectiveReceiptTable.id eq receiptId) and (CollectiveReceiptTable.state eq CollectiveReceiptState.PLANNED.name)
            }) {
                it[state] = CollectiveReceiptState.SKIPPED.name
                it[skipReason] = reason.name
            }
        }
    }

    private fun finishIfDone(runId: Uuid) {
        transaction {
            val run =
                CollectiveReceiptRunTable
                    .selectAll()
                    .where { CollectiveReceiptRunTable.id eq runId }
                    .forNonKeyUpdate()
                    .single()
            if (run[CollectiveReceiptRunTable.state] != CollectiveReceiptRunState.RUNNING.name) return@transaction
            val states =
                CollectiveReceiptTable
                    .selectAll()
                    .where { (CollectiveReceiptTable.runId eq runId) and (CollectiveReceiptTable.state inList STATES_OF_INTEREST) }
                    .map { it[CollectiveReceiptTable.state] }
            if (states.any { it == CollectiveReceiptState.PLANNED.name }) return@transaction
            val issued = states.count { it == CollectiveReceiptState.ISSUED.name }
            val skipped = states.count { it == CollectiveReceiptState.SKIPPED.name }
            CollectiveReceiptRunTable.update({ CollectiveReceiptRunTable.id eq runId }) {
                it[state] = CollectiveReceiptRunState.COMPLETED.name
                it[activeKey] = null
                it[finishedAt] = DbClock.nowLocalDateTime()
                it[issuedCount] = issued
                it[skippedCount] = skipped
                it[version] = run[CollectiveReceiptRunTable.version] + 1
            }
            AuditLogRecorder.record(
                actorMemberId = run[CollectiveReceiptRunTable.startedBy],
                actorRole = null,
                entityType = AuditEntityType.COLLECTIVE_RECEIPT_RUN,
                entityId = runId,
                action = AuditAction.POST,
                before = null,
                after =
                    Json.encodeToString(
                        CollectiveReceiptRunAuditSnapshot.serializer(),
                        CollectiveReceiptRunAuditSnapshot(
                            calendarYear = run[CollectiveReceiptRunTable.calendarYear],
                            state = CollectiveReceiptRunState.COMPLETED.name,
                            donorCount = run[CollectiveReceiptRunTable.donorCount],
                            entryCount = run[CollectiveReceiptRunTable.entryCount],
                            issuedCount = issued,
                            skippedCount = skipped,
                        ),
                    ),
            )
        }
    }

    private companion object {
        val STATES_OF_INTEREST =
            listOf(CollectiveReceiptState.PLANNED.name, CollectiveReceiptState.ISSUED.name, CollectiveReceiptState.SKIPPED.name)
    }
}
