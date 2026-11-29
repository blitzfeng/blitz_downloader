package com.blitz.downloader.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.blitz.downloader.config.AppConfig
import com.blitz.downloader.data.DownloadSourceType
import com.blitz.downloader.data.RecoveryRelation
import com.blitz.downloader.data.RecoveryListSource
import com.google.gson.Gson

/** v32 只在候选的匹配方式中留有列表类型、来源 ID 和游标，没有保存作品的账号关系标志。 */
internal object RecoveryMetadataMigration : Migration(32, 33) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE downloaded_videos ADD COLUMN restoredFromFiles INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE media_recovery_work ADD COLUMN relationJson TEXT")
        db.execSQL("""UPDATE downloaded_videos SET restoredFromFiles=1 WHERE downloadType='recovered'
            OR id IN (SELECT videoRowId FROM media_recovery_record)""")
        // 文件时间只用于排序，真实的导入时间仍在恢复账本里。
        db.execSQL("""UPDATE downloaded_videos SET createdAtMillis=COALESCE((
            SELECT f.modified FROM media_recovery_record r JOIN media_recovery_batch b ON b.batchId=r.batchId
            JOIN media_recovery_file f ON f.sessionId=b.sessionId AND f.logicalPath=downloaded_videos.filePath
            WHERE r.videoRowId=downloaded_videos.id AND r.importedAt=downloaded_videos.createdAtMillis
                AND f.modified BETWEEN 1 AND r.importedAt), createdAtMillis) WHERE restoredFromFiles=1""")
        val names = mutableMapOf<String, String>()
        db.query("""SELECT collectId, MIN(collectionType) FROM downloaded_videos WHERE collectId!='' AND collectionType!='' AND collectionType!=collectId
            GROUP BY collectId HAVING COUNT(DISTINCT collectionType)=1""").use { rows ->
            while (rows.moveToNext()) names[rows.getString(0)] = rows.getString(1)
        }
        val gson = Gson()
        // 仅采用本次已提交的候选或尚待确认的候选。已排除路径不能替其他作品提供归属。
        db.query("""SELECT DISTINCT c.sessionId,c.awemeId,c.method,r.videoRowId FROM media_recovery_candidate c
            LEFT JOIN media_recovery_record r ON r.awemeId=c.awemeId AND c.state='APPLIED'
            LEFT JOIN media_recovery_batch b ON b.batchId=r.batchId
            WHERE c.method LIKE '列表 · %' AND c.state IN ('READY','REVIEW','CONFIRMED','APPLIED','STALE')
            AND (c.state!='APPLIED' OR b.sessionId=c.sessionId)""").use { rows ->
            while (rows.moveToNext()) {
                val label = rows.getString(2).removePrefix("列表 · ").substringBefore(" · ")
                val source = when (label.substringBefore('/')) {
                    "UserLike" -> RecoveryListSource(DownloadSourceType.LIKE)
                    "UserCollection" -> RecoveryListSource(DownloadSourceType.COLLECT)
                    "CollectsVideo" -> {
                        val id = label.substringAfter('/', "")
                        RecoveryListSource(DownloadSourceType.COLLECTS, id, names[id].orEmpty())
                    }
                    else -> continue
                }
                val relation = source.relation(0, 0)
                db.execSQL("UPDATE media_recovery_work SET relationJson=? WHERE sessionId=? AND awemeId=?",
                    arrayOf(gson.toJson(relation),rows.getString(0),rows.getString(1)))
                if (!rows.isNull(3)) applyRelation(db, rows.getLong(3), relation)
            }
        }
        // 已保存的本账号喜欢索引也可提供关系，含此前只从详情恢复的作品。
        db.query("""SELECT r.videoRowId, i.collectStat FROM liked_list_index_session s
            JOIN liked_list_index_item i ON i.sourceKey=s.sourceKey
            JOIN media_recovery_record r ON r.awemeId=i.awemeId
            WHERE s.sourceType='like' AND s.ownerSecUserId=?""", arrayOf(AppConfig.MY_SEC_USER_ID)).use { rows ->
            while (rows.moveToNext()) {
                applyRelation(db, rows.getLong(0), RecoveryListSource(DownloadSourceType.LIKE).relation(1, rows.getInt(1)))
            }
        }
    }

    private fun applyRelation(db: SupportSQLiteDatabase, row: Long, observed: RecoveryRelation) {
        db.query("""SELECT downloadType,collectId,collectionType,userRelation FROM downloaded_videos
            WHERE id=? AND restoredFromFiles=1""", arrayOf(row)).use { current ->
            if (!current.moveToFirst()) return
            val merged = RecoveryRelation(current.getString(0), current.getString(1), current.getString(2),
                current.getString(3)).merge(observed)
            db.execSQL("""UPDATE downloaded_videos SET downloadType=?,collectId=?,collectionType=?,
                userRelation=?,sourceOwnerSecUserId=? WHERE id=?""",
                arrayOf(merged.type,merged.folderId,merged.folderName,merged.labels,AppConfig.MY_SEC_USER_ID,row))
        }
    }
}
