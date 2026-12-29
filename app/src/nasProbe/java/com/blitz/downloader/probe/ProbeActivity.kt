package com.blitz.downloader.probe

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.lifecycleScope
import com.blitz.downloader.config.*
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class ProbeActivity : ComponentActivity() {
    private var task: Job? = null
    private var probe: Probe? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { BlitzTheme { Screen() } }
    }

    private fun stop() {
        task?.cancel()
        probe?.cancelReads()
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    @Composable
    private fun Screen() {
        var profile by remember { mutableStateOf<Profile?>(null) }
        var site by remember { mutableStateOf("") }
        var login by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var folder by remember { mutableStateOf("Collections") }
        var service by remember { mutableStateOf(AiService.OPENAI) }
        var key by remember { mutableStateOf("") }
        var model by remember { mutableStateOf(AiConnectionConfig.DEFAULT_OPENAI_MODEL) }
        var dualStack by remember { mutableStateOf(true) }
        var compact by remember { mutableStateOf(true) }
        var selectCell by remember { mutableStateOf(false) }
        var video by remember { mutableStateOf(false) }
        var speed by remember { mutableStateOf(SpeedPlan()) }
        val curves = remember { mutableStateMapOf<String,List<RatePoint>>() }
        var active by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        val results = remember { mutableStateMapOf<String,String>() }
        val scroll = rememberScrollState()
        val clipboard = LocalClipboardManager.current
        val vault = remember { ProbeVault(applicationContext) }
        var loading by remember { mutableStateOf(true) }
        var rememberConfig by remember { mutableStateOf(true) }
        var storage by remember { mutableStateOf("") }

        fun capture() = ProbeSettings(profile,site,login,password,folder,service,key,model,compact,selectCell,video,dualStack,speed)
        fun restore(value: ProbeSettings) {
            profile = value.profile
            site = value.site
            login = value.login
            password = value.password
            folder = value.folder
            service = value.service
            key = value.key
            model = value.model
            speed = value.speed
            dualStack = value.dualStack
            compact = value.compact
            selectCell = value.selectCell
            video = value.video
        }

        LaunchedEffect(Unit) {
            val loaded = withContext(Dispatchers.IO) { runCatching { vault.load() } }
            loaded.getOrNull()?.let {
                restore(it)
                storage = "已恢复本机配置"
            }
            if (loaded.isFailure) {
                rememberConfig = false
                storage = "读取失败，请清除本机配置后重新填写"
            }
            loading = false
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return
        }

        suspend fun save(value: ProbeSettings) {
            val saved = withContext(Dispatchers.IO) { runCatching { vault.save(value) }.isSuccess }
            storage = if (saved) "已加密保存到本机" else "保存失败，本次输入仅在当前页面有效"
            if (!saved) Toast.makeText(this@ProbeActivity,storage,Toast.LENGTH_LONG).show()
        }

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                busy = true
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use { reader ->
                                val text = StringBuilder()
                                while (text.length <= 16384) {
                                    val c = reader.read()
                                    if (c < 0) break
                                    text.append(c.toChar())
                                }
                                require(text.length <= 16384)
                                Profile.parse(text.toString())
                            }
                        }
                    }
                    busy = false
                    result.getOrNull()?.let { profile = it }
                    error = if (result.isFailure) "请导入原始 home-mobile-quic.toml" else ""
                    Toast.makeText(this@ProbeActivity,error.ifBlank { "已读取组网配置" },Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun runTest(mode: Mode) {
            if (busy) return
            val url = ("https://" + site.trim().removePrefix("https://")).toHttpUrlOrNull()
            val ai = AiConnectionConfig(service,key.trim(),model.trim())
            error = when {
                mode != Mode.AI && profile == null -> "请先选择下载目录里的 TOML 文件"
                mode != Mode.AI && (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                    url.port !in setOf(443,5245) || url.encodedPath.trim('/') !in setOf("","dav") ||
                    url.query != null || url.fragment != null || !url.host.contains('.')) -> "请填写家庭 NAS 的 HTTPS 域名"
                mode != Mode.AI && (login.isBlank() || password.isBlank()) -> "请填写 NAS 只读账号和密码"
                mode != Mode.NAS && key.isBlank() -> "请填写当前服务的 API Key"
                mode != Mode.NAS && !video -> ai.validationError.orEmpty()
                else -> ""
            }
            if (error.isNotEmpty()) {
                Toast.makeText(this,error,Toast.LENGTH_LONG).show()
                return
            }
            results.clear()
            curves.clear()
            active = ""
            results["结果"] = "验证中，请保持此页面打开"
            busy = true
            val worker = Probe(applicationContext,Inputs(profile,url?.host.orEmpty(),login.trim(),
                password,folder.trim(),ai,video,selectCell,compact,dualStack,speed),
                chart = { label,points -> runOnUiThread { active=label; curves[label]=points } }) { label,value ->
                runOnUiThread { results[label] = value }
            }
            probe = worker
            if (mode != Mode.NAS) results["AI"] = if (mode == Mode.BOTH) "等待 NAS 预检，通过后才发起分析" else "正在分析"
            val snapshot = if (rememberConfig) capture() else null
            task = lifecycleScope.launch {
                try {
                    snapshot?.let { save(it) }
                    withContext(Dispatchers.IO) { worker.run(mode) }
                } catch (e: CancellationException) {
                    results["结果"] = "已停止，未验收"
                } catch (e: Throwable) {
                    results["结果"] = safeError(e)
                } finally {
                    busy = false
                    probe = null
                    if (!isDestroyed) Toast.makeText(this@ProbeActivity,results["结果"],Toast.LENGTH_LONG).show()
                }
            }
        }

        Scaffold { insets ->
            Column(Modifier.fillMaxSize().padding(insets).imePadding().verticalScroll(scroll)
                .padding(BlitzSpacing.content),verticalArrangement=Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                Text("家庭 NAS · 性能验证 1.6",style=MaterialTheme.typography.headlineSmall)
                Text("关闭 Wi-Fi 和独立 EasyTier，开启 VPN，将「Blitz 组网验证」纳入代理。NAS 测试只读。",style=MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(rememberConfig,{ rememberConfig=it },enabled=!busy)
                    Text("开始测试时加密记住本页配置")
                }
                Text("含组网信息、NAS 密码和当前 AI 密钥。取消勾选仅暂停保存。",style=MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement=Arrangement.spacedBy(BlitzSpacing.inline)) {
                    OutlinedButton({
                        val value = capture()
                        loading = true
                        lifecycleScope.launch {
                            save(value)
                            loading = false
                        }
                    },Modifier.weight(1f),enabled=!busy) { Text("立即保存") }
                    TextButton({
                        loading = true
                        lifecycleScope.launch {
                            val ok = withContext(Dispatchers.IO) { runCatching { vault.clear() }.isSuccess }
                            restore(ProbeSettings())
                            rememberConfig = false
                            curves.clear()
                            results.clear()
                            error = ""
                            storage = if (ok) "本机配置已清除" else "清除失败，请在系统设置中清除应用数据"
                            loading = false
                        }
                    },Modifier.weight(1f),enabled=!busy) { Text("清除本机配置") }
                }
                if (storage.isNotEmpty()) Text(storage,style=MaterialTheme.typography.bodySmall)
                Text("1   家庭通道",style=MaterialTheme.typography.titleMedium)
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(selectCell,{ selectCell=it },enabled=!busy)
                    Text("仅为组网指定移动网络")
                }
                Text(if (selectCell) "系统可能拒绝单独选网。失败后请取消勾选。" else
                    "跟随系统分流 · 不申请切换网络。实际出口由 VPN 规则决定。",style=MaterialTheme.typography.bodySmall)
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(dualStack,{ dualStack=it },enabled=!busy)
                    Text("允许 IPv6 直连（保留 IPv4）")
                }
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(compact,{ compact=it },enabled=!busy)
                    Text("精简 UDP STUN（实验，失败可取消勾选）")
                }
                OutlinedButton({ picker.launch(arrayOf("*/*")) },Modifier.fillMaxWidth(),enabled=!busy) {
                    Text(if (profile == null) "选择 home-mobile-quic.toml" else "已导入 · 独立节点 .8 · 重新选择")
                }
                Field("NAS 域名或 HTTPS 地址 · 端口 5245",site,busy) { site=it }
                Field("只读账号",login,busy) { login=it }
                Field("NAS 密码",password,busy,true) { password=it }
                Field("含 MP4 的相对目录",folder,busy) { folder=it }
                Text("2   测速设置",style=MaterialTheme.typography.titleMedium)
                SpeedControls(speed,busy) { speed=it }
                Text("3   视频分析",style=MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(BlitzSpacing.inline)) {
                    AiService.entries.forEach { s ->
                        FilterChip(s==service,{
                            if (s!=service) {
                                service=s
                                key=""
                                video=false
                                model=AiConnectionConfig(s,"").model
                            }
                        },{ Text(if (s==AiService.GEMINI) "Gemini" else s.displayName) },enabled=!busy)
                    }
                }
                Field("API Key",key,busy,true) { key=it }
                if (service==AiService.OPENAI) {
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(video,{ video=it },enabled=!busy)
                        Text("完整短片测试 · 上传后请求删除")
                    }
                }
                if (!video) Field("模型 ID",model,busy) { model=it }
                else Text("使用项目视频模型 "+com.blitz.downloader.llm.providers.ThresholdVideoProtocol.MODEL)
                Text("AI 仅发送应用内的合成短片或两张抽帧，可能计费。直连等待预算 210 秒。",style=MaterialTheme.typography.bodySmall)
                if (error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
                if (busy) SpeedChart(active,curves[active].orEmpty())
                if (!busy) {
                    Row(horizontalArrangement=Arrangement.spacedBy(BlitzSpacing.inline)) {
                        OutlinedButton({ runTest(Mode.NAS) },Modifier.weight(1f)) { Text("只测 NAS") }
                        OutlinedButton({ runTest(Mode.AI) },Modifier.weight(1f)) { Text("只测 AI") }
                    }
                    Button({ runTest(Mode.BOTH) },Modifier.fillMaxWidth()) { Text("同时验证 AI 与家庭 NAS") }
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedButton({ stop() },Modifier.fillMaxWidth()) { Text("停止验证") }
                }
                if (results.isNotEmpty()) {
                    val summary = listOf("模式","网络","移动网","组网","阶段","链路","连接","NAS","传输","方案","开始","进度","1 路","复用","2 路","4 路","8 路","AI","文件清理","重叠","结果").mapNotNull { label ->
                        results[label]?.let { "$label · $it" }
                    }.joinToString("\n")
                    Card(Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.large) {
                        Column(Modifier.padding(BlitzSpacing.content),verticalArrangement=Arrangement.spacedBy(BlitzSpacing.inline)) {
                            Text("本轮结果",style=MaterialTheme.typography.titleMedium)
                            SelectionContainer { Text(summary) }
                            TextButton({
                                clipboard.setText(AnnotatedString(summary))
                                Toast.makeText(this@ProbeActivity,"已复制脱敏结果",Toast.LENGTH_SHORT).show()
                            }) { Text("复制脱敏结果") }
                        }
                    }
                    if (!busy) SpeedPlan.levels.forEach { n ->
                        curves["$n 路"]?.let { SpeedChart("$n 路",it) }
                    }
                    Text("系统 VPN 在线不代表 AI 一定走代理。请核对 VPN 对 AI 域名的分流。",style=MaterialTheme.typography.bodySmall)
                    LaunchedEffect(busy,results.isNotEmpty(),active) {
                        delay(220)
                        if (busy && active.isEmpty()) scroll.animateScrollTo(scroll.maxValue)
                    }
                }
            }
        }
    }

    @Composable
    private fun Field(label: String, text: String, busy: Boolean, secret: Boolean=false, edit: (String)->Unit) {
        OutlinedTextField(text,edit,Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text(label)},
            visualTransformation=if(secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions=KeyboardOptions(keyboardType=if(secret) KeyboardType.Password else KeyboardType.Text))
    }
}
