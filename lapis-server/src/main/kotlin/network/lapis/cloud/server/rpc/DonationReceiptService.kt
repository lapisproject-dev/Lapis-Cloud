package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.accounting.receipts.CandidateEntry
import network.lapis.cloud.server.accounting.receipts.CandidateResult
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptCandidates
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptDocuments
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptEntryTable
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptRunTable
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptRunWorker
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptSwitch
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptTable
import network.lapis.cloud.server.accounting.receipts.LegacySingleReceiptDetector
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PostalDeliveryLogTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.CollectiveReceiptMailer
import network.lapis.cloud.server.postal.PostalDispatch
import network.lapis.cloud.server.postal.PostalMailProvider
import network.lapis.cloud.server.routes.loadMailmergeMember
import network.lapis.cloud.server.routes.loadOrganizationSettingsDto
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CollectiveReceiptDispatchResultDto
import network.lapis.cloud.shared.domain.CollectiveReceiptDonorPreviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptExclusionDto
import network.lapis.cloud.shared.domain.CollectiveReceiptLegacyDecision
import network.lapis.cloud.shared.domain.CollectiveReceiptMailSnapshot
import network.lapis.cloud.shared.domain.CollectiveReceiptOverviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPageDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPageQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptRowDto
import network.lapis.cloud.shared.domain.CollectiveReceiptRunAuditSnapshot
import network.lapis.cloud.shared.domain.CollectiveReceiptRunDto
import network.lapis.cloud.shared.domain.CollectiveReceiptRunInput
import network.lapis.cloud.shared.domain.CollectiveReceiptRunState
import network.lapis.cloud.shared.domain.CollectiveReceiptSelection
import network.lapis.cloud.shared.domain.CollectiveReceiptSkipReason
import network.lapis.cloud.shared.domain.CollectiveReceiptState
import network.lapis.cloud.shared.domain.MAX_POSTAL_INVITATION_RECIPIENTS
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.MyCollectiveReceiptDto
import network.lapis.cloud.shared.domain.PostalDeliveryLogDto
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import network.lapis.cloud.shared.rpc.CollectiveReceiptPreviewStaleException
import network.lapis.cloud.shared.rpc.CollectiveReceiptRunActiveException
import network.lapis.cloud.shared.rpc.CollectiveReceiptYearNotEndedException
import network.lapis.cloud.shared.rpc.CollectiveReceiptsDisabledException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.FormRefusalCode
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.IDonationReceiptService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.uuid.Uuid

private val READ_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN)
private val WRITE_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.ADMIN)

private const val MAX_PAGE = 200
private const val OVERVIEW_YEARS = 10
private const val MAX_DONORS = 5_000
private const val MAX_ENTRIES_PER_DONOR = 1_000
private const val CHUNK = 1_000

/**
 * How long an unfinished postal claim blocks a receipt. A claim stays behind only when the process died, or the call failed, between handing the
 * letter to the provider and writing the delivery log: whether that letter was paid is unknown, so it is not repeated at once.
 */
private const val POSTAL_CLAIM_EXPIRY_HOURS = 1L

/**
 * V1.9.400 (audit F08) -- the annual collective receipts, see [IDonationReceiptService]. External effects (mail, letter) happen only after the
 * transaction that marked the receipt committed; logs and audit entries carry ids and counts only.
 */
internal class DonationReceiptService(
    private val call: ApplicationCall,
    private val storageRoot: File,
    private val postalMailProvider: PostalMailProvider,
    private val mailer: CollectiveReceiptMailer,
    private val rateLimiter: FederationInboxRateLimiter,
    private val worker: CollectiveReceiptRunWorker?,
) : IDonationReceiptService {
    override suspend fun getCollectiveReceiptOverview(): CollectiveReceiptOverviewDto {
        caller(READ_ROLES)
        return transaction {
            val organization = loadOrganizationSettingsDto()
            val thisYear = OrganizationTimeZone.today().year
            val years =
                (thisYear - 1 downTo thisYear - OVERVIEW_YEARS).filter { CollectiveReceiptCandidates.evaluate(it).byDonor.isNotEmpty() }
            CollectiveReceiptOverviewDto(
                enabled = CollectiveReceiptSwitch.load(),
                taxExemptionConfigured = organization.taxExemptionAuthority != null && organization.taxExemptionDate != null,
                years = years,
                runs =
                    CollectiveReceiptRunTable
                        .selectAll()
                        .orderBy(CollectiveReceiptRunTable.startedAt to SortOrder.DESC, CollectiveReceiptRunTable.id to SortOrder.DESC)
                        .limit(MAX_PAGE)
                        .toList()
                        .map { toRunDto(it) },
            )
        }
    }

    override suspend fun previewCollectiveReceipts(query: CollectiveReceiptPreviewQuery): CollectiveReceiptPreviewDto {
        val current = caller(READ_ROLES)
        limit(current)
        requireEndedYear(query.year)
        val after = query.afterDonorId?.let { parse(raw = it, kind = "Member") }
        val pageSize = query.limit.coerceIn(1, MAX_PAGE)
        return transaction {
            val computed = compute(query.year)
            val donors =
                computed.result.byDonor.entries
                    .map { (donorId, entries) -> computed.preview(donorId = donorId, entries = entries) }
                    .sortedWith(compareBy({ it.donorDisplayName.lowercase() }, { it.donorMemberId }))
            val start =
                if (after == null) {
                    0
                } else {
                    donors.indexOfFirst { it.donorMemberId == after.toString() }.let { if (it < 0) donors.size else it + 1 }
                }
            val page = donors.drop(start).take(pageSize)
            CollectiveReceiptPreviewDto(
                year = query.year,
                donorCount = donors.size,
                entryCount =
                    computed.result.byDonor.values
                        .sumOf { it.size },
                totalAmount = donors.fold(BigDecimal.ZERO) { acc, d -> acc + d.totalAmount }.setScale(2, RoundingMode.HALF_UP),
                exclusions = computed.result.exclusions.map { CollectiveReceiptExclusionDto(reason = it.key, count = it.value) },
                donors = page,
                nextAfterDonorId = page.lastOrNull()?.donorMemberId?.takeIf { start + page.size < donors.size },
                legacyDonors = donors.filter { it.legacyWarning },
                fingerprint = CollectiveReceiptCandidates.fingerprint(result = computed.result, warnedDonors = computed.warned),
                computedAt = DbClock.nowLocalDateTime(),
            )
        }
    }

    override suspend fun startCollectiveReceiptRun(input: CollectiveReceiptRunInput): CollectiveReceiptRunDto {
        val current = caller(WRITE_ROLES)
        limit(current)
        requireEndedYear(input.year)
        val requestId =
            runCatching { Uuid.parse(input.requestId) }.getOrElse { throw ConflictException("requestId must be a UUID") }
        val decisions =
            input.decisions.associate { parse(raw = it.donorMemberId, kind = "Member") to it.decision }
        val stored =
            CollectiveReceiptCandidates.sha256(
                input.fingerprint + "|" +
                    decisions.entries
                        .map { "${it.key}=${it.value}" }
                        .sorted()
                        .joinToString(","),
            )
        val runId =
            try {
                transaction { startInTx(current = current, input = input, requestId = requestId, decisions = decisions, stored = stored) }
            } catch (e: ExposedSQLException) {
                if (!e.isUniqueViolation()) throw e
                transaction { replay(requestId = requestId, stored = stored) } ?: throw CollectiveReceiptRunActiveException()
            }
        worker?.signal()
        return transaction { toRunDto(requireRun(runId)) }
    }

    override suspend fun getCollectiveReceiptRun(runId: String): CollectiveReceiptRunDto {
        caller(READ_ROLES)
        val id = parse(raw = runId, kind = "CollectiveReceiptRun")
        return transaction { toRunDto(requireRun(id)) }
    }

    override suspend fun listCollectiveReceipts(
        runId: String,
        query: CollectiveReceiptPageQuery,
    ): CollectiveReceiptPageDto {
        caller(READ_ROLES)
        val id = parse(raw = runId, kind = "CollectiveReceiptRun")
        val after = query.afterId?.let { parse(raw = it, kind = "CollectiveReceipt") }
        val pageSize = query.limit.coerceIn(1, MAX_PAGE)
        return transaction {
            requireRun(id)
            val rows =
                (CollectiveReceiptTable innerJoin MemberTable)
                    .selectAll()
                    .where { CollectiveReceiptTable.runId eq id }
                    .toList()
                    .sortedWith(compareBy({ it[MemberTable.displayName].lowercase() }, { it[CollectiveReceiptTable.id].toString() }))
            val start =
                if (after ==
                    null
                ) {
                    0
                } else {
                    rows.indexOfFirst { it[CollectiveReceiptTable.id] == after }.let { if (it < 0) rows.size else it + 1 }
                }
            val page = rows.drop(start).take(pageSize)
            val postal = postalStatuses(page.mapNotNull { it[CollectiveReceiptTable.postalDeliveryLogId] })
            CollectiveReceiptPageDto(
                rows = page.map { toRowDto(row = it, postal = postal) },
                nextAfterId =
                    page
                        .lastOrNull()
                        ?.get(CollectiveReceiptTable.id)
                        ?.toString()
                        ?.takeIf { start + page.size < rows.size },
            )
        }
    }

    override suspend fun sendCollectiveReceiptMails(input: CollectiveReceiptSelection): CollectiveReceiptDispatchResultDto {
        val current = caller(WRITE_ROLES)
        limit(current)
        if (!transaction { CollectiveReceiptSwitch.load() }) throw CollectiveReceiptsDisabledException()
        // Marking a receipt as queued is final, so never mark what would be dropped.
        if (!mailer.isConfigured) throw ConflictException("Mail dispatch is not configured")
        val runId = parse(raw = input.runId, kind = "CollectiveReceiptRun")
        val ids = parseSelection(raw = input.receiptIds, max = MAX_DONORS)
        val queued =
            transaction {
                val rows = selected(runId = runId, ids = ids)
                val now = DbClock.nowLocalDateTime()
                val result = mutableListOf<Triple<String, Uuid, Int>>()
                rows.forEach { row ->
                    val receiptId = row[CollectiveReceiptTable.id]
                    val email = row[MemberTable.email]
                    if (row[CollectiveReceiptTable.state] != CollectiveReceiptState.ISSUED.name ||
                        email.isBlank() ||
                        row[MemberTable.anonymizedAt] != null
                    ) {
                        return@forEach
                    }
                    // Compare-and-set: a second click (or a second person) queues nothing again.
                    val marked =
                        CollectiveReceiptTable.update({
                            (CollectiveReceiptTable.id eq receiptId) and CollectiveReceiptTable.mailQueuedAt.isNull()
                        }) {
                            it[mailQueuedAt] = now
                        }
                    if (marked == 1) result += Triple(email, receiptId, row[CollectiveReceiptTable.calendarYear])
                }
                // The audit entries take the chain lock: after every row update.
                result.forEach { (_, receiptId, _) -> recordMail(receiptId = receiptId, runId = runId, actor = current) }
                result
            }
        queued.forEach { (email, receiptId, year) -> mailer.enqueue(toEmail = email, receiptId = receiptId, calendarYear = year) }
        return CollectiveReceiptDispatchResultDto(queued = queued.size, skipped = ids.size - queued.size)
    }

    override suspend fun dispatchCollectiveReceiptsByPost(input: CollectiveReceiptSelection): List<PostalDeliveryLogDto> {
        val current = caller(WRITE_ROLES)
        limit(current)
        if (!transaction { CollectiveReceiptSwitch.load() }) throw CollectiveReceiptsDisabledException()
        requirePostalEnabled()
        val runId = parse(raw = input.runId, kind = "CollectiveReceiptRun")
        val ids = parseSelection(raw = input.receiptIds, max = MAX_POSTAL_INVITATION_RECIPIENTS)
        // Read everything first: a missing address or file refuses the whole call before a single letter is paid.
        val letters =
            transaction {
                val rows = selected(runId = runId, ids = ids)
                val postal = postalStatuses(rows.mapNotNull { it[CollectiveReceiptTable.postalDeliveryLogId] })
                rows
                    .filter { row ->
                        row[CollectiveReceiptTable.state] == CollectiveReceiptState.ISSUED.name &&
                            postal[row[CollectiveReceiptTable.postalDeliveryLogId]] != PostalDeliveryStatus.SENT
                    }.map { row ->
                        val donor =
                            loadMailmergeMember(row[CollectiveReceiptTable.donorMemberId])
                                ?: throw NotFoundException("Donor not found")
                        requireAddress(donor)
                        val bytes =
                            CollectiveReceiptDocuments.readPdf(storageRoot = storageRoot, row = row)
                                ?: throw NotFoundException("Archived receipt not found")
                        Letter(
                            receiptId = row[CollectiveReceiptTable.id],
                            previousLogId = row[CollectiveReceiptTable.postalDeliveryLogId],
                            year = row[CollectiveReceiptTable.calendarYear],
                            donor = donor,
                            bytes = bytes,
                        )
                    }
            }
        return letters.mapNotNull { letter ->
            // Claimed one by one right before the paid call: a parallel or repeated call skips what another call is sending or has sent.
            if (!claimForPost(letter)) return@mapNotNull null
            val log =
                PostalDispatch.dispatchAndLog(
                    provider = postalMailProvider,
                    pdfBytes = letter.bytes,
                    recipient = letter.donor,
                    documentReference = "Sammelbestaetigung-${letter.year}.pdf",
                )
            transaction {
                CollectiveReceiptTable.update({ CollectiveReceiptTable.id eq letter.receiptId }) {
                    it[postalDeliveryLogId] = Uuid.parse(log.id)
                    it[postalDispatchStartedAt] = null
                }
            }
            log
        }
    }

    override suspend fun listMyCollectiveReceipts(): List<MyCollectiveReceiptDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            CollectiveReceiptTable
                .selectAll()
                .where {
                    (CollectiveReceiptTable.donorMemberId eq current.memberId) and
                        (CollectiveReceiptTable.state eq CollectiveReceiptState.ISSUED.name)
                }.orderBy(CollectiveReceiptTable.calendarYear to SortOrder.DESC, CollectiveReceiptTable.issuedAt to SortOrder.DESC)
                .limit(MAX_PAGE)
                .map {
                    MyCollectiveReceiptDto(
                        id = it[CollectiveReceiptTable.id].toString(),
                        year = it[CollectiveReceiptTable.calendarYear],
                        issuedAt = requireNotNull(it[CollectiveReceiptTable.issuedAt]),
                        totalAmount = it[CollectiveReceiptTable.totalAmount],
                        entryCount = it[CollectiveReceiptTable.entryCount],
                    )
                }
        }
    }

    /**
     * Compare-and-set in its own transaction: fails while another call holds an unexpired claim, and also when the delivery log changed since
     * [letter] was read (another call finished this letter in between).
     */
    private fun claimForPost(letter: Letter): Boolean =
        transaction {
            val now = DbClock.nowLocalDateTime()
            val expired = now.toJavaLocalDateTime().minusHours(POSTAL_CLAIM_EXPIRY_HOURS).toKotlinLocalDateTime()
            CollectiveReceiptTable.update({
                val sameLog =
                    letter.previousLogId?.let { CollectiveReceiptTable.postalDeliveryLogId eq it }
                        ?: CollectiveReceiptTable.postalDeliveryLogId.isNull()
                val free =
                    CollectiveReceiptTable.postalDispatchStartedAt.isNull() or
                        (CollectiveReceiptTable.postalDispatchStartedAt less expired)
                (CollectiveReceiptTable.id eq letter.receiptId) and sameLog and free
            }) {
                it[postalDispatchStartedAt] = now
            } == 1
        }

    private data class Letter(
        val receiptId: Uuid,
        val previousLogId: Uuid?,
        val year: Int,
        val donor: MemberDto,
        val bytes: ByteArray,
    )

    private data class Computed(
        val result: CandidateResult,
        val warned: Set<Uuid>,
        val names: Map<Uuid, String>,
        val withoutAddress: Set<Uuid>,
    ) {
        fun preview(
            donorId: Uuid,
            entries: List<CandidateEntry>,
        ) = CollectiveReceiptDonorPreviewDto(
            donorMemberId = donorId.toString(),
            donorDisplayName = names[donorId].orEmpty(),
            totalAmount = entries.fold(BigDecimal.ZERO) { acc, e -> acc + e.amount },
            entryCount = entries.size,
            legacyWarning = donorId in warned,
            noAddress = donorId in withoutAddress,
        )
    }

    /** The one computation behind the preview and the start. Inside the caller's transaction. */
    private fun compute(year: Int): Computed {
        val result = CollectiveReceiptCandidates.evaluate(year)
        val donors = result.byDonor.keys.associateWith { loadMailmergeMember(it) }
        val names = donors.mapValues { it.value?.displayName.orEmpty() }
        return Computed(
            result = result,
            warned = LegacySingleReceiptDetector.warnedDonors(candidates = result, displayNames = names),
            names = names,
            withoutAddress =
                donors
                    .filterValues { it == null || it.street == null || it.postalCode == null || it.city == null || it.country == null }
                    .keys,
        )
    }

    private fun startInTx(
        current: CurrentMember,
        input: CollectiveReceiptRunInput,
        requestId: Uuid,
        decisions: Map<Uuid, CollectiveReceiptLegacyDecision>,
        stored: String,
    ): Uuid {
        replay(requestId = requestId, stored = stored)?.let { return it }
        if (!CollectiveReceiptSwitch.load()) throw CollectiveReceiptsDisabledException()
        val organization = loadOrganizationSettingsDto()
        if (organization.taxExemptionAuthority == null || organization.taxExemptionDate == null) {
            throw ConflictException("OrganizationSettings tax-exemption fields are not configured")
        }
        val key = input.year.toString()
        val active =
            CollectiveReceiptRunTable.selectAll().where { CollectiveReceiptRunTable.activeKey eq key }.count() > 0
        if (active) throw CollectiveReceiptRunActiveException()
        val computed = compute(input.year)
        val fingerprint = CollectiveReceiptCandidates.fingerprint(result = computed.result, warnedDonors = computed.warned)
        if (fingerprint != input.fingerprint) throw CollectiveReceiptPreviewStaleException()
        if (computed.result.byDonor.isEmpty()) throw ConflictException("There is nothing to certify for this year")
        if (computed.warned.any { it !in decisions }) {
            throw FormRefusalException(message = "A decision is missing", code = FormRefusalCode.LEGACY_DECISION_MISSING.name)
        }
        if (computed.result.byDonor.size > MAX_DONORS ||
            computed.result.byDonor.values
                .any { it.size > MAX_ENTRIES_PER_DONOR }
        ) {
            throw FormRefusalException(message = "Too many donors or entries", code = FormRefusalCode.TOO_LARGE.name)
        }
        val runId = Uuid.random()
        val now = DbClock.nowLocalDateTime()
        val total =
            computed.result.byDonor.values
                .flatten()
                .fold(BigDecimal.ZERO) { acc, e -> acc + e.amount }
        val entryCount =
            computed.result.byDonor.values
                .sumOf { it.size }
        CollectiveReceiptRunTable.insert {
            it[id] = runId
            it[calendarYear] = input.year
            it[state] = CollectiveReceiptRunState.RUNNING.name
            it[activeKey] = key
            it[CollectiveReceiptRunTable.fingerprint] = stored
            it[startedBy] = current.memberId
            it[startedAt] = now
            it[donorCount] = computed.result.byDonor.size
            it[CollectiveReceiptRunTable.entryCount] = entryCount
            it[issuedCount] = 0
            it[skippedCount] = 0
            it[totalAmount] = total
            it[clientRequestId] = requestId
            it[version] = 0
        }
        computed.result.byDonor.forEach { (donorId, entries) ->
            val receiptId = Uuid.random()
            val warned = donorId in computed.warned
            val decision = decisions[donorId].takeIf { warned }
            CollectiveReceiptTable.insert {
                it[id] = receiptId
                it[CollectiveReceiptTable.runId] = runId
                it[calendarYear] = input.year
                it[donorMemberId] = donorId
                it[state] =
                    if (decision == CollectiveReceiptLegacyDecision.EXCLUDE) {
                        CollectiveReceiptState.EXCLUDED.name
                    } else {
                        CollectiveReceiptState.PLANNED.name
                    }
                it[legacyWarning] = warned
                it[legacyDecision] = decision?.name
                it[totalAmount] = entries.fold(BigDecimal.ZERO) { acc, e -> acc + e.amount }
                it[CollectiveReceiptTable.entryCount] = entries.size
                it[version] = 0
            }
            entries.forEach { entry ->
                CollectiveReceiptEntryTable.insert {
                    it[id] = Uuid.random()
                    it[collectiveReceiptId] = receiptId
                    it[journalEntryId] = entry.entryId
                    it[entryDate] = entry.entryDate
                    it[amount] = entry.amount
                }
            }
        }
        AuditLogRecorder.record(
            actorMemberId = current.memberId,
            actorRole = current.role,
            entityType = AuditEntityType.COLLECTIVE_RECEIPT_RUN,
            entityId = runId,
            action = AuditAction.CREATE,
            before = null,
            after =
                Json.encodeToString(
                    CollectiveReceiptRunAuditSnapshot.serializer(),
                    CollectiveReceiptRunAuditSnapshot(
                        calendarYear = input.year,
                        state = CollectiveReceiptRunState.RUNNING.name,
                        donorCount = computed.result.byDonor.size,
                        entryCount = entryCount,
                        issuedCount = 0,
                        skippedCount = 0,
                    ),
                ),
        )
        return runId
    }

    /** The run of this request id; other content under the same id is refused. */
    private fun replay(
        requestId: Uuid,
        stored: String,
    ): Uuid? {
        val row =
            CollectiveReceiptRunTable.selectAll().where { CollectiveReceiptRunTable.clientRequestId eq requestId }.singleOrNull()
                ?: return null
        if (row[CollectiveReceiptRunTable.fingerprint] != stored) throw CollectiveReceiptPreviewStaleException()
        return row[CollectiveReceiptRunTable.id]
    }

    private fun recordMail(
        receiptId: Uuid,
        runId: Uuid,
        actor: CurrentMember,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.COLLECTIVE_RECEIPT,
            entityId = receiptId,
            action = AuditAction.UPDATE,
            before = null,
            after =
                Json.encodeToString(
                    CollectiveReceiptMailSnapshot.serializer(),
                    CollectiveReceiptMailSnapshot(runId = runId.toString(), channel = "EMAIL"),
                ),
        )
    }

    private fun selected(
        runId: Uuid,
        ids: List<Uuid>,
    ): List<ResultRow> =
        ids.chunked(CHUNK).flatMap { chunk ->
            (CollectiveReceiptTable innerJoin MemberTable)
                .selectAll()
                .where { (CollectiveReceiptTable.runId eq runId) and (CollectiveReceiptTable.id inList chunk) }
                .toList()
        }

    private fun postalStatuses(logIds: List<Uuid>): Map<Uuid?, PostalDeliveryStatus> =
        logIds
            .chunked(CHUNK)
            .flatMap { chunk ->
                PostalDeliveryLogTable
                    .select(PostalDeliveryLogTable.id, PostalDeliveryLogTable.status)
                    .where { PostalDeliveryLogTable.id inList chunk }
                    .map { (it[PostalDeliveryLogTable.id] as Uuid?) to it[PostalDeliveryLogTable.status] }
            }.toMap()

    private fun toRowDto(
        row: ResultRow,
        postal: Map<Uuid?, PostalDeliveryStatus>,
    ) = CollectiveReceiptRowDto(
        id = row[CollectiveReceiptTable.id].toString(),
        donorMemberId = row[CollectiveReceiptTable.donorMemberId].toString(),
        donorDisplayName = row[MemberTable.displayName],
        state = CollectiveReceiptState.valueOf(row[CollectiveReceiptTable.state]),
        skipReason = row[CollectiveReceiptTable.skipReason]?.let { CollectiveReceiptSkipReason.valueOf(it) },
        totalAmount = row[CollectiveReceiptTable.totalAmount],
        entryCount = row[CollectiveReceiptTable.entryCount],
        issuedAt = row[CollectiveReceiptTable.issuedAt],
        mailQueuedAt = row[CollectiveReceiptTable.mailQueuedAt],
        postalStatus = postal[row[CollectiveReceiptTable.postalDeliveryLogId]],
        hasEmail = row[MemberTable.email].isNotBlank(),
        hasAddress =
            loadMailmergeMember(row[CollectiveReceiptTable.donorMemberId])
                ?.let { it.street != null && it.postalCode != null && it.city != null && it.country != null } == true,
    )

    private fun toRunDto(row: ResultRow): CollectiveReceiptRunDto {
        val runId = row[CollectiveReceiptRunTable.id]
        val states =
            CollectiveReceiptTable
                .select(CollectiveReceiptTable.state)
                .where { CollectiveReceiptTable.runId eq runId }
                .map { it[CollectiveReceiptTable.state] }
                .groupingBy { it }
                .eachCount()
        return CollectiveReceiptRunDto(
            id = runId.toString(),
            year = row[CollectiveReceiptRunTable.calendarYear],
            state = CollectiveReceiptRunState.valueOf(row[CollectiveReceiptRunTable.state]),
            startedAt = row[CollectiveReceiptRunTable.startedAt],
            finishedAt = row[CollectiveReceiptRunTable.finishedAt],
            donorCount = row[CollectiveReceiptRunTable.donorCount],
            entryCount = row[CollectiveReceiptRunTable.entryCount],
            issuedCount = states[CollectiveReceiptState.ISSUED.name] ?: 0,
            skippedCount = states[CollectiveReceiptState.SKIPPED.name] ?: 0,
            plannedCount = states[CollectiveReceiptState.PLANNED.name] ?: 0,
            excludedCount = states[CollectiveReceiptState.EXCLUDED.name] ?: 0,
            totalAmount = row[CollectiveReceiptRunTable.totalAmount],
        )
    }

    private fun requireRun(id: Uuid): ResultRow =
        CollectiveReceiptRunTable.selectAll().where { CollectiveReceiptRunTable.id eq id }.singleOrNull()
            ?: throw NotFoundException("CollectiveReceiptRun $id not found")

    private fun requireEndedYear(year: Int) {
        if (year >= OrganizationTimeZone.today().year || year < 1900) throw CollectiveReceiptYearNotEndedException()
    }

    private fun requireAddress(donor: MemberDto) {
        if (donor.street == null || donor.postalCode == null || donor.city == null || donor.country == null) {
            throw ConflictException("Member ${donor.id} has no complete postal address on file")
        }
    }

    private fun requirePostalEnabled() {
        val enabled =
            transaction {
                OrganizationSettingsTable
                    .selectAll()
                    .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                    .singleOrNull()
                    ?.get(OrganizationSettingsTable.postalMailEnabled) ?: false
            }
        if (!enabled) throw ConflictException("Postal mail dispatch is disabled")
    }

    private fun parseSelection(
        raw: List<String>,
        max: Int,
    ): List<Uuid> {
        val ids = raw.distinct()
        if (ids.isEmpty() || ids.size > max) {
            throw FormRefusalException(message = "Select between 1 and $max receipts", code = FormRefusalCode.TOO_LARGE.name)
        }
        return ids.map { parse(raw = it, kind = "CollectiveReceipt") }
    }

    private fun caller(roles: Array<AccountRole>): CurrentMember {
        val current = resolveCurrentMember(call)
        current.requireRole(*roles)
        return current
    }

    private fun limit(current: CurrentMember) {
        if (!rateLimiter.checkAndRecord("collective-receipt:${current.memberId}")) throw RateLimitedException()
    }

    private fun parse(
        raw: String,
        kind: String,
    ): Uuid = runCatching { Uuid.parse(raw) }.getOrElse { throw NotFoundException("Invalid $kind id") }
}
