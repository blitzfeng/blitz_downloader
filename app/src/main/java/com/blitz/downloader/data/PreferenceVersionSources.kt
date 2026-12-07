package com.blitz.downloader.data

import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.TagThresholdExamples
import com.blitz.downloader.data.db.TagThresholdLearningExample
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceManifest
import com.blitz.downloader.model.PreferenceRule
import com.blitz.downloader.model.ThresholdPreferenceDecision

internal class PreferenceVersionSources(private val db: AppDatabase, private val cases: AiPreferenceCases) {
    data class Checked(val manifest: PreferenceManifest, val changedLegacyThresholds: Boolean = false)

    suspend fun thresholdReferences(): Map<Long, String> {
        val dao = db.tagThresholdDao()
        val pairs = dao.allExamples().associateBy { it.tagId }
        val references = dao.allReferences().groupBy { it.tagId }
        return (pairs.keys + references.keys).associateWith { id ->
            thresholdReferenceHash(pairs[id], references[id].orEmpty())
        }
    }

    suspend fun staleThresholdKeys(manifest: PreferenceManifest?, rules: List<PreferenceRule>): Set<String> {
        val thresholds = rules.filter { it.scope == "threshold" }
        if (manifest == null || thresholds.isEmpty()) return emptySet()
        val oldReferences = manifest.thresholdReferenceHashes
        val current = if (oldReferences != null) thresholdReferences() else emptyMap()
        val staleTags = manifest.staleThresholdTagIds.orEmpty()
        return thresholds.filter { rule -> rule.tagIds.any { id ->
            id in staleTags || (oldReferences != null && oldReferences[id] != current[id])
        } }.mapTo(mutableSetOf()) { it.scopeKey }
    }

    suspend fun check(runId: String?, manifest: PreferenceManifest, tags: List<TagEntity>): Checked? {
        val fingerprints = AiPreferenceCases.tagFingerprints(tags)
        if (manifest.tags.any { (id, hash) -> fingerprints[id] != hash }) return null
        val ordinaryHashes = manifest.ordinaryCaseHashes
        if (ordinaryHashes != null || manifest.tracksThresholdCases != true) {
            for (saved in manifest.cases) {
                val current = cases.read(saved.id, tags)?.stamp(includeThreshold = false) ?: return null
                if (current.revision != saved.revision || current.contentHash != (ordinaryHashes?.get(saved.id) ?: saved.contentHash)) return null
            }
            return Checked(manifest)
        }

        val oldOrdinaryHashes = mutableMapOf<String, String>()
        val changed = mutableSetOf<Long>()
        val excluded = manifest.excludedTagIds.orEmpty()
        var archived: Map<String, List<ThresholdPreferenceDecision>>? = null
        for (saved in manifest.cases) {
            val current = cases.read(saved.id, tags) ?: return null
            if (current.revision != saved.revision) return null
            val ordinary = current.stamp(includeThreshold = false).contentHash
            if (current.stamp() != saved) {
                // 用原批次中的门槛判断还原旧指纹，确认其他输入与当时完全一致。
                val historical = archived ?: archivedThresholds(runId)?.also { archived = it } ?: return null
                val actual = current.thresholdDecisions.orEmpty()
                val before = (historical[saved.id].orEmpty() + actual.filter { sample -> sample.tagIds.any { it in excluded } })
                    .sortedBy { it.ordinaryTagId }
                if (current.copy(thresholdDecisions = before.takeIf { it.isNotEmpty() }).stamp() != saved) return null
                val previousByTag = before.associateBy { it.ordinaryTagId }
                val currentByTag = actual.associateBy { it.ordinaryTagId }
                changed += (previousByTag.keys + currentByTag.keys).filter { previousByTag[it] != currentByTag[it] }
            }
            if (ordinary != saved.contentHash) oldOrdinaryHashes[saved.id] = ordinary
        }
        val stale = manifest.staleThresholdTagIds.orEmpty() + changed
        return Checked(manifest.copy(
            ordinaryCaseHashes = oldOrdinaryHashes,
            thresholdReferenceHashes = manifest.thresholdReferenceHashes ?: thresholdReferences().filterKeys { it in manifest.tags },
            staleThresholdTagIds = stale.takeIf { it.isNotEmpty() },
        ), changedLegacyThresholds = changed.isNotEmpty())
    }

    private data class ArchivedLeaf(val parts: List<LearningCasePart>?)

    private suspend fun archivedThresholds(runId: String?): Map<String, List<ThresholdPreferenceDecision>>? {
        runId ?: return null
        val dao = db.aiPreferenceDao()
        val ids = dao.leafNodeIds(runId)
        if (ids.isEmpty()) return null
        val result = mutableMapOf<String, MutableList<ThresholdPreferenceDecision>>()
        for (nodeId in ids) {
            val parts = dao.leafInput(nodeId)?.let { PreferenceJson.decode<ArchivedLeaf>(it) }?.parts ?: return null
            for (part in parts) result.getOrPut(part.caseId, ::mutableListOf).addAll(part.thresholdDecisions.orEmpty())
        }
        return result
    }
}

internal fun thresholdReferenceHash(pair: TagThresholdExamples?, references: List<TagThresholdLearningExample>): String =
    PreferenceJson.hash(PreferenceJson.encode(listOf(pair, references)))
