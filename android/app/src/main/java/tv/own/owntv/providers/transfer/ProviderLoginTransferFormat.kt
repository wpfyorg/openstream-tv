package tv.own.owntv.providers.transfer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.util.Collections
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Why a provider-login transfer was refused. The exception never carries a credential. */
enum class TransferFailure {
    WEAK_PASSPHRASE,
    UNSUPPORTED_FORMAT,
    UNSUPPORTED_VERSION,
    UNSUPPORTED_PARAMETERS,
    DECRYPT_FAILED,
    TOO_LARGE,
    TRUNCATED,
    UNSUPPORTED_PROVIDER,
    INVALID_SESSION,
    NO_SESSIONS,
    EXPIRED_SESSION,
    INVALID_CLOCK,
    NON_PORTABLE_SESSION,
    EXISTING_SESSION,
    INSTALLATION_ID_UNAVAILABLE,
    STORE_READ,
    STORE_WRITE,
    BUSY,
    ENCODE_FAILED,
}

private const val MAX_EPOCH_SECONDS = 253_402_300_799L
private const val MAX_EPOCH_MILLIS = MAX_EPOCH_SECONDS * 1000L
private const val MAX_PASSPHRASE_BYTES = 1024

class TransferException(val failure: TransferFailure) : Exception(failure.name)

/**
 * The provider ids in the transfer document. Only these two providers can round-trip: their
 * portable token sets are understood by both the Android adapters and the Rust server.
 */
enum class TransferProvider(
    val wireId: String,
    internal val credentialKeys: Set<String>,
    internal val requiredKeys: Set<String>,
) {
    JIOTV(
        "jiotv",
        setOf("accessToken", "crm", "refreshToken", "ssoToken", "uniqueId"),
        setOf("accessToken", "crm", "refreshToken", "ssoToken", "uniqueId"),
    ),
    JIOTV_PLUS(
        "jiotv_plus",
        setOf(
            "authToken",
            "number",
            "refreshToken",
            "ssoToken",
            "subscriberId",
            "unique",
            "userId",
        ),
        setOf(
            "authToken",
            "number",
            "refreshToken",
            "ssoToken",
            "subscriberId",
            "unique",
            "userId",
        ),
    ),
    ;

    companion object {
        fun fromWireId(value: String): TransferProvider? =
            entries.firstOrNull { it.wireId == value }
    }
}

private const val MAX_TRANSFER_VALUE_BYTES = 4096

private fun validateTransferValue(value: String) {
    if (value.length > MAX_TRANSFER_VALUE_BYTES) {
        throw TransferException(TransferFailure.INVALID_SESSION)
    }
    for (char in value) {
        if (char.code !in 0x20..0x7e || char == '"' || char == '\\') {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
    }
}

/** One provider's portable token set. Device identity is deliberately absent. */
class TransferSession(
    val provider: TransferProvider,
    val issuedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long?,
    credentials: Map<String, String>,
) {
    val credentials: Map<String, String> = Collections.unmodifiableSortedMap(credentials.toSortedMap())

    init {
        if (issuedAtEpochMillis < 0 || issuedAtEpochMillis > MAX_EPOCH_MILLIS) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        if (expiresAtEpochMillis != null &&
            (expiresAtEpochMillis < issuedAtEpochMillis || expiresAtEpochMillis > MAX_EPOCH_MILLIS)
        ) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        if (this.credentials.isEmpty() || this.credentials.size > MAX_CREDENTIALS) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        this.credentials.forEach { (key, value) ->
            if (key !in provider.credentialKeys) throw TransferException(TransferFailure.INVALID_SESSION)
            validateTransferValue(value)
        }
    }

    fun value(key: String): String? = credentials[key]

    fun isExpiredAt(nowEpochMillis: Long): Boolean =
        expiresAtEpochMillis?.let { nowEpochMillis >= it } ?: false

    fun requireComplete() {
        provider.requiredKeys.forEach { key ->
            if (value(key).isNullOrEmpty()) throw TransferException(TransferFailure.NON_PORTABLE_SESSION)
        }
    }

    override fun toString(): String = "TransferSession(provider=$provider, credentials=${credentials.size})"

    private companion object {
        const val MAX_CREDENTIALS = 16
    }
}

/** The authenticated plaintext document. */
class TransferDocument(
    val exportedAtEpochSeconds: Long,
    sessions: List<TransferSession>,
) {
    val sessions: List<TransferSession> = Collections.unmodifiableList(ArrayList(sessions))

    init {
        if (exportedAtEpochSeconds < 0 || exportedAtEpochSeconds > MAX_EPOCH_SECONDS) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        if (this.sessions.isEmpty()) throw TransferException(TransferFailure.NO_SESSIONS)
        if (this.sessions.size > MAX_SESSIONS) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        val seen = HashSet<TransferProvider>()
        this.sessions.forEach { session ->
            if (!seen.add(session.provider)) throw TransferException(TransferFailure.INVALID_SESSION)
            session.requireComplete()
        }
    }

    fun session(provider: TransferProvider): TransferSession? =
        sessions.firstOrNull { it.provider == provider }

    override fun toString(): String =
        "TransferDocument(exportedAt=$exportedAtEpochSeconds, sessions=${sessions.size})"

    private companion object {
        const val MAX_SESSIONS = 8
    }
}

/**
 * PBKDF2-HMAC-SHA256 + AES-256-GCM over a fixed binary header. The header is authenticated as
 * GCM additional data, so a version, parameter, salt or nonce change cannot decrypt as this
 * format. All bounds are checked before the passphrase is stretched.
 */
object ProviderLoginTransferCrypto {
    const val MIN_PASSPHRASE_CHARS = 12
    const val PIN_CHARS = 6
    const val KDF_ITERATIONS = 600_000
    const val MAX_FILE_BYTES = 256 * 1024
    const val SALT_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16

    private val MAGIC = byteArrayOf(0x4F, 0x53, 0x54, 0x56, 0x58, 0x46, 0x45, 0x52) // OSTVXFER
    private const val FORMAT_VERSION: Byte = 1
    private const val KDF_PBKDF2_HMAC_SHA256: Byte = 1
    private const val AEAD_AES_256_GCM: Byte = 1
    private const val RESERVED_FLAGS: Byte = 0
    private const val HEADER_LEN =
        8 + 1 + 1 + 1 + 1 + 4 + 1 + SALT_BYTES + 1 + NONCE_BYTES + 4
    private const val MIN_FILE_BYTES = HEADER_LEN + TAG_BYTES
    private const val TRANSFER_FORMAT = "openstream-provider-login-transfer"

    fun validatePassphrase(passphrase: CharArray) {
        if (passphrase.size == PIN_CHARS && passphrase.all { it in '0'..'9' }) {
            return
        }
        val (scalars, bytes) = passphraseMetrics(passphrase)
        if (bytes > MAX_PASSPHRASE_BYTES ||
            scalars < MIN_PASSPHRASE_CHARS ||
            passphrase.all { it in '0'..'9' } ||
            isAllWhitespace(passphrase)
        ) {
            throw TransferException(TransferFailure.WEAK_PASSPHRASE)
        }
    }

    fun encrypt(
        document: TransferDocument,
        passphrase: CharArray,
        salt: ByteArray = randomBytes(SALT_BYTES),
        nonce: ByteArray = randomBytes(NONCE_BYTES),
    ): ByteArray {
        validatePassphrase(passphrase)
        if (salt.size != SALT_BYTES || nonce.size != NONCE_BYTES) {
            throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        }
        val plaintext = canonicalPlaintext(document)
        try {
            val ciphertextLengthLong = plaintext.size.toLong() + TAG_BYTES.toLong()
            if (HEADER_LEN.toLong() + ciphertextLengthLong > MAX_FILE_BYTES.toLong()) {
                throw TransferException(TransferFailure.TOO_LARGE)
            }
            val ciphertextLength = ciphertextLengthLong.toInt()
            val header = buildHeader(salt, nonce, ciphertextLength)
            val key = deriveKey(passphrase, salt)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeySpec(key, "AES"),
                    GCMParameterSpec(TAG_BYTES * 8, nonce),
                )
                cipher.updateAAD(header)
                val ciphertext = cipher.doFinal(plaintext)
                return header + ciphertext
            } catch (_: GeneralSecurityException) {
                throw TransferException(TransferFailure.ENCODE_FAILED)
            } finally {
                key.fill(0)
            }
        } finally {
            plaintext.fill(0)
        }
    }

    /** Header and length only, for the ciphertext file writer. Authentication still requires decrypt. */
    internal fun hasSupportedEnvelope(file: ByteArray): Boolean = try {
        readEnvelopeParameters(file)
        true
    } catch (_: TransferException) {
        false
    }

    private fun readEnvelopeParameters(file: ByteArray): Pair<ByteArray, ByteArray> {
        if (file.size > MAX_FILE_BYTES) throw TransferException(TransferFailure.TOO_LARGE)
        if (file.size < MIN_FILE_BYTES) throw TransferException(TransferFailure.TRUNCATED)
        if (!file.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw TransferException(TransferFailure.UNSUPPORTED_FORMAT)
        }
        val buffer = ByteBuffer.wrap(file).order(ByteOrder.BIG_ENDIAN)
        buffer.position(MAGIC.size)
        if (buffer.get() != FORMAT_VERSION) throw TransferException(TransferFailure.UNSUPPORTED_VERSION)
        val kdf = buffer.get()
        val aead = buffer.get()
        val flags = buffer.get()
        if (kdf != KDF_PBKDF2_HMAC_SHA256 || aead != AEAD_AES_256_GCM || flags != RESERVED_FLAGS) {
            throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        }
        if (buffer.int != KDF_ITERATIONS) throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        val saltLength = buffer.get().toInt() and 0xff
        if (saltLength != SALT_BYTES || buffer.remaining() < saltLength) {
            throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        }
        val salt = ByteArray(saltLength).also { buffer.get(it) }
        val nonceLength = buffer.get().toInt() and 0xff
        if (nonceLength != NONCE_BYTES || buffer.remaining() < nonceLength) {
            throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        }
        val nonce = ByteArray(nonceLength).also { buffer.get(it) }
        val ciphertextLength = buffer.int
        if (buffer.position() != HEADER_LEN) throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        val expectedCiphertextLength = file.size.toLong() - HEADER_LEN.toLong()
        if (ciphertextLength < TAG_BYTES ||
            ciphertextLength.toLong() != expectedCiphertextLength
        ) {
            throw TransferException(TransferFailure.TRUNCATED)
        }
        return salt to nonce
    }

    fun decrypt(file: ByteArray, passphrase: CharArray): TransferDocument {
        validatePassphrase(passphrase)
        val (salt, nonce) = readEnvelopeParameters(file)
        val header = file.copyOfRange(0, HEADER_LEN)
        val ciphertext = file.copyOfRange(HEADER_LEN, file.size)
        val key = deriveKey(passphrase, salt)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
            throw TransferException(TransferFailure.DECRYPT_FAILED)
        } catch (_: GeneralSecurityException) {
            throw TransferException(TransferFailure.DECRYPT_FAILED)
        } finally {
            key.fill(0)
        }
        return try {
            parsePlaintext(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    /** The exact bytes both implementations encrypt. Field order and key order are the format. */
    fun canonicalPlaintext(document: TransferDocument): ByteArray {
        val out = StringBuilder()
        out.append("{\"format\":\"").append(TRANSFER_FORMAT)
        out.append("\",\"version\":").append(FORMAT_VERSION.toInt())
        out.append(",\"exportedAt\":").append(document.exportedAtEpochSeconds)
        out.append(",\"sessions\":[")
        document.sessions.forEachIndexed { index, session ->
            if (index > 0) out.append(',')
            out.append("{\"provider\":\"").append(session.provider.wireId)
            out.append("\",\"issuedAt\":").append(session.issuedAtEpochMillis)
            out.append(",\"expiresAt\":")
            out.append(session.expiresAtEpochMillis?.toString() ?: "null")
            out.append(",\"credentials\":{")
            var first = true
            session.credentials.forEach { (key, value) ->
                validateTransferValue(value)
                if (!first) out.append(',')
                first = false
                out.append('"').append(key).append("\":\"").append(value).append('"')
            }
            out.append("}}")
        }
        out.append("]}")
        return out.toString().toByteArray(Charsets.US_ASCII)
    }

    private fun parsePlaintext(plaintext: ByteArray): TransferDocument {
        if (plaintext.size > MAX_FILE_BYTES) throw TransferException(TransferFailure.TOO_LARGE)
        if (!jsonDepthAtMost(plaintext, 8)) throw TransferException(TransferFailure.INVALID_SESSION)
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(plaintext))
                .toString()
        } catch (_: Exception) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        val root = try {
            JSONObject(text)
        } catch (_: JSONException) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        } catch (_: StackOverflowError) {
            throw TransferException(TransferFailure.INVALID_SESSION)
        }
        if (root.opt("format") !is String || root.getString("format") != TRANSFER_FORMAT) {
            throw TransferException(TransferFailure.UNSUPPORTED_FORMAT)
        }
        val versionValue = root.opt("version")
        val version = when (versionValue) {
            null -> throw TransferException(TransferFailure.UNSUPPORTED_VERSION)
            is Int -> versionValue.toLong()
            is Long -> versionValue
            else -> throw TransferException(TransferFailure.UNSUPPORTED_VERSION)
        }
        if (version != FORMAT_VERSION.toLong()) {
            throw TransferException(TransferFailure.UNSUPPORTED_VERSION)
        }
        requireKeys(root, setOf("format", "version", "exportedAt", "sessions"))
        val exportedAt = requireLong(root, "exportedAt")
        val array = root.opt("sessions") as? JSONArray
            ?: throw TransferException(TransferFailure.INVALID_SESSION)
        if (array.length() > 8) throw TransferException(TransferFailure.INVALID_SESSION)
        val sessions = ArrayList<TransferSession>(array.length())
        for (index in 0 until array.length()) {
            val node = array.opt(index) as? JSONObject
                ?: throw TransferException(TransferFailure.INVALID_SESSION)
            requireKeys(node, setOf("provider", "issuedAt", "expiresAt", "credentials"))
            val provider = (node.opt("provider") as? String)
                ?.let(TransferProvider::fromWireId)
                ?: throw TransferException(TransferFailure.UNSUPPORTED_PROVIDER)
            val issuedAt = requireLong(node, "issuedAt")
            val expiresValue = node.opt("expiresAt")
            val expiresAt = when {
                expiresValue == JSONObject.NULL -> null
                expiresValue is Int -> expiresValue.toLong()
                expiresValue is Long -> expiresValue
                else -> throw TransferException(TransferFailure.INVALID_SESSION)
            }
            val credentialsNode = node.opt("credentials") as? JSONObject
                ?: throw TransferException(TransferFailure.INVALID_SESSION)
            if (credentialsNode.length() !in 1..16) {
                throw TransferException(TransferFailure.INVALID_SESSION)
            }
            val credentials = LinkedHashMap<String, String>()
            val keys = credentialsNode.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in provider.credentialKeys) {
                    throw TransferException(TransferFailure.INVALID_SESSION)
                }
                val value = credentialsNode.opt(key) as? String
                    ?: throw TransferException(TransferFailure.INVALID_SESSION)
                validateTransferValue(value)
                credentials[key] = value
            }
            sessions += TransferSession(provider, issuedAt, expiresAt, credentials)
        }
        val document = TransferDocument(exportedAt, sessions)
        // Only the exact canonical plaintext both encoders write is accepted. This rejects
        // duplicate keys, comments, single quotes, unquoted keys, extra whitespace and trailing
        // data even though org.json itself is lenient. The decoded `text` String is an immutable
        // JVM copy that cannot be wiped; this additional byte array is cleared here.
        val canonical = canonicalPlaintext(document)
        try {
            if (!canonical.contentEquals(plaintext)) {
                throw TransferException(TransferFailure.INVALID_SESSION)
            }
        } finally {
            canonical.fill(0)
        }
        return document
    }

    private fun buildHeader(salt: ByteArray, nonce: ByteArray, ciphertextLength: Int): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_LEN).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC)
        buffer.put(FORMAT_VERSION)
        buffer.put(KDF_PBKDF2_HMAC_SHA256)
        buffer.put(AEAD_AES_256_GCM)
        buffer.put(RESERVED_FLAGS)
        buffer.putInt(KDF_ITERATIONS)
        buffer.put(SALT_BYTES.toByte())
        buffer.put(salt)
        buffer.put(NONCE_BYTES.toByte())
        buffer.put(nonce)
        buffer.putInt(ciphertextLength)
        return buffer.array()
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, KDF_ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } catch (_: GeneralSecurityException) {
            throw TransferException(TransferFailure.UNSUPPORTED_PARAMETERS)
        } finally {
            spec.clearPassword()
        }
    }

    private fun requireKeys(node: JSONObject, expected: Set<String>) {
        val actual = HashSet<String>()
        val keys = node.keys()
        while (keys.hasNext()) actual.add(keys.next())
        if (actual != expected) throw TransferException(TransferFailure.INVALID_SESSION)
    }

    private fun requireLong(node: JSONObject, key: String): Long {
        val value = node.opt(key)
        return when (value) {
            null -> throw TransferException(TransferFailure.INVALID_SESSION)
            is Int -> value.toLong()
            is Long -> value
            else -> throw TransferException(TransferFailure.INVALID_SESSION)
        }
    }

    private fun validateValue(value: String) {
        validateTransferValue(value)
    }

    private fun randomBytes(length: Int): ByteArray =
        ByteArray(length).also { java.security.SecureRandom().nextBytes(it) }
}

/** Rejects deeply nested JSON before the parser can recurse on it. */
internal fun jsonDepthAtMost(bytes: ByteArray, limit: Int): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (byte in bytes) {
        val char = byte.toInt().toChar()
        if (inString) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> inString = false
            }
            continue
        }
        when (char) {
            '"' -> inString = true
            '/', '#', '\'' -> return false
            '{', '[' -> {
                depth++
                if (depth > limit) return false
            }
            '}', ']' -> {
                if (depth == 0) return false
                depth--
            }
        }
    }
    return !inString && depth == 0
}

/** Unicode scalar count and UTF-8 byte length without materializing an immutable String copy. */
private fun passphraseMetrics(chars: CharArray): Pair<Int, Int> {
    var scalars = 0
    var bytes = 0
    var index = 0
    while (index < chars.size) {
        val codePoint = Character.codePointAt(chars, index)
        if (codePoint in 0xD800..0xDFFF) {
            throw TransferException(TransferFailure.WEAK_PASSPHRASE)
        }
        scalars++
        bytes += when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
        index += Character.charCount(codePoint)
    }
    return scalars to bytes
}

/** Matches the Rust `char::is_whitespace` Unicode White_Space set. */
private fun isUnicodeWhitespace(codePoint: Int): Boolean = when (codePoint) {
    0x0009, 0x000A, 0x000B, 0x000C, 0x000D, 0x0020, 0x0085, 0x00A0, 0x1680,
    0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
    in 0x2000..0x200A -> true
    else -> false
}

private fun isAllWhitespace(chars: CharArray): Boolean {
    if (chars.isEmpty()) return true
    var index = 0
    while (index < chars.size) {
        val codePoint = Character.codePointAt(chars, index)
        if (!isUnicodeWhitespace(codePoint)) return false
        index += Character.charCount(codePoint)
    }
    return true
}
