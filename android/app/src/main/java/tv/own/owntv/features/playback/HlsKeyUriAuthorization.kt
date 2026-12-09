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
import java.security.MessageDigest
import java.util.Base64
import java.util.WeakHashMap

/** Per-tune proof for AES key URIs from a parser-verified, no-redirect HTTPS playlist fetch. */
@UnstableApi
internal class HlsKeyUriAuthorization(
    private val trustedTuneOrigin: PlaybackOrigin,
    private val keyPolicy: PlaybackHeaderPolicy,
) {
    private class PendingPlaylistFetch(
        var trusted: Boolean,
        var resolvedUriDigest: String? = null,
        var exchanges: Int = 0,
    )

    private val pendingFetch = ThreadLocal<PendingPlaylistFetch?>()
    private val authorizedKeyUriDigests = LinkedHashSet<String>()
    private val parsedPlaylistTrust = WeakHashMap<HlsPlaylist, Boolean>()
    // Media3 copyWith() snapshots and the direct-root synthetic multivariant have no parser
    // identity. Permit ancestry only for an exact URI proven by this tune's no-redirect fetch.
    private val trustedPlaylistUris = LinkedHashSet<String>()
    private val trustedDirectRootMediaUris = LinkedHashSet<String>()
    @Volatile private var invalidated = false

    /** Start before DataSource.open so the OkHttp observer sees every exchange. */
    fun beginPlaylistFetch(requestedUri: Uri) {
        val requested = requestedUri.toString().toHttpUrlOrNull()
        pendingFetch.set(
            PendingPlaylistFetch(trusted = requested != null && hasTrustedTuneOrigin(requested)),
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
                fetch.exchanges += 1
                if (!hasTrustedTuneOrigin(request.url) || response.code in 300..399) fetch.trusted = false
            }
        }
        response
    }

    /** Require observed network metadata and final URI; cache hits and missing metadata fail closed. */
    fun finishPlaylistFetch(resolvedUri: Uri?) {
        val fetch = pendingFetch.get() ?: return
        val resolved = resolvedUri?.toString()?.toHttpUrlOrNull()
        synchronized(fetch) {
            fetch.trusted = fetch.trusted && fetch.exchanges > 0 && resolved != null &&
                hasTrustedTuneOrigin(resolved)
            fetch.resolvedUriDigest = if (fetch.trusted) {
                digest(requireNotNull(resolved).toString())
            } else {
                null
            }
        }
    }

    /** Clear fetch context on parser completion or data-source close, including parse failures. */
    fun clearPlaylistFetch() {
        pendingFetch.remove()
    }

    private fun isTrustedParent(playlist: HlsPlaylist?): Boolean {
        if (playlist == null) return false
        synchronized(parsedPlaylistTrust) {
            // An explicitly untrusted parser result is terminal. Do not let its URI digest
            // fallback turn a failed provenance check into trusted ancestry.
            if (parsedPlaylistTrust.containsKey(playlist)) return parsedPlaylistTrust[playlist] == true
        }
        if (playlist === HlsMultivariantPlaylist.EMPTY) return false
        val base = playlist.baseUri.toHttpUrlOrNull() ?: return false
        val uriDigest = digest(base.toString())
        return synchronized(trustedPlaylistUris) { !invalidated && uriDigest in trustedPlaylistUris }
    }

    /** Wrap Media3's parser so only parsed playlists consumed by Media3 can establish key intent. */
    fun wrap(parser: ParsingLoadable.Parser<HlsPlaylist>): ParsingLoadable.Parser<HlsPlaylist> =
        wrap(parser, trustedParents = true)

    private fun wrap(
        parser: ParsingLoadable.Parser<HlsPlaylist>,
        trustedParents: Boolean,
        directRootParser: Boolean = false,
    ): ParsingLoadable.Parser<HlsPlaylist> = object : ParsingLoadable.Parser<HlsPlaylist> {
        override fun parse(uri: Uri, input: InputStream): HlsPlaylist {
            // Media3 closes the input while parsing, which also clears the fetch context.
            val resolvedUriDigest = pendingFetch.get()?.let { fetch ->
                synchronized(fetch) { fetch.resolvedUriDigest.takeIf { fetch.trusted } }
            }
            try {
                val parsed = parser.parse(uri, input)
                val trusted = try {
                    resolvedUriDigest != null && trustedParents && recordParsedPlaylist(
                        uri, parsed, resolvedUriDigest, directRootParser,
                    )
                } catch (_: Exception) {
                    false
                }
                synchronized(parsedPlaylistTrust) { parsedPlaylistTrust[parsed] = trusted }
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
        synchronized(trustedPlaylistUris) { trustedPlaylistUris.clear() }
        synchronized(trustedDirectRootMediaUris) { trustedDirectRootMediaUris.clear() }
        clearPlaylistFetch()
    }

    private fun recordParsedPlaylist(
        uri: Uri,
        playlist: HlsPlaylist,
        resolvedUriDigest: String,
        directRootParser: Boolean,
    ): Boolean {
        val parsedUri = uri.toString().toHttpUrlOrNull() ?: return false
        if (digest(parsedUri.toString()) != resolvedUriDigest) return false
        val playlistBase = playlist.baseUri.toHttpUrlOrNull() ?: return false
        if (digest(playlistBase.toString()) != resolvedUriDigest) return false
        synchronized(trustedPlaylistUris) {
            if (invalidated) return false
            trustedPlaylistUris.remove(resolvedUriDigest)
            if (trustedPlaylistUris.size >= MAX_TRUSTED_PLAYLISTS) trustedPlaylistUris.remove(trustedPlaylistUris.first())
            trustedPlaylistUris += resolvedUriDigest
        }
        val mediaPlaylist = playlist as? HlsMediaPlaylist ?: return true
        synchronized(trustedDirectRootMediaUris) {
            // A direct-root media playlist is a verified media snapshot with no verified
            // multivariant ancestor; only a matching variant may back a synthetic parent.
            if (!invalidated && directRootParser) {
                trustedDirectRootMediaUris.remove(resolvedUriDigest)
                if (trustedDirectRootMediaUris.size >= MAX_TRUSTED_PLAYLISTS) {
                    trustedDirectRootMediaUris.remove(trustedDirectRootMediaUris.first())
                }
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
                // Re-touch keys in every parsed snapshot so active proofs remain newest in
                // the bounded set and stale/noncurrent proofs are evicted first.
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
        if (variant != base || parent.mediaPlaylistUrls.size != 1) return false
        val digest = digest(base.toString())
        return synchronized(trustedDirectRootMediaUris) { !invalidated && digest in trustedDirectRootMediaUris }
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
            authorization.finishPlaylistFetch(parserUri)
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
