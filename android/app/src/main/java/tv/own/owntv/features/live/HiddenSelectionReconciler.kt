package tv.own.owntv.features.live

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.live.LiveBuiltIns
import tv.own.owntv.core.live.LiveKey

/**
 * A hidden All or Catch-up — at a cold start, from a remembered key, after a playlist switch,
 * switched off in Settings, or when the effective topic is reset — must move to
 * [LiveViewModel.fallbackKey]. Lives outside [LiveViewModel] so that move can be tested without the
 * view model's Android, Room and player dependencies. The identity filter skips the `stateIn`
 * placeholder, so a rail not loaded yet cannot pick Favorites over the first folder.
 *
 * [filters] is the user's filter intent, not the paused browse filters. It is both the trigger that
 * re-evaluates on an All-topics reset and the source of the decision: the latest value is read
 * inside the block, so a gesture that sets the topic and moves the scope to All cannot race its own
 * emission. A hidden All stays only while the rail still offers that topic (see
 * [topicKeepsHiddenAll] and [availableTopic]); clearing the topic falls back even when the rail and
 * settings have not emitted.
 *
 * A fallback is a scope change like `select`/`place`, so it goes through the same folder/topic
 * invariant: landing on a category folder clears the requested topic (keeping the country), because
 * a stale topic that later becomes available again would otherwise recombine with the folder and
 * empty the list. Set scopes (Favorites/Recents/All) keep their topic.
 */
internal suspend fun reconcileHiddenSelection(
    rail: Flow<List<LiveRailItem>>,
    placeholder: List<LiveRailItem>,
    builtIns: Flow<LiveBuiltIns>,
    selected: MutableStateFlow<LiveKey>,
    filters: MutableStateFlow<LiveBrowseFilters>,
    isLocked: () -> Boolean,
) = combine(
    rail.filter { it !== placeholder },
    builtIns,
    selected,
    filters,
) { items, shown, current, _ ->
    val topic = availableTopic(filters.value.topicId, items)
    when {
        shown.shows(current) -> null
        topicKeepsHiddenAll(current, topic) -> null
        else -> LiveViewModel.fallbackKey(items)
    }
}.collect { next ->
    if (!isLocked() && next != null) {
        filters.value = filtersForScope(filters.value, next)
        selected.value = next
    }
}

/**
 * After a playlist or profile switch drops the selected folder [stale], wait for a loaded rail (not
 * [placeholder]) that no longer lists it and land on its [LiveViewModel.fallbackKey], so a hidden All
 * never picks a folder from the old playlist's rail. All when no such rail arrives within [timeoutMs].
 */
internal suspend fun fallbackAfterSwitch(rail: Flow<List<LiveRailItem>>, placeholder: List<LiveRailItem>, stale: LiveKey, timeoutMs: Long = 5_000): LiveKey =
    withTimeoutOrNull(timeoutMs) { rail.first { r -> r !== placeholder && r.none { it.key == stale } } }?.let(LiveViewModel::fallbackKey) ?: LiveKey.All
