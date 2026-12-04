package tv.own.owntv.providers.catalog

import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import tv.own.owntv.features.catalog.ProviderCatalogViewModel
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.airtel.AirtelCatalogSource
import tv.own.owntv.providers.fastway.FastwayCatalogSource
import tv.own.owntv.providers.jiotv.JioTvCatalogSource
import tv.own.owntv.providers.jiotvplus.JioTvPlusCatalogSource
import tv.own.owntv.providers.playbox.PlayboxTvCatalogSource
import tv.own.owntv.providers.tataplay.TataPlayCatalogSource
import tv.own.owntv.providers.vzy.VzyCatalogSource

internal val providerCatalogModule = module {
    single { CatalogHttp(get()) }
    single<ProviderCatalogSource>(named(ProviderId.JIOTV)) { JioTvCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.JIOTV_PLUS)) { JioTvPlusCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.FASTWAY)) { FastwayCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.AIRTEL_XSTREAM)) { AirtelCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.TATA_PLAY)) { TataPlayCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.PLAYBOX_TV)) { PlayboxTvCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.VZY)) { VzyCatalogSource(get()) }
    viewModel { ProviderCatalogViewModel(get(), getAll<ProviderCatalogSource>()) }
}
