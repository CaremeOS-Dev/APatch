package com.zcg.apatch.ui.component.loadingindicator

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.zcg.apatch.R
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode

@Composable
fun LoadingIndicator(
    modifier: Modifier = Modifier,
    text: String? = stringResource(R.string.loading)
) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> LoadingIndicatorMiuix(modifier, text)
        UiMode.APatch -> LoadingIndicatorAPatch(modifier, text)
    }
}
