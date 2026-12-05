package network.lapis.cloud.server.partner

import network.lapis.cloud.server.db.generated.PartnerDiscoveredServerTable
import network.lapis.cloud.server.db.generated.PartnerServerTable
import network.lapis.cloud.shared.domain.CountryCodes
import network.lapis.cloud.shared.domain.PartnerOriginInfoDto
import network.lapis.cloud.shared.domain.PartnerServerKind
import org.jetbrains.exposed.v1.jdbc.select
import java.util.Locale

/** V1.9.357 -- what is known about one origin host. */
internal data class PartnerOrigin(
    val kind: PartnerServerKind,
    val countryCode: String?,
)

/**
 * V1.9.357 -- the ONE rule for "Partnerserver or Fremdserver": a host that stands in the partner table is a direct partner, whatever way a
 * piece of content took. Keys are the canonical (punycode, lower case) hosts of the stores. Read only.
 */
internal object PartnerOriginDirectory {
    /** Needs an open transaction; ONE query per table. A direct partner wins (also an inactive or blocked one: it IS a direct partner). */
    fun load(): Map<String, PartnerOrigin> {
        val out = HashMap<String, PartnerOrigin>()
        PartnerDiscoveredServerTable
            .select(PartnerDiscoveredServerTable.host, PartnerDiscoveredServerTable.remoteCountryCode)
            .forEach {
                out[canonical(it[PartnerDiscoveredServerTable.host])] =
                    PartnerOrigin(
                        kind = PartnerServerKind.FOREIGN,
                        countryCode = CountryCodes.strictCodeOrNull(it[PartnerDiscoveredServerTable.remoteCountryCode]),
                    )
            }
        PartnerServerTable
            .select(PartnerServerTable.host, PartnerServerTable.remoteCountryCode)
            .forEach {
                out[canonical(it[PartnerServerTable.host])] =
                    PartnerOrigin(
                        kind = PartnerServerKind.PARTNER,
                        countryCode = CountryCodes.strictCodeOrNull(it[PartnerServerTable.remoteCountryCode]),
                    )
            }
        return out
    }

    /** Pure. Not in the map = `FOREIGN` without a country (a hint can only reach us through a direct partner, so an unknown origin is indirect). */
    fun resolve(
        host: String,
        directory: Map<String, PartnerOrigin>,
    ): PartnerOrigin = directory[canonical(host)] ?: PartnerOrigin(kind = PartnerServerKind.FOREIGN, countryCode = null)

    /** Needs an open transaction. One entry per distinct host of [hosts], in the order of first appearance. */
    fun infosFor(hosts: List<String>): List<PartnerOriginInfoDto> {
        if (hosts.isEmpty()) return emptyList()
        val directory = load()
        return hosts.distinct().map {
            val origin = resolve(host = it, directory = directory)
            PartnerOriginInfoDto(host = it, kind = origin.kind, countryCode = origin.countryCode)
        }
    }

    private fun canonical(host: String): String = PartnerHost.normalizeHostOnly(host) ?: host.lowercase(Locale.ROOT)
}
