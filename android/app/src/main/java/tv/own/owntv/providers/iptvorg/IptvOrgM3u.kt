package tv.own.owntv.providers.iptvorg

import java.security.MessageDigest
import java.util.Locale
import tv.own.owntv.providers.catalog.ProviderChannel

/**
 * Streaming parser for the official iptv-org M3U index.
 *
 * An `#EXTINF` block is one channel; a following non-comment line is its manifest. Attributes are
 * read from the extended line, `#EXTGRP` supplies a group when `group-title` is absent, and every
 * other directive (`#EXTVLCOPT`, `#KODIPROP`, comments) is ignored. Per-entry `http-user-agent` and
 * `http-referrer` hints are deliberately not forwarded; the public manifest URL is the only request
 * input this version adds. A block whose URL is malformed, non-HTTPS, private/local or not
 * `.m3u8`/`.mpd` is skipped without probing it.
 *
 * Identity is stable and deliberately not the display name:
 * - an entry with `tvg-id` is keyed by that id, so alternate feeds of the same channel collapse and
 *   the first supported URL in feed order wins deterministically;
 * - an entry without `tvg-id` is keyed by its normalized name and full group, so two unrelated
 *   same-name channels in different groups are both retained.
 *
 * The public channel id is a hash of that key. It contains no URL, account or stream material and
 * stays the same across refreshes. The parser itself is pure and line-driven; [IptvOrgFeed] applies
 * the byte, line and channel ceilings while reading the network response.
 */
internal object IptvOrgM3u {

    fun parse(
        lines: Sequence<String>,
        limits: IptvOrgLimits = IptvOrgLimits(),
    ): List<IptvOrgCatalogEntry> {
        val byKey = LinkedHashMap<String, IptvOrgCatalogEntry>()
        var pending: Pending? = null
        var headerSeen = false
        var lineNumber = 0

        for (raw in lines) {
            lineNumber++
            if (lineNumber > limits.maxLines) {
                throw IllegalArgumentException("iptv-org: feed has too many lines")
            }
            var line = raw.trim()
            if (lineNumber == 1) line = line.removePrefix("\uFEFF")
            if (!headerSeen) {
                if (line.isEmpty()) continue
                if (!line.startsWith("#EXTM3U", ignoreCase = true)) {
                    throw IllegalArgumentException("iptv-org: feed is not an M3U document")
                }
                headerSeen = true
                continue
            }
            if (line.isEmpty()) continue

            if (!line.startsWith("#")) {
                val current = pending ?: continue
                pending = null
                add(current, line, byKey)
                // The public index is comfortably below the ceiling. Exceeding it is a malformed
                // or unexpectedly large feed, not a reason to publish a truncated snapshot.
                if (byKey.size > limits.maxChannels) {
                    throw IllegalArgumentException("iptv-org: feed has too many channels")
                }
                continue
            }

            when {
                line.regionMatches(0, "#EXTINF:", 0, "#EXTINF:".length, ignoreCase = true) -> {
                    pending = parseExtInf(line)
                }
                line.regionMatches(0, "#EXTGRP:", 0, "#EXTGRP:".length, ignoreCase = true) -> {
                    val group = line.substring("#EXTGRP:".length).trim()
                    val current = pending
                    if (current != null && current.group.isNullOrEmpty() && group.isNotEmpty()) {
                        pending = current.copy(group = group)
                    }
                }
                // Comments, VLC options and Kodi properties do not change the entry this version
                // exposes. In particular the advertised x-tvg-url is not claimed as EPG support.
                else -> Unit
            }
        }

        if (!headerSeen) throw IllegalArgumentException("iptv-org: feed is empty")
        // A truncated feed that stops after an #EXTINF block must not be published as a complete
        // snapshot: Room would delete the channels whose URL never arrived.
        if (pending != null) throw IllegalArgumentException("iptv-org: feed ends before a channel URL")
        return byKey.values.toList()
    }

    private fun add(
        pending: Pending,
        rawUrl: String,
        byKey: MutableMap<String, IptvOrgCatalogEntry>,
    ) {
        val manifest = IptvOrgUrls.manifest(rawUrl) ?: return
        val key = identityKey(pending)
        if (byKey.containsKey(key)) {
            // A later entry for the same logical channel is an alternate URL. The first supported
            // URL in the official feed order wins, so refreshes do not churn the resolved stream.
            return
        }
        val channel = ProviderChannel(
            id = channelId(key),
            name = pending.name,
            category = primaryCategory(pending.group),
            logoUrl = IptvOrgUrls.logo(pending.logo),
            // The feed advertises XMLTV metadata, but this build does not parse it or map it to
            // these channels. Null means "no guide support", never an empty guide claim.
            guideId = null,
            number = null,
        )
        byKey[key] = IptvOrgCatalogEntry(
            channel = channel,
            manifestUrl = manifest.manifestUrl,
            protocol = manifest.protocol,
            tvgId = pending.tvgId,
        )
    }

    private fun parseExtInf(line: String): Pending? {
        val body = line.substring("#EXTINF:".length).trimStart()
        val comma = firstUnquotedComma(body)
        if (comma < 0) return null
        val attributes = attributes(body.substring(0, comma))
        val title = body.substring(comma + 1).trim()
        val tvgName = attributes["tvg-name"]?.trim().orEmpty()
        val name = title.ifEmpty { tvgName }
        if (name.isBlank()) return null
        return Pending(
            tvgId = attributes["tvg-id"]?.trim()?.takeIf { it.isNotEmpty() },
            name = name,
            group = attributes["group-title"]?.trim()?.takeIf { it.isNotEmpty() },
            logo = attributes["tvg-logo"],
        )
    }

    private fun firstUnquotedComma(text: String): Int {
        var quoted = false
        var index = 0
        while (index < text.length) {
            val character = text[index]
            if (quoted && character == '\\' && index + 1 < text.length) {
                index += 2
                continue
            }
            when (character) {
                '"' -> quoted = !quoted
                ',' -> if (!quoted) return index
            }
            index++
        }
        return -1
    }

    /**
     * Reads `key=value` and `key="quoted value"` pairs. The official feed uses quoted values; the
     * unquoted branch keeps parsing tolerant without ever trusting a value as a URL.
     */
    private fun attributes(text: String): Map<String, String> {
        val result = HashMap<String, String>()
        var index = 0
        while (index < text.length) {
            while (index < text.length && text[index].isWhitespace()) index++
            val keyStart = index
            while (index < text.length && text[index] != '=' && !text[index].isWhitespace()) index++
            if (index >= text.length || text[index] != '=') {
                // The leading EXTINF duration (`-1`, `0`, `12.5`) is not a key=value pair.
                // Skip it (and any other non-attribute token) instead of dropping the rest.
                while (index < text.length && !text[index].isWhitespace()) index++
                continue
            }
            val key = text.substring(keyStart, index).lowercase(Locale.ROOT)
            index++
            while (index < text.length && text[index].isWhitespace()) index++
            if (index < text.length && text[index] == '"') {
                index++
                val value = StringBuilder()
                while (index < text.length) {
                    val character = text[index]
                    if (character == '\\' && index + 1 < text.length) {
                        value.append(text[index + 1])
                        index += 2
                        continue
                    }
                    if (character == '"') {
                        index++
                        break
                    }
                    value.append(character)
                    index++
                }
                result[key] = value.toString()
            } else {
                val valueStart = index
                while (index < text.length && !text[index].isWhitespace()) index++
                result[key] = text.substring(valueStart, index)
            }
        }
        return result
    }

    private fun identityKey(pending: Pending): String =
        pending.tvgId?.let { "id:${normalize(it)}" }
            ?: "name:${normalize(pending.name)}|group:${normalize(pending.group.orEmpty())}"

    private fun primaryCategory(group: String?): String? =
        group?.split(';')
            ?.asSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.isNotEmpty() }

    private fun normalize(value: String): String =
        WHITESPACE.replace(value.trim().lowercase(Locale.ROOT), " ")

    private fun channelId(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        val hex = CharArray(ID_HASH_CHARS)
        for (index in 0 until ID_HASH_CHARS) {
            val byte = digest[index / 2].toInt()
            val nibble = if (index % 2 == 0) {
                (byte shr 4) and 0x0F
            } else {
                byte and 0x0F
            }
            hex[index] = HEX_DIGITS[nibble]
        }
        return CHANNEL_PREFIX + String(hex)
    }

    /** True for an id this parser minted: the stable prefix followed by its SHA-256 hex. */
    internal fun isChannelId(value: String): Boolean {
        if (!value.startsWith(CHANNEL_PREFIX)) return false
        val hex = value.substring(CHANNEL_PREFIX.length)
        return hex.length == ID_HASH_CHARS && hex.all { it in HEX_DIGITS }
    }

    private data class Pending(
        val tvgId: String?,
        val name: String,
        val group: String?,
        val logo: String?,
    )

    private const val CHANNEL_PREFIX = "iptvorg_"
    private const val ID_HASH_CHARS = 32
    private const val HEX_DIGITS = "0123456789abcdef"
    private val WHITESPACE = Regex("\\s+")
}
