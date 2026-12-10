package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.ShowNotes
import com.jomurgel.pocketcasts.data.ShowNotesRepository
import com.jomurgel.pocketcasts.data.db.ShowNotesDao
import com.jomurgel.pocketcasts.data.db.ShowNotesEntity
import com.jomurgel.pocketcasts.data.showNotesText
import com.jomurgel.pocketcasts.data.sync.SyncException
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

private class FakeShowNotesDao : ShowNotesDao {
    val rows = mutableMapOf<String, ShowNotesEntity>()

    override suspend fun get(episodeUuid: String): ShowNotesEntity? = rows[episodeUuid]

    override suspend fun upsert(entity: ShowNotesEntity) {
        rows[entity.episodeUuid] = entity
    }
}

class ShowNotesTextTest {

    @Test
    fun `paragraphs become blank lines and line breaks stay line breaks`() {
        assertEquals(
            "First paragraph.\n\nSecond, with\na break.",
            showNotesText("<p>First paragraph.</p><p>Second, with<br/>a break.</p>"),
        )
    }

    @Test
    fun `links keep their text and lose the address`() {
        assertEquals(
            "Email the show or visit the site.",
            showNotesText("""<p>Email <a href="mailto:x@y.com">the show</a> or visit <a href="https://x.com">the site</a>.</p>"""),
        )
    }

    @Test
    fun `entities are decoded, once`() {
        assertEquals(
            "Q&A: \"tech\" — it's 50% <b>off</b> & more",
            showNotesText("Q&amp;A: &quot;tech&quot; &mdash; it&#39;s 50&#x25; &lt;b&gt;off&lt;/b&gt; &amp; more"),
        )
    }

    @Test
    fun `scripts, styles and comments are dropped`() {
        assertEquals(
            "Before\n\nAfter",
            showNotesText("<p>Before</p><script>alert('x')</script><style>p{}</style><!-- note --><p>After</p>"),
        )
    }

    @Test
    fun `whitespace collapses and empty blocks don't stack up`() {
        assertEquals(
            "One two\n\nThree",
            showNotesText("<div>\n  One   \t two&nbsp;</div>\n\n<p></p><p> </p><div><p>Three</p></div>"),
        )
    }

    @Test
    fun `list items become bullets`() {
        assertEquals("Topics:\n\n• One\n\n• Two", showNotesText("<p>Topics:</p><ul><li>One</li><li>Two</li></ul>"))
    }

    @Test
    fun `plain text passes through`() {
        assertEquals("Just words.", showNotesText("Just words."))
    }
}

class ShowNotesRepositoryTest {

    private val dao = FakeShowNotesDao()
    private var now = 10 * DAY
    private val fetched = mutableListOf<String>()

    private fun repo(fetch: suspend (String) -> String?) =
        ShowNotesRepository(dao, { uuid -> fetched += uuid; fetch(uuid) }, now = { now })

    @Test
    fun `fetched notes are saved as text and shown`() = runTest {
        val states = repo { "<p>Hello</p><p>World</p>" }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Loading, ShowNotes.Text(listOf("Hello", "World"))), states)
        assertEquals("Hello\n\nWorld", dao.rows["e1"]?.text)
    }

    @Test
    fun `saved notes under a week old are shown without asking again`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Saved", fetchedAt = now - 6 * DAY)

        val states = repo { error("shouldn't fetch") }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf("Saved"))), states)
        assertEquals(emptyList(), fetched)
    }

    @Test
    fun `stale notes show first, then the fresh ones`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Old", fetchedAt = now - 8 * DAY)

        val states = repo { "New" }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf("Old")), ShowNotes.Text(listOf("New"))), states)
        assertEquals(now, dao.rows["e1"]?.fetchedAt)
    }

    @Test
    fun `offline, saved notes stand`() = runTest {
        dao.rows["e1"] = ShowNotesEntity("e1", "Old", fetchedAt = now - 8 * DAY)

        val states = repo { throw SyncException.Network(IOException("offline")) }.notes("e1").toList()

        assertEquals(listOf(ShowNotes.Text(listOf("Old"))), states)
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
