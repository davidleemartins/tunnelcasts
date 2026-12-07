package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.db.PodcastBadgeStats

/** The two badges the Pocket Casts app offers, plus none. */
enum class BadgeMode(val label: String) {
    OFF("OFF"),
    UNFINISHED("UNFINISHED"),
    LATEST("LATEST"),
}

sealed interface PodcastBadge {
    data class Count(val label: String) : PodcastBadge
    data object Dot : PodcastBadge
}

fun podcastBadge(mode: BadgeMode, stats: PodcastBadgeStats): PodcastBadge? = when (mode) {
    BadgeMode.OFF -> null
    BadgeMode.UNFINISHED -> when {
        stats.unfinished <= 0 -> null
        stats.unfinished > 99 -> PodcastBadge.Count("99+")
        else -> PodcastBadge.Count(stats.unfinished.toString())
    }
    BadgeMode.LATEST -> PodcastBadge.Dot.takeIf { stats.latestUnplayed }
}
