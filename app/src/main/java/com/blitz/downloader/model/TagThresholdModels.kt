package com.blitz.downloader.model

internal data class TagThresholdInput(
    val description: String,
    val model: String,
    val upper: ThresholdReference,
    val lower: ThresholdReference,
    val candidates: List<String>,
    val preferenceRule: String? = null,
    val supplements: ThresholdSupplements? = null,
    val commonThresholdRules: String? = null,
) {
    val references get() = mapOf(ThresholdComparison.UPPER to upper, ThresholdComparison.LOWER to lower) +
        (supplements?.byCode()).orEmpty()
}

// 旧版原因保存前已经 trim，保留换行前缀可区分同名的用户原文，沿用旧版快照和哈希。
internal enum class ThresholdBasis(val label: String) {
    AUTO("AI 自主分析"), OVERALL("整体审美判断"), SPECIFIC("具体原因");

    companion object {
        const val OVERALL_VALUE = "\n整体审美判断"
        private const val NOTE_PREFIX = "$OVERALL_VALUE\n"
        fun overall(note: String) = if (note.isEmpty()) OVERALL_VALUE else NOTE_PREFIX + note
        fun text(value: String) = when {
            value == OVERALL_VALUE -> ""
            value.startsWith(NOTE_PREFIX) -> value.removePrefix(NOTE_PREFIX)
            else -> value
        }
        fun withinLimit(value: String) = text(value).length <= ThresholdComparison.MAX_REASON

        // 原因原文继续参与旧图文指纹。选填备注与模型归纳的结论分开。
        fun evidence(value: String) = if (mode(value) == SPECIFIC) value else describe(value)
        fun prompt(value: String) = if (mode(value) == SPECIFIC) "用户理由：$value" else "判断方式：${describe(value)}"
        const val GUIDANCE = "尊重样例角色、通用条件与用户明确的具体原因。AI 自主分析只据所给证据推测。整体审美判断按整体观感对照，允许差异无法解释。审美备注仅提示本条的主观感受，不作为一票否决或通用硬条件。笼统程度评价不是具体原因，禁止循环复述、硬性量化或把偶然差异及模型推测当作用户要求。优先跨样例反复出现的线索，保留反例和不确定性。"
        fun normalize(value: String) = if (mode(value) == OVERALL) overall(text(value).trim()) else value.trim()
        fun mode(value: String) = when {
            value == OVERALL_VALUE || value.startsWith(NOTE_PREFIX) -> OVERALL
            value.isBlank() -> AUTO
            else -> SPECIFIC
        }
        fun describe(value: String) = when (val mode = mode(value)) {
            SPECIFIC -> "具体原因 · ${value.trim()}"
            OVERALL -> text(value).trim().let { if (it.isEmpty()) mode.label else "${mode.label} · 审美备注：$it" }
            AUTO -> mode.label
        }
    }
}

internal data class ThresholdReference(val videoId: String, val reason: String)

internal data class ThresholdSupplements(
    val upper: List<ThresholdReference> = emptyList(),
    val lower: List<ThresholdReference> = emptyList(),
) {
    val all get() = upper + lower
    fun comparisonSubset() = ThresholdSupplements(upper.take(2), lower.take(2))
    fun balanced() = byCode().entries.sortedBy { it.key.substringAfterLast('-').toInt() }

    fun byCode(): Map<String, ThresholdReference> = buildMap {
        upper.forEachIndexed { index, sample -> put("upper-extra-${index + 1}", sample) }
        lower.forEachIndexed { index, sample -> put("lower-extra-${index + 1}", sample) }
    }
}

internal enum class ThresholdVerdict(val wire: String) {
    REACHES("reaches_threshold"),
    BELOW("below_threshold"),
    INSUFFICIENT("insufficient_evidence"),
}

internal data class ThresholdFinding(
    val code: String,
    val verdict: ThresholdVerdict,
    val reason: String,
    val frames: List<Int>,
    val upperFrames: List<Int>,
    val lowerFrames: List<Int>,
)

internal data class ThresholdGroup(val key: String, val codes: List<String>)

internal data class ThresholdStep(
    val findings: List<ThresholdFinding>? = null,
    val error: String? = null,
)

internal data class ThresholdCandidate(
    val code: String,
    val videoId: String,
    val initial: ThresholdFinding?,
    val recheck: ThresholdFinding?,
) {
    val differs: Boolean
        get() = initial != null && recheck != null && initial.verdict != recheck.verdict
    val suggested: Boolean
        get() = initial?.verdict == ThresholdVerdict.REACHES || recheck?.verdict == ThresholdVerdict.REACHES
}

internal object ThresholdComparison {
    const val MODIFIER = "夯"
    const val MAX_CANDIDATES = 16
    const val MAX_REASON = 500
    const val MAX_COMPARISON_IMAGES = 8
    const val UPPER = "upper"
    const val LOWER = "lower"
    const val UPPER_LABEL = "刚达标样例"
    const val LOWER_LABEL = "略低样例"

    private val legacyReference = Regex(
        "(?<![a-zA-Z0-9_])(upper|lower)(?![a-zA-Z0-9_])(?:\\s*样例)?",
        RegexOption.IGNORE_CASE,
    )

    private val supplementCode = Regex("(upper|lower)-extra-([1-9][0-9]*)")
    fun imageLabel(code: String): String {
        if (code == UPPER) return UPPER_LABEL
        if (code == LOWER) return LOWER_LABEL
        val match = supplementCode.matchEntire(code) ?: return "候选 $code"
        val label = if (match.groupValues[1] == UPPER) UPPER_LABEL else LOWER_LABEL
        return "$label（补充 ${match.groupValues[2]}）"
    }

    fun isSupplement(code: String) = supplementCode.matches(code)

    fun describeReferences(reason: String): String = legacyReference.replace(reason) {
        if (it.groupValues[1].equals(UPPER, ignoreCase = true)) UPPER_LABEL else LOWER_LABEL
    }

    fun codes(size: Int): List<String> = (1..size).map { it.toString().padStart(2, '0') }

    fun groups(size: Int): List<ThresholdGroup> {
        require(size in 1..MAX_CANDIDATES)
        val codes = codes(size)
        val rotated = codes.drop(1) + codes.take(1)
        return codes.chunked(2).mapIndexed { i, pair -> ThresholdGroup("Q${i + 1}", pair) } +
            rotated.chunked(2).mapIndexed { i, pair -> ThresholdGroup("R${i + 1}", pair) }
    }

    fun candidates(input: TagThresholdInput, steps: Map<String, ThresholdStep>): List<ThresholdCandidate> {
        val initial = findings(steps, 'Q')
        val rechecks = findings(steps, 'R')
        return codes(input.candidates.size).zip(input.candidates).map { (code, id) ->
            ThresholdCandidate(code, id, initial[code], rechecks[code])
        }.sortedWith(compareByDescending<ThresholdCandidate> { it.differs }.thenByDescending { it.suggested })
    }

    private fun findings(steps: Map<String, ThresholdStep>, pass: Char) =
        steps.filterKeys { it.startsWith(pass) }.values
            .flatMap { it.findings.orEmpty() }.associateBy { it.code }
}
