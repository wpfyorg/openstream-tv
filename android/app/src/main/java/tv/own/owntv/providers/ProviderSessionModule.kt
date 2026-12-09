package tv.own.owntv.providers

import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import tv.own.owntv.providers.transfer.ProviderLoginTransferService

/**
 * The session boundary as a single process-wide instance: one encrypted store, one active
 * provider, one source of truth the adapters and the Provider Manager share. Register this
 * module with the app's Koin modules.
 */
val providerSessionModule = module {
    single { ProviderSessionManager.create(androidContext()) }
    // The single app-owned installation identity source. Every provider adapter resolves this
    // same Koin singleton, so a transferred login and the adapter that later uses it present the
    // same locally generated identity.
    single { ProviderInstallationIds.forApp(androidContext()) }
    single { ProviderLoginTransferService(get(), get()) }
}
