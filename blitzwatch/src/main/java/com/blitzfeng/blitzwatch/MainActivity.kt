package com.blitzfeng.blitzwatch

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitzwatch.car.prefersPortrait
import com.blitzfeng.blitzwatch.ui.WatchNavigation
import com.blitzfeng.blitzwatch.ui.WatchSystemBars
import com.blitzfeng.blitzwatch.ui.WatchTheme
import com.blitzfeng.blitzwatch.ui.WatchViewModel
import com.blitzfeng.blitzwatch.ui.isDark
import com.blitzfeng.blitzwatch.ui.resolve

class MainActivity : ComponentActivity() {
    private val model by viewModels<WatchViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val settings = state.settings ?: return@setContent
            val config = LocalConfiguration.current
            val portrait = settings.prefersPortrait(
                carMode = config.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_CAR,
                smallestWidthDp = config.smallestScreenWidthDp,
            )
            LaunchedEffect(portrait, state.readFailed) {
                if (!state.readFailed) model.orientation.apply(portrait) { enabled ->
                    val target = if (enabled) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    if (requestedOrientation != target) requestedOrientation = target
                }
            }
            val systemDark = isSystemInDarkTheme()
            val dark = settings.isDark(systemDark)
            val playing = model.playback.active || model.nas.playback.active || model.nas.shorts.playback.active
            WatchSystemBars(dark || playing)
            WatchTheme(dark) {
                Surface(color = if (playing) androidx.compose.ui.graphics.Color.Black
                    else MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    BoxWithConstraints(
                        Modifier.fillMaxSize().windowInsetsPadding(
                            WindowInsets.systemBars.union(WindowInsets.displayCutout),
                        ),
                    ) {
                        val display = settings.resolve(maxWidth.value.toInt(), maxHeight.value.toInt(), systemDark)
                        WatchNavigation(
                            state = state,
                            display = display,
                            onLayout = model::selectLayout,
                            onAppearance = model::selectAppearance,
                            portrait = portrait,
                            onPortrait = model::setPortrait,
                            onSteering = model::setSteering,
                            retryRead = model::retryRead,
                            modifier = Modifier.imePadding(),
                        )
                    }
                }
            }
        }
    }
}
