package tv.own.owntv.features.live

import androidx.compose.runtime.Immutable
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.core.live.LiveKey

/** A rail entry. Favorites/History carry an [icon] rendered inline before the title. */
@Immutable
data class LiveRailItem(
    val key: LiveKey,
    val title: String? = null,
    val icon: OwnTVIcon? = null,
    val providerName: String? = null,
    /** The playlist a folder belongs to: its mark in the Movies / Series category list. */
    val sourceId: Long? = null,
    /** Behind the Customize PIN (it shows a lock); [sealed] while this session has not opened it. */
    val locked: Boolean = false,
    val sealed: Boolean = false,
)

/**
 * Favorites / Recently watched / Catch-up / All are renderable browse scopes; a provider folder or
 * a user category is a channel set instead. Used by the filter strip so its scope shortcuts match
 * the rail the user actually sees (Settings → Browsing can hide All and Catch-up).
 */
internal val LiveRailItem.isBuiltInScope: Boolean
    get() = when (key) {
        LiveKey.Favorites, LiveKey.History, LiveKey.Catchup, LiveKey.All -> true
        is LiveKey.Folder, is LiveKey.Custom -> false
    }

/** The scope shortcuts the Live filter strip offers: exactly the built-ins the rendered rail shows. */
internal fun liveScopeShortcuts(rail: List<LiveRailItem>): List<LiveRailItem> = rail.filter { it.isBuiltInScope }
