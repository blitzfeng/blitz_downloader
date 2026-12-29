package com.blitz.downloader.cloud

import android.content.Context

/** 只决定后续快捷备份和自动标签事件的去向，不触碰两个目标的授权、历史及在途任务。 */
internal object BackupPolicy {
    private const val PREFERENCES = "cloud_backup_policy"
    private const val KEY = "selectedTarget"

    // 与旧 WorkManager 请求的缺省目标区分。已有 VPS 账号也不代表用户选择了 VPS。
    fun resolve(name: String?): BackupTarget =
        BackupTarget.entries.find { it.name == name } ?: BackupTarget.HOME

    fun selected(context: Context): BackupTarget =
        resolve(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null))

    fun select(context: Context, target: BackupTarget) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY, target.name).apply()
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
