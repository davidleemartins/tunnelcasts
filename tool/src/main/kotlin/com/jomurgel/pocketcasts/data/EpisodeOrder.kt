package com.jomurgel.pocketcasts.data

/** Pocket Casts' six per-show episode orders, in its menu order. */
enum class EpisodeSort(val label: String, val shortLabel: String) {
    NAME_ASC("NAME A-Z", "A-Z"),
    NAME_DESC("NAME Z-A", "Z-A"),
    RELEASED_ASC("OLDEST FIRST", "OLDEST"),
    RELEASED_DESC("NEWEST FIRST", "NEWEST"),
    DURATION_DESC("LONGEST FIRST", "LONGEST"),
    DURATION_ASC("SHORTEST FIRST", "SHORTEST"),
    ;

    fun next(): EpisodeSort = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = RELEASED_DESC
    }
}

/** Which of a show's episodes are listed, by play state. */
enum class EpisodeFilter(val label: String) {
    ALL("ALL"),
    UNPLAYED("UNPLAYED"),
    IN_PROGRESS("IN PROGRESS"),
    ;

    fun next(): EpisodeFilter = entries[(ordinal + 1) % entries.size]
}

/** How one show's episode list is laid out on this phone. */
data class EpisodeView(
    val sort: EpisodeSort = EpisodeSort.DEFAULT,
    val showArchived: Boolean = false,
    val filter: EpisodeFilter = EpisodeFilter.ALL,
)
