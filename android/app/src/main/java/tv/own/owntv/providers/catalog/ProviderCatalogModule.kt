package tv.own.owntv.providers.catalog

import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import tv.own.owntv.features.catalog.ProviderCatalogViewModel
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.airtel.AirtelCatalogSource
import tv.own.owntv.providers.fastway.FastwayCatalogSource
import tv.own.owntv.providers.iptvorg.IptvOrgCatalog
import tv.own.owntv.providers.iptvorg.IptvOrgCatalogSource
import tv.own.owntv.providers.iptvorg.IptvOrgFeed
import tv.own.owntv.providers.jiotv.JioTvCatalogSource
import tv.own.owntv.providers.jiotvplus.JioTvPlusCatalogSource
import tv.own.owntv.providers.playbox.PlayboxTvCatalogSource
import tv.own.owntv.providers.tataplay.TataPlayCatalogSource
import tv.own.owntv.providers.vzy.VzyCatalogSource
import tv.own.owntv.providers.sync.ProviderRoomSync

internal val providerCatalogModule = module {
    single { CatalogHttp(get()) }
    // One process-local snapshot of the fixed official feed, shared by its catalogue source and
    // playback resolver so a normal tune never re-reads the whole public index.
    single<IptvOrgCatalog> { IptvOrgFeed() }
    single<ProviderCatalogSource>(named(ProviderId.JIOTV)) { JioTvCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.JIOTV_PLUS)) { JioTvPlusCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.FASTWAY)) { FastwayCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.AIRTEL_XSTREAM)) { AirtelCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.TATA_PLAY)) { TataPlayCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.PLAYBOX_TV)) { PlayboxTvCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.VZY)) { VzyCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.IPTV_ORG)) { IptvOrgCatalogSource(get()) }
    viewModel { ProviderCatalogViewModel(get(), getAll<ProviderCatalogSource>()) }
    // Projects the active provider session into the Room tables the imported OwnTV screens read.
    // Resolved lazily: constructing it touches no database; OwnTVApp starts it once, and until a
    // session is restored it does nothing but one source-list read.
    single {
        ProviderRoomSync(
            context = get(),
            manager = get(),
            catalogSources = getAll<ProviderCatalogSource>(),
            sourceDao = get(),
            channelDao = get(),
            categoryDao = get(),
            epgDao = get(),
            profileDao = get(),
            settings = get(),
            scope = get(),
        )
    }
}
