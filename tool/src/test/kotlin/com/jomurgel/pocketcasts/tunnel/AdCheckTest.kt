package com.jomurgel.pocketcasts.tunnel

import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdCheckTest {
    private val file = File("unused.mp3")

    // The length comparison

    @Test
    fun aFileMuchLongerThanListedHasAds() {
        assertEquals(AdResult.HAS_ADS, AdCheck.compare(fileMs = 2_300_000, listedMs = 2_240_180))
    }

    @Test
    fun theMarginItselfIsStillAdFree() {
        assertEquals(AdResult.AD_FREE, AdCheck.compare(fileMs = 2_245_180, listedMs = 2_240_180))
        assertEquals(AdResult.HAS_ADS, AdCheck.compare(fileMs = 2_245_181, listedMs = 2_240_180))
    }

    @Test
    fun aFileTheSameLengthOrShorterIsAdFree() {
        assertEquals(AdResult.AD_FREE, AdCheck.compare(2_240_180, 2_240_180))
        assertEquals(AdResult.AD_FREE, AdCheck.compare(2_239_000, 2_240_180))
        assertEquals(AdResult.AD_FREE, AdCheck.compare(1_000, 2_240_180))
    }

    // Finding the episode number

    @Test
    fun spreakerAddressesGiveTheEpisodeNumber() {
        for (url in listOf(
            "https://api.spreaker.com/download/episode/7760317/some_title.mp3",
            "https://api.spreaker.com/episode/7760317",
            "https://api.spreaker.com/v2/episodes/7760317/download.mp3",
            "https://api.spreaker.com/v2/episodes/7760317/play.mp3?dl=true",
            "https://API.SPREAKER.COM/V2/EPISODES/7760317/DOWNLOAD.MP3",
            "https://www.spreaker.com/episode/7760317",
            "http://api.spreaker.com/v2/episodes/7760317#t=10",
            "https://dts.podtrac.com/redirect.mp3/api.spreaker.com/download/episode/7760317/x.mp3",
            "https://pdst.fm/e/chrt.fm/track/ABC/api.spreaker.com/v2/episodes/7760317/download.mp3",
        )) {
            assertEquals("7760317", AdCheck.spreakerEpisodeId(url), url)
        }
    }

    @Test
    fun otherAddressesGiveNothing() {
        for (url in listOf(
            "https://cdn.example/7760317.mp3",
            "https://notspreaker.com/v2/episodes/7760317/download.mp3",
            "https://spreaker.com.evil.example/v2/episodes/7760317",
            "https://api.spreaker.com/v2/shows/7760317/episodes",
            "https://api.spreaker.com/v2/episodes/7760317abc/download.mp3",
            "https://api.spreaker.com/v2/episodes/",
            "https://example.com/?u=spreaker.com/v2/episodes/123x",
            "not a url",
            "",
        )) {
            assertNull(AdCheck.spreakerEpisodeId(url), url)
        }
    }

    @Test
    fun theFinalAddressWinsAndEarlierOnesAreTheFallback() {
        // Final address first, as Tunnel.fetch reports them.
        assertEquals(
            "222",
            AdCheck.spreakerEpisodeId(
                listOf("https://api.spreaker.com/v2/episodes/222/download.mp3", "https://api.spreaker.com/v2/episodes/111/download.mp3"),
            ),
        )
        // A CDN final address has no number, so the redirect before it gives one.
        assertEquals(
            "7760317",
            AdCheck.spreakerEpisodeId(
                listOf("https://cdn.example/audio/abc.mp3", "https://api.spreaker.com/download/episode/7760317/x.mp3", "https://feeds.example/e1"),
            ),
        )
        assertNull(AdCheck.spreakerEpisodeId(listOf("https://cdn.example/a.mp3", "https://feeds.example/e1")))
        assertNull(AdCheck.spreakerEpisodeId(emptyList<String>()))
    }

    // Reading Spreaker's answer

    @Test
    fun theListedLengthComesFromResponseEpisodeDuration() {
        val body = """{"response":{"episode":{"episode_id":7760317,"title":"x","duration":2240180,"show":{"show_id":1}}}}"""
        assertEquals(2_240_180L, AdCheck.parseListedDuration(body))
    }

    @Test
    fun aMissingOrNullLengthIsNull() {
        assertNull(AdCheck.parseListedDuration("""{"response":{"episode":{"duration":null}}}"""))
        assertNull(AdCheck.parseListedDuration("""{"response":{"episode":{"title":"live"}}}"""))
        assertNull(AdCheck.parseListedDuration("""{"response":{"episode":{"duration":0}}}"""))
        assertNull(AdCheck.parseListedDuration("""{"response":{"error":{"code":404}}}"""))
        assertNull(AdCheck.parseListedDuration("""{"response":{"episode":{"duration":"soon"}}}"""))
        assertNull(AdCheck.parseListedDuration("[]"))
    }

    // The whole check

    private class Run(
        val listed: suspend (String) -> Long? = { 2_240_180 },
        val measured: suspend (File) -> Long? = { 2_241_000 },
    ) {
        val asked = mutableListOf<String>()
        val records = mutableListOf<Pair<String, AdCheckRecord?>>()
        val logs = mutableListOf<String>()
        val check = AdCheck(
            listedDurationMs = { asked += it; listed(it) },
            fileDurationMs = measured,
            record = { uuid, record -> records += uuid to record },
            log = { logs += it },
        )
    }

    private val spreaker = listOf("https://cdn.example/x.mp3", "https://api.spreaker.com/v2/episodes/7760317/download.mp3")

    @Test
    fun anAdFreeDownloadIsRecordedAndLoggedWithBothLengths() = runBlocking {
        val run = Run()
        val outcome = run.check.run("e1", spreaker, file)

        assertEquals(AdCheckRecord(AdResult.AD_FREE, 2_241_000, 2_240_180), outcome)
        assertEquals(listOf("7760317"), run.asked)
        assertEquals(listOf<Pair<String, AdCheckRecord?>>("e1" to outcome), run.records)
        assertEquals(listOf("Ad check for episode e1: file 2241000 ms, listed 2240180 ms, AD_FREE"), run.logs)
    }

    @Test
    fun aLongerDownloadHasAds() = runBlocking {
        val run = Run(measured = { 2_400_000 })
        assertEquals(AdResult.HAS_ADS, run.check.run("e1", spreaker, file).result)
        assertTrue(run.logs.single().endsWith("HAS_ADS"))
    }

    @Test
    fun aNonSpreakerEpisodeIsNotCheckedAndNothingIsAsked() = runBlocking {
        val run = Run()
        val outcome = run.check.run("e1", listOf("https://cdn.example/x.mp3"), file)

        assertEquals(AdCheckRecord(AdResult.NOT_CHECKED, reason = "not a Spreaker episode"), outcome)
        assertTrue(run.asked.isEmpty())
        assertEquals(listOf<Pair<String, AdCheckRecord?>>("e1" to outcome), run.records)
        assertEquals("Ad check for episode e1: file ? ms, listed ? ms, NOT_CHECKED (not a Spreaker episode)", run.logs.single())
    }

    @Test
    fun spreakerFailingMeansNotChecked() = runBlocking {
        val failed = Run(listed = { throw IOException("HTTP 503") }).check.run("e1", spreaker, file)
        assertEquals(AdCheckRecord(AdResult.NOT_CHECKED, reason = "couldn't get the listed length"), failed)

        val none = Run(listed = { null }).check.run("e1", spreaker, file)
        assertEquals(AdCheckRecord(AdResult.NOT_CHECKED, reason = "no listed length"), none)
    }

    @Test
    fun anUnreadableFileMeansNotChecked() = runBlocking {
        val unreadable = Run(measured = { null }).check.run("e1", spreaker, file)
        assertEquals(AdCheckRecord(AdResult.NOT_CHECKED, listedMs = 2_240_180, reason = "couldn't read the file's length"), unreadable)

        val broken = Run(measured = { throw IllegalStateException("bad file") }).check.run("e1", spreaker, file)
        assertEquals(AdResult.NOT_CHECKED, broken.result)
    }

    @Test
    fun clearingForgetsTheOutcome() = runBlocking {
        val run = Run()
        run.check.clear("e1")
        assertEquals(listOf<Pair<String, AdCheckRecord?>>("e1" to null), run.records)
    }

    // Storing the outcome

    @Test
    fun recordsSurviveTheStore() {
        for (record in listOf(
            AdCheckRecord(AdResult.HAS_ADS, 2_400_000, 2_240_180),
            AdCheckRecord(AdResult.AD_FREE, 2_241_000, 2_240_180),
            AdCheckRecord(AdResult.NOT_CHECKED, reason = "not a Spreaker episode"),
            AdCheckRecord(AdResult.NOT_CHECKED, listedMs = 5, reason = "couldn't read the file's length"),
        )) {
            assertEquals(record, AdCheckRecord.decode(record.encode()))
        }
        assertNull(AdCheckRecord.decode(""))
        assertNull(AdCheckRecord.decode("MAYBE|1|2|"))
        assertNull(AdCheckRecord.decode("HAS_ADS|1"))
    }
}
