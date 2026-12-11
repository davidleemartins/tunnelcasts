package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.playback.SleepChoice
import com.jomurgel.pocketcasts.playback.SleepTimer
import com.jomurgel.pocketcasts.ui.formatClock
import com.jomurgel.pocketcasts.ui.upNextMeta
import com.jomurgel.pocketcasts.ui.upNextUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun episode(
    uuid: String,
    durationSec: Long = 52 * 60,
    positionSec: Long = 0,
    status: Int = PlayStatus.UNPLAYED,
    downloaded: Boolean = false,
) = EpisodeEntity(
    uuid = uuid, podcastUuid = "p-$uuid", title = uuid, publishedAt = 0, durationSec = durationSec,
    audioUrl = "https://x/$uuid.mp3", positionSec = positionSec, playStatus = status,
    downloadState = if (downloaded) DownloadState.DONE else DownloadState.NONE,
    filePath = if (downloaded) "/files/$uuid.mp3" else null,
)

private fun queued(uuid: String) = QueueItem(uuid, "p-$uuid", "Episode $uuid", "https://x/$uuid.mp3")

class PlayerPiecesTest {

    @Test
    fun `sleep choices make the right timers and recognise them`() {
        val fifteen = SleepChoice.FIFTEEN.timer(nowMs = 1_000)
        assertEquals(SleepTimer.Timed(15, 1_000 + 15 * 60_000), fifteen)
        assertTrue(SleepChoice.FIFTEEN.matches(fifteen))
        assertFalse(SleepChoice.THIRTY.matches(fifteen))
        assertEquals(SleepTimer.EndOfEpisode, SleepChoice.END_OF_EPISODE.timer(0))
        assertEquals(SleepTimer.Off, SleepChoice.OFF.timer(0))
        assertTrue(SleepChoice.OFF.matches(SleepTimer.Off))
    }

    @Test
    fun `up next rows say the show, the length or what's left, and whether it's downloaded`() {
        assertEquals("Never Seen It · 52m", upNextMeta("Never Seen It", episode("a")))
        assertEquals(
            "Glass Cannon · 43m left",
            upNextMeta("Glass Cannon", episode("b", durationSec = 3600, positionSec = 17 * 60, status = PlayStatus.IN_PROGRESS)),
        )
        assertEquals("Glass Cannon · 1h 25m · Downloaded", upNextMeta("Glass Cannon", episode("c", durationSec = 85 * 60, downloaded = true)))
        assertEquals("Somewhere Else", upNextMeta("Somewhere Else", null))
    }

    @Test
    fun `up next splits the episode playing from what follows`() {
        val episodes = listOf(
            episode("now", durationSec = 4320, positionSec = 1296, status = PlayStatus.IN_PROGRESS),
            episode("one", durationSec = 3120),
            episode("two", durationSec = 4320, positionSec = 1200, status = PlayStatus.IN_PROGRESS),
        ).associateBy { it.uuid }
        val ui = upNextUi(listOf(queued("now"), queued("one"), queued("two"), queued("elsewhere")), episodes, emptyMap())

        assertEquals("now", ui.nowPlaying?.item?.episodeUuid)
        assertEquals(0.3f, ui.nowPlayingProgress, 0.001f)
        assertEquals(listOf("one", "two", "elsewhere"), ui.upcoming.map { it.item.episodeUuid })
        assertEquals("1H 44M LEFT", ui.timeLeft)
    }

    @Test
    fun `an empty up next has nothing playing`() {
        val ui = upNextUi(emptyList(), emptyMap(), emptyMap())
        assertEquals(null, ui.nowPlaying)
        assertEquals(emptyList(), ui.upcoming)
    }

    @Test
    fun `the clock drops hours when there are none`() {
        assertEquals("21:36", formatClock(21 * 60_000L + 36_000))
        assertEquals("1:02:03", formatClock(3_723_000))
        assertEquals("0:00", formatClock(-5))
    }
}
