package tv.own.owntv.providers

import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

/**
 * The session boundary as a single process-wide instance: one encrypted store, one active
 * provider, one source of truth the adapters and the Provider Manager share. Register this
 * module with the app's Koin modules.
 */
val providerSessionModule = module {
    single { ProviderSessionManager.create(androidContext()) }
}
