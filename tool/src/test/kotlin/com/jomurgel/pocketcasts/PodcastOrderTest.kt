package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.PodcastOrder
import com.jomurgel.pocketcasts.data.PodcastSort
import com.jomurgel.pocketcasts.data.db.PodcastEntity
import com.jomurgel.pocketcasts.data.sortPodcasts
import kotlin.test.Test
import kotlin.test.assertEquals

private fun podcast(
    uuid: String,
    title: String,
    latestEpisodeAt: Long? = null,
    dateAdded: Long? = null,
) = PodcastEntity(uuid = uuid, title = title, latestEpisodeAt = latestEpisodeAt, dateAdded = dateAdded, updatedAt = 0)

private fun List<PodcastEntity>.titles() = map { it.title }

class PodcastOrderTest {

    private val shows = listOf(
        podcast("a", "the Daily", latestEpisodeAt = 300, dateAdded = 10),
        podcast("b", "Hard Fork", latestEpisodeAt = 100, dateAdded = 30),
        podcast("c", "decoder", latestEpisodeAt = null, dateAdded = null),
        podcast("d", "Accidental Tech Podcast", latestEpisodeAt = 200, dateAdded = 20),
    )

    @Test
    fun `name sorts case-insensitively and ignores a leading The`() {
        assertEquals(
            listOf("Accidental Tech Podcast", "the Daily", "decoder", "Hard Fork"),
            sortPodcasts(shows, PodcastOrder(PodcastSort.NAME, descending = false)).titles(),
        )
        assertEquals(
            listOf("Hard Fork", "decoder", "the Daily", "Accidental Tech Podcast"),
            sortPodcasts(shows, PodcastOrder(PodcastSort.NAME, descending = true)).titles(),
        )
    }

    @Test
    fun `release date sorts both ways with unknown dates last`() {
        assertEquals(
            listOf("the Daily", "Accidental Tech Podcast", "Hard Fork", "decoder"),
            sortPodcasts(shows, PodcastOrder(PodcastSort.RELEASED, descending = true)).titles(),
        )
        assertEquals(
            listOf("Hard Fork", "Accidental Tech Podcast", "the Daily", "decoder"),
            sortPodcasts(shows, PodcastOrder(PodcastSort.RELEASED, descending = false)).titles(),
        )
    }

    @Test
    fun `date added sorts both ways with unknown dates last`() {
        assertEquals(
            listOf("Hard Fork", "Accidental Tech Podcast", "the Daily", "decoder"),
            sortPodcasts(shows, PodcastOrder(PodcastSort.ADDED, descending = true)).titles(),
        )
        assertEquals(
            listOf("the Daily", "Accidental Tech Podcast", "Hard Fork", "decoder"),
            sortPodcasts(shows, PodcastOrder(PodcastSort.ADDED, descending = false)).titles(),
        )
    }

    @Test
    fun `ties fall back to name, then uuid`() {
        val tied = listOf(
            podcast("z", "Same", latestEpisodeAt = 5),
            podcast("y", "Beta", latestEpisodeAt = 5),
            podcast("x", "Same", latestEpisodeAt = 5),
        )
        assertEquals(
            listOf("y", "x", "z"),
            sortPodcasts(tied, PodcastOrder(PodcastSort.RELEASED, descending = true)).map { it.uuid },
        )
        assertEquals(
            listOf("y", "x", "z"),
            sortPodcasts(tied, PodcastOrder(PodcastSort.NAME, descending = false)).map { it.uuid },
        )
    }
}
