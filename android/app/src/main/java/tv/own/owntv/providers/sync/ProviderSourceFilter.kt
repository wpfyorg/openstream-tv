package tv.own.owntv.providers.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.providers.ProviderSessionManager

/**
 * The profile's sources with provider projections narrowed to the active provider.
 *
 * Provider rows are deliberately retained in Room after sign-out so a re-login keeps favourites,
 * history and watch progress. Every consumer that computes from source ids therefore has to use
 * this view instead of raw `activeProfileSources`; ordinary playlists and independent local media
 * pass through unchanged.
 */
internal fun providerVisibleSources(
    sources: Flow<ActiveProfileSources>,
    sessions: ProviderSessionManager,
): Flow<ActiveProfileSources> =
    combine(
        sources,
        sessions.state
            .map { it.activeProvider }
            .distinctUntilChanged(),
    ) { current, activeProvider ->
        val visible = current.sources.filter { isProviderSourceVisible(it.url, activeProvider) }
        if (visible.size == current.sources.size) {
            current
        } else {
            ActiveProfileSources(current.profileId, visible)
        }
    }.distinctUntilChanged()
