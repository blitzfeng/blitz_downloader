package com.blitz.downloader.llm

import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.TagThresholdInput
import com.blitz.downloader.model.ThresholdVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TagThresholdProtocolTest {
    @Test
    fun readsAlreadySavedComparisonWithoutSupplements() {
        val saved = checkNotNull(PreferenceJson.decode<TagThresholdInput>("""{
            "description":"规则","model":"fixture","upper":{"videoId":"a","reason":"达标"},
            "lower":{"videoId":"b","reason":"略低"},"candidates":["c"]
        }"""))
        assertEquals(listOf("a", "b"), saved.references.values.map { it.videoId })
        assertEquals(listOf("c"), saved.candidates)
        assertNull(saved.commonThresholdRules)
    }

    @Test
    fun supplementImagesAreLabeledReferencesAndExcludedFromCandidateResults() {
        val image = ImagePart(byteArrayOf(1), false)
        val reasons = mapOf("upper-extra-1" to "自然神态也达标", "lower-extra-1" to "表现时间过短")
        val images = (listOf("upper", "lower", "01") + reasons.keys).associateWith { listOf(image) }
        val request = TagThresholdRequest("纯欲", "", "达标", "略低", images, supplementReasons = reasons)
        assertEquals(setOf("01"), request.candidateCodes)
        assertTrue(request.prompt().contains("「刚达标样例（补充 1）」的用户理由：自然神态也达标"))
        assertTrue(request.prompt().contains("「略低样例（补充 1）」的用户理由：表现时间过短"))
        val response = """{"items":[{"code":"01","status":"reaches_threshold","reason":"有依据",
            "frames":[1],"upperFrames":[1],"lowerFrames":[1]}]}"""
        assertEquals("01", TagThresholdProtocol.parse(response, request).single().code)
        assertThrows(IllegalArgumentException::class.java) {
            TagThresholdProtocol.parse(response.replace("01", "upper-extra-1"), request)
        }
        assertThrows(IllegalArgumentException::class.java) {
            request.copy(images = images + ("upper-extra-1" to listOf(image, image)))
        }
    }

    @Test
    fun bothPassesCoverEveryCandidateWithAtMostTwoPerGroup() {
        for (size in 1..16) {
            val codes = ThresholdComparison.codes(size)
            val groups = ThresholdComparison.groups(size)
            for (pass in listOf('Q', 'R')) {
                val subset = groups.filter { it.key.startsWith(pass) }
                assertEquals(codes, subset.flatMap { it.codes }.sorted())
                assertEquals(true, subset.all { it.codes.size in 1..2 })
            }
            if (size > 2) {
                for (code in codes) {
                    val first = groups.single { it.key.startsWith('Q') && code in it.codes }.codes.toSet()
                    val again = groups.single { it.key.startsWith('R') && code in it.codes }.codes.toSet()
                    assertNotEquals(first, again)
                }
            }
        }
    }

    @Test
    fun validatesAllCodesAndFrameNumbersAgainstTheExactRequest() {
        val image = ImagePart(byteArrayOf(1), true)
        val images = listOf(image, image)
        val request = TagThresholdRequest("纯欲", "定义", "刚达标理由", "略低理由",
            mapOf("upper" to images, "lower" to listOf(image), "01" to images, "02" to images))
        fun finding(code: String, frame: String = "1", lower: String = "1", status: String = "reaches_threshold") =
            """{"code":"$code","status":"$status","reason":"依据","frames":[$frame],"upperFrames":[2],"lowerFrames":[$lower]}"""
        fun parse(first: String, second: String) =
            TagThresholdProtocol.parse("""{"items":[$first,$second]}""", request)
        assertEquals(listOf(ThresholdVerdict.REACHES, ThresholdVerdict.REACHES),
            parse(finding("01"), finding("02")).map { it.verdict })
        assertEquals(ThresholdVerdict.INSUFFICIENT,
            parse(finding("01", frame = "", status = "insufficient_evidence"), finding("02")).first().verdict)
        for (invalid in listOf(finding("01"), finding("03"), finding("02", "3"), finding("02", "1.0"),
            finding("02", "1,1"), finding("02", lower = "2"), finding("02", frame = ""))) {
            assertThrows(IllegalArgumentException::class.java) { parse(finding("01"), invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            TagThresholdRequest("纯欲", "", "刚达标", "略低",
                mapOf("upper" to images, "lower" to images, "01" to images, "02" to images, "03" to images))
        }
    }
}
