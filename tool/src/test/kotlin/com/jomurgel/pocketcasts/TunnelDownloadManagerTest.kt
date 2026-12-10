package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.DownloadManager
import com.jomurgel.pocketcasts.data.api.pocketCastsHttpClient
import com.jomurgel.pocketcasts.data.db.DownloadState
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.tunnel.AdCheck
import com.jomurgel.pocketcasts.tunnel.AdCheckRecord
import com.jomurgel.pocketcasts.tunnel.AdResult
import com.jomurgel.pocketcasts.tunnel.TunnelDownloader
import com.jomurgel.pocketcasts.tunnel.TunnelUnavailableException
import com.jomurgel.pocketcasts.tunnel.WgConfig
import com.jomurgel.pocketcasts.tunnel.WgConfigParser
import com.jomurgel.pocketcasts.tunnel.WgCrypto
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Tunnelcasts: how the download manager treats shows set to "Download through tunnel". The
 * direct client here serves real bytes, so any download that wrongly went direct would show up
 * in its request history.
 */
class TunnelDownloadManagerTest {
    private val episodeDao = FakeEpisodeDao()
    private val dir = createTempDirectory("tunnel-downloads").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val directBytes = ByteArray(5_000) { 1 }
    private val tunnelBytes = ByteArray(7_000) { 2 }
    private val failures = ConcurrentHashMap<String, String>()
    private val tunnelFetches = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private val direct = MockEngine {
        respond(directBytes, HttpStatusCode.OK, headersOf("Content-Length", directBytes.size.toString()))
    }

    private fun episode(uuid: String, show: String) = EpisodeEntity(
        uuid = uuid, podcastUuid = show, title = "Episode $uuid",
        publishedAt = 1, durationSec = 60, audioUrl = "https://cdn.test/$uuid.mp3",
    )

    // Keys made up for the test, generated fresh each run. Never a real config.
    private fun config(): WgConfig {
        fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
        return WgConfigParser.parse(
            """
            [Interface]
            PrivateKey = ${b64(WgCrypto.generatePrivateKey())}
            Address = 10.77.0.2/32
            DNS = 10.77.0.1
            [Peer]
            PublicKey = ${b64(WgCrypto.publicKey(WgCrypto.generatePrivateKey()))}
            AllowedIPs = 0.0.0.0/0
            Endpoint = vpn.example.net:51820
            """.trimIndent(),
        )
    }

    private fun manager(
        hasConfig: Boolean = true,
        tunnelFetch: suspend (WgConfig, String, File, String?, (List<String>) -> Unit, (Long, Long?) -> Unit) -> Long = { _, url, out, _, addresses, progress ->
            addresses(listOf(url))
            synchronized(tunnelFetches) { tunnelFetches += url }
            out.writeBytes(tunnelBytes)
            progress(tunnelBytes.size.toLong(), tunnelBytes.size.toLong())
            tunnelBytes.size.toLong()
        },
        adCheck: AdCheck? = null,
    ) = DownloadManager(
        episodeDao = episodeDao,
        client = pocketCastsHttpClient(direct),
        downloadsDir = dir,
        isOnline = { true },
        scope = scope,
        tunnel = TunnelDownloader(
            isTunneled = { it == "tunnel-show" },
            loadConfig = { if (hasConfig) config() else null },
            recordFailure = { uuid, message -> if (message == null) failures.remove(uuid) else failures[uuid] = message },
            adCheck = adCheck,
            fetch = tunnelFetch,
        ),
    )

    private suspend fun awaitState(uuid: String, state: Int) = withContext(Dispatchers.Default) {
        withTimeout(10_000) {
            while (episodeDao.get(uuid)?.downloadState != state) delay(20)
        }
    }

    @Test
    fun `a tunnel show downloads through the tunnel and never directly`() = runTest {
        episodeDao.insertIgnore(listOf(episode("e1", "tunnel-show")))
        manager().enqueue("e1")
        awaitState("e1", DownloadState.DONE)

        assertContentEquals(tunnelBytes, File(episodeDao.get("e1")!!.filePath!!).readBytes())
        assertEquals(listOf("https://cdn.test/e1.mp3"), tunnelFetches)
        assertEquals(0, direct.requestHistory.size)
    }

    @Test
    fun `other shows download exactly as before`() = runTest {
        episodeDao.insertIgnore(listOf(episode("e1", "other-show")))
        manager().enqueue("e1")
        awaitState("e1", DownloadState.DONE)

        assertContentEquals(directBytes, File(episodeDao.get("e1")!!.filePath!!).readBytes())
        assertEquals(1, direct.requestHistory.size)
        assertEquals(emptyList(), tunnelFetches)
    }

    @Test
    fun `no config fails closed with a message`() = runTest {
        episodeDao.insertIgnore(listOf(episode("e1", "tunnel-show")))
        manager(hasConfig = false).enqueue("e1")
        awaitState("e1", DownloadState.FAILED)

        assertEquals(TunnelDownloader.NO_CONFIG, failures["e1"])
        assertEquals(0, direct.requestHistory.size)
        assertNull(episodeDao.get("e1")!!.filePath)
    }

    @Test
    fun `a tunnel that won't connect fails closed and leaves no partial file`() = runTest {
        episodeDao.insertIgnore(listOf(episode("e1", "tunnel-show")))
        manager(tunnelFetch = { _, _, out, _, _, _ ->
            out.writeBytes(ByteArray(10))
            throw TunnelUnavailableException(SocketTimeoutException("x"))
        }).enqueue("e1")
        awaitState("e1", DownloadState.FAILED)

        assertEquals(0, direct.requestHistory.size)
        assertFalse(File(dir, "e1.part").exists())
        assertFalse(File(dir, "e1.mp3").exists())
        assertEquals(true, failures["e1"]?.startsWith("Tunnel download failed: the tunnel didn't connect."))
    }

    @Test
    fun `a mix of shows each takes its own route`() = runTest {
        episodeDao.insertIgnore(listOf(episode("t1", "tunnel-show"), episode("d1", "other-show"), episode("t2", "tunnel-show")))
        val manager = manager()
        listOf("t1", "d1", "t2").forEach(manager::enqueue)
        listOf("t1", "d1", "t2").forEach { awaitState(it, DownloadState.DONE) }

        assertEquals(listOf("https://cdn.test/t1.mp3", "https://cdn.test/t2.mp3"), tunnelFetches)
        assertEquals(listOf("https://cdn.test/d1.mp3"), direct.requestHistory.map { it.url.toString() })
    }

    @Test
    fun `the ad check runs on the saved file once the download is done`() = runTest {
        episodeDao.insertIgnore(listOf(episode("e1", "tunnel-show"), episode("d1", "other-show")))
        val measured = ConcurrentHashMap<String, Long>()
        val stateWhenMeasured = ConcurrentHashMap<String, Int>()
        val records = ConcurrentHashMap<String, AdCheckRecord>()
        val check = AdCheck(
            listedDurationMs = { 60_000 },
            fileDurationMs = { file ->
                // By now the file has its final name and the download reads as done.
                stateWhenMeasured[file.name] = episodeDao.get("e1")!!.downloadState
                measured[file.name] = file.length()
                70_000
            },
            record = { uuid, record -> if (record != null) records[uuid] = record },
        )
        val manager = manager(
            adCheck = check,
            tunnelFetch = { _, url, out, _, addresses, _ ->
                addresses(listOf("https://cdn.example/final.mp3", "https://api.spreaker.com/v2/episodes/42/download.mp3", url))
                out.writeBytes(tunnelBytes)
                tunnelBytes.size.toLong()
            },
        )
        manager.enqueue("e1")
        manager.enqueue("d1")
        awaitState("e1", DownloadState.DONE)
        awaitState("d1", DownloadState.DONE)
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (records["e1"] == null) delay(20) } }

        assertEquals(AdResult.HAS_ADS, records["e1"]!!.result)
        assertEquals(mapOf("e1.mp3" to tunnelBytes.size.toLong()), measured.toMap())
        assertEquals(mapOf("e1.mp3" to DownloadState.DONE), stateWhenMeasured.toMap())
        // A show outside the tunnel is never checked.
        assertNull(records["d1"])
    }

    @Test
    fun `a broken ad check leaves the download done`() = runTest {
        episodeDao.insertIgnore(listOf(episode("e1", "tunnel-show")))
        val tried = java.util.concurrent.atomic.AtomicInteger()
        val check = AdCheck(
            listedDurationMs = { 60_000 },
            fileDurationMs = { 61_000 },
            record = { _, record -> if (record != null) { tried.incrementAndGet(); throw java.io.IOException("disk") } },
        )
        manager(
            adCheck = check,
            tunnelFetch = { _, _, out, _, addresses, _ ->
                addresses(listOf("https://api.spreaker.com/v2/episodes/42/download.mp3"))
                out.writeBytes(tunnelBytes)
                tunnelBytes.size.toLong()
            },
        ).enqueue("e1")
        awaitState("e1", DownloadState.DONE)
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { while (tried.get() == 0) delay(20) }
            delay(200) // room for anything the failure might wrongly change
        }

        assertEquals(DownloadState.DONE, episodeDao.get("e1")!!.downloadState)
        assertContentEquals(tunnelBytes, File(dir, "e1.mp3").readBytes())
    }
}
