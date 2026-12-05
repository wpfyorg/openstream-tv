package tv.own.owntv.providers.iptvorg

import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession

/**
 * The built-in iptv-org provider's no-account guest session.
 *
 * iptv-org publishes a public catalogue; it has no login, account, profile or token. The adapter
 * therefore performs no network request and returns the same credential-free, open-ended session
 * shape the other GUEST flow uses. Playback stays public: the resolver never attaches these empty
 * credentials (or any header) to a channel's manifest.
 */
internal class IptvOrgAdapter(
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderAdapter {

    override val provider: ProviderId = ProviderId.IPTV_ORG

    override suspend fun signInAnonymously(): ProviderLoginResult =
        ProviderLoginResult.Authenticated(
            ProviderSession(
                provider = provider,
                credentials = ProviderCredentials.empty(),
                account = null,
                issuedAtEpochMillis = clock(),
                expiresAtEpochMillis = null,
            ),
        )
}
