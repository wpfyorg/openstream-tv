package tv.own.owntv.providers.jiotv

import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.runBlocking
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

class JioTvAdapterTest {

    private class RecordedRequest(val request: Request, val body: String)

    /** Serves queued canned replies and records every request; never touches the network. */
    private class FakeProvider : Interceptor {
        val requests = mutableListOf<RecordedRequest>()
        private val replies = ArrayDeque<(Request) -> Response>()

        fun reply(code: Int, body: String, location: String? = null) {
            replies += { request -> response(request, code, body, location) }
        }

        /**
         * A reply whose body declares no length, the shape a chunked response takes: the reader
         * cannot know its size ahead of time and must bound it while reading.
         */
        fun replyWithoutLength(code: Int, body: String) {
            replies += { request ->
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("synthetic")
                    .body(
                        object : ResponseBody() {
                            private val buffer = Buffer().writeUtf8(body)

                            override fun contentType() = "application/json".toMediaType()

                            override fun contentLength(): Long = -1L

                            override fun source(): BufferedSource = buffer
                        },
                    )
                    .build()
            }
        }

        fun fail() {
            replies += { throw IOException("synthetic network failure") }
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            requests += RecordedRequest(request, buffer.readUtf8())
            return replies.removeFirst().invoke(request)
        }

        private fun response(
            request: Request,
            code: Int,
            body: String,
            location: String?,
        ): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("synthetic")
            .apply { location?.let { header("Location", it) } }
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val provider = FakeProvider()
    private val http = OkHttpClient.Builder().addInterceptor(provider).build()
    private val deviceId = "0123456789abcdef"
    private val now = 1_700_000_000_000L

    private fun adapter() = JioTvAdapter(http, deviceId = deviceId, clock = { now })

    private fun base64(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    /** An unsigned JWT carrying only the `exp` claim, as the access token does. */
    private fun jwt(exp: Long): String = jwtWithPayload("{\"exp\":$exp}")

    private fun jwtWithPayload(payload: String): String {
        fun encode(value: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        return "eyJhbGciOiJIUzI1NiJ9." + encode(payload) + ".signature"
    }

    /** A complete verification body carrying a real token, before any padding is added. */
    private fun verifiedBody(token: String): String = JSONObject()
        .put("ssoToken", "sso-secret")
        .put("authToken", token)
        .put("refreshToken", "refresh-secret")
        .put(
            "sessionAttributes",
            JSONObject().put(
                "user",
                JSONObject().put("subscriberId", "crm-secret").put("unique", "unique-secret"),
            ),
        )
        .toString()

    /** A valid body pushed past the adapter's 256 KiB cap by a JSON padding field. */
    private fun paddedBeyondCap(body: String): String =
        JSONObject(body).put("padding", "x".repeat(300 * 1024)).toString()

    /** A valid body pushed past the cap by trailing JSON whitespace, which JSON parsers ignore. */
    private fun paddedWithWhitespace(body: String): String = body + " ".repeat(300 * 1024)

    @Test
    fun `send and verify OTP produce a session with the Rust store schema`() = runBlocking {
        val exp = 1_700_003_600L
        provider.reply(204, "")
        provider.reply(
            200,
            JSONObject()
                .put("ssoToken", "sso-secret")
                .put("authToken", jwt(exp))
                .put("refreshToken", "refresh-secret")
                .put(
                    "sessionAttributes",
                    JSONObject().put(
                        "user",
                        JSONObject().put("subscriberId", "crm-secret").put("unique", "unique-secret"),
                    ),
                )
                .toString(),
        )
        val adapter = adapter()

        val started = adapter.requestOtp("9120031376")
        assertTrue(started is ProviderLoginResult.Continue)
        val challenge = (started as ProviderLoginResult.Continue).continuation
        assertEquals(ProviderId.JIOTV, challenge.provider)
        assertEquals(ProviderLoginContinuation.Kind.CHALLENGE, challenge.kind)
        assertFalse(challenge.toString().contains("9120031376"))
        assertFalse(challenge.adapterState.toString().contains("9120031376"))

        val sent = JSONObject(provider.requests[0].body)
        assertEquals(base64("+919120031376"), sent.getString("number"))
        assertEquals("RJIL_JioTV", provider.requests[0].request.header("appname"))
        assertEquals("android", provider.requests[0].request.header("os"))
        assertEquals("phone", provider.requests[0].request.header("devicetype"))

        val verified = adapter.verifyOtp(challenge, " 482913 ")
        assertTrue(verified is ProviderLoginResult.Authenticated)
        val session = (verified as ProviderLoginResult.Authenticated).session
        assertEquals(ProviderId.JIOTV, session.provider)
        assertEquals("sso-secret", session.credentials.value("ssoToken"))
        assertEquals("refresh-secret", session.credentials.value("refreshToken"))
        assertEquals("crm-secret", session.credentials.value("crm"))
        assertEquals("unique-secret", session.credentials.value("uniqueId"))
        assertEquals(jwt(exp), session.credentials.value("accessToken"))
        assertEquals(deviceId, session.credentials.value("deviceId"))
        assertEquals((now / 1000).toString(), session.credentials.value("lastTokenRefreshTime"))
        assertEquals((now / 1000).toString(), session.credentials.value("lastSSOTokenRefreshTime"))
        assertEquals(ProviderAccount("crm-secret"), session.account)
        assertEquals(now, session.issuedAtEpochMillis)
        assertEquals(exp * 1000, session.expiresAtEpochMillis)

        val verifyBody = JSONObject(provider.requests[1].body)
        assertEquals(base64("+919120031376"), verifyBody.getString("number"))
        assertEquals("482913", verifyBody.getString("otp"))
        assertEquals(
            deviceId,
            verifyBody.getJSONObject("deviceInfo").getJSONObject("info").getString("androidId"),
        )

        // The OTP is spent: neither the session nor its diagnostics carry it.
        assertFalse(session.credentials.asMap().values.contains("482913"))
        assertFalse(session.toString().contains("482913"))
        assertFalse(session.toString().contains("sso-secret"))
    }

    @Test
    fun `an OTP the provider answers without a token is rejected`() = runBlocking {
        provider.reply(204, "")
        provider.reply(200, JSONObject().put("message", "Invalid OTP").toString())
        val started = adapter().requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter().verifyOtp(started.continuation, "1111")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), result)
    }

    @Test
    fun `a rejected send is a coarse credential failure`() = runBlocking {
        provider.reply(400, JSONObject().put("message", "number not allowed").toString())

        val result = adapter().requestOtp("9120031376")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS), result)
    }

    @Test
    fun `a rejected verification is a rejected OTP`() = runBlocking {
        provider.reply(204, "")
        provider.reply(400, JSONObject().put("message", "wrong code").toString())
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "1111")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), result)
    }

    @Test
    fun `an unreadable verification body is not reported as a wrong OTP`() = runBlocking {
        provider.reply(204, "")
        provider.reply(200, "not json")
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }

    @Test
    fun `a network failure is reported as a network failure`() = runBlocking {
        provider.fail()

        val result = adapter().requestOtp("9120031376")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK), result)
    }

    @Test
    fun `a continuation from another provider is refused without a request`() = runBlocking {
        val foreign = ProviderLoginContinuation(
            provider = ProviderId.FASTWAY,
            kind = ProviderLoginContinuation.Kind.CHALLENGE,
        )

        val result = adapter().verifyOtp(foreign, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `a blank identity is refused without a request`() = runBlocking {
        val result = adapter().requestOtp("   ")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS), result)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `a redirect is never followed, so credentials cannot cross origins`() = runBlocking {
        provider.reply(302, "", location = "https://evil.example/steal")

        val result = adapter().requestOtp("9120031376")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE), result)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `a token without an exp claim leaves the session without an expiry`() = runBlocking {
        provider.reply(204, "")
        provider.reply(
            200,
            JSONObject()
                .put("ssoToken", "sso-secret")
                .put("authToken", "opaque-token")
                .put("refreshToken", "refresh-secret")
                .put("sessionAttributes", JSONObject().put("user", JSONObject()))
                .toString(),
        )
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000") as ProviderLoginResult.Authenticated

        assertNull(result.session.expiresAtEpochMillis)
        assertNull(result.session.account)
    }

    @Test
    fun `an oversized verification reply is a coarse protocol failure`() = runBlocking {
        // A complete, otherwise valid verification body whose only defect is being padded past the
        // cap with trailing JSON whitespace, on a reply with no declared length (a chunked reply).
        // Uncapped, this exact payload authenticates, so this assertion pins the bound itself.
        val oversized = paddedWithWhitespace(verifiedBody(jwt(now / 1000 + 3_600)))
        provider.reply(204, "")
        provider.replyWithoutLength(200, oversized)
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }

    @Test
    fun `an oversized send reply never yields a challenge`() = runBlocking {
        // The same 2xx JSON an accepting endpoint could send, padded past the cap: uncapped, the
        // adapter yields a challenge, so only the bound can produce the coarse failure asserted.
        provider.reply(200, paddedBeyondCap(JSONObject().put("status", "ok").toString()))

        val result = adapter().requestOtp("9120031376")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }

    @Test
    fun `an already expired access token is rejected instead of stored`() = runBlocking {
        val expiredExp = now / 1000 - 60
        provider.reply(204, "")
        provider.reply(
            200,
            JSONObject()
                .put("ssoToken", "sso-secret")
                .put("authToken", jwt(expiredExp))
                .put("refreshToken", "refresh-secret")
                .put("sessionAttributes", JSONObject().put("user", JSONObject()))
                .toString(),
        )
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }

    @Test
    fun `an overflowing exp claim leaves the session without an expiry`() = runBlocking {
        // The first second whose epoch-millis value no longer fits a Long.
        val overflowingExp = Long.MAX_VALUE / 1000 + 1
        provider.reply(204, "")
        provider.reply(
            200,
            JSONObject()
                .put("ssoToken", "sso-secret")
                .put("authToken", jwt(overflowingExp))
                .put("refreshToken", "refresh-secret")
                .put("sessionAttributes", JSONObject().put("user", JSONObject()))
                .toString(),
        )
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000") as ProviderLoginResult.Authenticated

        assertNull(result.session.expiresAtEpochMillis)
    }

    @Test
    fun `a malformed exp claim leaves the session without an expiry`() = runBlocking {
        provider.reply(204, "")
        provider.reply(
            200,
            JSONObject()
                .put("ssoToken", "sso-secret")
                .put("authToken", jwtWithPayload("{\"exp\":\"soon\"}"))
                .put("refreshToken", "refresh-secret")
                .put("sessionAttributes", JSONObject().put("user", JSONObject()))
                .toString(),
        )
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000") as ProviderLoginResult.Authenticated

        assertNull(result.session.expiresAtEpochMillis)
    }
}
