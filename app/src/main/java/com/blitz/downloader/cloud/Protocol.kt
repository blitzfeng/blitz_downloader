package com.blitz.downloader.cloud

import com.google.gson.GsonBuilder
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.io.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

internal val json = GsonBuilder().serializeNulls().create()
internal fun id() = UUID.randomUUID().toString()
internal fun hash(value: String) = value.toByteArray().toByteString().sha256().hex()
internal const val LIMIT = 2147483648L
internal class Problem(val reason: String) : IOException(reason)
internal fun ensure(ok: Boolean, message: String) { if (!ok) throw Problem(message) }
internal data class Digest(val size: Long, val sha256: String)
internal fun InputStream.transfer(out: OutputStream? = null, limit: Long = LIMIT, tick: (Long) -> Unit = {}): Digest {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var size = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        size += n
        ensure(size <= limit, "文件超过限制或长度异常")
        tick(size)
        digest.update(buffer, 0, n)
        out?.write(buffer, 0, n)
    }
    return Digest(size, digest.digest().toByteString().hex())
}

internal class RecoveryKey(private val key: ByteArray) {
    init { require(key.size == 32) }
    val keyId = key.toByteString().sha256().hex().take(16)
    fun export() = "BLITZ1-" + key.toByteString().base64Url()
    private val cipher = AesGcmHkdfStreaming(key, "HmacSha256", 32, 65536, 0)
    fun encrypt(input: File, output: File, context: String, guard: () -> Unit = {}): Digest =
        output.outputStream().use { raw ->
            cipher.newEncryptingStream(raw, context.toByteArray()).use { sink ->
                input.inputStream().use { it.transfer(sink) { guard() } }
            }
        }
    fun decrypt(input: File, output: File, context: String) {
        try {
            input.inputStream().use { raw ->
                cipher.newDecryptingStream(raw, context.toByteArray()).use { src ->
                    output.outputStream().use { src.transfer(it) }
                }
            }
        } catch (e: Exception) {
            output.delete()
            throw Problem("恢复密钥不匹配或密文损坏")
        }
    }
    companion object {
        fun generate() = RecoveryKey(ByteArray(32).also(SecureRandom()::nextBytes))
        fun parse(value: String): RecoveryKey {
            val bytes = value.trim().removePrefix("BLITZ1-").decodeBase64()
            return RecoveryKey(requireNotNull(bytes).toByteArray()).also { require(it.export() == value.trim()) }
        }
    }
}

internal data class Scope(val database: Boolean, val attachments: Boolean, val summary: Boolean) {
    val needsRecoveryKey get() = database || attachments
}
internal data class Ref(val path: String, val size: Long, val sha256: String) {
    val digest get() = Digest(size, sha256)
    fun check() { require(size in 1..LIMIT && sha256.matches(Regex("[a-f0-9]{64}"))) }
}
internal data class Member(val ordinal: Int, val role: String, val path: String, val size: Long, val sha256: String) {
    val ref get() = Ref(path, size, sha256)
    fun check() {
        ref.check()
        require(ordinal > 0 && role in listOf("video","image","live","cover"))
        val ext = if (role == "video" || role == "live") "mp4" else "(jpg|jpeg|png|webp|heic|heif|avif|gif)"
        require(path.matches(Regex("media/" + sha256.take(2) + "/" + sha256 + "(-[a-f0-9-]+)?\\." + ext)))
    }
}
internal data class Label(val key: String, val name: String)
internal data class Item(
    val id: String, val authorKey: String, val tagKeys: List<String>, val type: String,
    val title: String, val downloadedAtMs: Long?, val publishedAtSec: Long?, val diggCount: Long?,
    val liked: Boolean, val collected: Boolean, val cloudOnly: Boolean, val cover: Member?,
    val members: List<Member>, val summary: String?
) {
    fun files() = members + listOfNotNull(cover)
    fun check() {
        require(id.isNotBlank() && members.isNotEmpty())
        files().forEach { it.check() }
        require(cover == null || cover.role == "cover")
        if (type == "video") require(members.single().role == "video" && members.first().ordinal == 1)
        else {
            require(type == "image")
            var n = 0
            for (m in members) {
                if (m.role == "image") n++ else require(m.role == "live")
                require(m.ordinal == n)
            }
            require(members.distinctBy { it.ordinal to it.role }.size == members.size)
        }
    }
}
internal val safeId = Regex("[A-Za-z0-9_-]{1,80}")
internal data class Catalog(val schemaVersion: Int, val libraryId: String, val versionId: String,
    val authors: List<Label>, val tags: List<Label>, val items: List<Item>) {
    fun check() {
        require(schemaVersion == 1 && safeId.matches(libraryId) && safeId.matches(versionId))
        val a = authors.map { it.key }.toSet()
        val t = tags.map { it.key }.toSet()
        require(a.size == authors.size && t.size == tags.size && items.distinctBy { it.id }.size == items.size)
        items.forEach { it.check(); require(it.authorKey in a && t.containsAll(it.tagKeys)) }
    }
}
internal data class Mapping(val id: String, val originals: List<String>, val files: List<Member>)
internal data class AttachmentMap(val analysisUuid: String, val awemeId: String, val file: String, val ref: Ref,
    // 仅写在加密恢复清单内。旧清单没有明文摘要，首次增量时重新归档。
    val sourceDigest: Digest? = null) {
    // 旧版即使是 JPG 也走版本内的密文路径，不能仅凭本地扩展名决定解密方式。
    val encrypted get() = !ref.path.startsWith("media/")
}
internal data class RestoreMap(val schemaVersion: Int, val libraryId: String, val versionId: String,
    val scope: Scope, val dbVersion: Int?, val database: Ref?, val mappings: List<Mapping>, val attachments: List<AttachmentMap>) {
    fun check(commit: Commit, catalog: Catalog) {
        require(schemaVersion == 1 && libraryId == commit.libraryId && versionId == commit.versionId && scope == commit.scope)
        require(database == commit.database)
        val (current, inherited) = attachments.filter { it.encrypted }.map { it.ref }
            .partition { it.path.startsWith("versions/$versionId/") }
        require(current == commit.attachments && inherited == commit.inheritedAttachments.orEmpty())
        require(attachments.filterNot { it.encrypted }.map { it.ref } == commit.diagnosticImages.orEmpty())
        require(attachments.distinctBy { it.analysisUuid to it.file }.size == attachments.size)
        val index = catalog.items.associateBy { it.id }
        require(mappings.distinctBy { it.id }.size == mappings.size)
        mappings.forEach { m ->
            require(m.files == index.getValue(m.id).files() && m.files.size == m.originals.size)
            require(m.originals.all { validSource(it) })
        }
        attachments.forEach {
            require(UUID.fromString(it.analysisUuid).toString() == it.analysisUuid)
            if (!it.encrypted) require(it.file == "images/${it.ref.sha256}.jpg")
            require(it.file.matches(Regex("(images/|diagnoses/|corrections/|conversations/[a-f0-9-]+/)?[a-zA-Z0-9_-]+\\.(jpg|json)")))
        }
    }
}
internal fun validSource(path: String) = path.matches(Regex("Download/bDouyin/(videos|images|covers)/[^/\\\\]+\\.[a-zA-Z0-9]+"))
internal data class Commit(val schemaVersion: Int, val libraryId: String, val versionId: String,
    val sequence: Long, val parentVersionId: String?, val completedAt: Long, val scope: Scope,
    val catalog: Ref, val database: Ref?, val restore: Ref?, val attachments: List<Ref>, val keyId: String?,
    val diagnosticImages: List<Ref>? = null,
    // 保持 v1 的 attachments 仅包含本版本密文。旧版密文的路径也是解密时的关联数据。
    val inheritedAttachments: List<Ref>? = null,
    val tagBase: TagBase? = null) {
    val name get() = "$sequence-$versionId.json"
    fun check() {
        require(schemaVersion == 1 && safeId.matches(libraryId) && safeId.matches(versionId))
        require(sequence in 1 until Long.MAX_VALUE && completedAt > 0)
        require(if (sequence == 1L) parentVersionId == null else safeId.matches(requireNotNull(parentVersionId)))
        val root = "versions/$versionId/"
        require(catalog.path == root + "catalog.json")
        require((database != null) == scope.database && (restore != null) == (scope.database || scope.attachments))
        val images = diagnosticImages.orEmpty()
        val inherited = inheritedAttachments.orEmpty()
        require(scope.attachments || (attachments.isEmpty() && images.isEmpty() && inherited.isEmpty()))
        inherited.forEach {
            require(it.path.matches(Regex("versions/[A-Za-z0-9_-]{1,80}/attachments/[a-f0-9-]+\\.enc")) &&
                !it.path.startsWith(root))
        }
        // 同一图片可由多个分析引用，路径和摘要必须完全一致。
        require(images.distinct().size == images.distinctBy { it.path }.size)
        images.forEach {
            require(it.path.endsWith(".jpg"))
            Member(1,"image",it.path,it.size,it.sha256).check()
        }
        if (database != null) require(database.path == root + "database.enc")
        if (restore != null) require(restore.path == root + "restore.enc" && keyId != null)
        tagBase?.check(this)
        require(attachments.all { it.path.matches(Regex(root + "attachments/[a-f0-9-]+\\.enc")) })
        val all = listOfNotNull(catalog, database, restore) + attachments + inherited
        require(all.distinctBy { it.path }.size == all.size)
        all.forEach { it.check() }
    }
}
