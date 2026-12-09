package tv.own.owntv.features.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId

class ProviderTransferSelectionTest {

    @Test
    fun `an untouched selection follows the fresh candidate list`() {
        assertEquals(
            setOf(ProviderId.JIOTV_PLUS),
            reconciledExportSelection(
                current = setOf(ProviderId.JIOTV),
                available = setOf(ProviderId.JIOTV_PLUS),
                touched = false,
            ),
        )
    }

    @Test
    fun `an explicit deselection is not undone by a refresh`() {
        assertEquals(
            emptySet<ProviderId>(),
            reconciledExportSelection(
                current = emptySet(),
                available = setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
                touched = true,
            ),
        )
    }

    @Test
    fun `a disappeared provider is removed without reselecting a visible one`() {
        assertEquals(
            setOf(ProviderId.JIOTV),
            reconciledExportSelection(
                current = setOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
                available = setOf(ProviderId.JIOTV),
                touched = true,
            ),
        )
    }

    @Test
    fun `a later candidate load invalidates an older result`() {
        val generation = CandidateLoadGeneration()
        val first = generation.begin()
        val second = generation.begin()

        assertFalse(generation.isCurrent(first))
        assertTrue(generation.isCurrent(second))
    }

    @Test
    fun `a process-restored import form id cannot match the next new form`() {
        val restoredFormId = 73L
        val ids = ImportFormIdGenerator()
        val nextFormId = ids.next(restoredFormId)
        val reopenedId = ids.next(0L)

        assertEquals(restoredFormId + 1, nextFormId)
        assertEquals(nextFormId + 1, reopenedId)
        assertFalse(ownsImportForm(restoredFormId, reopenedId))
    }

    @Test
    fun `missing document display names use a fallback but real names stay intact`() {
        assertEquals("File selected", resolvedImportDisplayName("", "File selected"))
        assertEquals("provider-login.ostv", resolvedImportDisplayName("provider-login.ostv", "File selected"))
    }

    @Test
    fun `only one stalled export write can be in flight`() {
        ExportWriteGate.finish()
        try {
            assertTrue(ExportWriteGate.tryStart())
            assertTrue(ExportWriteGate.isInFlight())
            assertFalse(ExportWriteGate.tryStart())
        } finally {
            ExportWriteGate.finish()
        }
        assertTrue(ExportWriteGate.tryStart())
        ExportWriteGate.finish()
    }
}
