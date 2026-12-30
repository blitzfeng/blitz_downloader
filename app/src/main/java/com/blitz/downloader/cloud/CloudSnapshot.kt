package com.blitz.downloader.cloud

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.DatabaseSnapshot
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.llm.VisualFeatureProfile
import java.io.File
import java.io.InputStream
import java.io.IOException

internal fun <T> SQLiteDatabase.rows(sql: String, map: Cursor.() -> T): List<T> =
    rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.map()) } }

internal fun Cursor.str(name: String) = getString(getColumnIndexOrThrow(name)).orEmpty()
internal fun Cursor.num(name: String) = getLong(getColumnIndexOrThrow(name))

// 本地恢复生成的是固定前缀加路径摘要。换机后原件可能重定位，不能用新路径重算作品编号。
private val localRecoveryId = Regex("${LOCAL_FILE_PREFIX}[0-9a-f]{64}")
internal fun checkedWorkId(work: String, restored: Boolean, row: Long, redact: (String) -> String): String {
    if (restored && localRecoveryId.matches(work)) return work
    ensure(work.isNotBlank() && !work.startsWith(LOCAL_FILE_PREFIX) && redact(work) == work,
        "下载记录 $row 的作品编号未通过本机隐私检查，请核对记录")
    return work
}

internal fun File.verifyCloudDatabase() = DatabaseSnapshot.validate(this).also {
    ensure(it.version in 43..46, "数据库版本不兼容，需要 v43 至 v46")
}

// 仅处理独立副本。清除临时会话与请求数据，并重建文件以清除空闲页残留。
internal fun sanitize(file: File) {
    file.verifyCloudDatabase()
    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
        db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
        db.beginTransaction()
        try {
            listOf("media_recovery_candidate","media_recovery_work","media_recovery_file","media_recovery_batch_item",
                "batch_analysis_item","batch_analysis_session","ai_preference_learning_node",
                "ai_preference_learning_run","tag_threshold_review").forEach { db.delete(it,null,null) }
            db.execSQL("UPDATE media_recovery_session SET authScopeHash='',errorCode='',state='CANCELLED'")
            db.execSQL("UPDATE media_recovery_batch SET manifestJson='{}',backupLocator='',errorCode=''")
            db.execSQL("UPDATE liked_list_index_session SET recoveryError=NULL")
            db.execSQL("UPDATE liked_list_index_item SET coverUrl=NULL,mediaUrl=NULL,photoMediaJson=NULL,recoveryDetailJson=NULL,recoveryScope=NULL")
            db.execSQL("UPDATE video_tag_feedback SET evidenceImagePath=NULL")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        db.execSQL("VACUUM")
    }
    file.verifyCloudDatabase()
}

internal data class Source(val original: String, val member: Member, val open: () -> InputStream)
internal data class Diagnostic(val uuid: String, val work: String, val name: String, val file: File, val digest: Digest) {
    // 只有归档器按摘要命名、扫描时核对过的图片能进入公共媒体对象池。
    val image: Member? get() = if (name == "images/${digest.sha256}.jpg") {
        Member(1,"image","media/${digest.sha256.take(2)}/${digest.sha256}.jpg",digest.size,digest.sha256)
    } else null

    // 归档器限制每张图最多 4 MiB。发送前固定本次字节，防止扫描后文件被替换为其他内容。
    fun openImage(): InputStream {
        ensure(digest.size in 3..4_194_304L && file.canonicalFile == file, "诊断图片已变化，请重新扫描")
        val bytes = ByteArray(digest.size.toInt())
        file.inputStream().use {
            java.io.DataInputStream(it).readFully(bytes)
            ensure(it.read() == -1 && bytes.inputStream().transfer() == digest, "诊断图片已变化，请重新扫描")
        }
        return bytes.inputStream()
    }
}
// 外部存储的文件身份可能在读取时变化。只为当前家庭档案重验内容，不缓存不稳定的文件身份。
internal fun verifyDiagnosticStamp(target: BackupTarget, before: String, after: String?,
                                   entries: List<Diagnostic>, guard: () -> Unit,
                                   latestManifest: () -> ByteArray): Boolean {
    if (before == after) return true
    ensure(target == BackupTarget.HOME, "诊断附件在扫描中发生变化，请重试")
    val changed = "AI 附件内容有变化，请等分析结束后重新预览（AI-01）"
    try {
        for (entry in entries) {
            guard()
            val file = entry.file
            ensure(file.canonicalFile == file && file.isFile && file.length() == entry.digest.size, changed)
            val actual = file.inputStream().use { it.transfer(limit = entry.digest.size) { guard() } }
            ensure(actual == entry.digest, changed)
        }
        val manifest = entries.single { it.name.startsWith("manifest-") }
        ensure(latestManifest().inputStream().transfer() == manifest.digest, changed)
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (e: Problem) {
        throw e
    } catch (_: IOException) {
        throw Problem("AI 附件读取失败，请检查存储权限和本机诊断档案（AI-02）")
    } catch (_: IllegalArgumentException) {
        throw Problem(changed)
    }
    return false
}

// 只把能够确定的单部作品缺件交给用户确认。授权、网络和目录扫描错误仍中止整批。
private class IncompleteMedia(val detail: String, val path: String) : Exception()
internal data class MediaGap(val work: String, val type: String, val reason: String, val keepPrevious: Boolean,
    val signature: String, @Transient val displayName: String = "") {
    val description get() = (if (type == "image") "图集 " else "视频 ") + work + " · " + reason +
        if (keepPrevious) "（保留云端旧版）" else ""
}
// 只记录需用户确认的缺件，不读取 VPS、不把 VPS 对象路径写入家庭恢复清单。
internal fun VideoLink.homeGap(label: String, previous: Boolean): MediaGap =
    MediaGap(label, "video", "本机已释放，不能从 VPS 自动复制到家庭 NAS，请先回存到手机", previous,
        hash(json.toJson(listOf("vps-only", work, path, target, video.sha256))))

internal data class Plan(val catalog: Catalog, val sources: Map<String,List<Source>>, val database: File?,
    val diagnostics: List<Diagnostic>, val review: List<String>, val gaps: List<MediaGap>,
    val cloudPaths: Map<String,List<String>> = emptyMap(), val tagsOnly: Boolean = false,
    val tagBase: TagBase? = null) {
    val hasBackupContent get() = sources.isNotEmpty() || cloudPaths.isNotEmpty() || database != null

    fun requireApproved(approved: Set<String>) {
        gaps.firstOrNull { it.signature !in approved }?.let {
            throw Problem(it.description + "，请重新预览并确认范围")
        }
        ensure(gaps.isEmpty() || hasBackupContent, "没有可备份的本机作品，请先补齐原件")
    }

    val texts = diagnostics.withIndex().filter { it.value.image == null }
    val unique = (sources.values.flatten() + diagnostics.mapNotNull { d ->
        d.image?.let { Source(d.name,it,d::openImage) }
    }).distinctBy { it.member.path }
    val bytes = unique.sumOf { it.member.size } + (database?.length() ?: 0) + texts.sumOf { it.value.digest.size }
    val count = unique.size + texts.size + if (database == null) 0 else 1

    fun mediaEstimate(previous: Version?): MediaEstimate {
        val known = previous?.media().orEmpty().mapTo(hashSetOf()) { it.mediaKey() }
        val reused = unique.filter { it.member.ref.mediaKey() in known }
        val reusedBytes = reused.sumOf { it.member.size }
        return MediaEstimate(reused.size, reusedBytes, unique.size - reused.size,
            unique.sumOf { it.member.size } - reusedBytes)
    }
}

internal data class MediaEstimate(val reused: Int, val reusedBytes: Long, val added: Int, val addedBytes: Long)

internal class CloudSnapshot(private val app: BlitzApp, private val access: RecoveryMediaAccess = app.mediaRecovery.access,
    private val target: String? = null, private val incremental: Boolean = false,
    private val backupTarget: BackupTarget = BackupTarget.VPS) {
    internal var reused = 0
        private set
    private val images by lazy { access.list("Download/bDouyin/images").filterNot { it.directory }.groupBy {
        it.name.substringBeforeLast('.').substringBeforeLast('_')
    } }
    private val counts = app.getSharedPreferences("album_counts",0)
    private fun clean(value: String) = DiagnosticStorage.safe(app, value)

    private fun album(main: String, work: String, live: Boolean): List<String> {
        fun incomplete(detail: String): Nothing = throw IncompleteMedia(detail, main)
        val base = main.substringAfterLast('/').substringBeforeLast('.').substringBeforeLast('_')
        val entries = images[base].orEmpty().map { entry ->
            val n = entry.name.substringBeforeLast('.').substringAfterLast('_').toIntOrNull()
                ?: incomplete("图集编号冲突")
            Triple(n, entry.name.endsWith(".mp4", true), "Download/bDouyin/images/" + entry.name)
        }.sortedWith(compareBy({ it.first }, { it.second }))
        if (entries.none { it.third == main }) incomplete("记录的首图不存在")
        val photos = entries.filterNot { it.second }.map { it.first }
        val videos = entries.filter { it.second }.map { it.first }
        val hint = counts.getString(work,null)?.split(',')?.map { it.toInt() }
        if (photos.isEmpty() || entries.first().third != main) incomplete("首图与图集编号不符")
        if (photos.distinct().size != photos.size) incomplete("图片编号重复")
        photos.forEachIndexed { index, number ->
            if (number != index + 1) incomplete("第 ${index + 1} 张图片缺失或编号异常")
        }
        if (hint != null && photos.size != hint.first()) incomplete("应有 ${hint.first()} 张图片，找到 ${photos.size} 张")
        if (videos.any { it !in photos } || videos.distinct().size != videos.size ||
            (if (hint != null) videos != hint.drop(1) else live && videos.isEmpty()))
            incomplete("实况视频缺失或编号异常")
        return entries.map { it.third }
    }

    private fun checkedSource(path: String, n: Int, role: String, guard: () -> Unit): Source {
        val label = when (role) {
            "live" -> "第 ${n} 张的实况视频"
            "image" -> "第 ${n} 张图片"
            "cover" -> "封面"
            else -> "原视频"
        }
        if (!validSource(path)) throw IncompleteMedia(label + "路径无效", path)
        return try {
            source(path,n,role,guard)
        } catch (e: IOException) {
            // 超长历史文件名可能在打开前就失败。目录可读且查无此名时才能认定为缺件。
            if (e !is Problem && access.list(path.substringBeforeLast('/')).none { it.name == path.substringAfterLast('/') })
                throw IncompleteMedia(label + "不存在", path)
            throw e
        }
    }

    internal fun source(path: String, n: Int, role: String, guard: () -> Unit = {}): Source {
        require(validSource(path))
        guard()
        val stamp = if (target != null) fileIdentity(access,path) else null
        val slot = hash("$target\n$path")
        val cached = if (incremental && stamp != null) app.videoIndexFor(backupTarget).digest(slot,stamp) else null
        val digest = cached ?: access.stream(path).use { it.transfer { guard() } }
        ensure(digest.size > 0, "文件为空")
        if (stamp != null) {
            ensure(stamp == fileIdentity(access,path), "文件在扫描中发生变化，请重试")
            if (cached == null) app.videoIndexFor(backupTarget).remember(slot,stamp,digest) else reused++
        }
        val ext = path.substringAfterLast('.').lowercase()
        val remote = "media/" + digest.sha256.take(2) + "/" + digest.sha256 + "." + ext
        return Source(path, Member(n, role, remote, digest.size, digest.sha256)) { access.stream(path) }
    }

    private fun diagnostics(db: SQLiteDatabase, guard: () -> Unit): List<Diagnostic> {
        val archive = DiagnosticStorage.archive(app)
        val root = DiagnosticStorage.root(app)
        return db.rows("SELECT DISTINCT analysisUuid,awemeId FROM video_ai_analysis WHERE analysisUuid IS NOT NULL") {
            val uuid = getString(0)
            val work = getString(1)
            guard()
            val (manifest,bytes) = archive.readManifest(uuid,work)
            val digest = Digest(bytes.size.toLong(),bytes.digest())
            val files = manifest.files.associate { it.path to Digest(it.bytes.toLong(),it.sha256) } +
                ("manifest-" + manifest.revision + ".json" to digest)
            val entries = files.map { (name,d) ->
                val file = File(File(root,uuid),name)
                require(file.canonicalFile == file)
                Diagnostic(uuid,work,name,file,d)
            }
            // 清单摘要和全部成员的文件身份都不变时，沿用上次整份诊断档案的校验结果。
            fun stamp(): String? {
                if (target == null) return null
                return hash(entries.map { fileIdentity(it.file) ?: return null }.joinToString("\n"))
            }
            val slot = hash("$target\ndiagnostic\n$uuid")
            val before = stamp()
            if (!incremental || before == null || app.videoIndexFor(backupTarget).digest(slot,before) != digest) {
                val dossier = archive.open(uuid,work)
                ensure(dossier.manifest == manifest && dossier.issues.isEmpty(),
                    "诊断附件不完整或已变化，请核对作品 " + clean(work))
                for (d in entries) if (d.name.startsWith("images/")) {
                    guard()
                    d.file.inputStream().use { input ->
                        ensure(input.read() == 0xff && input.read() == 0xd8 && input.read() == 0xff,
                            "诊断图片格式异常，请检查本机归档")
                    }
                }
                if (before != null) {
                    val stable = verifyDiagnosticStamp(backupTarget, before, stamp(), entries, guard) {
                        archive.readManifest(uuid,work).second
                    }
                    if (stable) app.videoIndexFor(backupTarget).remember(slot,before,digest)
                }
            }
            entries
        }.flatten()
    }

    private fun tagKeys(db: SQLiteDatabase, tags: MutableMap<String,Label>) =
        db.rows("SELECT v.awemeId,v.tagName,t.id FROM video_tags v LEFT JOIN tags t ON v.tagName=t.tagName") {
            val work = getString(0)
            val name = getString(1)
            val key = tagKey(name,getLong(2))
            tags[key] = Label(key,clean(name))
            work to key
        }.groupBy({ it.first }, { it.second })

    // 从已发布清单出发，只替换已有作品的标签。新下载、已被替换和仅云端的文件都不打开。
    suspend fun tags(dir: File, parent: Catalog, scope: Scope, input: TagInput? = null,
                     guard: () -> Unit = {}): Plan {
        val patch = File(dir,"tags.json")
        guard()
        if (input != null || !scope.database) {
            return app.database.withTransaction {
                val db = app.database.openHelper.readableDatabase
                tagPlan(parent,input,patch,::clean) { sql -> db.query(sql) }
            }.also { guard() }
        }
        val file = File(dir,"snapshot.db")
        app.databaseBackupCoordinator.privateSnapshot(file)
        sanitize(file)
        guard()
        return SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            tagPlan(parent,null,patch,::clean) { sql -> db.rawQuery(sql,null) }.copy(database = file)
        }
    }

    suspend fun scan(dir: File, library: String, scope: Scope, parent: Catalog?,
                     scanning: (Int,Int) -> Unit = { _,_ -> }, guard: () -> Unit = {}): Plan {
        val file = File(dir,"snapshot.db")
        app.databaseBackupCoordinator.privateSnapshot(file)
        if (scope.database) sanitize(file)
        val authors = linkedMapOf<String,Label>()
        val tags = linkedMapOf<String,Label>()
        val items = linkedMapOf<String,Item>()
        val sources = linkedMapOf<String,List<Source>>()
        val cloudPaths = mutableMapOf<String,List<String>>()
        val seen = mutableSetOf<String>()
        val review = mutableListOf<String>()
        val gaps = mutableListOf<MediaGap>()
        parent?.authors?.associateByTo(authors) { it.key }
        parent?.tags?.associateByTo(tags) { it.key }
        parent?.items?.forEach { items[it.id] = it.copy(cloudOnly = true, summary = it.summary.takeIf { scope.summary }) }
        SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            val keys = tagKeys(db,tags)
            val summaries = if (!scope.summary) emptyMap() else db.rows("SELECT awemeId,profileJson FROM video_visual_feature ORDER BY createdAtMillis") {
                getString(0) to runCatching {
                    val p = json.fromJson(getString(1),VisualFeatureProfile::class.java)
                    clean(listOfNotNull(p.face,p.expression,p.bodyAndStyling,p.clothing,p.action)
                        .flatMap { it.observableTraits }.joinToString("，").take(500))
                }.getOrNull()
            }.toMap()
            db.rows("SELECT d.*,r.inputsJson FROM downloaded_videos d LEFT JOIN media_recovery_record r ON r.videoRowId=d.id ORDER BY d.createdAtMillis") {
                guard()
                scanning(position+1,count)
                val raw = str("awemeId")
                val work = if (str("mediaType") == "video") videoKey(raw,num("id"),num("createdAtMillis")) else raw
                ensure(seen.add(work), "作品编号重复，请核对记录")
                val old = items[work]
                val main = RecoveryNames.logical(str("filePath"))
                val type = str("mediaType")
                val restored = num("restoredFromFiles") != 0L || str("downloadType") == DownloadSourceType.RECOVERED
                val author = str("userName")
                val a = hash(library + ":" + str("videoAuthorSecUserId").ifEmpty { "nickname:" + author })
                authors[a] = Label(a,clean(author))
                val rel = str("userRelation").split('|')
                val label = checkedWorkId(work,restored,num("id"),::clean)
                fun recordGap(gap: MediaGap) {
                    // 标题仅供本机清单展示，不参与断点指纹，也不写进远端索引。
                    val name = if (backupTarget == BackupTarget.HOME)
                        listOf(clean(author).take(60),clean(str("desc")).take(120)).map { it.trim() }
                            .filter { it.isNotBlank() }.joinToString(" · ") else ""
                    gaps += gap.copy(displayName = name)
                }
                val selected = mutableListOf<Source>()
                val released = if (type == "video") app.videoIndex.get(work)?.takeIf { it.released && it.path == main } else null
                if (released != null) {
                    if (backupTarget == BackupTarget.HOME) {
                        recordGap(released.homeGap(label, old != null))
                        return@rows
                    }
                    ensure(access.releasedVideoMissing(main), "仅云端视频原路径被占用或无法核对，请检查目录或回存")
                    ensure(target == released.target && old?.members?.singleOrNull()?.ref?.digest == released.video.ref.digest,
                        "仅云端视频与当前库不匹配，请先连接原备份库或回存")
                    cloudPaths[work] = listOf(main) + listOfNotNull(old?.cover?.let { released.cover })
                    items[work] = checkNotNull(old).copy(authorKey = a, tagKeys = keys[raw].orEmpty(),
                        title = clean(str("desc")), cloudOnly = true, summary = summaries[raw],
                        liked = "like" in rel, collected = rel.any { it.isNotBlank() && it != "like" })
                    return@rows
                }
                try {
                    if (!validSource(main)) throw IncompleteMedia("缺少有效的原件路径",main)
                    val inputs = if (restored) json.fromJson(str("inputsJson"),RecoveryInputs::class.java) else null
                    // 早期空编号行可能没有恢复清单，仅允许普通视频按原路径参与扫描。
                    if (restored && inputs == null && !(raw.isBlank() && type == "video" && str("inputsJson").isBlank()))
                        throw IncompleteMedia("缺少已确认成员",main)
                    val paths = inputs?.members ?: if (type == "video") listOf(main)
                        else album(main,work,num("hasLivePhoto") != 0L)
                    require(main in paths && paths.distinct().size == paths.size)
                    var n = 0
                    for (path in paths) {
                        val role = if (type == "video") "video" else if (path.endsWith(".mp4",true)) "live" else "image"
                        if (role != "live") n++
                        selected += checkedSource(path,n,role,guard)
                    }
                    val cover = RecoveryNames.logical(inputs?.cover ?: str("coverPath"))
                    if (cover.isNotEmpty()) selected += checkedSource(cover,1,"cover",guard)
                    if (old != null && !old.files().all { before ->
                        selected.any { it.member.ordinal == before.ordinal && it.member.role == before.role }
                    }) throw IncompleteMedia("缺少上版成员",main)
                    if (type == "image" && !restored && !counts.contains(work)) review += work
                } catch (e: IncompleteMedia) {
                    selected.clear()
                    if (old == null || !validSource(main) || !access.canUseFile() || !access.definitelyMissing(main)) {
                        // 不选取半套图集。已存在的作品仍指向上次完整版本，未发布过的只留在数据库。
                        val signature = hash(json.toJson(listOf(work,type,main,e.path,e.detail)))
                        recordGap(MediaGap(label,type,e.detail,old != null,signature))
                        return@rows
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException || e is com.blitz.core.nas.NasFailure) throw e
                    throw Problem("作品 $label · 第 " + (selected.size+1) + " 项：" +
                        ((e as? Problem)?.reason ?: "文件不可读，请检查目录授权"))
                }
                if (selected.isNotEmpty()) sources[work] = selected
                val files = selected.map { it.member }.ifEmpty { old!!.files() }
                items[work] = Item(work,a,keys[raw].orEmpty(),type,clean(str("desc")),
                    num("createdAtMillis").takeIf { !restored && it > 0 },num("createTime").takeIf { it > 0 },
                    num("diggCount").takeIf { it > 0 }, "like" in rel, rel.any { it.isNotBlank() && it != "like" },
                    selected.isEmpty(),files.find { it.role == "cover" },files.filterNot { it.role == "cover" },summaries[raw])
            }
            val catalog = Catalog(1,library,id(),authors.values.toList(),tags.values.toList(),items.values.toList())
            catalog.check()
            return Plan(catalog,sources,file.takeIf { scope.database },if (scope.attachments) diagnostics(db,guard) else emptyList(),review,gaps,cloudPaths)
        }
    }
}
