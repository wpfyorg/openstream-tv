package tv.own.owntv.providers

import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import tv.own.owntv.providers.jiotv.JioTvAdapter
import tv.own.owntv.providers.jiotvplus.JioTvPlusAdapter
import tv.own.owntv.providers.jiotvplus.JioTvPlusDevice
import tv.own.owntv.providers.tataplay.TataPlayAdapter
import tv.own.owntv.providers.airtel.AirtelDeviceIdentity
import tv.own.owntv.providers.airtel.AirtelXstreamAdapter
import tv.own.owntv.providers.vzy.VzyAdapter
import tv.own.owntv.providers.fastway.FastwayAdapter
import tv.own.owntv.providers.iptvorg.IptvOrgAdapter
import tv.own.owntv.providers.playbox.PlayboxTvAdapter

/**
 * The native provider adapters this build compiles in, each as one Koin singleton under its own
 * [ProviderId] qualifier. The qualifier makes a single adapter addressable by provider, while the
 * explicit [ProviderAdapter] type makes `getAll<ProviderAdapter>()` return all of them for the
 * Provider Manager. A new compiled adapter is one more `single<ProviderAdapter>(named(id))` block
 * here — the manager and its binding never change, and no placeholder is registered for a provider
 * whose implementation has not arrived.
 *
 * Every adapter that performs provider I/O shares the app's [okhttp3.OkHttpClient];
 * [installationIds] supplies the separate, app-owned device identities JioTV, JioTV+, Airtel and VZY
 * need, so these adapters reuse identity across launches. Tata Play and Fastway device details stay
 * inside their adapters. iptv-org is accountless, so its adapter performs no network call at all.
 */
fun providerAdapterModule(installationIds: ProviderInstallationIds): Module = module {
    single<ProviderAdapter>(named(ProviderId.JIOTV)) {
        JioTvAdapter(
            client = get(),
            deviceId = installationIds.jioTvDeviceId(),
        )
    }
    single<ProviderAdapter>(named(ProviderId.JIOTV_PLUS)) {
        JioTvPlusAdapter(
            client = get(),
            device = JioTvPlusDevice(androidId = installationIds.jioTvPlusAndroidId()),
        )
    }
    single<ProviderAdapter>(named(ProviderId.TATA_PLAY)) {
        TataPlayAdapter(client = get())
    }
    single<ProviderAdapter>(named(ProviderId.AIRTEL_XSTREAM)) {
        AirtelXstreamAdapter(
            okHttpClient = get(),
            device = AirtelDeviceIdentity.fromBuild(
                udid = installationIds.airtelDeviceId(),
            ),
        )
    }
    single<ProviderAdapter>(named(ProviderId.FASTWAY)) { FastwayAdapter(client = get()) }
    single<ProviderAdapter>(named(ProviderId.PLAYBOX_TV)) { PlayboxTvAdapter(client = get()) }
    single<ProviderAdapter>(named(ProviderId.VZY)) {
        VzyAdapter(client = get(), deviceId = installationIds.vzyDeviceId())
    }
    // Built-in public catalogue: no account, profile, token or device identity is needed.
    single<ProviderAdapter>(named(ProviderId.IPTV_ORG)) { IptvOrgAdapter() }
}
