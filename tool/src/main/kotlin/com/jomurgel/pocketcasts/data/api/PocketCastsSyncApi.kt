package com.jomurgel.pocketcasts.data.api

import com.jomurgel.pocketcasts.data.sync.SyncException
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Authorized calls to api.pocketcasts.com plus unauthenticated reads from
 * cache.pocketcasts.com (catalogs) and refresh.pocketcasts.com (new
 * episodes). Every authorized call retries exactly once after a 401 by
 * refreshing through the shared AuthSession.
 */
class PocketCastsSyncApi(
    private val client: HttpClient,
    private val session: AuthSession,
    private val apiBase: String = API_BASE_URL,
    private val cacheBase: String = CACHE_BASE_URL,
    private val refreshBase: String = REFRESH_BASE_URL,
) {

    internal suspend fun podcastList(): PodcastListResponseDto =
        authorizedPost("$apiBase/user/podcast/list", PodcastListRequestDto())

    internal suspend fun inProgress(): InProgressResponseDto =
        authorizedPost("$apiBase/user/in_progress", EmptyRequestDto())

    internal suspend fun upNextSync(request: UpNextSyncRequestDto): UpNextSyncResponseDto =
        authorizedPost("$apiBase/up_next/sync", request)

    internal suspend fun podcastEpisodes(podcastUuid: String): PodcastEpisodesResponseDto =
        authorizedPost("$apiBase/user/podcast/episodes", PodcastEpisodesRequestDto(podcastUuid))

    /** Push archive/starred flags as sync records; response is ignorable. */
    internal suspend fun pushEpisodeRecords(request: SyncUpdateRequestDto) {
        authorizedPostNoContent("$apiBase/user/sync/update", request)
    }

    /** Episode records changed since [SyncUpdateRequestDto.lastModified], plus the next watermark. */
    internal suspend fun syncChanges(request: SyncUpdateRequestDto): SyncUpdateResponseDto =
        authorizedPost("$apiBase/user/sync/update", request)

    /**
     * New episodes for each show after the episode listed for it, from the
     * refresh server the Pocket Casts apps use. Needs no account. The server
     * can answer "poll" while it fetches feeds; that means ask again shortly.
     */
    internal suspend fun podcastUpdates(podcasts: List<String>, lastEpisodes: List<String>): Map<String, List<RefreshEpisodeDto>> {
        repeat(REFRESH_ATTEMPTS) { attempt ->
            val response = guard {
                client.submitForm(
                    url = "$refreshBase/user/update",
                    formParameters = parameters {
                        append("podcasts", podcasts.joinToString(","))
                        append("last_episodes", lastEpisodes.joinToString(","))
                        append("push_on", "false")
                    },
                )
            }
            if (!response.status.isSuccess()) throw SyncException.Server(response.status.value)
            val envelope: RefreshEnvelopeDto = response.parse()
            when (envelope.status) {
                "ok" -> {
                    val updates = envelope.result?.podcastUpdates as? JsonObject ?: return emptyMap()
                    return try {
                        pocketCastsJson.decodeFromJsonElement<Map<String, List<RefreshEpisodeDto>>>(updates)
                    } catch (error: SerializationException) {
                        throw SyncException.Server(response.status.value, "Unreadable response: ${error.message}")
                    }
                }
                "poll" -> if (attempt < REFRESH_ATTEMPTS - 1) delay(if (attempt < 4) 5_000 else 10_000)
                else -> throw SyncException.Server(response.status.value, envelope.message)
            }
        }
        throw SyncException.Server(HttpStatusCode.Accepted.value, "Refresh server still busy")
    }

    /** Push one episode's position/status. Response body is empty. */
    internal suspend fun pushEpisodeProgress(update: EpisodeSyncRequestDto) {
        authorizedPostNoContent("$apiBase/sync/update_episode", update)
    }

    /** Takes the show off the account. Its episodes' state on the server is left alone. */
    internal suspend fun unsubscribe(podcastUuid: String) {
        authorizedPostNoContent("$apiBase/user/podcast/unsubscribe", PodcastUuidRequestDto(podcastUuid))
    }

    /** One episode's show notes as HTML, or null when it has none. Needs no account. */
    internal suspend fun showNotes(episodeUuid: String): String? {
        val response = guard { client.get("$cacheBase/mobile/episode/show_notes/${episodeUuid.encodeURLPathPart()}") }
        if (response.status == HttpStatusCode.NotFound) return null
        if (!response.status.isSuccess()) throw SyncException.Server(response.status.value)
        return response.parse<ShowNotesResponseDto>().showNotes
    }

    internal suspend fun podcastCatalog(podcastUuid: String): CachePodcastResponseDto {
        val response = guard { client.get("$cacheBase/mobile/podcast/full/${podcastUuid.encodeURLPathPart()}") }
        if (!response.status.isSuccess()) {
            throw SyncException.Server(response.status.value)
        }
        return response.parse()
    }

    private suspend inline fun <reified B : Any, reified R> authorizedPost(url: String, requestBody: B): R =
        authorizedCall(url, requestBody).parse()

    private suspend inline fun <reified B : Any> authorizedPostNoContent(url: String, requestBody: B) {
        authorizedCall(url, requestBody)
    }

    /** Returns the successful response; refreshes the token once on a 401. */
    private suspend inline fun <reified B : Any> authorizedCall(url: String, requestBody: B): HttpResponse {
        var bearer = session.bearer() ?: throw SyncException.SignedOut
        var attempt = 0
        while (true) {
            val response = guard {
                client.post(url) {
                    header(HttpHeaders.Authorization, "Bearer $bearer")
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }
            }
            when {
                response.status.isSuccess() -> return response
                response.status == HttpStatusCode.Unauthorized && attempt == 0 -> {
                    attempt++
                    bearer = refreshBearer(bearer)
                }
                else -> throw SyncException.Server(response.status.value)
            }
        }
    }

    private suspend fun refreshBearer(stale: String): String = try {
        session.refreshedBearer(stale)
    } catch (error: AuthError) {
        throw when (error) {
            is AuthError.Network -> SyncException.Network(error)
            is AuthError.Server -> SyncException.Server(error.status, error.message)
            else -> SyncException.SignedOut
        }
    }

    private inline fun guard(block: () -> HttpResponse): HttpResponse = try {
        block()
    } catch (error: IOException) {
        throw SyncException.Network(error)
    }

    private suspend inline fun <reified R> HttpResponse.parse(): R = try {
        body()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw SyncException.Server(status.value, "Unreadable response: ${error.message}")
    }
}

// The Pocket Casts app gives up after six tries, waiting 5s then 10s between them.
private const val REFRESH_ATTEMPTS = 6
