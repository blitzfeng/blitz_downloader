package com.blitz.core.nas

import okio.buffer
import okio.source
import java.io.InputStream
import java.util.concurrent.CancellationException

internal sealed interface NasProfileImport {
    class Success(val profile: EasyTierProfile) : NasProfileImport

    enum class Error(val hint: String) : NasProfileImport {
        NO_FILE("未收到单个配置文件，请重选或使用兼容选择"),
        NO_PICKER("系统未提供此选择方式，请换另一种方式"),
        PERMISSION("系统拒绝读取。请用其他文件管理器选择，或复制 TOML 全文后粘贴"),
        READ("无法读取文件，请换用其他文件管理器或粘贴 TOML 全文"),
        NO_TEXT("没有读到配置文字。请用文本编辑器打开 TOML，全选并复制内容"),
        CLIPBOARD("系统拒绝读取剪贴板，请检查本应用的剪贴板权限"),
        EMPTY("文件为空，请重新下载 TOML 文件"),
        LARGE("文件超过 64 KiB，请选择 TOML 配置文件"),
        WEB("选到的是网页，请登录网盘后重新下载 TOML 文件"),
        INVALID("文件不符合家庭 EasyTier 模板，请选择原始 TOML 文件"),
        INTERRUPTED("上次导入未保存，请重新选择文件")
    }
}

internal fun readNasText(text: CharSequence?): NasProfileImport {
    if (text.isNullOrBlank()) return NasProfileImport.Error.NO_TEXT
    if (text.length > 65536) return NasProfileImport.Error.LARGE
    return readNasProfile { text.toString().byteInputStream() }
}

// 只反馈错误类型，文件路径、内容和异常消息都可能含有私密信息。
internal fun readNasProfile(open: () -> InputStream?): NasProfileImport {
    val text = try {
        val input = open() ?: return NasProfileImport.Error.READ
        input.source().buffer().use {
            if (it.request(65537)) return NasProfileImport.Error.LARGE
            it.readUtf8().removePrefix("\uFEFF").trim()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        return NasProfileImport.Error.PERMISSION
    } catch (_: Exception) {
        return NasProfileImport.Error.READ
    }
    if (text.isEmpty()) return NasProfileImport.Error.EMPTY
    if (text.startsWith('<')) return NasProfileImport.Error.WEB
    return try {
        NasProfileImport.Success(EasyTierProfile.parse(text))
    } catch (_: IllegalArgumentException) {
        NasProfileImport.Error.INVALID
    } catch (_: NoSuchElementException) {
        NasProfileImport.Error.INVALID
    }
}
