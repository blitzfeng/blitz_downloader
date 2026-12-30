package com.blitz.core.nas

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.*

class PersonalAccessTest {
    @Test fun gateway() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("certificate"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.blitz.core.nas.test")
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            val cert = Base64.decode(args.getString("certificate"), Base64.DEFAULT)
            setCertificateEntry("fixture", CertificateFactory.getInstance("X.509").generateCertificate(cert.inputStream()))
        }
        val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }.trustManagers.single() as X509TrustManager
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        fun builder() = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, manager)
        val home = InetSocketAddress(LOOPBACK, args.getString("home")!!.toInt())
        val networks = object : Networks {
            override fun current() = NetworkState(1, true, false)
            override fun observe(change: () -> Unit) = Unit
        }
        var mutate: ((Response) -> Response)? = null
        fun service(node: NasNode) = PersonalNas(context, NasTransport(NasVault(context), networks, node,
            Connector { _,_,_,_ -> HomePath(NasRoute.LAN, home, "隔离 HTTPS") }, builder = ::builder), builder().addInterceptor { chain ->
                val result = chain.proceed(chain.request())
                if (result.request.url.encodedPath.endsWith("/config")) mutate?.invoke(result) ?: result else result
            })
        suspend fun signIn(nas: PersonalNas, name: String) =
            nas.login("https://127.0.0.1:" + args.getString(name) + "/files/", "test", "synthetic", "", name)

        runBlocking {
            val watch = service(NasNode.WATCH)
            watch.logout()
            val saved = signIn(watch, "watch")
            assertTrue(saved.ready && saved.profile != null && !saved.backup)
            assertEquals(BuildConfig.EASYTIER_PACKAGED && "arm64-v8a" in android.os.Build.SUPPORTED_ABIS, saved.p2p)
            assertEquals(saved.device, signIn(watch, "watch").device)
            val file = File(context.noBackupFilesDir, "blitz.nas.personal.v1")
            val interrupted = android.util.AtomicFile(file)
            val unfinished = interrupted.startWrite()
            unfinished.write(byteArrayOf(1,2,3))
            interrupted.failWrite(unfinished)
            val bytes = file.readBytes()
            assertFalse(bytes.decodeToString().contains("readonly"))
            val fresh = service(NasNode.WATCH)
            assertEquals(saved.fingerprint, fresh.current()!!.fingerprint)
            assertTrue(runCatching { fresh.withBackup(saved.scope, saved.site.resolve("/dav/")!!, false) {} }.isFailure)
            fresh.withHome { id, lease ->
                fun call(request: Request, expected: Int = 200) = lease.client.newCall(request).execute().use {
                    assertEquals(expected, it.code)
                    it.body!!.bytes()
                }
                fun api(path: String) = Request.Builder().url(id.site.resolve(path)!!)
                val me = call(api("/api/me").header("Authorization","personal").build())
                assertEquals(id.accountId, JSONObject(me.decodeToString()).getJSONObject("data").getLong("id"))
                val root = "/watch-api/v1/libraries/nas/"
                fun read(path: String) = JSONObject(call(api(root + path).header("Authorization", "personal").build()).decodeToString())
                val access = read("access")
                assertEquals("personal", access.getString("spaceId"))
                assertEquals("nas", access.getString("libraryId"))
                assertTrue(access.getBoolean("canEdit"))
                val list = UUID.randomUUID().toString()
                val operation = UUID.randomUUID().toString()
                val generation = access.getString("generation")
                val payload = """{"generation":"$generation","format":1,"operationId":"$operation",
                    "playlistId":"$list","baseVersion":null,"kind":"create","name":"家庭测试$list","manual":1,
                    "arguments":[{"videoId":"02","relation":"$operation","ordinal":0},
                                 {"videoId":"01","relation":"$operation","ordinal":1}]}"""
                val post = api(root + "operations").header("Authorization", "personal")
                    .post(payload.toRequestBody("application/json".toMediaType())).build()
                repeat(2) {
                    val receipt = JSONObject(call(post).decodeToString())
                    assertEquals(operation, receipt.getString("operationId"))
                    assertEquals(1L, receipt.getLong("version"))
                }
                val snapshot = read("snapshot").getJSONArray("playlists")
                val row = (0 until snapshot.length()).map { snapshot.getJSONObject(it) }
                    .single { it.getString("playlistId") == list }
                assertEquals("家庭测试$list", row.getString("name"))
                val members = row.getJSONArray("members")
                assertEquals(listOf("02", "01"), (0 until members.length()).map { members.getJSONObject(it).getString("videoId") })
                val changes = read("changes?generation=$generation&after=${access.getLong("head")}&limit=4")
                assertEquals(1, changes.getJSONArray("changes").length())
                val lookup = api("/api/fs/get").post("""{"path":"/Media/demo.mp4"}""".toRequestBody(
                    "application/json".toMediaType())).build()
                val link = JSONObject(call(lookup).decodeToString()).getJSONObject("data").getString("raw_url")
                assertArrayEquals(byteArrayOf(4,5,6), call(api(link).header("Range","bytes=4-6").build(),206))
            }
            // 模拟错误站点、旧版本和已取消但迟到的服务端响应。
            for ((key, value) in listOf("revision" to 0, "device" to "other", "site" to "https://other.invalid:5245/",
                "network_secret" to "invalid", "box" to "invalid")) {
                mutate = { result ->
                    val json = JSONObject(result.body!!.string()).put(key, value)
                    result.newBuilder().body(json.toString().toResponseBody()).build()
                }
                assertTrue(runCatching { fresh.refresh() }.exceptionOrNull() is PersonalFailure)
                assertArrayEquals(bytes, file.readBytes())
            }
            val waiting = CompletableDeferred<Unit>()
            val release = java.util.concurrent.CountDownLatch(1)
            mutate = { result ->
                waiting.complete(Unit)
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                result
            }
            val pending = launch(Dispatchers.IO) { fresh.refresh() }
            withTimeout(10000) { waiting.await() }
            pending.cancel()
            release.countDown()
            pending.join()
            mutate = null
            assertArrayEquals(bytes, file.readBytes())
            val damaged = bytes.clone()
            damaged[damaged.lastIndex] = (damaged.last().toInt() xor 1).toByte()
            file.writeBytes(damaged)
            assertTrue(runCatching { service(NasNode.WATCH).current() }.exceptionOrNull() is PersonalFailure)
            file.writeBytes(bytes)
            val mobile = service(NasNode.DOWNLOADER)
            assertEquals(saved.scope, mobile.current()!!.scope)
            val reader = signIn(mobile, "downloader")
            assertFalse(reader.owner)
            assertFalse(reader.backup)
            assertTrue(runCatching { mobile.devices(reader) }.isFailure)
            val owner = mobile.login("https://127.0.0.1:" + args.getString("downloader") + "/files/",
                "writer", "synthetic", "", "owner")
            assertEquals(reader.device, owner.device)
            assertEquals(reader.address, owner.address)
            assertNotEquals(reader.scope, owner.scope)
            assertTrue(owner.owner && !owner.backup)
            assertNull(owner.playbackToken)
            val list = mobile.devices(owner)
            val local = list.devices.single { it.self }
            assertTrue(list.fresh && local.actions() == listOf(DeviceAction.Grant))
            assertEquals(listOf(DeviceAction.Revoke), list.devices.single { !it.self }.actions())
            val grant = DeviceChange(local, DeviceAction.Grant)
            assertTrue(mobile.devices(owner, grant).devices.single { it.self }.backup)
            delay(600)
            val backup = mobile.refresh()
            assertNotEquals(saved.device, backup.device)
            assertEquals(backup.scope, service(NasNode.DOWNLOADER).current()!!.scope)
            assertTrue(backup.backup)
            val root = backup.site.resolve("/dav/")!!
            assertTrue(runCatching { mobile.withBackup(saved.scope, root, true) {} }.isFailure)
            mobile.withBackup(backup.scope, root, true) { lease ->
                val put = Request.Builder().url(root.resolve("v1/fixture")!!)
                    .put("synthetic".toRequestBody()).header("If-None-Match","*").build()
                lease.client.newCall(put).execute().use { assertEquals(201, it.code) }
                mobile.logout()
                assertTrue(runCatching { lease.guard() }.isFailure)
            }
            assertFalse(file.exists())
            assertNull(mobile.current())
        }
    }
}
