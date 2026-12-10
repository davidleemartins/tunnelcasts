package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.ArtworkMode
import com.jomurgel.pocketcasts.data.artwork.ArtworkRepository
import com.jomurgel.pocketcasts.data.artwork.CoverFiles
import com.jomurgel.pocketcasts.data.artwork.CoverResponse
import com.jomurgel.pocketcasts.data.artwork.CoverSize
import com.jomurgel.pocketcasts.data.artwork.GrayPng
import com.jomurgel.pocketcasts.data.db.ArtworkDao
import com.jomurgel.pocketcasts.data.db.ArtworkEntity
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeArtworkDao : ArtworkDao {
    val rows = mutableMapOf<String, ArtworkEntity>()
    override suspend fun get(podcastUuid: String) = rows[podcastUuid]
    override suspend fun upsert(entity: ArtworkEntity) {
        rows[entity.podcastUuid] = entity
    }
    override suspend fun deleteAll() = rows.clear()
}

private class MemoryCoverFiles : CoverFiles {
    val files = mutableMapOf<String, ByteArray>()
    override fun has(podcastUuid: String) = "$podcastUuid-240" in files
    override fun path(podcastUuid: String, size: CoverSize) = "/covers/$podcastUuid-${size.px}.png"
    override fun writeSource(podcastUuid: String, bytes: ByteArray) {
        files["$podcastUuid-src"] = bytes
    }
    override fun readSource(podcastUuid: String) = files["$podcastUuid-src"]
    override fun writeCover(podcastUuid: String, size: CoverSize, png: ByteArray) {
        files["$podcastUuid-${size.px}"] = png
    }
    override fun delete(podcastUuid: String) {
        files.keys.removeAll { it.startsWith("$podcastUuid-") }
    }
    override fun deleteAll() = files.clear()
    override fun bytes() = files.values.sumOf { it.size.toLong() }
}

private const val DAY = 24 * 60 * 60 * 1000L

/** Runs what [ArtworkRepository.request] launched; advanceUntilIdle leaves the background scope alone. */
private fun TestScope.settle() {
    advanceTimeBy(1_000)
    runCurrent()
}

class ArtworkRepositoryTest {

    private val dao = FakeArtworkDao()
    private val files = MemoryCoverFiles()
    private var enabled = true
    private var unmetered = true
    private var now = 100 * DAY
    private val requests = mutableListOf<Pair<String, String?>>()
    private var answer: (String) -> CoverResponse = { CoverResponse.Fetched(byteArrayOf(1, 2, 3), "etag-$it") }
    private var decodes = true
    private var running = 0
    private var mostAtOnce = 0
    private val modes = mutableMapOf<String, ArtworkMode>()

    private fun TestScope.repo(slow: Boolean = false) = ArtworkRepository(
        dao = dao,
        fetcher = { uuid, etag ->
            requests += uuid to etag
            running++
            mostAtOnce = maxOf(mostAtOnce, running)
            if (slow) delay(100)
            running--
            answer(uuid)
        },
        decoder = { _, size -> if (decodes) IntArray(size * size) { 0xFF101010.toInt() } else null },
        encoder = { GrayPng.encode(it) },
        files = files,
        enabled = { enabled },
        unmetered = { unmetered },
        modeFor = { modes[it] ?: ArtworkMode.AUTO },
        scope = backgroundScope,
        now = { now },
    )

    @Test
    fun `a new cover is fetched, converted at both sizes and recorded`() = runTest {
        val repo = repo()
        repo.refresh(listOf("p1"))

        assertEquals(listOf<Pair<String, String?>>("p1" to null), requests)
        assertTrue(files.has("p1"))
        assertNotNull(files.files["p1-480"])
        assertNotNull(files.files["p1-src"])
        assertEquals(ArtworkEntity("p1", "etag-p1", now), dao.rows["p1"])
        assertNotNull(repo.path("p1", CoverSize.SMALL))
        assertEquals(1, repo.versions.value["p1"])
    }

    @Test
    fun `a cover that lands after everything was cleared isn't written`() = runTest {
        val repo = repo(slow = true)
        val refreshing = launch { repo.refresh(listOf("p1")) }
        runCurrent()

        repo.clearAll()
        refreshing.join()

        assertTrue(files.files.isEmpty(), "left behind: ${files.files.keys}")
        assertEquals(null, dao.rows["p1"])
    }

    @Test
    fun `with covers off, nothing is fetched`() = runTest {
        enabled = false
        val repo = repo()
        repo.refresh(listOf("p1"))
        repo.request("p2")
        settle()
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `on mobile data, nothing is fetched`() = runTest {
        unmetered = false
        val repo = repo()
        repo.refresh(listOf("p1"))
        repo.request("p2")
        settle()
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `a cover under a week old isn't asked about again`() = runTest {
        val repo = repo()
        repo.refresh(listOf("p1"))
        now += 6 * DAY
        repo.refresh(listOf("p1"))
        assertEquals(1, requests.size)
    }

    @Test
    fun `an older one is checked with its etag, and unchanged only moves the date`() = runTest {
        val repo = repo()
        repo.refresh(listOf("p1"))
        val firstFiles = files.files.toMap()
        now += 8 * DAY
        answer = { CoverResponse.NotModified }

        repo.refresh(listOf("p1"))

        assertEquals("p1" to "etag-p1", requests.last())
        assertEquals(ArtworkEntity("p1", "etag-p1", now), dao.rows["p1"])
        assertEquals(firstFiles.keys, files.files.keys)
        assertEquals(1, repo.versions.value["p1"])
    }

    @Test
    fun `a show with no cover isn't asked again within the week`() = runTest {
        answer = { CoverResponse.NoCover }
        val repo = repo()
        repo.refresh(listOf("p1"))
        assertEquals(true, dao.rows["p1"]?.missing)
        assertFalse(files.has("p1"))

        now += 3 * DAY
        repo.refresh(listOf("p1"))
        repo.request("p1")
        settle()
        assertEquals(1, requests.size)

        now += 5 * DAY
        repo.refresh(listOf("p1"))
        assertEquals(2, requests.size)
    }

    @Test
    fun `a cover that can't be read counts as missing`() = runTest {
        decodes = false
        val repo = repo()
        repo.refresh(listOf("p1"))
        assertEquals(true, dao.rows["p1"]?.missing)
        assertFalse(files.has("p1"))
        assertNull(files.files["p1-src"])
    }

    @Test
    fun `a failed request leaves nothing recorded, so it's tried again`() = runTest {
        answer = { throw IOException("offline") }
        val repo = repo()
        repo.refresh(listOf("p1"))
        assertNull(dao.rows["p1"])
        answer = { CoverResponse.Fetched(byteArrayOf(1), null) }
        repo.refresh(listOf("p1"))
        assertEquals(2, requests.size)
        assertTrue(files.has("p1"))
    }

    @Test
    fun `never more than four at once`() = runTest {
        val repo = repo(slow = true)
        repo.refresh((1..12).map { "p$it" })
        assertEquals(12, requests.size)
        assertEquals(4, mostAtOnce)
    }

    @Test
    fun `a screen asking twice for the same cover sends one request`() = runTest {
        val repo = repo(slow = true)
        repo.request("p1")
        repo.request("p1")
        settle()
        assertEquals(1, requests.size)
    }

    @Test
    fun `changing the mode converts again without fetching`() = runTest {
        val repo = repo()
        repo.refresh(listOf("p1"))
        modes["p1"] = ArtworkMode.BLACK_WHITE

        repo.reconvert("p1")

        assertEquals(1, requests.size)
        assertEquals(2, repo.versions.value["p1"])
    }

    @Test
    fun `a removed show's files go, and clearing takes everything`() = runTest {
        val repo = repo()
        repo.refresh(listOf("p1", "p2"))

        repo.remove("p1")
        assertFalse(files.has("p1"))
        assertTrue(files.has("p2"))

        repo.clearAll()
        assertEquals(0L, repo.bytesOnDisk())
        assertTrue(dao.rows.isEmpty())
    }
}
