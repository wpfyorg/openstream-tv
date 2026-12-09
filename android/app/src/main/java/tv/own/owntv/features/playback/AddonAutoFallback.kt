package tv.own.owntv.features.playback

import tv.own.owntv.features.addons.AddonLimits
import tv.own.owntv.features.addons.AddonStream

/** Only explicit, non-auth player failures are evidence that trying another Auto link is safe. */
internal enum class AddonPlaybackFailure {
    HTTP,
    NETWORK,
    UNSUPPORTED,
    AUTHORIZATION,
    DRM,
    UNKNOWN,
    CANCELLED,
}

/** Bounded, ordered Auto-only attempt cursor. Manual choices never opt into this policy. */
internal class AddonAutoFallback(
    private val resolveNext: suspend () -> AddonStream?,
    private val automatic: Boolean,
) {
    private val seen = HashSet<String>()
    private var attempts = 0

    suspend fun first(): AddonStream? = next()

    suspend fun afterFailure(failure: AddonPlaybackFailure, stillCurrent: Boolean): AddonStream? {
        if (!automatic || !stillCurrent || failure !in RETRYABLE) return null
        return next()
    }

    private suspend fun next(): AddonStream? {
        while (attempts < MAX_ATTEMPTS) {
            val candidate = resolveNext() ?: return null
            attempts++
            val url = candidate.url?.toString() ?: continue
            if (candidate.playable && seen.add(url)) return candidate
        }
        return null
    }

    private companion object {
        const val MAX_ATTEMPTS = AddonLimits.MAX_STREAMS
        val RETRYABLE = setOf(AddonPlaybackFailure.HTTP, AddonPlaybackFailure.NETWORK, AddonPlaybackFailure.UNSUPPORTED)
    }
}
