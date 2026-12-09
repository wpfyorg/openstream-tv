package tv.own.owntv.ui.components

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageBrowserBackTest {

    private fun tempRoot(): File = Files.createTempDirectory("storage-browser-root").toFile()

    @Test
    fun `back at a supplied root returns to the roots chooser`() {
        val root = tempRoot()
        assertEquals(
            StorageBackTarget.Roots,
            storageBackTarget(root, listOf(root)),
        )
    }

    @Test
    fun `nested directories keep normal parent traversal`() {
        val root = tempRoot()
        val nested = root.resolve("keep").resolve("nested").apply { mkdirs() }
        assertEquals(
            StorageBackTarget.Parent(nested.parentFile),
            storageBackTarget(nested, listOf(root)),
        )
    }

    @Test
    fun `a directory outside every supplied root cannot climb`() {
        val root = tempRoot()
        val outside = Files.createTempDirectory("storage-browser-outside").toFile()
        assertEquals(
            StorageBackTarget.Roots,
            storageBackTarget(outside, listOf(root)),
        )
    }

    @Test
    fun `a canonical alias still stops at the supplied root`() {
        val root = tempRoot()
        val alias = root.toPath().resolveSibling(root.name + "-alias")
        val linked = runCatching { Files.createSymbolicLink(alias, root.toPath()) }.isSuccess
        if (!linked) return
        val aliasRoot = alias.toFile()
        val nested = aliasRoot.resolve("nested").apply { mkdirs() }
        assertEquals(
            StorageBackTarget.Roots,
            storageBackTarget(aliasRoot, listOf(root)),
        )
        assertEquals(
            StorageBackTarget.Parent(nested.parentFile),
            storageBackTarget(nested, listOf(root)),
        )
    }

    @Test
    fun `explicit roots allow canonical aliases inside but reject traversal and escaping symlinks`() {
        val root = tempRoot()
        val nested = root.resolve("nested").apply { mkdirs() }
        assertTrue(isWithinStorageRoots(File(nested, ".."), listOf(root)))
        assertEquals(false, isWithinStorageRoots(root.resolve(".."), listOf(root)))

        val outside = Files.createTempDirectory("storage-browser-link-outside")
        val link = root.toPath().resolve("escape")
        val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
        if (linked) assertEquals(false, isWithinStorageRoots(link.resolve("file").toFile(), listOf(root)))
    }

    @Test
    fun `dot-dot spellings are compared canonically`() {
        val root = tempRoot()
        val nested = root.resolve("nested").apply { mkdirs() }
        val spelling = File(nested, "..")
        assertEquals(
            StorageBackTarget.Roots,
            storageBackTarget(spelling, listOf(root)),
        )
        assertTrue(spelling.canonicalFile == root.canonicalFile)
    }
}
