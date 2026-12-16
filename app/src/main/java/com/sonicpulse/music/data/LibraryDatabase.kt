package com.sonicpulse.music.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class LibraryDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "sonicpulse_library.db", null, 1) {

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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Schema version 1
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

    fun getFavorites(): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM favorites ORDER BY added_at DESC"
    )

    fun toggleFavorite(song: SongItem): Boolean {
        val db = writableDatabase
        val exists = db.rawQuery(
            "SELECT 1 FROM favorites WHERE url = ?",
            arrayOf(song.url)
        ).use { it.moveToFirst() }

        return if (exists) {
            db.delete("favorites", "url = ?", arrayOf(song.url))
            false
        } else {
            val values = ContentValues().apply {
                put("url", song.url)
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
        if (song.url.isBlank()) return
        val db = writableDatabase
        val values = ContentValues().apply {
            put("url", song.url)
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

    private fun querySongs(sql: String): List<SongItem> {
        val list = ArrayList<SongItem>()
        readableDatabase.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    SongItem(
                        url = cursor.getString(0),
                        title = cursor.getString(1),
                        artist = cursor.getString(2),
                        thumbnailUrl = cursor.getString(3),
                        durationSec = cursor.getLong(4)
                    )
                )
            }
        }
        return list
    }

    companion object {
        @Volatile
        private var instance: LibraryDatabase? = null

        fun get(context: Context): LibraryDatabase {
            return instance ?: synchronized(this) {
                instance ?: LibraryDatabase(context).also { instance = it }
            }
        }
    }
}
