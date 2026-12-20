package com.blitz.downloader.cloud

import android.content.SharedPreferences

internal data class Checkpoint(val ref: Ref, val strongTag: String?, val verified: Boolean = true)

// 媒体按内容跨版本复用。密文绑定版本和路径，只能在相同快照的未完成版本内复用。
internal class TransferJournal(private val prefs: SharedPreferences, private val edit: (SharedPreferences.Editor) -> Unit) {
    private fun read(slot: String) = prefs.getString(slot,null)?.let { json.fromJson(it,Checkpoint::class.java) }

    fun media(m: Member): Checkpoint? {
        val saved = read(m.path) ?: prefs.getString("verified:" + m.sha256,null)?.let {
            // 旧版已回读过，但未保存强 ETag，首次继续仍需回读。
            Checkpoint(json.fromJson(it,Ref::class.java),null)
        }
        return saved?.takeIf { it.verified && it.ref.digest == m.ref.digest &&
            it.ref.path.substringAfterLast('.') == m.path.substringAfterLast('.') }
    }

    fun save(slot: String, value: Checkpoint) {
        val encoded = json.toJson(value)
        if (prefs.getString(slot,null) == encoded) return
        val editor = prefs.edit().putString(slot,encoded)
        if (slot.startsWith("media/")) editor.remove("verified:" + value.ref.sha256)
        edit(editor)
    }

    fun begin(fingerprint: String, plan: Plan, parent: String?): String {
        val version = prefs.getString("version",null)
        if (version != null && version != parent && prefs.getString("pending",null) == fingerprint)
            return version
        val next = plan.catalog.versionId
        edit(clearPrivate().putString("pending",fingerprint).putString("version",next))
        return next
    }

    fun privateFile(name: String) = read("private:$name")
    fun savePrivate(name: String, value: Checkpoint) = save("private:$name",value)

    fun clearPrivate(): SharedPreferences.Editor {
        val editor = prefs.edit().remove("pending")
        prefs.all.keys.filter { it.startsWith("private:") }.forEach { editor.remove(it) }
        return editor
    }

    // 合并复核发现云端对象变化。保留进度，下一次按正常路径复查并补传。
    fun retryChecks(): Nothing {
        edit(prefs.edit().remove("private:catalog"))
        throw java.io.IOException("云端文件已变化，需重新核对")
    }

    fun conflict(): Nothing {
        // 固定路径已被其他内容占用，下一次用新版本，保留冲突对象。
        edit(clearPrivate())
        throw java.io.IOException("未完成版本存在文件冲突")
    }
}
