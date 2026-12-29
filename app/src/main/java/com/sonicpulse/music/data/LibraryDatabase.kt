package com.sonicpulse.music.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.sonicpulse.music.download.DownloadRecord
import com.sonicpulse.music.download.DownloadStatus
import java.util.UUID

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
                played_at INTEGER NOT NULL,
                play_count INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        createSearchHistoryTable(db)
        createLocalPlaylistsTables(db)
        createDownloadsTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createSearchHistoryTable(db)
        }
        if (oldVersion < 3) {
            runCatching {
                db.execSQL("ALTER TABLE history ADD COLUMN play_count INTEGER NOT NULL DEFAULT 1")
            }
            createLocalPlaylistsTables(db)
        }
        if (oldVersion < 4) {
            createDownloadsTable(db)
        }
    }

    private fun createDownloadsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS downloads (
                video_id TEXT PRIMARY KEY,
                url TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT,
                thumbnail_url TEXT,
                artwork_path TEXT,
                duration_sec INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL,
                downloaded_bytes INTEGER NOT NULL DEFAULT 0,
                total_bytes INTEGER NOT NULL DEFAULT 0,
                file_path TEXT,
                media_store_uri TEXT,
                mime_type TEXT,
                display_file_name TEXT,
                error_message TEXT,
                created_at INTEGER NOT NULL,
                completed_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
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

    private fun createLocalPlaylistsTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS local_playlists (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS local_playlist_songs (
                playlist_id TEXT NOT NULL,
                url TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                thumbnail_url TEXT,
                duration_sec INTEGER NOT NULL,
                added_at INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, url)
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

    fun upsertRemoteLikedSongs(songs: List<SongItem>) {
        if (songs.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            songs.forEachIndexed { idx, song ->
                val normalizedUrl = SongItem.normalizeUrl(song.url)
                val values = ContentValues().apply {
                    put("url", normalizedUrl)
                    put("title", song.title)
                    put("artist", song.artist)
                    put("thumbnail_url", song.thumbnailUrl)
                    put("duration_sec", song.durationSec)
                    put("added_at", now - idx * 10L)
                }
                db.insertWithOnConflict("favorites", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun addToHistory(song: SongItem) {
        if (song.url.isBlank() && song.videoId.isBlank()) return
        val db = writableDatabase
        val normalizedUrl = SongItem.normalizeUrl(song.url)
        val existingCount = db.rawQuery(
            "SELECT play_count FROM history WHERE url = ?",
            arrayOf(normalizedUrl)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

        val values = ContentValues().apply {
            put("url", normalizedUrl)
            put("title", song.title)
            put("artist", song.artist)
            put("thumbnail_url", song.thumbnailUrl)
            put("duration_sec", song.durationSec)
            put("played_at", System.currentTimeMillis())
            put("play_count", existingCount + 1)
        }
        db.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL(
            """
            DELETE FROM history WHERE url NOT IN (
                SELECT url FROM history ORDER BY played_at DESC LIMIT 250
            )
            """.trimIndent()
        )
    }

    fun mergeRemoteHistory(songs: List<SongItem>) {
        if (songs.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            songs.forEachIndexed { idx, song ->
                val normalizedUrl = SongItem.normalizeUrl(song.url)
                val values = ContentValues().apply {
                    put("url", normalizedUrl)
                    put("title", song.title)
                    put("artist", song.artist)
                    put("thumbnail_url", song.thumbnailUrl)
                    put("duration_sec", song.durationSec)
                    put("played_at", now - idx * 1000L)
                    put("play_count", 1)
                }
                db.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getHistory(): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM history ORDER BY played_at DESC"
    )

    /** Most played among what was heard in the last two weeks. */
    fun getKeepListening(): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM history " +
            "WHERE played_at >= ${System.currentTimeMillis() - RECENT_MS} ORDER BY play_count DESC, played_at DESC LIMIT 20"
    )

    /** Played repeatedly, but not for two weeks. */
    fun getForgottenFavorites(): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM history " +
            "WHERE played_at < ${System.currentTimeMillis() - RECENT_MS} AND play_count > 1 ORDER BY play_count DESC LIMIT 20"
    )

    fun getTopPlayedSongs(limit: Int = 100): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM history ORDER BY play_count DESC, played_at DESC LIMIT $limit"
    )

    fun getSongsByVideoIds(videoIds: Collection<String>): List<SongItem> {
        if (videoIds.isEmpty()) return emptyList()
        val allKnown = LinkedHashMap<String, SongItem>()
        for (song in getHistory()) allKnown.putIfAbsent(song.videoId, song)
        for (song in getFavorites()) allKnown.putIfAbsent(song.videoId, song)
        return videoIds.mapNotNull { id ->
            allKnown[id] ?: SongItem.fromVideoId(
                videoId = id,
                title = "Cached Track ($id)",
                artist = "Offline Cache",
                thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
                durationSec = 0L
            )
        }
    }

    // ---- Local Playlists (offline / signed-out support) ----

    fun createLocalPlaylist(title: String): BrowseCardItem {
        val id = "LOCAL_PL_${UUID.randomUUID().toString().take(8)}"
        val values = ContentValues().apply {
            put("id", id)
            put("title", title.trim())
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("local_playlists", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return BrowseCardItem(
            browseId = id,
            title = title.trim(),
            subtitle = "0 songs • Local playlist",
            thumbnailUrl = null,
            isAlbum = false
        )
    }

    fun getLocalPlaylists(): List<BrowseCardItem> {
        val list = ArrayList<BrowseCardItem>()
        readableDatabase.rawQuery(
            """
            SELECT p.id, p.title, COUNT(s.url) AS cnt, MAX(s.thumbnail_url) AS thumb
            FROM local_playlists p
            LEFT JOIN local_playlist_songs s ON p.id = s.playlist_id
            GROUP BY p.id
            ORDER BY p.created_at DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val title = cursor.getString(1)
                val count = cursor.getInt(2)
                val thumb = cursor.getString(3)
                list.add(
                    BrowseCardItem(
                        browseId = id,
                        title = title,
                        subtitle = "$count songs • Local",
                        thumbnailUrl = thumb,
                        isAlbum = false
                    )
                )
            }
        }
        return list
    }

    fun getLocalPlaylistSongs(playlistId: String): List<SongItem> = querySongs(
        "SELECT url, title, artist, thumbnail_url, duration_sec FROM local_playlist_songs WHERE playlist_id = ? ORDER BY added_at DESC",
        arrayOf(playlistId)
    )

    fun addSongToLocalPlaylist(playlistId: String, song: SongItem) {
        val values = ContentValues().apply {
            put("playlist_id", playlistId)
            put("url", SongItem.normalizeUrl(song.url))
            put("title", song.title)
            put("artist", song.artist)
            put("thumbnail_url", song.thumbnailUrl)
            put("duration_sec", song.durationSec)
            put("added_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("local_playlist_songs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---- Search History ----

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
                SELECT query FROM search_history ORDER BY searched_at DESC LIMIT 30
            )
            """.trimIndent()
        )
    }

    fun getRecentSearches(): List<String> {
        val list = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT query FROM search_history ORDER BY searched_at DESC LIMIT 30",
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

    // ---- Downloads ----

    fun upsertDownload(record: DownloadRecord) {
        val values = ContentValues().apply {
            put("video_id", record.videoId)
            put("url", SongItem.normalizeUrl(record.url.ifBlank { record.videoId }))
            put("title", record.title)
            put("artist", record.artist)
            put("album", record.album)
            put("thumbnail_url", record.thumbnailUrl)
            put("artwork_path", record.artworkPath)
            put("duration_sec", record.durationSec)
            put("status", record.status.name)
            put("downloaded_bytes", record.downloadedBytes)
            put("total_bytes", record.totalBytes)
            put("file_path", record.filePath)
            put("media_store_uri", record.mediaStoreUri)
            put("mime_type", record.mimeType)
            put("display_file_name", record.displayFileName)
            put("error_message", record.errorMessage)
            put("created_at", record.createdAt)
            put("completed_at", record.completedAt)
        }
        writableDatabase.insertWithOnConflict("downloads", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getAllDownloads(): List<DownloadRecord> {
        val list = ArrayList<DownloadRecord>()
        readableDatabase.rawQuery(
            """
            SELECT video_id, url, title, artist, album, thumbnail_url, artwork_path, duration_sec,
                   status, downloaded_bytes, total_bytes, file_path, media_store_uri, mime_type,
                   display_file_name, error_message, created_at, completed_at
            FROM downloads
            ORDER BY CASE WHEN status = 'COMPLETED' THEN completed_at ELSE created_at END DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(readDownloadRecord(c))
            }
        }
        return list
    }

    fun getDownload(videoId: String): DownloadRecord? {
        return readableDatabase.rawQuery(
            """
            SELECT video_id, url, title, artist, album, thumbnail_url, artwork_path, duration_sec,
                   status, downloaded_bytes, total_bytes, file_path, media_store_uri, mime_type,
                   display_file_name, error_message, created_at, completed_at
            FROM downloads
            WHERE video_id = ?
            """.trimIndent(),
            arrayOf(videoId)
        ).use { c ->
            if (c.moveToFirst()) readDownloadRecord(c) else null
        }
    }

    fun deleteDownload(videoId: String) {
        writableDatabase.delete("downloads", "video_id = ?", arrayOf(videoId))
    }

    private fun readDownloadRecord(c: android.database.Cursor): DownloadRecord = DownloadRecord(
        videoId = c.getString(0),
        url = c.getString(1),
        title = c.getString(2),
        artist = c.getString(3),
        album = if (c.isNull(4)) null else c.getString(4),
        thumbnailUrl = if (c.isNull(5)) null else c.getString(5),
        artworkPath = if (c.isNull(6)) null else c.getString(6),
        durationSec = c.getLong(7),
        status = DownloadStatus.fromName(c.getString(8)),
        downloadedBytes = c.getLong(9),
        totalBytes = c.getLong(10),
        filePath = if (c.isNull(11)) null else c.getString(11),
        mediaStoreUri = if (c.isNull(12)) null else c.getString(12),
        mimeType = if (c.isNull(13)) null else c.getString(13),
        displayFileName = if (c.isNull(14)) null else c.getString(14),
        errorMessage = if (c.isNull(15)) null else c.getString(15),
        createdAt = c.getLong(16),
        completedAt = c.getLong(17),
    )

    private fun querySongs(sql: String, args: Array<String>? = null): List<SongItem> {
        val list = ArrayList<SongItem>()
        readableDatabase.rawQuery(sql, args).use { cursor ->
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
        private const val DB_VERSION = 4

        @Volatile
        private var instance: LibraryDatabase? = null

        private const val RECENT_MS = 14L * 24 * 60 * 60 * 1000

        fun get(context: Context): LibraryDatabase {
            return instance ?: synchronized(this) {
                instance ?: LibraryDatabase(context).also { instance = it }
            }
        }
    }
}
