package tv.own.owntv.features.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.transfer.TransferExportCandidate
import tv.own.owntv.providers.transfer.TransferExportDiscovery
import tv.own.owntv.providers.transfer.TransferExportUnavailable
import tv.own.owntv.providers.transfer.TransferFailure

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
    fun `opening export preserves discovery failures and retry restores candidates`() {
        val candidate = TransferExportCandidate(ProviderId.JIOTV, null)
        val discovery = TransferExportDiscovery(
            listOf(candidate),
            mapOf(ProviderId.JIOTV_PLUS to TransferExportUnavailable.EXPIRED),
        )
        for (failure in listOf(TransferFailure.STORE_READ, TransferFailure.INVALID_CLOCK)) {
            val hadCandidates = ProviderTransferUiState().discoverySucceeded(discovery)
            assertEquals(discovery.unavailable, hadCandidates.unavailable)
            val failed = hadCandidates.copy(failure = TransferFailure.BUSY).discoveryFailed(failure)
            val opened = failed.copy(failure = null) // Form entry clears only operation failures.
            assertEquals(failure, opened.discoveryFailure)
            assertTrue(opened.candidates.isEmpty())
            assertTrue(opened.unavailable.isEmpty())
            assertFalse(opened.discoveryLoading)

            val recovered = opened.copy(failure = TransferFailure.BUSY).discoverySucceeded(discovery)
            assertEquals(discovery.unavailable, recovered.unavailable)
            assertNull(recovered.discoveryFailure)
            assertEquals(TransferFailure.BUSY, recovered.failure)
            assertEquals(listOf(candidate), recovered.candidates)
            assertEquals(setOf(ProviderId.JIOTV), recovered.exportSelection)
            assertFalse(recovered.discoveryLoading)
        }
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
    fun `missing picker offers a single stable local destination only for encrypted pending output`() {
        val blank = ProviderTransferUiState()
        val encrypted = blank.copy(exported = byteArrayOf(1, 2, 3))
        assertNull(blank.offerLocalDestination("first.ostv").localExportName)
        assertNull(encrypted.offerLocalDestination("first.ostv").localExportName)
        val pending = encrypted.copy(exportPickerLaunched = true)
        assertNull(pending.copy(exportSaving = true).offerLocalDestination("first.ostv").localExportName)
        val offered = pending.offerLocalDestination("first.ostv").offerLocalDestination("second.ostv")
        assertEquals("first.ostv", offered.localExportName)
        assertFalse(offered.exportSaving)
        assertNull(offered.exportSaved)
        assertTrue(offered.exported === encrypted.exported)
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
