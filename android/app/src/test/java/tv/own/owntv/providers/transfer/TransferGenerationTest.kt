package tv.own.owntv.providers.transfer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferGenerationTest {

    @Test
    fun `a superseded preview token is stale and the newer token is current`() {
        val generation = TransferGeneration()
        val a = generation.begin()
        assertTrue(generation.isCurrent(a))
        val b = generation.begin()
        assertFalse(generation.isCurrent(a))
        assertTrue(generation.isCurrent(b))
    }

    @Test
    fun `changing file or clearing invalidates the in-flight preview`() {
        val generation = TransferGeneration()
        val token = generation.begin()
        generation.invalidate()
        assertFalse(generation.isCurrent(token))
        assertFalse(generation.isCurrent(generation.current() - 1))
    }

    @Test
    fun `abandoning an export invalidates its completion`() {
        val generation = TransferGeneration()
        val token = generation.begin()
        generation.invalidate()
        assertFalse(generation.isCurrent(token))
        val next = generation.begin()
        assertTrue(generation.isCurrent(next))
    }
}
