package tv.own.owntv.providers

import java.util.Collections

/**
 * The whole persisted session state in one value: every provider's session, plus which one is
 * active. Keeping the active pointer in the same persisted unit is what makes "which provider am
 * I on" and "which providers am I signed in to" move together — a logout or a switch either
 * lands completely or leaves both exactly as they were.
 *
 * Invariants, enforced on construction and again on decode:
 * - the active provider, when set, always has a session;
 * - every session is stored under its own provider.
 */
class ProviderSessionSnapshot(
    val activeProvider: ProviderId? = null,
    sessions: Map<ProviderId, ProviderSession> = emptyMap(),
) {
    /**
     * A defensive, genuinely unmodifiable copy taken before validation: a caller that keeps and
     * later mutates the map it passed in cannot break the "active provider has a session" /
     * "session belongs to its key" invariants, even if it downcasts this read-only view.
     * LinkedHashMap keeps the former data class's insertion order.
     */
    val sessions: Map<ProviderId, ProviderSession> =
        Collections.unmodifiableMap(LinkedHashMap(sessions))

    init {
        require(activeProvider == null || this.sessions.containsKey(activeProvider))
        this.sessions.forEach { (id, session) -> require(session.provider == id) }
    }

    /** The same copy contract as the former data class, preserving existing call sites. */
    fun copy(
        activeProvider: ProviderId? = this.activeProvider,
        sessions: Map<ProviderId, ProviderSession> = this.sessions,
    ): ProviderSessionSnapshot = ProviderSessionSnapshot(activeProvider, sessions)

    operator fun component1(): ProviderId? = activeProvider

    operator fun component2(): Map<ProviderId, ProviderSession> = sessions

    override fun equals(other: Any?): Boolean =
        other is ProviderSessionSnapshot &&
            other.activeProvider == activeProvider &&
            other.sessions == sessions

    override fun hashCode(): Int = 31 * (activeProvider?.hashCode() ?: 0) + sessions.hashCode()

    override fun toString(): String =
        "ProviderSessionSnapshot(activeProvider=$activeProvider, sessions=$sessions)"
}

enum class SessionReadFailure {
    /** The keystore holds no key for this data (fresh install, cleared keystore). */
    MISSING_KEY,

    /** The keystore key exists but is permanently unusable (invalidated). */
    INVALID_KEY,

    /** The key lookup itself failed; retain anything already in memory and try again later. */
    KEY_UNAVAILABLE,

    /** The stored bytes are not a verifiable, decodable snapshot. */
    UNREADABLE_DATA,

    /** The store could not be read at all. */
    IO_ERROR,
}

enum class SessionWriteFailure {
    IO_ERROR,
    KEY_UNAVAILABLE,

    /** The encoded snapshot would not fit the store's bounded record size. */
    RECORD_TOO_LARGE,
}

/** The outcome of reading the persisted snapshot; [Unreadable] never discloses stored values. */
sealed interface ProviderSessionRead {
    data class Loaded(val snapshot: ProviderSessionSnapshot) : ProviderSessionRead

    data object Empty : ProviderSessionRead

    data class Unreadable(val failure: SessionReadFailure) : ProviderSessionRead
}

/** The outcome of writing a snapshot; a failure must leave the previous store intact. */
sealed interface ProviderSessionWrite {
    data object Written : ProviderSessionWrite

    data class Failed(val failure: SessionWriteFailure) : ProviderSessionWrite
}

/**
 * The persistence contract every session store implements. Calls are synchronous and expected to
 * be made off the main thread (the manager serializes them under its own lock); failures are
 * results, never thrown, so a half-written store can never surface as an exception carrying
 * stored material.
 */
interface ProviderSessionRepository {
    fun read(): ProviderSessionRead

    fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite
}
