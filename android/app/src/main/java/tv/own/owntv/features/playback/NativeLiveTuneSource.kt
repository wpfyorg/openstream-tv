package tv.own.owntv.features.playback

import kotlinx.coroutines.flow.StateFlow
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionState
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.NativePlaybackResolver

/** One channel row as the player needs it: the provider channel id and the name to show. */
internal data class NativeLiveChannel(val id: String, val name: String)

/** The active provider identity and its exact generation when a tune starts or resolves. */
internal data class NativeLiveSession(val provider: ProviderId, val revision: Long)

/**
 * A resolved stream plus the exact generation that produced it. The player may apply it only while
 * this revision is still the active one; a provider switch, logout or external reauthentication
 * therefore invalidates an asynchronous resolution, while the resolver's own bounded credential
 * refresh is allowed to advance the revision and continue the same tune.
 */
internal data class NativeLiveResolution(
    val playback: NativePlayback,
    val revision: Long,
    /** Whether an access-credential refresh was attempted; SSO-only revision changes do not count. */
    val authRefreshAttempted: Boolean = false,
)

/**
 * The player's narrow view of provider playback. Keeping it separate from the concrete resolver
 * makes the tune lifecycle testable offline and leaves the provider contract owned by its own
 * boundary.
 */
internal interface NativeLiveTuneSource {
    val sessions: StateFlow<ProviderSessionState>
    val allowsAuthRefresh: Boolean get() = true

    fun supports(provider: ProviderId?): Boolean

    /** The live active session, read atomically from the session manager. */
    suspend fun currentSession(): NativeLiveSession?

    /**
     * Resolves [channelId] for [provider] only while [revision] still identifies the live session.
     * With [recoverAuth], the caller's media pipeline already saw a 401/403 and this is the one
     * permitted credential refresh for the tune. With [renewMediaUrl], only the playback URL is
     * re-resolved; the account session is not refreshed by this call.
     */
    suspend fun resolve(
        provider: ProviderId,
        revision: Long,
        channelId: String,
        recoverAuth: Boolean,
        renewMediaUrl: Boolean = false,
    ): NativeLiveResolution

    /**
     * The exact live revision when it is this source's own committed credential refresh from
     * [failedRevision], or null for a switch, logout or external reauthentication. A tune that was
     * cancelled after the resolver committed its refresh but before its retry returned uses this
     * to keep the same screen on the generation its own rotation produced. The read waits for any
     * in-flight refresh commit to publish its exact revision, so it never adopts a provisional
     * generation.
     */
    suspend fun committedRefreshRevision(provider: ProviderId, failedRevision: Long): Long?
}

/** The production adapter over the provider playback boundary. */
internal class ResolverNativeLiveTuneSource(
    private val manager: ProviderSessionManager,
    private val resolver: NativePlaybackResolver,
    override val allowsAuthRefresh: Boolean = true,
) : NativeLiveTuneSource {

    override val sessions: StateFlow<ProviderSessionState> = manager.state

    override fun supports(provider: ProviderId?): Boolean = resolver.supports(provider)

    override suspend fun currentSession(): NativeLiveSession? =
        manager.activeProviderSession()?.let { NativeLiveSession(it.provider, it.revision) }

    override suspend fun resolve(
        provider: ProviderId,
        revision: Long,
        channelId: String,
        recoverAuth: Boolean,
        renewMediaUrl: Boolean,
    ): NativeLiveResolution {
        val resolved = resolver.resolve(
            provider, revision, channelId, recoverAuth,
            allowAuthRefresh = allowsAuthRefresh && !renewMediaUrl,
        )
        return NativeLiveResolution(resolved.playback, resolved.revision, resolved.authRefreshAttempted)
    }

    override suspend fun committedRefreshRevision(
        provider: ProviderId,
        failedRevision: Long,
    ): Long? = if (allowsAuthRefresh) resolver.committedRefreshRevision(provider, failedRevision) else null
}
