package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.FiscalYearClosePreviewDto
import network.lapis.cloud.shared.domain.FiscalYearHistoryDto
import network.lapis.cloud.shared.domain.FiscalYearOverviewDto
import network.lapis.cloud.shared.domain.FiscalYearRowDto

/**
 * V1.9.399 -- closing a fiscal (calendar) year with a second person. Organisation level only: TREASURER/ADMIN; reopening ADMIN only.
 * Years are closed oldest first without gaps; `organization_settings.fiscal_locked_through` is the last closed day.
 */
@RpcService
interface IFiscalYearCloseService {
    suspend fun getFiscalYearOverview(): FiscalYearOverviewDto

    /** Fresh counts for the dialogs. */
    suspend fun getFiscalYearClosePreview(year: Int): FiscalYearClosePreviewDto

    /** V1.9.404: the history of one year, newest first (TREASURER/ADMIN). */
    suspend fun getFiscalYearHistory(year: Int): FiscalYearHistoryDto

    /** [expectedVersion] is the version of the row the caller saw, null if the year has no row yet. */
    suspend fun requestFiscalYearClose(
        year: Int,
        note: String?,
        expectedVersion: Int?,
    ): FiscalYearRowDto

    /** A second person, never the requester. */
    suspend fun confirmFiscalYearClose(
        year: Int,
        expectedVersion: Int,
    ): FiscalYearRowDto

    /** A second person, never the requester; [reason] 10 to 1000 characters. */
    suspend fun rejectFiscalYearClose(
        year: Int,
        reason: String,
        expectedVersion: Int,
    ): FiscalYearRowDto

    /** The requester or an ADMIN. */
    suspend fun withdrawFiscalYearClose(
        year: Int,
        expectedVersion: Int,
    ): FiscalYearRowDto

    /**
     * ADMIN only, the latest closed year only; [typedYear] must equal [year], [reason] 10 to 1000 characters. V1.9.404: needs a step-up
     * `FISCAL_YEAR_REOPEN` for the year, otherwise [StepUpRequiredException].
     */
    suspend fun reopenFiscalYear(
        year: Int,
        reason: String,
        typedYear: Int,
        expectedVersion: Int,
    ): FiscalYearRowDto
}
