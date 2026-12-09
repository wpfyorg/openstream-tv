package tv.own.owntv.features.addons

import coil3.ImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import org.koin.android.ext.koin.androidContext
import org.koin.core.qualifier.named
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import tv.own.owntv.providers.catalog.CatalogHttp

/**
 * The add-on feature's Koin bindings. The transport reuses [CatalogHttp]'s bounded, no-redirect
 * reader over a credential-free client; the library owns the encrypted app-private snapshot. The
 * feature is lazily constructed: nothing here touches the network or the keystore until the
 * Add-ons settings route is opened.
 */
internal const val ADDON_IMAGE_LOADER = "addon-image-loader"
internal const val ADDON_TV_BROWSER = "addon-tv-browser"
internal const val ADDON_ENTERTAINMENT_BROWSER = "addon-entertainment-browser"

val addonsModule = module {
    single<AddonSource> { AddonTransport(CatalogHttp(addonHttpClient(get()))) }
    single { AddonLibrary(EncryptedAddonStore.create(androidContext()), get()) }
    single { AddonPlaylistCache.create(androidContext()) }
    single { AddonChannelDataRepository(androidContext(), CatalogHttp(addonHttpClient(get()))) }
    single { AddonPlaylistRepository(get(), get(), get(), get(), get(), androidContext(), get(), get()) }
    single { AddonGuideImporter(addonHttpClient(get())) }
    single { AddonPresetGuides(androidContext(), get(), get(), get(), get(), get(), get(), get()) }
    single { AddonGuideReader(get()) }
    // One bounded, credential-free image loader for user-supplied add-on artwork. It is app-scoped
    // (not rebuilt per visit) and has no disk cache, so closing Add-ons cannot leak a Coil loader.
    // Its client has a finite whole-call deadline, unlike the long-lived media client.
    single<ImageLoader>(named(ADDON_IMAGE_LOADER)) {
        ImageLoader.Builder(androidContext())
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { addonImageClient(get()) })) }
            .memoryCache { MemoryCache.Builder().maxSizeBytes(32L * 1024L * 1024L).build() }
            .diskCache(null)
            .build()
    }
    viewModel { AddonsViewModel(get(), get(), playlists = get()) }
    viewModel(named(ADDON_TV_BROWSER)) { AddonsViewModel(get(), get(), browseSection = AddonBrowseSection.TV, playlists = get()) }
    viewModel(named(ADDON_ENTERTAINMENT_BROWSER)) { AddonsViewModel(get(), get(), browseSection = AddonBrowseSection.ENTERTAINMENT) }
}
