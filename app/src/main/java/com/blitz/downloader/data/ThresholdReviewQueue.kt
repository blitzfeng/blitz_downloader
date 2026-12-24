package com.blitz.downloader.data

import android.content.Context
import android.os.SystemClock
import androidx.room.withTransaction
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.*
import com.blitz.downloader.model.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object ThresholdReviewQueue {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val serial = Mutex()
    private val jobs = ConcurrentHashMap<Long,Pair<String,Job>>()
    private val batches = ConcurrentHashMap<String,VideoMode>()
    fun start(c: Context,batch: String) { batches[batch] = VideoSettings.mode(c) }
    fun mode(c: Context,batch: String) = if (batch.isBlank()) VideoSettings.mode(c)
        else batches[batch] ?: VideoMode("",0)
    suspend fun await(batch: String) {
        jobs.values.filter { it.first==batch }.map { it.second }.joinAll()
    }
    fun close(batch: String) {
        batches.remove(batch)
        jobs.values.filter { it.first==batch }.forEach { it.second.cancel() }
    }
    fun stop(c: Context,id: Long,skip: Boolean = false) {
        jobs[id]?.second?.cancel()
        scope.launch {
            val dao = AppDatabase.getInstance(c).thresholdVideoDao()
            if (skip) dao.decide(id,"跳过") else dao.stop(id)
        }
    }
    fun disable(c: Context) {
        VideoSettings.set(c,false,VideoSettings.mode(c).limit)
        jobs.values.forEach { it.second.cancel() }
        scope.launch { AppDatabase.getInstance(c).thresholdVideoDao().interrupt() }
    }
    fun addTime(c: Context,id: Long,ms: Long) {
        scope.launch { AppDatabase.getInstance(c).thresholdVideoDao().addTime(id,ms) }
    }
    suspend fun reserve(db: AppDatabase, row: ThresholdVideoCheck, limit: Int): Boolean = db.withTransaction {
        val dao = db.thresholdVideoDao()
        if (dao.get(row.analysisId)!=null) return@withTransaction false
        val eligible = row.automatic && row.status=="排队中"
        val grant = eligible && (row.batchId.isEmpty() || dao.used(row.batchId)<limit)
        dao.insert(row.copy(reserved=grant,status=if (eligible && !grant) "本批已达上限，请人工判断" else row.status)) != -1L && grant
    }

    suspend fun enqueue(c: Context,db: AppDatabase,id: Long,video: String,batch: String,mode: VideoMode,
        logId: String,sent: TagSuggestionRequest, items: List<Borderline>, version: Long?, source: String) {
        val first = items.firstOrNull() ?: return
        (c as? BlitzApp)?.preferenceRecovery?.await()
        val group = sent.thresholds.first { it.ordinaryTagId==first.tagId }
        val question = items.joinToString("\n") { item ->
            val name = sent.thresholds.first { it.ordinaryTagId==item.tagId }.ordinaryTagName
            val issue = item.missing.takeIf { it.isNotBlank() }?.let { " · 待核实：$it" }.orEmpty()
            "$name · ${relativeScore(item.score)} · ${item.reason}$issue · 当前帧 ${item.frames.joinToString()}"
        }
        val useVideo = first.kind=="dynamic" && mode.auto
        val validMode = useVideo && VideoSettings.mode(c).token==mode.token
        val row = ThresholdVideoCheck(id,video,batch,group.ordinaryTagId,group.ordinaryTagName,source,
            useVideo,false,if (validMode) "排队中" else "请人工判断",question)
        if (!reserve(db,row,mode.limit)) return
        val dao = db.thresholdVideoDao()
        val videos = ThresholdVideos(c,db)
        val permission = VideoSettings.permission(c)
        val start = SystemClock.elapsedRealtime()
        val job = scope.launch(start=CoroutineStart.LAZY) {
            var status = "复核失败，可能已计费，请人工判断"
            var finding: VideoFinding? = null
            var metrics = ""
            val uploads = mutableListOf<String>()
            var tokens: OpenAiUsage? = null
            try {
                serial.withLock {
                    if (dao.begin(id)!=1) return@withLock
                    val pair = videos.pair(group.ordinaryTagId)
                    val current = videos.clip(video,"")
                    suspend fun valid(): Boolean {
                        val stored = dao.get(id)
                        val sameBatch = batch.isBlank() || (batches[batch]==mode && db.batchAnalysisDao().latestSession()?.id==batch &&
                            db.batchAnalysisDao().items(batch).any { it.awemeId==video &&
                                (it.analysisId==id || it.status==BatchAnalysisItemEntity.RUNNING) })
                        val active = db.aiPreferenceDao().active()
                        return sameBatch && stored?.status=="读取中" && stored.decision.isEmpty() &&
                            VideoSettings.mode(c).token==mode.token && videos.clip(video,"",false)==current &&
                            db.videoAiAnalysisDao().getByAwemeId(video).firstOrNull()?.id==id &&
                            active?.version==version && AppSettings.getCommonThresholdRules(c)==sent.commonThresholdRules &&
                            fingerprint(db,video,group.ordinaryTagId)==source
                    }
                    if (!valid() || pair.upper.id != group.upperFrame.source || pair.lower.id != group.lowerFrame.source ||
                        pair.upper.reason!=group.upperReason || pair.lower.reason!=group.lowerReason) throw VideoFailure("资料已变化")
                    val extra = listOfNotNull(sent.commonThresholdRules?.let { "通用条件 · $it" },
                        group.preferenceRule?.let { "辅助规则 · $it" }, "AI 初判 · ${first.reason}", "待核实 · ${first.missing}").joinToString("\n")
                    val answer = videos.request(VideoPlan(pair,permission),current,extra,{
                        tokens=it
                        metrics=it.describe()
                    },uploads::add) { valid() }
                    if (!valid() || videos.clip(video,"")!=current) throw VideoFailure("资料已变化")
                    finding = answer
                    status = if (answer.verdict=="证据不足") "证据不足，请人工判断" else "复核完成"
                }
            } catch (e: CancellationException) {
                status = "已停止，可能已计费，请人工判断"
            } catch (e: Exception) {
                if (e is VideoFailure) status = e.detail+"，请人工判断"
            } finally {
                withContext(NonCancellable) {
                    val elapsed = SystemClock.elapsedRealtime()-start
                    val answer = finding
                    if (dao.finish(id,status,answer?.let { PreferenceJson.encode(it) }.orEmpty(),
                        answer?.verdict.orEmpty(),elapsed,metrics)==0) {
                        dao.stop(id)
                        if (metrics.isNotEmpty()) dao.metrics(id,metrics,elapsed)
                    }
                    AiAnalysisLogStore.updateEntry(logId) { it.copy(reviewUsage=tokens, candidateNotes=it.candidateNotes+
                        uploads + "视频复核 · $status · $elapsed ms") }
                }
            }
        }
        jobs[id] = batch to job
        job.invokeOnCompletion { jobs.remove(id) }
        job.start()
    }

    suspend fun fingerprint(db: AppDatabase,video: String,tag: Long): String {
        val pair = db.tagThresholdDao().examples(tag) ?: return ""
        val tags = db.tagDao().getAllEntities().filter { it.id==tag || it.tagName==ThresholdComparison.MODIFIER }
        val clips = listOf(video,pair.upperVideoId,pair.lowerVideoId).map { id ->
            val path = db.downloadedVideoDao().getByAwemeId(id)?.filePath ?: return ""
            val file = com.blitz.downloader.util.DownloadedMediaFileManager.resolveFile(path)
            listOf(path,file.length(),file.lastModified(),db.videoTagDao().getTagsForVideo(id).sorted())
        }
        val versions = db.aiPreferenceDao().activeProfiles().map { it.version }
        return sha256("$pair:$tags:$clips:$versions")
    }
}
