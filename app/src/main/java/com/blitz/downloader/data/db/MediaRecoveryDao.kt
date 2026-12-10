package com.blitz.downloader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.blitz.downloader.data.LOCAL_FILE_PREFIX
import kotlinx.coroutines.flow.Flow

private const val UNBOUND_FILES = """ FROM media_recovery_file WHERE sessionId=:id
    AND kind IN ('VIDEO','IMAGE') AND referenced=0 AND awemeId IS NULL"""

private const val REMOTE_ONLY_WORKS = """ FROM media_recovery_candidate c
    JOIN media_recovery_work w ON w.sessionId=c.sessionId AND w.awemeId=c.awemeId
    WHERE c.sessionId=:id AND c.state='REMOTE_ONLY'
    AND NOT EXISTS(SELECT 1 FROM downloaded_videos d WHERE d.awemeId=c.awemeId)
    AND NOT EXISTS(SELECT 1 FROM media_recovery_candidate chosen WHERE chosen.sessionId=:id
        AND chosen.awemeId=c.awemeId AND chosen.state IN ('CONFIRMED','APPLIED','ALREADY_PRESENT'))"""

@Dao
interface MediaRecoveryDao {
    @Insert suspend fun insert(session: RecoverySession)
    @Insert suspend fun insertFiles(files: List<RecoveryFile>)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertWorks(works: List<RecoveryWork>)
    @Insert suspend fun insert(candidate: RecoveryCandidate)
    @Insert suspend fun insert(batch: RecoveryBatch)
    @Insert suspend fun insertItems(items: List<RecoveryBatchItem>)
    @Insert suspend fun insert(record: RecoveryRecord)
    @Update suspend fun update(session: RecoverySession)
    @Update suspend fun update(work: RecoveryWork)
    @Update suspend fun update(batch: RecoveryBatch)
    @Update suspend fun update(item: RecoveryBatchItem)

    @Query("SELECT * FROM media_recovery_session ORDER BY generation DESC LIMIT 1")
    fun latest(): Flow<RecoverySession?>
    @Query("SELECT IFNULL(MAX(retryAfter),0) FROM media_recovery_session")
    suspend fun nextQueryTime(): Long
    @Query("SELECT * FROM media_recovery_session ORDER BY generation DESC")
    suspend fun sessions(): List<RecoverySession>
    @Query("SELECT * FROM media_recovery_session WHERE sessionId=:id")
    suspend fun session(id: String): RecoverySession?
    @Query("SELECT * FROM media_recovery_session WHERE state NOT IN ('SCANNING','SCAN_FAILED') AND stage != 'SCAN' ORDER BY generation DESC LIMIT 1")
    suspend fun lastCompleteScan(): RecoverySession?
    @Query("SELECT * FROM media_recovery_file WHERE sessionId=:id ORDER BY logicalPath")
    suspend fun files(id: String): List<RecoveryFile>
    @Query("SELECT logicalPath FROM media_recovery_file WHERE sessionId=:id")
    suspend fun scannedPaths(id: String): List<String>
    @Query("UPDATE media_recovery_file SET fullSha256=:digest WHERE sessionId=:id AND logicalPath=:path")
    suspend fun cacheFullHash(id: String, path: String,digest: String)
    @Query("SELECT * FROM media_recovery_file WHERE sessionId=:id AND logicalPath=:path")
    suspend fun file(id: String, path: String): RecoveryFile?
    @Query("""SELECT * FROM media_recovery_file WHERE sessionId=:id AND groupKey=:album AND kind IN ('IMAGE','LIVE')
        ORDER BY ordinal IS NULL, ordinal, kind, logicalPath""")
    suspend fun albumFiles(id: String, album: String): List<RecoveryFile>
    @Query("UPDATE media_recovery_file SET referenced=1 WHERE sessionId=:id AND logicalPath IN (:paths)")
    suspend fun markReferenced(id: String, paths: List<String>)

    @Query("""
        SELECT c.* FROM media_recovery_candidate c
        WHERE c.sessionId=:id AND c.groupKey=:path AND c.awemeId!=:work AND c.state!='EXCLUDED'
          AND (c.state='CONFIRMED' OR NOT EXISTS (
            SELECT 1 FROM media_recovery_candidate chosen WHERE chosen.sessionId=c.sessionId
              AND chosen.awemeId=c.awemeId AND chosen.state='CONFIRMED'
          ))
    """)
    suspend fun competingCandidates(id: String, path: String, work: String): List<RecoveryCandidate>

    @Query("SELECT * FROM media_recovery_work WHERE sessionId=:id ORDER BY awemeId")
    suspend fun works(id: String): List<RecoveryWork>
    @Query("SELECT * FROM media_recovery_work WHERE sessionId=:id AND awemeId=:work")
    suspend fun work(id: String, work: String): RecoveryWork?
    @Query("SELECT * FROM media_recovery_candidate WHERE sessionId=:id AND awemeId=:work ORDER BY groupKey")
    suspend fun candidates(id: String, work: String): List<RecoveryCandidate>
    // 在分页前按作品筛选。保留审核历史，旧扫描里的备选文件也遵守当前选择。
    @Query("""
        SELECT c.* FROM media_recovery_candidate c
        WHERE c.sessionId=:id AND c.state IN (:states)
          AND (c.state IN ('APPLIED','ALREADY_PRESENT') OR (
            NOT EXISTS (SELECT 1 FROM downloaded_videos d WHERE d.awemeId=c.awemeId)
            AND (c.state='CONFIRMED' OR NOT EXISTS (
              SELECT 1 FROM media_recovery_candidate chosen
              WHERE chosen.sessionId=c.sessionId AND chosen.awemeId=c.awemeId
                AND chosen.state IN ('CONFIRMED','APPLIED','ALREADY_PRESENT')
            ))
          ))
        ORDER BY c.awemeId,c.groupKey LIMIT 50 OFFSET :offset
    """)
    fun page(id: String, states: List<String>, offset: Int): Flow<List<RecoveryCandidate>>
    @Query("UPDATE media_recovery_candidate SET state=:state,revision=revision+1,fingerprint=:hash,confirmedAt=:at,inputsJson=COALESCE(:inputs,inputsJson),reason=COALESCE(:reason,reason) WHERE sessionId=:id AND awemeId=:work AND groupKey=:groupKey AND revision=:revision")
    suspend fun review(id: String, work: String, groupKey: String, revision: Long, state: String, hash: String, at: Long, inputs: String? = null, reason: String? = null): Int
    @Query("UPDATE media_recovery_session SET state='INTERRUPTED' WHERE state IN ('SCANNING','FETCHING','MATCHING','WRITING')")
    suspend fun interruptSessions()
    @Query("SELECT * FROM media_recovery_batch WHERE state IN ('BACKING_UP','BACKUP_VERIFIED','COMMITTING')")
    suspend fun interruptedWrites(): List<RecoveryBatch>
    @Query("UPDATE media_recovery_batch SET state='INTERRUPTED' WHERE state IN ('PLANNED','BACKING_UP','BACKUP_VERIFIED','COMMITTING')")
    suspend fun interruptBatches()
    @Query("SELECT * FROM media_recovery_batch ORDER BY createdAt DESC,part")
    fun history(): Flow<List<RecoveryBatch>>
    @Query("SELECT * FROM media_recovery_batch_item WHERE batchId=:id ORDER BY awemeId")
    suspend fun items(id: String): List<RecoveryBatchItem>
    @Query("SELECT * FROM media_recovery_work WHERE sessionId=:id AND state NOT IN ('SUCCESS','PENDING','ALREADY_PRESENT','LOCAL_FILE') ORDER BY awemeId LIMIT 50 OFFSET :offset")
    fun workErrors(id: String, offset: Int): Flow<List<RecoveryWork>>
    @Query("""SELECT w.authScopeHash FROM media_recovery_record r JOIN media_recovery_batch b ON b.batchId=r.batchId
        JOIN media_recovery_work w ON w.sessionId=b.sessionId AND w.awemeId=r.awemeId WHERE r.videoRowId=:rowId""")
    suspend fun restoredAccountScope(rowId: Long): String?

    @Query("SELECT COUNT(*) FROM media_recovery_record")
    suspend fun recoveredCount(): Int
    @Query("SELECT COUNT(*) FROM downloaded_videos")
    fun downloadCount(): Flow<Int>
    @Query("SELECT COUNT(*) FROM media_recovery_work WHERE sessionId=:id AND state!='LOCAL_FILE'")
    fun workCount(id: String): Flow<Int>
    @Query("SELECT COUNT(*) FROM media_recovery_work WHERE sessionId=:id AND state='SUCCESS'")
    fun successCount(id: String): Flow<Int>
    @Query("""
        SELECT c.* FROM media_recovery_candidate c
        WHERE c.sessionId=:id AND c.state='CONFIRMED'
          AND NOT EXISTS (SELECT 1 FROM downloaded_videos d WHERE d.awemeId=c.awemeId)
        ORDER BY c.awemeId,c.groupKey
    """)
    fun pendingConfirmed(id: String): Flow<List<RecoveryCandidate>>
    @Query("SELECT * FROM media_recovery_batch WHERE batchId=:id")
    suspend fun batch(id: String): RecoveryBatch?
    @Query("DELETE FROM media_recovery_candidate WHERE sessionId=:id AND awemeId=:work AND state NOT IN ('APPLIED','ALREADY_PRESENT')")
    suspend fun resetCandidates(id: String, work: String)
    @Query("DELETE FROM media_recovery_candidate WHERE sessionId=:id AND awemeId=:work AND groupKey='' AND state='REMOTE_ONLY'")
    suspend fun deleteUnmatchedPlaceholder(id: String, work: String): Int
    @Query("DELETE FROM media_recovery_candidate WHERE sessionId=:id AND awemeId=:work AND state NOT IN ('EXCLUDED','CONFIRMED','APPLIED','ALREADY_PRESENT')")
    suspend fun resetListSuggestions(id: String, work: String)
    @Query("SELECT *" + UNBOUND_FILES + " ORDER BY logicalPath LIMIT 50 OFFSET :offset")
    fun unbound(id: String, offset: Int): Flow<List<RecoveryFile>>
    @Query("SELECT logicalPath, kind" + UNBOUND_FILES)
    fun unboundPaths(id: String): Flow<List<UnboundPath>>

    @Query("DELETE" + UNBOUND_FILES + " AND logicalPath=:path")
    suspend fun deleteUnboundFile(id: String, path: String): Int

    @Query("SELECT COUNT(*) FROM media_recovery_file WHERE sessionId=:id")
    suspend fun scannedFileCount(id: String): Int

    @Query("""SELECT * FROM media_recovery_candidate WHERE sessionId=:id
        AND groupKey!='' AND state!='EXCLUDED'""")
    suspend fun fileCandidates(id: String): List<RecoveryCandidate>

    @androidx.room.Delete
    suspend fun deleteCandidate(candidate: RecoveryCandidate): Int

    @Query("SELECT c.*" + REMOTE_ONLY_WORKS + " AND c.awemeId=:work AND c.groupKey=''")
    suspend fun unmatchedRemote(id: String, work: String): RecoveryCandidate?

    @Query("""DELETE FROM media_recovery_work WHERE sessionId=:id AND awemeId=:work
        AND NOT EXISTS (SELECT 1 FROM media_recovery_candidate WHERE sessionId=:id AND awemeId=:work)""")
    suspend fun deleteWorkWithoutCandidates(id: String, work: String)

    @Query("SELECT c.*, w.detailJson" + REMOTE_ONLY_WORKS)
    fun remoteOnly(id: String): Flow<List<UnmatchedWork>>

    @Query("SELECT (SELECT COUNT(*)" + UNBOUND_FILES + ") AS localFiles, " +
        "(SELECT COUNT(*)" + REMOTE_ONLY_WORKS + ") AS remoteWorks")
    fun unmatchedCounts(id: String): Flow<UnmatchedCounts>

    @Query("""SELECT userName FROM downloaded_videos WHERE userName!=''
        UNION SELECT authorNickname FROM liked_list_index_item WHERE authorNickname!=''
        UNION SELECT nickname FROM media_recovery_author
        UNION SELECT fileAuthor FROM media_recovery_author_alias""")
    fun knownNicknames(): Flow<List<String>>

    @Query("""SELECT userName AS nickname, videoAuthorSecUserId AS secUserId FROM downloaded_videos WHERE userName!=''
        UNION SELECT authorNickname, authorSecUserId FROM liked_list_index_item WHERE authorNickname!=''
        UNION SELECT nickname, secUserId FROM media_recovery_author
        ORDER BY nickname COLLATE NOCASE, secUserId""")
    fun authorDirectory(): Flow<List<RecoveryAuthor>>

    @Query("SELECT * FROM media_recovery_author_alias ORDER BY fileAuthor")
    fun authorAliases(): Flow<List<RecoveryAuthorAlias>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAlias(alias: RecoveryAuthorAlias)

    @Query("DELETE FROM media_recovery_author_alias WHERE fileAuthor=:prefix")
    suspend fun removeAlias(prefix: String)

    @Query("""DELETE FROM media_recovery_candidate WHERE sessionId=:session AND groupKey IN (:paths)
        AND state IN ('READY','REVIEW','STALE') AND confirmedAt=0""")
    suspend fun clearUnreviewedSuggestions(session: String, paths: List<String>)

    @Query("""UPDATE liked_list_index_item SET matchedScan=NULL WHERE matchedScan IS NOT NULL
        AND (authorSecUserId IN (:ids) OR authorNickname=:oldName)""")
    suspend fun revisitAuthors(ids: List<String>, oldName: String)

    @Query("SELECT filePath FROM downloaded_videos WHERE restoredFromFiles=1 AND awemeId GLOB '${LOCAL_FILE_PREFIX}*'")
    suspend fun localAuthorPaths(): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun rememberAuthors(authors: List<RecoveryAuthor>)

    @Query("""SELECT videoAuthorSecUserId FROM downloaded_videos WHERE userName=:author AND videoAuthorSecUserId!=''
        UNION SELECT authorSecUserId FROM liked_list_index_item WHERE authorNickname=:author AND authorSecUserId!=''
        UNION SELECT secUserId FROM media_recovery_author WHERE nickname=:author""")
    suspend fun localAuthorIds(author: String): List<String>

    @Query("UPDATE media_recovery_file SET awemeId=:work WHERE sessionId=:id AND logicalPath=:path AND awemeId IS NULL AND referenced=0 AND kind IN ('VIDEO','IMAGE','LIVE')")
    suspend fun bind(id: String, path: String, work: String): Int
    @Query("SELECT inputsJson FROM media_recovery_record")
    suspend fun provenanceInputs(): List<String>
    @Query("SELECT * FROM media_recovery_record WHERE awemeId=:id")
    suspend fun provenance(id: String): RecoveryRecord?
}

data class UnboundPath(val logicalPath: String, val kind: String)
data class UnmatchedCounts(val localFiles: Int, val remoteWorks: Int)
data class UnmatchedWork(@androidx.room.Embedded val candidate: RecoveryCandidate, val detailJson: String?)
