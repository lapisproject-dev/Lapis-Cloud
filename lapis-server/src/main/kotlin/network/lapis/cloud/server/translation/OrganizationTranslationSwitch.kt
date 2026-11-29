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

    /** V1.9.347 (T6): the content language and BOTH switches that matter for the carpool, read in ONE query. */
    data class CarpoolSettings(
        val contentLanguage: String?,
        val translationEnabled: Boolean,
        val carpoolEnabled: Boolean,
    ) {
        /** Fail closed: the carpool is translated only while the main switch AND the carpool switch are on. */
        val effective: Boolean get() = translationEnabled && carpoolEnabled
    }

    fun loadCarpool(): CarpoolSettings {
        val row =
            OrganizationSettingsTable
                .select(
                    OrganizationSettingsTable.contentLanguage,
                    OrganizationSettingsTable.translationEnabled,
                    OrganizationSettingsTable.carpoolTranslationEnabled,
                ).where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                .singleOrNull()
        return CarpoolSettings(
            contentLanguage = row?.get(OrganizationSettingsTable.contentLanguage),
            translationEnabled = row?.get(OrganizationSettingsTable.translationEnabled) ?: false,
            carpoolEnabled = row?.get(OrganizationSettingsTable.carpoolTranslationEnabled) ?: false,
        )
    }

    /** V1.9.347 (T6): sets the carpool switch; returns the previous value. */
    fun setCarpool(enabled: Boolean): Boolean {
        val before = loadCarpool().carpoolEnabled
        if (before != enabled) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[carpoolTranslationEnabled] = enabled
            }
        }
        return before
    }

    /** V1.9.348 (T5b): the content language and BOTH switches that matter for auctions, read in ONE query. */
    data class AuctionSettings(
        val contentLanguage: String?,
        val translationEnabled: Boolean,
        val auctionEnabled: Boolean,
    ) {
        /** Fail closed: auctions are translated only while the main switch AND the auction switch are on. */
        val effective: Boolean get() = translationEnabled && auctionEnabled
    }

    fun loadAuction(): AuctionSettings {
        val row =
            OrganizationSettingsTable
                .select(
                    OrganizationSettingsTable.contentLanguage,
                    OrganizationSettingsTable.translationEnabled,
                    OrganizationSettingsTable.auctionTranslationEnabled,
                ).where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                .singleOrNull()
        return AuctionSettings(
            contentLanguage = row?.get(OrganizationSettingsTable.contentLanguage),
            translationEnabled = row?.get(OrganizationSettingsTable.translationEnabled) ?: false,
            auctionEnabled = row?.get(OrganizationSettingsTable.auctionTranslationEnabled) ?: false,
        )
    }

    /** V1.9.348 (T5b): sets the auction switch; returns the previous value. */
    fun setAuction(enabled: Boolean): Boolean {
        val before = loadAuction().auctionEnabled
        if (before != enabled) {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[auctionTranslationEnabled] = enabled
            }
        }
        return before
    }
}
