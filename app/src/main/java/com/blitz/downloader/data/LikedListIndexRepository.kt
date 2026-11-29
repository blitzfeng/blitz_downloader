package com.blitz.downloader.data

import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.LikedListIndexItemEntity
import com.blitz.downloader.data.db.LikedListIndexSessionEntity

class LikedListIndexRepository(db: AppDatabase, internal val observationScope: () -> String) {
    private val dao = db.likedListIndexDao()

    fun sourceKey(ownerSecUserId: String, collectionId: String? = null): String =
        likedListIndexSourceKey(ownerSecUserId, collectionId)

    suspend fun session(ownerSecUserId: String) = dao.getSession(sourceKey(ownerSecUserId))
    suspend fun sourceOrder(ownerSecUserId: String, limit: Int, offset: Int) =
        dao.getBySourceOrder(sourceKey(ownerSecUserId), limit, offset)
    suspend fun createTimeOrder(ownerSecUserId: String, limit: Int, offset: Int) =
        dao.getByCreateTimeAsc(sourceKey(ownerSecUserId), limit, offset)
    suspend fun checkpoint(session: LikedListIndexSessionEntity, items: List<LikedListIndexItemEntity>,
                           overlaps: List<LikedListIndexItemEntity> = emptyList()) =
        dao.checkpointPage(session, items, overlaps)
    suspend fun replace(session: LikedListIndexSessionEntity) = dao.replaceSession(session)
    suspend fun existingIds(ownerSecUserId: String, awemeIds: List<String>): Set<String> =
        dao.existingAwemeIds(sourceKey(ownerSecUserId), awemeIds).toSet()
    suspend fun updateAnchor(owner: String, id: String, position: Long, offsetPx: Int) =
        dao.updateAnchor(sourceKey(owner), id, position, offsetPx)

    suspend fun anchorIndex(owner: String, session: LikedListIndexSessionEntity): Int {
        val position = session.anchorAwemeId?.let { dao.getItem(sourceKey(owner), it)?.sourcePosition }
            ?: session.anchorSourcePosition ?: return 0
        return dao.countBefore(sourceKey(owner), position)
    }

    suspend fun updateMedia(owner: String, item: com.blitz.downloader.model.VideoItemUiModel) =
        dao.updateMedia(sourceKey(owner), item.id, item.isPhoto, item.coverUrl,
            if (item.isPhoto) null else item.downloadUrl, LikedIndexMedia.encode(item))
}
