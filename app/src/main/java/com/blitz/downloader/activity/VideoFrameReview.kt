package com.blitz.downloader.activity

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.util.ThresholdFrameSelector
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
internal fun VideoFrameReview(tag: Long, video: ThresholdVideo, role: String? = null) {
    val c = LocalContext.current
    val file = video.file ?: return
    val db = remember { AppDatabase.getInstance(c) }
    val videos = remember { ThresholdVideos(c,db) }
    var revision by remember { mutableIntStateOf(0) }
    var show by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Long?>(null) }
    var picking by remember { mutableStateOf(false) }
    var replace by remember { mutableStateOf<Pair<Long,FramePickRecord?>?>(null) }
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var sourcePlan by remember { mutableStateOf<VideoPlan?>(null) }
    val choice = remember { ThresholdFrameChoice(c,tag,video.id,file) }
    var pinned by remember { mutableStateOf(choice.time) }
    var candidates by remember { mutableStateOf<List<CandidateFrame>?>(null) }
    val approved = remember(sourcePlan) { sourcePlan?.let { plan ->
        val sample = requireNotNull(plan.single)
        ApprovedFrames(c,plan.pair,sample.role,sample.takeUnless { it.main })
    } }
    val picks = remember(approved,revision) { approved?.picks.orEmpty() }
    val primary by produceState<com.blitz.downloader.llm.ImagePart?>(null,revision,show) {
        value = withContext(Dispatchers.IO) {
            val source = try {
                val pair = videos.pair(tag,show)
                videos.sample(pair,video.id,show)?.takeIf { role == null || role == it.role }
                    ?.let { VideoPlan(pair,"",it) }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val sample = source?.single
            val state = choice.selection
            val extra = sample?.takeUnless { it.main }
            val records = if (source != null && sample != null)
                ApprovedFrames(c,source.pair,sample.role,extra).picks else emptyList()
            val rows = if (show && source != null && sample != null)
                OpenAiThresholdFrames.candidates(c,source.pair,sample.role,file,state,
                    db.thresholdVideoDao().learned().first(),extra) else emptyList()
            withContext(Dispatchers.Main) { sourcePlan = source; candidates = rows }
            val time = pinned ?: records.firstOrNull()?.time
            ThresholdFrameSelector.extract(file,time,1,state::accepts).firstOrNull()?.takeIf(state::accepts)
                ?: ThresholdFrameSelector.extract(file,null,1,state::accepts).firstOrNull()
        }
    }
    fun update(ms: Long, pick: FramePickRecord?, remove: FramePickRecord? = null) {
        scope.launch {
            val expected = sourcePlan
            if (expected != null && !withContext(Dispatchers.IO) { videos.matches(expected,true) }) {
                message = "来源已变化，请重新打开样例"
                return@launch
            }
            val next = OpenAiThresholdFrames.replace(picks,pinned,ms,pick,remove)
            if (next == null) {
                replace = ms to pick
                return@launch
            }
            if (pick == null) { choice.select(ms); pinned = ms }
            approved?.picks = next
            revision++
            replace = null
        }
    }
    primary?.let {
        HorizontalDivider()
        Row(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
            AsyncImage(it.jpegBytes,"当前主图",Modifier.size(72.dp).clip(MaterialTheme.shapes.medium))
            val label = when {
                pinned != null -> "指定门槛图"
                picks.any { p -> p.time==it.estimatedMs } -> "AI 推荐已采用"
                else -> "自动选图"
            }
            Column(Modifier.weight(1f)) {
                Text("$label · ${it.estimatedMs} ms",style=MaterialTheme.typography.titleSmall)
                Text("手选优先 · 多帧时每条最多 3 张",style=MaterialTheme.typography.bodySmall,
                    color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
        FilledTonalButton(modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=6.dp),onClick={ picking = true }) { Text(if (pinned==null) "指定门槛图" else "查看或更换门槛图") }
        OutlinedButton(modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=6.dp),onClick={ show = !show; candidates = null }) { Text(if (show) "收起推荐" else "查看 AI 推荐") }
    }
    if (pinned != null || picks.isNotEmpty()) TextButton(onClick={
        approved?.picks = emptyList()
        choice.select(null)
        pinned = null
        revision++
    }) { Text("恢复自动选图") }
    if (show) {
        Text("采纳只改变 OpenAI 选图，规则需要另行启用。",style=MaterialTheme.typography.bodyMedium)
        if (candidates == null) Text("核对中…") else if (candidates.isNullOrEmpty()) Text("暂无可用推荐。请先在视频学习计划中勾选这条原片学习。无有效画面时仍保留现有选图。")
        candidates.orEmpty().forEach { row ->
            val item = row.pick
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                AsyncImage(row.frame.jpegBytes,"推荐画面",Modifier.size(86.dp).clip(MaterialTheme.shapes.medium))
                Text((if (row.adopted) "已采用" else "待确认")+" · ${item.time} ms\n${item.reason}")
            }
            Row {
                TextButton(onClick={ preview=item.time }) { Text("定位原片") }
                if (row.adopted) TextButton(onClick={ approved?.picks=picks-item; revision++ }) { Text("移除") }
                else {
                    TextButton(onClick={ update(item.time,item) }) { Text("采纳") }
                    TextButton(onClick={ approved?.ignore(item.key); revision++ }) { Text("忽略") }
                }
            }
        }
    }
    if (message.isNotEmpty()) Text(message)
    if (picking) LocalFramePicker("指定门槛图","保存这张门槛图",pinned ?: 0,
        { Uri.fromFile(file) },{ picking=false }) { ms,_ -> picking=false; update(ms,null) }
    preview?.let { LocalFramePicker("查看原片","返回推荐",it,{ Uri.fromFile(file) },{ preview=null }) { _,_ -> preview=null } }
    replace?.let { (ms,item) ->
        AlertDialog(onDismissRequest={ replace=null },title={ com.blitz.downloader.dialog.RoundedDialogTitle("选帧已满，选择要移出的推荐") },
            text={ Column { picks.forEach { old ->
                TextButton(onClick={ update(ms,item,old) }) { Text("替换 ${old.time} ms · ${old.reason}") }
            } } },confirmButton={ TextButton(onClick={ replace=null }) { Text("取消") } })
    }
}
