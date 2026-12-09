package tv.own.owntv.features.addons

import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.Locale
import java.util.zip.GZIPInputStream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class AddonGuidePreset(val id: String, val name: String, val country: String, val url: HttpUrl, val website: HttpUrl)

internal data class AddonFeedMetadata(
    val channel: String,
    val feed: String,
    val country: String,
    val languages: Set<String>,
    val guide: Map<String, String>,
    val publicLogo: String? = null,
    val categories: Set<AddonLiveTopic> = emptySet(),
)

/**
 * A reviewed publication, not a fuzzy matcher or a list of playable addresses.
 *
 * Schema 2 adds a per-feed canonical category set and a provenance block naming
 * the pinned public source. Everything else is still an exact normalized alias
 * to one public feed edition: no streaming URL, account, playlist or lock-in
 * state can be represented here.
 */
internal class AddonChannelData private constructor(
    val release: Long,
    val presets: List<AddonGuidePreset>,
    private val byAlias: Map<String, AddonFeedMetadata>,
) {
    private val idsByPreset = byAlias.values.toSet().flatMap { it.guide.entries }
        .groupBy({ it.key }, { it.value }).mapValues { it.value.toSet() }
    private val hashesByPreset = idsByPreset.mapValues { guideBindingHash(it.value) }

    fun match(name: String): AddonFeedMetadata? = byAlias[aliasKey(name)]

    /** The importer does not inspect Room, Bridge routes, channel names or programme labels. */
    fun guideIds(preset: String): Set<String> = idsByPreset[preset].orEmpty()
    fun guideHash(preset: String): String? = hashesByPreset[preset]

    companion object {
        /** Ceiling for the downloaded or bundled file and for its decoded JSON text. */
        const val MAX_BYTES = 1024 * 1024
        val empty = AddonChannelData(0, emptyList(), emptyMap())
        private val whitespace = Regex("[\\p{Z}\\s]+")
        private val publicId = Regex("[A-Za-z0-9._+-]{1,120}")
        private val presetId = Regex("[a-z0-9-]{1,48}")
        private val countryCode = Regex("[A-Z]{2}")
        private val languageCode = Regex("[a-z]{3}")
        private val sourceName = "iptv-org/database"
        private val sourceLicense = "Unlicense"
        private val revision = Regex("[0-9a-f]{40}")
        private val sha256 = Regex("[0-9a-f]{64}")
        private val reviewDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

        /**
         * ISO 639-2/B codes are not the app's language vocabulary. A pack that
         * still carries one is rejected instead of publishing a second code set
         * to the Language filter. The generator maps them to ISO 639-3.
         */
        private val bibliographicLanguages = setOf(
            "alb", "arm", "baq", "bur", "chi", "cze", "dut", "fre", "geo", "ger",
            "gre", "ice", "mac", "mao", "may", "per", "rum", "slo", "tib", "wel",
        )

        private fun aliasKey(value: String) =
            whitespace.replace(Normalizer.normalize(value, Normalizer.Form.NFC), " ").trim().lowercase(Locale.ROOT)

        fun parse(text: String): AddonChannelData {
            require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
            val root = AddonJson.objectOf(text)
            val schema = root.getInt("schema")
            require(schema == 1 || schema == 2)
            val release = root.getLong("release").also { require(it > 0) }
            val registryRevision = root.text("registryRevision", 40).also { require(revision.matches(it)) }
            require(reviewDate.matches(root.text("reviewedOn", 10)))
            if (schema >= 2) validateSource(root.getJSONObject("source"), registryRevision)
            val presets = root.getJSONArray("presets").bounded(80).map { entry ->
                AddonGuidePreset(
                    entry.text("id", 48).also { require(presetId.matches(it)) },
                    entry.text("name", 100),
                    entry.text("country", 2).also { require(countryCode.matches(it)) },
                    entry.publicUrl("url"),
                    entry.publicUrl("website"),
                )
            }
            val presetIds = presets.map { it.id }.toSet()
            require(presetIds.size == presets.size && presets.map { it.url }.toSet().size == presets.size)
            val seenFeeds = HashSet<Pair<String, String>>()
            val seenGuideIds = HashSet<Pair<String, String>>()
            val index = HashMap<String, AddonFeedMetadata>()
            root.getJSONArray("channels").bounded(5_000).forEach { entry ->
                val channel = entry.text("channel", 120).also { require(publicId.matches(it)) }
                val feed = entry.text("feed", 120).also { require(publicId.matches(it)) }
                require(seenFeeds.add(channel to feed))
                val guide = entry.optJSONObject("guide")?.let { guide ->
                    guide.keys().asSequence().take(presets.size + 1).associateWith { key ->
                        require(key in presetIds)
                        guide.text(key, 160).also { require(seenGuideIds.add(key to it)) }
                    }
                }.orEmpty()
                val languages = entry.getJSONArray("languages").strings(16, 3).toSet()
                require(languages.all(languageCode::matches) && languages.none { it in bibliographicLanguages || it == "und" })
                val categories = entry.optJSONArray("categories")?.strings(12, 16)?.mapTo(linkedSetOf()) { code ->
                    requireNotNull(AddonLiveTopic.fromCode(code)) { "Unknown canonical category" }
                }.orEmpty()
                val value = AddonFeedMetadata(
                    channel, feed, entry.text("country", 2).also { require(countryCode.matches(it)) }, languages, guide,
                    publicLogo = if (entry.has("logo")) entry.reviewedLogo() else null,
                    categories = categories,
                )
                val aliases = entry.getJSONArray("aliases").strings(24, 200).map(::aliasKey)
                require(aliases.isNotEmpty() && aliases.all { it.isNotEmpty() })
                aliases.forEach { require(index.put(it, value) == null) }
            }
            return AddonChannelData(release, presets, index.toMap())
        }

        /**
         * Read a pack from bytes, accepting the same optional gzip framing its
         * HTTP transport may use. The compressed file and the expanded text are
         * both bounded; inflating never runs past the text ceiling.
         */
        fun parse(bytes: ByteArray): AddonChannelData {
            require(bytes.size <= MAX_BYTES)
            val text = if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                inflate(bytes)
            } else {
                bytes
            }
            require(text.size <= MAX_BYTES)
            return parse(text.toString(Charsets.UTF_8))
        }

        private fun inflate(bytes: ByteArray): ByteArray {
            val sink = ByteArrayOutputStream()
            GZIPInputStream(bytes.inputStream()).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(sink.size() + count <= MAX_BYTES)
                    sink.write(buffer, 0, count)
                }
            }
            return sink.toByteArray()
        }

        private fun validateSource(source: JSONObject, registryRevision: String) {
            require(source.text("name", 40) == sourceName)
            require(source.text("license", 40) == sourceLicense)
            require(source.text("revision", 40) == registryRevision)
            require(sha256.matches(source.text("channelsSha256", 64)))
            require(sha256.matches(source.text("feedsSha256", 64)))
        }

        private fun JSONArray.bounded(max: Int): List<JSONObject> {
            require(length() <= max)
            return List(length(), ::getJSONObject)
        }

        private fun JSONArray.strings(max: Int, length: Int): List<String> {
            require(this.length() <= max)
            return List(this.length()) { i -> (get(i) as? String).checked(length) }
        }

        private fun JSONObject.text(key: String, length: Int): String = (get(key) as? String).checked(length)

        private fun String?.checked(length: Int): String {
            require(this != null && this.length in 1..length && this == trim() && none { it.isISOControl() })
            return this
        }

        // Exact bindings in the public registry may point at stable, credential-free image paths
        // on known distributors' CDN origins. Do not turn arbitrary XMLTV icons into requests, and
        // never add a rehosted or unlicensed binary copy: only the reviewed public references stay.
        private fun JSONObject.reviewedLogo(): String {
            val url = publicUrl("logo")
            val prefix = when (url.host) {
                "jiotvimages.cdn.jio.com" -> "/dare_images/images/"
                "sund-images.sunnxt.com" -> "/"
                "xstreamcp-assets-msp.streamready.in" -> "/assets/LIVETV/LIVECHANNEL/"
                else -> throw IllegalArgumentException("Unapproved channel artwork origin")
            }
            require(url.encodedPath.startsWith(prefix) && url.encodedPath.endsWith(".png", ignoreCase = true))
            return url.toString()
        }

        private fun JSONObject.publicUrl(key: String): HttpUrl {
            val url = text(key, 400).toHttpUrlOrNull()
            require(url != null && url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null && url.host.matches(Regex("[a-z][a-z0-9.-]+\\.[a-z]{2,}")))
            return url
        }
    }
}
