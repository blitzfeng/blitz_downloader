package com.blitz.downloader.probe

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.blitzfeng.core.designsystem.BlitzSpacing

@Composable
private fun Choices(title: String, items: List<Int>, value: Int, busy: Boolean,
                    text: (Int) -> String, choose: (Int) -> Unit) {
    Text(title,style=MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement=Arrangement.spacedBy(BlitzSpacing.inline)) {
        items.forEach { n ->
            FilterChip(selected=n==value,onClick={ choose(n) },label={ Text(text(n)) },enabled=!busy)
        }
    }
}

@Composable
internal fun SpeedControls(plan: SpeedPlan, busy: Boolean, edit: (SpeedPlan) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(plan.compare,{ edit(plan.copy(compare=it)) },enabled=!busy)
            Text("只测 NAS 时自动对比 1、2、4、8 路")
        }
        Choices("总时长",SpeedPlan.times,plan.seconds,busy,{"$it 秒"}) { edit(plan.copy(seconds=it)) }
        Choices("正文上限（MiB）",SpeedPlan.limits,plan.mib,busy,{it.toString()}) { edit(plan.copy(mib=it)) }
        Choices("每段大小",SpeedPlan.sizes,plan.kib,busy,{if(it==512) "512 KiB" else "${it/1024} MiB"}) {
            edit(plan.copy(kib=it))
        }
        Choices(if (plan.compare) "AI 并发时的读取路数" else "读取路数",SpeedPlan.levels,plan.lanes,busy,{"$it 路"}) {
            edit(plan.copy(lanes=it))
        }
        if (plan.compare) Text("对比时每组 %.2f 秒或 %d MiB，达到任一条件停止派发。".format(
            plan.seconds/4.0,plan.mib/4),style=MaterialTheme.typography.bodySmall)
        Text("每轮最多 ${plan.mib} MiB 正文，另计预检、协议和 AI 流量。已发出的分段允许读完。",
            style=MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun SpeedChart(label: String, points: List<RatePoint>) {
    if (points.isEmpty()) return
    val peak = points.maxOf { it.rate }
    val span = points.last().ms
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Text("$label · 最新 %.2f Mbps · 峰值 %.2f Mbps".format(points.last().rate,peak),
        style=MaterialTheme.typography.labelLarge)
    Canvas(Modifier.fillMaxWidth().height(96.dp).padding(vertical=BlitzSpacing.inline)) {
        for (i in 0..2) {
            val y = size.height*i/2
            drawLine(grid,Offset(0f,y),Offset(size.width,y),1.dp.toPx())
        }
        var previous: Offset? = null
        for (point in points) {
            val pos = Offset(size.width*point.ms/span, size.height*(1-point.rate/peak.coerceAtLeast(0.1)).toFloat())
            previous?.let { drawLine(line,it,pos,2.dp.toPx()) }
            previous = pos
        }
        previous?.let { drawCircle(line,3.dp.toPx(),it) }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        Text("0 秒",style=MaterialTheme.typography.labelSmall)
        Text("%.1f 秒".format(span/1000.0),style=MaterialTheme.typography.labelSmall)
    }
}
