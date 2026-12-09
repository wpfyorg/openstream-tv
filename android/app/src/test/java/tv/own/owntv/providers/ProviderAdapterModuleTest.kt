package tv.own.owntv.providers

import java.nio.file.Files
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import tv.own.owntv.providers.jiotv.JioTvAdapter
import tv.own.owntv.providers.jiotvplus.JioTvPlusAdapter
import tv.own.owntv.providers.tataplay.TataPlayAdapter
import tv.own.owntv.providers.airtel.AirtelXstreamAdapter
import tv.own.owntv.providers.fastway.FastwayAdapter
import tv.own.owntv.providers.iptvorg.IptvOrgAdapter
import tv.own.owntv.providers.playbox.PlayboxTvAdapter
import tv.own.owntv.providers.vzy.VzyAdapter

/**
 * The registry contract the Provider Manager relies on: every compiled adapter is a singleton under
 * its own provider qualifier, and `getAll<ProviderAdapter>()` sees each exactly once. Building the
 * adapters performs no provider request, so this stays an offline JVM test.
 */
class ProviderAdapterModuleTest {

    private fun ids(): ProviderInstallationIds =
        ProviderInstallationIds(
            Files.createTempDirectory("provider-adapter-module")
                .resolve(ProviderInstallationIds.FILE_NAME)
                .toFile(),
        )

    private fun idsModule(ids: ProviderInstallationIds = ids()) = module { single { ids } }

    private fun jioTvDeviceId(adapter: ProviderAdapter): String {
        val field = JioTvAdapter::class.java.getDeclaredField("deviceId")
        field.isAccessible = true
        return field.get(adapter) as String
    }

    private fun jioTvPlusAndroidId(adapter: ProviderAdapter): String {
        val field = JioTvPlusAdapter::class.java.getDeclaredField("device")
        field.isAccessible = true
        return (field.get(adapter) as tv.own.owntv.providers.jiotvplus.JioTvPlusDevice).androidId
    }

    @Test
    fun `adapters resolve the one installation identity singleton`() {
        val ids = ids()
        val koin = koinApplication {
            modules(
                module { single { OkHttpClient() } },
                idsModule(ids),
                providerAdapterModule(),
            )
        }.koin

        assertSame(ids, koin.get<ProviderInstallationIds>())
        assertEquals(
            ids.jioTvDeviceId(),
            jioTvDeviceId(koin.get<ProviderAdapter>(named(ProviderId.JIOTV))),
        )
        assertEquals(
            ids.jioTvPlusAndroidId(),
            jioTvPlusAndroidId(koin.get<ProviderAdapter>(named(ProviderId.JIOTV_PLUS))),
        )
    }

    @Test
    fun `getAll resolves each compiled adapter exactly once`() {
        val koin = koinApplication {
            modules(
                module { single { OkHttpClient() } },
                idsModule(),
                providerAdapterModule(),
            )
        }.koin

        val adapters = koin.getAll<ProviderAdapter>()

        assertEquals(8, adapters.size)
        assertEquals(
            ProviderId.entries.toSet(),
            adapters.map { it.provider }.toSet(),
        )
        assertEquals(8, adapters.map { it.provider }.distinct().size)
        assertTrue(adapters.all { it.provider.loginCapabilities.methods.isNotEmpty() })
    }

    @Test
    fun `each provider qualifier resolves its own adapter singleton`() {
        val koin = koinApplication {
            modules(
                module { single { OkHttpClient() } },
                idsModule(),
                providerAdapterModule(),
            )
        }.koin

        val jioTv = koin.get<ProviderAdapter>(named(ProviderId.JIOTV))
        val jioTvPlus = koin.get<ProviderAdapter>(named(ProviderId.JIOTV_PLUS))
        val tataPlay = koin.get<ProviderAdapter>(named(ProviderId.TATA_PLAY))

        assertTrue(jioTv is JioTvAdapter)
        assertTrue(jioTvPlus is JioTvPlusAdapter)
        assertTrue(tataPlay is TataPlayAdapter)
        assertTrue(koin.get<ProviderAdapter>(named(ProviderId.AIRTEL_XSTREAM)) is AirtelXstreamAdapter)
        assertTrue(koin.get<ProviderAdapter>(named(ProviderId.FASTWAY)) is FastwayAdapter)
        assertTrue(koin.get<ProviderAdapter>(named(ProviderId.PLAYBOX_TV)) is PlayboxTvAdapter)
        assertTrue(koin.get<ProviderAdapter>(named(ProviderId.VZY)) is VzyAdapter)
        assertTrue(koin.get<ProviderAdapter>(named(ProviderId.IPTV_ORG)) is IptvOrgAdapter)
        assertSame(jioTv, koin.get<ProviderAdapter>(named(ProviderId.JIOTV)))
        assertSame(jioTvPlus, koin.get<ProviderAdapter>(named(ProviderId.JIOTV_PLUS)))
        assertSame(tataPlay, koin.get<ProviderAdapter>(named(ProviderId.TATA_PLAY)))
        ProviderId.entries.forEach { id ->
            assertEquals(id, koin.get<ProviderAdapter>(named(id)).provider)
        }
    }
}
