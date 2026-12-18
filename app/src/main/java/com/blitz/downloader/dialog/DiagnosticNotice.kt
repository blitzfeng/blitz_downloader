package com.blitz.downloader.dialog

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.DiagnosticStorage

class DiagnosticNotice : ComposeDialogFragment() {
    @Composable override fun DialogContent() {
        Column(Modifier.padding(24.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("AI 漏判诊断资料",style = MaterialTheme.typography.titleLarge)
            Text(DiagnosticStorage.notice)
            Button(onClick = {
                AppSettings.diagnostics(requireContext()).edit().putBoolean("notice",true).apply()
                dismiss()
            }) { Text("知道了") }
        }
    }
    companion object {
        fun showIfNeeded(activity: FragmentActivity) {
            if (!activity.packageName.endsWith(".recoveryvalidation") &&
                !AppSettings.diagnostics(activity).getBoolean("notice",false)) {
                DiagnosticNotice().apply { isCancelable = false }.show(activity.supportFragmentManager,"diagnosticNotice")
            }
        }
    }
}
