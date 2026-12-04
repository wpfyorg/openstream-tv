package tv.own.owntv.features.catalog

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import tv.own.owntv.R

/**
 * The localized label for one canonical catalog category.
 *
 * JioTV, JioTV+ and Fastway all normalize their provider category ids to the same taxonomy names,
 * so those names are translated here once. A category the taxonomy does not know keeps the
 * provider-supplied text verbatim, and a null category has no label at all.
 */
@Composable
internal fun catalogCategoryLabel(category: String?): String {
    if (category == null) return ""
    return when (category.trim()) {
        "Entertainment" -> stringResource(R.string.catalog_category_entertainment)
        "Movies" -> stringResource(R.string.catalog_category_movies)
        "Kids" -> stringResource(R.string.catalog_category_kids)
        "Sports" -> stringResource(R.string.catalog_category_sports)
        "Lifestyle" -> stringResource(R.string.catalog_category_lifestyle)
        "Infotainment" -> stringResource(R.string.catalog_category_infotainment)
        "News" -> stringResource(R.string.catalog_category_news)
        "Music" -> stringResource(R.string.catalog_category_music)
        "Devotional" -> stringResource(R.string.catalog_category_devotional)
        "Business" -> stringResource(R.string.catalog_category_business)
        "Educational" -> stringResource(R.string.catalog_category_educational)
        "Shopping" -> stringResource(R.string.catalog_category_shopping)
        "JioDarshan" -> stringResource(R.string.catalog_category_jiodarshan)
        "Regional" -> stringResource(R.string.catalog_category_regional)
        else -> category
    }
}
