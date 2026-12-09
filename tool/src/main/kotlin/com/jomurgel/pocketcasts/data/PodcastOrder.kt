package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.PodcastEntity

enum class PodcastSort(
    val label: String,
    /** Direction a field starts in when it's picked. */
    val defaultDescending: Boolean,
) {
    NAME("NAME", defaultDescending = false),
    RELEASED("RELEASED", defaultDescending = true),
    ADDED("ADDED", defaultDescending = true),
}

data class PodcastOrder(
    val sort: PodcastSort = PodcastSort.NAME,
    val descending: Boolean = sort.defaultDescending,
) {
    /** The next field, starting in that field's natural direction. */
    fun nextSort(): PodcastOrder {
        val fields = PodcastSort.entries
        val next = fields[(fields.indexOf(sort) + 1) % fields.size]
        return PodcastOrder(next, next.defaultDescending)
    }

    fun toggled(): PodcastOrder = copy(descending = !descending)

    /** Field and direction, shown as two separate tap targets on Home. */
    fun labels(): Pair<String, String> = sort.label to when (sort) {
        PodcastSort.NAME -> if (descending) "Z-A" else "A-Z"
        PodcastSort.RELEASED, PodcastSort.ADDED -> if (descending) "NEWEST" else "OLDEST"
    }
}

/**
 * Home's podcast order. Unknown dates always sort last, whichever way the list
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
