package com.blitzfeng.blitzwatch.ui

import com.blitzfeng.blitzwatch.data.WatchSettings
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class Preference(val label: String) {
    ORDER("首页排序"), COUNT("每条播放次数"), SHUFFLE("随机播放"), LOOP("列表循环"),
    AUTO_RESUME("启动自动续播"), HIDE("自动隐藏播放控件"), RESUME("返回前台恢复播放"),
    LAYOUT("布局模式"), THEME("外观模式"), PORTRAIT("启动竖屏"), STEERING("方向盘切换"),
    CHECK("启动时检查视频库"), SHORTS("短视频来源"),
}

internal data class WatchState(
    val settings: WatchSettings? = null,
    val readFailed: Boolean = false,
    val temporary: Boolean = false,
    val saving: Set<Preference> = emptySet(),
    val failed: Set<Preference> = emptySet(),
) {
    val writable get() = settings != null && !readFailed
    val readError get() = if (temporary) "读取设置失败，暂用默认值。" else "读取设置失败，暂用上次有效值。"
    fun notice(item: Preference) = when (item) {
        in saving -> "${item.label}正在保存"
        in failed -> "${item.label}未保存，请重新选择。"
        else -> null
    }
    val playbackError get() = if (readFailed) "$readError 请到设置重新读取。" else
        failed.filter { it in listOf(Preference.COUNT, Preference.SHUFFLE, Preference.LOOP) }
            .takeIf { it.isNotEmpty() }?.joinToString("、", postfix = "未保存，请重新选择") { it.label }
}

// 入口均在主线程。只让存储流改变选中值，写入回调仅负责各自的提示。
internal class PreferenceState(
    private val owner: CoroutineScope,
    private val source: Flow<WatchSettings>,
    private val restore: suspend (WatchSettings) -> Unit = {},
) {
    private val current = MutableStateFlow(WatchState())
    val state = current.asStateFlow()
    private val pending = mutableMapOf<Preference, Job>()
    private var observation: Job? = null

    fun start() {
        if (observation == null) observation = observe()
    }

    private fun observe() = owner.launch {
        source.catch { error ->
            if (error !is IOException) throw error
            current.update { it.copy(settings = it.settings ?: WatchSettings(), readFailed = true,
                temporary = it.settings == null || it.temporary) }
        }.collect { settings ->
            if (!state.value.writable) restore(settings)
            current.update { it.copy(settings = settings, readFailed = false, temporary = false) }
        }
    }

    fun retryRead() {
        if (state.value.readFailed && observation?.isActive == false) observation = observe()
    }

    fun save(item: Preference, write: suspend () -> Unit) {
        if (!state.value.writable) return
        val previous = pending[item]
        current.update { it.copy(saving = it.saving + item, failed = it.failed - item) }
        val job = owner.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            previous?.join()
            val success = try {
                if (!state.value.writable) throw IOException()
                write()
                true
            } catch (_: IOException) {
                false
            }
            if (pending[item] == coroutineContext[Job]) {
                pending.remove(item)
                current.update { it.copy(saving = it.saving - item,
                    failed = if (success) it.failed - item else it.failed + item) }
            }
        }
        pending[item] = job
        job.start()
    }
}
