package com.blitzfeng.blitzwatch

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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
            val systemDark = isSystemInDarkTheme()
            val dark = settings.isDark(systemDark)
            WatchSystemBars(dark)
            WatchTheme(dark) {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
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
                            retryRead = model::retryRead,
                            modifier = Modifier.imePadding(),
                        )
                    }
                }
            }
        }
    }
}
