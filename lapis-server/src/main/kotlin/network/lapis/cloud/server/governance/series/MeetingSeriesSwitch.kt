package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

/**
 * V1.9.372 -- the ONLY writer of `organization_settings.meeting_series_enabled` (the instance switch of the meeting series; a tripwire test enforces
 * it). Every function must run inside the caller's `transaction {}`. A missing row reads as `false`: the switch fails closed.
 */
internal object MeetingSeriesSwitch {
    fun load(): Boolean =
        OrganizationSettingsTable
            .select(OrganizationSettingsTable.meetingSeriesEnabled)
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(OrganizationSettingsTable.meetingSeriesEnabled) ?: false

    /** Returns the previous value. */
    fun set(enabled: Boolean): Boolean {
        val before = load()
        if (before != enabled) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[meetingSeriesEnabled] = enabled
            }
        }
        return before
    }
}
