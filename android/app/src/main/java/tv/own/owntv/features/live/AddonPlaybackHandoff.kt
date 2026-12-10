package tv.own.owntv.features.live

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import tv.own.owntv.features.addons.AddonPlaylistSnapshot

/** A pending selection cannot outlive its exact publication, even if UI projection lags behind. */
internal fun matchesPendingAddonPublication(
    picked: AddonPlaylistSnapshot,
    projected: AddonPlaylistSnapshot?,
    published: AddonPlaylistSnapshot?,
    activeProfile: Long?,
): Boolean = picked === projected && picked === published && picked.profileId == activeProfile

/** Main-thread ownership of the connecting surface while an add-on tune awaits its frames. */
internal class AddonPlaybackHandoff {
    private var nextToken = 0L
    private val _active = MutableStateFlow<Long?>(null)
    val active = _active.asStateFlow()
    private var visible = true
    private var visibilityEpoch = 0L
    private var foregroundRequested = false

    fun begin(): Long = (++nextToken).also { _active.value = it }

    fun frameEpoch(token: Long): Long? = visibilityEpoch.takeIf { visible && isCurrent(token) }

    fun canFinishFrames(token: Long, epoch: Long): Boolean = frameEpoch(token) == epoch

    enum class FrameResult { SUPERSEDED, OPEN_PICK, RESUME_RETAINED, DROP_PICK }

    fun frameResult(token: Long, epoch: Long, pickUsable: Boolean, retainedUsable: Boolean): FrameResult = when {
        !canFinishFrames(token, epoch) -> FrameResult.SUPERSEDED
        pickUsable -> FrameResult.OPEN_PICK
        retainedUsable -> FrameResult.RESUME_RETAINED
        else -> FrameResult.DROP_PICK
    }

    /** Invalidate any deferred foreground authorization without dropping the pending selection. */
    fun background() {
        visible = false
        foregroundRequested = false
        visibilityEpoch++
    }

    /** Capture this before the asynchronous seal check; a later background makes it stale. */
    fun requestForeground(): Long {
        visible = false
        foregroundRequested = true
        return ++visibilityEpoch
    }

    /** Authorize only the matching foreground event; callers can then inspect [active]. */
    fun authorizeForeground(epoch: Long): Boolean {
        if (epoch != visibilityEpoch || !foregroundRequested) return false
        foregroundRequested = false
        visible = true
        return true
    }

    fun isCurrent(token: Long): Boolean = _active.value == token

    fun finish(token: Long) {
        if (isCurrent(token)) invalidate()
    }

    fun invalidate() {
        _active.value = null
    }

    /** An accepted zap owns the selection now, even if its tune starts after the debounce. */
    fun acceptZap(playable: Boolean): Boolean {
        if (!playable) return false
        invalidate()
        return true
    }
}
