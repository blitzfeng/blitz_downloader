package com.blitz.downloader.llm

import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.ThresholdVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TagThresholdProtocolTest {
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
