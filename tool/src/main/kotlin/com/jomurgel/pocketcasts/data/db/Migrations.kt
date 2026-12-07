package com.jomurgel.pocketcasts.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * A migration made of plain SQL statements, kept as data so tests can check
 * them against the exported schemas.
 */
internal class SqlMigration(
    startVersion: Int,
    endVersion: Int,
    val statements: List<String>,
) : Migration(startVersion, endVersion) {
    override fun migrate(db: SupportSQLiteDatabase) {
        statements.forEach(db::execSQL)
    }
}

/** 0.2.0: subscription date for sorting by date added. */
internal val MIGRATION_2_3 = SqlMigration(
    2,
    3,
    listOf("ALTER TABLE podcasts ADD COLUMN date_added INTEGER"),
)

/**
 * Every upgrade path, oldest first. Updates must never lose a library, so
 * there is no destructive fallback: a missing step fails loudly in testing.
 */
internal val ALL_MIGRATIONS = arrayOf<Migration>(MIGRATION_2_3)
