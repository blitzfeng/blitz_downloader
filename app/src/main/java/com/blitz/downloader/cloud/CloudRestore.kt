package com.blitz.downloader.cloud

import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import androidx.room.withTransaction
import com.blitz.downloader.data.DiagnosticArchive
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.DiagnosticStorage
import com.blitz.downloader.data.RecoveryMediaAccess
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.RecoveryInputs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.*

internal fun File.digest() = inputStream().use { it.transfer() }
internal data class Placement(val stage: File, val target: File, val digest: Digest)
internal data class Prepared(val directory: File, val placements: List<Placement>, val conflicts: Int,
    val database: File?, val missing: Int, val reused: Int, val version: String, val existing: Map<File,Digest>)
private data class Written(val path: String, val digest: Digest)
private data class Journal(val files: List<Written>, val database: Digest?, val pending: String? = null)

internal class CloudRestore(private val app: BlitzApp, private val access: RecoveryMediaAccess = app.mediaRecovery.access,
    private val available: (File) -> Long = { it.usableSpace }) {
    private val store = CloudStore(app)
    private val dbFile = app.getDatabasePath(AppDatabase.DB_NAME)
    private val journal = AtomicFile(File(store.root,"restore-log"))
    val rollback = File(store.root,"before-restore.db")

    // 同一版 Room 的升级库和新建库可能有不同的建表 SQL、列顺序与引号。
    private fun structure(file: File, info: DatabaseSnapshot.Info) =
        SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            val tables = info.schema.filter { it.type == "table" }.associate { table ->
                val name = android.database.DatabaseUtils.sqlEscapeString(table.name)
                table.name to db.rows("PRAGMA table_info($name)") {
                    listOf(str("name"),str("type"),str("notnull"),str("pk"))
                }.toSet()
            }
            val identity = db.rows("SELECT identity_hash FROM room_master_table WHERE id=42") { getString(0) }.single()
            tables to identity
        }

    internal fun compatibleSnapshot(template:File,local:DatabaseSnapshot.Info,incoming:File,info:DatabaseSnapshot.Info):Boolean {
        if (info.version !in 43..46) return false
        val (tables,identity) = structure(template,local)
        val v45 = tables - setOf("lead_annotation","retired_tag")
        val legacy = v45.filterKeys { it !in setOf("threshold_attribution","threshold_member",
            "threshold_action","threshold_draft","composite_annotation") }
        val expected = when(info.version) {
            43 -> legacy.mapValues { (name,columns) ->
                if (name!="video_ai_analysis") columns else columns.filterNot {
                    it.first() in setOf("thresholdAudit","thresholdChoice")
                }.toSet()
            } to "54f10ce3a2b4b63ce4a8069bb0d9c041"
            44 -> legacy to "12a125d5824c91f7f73511ad4adfd2e7"
            45 -> v45 to "3ecb6e9a50c112eee1367f97273dc0e8"
            else -> tables to identity
        }
        return structure(incoming,info)==expected
    }

    private fun save(log: Journal) {
        val out = journal.startWrite()
        try { out.write(json.toJson(log).toByteArray()); journal.finishWrite(out) }
        catch (e: Exception) { journal.failWrite(out); throw e }
    }

    fun recoverInterrupted() {
        if (!journal.baseFile.exists()) return
        val log = json.fromJson(journal.readFully().decodeToString(), Journal::class.java)
        log.pending?.let { path ->
            val part = File(path)
            if (part.exists() && part.canonicalFile == part && part.name.startsWith(".blitz-")) check(part.delete())
        }
        val switched = log.database != null && dbFile.exists() && dbFile.digest() == log.database
        if (switched) dbFile.verifyCloudDatabase()
        else for (entry in log.files.asReversed()) {
            val file = File(entry.path)
            if (file.isFile && file.canonicalFile == file && file.digest() == entry.digest) check(file.delete())
        }
        journal.delete()
        store.prefs.edit().putBoolean("paused",true).putString("state",
            if (switched) "已验证上次恢复" else "上次恢复中断，已回退").commit()
    }

    suspend fun prepare(pub: Publication, version: Version, full: Boolean, key: RecoveryKey?,
                        notify: (String) -> Unit = {}): Prepared {
        val c = version.commit
        c.check()
        version.catalog.check()
        require(c.libraryId == pub.library && c.versionId == version.catalog.versionId)
        ensure(access.canUseFile(),"恢复前请授予文件管理权限")
        if (full) ensure(c.restore != null && key != null && c.keyId == key.keyId,"需要对应版本的恢复密钥")
        val root = access.local("Download/bDouyin")
        val volume = generateSequence(root) { it.parentFile }.first { it.exists() }
        ensure(volume.canWrite(),"目标目录不可写")
        val media = version.catalog.items.flatMap { it.files() }
        val attachmentBytes = (c.attachments + c.inheritedAttachments.orEmpty() + c.diagnosticImages.orEmpty()).sumOf { it.size }
        val total = media.sumOf { it.size } + if (full) attachmentBytes +
            (c.database?.size ?: 0L) * 3 + (c.restore?.size ?: 0L) +
            (c.tagBase?.files.orEmpty().sumOf { it.size } * 3) else 0L
        val required = total * 2 + (if (full) attachmentBytes else 0L) + dbFile.length() * 3 + File(dbFile.path + "-wal").length() * 3 + 16777216L
        ensure(available(store.root) > required && available(volume) > total,"本机空间不足，预检和回退需要 " + required + " 字节")
        val dir = File(store.root,"restore-" + id())
        check(dir.mkdirs())
        try {
            fun fetch(ref: Ref, encrypted: Boolean): File {
                val staged = File(dir,if (encrypted) "private-" + hash(ref.path) else ref.sha256)
                if (staged.exists()) return staged
                val raw = File(dir,"part")
                raw.outputStream().use { pub.dav.read(pub.base + ref.path,ref.digest,it) }
                if (encrypted) {
                    key!!.decrypt(raw,staged,pub.base + ref.path)
                    raw.delete()
                } else check(raw.renameTo(staged))
                return staged
            }
            val source = if (full) pub.original(version) else version
            val patch = if (full && c.tagBase != null) {
                notify("核验标签增量与完整数据库 #" + c.tagBase.sequence)
                fetch(requireNotNull(c.restore),true).reader().use {
                    json.fromJson(it,TagDescriptor::class.java).check(c)
                }
                fetch(requireNotNull(c.database),true).reader().use {
                    json.fromJson(it,TagPatch::class.java).also { data -> data.check(version.catalog) }
                }
            } else null
            val map = if (full) fetch(source.commit.restore!!,true).reader().use {
                json.fromJson(it,RestoreMap::class.java).also { data -> data.check(source.commit,source.catalog) }
            } else null
            val db = map?.database?.let {
                ensure(map.dbVersion in 43..46,"数据库版本不兼容")
                val incoming = fetch(it,true)
                val template = File(dir,"template")
                val local = app.databaseBackupCoordinator.privateSnapshot(template)
                val info = incoming.verifyCloudDatabase()
                ensure(info.version==map.dbVersion && compatibleSnapshot(template,local,incoming,info),
                    "数据库结构不兼容")
                patch?.applyTo(incoming,version.catalog)
                incoming
            }
            val placements = linkedMapOf<File,Placement>()
            val existing = mutableMapOf<File,Digest>()
            var reused = 0
            var conflicts = 0
            val relocated = mutableMapOf<String,RecoveryInputs>()
            val mappings = map?.mappings.orEmpty().associateBy { it.id }
            for ((i,item) in version.catalog.items.withIndex()) {
                notify("下载并核验作品 " + (i+1) + "/" + version.catalog.items.size)
                val members = item.files()
                val stages = members.map { fetch(it.ref,false) }
                fun generated(prefix: String) = members.map {
                    val folder = when (it.role) { "video" -> "videos"; "cover" -> "covers"; else -> "images" }
                    val suffix = if (folder == "images") "_" + it.ordinal.toString().padStart(2,'0') else ""
                    "Download/bDouyin/$folder/$prefix$suffix." + it.path.substringAfterLast('.')
                }
                var paths = mappings[item.id]?.originals ?: generated("cloud_" + hash(item.id).take(20))
                fun collision(index: Int): Boolean {
                    val f = access.local(paths[index])
                    val d = members[index].ref.digest
                    return (f.exists() && (!f.isFile || f.digest() != d)) || (f in placements && placements[f]?.digest != d)
                }
                if (members.indices.any(::collision)) {
                    conflicts++
                    paths = generated("cloud_" + id())
                }
                members.forEachIndexed { index,m ->
                    val f = access.local(paths[index])
                    require(!collision(index))
                    if (!f.exists()) placements[f] = Placement(stages[index],f,m.ref.digest) else { existing[f] = m.ref.digest; reused++ }
                }
                relocated[item.id] = RecoveryInputs(paths.first(),paths.take(item.members.size),item.cover?.let { paths.last() })
            }
            val archiveRoot = File(dir,"analyses")
            for (a in map?.attachments.orEmpty()) {
                val stage = fetch(a.ref,a.encrypted)
                val checkFile = File(File(archiveRoot,a.analysisUuid),a.file)
                require(checkFile.canonicalFile == checkFile)
                stage.copyTo(checkFile)
                val target = File(File(DiagnosticStorage.root(app),a.analysisUuid),a.file)
                require(target.canonicalFile == target)
                if (target.exists()) {
                    ensure(target.digest() == stage.digest(),"同一分析已有不同诊断附件，已停止恢复")
                    existing[target] = stage.digest()
                }
                else placements[target] = Placement(stage,target,stage.digest())
            }
            val archive = DiagnosticArchive(archiveRoot, File(dir,"proof"))
            for (entry in map?.attachments.orEmpty().distinctBy { it.analysisUuid }) {
                ensure(archive.open(entry.analysisUuid,entry.awemeId).issues.isEmpty(),"诊断附件校验失败")
            }
            var missing = 0
            if (db != null) {
                val counts = db.verifyCloudDatabase().counts
                SQLiteDatabase.openDatabase(db.path,null,SQLiteDatabase.OPEN_READWRITE).use { sql ->
                    sql.beginTransaction()
                    try {
                        for ((work,key) in sql.rows("SELECT awemeId,id,createdAtMillis FROM downloaded_videos") {
                            getString(0) to videoKey(getString(0), getLong(1), getLong(2))
                        }) {
                            val input = relocated[key]
                            if (input == null) missing++
                            sql.execSQL("UPDATE downloaded_videos SET filePath=?,coverPath=? WHERE awemeId=?",
                                arrayOf(input?.main.orEmpty(),input?.cover.orEmpty(),work))
                            if (input != null) sql.execSQL("UPDATE media_recovery_record SET inputsJson=? WHERE awemeId=?",
                                arrayOf(json.toJson(input),work))
                        }
                        sql.setTransactionSuccessful()
                    } finally { sql.endTransaction() }
                }
                ensure(db.verifyCloudDatabase().counts == counts,"恢复行数不一致")
            }
            return Prepared(dir,placements.values.toList(),conflicts,db,missing,reused,c.versionId,existing)
        } catch (e: Exception) { dir.deleteRecursively(); throw e }
    }

    suspend fun apply(plan: Prepared) = CloudStore.transfer.withLock {
        withContext(NonCancellable) {
            store.pause()
            val written = mutableListOf<Written>()
            val expected = plan.database?.digest()
            try {
                fun install() {
                    check(!journal.baseFile.exists())
                    save(Journal(emptyList(),expected))
                    for ((stage,target,digest) in plan.placements) {
                        require(target.canonicalFile == target)
                        target.parentFile!!.mkdirs()
                        val part = File(target.parentFile,".blitz-" + id())
                        save(Journal(written,expected,part.path))
                        check(part.createNewFile())
                        FileOutputStream(part).use { out ->
                            require(stage.inputStream().use { it.transfer(out) } == digest)
                            out.fd.sync()
                        }
                        require(part.digest() == digest)
                        ensure(!target.exists(),"文件冲突，请重新预检")
                        written += Written(target.path,digest)
                        save(Journal(written,expected,part.path))
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            java.nio.file.Files.move(part.toPath(),target.toPath())
                        } else {
                            ensure(target.createNewFile(),"文件冲突，请重新预检")
                            check(part.renameTo(target))
                        }
                    }
                    plan.existing.forEach { (f,digest) ->
                        ensure(f.canonicalFile == f && f.digest() == digest,"已复用文件变化，请重新预检")
                    }
                }
                if (plan.database == null) app.databaseBackupCoordinator.maintenance.exclusive { install() }
                else app.databaseBackupCoordinator.maintenance.restore {
                    val temp = File(plan.directory,"rollback")
                    app.database.withTransaction {
                        DatabaseSnapshot.create(app.database,temp)
                        check(temp.renameTo(rollback))
                        install()
                    }
                    require(plan.database.digest() == expected)
                    com.blitz.downloader.config.AppSettings.resetThreads(app)
                    plan.database.inputStream().use { DatabaseBackupManager.restoreFromStream(app,it) }
                }
                if (expected == null) journal.delete()
                store.prefs.edit().putString("state","恢复已完成，网盘备份已暂停").commit()
            } catch (e: Exception) {
                recoverInterrupted()
                throw e
            } finally { plan.directory.deleteRecursively() }
        }
    }
}
