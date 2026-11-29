package com.blitz.downloader.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.blitz.downloader.viewmodel.ListRecoveryPanel

private const val SHOW_FLOAT = "show_list_match_float"

@Composable
private fun floatingPreferences(): SharedPreferences =
    LocalContext.current.getSharedPreferences("media_recovery", Context.MODE_PRIVATE)

@Composable
private fun SharedPreferences.floatingActionVisible(): State<Boolean> = produceState(getBoolean(SHOW_FLOAT, true), this) {
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == SHOW_FLOAT || key == null) value = prefs.getBoolean(SHOW_FLOAT, true)
    }
    registerOnSharedPreferenceChangeListener(listener)
    value = getBoolean(SHOW_FLOAT, true)
    awaitDispose { unregisterOnSharedPreferenceChangeListener(listener) }
}

@Composable
internal fun RecoveryFloatingActionSetting() {
    val prefs = floatingPreferences()
    val visible by prefs.floatingActionVisible()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = visible, role = Role.Switch,
        onValueChange = { prefs.edit().putBoolean(SHOW_FLOAT, it).apply() }).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("显示后台匹配浮窗", Modifier.weight(1f))
        Switch(checked = visible, onCheckedChange = null)
    }
}

@Composable
internal fun RecoveryFloatingAction(panel: ListRecoveryPanel, matchLoaded: () -> Unit,
                                    details: @Composable (ListRecoveryPanel) -> Unit) {
    if (panel.enabled || !panel.visible) return
    val visible by floatingPreferences().floatingActionVisible()
    if (!visible && !panel.backgroundActive) return

    var showDetails by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(panel.backgroundActive, panel.totals) {
        if (!panel.backgroundActive && panel.totals == null) showDetails = false
    }
    val canSubmit = !panel.backgroundActive && panel.availablePages > 0
    val label = when {
        canSubmit -> "后台匹配已加载页（${panel.availablePages} 页）"
        panel.error != null -> "匹配需要处理"
        panel.preparing || panel.page == 0 -> "正在准备匹配"
        panel.writing -> "第 ${panel.page} 页正在写入"
        panel.backgroundActive -> "第 ${panel.page} 页 · ${panel.processed}/${panel.total}"
        else -> "第 ${panel.page} 页匹配完成"
    }
    ExtendedFloatingActionButton(onClick = { if (canSubmit) matchLoaded() else showDetails = true }) {
        Text(label)
    }
    if (showDetails) AlertDialog(onDismissRequest = { showDetails = false },
        title = { Text("后台匹配") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { details(panel) } },
        confirmButton = { TextButton(onClick = { showDetails = false }) { Text("关闭") } })
}
