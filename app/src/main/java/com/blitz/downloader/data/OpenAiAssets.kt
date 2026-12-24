package com.blitz.downloader.data

import android.content.Context
import android.util.AtomicFile
import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.config.AiService
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.providers.OpenAiReferences
import com.blitz.downloader.llm.providers.ReferenceLease
import com.blitz.downloader.model.sha256
import com.google.gson.Gson
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.io.File

internal data class AssetSnapshot(
    val owner: String,
    val versions: Map<String,String>,
    val images: Map<String,OpenAiMedia>,
    val mainLabels: Map<String,List<String>> = emptyMap(),
)

internal class AssetPanel(val snapshot: AssetSnapshot, val ledger: FileLedger, val configured: Boolean) {
    val changes = (ledger.baseline.orEmpty().keys + snapshot.versions.keys)
        .filter { ledger.baseline?.get(it) != snapshot.versions[it] }
    private val now = System.currentTimeMillis() / 1000
    fun remote(hash: String) = ledger.files.findLast { it.owner == snapshot.owner && it.hash == hash &&
        it.use == FileUse.REFERENCE && !it.removing }
    fun ready(hash: String) = ledger.enabled && remote(hash)?.let {
        !it.temporary && (it.remote.expires?.let { expires -> expires > now + 120 } ?: true)
    } == true
    val needed = snapshot.images.values.distinctBy { it.hash }.filterNot { ready(it.hash) }
    val mainVideos = ledger.files.filter { file ->
        file.owner == snapshot.owner && file.use != FileUse.REFERENCE && !file.temporary &&
            !file.removing && (file.remote.expires?.let { it > now } ?: true)
    }
    fun videoLabel(file: ManagedFile) = file.sourceIds.orEmpty().flatMap { snapshot.mainLabels[it].orEmpty() }
        .distinct().sorted().joinToString("、").ifBlank { "未匹配到本地样例 · ${file.hash.take(8)}" }
    val removing = ledger.files.filter { it.removing }
    val summary get() = when {
        !configured -> "请先配置 OpenAI"
        changes.isNotEmpty() -> "${changes.size} 项变更 · 查看更新"
        removing.isNotEmpty() -> "${removing.size} 个文件待清理"
        ledger.pending.isNotEmpty() -> "有文件上传结果待核对"
        mainVideos.isNotEmpty() -> "${mainVideos.size} 个样例视频 · ${snapshot.images.size} 张参考图"
        !ledger.enabled -> "图片复用已关闭 · 查看资料"
        else -> "${snapshot.images.size} 张参考图 · ${needed.size} 个文件待同步"
    }
}

internal interface CloudActions {
    suspend fun panel(acknowledge: Boolean = false, remove: String? = null, disable: Boolean = false,
                      cleanup: Boolean = false): AssetPanel
    suspend fun sync(panel: AssetPanel)
    suspend fun removeVideo(file: ManagedFile)
}

internal class OpenAiAssets private constructor(private val app: Context) : OpenAiReferences, CloudActions {
    private val gson = Gson()
    private val db by lazy { AppDatabase.getInstance(app) }
    internal val vault by lazy {
        val file = AtomicFile(File(app.noBackupFilesDir, "openai-references.json"))
        val state = try {
            file.openRead().bufferedReader().use { gson.fromJson(it, FileLedger::class.java) } ?: FileLedger()
        } catch (_: java.io.FileNotFoundException) { FileLedger() }
        OpenAiFileVault(OpenAiFiles(), state, save = { ledger ->
            val stream = file.startWrite()
            try {
                stream.write(gson.toJson(ledger).toByteArray())
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
        })
    }

    private fun config() = AppSettings.getAiConnections(app).first { it.service == AiService.OPENAI }

    private suspend fun snapshot(): AssetSnapshot {
        val owner = account(config().apiKey)
        val versions = linkedMapOf<String,String>()
        val images = linkedMapOf<String,OpenAiMedia>()
        versions["基础指令"] = "openai-prefix-1"
        versions["通用门槛规则"] = sha256(AppSettings.getCommonThresholdRules(app).orEmpty())
        val allTags = db.tagDao().getAllEntities()
        val tags = allTags.filter { it.enableAi && it.id > 0 }.sortedBy { it.id }
        tags.forEach { tag ->
            versions["标签 · ${tag.tagName}"] = sha256(gson.toJson(tag.copy(sortOrder = 0, collectFolderNames = "")))
        }
        val loader = TagThresholdSuggestionLoader(app, db)
        val active = db.aiPreferenceDao().activeProfiles()
        val videos = ThresholdVideos(app,db)
        if (active.isNotEmpty()) versions["偏好规则"] = sha256(active.joinToString { "${it.version}:${it.rulesJson}:${it.overridesJson}:${it.manifestJson}" })
        for (profile in active) videos.learned(profile.runId).forEach { (plan,finding) ->
            if (videos.matches(plan)) versions["动态规则 · ${plan.pair.name} · ${plan.label}"] = sha256(plan.pair.fingerprint+finding.rule)
        }
        OpenAiThresholdFrames.enhance(app,db,loader.load("", tags, null,openAi=true,composite=VideoSettings.prefs(app).getInt("composite",0)>0),null).forEach { group ->
            versions["理由 · ${group.ordinaryTagName}"] = sha256(gson.toJson(
                listOf(group.upperReason, group.lowerReason) + group.supplements.map { it.reason }))
            group.labelledFrames().forEach { (label, frame) ->
                val media = OpenAiMedia.jpeg(frame.jpegBytes)
                images[label] = media
                versions["图片 · $label"] = sha256("${frame.source}:${frame.estimatedMs}:${media.hash}")
            }
        }
        val names = allTags.withCompositeScopes().associate { it.id to it.tagName }
        val mains = db.tagThresholdDao().allExamples().flatMap { pair ->
            val name = names[pair.tagId] ?: "标签 #${pair.tagId}"
            listOf(sha256(pair.upperVideoId) to "$name · 刚达标", sha256(pair.lowerVideoId) to "$name · 略低")
        }
        val extras = db.tagThresholdDao().allReferences().map { row ->
            val name = names[row.tagId] ?: "标签 #${row.tagId}"
            val kind = com.blitz.downloader.llm.providers.ThresholdVideoProtocol.titles.getValue(row.kind)
            sha256(row.videoId) to "$name · $kind · ${row.videoId}"
        }
        return AssetSnapshot(owner, versions, images, (mains + extras).groupBy({ it.first }, { it.second }))
    }

    override suspend fun panel(acknowledge: Boolean, remove: String?, disable: Boolean,
                               cleanup: Boolean): AssetPanel = withContext(Dispatchers.IO) {
        val current = snapshot()
        val config = config()
        check(current.owner == account(config.apiKey))
        val live = current.images.values.mapTo(mutableSetOf()) { it.hash }
        AssetPanel(current, vault.inspect(config.apiKey, live, current.versions, acknowledge, remove, disable, cleanup),
            config.validationError == null)
    }

    override suspend fun removeVideo(file: ManagedFile) {
        ThresholdVideoCleanup.serial.withLock {
            vault.removeMainVideo(config().apiKey,file)
        }
        ThresholdVideoCleanup.refresh()
    }

    override suspend fun sync(panel: AssetPanel) = withContext(Dispatchers.IO) {
        val snapshot = panel.snapshot
        val config = config()
        check(config.validationError == null && account(config.apiKey) == snapshot.owner)
        val grant = UploadGrant(snapshot.owner, FileUse.REFERENCE, panel.needed.map { it.hash }.toSet(), false)
        vault.sync(config.apiKey, grant, panel.needed) {
            account(config().apiKey) == snapshot.owner && snapshot().versions == snapshot.versions
        }
    }

    override suspend fun acquire(config: AiConnectionConfig, images: Map<Int, ImagePart>): ReferenceLease =
        withContext(Dispatchers.IO) {
            if (images.isEmpty() || config.apiKey != config().apiKey) return@withContext ReferenceLease()
            try {
                vault.acquire(config, images)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { ReferenceLease() }
        }

    companion object {
        @Volatile private var instance: OpenAiAssets? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: OpenAiAssets(context.applicationContext).also { instance = it }
        }
    }
}
