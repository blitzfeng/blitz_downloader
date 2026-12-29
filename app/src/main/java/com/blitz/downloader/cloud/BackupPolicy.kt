package com.blitz.downloader.cloud

import android.content.Context
import com.blitz.downloader.BlitzApp
import kotlinx.coroutines.flow.update

/** 管理页状态和新任务跟随策略，已有授权、历史及在途任务继续归属各自目标。 */
internal object BackupPolicy {
    private const val PREFERENCES = "cloud_backup_policy"
    private const val KEY = "selectedTarget"

    // 与旧 WorkManager 请求的缺省目标区分。已有 VPS 账号也不代表用户选择了 VPS。
    fun resolve(name: String?): BackupTarget =
        BackupTarget.entries.find { it.name == name } ?: BackupTarget.HOME

    fun selected(context: Context): BackupTarget =
        resolve(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null))

    fun select(context: Context, target: BackupTarget) {
        val previous = selected(context)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY, target.name).apply()
        if (previous != target) (context.applicationContext as? BlitzApp)?.videoIndex?.revision?.update { it + 1 }
    }

    fun allowsTags(selected: BackupTarget, target: BackupTarget, enabled: Boolean, paused: Boolean) =
        selected == BackupTarget.VPS && target == selected && enabled && !paused

    // 家庭连接和备份账号分别保存。清除或替换站点后，不得用旧账号启动快捷备份。
    fun ready(target: BackupTarget, config: Config?, generation: String?, destination: String?, site: String?): Boolean {
        if (config == null || generation == null || config.generation != generation ||
            target.destination(config.account, config.library) != destination) return false
        return target == BackupTarget.VPS || HomeBackupRoot.matches(site, config.account.root().toString())
    }
}
