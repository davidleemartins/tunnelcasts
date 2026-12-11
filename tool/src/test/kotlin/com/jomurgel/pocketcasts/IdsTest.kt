package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.fileStem
import com.jomurgel.pocketcasts.data.isSafeId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdsTest {

    @Test
    fun `a uuid is a safe id and its own file name`() {
        val uuid = "9e5c4771-4959-4001-9695-f14d54c00352"
        assertTrue(uuid.isSafeId())
        assertEquals(uuid, uuid.fileStem())
    }

    @Test
    fun `anything that could leave the folder becomes a hash`() {
        listOf("../../databases/x", "a/b", "", "x".repeat(65), "e1?.mp3", "é").forEach { id ->
            assertFalse(id.isSafeId(), id)
            val stem = id.fileStem()
            assertTrue(stem.startsWith("id-") && stem.drop(3).all { it in '0'..'9' || it in 'a'..'f' }, stem)
        }
    }
}
