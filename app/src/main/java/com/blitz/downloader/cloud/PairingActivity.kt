package com.blitz.downloader.cloud

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.pairing.*
import kotlinx.coroutines.*
import java.util.concurrent.Executors

class PairingActivity : ComponentActivity() {
    private var session by mutableStateOf<PairingCoordinator?>(null)
    private var scanning by mutableStateOf(false)
    private var message by mutableStateOf("请让手机与东看看处在同一局域网，打开设备的网盘配置。")
    private var source by mutableStateOf<PairingSource?>(null)
    private val loader by lazy { ScanLoader(application as BlitzApp) }
    private var loading by mutableStateOf(false)
    private var cameraGate: ScanGate? = null
    private val cameraPermission = CameraPermission(lifecycle) { granted ->
        if (!isFinishing) handle(scanAction(source != null, true, granted, requested = true))
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        cameraPermission.returned(it)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            BlitzTheme {
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState())
                            .padding(BlitzSpacing.content), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                            Text("配置东看看设备", style = MaterialTheme.typography.titleLarge)
                            val link = session
                            when {
                                scanning -> Scanner()
                                link != null -> Sender(link)
                                else -> {
                                    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                    Button(::scan, enabled = !loading && !cameraPermission.requesting) {
                                        Text(if (loading) "正在读取配置…" else "扫描设备二维码")
                                    }
                                }
                            }
                            TextButton(onClick = {
                                val pending = session?.state?.value === PairState.Verifying
                                cancel()
                                if (!pending) finish()
                            }) { Text("取消并返回") }
                        }
                    }
                }
            }
        }
    }

    private fun scan() {
        if (loading || cameraPermission.requesting || scanning || session != null || isFinishing) return
        loading = true
        source = null
        loader.start(lifecycleScope) { result ->
            loading = false
            if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@start
            when (result) {
                SourceRead.Failed -> message = ScanLoader.READ_FAILED
                SourceRead.Missing -> handle(ScanAction.MISSING)
                is SourceRead.Available -> {
                    source = result.source
                    handle(scanAction(true, packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
                        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED))
                }
            }
        }
    }

    private fun handle(action: ScanAction) {
        when (action) {
            ScanAction.MISSING -> message = "请先配置网盘并发布视频库，仅测试连接无法配对"
            ScanAction.NO_CAMERA -> message = "没有可用相机，请在东看看手动配置"
            ScanAction.DENIED -> message = "未授权相机，请允许扫码或在东看看手动配置"
            ScanAction.SCAN -> scanning = true
            ScanAction.REQUEST -> if (cameraPermission.begin()) permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun cancel() {
        loader.cancel()
        loading = false
        cameraPermission.cancel()
        cameraGate?.close()
        session?.close()
        message = (session?.state?.value as? PairState.End)?.message ?: "已取消，请重新扫码"
        session = null
        scanning = false
        source = null
    }

    override fun onPause() {
        if (loading || scanning || session != null) cancel()
        super.onPause()
    }

    override fun onStop() {
        if (cameraPermission.requesting) cancel()
        super.onStop()
    }

    @Composable
    private fun Scanner() {
        val view = remember { PreviewView(this) }
        AndroidView({ view }, Modifier.fillMaxWidth().aspectRatio(1f))
        Hint("将设备二维码放入画面，识别后请核对设备名与六位数字。")
        DisposableEffect(view) {
            val executor = Executors.newSingleThreadExecutor()
            val main = ContextCompat.getMainExecutor(this@PairingActivity)
            val camera = LifecycleCameraController(this@PairingActivity)
            val gate = ScanGate {
                camera.clearImageAnalysisAnalyzer()
                camera.unbind()
                view.controller = null
                executor.shutdown()
            }
            cameraGate = gate
            fun done(raw: String?) {
                if (!scanning || gate.closed) return
                gate.accept(raw, { message = it }) {
                    session = PairingCoordinator.send(this@PairingActivity, it)
                }
                scanning = false
            }
            camera.initializationFuture.addListener({
                if (!gate.closed && scanning) runCatching {
                    camera.initializationFuture.get()
                    camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
                    if (!camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA))
                        camera.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                    camera.setImageAnalysisAnalyzer(executor) { image ->
                        try {
                            val y = image.planes.first()
                            val bytes = ByteArray(y.buffer.remaining()).also { y.buffer.get(it) }
                            PairingQr.scan(bytes, y.rowStride, image.width, image.height)?.let {
                                main.execute { done(it) }
                            }
                        } finally { image.close() }
                    }
                    view.controller = camera
                    camera.bindToLifecycle(this@PairingActivity)
                }.onFailure { done(null) }
            }, main)
            onDispose {
                gate.close()
                if (cameraGate === gate) cameraGate = null
            }
        }
    }

    @Composable
    private fun Sender(link: PairingCoordinator) {
        val state by link.state.collectAsState()
        BackHandler(enabled = state === PairState.Verifying) { cancel() }
        when (val stage = state) {
            PairState.Connecting -> Text("正在建立局域网安全连接…")
            is PairState.Check -> source?.let { original ->
                SendFields(stage, original) { site, user, password ->
                    loader.submit(link, original, site, user, password)
                }
            }
            PairState.Sending -> Text("正在发送配置…")
            PairState.Verifying -> Text("已发送，等待设备核对、验证和保存。请保持前台。")
            is PairState.End -> {
                Text(stage.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (stage.message != UNKNOWN && stage.message != Outcome.SAVED.hint)
                    Button({ cancel(); scan() }) { Text("重新扫码") }
            }
            else -> Unit
        }
    }
}

@Composable
internal fun SendFields(peer: PairState.Check, source: PairingSource,
    submit: suspend (String, String, String) -> Unit) {
    var address by remember { mutableStateOf(source.site.orEmpty()) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Text("请核对 ${peer.device} · ${peer.code}", style = MaterialTheme.typography.titleMedium)
    Text("视频库 · ${source.library}")
    if (source.site != null) Text(source.site) else {
        Hint("无法从 WebDAV 路径确定站点，请填写完整 HTTPS 站点及代理前缀。")
        OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("HTTPS 站点") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        siteRoot(address)?.let { Text("将发送至设备的站点 · $it") }
    }
    OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), enabled = !busy,
        label = { Text("设备独立只读账号") }, singleLine = true)
    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), enabled = !busy,
        label = { Text("设备密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
    if (!peer.ready) Hint("等待设备允许，请核对两端数字一致。")
    if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
    Button(enabled = !busy && peer.ready && user.isNotBlank() && password.isNotEmpty() && address.isNotBlank(),
        onClick = {
            busy = true
            problem = ""
            scope.launch {
                try { submit(address, user, password) }
                catch (e: CancellationException) { throw e }
                catch (_: InvalidConfigFrame) { problem = "配置编码无效或超过 16384 字节，尚未发送。请修改后重新输入密码" }
                catch (e: Exception) { problem = (e as? Problem)?.reason ?: "请核对配置后重试" }
                finally { password = ""; busy = false }
            }
        }) { Text("已核对，发送配置") }
}
