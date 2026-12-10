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

/** 0.3.0: cached show notes, and when each show's cover was last checked. */
internal val MIGRATION_3_4 = SqlMigration(
    3,
    4,
    listOf(
        "CREATE TABLE IF NOT EXISTS `show_notes` (`episode_uuid` TEXT NOT NULL, `text` TEXT NOT NULL, " +
            "`fetched_at` INTEGER NOT NULL, PRIMARY KEY(`episode_uuid`), FOREIGN KEY(`episode_uuid`) " +
            "REFERENCES `episodes`(`uuid`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE TABLE IF NOT EXISTS `artwork` (`podcast_uuid` TEXT NOT NULL, `etag` TEXT, " +
            "`fetched_at` INTEGER NOT NULL, `missing` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`podcast_uuid`), " +
            "FOREIGN KEY(`podcast_uuid`) REFERENCES `podcasts`(`uuid`) ON UPDATE NO ACTION ON DELETE CASCADE )",
    ),
)

/** 0.3.0: indexes for the badge counts and Starred, which re-run on every episode write. */
internal val MIGRATION_4_5 = SqlMigration(
    4,
    5,
    listOf(
        "CREATE INDEX IF NOT EXISTS `index_episodes_podcast_uuid_is_archived_play_status` " +
            "ON `episodes` (`podcast_uuid`, `is_archived`, `play_status`)",
        "CREATE INDEX IF NOT EXISTS `index_episodes_starred_published_at` ON `episodes` (`starred`, `published_at`)",
    ),
)

/**
 * Every upgrade path, oldest first. Updates must never lose a library, so
 * there is no destructive fallback: a missing step fails loudly in testing.
 */
internal val ALL_MIGRATIONS = arrayOf<Migration>(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
