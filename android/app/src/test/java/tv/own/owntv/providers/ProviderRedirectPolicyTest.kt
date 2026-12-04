package tv.own.owntv.providers

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.providers.airtel.AirtelDeviceIdentity
import tv.own.owntv.providers.airtel.AirtelXstreamAdapter
import tv.own.owntv.providers.fastway.FastwayAdapter
import tv.own.owntv.providers.jiotv.JioTvAdapter
import tv.own.owntv.providers.jiotvplus.JioTvPlusAdapter
import tv.own.owntv.providers.jiotvplus.JioTvPlusDevice

class ProviderRedirectPolicyTest {
    private class LoopbackFixture {
        private val redirects = AtomicInteger()
        private val targets = AtomicInteger()
        var targetMethod: String? = null
        var targetBody: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                when (exchange.requestURI.path) {
                    "/start" -> {
                        redirects.incrementAndGet()
                        exchange.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/target")
                        exchange.sendResponseHeaders(307, -1)
                    }
                    "/target" -> {
                        targets.incrementAndGet()
                        targetMethod = exchange.requestMethod
                        targetBody = exchange.requestBody.bufferedReader().use { it.readText() }
                        val body = "{}".toByteArray()
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                    else -> exchange.sendResponseHeaders(404, -1)
                }
                exchange.close()
            }
            start()
        }
        val url: String get() = "http://127.0.0.1:${server.address.port}/start"
        val redirectCount: Int get() = redirects.get()
        val targetCount: Int get() = targets.get()
        fun close() = server.stop(0)
    }

    /** Rebase only this adapter call onto loopback; proceed invokes OkHttp's actual redirect engine. */
    private fun client(url: String, seen: (okhttp3.Request) -> Unit = {}): OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(true)
            .followSslRedirects(true)
            .callTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                seen(request)
                chain.proceed(request.newBuilder().url(url).build())
            })
            .build()

    @Test fun `JioTV JioTV plus and Airtel adapters refuse loopback 307`() = runBlocking {
        val actions: List<suspend (OkHttpClient) -> Unit> = listOf(
            { http -> JioTvAdapter(http, deviceId = "test-device").requestOtp("9120031376"); Unit },
            { http -> JioTvPlusAdapter(http, device = JioTvPlusDevice("0123456789abcdef")).requestOtp("9120031376"); Unit },
            { http -> AirtelXstreamAdapter(http, device = AirtelDeviceIdentity("test-id", "test", "model", 34)).requestOtp("9120031376"); Unit },
        )
        actions.forEach { action ->
            val fixture = LoopbackFixture()
            try {
                action(client(fixture.url))
                assertEquals(1, fixture.redirectCount)
                assertEquals(0, fixture.targetCount)
            } finally { fixture.close() }
        }
    }

    @Test fun `Fastway refuses method preserving 307 without forwarding synthetic password`() = runBlocking {
        val fixture = LoopbackFixture()
        val observed = mutableListOf<Pair<String, String?>>()
        try {
            FastwayAdapter(client(fixture.url, seen = { req -> observed += req.method to req.header("Content-Type") }), requestTimeoutMillis = 2_000)
                .signInWithPassword("fixture-user", "synthetic-password-only")
            assertEquals("POST", observed.single().first)
            assertEquals(1, fixture.redirectCount)
            assertEquals(0, fixture.targetCount)
        } finally { fixture.close() }
    }

    @Test fun `positive control follows same loopback 307`() {
        val fixture = LoopbackFixture()
        try {
            val response = client(fixture.url).newCall(Request.Builder().url("http://127.0.0.1:${fixture.server.address.port}/start").post("synthetic-control-body".toRequestBody()).build()).execute()
            response.close()
            assertEquals(1, fixture.redirectCount)
            assertEquals(1, fixture.targetCount)
            assertEquals("POST", fixture.targetMethod)
            assertEquals("synthetic-control-body", fixture.targetBody)
        } finally { fixture.close() }
    }
}
