package tv.own.owntv.providers.catalog

import java.io.File
import java.nio.file.Files
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.iptvorg.IptvOrgCountries
import tv.own.owntv.providers.iptvorg.IptvOrgSnapshotStore
import tv.own.owntv.providers.jiotv.JioTvAvailabilityStore
import tv.own.owntv.providers.jiotv.JioTvPlanReader

class ProviderCatalogModuleTest {

    /** Gradle runs :app's JVM tests with the module directory as the working directory. */
    private val moduleDir = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    @Test
    fun `one catalog source is registered per provider`() {
        val store = IptvOrgSnapshotStore(
            Files.createTempDirectory("provider-catalog-module")
                .resolve(IptvOrgSnapshotStore.FILE_NAME)
                .toFile(),
        )
        val app = koinApplication {
            // The production module binds the no-backup file from the app context. This offline
            // registration probe replaces that one binding with a temporary-file store; it never
            // reads or writes it because no catalogue is fetched here.
            allowOverride(true)
            modules(
                module { single { OkHttpClient() } },
                providerCatalogModule,
                module {
                    single { store }
                    single { tv.own.owntv.providers.jiotv.JioTvAvailabilityStore { error("registration must not read preferences") } }
                },
            )
        }
        try {
            val sources = app.koin.getAll<ProviderCatalogSource>()
            assertEquals(ProviderId.entries, sources.map { it.provider }.sorted())
            for (provider in ProviderId.entries) {
                assertEquals(provider, app.koin.get<ProviderCatalogSource>(named(provider)).provider)
            }
            // Live and Guide consume these scoped browse helpers even before the first network read.
            assertSame(app.koin.get<JioTvAvailabilityStore>(), app.koin.get<JioTvPlanReader>().store)
            assertTrue(app.koin.get<IptvOrgCountries>().countryByTvgId.value.isEmpty())
        } finally {
            app.close()
        }
    }

    @Test
    fun `catalogue writes use core's transaction helper, not the unsupported room one`() {
        val source = File(moduleDir, "src/main/java/tv/own/owntv/providers/catalog/ProviderCatalogModule.kt").readText()
        // Core builds the database with a BundledSQLiteDriver; androidx.room.withTransaction reaches
        // openHelper and throws under it at runtime, so the provider projection must use core's
        // pooled writer connection instead. Without it the committed catalogue never reaches
        // publish(), and no snapshot is written.
        assertFalse(source.lineSequence().any { line ->
            !line.trimStart().startsWith("//") && line.contains("androidx.room.withTransaction")
        })
        assertTrue(source.contains("database.transaction"))
    }
}
