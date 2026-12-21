package com.zcg.apatch.ui.page.kpm

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode

@Composable
fun KPModuleScreen(
    bottomPadding: Dp,
    modifier: Modifier = Modifier,
    isCurrentPage: Boolean = true,
    viewModel: KPModuleViewModel = viewModel()
) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> KPModuleScreenMiuix(bottomPadding, modifier, isCurrentPage, viewModel)
        UiMode.APatch -> KPModuleScreenAPatch(modifier, isCurrentPage, viewModel)
    }
}
