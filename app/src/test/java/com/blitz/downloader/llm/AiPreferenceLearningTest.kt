package com.blitz.downloader.llm

import com.blitz.downloader.data.LearningCase
import com.blitz.downloader.data.PreferenceContextSelector
import com.blitz.downloader.data.PreferenceLearningPlanner
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AiPreferenceLearningTest {
    @Test
    fun ruleReviewResolvesLabelReferencesAndKeepsQuantitiesAndSources() {
        val rule = PreferenceRule(
            "tag", listOf(3), "标签 ID 3 的判断依据，至少 3 张图；覆盖 4 个案例。",
            listOf("可与 #4 共存"), listOf("需要与 3、4 个作品对照；区间为 3–4 秒"),
            listOf("可用3替换4"), listOf("可与3、4、7及人工确认的标签共存", "与 4 共存"),
            listOf("batch-3"), listOf("7404408950239579444"), false,
        )
        val rendered = rule.withReadableTagNames(mapOf(3L to "清新", 4L to "甜妹"))
        assertEquals("标签 ID 「清新」 的判断依据，至少 3 张图；覆盖 4 个案例。", rendered.criteria)
        assertEquals(listOf("可与 「甜妹」 共存"), rendered.positiveSignals)
        assertEquals(rule.negativeSignals, rendered.negativeSignals)
        assertEquals(listOf("可用「清新」替换「甜妹」"), rendered.replacementConditions)
        assertEquals(listOf("可与「清新」、「甜妹」、未知标签（编号 7）及人工确认的标签共存", "与 「甜妹」 共存"),
            rendered.coexistenceConditions)
        assertEquals(rule.scopeKey, rendered.scopeKey)
        assertEquals(rule.sourceNodeIds, rendered.sourceNodeIds)
        assertEquals(rule.representativeCaseIds, rendered.representativeCaseIds)
    }

    @Test
    fun ruleReviewResolvesPairsAndIndividualActionsSeenOnDevice() {
        val tags = (1L..19).associateWith { "标签$it" } + mapOf(3L to "纯欲", 7L to "制服", 8L to "黑丝", 10L to "过膝袜", 26L to "御姐")
        val namesAndNumbers = mapOf(
            "8与10常规互斥替换" to "「黑丝」与「过膝袜」常规互斥替换",
            "3移除并添加13、2移除并添加13仅为个案" to "「纯欲」移除并添加「标签13」、「标签2」移除并添加「标签13」仅为个案",
            "3与15、13与15、3与5有共存案例；6与13、14与19曾同案保留或添加。" to
                "「纯欲」与「标签15」、「标签13」与「标签15」、「纯欲」与「标签5」有共存案例；「标签6」与「标签13」、「标签14」与「标签19」曾同案保留或添加。",
            "与8（黑丝）通常互斥；有8与10互相替换的案例" to "与「黑丝」通常互斥；有「黑丝」与「过膝袜」互相替换的案例",
            "同时确认8和10；一例添加10和12，但10的视觉依据不足" to "同时确认「黑丝」和「过膝袜」；一例添加「过膝袜」和「标签12」，但「过膝袜」的视觉依据不足",
            "1不成立时仍可保留11；甜笑是看点时优先于2" to "「标签1」不成立时仍可保留「标签11」；甜笑是看点时优先于「标签2」",
            "14与纯欲曾双向替换；一例移除14加15" to "「标签14」与纯欲曾双向替换；一例移除「标签14」加「标签15」",
            "可与独立成立的3、13、14等标签共存；甜笑最鲜明时可考虑13" to
                "可与独立成立的「纯欲」、「标签13」、「标签14」等标签共存；甜笑最鲜明时可考虑「标签13」",
            "曾与1、11、纯欲共存" to "曾与「标签1」、「标签11」、纯欲共存",
            "有从2改选3、从3改选13或14的个例；常规与5按丰满程度择用" to
                "有从「标签2」改选「纯欲」、从「纯欲」改选「标签13」或「标签14」的个例；常规与「标签5」按丰满程度择用",
            "案例7687560907815443816移除7改用9；案例 3 添加8" to
                "案例7687560907815443816移除「制服」改用「标签9」；案例 3 添加「黑丝」",
            "制服(7)与黑丝(8)常组合命中；也有与2、6、纯欲共存的记录" to
                "制服与黑丝常组合命中；也有与「标签2」、「标签6」、纯欲共存的记录",
            "另按5或4判断；与7、8、26可按各自条件共存" to
                "另按「标签5」或「标签4」判断；与「制服」、「黑丝」、「御姐」可按各自条件共存",
            "判定为过膝袜(tagId:10)时移除黑丝（标签ID：8）；tagId:3 共存" to
                "判定为过膝袜时移除黑丝；tagId:「纯欲」 共存",
            "09:10 确认连续画面，按 3 秒判断" to "09:10 确认连续画面，按 3 秒判断",
            "确认 10 个样本；保留 3 帧；第 3 曾删除；约 4 张图；4.5 秒；第 2 例同时确认 8。" to
                "确认 10 个样本；保留 3 帧；第 3 曾删除；约 4 张图；4.5 秒；第 2 例同时确认 「黑丝」。",
        )
        val rule = PreferenceRule("global", emptyList(), "按人工判断", emptyList(), emptyList(),
            namesAndNumbers.keys.toList(), emptyList(), emptyList(), emptyList(), false)
        assertEquals(namesAndNumbers.values.toList(), rule.withReadableTagNames(tags).replacementConditions)
    }

    @Test
    fun ruleLengthFailureReportsTheLimitWithoutEchoingTheRule() {
        val ruleText = "样".repeat(PreferenceLearningPolicy.MAX_RULE_LENGTH)
        val response = """{"rules":[{"scope":"tag","tagIds":[1],"criteria":"$ruleText",
            "positiveSignals":["正例"],"negativeSignals":[],"replacementConditions":[],"coexistenceConditions":[],
            "sourceNodeIds":["child"],"representativeCaseIds":[],"insufficientEvidence":true}]}"""
        val error = assertThrows(LlmResponseException::class.java) {
            PreferenceLearningProtocol.parse(response, LlmResponseDiagnostics(response))
        }
        assertEquals("模型返回的规则正文和条件共 515 字，超过 512 字上限", error.failureDetail)
    }

    @Test
    fun missingOrUnknownSourceCannotBecomeHumanEvidence() {
        val decisions = PreferenceJson.decisions("""[
            {"tagId":51,"judgment":"POSITIVE"},
            {"tagId":52,"judgment":"POSITIVE","source":"FUTURE"},
            {"tagId":53,"judgment":"NEGATIVE","source":"AUTO_EXISTING"},
            {"tagId":54,"judgment":"NEGATIVE","source":"HUMAN_REMOVE"},
            {"tagId":55,"judgment":"FUTURE","source":"HUMAN_ADD"},
            {"source":"HUMAN_ADD"}
        ]""")
        assertEquals(listOf(51L, 52L, 53L, 54L, 55L), decisions.map { it.tagId })
        assertEquals(listOf(54L), decisions.filter { it.judgment == PreferenceJudgment.NEGATIVE }.map { it.tagId })
        assertEquals(PreferenceSource.LEGACY_UNKNOWN, decisions[1].source)
        assertEquals(PreferenceJudgment.UNKNOWN, decisions.last().judgment)
    }

    @Test
    fun leafPlannerPreservesJudgmentsAcrossLargeCasesAndLargeLibraries() {
        val tags = (1L..90).map { TagEntity("标签$it", id = it) }
        val veryLong = "很长的相同文案".repeat(1600)
        val decisions = tags.map { PreferenceDecision(it.id, PreferenceJudgment.NEGATIVE, PreferenceSource.HUMAN_REMOVE) }
        val samples = (1..117).map { number ->
            LearningCase("video-$number", 1, null, veryLong, emptyList(),
                if (number == 1) decisions else decisions.take(1), "", "", emptyList())
        }
        val first = PreferenceLearningPlanner.leaves(samples, tags, emptyMap())
        val second = PreferenceLearningPlanner.leaves(samples, tags, emptyMap())
        assertTrue(first.all { it.caseIds.size <= 8 && it.input("node").preferenceBytes() <= 32 * 1024 })
        assertEquals(117, first.flatMap { it.caseIds }.distinct().size)
        assertEquals(decisions, first.flatMap { it.parts }.filter { it.caseId == "video-1" }.flatMap { it.decisions })
        assertEquals(first.map { PreferenceJson.hash(PreferenceJson.encode(it)) },
            second.map { PreferenceJson.hash(PreferenceJson.encode(it)) })
    }

    @Test
    fun ruleBudgetUsesWholeRulesAndCurrentVideoIsExcluded() = runBlocking {
        val tags = (1L..16).associateWith { TagEntity("标签$it", id = it) }
        val rules = tags.keys.map { id ->
            PreferenceRule("tag", listOf(id), "判断依据".repeat(50), emptyList(), emptyList(),
                emptyList(), emptyList(), emptyList(), emptyList(), false)
        }
        val ids = listOf("current", "a", "b", "c")
        val coverage = rules.associate { it.scopeKey to PreferenceRuleCoverage(ids, ids, emptyList(), emptyList(), emptyList()) }
        val context = PreferenceContextSelector.select(3, "current", rules,
            mapOf("tag:16" to PreferenceRuleOverride("我的覆写")), coverage, tags, setOf("标签3"), emptySet()) { id ->
            LearningCase(id, 0, null, id, listOf(1),
                listOf(PreferenceDecision(1, PreferenceJudgment.POSITIVE, PreferenceSource.HUMAN_ADD)), "", "", emptyList())
        }
        assertEquals(listOf("tag:16", "tag:3"), context.selected.take(2))
        assertTrue(context.selected.size <= 12)
        assertEquals(rules.size, context.selected.size + context.omitted.size)
        assertEquals(listOf("a", "b"), context.examples.map { it.desc })
        assertTrue(context.examples.all { it.evidenceImage == null })
    }

    @Test
    fun activatedRuleContextUsesDirectEditsAndReadsLegacyOverrides() = runBlocking {
        val tags = mapOf(1L to TagEntity("可爱", id = 1), 2L to TagEntity("甜妹", id = 2))
        val rules = tags.keys.map { id ->
            PreferenceRule("tag", listOf(id), "模型判断$id", emptyList(), emptyList(), emptyList(), emptyList(),
                emptyList(), emptyList(), false)
        }
        val oldEdit = checkNotNull(PreferenceJson.decode<PreferenceRuleOverride>(
            """{"text":"原有人工判断","enabled":true,"reviewed":true}""",
        ))
        assertEquals(PreferenceRuleContent("原有人工判断"), oldEdit.editedContent)
        val directEdit = PreferenceRuleOverride(content = PreferenceRuleContent("看神态", coexistenceConditions = listOf("各自成立时共存")))
        val context = PreferenceContextSelector.select(1, "new", rules, mapOf("tag:1" to oldEdit, "tag:2" to directEdit),
            emptyMap(), tags, emptySet(), emptySet()) { null }
        assertTrue(context.text.contains("可爱 · 原有人工判断"))
        assertTrue(context.text.contains("甜妹 · 看神态\n各自成立时共存"))
        assertFalse(context.text.contains("模型判断"))
    }

    @Test
    fun preparationClockKeepsStagesDisjointAndFreezesAtFirstCall() {
        var now = 0L
        val tracker = AiPreparationTracker { now * 1_000_000 }
        now = 4
        tracker.enter("等待")
        now = 17
        tracker.enter("解码")
        now = 30
        tracker.enter("编码")
        now = 45
        val result = tracker.finish()
        assertEquals(45L, result.totalMs)
        assertEquals(mapOf("等待" to 13L, "解码" to 13L, "编码" to 15L), result.stageMs)
        assertEquals(4L, result.otherMs)
        now = 400
        assertSame(result, tracker.finish(true))
    }

    @Test
    fun ownerCannotReleaseAnotherWorkItem() {
        val gate = com.blitz.downloader.service.AiWorkGate
        assertTrue(gate.acquire("learning-test"))
        try {
            gate.release("batch-test")
            assertFalse(gate.acquire("batch-test"))
        } finally { gate.release("learning-test") }
        assertTrue(gate.acquire("batch-test"))
        gate.release("batch-test")
    }
}
