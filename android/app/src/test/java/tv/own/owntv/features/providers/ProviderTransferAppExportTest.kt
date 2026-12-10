package tv.own.owntv.features.providers

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.providers.transfer.ProviderLoginTransferCrypto

class ProviderTransferAppExportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val name = "openstream-provider-login-123e4567-e89b-12d3-a456-426614174000.ostv"

    @Test
    fun `only canonical uuid ostv export names and bounded nonempty ciphertext are accepted`() {
        assertTrue(ProviderTransferDocumentIo.isAppExportFileName(name))
        assertTrue(
            ProviderTransferDocumentIo.isAppExportFileName(
                name.replace("123e4567-e89b-12d3-a456-426614174000", "123E4567-E89B-12D3-A456-426614174000"),
            ),
        )
        assertFalse(ProviderTransferDocumentIo.isAppExportFileName("../$name"))
        assertFalse(ProviderTransferDocumentIo.isAppExportFileName("openstream-provider-login-not-a-uuid.ostv"))
        assertFalse(ProviderTransferDocumentIo.isAppExportFileName("openstream-provider-login-123e4567-e89b-12d3-a456-426614174000.ostv.txt"))

        val root = temporary.newFolder("name")
        val runner = runner()
        try {
            assertFalse(export(root, name, byteArrayOf(), runner))
            assertFalse(export(root, name, byteArrayOf(1, 2, 3), runner))
            assertFalse(export(root, name, ByteArray(ProviderLoginTransferCrypto.MAX_FILE_BYTES + 1), runner))
            assertFalse(File(root, "OwnTV").exists())
        } finally {
            runner.shutdown()
        }
    }

    @Test
    fun `exclusive create leaves collisions untouched and writes only under OwnTV`() {
        val root = temporary.newFolder("collision")
        val folder = File(root, "OwnTV").apply { mkdir() }
        val destination = File(folder, name)
        val original = byteArrayOf(8, 7, 6)
        destination.writeBytes(original)
        val runner = runner()
        try {
            assertFalse(export(root, name, fixture("v1-android-to-rust.ostv"), runner))
            assertArrayEquals(original, destination.readBytes())
            assertFalse(File(root, name).exists())
        } finally {
            runner.shutdown()
        }
    }

    @Test
    fun `partial write failure removes only the newly created ciphertext`() {
        val root = temporary.newFolder("partial")
        val runner = runner()
        try {
            val result = ProviderTransferDocumentIo.writeAppExportInDirectory(
                root, name, fixture("v1-android-to-rust.ostv"), runner, 1_000, 100,
            ) { stream, bytes ->
                stream.write(bytes, 0, 1)
                throw java.io.IOException("synthetic write failure")
            }
            assertFalse(result)
            assertFalse(File(File(root, "OwnTV"), name).exists())
        } finally {
            runner.shutdown()
        }
    }

    @Test
    fun `app folder symlink and non-directory are rejected`() {
        val root = temporary.newFolder("link")
        val elsewhere = temporary.newFolder("outside")
        val link = File(root, "OwnTV")
        try {
            Files.createSymbolicLink(link.toPath(), elsewhere.toPath())
        } catch (_: UnsupportedOperationException) {
            return
        } catch (_: SecurityException) {
            return
        }
        val runner = runner()
        try {
            assertFalse(export(root, name, fixture("v1-android-to-rust.ostv"), runner))
            assertFalse(File(elsewhere, name).exists())
        } finally {
            runner.shutdown()
        }
    }

    @Test
    fun `a bounded timed out partial write is not success and is cleaned after worker exits`() {
        val root = temporary.newFolder("timeout")
        val runner = runner()
        val entered = CountDownLatch(1)
        val allowExit = CountDownLatch(1)
        val result = AtomicBoolean(true)
        try {
            val caller = thread {
                result.set(
                    ProviderTransferDocumentIo.writeAppExportInDirectory(
                        root, name, fixture("v1-android-to-rust.ostv"), runner, 40, 500,
                    ) { stream, _ ->
                        stream.write(1)
                        entered.countDown()
                        allowExit.await(2, TimeUnit.SECONDS)
                        stream.write(2)
                    },
                )
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            caller.join(2_000)
            assertFalse(caller.isAlive)
            assertFalse(result.get())
            allowExit.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (File(File(root, "OwnTV"), name).exists() && System.nanoTime() < deadline) Thread.yield()
            assertFalse(File(File(root, "OwnTV"), name).exists())
        } finally {
            allowExit.countDown()
            runner.shutdown()
        }
    }

    @Test
    fun `saved synthetic encrypted jiotv transfer remains readable by codec`() {
        val encrypted = fixture("v1-android-to-rust.ostv")
        val root = temporary.newFolder("codec")
        val runner = runner()
        try {
            assertTrue(export(root, name, encrypted, runner))
            val saved = File(File(root, "OwnTV"), name).readBytes()
            assertArrayEquals(encrypted, saved)
            val decoded = ProviderLoginTransferCrypto.decrypt(saved, "correct horse battery staple 2026".toCharArray())
            assertTrue(decoded.sessions.any { it.provider.name == "JIOTV" })
        } finally {
            runner.shutdown()
        }
    }

    private fun export(root: File, fileName: String, bytes: ByteArray, runner: DocumentIoRunner): Boolean =
        ProviderTransferDocumentIo.writeAppExportInDirectory(root, fileName, bytes, runner, 1_000, 100)

    private fun runner(): DocumentIoRunner {
        val factory = java.util.concurrent.ThreadFactory { runnable -> Thread(runnable).apply { isDaemon = true } }
        return DocumentIoRunner(
            boundedDocumentExecutor(2, factory),
            boundedDocumentExecutor(2, factory),
        )
    }

    private fun fixture(name: String): ByteArray {
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (directory != null) {
            val candidate = File(directory, "tests/fixtures/provider-login-transfer/$name")
            if (candidate.isFile) return candidate.readBytes()
            directory = directory.parentFile
        }
        throw AssertionError("synthetic transfer fixture not found")
    }
}
