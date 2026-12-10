package com.jomurgel.pocketcasts.ui

import com.jomurgel.pocketcasts.data.BadgeMode
import com.jomurgel.pocketcasts.data.PodcastSort
import com.jomurgel.pocketcasts.data.QueueItem
import com.jomurgel.pocketcasts.data.db.EpisodeEntity
import com.jomurgel.pocketcasts.data.db.PodcastBadgeStats
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What sits across from a label on Home. [highlighted] is the full-colour text with the new dot. */
data class IndexValue(val text: String, val highlighted: Boolean = false)

/**
 * Follows the badge setting, so Home and the Podcasts list agree. With nothing
 * to flag it counts the shows instead of saying zero.
 */
fun podcastsValue(mode: BadgeMode, showCount: Int, stats: List<PodcastBadgeStats>): IndexValue {
    val flagged = when (mode) {
        BadgeMode.OFF -> null
        BadgeMode.UNFINISHED -> stats.sumOf { it.unfinished }.takeIf { it > 0 }?.let { "$it UNFINISHED" }
        BadgeMode.LATEST -> stats.count { it.latestUnplayed }.takeIf { it > 0 }?.let { "$it NEW" }
    }
    return flagged?.let { IndexValue(it, highlighted = true) } ?: IndexValue(showCount.toString())
}

fun timeLeftSec(episode: EpisodeEntity): Long = (episode.durationSec - episode.positionSec).coerceAtLeast(0)

/**
 * What's queued after the episode playing. An episode queued on another
 * device that isn't stored here has no known length, so it counts as nothing.
 */
fun upNextTimeLeftSec(queue: List<QueueItem>, episodes: Map<String, EpisodeEntity>): Long =
    queue.drop(1).sumOf { item -> episodes[item.episodeUuid]?.let(::timeLeftSec) ?: 0 }

fun upNextValue(queue: List<QueueItem>, episodes: Map<String, EpisodeEntity>): IndexValue {
    val upcoming = (queue.size - 1).coerceAtLeast(0)
    if (upcoming == 0) return IndexValue("0")
    val left = knownDuration(upNextTimeLeftSec(queue, episodes)) ?: return IndexValue("$upcoming")
    return IndexValue("$upcoming · ${left.uppercase()}")
}

fun downloadsValue(bytes: Long): IndexValue = IndexValue(if (bytes <= 0) "0" else formatBytes(bytes))

fun inProgressSummary(episodes: List<EpisodeEntity>): String {
    if (episodes.isEmpty()) return NO_EPISODES
    val left = formatDuration(episodes.sumOf(::timeLeftSec)).uppercase()
    return "${episodeCount(episodes.size)} · $left LEFT"
}

fun starredSummary(count: Int): String = if (count == 0) NO_EPISODES else episodeCount(count)

fun downloadsSummary(count: Int, bytes: Long): String =
    if (count == 0) NO_EPISODES else "${episodeCount(count)} · ${formatBytes(bytes)}"

fun podcastsSummary(sort: PodcastSort, showCount: Int): String =
    "${sort.label.uppercase()} · $showCount ${if (showCount == 1) "SHOW" else "SHOWS"}"

private fun episodeCount(count: Int) = "$count ${if (count == 1) "EPISODE" else "EPISODES"}"

private const val NO_EPISODES = "NO EPISODES"

/** "Synced 2 min ago", or null before the first clean refresh. */
fun syncedLabel(refreshedAt: Long?, now: Long): String? {
    refreshedAt ?: return null
    val minutes = ((now - refreshedAt) / 60_000).coerceAtLeast(0)
    return when {
        minutes < 1 -> "Synced just now"
        minutes < 60 -> "Synced $minutes min ago"
        minutes < 24 * 60 -> "Synced ${minutes / 60} hr ago"
        else -> "Synced ${shortDate(refreshedAt, now)}"
    }
}

/** 1.2× and 1× rather than 1.2x and 1.0x. */
fun formatSpeed(speed: Float): String =
    if (speed == speed.toLong().toFloat()) "${speed.toLong()}×" else "$speed×"

private val THIS_YEAR = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val OTHER_YEAR = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

/** "Dec 8", or "Dec 8, 2019" when it isn't this year. */
internal fun shortDate(
    epochMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val date = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
    val sameYear = date.year == Instant.ofEpochMilli(nowMs).atZone(zone).year
    return (if (sameYear) THIS_YEAR else OTHER_YEAR).format(date)
}

/** A length, or nothing when the feed didn't give one: "0s" reads as a real length. */
internal fun knownDuration(durationSec: Long): String? = durationSec.takeIf { it > 0 }?.let(::formatDuration)

/** "Oct 2 · 1h 5m" under a starred episode. */
internal fun starredLine(episode: EpisodeEntity): String =
    listOfNotNull(shortDate(episode.publishedAt), knownDuration(episode.durationSec)).joinToString(" · ")

/** "1h 5m · 62 MB" under a download. */
internal fun downloadLine(episode: EpisodeEntity, bytes: Long): String =
    listOfNotNull(knownDuration(episode.durationSec), formatBytes(bytes)).joinToString(" · ")

internal fun formatDuration(totalSec: Long): String {
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m"
        else -> "${totalSec}s"
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> "%.0f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000 -> "%.0f KB".format(bytes / 1_000.0)
    else -> "$bytes B"
}

/**
 * A show's author, unless it only repeats the show's name, as plenty of
 * feeds do. Compared on letters and digits, so "Don‘t" and "Don’t" match.
 */
fun showByline(author: String, title: String): String? {
    fun key(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()
    return author.takeIf { it.isNotBlank() && key(it) != key(title) }
}
