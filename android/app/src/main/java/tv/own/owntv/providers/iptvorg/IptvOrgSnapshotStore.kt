package tv.own.owntv.providers.iptvorg

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import tv.own.owntv.providers.catalog.ProviderChannel

/**
 * The last successfully projected iptv-org snapshot, kept in app-private no-backup storage.
 *
 * The feed itself is process-local: after a restart its in-memory snapshot is gone, while Room still
 * holds the provider's retained rows. Without this file a feed outage would make those visible rows
 * untunable even though their CDN manifests are still reachable. [save] is called only from
 * [IptvOrgFeed.publish], which the catalogue sync invokes after its Room write committed, so the
 * file never contains a catalogue that was not actually projected.
 *
 * The file is one versioned header line, one row per entry and a count terminator. Every field is
 * Base64 only so a name, group or URL cannot contain the row delimiter or a line break; the file's
 * confidentiality comes from the app-private, no-backup directory. Saves are bounded by
 * [IptvOrgLimits] and land through a same-directory temporary file moved onto the old one with
 * [StandardCopyOption.ATOMIC_MOVE], so an interrupted write leaves the previous snapshot intact and
 * a file cut at a row boundary is still rejected by the terminator's count. Loads validate every
 * entry with the same URL policy and channel ids the feed parser uses; any structural problem (stale
 * version, missing or mismatched terminator, bad Base64, private/non-HTTPS URL, wrong id, too many
 * entries or bytes) rejects the whole file rather than trusting a partial snapshot.
 */
internal class IptvOrgSnapshotStore(
    private val file: File,
    private val limits: IptvOrgLimits = IptvOrgLimits(),
) {

    /** The last committed snapshot, or an empty list when the file is absent, stale or corrupt. */
    fun load(): List<IptvOrgCatalogEntry> {
        val text = readBounded() ?: return emptyList()
        val lines = text.lineSequence().iterator()
        if (!lines.hasNext()) return emptyList()
        val fieldCount = when (lines.next().trim()) {
            HEADER_V1 -> 5
            HEADER -> 6
            else -> return emptyList()
        }
        val entries = ArrayList<IptvOrgCatalogEntry>()
        val ids = HashSet<String>()
        while (lines.hasNext()) {
            val line = lines.next()
            if (line.isEmpty()) continue
            if (line.startsWith(TERMINATOR_PREFIX)) {
                // The terminator carries the row count, so a file cut at a complete row boundary
                // cannot pass for a whole snapshot.
                val stated = line.removePrefix(TERMINATOR_PREFIX).toIntOrNull() ?: return emptyList()
                if (stated != entries.size || lines.hasNext()) return emptyList()
                return entries
            }
            val entry = decode(line, fieldCount) ?: return emptyList()
            if (!ids.add(entry.channel.id)) return emptyList()
            entries.add(entry)
            if (entries.size > limits.maxChannels) return emptyList()
        }
        // No terminator at all: treat the file as truncated rather than trusting its rows.
        return emptyList()
    }

    /**
     * Replaces the snapshot atomically. An empty list is not a projected catalogue, so it never
     * overwrites a good file; a write that cannot land (read-only storage, full disk, an occupied
     * temporary path) also leaves the previous snapshot where it is.
     */
    fun save(snapshot: List<IptvOrgCatalogEntry>) {
        if (snapshot.isEmpty()) return
        val text = render(snapshot) ?: return
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        try {
            file.parentFile?.mkdirs()
            temp.writeText(text, Charsets.UTF_8)
            // A same-directory atomic move replaces the old snapshot in one step; if the platform
            // cannot guarantee that, the write fails and the previous snapshot stays readable.
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: IOException) {
            // Storage being unavailable must not fail a catalogue commit; the in-memory snapshot is
            // still published and the previous file is untouched.
        } catch (_: SecurityException) {
            // Same as above: a denied data directory only costs the next launch its cache.
        } finally {
            try {
                if (temp.exists()) temp.delete()
            } catch (_: SecurityException) {
                // Leave the stale temporary file rather than escape after the write was handled.
            }
        }
    }

    private fun render(snapshot: List<IptvOrgCatalogEntry>): String? {
        if (snapshot.size > limits.maxChannels) return null
        val builder = StringBuilder(HEADER).append('\n')
        for (entry in snapshot) {
            builder.append(encode(entry.channel.id)).append('\t')
                .append(encode(entry.channel.name)).append('\t')
                .append(encode(entry.channel.category.orEmpty())).append('\t')
                .append(encode(entry.channel.logoUrl.orEmpty())).append('\t')
                .append(encode(entry.manifestUrl.toString())).append('\t')
                .append(encode(entry.tvgId.orEmpty())).append('\n')
            // Base64 output is ASCII, so character count is byte count; the final check below
            // still guards the whole document against the same ceiling the network reader uses.
            if (builder.length.toLong() > limits.maxBytes) return null
        }
        builder.append(TERMINATOR_PREFIX).append(snapshot.size)
        val text = builder.toString()
        return if (text.toByteArray(Charsets.UTF_8).size.toLong() <= limits.maxBytes) text else null
    }

    /** The file, read through the same byte ceiling as the feed and never past it. */
    private fun readBounded(): String? {
        if (!file.isFile) return null
        val out = ByteArrayOutputStream()
        try {
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size().toLong() + read > limits.maxBytes) return null
                    out.write(buffer, 0, read)
                }
            }
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun decode(line: String, fieldCount: Int): IptvOrgCatalogEntry? {
        val parts = line.split('\t')
        if (parts.size != fieldCount) return null
        val id = decodeField(parts[0])?.takeIf(IptvOrgM3u::isChannelId) ?: return null
        val name = decodeField(parts[1])?.takeIf { it.isNotBlank() } ?: return null
        // The optional fields are empty only when their decoded value is empty. A malformed Base64
        // field, or a non-empty logo the feed policy would refuse, is corruption: reject the row
        // rather than silently restoring it without a category or icon.
        val categoryField = decodeField(parts[2]) ?: return null
        val logoField = decodeField(parts[3]) ?: return null
        val category = categoryField.takeIf { it.isNotBlank() }
        val logo = if (logoField.isBlank()) null else IptvOrgUrls.logo(logoField) ?: return null
        val manifest = decodeField(parts[4])?.let(IptvOrgUrls::manifest) ?: return null
        // Version two added the optional metadata id. A truly blank field is "no id"; an
        // undecodable one is corruption and rejects the file rather than silently dropping the id
        // (which would quietly remove the channel from its country).
        val tvgId = if (fieldCount == 6) {
            val decoded = decodeField(parts[5]) ?: return null
            decoded.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return IptvOrgCatalogEntry(
            channel = ProviderChannel(
                id = id,
                name = name,
                category = category,
                logoUrl = logo,
                // The feed advertises no guide support in this build; a stored guide id would be a
                // claim the projection never made.
                guideId = null,
                number = null,
            ),
            manifestUrl = manifest.manifestUrl,
            protocol = manifest.protocol,
            tvgId = tvgId,
        )
    }

    private fun decodeField(value: String): String? = try {
        if (value.isEmpty()) {
            ""
        } else {
            String(Base64.getDecoder().decode(value), Charsets.UTF_8)
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun encode(value: String): String =
        if (value.isEmpty()) "" else Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    companion object {
        internal const val FILE_NAME = "iptv_org_snapshot.txt"
        internal const val HEADER = "iptv-org-snapshot:v2"
        private const val HEADER_V1 = "iptv-org-snapshot:v1"
        internal const val TERMINATOR_PREFIX = "end:"
        internal const val TEMP_SUFFIX = ".tmp"
        private const val BUFFER_BYTES = 8 * 1024

        /** The production location: app-private and outside every backup channel. */
        fun forApp(context: Context): IptvOrgSnapshotStore =
            IptvOrgSnapshotStore(File(context.noBackupFilesDir, FILE_NAME))
    }
}
