package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.NoteBlock
import com.jomurgel.pocketcasts.data.NoteSpan
import com.jomurgel.pocketcasts.data.ShowNotes
import com.jomurgel.pocketcasts.data.ShowNotesRepository
import com.jomurgel.pocketcasts.data.db.ShowNotesDao
import com.jomurgel.pocketcasts.data.db.ShowNotesEntity
import com.jomurgel.pocketcasts.data.showNotesBlocks
import com.jomurgel.pocketcasts.data.sync.SyncException
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakeShowNotesDao : ShowNotesDao {
    val rows = mutableMapOf<String, ShowNotesEntity>()

    override suspend fun get(episodeUuid: String): ShowNotesEntity? = rows[episodeUuid]

    override suspend fun upsert(entity: ShowNotesEntity) {
        rows[entity.episodeUuid] = entity
    }
}

private fun para(text: String) = NoteBlock(listOf(NoteSpan(text)))

class ShowNotesBlocksTest {

    @Test
    fun `paragraphs become blocks and line breaks stay line breaks`() {
        assertEquals(
            listOf(para("First paragraph."), para("Second, with\na break.")),
            showNotesBlocks("<p>First paragraph.</p><p>Second, with<br/>a break.</p>"),
        )
    }

    @Test
    fun `bold and italic are kept as styled runs`() {
        assertEquals(
            listOf(
                NoteBlock(
                    listOf(
                        NoteSpan("Guest: "),
                        NoteSpan("Hank", bold = true),
                        NoteSpan(" on "),
                        NoteSpan("Humans", italic = true),
                        NoteSpan(" and ", italic = false),
                        NoteSpan("both", bold = true, italic = true),
                    ),
                ),
            ),
            showNotesBlocks("<p>Guest: <strong>Hank</strong> on <em>Humans</em> and <b><i>both</i></b></p>"),
        )
    }

    @Test
    fun `headings are bold blocks of their own`() {
        assertEquals(
            listOf(NoteBlock(listOf(NoteSpan("Links", bold = true)), heading = true), para("Below.")),
            showNotesBlocks("<h3>Links</h3><p>Below.</p>"),
        )
    }

    @Test
    fun `links keep their text and lose the address`() {
        assertEquals(
            listOf(para("Email the show or visit the site.")),
            showNotesBlocks("""<p>Email <a href="mailto:x@y.com">the show</a> or visit <a href="https://x.com">the site</a>.</p>"""),
        )
    }

    @Test
    fun `entities are decoded, once`() {
        assertEquals(
            listOf(para("Q&A: \"tech\" — it's 50% <b>off</b> & more")),
            showNotesBlocks("Q&amp;A: &quot;tech&quot; &mdash; it&#39;s 50&#x25; &lt;b&gt;off&lt;/b&gt; &amp; more"),
        )
    }

    @Test
    fun `scripts, styles and comments are dropped`() {
        assertEquals(
            listOf(para("Before"), para("After")),
            showNotesBlocks("<p>Before</p><script>alert('x')</script><style>p{}</style><!-- note --><p>After</p>"),
        )
    }

    @Test
    fun `whitespace collapses, across tags too, and empty blocks are dropped`() {
        assertEquals(
            listOf(para("One two"), NoteBlock(listOf(NoteSpan("Three "), NoteSpan("four", bold = true)))),
            showNotesBlocks("<div>\n  One   \t two&nbsp;</div>\n\n<p></p><p> </p><div><p>Three <b> four</b></p></div>"),
        )
    }

    @Test
    fun `list items carry bullets, or numbers in an ordered list`() {
        assertEquals(
            listOf(
                para("Topics:"),
                NoteBlock(listOf(NoteSpan("One")), marker = "•"),
                NoteBlock(listOf(NoteSpan("Two")), marker = "•"),
                NoteBlock(listOf(NoteSpan("First")), marker = "1."),
                NoteBlock(listOf(NoteSpan("Second")), marker = "2."),
            ),
            showNotesBlocks("<p>Topics:</p><ul><li>One</li><li>Two</li></ul><ol><li>First</li><li>Second</li></ol>"),
        )
    }

    @Test
    fun `unclosed tags and comments parse in linear time`() {
        val hostile = listOf("<a".repeat(200_000), "<!--".repeat(100_000), "<script>".repeat(50_000))
        hostile.forEach { html ->
            val started = System.nanoTime()
            showNotesBlocks(html)
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue(ms < 2_000, "took ${ms}ms on ${html.take(10)}…")
        }
    }

    @Test
    fun `notes past the size cap are cut short, not dropped`() {
        val long = "<p>" + "word ".repeat(100_000) + "</p><p>after</p>"
        val blocks = showNotesBlocks(long)
        assertTrue(blocks.isNotEmpty())
        assertTrue(blocks.sumOf { it.text.length } <= 200_000)
    }

    @Test
    fun `plain text keeps its paragraphs and line breaks`() {
        assertEquals(
            listOf(para("Just words."), para("Line one\nline two")),
            showNotesBlocks("Just words.\n\n  Line one\nline two  \n"),
        )
    }
}

class ShowNotesRepositoryTest {

    private val dao = FakeShowNotesDao()
    private var now = 10 * DAY
    private val fetched = mutableListOf<String>()

    private fun repo(fetch: suspend (String) -> String?) =
        ShowNotesRepository(dao, { uuid -> fetched += uuid; fetch(uuid) }, now = { now })

    @Test
    fun `fetched notes are saved and shown, and read back the same`() = runTest {
        val states = repo { "<p>Hello</p><p><b>World</b></p>" }.notes("e1").toList()

        val blocks = listOf(para("Hello"), NoteBlock(listOf(NoteSpan("World", bold = true))))
        assertEquals(listOf(ShowNotes.Loading, ShowNotes.Text(blocks)), states)
        now += DAY
        assertEquals(listOf(ShowNotes.Text(blocks)), repo { error("shouldn't fetch") }.notes("e1").toList())
    }

    @Test
    fun `notes saved as plain text by an older build still read`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Hello\n\n• World", fetchedAt = now - DAY)

        val states = repo { error("shouldn't fetch") }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf(para("Hello"), para("• World")))), states)
    }

    @Test
    fun `saved notes under a week old are shown without asking again`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Saved", fetchedAt = now - 6 * DAY)

        val states = repo { error("shouldn't fetch") }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf(para("Saved")))), states)
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun `stale notes show first, then the fresh ones`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Old", fetchedAt = now - 8 * DAY)

        val states = repo { "New" }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf(para("Old"))), ShowNotes.Text(listOf(para("New")))), states)
        assertEquals(now, dao.rows["e1"]?.fetchedAt)
    }

    @Test
    fun `offline, saved notes stand`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Old", fetchedAt = now - 8 * DAY)

        val states = repo { throw SyncException.Network(IOException("offline")) }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf(para("Old")))), states)
        assertEquals("Old", dao.rows["e1"]?.text)
    }

    @Test
    fun `offline with nothing saved says so`() = runTest {
        val states = repo { throw SyncException.Network(IOException("offline")) }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Loading, ShowNotes.Unavailable), states)
    }

    @Test
    fun `an episode without notes is remembered as having none`() = runTest {
        val states = repo { null }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Loading, ShowNotes.None), states)
        assertEquals("", dao.rows["e1"]?.text)
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
