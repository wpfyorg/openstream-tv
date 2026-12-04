package tv.own.owntv.providers.tataplay

import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult

/**
 * Drives [TataPlayAdapter] through an OkHttp interceptor, so every test is offline and no real
 * credential or OTP ever leaves the JVM.
 */
class TataPlayAdapterTest {

    private data class Recorded(
        val url: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private class FakeProvider(
        private val respond: (Recorded) -> Response,
    ) : Interceptor {
        val requests = mutableListOf<Recorded>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val recorded = Recorded(
                url = request.url.toString(),
                headers = request.headers.names().associateWith { name -> request.header(name).orEmpty() },
                body = request.body.let { body ->
                    if (body == null) "" else Buffer().also(body::writeTo).readUtf8()
                },
            )
            requests += recorded
            return respond(recorded).newBuilder().request(request).build()
        }
    }

    private fun response(request: Recorded, code: Int, json: String = "{}"): Response =
        Response.Builder()
            .request(
                Request.Builder().url(request.url).build(),
            )
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(json.toResponseBody())
            .build()

    private fun adapter(provider: FakeProvider, now: Long = 1_700_000_000_000L): TataPlayAdapter =
        TataPlayAdapter(
            client = OkHttpClient.Builder().addInterceptor(provider).build(),
            nowEpochMillis = { now },
        )

    private fun jwtWithRefs(): String {
        val payload = JSONObject()
            .put(
                "refIds",
                org.json.JSONArray()
                    .put(
                        JSONObject()
                            .put("refId", "lit-1")
                            .put("services", org.json.JSONArray().put("LIT"))
                            .put("accountServiceType", "LIT")
                            .put("nativeName", "Primary"),
                    )
                    .put(
                        JSONObject()
                            .put("refId", "dth-2")
                            .put("services", org.json.JSONArray().put("DTH"))
                            .put("accountServiceType", "DTH")
                            .put("nativeName", "DTH"),
                    )
                    .put(
                        JSONObject()
                            .put("refId", "other-3")
                            .put("services", org.json.JSONArray().put("OTHER"))
                            .put("accountServiceType", "OTHER")
                            .put("nativeName", "Other"),
                    ),
            )
            .toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "e30.$encoded.sig"
    }

    private suspend fun selection(
        provider: FakeProvider,
        accountId: String,
    ): ProviderLoginContinuation {
        val adapter = adapter(provider)
        val send = adapter.requestOtp("9876543210") as ProviderLoginResult.Continue
        val chosen = adapter.selectAccount(send.continuation, ProviderAccount(accountId))
            as ProviderLoginResult.Continue
        return chosen.continuation
    }

    @Test
    fun `requestOtp offers only authorized subscribers and keeps the challenge opaque`() = runBlocking {
        val provider = FakeProvider { request ->
            response(
                request,
                200,
                JSONObject().put("data", JSONObject().put("jwtToken", jwtWithRefs())).toString(),
            )
        }

        val result = adapter(provider).requestOtp("9876543210") as ProviderLoginResult.Continue
        val continuation = result.continuation

        assertEquals(ProviderId.TATA_PLAY, continuation.provider)
        assertEquals(ProviderLoginContinuation.Kind.ACCOUNT_SELECTION, continuation.kind)
        assertEquals(listOf("lit-1", "dth-2"), continuation.accounts.map { it.id })
        assertEquals(listOf("Primary", "DTH"), continuation.accounts.map { it.label })
        // The other account's service is not playable here, so it is never offered.
        assertFalse(continuation.accounts.any { it.id == "other-3" })

        val rendered = continuation.toString()
        assertFalse(rendered.contains("9876543210"))
        assertFalse(rendered.contains("lit-1"))
        assertFalse(rendered.contains("Primary"))

        val sent = provider.requests.single()
        assertTrue(sent.url.endsWith("/login-service/pub/api/v3/signin/generate/otp"))
        assertEquals("1.0.10", sent.headers["appVersion"])
        assertEquals("STV", sent.headers["platform"])
        val body = JSONObject(sent.body)
        assertEquals("9876543210", body.getString("rmn"))
        assertEquals("", body.getString("sid"))
        assertTrue(sent.headers["deviceId"].orEmpty().isNotEmpty())
    }

    @Test
    fun `verifyOtp validates the chosen subscriber and returns its session`() = runBlocking {
        val provider = FakeProvider { request ->
            when {
                request.url.endsWith("/signin/generate/otp") -> response(
                    request,
                    200,
                    JSONObject().put("data", JSONObject().put("jwtToken", jwtWithRefs())).toString(),
                )
                else -> response(
                    request,
                    200,
                    JSONObject().put(
                        "data",
                        JSONObject()
                            .put("accessToken", "access-value")
                            .put("refreshToken", "refresh-value")
                            .put("subscriberId", "sub-1")
                            .put("userDetails", JSONObject().put("sid", "sid-1")),
                    ).toString(),
                )
            }
        }
        val adapter = adapter(provider)

        val send = adapter.requestOtp("9876543210") as ProviderLoginResult.Continue
        val select = adapter.selectAccount(send.continuation, ProviderAccount("lit-1"))
            as ProviderLoginResult.Continue
        // The selection itself makes no request; only verification does.
        assertEquals(1, provider.requests.size)
        val authenticated = adapter.verifyOtp(select.continuation, "123456")
            as ProviderLoginResult.Authenticated
        val session = authenticated.session

        assertEquals(ProviderId.TATA_PLAY, session.provider)
        assertEquals("lit-1", session.account?.id)
        assertEquals("Primary", session.account?.label)
        assertEquals(
            setOf("access_token", "refresh_token", "subscriber_id", "sid"),
            session.credentials.keys,
        )
        assertEquals("access-value", session.credentials.value("access_token"))
        assertEquals("refresh-value", session.credentials.value("refresh_token"))
        assertEquals("sub-1", session.credentials.value("subscriber_id"))
        assertEquals("sid-1", session.credentials.value("sid"))
        assertEquals(1_700_000_000_000L, session.issuedAtEpochMillis)
        // Tata Play states no token expiry in the login response.
        assertNull(session.expiresAtEpochMillis)

        val verify = provider.requests.last()
        assertTrue(verify.url.endsWith("/login-service/pub/api/v3/signin/validate/otp"))
        val body = JSONObject(verify.body)
        assertEquals("123456", body.getString("authorization"))
        assertEquals("9876543210", body.getString("rmn"))
        assertEquals("lit-1", body.getString("refId"))
        assertEquals("", body.getString("sid"))
        assertEquals("OTP", body.getString("loginOption"))
        assertEquals(jwtWithRefs(), body.getString("jwtToken"))
        assertTrue(body.getBoolean("litTestLoginFlow"))

        val details = JSONObject(verify.headers.getValue("device_details"))
        assertEquals("android", details.getString("device_type"))
        assertEquals("1.0.10", details.getString("app_version"))
        // The same synthetic device identity the OTP request sent travels inside device_details.
        assertEquals(provider.requests.first().headers["deviceId"], details.getString("device_id"))
    }

    @Test
    fun `verifyOtp rejects a wrong OTP without leaking it`() = runBlocking {
        val provider = FakeProvider { request ->
            when {
                request.url.endsWith("/signin/generate/otp") -> response(
                    request,
                    200,
                    JSONObject().put("data", JSONObject().put("jwtToken", jwtWithRefs())).toString(),
                )
                else -> response(request, 400, JSONObject().put("data", JSONObject()).toString())
            }
        }
        val continuation = selection(provider, "lit-1")

        val result = adapter(provider).verifyOtp(continuation, "000000")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), result)
        assertFalse(result.toString().contains("000000"))
    }

    @Test
    fun `requestOtp maps throttling to provider unavailable`() = runBlocking {
        val provider = FakeProvider { request -> response(request, 429) }

        val result = adapter(provider).requestOtp("9876543210")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE), result)
    }

    @Test
    fun `selectAccount refuses an account the challenge did not offer`() = runBlocking {
        val provider = FakeProvider { request ->
            response(
                request,
                200,
                JSONObject().put("data", JSONObject().put("jwtToken", jwtWithRefs())).toString(),
            )
        }
        val send = adapter(provider).requestOtp("9876543210") as ProviderLoginResult.Continue

        val result = adapter(provider).selectAccount(
            send.continuation,
            ProviderAccount("someone-else"),
        )

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.ACCOUNT_NOT_FOUND), result)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `verifyOtp refuses a continuation from another provider`() = runBlocking {
        val provider = FakeProvider { request -> response(request, 200) }
        val foreign = ProviderLoginContinuation(
            ProviderId.JIOTV,
            ProviderLoginContinuation.Kind.CHALLENGE,
            adapterState = "somewhere-else",
        )

        val result = adapter(provider).verifyOtp(foreign, "123456")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `a provider redirect is never followed`() = runBlocking {
        val provider = FakeProvider { request ->
            response(request, 302, "")
                .newBuilder()
                .header("Location", "https://elsewhere.example/steal")
                .build()
        }

        val result = adapter(provider).requestOtp("9876543210")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE), result)
        assertEquals(1, provider.requests.size)
        assertTrue(provider.requests.none { it.url.contains("elsewhere.example") })
    }

    @Test
    fun `a refused OTP request reports invalid credentials`() = runBlocking {
        val provider = FakeProvider { request ->
            response(request, 400, JSONObject().put("data", JSONObject()).toString())
        }

        val result = adapter(provider).requestOtp("9876543210")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS), result)
    }

    @Test
    fun `a provider fault during verification stays a provider failure`() = runBlocking {
        val provider = FakeProvider { request ->
            when {
                request.url.endsWith("/signin/generate/otp") -> response(
                    request,
                    200,
                    JSONObject().put("data", JSONObject().put("jwtToken", jwtWithRefs())).toString(),
                )
                else -> response(request, 503, "{}")
            }
        }
        val continuation = selection(provider, "lit-1")

        val result = adapter(provider).verifyOtp(continuation, "123456")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE), result)
    }

    @Test
    fun `a transport failure reports a coarse network failure`() = runBlocking {
        val provider = FakeProvider { throw IOException("unreachable") }

        val result = adapter(provider).requestOtp("9876543210")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK), result)
    }

    @Test
    fun `a login response without a token is rejected, not surfaced`() = runBlocking {
        val provider = FakeProvider { request ->
            response(request, 200, JSONObject().put("data", JSONObject()).toString())
        }

        val result = adapter(provider).requestOtp("9876543210")

        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED), result)
    }
}
