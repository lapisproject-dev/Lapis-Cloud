package network.lapis.cloud.server.accounting.journal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.datetime.KotlinLocalDateColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

private val logger = KotlinLogging.logger {}

/**
 * V1.9.399 (audit REL-10): read-only checks of the booked rows. Reports counts only and never changes a row (GoBD). Run at start-up and,
 * for one year, in the close preview. All functions run inside the caller's transaction.
 */
object JournalConsistency {
    /** POSTED entries with fewer than two lines, without a debit or a credit line, or with unequal sums. [from]/[to] limit the entry date. */
    fun countUnbalancedPostedEntries(
        from: LocalDate? = null,
        to: LocalDate? = null,
    ): Long {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val range = StringBuilder()
        if (from != null) {
            range.append(" AND e.entry_date >= ?")
            args += KotlinLocalDateColumnType() to from
        }
        if (to != null) {
            range.append(" AND e.entry_date <= ?")
            args += KotlinLocalDateColumnType() to to
        }
        return count(
            sql =
                "SELECT COUNT(*) FROM (SELECT e.id FROM journal_entry e LEFT JOIN posting p ON p.journal_entry_id = e.id " +
                    "WHERE e.status = 'POSTED'$range GROUP BY e.id HAVING COUNT(p.id) < 2 " +
                    "OR SUM(CASE WHEN p.side = 'DEBIT' THEN p.amount ELSE 0 END) <> " +
                    "SUM(CASE WHEN p.side = 'CREDIT' THEN p.amount ELSE 0 END) " +
                    "OR SUM(CASE WHEN p.side = 'DEBIT' THEN 1 ELSE 0 END) = 0 " +
                    "OR SUM(CASE WHEN p.side = 'CREDIT' THEN 1 ELSE 0 END) = 0) unbalanced",
            args = args,
        )
    }

    fun countNonPositivePostings(): Long = count(sql = "SELECT COUNT(*) FROM posting WHERE amount <= 0", args = emptyList())

    fun warnIfInconsistent(
        unbalanced: Long,
        nonPositive: Long,
    ) {
        if (unbalanced == 0L && nonPositive == 0L) return
        logger.warn {
            "Journal consistency: $unbalanced unbalanced posted entry(ies) and $nonPositive posting row(s) with amount <= 0. " +
                "Nothing was changed; booked rows must be corrected by new bookings."
        }
    }

    /** [sql] is a fixed text of this object; values are bound parameters. */
    private fun count(
        sql: String,
        args: List<Pair<IColumnType<*>, Any?>>,
    ): Long =
        TransactionManager.current().exec(stmt = sql, args = args) { result ->
            result.next()
            result.getLong(1)
        } ?: 0L
}
