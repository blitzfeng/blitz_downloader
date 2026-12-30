package com.blitz.downloader.cloud

import com.blitz.core.cloud.CloudV1
import com.blitz.core.cloud.MAX_CATALOG_BYTES
import java.io.File
import java.io.IOException

// 预览和发布共用大小、SHA-256 与扩展名，允许复用曾修复到备用路径的媒体。
internal fun Ref.mediaKey() = digest to path.substringAfterLast('.')

internal data class Version(val commit: Commit, val catalog: Catalog) {
    fun media() = (catalog.items.flatMap { it.files() }.map { it.ref } + commit.diagnosticImages.orEmpty()).distinct()
    fun dependencies() = (media() + listOfNotNull(commit.catalog,commit.database,commit.restore) +
        commit.attachments + commit.inheritedAttachments.orEmpty() + commit.tagBase?.files.orEmpty()).distinct()
}
internal data class History(val names: List<String>, val versions: List<Version>, val latestOnly: Boolean = false) {
    val latest get() = versions.firstOrNull()
    val skipped get() = names.size - versions.size
    fun writable() {
        if (latestOnly) {
            val seq = names.map { it.substringBefore('-').toLongOrNull() }.sortedBy { it }
            ensure(seq == List(names.size) { it + 1L } && (latest?.commit?.sequence ?: 0L) == names.size.toLong(),
                "历史标记损坏或存在分叉，请检查版本")
            latest?.commit?.parentVersionId?.let { parent ->
                ensure(names.contains((names.size-1).toString() + "-" + parent + ".json"),"父版本不匹配")
            }
            return
        }
        ensure(names.size == versions.size, "存在损坏或不兼容版本，已停止发布，可从历史恢复")
        var parent: String? = null
        versions.asReversed().forEachIndexed { index, version ->
            ensure(version.commit.sequence == index + 1L && version.commit.parentVersionId == parent,
                "版本分叉，请先停止其他设备发布并检查历史")
            parent = version.commit.versionId
        }
    }
}

internal data class RestorePage(val names: List<String>, val offset: Int, val markers: List<Commit>, val skipped: Int) {
    val next get() = offset + markers.size + skipped
}

internal const val RESTORE_PAGE_SIZE = 8

internal class Publication(val dav: WebDav, val library: String) {
    var committedCatalog: Catalog? = null
        private set
    var transferCount = 0
        private set
    var transferBytes = 0L
        private set
    init { require(safeId.matches(library)) }
    val base = "v1/$library/"
    private fun names() = dav.list(base + "commits",true).filter { it.endsWith(".json") }.sorted()

    internal fun marker(name: String): Commit {
        require(name.matches(Regex("""[0-9]+-[A-Za-z0-9_-]{1,80}\.json""")))
        val bytes = dav.metadata(base + "commits/" + name)
        val publicPart = CloudV1.readCommit(library, name, bytes)
        // 公开字段通过后仍需独立核对私有依赖，避免将解析器的原始错误带出。
        return try {
            val commit = bytes.inputStream().reader().use { json.fromJson(it, Commit::class.java) }
            require(commit.publicPart == publicPart)
            commit.check()
            commit
        } catch (_: RuntimeException) {
            throw Problem("完成标记校验失败")
        }
    }

    internal fun loadVersion(commit: Commit): Version {
        require(commit.libraryId == library)
        commit.check()
        val bytes = dav.metadata(base + commit.catalog.path, commit.catalog.digest)
        return Version(commit, CloudV1.readCatalog(commit.publicPart, bytes))
    }

    private fun <T> skipInvalid(read: () -> T): T? = try {
        read()
    } catch (e: Problem) {
        if (!e.reason.contains("校验") && !e.reason.contains("404") && !e.reason.contains("长度")) throw e
        null
    } catch (e: IOException) { throw e }
    catch (_: RuntimeException) { null }

    // 换机列表只读一页完成标记，选中后才下载并校验这一版索引。
    fun restorePage(snapshot: List<String>? = null, offset: Int = 0): RestorePage {
        val all = snapshot ?: names().sortedByDescending { it.substringBefore('-').toLongOrNull() ?: 0L }
        val page = all.drop(offset).take(RESTORE_PAGE_SIZE)
        val markers = page.mapNotNull { name -> skipInvalid { marker(name) } }
        return RestorePage(all,offset,markers,page.size-markers.size)
    }

    // 选择家庭库时只读最新完成标记，正式预览再核对历史和索引。
    fun latestMarker(): Commit? = names().maxByOrNull { it.substringBefore('-').toLongOrNull() ?: 0L }?.let(::marker)

    fun history(latestOnly: Boolean = false): History {
        val all = names()
        val candidates = if (latestOnly) listOfNotNull(all.maxByOrNull { it.substringBefore('-').toLongOrNull() ?: 0L }) else all
        val versions = candidates.mapNotNull { name -> skipInvalid { loadVersion(marker(name)) } }
            .sortedByDescending { it.commit.sequence }
        return History(all,versions,latestOnly)
    }

    private fun write(path: String, bytes: ByteArray): Ref {
        val digest = bytes.inputStream().transfer()
        dav.put(base + path,digest,bytes::inputStream)
        return Ref(path,digest.size,digest.sha256)
    }

    private fun verify(ref: Ref, remote: RemoteInfo?, saved: Checkpoint?): Checkpoint? {
        if (remote == null || remote.size != ref.size) return null
        if (saved != null && saved.verified && saved.ref == ref &&
            saved.strongTag != null && saved.strongTag == remote.strongTag) return saved
        val read = dav.readObject(base + ref.path,limit = ref.size)
        return if (read.digest == ref.digest) Checkpoint(ref,read.strongTag) else null
    }

    private fun readMappings(version: Version, key: RecoveryKey, dir: File): RestoreMap {
        val old = original(version)
        val ref = requireNotNull(old.commit.restore)
        ensure(old.commit.keyId == key.keyId,"恢复密钥与上次备份不符")
        return privateJson(ref,key,dir,RestoreMap::class.java).also { it.check(old.commit,old.catalog) }
    }

    suspend fun publish(plan: Plan, scope: Scope, key: RecoveryKey?, before: History, dir: File,
                approvedGaps: Set<String> = emptySet(), journal: TransferJournal? = null,
                incremental: Boolean = false,
                version: String = plan.catalog.versionId,
                progress: (PublishProgress) -> Unit = {}): Commit {
        ensure(!scope.needsRecoveryKey || key != null, "请先导入或回读恢复密钥")
        require((plan.database != null) == scope.database && (scope.attachments || plan.diagnostics.isEmpty()))
        plan.requireApproved(approvedGaps)
        before.writable()
        require(plan.catalog.libraryId == library)
        val prefix = "versions/$version/"
        val old = before.latest
        if (old != null) require(old.commit.libraryId == library && old.catalog.libraryId == library)
        if (plan.tagsOnly) {
            require(incremental && old != null && old.commit.scope == scope && plan.unique.isEmpty())
            require(old.commit.keyId == key?.keyId || !scope.needsRecoveryKey)
            require(plan.catalog.items.map { it.id to it.files() } == old.catalog.items.map { it.id to it.files() })
        }
        val delta = plan.tagBase
        if (delta != null) require(plan.tagsOnly && delta == old?.commit?.fullBase())
        val previous = if (delta == null && incremental && old != null && old.commit.restore != null &&
            (plan.tagsOnly || (plan.texts.isNotEmpty() && old.commit.keyId == key?.keyId)))
            readMappings(old,requireNotNull(key),dir) else null
        val oldTexts = previous?.attachments.orEmpty().filter { it.encrypted }
            .associateBy { Triple(it.analysisUuid,it.awemeId,it.file) }
        val reusedText = mutableMapOf<Int,Ref>()
        val newTexts = plan.texts.filter { (i,d) ->
            val previousText = oldTexts[Triple(d.uuid,d.work,d.name)]
            if (previousText != null && previousText.sourceDigest == d.digest) {
                reusedText[i] = previousText.ref
                false
            } else true
        }
        // 只能信任当前库最新已发布版本内的确切引用。未完成上传的检查点仍需核验。
        val media = old?.media().orEmpty()
        val refs = media.associateBy { it.mediaKey() }
        val trusted = if (incremental) media.toSet() else emptySet()
        val resolved = mutableMapOf<String,Member>()
        val changed = plan.unique.filter { src ->
            val m = src.member
            val ref = refs[m.ref.mediaKey()]
            if (ref != null && ref in trusted) {
                resolved[m.path] = m.copy(path = ref.path)
                false
            } else true
        }
        val saved = changed.mapNotNull { src ->
            journal?.media(src.member)?.let { src.member.path to it }
        }.toMap()
        val privateSizes = buildMap {
            plan.database?.let { put("database",it.length()) }
            newTexts.forEach { (i,d) -> put("attachment-$i",d.digest.size) }
        }
        val completed = privateSizes.filterKeys { journal?.privateFile(it)?.verified == true }
        transferCount = changed.size + privateSizes.size
        transferBytes = changed.sumOf { it.member.size } + privateSizes.values.sum()
        val meter = TransferMeter(transferBytes,saved.size + completed.size,
            saved.values.sumOf { it.ref.size } + completed.values.sum(),progress)
        val queue = TransferQueue(dav,base,meter)
        fun candidate(m: Member): Ref {
            val previous = (saved[m.path]?.ref ?: refs[m.ref.mediaKey()])?.takeIf {
                it.mediaKey() == m.ref.mediaKey()
            }
            val result = m.copy(path = previous?.path ?: m.path)
            result.check()
            return result.ref
        }
        // 只有同一未完成版本的索引仍在且通过服务端校验时，才合并检查点复核和发布前检查。
        val indexPath = prefix + "catalog.json"
        val priorIndex = journal?.privateFile("catalog")?.takeIf { it.verified && it.ref.path == indexPath }
        val resume = priorIndex != null && dav.hashes(listOf(base + indexPath))?.single() == priorIndex.ref.digest
        val deferred = mutableMapOf<Ref,Checkpoint>()
        val (pending, cached) = changed.partition { it.member.path !in saved }
        meter.emit(if (plan.tagsOnly) "正在更新标签" else "上传与校验中",true)
        data class MediaTask(val source: Source, val ref: Ref, val queried: Boolean, val remote: Digest?)
        for (items in listOf(pending,cached)) {
            if (resume && items === cached) {
                for (src in items) {
                    val m = src.member
                    val ref = candidate(m)
                    deferred[ref] = saved.getValue(m.path)
                    resolved[m.path] = m.copy(path = ref.path)
                }
                continue
            }
            var processed = 0
            queue.process<MediaTask>(items.size,produce = {
                for (batch in items.asSequence().chunked(32)) {
                    val paths = batch.map { candidate(it.member) }
                    val hashes = dav.hashes(paths.map { base + it.path })
                    for ((i,src) in batch.withIndex()) {
                        send(MediaTask(src,paths[i],hashes != null,hashes?.get(i)))
                    }
                }
            },send = { task,worker ->
                val (src,ref,queried,digest) = task
                val m = src.member
                val existing: Checkpoint?
                val missing: Boolean
                if (queried) {
                    missing = digest == null
                    existing = if (digest == ref.digest) Checkpoint(ref,null) else null
                } else {
                    val remote = dav.stat(base + ref.path)
                    missing = remote == null
                    existing = verify(ref,remote,saved[m.path])
                }
                if (existing != null) Receipt(ref,existing) else {
                    val target = if (missing) ref else m.ref.copy(path =
                        m.path.substringBeforeLast('.') + "-" + id() + "." + m.path.substringAfterLast('.'))
                    queue.upload(target,src.open,checkedMissing = missing,worker = worker)
                }
            }) { task,checked ->
                val m = task.source.member
                journal?.save(m.path,checked)
                resolved[m.path] = m.copy(path = checked.ref.path)
                if (items === cached) meter.emit("核对续传记录 ${++processed}/${items.size}")
                else meter.finish(m.size)
            }
        }
        fun resolve(m: Member) = resolved[m.path]?.let { m.copy(path = it.path) } ?: m
        val catalog = plan.catalog.copy(versionId = version,items = plan.catalog.items.map {
            it.copy(members = it.members.map(::resolve), cover = it.cover?.let(::resolve))
        })
        catalog.check()
        val verified = resolved.values.map { it.ref }.toSet()
        val cloudOnly = catalog.items.filter { it.cloudOnly }.flatMap { it.files() }.map { it.ref }.distinct() - verified - trusted
        for (batch in cloudOnly.chunked(32)) {
            val hashes = dav.hashes(batch.map { base + it.path })
            ensure(!incremental || hashes != null, "仅云端原件需要服务端校验，请稍后重试")
            for ((i,ref) in batch.withIndex()) {
                if (hashes == null) dav.read(base + ref.path,ref.digest)
                else ensure(hashes[i] == ref.digest,"仅云端原件校验失败，保留旧版")
            }
        }
        val publishedItems = catalog.items.associateBy { it.id }
        val mappings = if (plan.tagsOnly) previous?.mappings.orEmpty() else plan.sources.map { (work, sources) ->
            Mapping(work,sources.map { it.original },sources.map { resolve(it.member) })
        } + plan.cloudPaths.map { (work, paths) ->
            Mapping(work,paths,publishedItems.getValue(work).files())
        }
        val catalogBytes = json.toJson(catalog).toByteArray()
        ensure(catalogBytes.size <= MAX_CATALOG_BYTES, "索引超过 16 MiB")
        val indexDigest = catalogBytes.inputStream().transfer()
        val index = when {
            resume -> {
                if (priorIndex!!.ref.digest != indexDigest) journal.conflict()
                priorIndex.ref
            }
            journal != null && dav.size(base + indexPath) != null -> {
                val remote = dav.hashes(listOf(base + indexPath))
                val actual = if (remote == null) dav.read(base + indexPath,limit = indexDigest.size) else remote.single()
                if (actual != indexDigest) journal.conflict()
                Ref(indexPath,indexDigest.size,indexDigest.sha256)
            }
            else -> write(indexPath,catalogBytes)
        }
        journal?.savePrivate("catalog",Checkpoint(index,null))
        data class PrivateFile(val slot: String, val name: String, val file: File, val expected: Digest? = null)
        data class Pending(val file: PrivateFile, val path: String, val prior: Checkpoint?)
        data class Checked(val pending: Pending, val queried: Boolean, val digest: Digest?)
        suspend fun encrypted(files: List<PrivateFile>, label: String): Map<String,Ref> {
            val results = mutableMapOf<String,Ref>()
            val remaining = files.mapNotNull { f ->
                val prior = journal?.privateFile(f.slot)
                val path = prior?.ref?.path ?: prefix + f.name
                require(if (f.slot.startsWith("attachment-")) path.startsWith(prefix + "attachments/") else path == prefix + f.name)
                if (resume && prior?.verified == true) {
                    results[f.slot] = prior.ref
                    deferred[prior.ref] = prior
                    null
                } else Pending(f,path,prior)
            }.sortedBy { it.prior?.verified == true }
            if (remaining.isEmpty()) return results
            fun showProgress() = meter.phase("$label ${results.size}/${files.size}")
            showProgress()
            queue.process<Checked>(remaining.size,produce = {
                for (batch in remaining.asSequence().chunked(32)) {
                    val hashes = dav.hashes(batch.map { base + it.path })
                    batch.forEachIndexed { i,item -> send(Checked(item,hashes != null,hashes?.get(i))) }
                }
            },send = { item,worker ->
                val (f,path,prior) = item.pending
                if (item.queried && item.digest != null) {
                    if (prior == null || item.digest != prior.ref.digest) {
                        journal?.conflict() ?: throw Problem("加密文件路径已被占用")
                    }
                    return@process Receipt(prior.ref,Checkpoint(prior.ref,null))
                }
                if (!item.queried && prior != null) {
                    val remote = dav.stat(base + path)
                    if (remote != null) {
                        val checked = verify(prior.ref,remote,prior) ?: requireNotNull(journal).conflict()
                        return@process Receipt(prior.ref,checked)
                    }
                } else if (!item.queried && journal != null && f.name == "restore.enc" && dav.size(base + path) != null) {
                    journal.conflict()
                }
                val temp = File.createTempFile("encrypted-",null,dir)
                try {
                    val source = requireNotNull(key).encrypt(f.file,temp,base + path,dav.guard)
                    if (f.expected != null) ensure(source == f.expected,"附件已变化，请重试")
                    val digest = temp.digest()
                    val ref = Ref(path,digest.size,digest.sha256)
                    // PUT 前落盘随机密文的摘要，断线后先核对是否已写入。
                    journal?.savePrivate(f.slot,Checkpoint(ref,null,verified = false))
                    queue.upload(ref,temp::inputStream,checkedMissing = item.queried || prior != null,worker = worker)
                } finally { temp.delete() }
            }) { item,checked ->
                val f = item.pending.file
                journal?.savePrivate(f.slot,checked)
                results[f.slot] = checked.ref
                showProgress()
                if (f.slot !in completed) privateSizes[f.slot]?.let(meter::finish)
            }
            return results
        }
        val db = plan.database?.let {
            encrypted(listOf(PrivateFile("database","database.enc",it)),
                if (delta == null) "上传加密数据库" else "上传加密标签增量").getValue("database")
        }
        val privateRefs = encrypted(newTexts.map { (i,d) ->
            PrivateFile("attachment-$i","attachments/" + id() + ".enc",d.file,d.digest)
        },"上传加密诊断文本")
        val attachments = if (plan.tagsOnly) previous?.attachments.orEmpty() else plan.diagnostics.mapIndexed { i,d ->
            val ref = d.image?.let { resolve(it).ref } ?: reusedText[i] ?: privateRefs.getValue("attachment-$i")
            AttachmentMap(d.uuid,d.work,d.name,ref,d.digest)
        }
        val map = if (scope.needsRecoveryKey && delta == null)
            RestoreMap(1,library,version,scope,db?.let { 46 },db,mappings,attachments) else null
        val description = delta?.let { TagDescriptor(2,library,version,scope,index,requireNotNull(db),it) }
        val restore = if (map != null || description != null) {
            val plain = File(dir,"mapping")
            plain.writeText(json.toJson(description ?: map))
            val slot = "restore-" + plain.digest().sha256
            encrypted(listOf(PrivateFile(slot,"restore.enc",plain)),"上传加密恢复清单").getValue(slot)
        } else null
        val (currentTexts, priorTexts) = attachments.filter { it.encrypted }.map { it.ref }
            .partition { it.path.startsWith(prefix) }
        val inheritedTexts = if (delta == null) priorTexts else
            requireNotNull(old).commit.let { it.attachments + it.inheritedAttachments.orEmpty() }
        val images = if (delta == null) attachments.filterNot { it.encrypted }.map { it.ref }.ifEmpty { null }
            else old?.commit?.diagnosticImages
        val commit = Commit(1,library,version,(old?.commit?.sequence ?: 0L)+1,old?.commit?.versionId,
            System.currentTimeMillis(),scope,index,db,restore,currentTexts,key?.keyId,
            images,inheritedTexts.ifEmpty { null },delta)
        commit.check()
        description?.check(commit)
        map?.check(commit,catalog)
        val dependencies = Version(commit,catalog).dependencies() - trusted - inheritedTexts.toSet() - delta?.files.orEmpty()
        var inspected = 0
        for (batch in dependencies.chunked(32)) {
            meter.emit("发布前检查 ${inspected+1}/${dependencies.size}")
            val hashes = dav.hashes(batch.map { base + it.path })
            for ((i,ref) in batch.withIndex()) {
                val prior = deferred[ref]
                val valid = when {
                    hashes != null -> hashes[i] == ref.digest
                    prior != null -> verify(ref,dav.stat(base + ref.path),prior) != null
                    else -> dav.size(base + ref.path) == ref.size
                }
                if (!valid && prior != null) journal!!.retryChecks()
                ensure(valid,"发布前文件校验失败，保留旧版")
                inspected++
            }
        }
        meter.emit("正在发布备份版本")
        val current = history(latestOnly = true)
        ensure(current.names == before.names && current.latest?.commit == old?.commit,
            "发布设备已更改，请检查版本再接管")
        write("commits/" + commit.name,json.toJson(commit).toByteArray())
        ensure(names() == (before.names + commit.name).sorted(), "检测到同时发布，请停止并检查版本")
        committedCatalog = catalog
        return commit
    }
}
