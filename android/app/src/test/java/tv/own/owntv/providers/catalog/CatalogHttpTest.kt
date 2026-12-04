package tv.own.owntv.providers.catalog

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.text.MessageFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogHttpTest {

    private class FakeProvider(private val reply: (Request) -> Response) : Interceptor {
        var calls = 0

        override fun intercept(chain: Interceptor.Chain): Response {
            calls++
            return reply(chain.request())
        }
    }

    private fun response(
        request: Request,
        code: Int,
        body: String,
        location: String? = null,
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("synthetic")
        .apply { location?.let { header("Location", it) } }
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun customResponse(request: Request, body: ResponseBody): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("synthetic")
        .body(body)
        .build()

    private fun byteResponse(
        request: Request,
        bytes: ByteArray,
        contentType: String,
    ): Response = customResponse(
        request,
        bytes.toResponseBody(contentType.toMediaType()),
    )

    /**
     * A body whose source can fail on read, whose close can fail, or whose declared length can be
     * inspected without reading the source.
     */
    private fun syntheticBody(
        bytes: ByteArray = ByteArray(0),
        mediaType: MediaType? = "application/json".toMediaType(),
        declaredLength: Long = -1L,
        readError: IOException? = null,
        closeError: IOException? = null,
        onRead: () -> Unit = {},
    ): ResponseBody {
        var offset = 0
        val bufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                onRead()
                readError?.let { throw it }
                if (offset >= bytes.size) return -1L
                val count = minOf(byteCount, (bytes.size - offset).toLong()).toInt()
                sink.write(bytes, offset, count)
                offset += count
                return count.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {
                closeError?.let { throw it }
            }
        }.buffer()
        return object : ResponseBody() {
            override fun contentType(): MediaType? = mediaType

            override fun contentLength(): Long = declaredLength

            override fun source(): BufferedSource = bufferedSource

            override fun close() {
                closeError?.let { throw it }
                super.close()
            }
        }
    }

    private fun read(
        provider: FakeProvider,
        maxBytes: Long = 4L * 1024L * 1024L,
    ): String = runBlocking {
        CatalogHttp(OkHttpClient.Builder().addInterceptor(provider).build())
            .read(Request.Builder().url("https://catalog.invalid/read").build(), maxBytes)
    }

    @Test
    fun `reads a bounded successful body`() {
        val provider = FakeProvider { request -> response(request, 200, """{"ok":true}""") }

        assertEquals("""{"ok":true}""", read(provider))
        assertEquals(1, provider.calls)
    }

    @Test
    fun `fails when the body exceeds the caller's ceiling`() {
        val provider = FakeProvider { request -> response(request, 200, "0123456789") }

        val error = runCatching { read(provider, maxBytes = 8) }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("catalog response too large", error?.message)
    }

    @Test
    fun `rejects a known oversized content length before reading the source`() {
        val reads = AtomicInteger()
        val provider = FakeProvider { request ->
            customResponse(
                request,
                syntheticBody(
                    declaredLength = 64L,
                    closeError = IOException("https://provider.invalid/close?token=synthetic"),
                    onRead = { reads.incrementAndGet() },
                ),
            )
        }

        val error = runCatching { read(provider, maxBytes = 8) }.exceptionOrNull()

        assertEquals("catalog response too large", error?.message)
        assertEquals(0, reads.get())
        assertTrue(error?.suppressed?.isEmpty() == true)
        assertNull(error?.cause)
    }

    @Test
    fun `body read and close failures are sanitized`() {
        val sensitive = "https://provider.invalid/live?token=synthetic-secret"
        val readFailure = FakeProvider { request ->
            customResponse(
                request,
                syntheticBody(readError = IOException(sensitive)),
            )
        }
        val closeFailure = FakeProvider { request ->
            customResponse(
                request,
                syntheticBody(closeError = IOException(sensitive)),
            )
        }

        val readError = runCatching { read(readFailure) }.exceptionOrNull()
        val closeError = runCatching { read(closeFailure) }.exceptionOrNull()

        assertEquals("catalog request failed", readError?.message)
        assertEquals("catalog request failed", closeError?.message)
        assertTrue(readError?.message?.contains("provider.invalid") == false)
        assertTrue(closeError?.message?.contains("synthetic-secret") == false)
    }

    @Test
    fun `bounded bodies still honor BOM and declared charset`() {
        val text = """{"name":"café"}"""
        val utf8WithBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            text.toByteArray(Charsets.UTF_8)
        val latin1 = text.toByteArray(Charsets.ISO_8859_1)
        val bomProvider = FakeProvider { request ->
            byteResponse(request, utf8WithBom, "application/json; charset=utf-8")
        }
        val latin1Provider = FakeProvider { request ->
            byteResponse(request, latin1, "application/json; charset=iso-8859-1")
        }

        assertEquals(text, read(bomProvider))
        assertEquals(text, read(latin1Provider))
    }

    @Test
    fun `non-success responses produce sanitized failures`() {
        val forbidden = FakeProvider { request -> response(request, 403, "secret upstream body") }
        val redirect = FakeProvider { request ->
            response(request, 302, "", location = "https://other.invalid/credentialed")
        }

        val forbiddenError = runCatching { read(forbidden) }.exceptionOrNull()
        val redirectError = runCatching { read(redirect) }.exceptionOrNull()

        assertEquals("catalog request failed (HTTP 403)", forbiddenError?.message)
        assertEquals("catalog request failed (HTTP 302)", redirectError?.message)
        assertEquals(1, redirect.calls)
        assertTrue(forbiddenError?.message?.contains("catalog.invalid") == false)
    }

    @Test
    fun `does not follow a redirect to another target`() {
        val targets = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/start") { exchange ->
                exchange.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/target")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/target") { exchange ->
                targets.incrementAndGet()
                val body = "{}".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
                exchange.close()
            }
            start()
        }
        try {
            val error = runCatching {
                runBlocking {
                    CatalogHttp(OkHttpClient()).read(
                        Request.Builder()
                            .url("http://127.0.0.1:${server.address.port}/start")
                            .build(),
                    )
                }
            }.exceptionOrNull()

            assertTrue(error is IOException)
            assertEquals(0, targets.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `coroutine deadline covers time queued in the dispatcher`() {
        val entered = CountDownLatch(1)
        val provider = FakeProvider { request ->
            entered.countDown()
            Thread.sleep(1_500)
            response(request, 200, """{"ok":true}""")
        }
        val client = OkHttpClient.Builder()
            // One dispatcher slot so the second call really queues behind the first.
            .dispatcher(Dispatcher().apply { maxRequests = 1 })
            .addInterceptor(provider)
            .build()
        val http = CatalogHttp(client, timeoutMillis = 150)
        val request = Request.Builder().url("https://catalog.invalid/read").build()

        runBlocking {
            val first = async(Dispatchers.IO) { runCatching { http.read(request) } }
            assertTrue("first call did not start", entered.await(2, TimeUnit.SECONDS))

            val startedAt = System.nanoTime()
            val queued = runCatching { http.read(request) }
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertTrue("queued read must fail at its deadline", queued.isFailure)
            assertEquals("catalog request failed", queued.exceptionOrNull()?.message)
            assertTrue(
                "queued read waited ${elapsedMillis}ms, past its 150ms deadline",
                elapsedMillis < 900,
            )
            first.await()
        }
    }

    @Test
    fun `caller cancellation is preserved and fixed failures stay fixed`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = FakeProvider { request ->
            started.countDown()
            release.await()
            response(request, 200, """{"ok":true}""")
        }
        val http = CatalogHttp(
            OkHttpClient.Builder().addInterceptor(provider).build(),
            timeoutMillis = 10_000,
        )
        val request = Request.Builder().url("https://catalog.invalid/read").build()

        runBlocking {
            val job = launch(Dispatchers.IO) { http.read(request) }
            assertTrue("call did not start", started.await(2, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue("caller cancellation must not become a timeout failure", job.isCancelled)
            release.countDown()
        }
    }

    @Test
    fun `operational diagnostics keep only the status and category`() {
        val records = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() {}

            override fun close() {}
        }
        val logger = Logger.getLogger(CatalogHttp::class.java.name)
        val previousLevel = logger.level
        logger.addHandler(handler)
        logger.level = Level.ALL
        try {
            val provider = FakeProvider { request ->
                response(request, 403, """{"secret":"https://provider.invalid/?token=x"}""")
            }
            val error = runCatching { read(provider) }.exceptionOrNull()
            assertEquals("catalog request failed (HTTP 403)", error?.message)
        } finally {
            logger.removeHandler(handler)
            logger.level = previousLevel
        }

        val record = records.single()
        val parameters = record.parameters ?: emptyArray()
        val message = MessageFormat.format(record.message, *parameters)
        assertTrue(message, message.contains("status=403"))
        assertTrue(message, message.contains("category=http"))
        assertFalse(message, message.contains("catalog.invalid"))
        assertFalse(message, message.contains("provider.invalid"))
        assertFalse(message, message.contains("token"))
        assertFalse(message, message.contains("secret"))
        assertNull(record.thrown)
    }
}
