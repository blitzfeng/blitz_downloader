package com.blitz.downloader.activity

import com.blitz.downloader.model.CompositeScope

import com.blitz.downloader.model.ThresholdBasis
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.*
import com.blitz.downloader.dialog.ReviewAuthorizationDialogFragment
import com.blitz.downloader.llm.providers.*
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.util.DownloadedMediaFileManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

internal fun summaryForMode(rows: List<ThresholdVideoCheck>,auto: Boolean): String {
    val all = rows.filter { it.automatic==auto }
    val valid = setOf("达标","略低")
    val done = all.filter { it.decision in valid }
    val compared = done.filter { it.verdict in valid }
    val attempts = all.filter { it.reserved }
    val failed = attempts.count { it.answer.isEmpty() && it.status !in listOf("读取中","排队中") }
    val changes = compared.count { it.verdict!=it.decision }
    return (if (auto) "自动 AI" else "人工") + " · 临界 ${all.size} 条 · 已判 ${done.size} · 跳过 ${all.count { it.decision=="跳过" }}" +
        "\n前台操作合计 ${all.sumOf { it.activeMs }} ms" +
        if (auto) "\n占额 ${attempts.size} · 未取得结果 $failed · 等待合计 ${attempts.sumOf { it.waitMs }} ms" +
            "\n人工改判 $changes/${compared.size}（仅双方明确判断）" else ""
}

@Composable
internal fun VideoSettingsPanel(manager: FragmentManager) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { VideoSettings.prefs(c) }
    var mode by remember { mutableStateOf(VideoSettings.mode(c)) }
    var multi by remember { mutableStateOf(prefs.getBoolean("multi",true)) }
    var stats by remember { mutableStateOf(false) }
    var radius by remember { mutableIntStateOf(mode.radius) }
    var note by remember { mutableStateOf("") }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(manager, owner) {
        manager.setFragmentResultListener(ReviewAuthorizationDialogFragment.RESULT, owner) { _, result ->
            val permission = VideoSettings.permission(c)
            if (permission.isNotEmpty() && permission == result.getString(ReviewAuthorizationDialogFragment.PERMISSION)) {
                VideoSettings.set(c, true, result.getInt(ReviewAuthorizationDialogFragment.LIMIT))
                note = ""
            } else note = "OpenAI 配置已变更，请重新授权"
            mode = VideoSettings.mode(c)
        }
        onDispose { manager.clearFragmentResultListener(ReviewAuthorizationDialogFragment.RESULT) }
    }
    fun authorize() {
        val permission = VideoSettings.permission(c)
        if (permission.isEmpty()) note = "请先启用 AI 并配置 OpenAI"
        else ReviewAuthorizationDialogFragment.show(manager, permission, mode.limit)
    }
    OutlinedCard(Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.large) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text("参考与复核",style=MaterialTheme.typography.titleMedium)
            Text("复核灵敏度",style=MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                reviewLevels.forEachIndexed { index,label ->
                    FilterChip(selected=radius==index,onClick={
                        radius=index
                        prefs.edit().putInt("reviewRadius",index).apply()
                    },label={ Text(label) })
                }
            }
            Text("相对刚达标样例从 −3 到 +3 分，0 为相当。当前检查" +
                (if (radius==0) " 0 分" else " −$radius 到 +$radius 分") +
                "，包括已建议和未建议夯的作品。仅影响新分析，不限制夯的比例。",style=MaterialTheme.typography.bodySmall)
            Text("审美临界由你判断。只有能通过原片核实的动态疑点才可自动复核。提高灵敏度可能增加费用。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Text("OpenAI 多帧参考", Modifier.weight(1f))
                Switch(checked=multi,onCheckedChange={ multi=it; prefs.edit().putBoolean("multi",it).apply(); ThresholdVideoCleanup.framesChanged() })
            }
            Text("优先主样例，再选补充和优秀案例。初判只用图文。",style=MaterialTheme.typography.bodySmall)
            HorizontalDivider(Modifier.padding(vertical=6.dp))
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Text("自动让 AI 复核临界视频",Modifier.weight(1f))
                Switch(modifier=Modifier.semantics { contentDescription="自动复核开关" },checked=mode.auto,onCheckedChange={
                    if (it) authorize() else {
                        ThresholdReviewQueue.disable(c.applicationContext)
                        mode=VideoSettings.mode(c)
                    }
                })
            }
            Text(if (mode.auto) "每批最多 ${mode.limit} 条，单条至多一次。结果仅供参考。" else "人工复核 · 仅在本地对照，不上传原片。")
            if (mode.auto) TextButton(onClick=::authorize) { Text("调整复核上限") }
            Row {
                TextButton(onClick={ stats=!stats }) { Text(if (stats) "收起统计" else "门槛效果统计") }
                TextButton(onClick={
                    scope.launch {
                        val key=VideoSettings.key(c)
                        if (key.isNotBlank()) {
                            note="正在清理，使用中的视频将在本次任务结束后处理…"
                            note=try {
                                val count = ThresholdVideoCleanup.serial.withLock {
                                    OpenAiAssets.get(c).vault.clearVideos(key)
                                }
                                if (count == 0) "已清理当前账号登记的云端视频。下次授权使用时会重新上传。"
                                else "还有 $count 个视频待清理，请在 OpenAI 资料管理中重试。"
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { "无法确认删除，请在 OpenAI 资料管理中核对。" }
                        } else note="需先配置原账号"
                    }
                }) { Text("清理云端视频") }
            }
            if (note.isNotEmpty()) Text(note)
            if (stats) {
                val rows by remember { AppDatabase.getInstance(c).thresholdVideoDao().recent() }.collectAsState(emptyList())
                val records by remember { AppDatabase.getInstance(c).videoAiAnalysisDao().audits() }.collectAsState(emptyList())
                val samples by produceState<List<ThresholdAuditSample>>(emptyList(),records) {
                    value=withContext(Dispatchers.Default) { records.mapNotNull { ThresholdAuditSample.read(it) } }
                }
                HorizontalDivider()
                Text("门槛效果统计",style=MaterialTheme.typography.titleMedium)
                val actions by remember { AppDatabase.getInstance(c).attributionDao().actions() }.collectAsState(emptyList())
                remember(samples,actions) { compositeStats(samples,actions) }.forEach { Text(it,style=MaterialTheme.typography.bodyMedium) }
                remember(samples,rows) { thresholdStats(samples,rows) }.forEach { Text(it,style=MaterialTheme.typography.bodyMedium) }
                var logs by remember { mutableStateOf(false) }
                if (samples.isNotEmpty()) TextButton(onClick={ logs=!logs }) { Text(if (logs) "收起诊断" else "查看临界诊断") }
                if (logs) {
                    var page by remember(samples) { mutableIntStateOf(0) }
                    samples.drop(page*8).take(8).forEach { sample ->
                        key(sample.id) { AuditDetails(sample,rows.find { it.analysisId==sample.id }) }
                    }
                    Row {
                        TextButton(enabled=page>0,onClick={ page-- }) { Text("上一页") }
                        TextButton(enabled=(page+1)*8<samples.size,onClick={ page++ }) { Text("下一页") }
                    }
                }
                HorizontalDivider()
                Text("最近 ${rows.size} 条复核记录（含旧版）· 人工选择不代表准确率")
                Text(summaryForMode(rows,false))
                Text(summaryForMode(rows,true))
                rows.filter { it.metrics.isNotEmpty() }.take(10).forEach { Text("#${it.analysisId} · ${it.metrics}") }
            }
        }
    }
}

@Composable
private fun AuditDetails(sample: ThresholdAuditSample, check: ThresholdVideoCheck?) {
    var expanded by remember(sample.id) { mutableStateOf(false) }
    val audit = sample.audit
    TextButton(onClick={ expanded=!expanded }) {
        Text("#${sample.id} · ${audit.summary()}" + if (expanded) " · 收起" else " · 详情")
    }
    if (!expanded) return
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("门槛相对分 · 0 为刚达标，与标签置信度独立",style=MaterialTheme.typography.titleSmall)
            audit.composite?.let { Text(it.detail(),style=MaterialTheme.typography.bodyMedium) }
            for (grade in audit.grades) {
                Text(grade.detail(),style=MaterialTheme.typography.labelLarge)
                if (grade.reason.isNotBlank()) Text(grade.reason,style=MaterialTheme.typography.bodyMedium)
                if (grade.missing.isNotBlank()) Text("待核实 · ${grade.missing}")
                if (grade.frames.isNotEmpty()) Text("当前帧 ${grade.frames.joinToString()}",style=MaterialTheme.typography.bodySmall)
            }
            if (check!=null) Text("复核 · ${check.name} · ${check.status} ${check.verdict} ${check.decision}")
            else if (audit.selected().isNotEmpty()) Text("尚无复核记录，请人工判断")
            sample.choice?.let {
                Text("人工处理 · " + when {
                    it.accepted -> "保留夯"
                    it.below.isNotEmpty() -> "明确略低"
                    it.declined -> "取消夯，未标略低"
                    else -> "未作明确判断"
                })
            }
        }
    }
}

@Composable
internal fun ThresholdReviewPanel(id: Long, onChoose: (ThresholdVideoCheck,Boolean)->Unit) {
    val c=LocalContext.current
    val db=remember { AppDatabase.getInstance(c) }
    val observed by remember(id) { db.thresholdVideoDao().observe(id) }.collectAsState(null)
    val record by remember(id) { db.videoAiAnalysisDao().audit(id) }.collectAsState(null)
    val sample=remember(record) { record?.let { ThresholdAuditSample.read(it) } }
    sample?.let { AuditDetails(it,observed) }
    val overall=sample?.audit?.composite
    if(overall!=null) {
        Text(overall.title(),style=MaterialTheme.typography.labelLarge)
        if(overall.near(sample.audit.radius) && !CompositeScope.isGroup(observed?.tagId)) {
            val video by produceState("",id) { value=db.videoAiAnalysisDao().getById(id)?.awemeId.orEmpty() }
            if(video.isNotBlank()) ReviewDialog(ThresholdVideoCheck(id,video,"",overall.scope ?: CompositeScope.KEY,overall.scopeName ?: CompositeScope.NAME,
                "",false,false,"仅人工判断",overall.detail()),onChoose)
        }
    }
    observed?.let { ReviewDialog(it,onChoose) }
}

@Composable
internal fun AttributionSummary(id:Long) {
    val db=AppDatabase.getInstance(LocalContext.current)
    val record by remember(id) { db.videoAiAnalysisDao().audit(id) }.collectAsState(null)
    val audit=remember(record) { record?.let { ThresholdAuditSample.read(it)?.audit } } ?: return
    val overall=audit.composite
    if(overall!=null) {
        Text(overall.title(),style=MaterialTheme.typography.labelMedium)
        overall.attribution?.let { Text(it.describe(overall.names),style=MaterialTheme.typography.bodySmall) }
    }
    audit.grades.find { it.tag==audit.suggested }?.let { Text(it.detail(),style=MaterialTheme.typography.bodySmall) }
}

@Composable
private fun ReviewDialog(row:ThresholdVideoCheck,onChoose:(ThresholdVideoCheck,Boolean)->Unit) {
    val id=row.analysisId
    val c=LocalContext.current
    val db=remember { AppDatabase.getInstance(c) }
    var opened by remember(id,row.tagId) { mutableStateOf(false) }
    TextButton(onClick={ opened=true }) { Text("临界 · ${row.name} × 夯 · ${row.decision.ifEmpty { row.status }}") }
    if (!opened) return
    val owner=LocalLifecycleOwner.current
    val waiting=row.status in listOf("排队中","读取中")
    DisposableEffect(id,owner,waiting) {
        var start=0L
        fun pause() {
            if (start>0) ThresholdReviewQueue.addTime(c.applicationContext,id,SystemClock.elapsedRealtime()-start)
            start=0
        }
        val observer=LifecycleEventObserver { _,event ->
            if (event==Lifecycle.Event.ON_RESUME && !waiting) start=SystemClock.elapsedRealtime()
            if (event==Lifecycle.Event.ON_PAUSE) pause()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); pause() }
    }
    val pair by produceState<TagThresholdExamples?>(null,row.tagId) { value=db.tagThresholdDao().examples(row.tagId) }
    val finding=remember(row.answer) { PreferenceJson.decode<VideoFinding>(row.answer) }
    var playing by remember { mutableStateOf<Triple<String,String,Long>?>(null) }
    AlertDialog(onDismissRequest={ opened=false },title={ com.blitz.downloader.dialog.RoundedDialogTitle("临界对照 · ${row.name} × 夯") },
        text={ Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("初判 · ${row.question}")
            Text(row.status)
            finding?.let { Text("AI 建议 · ${it.verdict}\n${it.describe()}") }
            if (row.metrics.isNotBlank()) Text("复核增量 · ${row.waitMs} ms · ${row.metrics}")
            pair?.let { examples ->
                val roles=mapOf("current" to row.videoId,"upper" to examples.upperVideoId,"lower" to examples.lowerVideoId)
                roles.forEach { (role,video) ->
                    val title=ThresholdVideoProtocol.titles.getValue(role)
                    Text(when (role) { "upper"->ThresholdBasis.describe(examples.upperReason); "lower"->ThresholdBasis.describe(examples.lowerReason); else->"本地原片" })
                    val times=finding?.evidence?.get(role).orEmpty().ifEmpty { listOf(0L) }
                    times.chunked(2).forEach { group -> Row { group.forEach { ms ->
                        TextButton(onClick={ playing=Triple(title,video,ms) }) { Text("$title · $ms ms") }
                    } } }
                }
            }
            Text("选择后仍需保存标签。跳过不会成为略低反馈。")
        } },confirmButton={
            Row {
                TextButton(onClick={ if(!CompositeScope.isGroup(row.tagId) || row.status!="仅人工判断") ThresholdReviewQueue.stop(c,id,true); opened=false }) { Text("跳过") }
                for (positive in listOf(false,true)) TextButton(enabled=pair!=null,onClick={
                    if(!CompositeScope.isGroup(row.tagId)) ThresholdReviewQueue.stop(c,id)
                    onChoose(row,positive)
                    opened=false
                }) { Text(if (positive) "达标" else "略低") }
            }
        },dismissButton={ TextButton(onClick={ opened=false }) { Text("关闭") } })
    playing?.let { (title,video,ms) ->
        LocalFramePicker(title,"返回对照",ms,{
            db.downloadedVideoDao().getByAwemeId(video)?.let { Uri.fromFile(DownloadedMediaFileManager.resolveFile(it.filePath)) }
        },{ playing=null }) { _,_ -> playing=null }
    }
}

@Composable
internal fun BatchBorderlineList(ids: Set<Long>, batch: String? = null, open: (String)->Unit) {
    val c=LocalContext.current
    val mode=VideoSettings.mode(c)
    val all by remember(batch) {
        val dao = AppDatabase.getInstance(c).thresholdVideoDao()
        if (batch == null) dao.recent() else dao.batch(batch)
    }.collectAsState(emptyList())
    val rows=all.filter { it.analysisId in ids }
    var visible by remember { mutableStateOf(false) }
    val count=rows.count { it.status=="读取中" || it.status=="排队中" }
    TextButton(enabled=rows.isNotEmpty(),onClick={ visible=true }) {
        Text((if (mode.auto) "自动复核 · 每批最多 ${mode.limit} 条" else "人工复核")+" · 临界 ${rows.size} · 等待 $count")
    }
    if (visible) AlertDialog(onDismissRequest={ visible=false },title={ com.blitz.downloader.dialog.RoundedDialogTitle("临界作品") },text={
        LazyColumn { items(rows,key={ it.analysisId }) { row ->
            TextButton(onClick={ visible=false; open(row.videoId) }) {
                Text("${row.name} × 夯 · ${row.videoId}\n${row.status} · ${row.decision.ifBlank { row.verdict }}")
            }
        } }
    },confirmButton={ TextButton(onClick={ visible=false }) { Text("关闭") } })
}
