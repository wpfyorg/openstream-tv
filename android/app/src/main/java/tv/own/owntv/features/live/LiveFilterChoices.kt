package tv.own.owntv.features.live

import java.text.Collator
import java.util.Locale
import tv.own.owntv.features.addons.UNKNOWN_FACET

/**
 * The top strip's labels are profile data, not app copy: a provider topic and an add-on group are
 * already the names the user sees in the rail and the Add-ons settings. A country code is the one
 * value that needs presentation, and the unclassified facet marker is the one value with no name.
 * Keeping the builders here (rather than inside the composable) makes the order deterministic and
 * testable without a device.
 */

/** Countries sorted by their localized name; the unclassified marker, when present, stays last. */
internal fun countryFilterChoices(
    codes: Collection<String>,
    locale: Locale,
    unknownLabel: String,
): List<LiveFilterChoice> = sortedLiveFilterChoices(
    codes.map { code ->
        LiveFilterChoice(code, countryLabel(code, locale, unknownLabel))
    },
    locale,
)

/** Add-on catalog groups (genre names supplied by the add-on) sorted for the strip. */
internal fun groupFilterChoices(
    groups: Collection<String>,
    locale: Locale,
    unknownLabel: String,
): List<LiveFilterChoice> = sortedLiveFilterChoices(
    groups.map { group -> LiveFilterChoice(group, if (group == UNKNOWN_FACET) unknownLabel else group) },
    locale,
)

/** Caption the stored ISO 639-3 code in the UI locale, without inferring the audio language. */
internal fun languageFilterChoices(
    codes: Collection<String>,
    locale: Locale,
    unknownLabel: String,
): List<LiveFilterChoice> = sortedLiveFilterChoices(
    codes.map { code ->
        val label = if (code == UNKNOWN_FACET) unknownLabel
        else Locale.forLanguageTag(code).getDisplayLanguage(locale).ifBlank { code }
        LiveFilterChoice(code, label)
    },
    locale,
)

/** The localized name for an ISO-3166 alpha-2 region, or the raw value when it is not one. */
internal fun countryLabel(code: String, locale: Locale, unknownLabel: String): String {
    if (code == UNKNOWN_FACET) return unknownLabel
    if (code.length != 2 || code.any { it !in 'A'..'Z' }) return code
    return runCatching { Locale.Builder().setRegion(code).build().getDisplayCountry(locale) }
        .getOrDefault("")
        .ifBlank { code }
}

/** One stable order for every chip: the unclassified marker last, then the locale's collation. */
internal fun sortedLiveFilterChoices(
    choices: List<LiveFilterChoice>,
    locale: Locale,
): List<LiveFilterChoice> {
    val collator = Collator.getInstance(locale)
    return choices.sortedWith(
        compareBy<LiveFilterChoice> { it.id == UNKNOWN_FACET }
            .thenComparator { a, b -> collator.compare(a.label, b.label) },
    )
}
