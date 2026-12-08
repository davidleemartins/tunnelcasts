package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.AuthTokens
import com.jomurgel.pocketcasts.data.api.AuthApi
import com.jomurgel.pocketcasts.data.api.AuthSession
import com.jomurgel.pocketcasts.data.api.LoginTokenResponseDto
import com.jomurgel.pocketcasts.data.api.PocketCastsSyncApi
import com.jomurgel.pocketcasts.data.api.pocketCastsHttpClient
import com.jomurgel.pocketcasts.data.db.PlayStatus
import com.jomurgel.pocketcasts.data.sync.PocketCastsSyncBackend
import com.jomurgel.pocketcasts.data.sync.SyncException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.content.TextContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Trimmed from a real refresh.pocketcasts.com/user/update response.
private val UPDATE_JSON = """
{"status":"ok","message":null,"result":{"podcast_updates":{
  "p1":[{"uuid":"n1","url":"https://cdn.test/n1.mp3","website_url":null,"title":"Are They Dead Yet?","slug":"are-they-dead-yet","description":"are-they-dead-yet","dd":null,"duration_in_secs":1633,"file_type":"audio/mpeg","published_at":"2026-12-08 09:00:00","size_in_bytes":26472732,"ep_type":"full","ep_season":0,"ep_number":695}],
  "p2":[{"uuid":"n2","url":"","title":"No audio","duration_in_secs":60,"published_at":"2026-12-07 10:00:00"}]
},"news":null}}
"""

private val POLL_JSON = """{"status":"poll","message":"Still working on it"}"""

private val TEN_NEW_JSON = """
{"status":"ok","message":null,"result":{"podcast_updates":{"p1":[
${(1..10).joinToString(",") { """{"uuid":"n$it","url":"https://cdn.test/n$it.mp3","title":"New $it","duration_in_secs":60,"published_at":"2026-12-0${(it % 9) + 1} 09:00:00"}""" }}
]}}}
"""

// Trimmed from a real api.pocketcasts.com/user/sync/update response: int64s arrive as strings.
private val SYNC_CHANGES_JSON = """
{"lastModified":"1796756163009","records":[
  {"episode":{"uuid":"e1","podcastUuid":"p1","playingStatus":3,"playingStatusModified":"1796756000000","playedUpTo":"1800","playedUpToModified":"1796756000000"}},
  {"episode":{"uuid":"e2","podcastUuid":"p1","isDeleted":true,"isDeletedModified":"1796756000000"}},
  {"episode":{"uuid":"e3","podcastUuid":"p2","starred":false,"starredModified":"1796756000000","duration":"2517","durationModified":"1756977389357","deselectedChapters":""}},
  {"podcast":{"uuid":"p1","subscribed":true}},
  {"folder":{"folderUuid":"f1","name":"Murder"}}
]}
"""

private fun jsonHeaders() = headersOf("Content-Type", "application/json")

private class StaticAuthApi : AuthApi {
    override suspend fun login(email: String, password: String) = error("not under test")
    override suspend fun refresh(refreshToken: String) = LoginTokenResponseDto(accessToken = "fresh-token")
}

private fun backendWith(engine: MockEngine): PocketCastsSyncBackend {
    val api = PocketCastsSyncApi(
        client = pocketCastsHttpClient(engine),
        session = AuthSession(FakeTokenStore(AuthTokens("token-1", "refresh-1", "jo@example.com", "u1")), StaticAuthApi()),
        apiBase = "https://api.test",
        cacheBase = "https://cache.test",
        refreshBase = "https://refresh.test",
    )
    return PocketCastsSyncBackend(api)
}

class IncrementalSyncBackendTest {

    @Test
    fun `new episodes are asked for with each show's newest known episode, in matching order`() = runTest {
        var form: Map<String, String> = emptyMap()
        val engine = MockEngine { request ->
            assertEquals("refresh.test", request.url.host)
            assertEquals("/user/update", request.url.encodedPath)
            assertNull(request.headers["Authorization"])
            val params = (request.body as FormDataContent).formData
            form = params.names().associateWith { params[it].orEmpty() }
            respond(UPDATE_JSON, HttpStatusCode.OK, jsonHeaders())
        }
        backendWith(engine).fetchNewEpisodes(linkedMapOf("p1" to "old1", "p2" to "old2", "p3" to "old3"))

        assertEquals("p1,p2,p3", form["podcasts"])
        assertEquals("old1,old2,old3", form["last_episodes"])
        assertEquals("false", form["push_on"])
        // Only what the endpoint needs: no copied device fields.
        assertEquals(setOf("podcasts", "last_episodes", "push_on"), form.keys)
    }

    @Test
    fun `new episodes parse, drop audio-less ones, and read times as UTC`() = runTest {
        val engine = MockEngine { respond(UPDATE_JSON, HttpStatusCode.OK, jsonHeaders()) }
        val updates = backendWith(engine).fetchNewEpisodes(mapOf("p1" to "old1", "p2" to "old2", "p3" to "old3"))

        val p1 = updates.getValue("p1")
        assertTrue(p1.complete)
        assertEquals(listOf("n1"), p1.episodes.map { it.uuid })
        assertEquals("p1", p1.episodes[0].podcastUuid)
        assertEquals(1633, p1.episodes[0].durationSec)
        assertEquals(1_796_720_400_000, p1.episodes[0].publishedAtMs)
        assertEquals(emptyList(), updates.getValue("p2").episodes)
        // Nothing new for p3: the server leaves it out.
        assertNull(updates["p3"])
    }

    @Test
    fun `a show that comes back at the server's cap is marked incomplete`() = runTest {
        val engine = MockEngine { respond(TEN_NEW_JSON, HttpStatusCode.OK, jsonHeaders()) }
        val updates = backendWith(engine).fetchNewEpisodes(mapOf("p1" to "old1"))
        assertEquals(10, updates.getValue("p1").episodes.size)
        assertFalse(updates.getValue("p1").complete)
    }

    @Test
    fun `new episodes go out in batches of at most 100 shows`() = runTest {
        val batchSizes = mutableListOf<Int>()
        val engine = MockEngine { request ->
            val params = (request.body as FormDataContent).formData
            batchSizes += params["podcasts"].orEmpty().split(",").size
            respond("""{"status":"ok","result":{"podcast_updates":{}}}""", HttpStatusCode.OK, jsonHeaders())
        }
        backendWith(engine).fetchNewEpisodes((1..230).associate { "p$it" to "e$it" })
        assertEquals(listOf(100, 100, 30), batchSizes)
    }

    @Test
    fun `a poll response is retried until the result is ready`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            respond(if (calls < 3) POLL_JSON else UPDATE_JSON, HttpStatusCode.OK, jsonHeaders())
        }
        val updates = backendWith(engine).fetchNewEpisodes(mapOf("p1" to "old1"))
        assertEquals(3, calls)
        assertEquals(listOf("n1"), updates.getValue("p1").episodes.map { it.uuid })
    }

    @Test
    fun `polling gives up after six tries`() = runTest {
        var calls = 0
        val engine = MockEngine { calls++; respond(POLL_JSON, HttpStatusCode.OK, jsonHeaders()) }
        assertFailsWith<SyncException.Server> { backendWith(engine).fetchNewEpisodes(mapOf("p1" to "old1")) }
        assertEquals(6, calls)
    }

    @Test
    fun `a non-ok status fails the call`() = runTest {
        val engine = MockEngine { respond("""{"status":"error","message":"nope"}""", HttpStatusCode.OK, jsonHeaders()) }
        assertFailsWith<SyncException.Server> { backendWith(engine).fetchNewEpisodes(mapOf("p1" to "old1")) }
    }

    @Test
    fun `no shows means no request`() = runTest {
        val engine = MockEngine { error("should not be called") }
        assertEquals(emptyMap(), backendWith(engine).fetchNewEpisodes(emptyMap()))
    }

    @Test
    fun `episode changes are read since the watermark and keep only the fields that were sent`() = runTest {
        var body = ""
        val engine = MockEngine { request ->
            assertEquals("/user/sync/update", request.url.encodedPath)
            assertEquals("Bearer token-1", request.headers["Authorization"])
            body = (request.body as TextContent).text
            respond(SYNC_CHANGES_JSON, HttpStatusCode.OK, jsonHeaders())
        }
        val result = backendWith(engine).fetchEpisodeChanges(sinceMs = 1_796_000_000_000)

        assertTrue(body.contains(""""lastModified":1796000000000"""))
        assertTrue(body.contains(""""records":[]"""))
        assertEquals(1_796_756_163_009, result.watermarkMs)
        assertEquals(3, result.changes.size)

        val byUuid = result.changes.associateBy { it.uuid }
        byUuid.getValue("e1").let {
            assertEquals(PlayStatus.COMPLETE, it.playStatus)
            assertEquals(1800L, it.positionSec)
            assertNull(it.archived)
            assertNull(it.starred)
        }
        byUuid.getValue("e2").let {
            assertEquals(true, it.archived)
            assertNull(it.playStatus)
            assertNull(it.positionSec)
        }
        assertEquals(false, byUuid.getValue("e3").starred)
    }

    @Test
    fun `an empty change set still moves the watermark`() = runTest {
        val engine = MockEngine { respond("""{"lastModified":"1796756163009","records":[]}""", HttpStatusCode.OK, jsonHeaders()) }
        val result = backendWith(engine).fetchEpisodeChanges(1)
        assertEquals(1_796_756_163_009, result.watermarkMs)
        assertEquals(emptyList(), result.changes)
    }
}
