package tv.own.owntv.providers.catalog

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import tv.own.owntv.providers.ProviderId

class ProviderCatalogModuleTest {
    @Test
    fun `one catalog source is registered per provider`() {
        val app = koinApplication {
            modules(module { single { OkHttpClient() } }, providerCatalogModule)
        }
        try {
            val sources = app.koin.getAll<ProviderCatalogSource>()
            assertEquals(ProviderId.entries, sources.map { it.provider }.sorted())
            for (provider in ProviderId.entries) {
                assertEquals(provider, app.koin.get<ProviderCatalogSource>(named(provider)).provider)
            }
        } finally {
            app.close()
        }
    }
}
