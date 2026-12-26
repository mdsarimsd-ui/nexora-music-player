package com.lastwave.app.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.di.DatabaseModule
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppDatabaseMigrationTest {

    private lateinit var context: Context
    private lateinit var dbName: String

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        dbName = "app_database_migration_test_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    @Test
    fun migrateV4ToV15_preservesSavedPlaylistsAndValidatesLatestSchema() {
        createDatabaseAtVersion(4) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS artwork_cache (
                    cacheKey TEXT NOT NULL,
                    url TEXT NOT NULL,
                    provider TEXT NOT NULL,
                    timestampMillis INTEGER NOT NULL,
                    PRIMARY KEY(cacheKey)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS saved_playlists (
                    id INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    subtitle TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    tracksJson TEXT NOT NULL,
                    createdAtMillis INTEGER NOT NULL,
                    discoverSignature TEXT,
                    PRIMARY KEY(id)
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS seen_tracks (trackKey TEXT NOT NULL PRIMARY KEY)")

            db.execSQL(
                "INSERT INTO artwork_cache (cacheKey, url, provider, timestampMillis) VALUES (?, ?, ?, ?)",
                arrayOf<Any>("art:miles", "https://example.com/art.jpg", "itunes", 1700000000000L),
            )
            db.execSQL(
                "INSERT INTO saved_playlists (id, title, subtitle, mode, tracksJson, createdAtMillis, discoverSignature) VALUES (?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(42L, "Late Night Mix", "2 tracks", "DISCOVER", "[]", 1700000001000L, "sig-42"),
            )
        }

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*DatabaseModule.allMigrations())
            .allowMainThreadQueries()
            .build()

        try {
            val sqlite = migrated.openHelper.writableDatabase
            sqlite.query("PRAGMA user_version").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.getInt(0)).isEqualTo(15)
            }

            sqlite.query("SELECT title, subtitle, discoverSignature, customCoverUri, isPinned FROM saved_playlists WHERE id = 42").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.getString(0)).isEqualTo("Late Night Mix")
                assertThat(cursor.getString(1)).isEqualTo("2 tracks")
                assertThat(cursor.getString(2)).isEqualTo("sig-42")
                assertThat(cursor.isNull(3)).isTrue()
                assertThat(cursor.getInt(4)).isEqualTo(0)
            }

            sqlite.query("SELECT url, provider FROM artwork_cache WHERE cacheKey = 'art:miles'").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.getString(0)).isEqualTo("https://example.com/art.jpg")
                assertThat(cursor.getString(1)).isEqualTo("itunes")
            }

            // Legacy seen_tracks table was dropped cleanly in 8->9.
            sqlite.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'seen_tracks'").use { cursor ->
                assertThat(cursor.moveToFirst()).isFalse()
            }

            val expectedTables = listOf(
                "artwork_cache",
                "recommendation_exclusions",
                "saved_playlists",
                "downloaded_tracks",
                "song_play_stats",
                "related_graph_edges",
                "podcast_progress",
            )
            expectedTables.forEach { table ->
                sqlite.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table)).use { cursor ->
                    assertThat(cursor.moveToFirst()).isTrue()
                }
            }
        } finally {
            migrated.close()
        }
    }

    @Test
    fun migrateV8ToV15_preservesDownloadedTracksAndDeduplicatesSchema() {
        createDatabaseAtVersion(8) { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS artwork_cache (
                    cacheKey TEXT NOT NULL,
                    url TEXT NOT NULL,
                    provider TEXT NOT NULL,
                    timestampMillis INTEGER NOT NULL,
                    PRIMARY KEY(cacheKey)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS saved_playlists (
                    id INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    subtitle TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    tracksJson TEXT NOT NULL,
                    createdAtMillis INTEGER NOT NULL,
                    discoverSignature TEXT,
                    PRIMARY KEY(id)
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS seen_tracks (trackKey TEXT NOT NULL PRIMARY KEY)")

            DatabaseModule.migration4To5.migrate(db)
            DatabaseModule.migration5To6.migrate(db)
            DatabaseModule.migration6To7.migrate(db)
            DatabaseModule.migration7To8.migrate(db)

            db.execSQL(
                """
                INSERT INTO downloaded_tracks (
                    title, artist, album, filePath, fileSizeBytes, formatBadge,
                    durationMs, bitrateKbps, isLossless, hasLyrics, syncedLyrics, plainLyrics,
                    lrcFilePath, downloadedAtMillis
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any?>(
                    "So What",
                    "Miles Davis",
                    "Kind of Blue",
                    "/storage/emulated/0/Music/Nexora/so_what.opus",
                    4096000L,
                    "OPUS 160",
                    562000L,
                    160,
                    0,
                    0,
                    null,
                    null,
                    null,
                    1700000002000L,
                ),
            )
        }

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*DatabaseModule.allMigrations())
            .allowMainThreadQueries()
            .build()

        try {
            val sqlite = migrated.openHelper.writableDatabase
            sqlite.query("SELECT title, artist, formatBadge, isLossless FROM downloaded_tracks").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.getString(0)).isEqualTo("So What")
                assertThat(cursor.getString(1)).isEqualTo("Miles Davis")
                assertThat(cursor.getString(2)).isEqualTo("OPUS 160")
                assertThat(cursor.getInt(3)).isEqualTo(0)
            }
        } finally {
            migrated.close()
        }
    }

    private fun createDatabaseAtVersion(version: Int, onCreate: (SupportSQLiteDatabase) -> Unit) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        onCreate(db)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                },
            )
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        helper.writableDatabase.close()
        helper.close()
    }
}
