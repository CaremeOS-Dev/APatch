package com.zcg.apatch.ui.component.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zcg.apatch.R
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode
import com.zcg.apatch.ui.component.APButton
import com.zcg.apatch.ui.component.APButtonVariant
import com.zcg.apatch.ui.component.APDialog
import com.zcg.apatch.ui.component.APCircularProgress
import com.zcg.apatch.ui.component.APLinearProgress
import com.zcg.apatch.ui.component.APText
import top.yukonga.miuix.kmp.basic.TextButton as MiuixTextButton
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
fun ModuleDownloadProgressHost(
    task: State<Pair<String, Int>?>,
    onCancel: () -> Unit
) {
    val (title, progress) = task.value ?: return
    ModuleDownloadProgressDialog(title, progress, onCancel)
}

@Composable
fun ModuleDownloadProgressDialog(
    title: String,
    progress: Int,
    onCancel: () -> Unit
) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> ModuleDownloadProgressDialogMiuix(title, progress, onCancel)
        UiMode.APatch -> ModuleDownloadProgressDialogAPatch(title, progress, onCancel)
    }
}

@Composable
private fun ModuleDownloadProgressDialogAPatch(
    title: String,
    progress: Int,
    onCancel: () -> Unit
) {
    APDialog(onDismissRequest = onCancel) {
        APText(stringResource(R.string.online_downloading, title, progress))
        Spacer(Modifier.height(16.dp))
        APLinearProgress(progress = progress / 100f, modifier = Modifier.fillMaxWidth())
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            APButton(onClick = onCancel, variant = APButtonVariant.Ghost) {
                APText(stringResource(android.R.string.cancel))
            }
        }
    }
}

@Composable
private fun ModuleDownloadProgressDialogMiuix(
    title: String,
    progress: Int,
    onCancel: () -> Unit
) {
    WindowDialog(
        show = true,
        title = stringResource(R.string.online_downloading, title, progress),
        onDismissRequest = onCancel
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            APCircularProgress()
            Spacer(Modifier.height(16.dp))
            MiuixTextButton(
                text = stringResource(android.R.string.cancel),
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
