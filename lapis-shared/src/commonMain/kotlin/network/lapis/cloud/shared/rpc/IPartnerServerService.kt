package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.AuctionFederationSettingsDto
import network.lapis.cloud.shared.domain.CarpoolFederationSettingsDto
import network.lapis.cloud.shared.domain.DiscoveredPartnerServerDto
import network.lapis.cloud.shared.domain.PartnerBlockDto
import network.lapis.cloud.shared.domain.PartnerBlockResultDto
import network.lapis.cloud.shared.domain.PartnerProbeResultDto
import network.lapis.cloud.shared.domain.PartnerRecursionSettingsDto
import network.lapis.cloud.shared.domain.PartnerServerOverviewDto

/**
 * V1.9.244 "Partnerserver P1" -- see `docs/features/partner-servers.adoc`. THIS is the LAST `registerService` in `Application.kt`
 * (after `IMeetingProtocolService`); Kilua numbers routes by declaration order, so new methods go to the END of this interface.
 *
 * EVERY method first requires the role ADMIN ([ForbiddenException]): the list steers outgoing requests of this server.
 */
@RpcService
interface IPartnerServerService {
    suspend fun list(): PartnerServerOverviewDto

    /** Normalises [address], checks the blocklist and fetches the feed ONCE; saves the partner (with its events) only if that worked. Rate limited. */
    suspend fun probeAndSave(
        address: String,
        displayName: String?,
    ): PartnerProbeResultDto

    suspend fun setActive(
        id: String,
        active: Boolean,
    )

    /** Removes the partner and its cached events. */
    suspend fun remove(id: String)

    suspend fun listBlocklist(): List<PartnerBlockDto>

    /** Adds a pattern (`host` or `*.host`) and deletes the cached events of the matching partners in the same transaction. */
    suspend fun addBlock(pattern: String): PartnerBlockResultDto

    suspend fun removeBlock(id: String)

    suspend fun setPartnerListHidden(hidden: Boolean)

    /** V1.9.245 "P2": the recursion switch, the depth (1..3) and the summary of the last run. */
    suspend fun getPartnerRecursionSettings(): PartnerRecursionSettingsDto

    /** [depth] outside 1..3 is a bad request. */
    suspend fun setPartnerRecursionSettings(
        enabled: Boolean,
        depth: Int,
    )

    /** The servers reached through the direct partners (at most 200, sorted by hop and host). */
    suspend fun listDiscoveredPartnerServers(): List<DiscoveredPartnerServerDto>

    // ---- V1.9.311 "Mitfahrzentrale-Foederation" W1: appended at the END -- Kilua RPC numbers routes by declaration order, never reorder. ----

    /** The carpool exchange switch and the hop limit (1..3). */
    suspend fun getCarpoolFederationSettings(): CarpoolFederationSettingsDto

    /** [hopLimit] outside 1..3 is a bad request (never silently clamped). In wave 1 nothing is transferred either way. */
    suspend fun setCarpoolFederationSettings(
        enabled: Boolean,
        hopLimit: Int,
    )

    /** Allows or forbids the exchange of carpool hints with ONE direct partner. Unknown id: not found. */
    suspend fun setPartnerCarpoolSharing(
        partnerId: String,
        enabled: Boolean,
    )

    // ---- V1.9.319 "Mitfahr-Foederation" W7: appended at the END. ----

    /**
     * ADMIN. Accepts the PENDING signing key of a direct partner whose announced key changed. [pendingFingerprint] must be exactly the fingerprint
     * shown for the pending key (a bad request otherwise, also when no key change is pending); the pause ends and the next pull is due right away.
     */
    suspend fun acceptPartnerSigningKey(
        partnerId: String,
        pendingFingerprint: String,
    )

    /** ADMIN. Lets a discovered [host] whose signing key changed be pinned anew by the next fetch. Not found when no hold exists. */
    suspend fun releaseDiscoveredSigningKeyHold(host: String)

    // ---- V1.9.322 (Fiat wave c, step c2): auction hints. APPENDED at the END. ----

    /** ADMIN. The auction exchange switch, hop limit and counters. */
    suspend fun getAuctionFederationSettings(): AuctionFederationSettingsDto

    /** ADMIN. [hopLimit] outside 1..2 is a bad request (never silently clamped). Switching off withdraws the shared hints; consents stay. */
    suspend fun setAuctionFederationSettings(
        enabled: Boolean,
        hopLimit: Int,
    )

    /** ADMIN. Allows or forbids the exchange of auction hints with ONE direct partner. Unknown id: not found. */
    suspend fun setPartnerAuctionSharing(
        partnerId: String,
        enabled: Boolean,
    )

    // ---- V1.9.345 (translation T4): APPENDED at the END. ----

    /**
     * ADMIN. Allows or forbids the machine translation of the events of ONE direct partner (and of everything reached through it). Switching OFF
     * deletes the cached translations of that partner at once. Unknown id: not found. Switching ON starts nothing by itself.
     */
    suspend fun setPartnerTranslationAllowed(
        partnerId: String,
        allowed: Boolean,
    )
}
