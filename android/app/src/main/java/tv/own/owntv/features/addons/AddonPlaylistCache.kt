package tv.own.owntv.features.addons

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import tv.own.owntv.providers.AesGcmSessionCipher
import tv.own.owntv.providers.AndroidKeystoreSessionKeys
import tv.own.owntv.providers.SealedSessionData
import tv.own.owntv.providers.SessionCipher
import tv.own.owntv.providers.SessionCipherException

/** Catalogue rows and original request identities only; never stream URLs, headers or tokens. */
internal data class AddonPlaylistSnapshot(
    val profileId: Long,
    val updatedAtMs: Long,
    val installBindings: Map<String, String>,
    val collection: AddonCombinedCollection,
    /** In-process publication order; deliberately not serialized or confused with display time. */
    val publicationOrder: Long = 0,
) {
    /** A cached locator is valid only for the exact manifest install it was collected from. */
    fun appliesTo(entries: List<AddonEntry>): Boolean = installBindings == addonPlaylistBindings(entries)
}

private fun playlistDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

internal fun addonPlaylistBindings(entries: List<AddonEntry>): Map<String, String> = entries.asSequence()
    .filter { entry -> entry.manifest.catalogs.any { AddonBrowseSection.TV.accepts(it.type) } }
    .associate { entry ->
        val fingerprint = playlistDigest().apply {
            val frame = ByteBuffer.allocate(Int.SIZE_BYTES)
            fun size(value: Int) = update(frame.putInt(0, value).array())
            fun field(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                size(bytes.size)
                update(bytes)
            }
            fun fields(values: List<String>) {
                size(values.size)
                values.forEach(::field)
            }
            field(entry.url)
            field(entry.addedAtEpochMillis.toString())
            field(entry.manifest.version)
            size(entry.manifest.resources.size)
            entry.manifest.resources.forEach { resource ->
                field(resource.name)
                fields(resource.types)
                fields(resource.idPrefixes)
            }
            size(entry.manifest.catalogs.size)
            entry.manifest.catalogs.forEach { catalog ->
                field(catalog.type)
                field(catalog.id)
                field(catalog.name)
                size(catalog.extras.size)
                catalog.extras.forEach { extra ->
                    field(extra.name)
                    update(byteArrayOf(if (extra.isRequired) 1 else 0))
                    fields(extra.options)
                }
            }
        }.digest().joinToString("") { byte ->
            val value = byte.toInt() and 0xff
            value.toString(16).padStart(2, '0')
        }
        entry.manifest.id to fingerprint
    }

/**
 * Per-profile encrypted, no-backup cache. The `cnc:` family IDs may encode upstream references.
 * Neither these IDs nor manifest URLs are suitable for plaintext caches, backups or diagnostics.
 */
internal class AddonPlaylistCache(
    private val directory: File,
    private val cipher: SessionCipher,
    private val decode: (ByteArray) -> AddonPlaylistSnapshot = AddonPlaylistCacheCodec::decode,
) {
    // One warm profile only. A hit skips row/string allocation, never the disk read or
    // Keystore authentication. The repository still checks the current profile and install bindings.
    private var lastDecoded: Pair<ByteArray, AddonPlaylistSnapshot>? = null

    @Synchronized
    fun read(profileId: Long): AddonPlaylistSnapshot? {
        if (profileId < 0) return null
        return try {
            val file = fileFor(profileId)
            val size = file.length()
            val offset = HEADER.size + IV_BYTES
            if (size !in (offset + TAG_BYTES).toLong()..MAX_FILE.toLong()) return null
            val input = ByteArray(size.toInt())
            DataInputStream(file.inputStream()).use { stream ->
                stream.readFully(input)
                if (stream.read() != -1) return null
            }
            if (!input.copyOfRange(0, HEADER.size).contentEquals(HEADER)) return null
            val plaintext = cipher.decrypt(
                SealedSessionData(input.copyOfRange(HEADER.size, offset), input.copyOfRange(offset, input.size)),
                HEADER,
            )
            try {
                val digest = playlistDigest().digest(plaintext)
                val warm = lastDecoded
                if (warm != null && warm.second.profileId == profileId && warm.first.contentEquals(digest)) {
                    warm.second
                } else {
                    decode(plaintext).takeIf { it.profileId == profileId }?.also {
                        lastDecoded = digest to it
                    }
                }
            } finally {
                plaintext.fill(0)
            }
        } catch (_: IOException) {
            null
        } catch (_: SessionCipherException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Retain the previous snapshot unchanged on encoding, encryption or write failure. */
    @Synchronized
    fun write(snapshot: AddonPlaylistSnapshot): Boolean {
        if (snapshot.profileId < 0) return false
        val temporary = fileFor(snapshot.profileId, temporary = true)
        return try {
            val plaintext = AddonPlaylistCacheCodec.encode(snapshot)
            val sealed = try {
                cipher.encrypt(plaintext, HEADER)
            } finally {
                plaintext.fill(0)
            }
            if (sealed.iv.size != IV_BYTES || sealed.ciphertext.size !in TAG_BYTES..MAX_FILE - HEADER.size - IV_BYTES) return false
            if (!directory.isDirectory && !directory.mkdirs()) return false
            FileOutputStream(temporary).use { stream ->
                stream.write(HEADER)
                stream.write(sealed.iv)
                stream.write(sealed.ciphertext)
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), fileFor(snapshot.profileId).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: IOException) {
            false
        } catch (_: SessionCipherException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } finally {
            temporary.delete()
        }
    }

    private fun fileFor(profileId: Long, temporary: Boolean = false): File =
        File(directory, profileId.toString() + if (temporary) ".tmp" else ".bin")

    companion object {
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        private val HEADER = byteArrayOf(0x4F, 0x53, 0x41, 0x50, 1, IV_BYTES.toByte()) // OSAP v1
        private const val MAX_FILE = AddonPlaylistCacheCodec.MAX_BYTES + IV_BYTES + TAG_BYTES + 6

        fun create(context: android.content.Context): AddonPlaylistCache = AddonPlaylistCache(
            File(context.noBackupFilesDir, "addon-playlists"),
            AesGcmSessionCipher(AndroidKeystoreSessionKeys("openstream.addon.playlist.v1")),
        )
    }
}

/** Bounded binary v1 payload, deliberately unrelated to the installed manifest store. */
internal object AddonPlaylistCacheCodec {
    const val MAX_BYTES = 16 * 1024 * 1024
    private const val CONFLICT_TAIL = 0x434F4E46

    fun encode(snapshot: AddonPlaylistSnapshot): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        require(snapshot.profileId >= 0 && snapshot.updatedAtMs > 0)
        out.writeLong(snapshot.profileId)
        out.writeLong(snapshot.updatedAtMs)
        require(snapshot.installBindings.size <= AddonLimits.MAX_ADDONS)
        out.writeInt(snapshot.installBindings.size)
        for ((id, hash) in snapshot.installBindings.toSortedMap()) {
            out.writeUTF(id.checked(AddonChannelDedupeLimits.MAX_INSTALL_ID))
            out.writeUTF(hash.checked(64))
        }
        out.writeStatus(snapshot.collection.status)
        val groups = snapshot.collection.groups
        require(groups.size <= AddonChannelDedupeLimits.MAX_CANDIDATES)
        require(groups.sumOf { it.members.size } <= AddonChannelDedupeLimits.MAX_CANDIDATES)
        out.writeInt(groups.size)
        for (group in groups) {
            out.writeUTF(group.name.checked(AddonChannelDedupeLimits.MAX_NAME, allowEmpty = true))
            out.writeUTF(group.kind.name)
            out.writeUTF(group.matchedBy.name)
            require(group.members.isNotEmpty() && group.members.first() == group.provenance)
            out.writeInt(group.members.size)
            for (row in group.members) {
                require(row.installId in snapshot.installBindings)
                out.writeUTF(row.installId.checked(AddonChannelDedupeLimits.MAX_INSTALL_ID))
                out.writeUTF(row.catalogType.checked(AddonChannelDedupeLimits.MAX_TYPE))
                out.writeUTF(row.catalogId.checked(AddonChannelDedupeLimits.MAX_CATALOG_ID))
                out.writeUTF(row.itemType.checked(AddonChannelDedupeLimits.MAX_TYPE))
                out.writeUTF(row.itemId.checked(AddonChannelDedupeLimits.MAX_ITEM_ID))
                require(bytes.size() <= MAX_BYTES)
            }
        }
        // Optional tail keeps the prior encrypted cache readable and carries no private identifiers.
        val conflicts = groups.indices.filter { groups[it].conflicted }
        out.writeInt(CONFLICT_TAIL)
        out.writeInt(conflicts.size)
        conflicts.forEach(out::writeInt)
        require(bytes.size() <= MAX_BYTES)
        return bytes.toByteArray()
    }

    fun decode(plain: ByteArray): AddonPlaylistSnapshot {
        require(plain.size <= MAX_BYTES)
        val input = DataInputStream(ByteArrayInputStream(plain))
        val id = input.readLong()
        val at = input.readLong()
        require(id >= 0 && at > 0)
        val bindings = LinkedHashMap<String, String>()
        repeat(input.count(AddonLimits.MAX_ADDONS)) {
            val key = input.readUTF().checked(AddonChannelDedupeLimits.MAX_INSTALL_ID)
            val hash = input.readUTF().checked(64)
            require(hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' })
            require(bindings.put(key, hash) == null)
        }
        val status = input.readStatus()
        var remaining = AddonChannelDedupeLimits.MAX_CANDIDATES
        val groups = MutableList(input.count(AddonChannelDedupeLimits.MAX_CANDIDATES)) {
            val name = input.readUTF().checked(AddonChannelDedupeLimits.MAX_NAME, allowEmpty = true)
            val kind = AddonChannelKind.valueOf(input.readUTF())
            val match = AddonChannelMatch.valueOf(input.readUTF())
            val size = input.count(remaining)
            require(size > 0)
            remaining -= size
            val members = List(size) {
                AddonChannelProvenance(
                    input.readUTF().checked(AddonChannelDedupeLimits.MAX_INSTALL_ID).also { require(it in bindings) },
                    input.readUTF().checked(AddonChannelDedupeLimits.MAX_TYPE),
                    input.readUTF().checked(AddonChannelDedupeLimits.MAX_CATALOG_ID),
                    input.readUTF().checked(AddonChannelDedupeLimits.MAX_TYPE),
                    input.readUTF().checked(AddonChannelDedupeLimits.MAX_ITEM_ID),
                )
            }
            AddonChannelGroup(name, kind, match, members.first(), members)
        }
        if (input.available() > 0) {
            require(input.readInt() == CONFLICT_TAIL)
            val indices = HashSet<Int>()
            repeat(input.count(groups.size)) {
                val index = input.readInt()
                require(index in groups.indices && indices.add(index))
                groups[index] = groups[index].copy(conflicted = true)
            }
        } else {
            // Older snapshots did not distinguish conflicting names within a single install.
            for (i in groups.indices) {
                val group = groups[i]
                if (group.matchedBy == AddonChannelMatch.UNIQUE && group.members.size > 1) groups[i] = group.copy(conflicted = true)
            }
        }
        require(input.read() == -1)
        return AddonPlaylistSnapshot(id, at, bindings, AddonCombinedCollection(groups, status))
    }

    private fun String.checked(max: Int, allowEmpty: Boolean = false): String = also {
        require((allowEmpty || isNotBlank()) && length <= max && none { it < ' ' })
    }

    private fun DataInputStream.count(max: Int): Int = readInt().also { require(it in 0..max) }

    private fun DataOutputStream.writeStatus(s: AddonCombinedStatus) {
        for (n in listOf(s.complete, s.unpageable, s.capped, s.failed, s.routeLimited, s.searchOnly, s.unsupported,
            s.contributingInstalls, s.installedWithTv)) {
            require(n in 0..AddonLimits.MAX_ADDONS)
            writeInt(n)
        }
    }

    private fun DataInputStream.readStatus(): AddonCombinedStatus {
        val n = List(9) { count(AddonLimits.MAX_ADDONS) }
        require(n[7] <= n[8])
        return AddonCombinedStatus(n[0], n[1], n[2], n[3], n[4], n[5], n[6], n[7], n[8])
    }
}
