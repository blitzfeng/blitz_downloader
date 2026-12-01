package com.blitz.downloader.model

internal data class TagThresholdInput(
    val description: String,
    val model: String,
    val upper: ThresholdReference,
    val lower: ThresholdReference,
    val candidates: List<String>,
    val preferenceRule: String? = null,
)

internal data class ThresholdReference(val videoId: String, val reason: String)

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
    const val UPPER = "upper"
    const val LOWER = "lower"
    const val UPPER_LABEL = "刚达标样例"
    const val LOWER_LABEL = "略低样例"

    private val legacyReference = Regex(
        "(?<![a-zA-Z0-9_])(upper|lower)(?![a-zA-Z0-9_])(?:\\s*样例)?",
        RegexOption.IGNORE_CASE,
    )

    fun imageLabel(code: String): String = when (code) {
        UPPER -> UPPER_LABEL
        LOWER -> LOWER_LABEL
        else -> "候选 $code"
    }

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
