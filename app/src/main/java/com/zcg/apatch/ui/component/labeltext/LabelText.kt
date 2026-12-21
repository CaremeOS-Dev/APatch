package com.zcg.apatch.ui.component.labeltext

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode
import com.zcg.apatch.ui.theme.apatch.APatchTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun LabelText(
    label: String,
    modifier: Modifier = Modifier,
    containerColor: Color = if (LocalUiMode.current == UiMode.Miuix) MiuixTheme.colorScheme.primary else APatchTheme.colors.accent,
    contentColor: Color = if (LocalUiMode.current == UiMode.Miuix) MiuixTheme.colorScheme.onPrimary else APatchTheme.colors.onAccent
) {
    when(LocalUiMode.current) {
        UiMode.Miuix -> LabelTextMiuix(
            label = label,
            modifier = modifier,
            containerColor = containerColor,
            contentColor = contentColor
        )
        UiMode.APatch -> LabelTextAPatch(
            label = label,
            modifier = modifier,
            containerColor = containerColor,
            contentColor = contentColor
        )
    }
}
