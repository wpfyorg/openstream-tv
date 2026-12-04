package tv.own.owntv.features.providers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginMethod
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionRead
import tv.own.owntv.providers.ProviderSessionRepository
import tv.own.owntv.providers.ProviderSessionSnapshot
import tv.own.owntv.providers.ProviderSessionWrite
import tv.own.owntv.providers.SessionReadFailure
import tv.own.owntv.providers.SessionWriteFailure

/**
 * State-level tests for the Provider Manager: the flow owns its manager flow id and continuation,
 * every authenticated result commits through `completeLogin`, and cancelled/switched/logged-out
 * attempts never land. Navigation (D-pad focus, touch, insets) is not exercised here.
 */
class ProviderManagerViewModelTest {

    private class FakeRepository : ProviderSessionRepository {
        var stored: ProviderSessionSnapshot? = null
        var failWrite: SessionWriteFailure? = null
        var failRead: SessionReadFailure? = null
        var writeCount = 0

        override fun read(): ProviderSessionRead {
            failRead?.let { return ProviderSessionRead.Unreadable(it) }
            return stored?.let { ProviderSessionRead.Loaded(it) } ?: ProviderSessionRead.Empty
        }

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            writeCount++
            failWrite?.let { return ProviderSessionWrite.Failed(it) }
            stored = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private class FakeAdapter(override val provider: ProviderId) : ProviderAdapter {
        var onRequestOtp: suspend (String) -> ProviderLoginResult =
            { ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK) }
        var onVerifyOtp: suspend (ProviderLoginContinuation, String) -> ProviderLoginResult =
            { _, _ -> ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED) }
        var onSelectAccount: suspend (ProviderLoginContinuation, ProviderAccount) -> ProviderLoginResult =
            { _, _ -> ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED) }
        var onPassword: suspend (String, String) -> ProviderLoginResult =
            { _, _ -> ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS) }
        var onGuest: suspend () -> ProviderLoginResult =
            { ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN) }

        var manager: ProviderSessionManager? = null

        val identities = mutableListOf<String>()
        val passwords = mutableListOf<String>()
        val otpCodes = mutableListOf<String>()
        val continuations = mutableListOf<ProviderLoginContinuation>()
        val selectedAccounts = mutableListOf<ProviderAccount>()

        /** The manager's pending selection observed at the moment the adapter was asked. */
        val pendingSelectionAtSelect = mutableListOf<ProviderAccount?>()

        override suspend fun requestOtp(identity: String): ProviderLoginResult {
            identities += identity
            return onRequestOtp(identity)
        }

        override suspend fun verifyOtp(
            continuation: ProviderLoginContinuation,
            otp: String,
        ): ProviderLoginResult {
            continuations += continuation
            otpCodes += otp
            return onVerifyOtp(continuation, otp)
        }

        override suspend fun selectAccount(
            continuation: ProviderLoginContinuation,
            account: ProviderAccount,
        ): ProviderLoginResult {
            continuations += continuation
            selectedAccounts += account
            pendingSelectionAtSelect += manager?.pendingLogin(provider)?.selectedAccount
            return onSelectAccount(continuation, account)
        }

        override suspend fun signInWithPassword(identity: String, password: String): ProviderLoginResult {
            identities += identity
            passwords += password
            return onPassword(identity, password)
        }

        override suspend fun signInAnonymously(): ProviderLoginResult = onGuest()
    }

    private class Fixture(
        repository: FakeRepository,
        adapters: List<ProviderAdapter>,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ) {
        val repository = repository
        val manager = ProviderSessionManager(repository, ioDispatcher)
        val vm = ProviderManagerViewModel(
            manager = manager,
            boundAdapters = adapters,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
    }

    /**
     * Holds every manager I/O task until the test pumps it. [runNewest] releases the newest queued
     * task first, the ordering a multi-threaded I/O dispatcher can produce when two login starts
     * race; [drain] then finishes whatever that unblocked. [open] makes later I/O run inline so the
     * rest of the flow needs no pumping.
     */
    private class GatedDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()
        private var open = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (open) block.run() else queued.addLast(block)
        }

        fun runNewest() {
            check(queued.isNotEmpty()) { "expected queued manager I/O to reorder" }
            queued.removeLast().run()
        }

        fun drain() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }

        fun open() {
            open = true
        }
    }

    private fun fixture(vararg adapters: ProviderAdapter) = Fixture(FakeRepository(), adapters.toList())

    private fun session(
        provider: ProviderId,
        token: String = "token",
        account: ProviderAccount? = null,
    ) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("accessToken" to token)),
        account = account,
        issuedAtEpochMillis = 1_000,
    )

    private fun login(vm: ProviderManagerViewModel): LoginState? = vm.state.value.login

    // ------------------------------------------------------------------ password

    @Test
    fun `password sign-in completes through completeLogin and makes the provider active`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.FASTWAY)
        adapter.onPassword = { _, _ -> ProviderLoginResult.Authenticated(session(ProviderId.FASTWAY)) }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.FASTWAY)
        val form = login(f.vm) as LoginState.Credentials
        assertEquals(ProviderLoginMethod.PASSWORD, form.method)

        f.vm.submitCredentials("viewer", "s3cret")

        assertEquals(listOf("viewer"), adapter.identities)
        assertEquals(listOf("s3cret"), adapter.passwords)
        assertNull(login(f.vm))
        assertEquals(ProviderId.FASTWAY, f.vm.state.value.activeProvider)
        assertEquals(ProviderId.FASTWAY, f.repository.stored?.activeProvider)
        assertEquals("token", f.manager.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
        assertTrue(f.vm.state.value.rows.first { it.provider == ProviderId.FASTWAY }.active)
        // The typed password never reaches the observable state, in any field.
        assertFalse(f.vm.state.value.toString().contains("s3cret"))
    }

    @Test
    fun `a rejected password stays out of the state and retry returns to the form`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.FASTWAY)
        adapter.onPassword = { _, _ -> ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS) }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.submitCredentials("viewer", "s3cret")

        val failed = login(f.vm) as LoginState.Failed
        assertEquals(LoginFailure.Provider(ProviderLoginFailure.INVALID_CREDENTIALS), failed.failure)
        assertFalse(f.vm.state.value.toString().contains("s3cret"))
        assertNull(f.manager.session(ProviderId.FASTWAY))

        f.vm.retry()
        assertTrue(login(f.vm) is LoginState.Credentials)
    }

    // ------------------------------------------------------------------ one-time code

    @Test
    fun `an OTP challenge parks the continuation and verifying it signs in`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.JIOTV)
        val challenge = ProviderLoginContinuation(ProviderId.JIOTV, ProviderLoginContinuation.Kind.CHALLENGE)
        adapter.onRequestOtp = { ProviderLoginResult.Continue(challenge) }
        adapter.onVerifyOtp = { continuation, _ ->
            assertSame(challenge, continuation)
            ProviderLoginResult.Authenticated(session(ProviderId.JIOTV))
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.JIOTV)
        f.vm.submitCredentials("9000000000", "")

        assertTrue(login(f.vm) is LoginState.Otp)

        f.vm.submitOtp("123456")

        assertEquals(listOf("123456"), adapter.otpCodes)
        assertNull(login(f.vm))
        assertEquals(ProviderId.JIOTV, f.vm.state.value.activeProvider)
        assertEquals("token", f.manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertFalse(f.vm.state.value.toString().contains("123456"))
    }

    @Test
    fun `a rejected code keeps the parked continuation and retry reuses it`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.JIOTV)
        val challenge = ProviderLoginContinuation(ProviderId.JIOTV, ProviderLoginContinuation.Kind.CHALLENGE)
        adapter.onRequestOtp = { ProviderLoginResult.Continue(challenge) }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.JIOTV)
        f.vm.submitCredentials("9000000000", "")
        adapter.onVerifyOtp = { _, _ -> ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED) }
        f.vm.submitOtp("111111")

        val failed = login(f.vm) as LoginState.Failed
        assertEquals(LoginFailure.Provider(ProviderLoginFailure.OTP_REJECTED), failed.failure)
        assertFalse(f.vm.state.value.toString().contains("111111"))

        adapter.onVerifyOtp = { _, _ -> ProviderLoginResult.Authenticated(session(ProviderId.JIOTV)) }
        f.vm.retry()
        assertTrue(login(f.vm) is LoginState.Otp)
        assertEquals(1, adapter.continuations.size)

        f.vm.submitOtp("222222")

        assertEquals(2, adapter.continuations.size)
        assertSame(adapter.continuations[0], adapter.continuations[1])
        assertEquals(ProviderId.JIOTV, f.vm.state.value.activeProvider)
    }

    @Test
    fun `resend requests a new code for the identity already entered`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.JIOTV)
        adapter.onRequestOtp = {
            ProviderLoginResult.Continue(
                ProviderLoginContinuation(ProviderId.JIOTV, ProviderLoginContinuation.Kind.CHALLENGE),
            )
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.JIOTV)
        f.vm.submitCredentials("9000000000", "")
        f.vm.resendOtp()

        assertEquals(listOf("9000000000", "9000000000"), adapter.identities)
        assertTrue(login(f.vm) is LoginState.Otp)
    }

    // ------------------------------------------------------------------ account selection

    @Test
    fun `Tata Play applies the selected account to the manager before the adapter sees it`() = runBlocking {
        val accounts = listOf(
            ProviderAccount("sub-1", "Living room"),
            ProviderAccount("sub-2", "Bedroom"),
        )
        val adapter = FakeAdapter(ProviderId.TATA_PLAY)
        adapter.onRequestOtp = {
            ProviderLoginResult.Continue(
                ProviderLoginContinuation(ProviderId.TATA_PLAY, ProviderLoginContinuation.Kind.ACCOUNT_SELECTION, accounts),
            )
        }
        adapter.onSelectAccount = { _, account ->
            ProviderLoginResult.Authenticated(session(ProviderId.TATA_PLAY, account = account))
        }
        val f = fixture(adapter)
        adapter.manager = f.manager

        f.vm.startLogin(ProviderId.TATA_PLAY)
        f.vm.submitCredentials("subscriber", "")

        val choice = login(f.vm) as LoginState.AccountChoice
        assertEquals(accounts, choice.accounts)

        f.vm.chooseAccount(accounts[1])

        assertEquals(listOf(accounts[1]), adapter.selectedAccounts)
        assertEquals(listOf<ProviderAccount?>(accounts[1]), adapter.pendingSelectionAtSelect)
        assertNull(login(f.vm))
        assertEquals(ProviderId.TATA_PLAY, f.vm.state.value.activeProvider)
        assertEquals("sub-2", f.manager.session(ProviderId.TATA_PLAY)?.account?.id)
    }

    @Test
    fun `an account outside the returned list is ignored without calling the adapter`() = runBlocking {
        val accounts = listOf(ProviderAccount("sub-1", "Living room"))
        val adapter = FakeAdapter(ProviderId.TATA_PLAY)
        adapter.onRequestOtp = {
            ProviderLoginResult.Continue(
                ProviderLoginContinuation(ProviderId.TATA_PLAY, ProviderLoginContinuation.Kind.ACCOUNT_SELECTION, accounts),
            )
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.TATA_PLAY)
        f.vm.submitCredentials("subscriber", "")
        f.vm.chooseAccount(ProviderAccount("sub-9"))

        assertTrue(login(f.vm) is LoginState.AccountChoice)
        assertTrue(adapter.selectedAccounts.isEmpty())
    }

    @Test
    fun `an account choice whose manager flow was superseded expires and retry preserves the newer flow`() = runBlocking {
        val account = ProviderAccount("sub-1", "Living room")
        val adapter = FakeAdapter(ProviderId.TATA_PLAY)
        adapter.onRequestOtp = {
            ProviderLoginResult.Continue(
                ProviderLoginContinuation(ProviderId.TATA_PLAY, ProviderLoginContinuation.Kind.ACCOUNT_SELECTION, listOf(account)),
            )
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.TATA_PLAY)
        f.vm.submitCredentials("subscriber", "")
        assertTrue(login(f.vm) is LoginState.AccountChoice)
        val newer = f.manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP)

        f.vm.chooseAccount(account)

        assertEquals(LoginFailure.Expired, (login(f.vm) as LoginState.Failed).failure)
        assertTrue(adapter.selectedAccounts.isEmpty())
        f.vm.retry()
        assertNull(login(f.vm))
        assertEquals(newer, f.manager.pendingLogin(ProviderId.TATA_PLAY))
    }

    @Test
    fun `a session for an account other than the selected one is rejected and writes nothing`() = runBlocking {
        val accounts = listOf(
            ProviderAccount("sub-1", "Living room"),
            ProviderAccount("sub-2", "Bedroom"),
        )
        val adapter = FakeAdapter(ProviderId.TATA_PLAY)
        adapter.onRequestOtp = {
            ProviderLoginResult.Continue(
                ProviderLoginContinuation(ProviderId.TATA_PLAY, ProviderLoginContinuation.Kind.ACCOUNT_SELECTION, accounts),
            )
        }
        adapter.onSelectAccount = { _, _ ->
            ProviderLoginResult.Authenticated(session(ProviderId.TATA_PLAY, account = accounts[0]))
        }
        val f = fixture(adapter)
        adapter.manager = f.manager

        f.vm.startLogin(ProviderId.TATA_PLAY)
        f.vm.submitCredentials("subscriber", "")
        f.vm.chooseAccount(accounts[1])

        val failed = login(f.vm) as LoginState.Failed
        assertEquals(LoginFailure.AccountMismatch, failed.failure)
        assertEquals(0, f.repository.writeCount)
        assertNull(f.manager.session(ProviderId.TATA_PLAY))
        assertNull(f.vm.state.value.activeProvider)
    }

    // ------------------------------------------------------------------ cancellation and staleness

    @Test
    fun `cancelling a suspended guest sign-in cancels the adapter call and stores nothing`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.VZY)
        val gate = CompletableDeferred<Unit>()
        var cancellationObserved = false
        adapter.onGuest = {
            try {
                gate.await()
            } catch (cancelled: CancellationException) {
                cancellationObserved = true
                throw cancelled
            }
            ProviderLoginResult.Authenticated(session(ProviderId.VZY))
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.VZY)
        assertTrue(login(f.vm) is LoginState.Working)
        assertNotNull(f.manager.pendingLogin(ProviderId.VZY))

        f.vm.cancelLogin()

        // The suspended network call itself unwound, not merely its later result ignored.
        assertTrue(cancellationObserved)
        assertNull(login(f.vm))
        assertNull(f.manager.pendingLogin(ProviderId.VZY))
        assertNull(f.manager.session(ProviderId.VZY))
        assertEquals(0, f.repository.writeCount)

        // A late completion must not revive the cancelled attempt.
        gate.complete(Unit)
        assertNull(f.manager.session(ProviderId.VZY))
        assertEquals(0, f.repository.writeCount)
    }

    @Test
    fun `cancel drops the continuation and ignores a late authenticated result`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.JIOTV)
        val gate = CompletableDeferred<Unit>()
        adapter.onRequestOtp = {
            gate.await()
            ProviderLoginResult.Authenticated(session(ProviderId.JIOTV))
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.JIOTV)
        f.vm.submitCredentials("9000000000", "")
        assertTrue(login(f.vm) is LoginState.Working)
        assertNotNull(f.manager.pendingLogin(ProviderId.JIOTV))

        f.vm.cancelLogin()
        assertNull(login(f.vm))
        assertNull(f.manager.pendingLogin(ProviderId.JIOTV))

        gate.complete(Unit)

        assertNull(login(f.vm))
        assertNull(f.manager.session(ProviderId.JIOTV))
        assertEquals(0, f.repository.writeCount)
    }

    @Test
    fun `starting another provider's login supersedes the pending flow`() = runBlocking {
        val jiotv = FakeAdapter(ProviderId.JIOTV)
        val gate = CompletableDeferred<Unit>()
        jiotv.onRequestOtp = {
            gate.await()
            ProviderLoginResult.Authenticated(session(ProviderId.JIOTV))
        }
        val plus = FakeAdapter(ProviderId.JIOTV_PLUS)
        val f = fixture(jiotv, plus)

        f.vm.startLogin(ProviderId.JIOTV)
        f.vm.submitCredentials("9000000000", "")
        f.vm.startLogin(ProviderId.JIOTV_PLUS)

        assertEquals(
            LoginState.Credentials(ProviderId.JIOTV_PLUS, ProviderLoginMethod.OTP),
            login(f.vm),
        )
        assertNull(f.manager.pendingLogin(ProviderId.JIOTV))
        assertNotNull(f.manager.pendingLogin(ProviderId.JIOTV_PLUS))

        gate.complete(Unit)

        assertNull(f.manager.session(ProviderId.JIOTV))
        assertEquals(0, f.repository.writeCount)
        assertEquals(
            LoginState.Credentials(ProviderId.JIOTV_PLUS, ProviderLoginMethod.OTP),
            login(f.vm),
        )
    }

    @Test
    fun `a superseded same-provider start cannot invalidate the current flow`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.FASTWAY)
        adapter.onPassword = { _, _ -> ProviderLoginResult.Authenticated(session(ProviderId.FASTWAY)) }
        val io = GatedDispatcher()
        val f = Fixture(FakeRepository(), listOf(adapter), io)
        io.drain() // let the initial restore settle

        // Two rapid starts for the same provider: the second is the flow the viewer keeps.
        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.startLogin(ProviderId.FASTWAY)

        // Run the newer opening job's I/O first, then the older, superseded one's: the ordering a
        // multi-threaded dispatcher can produce when the newer call wins the race.
        io.runNewest()
        io.drain()
        io.open()

        assertTrue(login(f.vm) is LoginState.Credentials)
        // The current flow's pending login is still there: the abandoned start removed only its
        // own flow, so its authentication can still commit.
        assertNotNull(f.manager.pendingLogin(ProviderId.FASTWAY))

        f.vm.submitCredentials("viewer", "s3cret")

        assertNull(login(f.vm))
        assertEquals(ProviderId.FASTWAY, f.vm.state.value.activeProvider)
        assertEquals("token", f.manager.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
        assertEquals(ProviderId.FASTWAY, f.repository.stored?.activeProvider)
        assertNull(f.manager.pendingLogin(ProviderId.FASTWAY))
    }

    @Test
    fun `cancelling a rapid restart leaves no orphaned pending login`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.FASTWAY)
        adapter.onPassword = { _, _ -> ProviderLoginResult.Authenticated(session(ProviderId.FASTWAY)) }
        val io = GatedDispatcher()
        val f = Fixture(FakeRepository(), listOf(adapter), io)
        io.drain()

        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.cancelLogin()

        // Let both abandoned opening jobs run in the adversarial order; neither may leave a
        // pending login behind that a later flow would have to displace.
        io.runNewest()
        io.drain()
        io.open()

        assertNull(login(f.vm))
        assertNull(f.manager.pendingLogin(ProviderId.FASTWAY))
        assertEquals(0, f.repository.writeCount)

        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.submitCredentials("viewer", "s3cret")

        assertEquals(ProviderId.FASTWAY, f.vm.state.value.activeProvider)
        assertNotNull(f.manager.session(ProviderId.FASTWAY))
    }

    @Test
    fun `logout during a rapid restart leaves no orphaned pending login`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.FASTWAY)
        adapter.onPassword = { _, _ -> ProviderLoginResult.Authenticated(session(ProviderId.FASTWAY)) }
        val io = GatedDispatcher()
        val f = Fixture(FakeRepository(), listOf(adapter), io)
        io.drain()

        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.logout(ProviderId.FASTWAY)

        io.runNewest()
        io.drain()
        io.open()

        assertNull(login(f.vm))
        assertNull(f.manager.pendingLogin(ProviderId.FASTWAY))
        assertEquals(0, f.repository.writeCount)
        assertNull(f.manager.session(ProviderId.FASTWAY))
    }

    @Test
    fun `logout during a flow clears it and ignores a late authenticated result`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.JIOTV)
        val gate = CompletableDeferred<Unit>()
        adapter.onRequestOtp = {
            gate.await()
            ProviderLoginResult.Authenticated(session(ProviderId.JIOTV))
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.JIOTV)
        f.vm.submitCredentials("9000000000", "")
        f.vm.logout(ProviderId.JIOTV)

        assertNull(login(f.vm))
        assertNull(f.manager.pendingLogin(ProviderId.JIOTV))

        gate.complete(Unit)

        assertNull(f.manager.session(ProviderId.JIOTV))
        assertNull(f.vm.state.value.activeProvider)
        assertEquals(0, f.repository.writeCount)
    }

    // ------------------------------------------------------------------ persistence failure

    @Test
    fun `a failed persistent write is retryable with the retained session`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.FASTWAY)
        adapter.onPassword = { _, _ -> ProviderLoginResult.Authenticated(session(ProviderId.FASTWAY)) }
        val f = fixture(adapter)
        f.repository.failWrite = SessionWriteFailure.IO_ERROR

        f.vm.startLogin(ProviderId.FASTWAY)
        f.vm.submitCredentials("viewer", "s3cret")

        val failed = login(f.vm) as LoginState.Failed
        assertEquals(LoginFailure.Persistence(SessionWriteFailure.IO_ERROR), failed.failure)
        assertNull(f.manager.session(ProviderId.FASTWAY))
        assertNull(f.vm.state.value.activeProvider)
        assertFalse(f.vm.state.value.toString().contains("s3cret"))

        f.repository.failWrite = null
        f.vm.retry()

        assertNull(login(f.vm))
        assertEquals(ProviderId.FASTWAY, f.vm.state.value.activeProvider)
        assertEquals("token", f.manager.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
    }

    // ------------------------------------------------------------------ list actions

    @Test
    fun `logout removes the session and leaves no active provider`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV))
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)

        f.vm.logout(ProviderId.JIOTV)

        assertNull(f.manager.session(ProviderId.JIOTV))
        assertNull(f.vm.state.value.activeProvider)
        val row = f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }
        assertFalse(row.signedIn)
        assertFalse(row.active)
    }

    @Test
    fun `active provider selection switches the active row`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV), FakeAdapter(ProviderId.FASTWAY))
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        f.manager.storeSession(session(ProviderId.FASTWAY))

        f.vm.setActive(ProviderId.FASTWAY)

        assertEquals(ProviderId.FASTWAY, f.vm.state.value.activeProvider)
        assertTrue(f.vm.state.value.rows.first { it.provider == ProviderId.FASTWAY }.active)
        assertFalse(f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }.active)
    }

    @Test
    fun `providers without a bound adapter are unsupported and cannot start a login`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV))

        val bound = f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }
        val unbound = f.vm.state.value.rows.first { it.provider == ProviderId.FASTWAY }
        assertTrue(bound.supported)
        assertEquals(ProviderLoginMethod.OTP, bound.method)
        assertFalse(unbound.supported)
        assertNull(unbound.method)

        f.vm.startLogin(ProviderId.FASTWAY)

        assertNull(login(f.vm))
        assertNull(f.manager.pendingLogin(ProviderId.FASTWAY))
    }

    @Test
    fun `a signed-in row carries a masked account hint only`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV))
        f.manager.storeSession(
            session(ProviderId.JIOTV, account = ProviderAccount("sub-1234", "Living room")),
            makeActive = true,
        )

        val row = f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }

        assertTrue(row.signedIn)
        assertEquals(maskAccountHint("Living room"), row.accountHint)
        assertFalse(row.accountHint!!.contains("Living"))
        assertFalse(f.vm.state.value.toString().contains("Living room"))
    }

    @Test
    fun `a guest provider signs in without a form`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.VZY)
        adapter.onGuest = { ProviderLoginResult.Authenticated(session(ProviderId.VZY)) }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.VZY)

        assertNull(login(f.vm))
        assertEquals(ProviderId.VZY, f.vm.state.value.activeProvider)
        assertEquals("token", f.manager.session(ProviderId.VZY)?.credentials?.value("accessToken"))
    }

    @Test
    fun `a failed guest sign-in can be retried repeatedly`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.VZY)
        var guestCalls = 0
        adapter.onGuest = {
            guestCalls++
            if (guestCalls < 3) {
                ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)
            } else {
                ProviderLoginResult.Authenticated(session(ProviderId.VZY))
            }
        }
        val f = fixture(adapter)

        f.vm.startLogin(ProviderId.VZY)
        assertTrue(login(f.vm) is LoginState.Failed)
        assertEquals(1, guestCalls)

        f.vm.retry()
        assertTrue(login(f.vm) is LoginState.Failed)
        assertEquals(2, guestCalls)

        f.vm.retry()

        assertNull(login(f.vm))
        assertEquals(3, guestCalls)
        assertEquals(ProviderId.VZY, f.vm.state.value.activeProvider)
        assertEquals("token", f.manager.session(ProviderId.VZY)?.credentials?.value("accessToken"))
    }

    @Test
    fun `a restoring failure is surfaced until a successful write`() = runBlocking {
        val repository = FakeRepository()
        repository.failRead = SessionReadFailure.UNREADABLE_DATA
        val f = Fixture(repository, emptyList())

        assertEquals(SessionReadFailure.UNREADABLE_DATA, f.vm.state.value.restoreFailure)

        repository.failRead = null
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)

        assertNull(f.vm.state.value.restoreFailure)
    }

    @Test
    fun `a refused sign-out keeps the session and surfaces a retryable notice`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV))
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        f.repository.failWrite = SessionWriteFailure.IO_ERROR

        f.vm.logout(ProviderId.JIOTV)

        assertEquals(
            ProviderMutationNotice(
                provider = ProviderId.JIOTV,
                action = ProviderMutationAction.SIGN_OUT,
                failure = ProviderMutationFailure.Write(SessionWriteFailure.IO_ERROR),
            ),
            f.vm.state.value.mutationNotice,
        )
        val row = f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }
        assertTrue(row.signedIn)
        assertTrue(row.active)
        assertNotNull(f.manager.session(ProviderId.JIOTV))
        assertEquals(ProviderId.JIOTV, f.repository.stored?.activeProvider)

        f.repository.failWrite = null
        f.vm.logout(ProviderId.JIOTV)

        assertNull(f.vm.state.value.mutationNotice)
        assertNull(f.manager.session(ProviderId.JIOTV))
        assertNull(f.vm.state.value.activeProvider)
    }

    @Test
    fun `a refused switch keeps the previous active provider and clears the notice on retry`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV), FakeAdapter(ProviderId.FASTWAY))
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        f.manager.storeSession(session(ProviderId.FASTWAY))
        f.repository.failWrite = SessionWriteFailure.IO_ERROR

        f.vm.setActive(ProviderId.FASTWAY)

        assertEquals(
            ProviderMutationNotice(
                provider = ProviderId.FASTWAY,
                action = ProviderMutationAction.ACTIVATE,
                failure = ProviderMutationFailure.Write(SessionWriteFailure.IO_ERROR),
            ),
            f.vm.state.value.mutationNotice,
        )
        assertEquals(ProviderId.JIOTV, f.vm.state.value.activeProvider)
        assertTrue(f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }.active)
        assertFalse(f.vm.state.value.rows.first { it.provider == ProviderId.FASTWAY }.active)
        assertEquals(ProviderId.JIOTV, f.repository.stored?.activeProvider)

        f.repository.failWrite = null
        f.vm.setActive(ProviderId.FASTWAY)

        assertNull(f.vm.state.value.mutationNotice)
        assertEquals(ProviderId.FASTWAY, f.vm.state.value.activeProvider)
        assertEquals(ProviderId.FASTWAY, f.repository.stored?.activeProvider)
    }

    @Test
    fun `switching to a provider without a session reports it without switching`() = runBlocking {
        val f = fixture(FakeAdapter(ProviderId.JIOTV))
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val writesBefore = f.repository.writeCount

        f.vm.setActive(ProviderId.FASTWAY)

        assertEquals(
            ProviderMutationNotice(
                provider = ProviderId.FASTWAY,
                action = ProviderMutationAction.ACTIVATE,
                failure = ProviderMutationFailure.NoSession,
            ),
            f.vm.state.value.mutationNotice,
        )
        assertEquals(ProviderId.JIOTV, f.vm.state.value.activeProvider)
        assertTrue(f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }.active)
        assertEquals(writesBefore, f.repository.writeCount)
    }

    @Test
    fun `a successful later mutation clears an earlier refused sign-out notice`() = runBlocking {
        val adapter = FakeAdapter(ProviderId.JIOTV)
        val f = fixture(adapter)
        f.manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        f.repository.failWrite = SessionWriteFailure.IO_ERROR
        f.vm.logout(ProviderId.JIOTV)
        assertNotNull(f.vm.state.value.mutationNotice)
        f.repository.failWrite = null

        f.vm.setActive(ProviderId.JIOTV)

        assertNull(f.vm.state.value.mutationNotice)
        assertTrue(f.vm.state.value.rows.first { it.provider == ProviderId.JIOTV }.active)
    }

    // ------------------------------------------------------------------ hints

    @Test
    fun `account hints keep only their tail`() {
        assertEquals("••••••1234", maskAccountHint("subscriber-1234"))
        assertEquals("••••", maskAccountHint("1234"))
        assertNull(maskAccountHint(null))
        assertNull(maskAccountHint("   "))
    }

    @Test
    fun `an account choice falls back to a masked id when the provider sent no label`() {
        assertEquals("Living room", accountChoiceLabel(ProviderAccount("sub-1", "Living room")))
        assertEquals("••••••5678", accountChoiceLabel(ProviderAccount("account-5678")))
    }
}
