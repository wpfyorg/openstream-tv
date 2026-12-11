package tv.own.owntv.providers.playback

import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.jiotv.TokenExpiry
import tv.own.owntv.providers.jiotv.tokenExpiry

/** Unknown expiry is not evidence of expiry. Keep opaque imports reactive unless the provider
 * supplies its own access/SSO refresh clock; the local import time is not such a clock. */
internal fun providerRenewalDue(session: ProviderSession, nowMillis: Long): Boolean =
    providerAccessRenewalDue(session, nowMillis) || jiotvSsoRenewalDue(session, nowMillis)

internal fun providerAccessRenewalDue(session: ProviderSession, nowMillis: Long): Boolean {
    if (nowMillis <= 0 || session.credentials.value("refreshToken").isNullOrBlank()) return false
    val lead = when (session.provider) {
        ProviderId.JIOTV -> {
            if (session.credentials.value("deviceId").isNullOrBlank()) return false
            30_000L
        }
        ProviderId.JIOTV_PLUS -> 3_600_000L
        else -> return false
    }
    session.expiresAtEpochMillis?.let { return nearExpiry(it, session.issuedAtEpochMillis, nowMillis, lead) }
    return session.provider == ProviderId.JIOTV &&
        aged(session.credentials.value("lastTokenRefreshTime"), nowMillis, 110L * 60_000L)
}

internal fun jiotvSsoRenewalDue(session: ProviderSession, nowMillis: Long): Boolean {
    if (session.provider != ProviderId.JIOTV || nowMillis <= 0 ||
        listOf("refreshToken", "uniqueId", "deviceId").any { session.credentials.value(it).isNullOrBlank() }
    ) return false
    val sso = session.credentials.value("ssoToken")?.takeIf { it.isNotBlank() } ?: return false
    return when (val expiry = tokenExpiry(sso, nowMillis)) {
        TokenExpiry.Expired -> true
        is TokenExpiry.At -> expiresWithinLead(expiry.epochMillis, nowMillis, 3_600_000L)
        TokenExpiry.Unknown -> aged(session.credentials.value("lastSSOTokenRefreshTime"), nowMillis, 23L * 3_600_000L)
    }
}

private fun nearExpiry(expires: Long, issued: Long, now: Long, lead: Long): Boolean =
    expires <= now || expires - now <= minOf(lead, (expires - issued).coerceAtLeast(0) / 4)

/** SSO has its own JWT lifetime; the access-token issue time cannot cap its renewal lead. */
private fun expiresWithinLead(expires: Long, now: Long, lead: Long): Boolean =
    expires <= now || expires - now <= lead

private fun aged(seconds: String?, now: Long, age: Long): Boolean {
    val last = seconds?.toLongOrNull()?.takeIf { it in 1L..(now / 1_000L) } ?: return false
    return now - last * 1_000L >= age
}
