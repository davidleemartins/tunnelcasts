package com.jomurgel.pocketcasts.data

import android.database.sqlite.SQLiteException
import com.jomurgel.pocketcasts.data.db.ShowNotesDao
import com.jomurgel.pocketcasts.data.db.ShowNotesEntity
import com.jomurgel.pocketcasts.data.sync.SyncException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** What the episode screen has to show under SHOW NOTES. */
sealed interface ShowNotes {
    data object Loading : ShowNotes

    /** Paragraphs of plain text, in order. */
    data class Text(val paragraphs: List<String>) : ShowNotes

    /** The feed gave this episode no notes. */
    data object None : ShowNotes

    /** Nothing saved, and they couldn't be fetched. */
    data object Unavailable : ShowNotes
}

/**
 * Notes are saved as plain text once fetched, so an episode opened offline
 * still has them. Saved notes show straight away; they're fetched again when
 * missing or a week old, and a failed fetch leaves the saved copy standing.
 */
class ShowNotesRepository(
    private val dao: ShowNotesDao,
    /** The notes as HTML, or null when the episode has none. Throws [SyncException] when it can't ask. */
    private val fetch: suspend (episodeUuid: String) -> String?,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    fun notes(episodeUuid: String): Flow<ShowNotes> = flow {
        val saved = dao.get(episodeUuid)
        emit(saved?.let { showNotesOf(it.text) } ?: ShowNotes.Loading)
        if (saved != null && now() - saved.fetchedAt < MAX_AGE_MS) return@flow

        val html = try {
            fetch(episodeUuid)
        } catch (_: SyncException) {
            if (saved == null) emit(ShowNotes.Unavailable)
            return@flow
        }
        val text = html?.let(::showNotesText).orEmpty()
        try {
            dao.upsert(ShowNotesEntity(episodeUuid, text, now()))
        } catch (_: SQLiteException) {
            // The episode went (its show was unsubscribed) while the notes were on their way.
        }
        emit(showNotesOf(text))
    }
}

private fun showNotesOf(text: String): ShowNotes =
    if (text.isBlank()) ShowNotes.None else ShowNotes.Text(text.split("\n\n"))

private const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L

private val DROPPED = Regex("<(script|style)\\b[^>]*>.*?</\\1\\s*>|<!--.*?-->", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val LINE_BREAK = Regex("<br\\b[^>]*>", RegexOption.IGNORE_CASE)
private val LIST_ITEM = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
private val BLOCK = Regex(
    "</?(p|div|h[1-6]|ul|ol|li|blockquote|pre|table|tr|section|article|header|footer|hr)\\b[^>]*>",
    RegexOption.IGNORE_CASE,
)
private val TAG = Regex("<[^>]*>")
private val ENTITY = Regex("&(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);")
private val SPACES = Regex("[ \\t\\u000B\\f\\r\\u00A0]+")
private val GAPS = Regex("\n{3,}")

private val NAMED_ENTITIES = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
    "ndash" to "–", "mdash" to "—", "hellip" to "…", "lsquo" to "‘", "rsquo" to "’",
    "ldquo" to "“", "rdquo" to "”", "bull" to "•", "middot" to "·", "copy" to "©", "reg" to "®", "trade" to "™",
)

/**
 * Show notes as plain text: block elements become paragraphs (separated by a
 * blank line), <br> a line break, list items bullets. Links keep their text
 * and lose the address; scripts and styles go entirely.
 */
fun showNotesText(html: String): String {
    val text = html
        .replace(DROPPED, "")
        .replace(LINE_BREAK, "\n")
        .replace(LIST_ITEM, "\n\n• ")
        .replace(BLOCK, "\n\n")
        .replace(TAG, "")
        .replace(ENTITY) { decodeEntity(it.groupValues[1]) ?: it.value }
    return text
        .lines()
        .joinToString("\n") { it.replace(SPACES, " ").trim() }
        .replace(GAPS, "\n\n")
        .trim()
}

private fun decodeEntity(name: String): String? = when {
    name.startsWith("#x") || name.startsWith("#X") -> name.drop(2).toIntOrNull(16)?.let(::codePoint)
    name.startsWith("#") -> name.drop(1).toIntOrNull()?.let(::codePoint)
    else -> NAMED_ENTITIES[name.lowercase()]
}

private fun codePoint(value: Int): String? =
    if (Character.isValidCodePoint(value)) String(Character.toChars(value)) else null
