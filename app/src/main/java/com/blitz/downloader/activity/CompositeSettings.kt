package com.blitz.downloader.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.dialog.RoundedDialogTitle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.blitz.downloader.data.VideoSettings
import com.blitz.downloader.model.CompositeScope

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompositeSettings(scope:Long?,tags:List<TagEntity>,configured:Set<Long>,busy:Boolean,choose:(TagEntity)->Unit) {
    val groups=tags.filter { CompositeScope.isGroup(it.id) }
    val selected=groups.find { it.id==scope }
    val ready=configured.any { id -> groups.any { it.id==id } }
    fun label(group:TagEntity) = if(group.id==CompositeScope.KEY) "通用综合审美" else group.tagName.substringAfter(" · ")
    var choosing by remember { mutableStateOf(false) }
    if(choosing) AlertDialog(onDismissRequest={choosing=false},
        title={ RoundedDialogTitle("选择综合门槛") },
        text={
            LazyColumn {
                items(groups.sortedBy { if(it.id==CompositeScope.KEY) 0 else if(it.id in configured) 1 else 2 },key={it.id}) { item ->
                    Row(Modifier.fillMaxWidth().heightIn(min=56.dp).selectable(item==selected,role=Role.RadioButton,
                        onClick={ choosing=false; choose(item) }),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        RadioButton(selected=item==selected,onClick=null)
                        Column(Modifier.padding(start=12.dp)) {
                            Text(label(item),style=MaterialTheme.typography.bodyLarge)
                            Text(if(item.id in configured) "已设样例" else "未设置",style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },confirmButton={ TextButton(onClick={choosing=false}) { Text("关闭") } })
    val prefs=VideoSettings.prefs(LocalContext.current)
    var mode by remember { mutableIntStateOf(prefs.getInt("composite",0).coerceIn(0,2)) }
    Card {
        Column(androidx.compose.ui.Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("综合审美 · "+CompositeScope.modes[mode],style=MaterialTheme.typography.titleMedium)
            if(selected==null) TextButton(enabled=!busy,onClick={ groups.firstOrNull()?.let(choose) }) { Text("管理综合样例和评价方式") }
            else {
                OutlinedButton(enabled=!busy,onClick={ choosing=true }) { Text("${label(selected)} · 切换或新增") }
                Text(if(selected.id==CompositeScope.KEY) "没有匹配的主导门槛时使用通用组。原有样例和规则保留在这里。"
                    else "本组只比较${label(selected)}的作品。同组优先参考辅助属性相似的样例。")
                Text("评价方式对所有综合组生效",style=MaterialTheme.typography.labelLarge)
                Text("OpenAI 初判沿用同一次图文请求，参考图与输出可能增加费用。综合临界仅由你复核。",style=MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    CompositeScope.modes.forEachIndexed { i,label ->
                        FilterChip(selected=mode==i,enabled=i==0 || ready,onClick={
                            mode=i
                            prefs.edit().putInt("composite",mode).apply()
                        },label={ Text(label) })
                    }
                }
                if(mode==0 && ready) TextButton(onClick={
                    mode=1
                    prefs.edit().putInt("composite",1).apply()
                }) { Text("试用 · 仅评估") }
                Text(when(mode) {
                    1 -> "只显示模拟结论，不影响夯建议。"
                    2 -> "通用条件通过后，单项或综合达标都可建议夯。"
                    else -> "关闭时仍可手动标注归因。"
                })
            }
        }
    }
}
