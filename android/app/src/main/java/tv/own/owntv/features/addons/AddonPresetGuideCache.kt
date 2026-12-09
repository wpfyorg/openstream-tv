package tv.own.owntv.features.addons

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class AddonPresetKey(val profile: Long, val preset: String) {
    init { require(profile >= 0 && PRESET_ID.matches(preset)) }
    private companion object { val PRESET_ID = Regex("[a-z0-9-]{1,48}") }
}

internal data class AddonGuideGeneration(
    val authorization: String,
    val bindingHash: String,
    val updatedAtMs: Long,
    val programmes: List<AddonGuideProgramme>,
) {
    val byChannel by lazy { programmes.groupBy { it.channelId } }
}

internal fun guideBindingHash(ids: Set<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    ids.sorted().forEach {
        digest.update(it.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private const val PRESET_GUIDE_CACHE_BYTES = 8 * 1024 * 1024
private const val PRESET_GUIDE_CACHE_ROWS = 12_000

/** Exact Java modified UTF-8 field costs, with room for the largest permitted generation header. */
internal fun fitsPresetGuideCache(programmes: List<AddonGuideProgramme>): Boolean {
    if (programmes.size > PRESET_GUIDE_CACHE_ROWS) return false
    var bytes = 4 + 4 + 2 + (80 * 3) + 2 + (64 * 3) + 8 + 4
    fun textBytes(text: String): Int = text.sumOf { c ->
        when (c.code) { in 1..0x7f -> 1; in 0..0x7ff -> 2; else -> 3 }.toInt()
    }
    return programmes.all { row ->
        bytes += 16 + 6 + textBytes(row.channelId) + textBytes(row.title) + textBytes(row.description)
        bytes <= PRESET_GUIDE_CACHE_BYTES
    }
}

/** No provider database, icons, feed URLs, raw XML or external media is retained here. */
internal class AddonPresetGuideCache(private val dir: File) {
    private val recent = object : LinkedHashMap<AddonPresetKey, AddonGuideGeneration>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AddonPresetKey, AddonGuideGeneration>?) = size > 2
    }

    @Synchronized
    fun read(key: AddonPresetKey, authorization: String, bindingHash: String): AddonGuideGeneration? {
        val cached = recent[key]
        if (cached != null) return cached.takeIf { it.authorization == authorization && it.bindingHash == bindingHash }
        return try {
            val f = file(key)
            val size = f.length()
            if (size !in 1L..MAX_BYTES.toLong()) return null
            val bytes = ByteArray(size.toInt())
            DataInputStream(f.inputStream()).use { input ->
                input.readFully(bytes)
                require(input.read() == -1)
            }
            decode(bytes).takeIf { it.authorization == authorization && it.bindingHash == bindingHash }
                ?.also { recent[key] = it }
        } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
    }

    /** Called only after the repository rechecks consent under its mutation lock. */
    @Synchronized
    fun replace(key: AddonPresetKey, generation: AddonGuideGeneration): Boolean {
        val target = file(key)
        val temporary = File(dir, target.name + ".tmp")
        return try {
            val bytes = encode(generation)
            if (!dir.isDirectory && !dir.mkdirs()) return false
            FileOutputStream(temporary).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            recent[key] = generation
            true
        } catch (_: IOException) { false } catch (_: IllegalArgumentException) { false }
        finally { temporary.delete() }
    }

    @Synchronized
    fun remove(key: AddonPresetKey) {
        recent.remove(key)
        file(key).delete()
        File(dir, file(key).name + ".tmp").delete()
    }

    private fun file(key: AddonPresetKey) = File(dir, "${key.profile}-${key.preset}.bin")

    private companion object {
        const val HEADER = 0x4F534547 // OSEG
        const val SCHEMA = 1
        const val MAX_BYTES = PRESET_GUIDE_CACHE_BYTES
        const val MAX_PROGRAMMES = PRESET_GUIDE_CACHE_ROWS

        fun encode(generation: AddonGuideGeneration): ByteArray {
            require(generation.programmes.size in 1..MAX_PROGRAMMES)
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeInt(HEADER)
                out.writeInt(SCHEMA)
                out.writeUTF(generation.authorization.checked(80))
                out.writeUTF(generation.bindingHash.checked(64))
                require(generation.updatedAtMs > 0)
                out.writeLong(generation.updatedAtMs)
                out.writeInt(generation.programmes.size)
                for (p in generation.programmes) {
                    require(p.startMs > 0 && p.startMs < p.stopMs)
                    out.writeUTF(p.channelId.checked(160))
                    out.writeLong(p.startMs)
                    out.writeLong(p.stopMs)
                    out.writeUTF(p.title.checked(512))
                    out.writeUTF(p.description.checked(2048, allowEmpty = true))
                    require(bytes.size() <= MAX_BYTES)
                }
            }
            return bytes.toByteArray()
        }

        fun decode(data: ByteArray): AddonGuideGeneration {
            val input = DataInputStream(ByteArrayInputStream(data))
            require(input.readInt() == HEADER && input.readInt() == SCHEMA)
            val authorization = input.readUTF().checked(80)
            val binding = input.readUTF().checked(64)
            val updated = input.readLong().also { require(it > 0) }
            val count = input.readInt().also { require(it in 1..MAX_PROGRAMMES) }
            val programmes = List(count) {
                val id = input.readUTF().checked(160)
                val start = input.readLong()
                val stop = input.readLong()
                require(start > 0 && start < stop)
                AddonGuideProgramme(id, start, stop, input.readUTF().checked(512), input.readUTF().checked(2048, allowEmpty = true))
            }
            require(input.read() == -1)
            return AddonGuideGeneration(authorization, binding, updated, programmes)
        }

        fun String.checked(limit: Int, allowEmpty: Boolean = false) = also {
            require(it.length <= limit && (allowEmpty || it.isNotBlank()))
        }
    }
}
