package network.lapis.cloud.shared.domain

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** V1.9.400 -- the rules of a cash audit grant, shared so the client prefills exactly what the server suggests. */
object CashAuditRules {
    const val MAX_MONTHS = 12
    const val NOTE_MAX_LENGTH = 4000
    const val REASON_MAX_LENGTH = 200

    fun latestValidUntil(today: LocalDate): LocalDate = today.plus(DatePeriod(months = MAX_MONTHS))

    /** 31 March of the year after the audited one, but at least eight weeks from [today] and never beyond [MAX_MONTHS]. */
    fun suggestedValidUntil(
        fiscalYear: Int,
        today: LocalDate,
    ): LocalDate {
        val springAfter = LocalDate(fiscalYear + 1, 3, 31)
        val eightWeeks = today.plus(DatePeriod(days = 56))
        return minOf(maxOf(springAfter, eightWeeks), latestValidUntil(today))
    }
}
