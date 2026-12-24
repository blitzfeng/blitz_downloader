package com.blitz.downloader.data

import com.google.gson.GsonBuilder
import com.google.gson.LongSerializationPolicy
import okio.ByteString.Companion.toByteString
import java.io.File
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.Date

internal fun newUuid() = UUID.randomUUID().toString()
internal fun ByteArray.digest() = toByteString().sha256().hex()
internal val archiveJson = GsonBuilder().setLongSerializationPolicy(LongSerializationPolicy.STRING).create()
internal fun utcNow() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}.format(Date())

internal data class Attachment(
    val label: String, val path: String, val detail: String, val width: Int, val height: Int,
    val estimatedMs: Long? = null,
)
internal data class InputPart(val text: String? = null, val image: Attachment? = null)
internal data class Snapshot(
    val analysisUuid: String, val awemeId: String, val provider: String, val model: String,
    val parts: List<InputPart>, val vocabulary: Map<String,String>, val omitted: Map<String,String>,
    val rules: Map<String,String>, val version: Long?, val sources: List<String>,
    val raw: Map<String,String>, val result: Map<String,String>, val processing: List<String>,
    val focus: Map<String,String>, val usage: String?, val attempts: List<String>,
    val visual: String, val thresholds: List<String>, val createdUtc: String = utcNow(),
    val protocol: Int = 1, val redacted: Boolean = false,
    val description: String = "", val existingTags: Map<String,String> = emptyMap(),
    val authorPrior: String? = null, val selectedRules: List<String> = emptyList(),
    // null 表示旧快照没有区分来源，空列表表示本次确实未用历史案例。
    val historySources: List<String>? = null,
) {
    val pictures get() = parts.mapNotNull { it.image }
}
internal data class DiagnosticEvent(
    val analysisUuid: String, val kind: String, val id: String = newUuid(),
    val diagnosis: String = id, val thread: String = newUuid(),
    val order: Int, val state: String, val createdUtc: String = utcNow(),
    val question: String = "", val answer: String = "", val scope: String = "",
    val pictures: List<Attachment> = emptyList(), val history: List<String> = emptyList(),
    val usage: String? = null, val retryOf: String? = null,
    val findings: Map<String,String> = emptyMap(), val learn: Boolean = false,
    val targets: List<String> = emptyList(), val agent: Boolean = false,
    val connection: String = "", val finishedUtc: String? = null,
)
internal data class ArchiveFile(val path: String, val purpose: String, val bytes: Int, val sha256: String)
internal data class ArchiveManifest(
    val analysisUuid: String, val awemeId: String, val revision: Int, val files: List<ArchiveFile>,
    val createdUtc: String, val updatedUtc: String = utcNow(), val schemaVersion: Int = 1,
    val status: String = "complete",
)
internal data class Dossier(val manifest: ArchiveManifest, val snapshot: Snapshot,
    val events: List<DiagnosticEvent>, val issues: List<String>, val trusted: Boolean) {
    val usable get() = issues.isEmpty() && trusted
    val size get() = manifest.files.sumOf { it.bytes.toLong() }
    val protected get() = events.filter { it.kind == "corrections" }.groupBy { it.targets }
        .values.any { it.last().state == "确认" }
}

/** 清单最后发布。私有摘要只用来授权本机操作，复制出来的档案可独立只读校验。 */
internal class DiagnosticArchive(private val root: File, private val local: File,
    private val beforeCommit: () -> Unit = {}) {
    private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val allowed = Regex("(snapshot.json|images/[a-f0-9]{64}\\.jpg|(diagnoses|corrections|conversations/$uuid)/$uuid-[0-9]+\\.json)")
    private fun child(parent: File, name: String): File {
        val f = File(parent, name)
        require(f.canonicalFile == f.absoluteFile && f.absoluteFile.toRelativeString(parent.absoluteFile)
            .split(File.separatorChar).none { it == ".." }) { "路径越界或链接" }
        return f
    }
    private fun directory(id: String): File {
        require(uuid.matches(id))
        return child(root, id)
    }
    private fun read(file: File, max: Int = 4_194_304): ByteArray {
        require(file.isFile) { "缺少 ${file.name}" }
        val length = file.length()
        require(length in 1..max.toLong()) { "文件过大或为空" }
        return ByteArray(length.toInt()).also { bytes ->
            file.inputStream().use { java.io.DataInputStream(it).readFully(bytes); require(it.read() < 0) }
        }
    }
    private fun write(file: File, bytes: ByteArray) {
        val parent = file.parentFile!!
        check(parent.mkdirs() || parent.isDirectory) { "无法写入目录，请检查权限" }
        val tmp = File.createTempFile("pending-", ".tmp", parent)
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            check(read(tmp).digest() == bytes.digest() && tmp.renameTo(file)) { "发布失败，请检查剩余空间" }
        } finally { tmp.delete() }
    }
    private fun pin(id: String, n: Int) = child(local, "$id-$n.sha")
    private fun revisions(dir: File) = dir.list().orEmpty().mapNotNull {
        Regex("manifest-([1-9][0-9]{0,6})\\.json").matchEntire(it)?.groupValues?.get(1)?.toInt()
    }.sortedDescending()
    fun ids() = root.list().orEmpty().filter(uuid::matches)
    // 只读最新清单，供增量备份核对已验证过的文件指纹。首次读取和恢复仍须 open 完整验证。
    fun readManifest(id: String, video: String): Pair<ArchiveManifest,ByteArray> = synchronized(id.intern()) {
        val dir = directory(id)
        val revisions = revisions(dir)
        require(revisions.isNotEmpty()) { "档案缺失、未完成或没有读取权限" }
        val n = revisions.first()
        val bytes = read(child(dir,"manifest-$n.json"))
        val m = archiveJson.fromJson(bytes.decodeToString(), ArchiveManifest::class.java)
        require(m.schemaVersion == 1) { "未知档案版本" }
        require(m.status == "complete" && m.analysisUuid == id && m.awemeId == video && m.revision == n) { "未完成或作品不匹配" }
        require(m.files.size in 1..2048 && m.files.distinctBy { it.path }.size == m.files.size)
        require(m.files.all { allowed.matches(it.path) && it.bytes in 1..4_194_304 })
        m to bytes
    }
    fun open(id: String, video: String): Dossier = synchronized(id.intern()) {
        val (m,bytes) = readManifest(id,video)
        val dir = directory(id)
        val proof = pin(id,m.revision)
        val trusted = proof.exists() && read(proof,64).decodeToString() == bytes.digest()
        var snapshot: Snapshot? = null
        val events = mutableListOf<DiagnosticEvent>()
        val errors = mutableListOf<String>()
        var jsonSize = 0L
        for (f in m.files) {
            val file = child(dir,f.path)
            if (!f.path.startsWith("images/")) {
                jsonSize += f.bytes
                require(jsonSize <= 8_388_608) { "记录超过读取上限" }
            }
            runCatching {
                val content = read(file, f.bytes)
                require(content.size == f.bytes && content.digest() == f.sha256) { "摘要不符" }
                when {
                    f.path.startsWith("images/") -> require(f.path == "images/${f.sha256}.jpg")
                    f.path == "snapshot.json" -> snapshot = archiveJson.fromJson(content.decodeToString(), Snapshot::class.java)
                    else -> {
                        val event = archiveJson.fromJson(content.decodeToString(), DiagnosticEvent::class.java)
                        val folder = if (event.kind == "conversations") "conversations/${event.thread}" else event.kind
                        require(f.path.startsWith("$folder/${event.id}-") && f.purpose == event.kind)
                        require(event.id.matches(uuid) && event.analysisUuid == id && event.targets.size <= 2048)
                        events += event
                    }
                }
            }.onFailure { errors += "${f.path} 缺失或摘要不符" }
        }
        val s = requireNotNull(snapshot) { "快照缺失或损坏" }
        require(s.analysisUuid == id && s.awemeId == video && s.protocol == 1)
        events.sortBy { it.order }
        val files = m.files.map { it.path }.toSet()
        val seen = mutableSetOf<String>()
        events.forEach { e ->
            require(e.analysisUuid == id && uuid.matches(e.id) && uuid.matches(e.thread) && uuid.matches(e.diagnosis))
            if (!(e.history + listOfNotNull(e.retryOf)).all { it in seen }) errors += "轮次关联缺失"
            require(seen.add(e.id))
        }
        if (events.map { it.order } != (1..events.size).toList()) errors += "记录顺序异常或存在缺失"
        val current = s.pictures.filter { it.label.startsWith("图") }
        require(current.isNotEmpty() && current.map { it.label } == current.indices.map { "图$it" })
        require(s.pictures.distinctBy { it.label }.size == s.pictures.size)
        for (img in s.pictures + events.flatMap { it.pictures }) {
            if (img.path !in files || !img.path.startsWith("images/")) errors += "图片引用无效"
        }
        Dossier(m,s,events,errors,trusted)
    }
    fun image(id: String, ref: Attachment): ByteArray {
        require(allowed.matches(ref.path) && ref.path.startsWith("images/"))
        return read(child(directory(id),ref.path)).also { require("images/${it.digest()}.jpg" == ref.path) }
    }
    fun publish(snapshot: Snapshot, event: DiagnosticEvent? = null, pictures: Map<String,ByteArray> = emptyMap()) =
        synchronized(snapshot.analysisUuid.intern()) {
            val id = snapshot.analysisUuid
            val dir = directory(id)
            val old = if (revisions(dir).isEmpty()) null else open(id,snapshot.awemeId)
            require(old == null || old.usable)
            require((old == null) == (event == null)) { "档案已变更" }
            val n = (old?.manifest?.revision ?: 0) + 1
            val files = old?.manifest?.files.orEmpty().toMutableList()
            fun add(path: String, purpose: String, bytes: ByteArray) {
                require(allowed.matches(path) && bytes.size in 1..4_194_304)
                val file = child(dir,path)
                if (file.exists()) require(read(file).digest() == bytes.digest()) { "同名文件冲突" }
                else write(file,bytes)
                if (files.none { it.path == path }) files += ArchiveFile(path,purpose,bytes.size,bytes.digest())
            }
            pictures.forEach { (key,value) ->
                require(key == "images/${value.digest()}.jpg")
                add(key,"image",value)
            }
            if (event == null) add("snapshot.json","snapshot",archiveJson.toJson(snapshot).toByteArray())
            else {
                require(event.analysisUuid == id && event.kind in listOf("diagnoses","conversations","corrections"))
                val existing = old?.events?.find { it.id == event.id }
                require(if (existing == null) event.order == old?.events.orEmpty().size + 1
                    else existing.order == event.order && existing.thread == event.thread && existing.answer.isEmpty() &&
                        existing.kind == event.kind && existing.question == event.question) { "记录已变更，请重新打开诊断" }
                val folder = if (event.kind == "conversations") "conversations/${event.thread}" else event.kind
                files.removeAll { it.path.startsWith("$folder/${event.id}-") }
                add("$folder/${event.id}-$n.json",event.kind,archiveJson.toJson(event).toByteArray())
            }
            require(files.size <= 2048 && files.filter { it.purpose != "image" }.sumOf { it.bytes.toLong() } <= 8_388_608)
            val m = ArchiveManifest(id,snapshot.awemeId,n,files,snapshot.createdUtc)
            val content = archiveJson.toJson(m).toByteArray()
            beforeCommit()
            write(pin(id,n),content.digest().toByteArray())
            write(child(dir,"manifest-$n.json"),content)
        }

    fun clear(s: Snapshot) = synchronized(s.analysisUuid.intern()) {
        val id = s.analysisUuid
        val current = open(id,s.awemeId)
        require(current.usable && !current.protected) { "人工案例受保护或档案不完整" }
        val dir = directory(id)
        val files = mutableSetOf<File>()
        val proofs = mutableListOf<File>()
        for (n in revisions(dir)) {
            val manifest = child(dir,"manifest-$n.json")
            val bytes = read(manifest)
            require(bytes.digest() == read(pin(id,n),64).decodeToString())
            proofs += pin(id,n)
            val entries = archiveJson.fromJson(bytes.decodeToString(), ArchiveManifest::class.java).files
            entries.forEach { f ->
                require(allowed.matches(f.path))
                val file = child(dir,f.path)
                if (file !in files && file.exists() && read(file).digest() == f.sha256) files += file
            }
            files += manifest
        }
        files.forEach { check(it.delete()) { "部分清理失败" } }
        proofs.forEach { it.delete() }
    }
}
