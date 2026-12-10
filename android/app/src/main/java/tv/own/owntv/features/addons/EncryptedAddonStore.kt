package tv.own.owntv.features.addons

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import tv.own.owntv.providers.AesGcmSessionCipher
import tv.own.owntv.providers.AndroidKeystoreSessionKeys
import tv.own.owntv.providers.SealedSessionData
import tv.own.owntv.providers.SessionCipher
import tv.own.owntv.providers.SessionCipherException

/** What an encrypted add-on store read produced. */
internal sealed interface AddonStoreRead {
    data object Empty : AddonStoreRead

    data class Loaded(val entries: List<AddonEntry>) : AddonStoreRead

    data object Unreadable : AddonStoreRead
}

internal sealed interface AddonStoreWrite {
    data object Written : AddonStoreWrite

    data object Failed : AddonStoreWrite
}

/**
 * The add-on library file: an app-private, AndroidKeyStore-encrypted snapshot of the manifest URLs
 * and their normalised manifest metadata. A manifest URL can carry a private configuration token,
 * so it is never stored in plain text and never leaves the device (the file lives in
 * `noBackupFilesDir`). The on-disk format mirrors the provider-session store's authenticated header
 * discipline, with its own magic so the two files can never be confused or decrypted as each other.
 *
 * Writes are atomic; a failed write leaves the previous snapshot intact. Reads are bounded before
 * allocation and reject anything that is not this store's exact format.
 */
internal class EncryptedAddonStore(
    private val file: File,
    private val cipher: SessionCipher,
) {

    private val lock = Any()

    fun read(): AddonStoreRead = synchronized(lock) {
        when (presence()) {
            Presence.ABSENT -> return AddonStoreRead.Empty
            Presence.UNREADABLE -> return AddonStoreRead.Unreadable
            Presence.REGULAR -> Unit
        }
        try {
            if (file.length() > AddonLimits.MAX_STORED_ENTRIES_BYTES) return AddonStoreRead.Unreadable
            val bytes = file.readBytes()
            if (bytes.size > AddonLimits.MAX_STORED_ENTRIES_BYTES || bytes.size < MIN_FILE_BYTES) {
                return AddonStoreRead.Unreadable
            }
            if (!bytes.startsWith(MAGIC_BYTES)) return AddonStoreRead.Unreadable
            if (bytes[MAGIC_BYTES.size] != FORMAT_VERSION) return AddonStoreRead.Unreadable
            val ivLength = bytes[MAGIC_BYTES.size + 1].toInt() and 0xff
            if (ivLength != SessionCipherIvBytes) return AddonStoreRead.Unreadable
            val ivStart = HEADER_BYTES.size
            val iv = bytes.copyOfRange(ivStart, ivStart + ivLength)
            val ciphertext = bytes.copyOfRange(ivStart + ivLength, bytes.size)
            if (ciphertext.size < SessionCipherTagBytes) return AddonStoreRead.Unreadable
            val plaintext = cipher.decrypt(SealedSessionData(iv, ciphertext), HEADER_BYTES)
            AddonStoreRead.Loaded(AddonJson.decodeEntries(plaintext.toString(Charsets.UTF_8)))
        } catch (_: SessionCipherException) {
            AddonStoreRead.Unreadable
        } catch (_: AddonException) {
            AddonStoreRead.Unreadable
        } catch (_: IOException) {
            AddonStoreRead.Unreadable
        }
    }

    fun write(entries: List<AddonEntry>): AddonStoreWrite = synchronized(lock) {
        try {
            val plaintext = AddonJson.encodeEntries(entries).toByteArray(Charsets.UTF_8)
            if (plaintext.size > MAX_PLAINTEXT_BYTES) return AddonStoreWrite.Failed
            val sealed = cipher.encrypt(plaintext, HEADER_BYTES)
            if (sealed.iv.size != SessionCipherIvBytes || sealed.ciphertext.size < SessionCipherTagBytes) {
                return AddonStoreWrite.Failed
            }
            val recordSize = HEADER_BYTES.size + sealed.iv.size + sealed.ciphertext.size
            if (recordSize > AddonLimits.MAX_STORED_ENTRIES_BYTES) return AddonStoreWrite.Failed
            val bytes = ByteArray(recordSize)
            HEADER_BYTES.copyInto(bytes)
            sealed.iv.copyInto(bytes, HEADER_BYTES.size)
            sealed.ciphertext.copyInto(bytes, HEADER_BYTES.size + sealed.iv.size)
            writeAtomically(bytes)
            AddonStoreWrite.Written
        } catch (_: SessionCipherException) {
            AddonStoreWrite.Failed
        } catch (_: AddonException) {
            AddonStoreWrite.Failed
        } catch (_: IOException) {
            AddonStoreWrite.Failed
        }
    }

    /** Explicit recovery only. Recheck the unreadable regular file and replace it atomically. */
    fun resetUnreadable(): AddonStoreWrite = synchronized(lock) {
        if (presence() != Presence.REGULAR || read() != AddonStoreRead.Unreadable) {
            return AddonStoreWrite.Failed
        }
        // Use only this store's dedicated key. If encryption or writing fails, the old file stays.
        write(emptyList())
    }

    private fun writeAtomically(bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException()
        val temp = File(parent, "${file.name}$TEMP_SUFFIX")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw e
        }
    }

    private fun presence(): Presence = try {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (attributes.isRegularFile) Presence.REGULAR else Presence.UNREADABLE
    } catch (_: NoSuchFileException) {
        Presence.ABSENT
    } catch (_: IOException) {
        Presence.UNREADABLE
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (index in prefix.indices) if (this[index] != prefix[index]) return false
        return true
    }

    private enum class Presence { ABSENT, REGULAR, UNREADABLE }

    companion object {
        /** "OSTA" — OpenStream TV add-ons. */
        private val MAGIC_BYTES = byteArrayOf(0x4F, 0x53, 0x54, 0x41)
        private const val FORMAT_VERSION: Byte = 1
        private const val FILE_NAME = "addons_v1.bin"

        private val HEADER_BYTES = MAGIC_BYTES + byteArrayOf(FORMAT_VERSION, SessionCipherIvBytes.toByte())
        private val MIN_FILE_BYTES = HEADER_BYTES.size + SessionCipherIvBytes + SessionCipherTagBytes
        private val MAX_PLAINTEXT_BYTES =
            AddonLimits.MAX_STORED_ENTRIES_BYTES - HEADER_BYTES.size - SessionCipherIvBytes - SessionCipherTagBytes

        private const val TEMP_SUFFIX = ".tmp"

        /** The app-private file the production library uses. */
        fun productionFile(context: android.content.Context): File =
            File(context.noBackupFilesDir, FILE_NAME)

        /** The production store: a dedicated AndroidKeyStore alias, not the provider session key. */
        fun create(context: android.content.Context): EncryptedAddonStore = EncryptedAddonStore(
            file = productionFile(context),
            cipher = AesGcmSessionCipher(AndroidKeystoreSessionKeys("openstream.addons.v1")),
        )
    }
}

// The cipher parameters are provider-owned constants; repeating their values here keeps this file
// independent of the provider session store's private header.
private const val SessionCipherIvBytes = 12
private const val SessionCipherTagBytes = 16
