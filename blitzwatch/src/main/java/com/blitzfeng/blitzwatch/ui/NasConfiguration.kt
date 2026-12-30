package com.blitzfeng.blitzwatch.ui

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.blitz.core.nas.NasFailure
import com.blitz.core.nas.NasSettings
import com.blitz.core.nas.PersonalNasSettings
import com.blitzfeng.core.designsystem.SettingsRow
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.connection.ConnectionFailure
import com.blitzfeng.blitzwatch.data.connection.HomeConnection
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*

internal val Problem.homeHint get() = when (this) {
    Problem.DENIED -> "家庭授权未就绪或目录不可读，请刷新个人账号授权或核对手动配置。"
    Problem.EMPTY -> "未找到短视频备份或家庭媒体索引，请检查目录授权和发布状态。"
    Problem.DAMAGED -> "家庭索引未通过校验，请核对索引发布。"
    else -> hint
}

@Composable
internal fun PersonalAccessScreen(car: Boolean, changed: () -> Unit, back: () -> Unit) {
    // 设备管理只出现在非车机界面。这里不参与组网策略选择。
    val context = LocalContext.current
    val automotive = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) }
    val carMode = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_CAR
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { Icon(painterResource(R.drawable.ic_back), "返回") }
            Text("个人账号", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(BlitzSpacing.content), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            Text("登录后可从首页选择家庭短视频、合集或家庭视频。无需先配置 VPS 视频库。退出个人账号后恢复原手动配置。",
                style = MaterialTheme.typography.bodyMedium)
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                PersonalNasSettings(allowManagement = !car && !automotive && !carMode) { changed() }
            }
        }
    }
}

@Composable
internal fun NasConfiguration(
    connection: HomeConnection, state: ConnectionState, configurePersonal: () -> Unit, back: () -> Unit,
) {
    var site by remember { mutableStateOf("") }
    var account by remember(site) { mutableStateOf("") }
    var password by remember(site) { mutableStateOf("") }
    var problem by remember(site) { mutableStateOf<String?>(null) }
    var busy by remember(site) { mutableStateOf(false) }
    val owner = key(site) { rememberCoroutineScope() }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { Icon(painterResource(R.drawable.ic_back), "返回") }
            Text("家庭 NAS", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(BlitzSpacing.content), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            SettingsRow("个人账号", state.personalSummary, enabled = !busy && state.step != Step.RESTORE) {
                password = ""
                configurePersonal()
            }
            if (state.step == Step.RESTORE) return@Column
            if (state.personalSite != null) {
                Text("家庭来源使用个人账号的只读授权。退出个人账号后可继续手动配置。")
                return@Column
            }
            NasSettings(clearLogin = connection::clearLogin) { site = it.orEmpty() }
            Surface(shape = MaterialTheme.shapes.medium) {
                Column(Modifier.fillMaxWidth().padding(BlitzSpacing.content),
                    verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                    Text("家庭视频库", style = MaterialTheme.typography.titleMedium)
                    Text(if (site.isEmpty()) "请先保存家庭站点。"
                        else "使用可读取短视频备份或家庭索引的只读账号。密码仅用于本次登录，不影响 VPS。",
                        style = MaterialTheme.typography.bodyMedium)
                    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        LoginField("只读账号", account, !busy, KeyboardType.Text) { account = it }
                        LoginField("密码", password, !busy, KeyboardType.Password) { password = it }
                    }
                    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(onClick = {
                        busy = true
                        problem = null
                        owner.launch {
                            try {
                                connection.login(site, account, password)
                                ensureActive()
                                back()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                problem = when (e) {
                                    is ConnectionFailure -> e.problem.homeHint
                                    is NasFailure -> e.reason.hint
                                    else -> "家庭连接失败，请核对配置后重试。"
                                }
                            } finally {
                                password = ""
                                busy = false
                            }
                        }
                    }, enabled = !busy && site.isNotEmpty() && account.isNotBlank() && password.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)) {
                        Text(if (busy) "正在验证只读身份…" else "登录并保存")
                    }
                }
            }
        }
    }
}
