package tv.own.owntv.providers

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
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
 * Ordinary adapters load the file once. Transfer can retry an unconfirmed identity, using valid
 * on-disk values in preference to in-process fallbacks. A file is written only when proven absent
 * or a readable record needs repair. An unreadable record stays untouched; fallbacks are never
 * confirmed while storage is unreadable. These ids are credential-adjacent and are not logged.
 */
class ProviderInstallationIds(
    private val file: File,
    private val random: SecureRandom = SecureRandom(),
    /** The write hook lets tests reproduce a transient storage failure without changing callers. */
    private val writeFile: (File, String) -> Unit = { target, text ->
        FileOutputStream(target).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
    },
    /** The underlying read, injectable so tests can reproduce an I/O or permission failure. */
    private val readFile: (File) -> String = { it.readText() },
) {

    private val lock = Any()
    private var loaded = false
    private var jioTvId: String = ""
    private var jioTvPlusId: String = ""
    private var airtelId: String = ""
    private var vzyId: String = ""
    private var confirmedJioTv = false
    private var confirmedJioTvPlus = false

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

    /** Transfer-only accessors refuse process-only identities when durable storage is unconfirmed. */
    @Throws(IOException::class)
    fun requireJioTvDeviceId(): String = synchronized(lock) {
        confirmForTransferLocked { confirmedJioTv }
        jioTvId
    }

    @Throws(IOException::class)
    fun requireJioTvPlusAndroidId(): String = synchronized(lock) {
        confirmForTransferLocked { confirmedJioTvPlus }
        jioTvPlusId
    }

    private fun confirmForTransferLocked(isConfirmed: () -> Boolean) {
        if (!loaded) {
            ensureLoadedLocked()
        } else if (!isConfirmed()) {
            loadFromDiskLocked()
        }
        if (!isConfirmed()) throw IOException()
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
        loadFromDiskLocked()
        loaded = true
    }

    private fun loadFromDiskLocked() {
        val read = readStored()
        if (read is Stored.Unreadable && loaded) return
        val stored = when (read) {
            is Stored.Present -> read.values
            Stored.Absent, Stored.Unreadable -> emptyMap()
        }
        val storedJioTv = stored[KEY_JIO_TV]?.takeIf { isValidId(it) }
        val storedJioTvPlus = stored[KEY_JIO_TV_PLUS]?.takeIf { isValidId(it) }
        val storedAirtel = stored[KEY_AIRTEL]?.takeIf { isValidId(it) }
        val storedVzy = stored[KEY_VZY]?.takeIf { isValidId(it) }
        // Retrying an absent or incomplete record retains the same fallbacks unless the disk
        // supplies an existing valid identity. Do not publish new random ids on every retry.
        jioTvId = storedJioTv ?: jioTvId.ifEmpty(::newId)
        jioTvPlusId = storedJioTvPlus ?: jioTvPlusId.ifEmpty(::newId)
        airtelId = storedAirtel ?: airtelId.ifEmpty(::newId)
        vzyId = storedVzy ?: vzyId.ifEmpty(::newId)
        if (jioTvPlusId == jioTvId) {
            // The two providers must not share an installation identity, even if a stored file was
            // hand-edited to repeat one value.
            jioTvPlusId = newId()
        }
        // Only a proven-absent file or a readable-but-malformed record is repaired. A read that
        // failed for any other reason may be transient (or the file merely unreadable right now),
        // so the existing record is left untouched and in-memory ids remain unconfirmed.
        val repair = when (read) {
            Stored.Absent -> true
            Stored.Unreadable -> false
            is Stored.Present ->
                storedJioTv == null || storedJioTvPlus == null || jioTvPlusId != storedJioTvPlus ||
                    storedAirtel == null || storedVzy == null
        }
        val writeConfirmed = if (repair) writeStored() else false
        // A valid value that was read unchanged remains confirmed if repairing an unrelated
        // field failed. Values generated or changed in this process are confirmed only by a
        // successful atomic repair write.
        confirmedJioTv = writeConfirmed ||
            (read is Stored.Present && storedJioTv == jioTvId)
        confirmedJioTvPlus = writeConfirmed ||
            (read is Stored.Present && storedJioTvPlus == jioTvPlusId)
    }

    private fun readStored(): Stored {
        val text = try {
            // Files.notExists is true only when absence is proven; a permission or path-resolution
            // failure is "unknown" (false) and falls through to the read, so an unreadable record
            // can never be mistaken for a fresh install and overwritten.
            if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return Stored.Absent
            readFile(file)
        } catch (_: IOException) {
            return Stored.Unreadable
        } catch (_: SecurityException) {
            return Stored.Unreadable
        }
        return Stored.Present(
            buildMap {
                text.lineSequence().forEach { line ->
                    val separator = line.indexOf('=')
                    if (separator > 0) {
                        put(line.substring(0, separator), line.substring(separator + 1).trim())
                    }
                }
            },
        )
    }

    private sealed interface Stored {
        data class Present(val values: Map<String, String>) : Stored

        data object Absent : Stored

        data object Unreadable : Stored
    }

    private fun writeStored(): Boolean {
        val text = buildString {
            append(KEY_JIO_TV).append('=').append(jioTvId).append('\n')
            append(KEY_JIO_TV_PLUS).append('=').append(jioTvPlusId).append('\n')
            append(KEY_AIRTEL).append('=').append(airtelId).append('\n')
            append(KEY_VZY).append('=').append(vzyId).append('\n')
        }
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        try {
            file.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException()
                }
            }
            writeFile(temp, text)
            // Never fall back to writing directly over the live record: a failed atomic replacement
            // leaves the previous installation identity intact.
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            val confirmed = readFile(file)
            if (confirmed != text) throw IOException()
            return true
        } catch (_: IOException) {
            // Normal adapter callers keep process-only ids; transfer callers require a confirmed write.
        } catch (_: SecurityException) {
            // Same as above: storage being unavailable must not take the app down.
        } finally {
            // A failed write or rename must not leave a stale temp file beside the record. Cleanup
            // is best effort: a denied stat/delete must not escape after the write failure was
            // already handled, or it would take startup down late.
            try {
                if (temp.exists()) temp.delete()
            } catch (_: SecurityException) {
                // Leave the stale temp file behind rather than crash.
            }
        }
        return false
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
