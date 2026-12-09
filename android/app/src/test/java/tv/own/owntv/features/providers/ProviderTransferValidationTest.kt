package tv.own.owntv.features.providers

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderTransferValidationTest {

    @Test
    fun `valid six digit pin is accepted only when repeated exactly`() {
        assertEquals(
            ExportPassphraseProblem.NONE,
            exportPassphraseProblem("123456", "123456"),
        )
        assertEquals(
            ExportPassphraseProblem.MISMATCH,
            exportPassphraseProblem("123456", "123457"),
        )
    }

    @Test
    fun `weak values are rejected before confirmation matching`() {
        assertEquals(ExportPassphraseProblem.WEAK, exportPassphraseProblem("12345", "12345"))
        assertEquals(ExportPassphraseProblem.WEAK, exportPassphraseProblem("1234567", "1234567"))
        assertEquals(ExportPassphraseProblem.WEAK, exportPassphraseProblem("short", "different"))
    }

    @Test
    fun `passphrase requires twelve characters and a nonnumeric character`() {
        assertEquals(
            ExportPassphraseProblem.NONE,
            exportPassphraseProblem("long enough 12", "long enough 12"),
        )
        assertEquals(
            ExportPassphraseProblem.WEAK,
            exportPassphraseProblem("123456789012", "123456789012"),
        )
        assertEquals(
            ExportPassphraseProblem.MISMATCH,
            exportPassphraseProblem("correct horse battery staple", "different passphrase"),
        )
    }
}
