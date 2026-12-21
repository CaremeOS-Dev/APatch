package com.zcg.apatch.ui.page.superuser

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zcg.apatch.R
import com.zcg.apatch.su.SuDecisionStore
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode

@Composable
fun SuperUserScreen(
    bottomPadding: Dp,
    modifier: Modifier = Modifier,
    isCurrentPage: Boolean = true,
    viewModel: SuperUserViewModel = viewModel()
) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> SuperUserScreenMiuix(bottomPadding, modifier, isCurrentPage, viewModel)
        UiMode.APatch -> SuperUserScreenAPatch(modifier, isCurrentPage, viewModel)
    }
}

/**
 * 已拒绝（写入内核黑名单）的 uid 列表（fork 的 SU prompt 功能）。
 *
 * 只在这里展示与解除，不做批量操作：误点一次就是永久拒绝，解除必须是一次明确的动作。
 * 两个 UI（APatch / Miuix）共用；用 Material 3 的最小部件，不依赖各自的卡片样式。
 */
@Composable
fun DeniedUidsSection(
    deniedUids: List<Int>,
    onRemove: (Int) -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.su_denied_header),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
        )
        deniedUids.forEach { uid ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = SuDecisionStore.labelForUid(context, uid),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "uid=$uid",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { onRemove(uid) }) {
                    Text(text = stringResource(R.string.su_denied_remove))
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    }
}
