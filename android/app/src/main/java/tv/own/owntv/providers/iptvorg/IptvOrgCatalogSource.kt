package tv.own.owntv.providers.iptvorg

import java.io.IOException
import java.time.LocalDate
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * The built-in iptv-org live catalogue.
 *
 * A forced refresh reads the fixed official index once and replaces the process-local snapshot.
 * The feed's `x-tvg-url` is intentionally not consumed: this version has no XMLTV parser or
 * dependable channel mapping, so [guide] returns null (the "no guide support" contract) and the
 * projected channels carry a null guide id. That prevents an unavailable EPG claim.
 *
 * The provider has no account, so [ProviderSession] is only checked for the right provider and,
 * defensively, an expiry. Its credentials are never read or forwarded.
 */
internal class IptvOrgCatalogSource(
    private val catalog: IptvOrgCatalog,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.IPTV_ORG

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        if (session.provider != provider) throw IOException("iptv-org: session provider mismatch")
        if (session.isExpiredAt(System.currentTimeMillis())) {
            throw IOException("iptv-org: session has expired")
        }
        val entries = catalog.entries(forceRefresh = true)
        if (entries.isEmpty()) throw IOException("iptv-org: catalogue is empty")
        return entries.map { it.channel }
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme>? = null
}
