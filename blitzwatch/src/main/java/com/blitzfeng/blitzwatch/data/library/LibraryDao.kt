package com.blitzfeng.blitzwatch.data.library

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteQuery
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import kotlinx.coroutines.flow.Flow

internal enum class VideoOrder(val column: String) {
    DOWNLOADED("downloadedAtMs"), PUBLISHED("publishedAtSec"), LIKES("diggCount"),
}

private const val AVAILABLE = "FROM videos WHERE localId = :id AND available = 1"
private const val LINKS = "FROM video_tags JOIN videos USING(localId, videoId) WHERE localId = :id AND available = 1"

@Dao
internal abstract class LibraryDao {
    @Query("SELECT * FROM libraries WHERE site = :site AND accountId = :account AND libraryId = :remote")
    abstract suspend fun find(site: String, account: Long, remote: String): Library?

    suspend fun find(scope: LibraryScope) = find(scope.site, scope.accountId, scope.libraryId)

    @Query("SELECT COUNT(*) $AVAILABLE")
    abstract fun observeCount(id: String): Flow<Int>

    @Query("SELECT COUNT(*) $AVAILABLE")
    abstract suspend fun availableCount(id: String): Int

    @RawQuery abstract suspend fun homePage(query: SupportSQLiteQuery): List<HomeVideo>
    @RawQuery abstract suspend fun rank(query: SupportSQLiteQuery): Int?
    @RawQuery abstract suspend fun count(query: SupportSQLiteQuery): Int
    @RawQuery abstract suspend fun candidates(query: SupportSQLiteQuery): List<Candidate>

    @Query("SELECT * $AVAILABLE AND videoId = :videoId")
    abstract suspend fun video(id: String, videoId: String): Video?

    @Query("SELECT media_assets.* FROM media_assets JOIN videos USING(localId, videoId) WHERE localId = :id AND videoId = :videoId AND available = 1")
    abstract suspend fun resources(id: String, videoId: String): List<Asset>

    @Query("SELECT name FROM authors WHERE localId = :id AND authorKey = :key")
    abstract suspend fun authorName(id: String, key: String): String?

    @Query("SELECT name FROM tags JOIN video_tags USING(localId, tagKey) WHERE localId = :id AND videoId = :videoId ORDER BY tagKey")
    abstract suspend fun tagNames(id: String, videoId: String): List<String>

    @Query("SELECT * FROM authors WHERE localId = :id AND authorKey IN (SELECT authorKey $AVAILABLE)")
    abstract suspend fun authors(id: String): List<Author>

    @Query("SELECT * FROM tags WHERE localId = :id AND tagKey IN (SELECT tagKey $LINKS)")
    abstract suspend fun tags(id: String): List<Tag>

    @Query("SELECT videoId $AVAILABLE AND authorKey = :key ORDER BY videoId")
    abstract suspend fun byAuthor(id: String, key: String): List<String>

    @Query("SELECT videoId $LINKS AND tagKey = :key ORDER BY videoId")
    abstract suspend fun byTag(id: String, key: String): List<String>

    @Query("SELECT tagKey $LINKS AND videoId = :videoId ORDER BY tagKey")
    abstract suspend fun tagKeys(id: String, videoId: String): List<String>

    suspend fun page(id: String, order: VideoOrder, offset: Int, limit: Int = 50): List<Video> {
        require(offset >= 0 && limit > 0)
        return queryPage(VideoSql(id, VideoQuery(order = order)).page(offset, limit))
    }

    suspend fun orderedIds(id: String, order: VideoOrder) =
        queryStrings(VideoSql(id, VideoQuery(order = order)).ids())

    @RawQuery protected abstract suspend fun queryPage(query: SupportSQLiteQuery): List<Video>
    @RawQuery abstract suspend fun queryStrings(query: SupportSQLiteQuery): List<String>

    @Query(
        "SELECT (SELECT COUNT(*) $AVAILABLE) AS videos, " +
            "(SELECT COUNT(*) FROM authors WHERE localId = :id AND authorKey IN (SELECT authorKey $AVAILABLE)) AS authors, " +
            "(SELECT COUNT(*) FROM tags WHERE localId = :id AND tagKey IN (SELECT tagKey $LINKS)) AS tags, " +
            "(SELECT COUNT(*) $LINKS) AS links, " +
            "(SELECT COUNT(*) FROM media_assets JOIN videos USING(localId, videoId) WHERE localId = :id AND available = 1) AS assets"
    )
    abstract suspend fun counts(id: String): Counts

    @Query("""
        SELECT v.videoId, v.title, v.authorKey AS folder, a.name AS groupTitle, v.downloadedAtMs AS modified,
               c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size,
               b.path AS album_path, b.sha256 AS album_sha256, b.size AS album_size,
               p.positionMs, p.updatedMs, p.intent
        FROM videos v JOIN authors a USING(localId, authorKey)
        JOIN media_assets m ON m.localId=v.localId AND m.videoId=v.videoId AND m.role='video'
        LEFT JOIN media_assets c ON c.localId=v.localId AND c.videoId=v.videoId AND c.role='cover'
        LEFT JOIN media_assets b ON b.localId=v.localId AND b.videoId=v.videoId AND b.role='album_cover'
        LEFT JOIN playback_progress p ON p.localId=v.localId AND p.purpose='home/' || v.videoId
            AND p.sha256=m.sha256 AND p.size=m.size
        WHERE v.localId=:id AND v.available=1 AND v.homeOrder IS NOT NULL ORDER BY v.homeOrder
    """)
    abstract suspend fun homeRows(id: String): List<HomeRow>

    @Query("SELECT * FROM videos WHERE localId = :id")
    abstract suspend fun allVideos(id: String): List<Video>
    @Query("SELECT * FROM authors WHERE localId = :id")
    abstract suspend fun allAuthors(id: String): List<Author>
    @Query("SELECT * FROM tags WHERE localId = :id")
    abstract suspend fun allTags(id: String): List<Tag>
    @Query("SELECT * FROM video_tags WHERE localId = :id")
    abstract suspend fun allLinks(id: String): List<VideoTag>
    @Query("SELECT * FROM media_assets WHERE localId = :id")
    abstract suspend fun allAssets(id: String): List<Asset>

    @Insert abstract suspend fun insert(row: Library)
    @Update abstract suspend fun update(row: Library)
    @Upsert abstract suspend fun writeAuthors(rows: List<Author>)
    @Upsert abstract suspend fun writeTags(rows: List<Tag>)
    @Upsert abstract suspend fun writeVideos(rows: List<Video>)
    @Upsert abstract suspend fun writeAssets(rows: List<Asset>)
    @Insert abstract suspend fun addLinks(rows: List<VideoTag>)
    @Delete abstract suspend fun removeLinks(rows: List<VideoTag>)
    @Delete abstract suspend fun removeAssets(rows: List<Asset>)
}
