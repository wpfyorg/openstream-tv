package tv.own.owntv.providers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.sync.isProviderSourceVisible
import tv.own.owntv.providers.sync.providerSourceUrl

class ProviderVisibilityTest {
    @Test
    fun providerProjectionVisibilityTracksTheSelectedSignedInProvider() {
        val jio = providerSourceUrl(ProviderId.JIOTV)
        val airtel = providerSourceUrl(ProviderId.AIRTEL_XSTREAM)

        assertTrue(isProviderSourceVisible(jio, ProviderId.JIOTV))
        assertFalse(isProviderSourceVisible(airtel, ProviderId.JIOTV))
        assertFalse(isProviderSourceVisible(jio, null))
        assertTrue(isProviderSourceVisible("https://playlist.example/list.m3u", null))
    }
}
