package tv.own.owntv.providers.catalog

import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import tv.own.owntv.R
import tv.own.owntv.core.database.transaction
import tv.own.owntv.features.catalog.ProviderCatalogViewModel
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.airtel.AirtelCatalogSource
import tv.own.owntv.providers.fastway.FastwayCatalogSource
import tv.own.owntv.providers.iptvorg.IptvOrgCatalog
import tv.own.owntv.providers.iptvorg.IptvOrgCatalogSource
import tv.own.owntv.providers.iptvorg.IptvOrgCountries
import tv.own.owntv.providers.iptvorg.IptvOrgFeed
import tv.own.owntv.providers.iptvorg.IptvOrgSnapshotStore
import tv.own.owntv.providers.jiotv.JioTvCatalogSource
import tv.own.owntv.providers.jiotv.JioTvAvailabilityStore
import tv.own.owntv.providers.jiotv.JioTvPlanReader
import tv.own.owntv.providers.jiotvplus.JioTvPlusCatalogSource
import tv.own.owntv.providers.playbox.PlayboxTvCatalogSource
import tv.own.owntv.providers.tataplay.TataPlayCatalogSource
import tv.own.owntv.providers.vzy.VzyCatalogSource
import tv.own.owntv.providers.sync.ProviderProjection
import tv.own.owntv.providers.sync.ProviderRoomSync

internal val providerCatalogModule = module {
    single { CatalogHttp(get()) }
    // One process-local snapshot of the fixed official feed, shared by its catalogue source and
    // playback resolver so a normal tune never re-reads the whole public index. The committed
    // snapshot is also kept in app-private no-backup storage so retained rows survive a restart.
    single { IptvOrgSnapshotStore.forApp(androidContext()) }
    single { IptvOrgFeed(snapshotStore = get()) }
    single<IptvOrgCatalog> { get<IptvOrgFeed>() }
    // Optional country metadata for the Live TV strip's country pill. Its own bounded reader; a
    // failed read never touches the feed's snapshot (see IptvOrgCountries).
    single { IptvOrgCountries() }
    single { JioTvAvailabilityStore.forApp(androidContext()) }
    single { JioTvPlanReader(get(), get()) }
    single<ProviderCatalogSource>(named(ProviderId.JIOTV)) { JioTvCatalogSource(get(), planReader = get()) }
    single<ProviderCatalogSource>(named(ProviderId.JIOTV_PLUS)) { JioTvPlusCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.FASTWAY)) { FastwayCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.AIRTEL_XSTREAM)) { AirtelCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.TATA_PLAY)) { TataPlayCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.PLAYBOX_TV)) { PlayboxTvCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.VZY)) { VzyCatalogSource(get()) }
    single<ProviderCatalogSource>(named(ProviderId.IPTV_ORG)) { IptvOrgCatalogSource(get()) }
    viewModel { ProviderCatalogViewModel(get(), getAll<ProviderCatalogSource>(), projection = get()) }
    // Projects the active provider session into the Room tables the imported OwnTV screens read.
    // Resolved lazily: constructing it touches no database; OwnTVApp starts it once, and until a
    // session is restored it does nothing but one source-list read.
    single {
        val context = androidContext()
        ProviderRoomSync(
            providerLabel = { provider ->
                context.getString(
                    when (provider) {
                        ProviderId.JIOTV -> R.string.ost_provider_jio_tv
                        ProviderId.JIOTV_PLUS -> R.string.ost_provider_jio_tv_plus
                        ProviderId.FASTWAY -> R.string.ost_provider_fastway
                        ProviderId.AIRTEL_XSTREAM -> R.string.ost_provider_airtel_xstream
                        ProviderId.TATA_PLAY -> R.string.ost_provider_tata_play
                        ProviderId.PLAYBOX_TV -> R.string.ost_provider_playbox_tv
                        ProviderId.VZY -> R.string.ost_provider_vzy
                        ProviderId.IPTV_ORG -> R.string.ost_provider_iptv_org
                    },
                )
            },
            manager = get(),
            catalogSources = getAll<ProviderCatalogSource>(),
            sourceDao = get(),
            channelDao = get(),
            categoryDao = get(),
            epgDao = get(),
            activeProfileId = get<tv.own.owntv.core.settings.SettingsRepository>().activeProfileId,
            defaultSourceId = get<tv.own.owntv.core.settings.SettingsRepository>().defaultSourceId,
            setDefaultSource = { get<tv.own.owntv.core.settings.SettingsRepository>().setDefaultSource(it) },
            transaction = { block ->
                // Core builds the database with a BundledSQLiteDriver; the androidx.room
                // withTransaction helper reaches openHelper and throws under a driver. Use core's
                // writer connection so a committed catalogue projection still reaches publish().
                get<tv.own.owntv.core.database.OwnTVDatabase>().transaction { block() }
            },
            scope = get(),
        )
    }
    single<ProviderProjection> { get<ProviderRoomSync>() }
}
