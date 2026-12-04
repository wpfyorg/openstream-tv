package tv.own.owntv.providers.airtel

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult

/**
 * Contract tests for the Airtel Xstream OTP adapter. Every provider exchange is synthetic: a test
 * [Interceptor] answers the request, so no test resolves `api.airtel.tv`, holds a real OTP or uses
 * a real credential. The signature vectors are the ones independently computed for the Rust client
 * from the shipped APK's scheme.
 */
class AirtelXstreamAdapterTest {

    private val device = AirtelDeviceIdentity(
        udid = "0123456789abcdef",
        name = "openstream",
        model = "Airtel Xstream",
        osVersionInt = 34,
    )

    private val jsonMediaType = "application/json".toMediaType()

    /** Records every request and answers through [handler]; nothing reaches the network. */
    private class FakeMiddleware(
        private val handler: (Interceptor.Chain) -> Response,
    ) : Interceptor {
        val requests = CopyOnWriteArrayList<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            requests += chain.request()
            return handler(chain)
        }
    }

    private fun client(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(interceptor).build()

    private fun adapter(
        interceptor: Interceptor,
        clock: () -> Long = { 1_700_000_000_000L },
    ): AirtelXstreamAdapter = AirtelXstreamAdapter(client(interceptor), device, clock)

    private fun respond(
        request: Request,
        code: Int,
        body: String = "",
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("synthetic")
        .body(body.toByteArray(Charsets.UTF_8).toResponseBody(jsonMediaType))
        .build()

    private fun Request.bodyText(): String {
        val requestBody = body ?: return ""
        val buffer = Buffer()
        requestBody.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun continuationOf(result: ProviderLoginResult): ProviderLoginContinuation {
        assertTrue("expected a challenge continuation, got $result", result is ProviderLoginResult.Continue)
        return (result as ProviderLoginResult.Continue).continuation
    }

    // --- requestOtp ----------------------------------------------------------------------

    @Test
    fun `request otp posts a signed anonymous request and returns a redacted challenge`() = runBlocking {
        val fake = FakeMiddleware { chain ->
            respond(chain.request(), 200, """{"success":true,"message":"OTP sent"}""")
        }
        val result = adapter(fake).requestOtp("9999999999")
        val continuation = continuationOf(result)

        assertEquals(ProviderId.AIRTEL_XSTREAM, continuation.provider)
        assertEquals(ProviderLoginContinuation.Kind.CHALLENGE, continuation.kind)
        assertTrue(continuation.accounts.isEmpty())
        assertNotNull(continuation.adapterState)
        assertFalse(continuation.toString().contains("9999999999"))
        assertFalse(continuation.adapterState.toString().contains("9999999999"))

        val request = fake.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/v2/user/profile/generateOtp", request.url.encodedPath)
        assertEquals("appId=MOBILITY", request.url.encodedQuery)
        assertEquals(device.identifier, request.header("x-atv-did"))
        assertEquals(AirtelProtocol.USER_AGENT, request.header("User-Agent"))
        assertNotNull(request.header("x-atv-traceid"))
        val signature = request.header("x-atv-utkn")
        assertNotNull(signature)
        assertTrue(signature!!.startsWith(AirtelProtocol.FALLBACK_UID + ":"))
        assertEquals(
            AirtelProtocol.signatureHeader(
                AirtelProtocol.FALLBACK_UID,
                AirtelProtocol.FALLBACK_TOKEN,
                "POST",
                request.url.encodedPath,
                request.url.encodedQuery.orEmpty(),
                request.bodyText(),
            ),
            signature,
        )

        val body = JSONObject(request.bodyText())
        assertEquals("+919999999999", body.getString("msisdn"))
        assertEquals(AirtelProtocol.OTP_MESSAGE, body.getString("msgTxt"))
    }

    @Test
    fun `request otp rejects a malformed number without calling the provider`() = runBlocking {
        val fake = FakeMiddleware { chain -> respond(chain.request(), 200, """{"success":true}""") }
        val airtel = adapter(fake)

        for (bad in listOf(
            "",
            "1234567890",
            "+915123456789",
            "not-a-number",
            "09876543210",
            "+9876543210",
            "+91abc9876543210",
            "98765abc210",
            "+91+9876543210",
            "98765 43210 x",
        )) {
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS),
                airtel.requestOtp(bad),
            )
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `request otp maps transport, redirect and provider failures to coarse reasons`() = runBlocking {
        fun adapterFor(handler: (Request) -> Response) =
            adapter(FakeMiddleware { chain -> handler(chain.request()) })

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.ACCOUNT_NOT_FOUND),
            adapterFor { request -> respond(request, 400, """{"success":false}""") }
                .requestOtp("9999999999"),
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.ACCOUNT_NOT_FOUND),
            adapterFor { request -> respond(request, 200, """{"success":false}""") }
                .requestOtp("9999999999"),
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapterFor { request -> respond(request, 503, "") }.requestOtp("9999999999"),
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapterFor { request ->
                respond(request, 200, """{"success":true,"message":""" + "\"" + "x".repeat(300 * 1024) + "\"}")
            }.requestOtp("9999999999"),
        )

        val redirecting = FakeMiddleware { chain ->
            respond(chain.request(), 302).newBuilder()
                .header("Location", "https://elsewhere.example/steal")
                .build()
        }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter(redirecting).requestOtp("9999999999"),
        )
        assertEquals("a redirect must never be followed", 1, redirecting.requests.size)

        val offline = adapter(Interceptor { throw IOException("offline") })
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK),
            offline.requestOtp("9999999999"),
        )
    }

    @Test
    fun `cancelling the caller cancels the in-flight provider call`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val seen = AtomicReference<Call>()
        val fake = FakeMiddleware { chain ->
            seen.set(chain.call())
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("released")
        }
        val airtel = adapter(fake)
        val job = launch(Dispatchers.IO) { airtel.requestOtp("9999999999") }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!seen.get().isCanceled() && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("the caller's cancellation must end the attempt", job.isCancelled)
            assertTrue("the provider call must be cancelled with it", seen.get().isCanceled())
        } finally {
            release.countDown()
        }
    }

    // --- verifyOtp -----------------------------------------------------------------------

    @Test
    fun `verify otp returns a session carrying authentication, device identity and entitlement keys`() = runBlocking {
        var now = 1_700_000_000_000L
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP ->
                    respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> respond(
                    chain.request(),
                    200,
                    """{"success":true,"uid":"uid-1","token":"token-1","authToken":"stkn-1","userConfig":{"userContentProperties":{"cp":"airtel","cl":"KA","ln":"ta","ut":1}}}""",
                )
                else -> respond(chain.request(), 404, "")
            }
        }
        val airtel = adapter(fake, clock = { now })
        val continuation = continuationOf(airtel.requestOtp("+919999999999"))
        now += 1_000L

        val result = airtel.verifyOtp(continuation, " 123456 ")
        assertTrue("expected an authenticated session, got $result", result is ProviderLoginResult.Authenticated)
        val session = (result as ProviderLoginResult.Authenticated).session

        assertEquals(ProviderId.AIRTEL_XSTREAM, session.provider)
        assertEquals(now, session.issuedAtEpochMillis)
        assertNull(session.expiresAtEpochMillis)
        assertEquals("uid-1", session.credentials.value("uid"))
        assertEquals("token-1", session.credentials.value("token"))
        assertEquals("stkn-1", session.credentials.value("auth_token"))
        assertEquals("+919999999999", session.credentials.value("msisdn"))
        assertEquals(device.udid, session.credentials.value("device_udid"))
        assertEquals(device.name, session.credentials.value("device_name"))
        assertEquals(device.model, session.credentials.value("device_model"))
        assertEquals("34", session.credentials.value("device_os_version"))
        assertEquals("airtel", session.credentials.value("prop.cp"))
        assertEquals("KA", session.credentials.value("prop.cl"))
        assertEquals("ta", session.credentials.value("prop.ln"))
        assertEquals("1", session.credentials.value("prop.ut"))
        val account = session.account!!
        assertEquals("uid-1", account.id)
        assertEquals("+91******9999", account.label)
        assertFalse(session.toString().contains("token-1"))
        assertFalse(account.toString().contains("uid-1"))

        val login = fake.requests.last()
        assertEquals("/v8/user/login", login.url.encodedPath)
        assertEquals("", login.header("x-atv-imsi"))
        assertEquals("1", login.header("x-atv-network-type"))
        assertEquals("0", login.header("x-atv-last-purge"))
        assertTrue(login.header("x-atv-utkn")!!.startsWith(AirtelProtocol.FALLBACK_UID + ":"))
        val body = JSONObject(login.bodyText())
        assertEquals("Airtel Xstream", body.getString("deviceType"))
        assertEquals(AirtelProtocol.DEVICE_KEY, body.getString("deviceKey"))
        assertEquals("false", body.getString("requireOtp"))
        assertEquals("+919999999999", body.getString("msisdn"))
        assertEquals("123456", body.getString("otp"))
        assertEquals("1", body.getString("wifi"))
    }

    @Test
    fun `verify otp falls back to the legacy login path when v8 misses`() = runBlocking {
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP ->
                    respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> respond(chain.request(), 404, "")
                "/v5/user/login" -> respond(
                    chain.request(),
                    200,
                    """{"success":true,"uid":"uid-1","token":"token-1"}""",
                )
                else -> respond(chain.request(), 404, "")
            }
        }
        val airtel = adapter(fake)
        val continuation = continuationOf(airtel.requestOtp("9999999999"))

        val result = airtel.verifyOtp(continuation, "123456")
        assertTrue(result is ProviderLoginResult.Authenticated)
        assertEquals(
            listOf("/v2/user/profile/generateOtp", "/v8/user/login", "/v5/user/login"),
            fake.requests.map { it.url.encodedPath },
        )
    }

    @Test
    fun `verify otp keeps the v8 rejection without replaying after 403`() = runBlocking {
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP ->
                    respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> respond(
                    chain.request(),
                    403,
                    """{"success":false,"errorcode":"ATV403","errortitle":"OTP Incorrect"}""",
                )
                else -> respond(chain.request(), 404, "")
            }
        }
        val airtel = adapter(fake)
        val continuation = continuationOf(airtel.requestOtp("9999999999"))

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            airtel.verifyOtp(continuation, "000000"),
        )
        assertEquals(1, fake.requests.count { it.url.encodedPath.endsWith("/user/login") })
    }

    @Test
    fun `verify otp does not replay a definitive v8 auth rejection`() = runBlocking {
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP -> respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> respond(chain.request(), 403, """{"success":false}""")
                else -> respond(chain.request(), 200, """{"success":true,"uid":"u","token":"t"}""")
            }
        }
        val airtel = adapter(fake)
        val continuation = continuationOf(airtel.requestOtp("9999999999"))
        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), airtel.verifyOtp(continuation, "123456"))
        assertEquals(1, fake.requests.count { it.url.encodedPath.endsWith("/user/login") })
    }

    @Test
    fun `a wrong otp rejected by the primary route stays retryable within the ttl`() = runBlocking {
        var codeAccepted = false
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP -> respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> if (codeAccepted) {
                    respond(chain.request(), 200, """{"success":true,"uid":"uid-1","token":"token-1"}""")
                } else {
                    respond(
                        chain.request(),
                        401,
                        """{"success":false,"errorcode":"ATV401","errortitle":"OTP Incorrect"}""",
                    )
                }
                else -> respond(chain.request(), 200, """{"success":true,"uid":"legacy","token":"legacy"}""")
            }
        }
        val airtel = adapter(fake)
        val continuation = continuationOf(airtel.requestOtp("9999999999"))

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            airtel.verifyOtp(continuation, "000000"),
        )
        assertEquals("the OTP must never replay on the legacy route", 1, fake.requests.count { it.url.encodedPath.endsWith("/user/login") })

        codeAccepted = true
        assertTrue(airtel.verifyOtp(continuation, "123456") is ProviderLoginResult.Authenticated)
        assertEquals(listOf("/v8/user/login", "/v8/user/login"), fake.requests.filter { it.url.encodedPath.endsWith("/user/login") }.map { it.url.encodedPath })
    }

    @Test
    fun `an expired challenge is not replayed on the legacy path`() = runBlocking {
        var now = 1_700_000_000_000L
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP -> respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> {
                    // The primary request itself outlives the challenge.
                    now += 11L * 60L * 1000L
                    respond(chain.request(), 404, "")
                }
                else -> respond(chain.request(), 200, """{"success":true,"uid":"u","token":"t"}""")
            }
        }
        val airtel = adapter(fake, clock = { now })
        val continuation = continuationOf(airtel.requestOtp("9999999999"))

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED),
            airtel.verifyOtp(continuation, "123456"),
        )
        assertEquals(
            listOf("/v2/user/profile/generateOtp", "/v8/user/login"),
            fake.requests.map { it.url.encodedPath },
        )
    }

    @Test
    fun `a live challenge still falls back when the primary route is unavailable`() = runBlocking {
        for (unavailableStatus in listOf(404, 503)) {
            val fake = FakeMiddleware { chain ->
                when (chain.request().url.encodedPath) {
                    AirtelProtocol.PATH_GENERATE_OTP -> respond(chain.request(), 200, """{"success":true}""")
                    "/v8/user/login" -> respond(chain.request(), unavailableStatus, "")
                    else -> respond(chain.request(), 200, """{"success":true,"uid":"u","token":"t"}""")
                }
            }
            val airtel = adapter(fake)
            val continuation = continuationOf(airtel.requestOtp("9999999999"))

            val result = airtel.verifyOtp(continuation, "123456")
            assertTrue("status $unavailableStatus must fall back, got $result", result is ProviderLoginResult.Authenticated)
            assertEquals(
                listOf("/v2/user/profile/generateOtp", "/v8/user/login", "/v5/user/login"),
                fake.requests.map { it.url.encodedPath },
            )
        }
    }

    @Test
    fun `verify otp only accepts a real successful login`() = runBlocking {
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP ->
                    respond(chain.request(), 200, """{"success":true}""")
                "/v8/user/login" -> respond(
                    chain.request(),
                    200,
                    """{"success":true,"uid":"uid-1"}""",
                )
                else -> respond(chain.request(), 200, """{"success":false,"uid":"uid-1","token":"token-1"}""")
            }
        }
        val airtel = adapter(fake)
        val continuation = continuationOf(airtel.requestOtp("9999999999"))

        val result = airtel.verifyOtp(continuation, "123456")
        assertEquals(ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED), result)
    }

    @Test
    fun `an expired challenge cannot be verified`() = runBlocking {
        var now = 1_700_000_000_000L
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP ->
                    respond(chain.request(), 200, """{"success":true}""")
                else -> respond(
                    chain.request(),
                    200,
                    """{"success":true,"uid":"uid-1","token":"token-1"}""",
                )
            }
        }
        val airtel = adapter(fake, clock = { now })
        val continuation = continuationOf(airtel.requestOtp("9999999999"))
        now += 11L * 60L * 1000L

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED),
            airtel.verifyOtp(continuation, "123456"),
        )
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `a challenge can be retried after a rejection but not after success`() = runBlocking {
        var accepted = false
        val fake = FakeMiddleware { chain ->
            when (chain.request().url.encodedPath) {
                AirtelProtocol.PATH_GENERATE_OTP ->
                    respond(chain.request(), 200, """{"success":true}""")
                else -> if (accepted) {
                    respond(chain.request(), 200, """{"success":true,"uid":"uid-1","token":"token-1"}""")
                } else {
                    respond(chain.request(), 400, """{"success":false}""")
                }
            }
        }
        val airtel = adapter(fake)
        val continuation = continuationOf(airtel.requestOtp("9999999999"))

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            airtel.verifyOtp(continuation, "000000"),
        )
        accepted = true
        assertTrue(airtel.verifyOtp(continuation, "123456") is ProviderLoginResult.Authenticated)

        val loginsAfterSuccess = fake.requests.count { it.url.encodedPath.endsWith("/user/login") }
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED),
            airtel.verifyOtp(continuation, "123456"),
        )
        assertEquals(loginsAfterSuccess, fake.requests.count { it.url.encodedPath.endsWith("/user/login") })
    }

    @Test
    fun `a continuation from another provider or without state is refused`() = runBlocking {
        val fake = FakeMiddleware { chain ->
            respond(chain.request(), 200, """{"success":true,"uid":"uid-1","token":"token-1"}""")
        }
        val airtel = adapter(fake)

        val foreign = ProviderLoginContinuation(
            provider = ProviderId.TATA_PLAY,
            kind = ProviderLoginContinuation.Kind.CHALLENGE,
            adapterState = AirtelProtocol.AirtelChallenge(device, "+919999999999", 1_700_000_000_000L),
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN),
            airtel.verifyOtp(foreign, "123456"),
        )

        val missing = ProviderLoginContinuation(
            provider = ProviderId.AIRTEL_XSTREAM,
            kind = ProviderLoginContinuation.Kind.CHALLENGE,
        )
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED),
            airtel.verifyOtp(missing, "123456"),
        )

        val live = continuationOf(airtel.requestOtp("9999999999"))
        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED),
            airtel.verifyOtp(live, "   "),
        )
        assertEquals(1, fake.requests.size)
    }

    // --- protocol ------------------------------------------------------------------------

    @Test
    fun `request signature matches the shipped interceptor scheme`() {
        assertEquals(
            "v72UE-WQrmdaed_gi53xZLV5pa02:z6jsflBdLyLvwDid7NWkPgOy/EA=",
            AirtelProtocol.signatureHeader(
                AirtelProtocol.FALLBACK_UID,
                AirtelProtocol.FALLBACK_TOKEN,
                "GET",
                "/app/v1/config/appConfig",
                "appId=MOBILITY&os=Android&bn=13164",
                "",
            ),
        )
        assertEquals(
            "v72UE-WQrmdaed_gi53xZLV5pa02:QwTQjPcE7APkzby88Moo8C+Z0Jc=",
            AirtelProtocol.signatureHeader(
                AirtelProtocol.FALLBACK_UID,
                AirtelProtocol.FALLBACK_TOKEN,
                "post",
                "/v8/user/login",
                "",
                """{"deviceType":"Airtel Xstream","deviceKey":"APADdd8231gg","requireOtp":"true","msisdn":"+919999999999"}""",
            ),
        )
    }

    @Test
    fun `device identifier matches the middleware layout`() {
        assertEquals(
            "0123456789abcdef:Phone:Android:34:13164:1.124.6:openstream:Airtel Xstream",
            device.identifier,
        )
        assertEquals("Airtel Xstream", device.loginDeviceType)
        assertFalse(device.toString().contains("0123456789abcdef"))

        val tv = AirtelDeviceIdentity("udid", "openstream", "SHIELD Android TV", 31)
        assertTrue(tv.identifier.contains(":TV:"))
        val tablet = AirtelDeviceIdentity("udid", "openstream", "Galaxy Tab S9", 34)
        assertTrue(tablet.identifier.contains(":Tablet:"))

        val built = AirtelDeviceIdentity.fromBuild(
            manufacturer = null,
            model = null,
            osVersion = 0,
        )
        assertEquals(AirtelDeviceIdentity.FALLBACK_MODEL, built.model)
        assertEquals(AirtelDeviceIdentity.FALLBACK_OS_VERSION, built.osVersionInt)
        assertEquals(16, built.udid.length)
        assertTrue(built.udid.matches(Regex("[0-9a-f]{16}")))
    }

    @Test
    fun `msisdn normalization accepts the provider spellings and rejects the rest`() {
        assertEquals("+919876543210", AirtelProtocol.normalizeMsisdn("9876543210"))
        assertEquals("+919876543210", AirtelProtocol.normalizeMsisdn("+91 98765 43210"))
        assertEquals("+919876543210", AirtelProtocol.normalizeMsisdn("+919876543210"))
        assertEquals("+919876543210", AirtelProtocol.normalizeMsisdn("+91-98765-43210"))
        assertEquals("+919876543210", AirtelProtocol.normalizeMsisdn(" 919876543210 "))
        assertEquals("+919876543210", AirtelProtocol.normalizeMsisdn("919876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("5876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("09876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("+9876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("+98 765-43210"))
        assertNull(AirtelProtocol.normalizeMsisdn(""))
        assertNull(AirtelProtocol.normalizeMsisdn("+919876543210123"))
        assertNull(AirtelProtocol.normalizeMsisdn("+91abc9876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("98765abc210"))
        assertNull(AirtelProtocol.normalizeMsisdn("+91+9876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("+91_9876543210"))
        assertNull(AirtelProtocol.normalizeMsisdn("+"))
    }

    @Test
    fun `session defaults the preferred language when the provider omits or blanks it`() {
        fun session(body: String) = AirtelProtocol
            .parseLoginSuccess(200, body, "+919999999999")!!
            .toProviderSession(device, 1L)

        assertEquals("hi", session("""{"success":true,"uid":"u","token":"t"}""").credentials.value("prop.ln"))
        assertEquals(
            "hi",
            session("""{"success":true,"uid":"u","token":"t","userConfig":{"userContentProperties":{"cp":"airtel"}}}""")
                .credentials.value("prop.ln"),
        )

        val blank = session(
            """{"success":true,"uid":"u","token":"t","userConfig":{"userContentProperties":{"ln":"   ","cp":"airtel"}}}""",
        )
        assertEquals("hi", blank.credentials.value("prop.ln"))
        assertEquals("airtel", blank.credentials.value("prop.cp"))

        val explicit = session(
            """{"success":true,"uid":"u","token":"t","userConfig":{"userContentProperties":{"ln":"ta"}}}""",
        )
        assertEquals("ta", explicit.credentials.value("prop.ln"))
    }

    @Test
    fun `content properties flatten from objects and query strings`() {
        val objectForm = AirtelProtocol.parseLoginSuccess(
            200,
            """{"success":true,"uid":"uid-1","token":"token-1","userConfig":{"userContentProperties":{"cp":"airtel","n":2,"b":true,"nested":{"a":"b"},"empty":""}}}""",
            "+919999999999",
        )
        assertNotNull(objectForm)
        assertEquals(mapOf("b" to "true", "cp" to "airtel", "n" to "2"), objectForm!!.properties)

        val queryForm = AirtelProtocol.parseLoginSuccess(
            200,
            """{"success":true,"uid":"uid-1","token":"token-1","userconfig":{"contentProperties":"cp=airtel&cl=MH"}}""",
            "+919999999999",
        )
        assertEquals(mapOf("cl" to "MH", "cp" to "airtel"), queryForm!!.properties)
        assertEquals("+919999999999", queryForm.msisdn)

        assertNull(
            AirtelProtocol.parseLoginSuccess(
                200,
                """{"success":true,"uid":"uid-1"}""",
                "+919999999999",
            ),
        )
        assertNull(
            AirtelProtocol.parseLoginSuccess(
                500,
                """{"success":true,"uid":"uid-1","token":"token-1"}""",
                "+919999999999",
            ),
        )
    }

    @Test
    fun `login credentials reject null and non string tokens but keep numeric uid`() {
        assertNull(AirtelProtocol.parseLoginSuccess(200, """{"success":true,"uid":null,"token":"t"}""", "+919999999999"))
        assertNull(AirtelProtocol.parseLoginSuccess(200, """{"success":true,"uid":"u","token":{}}""", "+919999999999"))
        assertNull(AirtelProtocol.parseLoginSuccess(200, """{"success":true,"uid":"u","token":"t","authToken":[]}""", "+919999999999")?.authToken?.takeIf { it.isNotEmpty() })
        assertEquals("42", AirtelProtocol.parseLoginSuccess(200, """{"success":true,"uid":42,"token":"t"}""", "+919999999999")?.uid)
    }

    @Test
    fun `the session account label masks the phone number and the challenge redacts itself`() {
        assertEquals("+91******9999", AirtelProtocol.maskMsisdn("+919999999999"))
        assertEquals("", AirtelProtocol.maskMsisdn(""))
        assertFalse(AirtelProtocol.AirtelChallenge(device, "+919999999999", 0).toString().contains("9999999999"))
    }
}
