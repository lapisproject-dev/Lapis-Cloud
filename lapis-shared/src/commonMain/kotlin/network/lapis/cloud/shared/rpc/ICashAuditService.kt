package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.CashAuditAccountDto
import network.lapis.cloud.shared.domain.CashAuditBankLinePageDto
import network.lapis.cloud.shared.domain.CashAuditChainWindowDto
import network.lapis.cloud.shared.domain.CashAuditCostCenterDto
import network.lapis.cloud.shared.domain.CashAuditGrantDto
import network.lapis.cloud.shared.domain.CashAuditGrantInput
import network.lapis.cloud.shared.domain.CashAuditJournalEntryDto
import network.lapis.cloud.shared.domain.CashAuditJournalPageDto
import network.lapis.cloud.shared.domain.CashAuditJournalQuery
import network.lapis.cloud.shared.domain.CashAuditLogEntryDto
import network.lapis.cloud.shared.domain.CashAuditLogQuery
import network.lapis.cloud.shared.domain.CashAuditOpenItemPageDto
import network.lapis.cloud.shared.domain.CashAuditPageQuery
import network.lapis.cloud.shared.domain.CashAuditRevokeInput
import network.lapis.cloud.shared.domain.CashAuditSignOffInput
import network.lapis.cloud.shared.domain.MyCashAuditGrantDto

/**
 * V1.9.400 (audit F07) -- the time-limited, read-only cash audit access. Registered after all older services (Kilua route ids are positional);
 * new methods go to the END. The auditor methods (everything after [suggestCashAuditValidUntil]) require the caller's own active grant; the ONLY
 * one that writes is [submitCashAuditSignOff]. Not reachable with an API key, by MCP or by /api/v1.
 */
@RpcService
interface ICashAuditService {
    /** BOARD, ADMIN and TREASURER (read). */
    suspend fun listCashAuditGrants(): List<CashAuditGrantDto>

    /** BOARD and ADMIN. */
    suspend fun grantCashAudit(input: CashAuditGrantInput): CashAuditGrantDto

    /** BOARD and ADMIN. */
    suspend fun revokeCashAudit(input: CashAuditRevokeInput): CashAuditGrantDto

    /** BOARD and ADMIN. */
    suspend fun suggestCashAuditValidUntil(fiscalYear: Int): LocalDate

    /** The caller's own grants, including expired and revoked ones. */
    suspend fun listMyCashAuditGrants(): List<MyCashAuditGrantDto>

    suspend fun auditJournalPage(
        grantId: String,
        query: CashAuditJournalQuery,
    ): CashAuditJournalPageDto

    suspend fun auditJournalEntry(
        grantId: String,
        entryId: String,
    ): CashAuditJournalEntryDto

    suspend fun auditAccounts(grantId: String): List<CashAuditAccountDto>

    suspend fun auditCostCenters(grantId: String): List<CashAuditCostCenterDto>

    suspend fun auditBankLines(
        grantId: String,
        query: CashAuditPageQuery,
    ): CashAuditBankLinePageDto

    suspend fun auditOpenItems(
        grantId: String,
        query: CashAuditPageQuery,
    ): CashAuditOpenItemPageDto

    suspend fun auditLog(
        grantId: String,
        query: CashAuditLogQuery,
    ): List<CashAuditLogEntryDto>

    suspend fun verifyCashAuditChainWindow(
        grantId: String,
        cursor: Long?,
    ): CashAuditChainWindowDto

    suspend fun submitCashAuditSignOff(input: CashAuditSignOffInput): MyCashAuditGrantDto
}
