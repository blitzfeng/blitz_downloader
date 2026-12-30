package com.blitz.downloader.cloud

import android.content.Context
import android.net.*
import android.os.BatteryManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.work.*
import com.blitz.core.nas.NasFailure
import com.blitz.core.nas.PersonalNas
import com.blitz.core.nas.PersonalFailure
import com.blitz.core.nas.NasTransport
import com.blitz.downloader.BlitzApp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLException

internal fun canTransfer(wifiOnly: Boolean, chargingOnly: Boolean, wifi: Boolean, charging: Boolean) =
    (!wifiOnly || wifi) && (!chargingOnly || charging)

internal fun retryable(e: Exception, attempts: Int) = attempts < 4 && e is IOException && e !is Problem &&
    e !is SSLException && e !is NasFailure && (e !is PersonalFailure || e.retryable) && e.message?.contains("ENOSPC") != true

internal class Config(val account: Account, val library: String, val scope: Scope, val recovery: String?,
    @com.google.gson.annotations.SerializedName("auto") val tagBackup: Boolean,
    val wifi: Boolean, val charging: Boolean, val generation: String = id(),
    // 旧版加密配置未包含此字段，按未授权跳过处理。
    val approvedGaps: Set<String>? = null,
    // 只有家庭用户明确开启开关后才自动跳过新缺件。旧版逐项许可保持原范围。
    val skipMissing: Boolean? = null) {
    val prefersSkipping get() = skipMissing == true
    fun allowedGaps(target: BackupTarget, gaps: List<MediaGap>): Set<String> = when {
        target != BackupTarget.HOME || skipMissing == null -> approvedGaps.orEmpty()
        skipMissing -> gaps.mapTo(hashSetOf()) { it.signature }
        else -> emptySet()
    }
    val destination get() = BackupTarget.VPS.destination(account, library)
}

internal fun Throwable.display(): String = when (this) {
    is Problem -> reason
    is PersonalFailure -> hint
    is NasFailure -> message ?: "家庭连接已中断，请检查家庭站点后重试"
    is SSLException -> "HTTPS 证书或安全连接失败"
    is SecurityException -> "请重新授予存储权限"
    is android.database.sqlite.SQLiteFullException -> "本机空间不足"
    is IOException -> if (message?.contains("ENOSPC") == true) "本机空间不足" else "网络或文件读写失败"
    else -> "配置、密钥或数据格式不正确，请检查后重试"
}

internal enum class BackupAction(val label: String) {
    START("立即备份"), PAUSE("暂停"), RESUME("继续备份")
}

internal enum class QuickBackup { SETUP, REFRESH, AUTHORIZE, PREPARE, QUEUED, RESUMED, BUSY }

internal data class LibrarySelection(val libraries: List<String>, val selected: String, val previous: Commit?)

internal data class SkippedWork(val name: String, val description: String)
internal data class GapReport(val destination: String, val scannedAt: Long, val works: List<SkippedWork>)

internal class CloudStore(val app: BlitzApp, val target: BackupTarget = BackupTarget.VPS) {
    val prefs = app.getSharedPreferences(target.queue,0)
    val root = File(app.noBackupFilesDir.canonicalFile,target.directory).apply { mkdirs() }
    private val file = AtomicFile(File(root,"account"))
    // 仅用于回填表单。后台任务只读取用户确认过的完整配置。
    private val connection = AtomicFile(File(root,"tested-account"))
    private val reports = List(2) { AtomicFile(File(root,"skipped-$it")) }

    private fun bind(cipher: Cipher, target: AtomicFile) {
        if (target === connection) cipher.updateAAD("blitz.tested-account.v1".toByteArray())
        if (target in reports) cipher.updateAAD("blitz.home-skipped.v1.${target.baseFile.name}".toByteArray())
    }

    private fun key(): SecretKey {
        val alias = target.alias
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            generateKey()
        }
    }

    private fun <T> readSecret(target: AtomicFile, type: Class<T>): T? {
        val bytes = try { target.readFully() } catch (_: FileNotFoundException) { return null }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOf(12)))
        // 保持既有备份配置的密文格式，单独绑定新文件的用途。
        bind(cipher,target)
        return json.fromJson(cipher.doFinal(bytes,12,bytes.size-12).decodeToString(),type)
    }

    private fun writeSecret(target: AtomicFile, value: Any) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        bind(cipher,target)
        val bytes = cipher.iv + cipher.doFinal(json.toJson(value).toByteArray())
        val out = target.startWrite()
        try { out.write(bytes); target.finishWrite(out) }
        catch (e: Exception) { target.failWrite(out); throw e }
        check(target.readFully().contentEquals(bytes))
    }

    // 双槽轮换。先写本轮清单，只有任务完成时才随 done 一起切换可见槽位。
    fun stageReport(config: Config, gaps: List<MediaGap>): Int = synchronized(lock) {
        check(target == BackupTarget.HOME)
        if (prefs.getString("generation",null) != config.generation) throw CancellationException()
        if (gaps.isEmpty()) return@synchronized -1
        val slot = if (prefs.getInt("gapSlot",-1) == 0) 1 else 0
        val report = GapReport(target.destination(config.account,config.library), System.currentTimeMillis(),
            gaps.map { SkippedWork(it.displayName,it.description) })
        writeSecret(reports[slot], report)
        slot
    }

    fun lastReport(config: Config): GapReport? = synchronized(lock) {
        if (target != BackupTarget.HOME || config.generation != prefs.getString("generation",null)) return@synchronized null
        val file = reports.getOrNull(prefs.getInt("gapSlot",-1)) ?: return@synchronized null
        val destination = target.destination(config.account,config.library)
        if (prefs.getString("destination",null) != destination) return@synchronized null
        readSecret(file,GapReport::class.java)?.takeIf { it.destination == destination }
    }

    fun config(): Config? = synchronized(lock) { readSecret(file,Config::class.java) }

    fun testedAccount(): Account? = synchronized(lock) { readSecret(connection,Account::class.java) }

    suspend fun testAndRemember(account: Account, wifiOnly: Boolean = false, preferred: String? = null) = withContext(Dispatchers.IO) {
        // 家庭外网连接在同一次会话内完成目录发现和标记读取。
        val selection = withDav(account, wifiOnly) { dav ->
            val libraries = target.discover(dav)
            val selected = if (target == BackupTarget.HOME) homeLibrary(libraries, preferred).orEmpty()
                else preferred?.takeIf { it in libraries } ?: libraries.firstOrNull() ?: id()
            val previous = if (target == BackupTarget.HOME && selected in libraries)
                Publication(dav, selected).latestMarker() else null
            LibrarySelection(libraries, selected, previous)
        }
        ensureActive()
        try {
            if (account.personalId == null) synchronized(lock) { writeSecret(connection,account) }
        } catch (_: Exception) {
            throw Problem("连接成功，但未能保存到本机，请重新测试")
        }
        selection
    }

    // 旧版的快捷增量和自动增量都使用 manual=false。仅对曾开启自动备份且
    // 无法确认来源的待执行请求暂停一次，保留版本、校验记录和账号配置。
    fun migrateTagBackups() = synchronized(lock) {
        if (target != BackupTarget.VPS || !prefs.contains("auto")) return@synchronized
        val work = WorkManager.getInstance(app)
        work.cancelUniqueWork("cloud-period")
        val pending = prefs.getLong("request",0) > prefs.getLong("done",0)
        val stop = prefs.getBoolean("auto",false) && pending &&
            !prefs.getBoolean("manual",false) && !prefs.getBoolean("paused",false)
        val edit = prefs.edit().putBoolean("tagBackup",prefs.getBoolean("auto",false)).remove("auto")
        if (stop) {
            edit.putLong("epoch",prefs.getLong("epoch",0)+1)
                .putBoolean("paused",true).putString("state","旧版待执行的增量备份已暂停，点击备份按钮继续")
        }
        edit.apply()
        if (stop) work.cancelUniqueWork(target.work)
    }

    fun save(config: Config?, head: String? = null, reuseHomeMedia: Boolean = true) = synchronized(lock) {
        ensure(config == null || !config.scope.needsRecoveryKey || !config.recovery.isNullOrBlank(),
            "请先导入或回读恢复密钥")
        pause()
        if (config == null) {
            file.delete()
            reports.forEach { it.delete() }
            connection.delete()
            prefs.edit().clear().commit()
        } else {
            writeSecret(file,config)
            connection.delete()
            val edit = prefs.edit()
            val destination = target.destination(config.account, config.library)
            if (prefs.getString("destination",null) != destination) {
                edit.clear()
                reports.forEach { it.delete() }
            }
            check(edit.putString("destination",destination).putString("generation",config.generation)
                .putString("head",head).putBoolean("tagBackup",config.tagBackup).putBoolean("paused",false)
                .putBoolean("charging",config.charging).putBoolean("wifi",config.wifi).commit())
            // 只在明确预览过旧家庭库后增量接续。工作线程仍须重新核对库和最新版本。
            if (target == BackupTarget.HOME && head != null && reuseHomeMedia) enqueue(Trigger.SHORTCUT)
            else enqueue()
        }
        app.videoIndexFor(target).changed()
    }

    // 只修改已确认家庭库的运行条件，不改范围、版本、断点，也不主动启动上传。
    fun updateHomeConditions(generation: String, wifi: Boolean, charging: Boolean, skipMissing: Boolean) = synchronized(lock) {
        check(target == BackupTarget.HOME)
        val current = config() ?: throw Problem("请重新确认家庭备份库")
        ensure(current.generation == generation && generation == prefs.getString("generation",null) &&
            target.destination(current.account,current.library) == prefs.getString("destination",null),
            "备份配置已变化，请重新进入设置")
        ensure(action() != BackupAction.PAUSE, "请先暂停当前备份再修改条件")
        val next = Config(current.account,current.library,current.scope,current.recovery,current.tagBackup,
            wifi,charging,generation,emptySet(),skipMissing)
        writeSecret(file,next)
        check(prefs.edit().putBoolean("wifi",wifi).putBoolean("charging",charging).commit())
    }

    fun action() = synchronized(lock) {
        when {
            prefs.getBoolean("paused",false) -> BackupAction.RESUME
            prefs.getLong("request",0) > prefs.getLong("done",0) -> BackupAction.PAUSE
            else -> BackupAction.START
        }
    }

    fun perform(expected: BackupAction) = synchronized(lock) {
        // 防止用户看到的状态在点击前刚好完成，或快速连点追加任务。
        if (action() == expected && prefs.contains("generation")) {
            if (expected == BackupAction.PAUSE) pause() else enqueue(Trigger.SHORTCUT)
        }
        action()
    }

    suspend fun shortcut(): QuickBackup {
        if (action() == BackupAction.PAUSE) return QuickBackup.BUSY
        if (target != BackupTarget.HOME) return backupChanges()
        val id = PersonalNas.get(app).current()
        val site = id?.site?.toString() ?: if (prefs.contains("generation")) NasTransport.get(app).savedSite() else null
        return backupChanges(site, id?.let { PersonalBackupState(it.scope, it.ready, it.backup) })
    }

    // 检查和入队必须原子执行。管理页只会启动或继续，不会把已在执行的备份暂停。
    fun backupChanges(site: String? = null, personal: PersonalBackupState? = null): QuickBackup = synchronized(lock) {
        val action = action()
        if (action == BackupAction.PAUSE) return QuickBackup.BUSY
        val generation = prefs.getString("generation", null)
        BackupPolicy.shortcutBlocker(target, generation?.let { config() }, generation,
            prefs.getString("destination", null), site, personal)?.let { return it }
        enqueue(Trigger.SHORTCUT)
        if (action == BackupAction.RESUME) QuickBackup.RESUMED else QuickBackup.QUEUED
    }

    fun pause(reason: String = "已暂停") = synchronized(lock) {
        prefs.edit().putBoolean("paused",true).putString("state",reason)
            .putLong("epoch",prefs.getLong("epoch",0)+1).commit()
        WorkManager.getInstance(app).cancelUniqueWork(target.work)
        Unit
    }

    private enum class Trigger { FULL, SHORTCUT, TAG_EDIT, DATABASE }

    fun backupDatabase() = synchronized(lock) {
        ensure(action() == BackupAction.START && config()?.scope?.database == true && prefs.contains("head"),
            "请先启用加密数据库并完成文件备份")
        enqueue(Trigger.DATABASE)
    }

    fun onTagsChanged() = enqueue(Trigger.TAG_EDIT)
    fun enqueue() = enqueue(Trigger.FULL)

    private fun enqueue(trigger: Trigger) = synchronized(lock) {
        val generation = prefs.getString("generation",null) ?: return
        if (trigger == Trigger.TAG_EDIT && !BackupPolicy.allowsTags(BackupPolicy.selected(app), target,
                prefs.getBoolean("tagBackup", false), prefs.getBoolean("paused", true))) return
        val current = prefs.getLong("request",0)
        val pending = current > prefs.getLong("done",0)
        val continuing = prefs.getBoolean("paused",false) && pending
        val next = if (continuing) current else current+1
        val edit = prefs.edit().putLong("request",next)
        // 记录最近一次文件请求，避免标签事件覆盖待处理的增量备份。旧版未分类的请求按文件处理。
        if (!continuing && trigger in listOf(Trigger.FULL,Trigger.SHORTCUT)) edit.putLong("fileRequest",next)
        else if (!prefs.contains("fileRequest")) edit.putLong("fileRequest",current)
        if (trigger == Trigger.DATABASE) edit.putLong("databaseRequest",next)
        // 旧字段 manual 表示强制完整核验。继续未完成任务时沿用原扫描模式。
        // 上传中再改标签时，保留当前任务的核验模式和进度，完成后再增量检查。
        if (trigger != Trigger.TAG_EDIT || !pending) {
            if (!continuing) edit.putBoolean("manual",trigger == Trigger.FULL)
            edit.putBoolean("paused",false).putString("state","等待网络或充电条件")
        }
        edit.commit()
        val request = OneTimeWorkRequestBuilder<PublishWorker>()
            .setInputData(workDataOf(BackupTarget.EXTRA to target.name,"generation" to generation,"epoch" to prefs.getLong("epoch",0)))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresCharging(prefs.getBoolean("charging",false)).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
        WorkManager.getInstance(app).enqueueUniqueWork(target.work,ExistingWorkPolicy.APPEND_OR_REPLACE,request)
        Unit
    }

    companion object {
        val lock = Any()
        val transfer = Mutex()
    }
}

class PublishWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c,p) {
    private val app = applicationContext as BlitzApp
    private val target = requireNotNull(BackupTarget.fromWork(inputData.getString(BackupTarget.EXTRA)))
    private val store = CloudStore(app, target)
    private val prefs = store.prefs
    private val generation = inputData.getString("generation")
    private val epoch = inputData.getLong("epoch",0)
    private fun active() = generation == prefs.getString("generation",null) && epoch == prefs.getLong("epoch",0) &&
        !prefs.getBoolean("paused",true) && !isStopped

    private fun update(edit: android.content.SharedPreferences.Editor, sync: Boolean = false) = synchronized(CloudStore.lock) {
        if (!active()) throw CancellationException()
        if (sync) check(edit.commit()) else edit.apply()
    }

    private val notification by lazy { BackupNotification(app, target) }

    override suspend fun getForegroundInfo(): ForegroundInfo = notification.foreground()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        CloudStore.transfer.withLock {
            val (request, tagsOnly, incremental) = synchronized(CloudStore.lock) {
                val request = prefs.getLong("request",0)
                val done = prefs.getLong("done",0)
                Triple(request,prefs.getLong("fileRequest",request) <= done,!prefs.getBoolean("manual",false))
            }
            if (!active() || prefs.getLong("done",-1) == request) return@withLock Result.success()
            val dir = File(store.root,"staging")
            try {
                val config = checkNotNull(store.config())
                val destination = target.destination(config.account, config.library)
                if (config.generation != generation) return@withLock Result.success()
                ensure(destination == prefs.getString("destination", null), "备份目标已变化，请重新确认配置")
                val cm = app.getSystemService(ConnectivityManager::class.java)
                val battery = app.getSystemService(BatteryManager::class.java)
                val checked = java.util.concurrent.atomic.AtomicLong()
                fun guard() {
                    if (!active()) throw CancellationException()
                    val now = android.os.SystemClock.elapsedRealtime()
                    val prior = checked.get()
                    if (now - prior < 500 && prior != 0L) return
                    if (!checked.compareAndSet(prior,now)) return
                    val wifi = if (target == BackupTarget.HOME) {
                        val confirmed = !config.wifi || NasTransport.get(app).isWifi()
                        ensure(confirmed, "无法确认实际承载网络为 Wi-Fi，请连接 Wi-Fi 后继续")
                        confirmed
                    } else cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    if (!canTransfer(config.wifi,config.charging,wifi,battery.isCharging)) throw Waiting()
                }
                guard()
                setForeground(getForegroundInfo())
                dir.deleteRecursively()
                check(dir.mkdirs())
                update(prefs.edit().putString("state","正在核对备份历史").remove("checksumMode"))
                val journal = TransferJournal(prefs) { update(it,sync = true) }
                store.withDav(config.account, config.wifi, ::guard) { dav ->
                    dav.onChecksumStatus = { status ->
                        val reason = status.reason
                        val edit = prefs.edit().putLong("checksumTime",System.currentTimeMillis())
                            .putString("checksumMode",if (reason == null) "server" else "readback")
                            .putInt("checksumDelay",status.retrySeconds)
                        if (reason != null) edit.putString("checksumFailure",reason)
                            .putLong("checksumFailureTime",System.currentTimeMillis())
                        update(edit)
                    }
                    val pub = Publication(dav,config.library)
                    val history = pub.history(latestOnly = true)
                    history.writable()
                    val head = history.latest?.commit
                    if (head != null && head.versionId == prefs.getString("version",null) &&
                        head.parentVersionId == prefs.getString("head",null)) {
                        // 完成标记已上传但进程在保存成功时间前中断。
                        if (target == BackupTarget.HOME) pub.verifyInterruptedCommit(head.versionId)
                        val completed = journal.clearPrivate().putString("head",head.versionId).putLong("success",head.completedAt)
                        if (target == BackupTarget.HOME && prefs.contains("pendingGapSlot")) {
                            completed.putInt("gapSlot",prefs.getInt("pendingGapSlot",-1)).remove("pendingGapSlot")
                        }
                        prefs.getString("pending",null)?.let { completed.putString("fingerprint",it) }
                        if (request == prefs.getLong("publishing",-1)) {
                            update(completed.putLong("done",request).putBoolean("manual",false)
                                .putString("state","备份完成" + prefs.getString("skipped","").orEmpty()),true)
                            app.videoIndexFor(target).changed()
                            app.checkVideoHistory(target = target)
                            return@withDav Result.success()
                        }
                        update(completed,true)
                        app.videoIndexFor(target).changed()
                    }
                    ensure(head?.versionId == prefs.getString("head",null),"远端版本已变化，请重新测试并确认接管")
                    var last = 0L
                    val scanner = CloudSnapshot(app,target = destination,incremental = incremental, backupTarget = target)
                    val parent = history.latest?.catalog
                    if (tagsOnly && parent == null) {
                        update(prefs.edit().putLong("done",request).putString("state","暂无已备份作品，请先手动备份"),true)
                        return@withDav Result.success()
                    }
                    val key = config.recovery?.let(RecoveryKey::parse)
                    val forceDatabase = tagsOnly && prefs.getLong("databaseRequest",0) > prefs.getLong("done",0)
                    val plan = if (tagsOnly) {
                        update(prefs.edit().putString("state","正在整理已备份作品的标签"))
                        val old = requireNotNull(history.latest)
                        val input = if (!forceDatabase && config.scope.database && old.commit.useTagDelta(System.currentTimeMillis()))
                            pub.tagInput(old,requireNotNull(key),dir) else null
                        scanner.tags(dir,old.catalog,config.scope,input,dav.guard)
                    } else scanner.scan(dir,config.library,config.scope,parent,
                        scanning = { n,total ->
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (n == 1 || now-last > 400 || n == total) {
                                update(prefs.edit().putString("state","扫描本机作品 $n/$total"))
                                notification.scan(n, total, now)
                                last = now
                            }
                        },guard = dav.guard)
                    val approved = config.allowedGaps(target,plan.gaps)
                    val homeScan = target == BackupTarget.HOME && !tagsOnly
                    if (homeScan && !config.prefersSkipping && plan.gaps.any { it.signature !in approved }) {
                        throw Problem("有 ${plan.gaps.size} 部作品缺件，请补齐或在备份设置中开启「跳过缺件作品」")
                    }
                    val allSkipped = homeScan && config.prefersSkipping && plan.gaps.isNotEmpty() && !plan.hasBackupContent
                    if (!allSkipped) plan.requireApproved(approved)
                    val slot = if (homeScan) store.stageReport(config,plan.gaps) else null
                    fun finishScan(edit: android.content.SharedPreferences.Editor) = edit.apply {
                        if (slot != null) putInt("gapSlot",slot).remove("pendingGapSlot")
                    }
                    if (allSkipped) {
                        // 不创建空版本，不改变上次成功时间或已备份标记。
                        update(finishScan(prefs.edit()).putLong("done",request).putBoolean("manual",false)
                            .putString("state","全部 ${plan.gaps.size} 部作品缺件，本次未发布")
                            .putInt("files",0).putInt("count",0).putLong("bytes",0).putLong("total",0)
                            .putInt("uploaded",0).putLong("sent",0),true)
                        return@withDav Result.success()
                    }
                    val skipped = if (plan.gaps.isEmpty()) "" else if (homeScan) "，跳过 ${plan.gaps.size} 部"
                        else "，跳过 ${plan.gaps.size} 部缺件作品，可补齐后重试"
                    val mode = when {
                        plan.tagBase != null -> "delta:" + json.toJson(plan.tagBase)
                        tagsOnly && plan.database != null -> "database:" + head?.versionId
                        tagsOnly -> "tags:"
                        else -> ""
                    }
                    val fingerprint = hash(mode + json.toJson(plan.catalog.copy(versionId = "pending")) +
                        json.toJson(config.scope) + json.toJson(plan.gaps) + plan.database?.digest()?.sha256 +
                        json.toJson(plan.sources.mapValues { it.value.map(Source::original) }) + json.toJson(plan.cloudPaths) +
                        json.toJson(plan.diagnostics.map { listOf(it.uuid,it.work,it.name,it.digest.sha256) }) +
                        config.generation + key?.keyId)
                    val sameCatalog = parent != null && parent == plan.catalog.copy(versionId = parent.versionId)
                    if (!forceDatabase && incremental && head != null && (prefs.getString("fingerprint",null) == fingerprint ||
                            (sameCatalog && head.scope == config.scope && plan.database == null &&
                                (tagsOnly || (!config.scope.attachments && plan.gaps.isEmpty()))))) {
                        if (!tagsOnly) app.videoIndexFor(target).published(destination, checkNotNull(parent), plan)
                        val state = if (tagsOnly) "已备份作品的标签没有变化" else "扫描完成，没有新变化$skipped"
                        val edit = prefs.edit()
                        if (target == BackupTarget.HOME) {
                            edit.putLong("success",head.completedAt).putLong("sent",0).putInt("uploaded",0)
                        }
                        update(finishScan(edit).putLong("done",request).putString("state",state)
                            .putInt("files",0).putInt("count",0).putLong("bytes",0).putLong("total",0),true)
                        return@withDav Result.success()
                    }
                    val version = journal.begin(fingerprint,plan,head?.versionId)
                    val pending = prefs.edit().putLong("publishing",request).putString("skipped",skipped)
                    if (slot != null) pending.putInt("pendingGapSlot",slot)
                    update(pending,true)
                    var phase = ""
                    val result = pub.publish(plan,config.scope,key,history,dir,
                        approvedGaps = approved,journal = journal,version = version,incremental = incremental) { snapshot ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        val (state,n,b) = snapshot
                        val next = state.substringBefore(' ')
                        if (next != phase || now-last > 400 || n != prefs.getInt("files",0)) {
                            update(prefs.edit().putString("state",state).putLong("total",pub.transferBytes).putInt("count",pub.transferCount)
                                .putLong("bytes",b).putInt("files",n)
                                .putLong("sent",snapshot.sent).putInt("uploaded",snapshot.uploaded)
                                .putLong("speed",snapshot.bytesPerSecond).putLong("eta",snapshot.secondsLeft ?: -1)
                                .putLong("measured",now))
                            notification.transfer(snapshot, pub.transferCount, pub.transferBytes, now)
                            last = now
                            phase = next
                        }
                    }
                    dav.guard()
                    val catalog = checkNotNull(pub.committedCatalog)
                    val index = app.videoIndexFor(target)
                    if (tagsOnly) index.advanceTags(destination,requireNotNull(parent).versionId,catalog)
                    else index.published(destination,catalog,plan)
                    val completedState = when {
                        !tagsOnly -> "备份完成$skipped"
                        plan.tagBase != null -> "标签增量已同步，沿用完整数据库 #" + plan.tagBase.sequence
                        plan.database != null -> "已备份完整数据库和标签，新文件请手动备份"
                        else -> "标签已更新，新文件请手动备份"
                    }
                    update(finishScan(journal.clearPrivate()).putString("fingerprint",fingerprint).putBoolean("manual",false)
                        .putString("head",result.versionId).putLong("success",result.completedAt)
                        .putLong("done",request).putString("state",completedState),true)
                    index.changed()
                    Result.success()
                }
            } catch (_: Waiting) {
                update(prefs.edit().putString("state","等待 Wi-Fi 或充电"))
                Result.retry()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!active()) return@withLock Result.success()
                val retry = retryable(e,runAttemptCount)
                update(prefs.edit().putString("state",e.display() + if (retry) "，稍后重试 " + (runAttemptCount+1) + "/4" else "，已暂停")
                    .putBoolean("paused",!retry))
                if (retry) Result.retry() else Result.success()
            } finally { dir.deleteRecursively() }
        }
    }
    private class Waiting : CancellationException()
}
