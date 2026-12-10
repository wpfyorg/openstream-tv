package tv.own.owntv.features.sources

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId

class SourceSelectionStoreTest {

    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    private val activeProfile = MutableStateFlow(7L)
    private val cacheChanges = MutableSharedFlow<Unit>()
    private var profile: Long? = 7L
    private var cached = true
    private var defaultSource = 5L
    private var switchedTo: ProviderId? = null

    private fun store(cacheProbe: suspend (Long) -> Boolean = { it == profile && cached }) = SourceSelectionStore(
        activeProfileId = activeProfile,
        adultProfileId = { profile },
        addonCached = cacheProbe,
        addonCacheChanges = cacheChanges,
        setDefaultSource = { defaultSource = it },
        switchProvider = { switchedTo = it },
        providerSourceId = { 91L },
        scope = scope,
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `selecting a playlist clears the add-on override and writes its id`() = runBlocking {
        val store = store()
        store.select(SourceSelectionRef.Addon)
        assertTrue(store.addonSelected.value)

        store.select(SourceSelectionRef.Playlist(12L))

        assertFalse(store.addonSelected.value)
        assertEquals(12L, defaultSource)
    }

    @Test
    fun `an unauthorized or removed add-on is not selected`() = runBlocking {
        profile = null
        cached = false
        val store = store()

        assertFalse(store.select(SourceSelectionRef.Addon))

        assertFalse(store.addonSelected.value)
        assertFalse(store.addonAvailable.value)
        assertEquals(5L, defaultSource)
    }

    @Test
    fun `an add-on that disappeared from the picker fails without changing the default source`() = runBlocking {
        val store = store()
        assertTrue(store.addonAvailable.value)
        cached = false
        assertFalse(store.select(SourceSelectionRef.Addon))
        assertFalse(store.addonAvailable.value)
        assertFalse(store.addonSelected.value)
        assertEquals(5L, defaultSource)
    }

    @Test
    fun `selecting a signed-in provider uses the provider session boundary`() = runBlocking {
        val store = store()
        store.select(SourceSelectionRef.Addon)

        store.select(SourceSelectionRef.Provider(ProviderId.JIOTV_PLUS))

        assertFalse(store.addonSelected.value)
        assertEquals(ProviderId.JIOTV_PLUS, switchedTo)
        assertEquals(91L, defaultSource)
    }

    @Test
    fun `first-time provider selection hides the old source until its projection exists`() = runBlocking {
        val store = SourceSelectionStore(
            activeProfileId = activeProfile,
            adultProfileId = { profile },
            addonCached = { false },
            setDefaultSource = { defaultSource = it },
            switchProvider = { switchedTo = it },
            providerSourceId = { null },
            scope = scope,
        )

        store.select(SourceSelectionRef.Provider(ProviderId.JIOTV_PLUS))

        assertEquals(ProviderId.JIOTV_PLUS, switchedTo)
        assertEquals(Long.MIN_VALUE, defaultSource)
    }

    @Test
    fun `failed provider activation restores the last source`() = runBlocking {
        defaultSource = 42L
        var defaultWhenSwitchStarted: Long? = null
        val store = SourceSelectionStore(
            activeProfileId = activeProfile,
            adultProfileId = { profile },
            addonCached = { false },
            setDefaultSource = { defaultSource = it },
            currentDefaultSource = { defaultSource },
            switchProvider = {
                defaultWhenSwitchStarted = defaultSource
                error("activation failed")
            },
            providerSourceId = { null },
            scope = scope,
        )

        val failure = runCatching { store.select(SourceSelectionRef.Provider(ProviderId.JIOTV_PLUS)) }

        assertTrue(failure.isFailure)
        assertEquals(Long.MIN_VALUE, defaultWhenSwitchStarted)
        assertEquals(42L, defaultSource)
    }

    @Test
    fun `a cache result cannot activate an add-on after the adult profile changed`() = runBlocking {
        var switchDuringRead = false
        val store = store { id ->
            if (switchDuringRead) profile = null
            id == 7L
        }
        switchDuringRead = true
        assertFalse(store.select(SourceSelectionRef.Addon))
        assertFalse(store.addonSelected.value)
        assertFalse(store.addonAvailable.value)
    }

    @Test
    fun `a cache availability change drops the withdrawn add-on selection`() = runBlocking {
        val store = store()
        store.select(SourceSelectionRef.Addon)
        assertTrue(store.addonSelected.value)
        cached = false
        cacheChanges.emit(Unit)
        assertFalse(store.addonAvailable.value)
        assertFalse(store.addonSelected.value)
        assertEquals(5L, defaultSource)
    }

    @Test
    fun `a profile change drops a remembered add-on selection`() = runBlocking {
        val store = store()
        store.select(SourceSelectionRef.Addon)
        assertTrue(store.addonSelected.value)

        profile = 8L
        activeProfile.value = 8L
        val available = store.refreshAddonAvailability()

        assertTrue(available)
        assertFalse(store.addonSelected.value)
    }
}
