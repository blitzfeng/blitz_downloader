package com.blitz.core.nas

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class PersonalNas internal constructor(
    context: Context,
    private val transport: NasTransport = NasTransport.get(context),
    builder: OkHttpClient.Builder = OkHttpClient.Builder(),
) {
    companion object {
        @Volatile private var instance: PersonalNas? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: PersonalNas(context.applicationContext).also { instance = it }
        }
    }

    private val vault = NasVault(context, "blitz.nas.personal.v1")
    private val http = builder.followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    private val gate = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var active: PersonalAccess? = null

    private fun attach(identity: PersonalIdentity): PersonalAccess {
        val access = PersonalAccess(identity, http) { active?.identity === identity }
        active = access
        return access
    }

    private fun load(): PersonalAccess? = active ?: accountRequest {
        val raw = vault.read() ?: return@accountRequest null
        val record = JSONObject(raw.decodeToString())
        val keys = InstallationKeys(personalSite(record.getString("vps")), false)
        attach(PersonalIdentity(record, keys))
    }

    suspend fun current(): PersonalIdentity? = withContext(Dispatchers.IO) {
        gate.withLock { load()?.identity }
    }

    private fun disconnect() {
        val old = active
        active = null
        transport.disconnect()
        if (old != null) cleanup.launch { old.endSession() }
    }

    private suspend fun store(identity: PersonalIdentity): PersonalIdentity {
        currentCoroutineContext().ensureActive()
        accountRequest { vault.write(identity.record.toString().toByteArray()) }
        disconnect()
        attach(identity)
        return identity
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        gate.withLock {
            disconnect()
            accountRequest { vault.clear() }
        }
    }

    suspend fun login(vps: String, username: String, password: String, otp: String, name: String,
                      progress: (String) -> Unit = {}) =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val url = try { personalSite(vps) } catch (_: Exception) {
                    throw PersonalFailure("请输入 HTTPS 站点地址，可含代理前缀，不含账号、查询参数或片段。")
                }
                progress("正在验证 VPS 个人账号…")
                val keys = accountRequest { InstallationKeys(url, true) }
                val app = if (transport.node == NasNode.WATCH) "watch" else "downloader"
                val fields = JSONObject().put("username", username).put("password", password)
                    .put("appOwner", true).put("app", app).put("name", name).put("pub", keys.pub).put("box", keys.box)
                if (otp.isNotBlank()) fields.put("otp_code", otp)
                val login = keys.post(http, url.control("login"), fields)
                ensureActive()
                val token = login.getString("vpsToken").also { require(it.isNotBlank() && it.length <= 4096) }
                progress("已登录，正在登记本机…")
                val operation = JSONObject().put("grant", login.getString("grant")).put("operation", nonce())
                fun register() = keys.post(http, url.control("devices/register"), operation, token)
                val device = try { register() } catch (e: PersonalFailure) {
                    if (!e.retryable) throw e
                    delay(500)
                    register()
                }
                progress("已登记，正在等待家庭端确认授权…")
                val old = load()?.identity
                val revision = old?.takeIf { it.vps == url && it.device == device.getString("device") }?.revision ?: 0
                val record = JSONObject().put("vps", url.toString()).put("vpsToken", token)
                    .put("accountId", login.getLong("accountId")).put("site", login.getString("site"))
                    .put("owner", login.optBoolean("owner", false))
                    .put("homeId", login.getString("homeId")).put("fingerprint", keys.fingerprint)
                    .put("device", device.getString("device")).put("address", device.getInt("address"))
                    .put("revision", revision).put("state", "pending")
                var candidate = accountRequest { PersonalIdentity(record, keys) }
                for (attempt in 0..3) {
                    if (attempt > 0) delay(2200)
                    ensureActive()
                    candidate = candidate.fetch(http).first
                    if (candidate.ready) break
                }
                // 同一安装已完成账号迁移，旧账号已失效。家庭端离线时保留可刷新的新身份。
                if (!candidate.ready && old != null && (old.vps != url || old.device != candidate.device))
                    throw PersonalFailure("新授权尚未就绪，已保留原账号，请稍后重试。", true)
                store(candidate)
            }
        }

    private suspend fun update(access: PersonalAccess): PersonalAccess {
        val identity = access.identity.fetch(http).first
        store(identity)
        return checkNotNull(active)
    }

    suspend fun refresh(): PersonalIdentity = withContext(Dispatchers.IO) {
        gate.withLock { update(load() ?: throw PersonalFailure("请先登录个人账号。")).identity }
    }

    internal suspend fun devices(
        account: PersonalIdentity, change: DeviceChange? = null,
    ): DeviceList = withContext(Dispatchers.IO) {
        gate.withLock {
            val id = load()?.identity
            if (id == null || !id.owner || id.device != account.device || id.vpsToken != account.vpsToken)
                throw PersonalFailure("请先重新登录家庭所有者账号。")
            val data = JSONObject().put("actor", id.device).put("homeId", id.homeId)
                .put("action", change?.action?.wire ?: "list")
            if (change != null) {
                data.put("device", change.device.id).put("revision", change.device.revision)
                    .put("operation", change.operation)
            }
            val response = id.keys.post(http, id.vps.control("devices/manage"), data, id.vpsToken)
            ensureActive()
            accountRequest { DeviceList.parse(response, id.device) }
        }
    }

    private suspend fun access() = withContext(Dispatchers.IO) {
        gate.withLock {
            val saved = load() ?: throw PersonalFailure("请先登录个人账号。")
            val id = saved.identity
            val selected = if (!id.ready || id.until in 1..(seconds() + 240)) update(saved) else saved
            if (!selected.identity.ready) throw PersonalFailure("家庭授权尚未就绪，请稍后重试。", true)
            selected
        }
    }

    suspend fun <T> withHome(block: suspend (PersonalIdentity, NasLease) -> T): T {
        val selected = access()
        return transport.borrow(selected.identity.site, NasUse.OPENLIST, false, selected) {
            block(selected.identity, it)
        }
    }

    suspend fun <T> withBackup(scope: String, root: HttpUrl, wifiOnly: Boolean, block: suspend (NasLease) -> T): T {
        val selected = access()
        val id = selected.identity
        if (scope != id.scope || root != id.site.resolve("/dav/") || !id.backup)
            throw PersonalFailure("家庭备份未获授权或目标已变更，请核对账号与授权。")
        return transport.borrow(root, NasUse.WEBDAV, wifiOnly, selected, block)
    }
}
