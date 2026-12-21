package com.zcg.apatch.ui

import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.rememberNavController
import coil3.ImageLoader
import coil3.SingletonImageLoader
import kotlinx.coroutines.channels.Channel
import com.zcg.apatch.ui.navigation.LocalNavigator
import com.zcg.apatch.ui.navigation.NavGraph
import com.zcg.apatch.ui.navigation.Navigator
import com.zcg.apatch.ui.page.theme.pageScale
import com.zcg.apatch.ui.theme.APatchAppTheme
import com.zcg.apatch.ui.theme.AppThemeSettings
import com.zcg.apatch.ui.theme.ScreenDensity
import com.zcg.apatch.ui.theme.blurEnabled
import com.zcg.apatch.ui.theme.readColorMode
import com.zcg.apatch.util.AutofillCompat
import com.zcg.apatch.util.ui.applyAppLocale


open class MainActivity : ComponentActivity() {

    protected open val acceptsModuleActionShortcuts = false

    private var isLoading = true
    private val incomingIntents = Channel<Intent>(Channel.BUFFERED)

    override fun attachBaseContext(newBase: android.content.Context) {
        // 320x360 @320dpi 上按 200dpi 渲染（详见 ScreenDensity）；系统密度不变。
        // applyAppLocale 负责语言、ScreenDensity 负责逻辑密度：先包密度，再套 locale。
        super.attachBaseContext(applyAppLocale(ScreenDensity.wrap(newBase)))
    }

    // Some vendor ROMs (Android 11 on the XTC watches) removed the autofill system
    // service. Compose still asks for an AutofillManager and throws when the lookup is
    // null, so hand it an unbound one -- see AutofillCompat.
    override fun getSystemServiceName(serviceClass: Class<*>): String? =
        AutofillCompat.serviceName(serviceClass, super.getSystemServiceName(serviceClass))

    override fun getSystemService(name: String): Any? =
        AutofillCompat.service(this, name, super.getSystemService(name))

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incomingIntents.trySend(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen().setKeepOnScreenCondition { isLoading }
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) incomingIntents.trySend(intent)
        // Let the app route external requests through its ZIP preview first.
        setIntent(Intent())

        // Apply persisted page scale and blur preference immediately
        // instead of waiting for ThemeViewModel (only created when the
        // theme screen is opened)
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        pageScale = prefs.getFloat("page_scale", 1.0f).coerceIn(0.8f, 1.1f)
        blurEnabled = prefs.getBoolean("blur_enabled", true)

        SingletonImageLoader.setSafe { context ->
            ImageLoader.Builder(context)
                .components {
                    add(AppIconKeyer())
                    add(AppIconFetcher.Factory(context))
                }
                .build()
        }

        setContent {
            val navController = rememberNavController()
            val navigator = remember { Navigator(navController) }

            val context = LocalActivity.current ?: this
            val prefs = context.getSharedPreferences("config", MODE_PRIVATE)
            var colorMode by remember { mutableIntStateOf(prefs.readColorMode()) }
            var keyColorInt by remember { mutableIntStateOf(prefs.getInt("key_color", 0)) }
            var uiMode by remember {
                mutableStateOf(
                    UiMode.fromValue(prefs.getString("ui_mode", null))
                )
            }
            val keyColor =
                remember(keyColorInt) { if (keyColorInt == 0) null else Color(keyColorInt) }

            val darkMode = when (colorMode) {
                2, 5 -> true
                0, 3 -> isSystemInDarkTheme()
                else -> false
            }

            DisposableEffect(prefs, darkMode) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        Color.Transparent.value.toInt(),
                        Color.Transparent.value.toInt()
                    ) { darkMode },
                    navigationBarStyle = SystemBarStyle.auto(
                        Color.Transparent.value.toInt(),
                        Color.Transparent.value.toInt()
                    ) { darkMode },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }

                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    when (key) {
                        "color_mode" -> colorMode = prefs.readColorMode()
                        "key_color" -> keyColorInt = prefs.getInt("key_color", 0)
                        "ui_mode" -> uiMode = UiMode.fromValue(prefs.getString("ui_mode", null))
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }

            val density = LocalDensity.current
            val scale = pageScale
            val scaledDensity = remember(density, scale) {
                Density(density.density * scale, density.fontScale)
            }

            CompositionLocalProvider(LocalDensity provides scaledDensity) {
                APatchAppTheme(
                    settings = AppThemeSettings(
                        uiMode = uiMode,
                        colorMode = colorMode,
                        keyColor = keyColor,
                    )
                ) {
                    CompositionLocalProvider(LocalNavigator provides navigator) {
                        NavGraph()
                        LaunchedEffect(navigator) {
                            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                                for (incomingIntent in incomingIntents) {
                                    navigator.onNewIntent(incomingIntent, acceptsModuleActionShortcuts)
                                }
                            }
                        }
                    }
                }
            }
        }
        isLoading = false
    }
}

class ModuleActionShortcutActivity : MainActivity() {
    override val acceptsModuleActionShortcuts = true
}
