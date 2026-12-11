package tv.own.owntv.providers.iptvorg

import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * A validated public manifest from the official iptv-org catalogue.
 *
 * [manifestUrl] can carry a query string, and some public broadcasters use one. It is still
 * integration data, not identity, so [toString] never renders it.
 */
internal data class IptvOrgManifest(
    val manifestUrl: HttpUrl,
    val protocol: PlaybackProtocol,
) {
    override fun toString(): String =
        "IptvOrgManifest(protocol=$protocol, manifestUrl=<redacted>)"
}

/**
 * The narrow URL policy of the built-in iptv-org provider.
 *
 * The feed itself is a fixed, hard-coded public document. Every manifest and logo URL comes from
 * that document, so this policy is deliberately conservative: HTTPS only, no embedded credentials,
 * no fragments, no localhost/private/reserved IP literals and no local-only host suffixes. Only
 * `.m3u8` (HLS) and `.mpd` (DASH) manifests are resolved; anything else is skipped rather than
 * probed.
 *
 * Hostnames are not DNS-resolved. Resolving every entry would be a mass probe and would still race
 * DNS rebinding. The catalogue is curated by iptv-org, and the provider never accepts a user URL, so
 * this narrow first version validates the literal address it can see and refuses the clearly local
 * spellings, including decimal/octal/hex-looking IPv4 forms that resolvers may reinterpret and
 * single-label hosts that only resolve through local search domains or hosts files.
 */
internal object IptvOrgUrls {

    /** The official public M3U index published from `iptv-org/iptv` through GitHub Pages. */
    val feedUrl: HttpUrl = "https://iptv-org.github.io/iptv/index.m3u".toHttpUrl()

    val countriesUrl: HttpUrl = "https://iptv-org.github.io/api/channels.json".toHttpUrl()

    private const val SCHEME_HTTPS = "https"
    private const val HLS_SUFFIX = ".m3u8"
    private const val DASH_SUFFIX = ".mpd"
    private val LOCAL_SUFFIXES = listOf("localhost", "local", "internal", "lan", "home.arpa", "localdomain")
    private val HEX_LABEL = Regex("0[xX][0-9a-fA-F]+")

    /** A supported public HLS/DASH manifest, or null when the entry must be skipped. */
    fun manifest(raw: String): IptvOrgManifest? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val url = text.toHttpUrlOrNull() ?: return null
        if (!isPublicHttps(url)) return null
        val path = url.encodedPath.lowercase(Locale.ROOT)
        val protocol = when {
            path.endsWith(HLS_SUFFIX) -> PlaybackProtocol.HLS
            path.endsWith(DASH_SUFFIX) -> PlaybackProtocol.DASH
            else -> return null
        }
        return IptvOrgManifest(url, protocol)
    }

    /** A public HTTPS logo URL, or null so the channel is still kept without an unusable icon. */
    fun logo(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val url = text.toHttpUrlOrNull() ?: return null
        if (!isPublicHttps(url)) return null
        return url.toString()
    }

    private fun isPublicHttps(url: HttpUrl): Boolean {
        if (url.scheme != SCHEME_HTTPS) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (url.fragment != null) return false
        return isPublicHost(url.host)
    }

    private fun isPublicHost(raw: String): Boolean {
        val host = raw.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (host.isEmpty()) return false
        if (LOCAL_SUFFIXES.any { host == it || host.endsWith(".$it") }) return false

        val address = host.removeSurrounding("[", "]")
        if (address.contains(':')) return isPublicIpv6(address)

        val ipv4 = parseIpv4(address)
        if (ipv4 != null) return isPublicIpv4(ipv4)

        // A host whose labels are all decimal/octal/hex numbers is an ambiguous IPv4 spelling
        // (127.1, 2130706433, 0177.0.0.1, 127.0x0.0.1) that some platform resolvers reinterpret.
        // A single-label host is resolved through local search domains, mDNS or hosts files, so it
        // is not a public DNS name either.
        if (isNumericHost(address)) return false
        if (!address.contains('.')) return false
        return true
    }

    private fun isNumericHost(host: String): Boolean =
        host.split('.').all { part ->
            part.isNotEmpty() && (part.all { it.isDigit() } || HEX_LABEL.matches(part))
        }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (index in 0 until 4) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            // Leading zeroes are the octal spelling some resolvers honour. Refuse them.
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[index] = value
        }
        return octets
    }

    private fun isPublicIpv4(ip: IntArray): Boolean {
        val a = ip[0]
        val b = ip[1]
        val c = ip[2]
        if (a == 0 || a == 10 || a == 127 || a >= 224) return false
        if (a == 100 && b in 64..127) return false // carrier-grade NAT
        if (a == 169 && b == 254) return false // link-local and cloud metadata
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 192 && b == 0 && (c == 0 || c == 2)) return false // 192.0.0.0/24 and 192.0.2.0/24
        if (a == 192 && b == 88 && c == 99) return false
        if (a == 198 && (b == 18 || b == 19)) return false
        if (a == 198 && b == 51 && c == 100) return false
        if (a == 203 && b == 0 && c == 113) return false
        return true
    }

    private fun isPublicIpv6(raw: String): Boolean {
        val address = raw.lowercase(Locale.ROOT).removeSurrounding("[", "]")
        if (address.isEmpty() || address.contains('%')) return false
        // ::, ::1 and IPv4-mapped addresses all start with an unspecified prefix.
        if (address.startsWith("::")) return false
        val groups = address.split(':')
        val firstGroup = groups.getOrNull(0)?.toIntOrNull(16) ?: return false
        // Global unicast is 2000::/3. This excludes loopback, ULA (fc00::/7), link-local
        // (fe80::/10) and multicast (ff00::/8) without resolving anything.
        if (firstGroup !in 0x2000..0x3FFF) return false
        val secondGroup = groups.getOrNull(1)?.toIntOrNull(16) ?: 0
        // 6to4 embeds an arbitrary IPv4 address and Teredo tunnels one, so either can carry
        // loopback or link-local space. The documentation prefix is matched as an exact /32,
        // not as a string prefix that would also reject public 2001:db80::/28 addresses.
        if (firstGroup == 0x2002) return false
        if (firstGroup == 0x2001 && (secondGroup == 0x0000 || secondGroup == 0x0DB8)) return false
        return true
    }
}
