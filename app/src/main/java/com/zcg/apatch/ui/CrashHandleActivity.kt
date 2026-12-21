package com.zcg.apatch.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.remember
import com.zcg.apatch.ui.page.crash.CrashScreen
import com.zcg.apatch.ui.page.crash.buildCrashLog
import com.zcg.apatch.ui.theme.APatchAppTheme
import com.zcg.apatch.ui.theme.readAppThemeSettings
import com.zcg.apatch.util.AutofillCompat

class CrashHandleActivity : ComponentActivity() {

    // The crash screen is Compose too; on ROMs without the autofill service the Compose
    // autofill lookup is null and throws. See AutofillCompat.
    override fun getSystemServiceName(serviceClass: Class<*>): String? =
        AutofillCompat.serviceName(serviceClass, super.getSystemServiceName(serviceClass))

    override fun getSystemService(name: String): Any? =
        AutofillCompat.service(this, name, super.getSystemService(name))

    override fun onCreate(savedInstanceState: Bundle?) {

        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        super.onCreate(savedInstanceState)

        val message = buildCrashLog(intent)

        setContent {
            val settings = remember {
                readAppThemeSettings(getSharedPreferences("config", MODE_PRIVATE))
            }
            APatchAppTheme(settings) {
                CrashScreen(message)
            }
        }
    }
}
