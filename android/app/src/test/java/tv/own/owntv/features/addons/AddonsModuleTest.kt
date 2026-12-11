package tv.own.owntv.features.addons

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class AddonsModuleTest {

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `the add-on source is bound by its interface`() {
        val koin = startKoin {
            modules(
                addonsModule,
                module { single { OkHttpClient() } },
            )
        }.koin
        assertTrue(koin.get<AddonSource>() is AddonTransport)
    }
}
