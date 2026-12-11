package tv.own.owntv.features.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.playback.NativeTuneUi

/**
 * The channel a browse pane's native preview takes, or null when it must show no picture.
 *
 * Only a provider projection row has a native tune to run: a playlist row belongs to the shared
 * [tv.own.owntv.player.LivePreviewEngine] instead. The pane plays only the channel it was asked to
 * play ([paneChannelId], set by Live TV's preview, the Guide's OK, or a full-screen tune the pane
 * takes back) and only while the pane may show video at all ([showVideo] — preview enabled, the
 * Guide's own preview on, and no full/mini player owning the surface). A highlight moved to another
 * channel therefore stops the old picture at once rather than leaving it under the new channel's
 * name, and a fullscreen handoff disposes it before the player opens.
 *
 * Live TV's stage and the TV Guide's tile both decide through this one function, so the two panes
 * cannot drift apart on which channel they preview.
 */
internal fun nativePaneChannel(
    channel: ChannelEntity?,
    isProviderChannel: (ChannelEntity) -> Boolean,
    paneChannelId: Long?,
    showVideo: Boolean,
): ChannelEntity? = channel
    ?.takeIf(isProviderChannel)
    ?.takeIf { showVideo && it.id == paneChannelId }

internal data class NativePanePreview(val tune: NativeTuneUi? = null, val starting: Boolean = false)

/**
 * Runs the authenticated native preview for [channel] while this composition is STARTED, and stops
 * and releases it as soon as the composition leaves (another channel, preview disabled, the Guide or
 * Live list left, Add-ons opened, full-screen handed the surface on).
 *
 * The tune is [LiveViewModel.runNativePreview]'s: the preview-only [tv.own.owntv.features.playback.NativeLiveTuneHost],
 * which never refreshes provider credentials and never writes watch history. Muted unless the
 * viewer opted into preview audio; changing that choice re-opens the tune audibly or silently.
 */
@Composable
internal fun rememberNativePanePreview(vm: LiveViewModel, channel: ChannelEntity): NativePanePreview {
    val audio by vm.livePreviewAudio.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(vm, channel.id, audio, lifecycle) {
        val preview by produceState(NativePanePreview(starting = true)) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                value = NativePanePreview(starting = true)
                try {
                    // Give the newly selected pane a frame before creating or releasing a decoder.
                    withFrameNanos { }
                    vm.runNativePreview(channel, muted = !audio) { value = NativePanePreview(tune = it) }
                } finally {
                    value = NativePanePreview()
                }
            }
        }
        preview
    }
}
