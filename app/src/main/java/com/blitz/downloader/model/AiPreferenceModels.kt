package com.blitz.downloader.model

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import java.security.MessageDigest

enum class PreferenceJudgment { POSITIVE, NEGATIVE, UNKNOWN }

enum class PreferenceSource {
    HUMAN_CONFIRM, HUMAN_ADD, HUMAN_REMOVE, HUMAN_REPLACE, HUMAN_COEXIST,
    AUTO_EXISTING, SKIPPED, LEGACY_UNKNOWN;

    val isHuman: Boolean get() = name.startsWith("HUMAN_")
}

data class PreferenceDecision(
    val tagId: Long,
    val judgment: PreferenceJudgment,
    val source: PreferenceSource,
    val analysisId: Long? = null,
    val modifiedAtMillis: Long = 0,
    val legacyKind: String? = null,
)

data class ThresholdPreferenceDecision(
    val ordinaryTagId: Long,
    val modifierTagId: Long,
    val positive: Boolean,
    val reason: String,
    val kind: String,
) {
    val tagIds get() = listOf(ordinaryTagId, modifierTagId).sorted()
}

data class PreferenceCaseStamp(val id: String, val revision: Long, val contentHash: String)
enum class StudyKind(val title: String) {
    HISTORY("普通偏好学习"), PICTURES("夯门槛图文学习"), VIDEO("夯门槛视频学习"), FUSION("门槛规则融合")
}

data class StudyUnit(
    val kind: StudyKind,
    val batch: String,
    val slot: String,
    val label: String,
    val tag: Long? = null,
    val pictureHash: String? = null,
    val owner: String? = null,
    val synthesis: Boolean = false,
    val evidenceOnly: Boolean = false,
    val visualHash: String? = null,
    val pictureSource: Long? = null,
    val updateKey: String? = null,
    val corrections:Map<Long,String>?=null,
)

data class PreferenceManifest(
    val cases: List<PreferenceCaseStamp>,
    val tags: Map<Long, String>,
    val strategyVersion: Int,
    val overrides: Map<String, PreferenceRuleOverride> = emptyMap(),
    val tracksThresholdCases: Boolean? = null,
    val excludedTagIds: Set<Long>? = null,
    val ordinaryCaseHashes: Map<String, String>? = null,
    val thresholdReferenceHashes: Map<Long, String>? = null,
    val staleThresholdTagIds: Set<Long>? = null,
    val videoOnly: Boolean? = null,
    val unit: StudyUnit? = null,
    val replacedSlots: Set<String>? = null,
)

/** 随学习版本保存。日常请求和人工编辑只读取 PreferenceRule.content。 */
data class AestheticAnalysis(
    val comparison: String,
    val shared: String,
    val combinations: String,
    val inferences: List<AestheticInference>,
    val limits: String,
    val warning: String? = null,
    val visualCount: Int = 0,
)

data class AestheticInference(
    val level: String,
    val claim: String,
    val evidence: String,
    val counterexample: String,
    val sources: List<String>,
)

data class PreferenceRule(
    val scope: String,
    val tagIds: List<Long>,
    val criteria: String,
    val positiveSignals: List<String>,
    val negativeSignals: List<String>,
    val replacementConditions: List<String>,
    val coexistenceConditions: List<String>,
    val sourceNodeIds: List<String>,
    val representativeCaseIds: List<String>,
    val insufficientEvidence: Boolean,
    val analysis: AestheticAnalysis? = null,
) {
    val scopeKey: String get() = "$scope:${tagIds.joinToString(",")}"
    val content: PreferenceRuleContent get() = PreferenceRuleContent(
        criteria, positiveSignals, negativeSignals, replacementConditions, coexistenceConditions,
    )
    val body: String get() = content.body

    fun covers(decision: ThresholdPreferenceDecision): Boolean = scope == "threshold" && tagIds == decision.tagIds
}

data class PreferenceRuleContent(
    val criteria: String,
    val positiveSignals: List<String> = emptyList(),
    val negativeSignals: List<String> = emptyList(),
    val replacementConditions: List<String> = emptyList(),
    val coexistenceConditions: List<String> = emptyList(),
) {
    val body: String get() = (listOf(criteria) + positiveSignals + negativeSignals +
        replacementConditions + coexistenceConditions).joinToString("\n")
}

data class PreferenceRuleCoverage(
    val caseIds: List<String>,
    val positiveIds: List<String>,
    val negativeIds: List<String>,
    val unknownIds: List<String>,
    val evidenceIds: List<String>,
)

data class PreferenceRuleOverride(
    val text: String? = null,
    val enabled: Boolean = true,
    val reviewed: Boolean = false,
    val content: PreferenceRuleContent? = null,
) {
    val editedContent: PreferenceRuleContent? get() = content ?: text?.let { PreferenceRuleContent(it) }
    val body: String? get() = content?.body ?: text
}

data class PreferenceProvider(val providerId: String, val modelId: String)

object PreferenceLearningPolicy {
    const val VERSION = 1
    const val MAX_CASES = 8
    const val MAX_IMAGES = 4
    const val MAX_TEXT_BYTES = 32 * 1024
    const val MAX_IMAGE_SIDE = 384
    // 与历史证据和诊断附件的单图上限一致，预留 Base64 和文本空间。
    const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
    const val MAX_BODY_BYTES = MAX_IMAGES * ((MAX_IMAGE_BYTES + 2) / 3 * 4) + MAX_TEXT_BYTES
    const val MAX_CHILDREN = 8
    const val MAX_RULE_LENGTH = 512
    const val MAX_REPRESENTATIVES = 8
    const val TIMEOUT_MILLIS = 120_000L
    const val UPDATE_THRESHOLD = 20
    const val GLOBAL_RULE_BYTES = 2048
    const val TAG_RULE_BYTES = 8192
    const val TAG_RULE_COUNT = 12
    const val EXAMPLE_BYTES = 4096
    const val EXAMPLE_COUNT = 2
}

object PreferenceJson {
    @PublishedApi internal val gson = Gson()
    fun encode(value: Any): String = gson.toJson(value)
    inline fun <reified T> decode(text: String): T? = runCatching {
        gson.fromJson<T>(text, object : TypeToken<T>() {}.type)
    }.getOrNull()

    fun decisions(text: String): List<PreferenceDecision> = runCatching {
        JsonParser.parseString(text).asJsonArray.mapNotNull { value ->
            val item = value as? JsonObject ?: return@mapNotNull null
            val id = runCatching { item.get("tagId").asLong }.getOrNull()?.takeIf { it > 0 }
                ?: return@mapNotNull null
            val source = runCatching { PreferenceSource.valueOf(item.get("source").asString) }
                .getOrDefault(PreferenceSource.LEGACY_UNKNOWN)
            val judgment = runCatching { PreferenceJudgment.valueOf(item.get("judgment").asString) }
                .getOrDefault(PreferenceJudgment.UNKNOWN)
            PreferenceDecision(
                id, if (source.isHuman) judgment else PreferenceJudgment.UNKNOWN, source,
                runCatching { item.get("analysisId").asLong }.getOrNull(),
                runCatching { item.get("modifiedAtMillis").asLong }.getOrDefault(0),
                runCatching { item.get("legacyKind").asString }.getOrNull(),
            )
        }
    }.getOrDefault(emptyList())

    fun hash(text: String): String = hash(text.toByteArray(Charsets.UTF_8))
    fun hash(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    internal fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(digits[value ushr 4])
            append(digits[value and 0x0f])
        }
    }
}

fun String.preferenceBytes(): Int = toByteArray(Charsets.UTF_8).size
