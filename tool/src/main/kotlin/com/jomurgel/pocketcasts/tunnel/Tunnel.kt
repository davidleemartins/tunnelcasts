package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The tunnel as the rest of the app sees it. Each call brings up its own
 * WireGuard session, does its work and tears the session down again, wiping
 * the keys. Cancelling the coroutine stops the transfer at once.
 */
object Tunnel {
    /** Answers with the public IP, city and country it sees us coming from. */
    const val PROBE_URL = "https://ipinfo.io/json"

    /**
     * Asked only if [PROBE_URL] refuses, which a shared VPN address can make it do. Answers with
     * the same "ip", "country" and "city" fields.
     */
    const val FALLBACK_PROBE_URL = "https://ifconfig.co/json"

    /** The location sites "Test tunnel" asks, in order. */
    val PROBE_URLS = listOf(PROBE_URL, FALLBACK_PROBE_URL)

    /** How many times a download that broke partway is picked up again. */
    const val MAX_RESUMES = 3

    /**
     * The most a download may run to when the server doesn't say its size, the same cap Slowcast
     * puts on its own downloads. One that says its size stops if it sends more than that.
     */
    const val MAX_UNSIZED_BYTES = 2L * 1024 * 1024 * 1024

    /**
     * One WireGuard session at a time. The VPN server keeps one session per key and sends its
     * replies to the newest, so a second session with the same key would take the first one's
     * replies away from it. Downloads and lookups wait their turn; "Test tunnel" doesn't wait,
     * it says a download is running.
     */
    internal val gate = Mutex()

    /**
     * Fetches [url] through the tunnel and returns the body as text. For "Test tunnel". Throws
     * [TunnelBusyException] straight away if a download is using the tunnel.
     */
    suspend fun probe(config: WgConfig, url: String = PROBE_URL, log: (String) -> Unit = {}): String {
        if (!gate.tryLock()) throw TunnelBusyException()
        try {
            return withSession(config, log) { session -> getText(session.client, url, null) }
        } finally {
            gate.unlock()
        }
    }

    /**
     * Fetches [url] through the tunnel and returns the body as text, waiting for any download
     * using the tunnel to finish first. For small lookups, like the ad check's.
     */
    suspend fun get(config: WgConfig, url: String, userAgent: String? = null, log: (String) -> Unit = {}): String =
        gate.withLock { withSession(config, log) { session -> getText(session.client, url, userAgent) } }

    private fun getText(client: OkHttpClient, url: String, userAgent: String?): String {
        val request = Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw TunnelHttpException(response.code)
            response.body.string()
        }
    }

    /**
     * Downloads [url] through the tunnel into [outFile], replacing it.
     * [onProgress] gets bytes so far and the total, if the server sent one.
     * [onAddresses] gets the addresses the download went through, the final one
     * (after redirects) first. Returns the number of bytes written.
     *
     * If the transfer breaks partway, a fresh session picks it up where it stopped, up to
     * [MAX_RESUMES] times, when the server can promise it's still the same file (see
     * [DownloadState]). Otherwise it starts again from the beginning. It always stays in the
     * tunnel.
     */
    suspend fun fetch(
        config: WgConfig,
        url: String,
        outFile: File,
        log: (String) -> Unit = {},
        userAgent: String? = null,
        onAddresses: (List<String>) -> Unit = {},
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ): Long = gate.withLock {
        fetchResuming(url, outFile, log, userAgent, onAddresses, onProgress) { block -> withSession(config, log) { s -> block(s.client) } }
    }

    /**
     * The resume loop behind [fetch]. [session] runs one attempt with the HTTP client of a new
     * WireGuard session; the CI harness passes its own to break a session on purpose, and the
     * unit tests a client with made-up answers.
     */
    internal suspend fun fetchResuming(
        url: String,
        outFile: File,
        log: (String) -> Unit,
        userAgent: String?,
        onAddresses: (List<String>) -> Unit,
        onProgress: (downloaded: Long, total: Long?) -> Unit,
        maxResumes: Int = MAX_RESUMES,
        pauseMs: Long = 2_000,
        maxUnsizedBytes: Long = MAX_UNSIZED_BYTES,
        session: suspend ((OkHttpClient) -> Long) -> Long,
    ): Long {
        val state = DownloadState()
        var resumes = 0
        // Only a download that got some of the file is tried again. One that fails before
        // that (no tunnel, a bad certificate, an unknown host) fails straight away, as before.
        var received = false
        while (true) {
            val before = state.written
            try {
                return session { client -> transfer(client, url, outFile, userAgent, state, onAddresses, onProgress, maxUnsizedBytes) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TunnelHttpException) {
                throw e
            } catch (e: IOException) {
                received = received || before > 0 || state.written > 0
                if (!received || resumes >= maxResumes || !worthResuming(e)) throw e
            }
            resumes++
            log("download broke at ${state.written / 1024} KiB (had ${before / 1024} KiB), resume $resumes of $maxResumes")
            delay(pauseMs)
        }
    }

    /** A certificate or host name problem won't go away by asking again, and nor will an endless file. */
    private fun worthResuming(e: IOException): Boolean =
        e !is SSLHandshakeException && e !is SSLPeerUnverifiedException && e !is UnknownHostException &&
            e !is TunnelTooLargeException

    /** One attempt: asks for the rest of the file if it can, otherwise the whole of it. */
    internal fun transfer(
        client: OkHttpClient,
        url: String,
        outFile: File,
        userAgent: String?,
        state: DownloadState,
        onAddresses: (List<String>) -> Unit,
        onProgress: (downloaded: Long, total: Long?) -> Unit,
        maxUnsizedBytes: Long = MAX_UNSIZED_BYTES,
    ): Long {
        val request = Request.Builder().url(url)
            .apply { userAgent?.let { header("User-Agent", it) } }
            // Byte counts must match the file, so no compression. Audio doesn't compress anyway.
            .header("Accept-Encoding", "identity")
            .apply {
                state.resumeHeaders()?.let { (range, ifRange) ->
                    header("Range", range)
                    header("If-Range", ifRange)
                }
            }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw TunnelHttpException(response.code)
            onAddresses(generateSequence(response) { it.priorResponse }.map { it.request.url.toString() }.toList())
            val body = response.body
            val append = state.accept(
                code = response.code,
                contentRange = response.header("Content-Range"),
                contentLength = body.contentLength().takeIf { it >= 0 },
                etag = response.header("ETag"),
                lastModified = response.header("Last-Modified"),
            )
            body.byteStream().use { input ->
                FileOutputStream(outFile, append).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        out.write(buffer, 0, n)
                        state.written += n
                        // More than the server said, or past the cap when it said nothing: stop.
                        if (state.written > (state.total ?: maxUnsizedBytes)) throw TunnelTooLargeException()
                        onProgress(state.written, state.total)
                    }
                }
            }
            val total = state.total
            if (total != null && state.written != total) {
                throw IOException("Download ended early (${state.written} of $total bytes).")
            }
            return state.written
        }
    }

    /**
     * Runs [block] with a fresh session on its own thread. If the coroutine
     * is cancelled, closing the session breaks any blocked read at once, and
     * the caller sees a plain CancellationException.
     */
    internal suspend fun <T> withSession(config: WgConfig, log: (String) -> Unit, block: (TunnelSession) -> T): T =
        suspendCancellableCoroutine { cont ->
            val session = TunnelSession(config, log)
            cont.invokeOnCancellation { session.close() }
            Thread({
                val result = runCatching {
                    session.use {
                        try {
                            it.start()
                        } catch (e: IOException) {
                            throw TunnelUnavailableException(e)
                        }
                        block(it)
                    }
                }
                // After a cancel the continuation is already finished and these are ignored.
                result.onSuccess { cont.resume(it) }.onFailure { cont.resumeWithException(it) }
            }, "tunnel-session").apply {
                isDaemon = true
                start()
            }
        }
}

/**
 * Where one download stands across attempts, and whether it can carry on from there.
 *
 * Carrying on needs the server to name this version of the file: a strong ETag, or failing
 * that a Last-Modified date. The next attempt asks for the rest with Range and If-Range, so if
 * the file has changed the server sends all of it again (200) instead of the rest (206), and we
 * start over. A 206 that doesn't start exactly where we stopped also starts over.
 */
internal class DownloadState {
    var written = 0L
    var total: Long? = null
    private var validator: String? = null

    /** Range and If-Range for the next attempt, or null to ask for the whole file. */
    fun resumeHeaders(): Pair<String, String>? {
        val v = validator ?: return null
        if (written <= 0) return null
        return "bytes=$written-" to v
    }

    /**
     * Takes in a successful answer's headers. Returns true to add to what's on disk, false to
     * start the file again (and resets the count).
     */
    fun accept(code: Int, contentRange: String?, contentLength: Long?, etag: String?, lastModified: String?): Boolean {
        val asked = resumeHeaders() != null
        if (asked && code == 206) {
            val range = parseContentRange(contentRange)
            if (range != null && range.first == written) {
                total = range.second ?: total
                return true
            }
        }
        // A full answer, or a partial one we can't use: start from nothing.
        written = 0
        total = if (code == 206) parseContentRange(contentRange)?.second else contentLength
        validator = strongEtag(etag) ?: lastModified?.takeIf { it.isNotBlank() }
        if (code == 206) {
            // We didn't ask for this part, or it's the wrong part: no safe way to use it.
            throw IOException("The server sent part of the file we didn't ask for.")
        }
        return false
    }

    companion object {
        /** "bytes START-END/TOTAL" (TOTAL may be "*") to START and TOTAL. Null if it doesn't read. */
        fun parseContentRange(value: String?): Pair<Long, Long?>? {
            val m = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE).find(value ?: return null)
                ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            if (end < start) return null
            return start to m.groupValues[3].toLongOrNull()
        }

        /** If-Range only works with a strong ETag; a weak one (W/"...") can't promise the same bytes. */
        fun strongEtag(value: String?): String? =
            value?.trim()?.takeIf { it.startsWith("\"") && it.endsWith("\"") && it.length >= 2 }
    }
}

/** "Test tunnel" while a download is using the tunnel. */
class TunnelBusyException : IOException("A tunnel download is running.")

/** The WireGuard session didn't come up: the server didn't answer, or its name didn't resolve. */
class TunnelUnavailableException(cause: IOException) : IOException(
    when (cause) {
        is java.net.SocketTimeoutException -> "The VPN server didn't answer."
        // Matched by type: the release build renames our classes, so the name would read "T".
        is WgProtocolException -> "The VPN server's replies didn't check out. The keys in the config may not match it."
        else -> if (cause.message?.startsWith("Couldn't look up") == true) {
            "Couldn't look up the VPN server's address."
        } else {
            "The tunnel didn't start (${cause::class.simpleName})."
        }
    },
    cause,
)

/** The server answered through the tunnel, but not with the file. */
class TunnelHttpException(val code: Int) : IOException("HTTP $code")

/** The server sent more than the episode's size, or no size and more than the cap. */
class TunnelTooLargeException : IOException("more than the episode's size")

/** One WireGuard session with its own TCP/IP stack, DNS and OkHttp client. */
internal class TunnelSession(config: WgConfig, private val log: (String) -> Unit = {}) : Closeable {
    val stack = NetStack(config.address, config.mtu, log)
    private val wg = WgTunnel(config, onPacket = stack::deliver, log = log)
    private val dns = TunnelDns(stack, config.dns)

    val client: OkHttpClient = OkHttpClient.Builder()
        // Never use a system proxy: everything goes through our socket factory.
        .proxy(Proxy.NO_PROXY)
        .socketFactory(TunnelSocketFactory(stack))
        .dns(dns)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    init {
        stack.link = wg
    }

    fun start() {
        wg.start()
        // The TCP window stays at its full size whatever UDP buffer the OS
        // gives us. Our receive thread empties that buffer as packets come in,
        // so it only has to ride out short bursts; tying the window to it
        // capped a 40 ms link near 7 Mbit/s with Linux's default buffer. If a
        // burst does overflow it, SACK resends just what was dropped.
        log("receive window ${stack.receiveWindow / 1024} KiB, UDP buffer ${wg.receiveBufferBytes / 1024} KiB")
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        stack.close() // closes the WireGuard session too, wiping its keys
    }
}
