package tv.own.owntv.providers.playbox

import java.io.IOException
import java.time.LocalDate
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * The active PlayboxTV catalogue, ported from `src/playbox.rs` (`Client::channels`).
 *
 * The CloudFront catalogue is keyed by the shipped app's catalogue API key, not by the account
 * bearer token, so the session's token is required to prove the account is signed in but is never
 * sent to the catalogue origin. Rows are walked page rows first and then the legacy `livetv`/`data`
 * lists, de-duplicated by content id, and exposed as the canonical `pb_<content id>` channel ids.
 *
 * The EPG is explicitly unsupported: `playbox_state` reports that the client's `weekly_epg`
 * response has no reliable programme end time and its `startTime` is display-only, so [guide]
 * returns null (unsupported) rather than inventing timings.
 */
internal class PlayboxTvCatalogSource(
    private val http: CatalogHttp,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.PLAYBOX_TV

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        require(session.provider == provider) { "PlayboxTV catalogue needs a PlayboxTV session" }
        if (session.credentials.value(CREDENTIAL_TOKEN).isNullOrBlank()) {
            throw IOException("PlayboxTV session has no token")
        }
        val request = Request.Builder()
            .url(CATALOGUE_URL)
            .header(API_KEY_HEADER, CATALOGUE_API_KEY)
            .get()
            .build()
        return parseChannels(http.read(request))
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme>? = null

    private companion object {
        fun parseChannels(body: String): List<ProviderChannel> {
            val root = try {
                JSONObject(body)
            } catch (failure: JSONException) {
                throw IOException("PlayboxTV catalogue was not valid JSON", failure)
            }
            val seen = HashSet<String>()
            val channels = mutableListOf<ProviderChannel>()
            val push: (JSONObject) -> Unit = { item ->
                val contentId = (item.opt("id") as? String).orEmpty()
                if (validContentId(contentId) && seen.add(contentId)) {
                    channels += toChannel(contentId, item)
                }
            }

            val rows = root.optJSONObject("page")
                ?.optJSONObject("body")
                ?.optJSONArray("rows")
            if (rows != null) {
                for (rowIndex in 0 until rows.length()) {
                    val items = rows.optJSONObject(rowIndex)?.optJSONArray("items") ?: continue
                    for (itemIndex in 0 until items.length()) {
                        items.optJSONObject(itemIndex)?.let(push)
                    }
                }
            }
            for (legacyKey in LEGACY_KEYS) {
                val items: JSONArray = root.optJSONArray(legacyKey) ?: continue
                for (index in 0 until items.length()) {
                    items.optJSONObject(index)?.let(push)
                }
            }
            return channels
        }

        fun toChannel(contentId: String, item: JSONObject): ProviderChannel {
            val textTitle = (item.opt("text") as? JSONObject)?.opt("title") as? String
            val name = textTitle?.takeIf { it.isNotEmpty() }
                ?: (item.opt("name") as? String).orEmpty()
            val media = item.opt("media") as? JSONObject
            val thumbnail = media?.opt("thumbnail") as? String
            val poster = media?.opt("poster") as? String
            val logo = thumbnail?.takeIf { it.isNotEmpty() }
                ?: poster?.takeIf { it.isNotEmpty() }
            return ProviderChannel(
                id = CHANNEL_PREFIX + contentId,
                name = name,
                logoUrl = logo,
                number = item.optInt("channelNumber", 0).takeIf { it > 0 },
            )
        }

        /** `playbox::valid_content_id`: ids travel in route paths, so keep them URL-safe. */
        fun validContentId(id: String): Boolean =
            id.isNotEmpty() &&
                id.length <= MAX_CONTENT_ID_LENGTH &&
                id.all { character ->
                    character in 'a'..'z' ||
                        character in 'A'..'Z' ||
                        character in '0'..'9' ||
                        character == '-' ||
                        character == '_' ||
                        character == '.'
                }

        const val CATALOGUE_URL =
            "https://da1scxjqfmdtz.cloudfront.net/" +
                "v3/page/livetv2?langs=hi&identifier=1&countryCode=in"
        const val API_KEY_HEADER = "X-API-Key"
        const val CATALOGUE_API_KEY = "26ltmN6aCCcIVAmUDcEm8gYkTSmS9vIaxdJ11P30"
        const val CREDENTIAL_TOKEN = "token"
        const val CHANNEL_PREFIX = "pb_"
        const val MAX_CONTENT_ID_LENGTH = 128

        val LEGACY_KEYS = listOf("livetv", "data")
    }
}
