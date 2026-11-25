package com.testlogger.app

import android.Manifest
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.testlogger.app.ui.components.LiquidGlassBackground
import com.testlogger.app.ui.components.LiquidGlassNavBar
import com.testlogger.app.ui.screens.BatteryDrainScreen
import com.testlogger.app.ui.screens.HistoryScreen
import com.testlogger.app.ui.screens.ReportScreen
import com.testlogger.app.ui.screens.RunScreen
import com.testlogger.app.ui.screens.SettingsScreen
import com.testlogger.app.ui.theme.TestLoggerTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialDark = Prefs.darkTheme(this)
        applyEdgeToEdge(initialDark)
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_PHONE_STATE // only used to show 4G/5G type + cell signal level
        )
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}.launch(perms.toTypedArray())
        setContent {
            var darkTheme by remember { mutableStateOf(initialDark) }
            LaunchedEffect(darkTheme) {
                applyEdgeToEdge(darkTheme)
            }
            TestLoggerTheme(darkTheme = darkTheme) {
                AppRoot(
                    darkTheme = darkTheme,
                    onThemeChange = {
                        darkTheme = it
                        Prefs.setDarkTheme(this, it)
                    }
                )
            }
        }
    }

    private fun applyEdgeToEdge(darkTheme: Boolean) {
        enableEdgeToEdge(
            statusBarStyle = if (darkTheme) {
                SystemBarStyle.dark(AndroidColor.TRANSPARENT)
            } else {
                SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
            },
            navigationBarStyle = if (darkTheme) {
                SystemBarStyle.dark(AndroidColor.TRANSPARENT)
            } else {
                SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
            }
        )
    }
}

@Composable
fun AppRoot(darkTheme: Boolean, onThemeChange: (Boolean) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    LiquidGlassBackground {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                LiquidGlassNavBar(
                    selectedTab = tab,
                    onSelectTab = { tab = it }
                )
            }
        ) { pad ->
            Box(Modifier.fillMaxSize()) {
                when (tab) {
                    0 -> RunScreen(contentPadding = pad)
                    1 -> BatteryDrainScreen(contentPadding = pad)
                    2 -> HistoryScreen(contentPadding = pad)
                    3 -> ReportScreen(contentPadding = pad)
                    else -> SettingsScreen(darkTheme = darkTheme, onThemeChange = onThemeChange, contentPadding = pad)
                }
            }
        }
    }
}
