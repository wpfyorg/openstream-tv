package tv.own.owntv.features.addons

import androidx.annotation.StringRes
import java.util.Locale
import tv.own.owntv.R

/** Public topic vocabulary. A catalogue/connector name is never itself a browse topic. */
internal enum class AddonLiveTopic(@param:StringRes val label: Int) {
    ENTERTAINMENT(R.string.ost_live_topic_entertainment),
    NEWS(R.string.ost_live_topic_news),
    INFOTAINMENT(R.string.ost_live_topic_infotainment),
    MUSIC(R.string.ost_live_topic_music),
    DEVOTIONAL(R.string.ost_live_topic_devotional),
    EDUCATIONAL(R.string.ost_live_topic_educational),
    LIFESTYLE(R.string.ost_live_topic_lifestyle),
    MOVIES(R.string.ost_live_topic_movies),
    SPORTS(R.string.ost_live_topic_sports),
    BUSINESS(R.string.ost_live_topic_business),
    KIDS(R.string.ost_live_topic_kids),
    SHOPPING(R.string.ost_live_topic_shopping),
    UNCLASSIFIED(R.string.ost_addon_unclassified);

    companion object {
        private val spaces = Regex("[\\p{Z}\\s]+")

        /**
         * The portable codes the public pack publishes. They are the canonical
         * browse vocabulary; "general" is deliberately absent and maps to
         * Entertainment in the generator. Unknown codes reject the pack rather
         * than silently becoming Unclassified, so a schema mistake is visible.
         */
        private val codes = mapOf(
            "entertainment" to ENTERTAINMENT,
            "news" to NEWS,
            "infotainment" to INFOTAINMENT,
            "music" to MUSIC,
            "devotional" to DEVOTIONAL,
            "educational" to EDUCATIONAL,
            "lifestyle" to LIFESTYLE,
            "movies" to MOVIES,
            "sports" to SPORTS,
            "business" to BUSINESS,
            "kids" to KIDS,
            "shopping" to SHOPPING,
        )

        /** Catalogue labels are only a fallback for rows the public index does not know. */
        private val advertised = mapOf(
            "general" to ENTERTAINMENT,
            "entertainment" to ENTERTAINMENT, "general entertainment" to ENTERTAINMENT,
            "news" to NEWS,
            "infotainment" to INFOTAINMENT, "documentary" to INFOTAINMENT,
            "documentaries" to INFOTAINMENT, "documentary & science" to INFOTAINMENT,
            "music" to MUSIC,
            "devotional" to DEVOTIONAL, "religious" to DEVOTIONAL, "religion" to DEVOTIONAL,
            "education" to EDUCATIONAL, "educational" to EDUCATIONAL,
            "lifestyle" to LIFESTYLE,
            "movie" to MOVIES, "movies" to MOVIES, "movies & series" to MOVIES, "cinema" to MOVIES,
            "sport" to SPORTS, "sports" to SPORTS,
            "business" to BUSINESS, "business news" to BUSINESS,
            "kids" to KIDS, "children" to KIDS, "animation" to KIDS,
            "shopping" to SHOPPING,
        )

        /**
         * Exact reviewed seed channels from before the public pack carried
         * categories. Schema 2 rows carry their own canonical topics, and a
         * reviewed edition without a public category stays Unclassified.
         */
        private val reviewed = mapOf(
            "NDTV24x7.in" to NEWS, "NDTVMarathi.in" to NEWS, "News18TamilNadu.in" to NEWS,
            "France24.fr" to NEWS,
            "Asianet.in" to ENTERTAINMENT, "ColorsKannada.in" to ENTERTAINMENT,
            "SonyEntertainmentTelevision.in" to ENTERTAINMENT, "SonySAB.in" to ENTERTAINMENT,
            "StarPlus.in" to ENTERTAINMENT, "SunTV.in" to ENTERTAINMENT,
            "ZeeKannada.in" to ENTERTAINMENT, "ZeeTamil.in" to ENTERTAINMENT,
            "AsianetMovies.in" to MOVIES,
        )

        fun fromCode(code: String): AddonLiveTopic? = codes[code]

        /**
         * Apply only a reviewed public feed's canonical topics or an exact,
         * recognized catalogue label.
         *
         * A public broadcaster edition never classifies an event row: events are
         * temporary feeds whose identity is not the broadcaster's channel, so
         * they remain visible as Unclassified instead of borrowing another row's
         * guide, artwork or topic. A verified channel with no public category is
         * also Unclassified — the app does not guess a genre from its name.
         */
        fun classify(
            metadata: AddonFeedMetadata?,
            catalogueGroups: Set<String>,
            conflicted: Boolean,
            kind: AddonChannelKind = AddonChannelKind.TV,
        ): Set<AddonLiveTopic> {
            if (conflicted || kind == AddonChannelKind.EVENT) return emptySet()
            if (metadata != null) {
                if (metadata.categories.isNotEmpty()) return metadata.categories
                return reviewed[metadata.channel]?.let(::setOf).orEmpty()
            }
            return catalogueGroups.mapNotNullTo(linkedSetOf()) { group ->
                advertised[spaces.replace(group.trim(), " ").lowercase(Locale.ROOT)]
            }
        }
    }
}
