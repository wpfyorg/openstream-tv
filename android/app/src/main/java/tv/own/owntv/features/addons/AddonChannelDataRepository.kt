package tv.own.owntv.features.addons

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import tv.own.owntv.providers.catalog.CatalogHttp

/**
 * Decode one local pack without ever letting its contents escape as a failure.
 * A truncated, malformed, gzip-corrupt or oversized last-good file returns null,
 * and the caller keeps the bundled seed.
 */
internal fun decodeAddonChannelData(bytes: ByteArray): AddonChannelData? = try {
    AddonChannelData.parse(bytes)
} catch (_: IllegalArgumentException) {
    null
} catch (_: org.json.JSONException) {
    null
} catch (_: IOException) {
    null
} catch (_: AddonException) {
    null
}

/** The last-good policy: a cached pack replaces the seed only when it is strictly newer. */
internal fun lastGoodAddonChannelData(seed: AddonChannelData, cached: AddonChannelData?): AddonChannelData =
    cached?.takeIf { it.release > seed.release } ?: seed

/** One public file; never sends the installed channel list, configured guide URLs or identity. */
internal class AddonChannelDataRepository(context: Context, private val http: CatalogHttp) {
    private val asset = context.applicationContext.assets
    private val file = AtomicFile(File(context.noBackupFilesDir, "addon-channel-data.json"))
    private val lock = Mutex()
    private val refreshLock = Mutex()
    private var loaded = false
    private var lastAttempt = 0L
    private val _data = MutableStateFlow(AddonChannelData.empty)
    val data = _data.asStateFlow()

    suspend fun load(): AddonChannelData = withContext(Dispatchers.IO) {
        lock.withLock { loadLocked() }
    }

    /**
     * Refresh only while visiting these surfaces; throttle across screens even on failure.
     *
     * One fixed canonical repository address over TLS, no redirect, a 20-second whole-call
     * deadline and a 1 MiB decompressed ceiling (the shared reader bounds the decoded body, so a
     * gzip transport cannot expand past it). A strictly higher release replaces the app-private
     * copy atomically; anything older, equal, malformed or oversized leaves the last good copy,
     * and then the bundled seed, in place.
     */
    suspend fun refreshIfDue(): Boolean = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val cached = load()
            val clock = android.os.SystemClock.elapsedRealtime()
            if (lastAttempt != 0L && clock - lastAttempt < DAY_MS) return@withLock false
            lastAttempt = clock.coerceAtLeast(1L)
            val text = try {
                http.read(Request.Builder().url(PUBLICATION).build(), AddonChannelData.MAX_BYTES.toLong())
            } catch (_: IOException) {
                return@withLock false
            }
            val fresh = decode(text) ?: return@withLock false
            if (fresh.release <= cached.release) return@withLock false
            val stream = try { file.startWrite() } catch (_: IOException) { return@withLock false }
            try {
                stream.write(text.toByteArray(Charsets.UTF_8))
                file.finishWrite(stream)
            } catch (_: IOException) {
                file.failWrite(stream)
                return@withLock false
            }
            _data.value = fresh
            true
        }
    }

    private fun loadLocked(): AddonChannelData {
        if (loaded) return _data.value
        val seed = read { asset.open(ASSET) } ?: AddonChannelData.empty
        val cached = read { file.openRead() }
        val value = lastGoodAddonChannelData(seed, cached)
        _data.value = value
        loaded = true
        return value
    }

    private fun read(open: () -> java.io.InputStream): AddonChannelData? = try {
        open().use { input ->
            val sink = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (sink.size() + count > AddonChannelData.MAX_BYTES) return@use null
                sink.write(buffer, 0, count)
            }
            decodeAddonChannelData(sink.toByteArray())
        }
    } catch (_: IOException) { null }

    private fun decode(text: String) = decodeAddonChannelData(text.toByteArray(Charsets.UTF_8))

    companion object {
        private const val ASSET = "openstream/addon-channel-data.json"
        private const val PUBLICATION = "https://raw.githubusercontent.com/wpfyorg/openstream-tv/main/android/app/src/main/assets/" + ASSET
        private const val DAY_MS = 86_400_000L
    }
}
