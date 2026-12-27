package network.lapis.cloud.server.webhook

import io.ktor.http.URLProtocol
import io.ktor.http.Url
import network.lapis.cloud.server.federation.SafeFederationTarget
import network.lapis.cloud.server.net.isPubliclyRoutableAddress
import java.net.InetAddress

/** Design-Team decision D6 -- the four (and ONLY four) rejection reasons a caller ever sees. */
internal enum class WebhookUrlRejectionReason { NOT_HTTPS, MALFORMED, NOT_PUBLICLY_ROUTABLE, TOO_LONG }

internal sealed interface WebhookUrlCheck {
    data class Ok(
        val target: SafeFederationTarget,
    ) : WebhookUrlCheck

    data class Rejected(
        val reason: WebhookUrlRejectionReason,
    ) : WebhookUrlCheck
}

/** [checkWebhookUrl]'s length ceiling -- matches `webhook_endpoint.url VARCHAR(2048)`. */
private const val MAX_WEBHOOK_URL_LENGTH = 2048

/**
 * Welle V1.3.2 "Webhooks" (ausgehend) -- SSRF guard for a webhook URL an ADMIN/BOARD member
 * supplies. Checks [raw] and returns the ONE pinned address on success, exactly the same
 * `SafeFederationTarget`/`FederationIpPinningPlugin` mechanism
 * `network.lapis.cloud.server.federation.FederationHttpClient` already established -- see
 * [webhookHttpClient] for the second consumer of that same plugin.
 *
 * **Deliberately NOT `requireSafeFederationUrl`, reused directly**: that function is HTTPS-hard
 * (does not support [allowInsecureHttp]'s dev-only opt-out), throws `IllegalArgumentException`
 * instead of returning a typed result, and -- critically -- ITS EXCEPTION MESSAGE INCLUDES THE
 * RESOLVED HOST/ADDRESS (`"...host resolves to a private/reserved address: ${url.host} -> $addr"`).
 * Design-Team decision D6 requires the OPPOSITE: never leak an IP, hostname, or DNS-resolution
 * detail back to the caller -- only which of the four fixed [WebhookUrlRejectionReason]s applied.
 * Reusing that function here would either require silently swallowing its message (fragile -- a
 * future edit to that message could reintroduce the leak unnoticed) or catching-and-discarding,
 * neither of which is as safe as this function never constructing the leaking string in the first
 * place.
 *
 * **What IS reused**: [isPubliclyRoutableAddress] (the ONE address policy of this server, `net/PublicAddressPolicy.kt`, V1.9.403: shared with
 * the federation and OIDC guard) and [SafeFederationTarget]/`FederationIpPinningPlugin` (via
 * [webhookHttpClient]) -- both pure mechanics with no federation-specific semantics.
 *
 * **Check order**: length -> parse -> scheme -> DNS resolution -> address safety (ALL resolved
 * addresses must be safe, same "a resolver answering with one safe and one unsafe address is
 * itself untrustworthy" reasoning `requireSafeFederationUrl` KDoc gives) -> pin the first.
 *
 * **Address blocklist, widened beyond [network.lapis.cloud.server.federation.requireSafeFederationUrl]'s
 * own list** (S7/S9 in the plan's Stolperfallen list -- an outbound webhook URL is admin-supplied
 * but still worth defending in depth against a compromised/malicious admin account or a copy-paste
 * mistake pointing at internal infrastructure): loopback/link-local (`169.254.169.254` cloud
 * metadata included)/site-local (RFC 1918)/multicast/any-local/IPv6 ULA (`fc00::/7`) as before,
 * PLUS: IPv4-mapped-IPv6 (`::ffff:a.b.c.d`) is unwrapped to its embedded IPv4 address BEFORE the
 * safety check (otherwise `https://[::ffff:127.0.0.1]/x` would bypass every IPv4-specific
 * predicate), CGNAT (`100.64.0.0/10`), the two IANA "Reserved for future protocol assignments /
 * benchmarking / documentation" ranges most likely to appear in internal tooling
 * (`192.0.0.0/24`, `198.18.0.0/15`), the `240.0.0.0/4` reserved range including the
 * `255.255.255.255` broadcast address, and `0.0.0.0/8`. Security-Audit-Fund F4 (Runde 1,
 * 2026-09-02) added four more IPv6-embeds-IPv4 transition/legacy forms, rejected wholesale by
 * prefix rather than unwrapped-and-rechecked (see [isPubliclyRoutable]'s `Inet6Address` branch):
 * IPv4-compatible (`::a.b.c.d`, deprecated but real), 6to4 (`2002::/16`), Teredo (`2001::/32`),
 * and NAT64/DNS64 (`64:ff9b::/96`) -- the last of these matters most on an IPv6-only deployment
 * with DNS64, where a hostname could otherwise carry a private IPv4 target past every
 * `Inet4Address`-specific predicate entirely.
 *
 * Called from `network.lapis.cloud.server.rpc.WebhookService.setWebhookUrl` (before EVERY save,
 * Design-Team decision D6) AND from [WebhookDeliverySender.sendOnce] (before EVERY delivery
 * attempt, poller AND test-event alike) -- the DNS answer for the same hostname can differ between
 * the moment a URL was saved and the moment a delivery actually fires (DNS rebinding across time,
 * not just across one connection).
 */
internal fun checkWebhookUrl(
    raw: String,
    allowInsecureHttp: Boolean,
    /** V1.9.379: DNS seam for tests (a name that resolves inward must be refused). */
    resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
): WebhookUrlCheck {
    if (raw.length > MAX_WEBHOOK_URL_LENGTH) return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.TOO_LONG)

    val url = runCatching { Url(raw) }.getOrElse { return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.MALFORMED) }
    if (url.host.isBlank()) return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.MALFORMED)

    val schemeOk =
        url.protocol == URLProtocol.HTTPS || (allowInsecureHttp && url.protocol == URLProtocol.HTTP)
    if (!schemeOk) return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.NOT_HTTPS)

    val addresses =
        runCatching { resolve(url.host) }.getOrNull()
            ?: return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.NOT_PUBLICLY_ROUTABLE)
    if (addresses.isEmpty()) return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.NOT_PUBLICLY_ROUTABLE)

    val allSafe = addresses.all { isPubliclyRoutableAddress(it) }
    if (!allSafe) return WebhookUrlCheck.Rejected(WebhookUrlRejectionReason.NOT_PUBLICLY_ROUTABLE)

    return WebhookUrlCheck.Ok(SafeFederationTarget(originalHost = url.host, pinnedAddress = addresses[0]))
}
