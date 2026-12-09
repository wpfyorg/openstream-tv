package tv.own.owntv.providers.iptvorg

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.Reader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

/** Optional metadata. Its successes and failures never publish or invalidate the catalogue. */
internal class IptvOrgCountries(
    client: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxBytes: Long = 16L * 1024L * 1024L,
) {
    private val document = IptvOrgPublicDocument(client)
    private val gate = Mutex()
    private val cache = MutableStateFlow<Map<String, String>>(emptyMap())
    val countryByTvgId = cache.asStateFlow()
    private var lastAttempt: Long? = null
    private var reuseForMillis = 0L

    suspend fun refresh() = gate.withLock {
        if (lastAttempt?.let { clock() - it in 0 until reuseForMillis } == true) return@withLock
        try {
            cache.value = document.read(IptvOrgUrls.countriesUrl, maxBytes, "iptv-org country metadata read failed") {
                readChannelCountries(it.inputStream().reader(Charsets.UTF_8))
            }
            reuseForMillis = 60 * 60_000L
        } catch (_: IOException) {
            // Reuse the last complete result and back off independently of the M3U.
            reuseForMillis = 30_000L
        }
        lastAttempt = clock()
    }
}

/** The API documents id as the unique channel ID and country as its broadcast-origin code. */
internal fun readChannelCountries(input: Reader): Map<String, String> {
    val countries = HashMap<String, String>()
    JsonReader(input).use { json ->
        json.strictness = Strictness.STRICT
        json.beginArray()
        var rows = 0
        while (json.hasNext()) {
            if (++rows > 100_000) throw IOException("iptv-org country metadata exceeds row limit")
            var id: String? = null
            var country: String? = null
            json.beginObject()
            while (json.hasNext()) {
                when (json.nextName()) {
                    "id" -> id = json.readStringOrSkip()
                    "country" -> country = json.readStringOrSkip()
                    else -> json.skipValue()
                }
            }
            json.endObject()
            if (!id.isNullOrBlank() && country != null && country.length == 2 && country.all { it in 'A'..'Z' }) {
                if (countries.put(id, country) != null) throw IOException("iptv-org country metadata repeats a channel ID")
            }
        }
        json.endArray()
        if (json.peek() != JsonToken.END_DOCUMENT || countries.isEmpty()) {
            throw IOException("iptv-org country metadata is incomplete")
        }
    }
    return countries
}

private fun JsonReader.readStringOrSkip(): String? {
    if (peek() == JsonToken.STRING) return nextString()
    skipValue()
    return null
}

/** Join using the original case-sensitive tvg-id, then expose the existing stable app IDs. */
internal fun iptvOrgChannelsByCountry(
    snapshot: List<IptvOrgCatalogEntry>,
    countryByTvgId: Map<String, String>,
): Map<String, Set<String>> = buildMap<String, MutableSet<String>> {
    for (entry in snapshot) {
        val tvgId = entry.tvgId ?: continue
        val country = countryByTvgId[metadataChannelId(tvgId)] ?: continue
        getOrPut(country) { mutableSetOf() }.add(entry.channel.id)
    }
}

/**
 * The official playlist appends the feed/quality variant after `@` (`00sReplay.us@SD`,
 * `7thHeaven.se@DK`); the API document's `id` is the part before it and never contains `@`. Only
 * that documented suffix is removed — the base id is still matched exactly, never by name, so a
 * channel with no metadata row stays unmatched (and visible under All countries).
 */
internal fun metadataChannelId(tvgId: String): String = tvgId.substringBeforeLast('@')
