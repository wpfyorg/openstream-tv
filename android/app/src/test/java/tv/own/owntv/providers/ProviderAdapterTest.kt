package tv.own.owntv.providers

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderAdapterTest {

    private class UnsupportedAdapter : ProviderAdapter {
        override val provider: ProviderId = ProviderId.JIOTV
    }

    @Test
    fun `unimplemented login methods report a coarse unsupported failure`() = runBlocking {
        val adapter = UnsupportedAdapter()
        val continuation = ProviderLoginContinuation(ProviderId.JIOTV, ProviderLoginContinuation.Kind.CHALLENGE)

        listOf(
            adapter.requestOtp("identity"),
            adapter.verifyOtp(continuation, "123456"),
            adapter.selectAccount(continuation, ProviderAccount("account")),
            adapter.signInWithPassword("identity", "password"),
            adapter.signInAnonymously(),
        ).forEach { result ->
            assertEquals(
                ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN),
                result,
            )
        }
    }

    @Test
    fun `a continuation redacts its adapter state and account choices`() {
        val continuation = ProviderLoginContinuation(
            provider = ProviderId.TATA_PLAY,
            kind = ProviderLoginContinuation.Kind.ACCOUNT_SELECTION,
            accounts = listOf(ProviderAccount("sub-1", "Living room")),
            adapterState = "provider-challenge-secret",
        )

        val rendered = continuation.toString()

        assertFalse(rendered.contains("provider-challenge-secret"))
        assertFalse(rendered.contains("sub-1"))
        assertFalse(rendered.contains("Living room"))
        assertTrue(rendered.contains("TATA_PLAY"))
        assertTrue(rendered.contains("ACCOUNT_SELECTION"))
        assertTrue(rendered.contains("accounts=1"))
    }

    @Test
    fun `an account-selection continuation must list accounts`() {
        try {
            ProviderLoginContinuation(ProviderId.TATA_PLAY, ProviderLoginContinuation.Kind.ACCOUNT_SELECTION)
            org.junit.Assert.fail("account selection without accounts must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
