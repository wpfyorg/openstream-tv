package tv.own.owntv.features.addons

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AddonPresetGuideIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.parse("2026-12-08T07:30:00Z").toEpochMilli()
    private val claims = setOf("Exact.IndiaHD")
    private val key = AddonPresetKey(14L, "test-india")
    private val consent = "synthetic-consent"

    @Test fun `linked channels render after one import and offline restart regardless of native guide IDs`() = runBlocking {
        val xml = """
            <tv>
              <channel id="Exact.IndiaHD"><display-name>Exact channel</display-name></channel>
              <programme channel="Native.RoomOnly" start="20261208123000 +0530" stop="20261208133000 +0530"><title>Native only</title></programme>
              <programme channel="exact.indiahd" start="20261208123000 +0530" stop="20261208133000 +0530"><title>Case collision</title></programme>
              <programme channel="Exact.IndiaHD" start="20261208123000 +0530" stop="20261208133000 +0530"><title>Current synthetic title</title></programme>
              <programme channel="Exact.IndiaHD" start="20261208133000 +0530" stop="20261208140000 +0530"><title>Next synthetic title</title></programme>
            </tv>
        """.trimIndent()
        val hits = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("GET", chain.request().method)
            hits.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(xml.toResponseBody("application/xml".toMediaType())).build()
        }.build()
        val bindings = mapOf(-21L to mapOf(key.preset to claims.single()), -22L to emptyMap())
        // The old mixed-source policy intersects the registry IDs with Room IDs and loses the
        // only wanted feed. Neither the new importer nor the cache gets that Room allow-list.
        val mixedNativeIds = setOf("Native.RoomOnly")
        assertTrue((claims intersect mixedNativeIds).isEmpty())
        val fetched = AddonGuideImporter(http).fetch("https://guide.example/fixture.xml".toHttpUrl(), claims, now)
        assertTrue(fetched is AddonGuideImport.Ready)
        val records = (fetched as AddonGuideImport.Ready).programmes
        assertEquals(listOf("Current synthetic title", "Next synthetic title"), records.map { it.title })
        val dir = temporary.newFolder()
        val hash = guideBindingHash(claims)
        assertTrue(AddonPresetGuideCache(dir).replace(key, AddonGuideGeneration(consent, hash, now, records)))

        val afterRestart = AddonPresetGuideCache(dir)
        val snapshot = checkNotNull(afterRestart.read(key, consent, hash))
        val result = addonSchedulesFor(bindings, listOf(key.preset), mapOf(key.preset to snapshot), now, 7_200_000L)
        val programme = result[-21L]?.addonNowNext(now)
        assertEquals("Current synthetic title", programme?.now?.title)
        assertEquals("Next synthetic title", programme?.next?.title)
        assertEquals(Instant.parse("2026-12-08T08:00:00Z").toEpochMilli(), programme?.next?.startMs)
        assertNull(result[-22L])
        assertNull(afterRestart.read(key.copy(profile = 999), consent, hash))
        afterRestart.remove(key)
        assertNull(afterRestart.read(key, consent, hash))
        assertEquals(1, hits.get())
    }
}
