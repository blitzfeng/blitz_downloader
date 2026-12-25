package com.blitzfeng.blitzwatch.data.connection

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URI

internal enum class Problem {
    ADDRESS, LOGIN, ACCOUNT, EXPIRED, DENIED, MISSING, NETWORK, CERTIFICATE, REDIRECT,
    RESPONSE, PAGING, SIGNATURE, SIGN_EXPIRED, EMPTY, DAMAGED, STORAGE, UNLOCK, REVISION, DATABASE,
}

internal class ConnectionFailure(val problem: Problem) : Exception(problem.name)
internal fun fail(problem: Problem): Nothing = throw ConnectionFailure(problem)

// 必须在 HttpUrl 消去点段、转换反斜线和规范化转义之前检查。
private fun checkedUri(raw: String): URI {
    val uri = URI(raw)
    require(!uri.isOpaque && uri.rawFragment == null && !raw.startsWith("//"))
    if (uri.isAbsolute) {
        require(uri.scheme.equals("https", true) && !uri.rawAuthority.isNullOrEmpty())
        require(uri.rawAuthority.none { it == '@' || it == '%' } && !uri.rawAuthority.endsWith(':'))
    } else require(uri.rawAuthority == null)
    require(!uri.rawPath.contains("//") && !encodedSlash.containsMatchIn(uri.rawPath))
    for (part in uri.path.split('/')) {
        require(part != "." && part != "..")
        require(part.none { it.isISOControl() || it in "\\%?#;\uFFFD" })
    }
    return uri
}

private val encodedSlash = Regex("%2f", RegexOption.IGNORE_CASE)

internal fun parseSite(raw: String): HttpUrl = try {
    val uri = checkedUri(raw)
    require(uri.isAbsolute && uri.rawQuery == null)
    val url = raw.toHttpUrl()
    // 统一末尾斜线及路径编码，保留大小写和自定义端口。
    url.newBuilder().encodedPath("/").apply {
        uri.path.split('/').filter(String::isNotEmpty).forEach { addPathSegment(it) }
        if (uri.path.isNotBlank() && uri.path != "/") addPathSegment("")
    }.build()
} catch (_: Exception) {
    fail(Problem.ADDRESS)
}

internal fun HttpUrl.signedFile(raw: String, target: String): HttpUrl = try {
    checkedUri(raw)
    val url = requireNotNull(resolve(raw))
    require(url.isHttps && url.host == host && url.port == port)
    val prefix = pathSegments.dropLast(1)
    val parts = url.pathSegments
    val suffix = target.removePrefix("/").split('/')
    require(parts.size >= prefix.size + 1 + suffix.size)
    require(parts.take(prefix.size) == prefix && parts[prefix.size] in setOf("p", "d"))
    require(parts.takeLast(suffix.size) == suffix)
    require(!url.queryParameterValues("sign").singleOrNull().isNullOrBlank())
    url
} catch (_: Exception) {
    fail(Problem.SIGNATURE)
}
