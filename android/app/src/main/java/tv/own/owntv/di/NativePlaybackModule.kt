package tv.own.owntv.di

import org.koin.core.qualifier.named
import org.koin.dsl.module
import tv.own.owntv.features.playback.NativeLiveTuneSource
import tv.own.owntv.features.playback.ResolverNativeLiveTuneSource
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.fastway.FastwayAdapter
import tv.own.owntv.providers.fastway.FastwayPlaybackSource
import tv.own.owntv.providers.iptvorg.IptvOrgPlaybackSource
import tv.own.owntv.providers.jiotv.JioTvPlaybackSource
import tv.own.owntv.providers.jiotvplus.JioTvPlusPlaybackSource
import tv.own.owntv.providers.playback.NativePlaybackResolver
import tv.own.owntv.providers.playback.ProviderPlaybackSource
import tv.own.owntv.providers.vzy.VzyPlaybackSource

/**
 * The native playback boundary and the live player's view of it.
 *
 * Provider playback sources belong to the provider work and are registered here, one per
 * [tv.own.owntv.providers.ProviderId], for example:
 *
 * ```
 * single<ProviderPlaybackSource>(named(ProviderId.JIOTV)) { JioTvPlaybackSource(get()) }
 * ```
 *
 * The resolver binding below is deliberately source-agnostic: `getAll<ProviderPlaybackSource>()`
 * returns whichever sources the current build registers, so adding a provider never changes the
 * lifecycle or the catalogue wiring that depends on `supports(provider)`.
 */
internal val nativePlaybackModule = module {
    single<ProviderPlaybackSource>(named(ProviderId.JIOTV)) { JioTvPlaybackSource(get(), availability = get()) }
    single<ProviderPlaybackSource>(named(ProviderId.JIOTV_PLUS)) { JioTvPlusPlaybackSource(get()) }
    single<ProviderPlaybackSource>(named(ProviderId.FASTWAY)) { FastwayPlaybackSource(get(), FastwayAdapter(get())) }
    single<ProviderPlaybackSource>(named(ProviderId.VZY)) { VzyPlaybackSource(get()) }
    single<ProviderPlaybackSource>(named(ProviderId.IPTV_ORG)) { IptvOrgPlaybackSource(get()) }
    single { NativePlaybackResolver(get(), getAll<ProviderPlaybackSource>()) }
    single<NativeLiveTuneSource> { ResolverNativeLiveTuneSource(get(), get()) }
}
