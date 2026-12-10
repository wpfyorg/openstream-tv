package tv.own.owntv.features.addons

import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import javax.xml.XMLConstants
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParser
import javax.xml.parsers.SAXParserFactory
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.xml.sax.Attributes
import org.xml.sax.EntityResolver
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.ext.LexicalHandler
import org.xml.sax.helpers.DefaultHandler

/**
 * One retained add-on guide entry. Only the fields the add-on rows present are kept; playback
 * links, catch-up identifiers and logos from the feed are never parsed into here.
 */
internal data class AddonGuideProgramme(
    val channelId: String,
    val startMs: Long,
    val stopMs: Long,
    val title: String,
    val description: String = "",
)

/**
 * The i18n-safe classification of a failed import. Results never carry the URL, headers or a
 * fragment of the downloaded document, so callers can map a failure straight to a localized
 * string without redacting anything first.
 */
internal enum class AddonGuideFailure {
    /** Transport failure: DNS/socket/timeout, a non-2xx status or a redirect (never followed). */
    NETWORK,

    /** The payload is not one complete, valid XMLTV document (bad XML, gzip corruption, DTD...). */
    DOCUMENT,

    /** A safety bound was exceeded (compressed/expanded size, depth, text length, programme count). */
    LIMIT,

    /** No guide IDs were bound to the source, so no request was issued at all. */
    NO_BINDINGS,

    /** Valid document, but no programme carries one of the exact bound channel IDs. */
    NO_MATCH,

    /** Exact IDs matched, but none produced a usable positive interval inside the time window. */
    NO_WINDOW,
}

internal sealed interface AddonGuideImport {
    data class Ready(val programmes: List<AddonGuideProgramme>) : AddonGuideImport
    data class Failed(val failure: AddonGuideFailure) : AddonGuideImport
}

/** Safety bounds for one import. The defaults fit the public EPG.pw feeds (about 7.8 MiB expanded);
 * larger regional feeds such as EPGShare01 may need a bigger [maxExpandedBytes] before they pass. */
internal data class AddonGuideLimits(
    val maxCompressedBytes: Long = 8L * 1024 * 1024,
    val maxExpandedBytes: Long = 32L * 1024 * 1024,
    val maxDepth: Int = 32,
    val maxTitleChars: Int = 512,
    val maxDescriptionChars: Int = 2048,
    val maxProgrammes: Int = 12_000,
)

/**
 * Downloads one explicitly activated add-on XMLTV source and returns only the programmes that
 * belong to the exact, case-sensitive channel IDs bound to that preset. This is the dedicated
 * transport the core importer cannot provide: the core refresh filters by Room channels and
 * silently drops add-on IDs, while this class never looks at Room and never reads provider state.
 *
 * Contract, enforced here rather than trusted to the caller:
 * - exactly one GET per call, redirects never followed, no OkHttp retries, one bounded call
 *   deadline (60 s) plus a coroutine wall timeout (90 s) that also spans queueing and parsing;
 * - [AddonGuideFailure.NO_BINDINGS] without touching the network when [ids] is empty;
 * - one complete, valid XMLTV document only: truncation, a DTD/DOCTYPE, external or internal
 *   entities, a wrong root or junk after it all fail with [AddonGuideFailure.DOCUMENT] — rows
 *   that parsed fine earlier in the file never rescue a broken tail, and the gzip trailer
 *   checksum is verified before any result is returned;
 * - file gzip and HTTP `Content-Encoding: gzip` are handled the same way, with the expanded
 *   limit enforced after inflation; the compressed limit applies where the wire bytes are
 *   gzip (a transparently decompressed identity body is bounded by the expanded limit only);
 * - strict XMLTV times (`YYYYMMDDHHMM[SS]` with an optional single space and `±HHMM` offset;
 *   a bare time is UTC by policy), depth 32, bounded title/description text (descriptions capped
 *   at 2048 chars so the parent's cache serialization can store entries without trimming) and at
 *   most 12 000 retained programmes (the horizon keeps entries that end after [now] and start
 *   before now + 48 h, so an in-progress entry is always retained);
 * - failures never echo the URL, request/response headers or XML content.
 *
 * The parser is a hardened SAX pipeline rather than the core XMLTV parser: the core one recovers
 * from malformed elements, cannot fail on truncation, and runs on Android's XmlPullParser, which
 * JVM unit tests cannot exercise. SAX is namespace-aware (XMLTV has no official namespace, so
 * elements are matched by local name with any/absent namespace) and hardened against DTDs and
 * entities even on SAX variants that reject the standard hardening features, fail-closed: a
 * DOCTYPE is refused by a LexicalHandler and every entity resolution by an EntityResolver — the
 * handler itself implements the always-rejecting resolver and a strict error handler, because
 * `SAXParser.parse(InputStream, DefaultHandler)` may re-wire the parser's resolvers to the
 * handler — and if a variant accepts neither the verified DOCTYPE-ban feature nor the
 * LexicalHandler property, the importer refuses to parse that document at all. The public
 * EPG.pw/TVEPG/EPGShare01 feeds carry no DTD, so nothing valid is lost to these guards.
 *
 * [client] is the credential-free add-on client Koin supplies ([addonHttpClient]); the importer
 * derives its own copy so redirect following and the guide deadline can be pinned without
 * mutating the shared client.
 */
internal class AddonGuideImporter(
    client: OkHttpClient,
    private val limits: AddonGuideLimits = AddonGuideLimits(),
) {
    constructor(client: OkHttpClient) : this(client, AddonGuideLimits())

    private val http: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        // OkHttp may follow a Retry-After response even with connection retries disabled. A
        // request-scoped network-interceptor counter rejects every second wire attempt.
        .addNetworkInterceptor { chain ->
            val attempts = chain.request().tag(AtomicInteger::class.java)
                ?: throw IOException("Missing guide request budget")
            if (attempts.incrementAndGet() > 1) throw IOException("Guide request limit reached")
            chain.proceed(chain.request())
        }
        .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /** One bounded GET of the permitted feed. [now] is the caller's clock, used for the window. */
    suspend fun fetch(url: HttpUrl, ids: Set<String>, now: Long): AddonGuideImport {
        if (ids.isEmpty()) return AddonGuideImport.Failed(AddonGuideFailure.NO_BINDINGS)
        val call = http.newCall(
            Request.Builder()
                // Own the gzip decision: with a caller-set header OkHttp never transparently
                // decompresses, so every gzip body (file or Content-Encoding) goes through the
                // same capped inflation path.
                .url(url)
                .get()
                .header("Accept-Encoding", "gzip")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .tag(AtomicInteger::class.java, AtomicInteger())
                .build(),
        )
        // Keep the continuation pending while both downloading and parsing. Cancellation then
        // closes the OkHttp call even after headers arrive, and never publishes a partial result.
        return withTimeoutOrNull(WALL_DEADLINE_MS) {
            suspendCancellableCoroutine<AddonGuideImport> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resume(AddonGuideImport.Failed(AddonGuideFailure.NETWORK))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use {
                                if (!continuation.isActive) return
                                consume(it, ids, now)
                            }
                        } catch (failure: Exception) {
                            AddonGuideImport.Failed(classify(failure))
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                })
            }
        } ?: AddonGuideImport.Failed(AddonGuideFailure.NETWORK)
    }

    private fun consume(response: Response, ids: Set<String>, now: Long): AddonGuideImport {
        if (!response.isSuccessful) return AddonGuideImport.Failed(AddonGuideFailure.NETWORK)
        val encoding = response.header("Content-Encoding")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (encoding.isNotEmpty() && encoding != "identity" && encoding != "gzip") {
            return AddonGuideImport.Failed(AddonGuideFailure.DOCUMENT)
        }
        val body = response.body
        val source = PushbackInputStream(body.byteStream(), 2)
        val isGzip = sniffGzip(source)
        if (encoding == "gzip" && !isGzip) {
            return AddonGuideImport.Failed(AddonGuideFailure.DOCUMENT)
        }
        val parserInput: InputStream
        val gzipTail: InputStream?
        if (isGzip) {
            val compressed = CountingInputStream(source, limits.maxCompressedBytes)
            // Preserve typed byte-limit, timeout and parser failures for the outer classifier.
            // Malformed gzip headers still surface as ZipException/EOFException and classify as DOCUMENT.
            val inflater = GZIPInputStream(compressed, 64 * 1024)
            val expanded = CountingInputStream(inflater, limits.maxExpandedBytes)
            parserInput = expanded
            gzipTail = expanded
        } else {
            val expanded = CountingInputStream(source, limits.maxExpandedBytes)
            parserInput = expanded
            gzipTail = null
        }
        val handler = GuideHandler(ids, now, limits)
        try {
            // The parser closes whatever it reads, so it gets a non-closing view and the real
            // gzip chain stays open until the trailer is verified below.
            newSaxParser().parse(NonClosingInputStream(parserInput), handler)
            gzipTail?.let(::verifyGzipTail)
        } finally {
            // Release the inflater and the connection even when parsing or verification failed.
            try {
                parserInput.close()
            } catch (_: IOException) {
            }
        }
        if (!handler.matchedAny) return AddonGuideImport.Failed(AddonGuideFailure.NO_MATCH)
        val programmes = handler.retained()
        return when {
            programmes.isEmpty() -> AddonGuideImport.Failed(AddonGuideFailure.NO_WINDOW)
            !fitsPresetGuideCache(programmes) -> AddonGuideImport.Failed(AddonGuideFailure.LIMIT)
            else -> AddonGuideImport.Ready(programmes)
        }
    }

    /** Peeks (and pushes back) the gzip magic bytes so file gzip and HTTP gzip look identical. */
    private fun sniffGzip(source: PushbackInputStream): Boolean {
        val first = source.read()
        if (first == -1) return false
        val second = source.read()
        // Pushback is a stack, so push the second byte back first to restore wire order.
        if (second != -1) source.unread(second)
        source.unread(first)
        return first == 0x1f && second == 0x8b
    }

    /**
     * The parser stops after `</tv>`; keep reading so the gzip trailer (CRC + length) is actually
     * verified, and refuse anything but a bounded amount of trailing whitespace. A second gzip
     * member or trailing garbage fails the document instead of passing early rows.
     */
    private fun verifyGzipTail(source: InputStream) {
        val chunk = ByteArray(64)
        var trailing = 0
        while (true) {
            // Let limit and transport exceptions retain their categories. Gzip corruption is
            // classified as a document failure by classify().
            val read = source.read(chunk)
            if (read < 0) return
            for (index in 0 until read) {
                when (chunk[index]) {
                    0x20.toByte(), 0x09.toByte(), 0x0a.toByte(), 0x0d.toByte() -> {}
                    else -> throw GuideFailureException(AddonGuideFailure.DOCUMENT)
                }
            }
            trailing += read
            if (trailing > MAX_TRAILING_BYTES) throw GuideFailureException(AddonGuideFailure.DOCUMENT)
        }
    }

    private fun classify(failure: Throwable): AddonGuideFailure {
        var cause: Throwable? = failure
        repeat(4) {
            val current = cause ?: return@repeat
            when (current) {
                is GuideFailureException -> return current.failure
                is GuideSaxException -> return current.failure
            }
            cause = current.cause
        }
        return when (failure) {
            // Byte-level problems with the payload, including a truncated or corrupt gzip member.
            is ZipException, is EOFException, is SAXException -> AddonGuideFailure.DOCUMENT
            is IOException -> AddonGuideFailure.NETWORK
            else -> AddonGuideFailure.DOCUMENT
        }
    }

    private fun newSaxParser(): SAXParser {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        // Each hardening feature is optional: SAX variants (notably Android's) reject some of
        // them. The DOCTYPE ban is only trusted once setting it is verified to have taken hold.
        var doctypeBanned = false
        for ((name, value) in HARDENING_FEATURES) {
            try {
                factory.setFeature(name, value)
                if (name == DISALLOW_DOCTYPE_FEATURE && value) {
                    doctypeBanned = factory.getFeature(name)
                }
            } catch (_: ParserConfigurationException) {
            } catch (_: SAXException) {
            }
        }
        val parser = factory.newSAXParser()
        val reader = parser.xmlReader
        // Mandatory guards that work even where the features above were rejected: no DTD may be
        // declared and no entity may ever be resolved. SAXParser.parse(InputStream, DefaultHandler)
        // may re-wire the parser's resolver to the handler, so the handler below refuses entities
        // itself as well.
        reader.entityResolver = EntityResolver { _, _ -> throw GuideSaxException(AddonGuideFailure.DOCUMENT) }
        var lexicalGuard = false
        try {
            parser.setProperty(LEXICAL_HANDLER_PROPERTY, RejectDtdLexicalHandler)
            lexicalGuard = true
        } catch (_: SAXException) {
        }
        // Fail closed: without at least one verified DOCTYPE refusal in place, refuse to parse.
        if (!doctypeBanned && !lexicalGuard) {
            throw GuideFailureException(AddonGuideFailure.DOCUMENT)
        }
        return parser
    }

    /**
     * Strict, minimal XMLTV handling. Top level only `channel` (skipped without reading names or
     * logos) and `programme`; anything else fails the document. A matched programme is fully
     * validated (required attributes, a non-empty title, pure text title/description); unmatched
     * and channel subtrees are skipped but still have to be well-formed.
     */
    private class GuideHandler(
        private val ids: Set<String>,
        private val now: Long,
        private val limits: AddonGuideLimits,
    ) : DefaultHandler() {
        private class Pending(val channelId: String) {
            var startMs: Long? = null
            var stopMs: Long? = null
            var title: String? = null
            var description: String? = null
            var titleSeen = false
            var descriptionSeen = false
        }

        private enum class Text { TITLE, DESCRIPTION }

        private var depth = 0
        private var sawRoot = false
        private var closedRoot = false
        var matchedAny = false
            private set
        private val accepted = ArrayList<AddonGuideProgramme>(32)
        private var pending: Pending? = null
        private var capturing: Text? = null
        private val text = StringBuilder()

        fun retained(): List<AddonGuideProgramme> =
            accepted.sortedWith(compareBy({ it.channelId }, { it.startMs }))

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            if (closedRoot) throw GuideSaxException(AddonGuideFailure.DOCUMENT)
            if (!sawRoot) {
                if (localName != ROOT) throw GuideSaxException(AddonGuideFailure.DOCUMENT)
                sawRoot = true
                depth = 1
                return
            }
            depth += 1
            if (depth > limits.maxDepth) throw GuideSaxException(AddonGuideFailure.LIMIT)
            if (depth == 2) {
                when (localName) {
                    // The channel block carries display names, icons and URLs; none of it is read.
                    "channel" -> {}
                    "programme" -> openProgramme(attributes)
                    else -> throw GuideSaxException(AddonGuideFailure.DOCUMENT)
                }
                return
            }
            val current = pending ?: return
            if (capturing != null) throw GuideSaxException(AddonGuideFailure.DOCUMENT)
            if (depth == 3) {
                when (localName) {
                    "title" -> if (!current.titleSeen) beginText(Text.TITLE)
                    "desc" -> if (!current.descriptionSeen) beginText(Text.DESCRIPTION)
                    // Every other child (credits, category, icon, url, catch-up style extensions...)
                    // is deliberately not parsed and not retained.
                }
            }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            if (depth <= 0) throw GuideSaxException(AddonGuideFailure.DOCUMENT)
            val captured = capturing
            if (captured != null) {
                val current = pending ?: throw GuideSaxException(AddonGuideFailure.DOCUMENT)
                when (captured) {
                    Text.TITLE -> {
                        current.titleSeen = true
                        current.title = text.toString().trim()
                    }
                    Text.DESCRIPTION -> {
                        current.descriptionSeen = true
                        current.description = text.toString().trim()
                    }
                }
                capturing = null
                text.setLength(0)
            } else if (depth == 2 && pending != null) {
                closeProgramme()
            }
            if (depth == 1) closedRoot = true
            depth -= 1
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (capturing != null) appendText(ch, start, length)
        }

        override fun ignorableWhitespace(ch: CharArray, start: Int, length: Int) {
            if (capturing != null) appendText(ch, start, length)
        }

        override fun skippedEntity(name: String?) {
            if (capturing != null) throw GuideSaxException(AddonGuideFailure.DOCUMENT)
        }

        /** parse() may re-wire the parser's resolver to this handler, so it refuses entities too. */
        override fun resolveEntity(publicId: String?, systemId: String?): org.xml.sax.InputSource? =
            throw GuideSaxException(AddonGuideFailure.DOCUMENT)

        /** Recoverable parser errors (for example undeclared entities) still fail the document. */
        override fun error(exception: SAXParseException) {
            throw GuideSaxException(AddonGuideFailure.DOCUMENT)
        }

        private fun openProgramme(attributes: Attributes) {
            val channel = attributes.getValue("channel")
                ?: throw GuideSaxException(AddonGuideFailure.DOCUMENT)
            if (channel !in ids) return // exact, case-sensitive; case-only near misses are skipped
            matchedAny = true
            val entry = Pending(channel)
            val start = attributes.getValue("start")
                ?: throw GuideSaxException(AddonGuideFailure.DOCUMENT)
            entry.startMs = parseXmltvTimeMs(start)
            attributes.getValue("stop")?.let { entry.stopMs = parseXmltvTimeMs(it) }
            pending = entry
        }

        private fun closeProgramme() {
            val entry = pending ?: return
            pending = null
            val title = entry.title
            if (!entry.titleSeen || title.isNullOrEmpty()) throw GuideSaxException(AddonGuideFailure.DOCUMENT)
            val start = entry.startMs ?: return // malformed times leave the entry unaccepted
            val stop = entry.stopMs ?: return // a missing stop (allowed by XMLTV) leaves no interval
            if (stop <= start || stop <= now - LOOKBACK_MS || start >= now + WINDOW_MS) return
            if (accepted.size >= limits.maxProgrammes) throw GuideSaxException(AddonGuideFailure.LIMIT)
            accepted += AddonGuideProgramme(entry.channelId, start, stop, title, entry.description.orEmpty())
        }

        private fun beginText(kind: Text) {
            capturing = kind
            text.setLength(0)
        }

        private fun appendText(ch: CharArray, start: Int, length: Int) {
            val cap = if (capturing == Text.TITLE) limits.maxTitleChars else limits.maxDescriptionChars
            if (text.length + length > cap) throw GuideSaxException(AddonGuideFailure.LIMIT)
            text.append(ch, start, length)
        }
    }

    private object RejectDtdLexicalHandler : LexicalHandler {
        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw GuideSaxException(AddonGuideFailure.DOCUMENT)
        }

        override fun endDTD() {}
        override fun startEntity(name: String?) {}
        override fun endEntity(name: String?) {}
        override fun startCDATA() {}
        override fun endCDATA() {}
        override fun comment(ch: CharArray?, start: Int, length: Int) {}
    }

    /** parse() closes its input; this wrapper keeps the gzip chain open for trailer checks. */
    private class NonClosingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        override fun close() {}
    }

    /** Counts bytes through [delegate] and aborts with [AddonGuideFailure.LIMIT] past [maxBytes]. */
    private class CountingInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var counted = 0L

        private fun count(read: Int) {
            counted += read
            if (counted > maxBytes) throw GuideFailureException(AddonGuideFailure.LIMIT)
        }

        override fun read(): Int {
            val value = delegate.read()
            if (value != -1) count(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = delegate.read(buffer, offset, length)
            if (read > 0) count(read)
            return read
        }

        override fun close() {
            delegate.close()
        }
    }

    private companion object {
        /** Whole-call deadline: connect, download and read are one bounded job. */
        private const val CALL_TIMEOUT_MS = 60_000L

        /** Wall-clock guard over the whole import: queueing, the call, download and parse. */
        private const val WALL_DEADLINE_MS = CALL_TIMEOUT_MS + 30_000L

        /**
         * Retain the bounded Guide lookback and anything starting up to 48 h ahead. The
         * presentation horizon is roughly 36–48 h, and trimming to it stays a display decision.
         */
        /** The Guide's two-hour lookback plus its half-hour alignment allowance. */
        private const val LOOKBACK_MS = 2L * 60 * 60 * 1000 + 30L * 60 * 1000
        private const val WINDOW_MS = 48L * 60 * 60 * 1000

        /** Whitespace tolerated between `</tv>` and the gzip trailer/EOF. */
        private const val MAX_TRAILING_BYTES = 4096

        private const val ROOT = "tv"

        private const val DISALLOW_DOCTYPE_FEATURE = "http://apache.org/xml/features/disallow-doctype-decl"

        private const val LEXICAL_HANDLER_PROPERTY = "http://xml.org/sax/properties/lexical-handler"

        private val HARDENING_FEATURES = listOf(
            DISALLOW_DOCTYPE_FEATURE to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
            XMLConstants.FEATURE_SECURE_PROCESSING to true,
        )
    }
}

/** Typed abort for stream-level bound violations (it is an [IOException] so it flows through SAX). */
private class GuideFailureException(val failure: AddonGuideFailure) : IOException(failure.name)

/** Typed abort for handler-level refusals (it is a [SAXException] so it stops the parse). */
private class GuideSaxException(val failure: AddonGuideFailure) : SAXException(failure.name)

/**
 * Strict XMLTV date: `YYYYMMDDHHMM[SS]`, optionally one space/tab and a `±HHMM` offset. A bare
 * time is UTC by policy (deterministic and the common convention), every offset is accepted and
 * converted to an absolute epoch, invalid calendars (bad month/day/hour, non-leap Feb 29) and
 * anything else are rejected. DST is handled the way XMLTV encodes it: per-entry offsets.
 */
private val XMLTV_TIME = Regex("(\\d{12}|\\d{14})(?:[ \\t]+([+-])(\\d{2})(\\d{2}))?")

private fun parseXmltvTimeMs(raw: String): Long? {
    val match = XMLTV_TIME.matchEntire(raw.trim()) ?: return null
    val digits = match.groupValues[1]
    val year = digits.substring(0, 4).toInt()
    val month = digits.substring(4, 6).toInt()
    val day = digits.substring(6, 8).toInt()
    val hour = digits.substring(8, 10).toInt()
    val minute = digits.substring(10, 12).toInt()
    val second = if (digits.length == 14) digits.substring(12, 14).toInt() else 0
    val local = try {
        LocalDateTime.of(year, month, day, hour, minute, second)
    } catch (_: DateTimeException) {
        return null
    }
    val offsetSeconds = if (match.groupValues[2].isEmpty()) {
        0
    } else {
        val sign = if (match.groupValues[2] == "-") -1 else 1
        val hours = match.groupValues[3].toInt()
        val minutes = match.groupValues[4].toInt()
        if (minutes > 59) return null
        sign * (hours * 3600 + minutes * 60)
    }
    val offset = try {
        ZoneOffset.ofTotalSeconds(offsetSeconds)
    } catch (_: DateTimeException) {
        return null
    }
    return local.toEpochSecond(offset) * 1000
}
