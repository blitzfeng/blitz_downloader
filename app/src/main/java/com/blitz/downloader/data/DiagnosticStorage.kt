package com.blitz.downloader.data

import android.content.Context
import com.blitz.downloader.llm.AiAnalysisLogFormatter
import android.graphics.BitmapFactory
import android.os.Environment
import android.util.AtomicFile
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.download.BatchDownloadCoordinator
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.DiagnosticProtocol
import java.io.File

internal object DiagnosticStorage {
    const val SUBDIR = "${BatchDownloadCoordinator.RELATIVE_DOWNLOAD_SUBDIR}/ai-diagnostics"
    const val notice = "分析原图、参考图、规则、问答和纠正将长期保存在 Download/bDouyin/ai-diagnostics/。有权限的其他应用或用户可读。图片会占用空间，可在诊断设置预览和清理。"
    // 先解析系统提供的根目录别名，后续仍由归档器拒绝诊断目录内的链接。
    fun root(c: Context) = if (c.packageName.endsWith(".recoveryvalidation")) File(c.cacheDir.canonicalFile,"diagnostic-tests")
        else File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).canonicalFile,
            "$SUBDIR/analyses")
    fun archive(c: Context) = DiagnosticArchive(root(c),File(c.noBackupFilesDir.canonicalFile,"diagnostic-proof"))
    fun file(c: Context,id: String,name: String): AtomicFile {
        require(java.util.UUID.fromString(id).toString() == id)
        return AtomicFile(File(c.noBackupFilesDir,"diagnostic-pending/$id-$name"))
    }
    fun stage(file: AtomicFile, bytes: ByteArray) {
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }

    private val sensitive = Regex("""(?i)https?://[^\s"<>]+|(?:sk-|resp_|conv_|AIza)[\w.-]{5,}|(?:authorization|cookie|bearer|api[_ -]?key|previous_response_id|x-goog-api-key)\s*[:= ]+[^\r\n]+|data:image/[^\s"]+""")
    fun safe(c: Context, text: String): String {
        var result = sensitive.replace(AiAnalysisLogFormatter.redactSecrets(text),"[已脱敏]")
        for (config in AppSettings.getAiConnections(c)) if (config.apiKey.isNotBlank())
            result = result.replace(config.apiKey,"[已脱敏]")
        return result
    }

    fun picture(label: String, bytes: ByteArray, detail: String, ms: Long?): Attachment {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
        return Attachment(label,"images/${bytes.digest()}.jpg",detail,options.outWidth,options.outHeight,ms)
    }

    fun capture(c: Context, id: String, video: String, provider: String, model: String, request: TagSuggestionRequest,
                preference: PreferenceContext?, wire: List<WirePart>, output: String, response: TagSuggestionResponse,
                final: List<TagCandidate>, notes: List<String>, attempts: List<String>) {
        require(wire.isNotEmpty())
        val history = request.multimodalEvidenceSamples.mapNotNull { it.evidenceImage }
        val openAi = provider == "openai"
        val threshold = (if (openAi) request.thresholds.sortedBy { if (it.ordinaryTagId>0) it.ordinaryTagId else Long.MAX_VALUE } else request.thresholds)
            .flatMap { t -> t.labelledFrames().map { it.second } }
        val images = (if (openAi) threshold + history else history + threshold) + request.coverImage + request.keyFrames
        val refs = history.size + threshold.size
        var i = 0
        var changed = false
        fun clean(v: String) = safe(c,v).also { if (it != v) changed = true }
        val blobs = mutableMapOf<String,ByteArray>()
        val parts = wire.map { p ->
            if (p.text != null) InputPart(text = clean(p.text)) else {
                val b = requireNotNull(p.bytes)
                require(b.contentEquals(images[i].jpegBytes))
                val label = when {
                    openAi && i < threshold.size -> "门槛${i+1}"
                    openAi && i < refs -> "历史${i-threshold.size+1}"
                    i < history.size -> "历史${i+1}"
                    i < refs -> "门槛${i-history.size+1}"
                    else -> "图${i-refs}"
                }
                val a = picture(label,b,p.detail,images[i++].estimatedMs)
                blobs[a.path] = b
                InputPart(image = a)
            }
        }
        require(i == images.size)
        val prompt = TagSuggestionRequestBuilder.buildTagSuggestionPrompt(request.copy(focusIds = emptyList()))
        val rules = DiagnosticProtocol.rules(clean(prompt))
        val vocab = request.tagVocabulary.associate { it.tagId.toString() to clean(it.name) }
        val raw = response.candidates.groupBy { it.tagId.toString() }.mapValues { clean(archiveJson.toJson(it.value)) }
        val result = final.associate { it.tagId.toString() to clean(archiveJson.toJson(it)) }
        val repairs = response.candidates.mapNotNull { candidate ->
            val actual = vocab.entries.firstOrNull { it.value == candidate.tagName }?.key ?: return@mapNotNull null
            if (actual != candidate.tagId.toString() && actual in result) candidate.tagId.toString() to actual else null
        }.toMap()
        val processing = notes.map(::clean) + repairs.map { (from,to) -> "按名称校正标签 ID $from → $to" } +
            (raw.keys - result.keys - repairs.keys).map { "$it 本地移除，词表或可赋值资格校验未通过" } +
            (result.keys - raw.keys - repairs.values.toSet()).map { "$it 自动补齐父标签" } +
            raw.filterValues { it.contains("},{") }.keys.map { "$it 合并重复候选" }
        val thresholds = request.thresholds.map { it.ordinaryTagId.toString() }
        val focus = DiagnosticProtocol.check(output,request.focusIds.map { it.toString() },request.keyFrames.size,
            rules.keys,thresholds,vocab.entries.find { it.value == "夯" }?.key,raw.keys).mapValues { clean(it.value) }
        val historySources = (request.preferenceTextExamples + request.multimodalEvidenceSamples)
            .mapNotNull { it.sourceId }.distinct()
        val s = Snapshot(id,video,provider,model,parts,vocab,preference?.omissions.orEmpty().mapValues { clean(it.value) },
            rules,preference?.version,(threshold.mapNotNull { it.source } + historySources).distinct(),
            raw,result,processing,focus,response.diagnostics?.tokenUsage?.let(::clean),attempts,
            clean(archiveJson.toJson(response.visualFeatureProfile)),thresholds,redacted = changed,
            description = clean(request.desc),existingTags = request.existingTags.associate { it.tagId.toString() to clean(it.name) },
            authorPrior = request.authorProfile?.let { clean(archiveJson.toJson(it)) },
            selectedRules = preference?.selected.orEmpty(), historySources = historySources)
        try {
            check(AppSettings.diagnostics(c).getBoolean("notice",false))
            archive(c).publish(s,pictures = blobs)
        } catch (e: Exception) {
            blobs.forEach { (path,bytes) -> stage(file(c,id,path.substringAfter('/')),bytes) }
            stage(file(c,id,"snapshot"),archiveJson.toJson(s).toByteArray())
            throw e
        }
    }

    fun retry(c: Context,id: String,video: String) {
        val f = file(c,id,"snapshot")
        val s = archiveJson.fromJson(f.readFully().decodeToString(),Snapshot::class.java)
        require(s.analysisUuid == id && s.awemeId == video && AppSettings.diagnostics(c).getBoolean("notice",false))
        val blobs = s.pictures.associate { it.path to file(c,id,it.path.substringAfter('/')).readFully() }
        archive(c).publish(s,pictures = blobs)
        f.delete()
        blobs.keys.forEach { file(c,id,it.substringAfter('/')).delete() }
    }
}
