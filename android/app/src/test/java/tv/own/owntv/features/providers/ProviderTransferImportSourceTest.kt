package tv.own.owntv.features.providers

import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderTransferImportSourceTest {

    @Test
    fun `missing document handlers choose the TV fallback`() {
        assertEquals(
            ImportPickerChoice.LOCAL_BROWSER,
            chooseImportPicker(openDocument = false, getContent = false),
        )
    }

    @Test
    fun `an available SAF handler keeps the system picker`() {
        assertEquals(
            ImportPickerChoice.OPEN_DOCUMENT,
            chooseImportPicker(openDocument = true, getContent = true),
        )
        assertEquals(
            ImportPickerChoice.GET_CONTENT,
            chooseImportPicker(openDocument = false, getContent = true),
        )
    }

    @Test
    fun `the local browse escape hatch stays available beside a phone system picker`() {
        val system = importSourceOptions(openDocument = true, getContent = true, isTelevision = false)
        assertEquals(ImportPickerChoice.OPEN_DOCUMENT, system.systemPicker)
        assertTrue(system.browseLocal)

        val getContent = importSourceOptions(openDocument = false, getContent = true, isTelevision = false)
        assertEquals(ImportPickerChoice.GET_CONTENT, getContent.systemPicker)
        assertTrue(getContent.browseLocal)

        val none = importSourceOptions(openDocument = false, getContent = false, isTelevision = false)
        assertEquals(ImportPickerChoice.LOCAL_BROWSER, none.systemPicker)
        assertFalse(none.browseLocal)
    }

    @Test
    fun `television defaults to the in-app browser`() {
        val tv = importSourceOptions(openDocument = true, getContent = true, isTelevision = true)
        assertEquals(ImportPickerChoice.LOCAL_BROWSER, tv.systemPicker)
        assertFalse(tv.browseLocal)
    }

    @Test
    fun `only ostv files are accepted by the local browser path`() {
        assertTrue(isImportFileNameAccepted("openstream-provider-login.ostv"))
        assertTrue(isImportFileNameAccepted("backup.OSTV"))
        assertFalse(isImportFileNameAccepted("openstream-provider-login.ostv.txt"))
        assertFalse(isImportFileNameAccepted("openstream-provider-login"))
    }

    @Test
    fun `local transfer reads are bounded to the format limit`() {
        val directory = Files.createTempDirectory("provider-transfer-import").toFile()
        val file = directory.resolve("openstream-provider-login.ostv")
        val bytes = byteArrayOf(1, 2, 3, 4)
        file.writeBytes(bytes)

        assertEquals(
            ImportPickerChoice.LOCAL_BROWSER,
            chooseImportPicker(openDocument = false, getContent = false),
        )
        val read = ProviderTransferDocumentIo.readLocalFile(file, 4)
        assertTrue(read is ImportRead.Bytes)
        assertArrayEquals(bytes, (read as ImportRead.Bytes).bytes)
        assertEquals(ImportRead.TooLarge, ProviderTransferDocumentIo.readLocalFile(file, 3))
    }

    @Test
    fun `a missing local transfer file is unreadable`() {
        val directory = Files.createTempDirectory("provider-transfer-missing").toFile()
        assertEquals(
            ImportRead.Unreadable,
            ProviderTransferDocumentIo.readLocalFile(directory.resolve("absent.ostv"), 8),
        )
    }
}
