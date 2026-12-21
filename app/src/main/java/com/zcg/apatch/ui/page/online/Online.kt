package com.zcg.apatch.ui.page.online

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode

@Composable
fun OnlineScreen(
    kpmOnly: Boolean,
    onBack: () -> Unit,
    viewModel: OnlineViewModel = viewModel()
) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> OnlineScreenMiuix(kpmOnly, onBack, viewModel)
        UiMode.APatch -> OnlineScreenAPatch(kpmOnly, onBack, viewModel)
    }
}
