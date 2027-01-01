package com.m3u.data.database

import android.content.Context
import androidx.paging.PagingSource
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.DataSource
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.ProviderCredentialEntity
import com.m3u.data.extension.security.CredentialVault
import com.m3u.extension.api.security.CredentialHandle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opens the database the way the app does, so a migration that is not registered fails here. */
@RunWith(AndroidJUnit4::class)
class Migration26To27Test {
    @get:Rule
    val migrationHelper = MigrationTestHelper(
        instrumentation = InstrumentationRegistry.getInstrumentation(),
        databaseClass = M3UDatabase::class.java,
    )

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    @After
    fun deleteDatabase() {
        context.deleteDatabase(DATABASE_NAME)
    }

    @Test
    fun everyRowIsKept() {
        val before = createOldDatabase()
        withMigratedDatabase { database ->
            val migrated = database.openHelper.writableDatabase
            assertEquals(before, TABLES.associateWith { migrated.rows("SELECT * FROM $it") })
            assertEquals(listOf(listOf("ok")), migrated.rows("PRAGMA integrity_check"))
        }
    }

    @Test
    fun playlistsCanBeAddedAndRemovedAfterwards() {
        createOldDatabase()
        withMigratedDatabase { database ->
            val channels = database.channelDao()
            val playlists = database.playlistDao()
            val kept = channels.getByPlaylistUrl(OTHER)

            val added = Playlist(title = "New", url = NEW, source = DataSource.M3U)
            playlists.insertOrReplace(added)
            channels.insertOrReplaceAll(
                *Array(50) { Channel(url = "$NEW/$it", category = "Group ${it % 3}", title = "$it", playlistUrl = NEW) }
            )
            assertEquals(50, channels.countByPlaylistUrl(NEW))
            assertEquals(listOf("Group 0", "Group 1", "Group 2"), channels.getCategoriesByPlaylistUrl(NEW, ""))

            channels.deleteByPlaylistUrl(OLD)
            playlists.delete(requireNotNull(playlists.get(OLD)))
            assertEquals(0, channels.countByPlaylistUrl(OLD))
            assertEquals(emptyList<String>(), channels.getCategoriesByPlaylistUrl(OLD, ""))
            assertEquals(kept, channels.getByPlaylistUrl(OTHER))
            assertEquals(50, channels.countByPlaylistUrl(NEW))

            playlists.insertOrReplace(Playlist(title = "Again", url = OLD, source = DataSource.M3U))
            channels.insertOrReplaceAll(Channel(url = "$OLD/1", category = "A", title = "1", playlistUrl = OLD))
            assertEquals(1, channels.countByPlaylistUrl(OLD))
            assertEquals(
                listOf(listOf("ok")),
                database.openHelper.writableDatabase.rows("PRAGMA integrity_check"),
            )
        }
    }

    @Test
    fun theOrderOnTheScreenIsTheSame() {
        createOldDatabase()
        val old = openOldDatabase()
        val expected = QUERIES.map { sql -> old.rows(sql).map { it.first() } }
        old.close()
        assertTrue(expected.all { it.size > 1 })

        withMigratedDatabase { database ->
            val dao = database.channelDao()
            val actual = listOf(
                dao.observeCategoriesByPlaylistUrl(OLD, "").first(),
                dao.getCategoriesByPlaylistUrl(OLD, ""),
                dao.observeCategoriesByPlaylistUrl(OLD, "sea").first(),
                dao.getCategoriesByPlaylistUrl(OLD, "sea"),
                dao.pagingAllByPlaylistUrl(OLD, CATEGORY, "").ids(),
                dao.pagingAllByPlaylistUrlAsc(OLD, CATEGORY, "").ids(),
                dao.pagingAllByPlaylistUrlDesc(OLD, CATEGORY, "").ids(),
                dao.pagingAllByPlaylistUrlRecently(OLD, CATEGORY, "").ids(),
                dao.pagingAllByPlaylistUrlMixed(OLD, "", leftOut = "").ids(),
                dao.queryInPlaylist(OLD, "sea", leftOut = "").ids(),
                dao.observeAllByPlaylistUrl(OLD).first().ids(),
                dao.pagingAllFavorite(leftOut = "").ids(),
                dao.pagingAllFavoriteRecently(leftOut = "").ids(),
                dao.observeAllUnseenFavorites(1L, Long.MAX_VALUE).first().ids(),
                dao.observeContinueWatchingVodAndSeries().first().ids(),
            )
            QUERIES.dropLast(1).forEachIndexed { index, sql -> assertEquals(sql, expected[index], actual[index]) }
            assertEquals(expected.last().take(1), actual.last())
        }
    }

    @Test
    fun everyOlderVersionKeepsItsPlaylists() {
        (FIRST_VERSION_WITH_SOURCES..26).filterNot { it == UNPUBLISHED_VERSION }.forEach { version ->
            context.deleteDatabase(DATABASE_NAME)
            migrationHelper.createDatabase(DATABASE_NAME, version).use { old ->
                old.fill("playlists", mapOf("title" to "Playlist $version", "url" to OLD, "source" to "m3u"))
                old.fill(
                    "streams",
                    mapOf(
                        "title" to "Channel $version",
                        "url" to "$OLD/1",
                        "playlistUrl" to OLD,
                        "playlist_url" to OLD,
                        "favourite" to "1",
                    ),
                )
            }
            withMigratedDatabase { database ->
                assertEquals("from $version", "Playlist $version", database.playlistDao().get(OLD)?.title)
                val channel = database.channelDao().getByPlaylistUrl(OLD).singleOrNull()
                assertEquals("from $version", "Channel $version", channel?.title)
                assertEquals("from $version", true, channel?.favourite)
            }
        }
    }

    /** @return what each table has. */
    private fun createOldDatabase(): Map<String, List<List<String?>>> =
        migrationHelper.createDatabase(DATABASE_NAME, 26).use { old ->
            listOf(OLD, OTHER).forEach { old.fill("playlists", mapOf("title" to it, "url" to it, "source" to "m3u")) }
            // Neither the groups nor the titles are in alphabetical order, and titles repeat.
            repeat(CHANNELS) { index ->
                old.fill(
                    "streams",
                    mapOf(
                        "url" to "http://host/$index",
                        "title" to "${WORDS[index * 7 % WORDS.size]} ${index % 11}",
                        "group" to GROUPS[index * 5 % GROUPS.size],
                        "playlist_url" to if (index % 4 == 0) OTHER else OLD,
                        "favourite" to if (index % 9 == 0) "1" else "0",
                        "hidden" to if (index % 50 == 0) "1" else "0",
                        "seen" to if (index % 6 == 0) "${1_700_000_000_000 + index * 37 % 1_000}" else "0",
                        "relation_id" to "$index",
                    ),
                )
            }
            TABLES.associateWith { old.rows("SELECT * FROM $it") }
        }

    private fun openOldDatabase(): SupportSQLiteDatabase =
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(DATABASE_NAME)
                .callback(object : SupportSQLiteOpenHelper.Callback(26) {
                    override fun onCreate(db: SupportSQLiteDatabase) = error("It must exist")
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                        error("It must be the old one")
                })
                .build()
        ).writableDatabase

    private fun withMigratedDatabase(block: suspend (M3UDatabase) -> Unit) {
        val database = DatabaseModule.provideDatabase(context, FakeCredentialVault)
        try {
            runBlocking { block(database) }
        } finally {
            database.close()
        }
    }

    /** Gives a value to every column that needs one, whatever the version. */
    private fun SupportSQLiteDatabase.fill(table: String, values: Map<String, String>) {
        val columns = rows("PRAGMA table_info(`$table`)").mapNotNull { (_, name, type, isRequired, default) ->
            val value = values[name] ?: when {
                isRequired == "0" || default != null || name == "id" -> return@mapNotNull null
                type == "INTEGER" -> "0"
                "groups" in name.orEmpty() || name == "epg_urls" -> "[]"
                else -> ""
            }
            name to value
        }
        execSQL(
            columns.joinToString(prefix = "INSERT INTO `$table` (", postfix = ")") { "`${it.first}`" } +
                columns.joinToString(prefix = " VALUES (", postfix = ")") { "?" },
            columns.map { it.second }.toTypedArray(),
        )
    }

    private fun SupportSQLiteDatabase.rows(sql: String): List<List<String?>> = query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(List(cursor.columnCount, cursor::getString))
        }
    }

    private suspend fun PagingSource<Int, Channel>.ids(): List<String> {
        val page = load(PagingSource.LoadParams.Refresh(null, CHANNELS, false))
        return (page as PagingSource.LoadResult.Page).data.ids()
    }

    private fun List<Channel>.ids(): List<String> = map { it.id.toString() }

    private object FakeCredentialVault : CredentialVault {
        override fun encrypt(accountId: String, secret: String, credentialHandle: String?) =
            ProviderCredentialEntity(
                accountId = accountId,
                credentialHandle = credentialHandle ?: "handle-$accountId",
                ciphertext = "encrypted-value",
                nonce = "nonce",
                keyVersion = 1,
            )

        override fun decrypt(credential: ProviderCredentialEntity): String? = null
        override fun stage(secret: String): CredentialHandle = CredentialHandle("transient")
        override fun consume(handle: CredentialHandle): String? = null
    }

    private companion object {
        const val DATABASE_NAME = "m3u-database"
        const val UNPUBLISHED_VERSION = 15

        /** Older playlists got a source the app cannot read; Kodo TV has only ever published version 26. */
        const val FIRST_VERSION_WITH_SOURCES = 10
        const val CHANNELS = 600
        const val OLD = "http://host/old"
        const val OTHER = "http://host/other"
        const val NEW = "http://host/new"
        const val CATEGORY = "News"
        val GROUPS = listOf("Sports", "News", "Kids", "Movies", "Docs", "Zen", "Art")
        val WORDS = listOf("sea", "Sun", "moon", "blue sea", "Fire", "ice", "wind", "Earth")
        val TABLES = listOf("playlists", "streams")

        const val PLAYLIST = "FROM streams WHERE playlist_url = '$OLD'"
        const val IN_CATEGORY = "SELECT id $PLAYLIST AND `group` = '$CATEGORY'"

        /** As version 26 asked for them, in the order the test asks for them now. */
        val QUERIES = listOf(
            "SELECT DISTINCT `group` $PLAYLIST AND title LIKE '%%'",
            "SELECT DISTINCT `group` $PLAYLIST AND title LIKE '%%'",
            "SELECT DISTINCT `group` $PLAYLIST AND title LIKE '%sea%'",
            "SELECT DISTINCT `group` $PLAYLIST AND title LIKE '%sea%'",
            "$IN_CATEGORY AND title LIKE '%%'",
            "$IN_CATEGORY ORDER BY title ASC",
            "$IN_CATEGORY ORDER BY title DESC",
            "$IN_CATEGORY ORDER BY seen DESC",
            "SELECT id $PLAYLIST AND title LIKE '%%'",
            "SELECT id $PLAYLIST AND title LIKE '%sea%'",
            "SELECT id $PLAYLIST LIMIT 1500",
            "SELECT id FROM streams WHERE favourite = 1",
            "SELECT id FROM streams WHERE favourite = 1 ORDER BY seen DESC",
            "SELECT id FROM streams WHERE favourite = 1 AND seen + 1 < ${Long.MAX_VALUE} ORDER BY seen",
            "SELECT id FROM streams WHERE seen != 0 AND hidden = 0 ORDER BY seen DESC LIMIT 60",
            "SELECT id FROM streams WHERE seen != 0 ORDER BY seen DESC",
        )
    }
}
