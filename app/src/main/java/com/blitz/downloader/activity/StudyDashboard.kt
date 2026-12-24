package com.blitz.downloader.activity

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.blitz.downloader.data.FusionOption
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceRule
import com.blitz.downloader.model.PreferenceRuleOverride
import com.blitz.downloader.model.StudyKind
import com.blitz.downloader.model.StudyUnit

internal fun StudyUnit?.isCovered(summaryTags: Set<Long>) =
    this?.kind == StudyKind.VIDEO && !synthesis && tag in summaryTags

// ACTIVE 仅标记选中的版本，应用草稿时可以同时停用其中的全部规则。
internal fun AiPreferenceRuleProfileEntity.displayStatus(): String {
    if (status != "ACTIVE" || overridesJson == "{}") return status
    val edits = PreferenceJson.decode<Map<String, PreferenceRuleOverride>>(overridesJson).orEmpty()
    if (edits.values.none { !it.enabled }) return status
    val rules = PreferenceJson.decode<List<PreferenceRule>>(rulesJson).orEmpty()
    return if (rules.isNotEmpty() && rules.all { edits[it.scopeKey]?.enabled == false }) "DISABLED" else status
}

// 运行结束只是一个检查点。审核状态必须以当前版本及同标签的覆盖关系为准。
internal fun studyStatus(status: String, unit: StudyUnit?, versions: List<String>, summaries: Set<Long>): String {
    if (status != "READY_FOR_REVIEW") return status
    return when {
        unit.isCovered(summaries) -> "SUPERSEDED"
        "ACTIVE" in versions -> "ACTIVE"
        "DISABLED" in versions -> "DISABLED"
        "DRAFT" in versions -> "READY_FOR_REVIEW"
        "ARCHIVED" in versions -> "ARCHIVED"
        "INVALID" in versions -> "INVALID"
        else -> "FINISHED"
    }
}

@Composable
internal fun StudyCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.medium,
        colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(title,style=MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
internal fun ThresholdRuleCard(
    title: String, versions: List<AiPreferenceRuleProfileEntity>, units: Map<String,StudyUnit?>,
    option: FusionOption?, canPlan: Boolean, open: (Long) -> Unit, fuse: (FusionOption) -> Unit,
    combine: () -> Unit, pictures: () -> Unit, videos: () -> Unit, update: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val material = versions.filter { units[it.runId]?.let { u -> u.kind == StudyKind.VIDEO && !u.synthesis } == true }
    val layers = versions - material.toSet()
    val active = layers.filter { it.status == "ACTIVE" }
    val video = active.firstOrNull { units[it.runId]?.synthesis == true }
    val photo = active.firstOrNull { units[it.runId]?.kind == StudyKind.PICTURES }
    val joined = active.firstOrNull { units[it.runId]?.kind == StudyKind.FUSION }
    val drafts = layers.filter { it.status == "DRAFT" }.distinctBy { units[it.runId]?.slot }
    val current = (drafts + active).distinctBy { it.version }
    val older = versions - current.toSet()
    val disabled = remember(active) { active.filter { it.displayStatus() == "DISABLED" }.toSet() }
    val usingFusion = joined != null && joined !in disabled && option?.existing == joined.version
    StudyCard("$title × 夯") {
        val status = when {
            usingFusion -> "使用融合规则 · 版本 ${joined?.version}"
            joined in disabled -> "融合规则已停用 · 按仍有效的原规则判断"
            joined != null -> "融合来源已变化 · 按仍有效的原规则判断"
            option != null -> "图文与视频综合规则分别生效"
            photo == null && video == null -> "先应用图文与视频综合规则，再融合"
            photo == null -> "缺少已启用的门槛图文规则"
            video == null -> "缺少已启用的视频综合规则"
            else -> "请检查两份来源的启用状态、样例和通用条件"
        }
        Text(status,style=MaterialTheme.typography.bodyMedium)
        FilledTonalButton(onClick=update,enabled=canPlan) { Text("预览规则更新") }
        Text("修改判断或备注后，可复用已有观察。预览免费。",style=MaterialTheme.typography.bodySmall)
        if (option?.existing != null && current.none { it.version == option.existing }) {
            TextButton(onClick={ open(option.existing) }) { Text("查看可复用的融合版本 · v${option.existing}") }
        }
        if (option != null && option.existing == null) {
            Text("图文 v${option.input.pictures} + 视频 v${option.input.video} · OpenAI ${option.model.orEmpty()}\n发送规则、可用的来源分析、标签、样例判断和通用条件。按用量计费，审核后生效。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            FilledTonalButton(onClick={ fuse(option) },enabled=canPlan && option.model != null && option.owner.isNotEmpty()) {
                Text("融合规则 · 1 次文字请求")
            }
        }
        current.forEach { row ->
            val unit = units[row.runId]
            val layer = when (unit?.kind) {
                StudyKind.FUSION -> "融合规则"
                StudyKind.PICTURES -> "门槛图文"
                else -> "视频综合"
            }
            val state = when {
                row.status == "DRAFT" -> "审核草稿"
                row in disabled -> statusText("DISABLED")
                row == joined && !usingFusion -> "已暂停"
                usingFusion && row != joined -> "原始依据"
                else -> statusText(row.status)
            }
            TextButton(onClick={ open(row.version) }) { Text("$layer · v${row.version} · $state") }
        }
        if (video == null && material.isNotEmpty()) {
            TextButton(enabled=canPlan,onClick=combine) { Text("综合此标签已有视频") }
        }
        if (photo == null && drafts.none { units[it.runId]?.kind == StudyKind.PICTURES }) {
            TextButton(enabled=canPlan,onClick=pictures) { Text("预览本组图文学习") }
        }
        if (video == null && material.isEmpty() && drafts.none { units[it.runId]?.synthesis == true }) {
            TextButton(enabled=canPlan,onClick=videos) { Text("预览本组视频学习") }
        }
        if (older.isNotEmpty()) {
            TextButton(onClick={ expanded = !expanded }) {
                Text(if (expanded) "收起历史版本" else "原始依据与历史版本（${older.size}）")
            }
            if (expanded) older.forEach { row ->
                val unit = units[row.runId]
                val label = if (video != null && row in material) "已由综合规则替代" else statusText(row.status)
                TextButton(onClick={ open(row.version) }) { Text("${unit?.label.orEmpty()} · v${row.version} · $label") }
            }
        }
    }
}

@Composable
internal fun ExpiredStudyInfo(kind: StudyKind?, busy: Boolean, reopen: () -> Unit, remove: () -> Unit) {
    StudyCard("这项计划不能继续") {
        Text(when (kind) {
            StudyKind.HISTORY -> "检查历史判断、标签定义或模型是否已更改。"
            StudyKind.VIDEO -> "检查样例、原片和 OpenAI 配置。有效的视频依据仍可综合。"
            StudyKind.PICTURES -> "检查样例、门槛图和标签定义。"
            StudyKind.FUSION -> "请查看当前标签的图文和视频综合版本，按最新来源融合。"
            null -> "旧计划依赖的资料或配置已变化，请重新预览。"
        })
        Text("删除只清理任务列表，保留规则、已学依据和推荐帧。",style=MaterialTheme.typography.bodySmall)
        TextButton(enabled=!busy,onClick=reopen) { Text(if (kind == StudyKind.FUSION) "查看当前规则" else "重新预览") }
        TextButton(enabled=!busy,onClick=remove) { Text("删除过期任务",color=MaterialTheme.colorScheme.error) }
    }
}
