package com.jomurgel.pocketcasts

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolInfoTest {

    private val manifest = File("lighttool.toml").readText()

    private fun tomlString(key: String): String =
        Regex("""(?m)^$key\s*=\s*"([^"]*)"""").find(manifest)?.groupValues?.get(1)
            ?: error("$key missing from lighttool.toml")

    @Test
    fun `version matches the manifest light builds from`() {
        assertEquals(tomlString("versionName"), TOOL_VERSION)
    }

    @Test
    fun `name matches the manifest label`() {
        assertEquals(tomlString("label"), TOOL_NAME)
    }

    @Test
    fun `user agent names the tool and its version, not pocket casts`() {
        val product = USER_AGENT.substringBefore(' ')
        assertEquals("$TOOL_NAME/$TOOL_VERSION", product)
        assertFalse(product.contains("PocketCasts", ignoreCase = true))
        // The repo link stays so anyone reading server logs can find who to ask.
        assertTrue(USER_AGENT.contains("github.com/jomurgel/"))
    }
}
