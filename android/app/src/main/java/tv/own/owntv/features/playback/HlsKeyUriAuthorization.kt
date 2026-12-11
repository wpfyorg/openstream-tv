package tv.own.owntv.features.playback

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/** Per-tune proof for AES key URIs from a parser-verified, no-redirect HTTPS playlist fetch. */
@UnstableApi
internal class HlsKeyUriAuthorization(
    private val trustedTuneOrigin: PlaybackOrigin,
    private val keyPolicy: PlaybackHeaderPolicy,
) {
    private class PendingPlaylistFetch(
        var trusted: Boolean,
        val requestedUriDigest: String?,
        var resolvedUriDigest: String? = null,
        var successfulWireUriDigest: String? = null,
    )

    private val pendingFetch = ThreadLocal<PendingPlaylistFetch?>()
    private val authorizedKeyUriDigests = LinkedHashSet<String>()
    // Media3 copyWith() produces new objects. Retain bounded verdicts keyed by playlist URI and
    // semantic snapshot contents, so a copied verified snapshot keeps its verdict while an
    // unverified snapshot at the same URI cannot inherit it. Masters and media snapshots have
    // separate bounded caches: ongoing media reloads must not evict the active verified master.
    // Direct-root synthetic multivariants are separately tied to their original verified variant.
    private val parsedMasterTrust = LinkedHashMap<String, Boolean>()
    private val parsedMediaTrust = LinkedHashMap<String, Boolean>()
    private data class MediaRenditionVerdicts(val verified: String? = null, val rejected: String? = null) {
        fun record(identity: String, trusted: Boolean): MediaRenditionVerdicts = if (trusted) {
            copy(verified = identity, rejected = rejected?.takeUnless { it == identity })
        } else {
            copy(verified = verified?.takeUnless { it == identity }, rejected = identity)
        }
    }

    // Retain the last positive and negative content identities per rendition, independently of the
    // small history. A failed reload can be discarded by Media3, leaving its previous verified
    // snapshot current. Both maps are guarded by parsedMediaTrust so verdicts change together.
    private val currentMediaTrust = LinkedHashMap<String, MediaRenditionVerdicts>()
    private val trustedDirectRootMediaUris = LinkedHashSet<String>()
    @Volatile private var invalidated = false

    /** Start before DataSource.open so the OkHttp observer sees every exchange. */
    fun beginPlaylistFetch(requestedUri: Uri) {
        val requested = requestedUri.toString().toHttpUrlOrNull()
        pendingFetch.set(
            PendingPlaylistFetch(
                trusted = requested != null && hasTrustedTuneOrigin(requested),
                requestedUriDigest = requested?.let { digest(it.toString()) },
            ),
        )
    }

    /**
     * Media3 creates the call on the playlist loader thread, but enqueues it on OkHttp's worker.
     * Carry the proof across that boundary in a local request tag, never in a wire header.
     */
    fun playlistCallFactory(delegate: Call.Factory): Call.Factory = Call.Factory { request ->
        val fetch = pendingFetch.get()
        val tagged = if (fetch == null) request else request.newBuilder()
            .tag(PendingPlaylistFetch::class.java, fetch)
            .build()
        delegate.newCall(tagged)
    }

    /** Each network exchange contributes to the proof, including the initial redirect response. */
    fun provenanceInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        request.tag(PendingPlaylistFetch::class.java)?.let { fetch ->
            synchronized(fetch) {
                // Require the successful exchange observed on the wire. The logical URI may
                // differ only after the dedicated cookie path verifies its exact substitution.
                if (!hasTrustedTuneOrigin(request.url) || response.code in 300..399 ||
                    response.request.url != request.url
                ) fetch.trusted = false
                if (response.code in 200..299) fetch.successfulWireUriDigest = digest(request.url.toString())
            }
        }
        response
    }

    /** Require observed network metadata and final URI; cache hits and missing metadata fail closed. */
    fun finishPlaylistFetch(wireUri: Uri?, parserUri: Uri?) {
        val fetch = pendingFetch.get() ?: return
        val wire = wireUri?.toString()?.toHttpUrlOrNull()
        val parser = parserUri?.toString()?.toHttpUrlOrNull()
        synchronized(fetch) {
            val parserDigest = parser?.let { digest(it.toString()) }
            fetch.trusted = fetch.trusted && wire != null && parser != null &&
                hasTrustedTuneOrigin(wire) && hasTrustedTuneOrigin(parser) &&
                digest(wire.toString()) == fetch.successfulWireUriDigest && parserDigest == fetch.requestedUriDigest
            fetch.resolvedUriDigest = parserDigest.takeIf { fetch.trusted }
        }
    }

    /** Clear fetch context on parser completion or data-source close, including parse failures. */
    fun clearPlaylistFetch() {
        pendingFetch.remove()
    }

    private fun isTrustedParent(playlist: HlsPlaylist?): Boolean {
        if (playlist == null) return false
        if (playlist === HlsMultivariantPlaylist.EMPTY) return false
        val identity = snapshotIdentity(playlist) ?: return false
        val rendition = mediaRenditionKey(playlist)
        val trustCache = playlistTrustCache(playlist)
        synchronized(trustCache) {
            if (invalidated) return false
            // Match the exact snapshot even within a rendition. Media3 can retain a different,
            // previously verified snapshot when it discards a failed or stale reload.
            if (trustCache[identity] == false) return false
            val current = rendition?.let(currentMediaTrust::get)
            if (current?.rejected == identity) return false
            return current?.verified == identity || trustCache[identity] == true
        }
    }

    /** Wrap Media3's parser so only parsed playlists consumed by Media3 can establish key intent. */
    fun wrap(parser: ParsingLoadable.Parser<HlsPlaylist>): ParsingLoadable.Parser<HlsPlaylist> =
        wrap(parser, trustedParents = true)

    private fun wrap(
        parser: ParsingLoadable.Parser<HlsPlaylist>,
        trustedParents: Boolean,
        directRootParser: Boolean = false,
        directRootVariantUri: HttpUrl? = null,
        priorMediaSnapshot: HlsMediaPlaylist? = null,
    ): ParsingLoadable.Parser<HlsPlaylist> = object : ParsingLoadable.Parser<HlsPlaylist> {
        override fun parse(uri: Uri, input: InputStream): HlsPlaylist {
            // Media3 closes the input while parsing, which also clears the fetch context.
            val resolvedUriDigest = pendingFetch.get()?.let { fetch ->
                synchronized(fetch) { fetch.resolvedUriDigest.takeIf { fetch.trusted } }
            }
            try {
                val parsed = parser.parse(uri, input)
                // Use the pinned Media3 comparison, not parse order, to match the snapshot its
                // tracker will keep. An equal or older verified load does not replace the prior.
                val accepted = priorMediaSnapshot == null || parsed !is HlsMediaPlaylist ||
                    parsed.isNewerThan(priorMediaSnapshot)
                val trusted = try {
                    val parsedUri = uri.toString().toHttpUrlOrNull()
                    resolvedUriDigest != null && trustedParents &&
                        (directRootVariantUri == null ||
                            parsedUri != null && compatibleDirectRootReload(directRootVariantUri, parsedUri)) &&
                        recordParsedPlaylist(
                            uri, parsed, resolvedUriDigest, directRootParser,
                            priorMediaSnapshot.takeUnless { accepted },
                        )
                } catch (_: Exception) {
                    false
                }
                // A verified but discarded load can refresh keys from the retained snapshot, but
                // cannot publish its own verdict or turn an unchanged snapshot into a negative.
                if (accepted || !trusted) rememberPlaylistVerdict(parsed, trusted, accepted)
                return parsed
            } finally {
                clearPlaylistFetch()
            }
        }
    }

    /** The per-tune factory preserves Media3's parser construction and verifies inherited ancestry. */
    fun parserFactory(): HlsPlaylistParserFactory {
        val delegate = DefaultHlsPlaylistParserFactory()
        return object : HlsPlaylistParserFactory {
            override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> =
                wrap(delegate.createPlaylistParser(), trustedParents = true, directRootParser = true)

            override fun createPlaylistParser(
                multivariantPlaylist: HlsMultivariantPlaylist,
                mediaPlaylist: HlsMediaPlaylist?,
            ): ParsingLoadable.Parser<HlsPlaylist> = wrap(
                delegate.createPlaylistParser(multivariantPlaylist, mediaPlaylist),
                trustedParents = if (multivariantPlaylist === HlsMultivariantPlaylist.EMPTY) {
                    false
                } else if (multivariantPlaylist.baseUri.isEmpty()) {
                    isVerifiedDirectRootSnapshot(multivariantPlaylist, mediaPlaylist)
                } else {
                    isTrustedParent(multivariantPlaylist) && (mediaPlaylist == null || isTrustedParent(mediaPlaylist))
                },
                priorMediaSnapshot = mediaPlaylist,
                directRootVariantUri = if (multivariantPlaylist.baseUri.isEmpty()) {
                    multivariantPlaylist.variants.singleOrNull()?.url?.toString()?.toHttpUrlOrNull()
                } else {
                    null
                },
            )
        }
    }

    /** Only exact URLs parsed from this tune's trusted playlists authorize pinned key headers. */
    fun authorizes(url: HttpUrl): Boolean {
        if (!keyPolicy.originMatches(url)) return false
        val uriDigest = digest(url.toString())
        return synchronized(authorizedKeyUriDigests) {
            !invalidated && uriDigest in authorizedKeyUriDigests
        }
    }

    /** A retune invalidates the old tune's proof before Media3 stops its old source. */
    fun invalidate() {
        synchronized(authorizedKeyUriDigests) {
            invalidated = true
            authorizedKeyUriDigests.clear()
        }
        synchronized(trustedDirectRootMediaUris) { trustedDirectRootMediaUris.clear() }
        synchronized(parsedMasterTrust) { parsedMasterTrust.clear() }
        synchronized(parsedMediaTrust) {
            parsedMediaTrust.clear()
            currentMediaTrust.clear()
        }
        clearPlaylistFetch()
    }

    private fun recordParsedPlaylist(
        uri: Uri,
        playlist: HlsPlaylist,
        resolvedUriDigest: String,
        directRootParser: Boolean,
        retainedMediaSnapshot: HlsMediaPlaylist?,
    ): Boolean {
        val parsedUri = uri.toString().toHttpUrlOrNull() ?: return false
        if (digest(parsedUri.toString()) != resolvedUriDigest) return false
        val playlistBase = playlist.baseUri.toHttpUrlOrNull() ?: return false
        if (digest(playlistBase.toString()) != resolvedUriDigest) return false
        val loaded = playlist as? HlsMediaPlaylist ?: return playlist is HlsMultivariantPlaylist
        val mediaPlaylist = if (retainedMediaSnapshot == null) {
            loaded
        } else {
            // Another rendition may have evicted these keys since the last load. Replenish the
            // exact keys of the snapshot Media3 still uses, never those in the discarded response.
            val rendition = mediaRenditionKey(loaded) ?: return true
            if (mediaRenditionKey(retainedMediaSnapshot) != rendition || !isTrustedParent(retainedMediaSnapshot)) {
                return true
            }
            retainedMediaSnapshot
        }
        synchronized(trustedDirectRootMediaUris) {
            // Keep the original direct-root media identity separate from subsequent blocking
            // reload URIs. A reload may vary only by Media3's documented HLS reload parameters.
            if (!invalidated && directRootParser && trustedDirectRootMediaUris.isEmpty()) {
                trustedDirectRootMediaUris += resolvedUriDigest
            }
        }

        val keyUriDigests = LinkedHashSet<String>()
        mediaPlaylist.segments.forEach { collectKeyUris(mediaPlaylist.baseUri, it, keyUriDigests) }
        mediaPlaylist.trailingParts.forEach { collectKeyUris(mediaPlaylist.baseUri, it, keyUriDigests) }
        mediaPlaylist.lastSeenInitSegment?.let {
            collectKeyUris(mediaPlaylist.baseUri, it, keyUriDigests)
        }
        synchronized(authorizedKeyUriDigests) {
            if (invalidated) return false
            keyUriDigests.forEach { uriDigest ->
                // Keep keys from the active snapshot newest so stale proofs are evicted first.
                authorizedKeyUriDigests.remove(uriDigest)
                if (authorizedKeyUriDigests.size >= MAX_AUTHORIZED_KEY_URIS) {
                    authorizedKeyUriDigests.remove(authorizedKeyUriDigests.first())
                }
                authorizedKeyUriDigests += uriDigest
            }
        }
        return true
    }

    private fun isVerifiedDirectRootSnapshot(
        parent: HlsMultivariantPlaylist,
        mediaPlaylist: HlsMediaPlaylist?,
    ): Boolean {
        if (mediaPlaylist == null || !isTrustedParent(mediaPlaylist)) return false
        val base = mediaPlaylist.baseUri.toHttpUrlOrNull() ?: return false
        val variant = parent.variants.singleOrNull()?.url?.toString()?.toHttpUrlOrNull() ?: return false
        if (parent.mediaPlaylistUrls.size != 1 || !compatibleDirectRootReload(variant, base)) return false
        val rootDigest = digest(variant.toString())
        return synchronized(trustedDirectRootMediaUris) {
            !invalidated && rootDigest in trustedDirectRootMediaUris
        }
    }

    private fun rememberPlaylistVerdict(playlist: HlsPlaylist, trusted: Boolean, accepted: Boolean) {
        val identity = snapshotIdentity(playlist) ?: return
        val rendition = mediaRenditionKey(playlist)
        val trustCache = playlistTrustCache(playlist)
        synchronized(trustCache) {
            if (invalidated) return
            trustCache.remove(identity)
            if (trustCache.size >= MAX_TRUSTED_PLAYLISTS) {
                trustCache.remove(trustCache.keys.first())
            }
            trustCache[identity] = trusted
            if (rendition != null && (accepted || !trusted && currentMediaTrust[rendition]?.verified == identity)) {
                val current = currentMediaTrust.remove(rendition) ?: MediaRenditionVerdicts()
                if (currentMediaTrust.size >= MAX_TRACKED_RENDITIONS) {
                    currentMediaTrust.remove(currentMediaTrust.keys.first())
                }
                currentMediaTrust[rendition] = current.record(identity, trusted)
            }
        }
    }

    private fun playlistTrustCache(playlist: HlsPlaylist): LinkedHashMap<String, Boolean> =
        if (playlist is HlsMultivariantPlaylist) parsedMasterTrust else parsedMediaTrust

    /** Ignore blocking reload controls only for retention, never for matching a snapshot or wire URI. */
    private fun mediaRenditionKey(playlist: HlsPlaylist): String? {
        if (playlist !is HlsMediaPlaylist) return null
        val url = playlist.baseUri.toHttpUrlOrNull() ?: return null
        return digest((blockingReloadBase(url) ?: url).toString())
    }

    /** Bind copied snapshots to their encryption-relevant contents, not just their URI. */
    private fun snapshotIdentity(playlist: HlsPlaylist): String? {
        val base = playlist.baseUri.toHttpUrlOrNull() ?: return null
        val hash = MessageDigest.getInstance("SHA-256")
        val length = ByteBuffer.allocate(Int.SIZE_BYTES)
        fun field(value: Any?) {
            val bytes = value?.toString()?.toByteArray(Charsets.UTF_8)
            // Length-prefix untrusted values; playlist text may contain delimiter characters.
            hash.update(length.putInt(0, bytes?.size ?: -1).array())
            if (bytes != null) hash.update(bytes)
        }
        fun segment(value: HlsMediaPlaylist.SegmentBase?) {
            field(value != null)
            if (value == null) return
            field(value.url)
            field(value.durationUs)
            field(value.relativeStartTimeUs)
            field(value.relativeDiscontinuitySequence)
            field(value.fullSegmentEncryptionKeyUri)
            field(value.encryptionIV)
            field(value.byteRangeOffset)
            field(value.byteRangeLength)
            field(value.hasGapTag)
            segment(value.initializationSegment)
            val parts = (value as? HlsMediaPlaylist.Segment)?.parts.orEmpty()
            field(parts.size)
            parts.forEach(::segment)
        }
        field(base)
        field(playlist.hasIndependentSegments)
        when (playlist) {
            is HlsMediaPlaylist -> {
                field(0)
                field(playlist.mediaSequence)
                field(playlist.version)
                field(playlist.targetDurationUs)
                // Media3 may apply copyWithEndTag() to the prior snapshot when it discards a
                // stale ENDLIST reload. This copy changes no segment or encryption context.
                field(playlist.segments.size)
                playlist.segments.forEach(::segment)
                field(playlist.trailingParts.size)
                playlist.trailingParts.forEach(::segment)
                segment(playlist.lastSeenInitSegment)
            }
            is HlsMultivariantPlaylist -> {
                field(1)
                field(playlist.variants.size)
                playlist.variants.forEach { field(it.url) }
                field(playlist.mediaPlaylistUrls.size)
                playlist.mediaPlaylistUrls.forEach(::field)
                field(playlist.variableDefinitions.size)
                playlist.variableDefinitions.toSortedMap().forEach { (name, value) -> field(name); field(value) }
            }
            else -> return null
        }
        return Base64.getEncoder().encodeToString(hash.digest())
    }

    /**
     * A direct-root synthetic master points at the original verified URI. Permit only a reload of
     * that exact resource with Media3's HLS blocking-reload query keys added/updated; all original
     * query pairs must remain identical and no unrelated query keys may appear.
     */
    private fun compatibleDirectRootReload(original: HttpUrl, reload: HttpUrl): Boolean {
        if (reload == original) return true
        if (original.queryParameterNames.any { it in RELOAD_PARAMS }) return false
        return blockingReloadBase(reload) == original
    }

    private fun blockingReloadBase(url: HttpUrl): HttpUrl? {
        if (RELOAD_PARAMS.none { it in url.queryParameterNames }) return url
        if (RELOAD_PARAMS.any { name ->
            val values = url.queryParameterValues(name)
            values.size > 1 || values.any { it == null }
        }) return null
        val msn = url.queryParameter(RELOAD_MSN)
        val part = url.queryParameter(RELOAD_PART)
        val skip = url.queryParameter(RELOAD_SKIP)
        if (msn != null && msn.toLongOrNull()?.let { it >= 0 } != true) return null
        if (part != null && part.toIntOrNull()?.let { it >= 0 } != true) return null
        if (skip != null && skip != "YES" && skip != "v2") return null
        return url.newBuilder().apply { RELOAD_PARAMS.forEach(::removeAllQueryParameters) }.build()
    }

    private fun collectKeyUris(
        playlistBaseUri: String,
        segment: HlsMediaPlaylist.SegmentBase,
        output: MutableSet<String>,
    ) {
        segment.fullSegmentEncryptionKeyUri?.let { keyUri ->
            val resolved = UriUtil.resolve(playlistBaseUri, keyUri).toHttpUrlOrNull()
            if (resolved != null && keyPolicy.originMatches(resolved)) output += digest(resolved.toString())
        }
        segment.initializationSegment?.let { collectKeyUris(playlistBaseUri, it, output) }
        if (segment is HlsMediaPlaylist.Segment) {
            segment.parts.forEach { collectKeyUris(playlistBaseUri, it, output) }
        }
    }

    private fun hasTrustedTuneOrigin(url: HttpUrl): Boolean =
        trustedTuneOrigin.scheme == "https" && url.scheme == "https" &&
            url.host == trustedTuneOrigin.host && url.port == trustedTuneOrigin.port

    private fun digest(value: String): String = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)),
    )

    private companion object {
        const val MAX_AUTHORIZED_KEY_URIS = 256
        const val MAX_TRUSTED_PLAYLISTS = 64
        const val MAX_TRACKED_RENDITIONS = 64
        const val RELOAD_MSN = "_HLS_msn"
        const val RELOAD_PART = "_HLS_part"
        const val RELOAD_SKIP = "_HLS_skip"
        val RELOAD_PARAMS = setOf(RELOAD_MSN, RELOAD_PART, RELOAD_SKIP)
    }
}

/** Marks actual HLS playlist fetches with their original and resolved URI provenance. */
@UnstableApi
internal class HlsPlaylistProvenanceDataSource(
    private val delegate: DataSource,
    private val authorization: HlsKeyUriAuthorization,
    private val logicalUriFor: ((Uri, Uri) -> Uri?)? = null,
) : DataSource by delegate {
    private var parserUri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        parserUri = null
        authorization.beginPlaylistFetch(dataSpec.uri)
        try {
            val length = delegate.open(dataSpec)
            val resolved = delegate.uri
            parserUri = resolved?.let { logicalUriFor?.invoke(dataSpec.uri, it) ?: it }
            authorization.finishPlaylistFetch(resolved, parserUri)
            return length
        } catch (error: Exception) {
            parserUri = null
            authorization.clearPlaylistFetch()
            throw error
        }
    }

    override fun getUri(): Uri? = parserUri ?: delegate.uri

    override fun close() {
        try {
            delegate.close()
        } finally {
            parserUri = null
            authorization.clearPlaylistFetch()
        }
    }
}
