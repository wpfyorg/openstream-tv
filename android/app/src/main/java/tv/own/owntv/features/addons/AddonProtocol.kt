package tv.own.owntv.features.addons

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The Stremio add-on protocol as far as OpenStream TV consumes it: the manifest, catalog pages,
 * item metadata and stream choices. This file is deliberately free of Android and network code so
 * the wire shape can be exercised offline against synthetic fixtures.
 *
 * Every string and array read here is bounded. Add-ons are user-supplied, so a response is data to
 * validate, never something trusted to be small or well-formed. A rejected value becomes an
 * [AddonException] whose message is one fixed failure name: no response text, URL, header or token
 * is ever carried into an error, a log or the UI.
 */
internal object AddonLimits {
    const val MAX_MANIFEST_BYTES = 256L * 1024L
    const val MAX_RESPONSE_BYTES = 2L * 1024L * 1024L
    const val MAX_ADDONS = 20
    const val MAX_CATALOG_ITEMS = 200
    const val MAX_CATALOG_RESPONSE_ITEMS = 5_000
    const val MAX_CONTENT_ID = 1_024
    /**
     * Item ids of the documented Bridge id family (`cnc:` + base64url, never decoded here) run
     * far longer than ordinary content ids — observed 1,060–3,660 characters. The family gets its
     * own bounded ceiling; every other id keeps the protocol ceiling above. The constructed
     * request route still obeys [MAX_URL], so a long id never widens any HTTP ceiling.
     */
    const val MAX_CONTENT_ID_BRIDGE = 3_840
    /** The Bridge reference encoder's documented id family prefix; ids are opaque beyond this. */
    const val BRIDGE_ID_PREFIX = "cnc:"
    const val MAX_STREAMS = 100
    const val MAX_VIDEOS = 300
    const val MAX_CATALOGS = 50
    const val MAX_RESOURCES = 20
    const val MAX_TYPES = 20
    const val MAX_EXTRAS = 10
    const val MAX_EXTRA_OPTIONS = 50
    const val MAX_STRING = 2_000
    const val MAX_DESCRIPTION = 8_000
    const val MAX_URL = 4_096
    const val MAX_SKIP = 100_000
    const val PAGE_SIZE = 100
    const val MAX_LOADED_ITEMS = 1_000
    const val MAX_JSON_DEPTH = 32

    /** Stored manifest snapshots are small: a normal manifest is a few kilobytes. */
    const val MAX_STORED_ENTRIES_BYTES = 512L * 1024L
}

/** Why an add-on request or its response was refused. The name is the only text ever exposed. */
internal enum class AddonFailure {
    INVALID_URL,
    INVALID_MANIFEST,
    INVALID_DATA,
    NETWORK,
    TOO_LARGE,
    NOT_SUPPORTED,
    LIMIT,
    STORAGE,
    /** The source refused the request (HTTP 401/403). Opaque: no realm, header or body is kept. */
    AUTHORIZATION,
}

internal class AddonException(val failure: AddonFailure) : Exception(failure.name)

/** A resource declaration in a manifest: either the short string form or the typed object form. */
internal data class AddonResource(
    val name: String,
    val types: List<String>,
    val idPrefixes: List<String>,
) {
    fun matches(type: String, id: String): Boolean =
        (types.isEmpty() || type in types) &&
            (idPrefixes.isEmpty() || idPrefixes.any { id.startsWith(it) })
}

/** One advertised catalog, including the extra properties it accepts (`search`, `skip`, ...). */
internal data class AddonCatalog(
    val type: String,
    val id: String,
    val name: String,
    val extras: List<AddonExtra>,
) {
    val supportsSearch: Boolean get() = extras.any { it.name == "search" }
    val supportsSkip: Boolean get() = extras.any { it.name == "skip" }
    val requiresSearch: Boolean get() = extras.any { it.name == "search" && it.isRequired }
    val requiresSkip: Boolean get() = extras.any { it.name == "skip" && it.isRequired }
    val genres: List<String> get() = extras.firstOrNull { it.name == "genre" }?.options.orEmpty().distinct()
    val requiresGenre: Boolean get() = extras.any { it.name == "genre" && it.isRequired }

    /** Unknown required filters, or genres without advertised choices, cannot be supplied. */
    val unsupportedRequiredExtra: String?
        get() = extras.firstOrNull {
            it.isRequired && when (it.name) {
                "search", "skip" -> false
                "genre" -> genres.isEmpty()
                else -> true
            }
        }?.name
}

internal data class AddonExtra(
    val name: String,
    val isRequired: Boolean,
    val options: List<String>,
)

internal data class AddonBehaviorHints(
    val adult: Boolean = false,
    val p2p: Boolean = false,
    val configurable: Boolean = false,
    val configurationRequired: Boolean = false,
    val isLive: Boolean = false,
    val hasScheduledVideos: Boolean = false,
    val defaultVideoId: String? = null,
)

internal data class AddonManifest(
    val id: String,
    val version: String,
    val name: String,
    val description: String?,
    val types: List<String>,
    val resources: List<AddonResource>,
    val catalogs: List<AddonCatalog>,
    val logo: String?,
    val background: String?,
    val behaviorHints: AddonBehaviorHints,
) {
    /** The declared resource that may serve [type]/[id], or null when the manifest does not allow it. */
    fun resourceFor(name: String, type: String, id: String): AddonResource? =
        resources.firstOrNull { it.name == name && it.matches(type, id) }
}

internal data class AddonMetaPreview(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val posterShape: String?,
    val releaseInfo: String?,
    val description: String?,
    val genres: List<String>,
    val logo: String? = null,
)

internal data class AddonVideo(
    val id: String,
    val title: String,
    val season: Int?,
    val episode: Int?,
    val released: String?,
    val thumbnail: String?,
    val overview: String?,
    val runtime: String?,
    val available: Boolean,
    val startTime: String?,
    val endTime: String?,
)

internal data class AddonMeta(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val background: String?,
    val logo: String?,
    val description: String?,
    val releaseInfo: String?,
    val runtime: String?,
    val genres: List<String>,
    val videos: List<AddonVideo>,
    val behaviorHints: AddonBehaviorHints,
)

/** Why a stream choice cannot be played in this app. */
internal enum class AddonUnsupported {
    TORRENT,
    YOUTUBE,
    EXTERNAL,
    USENET,
    HEADERS,
    INVALID_URL,
    OTHER,
}

/**
 * One stream choice. A playable [url] is always a validated http(s) URL without user info. Stream
 * URLs routinely carry short-lived signatures, so [toString] never renders one.
 */
internal data class AddonStream(
    val name: String?,
    val title: String?,
    val description: String?,
    val url: HttpUrl?,
    val unsupported: AddonUnsupported?,
    val filename: String?,
    val videoSize: Long?,
    val mediaHeaders: AddonMediaHeaders = AddonMediaHeaders.empty,
) {
    val playable: Boolean get() = url != null && unsupported == null

    override fun toString(): String =
        "AddonStream(playable=$playable, unsupported=$unsupported, url=<redacted>)"
}

/** Non-credential playback metadata scoped to the original HTTPS media origin. */
internal class AddonMediaHeaders private constructor(
    private val origin: HttpUrl?,
    val userAgent: String?,
    val referer: HttpUrl?,
) {
    fun appliesTo(url: HttpUrl): Boolean = origin != null && url.scheme == origin.scheme &&
        url.host == origin.host && url.port == origin.port

    override fun toString(): String = "AddonMediaHeaders(<redacted>)"

    companion object {
        val empty = AddonMediaHeaders(null, null, null)

        /** Null means the supplied override cannot be used safely. Do not send a partial set. */
        fun parse(value: Any?, mediaUrl: HttpUrl?): AddonMediaHeaders? {
            if (value == null || value == JSONObject.NULL) return empty
            val proxy = value as? JSONObject ?: return null
            if (proxy.keys().asSequence().any { it != "request" && it != "response" }) return null
            val response = proxy.opt("response")
            if (response != null && response != JSONObject.NULL &&
                (response !is JSONObject || response.length() != 0)
            ) return null
            val requestValue = proxy.opt("request")
            if (requestValue == null || requestValue == JSONObject.NULL) return empty
            val request = requestValue as? JSONObject ?: return null
            if (request.length() == 0) return empty
            if (request.length() > 2 || mediaUrl?.isHttps != true) return null

            var agent: String? = null
            var referer: HttpUrl? = null
            for (name in request.keys()) {
                val raw = request.opt(name) as? String ?: return null
                if (raw.length !in 1..512 || raw.any { it !in ' '..'~' } || raw.isBlank()) return null
                when (name.lowercase(java.util.Locale.ROOT)) {
                    "user-agent" -> {
                        if (agent != null) return null
                        agent = raw.trim()
                    }
                    "referer" -> {
                        if (referer != null) return null
                        val root = raw.toHttpUrlOrNull() ?: return null
                        if (!root.isHttps || root.username.isNotEmpty() || root.password.isNotEmpty() ||
                            root.encodedPath != "/" || root.query != null || root.fragment != null
                        ) return null
                        referer = root
                    }
                    else -> return null
                }
            }
            val origin = mediaUrl.newBuilder().encodedPath("/").query(null).fragment(null).build()
            return AddonMediaHeaders(origin, agent, referer)
        }
    }
}

/** A validated add-on manifest URL plus the manifest snapshot last fetched for it. */
internal data class AddonEntry(
    val url: String,
    val manifest: AddonManifest,
    val addedAtEpochMillis: Long,
) {
    override fun toString(): String = "AddonEntry(id=${manifest.id}, url=<redacted>)"
}

/** URL handling for the HTTP transport: opaque base path segments are preserved, credentials are not. */
internal object AddonUrls {

    /**
     * A manifest URL must be absolute http(s), carry no user info or fragment, and name a
     * `manifest.json` file. Its parent path is the transport base — however many opaque segments
     * the add-on uses — and only that base is reused for resource requests.
     */
    fun validateManifest(raw: String): HttpUrl {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > AddonLimits.MAX_URL) throw AddonException(AddonFailure.INVALID_URL)
        val url = trimmed.toHttpUrlOrNull() ?: throw AddonException(AddonFailure.INVALID_URL)
        if (url.scheme != "http" && url.scheme != "https") throw AddonException(AddonFailure.INVALID_URL)
        if (url.host.isBlank() || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw AddonException(AddonFailure.INVALID_URL)
        }
        if (url.fragment != null) throw AddonException(AddonFailure.INVALID_URL)
        if (url.encodedPathSegments.lastOrNull() != "manifest.json") {
            throw AddonException(AddonFailure.INVALID_URL)
        }
        // The raw string can be shorter than the canonical URL (spaces, non-ASCII path segments).
        // The canonical form is what is fetched and stored, so it must obey the same ceiling.
        if (url.toString().length > AddonLimits.MAX_URL) throw AddonException(AddonFailure.INVALID_URL)
        return url
    }

    /** The transport base: the manifest URL without its final `manifest.json` segment or query. */
    fun baseOf(manifest: HttpUrl): HttpUrl {
        val path = manifest.encodedPath
        val parent = path.substring(0, path.lastIndexOf('/') + 1)
        return manifest.newBuilder()
            .query(null)
            .fragment(null)
            // Keep the parent path byte-for-byte, including empty segments in `/setup//...`.
            .encodedPath(parent)
            .build()
    }

    /**
     * `/{resource}/{type}/{id}.json`, or `/{resource}/{type}/{id}/{extraArgs}.json`. The id is one
     * encoded path segment, so an add-on id containing `/`, `?` or `#` cannot escape the resource
     * path. Extra values are encoded once, then inserted as an already-encoded segment.
     */
    fun resource(
        manifest: HttpUrl,
        resource: String,
        type: String,
        id: String,
        extras: Map<String, String> = emptyMap(),
    ): HttpUrl {
        if (type == "." || type == ".." || id == "." || id == "..") {
            throw AddonException(AddonFailure.INVALID_DATA)
        }
        val builder = baseOf(manifest).newBuilder()
            .addPathSegment(resource)
            .addPathSegment(type)
        if (extras.isEmpty()) {
            builder.addPathSegment("$id.json")
        } else {
            builder.addPathSegment(id)
            val encoded = extras.entries.joinToString("&") { (key, value) ->
                encodeSegment(key) + "=" + encodeSegment(value)
            }
            builder.addEncodedPathSegment("$encoded.json")
        }
        return builder.build().also {
            if (it.toString().length > AddonLimits.MAX_URL) throw AddonException(AddonFailure.INVALID_DATA)
        }
    }

    /** A media choice is playable only as a direct http(s) URL with no embedded credentials. */
    fun validateStream(raw: String): HttpUrl? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > AddonLimits.MAX_URL) return null
        val url = trimmed.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" && url.scheme != "https") return null
        if (url.host.isBlank() || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.toString().length > AddonLimits.MAX_URL) return null
        return url
    }

    /** Combine advertised filters; a genre must exactly match one of this catalog's choices. */
    fun catalogExtras(catalog: AddonCatalog, search: String?, skip: Int?, genre: String? = null): Map<String, String> {
        val extras = LinkedHashMap<String, String>()
        if (genre != null) {
            if (genre !in catalog.genres) throw AddonException(AddonFailure.NOT_SUPPORTED)
            extras["genre"] = genre
        }
        if (catalog.supportsSearch && !search.isNullOrBlank()) extras["search"] = search
        if (skip != null && !catalog.supportsSkip) throw AddonException(AddonFailure.NOT_SUPPORTED)
        if (catalog.supportsSkip && (catalog.requiresSkip || skip != null)) {
            val offset = skip ?: 0
            if (offset !in 0..AddonLimits.MAX_SKIP) throw AddonException(AddonFailure.LIMIT)
            val steps = skipOptions(catalog)
            val advertised = steps.firstOrNull { skipStep(it) == offset.toLong() }
            if (skip != null && steps.isNotEmpty() && advertised == null) {
                throw AddonException(AddonFailure.NOT_SUPPORTED)
            }
            // An implicit required first page starts at zero. Preserve the wire spelling of
            // advertised offsets rather than substituting a normalized number.
            extras["skip"] = advertised ?: offset.toString()
        }
        return extras
    }

    /** Follow advertised steps, or advance by the unfiltered upstream page length. */
    fun nextOffset(currentOffset: Int, returnedItems: Int, catalog: AddonCatalog): Int? {
        require(currentOffset >= 0 && returnedItems >= 0)
        if (returnedItems == 0) return null
        if (!catalog.supportsSkip) throw AddonException(AddonFailure.NOT_SUPPORTED)
        val steps = skipOptions(catalog)
        val next = if (steps.isEmpty()) {
            currentOffset.toLong() + returnedItems
        } else {
            val parsed = steps.mapNotNull(::skipStep)
            if (parsed.isEmpty()) throw AddonException(AddonFailure.NOT_SUPPORTED)
            parsed.filter { it > currentOffset }.minOrNull() ?: return null
        }
        if (next > AddonLimits.MAX_SKIP) throw AddonException(AddonFailure.LIMIT)
        return next.toInt()
    }

    private fun skipOptions(catalog: AddonCatalog): List<String> =
        catalog.extras.firstOrNull { it.name == "skip" }?.options.orEmpty()

    private fun skipStep(value: String): Long? = value
        .takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }
        ?.let { it.toLongOrNull() ?: Long.MAX_VALUE }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
}

/** Parses the protocol's JSON. All reads are bounded and every rejection is a fixed failure. */
internal object AddonJson {

    fun parseManifest(text: String): AddonManifest = guarded {
        val root = objectOf(text)
        val types = strings(root.optJSONArray("types"), AddonLimits.MAX_TYPES, maxLength = 64)
        val idPrefixes = strings(root.optJSONArray("idPrefixes"), AddonLimits.MAX_TYPES, maxLength = 200, preserveWhitespace = true)
        val resources = resources(root.optJSONArray("resources"), types, idPrefixes)
        if (resources.isEmpty()) throw AddonException(AddonFailure.INVALID_MANIFEST)
        AddonManifest(
            id = requiredOpaque(root, "id", 200),
            version = required(root, "version", 64),
            name = required(root, "name", 200),
            description = optional(root, "description", AddonLimits.MAX_DESCRIPTION),
            types = types,
            resources = resources,
            catalogs = catalogs(root.optJSONArray("catalogs")),
            logo = optionalUrl(root, "logo"),
            background = optionalUrl(root, "background"),
            behaviorHints = behaviorHints(root.optJSONObject("behaviorHints"), manifestLevel = true),
        )
    }

    fun parseCatalog(
        text: String,
        requestedType: String? = null,
        maxItems: Int = AddonLimits.MAX_CATALOG_ITEMS,
    ): List<AddonMetaPreview> = guarded {
        val limit = maxItems.coerceAtMost(AddonLimits.MAX_CATALOG_RESPONSE_ITEMS)
        validateJsonDepth(text, maxMetas = limit)
        val root = objectOfValidated(text)
        val array = root.optJSONArray("metas") ?: throw AddonException(AddonFailure.INVALID_DATA)
        boundedArray(array, limit)
        val items = ArrayList<AddonMetaPreview>(array.length())
        for (index in 0 until array.length()) {
            val node = array.getJSONObject(index)
            val id = requiredContentId(node)
            items += AddonMetaPreview(
                id = id,
                type = optional(node, "type", 64) ?: requestedType ?: throw AddonException(AddonFailure.INVALID_DATA),
                name = optional(node, "name", 200) ?: fallbackContentLabel(id, 200),
                poster = optionalUrl(node, "poster"),
                posterShape = optional(node, "posterShape", 32),
                releaseInfo = optional(node, "releaseInfo", 120),
                description = optional(node, "description", AddonLimits.MAX_DESCRIPTION),
                genres = strings(node.optJSONArray("genres"), AddonLimits.MAX_TYPES, maxLength = 80),
                logo = optionalUrl(node, "logo"),
            )
        }
        items
    }

    fun parseMeta(text: String, requestedType: String? = null): AddonMeta = guarded {
        val root = objectOf(text)
        val node = root.optJSONObject("meta") ?: root.optJSONArray("meta")?.firstObjectOrNull()
            ?: throw AddonException(AddonFailure.INVALID_DATA)
        val id = requiredContentId(node)
        AddonMeta(
            id = id,
            type = optional(node, "type", 64) ?: requestedType
                ?: throw AddonException(AddonFailure.INVALID_DATA),
            name = optional(node, "name", 200) ?: fallbackContentLabel(id, 200),
            poster = optionalUrl(node, "poster"),
            background = optionalUrl(node, "background"),
            logo = optionalUrl(node, "logo"),
            description = optional(node, "description", AddonLimits.MAX_DESCRIPTION),
            releaseInfo = optional(node, "releaseInfo", 120),
            runtime = optional(node, "runtime", 120),
            genres = strings(node.optJSONArray("genres"), AddonLimits.MAX_TYPES, maxLength = 80),
            videos = videos(node.optJSONArray("videos")),
            behaviorHints = behaviorHints(node.optJSONObject("behaviorHints"), manifestLevel = false),
        )
    }

    fun parseStreams(text: String): List<AddonStream> = guarded {
        val root = objectOf(text)
        val array = root.optJSONArray("streams") ?: throw AddonException(AddonFailure.INVALID_DATA)
        // A long stream list is truncated rather than rejected: one extra choice must not make the
        // item unplayable. The HTTP response ceiling still bounds the whole payload.
        val streams = ArrayList<AddonStream>(minOf(array.length(), AddonLimits.MAX_STREAMS))
        for (index in 0 until minOf(array.length(), AddonLimits.MAX_STREAMS)) {
            val node = array.optJSONObject(index) ?: throw AddonException(AddonFailure.INVALID_DATA)
            streams += stream(node)
        }
        streams
    }

    /** Encode a library snapshot. Unknown fields are dropped; the URL is stored only inside the cipher. */
    fun encodeEntries(entries: List<AddonEntry>): String {
        if (entries.size > AddonLimits.MAX_ADDONS) throw AddonException(AddonFailure.TOO_LARGE)
        if (entries.mapTo(HashSet()) { it.manifest.id }.size != entries.size) {
            throw AddonException(AddonFailure.INVALID_DATA)
        }
        val root = JSONObject().put("version", 1)
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("url", entry.url)
                    .put("addedAt", entry.addedAtEpochMillis)
                    .put("manifest", encodeManifest(entry.manifest)),
            )
        }
        root.put("addons", array)
        return root.toString().also {
            if (it.toByteArray(StandardCharsets.UTF_8).size > AddonLimits.MAX_STORED_ENTRIES_BYTES) {
                throw AddonException(AddonFailure.TOO_LARGE)
            }
        }
    }

    fun decodeEntries(text: String): List<AddonEntry> = guarded {
        if (text.toByteArray(StandardCharsets.UTF_8).size > AddonLimits.MAX_STORED_ENTRIES_BYTES) {
            throw AddonException(AddonFailure.TOO_LARGE)
        }
        val root = objectOf(text)
        if (root.optInt("version", -1) != 1) throw AddonException(AddonFailure.INVALID_DATA)
        val array = root.optJSONArray("addons") ?: throw AddonException(AddonFailure.INVALID_DATA)
        boundedArray(array, AddonLimits.MAX_ADDONS)
        val entries = ArrayList<AddonEntry>(array.length())
        val seen = HashSet<String>()
        for (index in 0 until array.length()) {
            val node = array.getJSONObject(index)
            val url = required(node, "url", AddonLimits.MAX_URL)
            AddonUrls.validateManifest(url)
            val manifestNode = node.optJSONObject("manifest") ?: throw AddonException(AddonFailure.INVALID_DATA)
            val manifest = decodeManifest(manifestNode)
            if (!seen.add(manifest.id)) throw AddonException(AddonFailure.INVALID_DATA)
            entries += AddonEntry(url = url, manifest = manifest, addedAtEpochMillis = node.optLong("addedAt", 0L))
        }
        entries
    }

    private fun encodeManifest(manifest: AddonManifest): JSONObject = JSONObject()
        .put("id", manifest.id)
        .put("version", manifest.version)
        .put("name", manifest.name)
        .put("description", manifest.description ?: JSONObject.NULL)
        .put("types", JSONArray(manifest.types))
        .put(
            "resources",
            JSONArray().apply {
                manifest.resources.forEach { resource ->
                    put(
                        JSONObject()
                            .put("name", resource.name)
                            .put("types", JSONArray(resource.types))
                            .put("idPrefixes", JSONArray(resource.idPrefixes)),
                    )
                }
            },
        )
        .put(
            "catalogs",
            JSONArray().apply {
                manifest.catalogs.forEach { catalog ->
                    put(
                        JSONObject()
                            .put("type", catalog.type)
                            .put("id", catalog.id)
                            .put("name", catalog.name)
                            .put(
                                "extras",
                                JSONArray().apply {
                                    catalog.extras.forEach { extra ->
                                        put(
                                            JSONObject()
                                                .put("name", extra.name)
                                                .put("isRequired", extra.isRequired)
                                                .put("options", JSONArray(extra.options)),
                                        )
                                    }
                                },
                            ),
                    )
                }
            },
        )
        .put("logo", manifest.logo ?: JSONObject.NULL)
        .put("background", manifest.background ?: JSONObject.NULL)
        .put("behaviorHints", encodeBehaviorHints(manifest.behaviorHints))

    private fun decodeManifest(node: JSONObject): AddonManifest {
        val types = strings(node.optJSONArray("types"), AddonLimits.MAX_TYPES, maxLength = 64)
        val resourcesArray = node.optJSONArray("resources") ?: throw AddonException(AddonFailure.INVALID_DATA)
        boundedArray(resourcesArray, AddonLimits.MAX_RESOURCES)
        val resources = ArrayList<AddonResource>(resourcesArray.length())
        for (index in 0 until resourcesArray.length()) {
            val resource = resourcesArray.optJSONObject(index) ?: throw AddonException(AddonFailure.INVALID_DATA)
            resources += AddonResource(
                name = required(resource, "name", 64),
                types = strings(resource.optJSONArray("types"), AddonLimits.MAX_TYPES, maxLength = 64),
                idPrefixes = strings(resource.optJSONArray("idPrefixes"), AddonLimits.MAX_TYPES, maxLength = 200, preserveWhitespace = true),
            )
        }
        if (resources.isEmpty()) throw AddonException(AddonFailure.INVALID_DATA)
        val catalogsArray = node.optJSONArray("catalogs") ?: throw AddonException(AddonFailure.INVALID_DATA)
        boundedArray(catalogsArray, AddonLimits.MAX_CATALOGS)
        val catalogs = ArrayList<AddonCatalog>(catalogsArray.length())
        for (index in 0 until catalogsArray.length()) {
            val catalog = catalogsArray.optJSONObject(index) ?: throw AddonException(AddonFailure.INVALID_DATA)
            val extrasArray = catalog.optJSONArray("extras")
            val extras = ArrayList<AddonExtra>()
            if (extrasArray != null) {
                boundedArray(extrasArray, AddonLimits.MAX_EXTRAS)
                for (extraIndex in 0 until extrasArray.length()) {
                    val extra = extrasArray.optJSONObject(extraIndex) ?: throw AddonException(AddonFailure.INVALID_DATA)
                    extras += AddonExtra(
                        name = required(extra, "name", 64),
                        isRequired = extra.optBoolean("isRequired", false),
                        options = optionStrings(extra.optJSONArray("options")),
                    )
                }
            }
            val id = requiredOpaque(catalog, "id", 500)
            catalogs += AddonCatalog(
                type = required(catalog, "type", 64),
                id = id,
                name = optional(catalog, "name", 200) ?: id.trim().take(200),
                extras = extras,
            )
        }
        return AddonManifest(
            id = requiredOpaque(node, "id", 200),
            version = required(node, "version", 64),
            name = required(node, "name", 200),
            description = optional(node, "description", AddonLimits.MAX_DESCRIPTION),
            types = types,
            resources = resources,
            catalogs = catalogs,
            logo = optionalUrl(node, "logo"),
            background = optionalUrl(node, "background"),
            behaviorHints = behaviorHints(node.optJSONObject("behaviorHints"), manifestLevel = true),
        )
    }

    private fun encodeBehaviorHints(hints: AddonBehaviorHints): JSONObject = JSONObject()
        .put("adult", hints.adult)
        .put("p2p", hints.p2p)
        .put("configurable", hints.configurable)
        .put("configurationRequired", hints.configurationRequired)
        .put("isLive", hints.isLive)
        .put("hasScheduledVideos", hints.hasScheduledVideos)
        .put("defaultVideoId", hints.defaultVideoId ?: JSONObject.NULL)

    private fun resources(
        array: JSONArray?,
        manifestTypes: List<String>,
        manifestPrefixes: List<String>,
    ): List<AddonResource> {
        if (array == null) return emptyList()
        boundedArray(array, AddonLimits.MAX_RESOURCES)
        val resources = ArrayList<AddonResource>(array.length())
        for (index in 0 until array.length()) {
            when (val value = array.opt(index)) {
                is String -> {
                    val name = value.trim()
                    if (name.isEmpty() || name.length > 64) throw AddonException(AddonFailure.INVALID_MANIFEST)
                    resources += AddonResource(name = name, types = manifestTypes, idPrefixes = manifestPrefixes)
                }
                is JSONObject -> resources += AddonResource(
                    name = required(value, "name", 64),
                    types = strings(value.optJSONArray("types"), AddonLimits.MAX_TYPES, maxLength = 64)
                        .ifEmpty { manifestTypes },
                    // A typed resource that omits idPrefixes matches all IDs; only the short
                    // string form inherits the manifest's prefixes (Stremio manifest spec).
                    idPrefixes = strings(value.optJSONArray("idPrefixes"), AddonLimits.MAX_TYPES, maxLength = 200, preserveWhitespace = true),
                )
                else -> throw AddonException(AddonFailure.INVALID_MANIFEST)
            }
        }
        return resources
    }

    private fun catalogs(array: JSONArray?): List<AddonCatalog> {
        if (array == null) return emptyList()
        boundedArray(array, AddonLimits.MAX_CATALOGS)
        val catalogs = ArrayList<AddonCatalog>(array.length())
        for (index in 0 until array.length()) {
            val node = array.optJSONObject(index) ?: throw AddonException(AddonFailure.INVALID_MANIFEST)
            val extrasArray = node.optJSONArray("extra")
            val extras = ArrayList<AddonExtra>()
            if (extrasArray != null) {
                boundedArray(extrasArray, AddonLimits.MAX_EXTRAS)
                for (extraIndex in 0 until extrasArray.length()) {
                    val extra = extrasArray.optJSONObject(extraIndex) ?: throw AddonException(AddonFailure.INVALID_MANIFEST)
                    extras += AddonExtra(
                        name = required(extra, "name", 64),
                        isRequired = extra.optBoolean("isRequired", false),
                        options = optionStrings(extra.optJSONArray("options")),
                    )
                }
            }
            val id = requiredOpaque(node, "id", 500)
            catalogs += AddonCatalog(
                type = required(node, "type", 64),
                id = id,
                name = optional(node, "name", 200) ?: id.trim().take(200),
                extras = extras,
            )
        }
        return catalogs
    }

    private fun videos(array: JSONArray?): List<AddonVideo> {
        if (array == null) return emptyList()
        // Long-running series and 24/7 guides can legitimately exceed the display cap. Truncate
        // rather than rejecting the whole meta response; the byte ceiling still bounds the body.
        val videos = ArrayList<AddonVideo>(minOf(array.length(), AddonLimits.MAX_VIDEOS))
        for (index in 0 until minOf(array.length(), AddonLimits.MAX_VIDEOS)) {
            val node = array.optJSONObject(index) ?: throw AddonException(AddonFailure.INVALID_DATA)
            val id = requiredContentId(node)
            videos += AddonVideo(
                id = id,
                title = optional(node, "title", 300) ?: fallbackContentLabel(id, 300),
                season = node.optIntOrNull("season"),
                episode = node.optIntOrNull("episode"),
                released = optional(node, "released", 80),
                thumbnail = optionalUrl(node, "thumbnail"),
                overview = optional(node, "overview", AddonLimits.MAX_DESCRIPTION),
                runtime = optional(node, "runtime", 120),
                available = node.optBoolean("available", true),
                startTime = optional(node, "startTime", 80),
                endTime = optional(node, "endTime", 80),
            )
        }
        return videos
    }

    private fun stream(node: JSONObject): AddonStream {
        val urlValue = node.opt("url")
        val hasUrlValue = node.has("url") && !node.isNull("url")
        val urlText = (urlValue as? String)?.trim()
        val urlSupplied = !urlText.isNullOrEmpty()
        val url = if (urlText != null && urlText.isNotEmpty() && urlText.length <= AddonLimits.MAX_URL) {
            AddonUrls.validateStream(urlText)
        } else {
            null
        }
        // An empty `"url"` next to a torrent/YouTube/external identity is that choice, not a
        // malformed URL. A non-string or non-empty but unplayable URL stays an invalid URL.
        val urlInvalid = hasUrlValue && (urlValue !is String || (urlSupplied && url == null))
        val hints = node.optJSONObject("behaviorHints")
        val mediaHeaders = AddonMediaHeaders.parse(hints?.opt("proxyHeaders"), url)
        fun hasValue(key: String): Boolean = node.has(key) && !node.isNull(key)
        val unsupported = when {
            urlInvalid -> AddonUnsupported.INVALID_URL
            url == null && hasValue("infoHash") -> AddonUnsupported.TORRENT
            url == null && hasValue("ytId") -> AddonUnsupported.YOUTUBE
            url == null && hasValue("externalUrl") -> AddonUnsupported.EXTERNAL
            url == null && (hasValue("nzbUrl") || hasValue("servers") || hasValue("rarUrls") ||
                hasValue("zipUrls") || hasValue("7zipUrls") || hasValue("tgzUrls") || hasValue("tarUrls")) ->
                AddonUnsupported.USENET
            url == null -> AddonUnsupported.OTHER
            mediaHeaders == null -> AddonUnsupported.HEADERS
            else -> null
        }
        return AddonStream(
            name = streamLabel(node, "name", 300),
            title = streamLabel(node, "title", 300),
            description = streamLabel(node, "description", AddonLimits.MAX_DESCRIPTION),
            url = url,
            unsupported = unsupported,
            filename = hints?.let { streamLabel(it, "filename", 500) } ?: streamLabel(node, "filename", 500),
            videoSize = hints?.optLongOrNull("videoSize"),
            mediaHeaders = mediaHeaders ?: AddonMediaHeaders.empty,
        )
    }

    // Optional labels are decoration. A malformed label cannot hide another playable choice.
    private fun streamLabel(node: JSONObject, key: String, maxLength: Int): String? =
        (node.opt(key) as? String)?.takeIf { it.length <= maxLength }?.trim()?.takeIf { it.isNotEmpty() }

    private fun behaviorHints(node: JSONObject?, manifestLevel: Boolean): AddonBehaviorHints =
        AddonBehaviorHints(
            adult = node?.optBoolean("adult", false) ?: false,
            p2p = node?.optBoolean("p2p", false) ?: false,
            configurable = node?.optBoolean("configurable", false) ?: false,
            configurationRequired = node?.optBoolean("configurationRequired", false) ?: false,
            isLive = node?.optBoolean("isLive", false) ?: false,
            hasScheduledVideos = node?.optBoolean("hasScheduledVideos", false) ?: false,
            defaultVideoId = if (manifestLevel || node == null) null else optionalContentId(node, "defaultVideoId"),
        )

    internal fun objectOf(text: String): JSONObject {
        return try {
            validateJsonDepth(text)
            JSONObject(text)
        } catch (_: IOException) {
            throw AddonException(AddonFailure.INVALID_DATA)
        } catch (_: JSONException) {
            throw AddonException(AddonFailure.INVALID_DATA)
        }
    }

    /** Validate the same strict JSON grammar before delegating bounded depth to JSONObject. */
    private fun objectOfValidated(text: String): JSONObject = try {
        JSONObject(text)
    } catch (_: JSONException) {
        throw AddonException(AddonFailure.INVALID_DATA)
    }

    internal fun validateJsonDepth(text: String, maxMetas: Int? = null) {
        try {
            JsonReader(StringReader(text)).use { reader ->
                reader.strictness = Strictness.STRICT
                if (reader.peek() != JsonToken.BEGIN_OBJECT) throw AddonException(AddonFailure.INVALID_DATA)
                reader.beginObject()
                var seenMetas = false
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    val catalogItems = maxMetas != null && name == "metas"
                    if (catalogItems && seenMetas) throw AddonException(AddonFailure.INVALID_DATA)
                    if (catalogItems) seenMetas = true
                    validateJsonValue(reader, depth = 2, arrayLimit = maxMetas.takeIf { catalogItems })
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) throw AddonException(AddonFailure.INVALID_DATA)
            }
        } catch (_: IOException) {
            throw AddonException(AddonFailure.INVALID_DATA)
        }
    }

    private fun validateJsonValue(reader: JsonReader, depth: Int, arrayLimit: Int? = null) {
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                if (depth > AddonLimits.MAX_JSON_DEPTH) throw AddonException(AddonFailure.TOO_LARGE)
                reader.beginObject()
                while (reader.hasNext()) {
                    reader.nextName()
                    validateJsonValue(reader, depth + 1)
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> {
                if (depth > AddonLimits.MAX_JSON_DEPTH) throw AddonException(AddonFailure.TOO_LARGE)
                var remaining = arrayLimit ?: Int.MAX_VALUE
                reader.beginArray()
                while (reader.hasNext()) {
                    if (remaining-- == 0) throw AddonException(AddonFailure.TOO_LARGE)
                    validateJsonValue(reader, depth + 1)
                }
                reader.endArray()
            }
            // Strictness applies to string contents when they are consumed, not skipped.
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER, JsonToken.BOOLEAN, JsonToken.NULL -> reader.skipValue()
            else -> throw AddonException(AddonFailure.INVALID_DATA)
        }
    }

    private fun required(node: JSONObject, key: String, maxLength: Int): String =
        optional(node, key, maxLength) ?: throw AddonException(AddonFailure.INVALID_DATA)

    /** Opaque protocol identifiers retain exact whitespace; only their emptiness is normalized. */
    private fun requiredOpaque(node: JSONObject, key: String, maxLength: Int): String {
        val value = optionalRaw(node, key, maxLength) ?: throw AddonException(AddonFailure.INVALID_DATA)
        if (value.isBlank()) throw AddonException(AddonFailure.INVALID_DATA)
        return value
    }

    /**
     * An item id: the protocol ceiling, or the larger documented Bridge id-family ceiling when
     * the id carries that family prefix. The id is treated as one opaque string — never decoded,
     * wrapped or interpreted — and the request route built from it is still bounded by
     * [AddonUrls.resource] against [AddonLimits.MAX_URL].
     */
    private fun requiredContentId(node: JSONObject): String =
        optionalContentId(node, "id") ?: throw AddonException(AddonFailure.INVALID_DATA)

    private fun optionalContentId(node: JSONObject, key: String): String? {
        val id = optionalRaw(node, key, AddonLimits.MAX_CONTENT_ID_BRIDGE) ?: return null
        if (id.isBlank()) return null
        if (id.length > AddonLimits.MAX_CONTENT_ID && !bridgeIdSyntax(id)) {
            throw AddonException(AddonFailure.INVALID_DATA)
        }
        return id
    }

    private fun bridgeIdSyntax(id: String): Boolean = id.startsWith(AddonLimits.BRIDGE_ID_PREFIX) &&
        (AddonLimits.BRIDGE_ID_PREFIX.length until id.length).all { index ->
            val c = id[index]
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '='
        }

    // A Bridge id encodes an upstream reference. Never substitute it for a missing display name.
    private fun fallbackContentLabel(id: String, limit: Int): String =
        if (id.startsWith(AddonLimits.BRIDGE_ID_PREFIX)) "" else id.take(limit)

    private fun optional(node: JSONObject, key: String, maxLength: Int): String? =
        optionalRaw(node, key, maxLength)?.trim()?.takeIf { it.isNotEmpty() }

    private fun optionalRaw(node: JSONObject, key: String, maxLength: Int): String? {
        if (!node.has(key) || node.isNull(key)) return null
        val value = node.opt(key)
        if (value !is String) throw AddonException(AddonFailure.INVALID_DATA)
        if (value.length > maxLength) throw AddonException(AddonFailure.INVALID_DATA)
        return value
    }

    private fun optionalUrl(node: JSONObject, key: String): String? {
        // Artwork is optional decoration. A relative, credentialed, non-HTTP(S), non-string or
        // oversized value is dropped to null; it must not reject an otherwise valid response.
        val value = node.opt(key) as? String ?: return null
        val raw = value.trim()
        if (raw.isEmpty() || raw.length > AddonLimits.MAX_URL) return null
        return AddonUrls.validateStream(raw)?.toString()
    }

    /**
     * Only bounded, valid choices enter the genre picker. Malformed or excess options must not
     * reject the rest of a usable manifest.
     */
    private fun optionStrings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val count = minOf(array.length(), AddonLimits.MAX_EXTRA_OPTIONS)
        val values = ArrayList<String>(count)
        for (index in 0 until count) {
            val value = array.opt(index) as? String ?: continue
            value.takeIf { it.isNotBlank() && it.length <= 120 }?.let(values::add)
        }
        return values
    }

    private fun strings(
        array: JSONArray?,
        maxItems: Int,
        maxLength: Int,
        preserveWhitespace: Boolean = false,
    ): List<String> {
        if (array == null) return emptyList()
        boundedArray(array, maxItems)
        val values = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val value = array.opt(index)
            if (value !is String) throw AddonException(AddonFailure.INVALID_DATA)
            if (value.length > maxLength) throw AddonException(AddonFailure.INVALID_DATA)
            val admitted = if (preserveWhitespace) value else value.trim()
            if (admitted.isNotEmpty()) values += admitted
        }
        return values
    }

    private fun boundedArray(array: JSONArray, max: Int) {
        if (array.length() > max) throw AddonException(AddonFailure.TOO_LARGE)
    }

    private fun JSONArray.firstObjectOrNull(): JSONObject? =
        if (length() > 0) optJSONObject(0) else null

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else (opt(key) as? Number)?.toInt()

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else (opt(key) as? Number)?.toLong()

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: AddonException) {
        throw e
    } catch (_: JSONException) {
        throw AddonException(AddonFailure.INVALID_DATA)
    } catch (_: IllegalArgumentException) {
        throw AddonException(AddonFailure.INVALID_DATA)
    } catch (_: IndexOutOfBoundsException) {
        throw AddonException(AddonFailure.INVALID_DATA)
    }
}
