package tv.own.owntv.features.providers

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import tv.own.owntv.R
import tv.own.owntv.providers.ProviderId

/**
 * The bundled brand mark for a provider, drawn where a Stage row or menu row expects an icon.
 *
 * Every mark is an authentic logo taken from the provider's own published Google Play listing (the
 * same listing the build's sign-in flows target), its official media kit, or its official
 * organization avatar, and committed under `res/drawable-nodpi/` at 192×192 px. Nothing is fetched
 * at runtime, so the provider surfaces render the same offline.
 *
 * Provenance (listing icon URLs are `play-lh.googleusercontent.com/<id>` from each page's
 * `og:image`; retrieved 2026-12-05):
 * - JioTV            https://play.google.com/store/apps/details?id=com.jio.jioplay.tv
 * - JioTV+           https://play.google.com/store/apps/details?id=com.jio.media.jiotvplus
 * - Fastway          https://play.google.com/store/apps/details?id=com.fastway.fastwaylivetv
 * - Airtel Xstream   https://play.google.com/store/apps/details?id=tv.accedo.airtel.wynk
 * - Tata Play        official media kit https://www.tataplay.com/dth/tata-play-media-assets
 *                    (`.../media-assets/zip/2022-02/tata-play-app.zip` → tata-play-app.png, the
 *                    1024 px square white-on-pink app icon without campaign artwork)
 * - PlayboxTV        https://play.google.com/store/apps/details?id=playboxtv.mobile.app.in
 * - VZY              https://play.google.com/store/apps/details?id=com.vzy.one.atv
 * - iptv-org         https://github.com/iptv-org (organization avatar,
 *                    https://github.com/iptv-org.png?size=192)
 *
 * JioTV (red field, white TV-and-play) and JioTV+ (black/red "Jio tv+ with LiveTV") are visually
 * distinct marks, not recolours of one another.
 */
@Composable
internal fun ProviderLogo(provider: ProviderId, size: Dp, modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(providerLogoResource(provider)),
        // Decorative: the row/menu text beside it already announces the provider's name.
        contentDescription = null,
        modifier = modifier.size(size),
        contentScale = ContentScale.Fit,
    )
}

/** The committed drawable for [provider]; every [ProviderId] has one. */
internal fun providerLogoResource(provider: ProviderId): Int = when (provider) {
    ProviderId.JIOTV -> R.drawable.ic_provider_jiotv
    ProviderId.JIOTV_PLUS -> R.drawable.ic_provider_jiotv_plus
    ProviderId.FASTWAY -> R.drawable.ic_provider_fastway
    ProviderId.AIRTEL_XSTREAM -> R.drawable.ic_provider_airtel_xstream
    ProviderId.TATA_PLAY -> R.drawable.ic_provider_tata_play
    ProviderId.PLAYBOX_TV -> R.drawable.ic_provider_playbox_tv
    ProviderId.VZY -> R.drawable.ic_provider_vzy
    ProviderId.IPTV_ORG -> R.drawable.ic_provider_iptv_org
}
