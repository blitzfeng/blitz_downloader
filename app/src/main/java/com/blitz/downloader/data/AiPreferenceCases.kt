package com.blitz.downloader.data

import androidx.room.withTransaction
import com.blitz.downloader.data.db.AiPreferenceCaseEntity
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.TagThresholdLearningExample
import com.blitz.downloader.model.PreferenceCaseStamp
import com.blitz.downloader.model.PreferenceDecision
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceJudgment
import com.blitz.downloader.model.PreferenceManifest
import com.blitz.downloader.model.PreferenceSource
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.model.ThresholdPreferenceDecision
import com.blitz.downloader.util.DownloadedMediaFileManager
import java.io.File

internal data class HumanEvidence(val tagId: Long, val reason: String, val path: String?, val hash: String?)

internal data class LearningCase(
    val id: String,
    val revision: Long,
    val analysisId: Long?,
    val desc: String,
    val currentTags: List<Long>,
    val decisions: List<PreferenceDecision>,
    val suggested: String,
    val visual: String,
    val evidencePaths: List<String>,
    val evidence: String? = null,
    val evidenceHash: String? = null,
    val thresholdDecisions: List<ThresholdPreferenceDecision>? = null,
    val corrections: List<HumanEvidence>? = null,
) {
    fun ordinary(): LearningCase? = takeIf { decisions.isNotEmpty() }?.copy(thresholdDecisions = null)

    fun inLearningScope(excludedTagIds: Set<Long>): LearningCase? {
        if (excludedTagIds.isEmpty()) return this
        val judgments = decisions.filterNot { it.tagId in excludedTagIds }
        val thresholds = thresholdDecisions?.filterNot { decision -> decision.tagIds.any { it in excludedTagIds } }
        if (judgments.isEmpty() && thresholds.isNullOrEmpty()) return null
        return copy(
            currentTags = currentTags.filterNot { it in excludedTagIds },
            decisions = judgments,
            corrections = corrections?.filterNot { it.tagId in excludedTagIds }?.takeIf { it.isNotEmpty() },
            thresholdDecisions = thresholds?.takeIf { it.isNotEmpty() },
        )
    }

    fun stamp(includeThreshold: Boolean = true) = PreferenceCaseStamp(id, revision, PreferenceJson.hash(PreferenceJson.encode(copy(
        analysisId = null,
        decisions = decisions.map { it.copy(modifiedAtMillis = 0, analysisId = null) },
        thresholdDecisions = thresholdDecisions.takeIf { includeThreshold },
    ))))
}

internal class AiPreferenceCases(private val db: AppDatabase) {
    private val dao = db.aiPreferenceDao()
    private val invalidation = PreferenceSourceInvalidation(db)

    suspend fun all(tags: List<TagEntity>): List<LearningCase> = buildList {
        var after: String? = null
        while (true) {
            val page = dao.casePage(after, 64)
            if (page.isEmpty()) break
            page.forEach { id -> get(id, tags)?.let(::add) }
            after = page.last()
        }
    }

    suspend fun get(id: String, tags: List<TagEntity>): LearningCase? = read(id, tags)?.takeIf {
        it.decisions.isNotEmpty() || !it.thresholdDecisions.isNullOrEmpty()
    }

    suspend fun read(id: String, tags: List<TagEntity>): LearningCase? {
        if (dao.isExcluded(id)) return null
        return snapshot(id, tags, dao.findCase(id))
    }

    suspend fun update(
        id: String,
        changes: Map<String, Pair<PreferenceJudgment, PreferenceSource>>,
        analysisId: Long? = null,
        forceRevision: Boolean = false,
    ) {
        if (changes.isEmpty()) return
        val tags = db.tagDao().getAllEntities()
        val old = dao.findCase(id)
        val baseline = snapshot(id, tags, old) ?: return
        val now = System.currentTimeMillis()
        val decisions = baseline.decisions.associateBy { it.tagId }.toMutableMap()
        for (tag in tags) {
            val (judgment, source) = changes[tag.tagName] ?: continue
            if (tag.id <= 0) continue
            val previous = decisions[tag.id]
            if (!source.isHuman && source != PreferenceSource.SKIPPED && previous?.source?.isHuman == true) continue
            decisions[tag.id] = PreferenceDecision(tag.id, judgment, source, analysisId, now)
        }
        if (decisions.isEmpty()) return
        val nextAnalysis = analysisId?.let { db.videoAiAnalysisDao().getById(it) }
            ?.takeIf { it.awemeId == id }
        val suggested = nextAnalysis?.suggestedTagIds ?: baseline.suggested
        val visual = nextAnalysis?.let { dao.visual(it.id)?.profileJson }.orEmpty().ifEmpty { baseline.visual }
        val paths = (evidenceFromSuggestions(suggested, decisions.keys) + baseline.evidencePaths).distinct()
        val savedDecisions = decisions.values.sortedBy { it.tagId }
        val hash = PreferenceJson.hash(PreferenceJson.encode(listOf(
            savedDecisions.map { it.copy(modifiedAtMillis = 0, analysisId = null) }, suggested, visual, paths, baseline.desc,
        )))
        val changed = forceRevision || old?.contentHash != hash
        val revision = (old?.revision ?: 0) + if (changed) 1 else 0
        dao.saveCase(AiPreferenceCaseEntity(
            id, revision, nextAnalysis?.id ?: baseline.analysisId, PreferenceJson.encode(savedDecisions),
            suggested, visual, PreferenceJson.encode(paths), baseline.desc, hash, now,
        ))
        if (changed) invalidation.casesChanged(setOf(id))
    }

    private fun evidenceFromSuggestions(suggested: String, ids: Set<Long>): List<String> =
        SuggestedTagCodec.decode(suggested).values.filter { it.tagId in ids }.mapNotNull { it.evidencePath }
            .filter { it.isNotBlank() }

    private suspend fun snapshot(id: String, tags: List<TagEntity>, row: AiPreferenceCaseEntity?): LearningCase? {
        val video = db.downloadedVideoDao().getByAwemeId(id) ?: return null
        val ids = tags.filter { it.id > 0 }.associate { it.tagName to it.id }
        val validIds = ids.values.toSet()
        val current = db.videoTagDao().getTagsForVideo(id).mapNotNull(ids::get).sorted()
        val oldFeedback = if (row == null) dao.latestFeedback(id) else emptyList()
        val analysisId = row?.analysisId ?: oldFeedback.firstOrNull()?.analysisId
        val decisions = (row?.let { PreferenceJson.decisions(it.judgmentsJson) } ?: oldFeedback
            .associateBy { it.tagId }.values.map {
                PreferenceDecision(
                    it.tagId, PreferenceJudgment.UNKNOWN, PreferenceSource.LEGACY_UNKNOWN,
                    it.analysisId, it.createdAtMillis, it.kind,
                )
            }).filter { it.tagId in validIds }.sortedBy { it.tagId }
        val paths = (row?.let { PreferenceJson.decode<List<String>>(it.evidenceJson) }
            ?: oldFeedback.mapNotNull { it.evidenceImagePath }) + video.coverPath
        val candidates = paths.filter { it.isNotBlank() }.distinct()
        val evidence = candidates.firstNotNullOfOrNull { path -> imageStamp(path)?.let { path to it } }
        val thresholdDecisions = thresholdDecisions(id, tags, current)
        // 纠正不会写回案例基线。仅投影仍与同次人工审核、当前标签一致的漏判。
        val corrections = db.videoAiAnalysisDao().reviewedCorrections(id).mapNotNull { row ->
            val decision = decisions.singleOrNull { it.tagId == row.tagId } ?: return@mapNotNull null
            if (!decision.source.isHuman || decision.judgment != PreferenceJudgment.POSITIVE ||
                row.tagId !in current || decision.analysisId == null ||
                db.videoAiAnalysisDao().getById(decision.analysisId)?.analysisUuid != row.analysisUuid) return@mapNotNull null
            val app = com.blitz.downloader.BlitzApp.instance
            val archive = DiagnosticStorage.archive(app)
            val saved = runCatching { archive.open(row.analysisUuid,id) }.getOrNull() ?: return@mapNotNull null
            if (!saved.usable) return@mapNotNull null
            val event = saved.events.lastOrNull { it.kind == "corrections" && it.targets == listOf(row.tagId.toString()) }
            if (event?.id != row.correctionUuid || !event.learn || event.state != "确认") return@mapNotNull null
            val pic = event.pictures.firstOrNull()
            val path = pic?.let { File(DiagnosticStorage.root(app),"${row.analysisUuid}/${it.path}").path }
            HumanEvidence(row.tagId,row.reason,path,pic?.path?.substringAfter('/')?.removeSuffix(".jpg"))
        }
        return LearningCase(
            id, row?.revision ?: 0, analysisId, video.desc, current, decisions,
            row?.suggestedJson ?: analysisId?.let { db.videoAiAnalysisDao().getById(it)?.suggestedTagIds }.orEmpty(),
            row?.visualJson ?: analysisId?.let { dao.visual(it)?.profileJson }.orEmpty(),
            candidates, evidence?.first, evidence?.second, thresholdDecisions.takeIf { it.isNotEmpty() },
            corrections.takeIf { it.isNotEmpty() },
        )
    }

    private suspend fun thresholdDecisions(
        id: String, tags: List<TagEntity>, current: List<Long>,
    ): List<ThresholdPreferenceDecision> {
        val usableIds = tags.filter { it.id in current && it.enableAi && !it.categoryOnly }.mapTo(mutableSetOf()) { it.id }
        val modifier = tags.firstOrNull {
            it.tagName == ThresholdComparison.MODIFIER && it.enableAi && !it.categoryOnly && it.id > 0
        }?.id ?: return emptyList()
        val threshold = db.tagThresholdDao()
        val decisions = mutableMapOf<Long, ThresholdPreferenceDecision>()
        val supplementalKinds = setOf(TagThresholdLearningExample.UPPER_EXTRA, TagThresholdLearningExample.LOWER_EXTRA)
        for (example in threshold.learningExamples(id).sortedBy { it.kind in supplementalKinds }) {
            if (example.tagId !in usableIds) continue
            if (example.kind == TagThresholdLearningExample.REVIEW && example.positive && modifier !in current) continue
            decisions[example.tagId] = ThresholdPreferenceDecision(
                example.tagId, modifier, example.positive, example.reason, example.kind,
            )
        }
        for (examples in threshold.examplesUsing(id)) {
            if (examples.tagId !in usableIds) continue
            val upper = examples.upperVideoId == id
            decisions[examples.tagId] = ThresholdPreferenceDecision(
                examples.tagId, modifier, upper,
                if (upper) examples.upperReason else examples.lowerReason, if (upper) "UPPER" else "LOWER",
            )
        }
        return decisions.values.sortedBy { it.ordinaryTagId }
    }

    suspend fun compatible(manifest: PreferenceManifest, tags: List<TagEntity>): Boolean {
        val fingerprints = tagFingerprints(tags)
        if (!manifest.tags.all { (id, hash) -> fingerprints[id] == hash }) return false
        return manifest.cases.all { stamp -> get(stamp.id, tags)?.stamp(manifest.tracksThresholdCases == true) == stamp }
    }

    companion object {
        fun tagFingerprints(tags: List<TagEntity>): Map<Long, String> {
            val ids = tags.associate { it.tagName to it.id }
            val ordinary=tags.filter { it.id > 0 }.sortedBy { it.id }.associate { tag ->
                val semantics = listOf(
                    tag.description, ids[tag.parentTagName], tag.isExclusive, tag.enableAi,
                )
                tag.id to PreferenceJson.hash(PreferenceJson.encode(
                    if (tag.categoryOnly) semantics + true else semantics,
                ))
            }
            val leads=tags.filter { it.canLead() }.associate {
                CompositeScope.forLead(it.id) to PreferenceJson.hash(CompositeScope.GUIDE+ordinary.getValue(it.id))
            }
            return ordinary + leads + (CompositeScope.KEY to PreferenceJson.hash(CompositeScope.GUIDE))
        }

        fun resolve(path: String): File = DownloadedMediaFileManager.resolveFile(path)

        private fun imageStamp(path: String): String? = runCatching {
            val file = resolve(path)
            if (!file.isFile || file.length() == 0L) null else "${file.length()}:${file.lastModified()}"
        }.getOrNull()

        fun fileFingerprint(path: String): String? = runCatching {
            val file = resolve(path)
            if (!file.isFile || file.length() == 0L) return null
            // 内容指纹用于识别同名替换，分块读取以限制内存占用。
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val size = stream.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            PreferenceJson.hex(digest.digest())
        }.getOrNull()
    }
}
