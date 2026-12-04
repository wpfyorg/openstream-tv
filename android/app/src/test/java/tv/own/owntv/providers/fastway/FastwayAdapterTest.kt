package tv.own.owntv.providers.fastway

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult

class FastwayAdapterTest {

    private class ScriptedHttp(private val respond: (Request) -> Response) : Interceptor {
        val requests = mutableListOf<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            synchronized(requests) { requests += request }
            return respond(request)
        }
    }

    private fun response(code: Int, body: String, location: String? = null): Response =
        response(code, body.toResponseBody("application/json".toMediaType()), location)

    private fun response(code: Int, body: ResponseBody, location: String? = null): Response {
        val builder = Response.Builder()
            .request(Request.Builder().url("http://fwlivetvapp.netplus.co.in:8080/apiv2/credentials/loginMini").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body)
        if (location != null) builder.header("Location", location)
        return builder.build()
    }

    /**
     * A login reply padded well past the adapter's 256 KiB cap. [knownLength] false drops the
     * `Content-Length` so the response is chunked and the cap must be enforced while streaming.
     * Without the cap this body parses as a successful login, so a regression fails loudly.
     */
    private fun oversizedBody(knownLength: Boolean): ResponseBody {
        val json =
            """{"status_code":200,"response_object":[{"access_token":"opaque-token"}],""" +
                """"padding":"${"x".repeat(256 * 1024)}"}"""
        val bytes = Buffer().writeUtf8(json)
        val size = bytes.size
        return object : ResponseBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength(): Long = if (knownLength) size else -1L
            override fun source(): BufferedSource = bytes
        }
    }

    private fun adapter(
        http: ScriptedHttp,
        timeoutMillis: Long = 20_000L,
        now: () -> Long = { 1_700_000_000_000L },
    ): FastwayAdapter = FastwayAdapter(
        OkHttpClient.Builder().addInterceptor(http).build(),
        clock = now,
        requestTimeoutMillis = timeoutMillis,
    )

    private fun Request.bodyText(): String {
        val buffer = Buffer()
        body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun `password sign in returns the encrypted-session payload and posts the native login body`() = runBlocking {
        val http = ScriptedHttp {
            response(200, """{"status_code":200,"response_object":[{"access_token":"opaque-token"}]}""")
        }

        val result = adapter(http).signInWithPassword("  fastuser ", "secret-pass")

        assertTrue(result is ProviderLoginResult.Authenticated)
        val session = (result as ProviderLoginResult.Authenticated).session
        assertEquals(ProviderId.FASTWAY, session.provider)
        assertEquals(
            setOf("username", "password", "access_token", "device_boxid", "device_mac"),
            session.credentials.keys,
        )
        assertEquals("fastuser", session.credentials.value("username"))
        assertEquals("secret-pass", session.credentials.value("password"))
        assertEquals("opaque-token", session.credentials.value("access_token"))
        assertTrue(session.credentials.value("device_boxid")!!.matches(Regex("[0-9a-f]{32}")))
        assertTrue(session.credentials.value("device_mac")!!.matches(Regex("[0-9a-f]{12}")))
        assertEquals(1_700_000_000_000L, session.issuedAtEpochMillis)
        assertNull(session.expiresAtEpochMillis)

        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals(
            "http://fwlivetvapp.netplus.co.in:8080/apiv2/credentials/loginMini",
            request.url.toString(),
        )
        assertTrue(request.header("Content-Type").orEmpty().startsWith("application/json"))
        val sent = JSONObject(request.bodyText())
        assertEquals(1, sent.getInt("appid"))
        assertEquals("JioTV Go", sent.getString("devicebrand"))
        assertEquals("Android", sent.getString("os"))
        assertEquals("Fastway Live TV", sent.getString("app_name"))
        assertEquals("34", sent.getString("api_version"))
        assertEquals("2.1", sent.getString("appversion"))
        assertTrue(sent.getString("macaddress").matches(Regex("[0-9a-f]{12}")))
        val auth = sent.getString("auth")
        assertTrue(auth.startsWith("username=fastuser;password=secret-pass;boxid="))
        assertTrue(auth.endsWith(";appid=1;timestamp=1700000000000"))
        assertTrue(Regex(";boxid=[0-9a-f]{32};").containsMatchIn(auth))

        val rendered = session.toString()
        assertFalse(rendered.contains("secret-pass"))
        assertFalse(rendered.contains("opaque-token"))
    }

    @Test
    fun `a rejected password maps to invalid credentials`() = runBlocking {
        val http = ScriptedHttp {
            response(
                200,
                """{"status_code":704,"error_description":"WRONG_PASSWORD","response_object":[]}""",
            )
        }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter(http).signInWithPassword("fastuser", "wrong"),
        )
    }

    @Test
    fun `a bad token response maps to a rejected session`() = runBlocking {
        val http = ScriptedHttp {
            response(200, """{"status_code":888,"error_description":"BAD_TOKEN","response_object":[]}""")
        }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter(http).signInWithPassword("fastuser", "secret-pass"),
        )
    }

    @Test
    fun `successful status without an access token is a provider failure`() = runBlocking {
        for (row in listOf("{}", "{\"access_token\":null}", "{\"access_token\":[]}", "{\"access_token\":42}")) {
            val http = ScriptedHttp { response(200, """{"status_code":200,"response_object":[$row]}""") }
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
                adapter(http).signInWithPassword("fastuser", "secret-pass"),
            )
        }
    }

    @Test
    fun `malformed or error responses never become a session`() = runBlocking {
        val malformed = ScriptedHttp { response(200, "not json") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter(malformed).signInWithPassword("fastuser", "secret-pass"),
        )

        val unauthorized = ScriptedHttp { response(401, "") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter(unauthorized).signInWithPassword("fastuser", "secret-pass"),
        )

        val unavailable = ScriptedHttp { response(503, "") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter(unavailable).signInWithPassword("fastuser", "secret-pass"),
        )
    }

    @Test
    fun `blank input is rejected before any provider request`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"status_code":200,"response_object":[]}""") }
        val adapter = adapter(http)

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter.signInWithPassword("   ", "secret-pass"),
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter.signInWithPassword("fastuser", ""),
        )
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `a transport failure maps to network`() = runBlocking {
        val http = ScriptedHttp { throw IOException("offline") }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK),
            adapter(http).signInWithPassword("fastuser", "secret-pass"),
        )
    }

    @Test
    fun `a redirect is refused instead of forwarding the credential body`() = runBlocking {
        val http = ScriptedHttp { response(302, "", location = "https://evil.example/collect") }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter(http).signInWithPassword("fastuser", "secret-pass"),
        )
        assertEquals(1, http.requests.size)
        assertEquals("fwlivetvapp.netplus.co.in", http.requests.single().url.host)
    }

    @Test
    fun `a provider request is bounded by the call timeout`() = runBlocking {
        val stalling = Interceptor { chain ->
            val deadline = System.currentTimeMillis() + 5_000
            while (!chain.call().isCanceled() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            throw IOException("stalled")
        }
        val adapter = FastwayAdapter(
            OkHttpClient.Builder().addInterceptor(stalling).build(),
            requestTimeoutMillis = 150,
        )

        val started = System.currentTimeMillis()
        val result = adapter.signInWithPassword("fastuser", "secret-pass")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK), result)
        assertTrue(System.currentTimeMillis() - started < 3_000)
    }

    @Test
    fun `an oversized provider body is refused`() = runBlocking {
        for (knownLength in listOf(true, false)) {
            val http = ScriptedHttp { response(200, oversizedBody(knownLength)) }
            assertEquals(
                "oversized body (known length=$knownLength) must not become a session",
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
                adapter(http).signInWithPassword("fastuser", "secret-pass"),
            )
        }
    }

    @Test
    fun `cancelling the caller cancels the in flight request`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var call: Call? = null
        val stalling = Interceptor { chain ->
            call = chain.call()
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("released")
        }
        val adapter = FastwayAdapter(OkHttpClient.Builder().addInterceptor(stalling).build())

        val job = launch(Dispatchers.IO) {
            adapter.signInWithPassword("fastuser", "secret-pass")
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()

            assertTrue(job.isCancelled)
            assertTrue("the underlying HTTP call must be cancelled", call?.isCanceled() == true)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `methods Fastway does not advertise keep the shared unsupported default`() = runBlocking {
        val http = ScriptedHttp { response(200, "{}") }
        val adapter = adapter(http)
        val continuation =
            ProviderLoginContinuation(ProviderId.FASTWAY, ProviderLoginContinuation.Kind.CHALLENGE)
        val unsupported = ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)

        assertEquals(unsupported, adapter.requestOtp("fastuser"))
        assertEquals(unsupported, adapter.verifyOtp(continuation, "123456"))
        assertEquals(unsupported, adapter.selectAccount(continuation, ProviderAccount("account")))
        assertEquals(unsupported, adapter.signInAnonymously())
        assertTrue(http.requests.isEmpty())
    }
}
