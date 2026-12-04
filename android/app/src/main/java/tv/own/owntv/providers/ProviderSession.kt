package tv.own.owntv.providers

/**
 * The credential entries one provider session carries. The keys and values are provider-defined
 * (an access token, an SSO token, cookies, subscriber ids — whatever the adapter's upstream flow
 * needs), so adding a provider never changes this boundary. Values are secrets: `toString` keeps
 * them out of logs, and [asMap] hands a defensive copy to the adapter.
 */
class ProviderCredentials private constructor(private val values: Map<String, String>) {

    val keys: Set<String>
        get() = values.keys

    val size: Int
        get() = values.size

    val isEmpty: Boolean
        get() = values.isEmpty()

    fun value(key: String): String? = values[key]

    /** A copy, so a caller cannot reach past the boundary to mutate stored credentials. */
    fun asMap(): Map<String, String> = values.toMap()

    override fun equals(other: Any?): Boolean = other is ProviderCredentials && other.values == values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "ProviderCredentials(${values.size} entries)"

    companion object {
        private val EMPTY = ProviderCredentials(emptyMap())

        fun empty(): ProviderCredentials = EMPTY

        fun of(values: Map<String, String>): ProviderCredentials {
            values.keys.forEach { require(it.isNotBlank()) }
            return ProviderCredentials(values.toMap())
        }
    }
}

/**
 * One provider's authenticated session as the boundary persists and hands it back: which account
 * it belongs to, the credentials the adapter resolves streams with, and when it was issued and
 * when it stops being valid. The OTP that created it is never carried — by the time a session
 * exists, the OTP is spent and only the provider's tokens remain.
 */
data class ProviderSession(
    val provider: ProviderId,
    val credentials: ProviderCredentials,
    val account: ProviderAccount? = null,
    val issuedAtEpochMillis: Long = 0,
    val expiresAtEpochMillis: Long? = null,
) {
    init {
        require(issuedAtEpochMillis >= 0)
        require(expiresAtEpochMillis == null || expiresAtEpochMillis >= issuedAtEpochMillis)
    }

    fun isExpiredAt(nowEpochMillis: Long): Boolean =
        expiresAtEpochMillis?.let { nowEpochMillis >= it } ?: false

    /** The credential-free view the Provider Manager and the UI observe. */
    fun summary(): ProviderSessionSummary =
        ProviderSessionSummary(provider, account?.label, issuedAtEpochMillis, expiresAtEpochMillis)

    override fun toString(): String =
        "ProviderSession(provider=$provider, credentials=${credentials.size}, expiresAt=$expiresAtEpochMillis)"
}

/**
 * What the Provider Manager and the UI see about one authenticated provider: never a credential.
 */
data class ProviderSessionSummary(
    val provider: ProviderId,
    val accountLabel: String?,
    val issuedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long?,
)
