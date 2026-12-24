package com.blitz.downloader.data

import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.model.Attribution
import com.blitz.downloader.data.db.CompositeAnnotation

import android.content.Context
import androidx.room.withTransaction
import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.config.AiService
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.TagThresholdExamples
import com.blitz.downloader.data.db.TagThresholdLearningExample
import com.blitz.downloader.data.db.TagThresholdReview
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.LlmResponseException
import com.blitz.downloader.llm.TagThresholdRequest
import com.blitz.downloader.llm.providers.OpenAiProvider
import com.blitz.downloader.model.ThresholdBasis
import com.blitz.downloader.model.TagThresholdInput
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.ThresholdFinding
import com.blitz.downloader.model.ThresholdReference
import com.blitz.downloader.model.ThresholdStep
import com.blitz.downloader.model.ThresholdSupplements
import com.blitz.downloader.model.ThresholdVerdict
import com.blitz.downloader.service.AiWorkGate
import com.blitz.downloader.util.DownloadedMediaFileManager
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import com.blitz.downloader.model.PreferenceJson
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class TagThresholdRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val tags: VideoTagRepository,
    private val providerFor: (AiConnectionConfig) -> OpenAiProvider = { OpenAiProvider(it) },
) {
    private val dao = db.tagThresholdDao()
    private val gson = Gson()
    private val frames = TagThresholdFrames(context.filesDir)
    private val stepType = object : TypeToken<Map<String, ThresholdStep>>() {}.type
    private val idsType = object : TypeToken<List<String>>() {}.type

    fun observeReviews() = dao.observeReviews().map { saved -> saved.map(::decode) }

    suspend fun readReview(id: String) = dao.review(id)?.let(::decode)

    suspend fun ordinaryTags(): List<TagEntity> = db.withTransaction {
        tags.backfillTagIds()
        tags.getAvailableTagEntities().filter { it.enableAi && !it.categoryOnly && it.tagName != ThresholdComparison.MODIFIER }
    }

    suspend fun configuredGroups() = dao.allExamples().map { it.tagId }.filter { CompositeScope.isGroup(it) }.toSet()

    suspend fun examples(tagId: Long) = dao.examples(tagId)

    suspend fun excellent(tagId: Long): List<ThresholdReference> = dao.excellent(tagId).map {
        ThresholdReference(it.videoId, it.reason)
    }

    suspend fun supplements(tagId: Long): ThresholdSupplements = dao.references(tagId).toSupplements()

    suspend fun annotations(scope:Long=CompositeScope.KEY) = db.attributionDao().scopeAnnotations(scope).mapNotNull { row ->
        PreferenceJson.decode<Attribution>(row.payload)?.let { row.video to it }
    }.toMap()

    suspend fun sampleTags() = db.tagDao().getAllEntities()

    suspend fun samplePage(filter: SampleFilter, after: SampleCursor? = null): SamplePage = withContext(Dispatchers.IO) {
        val picked = mutableListOf<ThresholdVideo>()
        var cursor = after
        var last: SampleCursor? = null
        var next: SampleCursor? = null
        // 只预读一个可用候选来判断能否翻页。失效文件和其他槽位占用的作品不占名额。
        scan@ while (true) {
            val rows = db.downloadedVideoDao().getPageRawSorted(filter.sql(cursor))
            for (row in rows) {
                ensureActive()
                cursor = SampleCursor(row.createdAtMillis, row.id)
                if (row.awemeId in filter.reserved) continue
                val item = video(row)
                if (item.file == null) continue
                if (picked.size == SAMPLE_PAGE_SIZE) {
                    next = last
                    break@scan
                }
                picked.add(item)
                last = cursor
            }
            if (rows.size <= SAMPLE_PAGE_SIZE) break
        }
        val names = tags.getTagsMapForVideos(picked.map { it.id })
        SamplePage(picked.map { it.copy(tagNames = names[it.id].orEmpty()) }, next)
    }

    suspend fun selectedVideos(ids: List<String>): Map<String, ThresholdVideo> = withContext(Dispatchers.IO) {
        val labels = mutableMapOf<String, List<String>>()
        for (batch in ids.distinct().chunked(500)) labels.putAll(tags.getTagsMapForVideos(batch))
        videos(ids).associate { it.id to it.copy(tagNames = labels[it.id].orEmpty()) }
    }

    suspend fun videos(ids: List<String>): List<ThresholdVideo> = withContext(Dispatchers.IO) {
        ids.distinct().chunked(500).flatMap { batch -> db.downloadedVideoDao().getByAwemeIds(batch) }.map(::video)
    }

    suspend fun removeMainExamples(expected: TagThresholdExamples) = db.withTransaction {
        check(dao.examples(expected.tagId) == expected) { "样例已变化，请刷新后重新操作" }
        dao.deleteExamples(expected.tagId)
        PreferenceSourceInvalidation(db).thresholdCasesChanged(expected.tagId,
            setOf(expected.upperVideoId,expected.lowerVideoId),referenceChanged=true)
    }

    suspend fun saveExamples(examples: TagThresholdExamples, excellent: List<ThresholdReference>? = null,
        supplements: ThresholdSupplements? = null, annotations:Map<String,Attribution>?=null) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val composite=CompositeScope.isGroup(examples.tagId)
            val tag=if(composite) db.tagDao().getAllEntities().resolveGroup(examples.tagId) else requireTag(examples.tagId)
            val upper = ThresholdBasis.normalize(examples.upperReason)
            val lower = ThresholdBasis.normalize(examples.lowerReason)
            require(ThresholdBasis.withinLimit(upper) && ThresholdBasis.withinLimit(lower)) {
                "样例原因过长"
            }
            require(examples.upperVideoId != examples.lowerVideoId) { "请选择两条不同的样例视频" }
            require(usableExample(examples.upperVideoId, tag.tagName,composite) && usableExample(examples.lowerVideoId, tag.tagName,composite)) {
                if(composite) "两条综合样例都需要可播放的本地视频" else "样例需要有这个普通标签，并且本地视频可播放"
            }
            val revised = examples.copy(upperReason = upper, lowerReason = lower)
            val previous = dao.examples(tag.id)
            val oldExcellent = this@TagThresholdRepository.excellent(tag.id)
            val oldSupplements = this@TagThresholdRepository.supplements(tag.id)
            fun normalize(items: List<ThresholdReference>) = items.map { it.copy(reason = ThresholdBasis.normalize(it.reason)) }.sortedBy { it.videoId }
            val optional = normalize(excellent ?: oldExcellent)
            val extra = supplements?.let { ThresholdSupplements(normalize(it.upper), normalize(it.lower)) } ?: oldSupplements
            require(composite || optional.size <= 2) { "最多选择两条优秀案例" }

            val optionalIds = (optional + extra.all).map { it.videoId }
            val allIds = optionalIds + listOf(revised.upperVideoId, revised.lowerVideoId)
            require(allIds.distinct().size == allIds.size) { "每个样例请选择不同的视频" }
            for (case in optional + extra.all) {
                require(ThresholdBasis.withinLimit(case.reason) && usableExample(case.videoId, tag.tagName,composite)) {
                    "可选样例需要有这个普通标签、视频可播放且原因未超长"
                }
            }
            suspend fun requirePolarity(newIds: List<String>, previousIds: List<String>, positive: Boolean) {
                if(composite) return
                for (videoId in newIds - previousIds.toSet()) {
                    require((ThresholdComparison.MODIFIER in tags.getTagsForVideo(videoId)) == positive) {
                        if (positive) "新选的刚达标样例需要同时带有「夯」" else "新选的略低样例需要尚未标为「夯」"
                    }
                }
            }
            // 已保存的旧基准可以继续使用和修改理由。
            requirePolarity(listOf(revised.upperVideoId), listOfNotNull(previous?.upperVideoId), true)
            requirePolarity(listOf(revised.lowerVideoId), listOfNotNull(previous?.lowerVideoId), false)
            requirePolarity(extra.upper.map { it.videoId }, oldSupplements.upper.map { it.videoId }, true)
            requirePolarity(extra.lower.map { it.videoId }, oldSupplements.lower.map { it.videoId }, false)
            // 首次更改旧标注前，把已采纳和忽略的时刻迁移到与文字无关的键。
            if (previous != null && (previous != revised || optional != oldExcellent || extra != oldSupplements)) {
                for (json in db.thresholdVideoDao().learnedPlans()) {
                    val plan = PreferenceJson.decode<VideoPlan>(json) ?: continue
                    if (plan.pair.tag != tag.id || plan.pair.upper.id != previous.upperVideoId ||
                        plan.pair.lower.id != previous.lowerVideoId) continue
                    val original = plan.pair.copy(upper=plan.pair.upper.copy(reason=previous.upperReason),
                        lower=plan.pair.lower.copy(reason=previous.lowerReason))
                    for (role in plan.clips.keys) ApprovedFrames(context,original,role,plan.single?.takeUnless { it.main })
                }
            }
            val changed = mutableSetOf<String>()
            if (previous != revised) {
                dao.saveExamples(revised)
                changed += listOfNotNull(previous?.upperVideoId, previous?.lowerVideoId, revised.upperVideoId, revised.lowerVideoId)
            }
            if (optional != oldExcellent) {
                dao.deleteExcellent(tag.id)
                dao.saveLearningExamples(optional.map {
                    TagThresholdLearningExample(tag.id, it.videoId, TagThresholdLearningExample.EXCELLENT, true, it.reason)
                })
                changed += (optional + oldExcellent).map { it.videoId }
            }
            if (extra != oldSupplements) {
                dao.deleteSupplements(tag.id)
                dao.saveLearningExamples(extra.upper.map {
                    TagThresholdLearningExample(tag.id, it.videoId, TagThresholdLearningExample.UPPER_EXTRA, true, it.reason)
                } + extra.lower.map {
                    TagThresholdLearningExample(tag.id, it.videoId, TagThresholdLearningExample.LOWER_EXTRA, false, it.reason)
                })
                changed += (extra.all + oldSupplements.all).map { it.videoId }
            }
            if(composite && annotations!=null) {
                val before=this@TagThresholdRepository.annotations(tag.id)
                val lead=CompositeScope.lead(tag.id)
                val values=annotations.filter { (id,a) -> id in allIds && a.members.isNotEmpty() }
                val store=db.attributionDao()
                changed += (before.keys + values.keys).filter { before[it]!=values[it] }
                if(lead==null) store.resetAnnotations() else store.resetAnnotations(tag.id)
                for ((video,a) in values) {
                    require(a.valid() && (lead==null || lead in a.ids && a.members.none {
                        it.role==Attribution.LEAD && it.id!=lead
                    })) { "样例属性需要包含本组主导属性，其他属性设为辅助" }
                    val payload=PreferenceJson.encode(a)
                    if(lead==null) store.annotate(CompositeAnnotation(video,payload))
                    else store.annotateLead(com.blitz.downloader.data.db.LeadAnnotation(tag.id,video,payload))
                }
            }
            PreferenceSourceInvalidation(db).thresholdCasesChanged(tag.id, changed, referenceChanged = true)
        }
        ThresholdVideoCleanup.framesChanged()
    }

    suspend fun prepare(tagId: Long, ids: List<String>): ThresholdPreparation = withContext(Dispatchers.IO) {
        prepare(requireTag(tagId), ids, dao.examples(tagId), supplements(tagId))
    }

    private suspend fun prepare(tag: TagEntity, ids: List<String>, examples: TagThresholdExamples?, supplements: ThresholdSupplements): ThresholdPreparation {
        val unique = ids.distinct()
        val videos = videos(unique).associateBy { it.id }
        val tagsByVideo = unique.chunked(500).fold(mutableMapOf<String, List<String>>()) { map, batch ->
            map.apply { putAll(tags.getTagsMapForVideos(batch)) }
        }
        val eligible = mutableListOf<String>()
        var missing = 0
        var mismatched = 0
        var alreadyMarked = 0
        var reference = 0
        val referenceIds = listOfNotNull(examples?.upperVideoId, examples?.lowerVideoId) + supplements.all.map { it.videoId }
        for (id in unique) {
            val existingTags = tagsByVideo[id].orEmpty()
            when {
                videos[id]?.file == null -> missing++
                id in referenceIds -> reference++
                tag.tagName !in existingTags -> mismatched++
                ThresholdComparison.MODIFIER in existingTags -> alreadyMarked++
                else -> eligible.add(id)
            }
        }
        val hasExamples = examples != null && usableExample(examples.upperVideoId, tag.tagName) &&
            usableExample(examples.lowerVideoId, tag.tagName)
        return ThresholdPreparation(eligible, missing, mismatched, alreadyMarked, reference, hasExamples)
    }

    fun configuredModel(): String? = connection()?.takeIf { it.validationError == null }?.model

    suspend fun create(tagId: Long, ids: List<String>): String = withContext(Dispatchers.IO) {
        db.withTransaction {
            val tag = requireTag(tagId)
            val examples = checkNotNull(dao.examples(tagId)) { "请先保存两条门槛样例" }
            val supplements = supplements(tag.id)
            val prep = prepare(tag, ids, examples, supplements)
            check(prep.hasExamples) { "有门槛样例已失效，请更换后重试" }
            check(prep.eligible.size in 1..ThresholdComparison.MAX_CANDIDATES) { "请选择 1 至 16 条符合条件的视频" }
            val model = checkNotNull(configuredModel()) { "请在设置中配置 OpenAI 图片分析模型" }
            val modifierId = tags.getAvailableTagEntities().firstOrNull {
                it.tagName == ThresholdComparison.MODIFIER && !it.categoryOnly && it.enableAi && it.id > 0
            }?.id
            val input = TagThresholdInput(
                description = tag.description, model = model,
                upper = ThresholdReference(examples.upperVideoId, examples.upperReason),
                lower = ThresholdReference(examples.lowerVideoId, examples.lowerReason),
                candidates = prep.eligible.sorted(),
                preferenceRule = modifierId?.let { AiPreferenceRepository(context, db).thresholdRule(tag.id, it) },
                supplements = supplements.comparisonSubset().takeIf { it.all.isNotEmpty() },
                commonThresholdRules = AppSettings.getCommonThresholdRules(context),
            )
            val id = UUID.randomUUID().toString()
            dao.saveReview(TagThresholdReview(id, tag.id, tag.tagName, System.currentTimeMillis(), gson.toJson(input)))
            id
        }
    }

    suspend fun run(id: String) = withContext(Dispatchers.IO) {
        val owner = "tag-threshold:$id"
        check(AiWorkGate.acquire(owner)) { "有其他 AI 任务正在运行，请稍后重试" }
        try {
            val review = decode(checkNotNull(dao.review(id)) { "找不到该次优选" })
            if (review.complete) return@withContext
            check(!review.row.tagDeleted) { "本次比较使用的普通标签已删除" }
            val current = checkNotNull(connection()) { "请在设置中配置 OpenAI 连接" }
            val config = AiConnectionConfig(AiService.OPENAI, current.apiKey, review.input.model)
            config.validationError?.let { error(it) }
            val snapshots = freezeFrames(review)
            val provider = providerFor(config)
            for (group in review.groups) {
                ensureActive()
                if (review.steps[group.key]?.findings != null) continue
                val step = compare(provider, review, group.codes, snapshots)
                db.withTransaction {
                    val stored = checkNotNull(dao.review(id))
                    val updated = decode(stored).steps + (group.key to step)
                    dao.saveReview(stored.copy(stepsJson = gson.toJson(updated)))
                }
                if (step.error?.let { error -> CONFIGURATION_FAILURES.any { error.startsWith(it) } } == true) break
            }
        } finally {
            AiWorkGate.release(owner)
        }
    }

    private suspend fun freezeFrames(review: ThresholdReviewState): Map<String, List<ImagePart>> {
        val sources = ThresholdComparison.codes(review.input.candidates.size).zip(review.input.candidates) +
            review.input.references.map { (code, sample) -> code to sample.videoId }
        val local = videos(sources.map { it.second }).associateBy { it.id }
        val alreadyCompared = review.steps.isNotEmpty()
        return sources.associate { (code, id) ->
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val source = local[id]?.file
            val reference = if (code in review.input.references && source != null)
                ThresholdFrameChoice(context, review.row.tagId, id, source) else null
            val captured = frames.freeze(review.row.id, code, source, alreadyCompared, reference)
            check(captured.isNotEmpty() || code !in setOf(ThresholdComparison.UPPER, ThresholdComparison.LOWER)) {
                "有门槛样例无法提取关键帧，请更换样例后开启新一轮"
            }
            code to captured
        }
    }

    private suspend fun compare(
        provider: OpenAiProvider,
        review: ThresholdReviewState,
        codes: List<String>,
        snapshots: Map<String, List<ImagePart>>,
    ): ThresholdStep {
        val images = linkedMapOf(
            ThresholdComparison.UPPER to snapshots.getValue(ThresholdComparison.UPPER),
            ThresholdComparison.LOWER to snapshots.getValue(ThresholdComparison.LOWER),
        )
        val findings = mutableListOf<ThresholdFinding>()
        for (code in codes) {
            val captured = snapshots.getValue(code)
            if (captured.isEmpty()) {
                findings.add(ThresholdFinding(code, ThresholdVerdict.INSUFFICIENT, "本机无法提取关键帧", emptyList(), emptyList(), emptyList()))
            } else {
                images[code] = captured
            }
        }
        if (findings.size == codes.size) return ThresholdStep(findings)
        val extras = review.input.supplements?.byCode().orEmpty().filterKeys { !snapshots[it].isNullOrEmpty() }
        if (extras.isNotEmpty()) {
            val candidateLimit = if (extras.size <= 2) 2 else 1
            for ((code, captured) in images.toMap()) {
                images[code] = captured.take(if (code in codes) candidateLimit else 1)
            }
            extras.keys.forEach { code -> images[code] = snapshots.getValue(code).take(1) }
        }
        val request = TagThresholdRequest(
            review.row.tagName, review.input.description,
            review.input.upper.reason, review.input.lower.reason, images, review.input.preferenceRule,
            supplementReasons = extras.mapValues { it.value.reason },
            commonThresholdRules = review.input.commonThresholdRules,
        )
        val remote = withTimeoutOrNull(78_000) { provider.compareThreshold(request) }
            ?: return ThresholdStep(error = "请求超时")
        return remote.fold(
            onSuccess = { ThresholdStep(findings + it) },
            onFailure = {
                ThresholdStep(error = (it as? LlmResponseException)?.message?.substringBefore('：') ?: "比较请求失败")
            },
        )
    }

    suspend fun setSelected(id: String, videoId: String, selected: Boolean) = db.withTransaction {
        val row = checkNotNull(dao.review(id))
        val review = decode(row)
        if (review.complete && row.approvedJson == null && !row.tagDeleted &&
            review.candidates.any { it.videoId == videoId && it.suggested }
        ) {
            val revised = if (selected) review.selected + videoId else review.selected - videoId
            val below = if (selected) review.below - videoId else review.below
            dao.saveReview(row.copy(selectedJson = gson.toJson(revised), belowJson = gson.toJson(below)))
        }
    }

    suspend fun setBelow(id: String, videoId: String, value: Boolean) = db.withTransaction {
        val row = checkNotNull(dao.review(id))
        val review = decode(row)
        if (review.complete && review.approved == null && !row.tagDeleted && videoId in review.input.candidates) {
            val below = if (value) review.below + videoId else review.below - videoId
            val selected = if (value) review.selected - videoId else review.selected
            dao.saveReview(row.copy(selectedJson = gson.toJson(selected), belowJson = gson.toJson(below)))
        }
    }

    suspend fun confirm(id: String): ThresholdApproval = withContext(Dispatchers.IO) {
        tags.withTagEdits {
            val row = checkNotNull(dao.review(id)) { "找不到该次优选" }
            val review = decode(row)
            review.approved?.let { return@withTagEdits ThresholdApproval(it.size, 0) }
            check(review.complete) { "请先完成全部比较" }
            check(!row.tagDeleted) { "该次优选使用的普通标签已删除" }
            val tag = requireTag(row.tagId)
            val choices = review.candidates.filter { it.suggested && it.videoId in review.selected }.map { it.videoId }
            if (choices.isNotEmpty()) {
                check(ThresholdComparison.MODIFIER in tags.getAssignableTags()) { "找不到可使用的「夯」标签" }
            }
            val eligible = choices.filter { videoId ->
                val labels = tags.getTagsForVideo(videoId)
                ThresholdComparison.MODIFIER !in labels && usableExample(videoId, tag.tagName)
            }
            if (eligible.isNotEmpty()) tags.addTagsAsUserEdit(eligible, listOf(ThresholdComparison.MODIFIER))
            val negatives = review.below.filter { usableExample(it, tag.tagName) }
            val feedback = eligible.map { videoId ->
                TagThresholdLearningExample(tag.id, videoId, TagThresholdLearningExample.REVIEW, true, "")
            } + negatives.map { videoId ->
                TagThresholdLearningExample(tag.id, videoId, TagThresholdLearningExample.REVIEW, false, "")
            }
            dao.saveLearningExamples(feedback)
            PreferenceSourceInvalidation(db).thresholdCasesChanged(tag.id, feedback.mapTo(mutableSetOf()) { it.videoId })
            dao.saveReview(row.copy(approvedJson = gson.toJson(eligible), belowJson = gson.toJson(negatives)))
            ThresholdApproval(eligible.size, choices.size - eligible.size)
        }
    }

    fun frame(reviewId: String, code: String, index: Int) = frames.frame(reviewId, code, index)

    private fun decode(row: TagThresholdReview) = ThresholdReviewState(
        row = row, input = gson.fromJson(row.inputJson, TagThresholdInput::class.java),
        steps = gson.fromJson(row.stepsJson, stepType),
        selected = gson.fromJson<List<String>>(row.selectedJson, idsType).toSet(),
        approved = row.approvedJson?.let { gson.fromJson(it, idsType) },
        below = gson.fromJson<List<String>>(row.belowJson, idsType).toSet(),
    )

    private fun connection() = AppSettings.getAiConnections(context).firstOrNull { it.service == AiService.OPENAI }

    private suspend fun requireTag(id: Long): TagEntity =
        tags.getAvailableTagEntities().firstOrNull {
            it.id == id && it.id > 0 && it.enableAi && !it.categoryOnly && it.tagName != ThresholdComparison.MODIFIER
        } ?: error("该普通标签已删除或不适用于 AI 优选")

    private suspend fun usableExample(id: String, tagName: String,composite:Boolean=false): Boolean =
        db.downloadedVideoDao().getByAwemeId(id)?.let(::video)?.file != null && (composite || tagName in tags.getTagsForVideo(id))

    private fun video(entity: DownloadedVideoEntity) = ThresholdVideo(
        entity.awemeId, entity.desc.ifBlank { entity.userName.ifBlank { entity.awemeId } },
        DownloadedMediaFileManager.resolveFile(entity.filePath)
            .takeIf { entity.mediaType == "video" && it.isFile && it.canRead() },
        DownloadedMediaFileManager.resolveFile(entity.coverPath).takeIf { it.isFile },
    )

    private companion object {
        val CONFIGURATION_FAILURES = listOf("OpenAI HTTP 400", "OpenAI HTTP 401", "OpenAI HTTP 403", "OpenAI HTTP 404")
    }
}

internal data class ThresholdVideo(
    val id: String, val title: String, val file: File?, val cover: File?,
    val tagNames: List<String> = emptyList(),
) {
    val hasModifier: Boolean get() = ThresholdComparison.MODIFIER in tagNames
    // 批量查询按标签名排序，两侧可直接比较去掉夯后的原始标签列表。
    val otherTagNames: List<String> get() = tagNames.filterNot { it == ThresholdComparison.MODIFIER }
}

internal fun List<TagThresholdLearningExample>.toSupplements() = ThresholdSupplements(
    filter { it.kind == TagThresholdLearningExample.UPPER_EXTRA }.map { ThresholdReference(it.videoId, it.reason) },
    filter { it.kind == TagThresholdLearningExample.LOWER_EXTRA }.map { ThresholdReference(it.videoId, it.reason) },
)

internal data class ThresholdPreparation(
    val eligible: List<String>, val missing: Int, val mismatched: Int, val alreadyMarked: Int,
    val references: Int, val hasExamples: Boolean,
)

internal data class ThresholdApproval(val saved: Int, val skipped: Int)

internal data class ThresholdReviewState(
    val row: TagThresholdReview,
    val input: TagThresholdInput,
    val steps: Map<String, ThresholdStep>,
    val selected: Set<String>,
    val approved: List<String>?,
    val below: Set<String>,
) {
    val groups get() = ThresholdComparison.groups(input.candidates.size)
    val succeeded get() = steps.values.count { it.findings != null }
    val complete get() = succeeded == groups.size
    val candidates get() = ThresholdComparison.candidates(input, steps)
}
