package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.artwork.CoverPattern
import com.jomurgel.pocketcasts.data.artwork.coverInitials
import com.jomurgel.pocketcasts.data.artwork.coverPattern
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaceholderCoverTest {

    @Test
    fun `initials skip the little words and fall back to a question mark`() {
        assertEquals("VE", coverInitials("The Vergecast"))
        assertEquals("DD", coverInitials("Dungeons and Daddies"))
        assertEquals("9I", coverInitials("99% Invisible"))
        assertEquals("BW", coverInitials("Brad & Will Made a Tech Pod."))
        assertEquals("?", coverInitials(""))
        assertEquals("?", coverInitials("!!!"))
        assertEquals("CR", coverInitials("criminal"))
    }

    @Test
    fun `patterns match the comp's hash for its titles`() {
        val expected = mapOf(
            "The Vergecast" to CoverPattern.HORIZONTAL,
            "Dungeons and Daddies" to CoverPattern.VERTICAL,
            "Small Town Murder" to CoverPattern.DOTS,
            "Criminal" to CoverPattern.DIAGONAL,
            "Hey Riddle Riddle" to CoverPattern.DOTS,
            "99% Invisible" to CoverPattern.VERTICAL,
            "Brad & Will Made a Tech Pod." to CoverPattern.DOTS,
            "This American Life" to CoverPattern.VERTICAL,
        )
        expected.forEach { (title, pattern) -> assertEquals(pattern, coverPattern(title), title) }
        assertEquals(CoverPattern.entries.toSet(), expected.values.toSet())
    }

    @Test
    fun `the same title always gets the same pattern`() {
        assertEquals(coverPattern("A long title that wraps its hash around many times"), coverPattern("A long title that wraps its hash around many times"))
    }
}
