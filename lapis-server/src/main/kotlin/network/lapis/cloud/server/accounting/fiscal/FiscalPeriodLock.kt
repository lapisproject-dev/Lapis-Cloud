package network.lapis.cloud.server.accounting.fiscal

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.shared.rpc.FiscalPeriodLockedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.selectAll

/**
 * V1.9.399: the last day of the closed fiscal years (`organization_settings.fiscal_locked_through`).
 *
 * Every writer of a journal entry reads it under a SHARED row lock ([lockedThroughForWrite]); confirming or reopening a year takes a
 * conflicting lock on the same row before it counts and writes. So no booking can commit against the old date after a close committed.
 * Several bookings do not block each other on PostgreSQL. H2 (tests) has no `FOR SHARE` and serialises them with `FOR UPDATE`.
 * See `docs/architecture/fiscal-year-close.adoc` and `row-locks.adoc`.
 */
internal object FiscalPeriodLock {
    /** Inside the caller's transaction, holds a shared lock until it ends. */
    fun lockedThroughForWrite(): LocalDate? {
        val query =
            OrganizationSettingsTable
                .selectAll()
                .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
        // row-lock: FOR SHARE (PostgreSQL) on the organization_settings singleton, not on a member row.
        val locked =
            if (currentDialect is PostgreSQLDialect) {
                query.forUpdate(ForUpdateOption.PostgreSQL.ForShare)
            } else {
                query.forUpdate()
            }
        return locked.singleOrNull()?.get(OrganizationSettingsTable.fiscalLockedThrough)
    }

    /** No lock, for display only. */
    fun lockedThroughForRead(): LocalDate? =
        OrganizationSettingsTable
            .selectAll()
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(OrganizationSettingsTable.fiscalLockedThrough)

    /** Throws [FiscalPeriodLockedException] if [entryDate] lies in a closed year. */
    fun requireOpen(
        entryDate: LocalDate,
        draft: Boolean = false,
    ) {
        val lockedThrough = lockedThroughForWrite() ?: return
        if (entryDate <= lockedThrough) {
            throw FiscalPeriodLockedException(lockedThrough = lockedThrough.toString(), draft = draft)
        }
    }
}
