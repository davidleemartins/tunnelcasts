package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.PodcastSort
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.db.PodcastBadgeStats
import com.jomurgel.pocketcasts.ui.IndexValue
import com.jomurgel.pocketcasts.ui.downloadLine
import com.jomurgel.pocketcasts.ui.downloadsSummary
import com.jomurgel.pocketcasts.ui.downloadsValue
import com.jomurgel.pocketcasts.ui.formatSpeed
import com.jomurgel.pocketcasts.ui.inProgressSummary
import com.jomurgel.pocketcasts.ui.knownDuration
import com.jomurgel.pocketcasts.ui.podcastsSummary
import com.jomurgel.pocketcasts.ui.podcastsValue
import com.jomurgel.pocketcasts.ui.shortDate
import com.jomurgel.pocketcasts.ui.starredLine
import com.jomurgel.pocketcasts.ui.starredSummary
import com.jomurgel.pocketcasts.ui.syncedLabel
import com.jomurgel.pocketcasts.ui.timeLeftSec
import com.jomurgel.pocketcasts.ui.upNextTimeLeftSec
import com.jomurgel.pocketcasts.ui.upNextValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private fun episode(uuid: String, durationSec: Long, positionSec: Long = 0, status: Int = PlayStatus.UNPLAYED) =
    EpisodeEntity(
        uuid = uuid,
        podcastUuid = "p1",
        title = uuid,
        publishedAt = 0,
        durationSec = durationSec,
        audioUrl = "https://example.com/$uuid.mp3",
        positionSec = positionSec,
        playStatus = status,
    )

private fun queued(uuid: String) = QueueItem(uuid, "p1", uuid, "https://example.com/$uuid.mp3")

private fun stats(uuid: String, unfinished: Int = 0, latestUnplayed: Boolean = false) =
    PodcastBadgeStats(podcastUuid = uuid, unfinished = unfinished, latestUnplayed = latestUnplayed)

class IndexLabelsTest {

    @Test
    fun `time left is the length less the position, never below zero`() {
        assertEquals(3000, timeLeftSec(episode("a", durationSec = 3600, positionSec = 600)))
        assertEquals(3600, timeLeftSec(episode("a", durationSec = 3600)))
        // A feed that under-reports its length mustn't make the total go backwards.
        assertEquals(0, timeLeftSec(episode("a", durationSec = 600, positionSec = 900)))
    }

    @Test
    fun `up next counts only what comes after the episode playing`() {
        val episodes = listOf(
            episode("now", durationSec = 7200, positionSec = 60),
            episode("next", durationSec = 3120),
            episode("later", durationSec = 4500, positionSec = 1920),
        ).associateBy { it.uuid }
        val queue = listOf(queued("now"), queued("next"), queued("later"))

        assertEquals(3120L + 2580L, upNextTimeLeftSec(queue, episodes))
        assertEquals(IndexValue("2 · 1H 35M"), upNextValue(queue, episodes))
    }

    @Test
    fun `an episode queued elsewhere and not stored here adds to the count but not the time`() {
        val episodes = mapOf("next" to episode("next", durationSec = 3000))
        val queue = listOf(queued("now"), queued("next"), queued("unknown"))

        assertEquals(3000, upNextTimeLeftSec(queue, episodes))
        assertEquals(IndexValue("2 · 50M"), upNextValue(queue, episodes))
    }

    @Test
    fun `an empty up next, or only the episode playing, reads as zero`() {
        assertEquals(IndexValue("0"), upNextValue(emptyList(), emptyMap()))
        assertEquals(IndexValue("0"), upNextValue(listOf(queued("now")), emptyMap()))
    }

    @Test
    fun `podcasts shows how many shows have something new when the badge is on latest`() {
        val all = listOf(
            stats("a", latestUnplayed = true),
            stats("b", latestUnplayed = false),
            stats("c", latestUnplayed = true),
        )
        assertEquals(IndexValue("2 NEW", highlighted = true), podcastsValue(BadgeMode.LATEST, showCount = 3, stats = all))
    }

    @Test
    fun `podcasts adds up the unfinished counts when the badge counts them`() {
        val all = listOf(stats("a", unfinished = 3), stats("b"), stats("c", unfinished = 7))
        assertEquals(
            IndexValue("10 UNFINISHED", highlighted = true),
            podcastsValue(BadgeMode.UNFINISHED, showCount = 3, stats = all),
        )
    }

    @Test
    fun `podcasts falls back to the number of shows when there's nothing to flag`() {
        val all = listOf(stats("a", unfinished = 3, latestUnplayed = true))
        assertEquals(IndexValue("115"), podcastsValue(BadgeMode.OFF, showCount = 115, stats = all))
        assertEquals(IndexValue("115"), podcastsValue(BadgeMode.LATEST, showCount = 115, stats = listOf(stats("a"))))
    }

    @Test
    fun `downloads shows the size on disk`() {
        assertEquals(IndexValue("46 MB"), downloadsValue(46_200_000))
        assertEquals(IndexValue("1.2 GB"), downloadsValue(1_240_000_000))
        assertEquals(IndexValue("0"), downloadsValue(0))
    }

    @Test
    fun `the list summaries count episodes and add up what's left`() {
        val inProgress = listOf(
            episode("a", durationSec = 3780, positionSec = 1200, status = PlayStatus.IN_PROGRESS),
            episode("b", durationSec = 4320, positionSec = 1320, status = PlayStatus.IN_PROGRESS),
            episode("c", durationSec = 3120, positionSec = 2400, status = PlayStatus.IN_PROGRESS),
        )
        assertEquals("3 EPISODES · 1H 45M LEFT", inProgressSummary(inProgress))
        assertEquals("1 EPISODE · 12M LEFT", inProgressSummary(inProgress.takeLast(1)))
        assertEquals("NO EPISODES", inProgressSummary(emptyList()))

        assertEquals("12 EPISODES", starredSummary(12))
        assertEquals("3 EPISODES · 46 MB", downloadsSummary(3, 46_200_000))
        assertEquals("NO EPISODES", downloadsSummary(0, 0))
    }

    @Test
    fun `the podcasts summary names the order and counts the shows`() {
        assertEquals("LATEST EPISODE · 8 SHOWS", podcastsSummary(PodcastSort.RELEASED, 8))
        assertEquals("NAME A–Z · 1 SHOW", podcastsSummary(PodcastSort.NAME, 1))
        assertEquals("DATE ADDED · 115 SHOWS", podcastsSummary(PodcastSort.ADDED, 115))
    }

    @Test
    fun `the synced line rounds down to minutes, then hours`() {
        val now = 10_000_000_000L
        assertNull(syncedLabel(null, now))
        assertEquals("Synced just now", syncedLabel(now - 59_000, now))
        assertEquals("Synced 2 min ago", syncedLabel(now - 150_000, now))
        assertEquals("Synced 3 hr ago", syncedLabel(now - 3 * 3_600_000 - 1_000, now))
    }

    @Test
    fun `speeds drop a trailing zero`() {
        assertEquals("1×", formatSpeed(1.0f))
        assertEquals("1.2×", formatSpeed(1.2f))
    }

    @Test
    fun `dates carry the year only when it isn't this year`() {
        val utc = java.time.ZoneOffset.UTC
        fun at(y: Int, m: Int, d: Int) = java.time.LocalDate.of(y, m, d).atStartOfDay(utc).toInstant().toEpochMilli()
        val now = at(2026, 12, 10)
        assertEquals("Dec 8", shortDate(at(2026, 12, 8), now, utc))
        assertEquals("Dec 8, 2019", shortDate(at(2019, 12, 8), now, utc))
        assertEquals("Jan 3, 2027", shortDate(at(2027, 1, 3), now, utc))
    }

    @Test
    fun `an unknown length is left out rather than shown as 0s`() {
        val unknown = episode("e1", durationSec = 0)
        assertEquals(null, knownDuration(0))
        assertEquals(shortDate(unknown.publishedAt), starredLine(unknown))
        assertEquals("62 MB", downloadLine(unknown, 62_000_000))
        assertEquals("1h 5m · 62 MB", downloadLine(episode("e2", durationSec = 3_900), 62_000_000))
        assertEquals(IndexValue("2"), upNextValue(listOf(queued("now"), queued("a"), queued("b")), emptyMap()))
    }
}
