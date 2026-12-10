package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.PodcastEntity

/** Listed in the order the Sort and view menu shows them. Each runs in its natural direction. */
enum class PodcastSort(
    val label: String,
    val defaultDescending: Boolean,
) {
    RELEASED("Latest episode", defaultDescending = true),
    NAME("Name A–Z", defaultDescending = false),
    ADDED("Date added", defaultDescending = true),
}

data class PodcastOrder(
    val sort: PodcastSort = PodcastSort.NAME,
    val descending: Boolean = sort.defaultDescending,
)

/**
 * The Podcasts screen's order. Unknown dates always sort last, whichever way the list
 * runs, and ties fall back to name and then uuid so the list never shuffles
 * between refreshes.
 */
fun sortPodcasts(podcasts: List<PodcastEntity>, order: PodcastOrder): List<PodcastEntity> {
    val byName = compareBy(String.CASE_INSENSITIVE_ORDER) { podcast: PodcastEntity -> sortableTitle(podcast.title) }
    val primary = when (order.sort) {
        PodcastSort.NAME -> if (order.descending) byName.reversed() else byName
        PodcastSort.RELEASED -> byDate(order.descending) { it.latestEpisodeAt }
        PodcastSort.ADDED -> byDate(order.descending) { it.dateAdded }
    }
    return podcasts.sortedWith(primary.then(byName).thenBy { it.uuid })
}

private fun byDate(descending: Boolean, date: (PodcastEntity) -> Long?): Comparator<PodcastEntity> =
    compareBy(nullsLast(if (descending) reverseOrder() else naturalOrder()), date)

// Pocket Casts files "The Daily" under D.
private fun sortableTitle(title: String): String =
    if (title.startsWith("the ", ignoreCase = true)) title.substring(4) else title

/** How the Podcasts screen lays shows out. The grids need covers, so they only apply with artwork on. */
enum class PodcastsView(val label: String) {
    LIST("List"),
    SMALL_GRID("Small grid"),
    LARGE_GRID("Large grid"),
}
