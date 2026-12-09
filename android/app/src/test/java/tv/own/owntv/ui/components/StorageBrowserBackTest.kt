package tv.own.owntv.ui.components

import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test

class StorageBrowserBackTest {
    private lateinit var fixture: Path

    @Before
    fun createFixture() {
        fixture = Files.createTempDirectory("storage-browser-test")
    }

    @After
    fun removeFixture() {
        if (!::fixture.isInitialized) return
        // Do not use FOLLOW_LINKS: the directory tree owns the links, not their destinations.
        Files.walk(fixture).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    private fun dir(name: String): File = Files.createDirectories(fixture.resolve(name)).toFile()

    private fun link(alias: Path, target: Path) {
        try {
            Files.createSymbolicLink(alias, target)
        } catch (unsupported: UnsupportedOperationException) {
            assumeNoException(unsupported)
        } catch (error: FileSystemException) {
            val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            if (windows && (error is AccessDeniedException || error.reason?.contains("privilege", ignoreCase = true) == true)) {
                assumeNoException(error)
            } else {
                throw error
            }
        }
    }

    @Test
    fun `back at a supplied root returns to the roots chooser`() {
        val root = dir("root")
        assertEquals(StorageBackTarget.Roots, storageBackTarget(root, listOf(root)))
        assertEquals(StorageBackTarget.Roots, storageBackTarget(root, listOf(root), restricted = false))
    }

    @Test
    fun `nested directories keep normal parent traversal`() {
        val root = dir("root")
        val nested = dir("root/keep/nested")
        assertEquals(StorageBackTarget.Parent(nested.parentFile), storageBackTarget(nested, listOf(root)))
    }

    @Test
    fun `a directory outside every supplied root cannot climb`() {
        val root = dir("root")
        val outside = dir("outside")
        assertEquals(StorageBackTarget.Roots, storageBackTarget(outside, listOf(root)))
    }

    @Test
    fun `a canonical alias still stops at the supplied root`() {
        val root = dir("root")
        dir("root/nested")
        val alias = fixture.resolve("alias")
        link(alias, root.toPath())
        val aliasRoot = alias.toFile()
        val nested = aliasRoot.resolve("nested")
        assertEquals(StorageBackTarget.Roots, storageBackTarget(aliasRoot, listOf(root)))
        assertEquals(StorageBackTarget.Parent(nested.parentFile), storageBackTarget(nested, listOf(root)))
        assertTrue(isWithinStorageRoots(nested, listOf(root)))
    }

    @Test
    fun `explicit roots reject escaping symlinks`() {
        val root = dir("root")
        val outside = dir("outside")
        val alias = root.toPath().resolve("escape")
        link(alias, outside.toPath())
        assertFalse(isWithinStorageRoots(alias.resolve("file").toFile(), listOf(root)))
        assertEquals(StorageBackTarget.Roots, storageBackTarget(alias.toFile(), listOf(root)))
        assertEquals(
            StorageBackTarget.Parent(root),
            storageBackTarget(alias.toFile(), listOf(root), restricted = false),
        )
    }

    @Test
    fun `dot-dot spellings are compared canonically`() {
        val root = dir("root")
        val nested = dir("root/nested")
        val spelling = File(nested, "..")
        assertEquals(StorageBackTarget.Roots, storageBackTarget(spelling, listOf(root)))
        assertEquals(root.canonicalFile, spelling.canonicalFile)
        assertTrue(isWithinStorageRoots(spelling, listOf(root)))
        assertFalse(isWithinStorageRoots(root.resolve(".."), listOf(root)))
    }

    @Test
    fun `completed folder creation refreshes a reopened directory without reviving its action`() {
        val actions = StorageBrowserActions()
        val directory = dir("root")
        val creating = actions.begin()
        actions.begin() // Back while the write is outstanding.
        assertFalse(actions.shouldRefreshCreatedDirectory(directory, null))
        val reopened = actions.begin()
        assertFalse(actions.isCurrent(creating))
        assertFalse(actions.shouldRefreshCreatedDirectory(directory, dir("other")))
        assertTrue(actions.shouldRefreshCreatedDirectory(directory, directory))
        assertTrue(actions.isCurrent(reopened))
        actions.dismiss()
        assertFalse(actions.isCurrent(reopened))
        assertFalse(actions.shouldRefreshCreatedDirectory(directory, directory))
    }

    @Test
    fun `back and later selections invalidate out of order selection results`() {
        val actions = StorageBrowserActions()
        val filePick = actions.begin()
        assertTrue(actions.isCurrent(filePick))
        val back = actions.begin()
        assertFalse(actions.isCurrent(filePick))
        assertTrue(actions.isCurrent(back))
        val newerPick = actions.begin()
        assertFalse(actions.isCurrent(back))
        assertTrue(actions.isCurrent(newerPick))
    }
}
