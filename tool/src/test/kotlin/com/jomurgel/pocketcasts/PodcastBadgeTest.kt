package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.PodcastBadge
import com.jomurgel.pocketcasts.data.db.PodcastBadgeStats
import com.jomurgel.pocketcasts.data.podcastBadge
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private fun stats(unfinished: Int = 0, latestUnplayed: Boolean = false) =
    PodcastBadgeStats(podcastUuid = "p1", unfinished = unfinished, latestUnplayed = latestUnplayed)

class PodcastBadgeTest {

    @Test
    fun `off never shows a badge`() {
        assertNull(podcastBadge(BadgeMode.OFF, stats(unfinished = 12, latestUnplayed = true)))
    }

    @Test
    fun `unfinished shows the count, capped at 99+`() {
        assertEquals(PodcastBadge.Count("7"), podcastBadge(BadgeMode.UNFINISHED, stats(unfinished = 7)))
        assertEquals(PodcastBadge.Count("99"), podcastBadge(BadgeMode.UNFINISHED, stats(unfinished = 99)))
        assertEquals(PodcastBadge.Count("99+"), podcastBadge(BadgeMode.UNFINISHED, stats(unfinished = 100)))
        assertNull(podcastBadge(BadgeMode.UNFINISHED, stats(unfinished = 0, latestUnplayed = true)))
    }

    @Test
    fun `latest shows a dot only when the newest episode is unplayed`() {
        assertEquals(PodcastBadge.Dot, podcastBadge(BadgeMode.LATEST, stats(latestUnplayed = true)))
        assertNull(podcastBadge(BadgeMode.LATEST, stats(unfinished = 40, latestUnplayed = false)))
    }
}
