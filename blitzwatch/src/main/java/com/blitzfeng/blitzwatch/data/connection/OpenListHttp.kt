package com.blitzfeng.blitzwatch.data.connection

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resumeWithException

internal fun openListClient() = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    // 503 携带 Retry-After: 0 时 OkHttp 仍可能自行重发，统一交由上层决定。
    .addNetworkInterceptor { chain ->
        val result = chain.proceed(chain.request())
        if (result.code == 503) result.newBuilder().removeHeader("Retry-After").build() else result
    }
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

/** 在 OkHttp 工作线程消费并关闭响应，取消覆盖等待响应头和读取文件的整个过程。 */
internal suspend fun OkHttpClient.read(
    request: Request,
    limit: Long,
    file: Boolean = false,
    login: Boolean = false,
): ByteArray = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(ConnectionFailure(if (e is SSLException) Problem.CERTIFICATE else Problem.NETWORK))
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use {
                    when (it.code) {
                        200 -> Unit
                        in 300..399 -> fail(Problem.REDIRECT)
                        401, 403 -> fail(when {
                            file -> Problem.SIGN_EXPIRED
                            login -> Problem.LOGIN
                            it.code == 401 -> Problem.EXPIRED
                            else -> Problem.DENIED
                        })
                        404 -> fail(Problem.MISSING)
                        else -> fail(Problem.NETWORK)
                    }
                    val body = it.body ?: fail(Problem.RESPONSE)
                    val oversized = if (file) Problem.DAMAGED else Problem.RESPONSE
                    if (body.contentLength() > limit) fail(oversized)
                    val input = body.source()
                    val buffer = Buffer()
                    while (buffer.size <= limit) {
                        if (!continuation.isActive) return
                        val count = input.read(buffer, minOf(8192L, limit + 1 - buffer.size))
                        if (count == -1L) return@use Result.success(buffer.readByteArray())
                    }
                    fail(oversized)
                }
            } catch (e: ConnectionFailure) {
                Result.failure(e)
            } catch (_: Exception) {
                Result.failure(ConnectionFailure(Problem.NETWORK))
            }
            continuation.resumeWith(result)
        }
    })
}
