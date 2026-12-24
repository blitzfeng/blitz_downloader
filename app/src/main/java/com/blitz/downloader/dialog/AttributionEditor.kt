package com.blitz.downloader.dialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.providers.ThresholdAudit
import com.blitz.downloader.model.*
import kotlin.math.roundToInt

internal const val RESULT_ATTR = "thresholdAttribution"

internal class AttributionState {
    var names by mutableStateOf(emptyMap<Long,String>())
    var saved by mutableStateOf<AttributionRow?>(null)
    var audit by mutableStateOf<ThresholdAudit?>(null)
    var edit by mutableStateOf<AttributionEdit?>(null)
    val recommended get() = audit?.let { a -> a.suggested?.let { Attribution.single(it,Attribution.AI) }
        ?: a.composite?.takeIf { it.suggested }?.attribution }
    fun current(single:Long?=null) = edit?.value ?: single?.let { Attribution.single(it) }
        ?: saved.attribution().takeIf { it.type.isNotEmpty() } ?: recommended ?: Attribution()
    fun choose(a:Attribution) {
        val prior=recommended ?: saved.attribution()
        val verdict=when {
            a.type!=Attribution.GROUP || a.source==Attribution.AI -> ""
            prior.type==a.type && prior.ids.toSet()==a.ids.toSet() && a.members!=prior.members -> GROUP_ADJUST
            else -> GROUP_YES
        }
        edit=AttributionEdit(a,verdict,saved?.revision ?: 0)
    }
    fun review(positive:Boolean,checked:MutableCollection<String>) {
        if(positive) {
            val a=audit?.composite?.attribution ?: return
            if(ThresholdComparison.MODIFIER !in checked) checked.add(ThresholdComparison.MODIFIER)
            a.ids.mapNotNull { names[it] }.forEach { if(it !in checked) checked.add(it) }
            edit=AttributionEdit(a.copy(source="人工确认"),GROUP_YES,saved?.revision ?: 0)
        } else {
            val keep=current().takeIf { it.type==Attribution.SINGLE && ThresholdComparison.MODIFIER in checked }
            if(keep==null) checked.remove(ThresholdComparison.MODIFIER)
            edit=AttributionEdit(keep ?: Attribution(),GROUP_NO,saved?.revision ?: 0)
        }
    }
    fun selection(tags:Collection<String>,single:Long?):AttributionEdit? {
        if (ThresholdComparison.MODIFIER !in tags) return edit?.takeIf { it.verdict==GROUP_NO }
        val value=current(single).keep(names.filterValues { it in tags }.keys)
        if (edit==null && single==null && (value==saved.attribution() || value.type.isEmpty())) return null
        return (edit ?: AttributionEdit(revision=saved?.revision ?: 0)).copy(value=value)
    }
}

@Composable
internal fun rememberAttribution(video:String,analysis:Long?):AttributionState {
    val c=LocalContext.current
    val state=rememberSaveable(video,saver=androidx.compose.runtime.saveable.Saver<AttributionState,String>(
        save={ it.edit?.let { e -> PreferenceJson.encode(e) }.orEmpty() },
        restore={ json -> AttributionState().also { it.edit=PreferenceJson.decode<AttributionEdit>(json) } }
    )) { AttributionState() }
    LaunchedEffect(video,analysis) {
        if(video.isEmpty()) return@LaunchedEffect
        val db=AppDatabase.getInstance(c)
        state.names=db.tagDao().getAllEntities().attributionNames()
        state.saved=db.attributionDao().current(video)
        state.audit=analysis?.let { db.videoAiAnalysisDao().getById(it)?.thresholdAudit }?.let { PreferenceJson.decode<ThresholdAudit>(it) }
    }
    return state
}

@Composable
internal fun AttributionButton(state:AttributionState,checked:Collection<String>,single:Long?,onChange:(Long?)->Unit) {
    val names=state.names.filterValues { it in checked }
    val a=state.current(single).keep(names.keys)
    var show by remember { mutableStateOf(false) }
    TextButton(onClick={ show=true },modifier=Modifier.padding(horizontal=12.dp)) {
        Text("夯归因 · "+a.describe(names)+(if(a.type.isEmpty()) "（选填）" else " · "+a.source))
    }
    if(show) AttributionDialog(names,a,state.recommended?.takeIf { names.keys.containsAll(it.ids) },{show=false}) {
        state.choose(it)
        onChange(it.single)
        show=false
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AttributionDialog(names:Map<Long,String>,initial:Attribution,ai:Attribution?=null,
    dismiss:()->Unit,lockedLead:Long?=null,save:(Attribution)->Unit) {
    var draft by rememberSaveable(stateSaver=androidx.compose.runtime.saveable.Saver<Attribution,String>(
        save={ PreferenceJson.encode(it) },restore={ PreferenceJson.decode<Attribution>(it) }
    )) { mutableStateOf(initial) }
    var sliders by remember { mutableStateOf(false) }
    val group=draft.type==Attribution.GROUP
    val valid=draft.valid() && names.keys.containsAll(draft.ids)
    AlertDialog(onDismissRequest=dismiss,title={ RoundedDialogTitle(if(lockedLead==null) "夯归因" else "${names[lockedLead]}主导") },text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("" to "未指定",Attribution.SINGLE to "单属性",Attribution.GROUP to "综合审美").forEach { (type,label) ->
                    if (lockedLead==null || type!=Attribution.SINGLE) FilterChip(selected=draft.type==type,onClick={
                        draft=if(lockedLead!=null && type==Attribution.GROUP)
                            Attribution(type,listOf(Contributor(lockedLead,Attribution.LEAD))) else Attribution(type)
                        sliders=false
                    },label={ Text(if(lockedLead!=null && type==Attribution.GROUP) "选择辅助属性" else label) })
                }
            }
            if(draft.type.isNotEmpty()) {
                Text(if(lockedLead!=null) "可多选。组合越接近，越优先用于同主导对照。" else if(group) "选择至少两项。点选主导属性，多项表示共同主导。" else "选择一个已勾选的属性")
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    names.filterKeys { it!=lockedLead }.forEach { (id,name) ->
                        FilterChip(modifier=Modifier.testTag("attribution_member_$id"),selected=id in draft.ids,label={ Text(name) },onClick={
                            draft=if(!group) Attribution.single(id) else {
                                val selected=if(id in draft.ids) draft.members.filterNot { it.id==id }
                                    else draft.members+Contributor(id,if(draft.members.any { it.role==Attribution.LEAD }) Attribution.SUPPORT else "")
                                val hasLead=selected.any { it.role==Attribution.LEAD }
                                Attribution(Attribution.GROUP,selected.map { it.copy(role=if(hasLead) it.role else "") }).clearShares()
                            }
                        })
                    }
                }
                if(group && draft.members.size>=2) {
                    if(lockedLead==null) {
                        Text("主导属性 · 选填",style=MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            draft.members.forEach { m ->
                                FilterChip(selected=m.role==Attribution.LEAD,label={ Text(names[m.id].orEmpty()) },onClick={
                                    val leads=draft.members.filter { it.role==Attribution.LEAD }.map { it.id }.toMutableSet()
                                    if(!leads.add(m.id)) leads.remove(m.id)
                                    draft=draft.copy(members=draft.members.map { it.copy(role=when {
                                        leads.isEmpty() -> ""
                                        it.id in leads -> Attribution.LEAD
                                        else -> Attribution.SUPPORT
                                    }) })
                                })
                            }
                        }
                    }
                    Text(draft.describe(names))
                    Text("比例仅解释吸引力，不参与门槛评分。"+draft.percentSource,style=MaterialTheme.typography.bodySmall)
                    if(draft.members.size<=20) TextButton(onClick={ sliders=!sliders }) {
                        Text(if(sliders) "收起贡献度" else "调整贡献度")
                    } else Text("超过 20 项时仅保存主次")
                    if(sliders && draft.members.size<=20) draft.members.forEach { m ->
                        Text(names[m.id].orEmpty()+" · "+(m.percent?.let { "$it%" } ?: "未指定"))
                        Slider(value=(m.percent ?: 100/draft.members.size)/5f,onValueChange={ draft=draft.adjust(m.id,it.roundToInt()) },
                            valueRange=0f..20f,steps=19)
                    }
                    if(draft.members.any { it.percent!=null }) TextButton(onClick={ draft=draft.clearShares() }) { Text("清空比例") }
                }
            }
            if(ai!=null) TextButton(onClick={ draft=ai }) { Text("恢复 AI 建议") }
        }
    },dismissButton={ TextButton(onClick=dismiss) { Text("取消") } },confirmButton={
        TextButton(enabled=valid,onClick={ save(draft.copy(source=if(draft==ai) "人工确认" else "人工设置")) }) { Text("应用") }
    })
}

@Composable
internal fun UniformButton(ids:List<String>,selected:Collection<String>,edit:AttributionEdit?,set:(AttributionEdit?)->Unit) {
    val context=LocalContext.current
    var show by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    val state=rememberAttribution(ids.firstOrNull().orEmpty(),null)
    val db=remember { AppDatabase.getInstance(context) }
    val existing by produceState<Map<String,List<String>>>(emptyMap(),ids) {
        val repo=VideoTagRepository(context,db)
        value=buildMap { ids.chunked(400).forEach { putAll(repo.getTagsMapForVideos(it)) } }
    }
    val finalTags=ids.map { existing[it].orEmpty()+selected }
    val names=state.names.filterValues { name -> finalTags.any { name in it } }
    val applicable=finalTags.count { tags ->
        ThresholdComparison.MODIFIER in tags && edit?.value?.ids.orEmpty().all { names[it] in tags }
    }
    TextButton(onClick={ options=true },modifier=Modifier.padding(horizontal=16.dp)) {
        Text(when {
            edit==null -> "批量夯归因 · 保留原设置"
            edit.remove -> "移除夯 · $applicable 条"
            else -> "${edit.value?.describe(names)} · 可应用 $applicable 条，跳过 ${ids.size-applicable} 条（缺夯或成员）"
        })
    }
    if(options) AlertDialog(onDismissRequest={ options=false },title={ RoundedDialogTitle("批量夯归因") },
        text={ Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("只对保存后同时有夯和相关属性的作品应用。缺少成员时保留原归因。")
            TextButton(onClick={ set(null); options=false }) { Text("保留原设置") }
            TextButton(onClick={ show=true; options=false }) { Text("统一设置或清空归因") }
            TextButton(onClick={ set(AttributionEdit(remove=true)); options=false }) { Text("批量移除夯") }
        } },confirmButton={ TextButton(onClick={ options=false }) { Text("取消") } })
    if(show) AttributionDialog(names,edit?.value ?: Attribution(),dismiss={show=false}) {
        set(AttributionEdit(it)); show=false
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AttributionFilterButton(current:AttributionFilter?,apply:(AttributionFilter?)->Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick={ open=true }) { Text(if(current==null) "夯归因" else "归因已筛选") }
    if(!open) return
    var filter by remember { mutableStateOf(current ?: AttributionFilter()) }
    val names=rememberAttribution("filter",null).names
    AlertDialog(onDismissRequest={open=false},title={ RoundedDialogTitle("筛选夯归因") },
        text={ Column(Modifier.verticalScroll(rememberScrollState())) {
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf(null to "全部夯",Attribution.SINGLE to "单属性",Attribution.GROUP to "综合审美","" to "未指定").forEach { (type,label) ->
                    FilterChip(selected=filter.type==type,onClick={filter=AttributionFilter(type)},label={Text(label)})
                }
            }
            if(filter.type!="") {
                for(lead in listOf(true,false)) {
                    if(lead && filter.type==Attribution.SINGLE) continue
                    Text(if(lead) "主导属性（含共同主导）" else "参与属性（全部包含）")
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        names.forEach { (id,name) ->
                            val on=if(lead) filter.lead==id else id in filter.includes
                            FilterChip(selected=on,onClick={
                                filter=if(lead) filter.copy(lead=id.takeUnless { on })
                                    else filter.copy(includes=if(on) filter.includes-id else filter.includes+id)
                            },label={ Text(name) })
                        }
                    }
                }
            }
        } },confirmButton={ TextButton(onClick={ apply(filter);open=false }) { Text("应用") } },
        dismissButton={ TextButton(onClick={apply(null);open=false}) { Text("重置") } })
}
