package com.blitz.downloader.activity

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.blitz.downloader.data.*

@Composable
internal fun RuleUpdatePreview(plan: StudyPreview, enabled: Boolean, start: () -> Unit,
    existing: (String) -> Unit, videos: () -> Unit, cancel: () -> Unit) {
    val update = checkNotNull(plan.update)
    val photo = plan.pictures.singleOrNull()
    val sources = plan.existing[update.tag].orEmpty()
    val history = sources.count { it.historical }
    val visual = photo != null && update.pictureSource == null
    val pictureCalls = photo?.batches ?: 0
    val textCalls = mergeCalls(pictureCalls) + (if (visual) 0 else pictureCalls) + videoCalls(sources.size) + 1
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StudyCard("${update.name} × 夯") {
            Text("按当前判断更新规则，不上传或重新学习原片。", style=MaterialTheme.typography.bodyMedium)
            if (photo != null) {
                Text(if (visual) "图文 · 没有匹配的旧图文依据，将分析 ${photo.count} 张门槛图。"
                    else "图文 · 画面一致，复用版本 ${update.pictureSource} 的静态线索，仅发送文字。")
                Text(photo.roles, style=MaterialTheme.typography.bodySmall)
            }
            if (sources.isNotEmpty()) {
                Text("视频 · 复用 ${sources.size} 份结果，${sources.count { it.revised }} 份标注已改。")
                Text(SynthesisPlan(sources,plan.common).counts,style=MaterialTheme.typography.bodySmall)
            }
            if (history > 0) Text("其中 $history 份为历史结论，可能含当时的偏好。缺少细节会提示核实。")
            if (update.missing.isNotEmpty()) {
                Text("未纳入视频综合 · ${update.missing.size} 条缺少有效观察")
                Text(update.missing.take(6).joinToString("、") + if (update.missing.size > 6) "…" else "",
                    style=MaterialTheme.typography.bodySmall)
            }
            plan.videos.map { it.error }.filter { it.isNotBlank() }.forEach { Text(it) }
            plan.warnings.forEach { Text(it) }
        }
        StudyCard("审核与费用") {
            when {
                update.previousRun != null -> {
                    Text("相同资料已有更新任务或结果，可直接查看或重试。")
                    Button(onClick={ existing(update.previousRun) }) { Text("查看已有更新") }
                }
                update.ready -> {
                    Text("OpenAI ${plan.pictureModel?.modelId} · 预计 ${if (visual) pictureCalls else 0} 次图文、$textCalls 次文字、0 次视频。按用量计费。")
                    Text("文字校准和融合可复用来源分析。图文与视频综合草稿就绪后再融合。审核后可一起应用，保留原版本。",style=MaterialTheme.typography.bodyMedium)
                    Button(enabled=enabled, onClick=start,modifier=Modifier.fillMaxWidth()) { Text("一键更新规则") }
                }
                else -> Text("需有两侧可用门槛图和主视频学习依据。请检查资料或选择缺少的原片。")
            }
            if (!update.ready || update.missing.isNotEmpty())
                TextButton(enabled=enabled,onClick=videos) { Text("选择原片学习") }
            TextButton(onClick=cancel) { Text("返回，不发起请求") }
        }
    }
}
