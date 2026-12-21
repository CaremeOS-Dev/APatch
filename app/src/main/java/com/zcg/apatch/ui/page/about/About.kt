package com.zcg.apatch.ui.page.about

import androidx.compose.runtime.Composable
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode

@Composable
fun AboutScreen() {
    when (LocalUiMode.current) {
        UiMode.Miuix -> AboutScreenMiuix()
        UiMode.APatch -> AboutScreenAPatch()
    }
}
