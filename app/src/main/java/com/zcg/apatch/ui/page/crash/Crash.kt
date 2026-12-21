package com.zcg.apatch.ui.page.crash

import androidx.compose.runtime.Composable
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode

@Composable
fun CrashScreen(message: String) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> CrashScreenMiuix(message)
        UiMode.APatch -> CrashScreenAPatch(message)
    }
}
