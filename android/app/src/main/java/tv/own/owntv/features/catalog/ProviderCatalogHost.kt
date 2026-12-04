package tv.own.owntv.features.catalog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import tv.own.owntv.features.playback.NativeLiveTuneSource
import tv.own.owntv.features.providers.ProviderManagerScreen

/**
 * The native app destination: the Provider Manager when no provider is active, otherwise the active
 * provider's catalogue. The manager remains the only sign-in/switch/sign-out surface.
 *
 * Opening the manager from the catalogue keeps it open while the user switches providers; Back then
 * returns to the (re-keyed) catalogue. Opening it because no provider is active hands off to the
 * catalogue as soon as one becomes active. Back with no active provider exits the app.
 *
 * The revision key belongs to [ProviderCatalogScreen], around the catalogue's own navigation state
 * only. Nothing is keyed around this destination: the player overlay and its launch selection live
 * above the catalogue key, so a resolver-owned credential refresh that advances the revision while a
 * tune is resolving or playing cannot dispose the engine.
 */
@Composable
internal fun ProviderCatalogHost(onExit: () -> Unit, modifier: Modifier = Modifier) {
    val vm: ProviderCatalogViewModel = koinViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val playback = koinInject<NativeLiveTuneSource>()
    var managerOpen by rememberSaveable { mutableStateOf(false) }
    val hasActiveProvider = state.activeProvider != null
    // Watch live is offered only when the active provider has a compiled native playback source.
    // Guide remains the ordinary action either way.
    val canWatchLive = playback.supports(state.activeProvider)

    // Logging out of the active provider while the manager is open must drop the explicit
    // chooser flag: a later sign-in then hands off to the catalogue exactly like a signed-out
    // launch, instead of staying on the manager until Back.
    LaunchedEffect(hasActiveProvider) {
        if (!hasActiveProvider) managerOpen = false
    }

    if (!hasActiveProvider || managerOpen) {
        ProviderManagerScreen(
            onExit = {
                if (hasActiveProvider) managerOpen = false else onExit()
            },
            modifier = modifier,
        )
    } else {
        ProviderCatalogScreen(
            state = state,
            vm = vm,
            onOpenProviders = { managerOpen = true },
            onExit = onExit,
            canWatchLive = canWatchLive,
            modifier = modifier,
        )
    }
}
