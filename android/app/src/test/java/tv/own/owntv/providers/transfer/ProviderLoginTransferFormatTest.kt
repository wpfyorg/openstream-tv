package tv.own.owntv.providers.transfer

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Synthetic interoperability vectors. No value here is a real credential; every fixture was
 * produced with the fixed salt/nonce documented in `tests/fixtures/provider-login-transfer`.
 *
 * The same test decrypts the shared vector and re-encrypts the canonical plaintext with the same
 * fixed parameters. Byte equality proves the Android encoder and the Rust encoder agree, so a file
 * can travel in either direction.
 */
class ProviderLoginTransferFormatTest {

    private val passphrase = "correct horse battery staple 2026".toCharArray()

    private fun session(
        provider: TransferProvider = TransferProvider.JIOTV,
        issuedAt: Long = 1_700_000_000_000,
        expiresAt: Long? = 1_900_000_000_000,
    ): TransferSession = when (provider) {
        TransferProvider.JIOTV -> TransferSession(
            provider,
            issuedAt,
            expiresAt,
            mapOf(
                "accessToken" to "synthetic-access-token",
                "crm" to "1000000001",
                "refreshToken" to "synthetic-refresh-token",
                "ssoToken" to "synthetic-sso-token",
                "uniqueId" to "synthetic-unique-id",
            ),
        )
        TransferProvider.JIOTV_PLUS -> TransferSession(
            provider,
            issuedAt,
            expiresAt,
            mapOf(
                "authToken" to "synthetic-plus-auth",
                "number" to "919000000000",
                "refreshToken" to "synthetic-plus-refresh",
                "ssoToken" to "synthetic-plus-sso",
                "subscriberId" to "synthetic-plus-sub",
                "unique" to "synthetic-plus-unique",
                "userId" to "synthetic-plus-user",
            ),
        )
    }

    private fun document(): TransferDocument = TransferDocument(
        1_700_000_000,
        listOf(session(), session(TransferProvider.JIOTV_PLUS)),
    )

    private fun fixedSalt(): ByteArray = ByteArray(ProviderLoginTransferCrypto.SALT_BYTES) { it.toByte() }
    private fun fixedNonce(): ByteArray =
        ByteArray(ProviderLoginTransferCrypto.NONCE_BYTES) { (0xa0 + it).toByte() }

    private fun fixture(name: String): ByteArray {
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (directory != null) {
            val candidate = File(directory, "tests/fixtures/provider-login-transfer/$name")
            if (candidate.isFile) return candidate.readBytes()
            directory = directory.parentFile
        }
        fail("could not find fixtures/provider-login-transfer/$name from ${System.getProperty("user.dir")}")
        throw AssertionError("unreachable")
    }

    @Test
    fun `validated transfer data cannot be changed through JVM collection views`() {
        val original = session()
        val input = original.credentials.toMutableMap()
        val copied = TransferSession(original.provider, original.issuedAtEpochMillis, original.expiresAtEpochMillis, input)
        val sessions = mutableListOf(copied, session(TransferProvider.JIOTV_PLUS))
        val document = TransferDocument(1_700_000_000, sessions)

        input.clear()
        sessions.clear()
        val mapMutation = runCatching { (copied.credentials as MutableMap<String, String>).clear() }
        val listMutation = runCatching { (document.sessions as MutableList<TransferSession>).clear() }
        assertTrue(mapMutation.exceptionOrNull() is UnsupportedOperationException)
        assertTrue(listMutation.exceptionOrNull() is UnsupportedOperationException)
        assertEquals(original.credentials, copied.credentials)
        assertEquals(2, document.sessions.size)
        assertArrayEquals(
            fixture("v1-rust-to-android.ostv"),
            ProviderLoginTransferCrypto.encrypt(document, passphrase, fixedSalt(), fixedNonce()),
        )
    }

    @Test
    fun `shared Rust vector decrypts and Android re-encrypts it byte for byte`() {
        val file = fixture("v1-rust-to-android.ostv")
        val decoded = ProviderLoginTransferCrypto.decrypt(file, passphrase)

        assertEquals(1_700_000_000L, decoded.exportedAtEpochSeconds)
        assertEquals(2, decoded.sessions.size)
        assertEquals("synthetic-access-token", decoded.session(TransferProvider.JIOTV)?.value("accessToken"))
        assertEquals("synthetic-plus-auth", decoded.session(TransferProvider.JIOTV_PLUS)?.value("authToken"))

        val reencrypted = ProviderLoginTransferCrypto.encrypt(
            decoded,
            passphrase,
            fixedSalt(),
            fixedNonce(),
        )
        assertArrayEquals(file, reencrypted)
    }

    @Test
    fun `shared Android vector decrypts and re-encrypts with its own fixed parameters`() {
        val file = fixture("v1-android-to-rust.ostv")
        val decoded = ProviderLoginTransferCrypto.decrypt(file, passphrase)
        assertEquals(1_700_000_100L, decoded.exportedAtEpochSeconds)
        assertEquals(1, decoded.sessions.size)
        assertEquals(TransferProvider.JIOTV, decoded.sessions.single().provider)
        val salt = ByteArray(ProviderLoginTransferCrypto.SALT_BYTES) { (0x10 + it).toByte() }
        val nonce = ByteArray(ProviderLoginTransferCrypto.NONCE_BYTES) { (0xb0 + it).toByte() }
        val reencrypted = ProviderLoginTransferCrypto.encrypt(decoded, passphrase, salt, nonce)
        assertArrayEquals(file, reencrypted)
    }

    @Test
    fun `shared Rust PIN vector decrypts with a leading zero and Android re-encrypts it`() {
        val pin = "000123".toCharArray()
        val file = fixture("v1-pin-leading-zero.ostv")
        val decoded = ProviderLoginTransferCrypto.decrypt(file, pin)
        assertEquals(2, decoded.sessions.size)
        assertEquals("synthetic-access-token", decoded.session(TransferProvider.JIOTV)?.value("accessToken"))
        assertArrayEquals(
            file,
            ProviderLoginTransferCrypto.encrypt(decoded, pin, fixedSalt(), fixedNonce()),
        )
        assertEquals(
            TransferFailure.DECRYPT_FAILED,
            failureOf { ProviderLoginTransferCrypto.decrypt(file, "000124".toCharArray()) },
        )
    }

    @Test
    fun `a document round trips with the production random salt and nonce`() {
        val file = ProviderLoginTransferCrypto.encrypt(document(), passphrase)
        assertTrue(file.size > ProviderLoginTransferCrypto.SALT_BYTES)
        val decoded = ProviderLoginTransferCrypto.decrypt(file, passphrase)
        assertEquals(2, decoded.sessions.size)
        assertEquals("synthetic-unique-id", decoded.session(TransferProvider.JIOTV)?.value("uniqueId"))
    }

    @Test
    fun `single-provider exports remain interoperable without exposing synthetic credentials`() {
        for (provider in TransferProvider.entries) {
            val file = ProviderLoginTransferCrypto.encrypt(
                TransferDocument(1_700_000_000, listOf(session(provider))),
                passphrase,
                fixedSalt(),
                fixedNonce(),
            )
            val decoded = ProviderLoginTransferCrypto.decrypt(file, passphrase)
            val plaintext = String(file, Charsets.ISO_8859_1)

            assertEquals(listOf(provider), decoded.sessions.map { it.provider })
            assertFalse(plaintext.contains("synthetic-"))
        }
    }

    @Test
    fun `fresh exports use independently generated salt and nonce`() {
        val first = ProviderLoginTransferCrypto.encrypt(document(), passphrase)
        val second = ProviderLoginTransferCrypto.encrypt(document(), passphrase)
        val saltStart = 17
        val nonceStart = saltStart + ProviderLoginTransferCrypto.SALT_BYTES + 1

        assertFalse(
            first.copyOfRange(saltStart, saltStart + ProviderLoginTransferCrypto.SALT_BYTES)
                .contentEquals(second.copyOfRange(saltStart, saltStart + ProviderLoginTransferCrypto.SALT_BYTES)),
        )
        assertFalse(
            first.copyOfRange(nonceStart, nonceStart + ProviderLoginTransferCrypto.NONCE_BYTES)
                .contentEquals(second.copyOfRange(nonceStart, nonceStart + ProviderLoginTransferCrypto.NONCE_BYTES)),
        )
        assertEquals(2, ProviderLoginTransferCrypto.decrypt(first, passphrase).sessions.size)
        assertEquals(2, ProviderLoginTransferCrypto.decrypt(second, passphrase).sessions.size)
    }

    @Test
    fun `a wrong passphrase is refused as damaged or wrong`() {
        val file = ProviderLoginTransferCrypto.encrypt(document(), passphrase)
        try {
            ProviderLoginTransferCrypto.decrypt(file, "a different long passphrase".toCharArray())
            fail("expected a decrypt failure")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.DECRYPT_FAILED, e.failure)
        }
    }

    @Test
    fun `header and ciphertext tampering is refused before any plaintext is returned`() {
        val file = ProviderLoginTransferCrypto.encrypt(document(), passphrase)
        for (index in listOf(0, 8, 20, file.size - 1)) {
            val tampered = file.copyOf()
            tampered[index] = (tampered[index].toInt() xor 1).toByte()
            try {
                ProviderLoginTransferCrypto.decrypt(tampered, passphrase)
                fail("expected tampering to be refused at $index")
            } catch (e: TransferException) {
                assertTrue(
                    e.failure in setOf(
                        TransferFailure.DECRYPT_FAILED,
                        TransferFailure.UNSUPPORTED_FORMAT,
                        TransferFailure.UNSUPPORTED_VERSION,
                        TransferFailure.UNSUPPORTED_PARAMETERS,
                    ),
                )
            }
        }
    }

    @Test
    fun `bounds and unsupported parameters are refused before decryption`() {
        val file = ProviderLoginTransferCrypto.encrypt(document(), passphrase)

        val wrongVersion = file.copyOf().also { it[8] = 2 }
        assertEquals(
            TransferFailure.UNSUPPORTED_VERSION,
            failureOf { ProviderLoginTransferCrypto.decrypt(wrongVersion, passphrase) },
        )

        val wrongIterations = file.copyOf().also {
            val iterations = ProviderLoginTransferCrypto.KDF_ITERATIONS + 1
            it[12] = (iterations ushr 24).toByte()
            it[13] = (iterations ushr 16).toByte()
            it[14] = (iterations ushr 8).toByte()
            it[15] = iterations.toByte()
        }
        assertEquals(
            TransferFailure.UNSUPPORTED_PARAMETERS,
            failureOf { ProviderLoginTransferCrypto.decrypt(wrongIterations, passphrase) },
        )

        val oversized = file + ByteArray(ProviderLoginTransferCrypto.MAX_FILE_BYTES)
        assertEquals(
            TransferFailure.TOO_LARGE,
            failureOf { ProviderLoginTransferCrypto.decrypt(oversized, passphrase) },
        )
        assertEquals(
            TransferFailure.TRUNCATED,
            failureOf { ProviderLoginTransferCrypto.decrypt(file.copyOf(file.size - 1), passphrase) },
        )
    }

    @Test
    fun `weak passphrases are refused`() {
        for (value in listOf(
            "short",
            "1234567890123456",
            "            ",
            "",
            "12345",
            "1234567",
            " 123456",
            "123456 ",
            "123456\n",
            "+12345",
            "-12345",
            "１２３４５６",
        )) {
            try {
                ProviderLoginTransferCrypto.validatePassphrase(value.toCharArray())
                fail("expected $value to be weak")
            } catch (e: TransferException) {
                assertEquals(TransferFailure.WEAK_PASSPHRASE, e.failure)
            }
        }
        ProviderLoginTransferCrypto.validatePassphrase(passphrase)
    }

    @Test
    fun `six ASCII digits are accepted as a PIN`() {
        for (pin in listOf("000000", "000123", "999999")) {
            ProviderLoginTransferCrypto.validatePassphrase(pin.toCharArray())
        }
    }

    @Test
    fun `passphrase limits use Unicode scalars and UTF-8 bytes`() {
        ProviderLoginTransferCrypto.validatePassphrase("😀".repeat(12).toCharArray())
        try {
            ProviderLoginTransferCrypto.validatePassphrase("😀".repeat(6).toCharArray())
            fail("expected six scalars to be weak")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.WEAK_PASSPHRASE, e.failure)
        }
        ProviderLoginTransferCrypto.validatePassphrase("a".repeat(1024).toCharArray())
        try {
            ProviderLoginTransferCrypto.validatePassphrase("a".repeat(1025).toCharArray())
            fail("expected over 1024 UTF-8 bytes to be weak")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.WEAK_PASSPHRASE, e.failure)
        }
        try {
            ProviderLoginTransferCrypto.validatePassphrase("\u00A0".repeat(12).toCharArray())
            fail("expected whitespace-only to be weak")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.WEAK_PASSPHRASE, e.failure)
        }
    }

    @Test
    fun `empty and negative documents are rejected with the shared failure`() {
        try {
            TransferDocument(0, emptyList())
            fail("expected an empty document to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.NO_SESSIONS, e.failure)
        }
        try {
            TransferDocument(-1, listOf(session()))
            fail("expected a negative exportedAt to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.INVALID_SESSION, e.failure)
        }
        try {
            session(issuedAt = Long.MAX_VALUE, expiresAt = Long.MAX_VALUE)
            fail("expected an out-of-range timestamp to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.INVALID_SESSION, e.failure)
        }
    }

    @Test
    fun `device identity and unknown fields are not valid portable fields`() {
        val device = mapOf(
            "accessToken" to "synthetic-access-token",
            "crm" to "1000000001",
            "refreshToken" to "synthetic-refresh-token",
            "ssoToken" to "synthetic-sso-token",
            "uniqueId" to "synthetic-unique-id",
            "deviceId" to "stolen-device",
        )
        try {
            TransferSession(TransferProvider.JIOTV, 0, null, device)
            fail("expected deviceId to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.INVALID_SESSION, e.failure)
        }
    }

    @Test
    fun `an incomplete or duplicate document is not portable`() {
        val incomplete = TransferSession(
            TransferProvider.JIOTV,
            0,
            null,
            mapOf("accessToken" to "only"),
        )
        try {
            TransferDocument(0, listOf(incomplete))
            fail("expected an incomplete session to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.NON_PORTABLE_SESSION, e.failure)
        }
        try {
            TransferDocument(0, listOf(session(), session()))
            fail("expected a duplicate provider to be refused")
        } catch (e: TransferException) {
            assertEquals(TransferFailure.INVALID_SESSION, e.failure)
        }
    }

    @Test
    fun `an expired session is visible to the importer`() {
        val expired = session(issuedAt = 0, expiresAt = 1L)
        assertTrue(expired.isExpiredAt(2L))
        assertNull(session(expiresAt = null).expiresAtEpochMillis)
    }

    @Test
    fun `depth guard rejects comment and single-quoted syntax outside strings`() {
        assertFalse(jsonDepthAtMost("{\"x\":/*\"*/".toByteArray(), 8))
        assertFalse(jsonDepthAtMost("{'x':1}".toByteArray(), 8))
        assertFalse(jsonDepthAtMost("{\"x\":#comment}".toByteArray(), 8))
        assertTrue(jsonDepthAtMost("{\"x\":\"/* not a comment */\",\"y\":[\"'\"]}".toByteArray(), 8))
    }

    @Test
    fun `an actual server export can be decrypted when supplied by the QA harness`() {
        val filePath = System.getenv("OST_E2E_SERVER_EXPORT")
        val pass = System.getenv("OST_E2E_SERVER_PASSPHRASE")
        assertEquals("configure both optional server-export variables or neither", filePath == null, pass == null)
        if (filePath == null || pass == null) return
        val decoded = ProviderLoginTransferCrypto.decrypt(
            File(filePath).readBytes(),
            pass.toCharArray(),
        )
        assertTrue(decoded.sessions.isNotEmpty())
        assertTrue(decoded.sessions.size <= TransferProvider.entries.size)
        assertTrue(decoded.sessions.all { it.provider in TransferProvider.entries })
    }

    private fun failureOf(block: () -> Unit): TransferFailure = try {
        block()
        fail("expected a transfer failure")
        throw AssertionError("unreachable")
    } catch (e: TransferException) {
        e.failure
    }
}
