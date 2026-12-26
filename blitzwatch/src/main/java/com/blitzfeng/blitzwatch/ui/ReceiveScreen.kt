package com.blitzfeng.blitzwatch.ui

import androidx.activity.compose.LocalActivity
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import com.blitzfeng.core.pairing.*
import kotlinx.coroutines.*

internal val LocalReceiver = staticCompositionLocalOf<(Context) -> PairingCoordinator?> {
    { context -> PairingCoordinator.receive(context, Build.MODEL.take(64).ifBlank { "东看看" }) }
}

@Composable
internal fun ReceiveScreen(state: ConnectionState, editor: ConnectionEditor, onManual: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val window = requireNotNull(LocalActivity.current).window
    val receive = LocalReceiver.current
    var link by remember { mutableStateOf<PairingCoordinator?>(null) }
    var message by remember { mutableStateOf("正在准备配对…") }
    var inputToCheck by remember { mutableStateOf<com.blitzfeng.core.pairing.Candidate?>(null) }
    var entered by remember { mutableStateOf(false) }
    fun refresh() {
        link?.close()
        inputToCheck = null
        link = receive(context)
        message = LAN_ERROR
    }
    DisposableEffect(window) {
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val already = window.attributes.flags and secure != 0
        window.addFlags(secure)
        onDispose {
            link?.close()
            if (!already) window.clearFlags(secure)
        }
    }
    LifecycleResumeEffect(Unit) {
        if (!entered) {
            entered = true
            refresh()
        }
        onPauseOrDispose { link?.close(); inputToCheck = null }
    }
    val active = link
    val stage = active?.let { key(it) { it.state.collectAsState().value } }
    LaunchedEffect(stage) {
        if (stage is PairState.End) inputToCheck = null
    }
    val saving = state.step == Step.SAVING || stage === PairState.Committing
    val back = {
        if (!saving) {
            active?.close()
            editor.leave()
            onBack()
        }
    }
    BackHandler { back() }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(BlitzSpacing.content), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            Text("手机扫码配置", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            if (active == null || stage == null) Text(message)
            else {
                if (stage !is PairState.End && !saving) {
                    var seconds by remember(active) { mutableLongStateOf(active.seconds) }
                    LaunchedEffect(active) {
                        while (seconds > 0) { delay(500); seconds = active.seconds }
                    }
                    Text("剩余 $seconds 秒 · 请保持两端在前台")
                }
                when (stage) {
                    PairState.Connecting, PairState.Sending -> Text("正在检查局域网…")
                    is PairState.Display -> QrPanel(stage)
                    is PairState.Check -> {
                        Text("${stage.device} · ${stage.code}", style = MaterialTheme.typography.titleLarge)
                        Text("请核对手机上的设备名和数字，只有两端一致才允许发送。")
                        Button(active::allow) { Text("允许这台手机发送") }
                    }
                    is PairState.Receiving -> {
                        Text("${stage.device} · ${stage.code}", style = MaterialTheme.typography.titleLarge)
                        Text("已允许，等待手机发送配置…")
                    }
                    is PairState.Review -> {
                        val input = stage.candidate
                        Text("请核对登录目的地", style = MaterialTheme.typography.titleMedium)
                        Text("${input.site}\n视频库 · ${input.libraryId}\n只读账号 · ${input.username.take(1)}•••")
                        Button(onClick = { active.verify()?.let { inputToCheck = it } }) { Text("核对无误，登录验证") }
                    }
                    PairState.Verifying -> VerifyPanel(active, editor, state) { inputToCheck.also { inputToCheck = null } }
                    PairState.Committing -> Text("正在保存到本机…")
                    is PairState.End -> Text(stage.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
            if (!saving) {
                OutlinedButton({ refresh() }) { Text("刷新二维码") }
                TextButton(back) { Text(if (stage is PairState.End) "返回" else "拒绝或取消配对") }
                TextButton({ active?.close(); onManual() }) { Text("手动配置") }
            }
        }
    }
}

@Composable
internal fun QrPanel(stage: PairState.Display) {
    val bitmap = remember(stage) {
        Bitmap.createBitmap(PairingQr.pixels(stage.qr), PairingQr.SIZE, PairingQr.SIZE, Bitmap.Config.ARGB_8888)
    }
    Text("${stage.device} · ${stage.code}", style = MaterialTheme.typography.titleLarge)
    Image(bitmap.asImageBitmap(), "设备配对二维码", Modifier.widthIn(max = 288.dp).fillMaxWidth().aspectRatio(1f))
    Text("在同一局域网，用 BlitzDownloader 打开「网盘备份与恢复 → 配置东看看设备」扫码。热点无法直连时可手动配置。")
}

private val Problem.outcome get() = when (this) {
    Problem.LOGIN, Problem.ACCOUNT, Problem.EXPIRED, Problem.DENIED -> Outcome.IDENTITY
    Problem.NETWORK, Problem.CERTIFICATE, Problem.REDIRECT -> Outcome.UNREACHABLE
    Problem.STORAGE, Problem.UNLOCK -> Outcome.STORAGE
    Problem.ADDRESS, Problem.RESPONSE -> Outcome.INVALID
    else -> Outcome.LIBRARY
}

@Composable
private fun VerifyPanel(link: PairingCoordinator, editor: ConnectionEditor, state: ConnectionState,
    take: () -> com.blitzfeng.core.pairing.Candidate?) {
    val before = remember(link) { editor.state.value }
    var choices by remember(link) { mutableStateOf(emptyList<Publication>()) }
    var target by remember(link) { mutableStateOf("") }
    val selection = remember(link) { CompletableDeferred<String>() }
    var verified by remember(link) { mutableStateOf<VerifiedConnection?>(null) }
    var permission by remember(link) { mutableStateOf<String?>(null) }
    var progress by remember(link) { mutableStateOf("正在使用本机网络验证只读身份…") }
    LaunchedEffect(link) {
        try {
            val candidate = take() ?: return@LaunchedEffect link.finish(Outcome.REJECTED)
            if (!link.verifying()) return@LaunchedEffect
            target = candidate.libraryId
            val site = candidate.site
            val account = editor.pairedLogin(candidate, link)
            ensureActive()
            if (!link.verifying()) return@LaunchedEffect
            progress = "正在查找完整发布…"
            val found = account.discover()
            ensureActive()
            if (!link.verifying()) return@LaunchedEffect
            if (found.none { it.libraryId == target }) fail(Problem.MISSING)
            if (found.size > 1) {
                progress = "请选择手机指定的视频库 · $target"
                choices = found
                if (selection.await() != target) fail(Problem.MISSING)
                choices = emptyList()
            }
            progress = "正在校验展示索引…"
            val result = account.verify(target)
            ensureActive()
            if (!link.verifying()) return@LaunchedEffect
            if (result.scope.accountId != account.accountId || result.scope.libraryId != target ||
                result.publication.libraryId != target || result.scope.site != site) fail(Problem.ACCOUNT)
            progress = "视频库可读，正在单独检查列表权限…"
            permission = result.probe()
            ensureActive()
            if (!link.verifying()) return@LaunchedEffect
            verified = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConnectionFailure) {
            link.finish(e.problem.outcome, e.problem.hint)
        } catch (_: Exception) {
            link.finish(Outcome.INVALID)
        }
    }
    val result = verified
    if (result == null) {
        Text(progress, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        choices.forEach { item ->
            SettingsRow(item.libraryId, item.description, enabled = item.libraryId == target) {
                selection.complete(item.libraryId)
            }
        }
    } else {
        Text("只读身份已确认 · ID ${result.scope.accountId}\n${result.scope.site}")
        Text("视频库 · $target · ${result.publication.description}")
        if (result.publication.fallback) Text("较新发布损坏，已回退到上方旧版。")
        Text(permission ?: "列表权限未检测")
        val switch = before.locked || before.saved != null && before.saved != result.scope
        if (switch) Text("即将切换连接。原库文件和观看点保留，待同步的列表编辑只留在原账号和原库中。")
        Button({ editor.savePair(link, result, permission, before) }, enabled = state.step != Step.SAVING) {
            Text(if (switch) "确认切换并保存" else "保存配置")
        }
    }
}
