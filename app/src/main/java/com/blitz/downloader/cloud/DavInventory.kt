package com.blitz.downloader.cloud

import okhttp3.HttpUrl
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

internal data class DavChild(val name: String, val directory: Boolean, val size: Long?, val modified: Long?)

// 只接受 Depth 1 的同源直接子项。未知属性不能用零或当前时间补齐。
internal fun parseInventory(parent: HttpUrl, xml: String, requireCollection: Boolean = false): List<DavChild> {
    require("<!" !in xml)
    val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    require(doc.namespaceURI == "DAV:" && doc.localName == "multistatus")
    fun Element.children(name: String): List<Element> {
        val nodes = childNodes
        return (0 until nodes.length).mapNotNull { i -> (nodes.item(i) as? Element)?.takeIf {
            it.namespaceURI == "DAV:" && it.localName == name
        } }
    }
    val time = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'",Locale.US).apply {
        timeZone = TimeZone.getTimeZone("GMT")
        isLenient = false
    }
    val root = parent.encodedPath.trimEnd('/') + "/"
    var parentCollection = false
    val children = doc.children("response").mapNotNull { entry ->
        val raw = entry.children("href").single().textContent.trim()
        require(raw.isNotEmpty() && '%' !in raw && '\\' !in raw && "/../" !in raw && "/./" !in raw)
        val url = requireNotNull(parent.resolve(raw))
        require(url.newBuilder().encodedPath(parent.encodedPath).build() == parent)
        val path = url.encodedPath.trimEnd('/')
        val self = path == root.dropLast(1)
        if (self && !requireCollection) return@mapNotNull null
        val props = entry.children("propstat").filter {
            it.children("status").single().textContent.trim().split(Regex("\\s+")).getOrNull(1) == "200"
        }.map { it.children("prop").single() }
        fun property(key: String) = props.flatMap { it.children(key) }.singleOrNull()
        val directory = requireNotNull(property("resourcetype")).children("collection").isNotEmpty()
        if (self) {
            require(!parentCollection && directory)
            parentCollection = true
            return@mapNotNull null
        }
        require(path.startsWith(root))
        val name = path.removePrefix(root)
        require(name.isNotBlank() && '/' !in name)
        val size = property("getcontentlength")?.textContent?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        val modified = property("getlastmodified")?.textContent?.trim()?.let {
            runCatching { time.parse(it)?.takeIf { date -> time.format(date) == it }?.time }.getOrNull()
        }
        DavChild(name,directory,size,modified)
    }
    ensure(!requireCollection || parentCollection, "无法确认家庭备份目录，请核对账号类型、目录授权和磁盘挂载")
    require(children.distinctBy { it.name }.size == children.size)
    return children
}
