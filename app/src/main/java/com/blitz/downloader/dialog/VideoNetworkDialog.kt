package com.blitz.downloader.dialog

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.os.bundleOf

class VideoNetworkDialog : ComposeDialogFragment() {
    @Composable override fun DialogContent() {
        val args = requireArguments()
        Column(Modifier.padding(24.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(args.getString("title").orEmpty(),style = MaterialTheme.typography.titleLarge)
            Text(args.getString("message").orEmpty())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { dismiss() }) { Text("取消") }
                Button(onClick = {
                    parentFragmentManager.setFragmentResult(args.getString("key")!!,args)
                    dismiss()
                }) { Text(args.getString("ok").orEmpty()) }
            }
        }
    }

    companion object {
        fun create(key: String, title: String, message: String, ok: String) = VideoNetworkDialog().apply {
            arguments = bundleOf("key" to key,"title" to title,"message" to message,"ok" to ok)
        }
    }
}
