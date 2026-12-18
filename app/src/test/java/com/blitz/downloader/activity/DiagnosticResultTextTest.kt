package com.blitz.downloader.activity

import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticResultTextTest {
    @Test fun longEvidenceAndCitationsRemainReadableInOrder() {
        val detail = "外套袖口可见蓝色织纹。".repeat(60)
        val result = "符合 与候选矛盾\n可见 $detail · 支持 图1 · 反对 无 · 尚缺 背面\n图 [1] · 条款 [R2] · 夯归因 5"
        assertEquals("符合 与候选矛盾\n可见 $detail\n支持 图1\n反对 无\n尚缺 背面\n图 [1] · 条款 [R2] · 夯归因 5",
            diagnosticResultText(result).text)
    }

    @Test fun keepsOfflineAndLegacyNotesIntact() {
        for (text in listOf("模型未返回候选，原因未知", "可见 原文 · 支持 仅部分信息", "旧版判断\n\n补充证据\n")) {
            assertEquals(text, diagnosticResultText(text).text)
        }
    }
}
