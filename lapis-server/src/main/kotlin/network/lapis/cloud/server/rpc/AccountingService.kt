package network.lapis.cloud.server.rpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.accounting.datev.DatevBuchungsstapelWriter
import network.lapis.cloud.server.accounting.export.buildJournalExportRequest
import network.lapis.cloud.server.accounting.fiscal.FiscalPeriodLock
import network.lapis.cloud.server.accounting.journal.JournalEntryOriginResolver
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.accounting.journal.JournalEntryWrite
import network.lapis.cloud.server.accounting.journal.JournalEntryWriter
import network.lapis.cloud.server.accounting.journal.JournalOrigin
import network.lapis.cloud.server.accounting.journal.JournalRequestFingerprint
import network.lapis.cloud.server.accounting.journal.JournalReversal
import network.lapis.cloud.server.accounting.journal.PostingWrite
import network.lapis.cloud.server.accounting.journal.ReversedPairs
import network.lapis.cloud.server.accounting.receipts.LegacySingleReceiptDetector
import network.lapis.cloud.server.accounting.receipts.CertifiedReversalRejections
import network.lapis.cloud.server.accounting.receipts.DonationReceiptStatusLoader
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.CostCenterTable
import network.lapis.cloud.server.db.generated.ExternalDonorTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.security.BookingScope
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.FEDERAL_UNIT_FILTER
import network.lapis.cloud.server.security.bookingScope
import network.lapis.cloud.server.security.covers
import network.lapis.cloud.server.security.journalCondition
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AnnualFinancialStatementDto
import network.lapis.cloud.shared.domain.AnonymousDonationDutyDto
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.BalanceSheetDto
import network.lapis.cloud.shared.domain.CostCenterDto
import network.lapis.cloud.shared.domain.CostCenterInput
import network.lapis.cloud.shared.domain.CostCenterReportDto
import network.lapis.cloud.shared.domain.DatevExportPreviewDto
import network.lapis.cloud.shared.domain.DonationDuty
import network.lapis.cloud.shared.domain.DonationDutyReportDto
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.DonorDutyDto
import network.lapis.cloud.shared.domain.DonorType
import network.lapis.cloud.shared.domain.ExternalDonorDto
import network.lapis.cloud.shared.domain.ExternalDonorInput
import network.lapis.cloud.shared.domain.FinanceSetupStatusDto
import network.lapis.cloud.shared.domain.FiscalLockDto
import network.lapis.cloud.shared.domain.FourSphereIncomeStatementDto
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.GeneralLedgerDto
import network.lapis.cloud.shared.domain.IncomeStatementDto
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.JournalEntryPageDto
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import network.lapis.cloud.shared.domain.JournalEntryReversalResultDto
import network.lapis.cloud.shared.domain.JournalEntrySnapshot
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.JournalPageQuery
import network.lapis.cloud.shared.domain.KassenbuchDto
import network.lapis.cloud.shared.domain.LedgerAccountDto
import network.lapis.cloud.shared.domain.LedgerAccountInput
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.PartyDonationVerdictSnapshot
import network.lapis.cloud.shared.domain.PostingDto
import network.lapis.cloud.shared.domain.PostingInput
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.PostingSnapshot
import network.lapis.cloud.shared.domain.RegionalChapterRefDto
import network.lapis.cloud.shared.domain.ReserveType
import network.lapis.cloud.shared.domain.StandardAssociationChart
import network.lapis.cloud.shared.domain.StandardChartAppliedSnapshot
import network.lapis.cloud.shared.domain.StandardChartResultDto
import network.lapis.cloud.shared.domain.StandardPartyChart
import network.lapis.cloud.shared.domain.UseOfFundsStatementDto
import network.lapis.cloud.shared.domain.VatNotApplicableReason
import network.lapis.cloud.shared.domain.VatRate
import network.lapis.cloud.shared.domain.VatReturnPreviewDto
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.CertifiedDonationReversalException
import network.lapis.cloud.shared.rpc.ChapterDonationFederalOnlyException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IAccountingService
import network.lapis.cloud.shared.rpc.JournalEntryAlreadyReversedException
import network.lapis.cloud.shared.rpc.JournalRequestIdConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.ReversalDateInvalidException
import network.lapis.cloud.shared.rpc.ReversalOfReversalException
import network.lapis.cloud.shared.rpc.SourceOwnedJournalEntryException
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

private val TREASURY_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.ADMIN)
private val ACCOUNTING_READ_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN)

/** V1.9.393: page size cap of [AccountingService.listJournalPage]. */
private const val MAX_LIST_RESULTS = 200

/** V1.9.399: allowed length of the trimmed reason of a reversal (column `journal_entry_reversal.reason`). */
private val REVERSAL_REASON_LENGTH = 10..1000

/** V1.9.404: refusal reasons that CHAPTER_DONATION replaces for a chapter treasurer (`null` = otherwise reversible). */
private val CHAPTER_OUTRANKED_REASONS = setOf(null, "CERTIFIED", "DONATION_YEAR_CLOSED")

/** V1.9.393: size of the `inList` chunks of the bulk journal reads. */
private const val JOURNAL_CHUNK_SIZE = 1_000

/** Defensive backstop for [AccountingService.listExternalDonors] -- see that function's own KDoc. */
private const val EXTERNAL_DONOR_LIST_LIMIT = 2000

/** Smallest/largest calendar year [getAnnualFinancialStatement] accepts as a `fiscalYear`. */
private val FISCAL_YEAR_RANGE = 1000..9999

/** Mirrors `LedgerAccountTable.accountNumber` (`VARCHAR(10)`, see `V1__baseline.sql`) -- ASCII
 * digits only, matching [LedgerAccountDto] KDoc ("SKR42 number whose leading digit is the
 * Kontenklasse"). See [AccountingService.requireValidAccountNumberFormat] for why this is
 * enforced here and not just by the column length. */
private val ACCOUNT_NUMBER_FORMAT = Regex("^[0-9]{1,10}$")

/**
 * SKR42 chart of accounts + double-entry bookkeeping (V0.3.1, chart swapped from SKR49 in
 * V0.3.1.1). Implements [IAccountingService] --
 * see that interface's KDoc for the full lifecycle. Bookkeeping is treasury-only, not
 * member-public: every method requires at least [ACCOUNTING_READ_ROLES] (TREASURER/BOARD/ADMIN),
 * every write requires [TREASURY_ROLES] (TREASURER/ADMIN) -- same "TREASURY_ROLES + requireRole"
 * idiom [ContributionService] establishes.
 *
 * The balance invariant (Σdebit = Σcredit) is validated via the pure [JournalEntryBalance] helper
 * and enforced inside the same `transaction {}` that writes the [network.lapis.cloud.server.db
 * .generated.JournalEntryTable]/[network.lapis.cloud.server.db.generated.PostingTable] rows -- an
 * unbalanced attempt throws [ConflictException] and the whole transaction rolls back, so a
 * partially-written unbalanced entry can never be observed.
 *
 * DSGVO: [network.lapis.cloud.server.dsgvo.AccountingPersonalData] owns
 * [JournalEntryTable.createdBy] -- see that contributor's KDoc for why GoBD/§257 HGB retention
 * overrides DSGVO erasure here (accounting records are never anonymized/deleted).
 */
class AccountingService(
    private val call: ApplicationCall,
) : IAccountingService {
    override suspend fun createLedgerAccount(input: LedgerAccountInput): LedgerAccountDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        validateLedgerAccountInput(input)
        return transaction {
            val id = insertLedgerAccountInTx(input)
            loadLedgerAccount(id)
        }
    }

    /** The three format/consistency checks shared by [createLedgerAccount] and [createStandardChart]. */
    private fun validateLedgerAccountInput(input: LedgerAccountInput) {
        requireValidAccountNumberFormat(input.accountNumber)
        requireReserveTypeOnlyOnEquity(type = input.type, reserveType = input.reserveType)
        requireCashRegisterOnlyOnAsset(type = input.type, isCashRegister = input.isCashRegister)
    }

    /** Duplicate pre-check + insert + unique-violation backstop. Must run inside a `transaction {}`. */
    private fun insertLedgerAccountInTx(input: LedgerAccountInput): Uuid {
        check(TransactionManager.currentOrNull() != null) { "insertLedgerAccountInTx must run inside an open transaction" }
        val duplicate =
            LedgerAccountTable
                .selectAll()
                .where { LedgerAccountTable.accountNumber eq input.accountNumber }
                .count() > 0
        if (duplicate) {
            throw ConflictException("LedgerAccount with accountNumber ${input.accountNumber} already exists")
        }
        val id = Uuid.random()
        try {
            LedgerAccountTable.insert {
                it[LedgerAccountTable.id] = id
                it[accountNumber] = input.accountNumber
                it[name] = input.name
                it[accountClass] = input.accountClass
                it[type] = input.type
                it[active] = input.active
                it[reserveType] = input.reserveType
                it[isCashRegister] = input.isCashRegister
            }
        } catch (e: ExposedSQLException) {
            if (!e.isUniqueViolation()) throw e // V1.9.55: a timeout is not a duplicate
            // Application-level pre-check above is racy under concurrency on its own -- the
            // DB-level UNIQUE (uq_ledger_account_number) is the real backstop, same
            // "pre-check + ExposedSQLException backstop" idiom as ElectionService's receipt
            // code / duplicate-vote handling.
            throw ConflictException("LedgerAccount with accountNumber ${input.accountNumber} already exists")
        }
        return id
    }

    /**
     * V1.9.206. Applies [StandardAssociationChart]. Serialised by a row lock on the organization
     * settings row (taken BEFORE the audit chain row [AuditLogRecorder] locks -- the same order every
     * settings writer uses), so two parallel calls cannot interleave. All-or-nothing: any failure
     * rolls the whole transaction back, so a half chart is never observable.
     */
    override suspend fun createStandardChart(): StandardChartResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        // Self-check of the static data: a failure here is a programming error, not a user error.
        StandardAssociationChart.accounts.forEach { validateLedgerAccountInput(StandardAssociationChart.toInput(it)) }
        val result =
            transaction {
                OrganizationSettingsTable
                    .selectAll()
                    .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                    .forUpdate()
                    .single()
                val existing =
                    LedgerAccountTable
                        .select(LedgerAccountTable.accountNumber)
                        .orderBy(LedgerAccountTable.accountNumber, SortOrder.ASC)
                        .map { it[LedgerAccountTable.accountNumber] }
                        .toSet()
                val created = mutableListOf<String>()
                val skipped = mutableListOf<String>()
                for (proposed in StandardAssociationChart.accounts) {
                    if (proposed.accountNumber in existing) {
                        skipped += proposed.accountNumber
                    } else {
                        insertLedgerAccountInTx(StandardAssociationChart.toInput(proposed))
                        created += proposed.accountNumber
                    }
                }
                if (created.isNotEmpty()) {
                    AuditLogRecorder.record(
                        actorMemberId = current.memberId,
                        actorRole = current.role,
                        entityType = AuditEntityType.ORGANIZATION_SETTINGS,
                        entityId = ORGANIZATION_SETTINGS_ID,
                        action = AuditAction.UPDATE,
                        before = null,
                        after =
                            Json.encodeToString(
                                StandardChartAppliedSnapshot.serializer(),
                                StandardChartAppliedSnapshot(
                                    chartVersion = StandardAssociationChart.VERSION,
                                    created = created,
                                    skipped = skipped,
                                ),
                            ),
                    )
                }
                StandardChartResultDto(created = created, skipped = skipped)
            }
        logger.info { "standard chart applied: created=${result.created.size} skipped=${result.skipped.size}" }
        return result
    }

    /**
     * V1.9.289 (R4a). Same contract as [createStandardChart] for the [StandardPartyChart]: TREASURY_ROLES, only for a political party, idempotent,
     * one transaction under the settings row lock, at most one aggregated ORGANIZATION_SETTINGS/UPDATE audit entry. A number that exists with the
     * SAME name is `skipped`; one that exists with ANOTHER name is `conflicting` -- nothing is renamed or renumbered. No mapping to report positions
     * is created: those stay a proposal in the report's "Kontenzuordnung" tab.
     */
    override suspend fun createStandardPartyChart(): StandardChartResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        StandardPartyChart.accounts.forEach { validateLedgerAccountInput(StandardPartyChart.toInput(it)) }
        val result =
            transaction {
                OrganizationSettingsTable
                    .selectAll()
                    .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                    .forUpdate()
                    .single()
                if (!isPoliticalParty()) throw BadRequestException("The party chart is only available to political parties")
                val existing =
                    LedgerAccountTable
                        .select(LedgerAccountTable.accountNumber, LedgerAccountTable.name)
                        .associate { it[LedgerAccountTable.accountNumber] to it[LedgerAccountTable.name] }
                val created = mutableListOf<String>()
                val skipped = mutableListOf<String>()
                val conflicting = mutableListOf<String>()
                for (proposed in StandardPartyChart.accounts) {
                    val number = proposed.account.accountNumber
                    val existingName = existing[number]
                    when {
                        existingName == null -> {
                            insertLedgerAccountInTx(StandardPartyChart.toInput(proposed))
                            created += number
                        }
                        existingName == proposed.account.name -> skipped += number
                        else -> conflicting += number
                    }
                }
                if (created.isNotEmpty()) {
                    AuditLogRecorder.record(
                        actorMemberId = current.memberId,
                        actorRole = current.role,
                        entityType = AuditEntityType.ORGANIZATION_SETTINGS,
                        entityId = ORGANIZATION_SETTINGS_ID,
                        action = AuditAction.UPDATE,
                        before = null,
                        after =
                            Json.encodeToString(
                                StandardChartAppliedSnapshot.serializer(),
                                StandardChartAppliedSnapshot(
                                    chartVersion = StandardPartyChart.VERSION,
                                    created = created,
                                    skipped = skipped,
                                    conflicting = conflicting,
                                ),
                            ),
                    )
                }
                StandardChartResultDto(created = created, skipped = skipped, conflicting = conflicting)
            }
        logger.info {
            "standard party chart applied: created=${result.created.size} skipped=${result.skipped.size} conflicting=${result.conflicting.size}"
        }
        return result
    }

    override suspend fun getFinanceSetupStatus(): FinanceSetupStatusDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction { loadFinanceSetupStatusInTx() }
    }

    /**
     * Welle V1.4.22 Audit-Nachtrag (MAJOR-1): deactivating an account that is still mapped as the
     * organization's payment bank / receivables / payables account is now refused. Before this guard
     * it left the open-items path in a dead end: the settle dialog kept offering "(Standard-Bankkonto
     * der Organisation)" (the mapping still pointed somewhere), while `settleOpenItem` rejected every
     * attempt because the account is inactive -- with no way out except an ADMIN noticing and
     * re-mapping. Deactivating is not deleting, so the fix is to make the treasurer clear the mapping
     * first, which is a two-second edit on the same screen ("Kontenzuordnung Zahlungsverkehr").
     *
     * Deliberately limited to those THREE mappings: they are the ones that HARD-fail (see
     * `OpenItemService.requirePaymentCapableAccount` and `OpenItemPostingBridge`'s
     * `receivables_account_not_asset_type`/`payables_*` paths). The fee/income/expense mappings only
     * degrade a booking to a recorded `postingError` that a later retry can still fix, so refusing a
     * deactivation for them would be stricter than the damage warrants -- and would break existing
     * chart-of-accounts housekeeping. [ConflictException], the same tier
     * `OrganizationSettingsService.requireValidPaymentAccountMapping` uses for "the account exists but
     * is wrong for this role".
     */
    override suspend fun deactivateLedgerAccount(id: String): LedgerAccountDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        val accountId = id.toAccountingUuid("LedgerAccount")
        return transaction {
            requireNotMappedAsPaymentAccount(accountId)
            val updated =
                LedgerAccountTable.update({ LedgerAccountTable.id eq accountId }) {
                    it[active] = false
                }
            if (updated == 0) throw NotFoundException("LedgerAccount $id not found")
            loadLedgerAccount(accountId)
        }
    }

    override suspend fun listLedgerAccounts(activeOnly: Boolean): List<LedgerAccountDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            // V1.9.289: a chapter treasurer may read the chart of accounts (master data, no amounts) to book.
            current.bookingScope(ACCOUNTING_READ_ROLES)
            val baseQuery = LedgerAccountTable.selectAll()
            val query = if (activeOnly) baseQuery.where { LedgerAccountTable.active eq true } else baseQuery
            query.orderBy(LedgerAccountTable.accountNumber, SortOrder.ASC).map { it.toLedgerAccountDto() }
        }
    }

    override suspend fun createCostCenter(input: CostCenterInput): CostCenterDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        requireNonBlankCostCenterCode(input.code)
        return transaction {
            val duplicate =
                CostCenterTable
                    .selectAll()
                    .where { CostCenterTable.code eq input.code }
                    .count() > 0
            if (duplicate) {
                throw ConflictException("CostCenter with code ${input.code} already exists")
            }
            val id = Uuid.random()
            try {
                CostCenterTable.insert {
                    it[CostCenterTable.id] = id
                    it[code] = input.code
                    it[name] = input.name
                    it[description] = input.description
                    it[active] = input.active
                }
            } catch (e: ExposedSQLException) {
                if (!e.isUniqueViolation()) throw e // V1.9.55: a timeout is not a duplicate
                // Application-level pre-check above is racy under concurrency on its own -- the
                // DB-level UNIQUE (uq_cost_center_code) is the real backstop, same "pre-check +
                // ExposedSQLException backstop" idiom as createLedgerAccount.
                throw ConflictException("CostCenter with code ${input.code} already exists")
            }
            loadCostCenter(id)
        }
    }

    override suspend fun deactivateCostCenter(id: String): CostCenterDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        val costCenterId = id.toAccountingUuid("CostCenter")
        return transaction {
            val updated =
                CostCenterTable.update({ CostCenterTable.id eq costCenterId }) {
                    it[active] = false
                }
            if (updated == 0) throw NotFoundException("CostCenter $id not found")
            loadCostCenter(costCenterId)
        }
    }

    override suspend fun listBookingUnits(): List<RegionalChapterRefDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            val scope = current.bookingScope(ACCOUNTING_READ_ROLES)
            RegionalChapterTable
                .selectAll()
                .let { query ->
                    if (scope is BookingScope.Chapters) query.where { RegionalChapterTable.id inList scope.ids } else query
                }.map { RegionalChapterRefDto(id = it[RegionalChapterTable.id].toString(), name = it[RegionalChapterTable.name]) }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
        }
    }

    override suspend fun listCostCenters(activeOnly: Boolean): List<CostCenterDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            current.bookingScope(ACCOUNTING_READ_ROLES)
            val baseQuery = CostCenterTable.selectAll()
            val query = if (activeOnly) baseQuery.where { CostCenterTable.active eq true } else baseQuery
            query.orderBy(CostCenterTable.code, SortOrder.ASC).map { it.toCostCenterDto() }
        }
    }

    override suspend fun createExternalDonor(input: ExternalDonorInput): ExternalDonorDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        requireNonBlankDisplayName(input.displayName)
        return transaction {
            val id = Uuid.random()
            ExternalDonorTable.insert {
                it[ExternalDonorTable.id] = id
                it[displayName] = input.displayName
                it[donorCategory] = input.donorCategory
                it[street] = input.street
                it[postalCode] = input.postalCode
                it[city] = input.city
                it[country] = input.country
                it[active] = input.active
            }
            loadExternalDonor(id)
        }
    }

    override suspend fun deactivateExternalDonor(id: String): ExternalDonorDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*TREASURY_ROLES)
        val donorId = id.toAccountingUuid("ExternalDonor")
        return transaction {
            val updated =
                ExternalDonorTable.update({ ExternalDonorTable.id eq donorId }) {
                    it[active] = false
                }
            if (updated == 0) throw NotFoundException("ExternalDonor $id not found")
            loadExternalDonor(donorId)
        }
    }

    override suspend fun listExternalDonors(activeOnly: Boolean): List<ExternalDonorDto> {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction {
            val baseQuery = ExternalDonorTable.selectAll()
            val query = if (activeOnly) baseQuery.where { ExternalDonorTable.active eq true } else baseQuery
            // Defensive cap (Review MAJOR #1, Welle V1.4.1b): the root cause of unbounded
            // external_donor growth (an anonymous embed-widget checkout leaving an orphan row
            // forever) is closed at the source -- see AnonymousDonationCheckout/PspWebhookIngestion
            // KDoc -- so this endpoint no longer needs to worry about the DEFAULT (activeOnly=true)
            // case growing without bound. This LIMIT is a backstop for the activeOnly=false path
            // only (DonorsScreen's explicit "include inactive" toggle, ACCOUNTING_READ_ROLES-gated,
            // not the public internet), so a genuinely large real-donor history still returns a
            // bounded RPC response rather than growing unbounded -- true pagination (cursor/offset)
            // does not exist anywhere in this RPC surface yet and is a disproportionate addition for
            // this fix; revisit if an org's real (non-orphan) donor count ever approaches this cap.
            //
            // Fix (Review MINOR, Welle V1.4.1b, "truncation can crowd out real donors"): `active
            // DESC` as the PRIMARY sort key, `displayName ASC` only as the tie-breaker within each
            // group -- every ACTIVE donor therefore sorts strictly before every inactive one and can
            // never be pushed past the LIMIT by an unbounded pile of PENDING (`active=false`)
            // anonymous-checkout placeholder rows, however many a slow-to-expire abandoned-checkout
            // window (see PspWebhookIngestion.ingestCheckoutExpired KDoc) lets accumulate before
            // `checkout.session.expired` cleans them up. Only the activeOnly=false "also show
            // inactive" tail can still be truncated -- unavoidable without real pagination, but no
            // longer at the cost of hiding genuinely active donors.
            query
                .orderBy(ExternalDonorTable.active to SortOrder.DESC, ExternalDonorTable.displayName to SortOrder.ASC)
                .limit(EXTERNAL_DONOR_LIST_LIMIT)
                .map { it.toExternalDonorDto() }
        }
    }

    override suspend fun getExternalDonor(id: String): ExternalDonorDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        val donorId = id.toAccountingUuid("ExternalDonor")
        return transaction { loadExternalDonor(donorId) }
    }

    override suspend fun saveDraftEntry(input: JournalEntryInput): JournalEntryDto {
        val current = resolveCurrentMember(call)
        return transaction {
            val scope = current.bookingScope(TREASURY_ROLES)
            val chapterId = resolveEntryChapter(scope = scope, input = input)
            // A draft need not balance yet ([requireBalanced] is deliberately NOT called here,
            // unlike postJournalEntry/postDraftEntry), but every amount must still round-trip
            // through DECIMAL(15,2) unchanged -- see [requireValidScale] KDoc for why skipping
            // this one check alone (Welle V1.4.13 regression) turned into an HTTP 500 instead of a
            // clean 400 -- and must still be strictly positive, see [requireNonNegativeAmounts]
            // KDoc (Security Round 2 MINOR, the same regression class for the sign instead of the
            // scale: a negative amount reaches VatCalculator.vatAmountOf and can produce a negative
            // vat_amount, tripping chk_posting_vat_amount_non_negative as an uncaught 500).
            requireValidTextLengths(input)
            requireValidScale(input.postings)
            requireWithinMaxAmount(input.postings)
            requireNonNegativeAmounts(input.postings)
            val donorMemberId = input.donorMemberId?.toAccountingUuid("Member")
            val externalDonorId = input.externalDonorId?.toAccountingUuid("ExternalDonor")
            if (donorMemberId != null) requireExistingMember(donorMemberId)
            val externalDonorCategory = externalDonorId?.let { loadExternalDonorCategory(it) }
            val effectiveDonorCategory =
                requireDonorMutualExclusionAndCategory(
                    donorMemberId = donorMemberId,
                    externalDonorId = externalDonorId,
                    inputCategory = input.donorCategory,
                    externalDonorCategory = externalDonorCategory,
                )
            insertJournalEntry(
                input = input,
                createdBy = current.memberId,
                actorRole = current.role,
                status = JournalEntryStatus.DRAFT,
                postedAt = null,
                donorMemberId = donorMemberId,
                externalDonorId = externalDonorId,
                donorCategory = effectiveDonorCategory,
                regionalChapterId = chapterId,
            )
        }
    }

    override suspend fun postJournalEntry(input: JournalEntryInput): JournalEntryDto {
        val current = resolveCurrentMember(call)
        val requestId = input.requestId?.let { parseRequestId(it) }
        val fingerprint = requestId?.let { JournalRequestFingerprint.of(input) }

        fun replay(): JournalEntryDto? {
            if (requestId == null) return null
            return transaction {
                val scope = current.bookingScope(TREASURY_ROLES)
                findByRequestId(requestId = requestId, fingerprint = requireNotNull(fingerprint), current = current, scope = scope)
                    ?.let { loadJournalEntry(it).forScope(scope) }
            }
        }
        replay()?.let { return it }
        return try {
            postJournalEntryOnce(current = current, input = input, requestId = requestId, fingerprint = fingerprint)
        } catch (e: ExposedSQLException) {
            // Two calls with the same request id ran in parallel: the loser's transaction is aborted, so the winner is read in a new one.
            if (!e.isUniqueViolation()) throw e
            replay() ?: throw e
        } catch (e: ConflictException) {
            // The winner of a parallel call may already have used up the cash balance this call was checked against.
            replay() ?: throw e
        }
    }

    private fun postJournalEntryOnce(
        current: CurrentMember,
        input: JournalEntryInput,
        requestId: Uuid?,
        fingerprint: String?,
    ): JournalEntryDto =
        transaction {
            val scope = current.bookingScope(TREASURY_ROLES)
            val chapterId = resolveEntryChapter(scope = scope, input = input)
            requireValidTextLengths(input)
            requireWithinMaxAmount(input.postings)
            requireBalanced(input.postings)
            requireActiveLedgerAccounts(input.postings.map { it.ledgerAccountId.toAccountingUuid("LedgerAccount") })
            requireActiveCostCenters(input.postings.mapNotNull { it.costCenterId?.toAccountingUuid("CostCenter") })
            val cashAccountIds =
                CashRegisterGuard.loadCashRegisterAccountIds(
                    input.postings.map { it.ledgerAccountId.toAccountingUuid("LedgerAccount") },
                )
            CashRegisterGuard.requireVoucherForCashPostings(voucherReference = input.voucherReference, cashAccountIds = cashAccountIds)
            CashRegisterGuard.requireNonNegativeCashBalances(
                postings = input.postings,
                cashAccountIds = cashAccountIds,
                regionalChapterId = chapterId,
            )
            val donorMemberId = input.donorMemberId?.toAccountingUuid("Member")
            val externalDonorId = input.externalDonorId?.toAccountingUuid("ExternalDonor")
            if (donorMemberId != null) requireExistingMember(donorMemberId)
            val externalDonorCategory = externalDonorId?.let { loadExternalDonorCategory(it) }
            val effectiveDonorCategory =
                requireDonorMutualExclusionAndCategory(
                    donorMemberId = donorMemberId,
                    externalDonorId = externalDonorId,
                    inputCategory = input.donorCategory,
                    externalDonorCategory = externalDonorCategory,
                )
            requireDonationIncomePosting(postings = input.postings, donorCategory = effectiveDonorCategory)
            var partyDonationVerdict: DonationComplianceResult? = null
            var partyDonationAmount: BigDecimal? = null
            var partyDonationPriorTotal: BigDecimal? = null
            if (effectiveDonorCategory != null && isPoliticalParty()) {
                val donationAmount = donationIncomeAmount(input.postings)
                val priorTotal =
                    priorPostedDonationTotalThisYear(
                        donorMemberId = donorMemberId,
                        externalDonorId = externalDonorId,
                        year = input.entryDate.year,
                        excludeEntryId = null,
                    )
                partyDonationVerdict =
                    requirePartyDonationAllowed(
                        donorCategory = effectiveDonorCategory,
                        donationAmount = donationAmount,
                        priorPostedTotalThisYear = priorTotal,
                    )
                partyDonationAmount = donationAmount
                partyDonationPriorTotal = priorTotal
            }
            val dto =
                insertJournalEntry(
                    input = input,
                    createdBy = current.memberId,
                    actorRole = current.role,
                    status = JournalEntryStatus.POSTED,
                    postedAt = nowLocalDateTime(),
                    donorMemberId = donorMemberId,
                    externalDonorId = externalDonorId,
                    donorCategory = effectiveDonorCategory,
                    regionalChapterId = chapterId,
                    requestId = requestId,
                    fingerprint = fingerprint,
                )
            // V0.5.3 GoBD audit log: only ever reached for an ALLOWED verdict -- a PROHIBITED
            // attempt throws inside requirePartyDonationAllowed above and rolls the whole
            // transaction back before insertJournalEntry (and therefore this) ever runs. See
            // AuditLogRecorder/14-audit-log.kuml.kts file header for why abandoned/rejected
            // attempts are a deliberate, documented gap in this wave's audit-log scope rather than
            // an oversight.
            if (effectiveDonorCategory != null && partyDonationVerdict != null) {
                recordPartyDonationVerdictAudit(
                    current = current,
                    journalEntryId = dto.id.toAccountingUuid("JournalEntry"),
                    donorCategory = effectiveDonorCategory,
                    donationAmount = partyDonationAmount!!,
                    priorPostedTotalThisYear = partyDonationPriorTotal!!,
                    duties = partyDonationVerdict.duties,
                )
            }
            dto
        }

    /** The entry already booked under [requestId], null if none. Refused if another person or other content used the id. */
    private fun findByRequestId(
        requestId: Uuid,
        fingerprint: String,
        current: CurrentMember,
        scope: BookingScope,
    ): Uuid? {
        val row =
            JournalEntryTable.selectAll().where { JournalEntryTable.clientRequestId eq requestId }.singleOrNull() ?: return null
        if (row[JournalEntryTable.createdBy] != current.memberId ||
            row[JournalEntryTable.clientRequestFingerprint] != fingerprint ||
            !scope.covers(row[JournalEntryTable.regionalChapterId])
        ) {
            throw JournalRequestIdConflictException()
        }
        return row[JournalEntryTable.id]
    }

    private fun parseRequestId(value: String): Uuid =
        runCatching { Uuid.parse(value) }.getOrNull() ?: throw BadRequestException("requestId must be a UUID")

    override suspend fun postDraftEntry(id: String): JournalEntryDto {
        val current = resolveCurrentMember(call)
        val entryId = id.toAccountingUuid("JournalEntry")
        return transaction {
            val scope = current.bookingScope(TREASURY_ROLES)
            val entryRow = requireJournalEntryRow(entryId)
            val entryChapterId = entryRow[JournalEntryTable.regionalChapterId]
            // V1.9.289: an entry outside the scope does not exist for a chapter treasurer (404, not 403: nothing can be enumerated).
            if (!scope.covers(entryChapterId)) throw NotFoundException("JournalEntry $id not found")
            if (scope is BookingScope.Chapters &&
                (
                    entryRow[JournalEntryTable.donorMemberId] != null ||
                        entryRow[JournalEntryTable.externalDonorId] != null ||
                        entryRow[JournalEntryTable.donorCategory] != null
                )
            ) {
                throw ChapterDonationFederalOnlyException()
            }
            if (entryRow[JournalEntryTable.status] != JournalEntryStatus.DRAFT) {
                throw ConflictException("JournalEntry $id is ${entryRow[JournalEntryTable.status]}, expected DRAFT")
            }
            // V1.9.399: a draft dated in a closed year stays a draft.
            FiscalPeriodLock.requireOpen(entryDate = entryRow[JournalEntryTable.entryDate], draft = true)
            // Welle V1.4.13: the ResultRows themselves are kept (not just mapped away into
            // PostingInput) -- postDraftEntry does NOT re-insert postings (unlike postJournalEntry/
            // saveDraftEntry via insertJournalEntry), so `vat_amount` must be re-frozen on these
            // EXISTING rows after the status flips to POSTED (see the explicit PostingTable.update
            // loop below).
            val postingRows =
                PostingTable
                    .selectAll()
                    .where { PostingTable.journalEntryId eq entryId }
                    .toList()
            val postings =
                postingRows.map { row ->
                    PostingInput(
                        ledgerAccountId = row[PostingTable.ledgerAccountId].toString(),
                        side = row[PostingTable.side],
                        amount = row[PostingTable.amount],
                        // JournalEntryBalance ignores sphere, but PostingInput now requires it
                        // -- see class KDoc for the no-silent-default rationale.
                        sphere = row[PostingTable.sphere],
                        costCenterId = row[PostingTable.costCenterId]?.toString(),
                        // Welle V1.4.13: read the STORED vat_rate. Without this the re-read used to
                        // silently drop it (PostingInput.vatRate defaults to UNCLASSIFIED), so the
                        // audit snapshot of the DRAFT->POSTED transition would falsely show
                        // UNCLASSIFIED even for a draft that carried a real rate.
                        vatRate = row[PostingTable.vatRate],
                    )
                }
            requireBalanced(postings)
            requireActiveLedgerAccounts(postings.map { it.ledgerAccountId.toAccountingUuid("LedgerAccount") })
            requireActiveCostCenters(postings.mapNotNull { it.costCenterId?.toAccountingUuid("CostCenter") })
            val cashAccountIds =
                CashRegisterGuard.loadCashRegisterAccountIds(postings.map { it.ledgerAccountId.toAccountingUuid("LedgerAccount") })
            CashRegisterGuard.requireVoucherForCashPostings(
                voucherReference = entryRow[JournalEntryTable.voucherReference],
                cashAccountIds = cashAccountIds,
            )
            CashRegisterGuard.requireNonNegativeCashBalances(
                postings = postings,
                cashAccountIds = cashAccountIds,
                regionalChapterId = entryChapterId,
            )
            val donorCategory = entryRow[JournalEntryTable.donorCategory]
            requireDonationIncomePosting(postings = postings, donorCategory = donorCategory)
            var partyDonationVerdict: DonationComplianceResult? = null
            var partyDonationAmount: BigDecimal? = null
            var partyDonationPriorTotal: BigDecimal? = null
            if (donorCategory != null && isPoliticalParty()) {
                val donationAmount = donationIncomeAmount(postings)
                val priorTotal =
                    priorPostedDonationTotalThisYear(
                        donorMemberId = entryRow[JournalEntryTable.donorMemberId],
                        externalDonorId = entryRow[JournalEntryTable.externalDonorId],
                        year = entryRow[JournalEntryTable.entryDate].year,
                        excludeEntryId = entryId,
                    )
                partyDonationVerdict =
                    requirePartyDonationAllowed(
                        donorCategory = donorCategory,
                        donationAmount = donationAmount,
                        priorPostedTotalThisYear = priorTotal,
                    )
                partyDonationAmount = donationAmount
                partyDonationPriorTotal = priorTotal
            }

            // V0.5.3 GoBD audit log: capture the DRAFT->POSTED transition. `now` is computed once
            // and reused for both the DB write and the `after` snapshot so they can never disagree
            // on the exact postedAt instant.
            val now = nowLocalDateTime()
            val beforeSnapshot =
                JournalEntrySnapshot(
                    entryDate = entryRow[JournalEntryTable.entryDate],
                    description = entryRow[JournalEntryTable.description],
                    voucherReference = entryRow[JournalEntryTable.voucherReference],
                    status = JournalEntryStatus.DRAFT,
                    postedAt = null,
                    createdBy = entryRow[JournalEntryTable.createdBy].toString(),
                    donorMemberId = entryRow[JournalEntryTable.donorMemberId]?.toString(),
                    externalDonorId = entryRow[JournalEntryTable.externalDonorId]?.toString(),
                    donorCategory = donorCategory,
                    regionalChapterId = entryChapterId?.toString(),
                    postings =
                        postingRows.map { row ->
                            PostingSnapshot(
                                ledgerAccountId = row[PostingTable.ledgerAccountId].toString(),
                                side = row[PostingTable.side],
                                amount = row[PostingTable.amount],
                                sphere = row[PostingTable.sphere],
                                costCenterId = row[PostingTable.costCenterId]?.toString(),
                                vatRate = row[PostingTable.vatRate],
                                vatAmount = row[PostingTable.vatAmount],
                            )
                        },
                )

            JournalEntryTable.update({ JournalEntryTable.id eq entryId }) {
                it[status] = JournalEntryStatus.POSTED
                it[postedAt] = now
            }

            // Welle V1.4.13: vat_rate/vat_amount are re-frozen at the DRAFT->POSTED transition --
            // the moment of POSTING is the moment both freeze (same donor_category doctrine as
            // journal_entry.donor_category's own snapshot). For an unchanged vatActive()/rounding
            // rule this is idempotent (recomputes the identical values); it exists so (a) a future
            // rounding-rule change can never retroactively rewrite an already-POSTED period, only
            // affect entries posted from then on, and (b) `vatActive()` is re-checked NOW, not at
            // save-draft time -- a draft saved while VAT was active, then posted after ADMIN
            // disabled the module (or flipped is_kleinunternehmer), is normalized to UNCLASSIFIED/
            // 0.00 exactly like [insertJournalEntry] normalizes a fresh posting, instead of carrying
            // a real rate into an organization for which VAT is (now) off -- see
            // [vatActive]'s own KDoc "byte-for-byte indistinguishable from a pre-V1.4.13 one". One
            // PostingTable.update per row -- the postings of one entry are a handful, never a batch
            // worth optimizing.
            val vatActiveNow = vatActive()
            val effectivePostingSnapshots =
                postingRows.map { row ->
                    val effectiveRate = if (vatActiveNow) row[PostingTable.vatRate] else VatRate.UNCLASSIFIED
                    val effectiveVatAmount = VatCalculator.vatAmountOf(gross = row[PostingTable.amount], rate = effectiveRate)
                    PostingTable.update({ PostingTable.id eq row[PostingTable.id] }) {
                        it[vatRate] = effectiveRate
                        it[vatAmount] = effectiveVatAmount
                    }
                    PostingSnapshot(
                        ledgerAccountId = row[PostingTable.ledgerAccountId].toString(),
                        side = row[PostingTable.side],
                        amount = row[PostingTable.amount],
                        sphere = row[PostingTable.sphere],
                        costCenterId = row[PostingTable.costCenterId]?.toString(),
                        vatRate = effectiveRate,
                        vatAmount = effectiveVatAmount,
                    )
                }

            AuditLogRecorder.record(
                actorMemberId = current.memberId,
                actorRole = current.role,
                entityType = AuditEntityType.JOURNAL_ENTRY,
                entityId = entryId,
                action = AuditAction.POST,
                before = Json.encodeToString(JournalEntrySnapshot.serializer(), beforeSnapshot),
                // Built from effectivePostingSnapshots (the values just WRITTEN above), never from
                // beforeSnapshot.copy(...) -- beforeSnapshot.postings carries the pre-re-freeze
                // vat_rate/vat_amount, which the GoBD "after" record of a DRAFT->POSTED transition
                // must not repeat once the DB and the audit trail have diverged (see this
                // function's KDoc for why the two can disagree at all).
                after =
                    Json.encodeToString(
                        JournalEntrySnapshot.serializer(),
                        beforeSnapshot.copy(status = JournalEntryStatus.POSTED, postedAt = now, postings = effectivePostingSnapshots),
                    ),
                occurredAt = now,
            )
            // Only ever reached for an ALLOWED verdict -- see postJournalEntry's own comment on
            // the same pattern for the full rationale.
            if (donorCategory != null && partyDonationVerdict != null) {
                recordPartyDonationVerdictAudit(
                    current = current,
                    journalEntryId = entryId,
                    donorCategory = donorCategory,
                    donationAmount = partyDonationAmount!!,
                    priorPostedTotalThisYear = partyDonationPriorTotal!!,
                    duties = partyDonationVerdict.duties,
                    occurredAt = now,
                )
            }

            loadJournalEntry(entryId)
        }
    }

    override suspend fun getFiscalLock(): FiscalLockDto {
        val current = resolveCurrentMember(call)
        return transaction {
            current.bookingScope(ACCOUNTING_READ_ROLES)
            FiscalLockDto(lockedThrough = FiscalPeriodLock.lockedThroughForRead())
        }
    }

    override suspend fun reverseJournalEntry(input: JournalEntryReversalInput): JournalEntryReversalResultDto {
        val current = resolveCurrentMember(call)
        val originalId = input.entryId.toAccountingUuid("JournalEntry")
        val requestId = input.requestId?.let { parseRequestId(it) }
        val fingerprint = requestId?.let { JournalRequestFingerprint.of(input) }

        fun result(
            reversalId: Uuid,
            scope: BookingScope,
        ) = JournalEntryReversalResultDto(
            original = loadJournalEntry(originalId).forScope(scope),
            reversal = loadJournalEntry(reversalId).forScope(scope),
        )

        fun replay(): JournalEntryReversalResultDto? {
            if (requestId == null) return null
            return transaction {
                val scope = current.bookingScope(TREASURY_ROLES)
                findByRequestId(requestId = requestId, fingerprint = requireNotNull(fingerprint), current = current, scope = scope)
                    ?.let { result(it, scope) }
            }
        }
        replay()?.let { return it }
        return try {
            transaction {
                val scope = current.bookingScope(TREASURY_ROLES)
                val reversalId =
                    reverseInTx(
                        current = current,
                        scope = scope,
                        input = input,
                        originalId = originalId,
                        requestId = requestId,
                        fingerprint = fingerprint,
                    )
                result(reversalId, scope)
            }
        } catch (e: ExposedSQLException) {
            if (!e.isUniqueViolation()) throw e
            replay() ?: throw JournalEntryAlreadyReversedException()
        } catch (e: JournalEntryAlreadyReversedException) {
            replay() ?: throw e
        } catch (e: CertifiedDonationReversalException) {
            CertifiedReversalRejections.recordAfterRollback(entryId = originalId, actor = current)
            throw e
        }
    }

    private fun reverseInTx(
        current: CurrentMember,
        scope: BookingScope,
        input: JournalEntryReversalInput,
        originalId: Uuid,
        requestId: Uuid?,
        fingerprint: String?,
    ): Uuid {
        // The lock serialises concurrent reversals of one entry. NO KEY UPDATE on PostgreSQL: foreign keys of the new link row and of
        // payment rows only need FOR KEY SHARE on this row and must not be blocked (row-locks.adoc). UNIQUE(reversed_entry_id) backs it up.
        val original =
            JournalEntryTable
                .selectAll()
                .where { JournalEntryTable.id eq originalId }
                .forNonKeyUpdate()
                .singleOrNull()
        if (original == null || !scope.covers(original[JournalEntryTable.regionalChapterId])) {
            throw NotFoundException("JournalEntry $originalId not found")
        }
        val donorCategory = original[JournalEntryTable.donorCategory]
        if (scope is BookingScope.Chapters &&
            isDonation(
                category = donorCategory,
                memberId = original[JournalEntryTable.donorMemberId],
                externalDonorId = original[JournalEntryTable.externalDonorId],
            )
        ) {
            throw ChapterDonationFederalOnlyException()
        }
        if (original[JournalEntryTable.status] != JournalEntryStatus.POSTED) {
            throw ConflictException("JournalEntry $originalId is ${original[JournalEntryTable.status]}, expected POSTED")
        }
        val links =
            JournalEntryReversalTable
                .selectAll()
                .where {
                    (JournalEntryReversalTable.reversalEntryId eq originalId) or (JournalEntryReversalTable.reversedEntryId eq originalId)
                }.toList()
        if (links.any { it[JournalEntryReversalTable.reversalEntryId] == originalId }) throw ReversalOfReversalException()
        if (links.isNotEmpty()) throw JournalEntryAlreadyReversedException()
        val origin = JournalEntryOriginResolver.resolve(originalId)
        if (origin == JournalOrigin.REVERSAL) throw ReversalOfReversalException()
        if (origin != JournalOrigin.MANUAL) {
            throw SourceOwnedJournalEntryException(
                origin = origin.name,
                hasSourceWorkflow = origin == JournalOrigin.OPEN_ITEM || origin == JournalOrigin.TRAVEL_LTR,
            )
        }

        val date = input.reversalDate
        val originalDate = original[JournalEntryTable.entryDate]
        if (date < originalDate) throw ReversalDateInvalidException(reason = "BEFORE_ORIGINAL")
        if (date > OrganizationTimeZone.today()) throw ReversalDateInvalidException(reason = "IN_FUTURE")
        FiscalPeriodLock.requireOpen(entryDate = date)
        // Donor year totals (§ 25 PartG) are per calendar year: a reversal in another year would leave the old year unchanged.
        if (donorCategory != null && date.year != originalDate.year) {
            throw ReversalDateInvalidException(reason = "OTHER_YEAR_FOR_DONATION")
        }
        val reason = input.reason.trim()
        if (reason.length !in REVERSAL_REASON_LENGTH || reason.any { it.isISOControl() && it != '\n' }) {
            throw BadRequestException("reason must be 10 to 1000 characters without control characters")
        }

        val write =
            JournalReversal.mirror(
                originalId = originalId,
                on = date,
                description = "Storno: ${original[JournalEntryTable.description]}",
                reason = reason,
                actor = current.memberId,
                role = current.role,
            )
        // A deactivated account is deliberately allowed: a reversal is no new use of it. The cash register rules apply.
        val cashAccountIds = CashRegisterGuard.loadCashRegisterAccountIds(write.postings.map { it.ledgerAccountId })
        CashRegisterGuard.requireVoucherForCashPostings(voucherReference = write.voucherReference, cashAccountIds = cashAccountIds)
        CashRegisterGuard.requireNonNegativeCashBalances(
            postings =
                write.postings.map {
                    PostingInput(
                        ledgerAccountId = it.ledgerAccountId.toString(),
                        side = it.side,
                        amount = it.amount,
                        sphere = it.sphere,
                    )
                },
            cashAccountIds = cashAccountIds,
            regionalChapterId = write.regionalChapterId,
        )
        return JournalEntryWriter.insert(write.copy(clientRequestId = requestId, clientRequestFingerprint = fingerprint))
    }

    override suspend fun getJournalEntry(id: String): JournalEntryDto {
        val current = resolveCurrentMember(call)
        val entryId = id.toAccountingUuid("JournalEntry")
        return transaction {
            val scope = current.bookingScope(ACCOUNTING_READ_ROLES)
            val row = requireJournalEntryRow(entryId)
            if (!scope.covers(row[JournalEntryTable.regionalChapterId])) throw NotFoundException("JournalEntry $id not found")
            loadJournalEntry(entryId).forScope(scope)
        }
    }

    override suspend fun listJournal(
        from: LocalDate?,
        to: LocalDate?,
        status: JournalEntryStatus?,
        donorMemberId: String?,
        unitFilter: String?,
    ): List<JournalEntryDto> {
        val current = resolveCurrentMember(call)
        val donorId = donorMemberId?.toAccountingUuid("Member")
        return transaction {
            val scope = current.bookingScope(ACCOUNTING_READ_ROLES)
            val conditions =
                journalConditions(scope = scope, from = from, to = to, status = status, donorId = donorId, unitFilter = unitFilter)
            // V1.9.393: id is the final tiebreaker, so two entries with the same date and creation time always come in the same order.
            val rows =
                journalQuery(conditions)
                    .orderBy(
                        JournalEntryTable.entryDate to SortOrder.ASC,
                        JournalEntryTable.createdAt to SortOrder.ASC,
                        JournalEntryTable.id to SortOrder.ASC,
                    ).toList()
            toScopedJournalEntries(rows = rows, scope = scope)
        }
    }

    override suspend fun listJournalPage(query: JournalPageQuery): JournalEntryPageDto {
        val current = resolveCurrentMember(call)
        val donorId = query.donorMemberId?.toAccountingUuid("Member")
        val pageSize = query.limit.coerceIn(1, MAX_LIST_RESULTS)
        val pageOffset = query.offset.coerceAtLeast(0)
        return transaction {
            val scope = current.bookingScope(ACCOUNTING_READ_ROLES)
            val conditions =
                journalConditions(
                    scope = scope,
                    from = query.from,
                    to = query.to,
                    status = query.status,
                    donorId = donorId,
                    unitFilter = query.unitFilter,
                ) + if (query.hideReversed) hideReversedConditions() else emptyList()
            val totalCount = journalQuery(conditions).count()
            val direction = if (query.oldestFirst) SortOrder.ASC else SortOrder.DESC
            val rows =
                journalQuery(conditions)
                    .orderBy(
                        JournalEntryTable.entryDate to direction,
                        JournalEntryTable.createdAt to direction,
                        JournalEntryTable.id to direction,
                    ).limit(pageSize)
                    .offset(pageOffset.toLong())
                    .toList()
            JournalEntryPageDto(entries = toScopedJournalEntries(rows = rows, scope = scope), totalCount = totalCount)
        }
    }

    /**
     * The filter of [listJournal] and [listJournalPage]. The caller resolves the [BookingScope] itself (the scan in
     * `BookingScopeAllowlistScanTest` needs the `bookingScope` call inside the RPC method). Runs inside the caller's transaction.
     */
    private fun journalConditions(
        scope: BookingScope,
        from: LocalDate?,
        to: LocalDate?,
        status: JournalEntryStatus?,
        donorId: Uuid?,
        unitFilter: String?,
    ): List<Op<Boolean>> {
        // V1.9.289: the donor filter would reveal who donated; a chapter treasurer never sees donors.
        if (scope is BookingScope.Chapters && donorId != null) throw ForbiddenException()
        val conditions = mutableListOf<Op<Boolean>>()
        scope.journalCondition(unitFilter)?.let { conditions += it }
        if (from != null) conditions += (JournalEntryTable.entryDate greaterEq from)
        if (to != null) conditions += (JournalEntryTable.entryDate lessEq to)
        if (status != null) conditions += (JournalEntryTable.status eq status)
        if (donorId != null) conditions += (JournalEntryTable.donorMemberId eq donorId)
        return conditions
    }

    /** V1.9.399: neither reversed entries nor reversals; part of the WHERE clause, so paging and the total stay exact. */
    private fun hideReversedConditions(): List<Op<Boolean>> =
        listOf(
            JournalEntryTable.id notInSubQuery JournalEntryReversalTable.select(JournalEntryReversalTable.reversedEntryId),
            JournalEntryTable.id notInSubQuery JournalEntryReversalTable.select(JournalEntryReversalTable.reversalEntryId),
        )

    private fun journalQuery(conditions: List<Op<Boolean>>): Query {
        val baseQuery = JournalEntryTable.selectAll()
        return if (conditions.isEmpty()) baseQuery else baseQuery.where { conditions.reduce { a, b -> a and b } }
    }

    /** V1.9.393: postings and display names of all [rows] are loaded in a fixed number of (chunked) queries, never per entry. */
    private fun toScopedJournalEntries(
        rows: List<ResultRow>,
        scope: BookingScope,
    ): List<JournalEntryDto> {
        val postings = loadPostingsFor(rows.map { it[JournalEntryTable.id] })
        val names = loadJournalNames(rows)
        val extras = loadJournalExtras(rows)
        val receipts = DonationReceiptStatusLoader.load(rows.map { it[JournalEntryTable.id] })
        val context = ReversalContext(lockedThrough = FiscalPeriodLock.lockedThroughForRead(), certified = receipts.keys)
        val entries =
            rows.map {
                val id = it[JournalEntryTable.id]
                it
                    .toJournalEntryDto(postings = postings[id].orEmpty(), names = names)
                    .withReversalState(extras = extras.getValue(id), context = context)
                    .copy(receiptStatus = receipts[id])
            }
        return withEarlierReceiptHint(entries).map { it.forScope(scope) }
    }

    override suspend fun getGeneralLedgerAccount(
        ledgerAccountId: String,
        from: LocalDate?,
        to: LocalDate?,
        unitFilter: String?,
    ): GeneralLedgerDto {
        val current = resolveCurrentMember(call)
        val accountId = ledgerAccountId.toAccountingUuid("LedgerAccount")
        return transaction {
            val scope = current.bookingScope(ACCOUNTING_READ_ROLES)
            val accountRow =
                LedgerAccountTable.selectAll().where { LedgerAccountTable.id eq accountId }.singleOrNull()
                    ?: throw NotFoundException("LedgerAccount $ledgerAccountId not found")

            val conditions =
                mutableListOf<Op<Boolean>>(
                    PostingTable.ledgerAccountId eq accountId,
                    // Only POSTED entries move the ledger -- a DRAFT entry's postings are
                    // provisional and must never contribute to a running balance.
                    JournalEntryTable.status eq JournalEntryStatus.POSTED,
                )
            if (from != null) conditions += (JournalEntryTable.entryDate greaterEq from)
            if (to != null) conditions += (JournalEntryTable.entryDate lessEq to)
            scope.journalCondition(unitFilter)?.let { conditions += it }

            val rows =
                (PostingTable innerJoin JournalEntryTable)
                    .selectAll()
                    .where { conditions.reduce { a, b -> a and b } }
                    .orderBy(JournalEntryTable.entryDate to SortOrder.ASC, JournalEntryTable.createdAt to SortOrder.ASC)
                    .toList()

            val lines =
                rows.map { row ->
                    GeneralLedgerCalculator.LedgerLine(
                        journalEntryId = row[JournalEntryTable.id].toString(),
                        entryDate = row[JournalEntryTable.entryDate],
                        description = row[JournalEntryTable.description],
                        side = row[PostingTable.side],
                        amount = row[PostingTable.amount],
                    )
                }
            val type = accountRow[LedgerAccountTable.type]
            val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(type)
            val ledgerLines = GeneralLedgerCalculator.runningBalances(lines = lines, normalBalanceSide = normalSide)

            GeneralLedgerDto(
                ledgerAccountId = accountId.toString(),
                accountNumber = accountRow[LedgerAccountTable.accountNumber],
                name = accountRow[LedgerAccountTable.name],
                type = type,
                openingBalance = BigDecimal.ZERO,
                closingBalance = ledgerLines.lastOrNull()?.runningBalance ?: BigDecimal.ZERO,
                lines = ledgerLines,
            )
        }
    }

    override suspend fun getIncomeStatement(
        from: LocalDate?,
        to: LocalDate,
    ): IncomeStatementDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction {
            FinancialStatementCalculator.incomeStatement(balances = loadAccountBalances(from = from, to = to), from = from, to = to)
        }
    }

    override suspend fun getBalanceSheet(asOf: LocalDate): BalanceSheetDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction {
            // Cumulative from inception (from = null) -- see BalanceSheetDto KDoc for why the
            // Bilanz is never windowed to a fiscal-year `from`.
            FinancialStatementCalculator.balanceSheet(balances = loadAccountBalances(from = null, to = asOf), asOf = asOf)
        }
    }

    override suspend fun getFourSphereIncomeStatement(
        from: LocalDate?,
        to: LocalDate,
    ): FourSphereIncomeStatementDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction {
            FinancialStatementCalculator.fourSphereIncomeStatement(
                balances = loadSphereAccountBalances(from = from, to = to),
                from = from,
                to = to,
            )
        }
    }

    override suspend fun getCostCenterReport(
        from: LocalDate?,
        to: LocalDate,
    ): CostCenterReportDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction {
            FinancialStatementCalculator.costCenterReport(
                balances = loadCostCenterAccountBalances(from = from, to = to),
                from = from,
                to = to,
            )
        }
    }

    override suspend fun getDonationDutyReport(calendarYear: Int): DonationDutyReportDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        return transaction {
            if (!isPoliticalParty()) {
                return@transaction DonationDutyReportDto(
                    calendarYear = calendarYear,
                    partyRulesApply = false,
                    donorDuties = emptyList(),
                    anonymousForwarding = emptyList(),
                )
            }

            val yearEntries = loadDonationYearEntries(calendarYear)

            val anonymousForwarding =
                yearEntries
                    .filter { it.donorCategory == DonorCategory.ANONYMOUS }
                    .filter { it.amount.compareTo(PartyDonationComplianceCalculator.ANONYMOUS_FORWARDING_THRESHOLD_EUR) > 0 }
                    .map { AnonymousDonationDutyDto(journalEntryId = it.id.toString(), entryDate = it.entryDate, amount = it.amount) }

            val donorDuties =
                yearEntries
                    .filter { it.donorCategory != DonorCategory.ANONYMOUS }
                    .groupBy { it.donorMemberId to it.externalDonorId }
                    .mapNotNull { (donorKey, entries) ->
                        val (donorMemberId, externalDonorId) = donorKey
                        val annualTotal = entries.fold(BigDecimal.ZERO) { acc, entry -> acc + entry.amount }
                        val category = entries.first().donorCategory
                        val result =
                            PartyDonationComplianceCalculator.check(
                                amount = annualTotal,
                                category = category,
                                priorPostedTotalThisYear = BigDecimal.ZERO,
                            )
                        val promptReportRequired = DonationDuty.PROMPT_BUNDESTAG_REPORT_REQUIRED in result.duties
                        val annualDisclosureRequired = DonationDuty.ANNUAL_DISCLOSURE_REQUIRED in result.duties
                        if (!promptReportRequired && !annualDisclosureRequired) return@mapNotNull null
                        DonorDutyDto(
                            donorType = if (donorMemberId != null) DonorType.MEMBER else DonorType.EXTERNAL,
                            donorId = (donorMemberId ?: externalDonorId).toString(),
                            donorDisplayName =
                                if (donorMemberId != null) {
                                    memberDisplayName(donorMemberId)
                                } else {
                                    externalDonorDisplayName(externalDonorId!!)
                                },
                            donorCategory = category,
                            annualTotal = annualTotal,
                            promptReportRequired = promptReportRequired,
                            annualDisclosureRequired = annualDisclosureRequired,
                        )
                    }

            DonationDutyReportDto(
                calendarYear = calendarYear,
                partyRulesApply = true,
                donorDuties = donorDuties,
                anonymousForwarding = anonymousForwarding,
            )
        }
    }

    override suspend fun getUseOfFundsStatement(
        fromFiscalYear: Int,
        toFiscalYear: Int,
    ): UseOfFundsStatementDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        if (fromFiscalYear !in FISCAL_YEAR_RANGE || toFiscalYear !in FISCAL_YEAR_RANGE) {
            throw BadRequestException(
                "fromFiscalYear/toFiscalYear must be 4-digit calendar years in $FISCAL_YEAR_RANGE, got $fromFiscalYear/$toFiscalYear",
            )
        }
        if (fromFiscalYear > toFiscalYear) {
            throw BadRequestException("fromFiscalYear ($fromFiscalYear) must not be after toFiscalYear ($toFiscalYear)")
        }
        return transaction {
            UseOfFundsCalculator.statement(
                facts = loadYearFacts(throughYear = toFiscalYear),
                fromFiscalYear = fromFiscalYear,
                toFiscalYear = toFiscalYear,
            )
        }
    }

    override suspend fun getKassenbuch(
        ledgerAccountId: String,
        from: LocalDate?,
        to: LocalDate?,
        unitFilter: String?,
    ): KassenbuchDto {
        val current = resolveCurrentMember(call)
        val accountId = ledgerAccountId.toAccountingUuid("LedgerAccount")
        return transaction {
            val scope = current.bookingScope(ACCOUNTING_READ_ROLES)
            val accountRow =
                LedgerAccountTable.selectAll().where { LedgerAccountTable.id eq accountId }.singleOrNull()
                    ?: throw NotFoundException("LedgerAccount $ledgerAccountId not found")
            if (!accountRow[LedgerAccountTable.isCashRegister]) {
                // Requires a DB lookup of the referenced account's persisted state -- same tier as
                // requireActiveLedgerAccounts, not a static input-shape check -- so ConflictException,
                // matching the "existing entity found but in the wrong state/kind" idiom used
                // throughout (ElectionService/GovernanceService/SystemicConsensusService/etc.).
                throw ConflictException("LedgerAccount $ledgerAccountId is not a cash-register account (isCashRegister=false)")
            }

            // Always load the FULL POSTED history for this account -- no from/to filter here. This
            // is deliberate: kassenbuchNumber/runningBalance must reflect each posting's true
            // chronological position since inception, not its position within whatever from/to
            // window the caller happens to request. Numbering/running-balance a filtered subset
            // would let the same physical posting carry a different kassenbuchNumber depending on
            // the query window, undermining the GoBD "gapless numbering" guarantee this feature
            // exists to provide. from/to only narrow which of the already-numbered lines are
            // *returned*, plus derive openingBalance/closingBalance for that window.
            //
            // The gapless number has ONE fixed basis: per (cash account, chapter) -- the same unit
            // as the cash-stock check (CashRegisterGuard). It is assigned over the full history of
            // that unit BEFORE the unit filter narrows the view, so a posting carries the same
            // number for every caller and every filter. The scope filter only restricts WHICH
            // units are loaded (a chapter treasurer never sees another unit's rows, hence no gaps
            // leak). An unfiltered federal view that spans several units therefore shows each
            // unit's own number sequence side by side.
            // Validates the filter (Forbidden/NotFound) exactly as before; the narrowing itself
            // happens in memory after numbering.
            scope.journalCondition(unitFilter)
            val wantedUnit: Uuid? = unitFilter?.takeIf { it != FEDERAL_UNIT_FILTER }?.let { Uuid.parse(it) }
            val visibleUnit: (Uuid?) -> Boolean =
                { unit -> unitFilter == null || unit == wantedUnit }
            val rows =
                (PostingTable innerJoin JournalEntryTable)
                    .selectAll()
                    .where {
                        val base =
                            (PostingTable.ledgerAccountId eq accountId) and
                                (JournalEntryTable.status eq JournalEntryStatus.POSTED)
                        scope.journalCondition(null)?.let { base and it } ?: base
                    }.orderBy(JournalEntryTable.entryDate to SortOrder.ASC, JournalEntryTable.createdAt to SortOrder.ASC)
                    .toList()

            fun sourceLine(row: ResultRow) =
                KassenbuchCalculator.KassenbuchSourceLine(
                    journalEntryId = row[JournalEntryTable.id].toString(),
                    entryDate = row[JournalEntryTable.entryDate],
                    description = row[JournalEntryTable.description],
                    voucherReference = row[JournalEntryTable.voucherReference],
                    side = row[PostingTable.side],
                    amount = row[PostingTable.amount],
                )
            // Number per unit over its full history, then keep the requested units, back in
            // chronological order (the DB order above is the tie-breaker via the original index).
            val numbered =
                rows
                    .withIndex()
                    .groupBy { it.value[JournalEntryTable.regionalChapterId] }
                    .flatMap { (unit, indexed) ->
                        KassenbuchCalculator
                            .kassenbuch(lines = indexed.map { sourceLine(it.value) })
                            .mapIndexed { i, line -> Triple(indexed[i].index, unit, line) }
                    }.filter { visibleUnit(it.second) }
                    .sortedBy { it.first }
            // Running balance over the lines the caller actually sees; the number stays per unit.
            val visibleIndexes = numbered.map { it.first }.toSet()
            val viewRows = rows.filterIndexed { i, _ -> i in visibleIndexes }
            val viewLines = KassenbuchCalculator.kassenbuch(lines = viewRows.map(::sourceLine))
            // Every line names the unit its number belongs to (null = federal level), so the
            // otherwise ambiguous duplicate numbers of a multi-unit view stay verifiable.
            val chapterNames =
                RegionalChapterTable
                    .selectAll()
                    .where { RegionalChapterTable.id inList numbered.mapNotNull { it.second }.distinct() }
                    .associate { it[RegionalChapterTable.id] to it[RegionalChapterTable.name] }
            val allLines =
                viewLines.mapIndexed { i, line ->
                    val unit = numbered[i].second
                    line.copy(
                        kassenbuchNumber = numbered[i].third.kassenbuchNumber,
                        regionalChapterId = unit?.toString(),
                        unitName = unit?.let { chapterNames[it] },
                    )
                }
            val windowedLines =
                allLines.filter { line ->
                    (from == null || line.entryDate >= from) && (to == null || line.entryDate <= to)
                }
            // The running balance of the last full-history line strictly before the window (or ZERO
            // if the window starts at inception / no such line exists) -- this is what the filtered
            // getKassenbuch call used to hardcode to ZERO regardless of `from`.
            val openingBalance =
                allLines.lastOrNull { from != null && it.entryDate < from }?.runningBalance ?: BigDecimal.ZERO

            KassenbuchDto(
                ledgerAccountId = accountId.toString(),
                accountNumber = accountRow[LedgerAccountTable.accountNumber],
                name = accountRow[LedgerAccountTable.name],
                openingBalance = openingBalance,
                closingBalance = windowedLines.lastOrNull()?.runningBalance ?: openingBalance,
                lines = windowedLines,
            )
        }
    }

    override suspend fun getAnnualFinancialStatement(fiscalYear: Int): AnnualFinancialStatementDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        if (fiscalYear !in FISCAL_YEAR_RANGE) {
            throw BadRequestException("fiscalYear must be a 4-digit calendar year in $FISCAL_YEAR_RANGE, got $fiscalYear")
        }
        val periodStart = LocalDate(fiscalYear, 1, 1)
        val periodEnd = LocalDate(fiscalYear, 12, 31)
        return transaction {
            val incomeStatement =
                FinancialStatementCalculator.incomeStatement(
                    balances = loadAccountBalances(from = periodStart, to = periodEnd),
                    from = periodStart,
                    to = periodEnd,
                )
            val balanceSheet =
                FinancialStatementCalculator.balanceSheet(balances = loadAccountBalances(from = null, to = periodEnd), asOf = periodEnd)
            AnnualFinancialStatementDto(
                fiscalYear = fiscalYear,
                periodStart = periodStart,
                periodEnd = periodEnd,
                incomeStatement = incomeStatement,
                balanceSheet = balanceSheet,
                periodResult = incomeStatement.result,
                accumulatedResult = balanceSheet.accumulatedResult,
            )
        }
    }

    /**
     * Loads one net balance per [LedgerAccountTable] with at least one in-scope posting, signed by
     * that account's normal-balance side (see [GeneralLedgerCalculator.normalBalanceSideOf]).
     * Same POSTED-only + optional date-range filter as [getGeneralLedgerAccount] -- a
     * [JournalEntryStatus.DRAFT] entry's postings are provisional and must never contribute to a
     * statement. Accounts with no in-scope postings are simply absent from the result (see
     * [FinancialStatementCalculator] KDoc).
     */
    private fun loadAccountBalances(
        from: LocalDate?,
        to: LocalDate?,
    ): List<FinancialStatementCalculator.AccountBalance> {
        val conditions =
            mutableListOf<Op<Boolean>>(
                JournalEntryTable.status eq JournalEntryStatus.POSTED,
            )
        if (from != null) conditions += (JournalEntryTable.entryDate greaterEq from)
        if (to != null) conditions += (JournalEntryTable.entryDate lessEq to)

        val rows =
            (PostingTable innerJoin JournalEntryTable innerJoin LedgerAccountTable)
                .selectAll()
                .where { conditions.reduce { a, b -> a and b } }
                .toList()

        return rows
            .groupBy { it[PostingTable.ledgerAccountId] }
            .map { (accountId, group) ->
                val type = group.first()[LedgerAccountTable.type]
                val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(type)
                val netBalance =
                    group.fold(BigDecimal.ZERO) { acc, row ->
                        val amount = row[PostingTable.amount]
                        val signed = if (row[PostingTable.side] == normalSide) amount else amount.negate()
                        acc + signed
                    }
                FinancialStatementCalculator.AccountBalance(
                    id = accountId.toString(),
                    accountNumber = group.first()[LedgerAccountTable.accountNumber],
                    name = group.first()[LedgerAccountTable.name],
                    type = type,
                    accountClass = group.first()[LedgerAccountTable.accountClass],
                    netBalance = netBalance,
                )
            }
    }

    /**
     * Same POSTED-only + optional date-range join as [loadAccountBalances], but grouped by
     * (sphere, ledgerAccountId) instead of ledgerAccountId alone -- feeds
     * [FinancialStatementCalculator.fourSphereIncomeStatement]. No sphere validation is needed
     * here: [PostingTable.sphere] is NOT NULL at the DB layer, so non-null is structural, not
     * something this loader must re-check.
     */
    private fun loadSphereAccountBalances(
        from: LocalDate?,
        to: LocalDate?,
    ): List<FinancialStatementCalculator.SphereAccountBalance> {
        val conditions =
            mutableListOf<Op<Boolean>>(
                JournalEntryTable.status eq JournalEntryStatus.POSTED,
            )
        if (from != null) conditions += (JournalEntryTable.entryDate greaterEq from)
        if (to != null) conditions += (JournalEntryTable.entryDate lessEq to)

        val rows =
            (PostingTable innerJoin JournalEntryTable innerJoin LedgerAccountTable)
                .selectAll()
                .where { conditions.reduce { a, b -> a and b } }
                .toList()

        return rows
            .groupBy { it[PostingTable.sphere] to it[PostingTable.ledgerAccountId] }
            .map { (key, group) ->
                val (sphere, accountId) = key
                val type = group.first()[LedgerAccountTable.type]
                val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(type)
                val netBalance =
                    group.fold(BigDecimal.ZERO) { acc, row ->
                        val amount = row[PostingTable.amount]
                        val signed = if (row[PostingTable.side] == normalSide) amount else amount.negate()
                        acc + signed
                    }
                FinancialStatementCalculator.SphereAccountBalance(
                    sphere = sphere,
                    account =
                        FinancialStatementCalculator.AccountBalance(
                            id = accountId.toString(),
                            accountNumber = group.first()[LedgerAccountTable.accountNumber],
                            name = group.first()[LedgerAccountTable.name],
                            type = type,
                            accountClass = group.first()[LedgerAccountTable.accountClass],
                            netBalance = netBalance,
                        ),
                )
            }
    }

    /**
     * Same POSTED-only + optional date-range join as [loadAccountBalances], but grouped by
     * (costCenterId, ledgerAccountId) instead of ledgerAccountId alone -- feeds
     * [FinancialStatementCalculator.costCenterReport]. A LEFT JOIN to [CostCenterTable] (not an
     * inner join -- most postings have no cost center, see [network.lapis.cloud.shared.domain
     * .CostCenterDto] KDoc), so [CostCenterTable] columns are read via `getOrNull`, never the plain
     * indexing operator -- Exposed does not widen a NOT-NULL-declared column's Kotlin type to
     * nullable just because it came from the unmatched side of an outer join.
     */
    private fun loadCostCenterAccountBalances(
        from: LocalDate?,
        to: LocalDate?,
    ): List<FinancialStatementCalculator.CostCenterAccountBalance> {
        val conditions =
            mutableListOf<Op<Boolean>>(
                JournalEntryTable.status eq JournalEntryStatus.POSTED,
            )
        if (from != null) conditions += (JournalEntryTable.entryDate greaterEq from)
        if (to != null) conditions += (JournalEntryTable.entryDate lessEq to)

        val rows =
            (PostingTable innerJoin JournalEntryTable innerJoin LedgerAccountTable)
                .leftJoin(CostCenterTable)
                .selectAll()
                .where { conditions.reduce { a, b -> a and b } }
                .toList()

        return rows
            .groupBy { it[PostingTable.costCenterId] to it[PostingTable.ledgerAccountId] }
            .map { (key, group) ->
                val (costCenterId, accountId) = key
                val type = group.first()[LedgerAccountTable.type]
                val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(type)
                val netBalance =
                    group.fold(BigDecimal.ZERO) { acc, row ->
                        val amount = row[PostingTable.amount]
                        val signed = if (row[PostingTable.side] == normalSide) amount else amount.negate()
                        acc + signed
                    }
                FinancialStatementCalculator.CostCenterAccountBalance(
                    costCenterId = costCenterId?.toString(),
                    costCenterCode = if (costCenterId != null) group.first().getOrNull(CostCenterTable.code) else null,
                    costCenterName = if (costCenterId != null) group.first().getOrNull(CostCenterTable.name) else null,
                    account =
                        FinancialStatementCalculator.AccountBalance(
                            id = accountId.toString(),
                            accountNumber = group.first()[LedgerAccountTable.accountNumber],
                            name = group.first()[LedgerAccountTable.name],
                            type = type,
                            accountClass = group.first()[LedgerAccountTable.accountClass],
                            netBalance = netBalance,
                        ),
                )
            }
    }

    /**
     * Loads one [UseOfFundsCalculator.YearFacts] per calendar year with any `POSTED` activity
     * through [throughYear] (inclusive) -- feeds [UseOfFundsCalculator.statement]. Only `POSTED`
     * postings contribute (same "DRAFT is provisional" rule as every other loader). `INCOME`/
     * `EXPENSE` postings are summed already signed by their normal-balance side (see
     * [GeneralLedgerCalculator.normalBalanceSideOf]) into that year's flow + per-sphere
     * disaggregation; `EQUITY` postings on a [LedgerAccountTable.reserveType]-tagged account are
     * summed the same way into that year's net reserve allocation (positive = net Zuführung,
     * negative = net Auflösung/dissolution) -- see [UseOfFundsCalculator] KDoc. `EQUITY` postings on
     * a non-reserve account (`reserveType == null`, e.g. a plain Vereinsvermögen/Ergebnisvortrag
     * account) do not affect the statement at all. [UseOfFundsCalculator.YearFacts.reserveClosingByType]
     * is the *cumulative* reserve balance per type through the end of that year -- carried forward
     * incrementally here, one calendar year at a time in ascending order, so it is correct even for
     * a year with zero reserve activity of its own. Years with zero activity at all are simply
     * absent from the returned list -- [UseOfFundsCalculator.statement] fills such gap years in
     * itself (see that object's KDoc).
     */
    private fun loadYearFacts(throughYear: Int): List<UseOfFundsCalculator.YearFacts> {
        val periodEnd = LocalDate(throughYear, 12, 31)
        val rows =
            (PostingTable innerJoin JournalEntryTable innerJoin LedgerAccountTable)
                .selectAll()
                .where { (JournalEntryTable.status eq JournalEntryStatus.POSTED) and (JournalEntryTable.entryDate lessEq periodEnd) }
                .toList()

        val rowsByYear = rows.groupBy { it[JournalEntryTable.entryDate].year }
        val cumulativeReserveClosing = mutableMapOf<ReserveType, BigDecimal>()

        return rowsByYear.keys.sorted().map { year ->
            var income = BigDecimal.ZERO
            var expense = BigDecimal.ZERO
            val incomeBySphere = mutableMapOf<GemeinnuetzigkeitSphere, BigDecimal>()
            val expenseBySphere = mutableMapOf<GemeinnuetzigkeitSphere, BigDecimal>()
            val reserveAllocationByType = mutableMapOf<ReserveType, BigDecimal>()

            rowsByYear.getValue(year).forEach { row ->
                val type = row[LedgerAccountTable.type]
                val amount = row[PostingTable.amount]
                val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(type)
                val signed = if (row[PostingTable.side] == normalSide) amount else amount.negate()

                when (type) {
                    LedgerAccountType.INCOME -> {
                        income += signed
                        val sphere = row[PostingTable.sphere]
                        incomeBySphere[sphere] = (incomeBySphere[sphere] ?: BigDecimal.ZERO) + signed
                    }
                    LedgerAccountType.EXPENSE -> {
                        expense += signed
                        val sphere = row[PostingTable.sphere]
                        expenseBySphere[sphere] = (expenseBySphere[sphere] ?: BigDecimal.ZERO) + signed
                    }
                    LedgerAccountType.EQUITY -> {
                        val reserveType = row[LedgerAccountTable.reserveType]
                        if (reserveType != null) {
                            reserveAllocationByType[reserveType] = (reserveAllocationByType[reserveType] ?: BigDecimal.ZERO) + signed
                        }
                    }
                    LedgerAccountType.ASSET, LedgerAccountType.LIABILITY -> Unit
                }
            }

            reserveAllocationByType.forEach { (type, delta) ->
                cumulativeReserveClosing[type] = (cumulativeReserveClosing[type] ?: BigDecimal.ZERO) + delta
            }

            UseOfFundsCalculator.YearFacts(
                fiscalYear = year,
                income = income,
                expense = expense,
                incomeBySphere = incomeBySphere,
                expenseBySphere = expenseBySphere,
                reserveAllocationByType = reserveAllocationByType,
                reserveClosingByType = cumulativeReserveClosing.toMap(),
            )
        }
    }

    /**
     * Inserts a new [JournalEntryTable] row plus its [PostingTable] rows in the caller's
     * transaction, and (V0.5.3) appends a `CREATE` GoBD audit-log entry for it via
     * [AuditLogRecorder] -- in the SAME transaction, as the last step before returning, so the
     * mutation and its audit entry commit or roll back together. [actorRole] is only used for that
     * audit entry (not persisted on [JournalEntryTable] itself).
     */
    private fun insertJournalEntry(
        input: JournalEntryInput,
        createdBy: Uuid,
        actorRole: AccountRole,
        status: JournalEntryStatus,
        postedAt: LocalDateTime?,
        donorMemberId: Uuid? = null,
        externalDonorId: Uuid? = null,
        donorCategory: DonorCategory? = null,
        regionalChapterId: Uuid? = null,
        requestId: Uuid? = null,
        fingerprint: String? = null,
    ): JournalEntryDto {
        // Welle V1.4.13: while VAT is not active for this organization (feature disabled OR
        // Kleinunternehmer), EVERY posting is normalized to UNCLASSIFIED/0.00, unconditionally --
        // no BadRequestException, a silent normalization, because the field has a default and an
        // old/unaware client legitimately sends nothing. This is the SERVER-side half of the gate:
        // a manipulated client cannot smuggle VAT data into an organization that never activated
        // the feature (see VatRateSphereIndependenceTest's sibling AccountingServiceVatTest for the
        // regression guard).
        val vatActive = vatActive()
        val lines =
            input.postings.map { posting ->
                val effectiveRate = if (vatActive) posting.vatRate else VatRate.UNCLASSIFIED
                PostingWrite(
                    ledgerAccountId = posting.ledgerAccountId.toAccountingUuid("LedgerAccount"),
                    side = posting.side,
                    amount = posting.amount,
                    sphere = posting.sphere,
                    costCenterId = posting.costCenterId?.toAccountingUuid("CostCenter"),
                    vatRate = effectiveRate,
                    vatAmount = VatCalculator.vatAmountOf(gross = posting.amount, rate = effectiveRate),
                )
            }
        val id =
            JournalEntryWriter.insert(
                JournalEntryWrite(
                    entryDate = input.entryDate,
                    description = input.description,
                    voucherReference = input.voucherReference,
                    createdBy = createdBy,
                    actorRole = actorRole,
                    status = status,
                    postedAt = postedAt,
                    origin = JournalOrigin.MANUAL,
                    postings = lines,
                    donorMemberId = donorMemberId,
                    externalDonorId = externalDonorId,
                    donorCategory = donorCategory,
                    regionalChapterId = regionalChapterId,
                    clientRequestId = requestId,
                    clientRequestFingerprint = fingerprint,
                ),
            )
        return loadJournalEntry(id)
    }

    /**
     * V0.5.3 GoBD audit log: records a `PARTY_DONATION_VERDICT` `CREATE` entry pointing at
     * [journalEntryId] -- only ever called for an `ALLOWED` verdict, see [postJournalEntry]'s own
     * comment for why a `PROHIBITED` attempt can never reach this point.
     */
    private fun recordPartyDonationVerdictAudit(
        current: CurrentMember,
        journalEntryId: Uuid,
        donorCategory: DonorCategory,
        donationAmount: BigDecimal,
        priorPostedTotalThisYear: BigDecimal,
        duties: Set<DonationDuty>,
        occurredAt: LocalDateTime = nowLocalDateTime(),
    ) {
        AuditLogRecorder.record(
            actorMemberId = current.memberId,
            actorRole = current.role,
            entityType = AuditEntityType.PARTY_DONATION_VERDICT,
            entityId = journalEntryId,
            action = AuditAction.CREATE,
            before = null,
            after =
                Json.encodeToString(
                    PartyDonationVerdictSnapshot.serializer(),
                    PartyDonationVerdictSnapshot(
                        donorCategory = donorCategory,
                        donationAmount = donationAmount,
                        priorPostedTotalThisYear = priorPostedTotalThisYear,
                        verdict = "ALLOWED",
                        duties = duties.toList(),
                    ),
                ),
            occurredAt = occurredAt,
        )
    }

    /** Throws [ConflictException] naming the imbalance reason if [postings] does not balance -- see [JournalEntryBalance]. */
    private fun requireBalanced(postings: List<PostingInput>) {
        val result = JournalEntryBalance.validateBalanced(postings)
        if (!result.balanced) throw ConflictException(result.reason ?: "Journal entry not balanced")
    }

    /** Throws [BadRequestException] if any [postings] amount has more than 2 fractional digits --
     *  see [JournalEntryBalance.tooFinelyScaledAmounts] KDoc for why [saveDraftEntry] needs this
     *  check on its own, independently of the full [requireBalanced]. */
    private fun requireValidScale(postings: List<PostingInput>) {
        val tooFinelyScaled = JournalEntryBalance.tooFinelyScaledAmounts(postings)
        if (tooFinelyScaled.isNotEmpty()) {
            throw BadRequestException(JournalEntryBalance.scaleViolationMessage(tooFinelyScaled))
        }
    }

    /**
     * Throws [BadRequestException] if any [postings] amount exceeds [JournalEntryBalance.MAX_POSTING_AMOUNT] -- see that constant's KDoc
     * for why a `1.0E20` (scale -19) amount otherwise passes every other check and ends in a `DECIMAL(15,2)` overflow (HTTP 500).
     */
    private fun requireWithinMaxAmount(postings: List<PostingInput>) {
        val tooLarge = JournalEntryBalance.tooLargeAmounts(postings)
        if (tooLarge.isNotEmpty()) {
            throw BadRequestException(JournalEntryBalance.tooLargeViolationMessage(tooLarge))
        }
    }

    /**
     * Throws [BadRequestException] if [JournalEntryInput.description] or [JournalEntryInput.voucherReference] exceeds its column width
     * (`journal_entry.description varchar(500)`, `voucher_reference varchar(100)`) -- otherwise the INSERT fails with an unmapped
     * exception (HTTP 500) instead of a clean validation error.
     */
    private fun requireValidTextLengths(input: JournalEntryInput) {
        if (input.description.length > JournalEntryBalance.MAX_DESCRIPTION_LENGTH) {
            throw BadRequestException("description must be at most ${JournalEntryBalance.MAX_DESCRIPTION_LENGTH} characters")
        }
        val voucher = input.voucherReference
        if (voucher != null && voucher.length > JournalEntryBalance.MAX_VOUCHER_REFERENCE_LENGTH) {
            throw BadRequestException("voucherReference must be at most ${JournalEntryBalance.MAX_VOUCHER_REFERENCE_LENGTH} characters")
        }
    }

    /**
     * Security Round 2 (MINOR): throws [BadRequestException] if any [postings] amount is zero or
     * negative -- see [JournalEntryBalance.nonPositiveAmounts] KDoc for why [saveDraftEntry] needs
     * this check on its own, independently of the full [requireBalanced], exactly the same
     * "draft need not balance yet, but must still never produce a value that blows up further down
     * the pipeline" reasoning [requireValidScale] already established for scale.
     */
    private fun requireNonNegativeAmounts(postings: List<PostingInput>) {
        val nonPositive = JournalEntryBalance.nonPositiveAmounts(postings)
        if (nonPositive.isNotEmpty()) {
            throw BadRequestException(JournalEntryBalance.nonPositiveViolationMessage(nonPositive))
        }
    }

    /**
     * V0.4.1 Spendenbescheinigung donor attribution: [memberId] must exist as a [MemberTable]
     * row -- this is a static existing-entity check (not a business-rule check like
     * [requireDonationIncomePosting]), so [NotFoundException], the same tier
     * [requireActiveLedgerAccounts]/[requireActiveCostCenters] already use for a referenced id
     * that does not resolve to a real row.
     */
    private fun requireExistingMember(memberId: Uuid) {
        val exists = MemberTable.selectAll().where { MemberTable.id eq memberId }.count() > 0
        if (!exists) throw NotFoundException("Member $memberId not found")
    }

    /**
     * V0.5.1 §25 PartG donor identity: [id] must exist as an [ExternalDonorTable] row -- same
     * existing-entity tier as [requireExistingMember], hence [NotFoundException] -- and its own
     * [network.lapis.cloud.shared.domain.DonorCategory] classification is returned so the caller can
     * snapshot it onto the [JournalEntryTable] row (see [requireDonorMutualExclusionAndCategory]).
     */
    private fun loadExternalDonorCategory(id: Uuid): DonorCategory =
        ExternalDonorTable
            .selectAll()
            .where { ExternalDonorTable.id eq id }
            .singleOrNull()
            ?.get(ExternalDonorTable.donorCategory)
            ?: throw NotFoundException("ExternalDonor $id not found")

    /**
     * V0.5.1 §25 PartG: enforces the donor-identity invariant a [JournalEntryInput] must satisfy --
     * [donorMemberId] and [externalDonorId] are never both set (member XOR external XOR neither/
     * anonymous, see [network.lapis.cloud.shared.domain.JournalEntryDto] KDoc) -- and returns the
     * effective/SNAPSHOTTED [network.lapis.cloud.shared.domain.DonorCategory] for this entry (`null`
     * iff this is not a donation-subject entry at all). [externalDonorCategory] must already have
     * been loaded by the caller via [loadExternalDonorCategory] when [externalDonorId] is non-null
     * (that call is what proves the donor exists -- [NotFoundException] tier). This function itself
     * is a static input-shape rule over its four parameters, hence [BadRequestException], the same
     * tier as [requireReserveTypeOnlyOnEquity]/[requireCashRegisterOnlyOnAsset].
     */
    private fun requireDonorMutualExclusionAndCategory(
        donorMemberId: Uuid?,
        externalDonorId: Uuid?,
        inputCategory: DonorCategory?,
        externalDonorCategory: DonorCategory?,
    ): DonorCategory? {
        if (donorMemberId != null && externalDonorId != null) {
            throw BadRequestException("donorMemberId and externalDonorId must not both be set on the same JournalEntry")
        }
        return when {
            donorMemberId != null -> {
                val category =
                    inputCategory ?: throw BadRequestException("donorCategory is required when donorMemberId is set")
                if (category == DonorCategory.ANONYMOUS) {
                    throw BadRequestException("donorCategory must not be ANONYMOUS when donorMemberId is set")
                }
                category
            }
            externalDonorId != null -> {
                if (inputCategory != null) {
                    throw BadRequestException(
                        "donorCategory must not be set when externalDonorId is set -- it is snapshotted from the " +
                            "referenced ExternalDonor",
                    )
                }
                externalDonorCategory
            }
            else -> {
                if (inputCategory != null && inputCategory != DonorCategory.ANONYMOUS) {
                    throw BadRequestException("donorCategory $inputCategory requires a donorMemberId or externalDonorId to be set")
                }
                inputCategory
            }
        }
    }

    /**
     * V0.4.1/V0.5.1 donation income-posting rule, generalized in V0.5.1 from "donorMemberId set" to
     * "any donation signal" ([donorCategory] non-null, i.e. a member, external, or explicit
     * anonymous donation): [postings] must contain at least one line against an `INCOME`-typed
     * [LedgerAccountTable] row -- otherwise a receipt/duty report could later reference an entry
     * that never actually recorded any income (e.g. a plain reimbursement wrongly tagged with a
     * donor). Deliberately NOT hard-coded to a specific account number (e.g. "40450") -- any future
     * donation-designated `INCOME` account keeps working without a code change. A no-op when
     * [donorCategory] is `null`. This is a static input-shape rule over [postings] plus one lookup
     * of the referenced accounts' `type` (same tier as [requireReserveTypeOnlyOnEquity]), hence
     * [BadRequestException].
     */
    private fun requireDonationIncomePosting(
        postings: List<PostingInput>,
        donorCategory: DonorCategory?,
    ) {
        if (donorCategory == null) return
        val ledgerAccountIds = postings.map { it.ledgerAccountId.toAccountingUuid("LedgerAccount") }.distinct()
        val hasIncomePosting =
            ledgerAccountIds.isNotEmpty() &&
                LedgerAccountTable
                    .selectAll()
                    .where { (LedgerAccountTable.id inList ledgerAccountIds) and (LedgerAccountTable.type eq LedgerAccountType.INCOME) }
                    .count() > 0
        if (!hasIncomePosting) {
            throw BadRequestException(
                "donorCategory $donorCategory is set but the entry has no posting against an INCOME LedgerAccount",
            )
        }
    }

    /**
     * V0.5.1 §25 PartG: this journal entry's own donation amount -- Σ over `INCOME`-typed
     * [postings] of (credit-minus-debit) signed amount, reusing
     * [GeneralLedgerCalculator.normalBalanceSideOf] rather than hardcoding [PostingSide.CREDIT]
     * (`INCOME` is credit-normal). A donation entry also carries a debit line into an `ASSET`
     * account (Kasse/Bank) -- that line is deliberately excluded here, or it would understate the
     * actual donation income.
     */
    private fun donationIncomeAmount(postings: List<PostingInput>): BigDecimal {
        val ledgerAccountIds = postings.map { it.ledgerAccountId.toAccountingUuid("LedgerAccount") }.distinct()
        if (ledgerAccountIds.isEmpty()) return BigDecimal.ZERO
        val incomeAccountIds =
            LedgerAccountTable
                .selectAll()
                .where { (LedgerAccountTable.id inList ledgerAccountIds) and (LedgerAccountTable.type eq LedgerAccountType.INCOME) }
                .map { it[LedgerAccountTable.id] }
                .toSet()
        if (incomeAccountIds.isEmpty()) return BigDecimal.ZERO
        val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(LedgerAccountType.INCOME)
        return postings
            .filter { it.ledgerAccountId.toAccountingUuid("LedgerAccount") in incomeAccountIds }
            .fold(BigDecimal.ZERO) { acc, posting ->
                val signed = if (posting.side == normalSide) posting.amount else posting.amount.negate()
                acc + signed
            }
    }

    /**
     * V0.5.1 §25 PartG: the same donor's ([donorMemberId] or [externalDonorId] -- at most one is
     * non-null for a real identified donor) other already-`POSTED` donation income total within
     * calendar year [year], excluding [excludeEntryId] (the entry being posted itself, for the
     * [postDraftEntry] transition). Returns `ZERO` when both ids are `null` -- an anonymous donation
     * cannot be correlated to a specific donor, and the §25 PartG anonymous-forwarding rule is
     * per-donation, not aggregate, see [PartyDonationComplianceCalculator] KDoc.
     *
     * Delegates to the top-level [network.lapis.cloud.server.rpc.priorPostedDonationTotalThisYear]
     * (extracted below, outside this class, Welle V1.2.8) so [DonationPostingBridge] can reuse the
     * SAME query rather than duplicating it -- see that top-level function's own KDoc for the
     * reasoning and the original implementation this delegates to unchanged.
     */
    private fun priorPostedDonationTotalThisYear(
        donorMemberId: Uuid?,
        externalDonorId: Uuid?,
        year: Int,
        excludeEntryId: Uuid?,
    ): BigDecimal =
        network.lapis.cloud.server.rpc.priorPostedDonationTotalThisYear(
            donorMemberId = donorMemberId,
            externalDonorId = externalDonorId,
            year = year,
            excludeEntryId = excludeEntryId,
        )

    /**
     * V0.5.1 §25 PartG hard-enforcement point: hard-blocks posting with [ConflictException] when
     * [PartyDonationComplianceCalculator.check] returns [DonationVerdict.PROHIBITED] for
     * [donationAmount]/[donorCategory]/[priorPostedTotalThisYear] -- [DonationVerdict.ALLOWED] (even
     * with additional duties) never blocks, see that object's KDoc. Only ever invoked when
     * [network.lapis.cloud.shared.domain.OrganizationSettingsDto.isPoliticalParty] is `true`.
     */
    private fun requirePartyDonationAllowed(
        donorCategory: DonorCategory,
        donationAmount: BigDecimal,
        priorPostedTotalThisYear: BigDecimal,
    ): DonationComplianceResult {
        val result =
            PartyDonationComplianceCalculator.check(
                amount = donationAmount,
                category = donorCategory,
                priorPostedTotalThisYear = priorPostedTotalThisYear,
            )
        if (result.verdict == DonationVerdict.PROHIBITED) {
            throw ConflictException(result.reason ?: "Donation prohibited under §25 PartG (donorCategory=$donorCategory)")
        }
        return result
    }

    /**
     * See [deactivateLedgerAccount] KDoc. Reads the single seeded [OrganizationSettingsTable] row --
     * inside the caller's transaction, and before the `update`, so a refusal writes nothing.
     */
    private fun requireNotMappedAsPaymentAccount(accountId: Uuid) {
        val row =
            OrganizationSettingsTable
                .selectAll()
                .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                .singleOrNull() ?: return
        val role =
            when (accountId) {
                row[OrganizationSettingsTable.paymentBankAccountId] -> "payment_bank_account_id"
                row[OrganizationSettingsTable.receivablesAccountId] -> "receivables_account_id"
                row[OrganizationSettingsTable.payablesAccountId] -> "payables_account_id"
                else -> return
            }
        throw ConflictException(
            "LedgerAccount $accountId is still mapped as organization_settings.$role -- clear that mapping " +
                "(Kontenplan, \"Kontenzuordnung Zahlungsverkehr\") before deactivating the account",
        )
    }

    /**
     * Whether [network.lapis.cloud.shared.domain.OrganizationSettingsDto.isPoliticalParty] is set on
     * the single seeded [OrganizationSettingsTable] row -- the master gate for the whole §25 PartG
     * mechanism (both [requirePartyDonationAllowed]'s enforcement and [getDonationDutyReport]'s
     * duty report). `false` (the default) makes both a complete no-op for a plain gemeinnuetziger
     * Verein.
     */
    private fun isPoliticalParty(): Boolean =
        OrganizationSettingsTable
            .selectAll()
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(OrganizationSettingsTable.isPoliticalParty) ?: false

    /**
     * Welle V1.4.13 -- `true` iff `vat_enabled` AND NOT `is_kleinunternehmer`. This is the
     * SERVER-side gate [insertJournalEntry] normalizes every posting's VAT fields against, and
     * [postDraftEntry]'s DRAFT->POSTED re-freeze re-checks it -- while `false`, a POSTED/DRAFT
     * entry is byte-for-byte indistinguishable from a pre-V1.4.13 one, even if a client sends a
     * non-UNCLASSIFIED [network.lapis.cloud.shared.domain.VatRate], and even if a draft was saved
     * while this gate used to be `true`. Same `?: false` short-circuit idiom as [isPoliticalParty]
     * for the (practically unreachable, seed row always exists) missing-row case.
     */
    private fun vatActive(): Boolean =
        OrganizationSettingsTable
            .selectAll()
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.let { row -> row[OrganizationSettingsTable.vatEnabled] && !row[OrganizationSettingsTable.isKleinunternehmer] }
            ?: false

    /**
     * One `POSTED` [JournalEntryTable] row within a calendar year whose `donor_category` is
     * non-null (i.e. a donation-subject entry, per [network.lapis.cloud.shared.domain
     * .JournalEntryDto] KDoc), paired with that entry's own [donationIncomeAmount] -- feeds
     * [getDonationDutyReport]. A `PROHIBITED` donation can never appear here -- it was hard-blocked
     * at post time by [requirePartyDonationAllowed], so only ever-`ALLOWED` donations are `POSTED`.
     */
    private data class DonationYearEntry(
        val id: Uuid,
        val entryDate: LocalDate,
        val donorMemberId: Uuid?,
        val externalDonorId: Uuid?,
        val donorCategory: DonorCategory,
        val amount: BigDecimal,
    )

    private fun loadDonationYearEntries(year: Int): List<DonationYearEntry> {
        val yearStart = LocalDate(year, 1, 1)
        val yearEnd = LocalDate(year, 12, 31)
        val entryRows =
            JournalEntryTable
                .selectAll()
                .where {
                    (JournalEntryTable.status eq JournalEntryStatus.POSTED) and
                        (JournalEntryTable.entryDate greaterEq yearStart) and
                        (JournalEntryTable.entryDate lessEq yearEnd) and
                        (JournalEntryTable.donorCategory.isNotNull())
                }.toList()
                .let { rows ->
                    // V1.9.399: a reversed donation and its reversal are no single donations of this year.
                    val excluded = ReversedPairs.excludedEntryIds(rows.map { it[JournalEntryTable.id] })
                    rows.filterNot { it[JournalEntryTable.id] in excluded }
                }
        if (entryRows.isEmpty()) return emptyList()

        val entryIds = entryRows.map { it[JournalEntryTable.id] }
        val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(LedgerAccountType.INCOME)
        val incomeByEntry =
            (PostingTable innerJoin LedgerAccountTable)
                .selectAll()
                .where { (PostingTable.journalEntryId inList entryIds) and (LedgerAccountTable.type eq LedgerAccountType.INCOME) }
                .toList()
                .groupBy { it[PostingTable.journalEntryId] }
                .mapValues { (_, rows) ->
                    rows.fold(BigDecimal.ZERO) { acc, row ->
                        val amount = row[PostingTable.amount]
                        val signed = if (row[PostingTable.side] == normalSide) amount else amount.negate()
                        acc + signed
                    }
                }

        return entryRows.map { row ->
            val id = row[JournalEntryTable.id]
            DonationYearEntry(
                id = id,
                entryDate = row[JournalEntryTable.entryDate],
                donorMemberId = row[JournalEntryTable.donorMemberId],
                externalDonorId = row[JournalEntryTable.externalDonorId],
                donorCategory = row[JournalEntryTable.donorCategory]!!,
                amount = incomeByEntry[id] ?: BigDecimal.ZERO,
            )
        }
    }

    /**
     * Review Runde 4 MINOR: [DatevBuchungsstapelWriter.plan] only ever checks an account number's
     * LENGTH (`VALID_ACCOUNT_LENGTH_RANGE`), never its character set, and its data-line rendering
     * writes `Konto`/`Gegenkonto` UNQUOTED ("nackt", see that object's KDoc "Feldbelegung" table)
     * straight into the DATEV data row. A `;`, `"`, CR or LF smuggled into an account number would
     * therefore silently shift every DATEV field after it on export -- a stealth field-count
     * corruption DATEV either rejects outright or silently misbooks. Enforced here, at the ONE
     * place a [LedgerAccountTable] row is ever created (this
     * class's lifecycle is create/deactivate/list only, see [LedgerAccountDto] KDoc), rather than
     * trying to sanitize or re-quote it back out at export time -- the same "reject at the source"
     * choice as [requireReserveTypeOnlyOnEquity]/[requireCashRegisterOnlyOnAsset] just below.
     */
    private fun requireValidAccountNumberFormat(accountNumber: String) {
        if (!ACCOUNT_NUMBER_FORMAT.matches(accountNumber)) {
            throw BadRequestException(
                "accountNumber must consist of 1 to 10 ASCII digits, got '$accountNumber'",
            )
        }
    }

    /**
     * §62 AO [ReserveType] is only meaningful on an `EQUITY`-typed [LedgerAccountTable] row (see
     * [ReserveType] KDoc: reserves are modelled as ordinary equity accounts) -- this is a
     * cross-column rule that no single-row `CHECK` constraint can express, so it is enforced here,
     * the same class of service-layer guard as [JournalEntryBalance]'s balance invariant.
     */
    private fun requireReserveTypeOnlyOnEquity(
        type: LedgerAccountType,
        reserveType: ReserveType?,
    ) {
        if (reserveType != null && type != LedgerAccountType.EQUITY) {
            throw BadRequestException("reserveType $reserveType may only be set on an EQUITY LedgerAccount, got $type")
        }
    }

    /**
     * `isCashRegister` (V0.3.5) is only meaningful on an `ASSET`-typed [LedgerAccountTable] row --
     * see [LedgerAccountDto] KDoc: a physical cash register is always an asset. This is a
     * cross-column rule that no single-row `CHECK` constraint can express, so it is enforced here,
     * the same class of service-layer guard as [requireReserveTypeOnlyOnEquity].
     */
    private fun requireCashRegisterOnlyOnAsset(
        type: LedgerAccountType,
        isCashRegister: Boolean,
    ) {
        if (isCashRegister && type != LedgerAccountType.ASSET) {
            throw BadRequestException("isCashRegister may only be set on an ASSET LedgerAccount, got $type")
        }
    }

    // Welle V1.4.13: deliberately NO requireVatRateMatchesSphere()-style guard here, next to
    // requireReserveTypeOnlyOnEquity/requireCashRegisterOnlyOnAsset above, where one might expect
    // it. Every one of the 20 (GemeinnuetzigkeitSphere x VatRate) combinations is intentionally
    // ACCEPTED -- the 7-%-Zweckbetrieb eligibility hinges on the Wettbewerbsvorbehalt (§12 Abs.2
    // Nr.8a UStG), a Vorstands-Ermessensfrage this software cannot adjudicate (see
    // VatComplianceDisclaimer TEXT). VatRateSphereIndependenceTest posts all 20 combinations and
    // asserts every one succeeds -- it exists precisely so a later "plausibilisation" cannot be
    // quietly re-introduced here.

    // loadCashRegisterAccountIds/requireVoucherForCashPostings/requireNonNegativeCashBalances/
    // lockCashRegisterAccounts/currentPostedBalance moved to CashRegisterGuard -- Security Round 1
    // (2026-08-19, MAJOR-1) -- so ContributionPostingBridge can apply the SAME GoBD cash-register
    // guards this class's own postJournalEntry/postDraftEntry always have, rather than bypassing
    // them entirely (see CashRegisterGuard's own KDoc for the full rationale).

    /** Every referenced [LedgerAccountTable] row must exist and be [LedgerAccountTable.active]. */
    private fun requireActiveLedgerAccounts(ledgerAccountIds: List<Uuid>) {
        ledgerAccountIds.distinct().forEach { accountId ->
            val row =
                LedgerAccountTable.selectAll().where { LedgerAccountTable.id eq accountId }.singleOrNull()
                    ?: throw NotFoundException("LedgerAccount $accountId not found")
            if (!row[LedgerAccountTable.active]) {
                throw ConflictException("LedgerAccount $accountId is not active")
            }
        }
    }

    /**
     * `code` is fully free-text user input from a UI form (unlike [LedgerAccountTable.accountNumber],
     * which is always populated from a fixed SKR42 reference list in practice) -- this is a static
     * input-shape check, hence [BadRequestException] rather than the existing-entity-tier
     * exceptions [requireActiveCostCenters] throws.
     */
    private fun requireNonBlankCostCenterCode(code: String) {
        if (code.isBlank()) throw BadRequestException("CostCenter code must not be blank")
    }

    /**
     * `displayName` is free-text user input -- same static input-shape tier as
     * [requireNonBlankCostCenterCode], hence [BadRequestException].
     */
    private fun requireNonBlankDisplayName(displayName: String) {
        if (displayName.isBlank()) throw BadRequestException("ExternalDonor displayName must not be blank")
    }

    /**
     * Every referenced [CostCenterTable] row must exist and be [CostCenterTable.active] -- same
     * two-tier "not found vs. wrong state" idiom as [requireActiveLedgerAccounts]. Deliberately
     * only invoked from [postJournalEntry]/[postDraftEntry] (not [saveDraftEntry]) -- a treasurer
     * must be able to save an in-progress draft that references a cost center they have not
     * finished setting up yet, same "draft is provisional" rule [requireActiveLedgerAccounts]
     * itself is *not* subject to at draft-save time either.
     */
    private fun requireActiveCostCenters(costCenterIds: List<Uuid>) {
        costCenterIds.distinct().forEach { costCenterId ->
            val row =
                CostCenterTable.selectAll().where { CostCenterTable.id eq costCenterId }.singleOrNull()
                    ?: throw NotFoundException("CostCenter $costCenterId not found")
            if (!row[CostCenterTable.active]) {
                throw ConflictException("CostCenter $costCenterId is not active")
            }
        }
    }

    private fun requireJournalEntryRow(id: Uuid): ResultRow =
        JournalEntryTable.selectAll().where { JournalEntryTable.id eq id }.singleOrNull()
            ?: throw NotFoundException("JournalEntry $id not found")

    private fun loadLedgerAccount(id: Uuid): LedgerAccountDto =
        LedgerAccountTable
            .selectAll()
            .where { LedgerAccountTable.id eq id }
            .singleOrNull()
            ?.toLedgerAccountDto() ?: throw NotFoundException("LedgerAccount $id not found")

    private fun loadCostCenter(id: Uuid): CostCenterDto =
        CostCenterTable
            .selectAll()
            .where { CostCenterTable.id eq id }
            .singleOrNull()
            ?.toCostCenterDto() ?: throw NotFoundException("CostCenter $id not found")

    private fun loadExternalDonor(id: Uuid): ExternalDonorDto =
        ExternalDonorTable
            .selectAll()
            .where { ExternalDonorTable.id eq id }
            .singleOrNull()
            ?.toExternalDonorDto() ?: throw NotFoundException("ExternalDonor $id not found")

    private fun loadJournalEntry(id: Uuid): JournalEntryDto {
        val entryRow = requireJournalEntryRow(id)
        val postings = loadPostingsFor(listOf(id))[id].orEmpty()
        val receipts = DonationReceiptStatusLoader.load(listOf(id))
        val context = ReversalContext(lockedThrough = FiscalPeriodLock.lockedThroughForRead(), certified = receipts.keys)
        val entry =
            entryRow
                .toJournalEntryDto(postings = postings, names = loadJournalNames(listOf(entryRow)))
                .withReversalState(extras = loadJournalExtras(listOf(entryRow)).getValue(id), context = context)
                .copy(receiptStatus = receipts[id])
        return withEarlierReceiptHint(listOf(entry)).single()
    }

    /**
     * V1.9.404: individual receipts issued before the register (V1.9.400) do not block a reversal. A reversible donation whose donor name
     * and date match an archived receipt is flagged, so the treasurer can check first. Deliberately no refusal: the match is fuzzy.
     */
    private fun withEarlierReceiptHint(entries: List<JournalEntryDto>): List<JournalEntryDto> {
        val donations =
            entries
                .filter { it.reversible && it.donorMemberDisplayName != null }
                .associate { Uuid.parse(it.id) to (it.donorMemberDisplayName.orEmpty() to it.entryDate) }
        if (donations.isEmpty()) return entries
        val warned = LegacySingleReceiptDetector.warnedEntries(donations)
        return entries.map { if (Uuid.parse(it.id) in warned) it.copy(possibleEarlierReceipt = true) else it }
    }

    /** V1.9.399: the reversal link and origin of one entry, loaded in bulk. */
    private data class JournalExtras(
        val status: JournalEntryStatus,
        val origin: JournalOrigin,
        val reversedBy: ReversalSide? = null,
        val reversalOf: ReversalSide? = null,
    )

    /** The other entry of a pair plus who booked the reversal, when and why. */
    private data class ReversalSide(
        val entryId: Uuid,
        val entryDate: LocalDate,
        val reason: String?,
        val bookedAt: LocalDateTime,
        val bookedBy: String?,
    )

    private fun loadJournalExtras(rows: List<ResultRow>): Map<Uuid, JournalExtras> {
        val ids = rows.map { it[JournalEntryTable.id] }
        val origins =
            JournalEntryOriginResolver.resolve(
                stored = rows.associate { it[JournalEntryTable.id] to it[JournalEntryTable.origin] },
                vouchers = rows.associate { it[JournalEntryTable.id] to it[JournalEntryTable.voucherReference] },
            )
        val links =
            ids.chunked(JOURNAL_CHUNK_SIZE).flatMap { chunk ->
                JournalEntryReversalTable
                    .selectAll()
                    .where {
                        (JournalEntryReversalTable.reversedEntryId inList chunk) or
                            (JournalEntryReversalTable.reversalEntryId inList chunk)
                    }.toList()
            }
        val linkedIds =
            links
                .flatMap {
                    listOf(
                        it[JournalEntryReversalTable.reversedEntryId],
                        it[JournalEntryReversalTable.reversalEntryId],
                    )
                }.distinct()
        val dates =
            linkedIds
                .chunked(JOURNAL_CHUNK_SIZE)
                .flatMap { chunk ->
                    JournalEntryTable
                        .select(JournalEntryTable.id, JournalEntryTable.entryDate)
                        .where { JournalEntryTable.id inList chunk }
                        .map { it[JournalEntryTable.id] to it[JournalEntryTable.entryDate] }
                }.toMap()
        val actors =
            links
                .mapNotNull { it[JournalEntryReversalTable.createdBy] }
                .distinct()
                .chunked(JOURNAL_CHUNK_SIZE)
                .flatMap { chunk ->
                    MemberTable
                        .select(MemberTable.id, MemberTable.displayName)
                        .where { MemberTable.id inList chunk }
                        .map { it[MemberTable.id] to it[MemberTable.displayName] }
                }.toMap()

        fun side(
            link: ResultRow,
            other: Uuid,
        ) = ReversalSide(
            entryId = other,
            entryDate = dates.getValue(other),
            reason = link[JournalEntryReversalTable.reason],
            bookedAt = link[JournalEntryReversalTable.createdAt],
            bookedBy = link[JournalEntryReversalTable.createdBy]?.let { actors[it] },
        )
        val reversedBy =
            links.associate {
                it[JournalEntryReversalTable.reversedEntryId] to side(it, it[JournalEntryReversalTable.reversalEntryId])
            }
        val reversalOf =
            links.associate {
                it[JournalEntryReversalTable.reversalEntryId] to side(it, it[JournalEntryReversalTable.reversedEntryId])
            }
        return rows.associate {
            val id = it[JournalEntryTable.id]
            id to
                JournalExtras(
                    status = it[JournalEntryTable.status],
                    origin = origins.getValue(id),
                    reversedBy = reversedBy[id],
                    reversalOf = reversalOf[id],
                )
        }
    }

    /** V1.9.404: what the refusal reason needs besides the entry itself, read once per page. */
    private class ReversalContext(
        val lockedThrough: LocalDate?,
        val certified: Set<Uuid>,
    )

    /** The one definition of "this entry is a donation" (chapter rule of [reverseInTx] and of the refusal hint). */
    private fun isDonation(
        category: Any?,
        memberId: Any?,
        externalDonorId: Any?,
    ): Boolean = category != null || memberId != null || externalDonorId != null

    /**
     * The hint only; [reverseInTx] stays authoritative. The chapter rule (CHAPTER_DONATION) depends on the caller and is applied by
     * [forScope], where it outranks CERTIFIED and DONATION_YEAR_CLOSED so that a chapter treasurer learns nothing about receipts.
     */
    private fun JournalEntryDto.withReversalState(
        extras: JournalExtras,
        context: ReversalContext,
    ): JournalEntryDto {
        val donation = isDonation(category = donorCategory, memberId = donorMemberId, externalDonorId = externalDonorId)
        val refusal =
            when {
                extras.status != JournalEntryStatus.POSTED -> "DRAFT"
                extras.reversalOf != null || extras.origin == JournalOrigin.REVERSAL -> "IS_REVERSAL"
                extras.reversedBy != null -> "ALREADY_REVERSED"
                extras.origin != JournalOrigin.MANUAL -> "SOURCE_OWNED"
                Uuid.parse(id) in context.certified -> "CERTIFIED"
                donation && context.lockedThrough != null && entryDate.year <= context.lockedThrough.year -> "DONATION_YEAR_CLOSED"
                else -> null
            }
        return copy(
            reversedByEntryId = extras.reversedBy?.entryId?.toString(),
            reversedByEntryDate = extras.reversedBy?.entryDate,
            reversedAt = extras.reversedBy?.bookedAt,
            reversedByDisplayName = extras.reversedBy?.bookedBy,
            reversalOfEntryId = extras.reversalOf?.entryId?.toString(),
            reversalOfEntryDate = extras.reversalOf?.entryDate,
            reversalReason = extras.reversalOf?.reason ?: extras.reversedBy?.reason,
            origin = extras.origin.name,
            reversible = refusal == null,
            notReversibleReason = refusal,
        )
    }

    /**
     * The posting lines of [entryIds], in chunks (bind-parameter limit of PostgreSQL). Deliberately no ORDER BY: posting ids are random, so
     * sorting by them would only shuffle the lines; the order is the one the database reads them in.
     */
    private fun loadPostingsFor(entryIds: List<Uuid>): Map<Uuid, List<PostingDto>> =
        entryIds
            .chunked(JOURNAL_CHUNK_SIZE)
            .flatMap { chunk ->
                (PostingTable innerJoin LedgerAccountTable)
                    .leftJoin(CostCenterTable)
                    .selectAll()
                    .where { PostingTable.journalEntryId inList chunk }
                    .map { it[PostingTable.journalEntryId] to it.toPostingDto() }
            }.groupBy({ it.first }, { it.second })

    /** Display names referenced by journal entries, loaded in bulk. */
    private class JournalNames(
        val members: Map<Uuid, String>,
        val externalDonors: Map<Uuid, String>,
        val chapters: Map<Uuid, String>,
    )

    private fun loadJournalNames(rows: List<ResultRow>): JournalNames {
        val memberIds =
            rows
                .flatMap { listOfNotNull(it[JournalEntryTable.createdBy], it[JournalEntryTable.donorMemberId]) }
                .distinct()
        val donorIds = rows.mapNotNull { it[JournalEntryTable.externalDonorId] }.distinct()
        val chapterIds = rows.mapNotNull { it[JournalEntryTable.regionalChapterId] }.distinct()
        return JournalNames(
            members =
                memberIds
                    .chunked(JOURNAL_CHUNK_SIZE)
                    .flatMap { chunk ->
                        MemberTable
                            .select(MemberTable.id, MemberTable.displayName)
                            .where { MemberTable.id inList chunk }
                            .map { it[MemberTable.id] to it[MemberTable.displayName] }
                    }.toMap(),
            externalDonors =
                donorIds
                    .chunked(JOURNAL_CHUNK_SIZE)
                    .flatMap { chunk ->
                        ExternalDonorTable
                            .select(ExternalDonorTable.id, ExternalDonorTable.displayName)
                            .where { ExternalDonorTable.id inList chunk }
                            .map { it[ExternalDonorTable.id] to it[ExternalDonorTable.displayName] }
                    }.toMap(),
            chapters =
                chapterIds
                    .chunked(JOURNAL_CHUNK_SIZE)
                    .flatMap { chunk ->
                        RegionalChapterTable
                            .select(RegionalChapterTable.id, RegionalChapterTable.name)
                            .where { RegionalChapterTable.id inList chunk }
                            .map { it[RegionalChapterTable.id] to it[RegionalChapterTable.name] }
                    }.toMap(),
        )
    }

    /**
     * V1.9.289 (R4a): which chapter a new entry is booked into. A federal caller names `null` (federal level) or an EXISTING chapter ([NotFoundException]
     * before the insert, never a foreign-key error). A chapter treasurer MUST name one of their chapters ([ForbiddenException] otherwise, also for `null`)
     * and may not book donations ([ChapterDonationFederalOnlyException]): the organisation-wide party donation checks would otherwise disclose
     * the prior donation totals of other units. Runs inside the caller's transaction.
     */
    private fun resolveEntryChapter(
        scope: BookingScope,
        input: JournalEntryInput,
    ): Uuid? {
        val requested =
            input.regionalChapterId?.let {
                runCatching { Uuid.parse(it) }.getOrNull()
                    ?: throw NotFoundException("Invalid RegionalChapter id")
            }
        when (scope) {
            is BookingScope.Federal -> {
                if (requested != null &&
                    RegionalChapterTable.selectAll().where { RegionalChapterTable.id eq requested }.count() == 0L
                ) {
                    throw NotFoundException("RegionalChapter not found")
                }
            }
            is BookingScope.Chapters -> {
                if (requested == null || requested !in scope.ids) throw ForbiddenException()
                if (input.donorMemberId != null || input.externalDonorId != null || input.donorCategory != null) {
                    throw ChapterDonationFederalOnlyException()
                }
            }
        }
        return requested
    }

    /** V1.9.289 (R4a): a chapter treasurer never sees who donated (the category stays: it is not personal). */
    private fun JournalEntryDto.forScope(scope: BookingScope): JournalEntryDto =
        if (scope is BookingScope.Chapters) {
            val hiddenReason =
                if (notReversibleReason in CHAPTER_OUTRANKED_REASONS &&
                    isDonation(category = donorCategory, memberId = donorMemberId, externalDonorId = externalDonorId)
                ) {
                    "CHAPTER_DONATION"
                } else {
                    notReversibleReason
                }
            copy(
                reversible = reversible && hiddenReason == null,
                notReversibleReason = hiddenReason,
                donorMemberId = null,
                donorMemberDisplayName = null,
                externalDonorId = null,
                externalDonorDisplayName = null,
                receiptStatus = null,
                possibleEarlierReceipt = false,
            )
        } else {
            this
        }

    private fun memberDisplayName(memberId: Uuid): String =
        MemberTable
            .selectAll()
            .where { MemberTable.id eq memberId }
            .singleOrNull()
            ?.get(MemberTable.displayName)
            .orEmpty()

    private fun externalDonorDisplayName(donorId: Uuid): String =
        ExternalDonorTable
            .selectAll()
            .where { ExternalDonorTable.id eq donorId }
            .singleOrNull()
            ?.get(ExternalDonorTable.displayName)
            .orEmpty()

    private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime()

    private fun String.toAccountingUuid(kind: String): Uuid =
        runCatching { Uuid.parse(this) }.getOrElse { throw NotFoundException("Invalid $kind id: $this") }

    private fun ResultRow.toLedgerAccountDto(): LedgerAccountDto =
        LedgerAccountDto(
            id = this[LedgerAccountTable.id].toString(),
            accountNumber = this[LedgerAccountTable.accountNumber],
            name = this[LedgerAccountTable.name],
            accountClass = this[LedgerAccountTable.accountClass],
            type = this[LedgerAccountTable.type],
            active = this[LedgerAccountTable.active],
            reserveType = this[LedgerAccountTable.reserveType],
            isCashRegister = this[LedgerAccountTable.isCashRegister],
        )

    private fun ResultRow.toCostCenterDto(): CostCenterDto =
        CostCenterDto(
            id = this[CostCenterTable.id].toString(),
            code = this[CostCenterTable.code],
            name = this[CostCenterTable.name],
            description = this[CostCenterTable.description],
            active = this[CostCenterTable.active],
        )

    private fun ResultRow.toExternalDonorDto(): ExternalDonorDto =
        ExternalDonorDto(
            id = this[ExternalDonorTable.id].toString(),
            displayName = this[ExternalDonorTable.displayName],
            donorCategory = this[ExternalDonorTable.donorCategory],
            street = this[ExternalDonorTable.street],
            postalCode = this[ExternalDonorTable.postalCode],
            city = this[ExternalDonorTable.city],
            country = this[ExternalDonorTable.country],
            active = this[ExternalDonorTable.active],
        )

    /**
     * [costCenterId] comes from a `Posting.costCenterId` LEFT JOIN to [CostCenterTable] (see
     * [loadJournalEntry]) -- read via `getOrNull`, never the plain indexing operator, because
     * Exposed does not widen a NOT-NULL-declared column's Kotlin type to nullable just because it
     * came from the unmatched side of an outer join.
     */
    private fun ResultRow.toPostingDto(): PostingDto =
        PostingDto(
            id = this[PostingTable.id].toString(),
            ledgerAccountId = this[PostingTable.ledgerAccountId].toString(),
            ledgerAccountNumber = this[LedgerAccountTable.accountNumber],
            ledgerAccountName = this[LedgerAccountTable.name],
            side = this[PostingTable.side],
            amount = this[PostingTable.amount],
            sphere = this[PostingTable.sphere],
            costCenterId = this.getOrNull(CostCenterTable.id)?.toString(),
            costCenterCode = this.getOrNull(CostCenterTable.code),
            costCenterName = this.getOrNull(CostCenterTable.name),
            vatRate = this[PostingTable.vatRate],
            vatAmount = this[PostingTable.vatAmount],
        )

    private fun ResultRow.toJournalEntryDto(
        postings: List<PostingDto>,
        names: JournalNames,
    ): JournalEntryDto {
        val createdBy = this[JournalEntryTable.createdBy]
        val donorMemberId = this[JournalEntryTable.donorMemberId]
        val externalDonorId = this[JournalEntryTable.externalDonorId]
        val chapterId = this[JournalEntryTable.regionalChapterId]
        return JournalEntryDto(
            id = this[JournalEntryTable.id].toString(),
            entryDate = this[JournalEntryTable.entryDate],
            description = this[JournalEntryTable.description],
            voucherReference = this[JournalEntryTable.voucherReference],
            createdBy = createdBy.toString(),
            createdByDisplayName = names.members[createdBy].orEmpty(),
            status = this[JournalEntryTable.status],
            postedAt = this[JournalEntryTable.postedAt],
            createdAt = this[JournalEntryTable.createdAt],
            postings = postings,
            donorMemberId = donorMemberId?.toString(),
            donorMemberDisplayName = donorMemberId?.let { names.members[it].orEmpty() },
            externalDonorId = externalDonorId?.toString(),
            externalDonorDisplayName = externalDonorId?.let { names.externalDonors[it].orEmpty() },
            donorCategory = this[JournalEntryTable.donorCategory],
            regionalChapterId = chapterId?.toString(),
            regionalChapterName = chapterId?.let { names.chapters[it] },
        )
    }

    /**
     * Role: TREASURER/BOARD/ADMIN. Welle V1.4.5.2 "DATEV-Format-Export" -- see
     * [IAccountingService.previewDatevExport] KDoc for the full role-split rationale. `from > to`
     * is a [BadRequestException] here (a static input-shape problem), never a
     * [network.lapis.cloud.shared.domain.DatevExportBlockerDto] -- [DatevBuchungsstapelWriter.plan]
     * assumes an already-ordered range.
     */
    override suspend fun previewDatevExport(
        from: LocalDate,
        to: LocalDate,
    ): DatevExportPreviewDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        if (from > to) throw BadRequestException("from ($from) must not be after to ($to)")
        return transaction {
            val request = buildJournalExportRequest(from = from, to = to, exportedBy = current.displayName())
            val plan = DatevBuchungsstapelWriter.plan(request)
            DatevExportPreviewDto(
                from = from,
                to = to,
                entryCount = request.entries.size,
                rowCount = plan.rows.size,
                debitTotal = plan.debitTotal,
                creditTotal = plan.creditTotal,
                derivedSachkontenlaenge = plan.derivedSachkontenlaenge,
                transliteratedEntryCount = plan.transliteratedEntryCount,
                leadingZeroAccountCount = plan.leadingZeroAccountCount,
                blockers = plan.blockers,
                exportable = plan.exportable,
                vatBearingEntryCount = plan.vatBearingEntryCount,
                vatBearingGrossTotal = plan.vatBearingGrossTotal,
            )
        }
    }

    /**
     * Role: TREASURER/BOARD/ADMIN. Welle V1.4.13 "USt-Voranmeldung": VORSCHAU/NACHWEISHILFE, keine
     * Voranmeldung -- see [IAccountingService.getVatReturnPreview] KDoc for the full "no ELSTER"
     * abgrenzung. Aggregiert ausschliesslich POSTED-Buchungen aus dem gespeicherten
     * `posting.vat_amount`-Snapshot -- [VatReturnCalculator] leitet nichts neu ab.
     */
    override suspend fun getVatReturnPreview(
        from: LocalDate,
        to: LocalDate,
    ): VatReturnPreviewDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*ACCOUNTING_READ_ROLES)
        if (from > to) throw BadRequestException("from ($from) must not be after to ($to)")
        // Security Round 2 (MINOR): this method derives a PRIOR-YEAR period from `from.year - 1`
        // (below, and again inside VatReturnCalculator.preview's own `priorYearCovered` check) --
        // an unvalidated `from` at/near LocalDate's representable minimum year makes that
        // subtraction construct an out-of-range LocalDate, throwing an uncaught DateTimeException
        // (HTTP 500 leaking a java.time-internal message). Same FISCAL_YEAR_RANGE guard
        // getAnnualFinancialStatement already applies to its own year-shaped inputs -- a VAT
        // return preview is calendar-year-scoped by construction, so any request outside this
        // range is nonsensical anyway, not just unsafe.
        if (from.year !in FISCAL_YEAR_RANGE || to.year !in FISCAL_YEAR_RANGE) {
            throw BadRequestException(
                "from.year/to.year must be 4-digit calendar years in $FISCAL_YEAR_RANGE, got ${from.year}/${to.year}",
            )
        }
        return transaction {
            val settingsRow =
                OrganizationSettingsTable
                    .selectAll()
                    .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                    .single()
            val vatEnabled = settingsRow[OrganizationSettingsTable.vatEnabled]
            val isKleinunternehmer = settingsRow[OrganizationSettingsTable.isKleinunternehmer]
            val reason =
                when {
                    !vatEnabled -> VatNotApplicableReason.VAT_DISABLED
                    isKleinunternehmer -> VatNotApplicableReason.KLEINUNTERNEHMER
                    else -> null
                }
            if (reason != null) {
                return@transaction VatReturnCalculator.notApplicable(
                    from = from,
                    to = to,
                    reason = reason,
                    disclaimerVersion = VatComplianceDisclaimer.VERSION,
                )
            }
            VatReturnCalculator.preview(
                from = from,
                to = to,
                lines = loadVatPostingLines(from = from, to = to),
                priorYear =
                    loadVatPostingLines(
                        from = LocalDate(from.year - 1, 1, 1),
                        to = LocalDate(from.year - 1, 12, 31),
                    ),
                earliestPostedEntryDate = earliestPostedEntryDate(),
                disclaimerVersion = VatComplianceDisclaimer.VERSION,
            )
        }
    }

    /**
     * POSTED-only, `[from, to]`, `PostingTable innerJoin JournalEntryTable innerJoin
     * LedgerAccountTable`, gefiltert auf [LedgerAccountType.INCOME]/[LedgerAccountType.EXPENSE]
     * (ASSET/LIABILITY/EQUITY tragen nie USt -- eine Kontenbewegung dorthin ist nie eine
     * umsatzsteuerbare Lieferung/Leistung). Liest `posting.vat_amount` als SNAPSHOT, leitet nie neu
     * ab (siehe [VatCalculator] KDoc).
     */
    private fun loadVatPostingLines(
        from: LocalDate,
        to: LocalDate,
    ): List<VatReturnCalculator.VatPostingLine> =
        (PostingTable innerJoin JournalEntryTable innerJoin LedgerAccountTable)
            .selectAll()
            .where {
                (JournalEntryTable.status eq JournalEntryStatus.POSTED) and
                    (JournalEntryTable.entryDate greaterEq from) and
                    (JournalEntryTable.entryDate lessEq to) and
                    (LedgerAccountTable.type inList listOf(LedgerAccountType.INCOME, LedgerAccountType.EXPENSE))
            }.map { row ->
                VatReturnCalculator.VatPostingLine(
                    accountType = row[LedgerAccountTable.type],
                    side = row[PostingTable.side],
                    rate = row[PostingTable.vatRate],
                    gross = row[PostingTable.amount],
                    vatAmount = row[PostingTable.vatAmount],
                )
            }

    /** Aeltestes `journal_entry.entry_date` unter POSTED -- entscheidet, ob das Vorjahr
     *  vollstaendig von Lapis-Cloud-Daten gedeckt ist (sonst [VatFilingPeriodicity.UNKNOWN] /
     *  `priorYearVatBalance = null`, siehe [VatReturnCalculator.preview]). */
    private fun earliestPostedEntryDate(): LocalDate? =
        JournalEntryTable
            .selectAll()
            .where { JournalEntryTable.status eq JournalEntryStatus.POSTED }
            .orderBy(JournalEntryTable.entryDate, SortOrder.ASC)
            .limit(1)
            .singleOrNull()
            ?.get(JournalEntryTable.entryDate)

    /** [CurrentMember] carries no display name of its own -- same "look it up by id" idiom every
     * other `memberDisplayName(Uuid)` call in this class already uses. */
    private fun CurrentMember.displayName(): String = memberDisplayName(memberId)
}

/**
 * V0.5.1 §25 PartG, extracted to top-level + `internal` (Welle V1.2.8): the same donor's
 * ([donorMemberId] or [externalDonorId] -- at most one is non-null for a real identified donor)
 * other already-`POSTED` donation income total within calendar year [year], excluding
 * [excludeEntryId] (the entry being posted itself, for [AccountingService.postDraftEntry]'s
 * transition). Returns `ZERO` when both ids are `null` -- an anonymous donation cannot be
 * correlated to a specific donor, and the §25 PartG anonymous-forwarding rule is per-donation, not
 * aggregate, see [PartyDonationComplianceCalculator] KDoc.
 *
 * Originally a private member of [AccountingService] (V0.5.1); hoisted out to a top-level function
 * in this SAME file/package (Welle V1.2.8, GitHub #6) so [DonationPostingBridge] -- which has no
 * [AccountingService] instance to call into, deliberately (see that bridge's own class KDoc "Bewusst
 * KEIN Aufruf von `AccountingService.postJournalEntry`") -- can reuse the EXACT same query rather
 * than duplicating it. [AccountingService]'s own two call sites now delegate to this function
 * unchanged; no behavior change versus the pre-extraction version.
 */
internal fun priorPostedDonationTotalThisYear(
    donorMemberId: Uuid?,
    externalDonorId: Uuid?,
    year: Int,
    excludeEntryId: Uuid?,
): BigDecimal {
    if (donorMemberId == null && externalDonorId == null) return BigDecimal.ZERO
    val yearStart = LocalDate(year, 1, 1)
    val yearEnd = LocalDate(year, 12, 31)
    val donorCondition: Op<Boolean> =
        if (donorMemberId != null) {
            JournalEntryTable.donorMemberId eq donorMemberId
        } else {
            JournalEntryTable.externalDonorId eq externalDonorId
        }
    val conditions =
        mutableListOf<Op<Boolean>>(
            JournalEntryTable.status eq JournalEntryStatus.POSTED,
            JournalEntryTable.entryDate greaterEq yearStart,
            JournalEntryTable.entryDate lessEq yearEnd,
            donorCondition,
        )
    if (excludeEntryId != null) conditions += (JournalEntryTable.id neq excludeEntryId)

    val rows =
        (PostingTable innerJoin JournalEntryTable innerJoin LedgerAccountTable)
            .selectAll()
            .where { conditions.reduce { a, b -> a and b } }
            .toList()

    val normalSide = GeneralLedgerCalculator.normalBalanceSideOf(LedgerAccountType.INCOME)
    return rows
        .filter { it[LedgerAccountTable.type] == LedgerAccountType.INCOME }
        .groupBy { it[JournalEntryTable.id] }
        .values
        .fold(BigDecimal.ZERO) { acc, group ->
            acc +
                group.fold(BigDecimal.ZERO) { acc2, row ->
                    val amount = row[PostingTable.amount]
                    val signed = if (row[PostingTable.side] == normalSide) amount else amount.negate()
                    acc2 + signed
                }
        }
}
