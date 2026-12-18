package com.blitz.downloader.data

import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.source

internal enum class FileUse(val purpose: String, val mime: String, val filename: String) {
    REFERENCE("vision", "image/jpeg", "reference.jpg"),
    VIDEO("user_data", "video/mp4", "sample.mp4"), // 兼容旧限时文件记录
    THRESHOLD("user_data", "video/mp4", "threshold.mp4"),
    COMPARISON("user_data", "video/mp4", "comparison.mp4")
}

internal class OpenAiMedia private constructor(
    val use: FileUse, val hash: String, val body: RequestBody,
) {
    companion object {
        fun jpeg(bytes: ByteArray) = OpenAiMedia(FileUse.REFERENCE, bytes.digest(),
            bytes.toRequestBody(FileUse.REFERENCE.mime.toMediaType()))

        fun mp4(source: File, use: FileUse = FileUse.VIDEO): OpenAiMedia {
            require(use != FileUse.REFERENCE)
            val hash = okio.HashingSink.sha256(okio.blackholeSink())
            source.source().use { input ->
                val buffer = okio.Buffer()
                while (true) {
                    val n = input.read(buffer, 65536)
                    if (n < 0) break
                    hash.write(buffer, n)
                }
            }
            return OpenAiMedia(use, hash.hash.hex(), source.asRequestBody(use.mime.toMediaType()))
        }
    }
}

internal data class RemoteFile(val id: String, val expires: Long?)

internal interface FileTransport {
    fun upload(key: String, media: OpenAiMedia, seconds: Int?): RemoteFile
    fun lookup(key: String, id: String): RemoteFile?
    fun delete(key: String, id: String)
}

/** 文件请求不记录原始报文。重定向、自动网络重试均关闭。 */
internal class OpenAiFiles(private val client: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false).retryOnConnectionFailure(false).callTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(90, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()) : FileTransport {
    private fun execute(key: String, id: String = "", body: RequestBody? = null, delete: Boolean = false): RemoteFile? {
        require(id.isEmpty() || id.matches(Regex("file-[A-Za-z0-9_-]+")))
        val request = Request.Builder().url("https://api.openai.com/v1/files" + if (id.isEmpty()) "" else "/$id")
            .header("Authorization", "Bearer $key").apply {
                if (body != null) post(body)
                if (delete) delete()
            }.build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404 && id.isNotEmpty()) return null
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val value = JsonParser.parseString(response.body!!.string()).asJsonObject
            val returned = value.get("id").asString
            check(id.isEmpty() || id == returned)
            if (delete) {
                check(value.get("deleted").asBoolean)
                return null
            }
            check(returned.matches(Regex("file-[A-Za-z0-9_-]+")))
            return RemoteFile(returned, value.get("expires_at")?.takeUnless { it.isJsonNull }?.asLong)
        }
    }

    override fun upload(key: String, media: OpenAiMedia, seconds: Int?): RemoteFile {
        require(if (seconds == null) media.use in setOf(FileUse.REFERENCE, FileUse.THRESHOLD) else media.use != FileUse.THRESHOLD)
        require(seconds == null || seconds in 3600..2592000)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("purpose", media.use.purpose)
            .apply {
                if (seconds != null) {
                    addFormDataPart("expires_after[anchor]", "created_at")
                    addFormDataPart("expires_after[seconds]", seconds.toString())
                }
            }
            .addFormDataPart("file", media.use.filename, media.body).build()
        return checkNotNull(execute(key, body = body))
    }

    override fun lookup(key: String, id: String) = execute(key, id)
    override fun delete(key: String, id: String) { execute(key, id, delete = true) }
}
