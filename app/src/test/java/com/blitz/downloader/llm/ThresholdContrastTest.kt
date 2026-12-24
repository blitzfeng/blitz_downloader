package com.blitz.downloader.llm

import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceRule
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class ThresholdContrastTest {
    private val request = PreferenceLearningRequest("资料",videoSynthesis=true,merging=true,
        evidenceLabels=mapOf("S1" to "主样例对照","S2" to "补充略低"),
        explicitSources=emptySet(), sampleKeys=mapOf("S1" to setOf("a","b"),"S2" to setOf("c")))
    private val raw = """{"rules":[{"scope":"threshold","tagIds":[3,7],"criteria":"转身时眼神和姿态相互呼应，无法看清则复核",
        "positiveSignals":["动作转换中仍有呼应"],"negativeSignals":["仅定格时配合"],
        "replacementConditions":[],"coexistenceConditions":[],"sourceNodeIds":["S1","S2"],
        "representativeCaseIds":[],"insufficientEvidence":false,
        "analysis":{"comparison":"仅报告可见的对照","shared":"均有回眸","combinations":"神态与姿态",
        "inferences":[{"level":"supported","claim":"偏好自然的衔接","evidence":"两条略低均只在结尾定格",
        "counterexample":"需要其他风格验证","sources":["S1","S2"]}],"limits":"侧面画面不足"}}]}"""
    private fun parse(value: String = raw, input: PreferenceLearningRequest = request) =
        PreferenceLearningProtocol.parse(value,LlmResponseDiagnostics(""),true,input).rules.single()

    @Test fun onlyThresholdRequestsRequireTheReport() {
        for (req in listOf(request,PreferenceLearningRequest("",thresholdImages=true),
            PreferenceLearningRequest("",pictureCalibration=true),PreferenceLearningRequest("",thresholdFusion=true),
            PreferenceLearningRequest("",thresholdRollup=true))) {
            assertTrue(req.prompt().contains("同一维度"))
            assertTrue(req.prompt().contains("tentative"))
        }
        assertFalse(PreferenceLearningRequest("",historyOnly=true).prompt().contains("tentative"))
        val legacy = JsonParser.parseString(raw).asJsonObject.apply {
            getAsJsonArray("rules")[0].asJsonObject.remove("analysis")
        }.toString()
        assertNull(PreferenceLearningProtocol.parse(legacy,LlmResponseDiagnostics("")).rules.single().analysis)
        assertThrows(LlmResponseException::class.java) { parse(legacy) }
        assertFalse(PreferenceJson.encode(PreferenceLearningProtocol.schema).contains("inferences"))
        assertTrue(PreferenceJson.encode(PreferenceLearningProtocol.contrastSchema).contains("inferences"))
    }

    @Test fun reportSurvivesStorageButNeverJoinsTheShortBody() {
        val rule = parse()
        assertFalse(rule.insufficientEvidence)
        assertEquals(listOf("主样例对照","补充略低"),rule.analysis!!.inferences.single().sources)
        val saved = PreferenceJson.encode(rule)
        assertEquals(rule,PreferenceJson.decode<PreferenceRule>(saved))
        assertFalse(rule.body.contains("仅报告"))
        assertFalse(PreferenceJson.encode(rule.content).contains("偏好自然"))
        val legacy = rule.copy(analysis=null)
        assertEquals(legacy, PreferenceJson.decode<PreferenceRule>(PreferenceJson.encode(legacy)))
        assertEquals(legacy.body,rule.body)
    }

    @Test fun noInventedConfidenceOrReferences() {
        assertTrue(parse(raw.replace("supported","tentative")).insufficientEvidence)
        assertTrue(parse(raw.replace("supported","explicit")).insufficientEvidence)
        assertTrue(parse(input=request.copy(sampleKeys=mapOf("S1" to setOf("a","b"),"S2" to setOf("b")))).insufficientEvidence)
        assertTrue(parse(input=request.copy(commonRules=parse().criteria)).insufficientEvidence)
        assertTrue(parse(raw.replace("仅报告可见的对照","均有回眸")).insufficientEvidence)
        assertFalse(parse(raw.replace("supported","explicit"),request.copy(explicitSources=setOf("S1"))).insufficientEvidence)
        for (invalid in listOf(raw.replace("S2","S9"),raw.replace("supported","certain"),
            raw.replace("侧面画面不足","长".repeat(3001)))) {
            assertThrows(LlmResponseException::class.java) { parse(invalid) }
        }
    }

    @Test fun enhancementIdentifiesFramesWithoutChangingTextDefaults() {
        val enhanced = request.copy(images=listOf("略低" to ImagePart(byteArrayOf(1),false)))
        assertFalse(request.visualEnhancement)
        assertTrue(enhanced.prompt().contains("单帧不能证明"))
        assertEquals(1,parse(input=enhanced).analysis!!.visualCount)
        assertEquals(0,parse().analysis!!.visualCount)
    }
}
