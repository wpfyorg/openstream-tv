package tv.own.owntv.providers.playbox

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

class PlayboxTvAdapterTest {

    private class ScriptedHttp(private val respond: (Request) -> Response) : Interceptor {
        val requests = mutableListOf<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            synchronized(requests) { requests += request }
            return respond(request)
        }
    }

    private fun response(code: Int, body: String, location: String? = null): Response {
        val builder = Response.Builder()
            .request(Request.Builder().url("https://example.invalid/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body.toResponseBody("application/json".toMediaType()))
        if (location != null) builder.header("Location", location)
        return builder.build()
    }

    private fun adapter(
        http: ScriptedHttp,
        timeoutMillis: Long = 20_000L,
        now: () -> Long = { 1_700_000_000_000L },
    ): PlayboxTvAdapter = PlayboxTvAdapter(
        OkHttpClient.Builder().addInterceptor(http).build(),
        clock = now,
        requestTimeoutMillis = timeoutMillis,
    )

    private fun FormBody.asMap(): Map<String, String> =
        (0 until size).associate { name(it) to value(it) }

    private fun continuationFor(phone: String = "9876543210"): ProviderLoginContinuation =
        ProviderLoginContinuation(
            provider = ProviderId.PLAYBOX_TV,
            kind = ProviderLoginContinuation.Kind.CHALLENGE,
            adapterState = PlayboxTvAdapter.OtpChallenge(phone),
        )

    @Test
    fun `requesting an OTP sends the native form and returns a phone-only challenge`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"statusCode":200,"message":"OTP sent"}""") }

        val result = adapter(http).requestOtp("9876543210")

        assertTrue(result is ProviderLoginResult.Continue)
        val continuation = (result as ProviderLoginResult.Continue).continuation
        assertEquals(ProviderId.PLAYBOX_TV, continuation.provider)
        assertEquals(ProviderLoginContinuation.Kind.CHALLENGE, continuation.kind)
        assertEquals("9876543210", (continuation.adapterState as PlayboxTvAdapter.OtpChallenge).phone)
        assertFalse(continuation.toString().contains("9876543210"))

        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals(
            "https://h6el578034.execute-api.ap-south-1.amazonaws.com/prod/v2/communication",
            request.url.toString(),
        )
        assertEquals(
            "3NpDTqFKDC1WILqOcoS6b28IJyfETN9M6gXM4Kba",
            request.header("X-API-Key"),
        )
        assertEquals(
            mapOf(
                "appCode" to "play",
                "mobileNo" to "9876543210",
                "messageId" to "10",
                "countryCode" to "in",
            ),
            (request.body as FormBody).asMap(),
        )
    }

    @Test
    fun `mobile normalization accepts ten digits and optional plus 91 prefix`() = runBlocking {
        for (input in listOf("9876543210", " +919876543210 ", "+91 9876543210")) {
            val http = ScriptedHttp { response(200, """{"statusCode":200}""") }
            val result = adapter(http).requestOtp(input)
            assertTrue(result is ProviderLoginResult.Continue)
            assertEquals("9876543210", (result as ProviderLoginResult.Continue).continuation.adapterState.let {
                (it as PlayboxTvAdapter.OtpChallenge).phone
            })
            assertEquals("9876543210", (http.requests.single().body as FormBody).asMap()["mobileNo"])
            assertEquals("in", (http.requests.single().body as FormBody).asMap()["countryCode"])
        }
    }

    @Test
    fun `invalid mobile formats are rejected before any provider request`() = runBlocking {
        for (input in listOf("12345", "98-76543210", "+1 9876543210", "+91987654321x")) {
            val http = ScriptedHttp { response(200, "{}") }
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
                adapter(http).requestOtp(input),
            )
            assertTrue(http.requests.isEmpty())
        }
    }

    @Test
    fun `a rejected OTP request never starts a challenge`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"statusCode":400,"message":"blocked"}""") }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter(http).requestOtp("9876543210"),
        )
    }

    @Test
    fun `only a 200 send envelope starts a challenge`() = runBlocking {
        // `Client::send_otp` reports success only for `statusCode == 200`, so a missing status, an
        // unexpected 2xx or a redirect-shaped envelope must not open an OTP screen the provider
        // never challenged. None of them is a verdict on the number the viewer typed.
        for (body in listOf(
            "{}",
            """{"statusCode":0}""",
            """{"statusCode":201,"message":"created"}""",
            """{"statusCode":302,"message":"moved"}""",
            """{"statusCode":null}""",
        )) {
            val http = ScriptedHttp { response(200, body) }
            assertEquals(
                body,
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
                adapter(http).requestOtp("9876543210"),
            )
            assertEquals(1, http.requests.size)
        }

        val accepted = ScriptedHttp { response(200, """{"statusCode":200,"message":"OTP sent"}""") }
        assertTrue(adapter(accepted).requestOtp("9876543210") is ProviderLoginResult.Continue)
    }

    @Test
    fun `send HTTP and envelope refusals use send specific status mapping`() = runBlocking {
        val plainBadRequest = ScriptedHttp { response(400, "not-json") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter(plainBadRequest).requestOtp("9876543210"),
        )

        val envelopeRefusal = ScriptedHttp { response(200, """{"statusCode":401,"message":"denied"}""") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
            adapter(envelopeRefusal).requestOtp("9876543210"),
        )

        val serviceUnavailable = ScriptedHttp { response(200, """{"statusCode":503}""") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter(serviceUnavailable).requestOtp("9876543210"),
        )
    }

    @Test
    fun `verifying the OTP returns the opaque session and never stores the OTP`() = runBlocking {
        val http = ScriptedHttp {
            response(
                200,
                """{"statusCode":200,"data":{"token":"opaque-session","phone":"9876543210","customer_id":"cust-1"}}""",
            )
        }

        val result = adapter(http).verifyOtp(continuationFor(), " 123456 ")

        assertTrue(result is ProviderLoginResult.Authenticated)
        val session = (result as ProviderLoginResult.Authenticated).session
        assertEquals(ProviderId.PLAYBOX_TV, session.provider)
        assertEquals(setOf("phone", "token", "customer_id"), session.credentials.keys)
        assertEquals("9876543210", session.credentials.value("phone"))
        assertEquals("opaque-session", session.credentials.value("token"))
        assertEquals("cust-1", session.credentials.value("customer_id"))
        assertEquals(1_700_000_000_000L, session.issuedAtEpochMillis)
        assertNull(session.expiresAtEpochMillis)
        assertFalse(session.toString().contains("opaque-session"))

        val request = http.requests.single()
        assertEquals(
            "https://h6el578034.execute-api.ap-south-1.amazonaws.com/prod/v2/communication/otp/verify",
            request.url.toString(),
        )
        assertEquals(
            mapOf("appCode" to "play", "mobileNo" to "9876543210", "otp" to "123456"),
            (request.body as FormBody).asMap(),
        )
    }

    @Test
    fun `token must be a nonblank JSON string`() = runBlocking {
        for (token in listOf("null", "42")) {
            val http = ScriptedHttp {
                response(200, """{"statusCode":200,"data":{"token":$token}}""")
            }
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
                adapter(http).verifyOtp(continuationFor(), "123456"),
            )
        }
    }

    @Test
    fun `null phone falls back to the normalized challenged number`() = runBlocking {
        val http = ScriptedHttp {
            response(200, """{"statusCode":200,"data":{"token":"opaque-session","phone":null}}""")
        }
        val adapter = adapter(http)
        val challenge = adapter.requestOtp(" 9876543210 ") as ProviderLoginResult.Continue
        val result = adapter.verifyOtp(challenge.continuation, "123456")
        assertTrue(result is ProviderLoginResult.Authenticated)
        assertEquals("9876543210", (result as ProviderLoginResult.Authenticated).session.credentials.value("phone"))
    }

    @Test
    fun `temporarily unavailable OTP statuses are provider unavailable`() = runBlocking {
        for (status in listOf(408, 429)) {
            val send = ScriptedHttp { response(status, "{}") }
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
                adapter(send).requestOtp("9876543210"),
            )
            val verify = ScriptedHttp { response(status, "{}") }
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
                adapter(verify).verifyOtp(continuationFor(), "123456"),
            )
        }
    }

    @Test
    fun `a result envelope and numeric id are accepted like the native client`() = runBlocking {
        val http = ScriptedHttp {
            response(200, """{"statusCode":200,"result":{"token":"opaque-session","id":4242}}""")
        }

        val result = adapter(http).verifyOtp(continuationFor(), "123456")

        assertTrue(result is ProviderLoginResult.Authenticated)
        val session = (result as ProviderLoginResult.Authenticated).session
        assertEquals("opaque-session", session.credentials.value("token"))
        assertEquals("9876543210", session.credentials.value("phone"))
        assertEquals("4242", session.credentials.value("customer_id"))
    }

    @Test
    fun `a rejected OTP maps to a rejected or expired reason`() = runBlocking {
        val rejected = ScriptedHttp { response(200, """{"statusCode":400,"message":"Invalid OTP"}""") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            adapter(rejected).verifyOtp(continuationFor(), "111111"),
        )

        val expired = ScriptedHttp {
            response(200, """{"statusCode":400,"message":"OTP expired, request a new one"}""")
        }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED),
            adapter(expired).verifyOtp(continuationFor(), "111111"),
        )
    }

    @Test
    fun `a successful status without a token is rejected`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"statusCode":200,"data":{}}""") }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            adapter(http).verifyOtp(continuationFor(), "123456"),
        )
    }

    @Test
    fun `a foreign or tampered continuation is refused before any request`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"statusCode":200,"data":{"token":"t"}}""") }
        val adapter = adapter(http)
        val foreign =
            ProviderLoginContinuation(ProviderId.FASTWAY, ProviderLoginContinuation.Kind.CHALLENGE)
        val tampered = ProviderLoginContinuation(
            provider = ProviderId.PLAYBOX_TV,
            kind = ProviderLoginContinuation.Kind.CHALLENGE,
            adapterState = "not-an-otp-challenge",
        )

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter.verifyOtp(foreign, "123456"),
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter.verifyOtp(tampered, "123456"),
        )
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `a blank OTP is rejected before any request`() = runBlocking {
        val http = ScriptedHttp { response(200, "{}") }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            adapter(http).verifyOtp(continuationFor(), "   "),
        )
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `a redirect is refused instead of forwarding the OTP form`() = runBlocking {
        val http = ScriptedHttp { response(302, "", location = "https://evil.example/collect") }

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter(http).verifyOtp(continuationFor(), "123456"),
        )
        assertEquals(1, http.requests.size)
        assertEquals("h6el578034.execute-api.ap-south-1.amazonaws.com", http.requests.single().url.host)
    }

    @Test
    fun `transport and HTTP failures map to coarse reasons`() = runBlocking {
        val offline = ScriptedHttp { throw IOException("offline") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK),
            adapter(offline).requestOtp("9876543210"),
        )

        val unavailable = ScriptedHttp { response(503, "") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter(unavailable).requestOtp("9876543210"),
        )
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
        val adapter = PlayboxTvAdapter(
            OkHttpClient.Builder().addInterceptor(stalling).build(),
            requestTimeoutMillis = 150,
        )

        val started = System.currentTimeMillis()
        val result = adapter.requestOtp("9876543210")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK), result)
        assertTrue(System.currentTimeMillis() - started < 3_000)
    }

    @Test
    fun `cancelling the caller cancels the in flight request`() = runBlocking {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val stalling = Interceptor { chain ->
            entered.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (!chain.call().isCanceled() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            cancelled.countDown()
            throw IOException("cancelled")
        }
        val adapter = PlayboxTvAdapter(OkHttpClient.Builder().addInterceptor(stalling).build())

        val job = launch(Dispatchers.IO) { adapter.requestOtp("9876543210") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `methods PlayboxTV does not advertise keep the shared unsupported default`() = runBlocking {
        val http = ScriptedHttp { response(200, "{}") }
        val adapter = adapter(http)
        val unsupported = ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)

        assertEquals(unsupported, adapter.signInWithPassword("9876543210", "secret"))
        assertEquals(unsupported, adapter.selectAccount(continuationFor(), ProviderAccount("a")))
        assertEquals(unsupported, adapter.signInAnonymously())
        assertTrue(http.requests.isEmpty())
    }
}
