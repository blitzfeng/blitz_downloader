package com.blitz.downloader.data

import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceManifest

internal class PreferenceSourceInvalidation(db: AppDatabase) {
    private val dao = db.aiPreferenceDao()

    suspend fun casesChanged(ids: Set<String>) {
        if (ids.isEmpty()) return
        invalidate("引用案例已变化或被排除") { manifest -> manifest.cases.any { it.id in ids } }
    }

    suspend fun thresholdCasesChanged(tagId: Long, ids: Set<String>, referenceChanged: Boolean = false) {
        if (ids.isEmpty()) return
        for (profile in dao.usableProfiles()) {
            val manifest = PreferenceJson.decode<PreferenceManifest>(profile.manifestJson) ?: continue
            if (manifest.tracksThresholdCases != true || tagId !in manifest.tags ||
                (referenceChanged && manifest.thresholdReferenceHashes != null) ||
                (!referenceChanged && manifest.cases.none { it.id in ids })) continue
            val marked = manifest.staleThresholdTagIds.orEmpty()
            if (tagId !in marked) {
                dao.saveProfile(profile.copy(manifestJson = PreferenceJson.encode(manifest.copy(staleThresholdTagIds = marked + tagId))))
            }
        }
        invalidateRuns("引用的夯门槛案例已变化") { manifest ->
            manifest.tracksThresholdCases == true && manifest.cases.any { it.id in ids }
        }
    }

    suspend fun tagsChanged(fingerprints: Map<Long, String>) {
        invalidate("引用标签的定义已变化") { manifest -> manifest.tags.any { (id, hash) -> fingerprints[id] != hash } }
    }

    private suspend fun invalidate(message: String, matches: (PreferenceManifest) -> Boolean) {
        for (profile in dao.usableProfiles()) {
            if (affected(profile.manifestJson, matches)) dao.saveProfile(profile.copy(status = "INVALID"))
        }
        invalidateRuns(message, matches)
    }

    private suspend fun invalidateRuns(message: String, matches: (PreferenceManifest) -> Boolean) {
        for (run in dao.resumableRuns()) {
            if (affected(run.manifestJson, matches)) {
                dao.saveRun(run.copy(status = "STALE", lastError = message, updatedAtMillis = System.currentTimeMillis()))
            }
        }
    }

    private fun affected(json: String, matches: (PreferenceManifest) -> Boolean) =
        PreferenceJson.decode<PreferenceManifest>(json)?.let { runCatching { matches(it) }.getOrDefault(true) } ?: true
}
