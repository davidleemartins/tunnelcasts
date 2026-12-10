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
        fetch: suspend (WgConfig, String, File, String?, (Long, Long?) -> Unit) -> Long = { _, url, file, _, progress ->
            fetched += url
            file.writeBytes(ByteArray(100))
            progress(50, 100)
            progress(100, 100)
            100
        },
    ) = TunnelDownloader(
        isTunneled = tunneled,
        loadConfig = load,
        recordFailure = { uuid, message -> failures[uuid] = message },
        userAgent = "Test/1.0",
        fetch = fetch,
    )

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
                fetch = { _, _, _, _, _ -> throw TunnelUnavailableException(SocketTimeoutException("x")) },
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
            downloader(fetch = { _, _, _, _, _ -> throw TunnelHttpException(404) })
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
