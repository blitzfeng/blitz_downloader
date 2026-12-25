package com.blitzfeng.blitzwatch.ui

import com.blitzfeng.blitzwatch.data.library.LibraryState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal val LibraryState.description: String get() = buildList {
    if (count != null) {
        add(if (count == 0) "视频库为空 · 0 条视频" else "本机已有 $count 条视频资料")
        successMs?.let {
            add("上次成功检查 " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(it)))
        }
    }
    when {
        loading -> add("正在读取本机视频库…")
        checking -> add(if (count == null) "正在建立视频库…" else "正在检查更新…")
        problem != null -> {
            add(if (count == null) "视频库尚未建立" else "检查失败，已保留本机资料")
            add(problem.hint)
        }
        count == null -> add("尚未建立本机视频库")
    }
}.joinToString("\n")

internal val LibraryState.action get() = when {
    loginRequired -> "重新登录"
    problem != null -> "重试"
    count == null -> "建立视频库"
    else -> "检查更新"
}
