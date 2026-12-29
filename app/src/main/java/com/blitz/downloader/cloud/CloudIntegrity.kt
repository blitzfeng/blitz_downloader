package com.blitz.downloader.cloud

import android.os.BatteryManager
import com.blitz.core.nas.NasTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class IntegrityReport(val total: Int, val missing: Int, val damaged: Int, val examples: List<String>) {
    fun describe(): String = if (missing + damaged == 0) "完整性检查通过，共核对 $total 个文件"
    else "检查了 $total 个文件，缺失 $missing 个，内容不符 $damaged 个。请保留本地原件。\n" +
        examples.joinToString("\n")
}

// 只读取已确认的最新版本。读取清单时已验证完成标记结构、清单长度及 SHA-256。
internal fun Publication.checkIntegrity(expectedVersion: String, allowReadback: Boolean,
                                       progress: (Int,Int) -> Unit = { _,_ -> }): IntegrityReport {
    fun latest(): Version {
        val history = history(latestOnly = true)
        history.writable()
        val version = history.latest ?: throw Problem("没有已发布的备份")
        ensure(version.commit.versionId == expectedVersion,"网盘版本已变化，请先核对备份库")
        return version
    }
    val version = latest()
    original(version)
    val files = version.dependencies()
    val titles = mutableMapOf<String,String>()
    for (item in version.catalog.items) for (file in item.files()) {
        titles[file.path] = item.title.ifBlank { item.id }.take(45) + if (file.role == "cover") "（封面）" else ""
    }
    var done = 0
    var missing = 0
    var damaged = 0
    val examples = mutableListOf<String>()
    progress(0,files.size)
    for (batch in files.chunked(32)) {
        val hashes = dav.hashes(batch.map { base + it.path })
        ensure(hashes != null || allowReadback, "服务端校验不可用。可稍后重试，或允许手机回读后再检查。")
        for ((i,ref) in batch.withIndex()) {
            val digest = if (hashes != null) hashes[i] else dav.auditDigest(base + ref.path)
            if (digest != ref.digest) {
                val issue = if (digest == null) { missing++; "缺失" } else { damaged++; "内容不符" }
                if (examples.size < 5) examples += "$issue · " + (titles[ref.path] ?: ref.path.substringAfterLast('/'))
            }
            done++
            if (hashes == null) progress(done,files.size)
        }
        if (hashes != null) progress(done,files.size)
    }
    ensure(latest().commit == version.commit,"检查期间网盘版本发生变化，请重试")
    return IntegrityReport(done,missing,damaged,examples)
}

// 完成标记写入时断线，恢复任务不能仅凭同名版本就登记成功。
internal fun Publication.verifyInterruptedCommit(version: String) {
    val report = checkIntegrity(version, allowReadback = true)
    ensure(report.damaged == 0 && report.missing == 0, "上次未确认的家庭备份存在缺件或内容损坏，请检查备份库")
}

internal suspend fun CloudStore.checkIntegrity(allowReadback: Boolean, progress: (Int,Int) -> Unit) =
    readOnlyCloud { pub,version -> pub.checkIntegrity(version,allowReadback,progress) }

internal suspend fun <T> CloudStore.readOnlyCloud(block: (Publication,String) -> T) =
    withContext(Dispatchers.IO) {
        ensure(CloudStore.transfer.tryLock(),"网盘任务正在运行，请稍后检查")
        try {
            ensure(action() != BackupAction.PAUSE,"请等备份结束或暂停后再检查")
            val config = config() ?: throw Problem("请先确认备份配置")
            val version = prefs.getString("head",null) ?: throw Problem("请先完成一次备份")
            val context = currentCoroutineContext()
            val battery = app.getSystemService(BatteryManager::class.java)
            var nextCheck = 0L
            fun guard() {
                context.ensureActive()
                ensure(prefs.getString("generation",null) == config.generation &&
                    prefs.getString("head",null) == version,"配置或版本已变化，请重试")
                val now = android.os.SystemClock.elapsedRealtime()
                if (now < nextCheck) return
                nextCheck = now + 500
                ensure(!config.wifi || (if (target == BackupTarget.HOME) NasTransport.get(app).isWifi() else onWifi(app)),
                    "请确认实际承载网络为 Wi-Fi 后重试")
                ensure(!config.charging || battery.isCharging,"请连接充电器后重试")
            }
            guard()
            withDav(config.account, config.wifi, ::guard) { dav ->
                block(Publication(dav,config.library),version).also { dav.guard() }
            }
        } finally { CloudStore.transfer.unlock() }
    }
