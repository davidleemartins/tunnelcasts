package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.EpisodeFilter
import com.jomurgel.pocketcasts.data.EpisodeSort
import com.jomurgel.pocketcasts.data.EpisodeView
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.ui.episodeHeaderMeta
import com.jomurgel.pocketcasts.ui.episodeMetaLine
import com.jomurgel.pocketcasts.ui.isNewEpisode
import com.jomurgel.pocketcasts.ui.showByline
import com.jomurgel.pocketcasts.ui.showCountsLine
import com.jomurgel.pocketcasts.ui.showFilterLine
import com.jomurgel.pocketcasts.ui.unfinishedEpisodes
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// This year's, so the dates read without a year whenever the tests run.
private val NOV_28 = LocalDate.of(LocalDate.now().year, 11, 28).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
private const val DAY = 24 * 60 * 60 * 1000L

private fun episode(
    uuid: String = "e1",
    status: Int = PlayStatus.UNPLAYED,
    archived: Boolean = false,
    publishedAt: Long = NOV_28,
    durationSec: Long = 37 * 60,
    download: Int = DownloadState.NONE,
    progress: Int = 0,
) = EpisodeEntity(
    uuid = uuid, podcastUuid = "p1", title = uuid, publishedAt = publishedAt, durationSec = durationSec,
    audioUrl = "https://x/$uuid.mp3", playStatus = status, isArchived = archived,
    downloadState = download, downloadProgress = progress,
)

class ShowScreenTest {

    @Test
    fun `the filter line names what's listed and how`() {
        assertEquals("ALL · NEWEST FIRST", showFilterLine(EpisodeView()))
        assertEquals(
            "UNPLAYED · OLDEST FIRST · WITH ARCHIVED",
            showFilterLine(EpisodeView(EpisodeSort.RELEASED_ASC, showArchived = true, filter = EpisodeFilter.UNPLAYED)),
        )
    }

    @Test
    fun `the counts line leaves archived episodes out of unplayed`() {
        val episodes = listOf(
            episode("a"),
            episode("b", archived = true),
            episode("c", status = PlayStatus.COMPLETE),
            episode("d", status = PlayStatus.IN_PROGRESS),
        )
        assertEquals("4 episodes · 1 unplayed", showCountsLine(episodes))
        assertEquals("1 episode", showCountsLine(listOf(episode(status = PlayStatus.COMPLETE))))
    }

    @Test
    fun `new is unstarted, unarchived and recent`() {
        val now = NOV_28 + 3 * DAY
        assertTrue(isNewEpisode(episode(), now))
        assertFalse(isNewEpisode(episode(status = PlayStatus.IN_PROGRESS), now))
        assertFalse(isNewEpisode(episode(archived = true), now))
        assertFalse(isNewEpisode(episode(), NOV_28 + 15 * DAY))
    }

    @Test
    fun `row meta shows date, length and a download under way`() {
        assertEquals("Nov 28 · 37m", episodeMetaLine(episode()))
        assertEquals("Nov 28 · 37m · 40%", episodeMetaLine(episode(download = DownloadState.DOWNLOADING, progress = 40)))
        assertEquals("Nov 28", episodeMetaLine(episode(durationSec = 0)))
    }

    @Test
    fun `the episode header says whether it's downloaded`() {
        assertEquals("Nov 28 · 37m · Downloaded", episodeHeaderMeta(episode(download = DownloadState.DONE)))
        assertEquals("Nov 28 · 37m", episodeHeaderMeta(episode()))
        assertEquals("Nov 28 · 37m · Download failed", episodeHeaderMeta(episode(download = DownloadState.FAILED)))
    }

    @Test
    fun `mark all played takes everything not already finished`() {
        val episodes = listOf(
            episode("a"),
            episode("b", status = PlayStatus.IN_PROGRESS),
            episode("c", status = PlayStatus.COMPLETE),
            episode("d", archived = true),
        )
        assertEquals(listOf("a", "b", "d"), unfinishedEpisodes(episodes).map { it.uuid })
    }

    @Test
    fun `the byline drops an author that only repeats the show's name`() {
        assertEquals(null, showByline("Girls Who Don’t DnD", "Girls Who Don‘t DnD"))
        assertEquals(null, showByline("  ", "Humans"))
        assertEquals("Hank Green", showByline("Hank Green", "Humans"))
    }
}
