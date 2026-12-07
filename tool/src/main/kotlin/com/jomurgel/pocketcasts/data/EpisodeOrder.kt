package com.jomurgel.pocketcasts.data

/** Pocket Casts' six per-show episode orders, in its menu order. */
enum class EpisodeSort(val label: String) {
    NAME_ASC("NAME A-Z"),
    NAME_DESC("NAME Z-A"),
    RELEASED_ASC("OLDEST FIRST"),
    RELEASED_DESC("NEWEST FIRST"),
    DURATION_DESC("LONGEST FIRST"),
    DURATION_ASC("SHORTEST FIRST"),
    ;

    fun next(): EpisodeSort = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = RELEASED_DESC
    }
}

/** How one show's episode list is laid out on this phone. */
data class EpisodeView(
    val sort: EpisodeSort = EpisodeSort.DEFAULT,
    val showArchived: Boolean = false,
)
