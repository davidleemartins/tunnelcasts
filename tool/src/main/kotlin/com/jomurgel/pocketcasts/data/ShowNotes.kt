package com.jomurgel.pocketcasts.data

import android.database.sqlite.SQLiteException
import com.jomurgel.pocketcasts.data.db.ShowNotesDao
import com.jomurgel.pocketcasts.data.db.ShowNotesEntity
import com.jomurgel.pocketcasts.data.sync.SyncException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** What the episode screen has to show under SHOW NOTES. */
sealed interface ShowNotes {
    data object Loading : ShowNotes

    /** The notes' paragraphs, headings and list items, in order. */
    data class Text(val blocks: List<NoteBlock>) : ShowNotes

    /** The feed gave this episode no notes. */
    data object None : ShowNotes

    /** Nothing saved, and they couldn't be fetched. */
    data object Unavailable : ShowNotes
}

/** A run of text in one style. A "\n" in [text] is a line break. */
@Serializable
data class NoteSpan(val text: String, val bold: Boolean = false, val italic: Boolean = false)

/** A paragraph, a heading, or a list item with its [marker] ("•" or "3."). */
@Serializable
data class NoteBlock(val spans: List<NoteSpan>, val marker: String? = null, val heading: Boolean = false) {
    val text: String get() = spans.joinToString("") { it.text }
}

/**
 * Notes are saved, already broken into blocks, once fetched, so an episode
 * opened offline still has them. Saved notes show straight away; they're
 * fetched again when missing or a week old, and a failed fetch leaves the
 * saved copy standing.
 */
class ShowNotesRepository(
    private val dao: ShowNotesDao,
    /** The notes as HTML, or null when the episode has none. Throws [SyncException] when it can't ask. */
    private val fetch: suspend (episodeUuid: String) -> String?,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    fun notes(episodeUuid: String): Flow<ShowNotes> = flow {
        val saved = dao.get(episodeUuid)
        emit(saved?.let { showNotesOf(savedBlocks(it.text)) } ?: ShowNotes.Loading)
        if (saved != null && now() - saved.fetchedAt < MAX_AGE_MS) return@flow

        val html = try {
            fetch(episodeUuid)
        } catch (_: SyncException) {
            if (saved == null) emit(ShowNotes.Unavailable)
            return@flow
        }
        val blocks = html?.let(::showNotesBlocks).orEmpty()
        try {
            dao.upsert(ShowNotesEntity(episodeUuid, if (blocks.isEmpty()) "" else notesJson.encodeToString(blockList, blocks), now()))
        } catch (_: SQLiteException) {
            // The episode went (its show was unsubscribed) while the notes were on their way.
        }
        emit(showNotesOf(blocks))
    }
}

private fun showNotesOf(blocks: List<NoteBlock>): ShowNotes =
    if (blocks.isEmpty()) ShowNotes.None else ShowNotes.Text(blocks)

private val notesJson = Json { ignoreUnknownKeys = true }
private val blockList = ListSerializer(NoteBlock.serializer())

/** Older builds saved notes as plain text, which reads back as plain text until the weekly refetch. */
private fun savedBlocks(text: String): List<NoteBlock> {
    if (text.isBlank()) return emptyList()
    if (!text.startsWith("[")) return showNotesBlocks(text)
    return try {
        notesJson.decodeFromString(blockList, text)
    } catch (_: SerializationException) {
        showNotesBlocks(text)
    } catch (_: IllegalArgumentException) {
        showNotesBlocks(text)
    }
}

private const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L

private val DROPPED = Regex("<(script|style)\\b[^>]*>.*?</\\1\\s*>|<!--.*?-->", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val TAG = Regex("<(/?)([a-zA-Z][a-zA-Z0-9]*)\\b[^>]*>")
private val ENTITY = Regex("&(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);")
private val WHITESPACE = Regex("[\\s\\u00A0]+")
private val BLANK_LINES = Regex("\\n[ \\t]*\\n\\s*")
private val SPACED_BREAK = Regex(" *\n *")
private val SPACES = Regex("[ \\t\\u000B\\f\\r\\u00A0]+")

private val BLOCK_TAGS = setOf(
    "p", "div", "blockquote", "pre", "table", "tr", "section", "article", "header", "footer", "hr", "dl", "dt", "dd",
)
private val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")

private val NAMED_ENTITIES = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
    "ndash" to "–", "mdash" to "—", "hellip" to "…", "lsquo" to "‘", "rsquo" to "’",
    "ldquo" to "“", "rdquo" to "”", "bull" to "•", "middot" to "·", "copy" to "©", "reg" to "®", "trade" to "™",
)

/**
 * Show notes broken into blocks the phone can draw without a browser:
 * paragraphs, headings, and list items (numbered for <ol>), with bold and
 * italic kept and <br> as a line break. Links keep their text and lose the
 * address, since there's nowhere to open them. Notes with no tags at all are
 * plain text, where a blank line starts a paragraph and a newline is a break.
 */
fun showNotesBlocks(html: String): List<NoteBlock> {
    val source = html.replace(DROPPED, "")
    return if (TAG.containsMatchIn(source)) NotesBuilder().apply { read(source) }.blocks else plainBlocks(source)
}

private fun plainBlocks(text: String): List<NoteBlock> =
    decodeEntities(text).replace("\r\n", "\n").split(BLANK_LINES).mapNotNull { paragraph ->
        val lines = paragraph.lines().map { it.replace(SPACES, " ").trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) null else NoteBlock(listOf(NoteSpan(lines.joinToString("\n"))))
    }

private class NotesBuilder {
    val blocks = mutableListOf<NoteBlock>()
    private val spans = mutableListOf<NoteSpan>()
    private var marker: String? = null
    private var heading = false
    private var bold = 0
    private var italic = 0

    /** One counter per open list; null for a bulleted one. */
    private val lists = ArrayDeque<IntArray?>()

    fun read(source: String) {
        var at = 0
        TAG.findAll(source).forEach { tag ->
            text(source.substring(at, tag.range.first))
            at = tag.range.last + 1
            this.tag(tag.groupValues[2].lowercase(), closing = tag.groupValues[1] == "/")
        }
        text(source.substring(at))
        flush()
    }

    private fun text(raw: String) {
        val text = decodeEntities(raw).replace(WHITESPACE, " ")
        // Whitespace runs on across tags, as it would in a browser: "a <b> b</b>" has one space.
        val before = spans.lastOrNull()?.text
        val joined = if (before == null || before.endsWith(" ") || before.endsWith("\n")) text.trimStart(' ') else text
        if (joined.isNotEmpty()) add(joined)
    }

    private fun add(text: String) {
        val style = NoteSpan(text, bold = bold > 0 || heading, italic = italic > 0)
        val last = spans.lastOrNull()
        if (last != null && last.bold == style.bold && last.italic == style.italic) {
            spans[spans.lastIndex] = last.copy(text = last.text + text)
        } else {
            spans += style
        }
    }

    private fun tag(name: String, closing: Boolean) {
        when (name) {
            "b", "strong" -> bold = (bold + if (closing) -1 else 1).coerceAtLeast(0)
            "i", "em", "cite" -> italic = (italic + if (closing) -1 else 1).coerceAtLeast(0)
            "br" -> add("\n")
            "ul", "ol" -> {
                flush()
                if (closing) lists.removeLastOrNull() else lists.addLast(if (name == "ol") intArrayOf(0) else null)
            }
            "li" -> {
                flush()
                if (!closing) {
                    val counter = lists.lastOrNull()
                    marker = if (counter != null) "${++counter[0]}." else "•"
                }
            }
            in HEADINGS -> {
                flush()
                heading = !closing
            }
            in BLOCK_TAGS -> flush()
        }
    }

    /** Ends the block being built, trimmed, and drops it if there's nothing in it. */
    private fun flush() {
        val trimmed = trim(spans)
        if (trimmed.isNotEmpty()) blocks += NoteBlock(trimmed, marker = marker, heading = heading)
        spans.clear()
        marker = null
    }
}

/** Spaces at either end of a block, or either side of a line break, go. */
private fun trim(spans: List<NoteSpan>): List<NoteSpan> {
    val cleaned = spans.map { span ->
        span.copy(text = span.text.replace(SPACED_BREAK, "\n"))
    }.toMutableList()
    while (cleaned.isNotEmpty()) {
        val first = cleaned.first().copy(text = cleaned.first().text.trimStart())
        if (first.text.isEmpty()) cleaned.removeAt(0) else { cleaned[0] = first; break }
    }
    while (cleaned.isNotEmpty()) {
        val last = cleaned.last().copy(text = cleaned.last().text.trimEnd())
        if (last.text.isEmpty()) cleaned.removeAt(cleaned.lastIndex) else { cleaned[cleaned.lastIndex] = last; break }
    }
    return cleaned.filter { it.text.isNotEmpty() }
}

private fun decodeEntities(text: String): String =
    text.replace(ENTITY) { decodeEntity(it.groupValues[1]) ?: it.value }

private fun decodeEntity(name: String): String? = when {
    name.startsWith("#x") || name.startsWith("#X") -> name.drop(2).toIntOrNull(16)?.let(::codePoint)
    name.startsWith("#") -> name.drop(1).toIntOrNull()?.let(::codePoint)
    else -> NAMED_ENTITIES[name.lowercase()]
}

private fun codePoint(value: Int): String? =
    if (Character.isValidCodePoint(value)) String(Character.toChars(value)) else null
