package com.blitz.downloader.llm

import com.blitz.downloader.data.db.TagEntity

data class TagChangeSuggestion(
    val tagName: String,
    val action: String,
    val replacedTags: Set<String>,
    val relatedTags: Set<String>,
    val reason: String,
    val thresholdTag: String? = null,
) {
    fun description(): String = when (action) {
        "replace" -> "建议替换：${replacedTags.joinToString("、")} → $tagName\n依据：$reason"
        "coexist" -> "建议共存：${(relatedTags + tagName).joinToString("、")}\n依据：$reason"
        else -> thresholdTag?.let { "夯 · $it\n$reason" }.orEmpty()
    }
}

object TagChangeSuggestions {
    internal data class ReplacementRepair(val candidates: List<TagCandidate>, val notes: List<String>)

    internal fun repairInvalidReplacements(
        candidates: List<TagCandidate>,
        tags: List<TagEntity>,
        existingNames: Set<String>,
    ): ReplacementRepair {
        val byId = tags.associateBy { it.id }
        val exclusiveParents = tags.filter { it.isExclusive }.map { it.tagName }.toSet()
        val existingIds = tags.filter { it.tagName in existingNames }.map { it.id }.toSet()
        val invalid = candidates.filter { it.action == "replace" }.mapNotNull { candidate ->
            replacementError(candidate, byId, exclusiveParents, existingIds)?.let { candidate to it }
        }
        if (invalid.isEmpty()) return ReplacementRepair(candidates, emptyList())

        val invalidIds = invalid.mapTo(mutableSetOf()) { it.first.tagId }
        val valid = candidates.filterNot { it.tagId in invalidIds }
        val scheduledRemovals = valid.filter { it.action == "replace" }.flatMap { it.replacesTagIds }.toSet()
        // 降级为新增时，以当前标签为准，即使用户不采纳其他替换建议也不会产生互斥冲突。
        val occupied = tags.filter { it.id in existingIds }.toMutableList()
        occupied.addAll(valid.filterNot { it.tagId in scheduledRemovals }.mapNotNull { byId[it.tagId] })
        val recovered = mutableMapOf<Long, TagCandidate>()
        val notes = invalid.sortedByDescending { it.first.confidence }.map { (candidate, reason) ->
            val tag = byId[candidate.tagId]
            val conflict = tag != null && tag.parentTagName in exclusiveParents &&
                occupied.any { it.id != tag.id && it.parentTagName == tag.parentTagName }
            if (tag == null || conflict || tag.id in scheduledRemovals) {
                "「${candidate.tagName}」已略过。$reason，无法作为普通建议保留。"
            } else {
                recovered[tag.id] = candidate.copy(action = "add", replacesTagIds = emptyList(), coexistingTagIds = emptyList())
                occupied.add(tag)
                "「${candidate.tagName}」已改为普通建议。$reason，保留已有标签。"
            }
        }
        return ReplacementRepair(candidates.mapNotNull { if (it.tagId in invalidIds) recovered[it.tagId] else it }, notes)
    }

    private fun replacementError(
        candidate: TagCandidate,
        byId: Map<Long, TagEntity>,
        exclusiveParents: Set<String>,
        existingIds: Set<Long>,
    ): String? {
        val parent = byId[candidate.tagId]?.parentTagName
        return when {
            candidate.changeReason.isBlank() -> "AI 替换建议缺少依据"
            candidate.replacesTagIds.isEmpty() -> "AI 替换建议未指定已有标签"
            parent !in exclusiveParents || candidate.replacesTagIds.any { id ->
                id !in existingIds || id == candidate.tagId || byId[id]?.parentTagName != parent
            } -> "AI 替换建议包含无效的已有标签或非互斥标签"
            else -> null
        }
    }

    /** 替换只能指向本条视频已有的同类互斥标签；共存必须有明确依据且至多两项。 */
    fun validate(
        candidates: List<TagCandidate>,
        tags: List<TagEntity>,
        existingNames: Set<String>,
    ): List<TagCandidate> {
        val byId = tags.associateBy { it.id }
        val exclusiveParents = tags.filter { it.isExclusive }.map { it.tagName }.toSet()
        val existingIds = tags.filter { it.tagName in existingNames }.map { it.id }.toSet()
        val normalized = candidates.map { candidate ->
            if (candidate.action == "replace") {
                replacementError(candidate, byId, exclusiveParents, existingIds)?.let { throw IllegalArgumentException(it) }
                candidate
            } else {
                if (candidate.action == "coexist") require(candidate.changeReason.isNotBlank()) { "AI 共存建议缺少依据" }
                candidate.copy(replacesTagIds = emptyList())
            }
        }
        val removed = normalized.flatMap { it.replacesTagIds }.toSet()
        val kept = normalized.filterNot { it.tagId in removed }
        val finalIds = existingIds - removed + kept.map { it.tagId }
        for ((parent, suggested) in kept.groupBy { byId[it.tagId]?.parentTagName }) {
            if (parent !in exclusiveParents) continue
            val siblings = tags.filter { it.parentTagName == parent && it.id in finalIds }
            if (siblings.size > 1) {
                require(siblings.size <= 2 && suggested.all { it.action == "coexist" && it.changeReason.isNotBlank() }) {
                    "AI 建议存在互斥冲突，未明确提出有依据的双标签共存"
                }
            }
        }
        return kept.map { candidate ->
            if (candidate.action != "coexist") return@map candidate
            val parent = byId[candidate.tagId]?.parentTagName
            val pair = tags.filter { it.parentTagName == parent && it.id in finalIds }.map { it.id }
            require(parent in exclusiveParents && pair.size == 2) { "AI 共存建议未形成明确的双标签组合" }
            candidate.copy(coexistingTagIds = pair)
        }
    }

    fun describe(
        candidates: List<TagCandidate>,
        tags: List<TagEntity>,
    ): List<TagChangeSuggestion> {
        val byId = tags.associateBy { it.id }
        return candidates.filter { it.action in setOf("replace", "coexist") || it.thresholdTagId != null }.map { candidate ->
            val related = candidate.coexistingTagIds.mapNotNull { byId[it]?.tagName }.toSet()
            TagChangeSuggestion(
                candidate.tagName, candidate.action,
                candidate.replacesTagIds.mapNotNull { byId[it]?.tagName }.toSet(),
                related, candidate.changeReason, candidate.thresholdTagId?.let { byId[it]?.tagName },
            )
        }
    }

    internal fun checkThreshold(
        candidates: List<TagCandidate>, request: TagSuggestionRequest, existingIds: Set<Long>,
    ): List<TagCandidate> {
        val scopes = request.thresholds.filter { it.ordinaryTagId>0 }.associateBy { it.ordinaryTagId }
        val modifiers = request.thresholds.mapTo(mutableSetOf()) { it.modifierTagId }
        val present = existingIds + candidates.map { it.tagId } - candidates.flatMap { it.replacesTagIds }.toSet()
        return candidates.mapNotNull { candidate ->
            if (candidate.tagId !in modifiers) return@mapNotNull candidate.copy(thresholdTagId = null)
            val scope = scopes[candidate.thresholdTagId] ?: return@mapNotNull null
            candidate.takeIf {
                it.action == "add" && it.tagId == scope.modifierTagId &&
                    scope.ordinaryTagId in present && it.changeReason.isNotBlank() &&
                    it.evidenceFrames.any { index -> index in 0..request.keyFrames.size }
            }?.copy(evidenceFrames = candidate.evidenceFrames.filter { it in 0..request.keyFrames.size }.distinct())
        }
    }

    fun apply(current: Set<String>, additions: Set<String>, changes: List<TagChangeSuggestion>): Set<String> {
        val removed = changes.filter { it.action == "replace" && it.tagName in additions }
            .flatMap { it.replacedTags }.toSet()
        return current - removed + additions
    }
}
