package tv.own.owntv.providers

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Persists the session snapshot in one app-private file, authenticated-encrypted with the
 * AndroidKeyStore key. The on-disk format is a fixed binary header (magic + format version +
 * IV length), the GCM IV, and the ciphertext; the header bytes are the GCM additional
 * authenticated data, so a header a later format or a corrupted store produced can never be
 * decrypted as if it were this one.
 *
 * Writes are atomic: the bytes land in a sibling temp file that is fsynced and then renamed over
 * the store, so a crash or a failed write always leaves either the previous snapshot or the new
 * one — never a mixture. Failures are returned, not thrown, and carry no stored material.
 */
class EncryptedProviderSessionRepository(
    private val file: File,
    private val cipher: SessionCipher,
) : ProviderSessionRepository {

    private val lock = Any()

    override fun read(): ProviderSessionRead = synchronized(lock) {
        // Only a verified absence is Empty. A path that exists but is not this regular file, and a
        // metadata lookup that failed, mean the store could not be read: reporting that as Empty
        // would let a later write persist an empty snapshot over sessions already on disk.
        when (presence()) {
            Presence.ABSENT -> return ProviderSessionRead.Empty
            Presence.UNREADABLE -> return ProviderSessionRead.Unreadable(SessionReadFailure.IO_ERROR)
            Presence.REGULAR -> Unit
        }
        try {
            // Bound the read before allocating: a corrupt or replaced file is data to reject, not
            // something to load into memory. The same check runs again after the read in case the
            // file changed underneath us.
            if (file.length() > MAX_FILE_BYTES) {
                return ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
            }
            val bytes = file.readBytes()
            if (bytes.size > MAX_FILE_BYTES || bytes.size < MIN_FILE_BYTES) {
                return ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
            }
            if (!bytes.startsWith(MAGIC_BYTES)) {
                return ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
            }
            if (bytes[MAGIC_BYTES.size] != FORMAT_VERSION) {
                return ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
            }
            val ivLength = bytes[MAGIC_BYTES.size + 1].toInt() and 0xff
            if (ivLength != SessionCrypto.IV_BYTES) {
                return ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
            }
            val ivStart = HEADER_BYTES.size
            val iv = bytes.copyOfRange(ivStart, ivStart + ivLength)
            val ciphertext = bytes.copyOfRange(ivStart + ivLength, bytes.size)
            if (ciphertext.size < SessionCrypto.TAG_BYTES) {
                return ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
            }
            val plaintext = cipher.decrypt(SealedSessionData(iv, ciphertext), HEADER_BYTES)
            ProviderSessionRead.Loaded(ProviderSessionCodec.decode(plaintext.toString(Charsets.UTF_8)))
        } catch (e: SessionCipherException) {
            ProviderSessionRead.Unreadable(readFailure(e.failure))
        } catch (e: SessionCodecException) {
            ProviderSessionRead.Unreadable(SessionReadFailure.UNREADABLE_DATA)
        } catch (e: IOException) {
            ProviderSessionRead.Unreadable(SessionReadFailure.IO_ERROR)
        }
    }

    override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite = synchronized(lock) {
        try {
            val plaintext = ProviderSessionCodec.encode(snapshot).toByteArray(Charsets.UTF_8)
            // Reject before encrypting: encryption may rotate an unusable key, and an oversized
            // record must never cause that or a partial commit.
            if (plaintext.size > MAX_PLAINTEXT_BYTES) {
                return ProviderSessionWrite.Failed(SessionWriteFailure.RECORD_TOO_LARGE)
            }
            val sealed = cipher.encrypt(plaintext, HEADER_BYTES)
            if (sealed.iv.size != SessionCrypto.IV_BYTES || sealed.ciphertext.size < SessionCrypto.TAG_BYTES) {
                return ProviderSessionWrite.Failed(SessionWriteFailure.KEY_UNAVAILABLE)
            }
            val recordSize = HEADER_BYTES.size + sealed.iv.size + sealed.ciphertext.size
            if (recordSize > MAX_FILE_BYTES) {
                return ProviderSessionWrite.Failed(SessionWriteFailure.RECORD_TOO_LARGE)
            }
            val bytes = ByteArray(recordSize)
            HEADER_BYTES.copyInto(bytes)
            sealed.iv.copyInto(bytes, HEADER_BYTES.size)
            sealed.ciphertext.copyInto(bytes, HEADER_BYTES.size + sealed.iv.size)
            writeAtomically(bytes)
            ProviderSessionWrite.Written
        } catch (e: SessionCipherException) {
            ProviderSessionWrite.Failed(SessionWriteFailure.KEY_UNAVAILABLE)
        } catch (e: IOException) {
            ProviderSessionWrite.Failed(SessionWriteFailure.IO_ERROR)
        }
    }

    private fun writeAtomically(bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException()
        }
        val temp = File(parent, "${file.name}$TEMP_SUFFIX")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            temp.delete()
            throw e
        }
    }

    private fun readFailure(failure: SessionCipherFailure): SessionReadFailure = when (failure) {
        SessionCipherFailure.KEY_MISSING -> SessionReadFailure.MISSING_KEY
        SessionCipherFailure.KEY_INVALID -> SessionReadFailure.INVALID_KEY
        // A lookup that failed for an unknown reason may succeed later; the caller keeps whatever
        // it already showed in memory rather than discarding it as permanently gone.
        SessionCipherFailure.KEY_UNAVAILABLE -> SessionReadFailure.KEY_UNAVAILABLE
        // A failed verification can mean tampered data or a key the keystore replaced; either way
        // the bytes cannot be trusted, and nothing about them is exposed.
        SessionCipherFailure.DECRYPT_FAILED -> SessionReadFailure.UNREADABLE_DATA
        SessionCipherFailure.ENCRYPT_FAILED -> SessionReadFailure.KEY_UNAVAILABLE
    }

    /**
     * Classifies the store path without trusting `File.isFile`, which answers "no" both for a
     * genuinely missing file and for a path it could not stat or that is not a regular file. Only
     * the first is a verified absence; the others are read failures that the manager retries while
     * keeping the sessions it already holds.
     */
    private fun presence(): Presence = try {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (attributes.isRegularFile) Presence.REGULAR else Presence.UNREADABLE
    } catch (e: NoSuchFileException) {
        Presence.ABSENT
    } catch (e: IOException) {
        Presence.UNREADABLE
    }

    private enum class Presence { ABSENT, REGULAR, UNREADABLE }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (index in prefix.indices) {
            if (this[index] != prefix[index]) return false
        }
        return true
    }

    private companion object {
        /** "OSTV" — the first four bytes identify this store. */
        val MAGIC_BYTES = byteArrayOf(0x4F, 0x53, 0x54, 0x56)

        const val FORMAT_VERSION: Byte = 1

        /**
         * Magic + format version + IV length. It is written verbatim and used as the GCM
         * additional authenticated data, so a version or IV-length change cannot decrypt as this
         * format.
         */
        val HEADER_BYTES = MAGIC_BYTES + byteArrayOf(FORMAT_VERSION, SessionCrypto.IV_BYTES.toByte())

        /** A complete header, IV and authentication tag; anything shorter is truncated. */
        val MIN_FILE_BYTES = HEADER_BYTES.size + SessionCrypto.IV_BYTES + SessionCrypto.TAG_BYTES

        /** Sessions are a few token strings; anything larger is not this store's data. */
        const val MAX_FILE_BYTES = 1024 * 1024

        /** The largest JSON record that still fits the bounded on-disk record. */
        val MAX_PLAINTEXT_BYTES =
            MAX_FILE_BYTES - HEADER_BYTES.size - SessionCrypto.IV_BYTES - SessionCrypto.TAG_BYTES

        const val TEMP_SUFFIX = ".tmp"
    }
}
