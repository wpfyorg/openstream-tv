package tv.own.owntv.features.addons

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline importer tests. Every HTTP response is synthetic (an app interceptor short-circuits the
 * chain, so no socket is ever opened), every feed is built in memory, and the clock is fixed.
 */
class AddonGuideImporterTest {

    private class Fixture(
        private val status: Int = 200,
        private val body: ByteArray = ByteArray(0),
        private val contentType: String = "application/xml",
        private val headers: List<Pair<String, String>> = emptyList(),
        private val failure: IOException? = null,
    ) : Interceptor {
        val calls = AtomicInteger()
        val requests = CopyOnWriteArrayList<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            calls.incrementAndGet()
            requests += chain.request()
            failure?.let { throw it }
            val builder = Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("synthetic")
                .body(body.toResponseBody(contentType.toMediaType()))
            for ((name, value) in headers) builder.header(name, value)
            return builder.build()
        }
    }

    private val url: HttpUrl = "https://guide.example/epg.xml".toHttpUrl()
    private val now: Long = Instant.parse("2024-07-16T12:00:00Z").toEpochMilli()

    private fun importer(fixture: Fixture, limits: AddonGuideLimits? = null): AddonGuideImporter {
        val client = OkHttpClient.Builder()
            .callTimeout(5, TimeUnit.SECONDS)
            .addInterceptor(fixture)
            .build()
        return if (limits == null) AddonGuideImporter(client) else AddonGuideImporter(client, limits)
    }

    private fun fetch(
        fixture: Fixture,
        ids: Set<String> = setOf("us.abc"),
        limits: AddonGuideLimits? = null,
        now: Long = this.now,
    ): AddonGuideImport = runBlocking { importer(fixture, limits).fetch(url, ids, now) }

    // ----- feed helpers -----

    private fun feed(vararg programmes: String, channels: String = ""): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<tv generator-info-name=\"fixture\" generator-info-url=\"https://guide.example\">\n")
        append(channels)
        programmes.forEach { append(it).append('\n') }
        append("</tv>\n")
    }

    private fun channel(id: String): String = buildString {
        append("<channel id=\"$id\">")
        append("<display-name lang=\"en\">Display $id</display-name>")
        append("<url>https://channels.example/$id</url>")
        append("<icon src=\"https://logo.example/$id.png\"/>")
        append("</channel>")
    }

    private fun programme(
        channel: String,
        start: String,
        stop: String?,
        title: String = "Title",
        desc: String? = null,
        extraAttributes: String = "",
        extraChildren: String = "",
    ): String = buildString {
        append("<programme channel=\"$channel\" start=\"$start\"")
        if (stop != null) append(" stop=\"$stop\"")
        append(" catchup-id=\"cx:$channel\"$extraAttributes>")
        append("<title lang=\"en\">$title</title>")
        if (desc != null) append("<desc lang=\"en\">$desc</desc>")
        append(extraChildren)
        append("</programme>")
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun flippedLastByte(bytes: ByteArray): ByteArray =
        bytes.copyOf().also { copy -> copy[copy.size - 1] = (copy[copy.size - 1].toInt() xor 0x55).toByte() }

    private fun dropped(bytes: ByteArray, count: Int): ByteArray = bytes.copyOfRange(0, bytes.size - count)

    private fun utc(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun ready(result: AddonGuideImport): AddonGuideImport.Ready =
        result as? AddonGuideImport.Ready ?: error("expected Ready, got $result")

    private fun failed(result: AddonGuideImport): AddonGuideImport.Failed =
        result as? AddonGuideImport.Failed ?: error("expected Failed, got $result")

    // ----- one bounded, credential-free request -----

    @Test fun `empty bindings issue no request`() {
        val fixture = Fixture(body = feed().toByteArray())
        val result = fetch(fixture, ids = emptySet())
        assertEquals(AddonGuideFailure.NO_BINDINGS, failed(result).failure)
        assertEquals(0, fixture.calls.get())
    }

    @Test fun `successful import issues exactly one credential-free gzip GET`() {
        val feed = feed(
            // In-progress (started before now, ends after) is retained.
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "News"),
            // Future inside the 48 h window is retained.
            programme("us.abc", "20240717000000 +0000", "20240717010000 +0000", title = "Late Show", desc = "Episode 2"),
            // A case-only near miss must never match the exact ID.
            programme("us.abc".uppercase(), "20240716120000 +0000", "20240716140000 +0000", title = "Wrong Case"),
            // Unrelated channels are skipped.
            programme("Other.tv", "20240716120000 +0000", "20240716140000 +0000", title = "Other"),
            channels = channel("us.abc") + channel("Other.tv"),
        )
        val fixture = Fixture(body = gzip(feed.toByteArray()), contentType = "application/xml")
        val result = fetch(fixture)

        val ready = ready(result)
        assertEquals(
            listOf(
                AddonGuideProgramme("us.abc", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T13:00:00Z"), "News"),
                AddonGuideProgramme(
                    "us.abc", utc("2024-07-17T00:00:00Z"), utc("2024-07-17T01:00:00Z"),
                    "Late Show", "Episode 2",
                ),
            ),
            ready.programmes,
        )
        assertEquals(1, fixture.calls.get())
        val request = fixture.requests.single()
        assertEquals("GET", request.method)
        assertEquals(url, request.url)
        assertEquals("gzip", request.header("Accept-Encoding"))
        assertTrue(request.headers.names().none { it.equals("Authorization", ignoreCase = true) })
        assertTrue(request.headers.names().none { it.equals("Cookie", ignoreCase = true) })
    }

    @Test fun `file gzip and http content-encoding gzip follow the same capped path`() {
        val feed = feed(programme("us.abc", "20240716113000 +0000", "20240716140000 +0000"))
        val gzipped = gzip(feed.toByteArray())
        val fileBody = fetch(Fixture(body = gzipped, contentType = "application/gzip"))
        assertEquals(
            AddonGuideImport.Ready(
                listOf(AddonGuideProgramme("us.abc", utc("2024-07-16T11:30:00Z"), utc("2024-07-16T14:00:00Z"), "Title")),
            ),
            fileBody,
        )
        val httpBody = fetch(
            Fixture(body = gzipped, headers = listOf("Content-Encoding" to "gzip")),
        )
        assertEquals(fileBody, httpBody)
    }

    @Test fun `plain body and trailing whitespace after the root are accepted`() {
        val feed = feed(programme("us.abc", "20240716113000 +0000", "20240716140000 +0000")) + "   \n"
        assertEquals(
            AddonGuideImport.Ready(
                listOf(AddonGuideProgramme("us.abc", utc("2024-07-16T11:30:00Z"), utc("2024-07-16T14:00:00Z"), "Title")),
            ),
            fetch(Fixture(body = feed.toByteArray())),
        )
    }

    // ----- no redirects, transport failures -----

    @Test fun `redirects are never followed`() {
        val fixture = Fixture(status = 302, headers = listOf("Location" to "https://elsewhere.example/epg.xml"))
        val result = fetch(fixture)
        assertEquals(AddonGuideFailure.NETWORK, failed(result).failure)
        assertEquals(1, fixture.calls.get())
    }

    @Test fun `server errors and io failures map to network`() {
        assertEquals(AddonGuideFailure.NETWORK, failed(fetch(Fixture(status = 500))).failure)
        assertEquals(AddonGuideFailure.NETWORK, failed(fetch(Fixture(status = 404))).failure)
        assertEquals(
            AddonGuideFailure.NETWORK,
            failed(fetch(Fixture(failure = IOException("connection reset")))).failure,
        )
    }

    // ----- document failures: strict full document, no early rows rescue -----

    @Test fun `truncated xml inside a programme fails despite earlier good rows`() {
        val partial = feed(
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "News"),
        ).removeSuffix("</tv>\n") + "<programme channel=\"us.abc\" start=\"20240716140"
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = partial.toByteArray()))).failure)
    }

    @Test fun `xml cut after the last complete programme still fails`() {
        val partial = feed(
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "News"),
        ).removeSuffix("</tv>\n")
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = partial.toByteArray()))).failure)
    }

    @Test fun `corrupt gzip trailer fails after good rows`() {
        val feed = feed(
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "News"),
        )
        val corrupt = flippedLastByte(gzip(feed.toByteArray()))
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = corrupt))).failure)
    }

    @Test fun `truncated gzip fails after good rows`() {
        val feed = feed(
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "News"),
        )
        val truncated = dropped(gzip(feed.toByteArray()), 24)
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = truncated))).failure)
    }

    @Test fun `doctype and entities are rejected`() {
        val external = "<?xml version=\"1.0\"?><!DOCTYPE tv SYSTEM \"https://evil.example/tv.dtd\">" +
            "<tv><programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
            "<title>T</title></programme></tv>"
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = external.toByteArray()))).failure)

        val internal = "<?xml version=\"1.0\"?><!DOCTYPE tv [<!ENTITY xxe SYSTEM \"file:///etc/hostname\">]>" +
            "<tv><programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
            "<title>&xxe;</title></programme></tv>"
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = internal.toByteArray()))).failure)

        val laughs = "<?xml version=\"1.0\"?><!DOCTYPE tv [<!ENTITY a \"aaaaaaaaaaaaaaaa\">" +
            "<!ENTITY b \"&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;\">]>" +
            "<tv><programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
            "<title>&b;&b;</title></programme></tv>"
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = laughs.toByteArray()))).failure)
    }

    @Test fun `undeclared entities outside any dtd fail the document`() {
        val entity = "<?xml version=\"1.0\"?><tv>" +
            "<programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
            "<title>News &notdeclared; roundup</title></programme></tv>"
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = entity.toByteArray()))).failure)
    }

    @Test fun `wrong root, junk after the root and empty bodies fail`() {
        assertEquals(
            AddonGuideFailure.DOCUMENT,
            failed(fetch(Fixture(body = "<html><body>no</body></html>".toByteArray()))).failure,
        )
        val junk = feed(programme("us.abc", "20240716110000 +0000", "20240716130000 +0000")) + "<extra/>"
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = junk.toByteArray()))).failure)
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = ByteArray(0)))).failure)
        assertEquals(
            AddonGuideFailure.DOCUMENT,
            failed(fetch(Fixture(body = "<?xml version=\"1.0\"?><!-- comment only -->".toByteArray()))).failure,
        )
    }

    @Test fun `unsupported content encodings and header-body mismatches fail`() {
        assertEquals(
            AddonGuideFailure.DOCUMENT,
            failed(fetch(Fixture(headers = listOf("Content-Encoding" to "br")))).failure,
        )
        assertEquals(
            AddonGuideFailure.DOCUMENT,
            failed(
                fetch(
                    Fixture(
                        body = feed(programme("us.abc", "20240716110000 +0000", "20240716130000 +0000")).toByteArray(),
                        headers = listOf("Content-Encoding" to "gzip"),
                    ),
                ),
            ).failure,
        )
    }

    @Test fun `nested extension titles cannot replace direct programme title`() {
        val feed = feed(
            "<programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
                "<extension><title>Wrong extension title</title></extension><title>Actual title</title></programme>",
        )
        assertEquals(
            listOf(AddonGuideProgramme("us.abc", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T13:00:00Z"), "Actual title")),
            ready(fetch(Fixture(body = feed.toByteArray()))).programmes,
        )
    }

    @Test fun `matched programmes must be complete entries`() {
        // Missing start attribute (required by XMLTV) on a bound channel.
        val noStart = feed("<programme channel=\"us.abc\" stop=\"20240716130000 +0000\"><title>T</title></programme>")
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = noStart.toByteArray()))).failure)

        // A matched programme without a title child (required by XMLTV).
        val noTitle = feed("<programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\"/>")
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = noTitle.toByteArray()))).failure)

        // Mixed content inside the retained title.
        val mixed = feed(
            "<programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
                "<title>T<inner>x</inner></title></programme>",
        )
        assertEquals(AddonGuideFailure.DOCUMENT, failed(fetch(Fixture(body = mixed.toByteArray()))).failure)
    }

    // ----- limits -----

    @Test fun `default bounds match the documented policy`() {
        val limits = AddonGuideLimits()
        assertEquals(8L * 1024 * 1024, limits.maxCompressedBytes)
        assertEquals(32L * 1024 * 1024, limits.maxExpandedBytes)
        assertEquals(32, limits.maxDepth)
        assertEquals(512, limits.maxTitleChars)
        assertEquals(2048, limits.maxDescriptionChars)
        assertEquals(12_000, limits.maxProgrammes)
    }

    @Test fun `oversized expanded documents fail with limit`() {
        val feed = feed(
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "News"),
        )
        val limits = AddonGuideLimits(maxExpandedBytes = 128)
        assertEquals(AddonGuideFailure.LIMIT, failed(fetch(Fixture(body = feed.toByteArray()), limits = limits)).failure)
    }

    @Test fun `oversized gzip fails on the compressed cap before inflation`() {
        val feed = feed(programme("us.abc", "20240716110000 +0000", "20240716130000 +0000"))
        val limits = AddonGuideLimits(maxCompressedBytes = 16)
        assertEquals(
            AddonGuideFailure.LIMIT,
            failed(fetch(Fixture(body = gzip(feed.toByteArray())), limits = limits)).failure,
        )
    }

    @Test fun `unbounded text nodes fail with limit`() {
        val longTitle = "x".repeat(64)
        val feed = feed(programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = longTitle))
        val limits = AddonGuideLimits(maxTitleChars = 32)
        assertEquals(AddonGuideFailure.LIMIT, failed(fetch(Fixture(body = feed.toByteArray()), limits = limits)).failure)
    }

    @Test fun `retained programme count is capped`() {
        val feed = feed(
            programme("us.abc", "20240716120000 +0000", "20240716120030 +0000"),
            programme("us.abc", "20240716120030 +0000", "20240716120100 +0000"),
            programme("us.abc", "20240716120100 +0000", "20240716120130 +0000"),
        )
        val limits = AddonGuideLimits(maxProgrammes = 2)
        assertEquals(AddonGuideFailure.LIMIT, failed(fetch(Fixture(body = feed.toByteArray()), limits = limits)).failure)
    }

    @Test fun `deep nesting fails at the depth bound`() {
        val nested = buildString {
            append("<?xml version=\"1.0\"?><tv><channel id=\"us.abc\">")
            repeat(40) { append("<n$it>") }
            repeat(40) { append("</n${39 - it}>") }
            append("</channel></tv>")
        }
        assertEquals(AddonGuideFailure.LIMIT, failed(fetch(Fixture(body = nested.toByteArray()))).failure)
    }

    // ----- matching and the time window -----

    @Test fun `valid feed without exact ids fails with no match`() {
        val feed = feed(
            programme("us.abc".uppercase(), "20240716110000 +0000", "20240716130000 +0000"),
            programme("unrelated.tv", "20240716110000 +0000", "20240716130000 +0000"),
            channels = channel("us.abc".uppercase()),
        )
        assertEquals(AddonGuideFailure.NO_MATCH, failed(fetch(Fixture(body = feed.toByteArray()))).failure)
    }

    @Test fun `exact ids outside the window fail with no window, even with case-only live entries`() {
        val past = feed(
            programme("us.abc", "20240716080000 +0000", "20240716090000 +0000"),
            // A case-only variant with a perfectly current entry must not rescue the import.
            programme("USA.ABC", "20240716120000 +0000", "20240716140000 +0000"),
        )
        assertEquals(AddonGuideFailure.NO_WINDOW, failed(fetch(Fixture(body = past.toByteArray()))).failure)

        val boundary = feed(
            // Ends at the lookback boundary and starts at the future boundary: both excluded.
            programme("us.abc", "20240716090000 +0000", "20240716093000 +0000"),
            programme("us.abc", "20240718120000 +0000", "20240718130000 +0000"),
        )
        assertEquals(AddonGuideFailure.NO_WINDOW, failed(fetch(Fixture(body = boundary.toByteArray()))).failure)
    }

    @Test fun `recent lookback is retained while older and beyond-horizon entries are dropped`() {
        val feed = feed(
            // Ended within the Guide's two-hour lookback.
            programme("us.abc", "20240716090000 +0000", "20240716110000 +0000", title = "Recent"),
            // Ended before the bounded lookback.
            programme("us.abc", "20240716080000 +0000", "20240716090000 +0000", title = "Old"),
            // In progress.
            programme("us.abc", "20240716110000 +0000", "20240716130000 +0000", title = "Now"),
            // Starts exactly at the horizon edge (excluded).
            programme("us.abc", "20240718120000 +0000", "20240718130000 +0000", title = "Edge"),
            // Starts far beyond the horizon.
            programme("us.abc", "20240720120000 +0000", "20240720130000 +0000", title = "Far"),
        )
        val result = fetch(Fixture(body = feed.toByteArray()))
        assertEquals(
            listOf(
                AddonGuideProgramme("us.abc", utc("2024-07-16T09:00:00Z"), utc("2024-07-16T11:00:00Z"), "Recent"),
                AddonGuideProgramme("us.abc", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T13:00:00Z"), "Now"),
            ),
            ready(result).programmes,
        )
    }

    @Test fun `multiple bound ids keep deterministic sorted output`() {
        val feed = feed(
            programme("us.abc", "20240716140000 +0000", "20240716150000 +0000", title = "A"),
            programme("in.dd", "20240716110000 +0000", "20240716123000 +0000", title = "B"),
            programme("us.abc", "20240716110000 +0000", "20240716123000 +0000", title = "C"),
            programme("no.match", "20240716110000 +0000", "20240716120000 +0000", title = "D"),
        )
        val result = fetch(fixture = Fixture(body = feed.toByteArray()), ids = setOf("us.abc", "in.dd"))
        assertEquals(
            listOf(
                AddonGuideProgramme("in.dd", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T12:30:00Z"), "B"),
                AddonGuideProgramme("us.abc", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T12:30:00Z"), "C"),
                AddonGuideProgramme("us.abc", utc("2024-07-16T14:00:00Z"), utc("2024-07-16T15:00:00Z"), "A"),
            ),
            ready(result).programmes,
        )
    }

    @Test fun `unusable times on a bound channel are skipped, not fatal`() {
        val feed = feed(
            // ISO "Z" style is not XMLTV; a bad month is invalid; a missing stop has no interval.
            programme("us.abc", "20240716110000Z", "20240716130000Z", title = "Zulu"),
            programme("us.abc", "20241316110000 +0000", "20240716130000 +0000", title = "Bad month"),
            programme("us.abc", "20240716110000 +0000", null, title = "No stop"),
            programme("us.abc", "20240716140000 +0000", "20240716130000 +0000", title = "Negative"),
            programme("us.abc", "20240716150000 +0000", "20240716160000 +0000", title = "Good"),
        )
        val result = fetch(Fixture(body = feed.toByteArray()))
        assertEquals(
            listOf(AddonGuideProgramme("us.abc", utc("2024-07-16T15:00:00Z"), utc("2024-07-16T16:00:00Z"), "Good")),
            ready(result).programmes,
        )
    }

    // ----- strict XMLTV times, offsets and DST -----

    @Test fun `all valid timezone offsets and minute precision convert exactly`() {
        val feed = feed(
            // 17:00 +0530 == 11:30 UTC (in progress at now).
            programme("us.abc", "20240716170000 +0530", "20240716183000 +0530", title = "India"),
            // 05:00 -0800 == 13:00 UTC (future inside the window).
            programme("us.abc", "20240716050000 -0800", "20240716060000 -0800", title = "Pacific"),
            // A bare time is UTC by policy.
            programme("us.abc", "20240716140000", "20240716150000", title = "Bare"),
            // Minute precision without seconds.
            programme("us.abc", "202407161600 +0000", "202407161630 +0000", title = "Minutes"),
        )
        val result = fetch(Fixture(body = feed.toByteArray()))
        assertEquals(
            listOf(
                AddonGuideProgramme("us.abc", utc("2024-07-16T11:30:00Z"), utc("2024-07-16T13:00:00Z"), "India"),
                AddonGuideProgramme("us.abc", utc("2024-07-16T13:00:00Z"), utc("2024-07-16T14:00:00Z"), "Pacific"),
                AddonGuideProgramme("us.abc", utc("2024-07-16T14:00:00Z"), utc("2024-07-16T15:00:00Z"), "Bare"),
                AddonGuideProgramme("us.abc", utc("2024-07-16T16:00:00Z"), utc("2024-07-16T16:30:00Z"), "Minutes"),
            ),
            ready(result).programmes,
        )
    }

    @Test fun `dst transition entries keep real durations across offset changes`() {
        val dstNow = Instant.parse("2024-10-26T12:00:00Z").toEpochMilli()
        // CEST 01:00 (+0200) to CET 02:00 (+0100) across the 2024-10-27 switch: two real hours.
        val feed = feed(
            programme("us.abc", "20241027010000 +0200", "20241027020000 +0100", title = "Switch"),
        )
        val result = fetch(Fixture(body = feed.toByteArray()), now = dstNow)
        assertEquals(
            listOf(
                AddonGuideProgramme("us.abc", utc("2024-10-26T23:00:00Z"), utc("2024-10-27T01:00:00Z"), "Switch"),
            ),
            ready(result).programmes,
        )
    }

    // ----- the importer never parses playback, catch-up or logo data -----

    @Test fun `catch-up, url and icon payload is ignored without failing the import`() {
        val feed = feed(
            programme(
                "us.abc",
                "20240716110000 +0000",
                "20240716130000 +0000",
                title = "News",
                desc = "Daily news",
                extraChildren = "<category lang=\"en\">News</category>" +
                    "<icon src=\"https://logo.example/epg.png\"/>" +
                    "<url>https://catchup.example/play.m3u8</url>" +
                    "<episode-num system=\"onscreen\">S1E2</episode-num>",
            ),
            channels = channel("us.abc"),
        )
        val result = fetch(Fixture(body = feed.toByteArray()))
        assertEquals(
            listOf(
                AddonGuideProgramme(
                    "us.abc", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T13:00:00Z"),
                    "News", "Daily news",
                ),
            ),
            ready(result).programmes,
        )
    }

    @Test fun `only the first title and description of an entry are retained`() {
        val feed = feed(
            "<programme channel=\"us.abc\" start=\"20240716110000 +0000\" stop=\"20240716130000 +0000\">" +
                "<title lang=\"de\">Erste</title><title lang=\"en\">Second</title>" +
                "<desc lang=\"de\">Beschreibung</desc><desc lang=\"en\">Description</desc>" +
                "</programme>",
        )
        val result = fetch(Fixture(body = feed.toByteArray()))
        assertEquals(
            listOf(
                AddonGuideProgramme(
                    "us.abc", utc("2024-07-16T11:00:00Z"), utc("2024-07-16T13:00:00Z"),
                    "Erste", "Beschreibung",
                ),
            ),
            ready(result).programmes,
        )
    }
}
