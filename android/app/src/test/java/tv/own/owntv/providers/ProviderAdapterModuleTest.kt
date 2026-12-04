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

    @Test
    fun `getAll resolves each compiled adapter exactly once`() {
        val koin = koinApplication {
            modules(
                module { single { OkHttpClient() } },
                providerAdapterModule(ids()),
            )
        }.koin

        val adapters = koin.getAll<ProviderAdapter>()

        assertEquals(3, adapters.size)
        assertEquals(
            setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS, ProviderId.TATA_PLAY),
            adapters.map { it.provider }.toSet(),
        )
        assertEquals(3, adapters.map { it.provider }.distinct().size)
        assertTrue(adapters.all { it.provider.loginCapabilities.methods.isNotEmpty() })
    }

    @Test
    fun `each provider qualifier resolves its own adapter singleton`() {
        val koin = koinApplication {
            modules(
                module { single { OkHttpClient() } },
                providerAdapterModule(ids()),
            )
        }.koin

        val jioTv = koin.get<ProviderAdapter>(named(ProviderId.JIOTV))
        val jioTvPlus = koin.get<ProviderAdapter>(named(ProviderId.JIOTV_PLUS))
        val tataPlay = koin.get<ProviderAdapter>(named(ProviderId.TATA_PLAY))

        assertTrue(jioTv is JioTvAdapter)
        assertTrue(jioTvPlus is JioTvPlusAdapter)
        assertTrue(tataPlay is TataPlayAdapter)
        assertSame(jioTv, koin.get<ProviderAdapter>(named(ProviderId.JIOTV)))
        assertSame(jioTvPlus, koin.get<ProviderAdapter>(named(ProviderId.JIOTV_PLUS)))
        assertSame(tataPlay, koin.get<ProviderAdapter>(named(ProviderId.TATA_PLAY)))
    }
}
