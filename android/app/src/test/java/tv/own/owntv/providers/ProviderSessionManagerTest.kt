package tv.own.owntv.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderSessionManagerTest {

    private class FakeRepository : ProviderSessionRepository {
        var stored: ProviderSessionSnapshot? = null
        var failWrite: SessionWriteFailure? = null
        var failRead: SessionReadFailure? = null
        var applyBeforeFailure = false
        var writeCount = 0
        var readCount = 0

        override fun read(): ProviderSessionRead {
            readCount++
            failRead?.let { return ProviderSessionRead.Unreadable(it) }
            return stored?.let { ProviderSessionRead.Loaded(it) } ?: ProviderSessionRead.Empty
        }

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            writeCount++
            failWrite?.let { failure ->
                if (applyBeforeFailure) stored = snapshot
                return ProviderSessionWrite.Failed(failure)
            }
            stored = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private fun session(
        provider: ProviderId,
        activeToken: String = "token",
        account: ProviderAccount? = null,
    ) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("accessToken" to activeToken)),
        account = account,
        issuedAtEpochMillis = 1_000,
    )

    private fun management(repository: FakeRepository) = ProviderSessionManager(repository)

    @Test
    fun `importing sessions is one write and never changes the active provider`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val writesBefore = repository.writeCount

        val imported = manager.importSessions(
            listOf(
                session(ProviderId.JIOTV_PLUS, activeToken = "plus-token"),
                session(ProviderId.TATA_PLAY, activeToken = "tata-token"),
            ),
        )

        assertTrue(imported is ProviderSessionMutation.Applied)
        assertEquals(writesBefore + 1, repository.writeCount)
        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals("plus-token", manager.session(ProviderId.JIOTV_PLUS)?.credentials?.value("accessToken"))
        assertEquals("tata-token", manager.session(ProviderId.TATA_PLAY)?.credentials?.value("accessToken"))
    }

    @Test
    fun `import refuses an existing session unless replacement is explicit`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV, activeToken = "working"), makeActive = true)
        val writesBefore = repository.writeCount

        val refused = manager.importSessions(
            listOf(session(ProviderId.JIOTV, activeToken = "imported")),
        )
        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.EXISTING_SESSION),
            refused,
        )
        assertEquals(writesBefore, repository.writeCount)
        assertEquals("working", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))

        val replaced = manager.importSessions(
            listOf(session(ProviderId.JIOTV, activeToken = "imported")),
            replaceExisting = true,
        )
        assertTrue(replaced is ProviderSessionMutation.Applied)
        assertEquals("imported", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertEquals(ProviderId.JIOTV, manager.activeProvider())
    }

    @Test
    fun `an invalid import list writes nothing`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val before = repository.stored
        val writesBefore = repository.writeCount

        val duplicate = manager.importSessions(
            listOf(session(ProviderId.JIOTV_PLUS), session(ProviderId.JIOTV_PLUS)),
        )
        val empty = manager.importSessions(emptyList())

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.INVALID_SESSION),
            duplicate,
        )
        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.INVALID_SESSION),
            empty,
        )
        assertEquals(writesBefore, repository.writeCount)
        assertEquals(before, repository.stored)
    }

    @Test
    fun `a failed import write leaves the previous snapshot intact`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val before = repository.stored
        repository.failWrite = SessionWriteFailure.IO_ERROR

        val result = manager.importSessions(listOf(session(ProviderId.JIOTV_PLUS)))

        assertTrue(result is ProviderSessionMutation.Rejected)
        assertNull(manager.session(ProviderId.JIOTV_PLUS))
        assertEquals(before, repository.stored)
    }

    @Test
    fun `provider sessions are independent and switching changes only the active provider`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)

        assertTrue(
            manager.storeSession(session(ProviderId.JIOTV), makeActive = true) is ProviderSessionMutation.Applied,
        )
        assertTrue(
            manager.storeSession(session(ProviderId.FASTWAY)) is ProviderSessionMutation.Applied,
        )

        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals("token", manager.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
        assertEquals(listOf(ProviderId.JIOTV, ProviderId.FASTWAY), manager.authenticatedProviders())

        val switched = manager.switchActive(ProviderId.FASTWAY)

        assertTrue(switched is ProviderSessionMutation.Applied)
        assertEquals(ProviderId.FASTWAY, manager.activeProvider())
        assertEquals(ProviderId.FASTWAY, manager.state.value.activeProvider)
        assertEquals(2, manager.state.value.authenticated.size)
        assertEquals(ProviderId.FASTWAY, repository.stored?.activeProvider)
    }

    @Test
    fun `storing without makeActive leaves the current active provider alone`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)

        manager.storeSession(session(ProviderId.TATA_PLAY))

        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals(ProviderId.JIOTV, repository.stored?.activeProvider)
    }

    @Test
    fun `switching to a provider without a session is rejected without a write`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)

        val result = manager.switchActive(ProviderId.VZY)

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.NO_SESSION),
            result,
        )
        assertNull(manager.activeProvider())
        assertEquals(0, repository.writeCount)
    }

    @Test
    fun `logging out the active provider clears it and keeps the others`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))

        val result = manager.logout(ProviderId.JIOTV)

        assertTrue(result is ProviderSessionMutation.Applied)
        assertNull(manager.activeProvider())
        assertNull(manager.session(ProviderId.JIOTV))
        assertEquals("token", manager.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
        assertNull(repository.stored?.activeProvider)
        assertEquals(setOf(ProviderId.FASTWAY), repository.stored?.sessions?.keys)
        assertEquals(setOf(ProviderId.FASTWAY), manager.state.value.authenticated.map { it.provider }.toSet())
    }

    @Test
    fun `logging out an inactive provider leaves the active provider alone`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))

        manager.logout(ProviderId.FASTWAY)

        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals(ProviderId.JIOTV, repository.stored?.activeProvider)
    }

    @Test
    fun `logging out an unknown provider is an idempotent success`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)

        assertEquals(
            ProviderSessionMutation.Applied(ProviderSessionState()),
            manager.logout(ProviderId.VZY),
        )
        assertEquals(0, repository.writeCount)
    }

    @Test
    fun `a failed write leaves memory and the previous store intact`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val previous = repository.stored

        repository.failWrite = SessionWriteFailure.IO_ERROR
        val result = manager.storeSession(session(ProviderId.FASTWAY), makeActive = true)

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.WRITE_FAILED, SessionWriteFailure.IO_ERROR),
            result,
        )
        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertNull(manager.session(ProviderId.FASTWAY))
        assertEquals(previous, repository.stored)

        repository.failWrite = null
        assertTrue(manager.storeSession(session(ProviderId.FASTWAY)) is ProviderSessionMutation.Applied)
        assertEquals("token", manager.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
    }

    @Test
    fun `memory is reconciled with the store when a failed write actually landed`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)

        repository.failWrite = SessionWriteFailure.IO_ERROR
        repository.applyBeforeFailure = true
        val result = manager.storeSession(session(ProviderId.FASTWAY), makeActive = true)

        // The write reported failure but the new snapshot is what a restart would load; memory
        // must show that, not the pre-write state it would otherwise drift from. The read-back
        // also proves the mutation landed, so it must not be reported as a clean failure.
        assertTrue(result is ProviderSessionMutation.Applied)
        assertEquals(ProviderId.FASTWAY, manager.activeProvider())
        assertEquals(ProviderId.FASTWAY, manager.state.value.activeProvider)
        assertEquals(setOf(ProviderId.JIOTV, ProviderId.FASTWAY), repository.stored?.sessions?.keys)
    }

    @Test
    fun `a pending login carries account choices and never touches persistence`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val first = ProviderAccount("sub-1", "Living room")
        val second = ProviderAccount("sub-2", "Bedroom")

        val login = manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP, listOf(first, second))

        assertEquals(listOf(first, second), login.accounts)
        assertEquals(listOf(first, second), manager.pendingLogin(ProviderId.TATA_PLAY)?.accounts)
        assertEquals(login, manager.state.value.pendingLogins[ProviderId.TATA_PLAY])

        val selected = manager.selectPendingAccount(ProviderId.TATA_PLAY, login.flowId, second)

        assertEquals(second, selected?.selectedAccount)
        assertEquals(0, repository.writeCount)
        assertNull(repository.stored)
    }

    @Test
    fun `a stale flow id cannot change a newer pending login`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val account = ProviderAccount("sub-1", "Living room")
        val older = manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP, listOf(account))
        val newer = manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP, listOf(account))

        assertNull(manager.selectPendingAccount(ProviderId.TATA_PLAY, older.flowId, account))
        assertNull(manager.setPendingAccounts(ProviderId.TATA_PLAY, older.flowId, emptyList()))
        assertEquals(newer, manager.pendingLogin(ProviderId.TATA_PLAY))
        assertFalse(manager.cancelPendingLogin(ProviderId.TATA_PLAY, older.flowId))
        assertTrue(manager.cancelPendingLogin(ProviderId.TATA_PLAY, newer.flowId))
        assertNull(manager.pendingLogin(ProviderId.TATA_PLAY))
    }

    @Test
    fun `an account outside the pending list is rejected`() = runBlocking {
        val manager = management(FakeRepository())
        val account = ProviderAccount("sub-1", "Living room")
        val login = manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP, listOf(account))

        try {
            manager.selectPendingAccount(ProviderId.TATA_PLAY, login.flowId, ProviderAccount("sub-9"))
            org.junit.Assert.fail("an unlisted account must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
        assertEquals(login, manager.pendingLogin(ProviderId.TATA_PLAY))
    }

    @Test
    fun `an unsupported login method is rejected`() = runBlocking {
        val manager = management(FakeRepository())
        try {
            manager.beginLogin(ProviderId.VZY, ProviderLoginMethod.PASSWORD)
            org.junit.Assert.fail("VZY has no password login")
        } catch (expected: IllegalArgumentException) {
        }
        assertNull(manager.pendingLogin(ProviderId.VZY))
    }

    @Test
    fun `a stored session leaves the pending login to completeLogin`() = runBlocking {
        val manager = management(FakeRepository())
        val login = manager.beginLogin(ProviderId.JIOTV, ProviderLoginMethod.OTP)

        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)

        assertEquals(login, manager.pendingLogin(ProviderId.JIOTV))
        assertTrue(
            manager.completeLogin(login.flowId, session(ProviderId.JIOTV, "final"), makeActive = true) is
                ProviderSessionMutation.Applied,
        )
        assertNull(manager.pendingLogin(ProviderId.JIOTV))
    }

    @Test
    fun `completeLogin verifies the flow, stores the session and makes it active`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val login = manager.beginLogin(ProviderId.JIOTV, ProviderLoginMethod.OTP)

        val result = manager.completeLogin(login.flowId, session(ProviderId.JIOTV), makeActive = true)

        assertTrue(result is ProviderSessionMutation.Applied)
        assertEquals(ProviderId.JIOTV, manager.activeProvider())
        assertEquals(ProviderId.JIOTV, repository.stored?.activeProvider)
        assertEquals("token", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertNull(manager.pendingLogin(ProviderId.JIOTV))
    }

    @Test
    fun `completeLogin after a cancel is stale and writes nothing`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val login = manager.beginLogin(ProviderId.JIOTV, ProviderLoginMethod.OTP)
        manager.cancelPendingLogin(ProviderId.JIOTV, login.flowId)

        val result = manager.completeLogin(login.flowId, session(ProviderId.JIOTV), makeActive = true)

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.STALE_LOGIN),
            result,
        )
        assertEquals(0, repository.writeCount)
        assertNull(manager.session(ProviderId.JIOTV))
        assertNull(manager.activeProvider())
    }

    @Test
    fun `completeLogin after a logout is stale and writes nothing`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val login = manager.beginLogin(ProviderId.JIOTV, ProviderLoginMethod.OTP)
        manager.logout(ProviderId.JIOTV)

        val result = manager.completeLogin(login.flowId, session(ProviderId.JIOTV))

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.STALE_LOGIN),
            result,
        )
        assertEquals(0, repository.writeCount)
        assertNull(manager.session(ProviderId.JIOTV))
    }

    @Test
    fun `a superseded flow is stale while the newest flow completes`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val older = manager.beginLogin(ProviderId.JIOTV, ProviderLoginMethod.OTP)
        val newer = manager.beginLogin(ProviderId.JIOTV, ProviderLoginMethod.OTP)

        val stale = manager.completeLogin(older.flowId, session(ProviderId.JIOTV, "old"), makeActive = true)

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.STALE_LOGIN),
            stale,
        )
        assertEquals(newer, manager.pendingLogin(ProviderId.JIOTV))
        assertEquals(0, repository.writeCount)

        val applied = manager.completeLogin(newer.flowId, session(ProviderId.JIOTV, "new"), makeActive = true)

        assertTrue(applied is ProviderSessionMutation.Applied)
        assertEquals("new", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertNull(manager.pendingLogin(ProviderId.JIOTV))
        assertEquals(1, repository.writeCount)
    }

    @Test
    fun `completeLogin requires the pending flow's selected account when the provider needs one`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val first = ProviderAccount("sub-1", "Living room")
        val second = ProviderAccount("sub-2", "Bedroom")
        val login = manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP, listOf(first, second))

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.ACCOUNT_MISMATCH),
            manager.completeLogin(login.flowId, session(ProviderId.TATA_PLAY, account = first)),
        )

        manager.selectPendingAccount(ProviderId.TATA_PLAY, login.flowId, first)

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.ACCOUNT_MISMATCH),
            manager.completeLogin(login.flowId, session(ProviderId.TATA_PLAY, account = second)),
        )
        assertEquals(0, repository.writeCount)

        val applied = manager.completeLogin(
            login.flowId,
            session(ProviderId.TATA_PLAY, account = first),
            makeActive = true,
        )

        assertTrue(applied is ProviderSessionMutation.Applied)
        assertEquals("sub-1", repository.stored?.sessions?.getValue(ProviderId.TATA_PLAY)?.account?.id)
        assertNull(manager.pendingLogin(ProviderId.TATA_PLAY))
    }

    @Test
    fun `logging out clears a pending login even without a session`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.beginLogin(ProviderId.VZY, ProviderLoginMethod.GUEST)

        manager.logout(ProviderId.VZY)

        assertNull(manager.pendingLogin(ProviderId.VZY))
        assertEquals(0, repository.writeCount)
    }

    @Test
    fun `pending logins do not survive a restart`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP, listOf(ProviderAccount("sub-1")))

        val restarted = management(repository)

        assertNull(restarted.pendingLogin(ProviderId.TATA_PLAY))
        assertTrue(restarted.state.value.pendingLogins.isEmpty())
    }

    @Test
    fun `sessions and the active provider survive a restart`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV, "jiotv-token"), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY, "fastway-token"))
        manager.switchActive(ProviderId.FASTWAY)

        val restarted = management(repository)

        assertEquals(ProviderId.FASTWAY, restarted.restore().activeProvider)
        assertEquals("jiotv-token", restarted.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertEquals("fastway-token", restarted.session(ProviderId.FASTWAY)?.credentials?.value("accessToken"))
        assertEquals(listOf(ProviderId.JIOTV, ProviderId.FASTWAY), restarted.authenticatedProviders())
    }

    @Test
    fun `an unreadable store restores empty and reports the failure`() = runBlocking {
        val repository = FakeRepository()
        repository.failRead = SessionReadFailure.UNREADABLE_DATA
        val manager = management(repository)

        val restored = manager.restore()

        assertNull(restored.activeProvider)
        assertTrue(restored.authenticated.isEmpty())
        assertEquals(SessionReadFailure.UNREADABLE_DATA, restored.restoreFailure)
        assertNull(manager.session(ProviderId.JIOTV))
    }

    @Test
    fun `transient initial restore retries and recovered store preserves other providers`() = runBlocking {
        val repository = FakeRepository()
        repository.stored = ProviderSessionSnapshot(
            activeProvider = ProviderId.JIOTV,
            sessions = mapOf(ProviderId.JIOTV to session(ProviderId.JIOTV, "old")),
        )
        repository.failRead = SessionReadFailure.IO_ERROR
        val manager = management(repository)

        assertEquals(SessionReadFailure.IO_ERROR, manager.restore().restoreFailure)
        repository.failRead = null
        assertTrue(manager.storeSession(session(ProviderId.FASTWAY, "new")) is ProviderSessionMutation.Applied)

        assertEquals(setOf(ProviderId.JIOTV, ProviderId.FASTWAY), repository.stored?.sessions?.keys)
        assertEquals("old", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertNull(manager.state.value.restoreFailure)
        assertTrue(repository.readCount >= 2)
    }

    @Test
    fun `persistent transient initial restore refuses mutations without writing`() = runBlocking {
        val repository = FakeRepository()
        repository.stored = ProviderSessionSnapshot(
            activeProvider = ProviderId.JIOTV,
            sessions = mapOf(ProviderId.JIOTV to session(ProviderId.JIOTV)),
        )
        repository.failRead = SessionReadFailure.KEY_UNAVAILABLE
        val manager = management(repository)

        val result = manager.storeSession(session(ProviderId.FASTWAY))

        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.WRITE_FAILED, SessionWriteFailure.KEY_UNAVAILABLE),
            result,
        )
        assertEquals(
            ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.STALE_LOGIN),
            manager.completeLogin(123L, session(ProviderId.JIOTV)),
        )
        assertEquals(0, repository.writeCount)
        assertEquals(SessionReadFailure.KEY_UNAVAILABLE, manager.state.value.restoreFailure)
    }

    @Test
    fun `transient reconciliation after failed write reloads before later mutation`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV, "old"), makeActive = true)
        repository.failWrite = SessionWriteFailure.IO_ERROR
        repository.failRead = SessionReadFailure.IO_ERROR

        manager.storeSession(session(ProviderId.FASTWAY, "failed"))
        val writesAtFailure = repository.writeCount
        repository.failWrite = null
        repository.failRead = null
        val result = manager.storeSession(session(ProviderId.TATA_PLAY, "later"))

        assertTrue(result is ProviderSessionMutation.Applied)
        assertEquals(writesAtFailure + 1, repository.writeCount)
        assertEquals(setOf(ProviderId.JIOTV, ProviderId.TATA_PLAY), repository.stored?.sessions?.keys)
        assertEquals("old", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertNull(manager.session(ProviderId.FASTWAY))
    }

    @Test
    fun `a successful write after an unreadable restore stores normally`() = runBlocking {
        val repository = FakeRepository()
        repository.failRead = SessionReadFailure.MISSING_KEY
        val manager = management(repository)
        manager.restore()
        repository.failRead = null

        val result = manager.storeSession(session(ProviderId.JIOTV), makeActive = true)

        assertTrue(result is ProviderSessionMutation.Applied)
        assertEquals("token", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
        assertEquals(ProviderId.JIOTV, repository.stored?.activeProvider)
        assertEquals(1, repository.writeCount)
        assertNull(manager.state.value.restoreFailure)
    }

    @Test
    fun `a failed logout write with an unreadable read-back is not reported as applied`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        repository.failWrite = SessionWriteFailure.IO_ERROR
        repository.failRead = SessionReadFailure.UNREADABLE_DATA

        val result = manager.logout(ProviderId.JIOTV)

        // The intended logout is empty, and reconciliation maps an unreadable record to empty. That
        // is not proof the store was emptied, so the caller must still see the write failure.
        assertTrue(result is ProviderSessionMutation.Rejected)
        assertEquals(
            ProviderSessionMutationFailure.WRITE_FAILED,
            (result as ProviderSessionMutation.Rejected).failure,
        )
        assertNull(manager.session(ProviderId.JIOTV))
    }

    @Test
    fun `a failed logout write with a genuinely empty read-back is applied`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        repository.stored = null
        repository.failWrite = SessionWriteFailure.IO_ERROR

        val result = manager.logout(ProviderId.JIOTV)

        assertTrue(result is ProviderSessionMutation.Applied)
        assertNull(manager.activeProvider())
        assertTrue(manager.authenticatedProviders().isEmpty())
    }

    @Test
    fun `a failed write with a genuinely empty store reconciles to empty`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        // Simulate the previous record having gone away entirely before the failed write.
        repository.stored = null
        repository.failWrite = SessionWriteFailure.IO_ERROR

        val result = manager.storeSession(session(ProviderId.FASTWAY), makeActive = true)

        assertTrue(result is ProviderSessionMutation.Rejected)
        assertNull(manager.activeProvider())
        assertTrue(manager.state.value.authenticated.isEmpty())
        assertNull(manager.session(ProviderId.JIOTV))
        assertNull(manager.state.value.restoreFailure)
    }

    @Test
    fun `a failed write with a permanently unreadable store reconciles to empty`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        repository.failRead = SessionReadFailure.MISSING_KEY
        repository.failWrite = SessionWriteFailure.KEY_UNAVAILABLE

        val result = manager.storeSession(session(ProviderId.FASTWAY), makeActive = true)

        assertTrue(result is ProviderSessionMutation.Rejected)
        assertNull(manager.activeProvider())
        assertNull(manager.session(ProviderId.JIOTV))
        assertEquals(SessionReadFailure.MISSING_KEY, manager.state.value.restoreFailure)
    }

    @Test
    fun `a failed write during a transient read failure preserves valid sessions`() = runBlocking {
        listOf(SessionReadFailure.IO_ERROR, SessionReadFailure.KEY_UNAVAILABLE).forEach { transient ->
            val repository = FakeRepository()
            val manager = management(repository)
            manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
            repository.failRead = transient
            repository.failWrite = SessionWriteFailure.IO_ERROR

            val result = manager.storeSession(session(ProviderId.FASTWAY), makeActive = true)

            assertTrue(result is ProviderSessionMutation.Rejected)
            assertEquals(ProviderId.JIOTV, manager.activeProvider())
            assertEquals("token", manager.session(ProviderId.JIOTV)?.credentials?.value("accessToken"))
            assertNull(manager.session(ProviderId.FASTWAY))
            assertEquals(transient, manager.state.value.restoreFailure)
        }
    }

    @Test
    fun `concurrent mutations serialize and end consistent with the store`() = runBlocking {
        val repository = FakeRepository()
        val manager = management(repository)
        val providers = listOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS, ProviderId.FASTWAY, ProviderId.VZY)

        val results = providers
            .map { provider -> async(Dispatchers.Default) { manager.storeSession(session(provider), makeActive = true) } }
            .awaitAll()

        assertTrue(results.all { it is ProviderSessionMutation.Applied })
        assertEquals(providers.size, repository.writeCount)
        val state = manager.state.value
        assertEquals(repository.stored?.activeProvider, state.activeProvider)
        assertEquals(providers.toSet(), state.authenticated.map { it.provider }.toSet())
        assertEquals(providers.toSet(), repository.stored?.sessions?.keys)
    }
}
