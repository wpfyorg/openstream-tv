package tv.own.owntv.features.live

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread ownership of the connecting surface while an add-on tune awaits its frames. */
internal class AddonPlaybackHandoff {
    private var nextToken = 0L
    private val _active = MutableStateFlow<Long?>(null)
    val active = _active.asStateFlow()

    fun begin(): Long = (++nextToken).also { _active.value = it }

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
