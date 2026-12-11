package tv.own.owntv.features.sources

import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.sync.providerOfSourceUrl

/**
 * What the one source picker can select. A native provider is selected through the provider session
 * boundary, an ordinary playlist through `defaultSourceId`, and the cached add-on channels through
 * [SourceSelectionStore]. None of these are interchangeable IDs: an add-on list is never given a
 * fake provider or Room id, and a provider's synthetic Room projection is never treated as another
 * ordinary playlist.
 */
sealed interface SourceSelectionRef {
    /** Every ordinary playlist merged together (`defaultSourceId <= 0`). */
    data object All : SourceSelectionRef

    /** A signed-in native provider, switched through the provider session manager. */
    data class Provider(val provider: ProviderId) : SourceSelectionRef

    /** One ordinary M3U/Xtream/Stalker source, by its own Room source id. */
    data class Playlist(val sourceId: Long) : SourceSelectionRef

    /** The cached add-on live channel list, remembered per active adult profile. */
    data object Addon : SourceSelectionRef
}

enum class SourceInventoryKind { ALL, PROVIDER, ADDON, PLAYLIST }

/**
 * One row of the shared source inventory. [source] is only populated for ordinary playlists; a
 * provider row is described by [provider], and the add-on row by no id at all. Display strings are
 * resolved by the UI, so this model never needs to know a Room resource id.
 */
data class SourceInventoryItem(
    val ref: SourceSelectionRef,
    val kind: SourceInventoryKind,
    val name: String? = null,
    val provider: ProviderId? = null,
    val sourceId: Long? = null,
    val source: SourceEntity? = null,
    val active: Boolean = false,
)

/**
 * Providers are shown JioTV+ first in the current installation, then the remaining native providers
 * in a stable order; the active provider always leads so the selected row is where the user looks
 * first. Only signed-in providers belong in the inventory: a retained Room projection is not a
 * selectable source until its session is active again.
 */
private val providerDisplayOrder = listOf(
    ProviderId.JIOTV_PLUS,
    ProviderId.JIOTV,
    ProviderId.AIRTEL_XSTREAM,
    ProviderId.TATA_PLAY,
    ProviderId.FASTWAY,
    ProviderId.PLAYBOX_TV,
    ProviderId.VZY,
    ProviderId.IPTV_ORG,
)

private val inventoryPlaylistTypes = setOf(SourceType.M3U, SourceType.XTREAM, SourceType.STALKER)

/**
 * Builds the one inventory used by the shell's source pill/picker and Settings › Playlists.
 *
 * Order is deliberate: signed-in native providers first (active first, then JioTV+ first), the
 * cached add-on channels next when the active adult profile has one, then every ordinary
 * playlist/account by its own id, and finally "All playlists" when [includeAll] is requested.
 *
 * Provider projections are removed from the ordinary list by [providerOfSourceUrl], so a provider
 * can never appear twice. [defaultSourceId] is the existing source-filter key: it selects either an
 * ordinary playlist or a provider's projection row, while [addonSelected] overrides both without
 * inventing a Room or provider id.
 */
fun buildSourceInventory(
    signedInProviders: List<ProviderId>,
    activeProvider: ProviderId?,
    sources: List<SourceEntity>,
    defaultSourceId: Long,
    addonAvailable: Boolean,
    addonSelected: Boolean,
    includeAll: Boolean,
): List<SourceInventoryItem> {
    val ordinary = sources
        .asSequence()
        .filter { providerOfSourceUrl(it.url) == null }
        .filter { it.type in inventoryPlaylistTypes }
        .sortedBy { it.id }
        .toList()
    val selectedSource = sources.firstOrNull { it.id == defaultSourceId }
    // An add-on selection overrides the source filter without clearing it, so returning to Live or
    // Settings with the same profile restores the previous provider/playlist too.
    val selectedProvider = if (addonSelected) null else providerOfSourceUrl(selectedSource?.url)
    val selectedPlaylistId = if (addonSelected) null else {
        selectedSource?.takeIf { providerOfSourceUrl(it.url) == null }?.id
    }
    // Negative IDs other than -1 are transient sentinels, not the merged All view.
    val allActive = !addonSelected && defaultSourceId == -1L && selectedPlaylistId == null && selectedProvider == null
    val providers = signedInProviders
        .distinct()
        .sortedWith(
            compareBy<ProviderId> { it != activeProvider }
                .thenBy { providerDisplayOrder.indexOf(it).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE },
        )

    return buildList {
        providers.forEach { provider ->
            add(
                SourceInventoryItem(
                    ref = SourceSelectionRef.Provider(provider),
                    kind = SourceInventoryKind.PROVIDER,
                    name = provider.name,
                    provider = provider,
                    active = !addonSelected && selectedProvider == provider,
                ),
            )
        }
        if (addonAvailable) {
            add(
                SourceInventoryItem(
                    ref = SourceSelectionRef.Addon,
                    kind = SourceInventoryKind.ADDON,
                    active = addonSelected,
                ),
            )
        }
        ordinary.forEach { source ->
            add(
                SourceInventoryItem(
                    ref = SourceSelectionRef.Playlist(source.id),
                    kind = SourceInventoryKind.PLAYLIST,
                    name = source.name,
                    sourceId = source.id,
                    source = source,
                    active = !addonSelected && selectedPlaylistId == source.id,
                ),
            )
        }
        if (includeAll) {
            add(
                SourceInventoryItem(
                    ref = SourceSelectionRef.All,
                    kind = SourceInventoryKind.ALL,
                    active = allActive,
                ),
            )
        }
    }
}
