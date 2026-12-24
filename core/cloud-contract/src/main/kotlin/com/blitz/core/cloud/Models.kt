package com.blitz.core.cloud

const val MAX_FILE_BYTES = 2_147_483_648L
const val MAX_CATALOG_BYTES = 16_777_216L
val safeId = Regex("[A-Za-z0-9_-]{1,80}")

private val sha256Pattern = Regex("[a-f0-9]{64}")
private val videoSuffix = Regex("""(-[a-f0-9-]+)?\.mp4""")
private val imageSuffix = Regex("""(-[a-f0-9-]+)?\.(jpg|jpeg|png|webp|heic|heif|avif|gif)""")

data class Digest(val size: Long, val sha256: String)

data class Ref(val path: String, val size: Long, val sha256: String) {
    val digest get() = Digest(size, sha256)

    fun check() {
        require(size in 1..MAX_FILE_BYTES && sha256Pattern.matches(sha256))
    }
}

data class Member(val ordinal: Int, val role: String, val path: String, val size: Long, val sha256: String) {
    val ref get() = Ref(path, size, sha256)

    fun check() {
        ref.check()
        require(ordinal > 0)
        val suffix = when (role) {
            "video", "live" -> videoSuffix
            "image", "cover" -> imageSuffix
            else -> throw IllegalArgumentException("媒体角色无效")
        }
        val prefix = "media/" + sha256.take(2) + "/" + sha256
        require(path.startsWith(prefix) && suffix.matches(path.substring(prefix.length)))
    }
}

data class Label(val key: String, val name: String)

data class Item(
    val id: String, val authorKey: String, val tagKeys: List<String>, val type: String,
    val title: String, val downloadedAtMs: Long?, val publishedAtSec: Long?, val diggCount: Long?,
    val liked: Boolean, val collected: Boolean, val cloudOnly: Boolean, val cover: Member?,
    val members: List<Member>, val summary: String?
) {
    fun files() = members + listOfNotNull(cover)

    fun check() {
        require(id.isNotBlank() && members.isNotEmpty())
        require(downloadedAtMs == null || downloadedAtMs >= 0)
        require(publishedAtSec == null || publishedAtSec >= 0)
        require(diggCount == null || diggCount >= 0)
        if (cover != null) {
            require(cover.role == "cover")
            cover.check()
        }
        members.forEach(Member::check)
        if (type == "video") {
            require(members.size == 1 && members[0].role == "video" && members[0].ordinal == 1)
        } else {
            require(type == "image")
            var ordinal = 0
            for ((index, member) in members.withIndex()) {
                if (member.role == "image") ordinal++
                else require(member.role == "live" && index > 0 && members[index - 1].role == "image")
                require(member.ordinal == ordinal)
            }
        }
    }
}

data class Catalog(
    val schemaVersion: Int, val libraryId: String, val versionId: String,
    val authors: List<Label>, val tags: List<Label>, val items: List<Item>
) {
    fun check() {
        require(schemaVersion == 1 && safeId.matches(libraryId) && safeId.matches(versionId))
        val authorKeys = authors.mapTo(HashSet()) { it.key }
        val tagKeys = tags.mapTo(HashSet()) { it.key }
        require(authorKeys.size == authors.size && tagKeys.size == tags.size)
        require("" !in authorKeys && "" !in tagKeys)
        val ids = HashSet<String>()
        for (item in items) {
            require(ids.add(item.id) && item.authorKey in authorKeys && tagKeys.containsAll(item.tagKeys))
            item.check()
        }
    }
}
