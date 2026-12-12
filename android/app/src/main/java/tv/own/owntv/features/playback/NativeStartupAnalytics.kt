package tv.own.owntv.features.playback

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.media3.exoplayer.drm.KeyRequestInfo
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.util.EnumSet

/** Also used as the opaque MediaItem tag. Contains no media, session or channel information. */
internal class NativeStartupWindow(private val prepareMs: Long) {
    private val seen = EnumSet.noneOf(NativePlaybackTiming::class.java)
    val finished: Boolean get() = NativePlaybackTiming.FIRST_FRAME in seen

    fun elapsedOnce(tag: Any?, stage: NativePlaybackTiming, eventMs: Long): Long? {
        if (tag !== this || finished || eventMs < prepareMs || !seen.add(stage)) return null
        return eventMs - prepareMs
    }
}

/** Only retain the opaque item tag, never the Window (which can also contain a manifest). */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun EventTime.itemTag(): Any? =
    if (windowIndex in 0 until timeline.windowCount)
        timeline.getWindow(windowIndex, Timeline.Window()).mediaItem.localConfiguration?.tag
    else null

/** Installed only in debug or diagnostic builds. All offsets use Media3's elapsed-realtime clock, not host/log arrival time. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NativeStartupAnalytics : AnalyticsListener {
    private var current: NativeStartupWindow? = null

    fun begin(elapsedRealtimeMs: Long): Any =
        NativeStartupWindow(elapsedRealtimeMs).also { current = it }

    fun clear() { current = null }

    private fun stage(event: EventTime, timing: NativePlaybackTiming, marker: NativePlaybackMarker? = null) {
        val trace = current ?: return
        if (marker == null && trace.finished) return
        val tag = event.itemTag() ?: return
        if (marker != null && tag === trace) NativePlaybackLog.marker(marker)
        trace.elapsedOnce(tag, timing, event.realtimeMs)?.let { NativePlaybackLog.duration(timing, it) }
    }

    override fun onLoadCompleted(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
        // Read only the fixed data type. LoadEventInfo can carry a private URI/headers; never inspect it.
        val timing = when (mediaLoadData.dataType) {
            C.DATA_TYPE_MANIFEST -> NativePlaybackTiming.FIRST_MANIFEST
            C.DATA_TYPE_TIME_SYNCHRONIZATION -> NativePlaybackTiming.CLOCK_SYNC
            C.DATA_TYPE_MEDIA, C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE -> NativePlaybackTiming.FIRST_MEDIA_LOAD
            else -> return
        }
        stage(eventTime, timing)
    }

    override fun onDrmSessionAcquired(eventTime: EventTime, state: Int) =
        stage(eventTime, NativePlaybackTiming.DRM_SESSION)

    override fun onDrmKeysLoaded(eventTime: EventTime, keyRequestInfo: KeyRequestInfo) =
        stage(eventTime, NativePlaybackTiming.KEYS_READY, NativePlaybackMarker.DRM_KEYS)

    override fun onVideoDecoderInitialized(
        eventTime: EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) = stage(eventTime, NativePlaybackTiming.DECODER_READY)

    override fun onRenderedFirstFrame(eventTime: EventTime, output: Any, renderTimeMs: Long) =
        stage(eventTime, NativePlaybackTiming.FIRST_FRAME, NativePlaybackMarker.FIRST_FRAME)
}
