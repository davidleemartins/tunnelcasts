package com.jomurgel.pocketcasts.data

import android.database.sqlite.SQLiteException
import com.jomurgel.pocketcasts.data.db.ShowNotesDao
import com.jomurgel.pocketcasts.data.db.ShowNotesEntity
import com.jomurgel.pocketcasts.data.sync.SyncException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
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
        // Parsing and decoding stay off the main thread; notes can run to tens of KB.
        .flowOn(Dispatchers.Default)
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

/** Longer notes are cut here: a feed's notes are the publisher's, and nobody reads past this on a phone. */
private const val MAX_HTML_CHARS = 128_000

/** Elements dropped with everything inside them. */
private val SKIPPED = setOf("script", "style")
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
    val tokens = tokenize(html.take(MAX_HTML_CHARS))
    if (tokens.none { it is Token.Tag }) return plainBlocks(tokens.joinToString("") { (it as Token.Text).text })
    return NotesBuilder().apply { tokens.forEach(::read); finish() }.blocks
}

private sealed interface Token {
    data class Text(val text: String) : Token
    data class Tag(val name: String, val closing: Boolean) : Token
}

/**
 * Splits HTML into text and tags in one pass. Nothing is ever scanned twice,
 * so hostile input (thousands of "<a" that never close) costs as much as any
 * other text of its length. A "<" that doesn't start a tag is text; comments,
 * scripts and styles are dropped, up to their end or the end of the notes.
 */
private fun tokenize(html: String): List<Token> {
    val tokens = mutableListOf<Token>()
    val text = StringBuilder()
    fun flushText() {
        if (text.isNotEmpty()) tokens += Token.Text(text.toString())
        text.clear()
    }
    var i = 0
    val n = html.length
    while (i < n) {
        val lt = html.indexOf('<', i)
        if (lt < 0) {
            text.append(html, i, n)
            break
        }
        text.append(html, i, lt)
        if (html.startsWith("<!--", lt)) {
            val end = html.indexOf("-->", lt + 4)
            i = if (end < 0) n else end + 3
            continue
        }
        // The tag runs to the next ">", unless another "<" comes first: then this one was just text.
        var end = lt + 1
        while (end < n && html[end] != '>' && html[end] != '<') end++
        if (end >= n || html[end] == '<') {
            text.append(html, lt, end)
            i = end
            continue
        }
        val closing = html.getOrNull(lt + 1) == '/'
        val nameStart = if (closing) lt + 2 else lt + 1
        var nameEnd = nameStart
        while (nameEnd < end && html[nameEnd].isLetterOrDigit()) nameEnd++
        if (nameEnd == nameStart || !html[nameStart].isLetter()) {
            text.append(html, lt, end + 1)
            i = end + 1
            continue
        }
        val name = html.substring(nameStart, nameEnd).lowercase()
        i = end + 1
        if (!closing && name in SKIPPED) {
            val close = html.indexOf("</$name", i, ignoreCase = true)
            i = if (close < 0) n else (html.indexOf('>', close).takeIf { it >= 0 }?.plus(1) ?: n)
            continue
        }
        flushText()
        tokens += Token.Tag(name, closing)
    }
    flushText()
    return tokens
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

    fun read(token: Token) {
        when (token) {
            is Token.Text -> text(token.text)
            is Token.Tag -> tag(token.name, token.closing)
        }
    }

    fun finish() = flush()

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
