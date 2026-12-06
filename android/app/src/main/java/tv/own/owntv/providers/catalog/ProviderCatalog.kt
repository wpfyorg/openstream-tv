package tv.own.owntv.providers.catalog

import java.time.LocalDate
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession

/**
 * One live channel as the native catalogue boundary normalizes it.
 *
 * [id] is the stable, canonical channel id the app stores and shows. It is provider-prefixed where
 * the provider needs that (for example JioTV+'s `ex_<contentId>`), so it cannot collide with another
 * provider's ids. [guideId] is the identifier the provider's programme guide expects; it defaults to
 * [id] for sources whose guide uses the same key. [number] is the provider's channel number when it
 * has one, not an app-local ordering.
 */
internal data class ProviderChannel(
    val id: String,
    val name: String,
    val category: String? = null,
    val logoUrl: String? = null,
    val guideId: String? = id,
    val number: Int? = null,
)

/**
 * One programme interval, in epoch milliseconds (the unit the UI uses for layout and "now").
 * [channelId] is always a canonical [ProviderChannel.id], never a provider-specific guide id.
 */
internal data class ProviderProgramme(
    val channelId: String,
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val description: String? = null,
)

/**
 * A provider's read-only catalogue. Every method is cancellable and takes the session it should use;
 * credentials stay behind this interface and are never placed in [ProviderChannel] or
 * [ProviderProgramme].
 *
 * [guide] returns `null` when the provider has no guide support at all, and an empty list when it
 * supports a guide but has no programmes for the requested day/channels. Callers must keep those
 * distinct from a failed read. A source should only be asked for channels it returned from
 * [channels].
 */
internal interface ProviderCatalogSource {
    val provider: ProviderId

    suspend fun channels(session: ProviderSession): List<ProviderChannel>

    suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme>?

    /**
     * Called after [channels]'s rows committed to Room. A source whose playback cache is separate
     * from that catalogue can publish it only now; a failed/cancelled write never reaches here.
     */
    suspend fun committed(channels: List<ProviderChannel>) = Unit
}
