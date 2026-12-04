package tv.own.owntv.providers.vzy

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
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult

class VzyAdapterTest {

    private class RecordedRequest(val request: Request, val body: String)

    /** Serves queued canned replies and records every request; never touches the network. */
    private class FakeProvider : Interceptor {
        val requests = mutableListOf<RecordedRequest>()
        private val replies = ArrayDeque<(Request) -> Response>()

        fun reply(code: Int, body: String) {
            replies += { request -> response(request, code, body) }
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

        private fun response(request: Request, code: Int, body: String): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("synthetic")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val provider = FakeProvider()
    private val http = OkHttpClient.Builder().addInterceptor(provider).build()
    private val deviceId = "ATV_0123456789abcdef"
    private val now = 1_700_000_000_000L

    private fun adapter() = VzyAdapter(http, deviceId = deviceId, clock = { now })

    private fun bootstrapBody(
        collectionId: String = "366801",
        proxyBase: String? = null,
    ): String = JSONObject()
        .put("status", "registered")
        .put(
            "params",
            JSONObject()
                .put("miniEPGCollectionId", collectionId)
                .apply { proxyBase?.let { put("apiProxyUrlKaltura", it) } },
        )
        .toString()

    private fun loginBody(ks: String = "anon-ks-secret", expiry: Long? = 1_700_003_600L): String {
        val result = JSONObject().put("ks", ks)
        expiry?.let { result.put("expiry", it) }
        return JSONObject().put("result", result).toString()
    }

    @Test
    fun `anonymous sign-in bootstraps the device then stores the free-tier session`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(200, loginBody())

        val outcome = adapter().signInAnonymously()

        assertTrue(outcome is ProviderLoginResult.Authenticated)
        val session = (outcome as ProviderLoginResult.Authenticated).session
        assertEquals(ProviderId.VZY, session.provider)
        assertNull(session.account)
        assertEquals(now, session.issuedAtEpochMillis)
        assertEquals(1_700_003_600_000L, session.expiresAtEpochMillis)
        assertEquals(
            setOf("ks", "udid", "epgCollectionId", "serviceBase"),
            session.credentials.keys,
        )
        assertEquals("anon-ks-secret", session.credentials.value("ks"))
        assertEquals(deviceId, session.credentials.value("udid"))
        assertEquals("366801", session.credentials.value("epgCollectionId"))
        assertEquals(
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/",
            session.credentials.value("serviceBase"),
        )
        // The session and its credentials stay out of logs.
        assertFalse(session.toString().contains("anon-ks-secret"))
        assertFalse(session.credentials.toString().contains(deviceId))

        assertEquals(2, provider.requests.size)
        val bootstrap = provider.requests[0]
        assertEquals("POST", bootstrap.request.method)
        assertEquals(
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/configurations/action/serveByDevice",
            bootstrap.request.url.toString(),
        )
        assertEquals("okhttp/4.12.0", bootstrap.request.header("User-Agent"))
        val registration = JSONObject(bootstrap.body)
        assertEquals(5093L, registration.getLong("partnerId"))
        assertEquals("11.0.2.1", registration.getString("apiVersion"))
        assertEquals("com.Kaltura.dishtv.androidTV", registration.getString("applicationName"))
        assertEquals("1.0.0", registration.getString("clientVersion"))
        assertEquals("STB", registration.getString("platform"))
        assertEquals("", registration.getString("tag"))
        assertEquals(deviceId, registration.getString("udid"))

        val login = provider.requests[1]
        assertEquals("POST", login.request.method)
        assertEquals(
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/ottuser/action/anonymousLogin",
            login.request.url.toString(),
        )
        assertEquals("okhttp/4.12.0", login.request.header("User-Agent"))
        val credentials = JSONObject(login.body)
        assertEquals(5093L, credentials.getLong("partnerId"))
        assertEquals(deviceId, credentials.getString("udid"))
        assertEquals("en", credentials.getString("language"))
    }

    @Test
    fun `a bootstrap proxy base on the provider domain is used for the login`() = runBlocking {
        provider.reply(
            200,
            bootstrapBody(
                collectionId = "400000",
                proxyBase = "https://5094.dsp1.ott.kaltura.com/api_v3/service/",
            ),
        )
        provider.reply(200, loginBody())

        val outcome = adapter().signInAnonymously()

        val session = (outcome as ProviderLoginResult.Authenticated).session
        assertEquals(
            "https://5094.dsp1.ott.kaltura.com/api_v3/service/ottuser/action/anonymousLogin",
            provider.requests[1].request.url.toString(),
        )
        assertEquals(
            "https://5094.dsp1.ott.kaltura.com/api_v3/service/",
            session.credentials.value("serviceBase"),
        )
        assertEquals("400000", session.credentials.value("epgCollectionId"))
    }

    @Test
    fun `a bootstrap proxy base off the provider domain is ignored`() = runBlocking {
        provider.reply(200, bootstrapBody(proxyBase = "https://collector.example.com/api_v3/service/"))
        provider.reply(200, loginBody())

        val outcome = adapter().signInAnonymously()

        val session = (outcome as ProviderLoginResult.Authenticated).session
        assertEquals(
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/ottuser/action/anonymousLogin",
            provider.requests[1].request.url.toString(),
        )
        assertEquals(
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/",
            session.credentials.value("serviceBase"),
        )
    }

    @Test
    fun `a bootstrap without params keeps the compiled-in defaults`() = runBlocking {
        provider.reply(200, JSONObject().put("status", "registered").toString())
        provider.reply(200, loginBody())

        val outcome = adapter().signInAnonymously()

        val session = (outcome as ProviderLoginResult.Authenticated).session
        assertEquals("366800", session.credentials.value("epgCollectionId"))
        assertEquals(
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/",
            session.credentials.value("serviceBase"),
        )
    }

    @Test
    fun `a numeric EPG collection id from the bootstrap is kept as text`() = runBlocking {
        provider.reply(
            200,
            JSONObject()
                .put("status", "registered")
                .put("params", JSONObject().put("miniEPGCollectionId", 400001))
                .toString(),
        )
        provider.reply(200, loginBody())

        val outcome = adapter().signInAnonymously()

        val session = (outcome as ProviderLoginResult.Authenticated).session
        assertEquals("400001", session.credentials.value("epgCollectionId"))
    }

    @Test
    fun `only provider-hosted https Kaltura bases are accepted`() {
        assertEquals(
            "https://5094.dsp1.ott.kaltura.com/api_v3/service/",
            allowedServiceBase("https://5094.dsp1.ott.kaltura.com/api_v3/service/")?.toString(),
        )
        assertNull(allowedServiceBase(""))
        assertNull(allowedServiceBase("http://5094.dsp1.ott.kaltura.com/api_v3/service/"))
        assertNull(allowedServiceBase("https://5094.dsp1.ott.kaltura.com:8443/api_v3/service/"))
        assertNull(allowedServiceBase("https://user:pass@5094.dsp1.ott.kaltura.com/api_v3/service/"))
        assertNull(allowedServiceBase("https://5094.dsp1.ott.kaltura.com/api_v3/service/?tenant=1"))
        assertNull(allowedServiceBase("https://ott.kaltura.com.evil.example/api_v3/service/"))
        assertNull(allowedServiceBase("https://ott.kaltura.com/api_v3/service/"))
        assertNull(allowedServiceBase("https://kaltura.com/api_v3/service/"))
    }

    @Test
    fun `a provider session without a KS is rejected`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(200, loginBody(ks = ""))

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter().signInAnonymously(),
        )
    }

    @Test
    fun `a null or non string KS is rejected`() = runBlocking {
        for (ks in listOf("null", "42", "{}", "[]")) {
            provider.reply(200, bootstrapBody())
            provider.reply(200, """{"result":{"ks":$ks}}""")
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
                adapter().signInAnonymously(),
            )
        }
    }

    @Test
    fun `a provider session that already expired is rejected`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(200, loginBody(expiry = (now / 1000L) - 60L))

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter().signInAnonymously(),
        )
    }

    @Test
    fun `a session without an expiry is stored without one`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(200, loginBody(expiry = null))

        val outcome = adapter().signInAnonymously()

        val session = (outcome as ProviderLoginResult.Authenticated).session
        assertNull(session.expiresAtEpochMillis)
        assertFalse(session.isExpiredAt(Long.MAX_VALUE))
    }

    @Test
    fun `a bootstrap network failure is reported as a network failure`() = runBlocking {
        provider.fail()

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK),
            adapter().signInAnonymously(),
        )
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `a login network failure is reported as a network failure`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.fail()

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK),
            adapter().signInAnonymously(),
        )
    }

    @Test
    fun `an unavailable bootstrap stops before the login call`() = runBlocking {
        provider.reply(503, "")

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter().signInAnonymously(),
        )
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `a refused login rejects the session`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(403, "")

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED),
            adapter().signInAnonymously(),
        )
    }

    @Test
    fun `a truncated login body is a provider failure`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(200, "{\"result\":{\"ks\":\"anon")

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter().signInAnonymously(),
        )
    }

    @Test
    fun `an oversized provider body is refused`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(
            200,
            JSONObject()
                .put("result", JSONObject().put("ks", "anon-ks-secret"))
                .put("padding", "x".repeat(70_000))
                .toString(),
        )

        assertEquals(
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE),
            adapter().signInAnonymously(),
        )
    }

    @Test
    fun `the default device id uses the provider's ATV shape`() = runBlocking {
        provider.reply(200, bootstrapBody())
        provider.reply(200, loginBody())

        VzyAdapter(http, clock = { now }).signInAnonymously()

        val udid = JSONObject(provider.requests[1].body).getString("udid")
        assertTrue(Regex("ATV_[0-9a-f]{16}").matches(udid))
    }

    @Test
    fun `cancelling the login cancels the in-flight provider call`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var call: Call? = null
        val blocking = Interceptor { chain ->
            call = chain.call()
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("released")
        }
        val slowClient = OkHttpClient.Builder().addInterceptor(blocking).build()
        val job = launch(Dispatchers.IO) {
            VzyAdapter(slowClient, deviceId = deviceId).signInAnonymously()
        }

        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(call?.isCanceled() == true)
        } finally {
            release.countDown()
        }
    }
}
