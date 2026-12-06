package tv.own.owntv.providers

/**
 * How a provider signs a viewer in. Each adapter implements only the methods its
 * [ProviderId.loginCapabilities] advertises; the session boundary rejects a pending flow that
 * claims an unsupported one.
 */
enum class ProviderLoginMethod { OTP, PASSWORD, GUEST }

/**
 * What a provider can sign in with, and whether signing in involves choosing between several
 * accounts (Tata Play's subscriber selection). Purely descriptive: adapters read this to decide
 * what the login surface has to offer, and the pending-login flow validates against it.
 */
data class ProviderLoginCapabilities(
    val methods: Set<ProviderLoginMethod>,
    val requiresAccountSelection: Boolean = false,
) {
    init {
        require(methods.isNotEmpty())
    }

    fun supports(method: ProviderLoginMethod): Boolean = method in methods
}

/**
 * The providers OpenStream TV signs in to. [wireId] (the enum name, lowercased) is the stable
 * identifier persisted inside encrypted session data and shown in diagnostics; it must never
 * change, because it keys stored sessions.
 */
enum class ProviderId(val loginCapabilities: ProviderLoginCapabilities) {
    // One login per provider, mirroring the Rust provider flows this boundary replaces:
    // JioTV and JioTV+ are OTP; Fastway is username/password; Airtel Xstream, Tata Play and
    // PlayboxTV are OTP (Tata Play additionally selects a subscriber account); VZY is the
    // anonymous free-tier session with no account at all. IPTV_ORG is the built-in public
    // catalogue with no account, profile or token, so it uses the same GUEST flow.
    JIOTV(ProviderLoginCapabilities(setOf(ProviderLoginMethod.OTP))),
    JIOTV_PLUS(ProviderLoginCapabilities(setOf(ProviderLoginMethod.OTP))),
    FASTWAY(ProviderLoginCapabilities(setOf(ProviderLoginMethod.PASSWORD))),
    AIRTEL_XSTREAM(ProviderLoginCapabilities(setOf(ProviderLoginMethod.OTP))),
    TATA_PLAY(ProviderLoginCapabilities(setOf(ProviderLoginMethod.OTP), requiresAccountSelection = true)),
    PLAYBOX_TV(ProviderLoginCapabilities(setOf(ProviderLoginMethod.OTP))),
    VZY(ProviderLoginCapabilities(setOf(ProviderLoginMethod.GUEST))),
    IPTV_ORG(ProviderLoginCapabilities(setOf(ProviderLoginMethod.GUEST))),
    ;

    /** Stable persistence/diagnostic identifier; derived from [name] so the two cannot drift. */
    val wireId: String
        get() = name.lowercase()

    companion object {
        fun fromWireId(id: String): ProviderId? = entries.firstOrNull { it.wireId == id }
    }
}

/**
 * One signable account on a provider (a subscriber choice, a second profile, ...). [id] is the
 * opaque provider account identifier the adapter uses to complete the login; [label] is an
 * optional, non-secret display hint the chooser may show.
 *
 * `toString` never renders the id: account identifiers are credential-adjacent and must not leak
 * through logs or diagnostics.
 */
data class ProviderAccount(val id: String, val label: String? = null) {
    init {
        require(id.isNotBlank())
    }

    override fun toString(): String = "ProviderAccount(redacted)"
}
