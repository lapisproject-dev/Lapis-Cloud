package network.lapis.cloud.server.net

import network.lapis.cloud.server.federation.isIpv6UniqueLocalAddress
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * V1.9.403 -- the ONE address policy of this server for outbound requests to hosts that untrusted or operator input names: webhooks,
 * federation (including OIDC back-channel logout and `keyId` fetches). Moved here unchanged from the webhook guard (Design-Team decision and
 * security audit history: see `webhook.checkWebhookUrl` KDoc "Address blocklist"). `false` for loopback, link-local (cloud metadata),
 * RFC 1918, multicast, any-local, IPv6 ULA, IPv4-mapped forms of those, IPv4-compatible / 6to4 / Teredo / NAT64, `0.0.0.0/8`, CGNAT
 * `100.64.0.0/10` (this includes Tailscale), `192.0.0.0/24`, `198.18.0.0/15` and `240.0.0.0/4`.
 */
internal fun isPubliclyRoutableAddress(addrIn: InetAddress): Boolean {
    val addr = unwrapIpv4MappedOrSelf(addrIn)
    if (addr.isLoopbackAddress ||
        addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress ||
        addr.isMulticastAddress ||
        addr.isAnyLocalAddress ||
        isIpv6UniqueLocalAddress(addr)
    ) {
        return false
    }
    if (addr is Inet6Address) {
        // Security-Audit-Fund F4 (Runde 1, 2026-09-02, MINOR) -- four IPv6-embeds-IPv4 forms this
        // guard did not previously recognize. On an IPv6-only deployment with DNS64, a hostname
        // resolving to one of these can carry a private IPv4 target straight past every
        // Inet4Address-specific predicate below (that branch never runs for an Inet6Address at
        // all). Rejected wholesale by prefix -- same "byte-compare the fixed prefix, no unwrap"
        // style [isIpv6UniqueLocalAddress] already uses -- regardless of whether the embedded IPv4
        // address would itself have been public: an admin-supplied webhook URL has no legitimate
        // reason to use any of these legacy/transition forms.
        val bytes = addr.address
        // IPv4-compatible (RFC 4291 §2.5.5.1, deprecated but still real): ::a.b.c.d -- first 96
        // bits zero. `::`/any-local is already excluded above, so this cannot double-reject it;
        // `::ffff:a.b.c.d` (IPv4-mapped) is unwrapped to an Inet4Address before this function's
        // Inet6Address branch is ever reached (see [unwrapIpv4MappedOrSelf]), so it never appears
        // here either -- this branch only ever matches the genuine IPv4-compatible form.
        if ((0..11).all { bytes[it] == 0.toByte() }) return false
        // 6to4 (RFC 3056): 2002::/16
        if (bytes[0] == 0x20.toByte() && bytes[1] == 0x02.toByte()) return false
        // Teredo (RFC 4380): 2001::/32
        if (bytes[0] == 0x20.toByte() && bytes[1] == 0x01.toByte() && bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()) return false
        // NAT64/DNS64 (RFC 6052 "Well-Known Prefix"): 64:ff9b::/96
        if (bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x64.toByte() &&
            bytes[2] == 0xFF.toByte() &&
            bytes[3] == 0x9B.toByte() &&
            (4..11).all { bytes[it] == 0.toByte() }
        ) {
            return false
        }
    }
    if (addr is Inet4Address) {
        val octets = addr.address.map { it.toInt() and 0xFF }
        val first = octets[0]
        val second = octets[1]
        // 0.0.0.0/8
        if (first == 0) return false
        // 100.64.0.0/10 (CGNAT)
        if (first == 100 && second in 64..127) return false
        // 192.0.0.0/24 (IETF protocol assignments)
        if (first == 192 && second == 0 && octets[2] == 0) return false
        // 198.18.0.0/15 (benchmarking)
        if (first == 198 && (second == 18 || second == 19)) return false
        // 240.0.0.0/4 (reserved, includes 255.255.255.255 broadcast)
        if (first >= 240) return false
    }
    return true
}

/** Unwraps an IPv4-mapped IPv6 address (`::ffff:a.b.c.d`) to its embedded [Inet4Address]. Returns [addr] unchanged for anything else. */
private fun unwrapIpv4MappedOrSelf(addr: InetAddress): InetAddress {
    val bytes = addr.address
    if (bytes.size != 16) return addr
    val isV4Mapped =
        (0..9).all { bytes[it] == 0.toByte() } && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
    if (!isV4Mapped) return addr
    val v4Bytes = bytes.copyOfRange(12, 16)
    return InetAddress.getByAddress(v4Bytes)
}
