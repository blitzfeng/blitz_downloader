package com.blitzfeng.blitzwatch.data.library

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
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

    @Query("""
        SELECT v.videoId, a.name AS author, v.title AS description, v.publishedAtSec,
               c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM videos v JOIN authors a USING(localId, authorKey)
        LEFT JOIN media_assets c ON c.localId = v.localId AND c.videoId = v.videoId AND c.role = 'cover'
        WHERE v.localId = :id AND v.available = 1
        ORDER BY v.downloadedAtMs DESC, v.videoId DESC LIMIT :limit OFFSET :offset
    """)
    abstract suspend fun homePage(id: String, offset: Int, limit: Int): List<HomeVideo>

    // SQLite 的 IS 可比较两个空值。锚点失效时外层查询无记录，交由调用方回退。
    @Query("""
        SELECT (SELECT COUNT(*) FROM videos v WHERE v.localId = :id AND v.available = 1 AND (
            v.downloadedAtMs > anchor.downloadedAtMs OR
            (v.downloadedAtMs IS NOT NULL AND anchor.downloadedAtMs IS NULL) OR
            (v.downloadedAtMs IS anchor.downloadedAtMs AND v.videoId > anchor.videoId)
        )) FROM videos anchor WHERE anchor.localId = :id AND anchor.videoId = :videoId AND anchor.available = 1
    """)
    abstract suspend fun rank(id: String, videoId: String): Int?

    @Query("SELECT * $AVAILABLE AND videoId = :videoId")
    abstract suspend fun video(id: String, videoId: String): Video?

    @Query("SELECT media_assets.* FROM media_assets JOIN videos USING(localId, videoId) WHERE localId = :id AND videoId = :videoId AND available = 1")
    abstract suspend fun resources(id: String, videoId: String): List<Asset>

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

    // 列名只取枚举。逆向扫描复合索引，未知值排在末尾，同值用字符串 ID 决定顺序。
    private fun ordered(order: VideoOrder) =
        "FROM videos WHERE localId = ? AND available = 1 ORDER BY ${order.column} DESC, videoId DESC"

    suspend fun page(id: String, order: VideoOrder, offset: Int, limit: Int = 50): List<Video> {
        require(offset >= 0 && limit > 0)
        return queryPage(SimpleSQLiteQuery("SELECT * ${ordered(order)} LIMIT ? OFFSET ?", arrayOf(id, limit, offset)))
    }

    suspend fun orderedIds(id: String, order: VideoOrder) =
        queryIds(SimpleSQLiteQuery("SELECT videoId ${ordered(order)}", arrayOf(id)))

    @RawQuery protected abstract suspend fun queryPage(query: SupportSQLiteQuery): List<Video>
    @RawQuery protected abstract suspend fun queryIds(query: SupportSQLiteQuery): List<String>

    @Query(
        "SELECT (SELECT COUNT(*) $AVAILABLE) AS videos, " +
            "(SELECT COUNT(*) FROM authors WHERE localId = :id AND authorKey IN (SELECT authorKey $AVAILABLE)) AS authors, " +
            "(SELECT COUNT(*) FROM tags WHERE localId = :id AND tagKey IN (SELECT tagKey $LINKS)) AS tags, " +
            "(SELECT COUNT(*) $LINKS) AS links, " +
            "(SELECT COUNT(*) FROM media_assets JOIN videos USING(localId, videoId) WHERE localId = :id AND available = 1) AS assets"
    )
    abstract suspend fun counts(id: String): Counts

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
