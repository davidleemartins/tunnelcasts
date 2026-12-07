package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.db.MIGRATION_2_3
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private val SCHEMAS = File("schemas/com.jomurgel.pocketcasts.data.db.PocketCastsDatabase")

/**
 * The SDK's build rules allow no Android SQLite (and no reflection) in unit
 * tests, so migrations are checked against the exported schemas instead: every
 * difference between two versions must be exactly what the migration runs.
 * The migration itself runs for real in the emulator upgrade test.
 */
class DatabaseMigrationTest {

    @Test
    fun `migration 2 to 3 runs exactly the schema difference`() {
        assertEquals(2, MIGRATION_2_3.startVersion)
        assertEquals(3, MIGRATION_2_3.endVersion)
        assertEquals(addedColumnStatements(from = 2, to = 3), MIGRATION_2_3.statements)
    }

    @Test
    fun `version 3 adds a nullable date_added to podcasts`() {
        assertEquals(
            listOf("ALTER TABLE podcasts ADD COLUMN date_added INTEGER"),
            addedColumnStatements(from = 2, to = 3),
        )
    }
}

/**
 * The ALTER statements that turn schema [from] into [to]. Fails if anything
 * besides appended nullable columns changed, since those need a hand-written
 * migration and a test of their own.
 */
private fun addedColumnStatements(from: Int, to: Int): List<String> {
    val old = entities(from)
    val new = entities(to)
    assertEquals(old.keys, new.keys, "tables added or removed")
    return old.keys.flatMap { table ->
        val before = old.getValue(table)
        val after = new.getValue(table)
        listOf("primaryKey", "indices", "foreignKeys").forEach { key ->
            assertEquals(before[key], after[key], "$table $key changed")
        }
        val oldFields = fields(before)
        val newFields = fields(after)
        assertEquals(oldFields, newFields.take(oldFields.size), "$table columns changed, not just added")
        newFields.drop(oldFields.size).map { field ->
            assertFalse(field.notNull, "$table.${field.column} is NOT NULL and needs a default")
            "ALTER TABLE $table ADD COLUMN ${field.column} ${field.affinity}"
        }
    }
}

private data class Field(val column: String, val affinity: String, val notNull: Boolean)

private fun entities(version: Int): Map<String, JsonObject> {
    val schema = Json.parseToJsonElement(File(SCHEMAS, "$version.json").readText()).jsonObject
    return schema.getValue("database").jsonObject.getValue("entities").jsonArray
        .map { it.jsonObject }
        // createSql restates the columns, so it's compared through the fields instead.
        .associate { entity ->
            entity.getValue("tableName").jsonPrimitive.content to
                JsonObject(entity.filterKeys { it != "createSql" })
        }
}

private fun fields(entity: JsonObject): List<Field> =
    (entity.getValue("fields") as JsonArray).map {
        val field = it.jsonObject
        Field(
            column = field.getValue("columnName").jsonPrimitive.content,
            affinity = field.getValue("affinity").jsonPrimitive.content,
            notNull = (field["notNull"] as? JsonPrimitive)?.boolean ?: false,
        )
    }

