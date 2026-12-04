package tv.own.owntv.providers

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/**
 * The app-owned installation identifiers the JioTV, JioTV+, Airtel, and VZY adapters present as device
 * identity. These app-owned device ids must survive launches and sign-outs alike; a fresh random id
 * per launch would make a provider treat every cold start as a new device. JioTV, Airtel, and VZY
 * use 16-hex values; VZY adds its `ATV_` wire prefix. JioTV+ also uses its existing 16-hex id.
 *
 * This is non-credential installation data, not a session: it is not authenticated, never changes
 * on logout, and is not part of [ProviderSessionManager]. [forApp] stores it in
 * `Context.noBackupFilesDir`, which is app-private and excluded from cloud backup and
 * device-transfer, so an id can never be restored onto another device where the provider has
 * already associated it with a different installation.
 *
 * The file is read once, on the first [jioTvDeviceId] / [jioTvPlusAndroidId] access, and written
 * only when a value is missing or unusable. A stored value that is still 16 hex characters is
 * reused verbatim; a corrupt file is repaired without touching a valid sibling value. The ids are
 * credential-adjacent and are never logged or rendered.
 */
class ProviderInstallationIds(
    private val file: File,
    private val random: SecureRandom = SecureRandom(),
) {

    private val lock = Any()
    private var loaded = false
    private var jioTvId: String = ""
    private var jioTvPlusId: String = ""
    private var airtelId: String = ""
    private var vzyId: String = ""

    /** The 16-hex device id JioTV sends as its `androidId` / `deviceId`. */
    fun jioTvDeviceId(): String = synchronized(lock) {
        ensureLoadedLocked()
        jioTvId
    }

    /** The 16-hex android id JioTV+ presents through its Fire TV device profile. */
    fun jioTvPlusAndroidId(): String = synchronized(lock) {
        ensureLoadedLocked()
        jioTvPlusId
    }

    fun airtelDeviceId(): String = synchronized(lock) {
        ensureLoadedLocked()
        airtelId
    }

    fun vzyDeviceId(): String = synchronized(lock) {
        ensureLoadedLocked()
        "ATV_$vzyId"
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val stored = readStored()
        val storedJioTv = stored[KEY_JIO_TV]?.takeIf { isValidId(it) }
        val storedJioTvPlus = stored[KEY_JIO_TV_PLUS]?.takeIf { isValidId(it) }
        val storedAirtel = stored[KEY_AIRTEL]?.takeIf { isValidId(it) }
        val storedVzy = stored[KEY_VZY]?.takeIf { isValidId(it) }
        jioTvId = storedJioTv ?: newId()
        jioTvPlusId = storedJioTvPlus ?: newId()
        airtelId = storedAirtel ?: newId()
        vzyId = storedVzy ?: newId()
        if (jioTvPlusId == jioTvId) {
            // The two providers must not share an installation identity, even if a stored file was
            // hand-edited to repeat one value.
            jioTvPlusId = newId()
        }
        if (
            storedJioTv == null || storedJioTvPlus == null || jioTvPlusId != storedJioTvPlus ||
            storedAirtel == null || storedVzy == null
        ) {
            writeStored()
        }
    }

    private fun readStored(): Map<String, String> {
        val text = try {
            file.readText()
        } catch (_: IOException) {
            return emptyMap()
        } catch (_: SecurityException) {
            return emptyMap()
        }
        return buildMap {
            text.lineSequence().forEach { line ->
                val separator = line.indexOf('=')
                if (separator > 0) {
                    put(line.substring(0, separator), line.substring(separator + 1).trim())
                }
            }
        }
    }

    private fun writeStored() {
        val text = buildString {
            append(KEY_JIO_TV).append('=').append(jioTvId).append('\n')
            append(KEY_JIO_TV_PLUS).append('=').append(jioTvPlusId).append('\n')
            append(KEY_AIRTEL).append('=').append(airtelId).append('\n')
            append(KEY_VZY).append('=').append(vzyId).append('\n')
        }
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
            temp.writeText(text)
            if (!temp.renameTo(file)) {
                file.writeText(text)
                temp.delete()
            }
        } catch (_: IOException) {
            // A read-only data directory leaves the in-process ids usable for this launch; the next
            // launch simply generates a new pair rather than crashing the Provider Manager.
        } catch (_: SecurityException) {
            // Same as above: storage being unavailable must not take the app down.
        }
    }

    companion object {
        internal const val FILE_NAME = "provider_installation_ids.txt"
        internal const val KEY_JIO_TV = "jiotv"
        internal const val KEY_JIO_TV_PLUS = "jiotvplus"
        internal const val KEY_AIRTEL = "airtel"
        internal const val KEY_VZY = "vzy"
        private const val TEMP_SUFFIX = ".tmp"
        private val ID_PATTERN = Regex("^[0-9a-fA-F]{16}$")

        /** The production location: app-private and outside every backup channel. */
        fun forApp(context: Context): ProviderInstallationIds =
            ProviderInstallationIds(File(context.noBackupFilesDir, FILE_NAME))

        internal fun isValidId(value: String): Boolean = ID_PATTERN.matches(value)

        private fun newId(random: SecureRandom): String {
            val bytes = ByteArray(8)
            random.nextBytes(bytes)
            return bytes.joinToString(separator = "") { byte ->
                (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
        }
    }

    private fun newId(): String = newId(random)
}
