package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TunnelDownloaderTest {
    private val dir = Files.createTempDirectory("tunnel-dl").toFile()
    private val out = File(dir, "e1.part")
    private val failures = mutableMapOf<String, String?>()
    private val fetched = mutableListOf<String>()
    private var loaded: WgConfig? = null

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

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
        ).also { loaded = it }
    }

    private fun downloader(
        tunneled: suspend (String) -> Boolean = { it == "tunnel-show" },
        load: suspend () -> WgConfig? = { config() },
        fetch: suspend (WgConfig, String, File, String?, (List<String>) -> Unit, (Long, Long?) -> Unit) -> Long = { _, url, file, _, addresses, progress ->
            fetched += url
            addresses(listOf("https://cdn.example/final/$url", url))
            file.writeBytes(ByteArray(100))
            progress(50, 100)
            progress(100, 100)
            100
        },
        adCheck: AdCheck? = null,
    ) = TunnelDownloader(
        isTunneled = tunneled,
        loadConfig = load,
        recordFailure = { uuid, message -> failures[uuid] = message },
        userAgent = "Test/1.0",
        adCheck = adCheck,
        fetch = fetch,
    )

    // A stand-in ad check that remembers what it was given, with made-up lengths.
    private val checked = mutableListOf<Pair<String, List<String>>>()
    private val adRecords = mutableListOf<Pair<String, AdCheckRecord?>>()
    private fun adCheck(record: suspend (String, AdCheckRecord?) -> Unit = { uuid, r -> adRecords += uuid to r }) = AdCheck(
        listedDurationMs = { 60_000 },
        fileDurationMs = { 61_000 },
        record = record,
    )

    @Test
    fun afterATunnelDownloadTheAdCheckGetsTheAddressesFinalFirst() = runBlocking {
        val url = "https://api.spreaker.com/v2/episodes/42/download.mp3"
        val check = adCheck()
        val downloader = downloader(adCheck = check)
        downloader.downloadIfTunneled("e1", "tunnel-show", url, out)
        // The download itself cleared any old outcome first.
        assertEquals(listOf<Pair<String, AdCheckRecord?>>("e1" to null), adRecords)

        downloader.afterDownload("e1", out)
        assertEquals("e1" to AdCheckRecord(AdResult.AD_FREE, 61_000, 60_000), adRecords.last())

        // Only once: a second call has nothing left to check.
        downloader.afterDownload("e1", out)
        assertEquals(2, adRecords.size)
    }

    @Test
    fun theAdCheckFindsTheEpisodeAnywhereInTheRedirectChain() = runBlocking {
        val asked = mutableListOf<String>()
        val outcome = mutableListOf<AdCheckRecord?>()
        val downloader = downloader(
            adCheck = AdCheck(
                listedDurationMs = { asked += it; 60_000 },
                fileDurationMs = { 70_000 },
                record = { _, r -> outcome += r },
            ),
            fetch = { _, url, file, _, addresses, _ ->
                // Final address (a CDN) first, then the redirects before it, then the feed's own.
                addresses(listOf("https://cdn.example/final.mp3", "https://api.spreaker.com/v2/episodes/42/download.mp3", url))
                file.writeBytes(ByteArray(10))
                10
            },
        )
        downloader.downloadIfTunneled("e1", "tunnel-show", "https://feeds.example/e1", out)
        downloader.afterDownload("e1", out)

        assertEquals(listOf("42"), asked)
        assertEquals(AdCheckRecord(AdResult.HAS_ADS, 70_000, 60_000), outcome.last())
    }

    @Test
    fun aShowOutsideTheTunnelIsNeverAdChecked() = runBlocking {
        val downloader = downloader(adCheck = adCheck())
        assertFalse(downloader.downloadIfTunneled("e1", "other-show", "https://api.spreaker.com/v2/episodes/42/download.mp3", out))
        downloader.afterDownload("e1", out)
        // Any new download clears an old outcome, since the file it described is being replaced.
        assertEquals(listOf<Pair<String, AdCheckRecord?>>("e1" to null), adRecords)
    }

    @Test
    fun aFailedDownloadIsNeverAdChecked() = runBlocking {
        val downloader = downloader(
            adCheck = adCheck(),
            fetch = { _, url, _, _, addresses, _ ->
                addresses(listOf(url))
                throw TunnelHttpException(500)
            },
        )
        assertFailsWith<TunnelDownloadException> {
            downloader.downloadIfTunneled("e1", "tunnel-show", "https://api.spreaker.com/v2/episodes/42/download.mp3", out)
        }
        downloader.afterDownload("e1", out)
        assertEquals(listOf<Pair<String, AdCheckRecord?>>("e1" to null), adRecords)
    }

    @Test
    fun aBrokenAdCheckNeverFailsTheDownload() = runBlocking {
        var calls = 0
        val downloader = downloader(adCheck = adCheck(record = { _, _ -> calls++; throw IOException("disk") }))
        assertTrue(downloader.downloadIfTunneled("e1", "tunnel-show", "https://api.spreaker.com/v2/episodes/42/download.mp3", out))
        downloader.afterDownload("e1", out)
        assertEquals(2, calls)
    }

    @Test
    fun withoutAnAdCheckNothingHappens() = runBlocking {
        val downloader = downloader()
        downloader.downloadIfTunneled("e1", "tunnel-show", "https://api.spreaker.com/v2/episodes/42/download.mp3", out)
        downloader.afterDownload("e1", out)
        assertEquals(1, fetched.size)
    }

    @Test
    fun aShowWithTheSettingOffIsLeftAlone() = runBlocking {
        var configRead = false
        val result = downloader(load = { configRead = true; config() })
            .downloadIfTunneled("e1", "other-show", "https://cdn.example/e1.mp3", out)
        assertFalse(result)
        assertFalse(configRead, "the config shouldn't be opened for a direct show")
        assertTrue(fetched.isEmpty())
        assertFalse(out.exists())
    }

    @Test
    fun aTunnelShowDownloadsThroughTheTunnelAndWipesTheConfig() = runBlocking {
        val percents = mutableListOf<Int>()
        val result = downloader().downloadIfTunneled("e1", "tunnel-show", "https://cdn.example/e1.mp3", out) {
            percents += it
        }
        assertTrue(result)
        assertEquals(listOf("https://cdn.example/e1.mp3"), fetched)
        assertEquals(100, out.length())
        assertNull(failures["e1"])
        assertTrue(loaded!!.privateKey.all { it == 0.toByte() }, "the private key should be wiped")
    }

    @Test
    fun noConfigFailsClosed() = runBlocking {
        val e = assertFailsWith<TunnelDownloadException> {
            downloader(load = { null }).downloadIfTunneled("e1", "tunnel-show", "https://cdn.example/e1.mp3", out)
        }
        assertEquals(TunnelDownloader.NO_CONFIG, e.message)
        assertEquals(TunnelDownloader.NO_CONFIG, failures["e1"])
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun aConfigThatWontOpenFailsClosed() = runBlocking {
        assertFailsWith<TunnelDownloadException> {
            downloader(load = { throw IllegalStateException("key store") })
                .downloadIfTunneled("e1", "tunnel-show", "https://cdn.example/e1.mp3", out)
        }
        assertTrue(failures["e1"]!!.contains("couldn't be opened"))
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun anUnreadableSettingFailsClosed() = runBlocking {
        assertFailsWith<TunnelDownloadException> {
            downloader(tunneled = { throw IOException("disk") })
                .downloadIfTunneled("e1", "any-show", "https://cdn.example/e1.mp3", out)
        }
        assertTrue(failures["e1"]!!.contains("tunnel setting"))
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun aTunnelThatWontConnectFailsWithAClearMessage() = runBlocking {
        var config: WgConfig? = null
        val e = assertFailsWith<TunnelDownloadException> {
            downloader(
                load = { config().also { config = it } },
                fetch = { _, _, _, _, _, _ -> throw TunnelUnavailableException(SocketTimeoutException("x")) },
            ).downloadIfTunneled("e1", "tunnel-show", "https://cdn.example/e1.mp3", out)
        }
        assertEquals(
            "Tunnel download failed: the tunnel didn't connect. The VPN server didn't answer. Nothing was downloaded directly.",
            e.message,
        )
        assertEquals(e.message, failures["e1"])
        assertTrue(config!!.privateKey.all { it == 0.toByte() }, "the key should be wiped after a failure too")
    }

    @Test
    fun anHttpErrorThroughTheTunnelNamesTheCode() = runBlocking {
        val e = assertFailsWith<TunnelDownloadException> {
            downloader(fetch = { _, _, _, _, _, _ -> throw TunnelHttpException(404) })
                .downloadIfTunneled("e1", "tunnel-show", "https://cdn.example/e1.mp3", out)
        }
        assertEquals("Tunnel download failed: the episode's server answered HTTP 404. Nothing was downloaded directly.", e.message)
    }

    @Test
    fun aRetryClearsTheOldMessage() = runBlocking {
        failures["e1"] = "old"
        downloader().downloadIfTunneled("e1", "tunnel-show", "https://cdn.example/e1.mp3", out)
        assertNull(failures["e1"])
    }

    @Test
    fun pocketCastsServersNeverGoThroughTheTunnel() = runBlocking {
        for (url in listOf(
            "https://api.pocketcasts.com/user/login",
            "https://cache.pocketcasts.com/x.mp3",
            "https://POCKETCASTS.COM./x",
            "https://static.pocketcasts.net/x.mp3",
        )) {
            assertFailsWith<TunnelDownloadException>(url) {
                downloader().downloadIfTunneled("e1", "tunnel-show", url, out)
            }
            assertTrue(failures["e1"]!!.contains("Pocket Casts"), url)
        }
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun addressChecks() {
        assertNull(TunnelDownloader.checkAddress("https://cdn.example/e1.mp3"))
        assertNull(TunnelDownloader.checkAddress("http://feeds.example.org/e1.mp3?x=1"))
        assertNull(TunnelDownloader.checkAddress("https://notpocketcasts.com/e1.mp3"))
        assertTrue(TunnelDownloader.checkAddress("ftp://cdn.example/e1.mp3") != null)
        assertTrue(TunnelDownloader.checkAddress("not a url") != null)
        assertTrue(TunnelDownloader.checkAddress("https://refresh.pocketcasts.com/x") != null)
    }
}
