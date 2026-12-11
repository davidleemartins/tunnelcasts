package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Picking up a broken tunnel download, "Test tunnel" while a download runs, and the ad check's
 * lookup going through the tunnel. The HTTP side is an OkHttp client with made-up answers; the
 * real tunnel is tested against a WireGuard peer in CI (`resume` and `overlap` harness commands).
 */
class TunnelResumeTest {
    private val file: ByteArray = ByteArray(100_000) { (it * 31 + 7).toByte() }
    private val out: File = File.createTempFile("resume", ".bin")
    private val seen = mutableListOf<Request>()

    @AfterTest
    fun cleanUp() {
        out.delete()
    }

    /**
     * One made-up answer per attempt. [breakAfter] cuts that attempt's body after so many bytes,
     * as a dropped tunnel would.
     */
    private class Answer(
        val code: Int,
        val from: Int = 0,
        val headers: Map<String, String> = emptyMap(),
        val breakAfter: Int? = null,
        val length: Int? = null,
        /** Ends the body cleanly here, without an error. */
        val endAt: Int? = null,
    )

    private fun client(file: ByteArray, answer: (Request) -> Answer): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            seen += request
            val a = answer(request)
            val part = file.copyOfRange(a.from, a.endAt ?: file.size)
            val source = Buffer().write(part)
            val limited = object : ForwardingSource(source) {
                var served = 0L
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val limit = a.breakAfter
                    if (limit != null && served >= limit) throw IOException("connection reset")
                    val want = if (limit != null) minOf(byteCount, limit - served) else byteCount
                    val n = super.read(sink, want)
                    if (n > 0) served += n
                    return n
                }
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(a.code)
                .message("x")
                .apply { a.headers.forEach { (k, v) -> header(k, v) } }
                .body(limited.buffer().asResponseBody(null, (a.length ?: part.size).toLong()))
                .build()
        }).build()

    private fun download(
        client: OkHttpClient,
        maxResumes: Int = Tunnel.MAX_RESUMES,
        maxUnsizedBytes: Long = Tunnel.MAX_UNSIZED_BYTES,
    ): Long = runBlocking {
        Tunnel.fetchResuming(
            "https://cdn.example/ep.mp3", out, {}, "Test/1.0", {}, { _, _ -> },
            maxResumes = maxResumes, pauseMs = 0, maxUnsizedBytes = maxUnsizedBytes,
        ) { block -> block(client) }
    }

    /** Like [client], but the body has no stated size, as a chunked answer wouldn't. */
    private fun unsizedClient(file: ByteArray, code: Int = 200, headers: Map<String, String> = emptyMap()): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            seen += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("x")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .body(Buffer().write(file).asResponseBody(null, -1))
                .build()
        }).build()

    @Test
    fun aDownloadWithNoSizeStopsAtTheCapAndIsNotRetried() {
        val e = assertFailsWith<TunnelTooLargeException> { download(unsizedClient(file), maxUnsizedBytes = 50_000) }
        assertTrue(e.message!!.contains("size"))
        assertEquals(1, seen.size)
    }

    @Test
    fun aDownloadWithNoSizeUnderTheCapFinishes() {
        assertEquals(100_000L, download(unsizedClient(file), maxUnsizedBytes = 100_000))
        assertContentEquals(file, out.readBytes())
    }

    @Test
    fun aResumeThatRunsPastTheFilesTotalIsStopped() {
        // The first answer breaks at 20,000 bytes. The resume says the file is 50,000 bytes in
        // all, then sends the other 80,000 with no length of its own.
        var attempt = 0
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            seen += chain.request()
            val first = attempt++ == 0
            val body = if (first) {
                val source = object : ForwardingSource(Buffer().write(file)) {
                    var served = 0L
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (served >= 20_000) throw IOException("connection reset")
                        val n = super.read(sink, minOf(byteCount, 20_000 - served))
                        if (n > 0) served += n
                        return n
                    }
                }
                source.buffer().asResponseBody(null, file.size.toLong())
            } else {
                Buffer().write(file.copyOfRange(20_000, file.size)).asResponseBody(null, -1)
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(if (first) 200 else 206)
                .message("x")
                .header("ETag", "\"v1\"")
                .apply { if (!first) header("Content-Range", "bytes 20000-49999/50000") }
                .body(body)
                .build()
        }).build()
        assertFailsWith<TunnelTooLargeException> { download(client) }
        assertEquals(2, seen.size)
    }

    @Test
    fun tooLargeHasItsOwnMessage() {
        assertTrue(TunnelDownloader.describe(TunnelTooLargeException()).contains("more than the episode's size"))
    }

    private val etag = mapOf("ETag" to "\"v1\"")

    @Test
    fun aBrokenDownloadCarriesOnWhereItStopped() {
        var attempt = 0
        val bytes = download(client(file) { request ->
            when (attempt++) {
                0 -> Answer(200, headers = etag, breakAfter = 40_000)
                else -> {
                    assertEquals("bytes=40000-", request.header("Range"))
                    assertEquals("\"v1\"", request.header("If-Range"))
                    Answer(206, from = 40_000, headers = etag + ("Content-Range" to "bytes 40000-99999/100000"))
                }
            }
        })
        assertEquals(100_000L, bytes)
        assertContentEquals(file, out.readBytes())
        assertEquals(2, seen.size)
        // Never compressed, so byte counts match the file on disk.
        assertTrue(seen.all { it.header("Accept-Encoding") == "identity" })
        assertTrue(seen.all { it.header("User-Agent") == "Test/1.0" })
    }

    @Test
    fun lastModifiedWorksWhenThereIsNoStrongEtag() {
        var attempt = 0
        val headers = mapOf("ETag" to "W/\"weak\"", "Last-Modified" to "Wed, 09 Dec 2026 10:00:00 GMT")
        download(client(file) { request ->
            when (attempt++) {
                0 -> Answer(200, headers = headers, breakAfter = 10_000)
                else -> {
                    // A weak ETag can't promise the same bytes, so the date is used instead.
                    assertEquals("Wed, 09 Dec 2026 10:00:00 GMT", request.header("If-Range"))
                    Answer(206, from = 10_000, headers = headers + ("Content-Range" to "bytes 10000-99999/100000"))
                }
            }
        })
        assertContentEquals(file, out.readBytes())
    }

    @Test
    fun withoutAValidatorItStartsOver() {
        var attempt = 0
        download(client(file) { request ->
            when (attempt++) {
                0 -> Answer(200, breakAfter = 30_000)
                else -> {
                    assertNull(request.header("Range"))
                    Answer(200)
                }
            }
        })
        assertContentEquals(file, out.readBytes())
    }

    @Test
    fun aChangedFileStartsOver() {
        // The server answers the resume with the whole (new) file: If-Range didn't match.
        val newer = ByteArray(80_000) { (it * 13).toByte() }
        var attempt = 0
        val c = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val first = attempt++ == 0
            client(if (first) file else newer) { if (first) Answer(200, headers = etag, breakAfter = 50_000) else Answer(200, headers = mapOf("ETag" to "\"v2\"")) }
                .newCall(chain.request()).execute()
        }).build()
        assertEquals(80_000L, download(c))
        assertContentEquals(newer, out.readBytes())
    }

    @Test
    fun aPartThatDoesNotStartWhereWeStoppedIsNotUsed() {
        var attempt = 0
        download(client(file) { request ->
            when (attempt++) {
                0 -> Answer(200, headers = etag, breakAfter = 20_000)
                // Wrong start: refused, and the next attempt asks for the whole file.
                1 -> Answer(206, from = 30_000, headers = etag + ("Content-Range" to "bytes 30000-99999/100000"))
                2 -> {
                    assertNull(request.header("Range"))
                    Answer(200, headers = etag)
                }
                else -> error("too many attempts")
            }
        })
        assertContentEquals(file, out.readBytes())
    }

    @Test
    fun itGivesUpAfterTheLastResume() {
        var attempts = 0
        val c = client(file) { attempts++; Answer(200, breakAfter = 1_000) }
        assertFailsWith<IOException> { download(c, maxResumes = 2) }
        assertEquals(3, attempts)
    }

    @Test
    fun aDownloadThatEndsShortCountsAsBroken() {
        var attempt = 0
        download(client(file) {
            when (attempt++) {
                // Says 100,000 bytes but sends 60,000 and closes cleanly.
                0 -> Answer(200, headers = etag, length = 100_000, endAt = 60_000)
                else -> Answer(206, from = 60_000, headers = etag + ("Content-Range" to "bytes 60000-99999/100000"))
            }
        })
        assertContentEquals(file, out.readBytes())
    }

    @Test
    fun httpErrorsAndATunnelThatNeverCameUpAreNotRetried() {
        var attempts = 0
        assertFailsWith<TunnelHttpException> { download(client(file) { attempts++; Answer(404) }) }
        assertEquals(1, attempts)

        var sessions = 0
        assertFailsWith<TunnelUnavailableException> {
            runBlocking {
                Tunnel.fetchResuming("https://cdn.example/ep.mp3", out, {}, null, {}, { _, _ -> }, pauseMs = 0) {
                    sessions++
                    throw TunnelUnavailableException(java.net.SocketTimeoutException())
                }
            }
        }
        assertEquals(1, sessions)
    }

    @Test
    fun failuresBeforeAnyOfTheFileArrivedAreNotRetried() {
        val failures = listOf(
            java.net.SocketTimeoutException(),
            javax.net.ssl.SSLHandshakeException("untrusted"),
            java.net.UnknownHostException("cdn.example"),
        )
        for (failure in failures) {
            var sessions = 0
            val thrown = assertFailsWith<IOException> {
                runBlocking {
                    Tunnel.fetchResuming("https://cdn.example/ep.mp3", out, {}, null, {}, { _, _ -> }, pauseMs = 0) {
                        sessions++
                        throw failure
                    }
                }
            }
            assertEquals(failure, thrown)
            assertEquals(1, sessions, "${failure::class.simpleName} was tried again")
        }
    }

    @Test
    fun aCertificateProblemOnAResumeIsNotRetried() {
        var sessions = 0
        val c = client(file) { Answer(200, headers = etag, breakAfter = 25_000) }
        assertFailsWith<javax.net.ssl.SSLPeerUnverifiedException> {
            runBlocking {
                Tunnel.fetchResuming("https://cdn.example/ep.mp3", out, {}, null, {}, { _, _ -> }, pauseMs = 0) { block ->
                    if (sessions++ == 0) block(c) else throw javax.net.ssl.SSLPeerUnverifiedException("wrong name")
                }
            }
        }
        assertEquals(2, sessions)
    }

    @Test
    fun aTunnelThatDropsBetweenAttemptsIsTriedAgain() {
        var sessions = 0
        val c = client(file) { request ->
            if (request.header("Range") == null) Answer(200, headers = etag, breakAfter = 25_000)
            else Answer(206, from = 25_000, headers = etag + ("Content-Range" to "bytes 25000-99999/100000"))
        }
        runBlocking {
            Tunnel.fetchResuming("https://cdn.example/ep.mp3", out, {}, null, {}, { _, _ -> }, pauseMs = 0) { block ->
                // The second session doesn't come up; the third does.
                if (sessions++ == 1) throw TunnelUnavailableException(java.net.SocketTimeoutException())
                block(c)
            }
        }
        assertEquals(3, sessions)
        assertContentEquals(file, out.readBytes())
    }

    @Test
    fun contentRangeAndEtagReaders() {
        assertEquals(100L to 200L, DownloadState.parseContentRange("bytes 100-199/200"))
        assertEquals(0L to null, DownloadState.parseContentRange("bytes 0-9/*"))
        assertNull(DownloadState.parseContentRange("bytes 10-9/20"))
        assertNull(DownloadState.parseContentRange("bytes */20"))
        assertNull(DownloadState.parseContentRange(null))
        assertEquals("\"a\"", DownloadState.strongEtag(" \"a\" "))
        assertNull(DownloadState.strongEtag("W/\"a\""))
        assertNull(DownloadState.strongEtag("a"))
    }

    // "Test tunnel" while a download holds the tunnel.

    @Test
    fun testTunnelIsRefusedWhileADownloadRuns() = runBlocking {
        val config = config()
        Tunnel.gate.withLock {
            // Refused straight away, before any network: no session is opened.
            assertFailsWith<TunnelBusyException> { Tunnel.probe(config, "https://probe.example/") }
        }
        config.wipe()
    }

    // The ad check's lookup.

    @Test
    fun theAdCheckLookupGoesThroughTheTunnelAndWipesTheConfig() = runBlocking {
        val config = config()
        val asked = mutableListOf<Pair<String, String?>>()
        val lookup = AdCheck.spreakerListedDurationThroughTunnel("Test/1.0", loadConfig = { config }) { c, url, agent ->
            assertTrue(c === config)
            asked += url to agent
            """{"response":{"episode":{"duration":3600000}}}"""
        }
        assertEquals(3_600_000L, lookup("42"))
        assertEquals<List<Pair<String, String?>>>(listOf("https://api.spreaker.com/v2/episodes/42" to "Test/1.0"), asked)
        assertTrue(config.privateKey.all { it == 0.toByte() }, "config wiped after the lookup")
    }

    @Test
    fun withNoConfigTheAdCheckIsNotCheckedAndNothingIsAsked() = runBlocking {
        var asked = 0
        val check = AdCheck(
            listedDurationMs = AdCheck.spreakerListedDurationThroughTunnel(null, loadConfig = { null }) { _, _, _ -> asked++; "" },
            fileDurationMs = { 61_000 },
            record = { _, _ -> },
        )
        val outcome = check.run("e1", listOf("https://api.spreaker.com/v2/episodes/42/download.mp3"), out)
        assertEquals(AdCheckRecord(AdResult.NOT_CHECKED, reason = "couldn't get the listed length"), outcome)
        assertEquals(0, asked)
    }

    @Test
    fun aFailedTunnelLookupWipesTheConfigToo() = runBlocking {
        val config = config()
        val lookup = AdCheck.spreakerListedDurationThroughTunnel(null, loadConfig = { config }) { _, _, _ ->
            throw TunnelUnavailableException(java.net.SocketTimeoutException())
        }
        assertFailsWith<TunnelUnavailableException> { lookup("42") }
        assertTrue(config.privateKey.all { it == 0.toByte() })
    }

    @Test
    fun onlyDigitsMakeASpreakerAddress() {
        assertEquals("https://api.spreaker.com/v2/episodes/7", AdCheck.spreakerEpisodeUrl("7"))
        assertFailsWith<IllegalArgumentException> { AdCheck.spreakerEpisodeUrl("7/../x") }
        assertFailsWith<IllegalArgumentException> { AdCheck.spreakerEpisodeUrl("") }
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
        )
    }
}
