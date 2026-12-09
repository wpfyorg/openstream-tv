package tv.own.owntv.providers.jiotvplus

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

class JioTvPlusAdapterTest {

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
    private val device = JioTvPlusDevice(
        androidId = "aabbccdd00112233",
        model = "AFTKA",
        manufacturer = "Amazon",
        osVersion = "9",
    )
    private val now = 1_700_000_000_000L

    private fun adapter() = JioTvPlusAdapter(http, device = device, clock = { now })

    private fun base64(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    /** An unsigned JWT carrying only the `exp` claim, as the auth token does. */
    private fun jwt(exp: Long): String = jwtWithPayload("{\"exp\":$exp}")

    private fun jwtWithPayload(payload: String): String {
        fun encode(value: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        return "eyJhbGciOiJIUzI1NiJ9." + encode(payload) + ".signature"
    }

    /** A valid body pushed past the adapter's 256 KiB cap by a JSON padding field. */
    private fun paddedBeyondCap(body: String): String =
        JSONObject(body).put("padding", "x".repeat(300 * 1024)).toString()

    /** A valid body pushed past the cap by trailing JSON whitespace, which JSON parsers ignore. */
    private fun paddedWithWhitespace(body: String): String = body + " ".repeat(300 * 1024)

    private fun connectionsBody(): String = JSONObject()
        .put("identifier", "challenge-empty")
        .put(
            "fttxIds",
            org.json.JSONArray().put(
                JSONObject()
                    .put("firstName", "Asha")
                    .put(
                        "products",
                        org.json.JSONArray().put(
                            JSONObject()
                                .put("productName", "JioFiber")
                                .put(
                                    "identifier",
                                    org.json.JSONArray()
                                        .put(JSONObject().put("name", "MSISDN").put("value", "9000000001"))
                                        .put(JSONObject().put("name", "FLN").put("value", "FLN00000002"))
                                        .put(JSONObject().put("name", "R4GID").put("value", "skipped")),
                                ),
                        ),
                    ),
            ),
        )
        .toString()

    private fun verifiedBody(): String = JSONObject()
        .put("ssoToken", "sso-plus")
        .put(
            "sessionAttributes",
            JSONObject().put(
                "user",
                JSONObject().put("subscriberId", "sub-plus").put("unique", "unique-plus"),
            ),
        )
        .toString()

    private fun exchangedBody(exp: Long): String = exchangedBody(jwt(exp))

    private fun exchangedBody(token: String): String = JSONObject()
        .put("authToken", token)
        .put("refreshToken", "refresh-plus")
        .put("userId", "user-plus")
        .put("subscriberId", "sub-exchange")
        .toString()

    @Test
    fun `a number with several fibre connections asks which connection first`() = runBlocking {
        provider.reply(200, connectionsBody())

        val result = adapter().requestOtp("+919120031376")

        assertTrue(result is ProviderLoginResult.Continue)
        val continuation = (result as ProviderLoginResult.Continue).continuation
        assertEquals(ProviderId.JIOTV_PLUS, continuation.provider)
        assertEquals(ProviderLoginContinuation.Kind.ACCOUNT_SELECTION, continuation.kind)
        assertEquals(
            listOf(ProviderAccount("9000000001", "JioFiber"), ProviderAccount("FLN00000002", "JioFiber")),
            continuation.accounts,
        )
        // The connection identifiers are credential-adjacent and never rendered.
        assertFalse(continuation.toString().contains("9000000001"))
        assertEquals("9120031376", provider.requests[0].request.header("number"))
        assertEquals("", provider.requests[0].request.header("identifierid"))
        assertEquals("RJIL_JioTVPlus", provider.requests[0].request.header("app-name"))
        assertEquals("androidtv", provider.requests[0].request.header("x-platform"))
        assertEquals("aabbccdd00112233", provider.requests[0].request.header("deviceId"))
    }

    @Test
    fun `choosing a connection sends the OTP and then verifies and exchanges it`() = runBlocking {
        val exp = 1_700_003_600L
        provider.reply(200, connectionsBody())
        provider.reply(200, JSONObject().put("identifier", "challenge-one").toString())
        provider.reply(200, verifiedBody())
        provider.reply(200, exchangedBody(exp))
        val adapter = adapter()

        val selection = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue
        val account = selection.continuation.accounts.first()
        val challenge = adapter.selectAccount(selection.continuation, account)
        assertTrue(challenge is ProviderLoginResult.Continue)
        val continuation = (challenge as ProviderLoginResult.Continue).continuation
        assertEquals(ProviderLoginContinuation.Kind.CHALLENGE, continuation.kind)

        assertEquals("9000000001", provider.requests[1].request.header("identifierid"))
        assertEquals("9120031376", provider.requests[1].request.header("number"))

        val verified = adapter.verifyOtp(continuation, " 482913 ")
        assertTrue(verified is ProviderLoginResult.Authenticated)
        val session = (verified as ProviderLoginResult.Authenticated).session

        val verifyBody = JSONObject(provider.requests[2].body)
        assertEquals("challenge-one", verifyBody.getString("identifier"))
        assertEquals("482913", verifyBody.getString("otp"))
        assertEquals("T", verifyBody.getString("rememberUser"))
        assertEquals(
            "aabbccdd00112233",
            verifyBody.getJSONObject("deviceInfo").getJSONObject("info").getString("androidId"),
        )

        val exchangeRequest = provider.requests[3].request
        assertEquals("sso-plus", exchangeRequest.header("ssotoken"))
        assertEquals("sub-plus", exchangeRequest.header("subscriberid"))
        assertEquals("RJIL_JioTVPlus", exchangeRequest.header("appname"))
        assertEquals("aabbccdd00112233", exchangeRequest.header("deviceid"))
        assertEquals("tv", exchangeRequest.header("devicetype"))
        assertEquals(base64("+919120031376"), JSONObject(provider.requests[3].body).getString("number"))

        assertEquals(ProviderId.JIOTV_PLUS, session.provider)
        assertEquals("9120031376", session.credentials.value("number"))
        assertEquals("sso-plus", session.credentials.value("ssoToken"))
        assertEquals("sub-exchange", session.credentials.value("subscriberId"))
        assertEquals("unique-plus", session.credentials.value("unique"))
        assertEquals("user-plus", session.credentials.value("userId"))
        assertEquals(jwt(exp), session.credentials.value("authToken"))
        assertEquals("refresh-plus", session.credentials.value("refreshToken"))
        assertEquals("aabbccdd00112233", session.credentials.value("deviceAndroidId"))
        assertEquals("AFTKA", session.credentials.value("deviceModel"))
        assertEquals("Amazon", session.credentials.value("deviceManufacturer"))
        assertEquals("9", session.credentials.value("deviceOsVersion"))
        assertEquals(ProviderAccount("sub-exchange"), session.account)
        assertEquals(now, session.issuedAtEpochMillis)
        assertEquals(exp * 1000, session.expiresAtEpochMillis)

        // The OTP is spent and never retained anywhere the boundary persists or prints.
        assertFalse(session.credentials.asMap().values.contains("482913"))
        assertFalse(session.toString().contains("482913"))
        assertFalse(selection.continuation.adapterState.toString().contains("9000000001"))
        assertFalse(continuation.adapterState.toString().contains("challenge-one"))
    }

    @Test
    fun `a number without connections sends the OTP directly`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        val adapter = adapter()

        val started = adapter.requestOtp("9120031376")

        assertTrue(started is ProviderLoginResult.Continue)
        val continuation = (started as ProviderLoginResult.Continue).continuation
        assertEquals(ProviderLoginContinuation.Kind.CHALLENGE, continuation.kind)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `a failed token exchange never yields a session`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(500, "{}")
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_UNAVAILABLE), result)
    }

    @Test
    fun `an exchange without a token never yields a session`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(200, JSONObject().put("refreshToken", "refresh-plus").toString())
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE), result)
    }

    @Test
    fun `an OTP the provider answers without an SSO token is rejected`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(
            200,
            JSONObject()
                .put("ssoToken", "")
                .put("sessionAttributes", JSONObject().put("user", JSONObject()))
                .toString(),
        )
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "1111")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), result)
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `exchange refusal after successful verification is not an OTP or network error`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(403, "{}")
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue
        val result = adapter.verifyOtp(started.continuation, "0000")
        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE), result)
        assertEquals(3, provider.requests.size)
    }

    @Test
    fun `a rejected verification status is a rejected OTP`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(400, JSONObject().put("message", "wrong code").toString())
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "1111")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), result)
    }

    @Test
    fun `a network failure is reported as a network failure`() = runBlocking {
        provider.fail()

        val result = adapter().requestOtp("9120031376")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK), result)
    }

    @Test
    fun `an invalid number is refused without a request`() = runBlocking {
        val result = adapter().requestOtp("12345")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS), result)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `an unknown connection is refused without another OTP request`() = runBlocking {
        provider.reply(200, connectionsBody())
        val adapter = adapter()
        val selection = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.selectAccount(selection.continuation, ProviderAccount("unknown"))

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.ACCOUNT_NOT_FOUND), result)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `verifyOtp rejects account selection continuation before request`() = runBlocking {
        provider.reply(200, connectionsBody())
        val selection = adapter().requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter().verifyOtp(selection.continuation, "1234")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `a continuation from another provider is refused without a request`() = runBlocking {
        val foreign = ProviderLoginContinuation(
            provider = ProviderId.JIOTV,
            kind = ProviderLoginContinuation.Kind.CHALLENGE,
        )

        val result = adapter().verifyOtp(foreign, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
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
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(
            200,
            JSONObject()
                .put("authToken", "opaque-token")
                .put("refreshToken", "refresh-plus")
                .put("userId", "user-plus")
                .toString(),
        )
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000") as ProviderLoginResult.Authenticated

        assertNull(result.session.expiresAtEpochMillis)
        assertEquals("sub-plus", result.session.account?.id)
    }

    @Test
    fun `an oversized verification reply is a coarse protocol failure`() = runBlocking {
        // A complete, otherwise valid verification body whose only defect is being padded past the
        // cap with trailing JSON whitespace on a reply with no declared length (a chunked reply).
        // Uncapped, the flow would go on to exchange and authenticate, so only the bound produces
        // this failure.
        val exp = now / 1000 + 3_600
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.replyWithoutLength(200, paddedWithWhitespace(verifiedBody()))
        provider.reply(200, exchangedBody(exp))
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }

    @Test
    fun `an oversized exchange reply never yields a session`() = runBlocking {
        // The same token JSON the exchange returns on success, padded past the cap: uncapped, the
        // adapter authenticates, so only the bound can produce the coarse failure asserted.
        val exp = now / 1000 + 3_600
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(200, paddedBeyondCap(exchangedBody(exp)))
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE), result)
    }

    @Test
    fun `an oversized send reply never yields a challenge`() = runBlocking {
        // A valid send-OTP body padded past the cap: uncapped, it names the challenge and the
        // adapter continues; only the bound collapses it to a coarse failure.
        provider.reply(
            200,
            paddedBeyondCap(JSONObject().put("identifier", "challenge-zero").toString()),
        )

        val result = adapter().requestOtp("9120031376")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }

    @Test
    fun `an already expired auth token is rejected instead of stored`() = runBlocking {
        val expiredExp = now / 1000 - 60
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(200, exchangedBody(expiredExp))
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE), result)
    }

    @Test
    fun `an overflowing exp claim leaves the session without an expiry`() = runBlocking {
        // The first second whose epoch-millis value no longer fits a Long.
        val overflowingExp = Long.MAX_VALUE / 1000 + 1
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(200, exchangedBody(overflowingExp))
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000") as ProviderLoginResult.Authenticated

        assertNull(result.session.expiresAtEpochMillis)
    }

    @Test
    fun `a malformed exp claim leaves the session without an expiry`() = runBlocking {
        provider.reply(200, JSONObject().put("identifier", "challenge-zero").toString())
        provider.reply(200, verifiedBody())
        provider.reply(200, exchangedBody(jwtWithPayload("{\"exp\":\"soon\"}")))
        val adapter = adapter()
        val started = adapter.requestOtp("9120031376") as ProviderLoginResult.Continue

        val result = adapter.verifyOtp(started.continuation, "0000") as ProviderLoginResult.Authenticated

        assertNull(result.session.expiresAtEpochMillis)
    }
}
