package com.blitz.downloader.llm

data class WirePart(val text: String? = null, val bytes: ByteArray? = null, val detail: String = "")
internal data class DiagnosticReply(val text: String, val usage: String?, val next: String? = null)
