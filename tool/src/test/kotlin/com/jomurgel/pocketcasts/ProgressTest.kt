package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.ProgressRepository
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PendingProgressDao
import com.jomurgel.pocketcasts.data.db.PendingProgressEntity
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.progressStatus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FakePendingProgressDao : PendingProgressDao {
    val rows = linkedMapOf<String, PendingProgressEntity>()

    var writes = 0

    override suspend fun upsert(entity: PendingProgressEntity) {
        writes++
        rows[entity.episodeUuid] = entity
    }

    override suspend fun upsertAll(entities: List<PendingProgressEntity>) {
        writes++
        entities.forEach { rows[it.episodeUuid] = it }
    }

    override suspend fun all(): List<PendingProgressEntity> = rows.values.toList()

    override suspend fun delete(episodeUuid: String, queuedAt: Long) {
        if (rows[episodeUuid]?.queuedAt == queuedAt) rows.remove(episodeUuid)
    }
}

class ProgressStatusTest {

    @Test
    fun `zero position is unplayed`() {
        assertEquals(PlayStatus.UNPLAYED, progressStatus(0, 1800))
    }

    @Test
    fun `mid-episode is in progress`() {
        assertEquals(PlayStatus.IN_PROGRESS, progressStatus(600, 1800))
    }

    @Test
    fun `within threshold of the end is complete`() {
        assertEquals(PlayStatus.COMPLETE, progressStatus(1775, 1800))
    }

    @Test
    fun `a short episode isn't played the moment it starts`() {
        assertEquals(PlayStatus.UNPLAYED, progressStatus(0, 20))
        assertEquals(PlayStatus.IN_PROGRESS, progressStatus(5, 20))
        assertEquals(PlayStatus.COMPLETE, progressStatus(19, 20))
        assertEquals(PlayStatus.IN_PROGRESS, progressStatus(90, 120))
    }

    @Test
    fun `unknown duration never completes`() {
        assertEquals(PlayStatus.IN_PROGRESS, progressStatus(4000, 0))
    }
}

class ProgressRepositoryTest {

    private val episodeDao = FakeEpisodeDao()
    private val pendingDao = FakePendingProgressDao()
    private var pushes = 0

    private fun repo(clock: () -> Long = { 1000L }) = ProgressRepository(
        episodeDao = episodeDao,
        pendingProgressDao = pendingDao,
        syncApi = null,
        schedulePush = { pushes++ },
        now = clock,
    )

    private suspend fun seedEpisode(uuid: String = "e1", durationSec: Long = 0) {
        episodeDao.insertIgnore(
            listOf(
                EpisodeEntity(
                    uuid = uuid, podcastUuid = "p1", title = "T",
                    publishedAt = 1, audioUrl = "https://x", durationSec = durationSec,
                ),
            ),
        )
    }

    @Test
    fun `record writes episode row and outbox and schedules a push`() = runTest {
        seedEpisode()
        repo().record("e1", "p1", 600, 1800)

        val episode = episodeDao.get("e1")!!
        assertEquals(600, episode.positionSec)
        assertEquals(PlayStatus.IN_PROGRESS, episode.playStatus)
        assertEquals(600, pendingDao.rows["e1"]?.positionSec)
        assertEquals(1, pushes)
    }

    @Test
    fun `rapid records collapse to the newest outbox row`() = runTest {
        seedEpisode()
        var time = 1000L
        val repository = repo { time }
        repository.record("e1", "p1", 600, 1800)
        time = 2000L
        repository.record("e1", "p1", 615, 1800)

        assertEquals(1, pendingDao.rows.size)
        assertEquals(615, pendingDao.rows["e1"]?.positionSec)
    }

    @Test
    fun `finishing an episode marks it complete`() = runTest {
        seedEpisode()
        repo().record("e1", "p1", 1790, 1800)
        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e1")?.playStatus)
    }

    @Test
    fun `recording several finished at once schedules one push`() = runTest {
        listOf("e1", "e2").forEach { seedEpisode(it, durationSec = 1800) }
        val episodes = listOf("e1", "e2").map { episodeDao.get(it)!! }

        repo().recordAllCompleted(episodes)

        assertEquals(1, pushes)
        assertEquals(listOf(PlayStatus.COMPLETE, PlayStatus.COMPLETE), listOf("e1", "e2").map { pendingDao.rows[it]?.status })
        assertEquals(1800L, pendingDao.rows["e1"]?.positionSec)
        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e2")?.playStatus)
        assertEquals(1800L, episodeDao.get("e2")?.positionSec)
    }

    @Test
    fun `a second write in the same millisecond still gets a later stamp`() = runTest {
        seedEpisode()
        val repo = repo(clock = { 5_000L })
        repo.record("e1", "p1", 100, 1800)
        val first = pendingDao.rows["e1"]!!.queuedAt
        repo.record("e1", "p1", 115, 1800)

        assertTrue(pendingDao.rows["e1"]!!.queuedAt > first)
        // So a drain that pushed the first can't delete the second.
        pendingDao.delete("e1", first)
        assertEquals(115L, pendingDao.rows["e1"]?.positionSec)
    }

    @Test
    fun `a whole show marked played is a handful of writes, not two per episode`() = runTest {
        val uuids = (1..1_200).map { "e$it" }
        uuids.forEach { seedEpisode(it) }
        val episodes = uuids.map { episodeDao.get(it)!!.copy(durationSec = 600) }

        repo().recordAllCompleted(episodes)

        assertTrue(pendingDao.writes <= 3, "pending writes: ${pendingDao.writes}")
        assertTrue(episodeDao.completedBatches <= 3, "episode writes: ${episodeDao.completedBatches}")
        assertEquals(1_200, pendingDao.rows.size)
        assertEquals(PlayStatus.COMPLETE, episodeDao.get("e1200")?.playStatus)
    }

    @Test
    fun `recording none finished schedules nothing`() = runTest {
        repo().recordAllCompleted(emptyList())
        assertEquals(0, pushes)
    }
}
