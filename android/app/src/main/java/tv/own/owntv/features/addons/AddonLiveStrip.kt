package tv.own.owntv.features.addons

/**
 * The Live TV top strip's view of the same persisted per-profile add-on filters the Add-ons
 * settings dialog manages. A chip is one direct browse choice, so it replaces that facet's whole
 * set — choosing the "News" group chip means "show News now", exactly like picking the single
 * topic chip on a provider profile; the All reset clears the facet. Each helper touches only its
 * own facet: the settings dialog's other selections stay exactly as they were.
 */
internal fun AddonLiveFilters.withStripGroups(groups: String?): AddonLiveFilters =
    copy(groups = groups?.let(::setOf) ?: emptySet())

/** The country pill's single choice over the persisted country facet; null is the All reset. */
internal fun AddonLiveFilters.withStripCountries(countries: String?): AddonLiveFilters =
    copy(countries = countries?.let(::setOf) ?: emptySet())

/** A quick language choice leaves country and the other filters alone. */
internal fun AddonLiveFilters.withStripLanguages(language: String?): AddonLiveFilters =
    copy(languages = language?.let(::setOf) ?: emptySet())

/**
 * The chip the strip shows as chosen: only when exactly that one value is set. A multi-selection
 * made in the settings dialog picks no chip (and un-presses All topics) instead of lying about
 * which one is active.
 */
internal fun Set<String>.stripChoice(): String? = singleOrNull()
