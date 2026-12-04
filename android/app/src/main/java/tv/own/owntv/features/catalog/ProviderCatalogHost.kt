package tv.own.owntv.features.catalog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.androidx.compose.koinViewModel
import tv.own.owntv.features.providers.ProviderManagerScreen

/**
 * The native app destination: the Provider Manager when no provider is active, otherwise the active
 * provider's catalogue. The manager remains the only sign-in/switch/sign-out surface.
 *
 * Opening the manager from the catalogue keeps it open while the user switches providers; Back then
 * returns to the (re-keyed) catalogue. Opening it because no provider is active hands off to the
 * catalogue as soon as one becomes active. Back with no active provider exits the app.
 *
 * The catalogue subtree is keyed by the provider revision. A provider switch therefore clears the
 * selected category/channel, the guide's window and the remote's focus; a normal programme refresh
 * changes the state without touching navigation.
 */
@Composable
internal fun ProviderCatalogHost(onExit: () -> Unit, modifier: Modifier = Modifier) {
    val vm: ProviderCatalogViewModel = koinViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    var managerOpen by rememberSaveable { mutableStateOf(false) }
    val hasActiveProvider = state.activeProvider != null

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
        key(state.revision) {
            ProviderCatalogScreen(
                state = state,
                vm = vm,
                onOpenProviders = { managerOpen = true },
                onExit = onExit,
                modifier = modifier,
            )
        }
    }
}
