package network.lapis.cloud.server.federation

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import network.lapis.cloud.shared.domain.TrustChainReason
import java.net.URLEncoder
import java.util.concurrent.CancellationException

/** Outcome of [TrustAnchorResolver.resolveOneHop] against exactly one candidate anchor. */
internal sealed interface OneHopResolution {
    data class Trusted(
        val anchorEntityUri: String,
    ) : OneHopResolution

    data class NotTrusted(
        val reason: String,
        val code: TrustChainReason = TrustChainReason.UNREACHABLE,
    ) : OneHopResolution
}

/** V1.9.403: the one call [network.lapis.cloud.server.rpc.TrustAnchorService.resolveTrustChain] needs, so that tests use no network. */
internal fun interface OneHopResolver {
    suspend fun resolveOneHop(
        homeServerUri: String,
        anchorEntityUri: String,
    ): OneHopResolution
}

private sealed interface JwtFetch {
    data class Ok(
        val compact: String,
    ) : JwtFetch

    data object NotFound : JwtFetch

    data object Failed : JwtFetch
}

/**
 * The CONSUMING side of V0.8.3 Trust-Anchor-Governance: given a claimed home-server URI and ONE
 * candidate Trust Anchor entity URI, fetches and verifies a one-hop trust chain -- is the home
 * server currently included, with a validly-signed, non-expired Subordinate Statement, in that
 * anchor's pool. See `network.lapis.cloud.shared.domain.TrustAnchorEventType` KDoc "CRITICAL
 * FRAMING" -- this is a purely informational signal, [network.lapis.cloud.server.rpc.TrustAnchorService.resolveTrustChain]
 * (the only call site) never uses it to gate anything.
 *
 * **Two fetches, both SSRF-guarded, network I/O only** -- the actual cryptographic verification
 * (self-signed-bootstrap reasoning, temporal checks, signature checks) lives entirely in
 * [TrustAnchorChainVerification], deliberately split out so it can be tested directly with
 * hand-crafted JWTs and no network egress (this sandbox has no general internet egress, same
 * documented limitation V0.8.1/V0.8.2's own test suites already state for their outbound-fetch
 * happy paths).
 *
 * **Fresh-fetch, never cached**: both the Entity Configuration and the Subordinate Statement are
 * fetched anew on every call -- no in-memory/DB cache. This is what makes signing-key REVOCATION
 * (as opposed to mere pool-member removal) actually effective for this server acting as a Relying
 * Party toward some OTHER anchor too, symmetric with [TrustAnchorStatements]' own publishing-side
 * freshness guarantee.
 *
 * **SSRF-hardening reuse**: every outbound fetch here goes through [requireSafeFederationUrl]/
 * [federationHttpClient]/[readCappedFederationBodyOrNull] UNCHANGED -- both [homeServerUri]-derived
 * and [anchorEntityUri]-derived URLs (and the fetch-endpoint URL the anchor's OWN Entity
 * Configuration names) are attacker/operator-influenced input, exactly the class of input this
 * guard exists for. No new SSRF-guard code is written this wave, per this wave's task requirement.
 */
internal object TrustAnchorResolver : OneHopResolver {
    override suspend fun resolveOneHop(
        homeServerUri: String,
        anchorEntityUri: String,
    ): OneHopResolution {
        val entityConfigUrl = "$anchorEntityUri/.well-known/openid-federation"
        if (runCatching { requireSafeFederationUrl(urlString = entityConfigUrl) }.isFailure) {
            return OneHopResolution.NotTrusted(
                reason = "Anchor entity URI is not a safe fetch target",
                code = TrustChainReason.UNSAFE_ADDRESS,
            )
        }

        val entityConfigCompact =
            (fetchCompactJwt(entityConfigUrl) as? JwtFetch.Ok)?.compact
                ?: return OneHopResolution.NotTrusted(
                    reason = "Could not fetch the anchor's Entity Configuration",
                    code = TrustChainReason.UNREACHABLE,
                )
        val verifiedEntityConfig =
            TrustAnchorChainVerification.verifyEntityConfiguration(compact = entityConfigCompact, expectedAnchorEntityUri = anchorEntityUri)
                ?: return OneHopResolution.NotTrusted(
                    reason = "Anchor's Entity Configuration failed verification",
                    code = failureCode(entityConfigCompact),
                )

        val fetchUrl = "${verifiedEntityConfig.fetchEndpoint}?sub=${URLEncoder.encode(homeServerUri, "UTF-8")}"
        if (runCatching { requireSafeFederationUrl(urlString = fetchUrl) }.isFailure) {
            return OneHopResolution.NotTrusted(
                reason = "Anchor's federation_fetch_endpoint is not a safe fetch target",
                code = TrustChainReason.UNSAFE_ADDRESS,
            )
        }

        val statementCompact =
            when (val statement = fetchCompactJwt(fetchUrl)) {
                is JwtFetch.Ok -> statement.compact
                JwtFetch.NotFound -> return OneHopResolution.NotTrusted(
                    reason = "Anchor does not list this home server",
                    code = TrustChainReason.NOT_LISTED,
                )
                JwtFetch.Failed ->
                    return OneHopResolution.NotTrusted(
                        reason = "Anchor gave no usable Subordinate Statement",
                        code = TrustChainReason.UNREACHABLE,
                    )
            }
        val statementValid =
            TrustAnchorChainVerification.verifySubordinateStatement(
                compact = statementCompact,
                expectedAnchorEntityUri = anchorEntityUri,
                expectedHomeServerUri = homeServerUri,
                jwksJson = verifiedEntityConfig.jwksJson,
            )
        if (!statementValid) {
            return OneHopResolution.NotTrusted(
                reason = "Anchor's Subordinate Statement for this home server failed verification",
                code = failureCode(statementCompact),
            )
        }

        return OneHopResolution.Trusted(anchorEntityUri)
    }

    private fun failureCode(compact: String): TrustChainReason =
        if (TrustAnchorChainVerification.isExpired(compact = compact)) TrustChainReason.EXPIRED else TrustChainReason.INVALID_SIGNATURE

    private suspend fun fetchCompactJwt(url: String): JwtFetch =
        try {
            val target = requireSafeFederationUrl(urlString = url)
            federationHttpClient(target).use { client ->
                val response = client.get(url)
                if (response.status == HttpStatusCode.NotFound) return@use JwtFetch.NotFound
                if (!response.status.isSuccess()) return@use JwtFetch.Failed
                val bytes = response.readCappedFederationBodyOrNull() ?: return@use JwtFetch.Failed
                bytes
                    .toString(Charsets.UTF_8)
                    .trim()
                    .takeIf { it.isNotBlank() }
                    ?.let { JwtFetch.Ok(it) } ?: JwtFetch.Failed
            }
        } catch (cancellation: CancellationException) {
            // The overall time limit of the chain check must end the loop, not count as one unreachable anchor.
            currentCoroutineContext().ensureActive()
            JwtFetch.Failed
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            JwtFetch.Failed
        }
}
