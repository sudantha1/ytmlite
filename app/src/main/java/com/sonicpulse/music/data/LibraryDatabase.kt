package com.sonicpulse.music.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class LibraryDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "sonicpulse_library.db", null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE favorites (
                url TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                thumbnail_url TEXT,
                duration_sec INTEGER NOT NULL,
                added_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE history (
                url TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                thumbnail_url TEXT,
                duration_sec INTEGER NOT NULL,
                played_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createSearchHistoryTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createSearchHistoryTable(db)
        }
    }

    private fun createSearchHistoryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS search_history (
                query TEXT PRIMARY KEY,
                searched_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun getFavoriteUrls(): Set<String> {
        val urls = HashSet<String>()
        readableDatabase.rawQuery("SELECT url FROM favorites", null).use { cursor ->
            while (cursor.moveToNext()) {
                urls.add(cursor.getString(0))
            }
        }
        return urls
    }

    fun isFavorite(urlOrId: String): Boolean {
        val normalized = SongItem.normalizeUrl(urlOrId)
        return readableDatabase.rawQuery(
            "SELECT 1 FROM favorites WHERE url = ? OR url = ?",
            arrayOf(urlOrId, normalized)
        ).use { it.moveToFirst() }
    }

    fun getFavorites(): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM favorites ORDER BY added_at DESC"
    )

    fun toggleFavorite(song: SongItem): Boolean {
        val db = writableDatabase
        val normalizedUrl = SongItem.normalizeUrl(song.url)
        val exists = db.rawQuery(
            "SELECT 1 FROM favorites WHERE url = ? OR url = ?",
            arrayOf(song.url, normalizedUrl)
        ).use { it.moveToFirst() }

        return if (exists) {
            db.delete("favorites", "url = ? OR url = ?", arrayOf(song.url, normalizedUrl))
            false
        } else {
            val values = ContentValues().apply {
                put("url", normalizedUrl)
                put("title", song.title)
                put("artist", song.artist)
                put("thumbnail_url", song.thumbnailUrl)
                put("duration_sec", song.durationSec)
                put("added_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("favorites", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            true
        }
    }

    fun addToHistory(song: SongItem) {
        if (song.url.isBlank() && song.videoId.isBlank()) return
        val db = writableDatabase
        val normalizedUrl = SongItem.normalizeUrl(song.url)
        val values = ContentValues().apply {
            put("url", normalizedUrl)
            put("title", song.title)
            put("artist", song.artist)
            put("thumbnail_url", song.thumbnailUrl)
            put("duration_sec", song.durationSec)
            put("played_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL(
            """
            DELETE FROM history WHERE url NOT IN (
                SELECT url FROM history ORDER BY played_at DESC LIMIT 100
            )
            """.trimIndent()
        )
    }

    fun getHistory(): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM history ORDER BY played_at DESC"
    )

    fun addSearchQuery(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val db = writableDatabase
        val values = ContentValues().apply {
            put("query", clean)
            put("searched_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("search_history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL(
            """
            DELETE FROM search_history WHERE query NOT IN (
                SELECT query FROM search_history ORDER BY searched_at DESC LIMIT 25
            )
            """.trimIndent()
        )
    }

    fun getRecentSearches(): List<String> {
        val list = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT query FROM search_history ORDER BY searched_at DESC LIMIT 25",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursor.getString(0))
            }
        }
        return list
    }

    fun removeSearchQuery(query: String) {
        writableDatabase.delete("search_history", "query = ?", arrayOf(query))
    }

    fun clearSearchHistory() {
        writableDatabase.delete("search_history", null, null)
    }

    private fun querySongs(sql: String): List<SongItem> {
        val list = ArrayList<SongItem>()
        readableDatabase.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                val url = cursor.getString(0)
                list.add(
                    SongItem(
                        videoId = SongItem.extractVideoId(url),
                        title = cursor.getString(1),
                        artist = cursor.getString(2),
                        url = SongItem.normalizeUrl(url),
                        thumbnailUrl = cursor.getString(3),
                        durationSec = cursor.getLong(4)
                    )
                )
            }
        }
        return list
    }

    companion object {
        private const val DB_VERSION = 2

        @Volatile
        private var instance: LibraryDatabase? = null

        fun get(context: Context): LibraryDatabase {
            return instance ?: synchronized(this) {
                instance ?: LibraryDatabase(context).also { instance = it }
            }
        }
    }
}
