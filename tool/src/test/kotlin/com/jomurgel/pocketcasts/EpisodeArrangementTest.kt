package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.EpisodeFilter
import com.jomurgel.pocketcasts.data.EpisodeSort
import com.jomurgel.pocketcasts.data.EpisodeView
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.ui.arrangeEpisodes
import kotlin.test.Test
import kotlin.test.assertEquals

private fun episode(
    uuid: String,
    title: String,
    publishedAt: Long,
    durationSec: Long,
    archived: Boolean = false,
    status: Int = PlayStatus.UNPLAYED,
) = EpisodeEntity(
    uuid = uuid, podcastUuid = "p1", title = title, publishedAt = publishedAt, durationSec = durationSec,
    audioUrl = "https://x/$uuid.mp3", isArchived = archived, playStatus = status,
)

class EpisodeArrangementTest {

    private val episodes = listOf(
        episode("a", "beta", publishedAt = 300, durationSec = 1800),
        episode("b", "Alpha", publishedAt = 100, durationSec = 3600),
        episode("c", "gamma", publishedAt = 200, durationSec = 0), // duration unknown
        episode("d", "Delta", publishedAt = 400, durationSec = 600, archived = true),
    )

    private fun arranged(sort: EpisodeSort, showArchived: Boolean = false, filter: EpisodeFilter = EpisodeFilter.ALL) =
        arrangeEpisodes(episodes, EpisodeView(sort, showArchived, filter)).map { it.uuid }

    @Test
    fun `release date both ways`() {
        assertEquals(listOf("a", "c", "b"), arranged(EpisodeSort.RELEASED_DESC))
        assertEquals(listOf("b", "c", "a"), arranged(EpisodeSort.RELEASED_ASC))
    }

    @Test
    fun `name both ways, ignoring case`() {
        assertEquals(listOf("b", "a", "c"), arranged(EpisodeSort.NAME_ASC))
        assertEquals(listOf("c", "a", "b"), arranged(EpisodeSort.NAME_DESC))
    }

    @Test
    fun `duration both ways with unknown durations last`() {
        assertEquals(listOf("b", "a", "c"), arranged(EpisodeSort.DURATION_DESC))
        assertEquals(listOf("a", "b", "c"), arranged(EpisodeSort.DURATION_ASC))
    }

    @Test
    fun `ties break by release date, newest first`() {
        val tied = listOf(
            episode("old", "Same", publishedAt = 1, durationSec = 60),
            episode("new", "Same", publishedAt = 2, durationSec = 60),
        )
        EpisodeSort.entries.filter { it != EpisodeSort.RELEASED_ASC }.forEach { sort ->
            assertEquals(listOf("new", "old"), arrangeEpisodes(tied, EpisodeView(sort, showArchived = false, filter = EpisodeFilter.ALL)).map { it.uuid }, "$sort")
        }
    }

    @Test
    fun `shown archived episodes sort in place with the rest`() {
        assertEquals(listOf("d", "a", "c", "b"), arranged(EpisodeSort.RELEASED_DESC, showArchived = true))
        assertEquals(listOf("b", "a", "d", "c"), arranged(EpisodeSort.NAME_ASC, showArchived = true))
    }

    @Test
    fun `the play-state filter applies under any sort`() {
        val withStates = listOf(
            episode("u", "u", publishedAt = 1, durationSec = 10),
            episode("p", "p", publishedAt = 2, durationSec = 30, status = PlayStatus.IN_PROGRESS),
            episode("q", "q", publishedAt = 3, durationSec = 20, status = PlayStatus.IN_PROGRESS),
        )
        assertEquals(
            listOf("p", "q"),
            arrangeEpisodes(withStates, EpisodeView(EpisodeSort.DURATION_DESC, showArchived = false, filter = EpisodeFilter.IN_PROGRESS)).map { it.uuid },
        )
    }

    @Test
    fun `sort cycles in the Pocket Casts menu order, starting from newest first`() {
        assertEquals(EpisodeSort.RELEASED_DESC, EpisodeSort.DEFAULT)
        val seen = generateSequence(EpisodeSort.DEFAULT) { it.next() }.take(7).map { it.label }.toList()
        assertEquals(
            listOf("NEWEST FIRST", "LONGEST FIRST", "SHORTEST FIRST", "NAME A-Z", "NAME Z-A", "OLDEST FIRST", "NEWEST FIRST"),
            seen,
        )
    }
}
