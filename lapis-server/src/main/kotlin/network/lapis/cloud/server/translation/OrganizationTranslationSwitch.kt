package network.lapis.cloud.server.translation

import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

/**
 * V1.9.344 -- the ONLY reader and writer of `organization_settings.translation_enabled` (the instance switch of the just-in-time translation;
 * a tripwire test enforces it). Every function must run inside the caller's `transaction {}`. A missing row (never happens, V1 seeds it)
 * reads as `false`: the switch fails closed.
 */
internal object OrganizationTranslationSwitch {
    /** The switch AND the content language in ONE query (so the service decides on one consistent read). */
    fun loadWithContentLanguage(): Pair<String?, Boolean> {
        val row =
            OrganizationSettingsTable
                .select(OrganizationSettingsTable.contentLanguage, OrganizationSettingsTable.translationEnabled)
                .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                .singleOrNull()
        return row?.get(OrganizationSettingsTable.contentLanguage) to (row?.get(OrganizationSettingsTable.translationEnabled) ?: false)
    }

    fun load(): Boolean = loadWithContentLanguage().second

    /** Returns the previous value. */
    fun set(enabled: Boolean): Boolean {
        val before = load()
        if (before != enabled) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[translationEnabled] = enabled
            }
        }
        return before
    }
}
