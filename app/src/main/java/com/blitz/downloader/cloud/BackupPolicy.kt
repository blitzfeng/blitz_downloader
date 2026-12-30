package com.blitz.downloader.cloud

import android.content.Context
import com.blitz.downloader.BlitzApp
import kotlinx.coroutines.flow.update

internal data class PersonalBackupState(val scope: String, val ready: Boolean, val backup: Boolean)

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

    // 授权只说明允许写入。备份库、上传范围和网络条件仍由用户在预览后确认。
    fun shortcutBlocker(
        target: BackupTarget, config: Config?, generation: String?, destination: String?, site: String?,
        personal: PersonalBackupState?,
    ): QuickBackup? {
        if (target == BackupTarget.HOME) {
            if (personal != null && !personal.ready) return QuickBackup.REFRESH
            if (personal != null && !personal.backup) return QuickBackup.AUTHORIZE
            if (config?.account?.personalId != personal?.scope) {
                return if (personal != null) QuickBackup.PREPARE else QuickBackup.SETUP
            }
        }
        if (ready(target, config, generation, destination, site)) return null
        return if (target == BackupTarget.HOME && personal != null) QuickBackup.PREPARE else QuickBackup.SETUP
    }

    // 家庭连接和备份账号分别保存。清除或替换站点后，不得用旧账号启动快捷备份。
    fun ready(target: BackupTarget, config: Config?, generation: String?, destination: String?, site: String?): Boolean {
        if (config == null || generation == null || config.generation != generation ||
            target.destination(config.account, config.library) != destination) return false
        return target == BackupTarget.VPS || HomeBackupRoot.matches(site, config.account.root().toString())
    }
}
