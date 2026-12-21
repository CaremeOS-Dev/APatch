package com.zcg.apatch.ui.page.settings

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Commit
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.Engineering
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SupervisorAccount
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Troubleshoot
import androidx.compose.material.icons.filled.Update
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Palette
import com.zcg.apatch.ui.component.APButton
import com.zcg.apatch.ui.component.APButtonVariant
import com.zcg.apatch.ui.component.APCard
import com.zcg.apatch.ui.component.APDialog
import com.zcg.apatch.ui.component.APDivider
import com.zcg.apatch.ui.component.APPressIndication
import com.zcg.apatch.ui.component.APRadioIndicator
import com.zcg.apatch.ui.component.APScaffold
import com.zcg.apatch.ui.component.APSettingsGroup
import com.zcg.apatch.ui.component.APText
import com.zcg.apatch.ui.component.APTopBar
import com.zcg.apatch.ui.component.ActionItem
import com.zcg.apatch.ui.component.SwitchItem
import com.zcg.apatch.ui.component.settingsitem.DropdownItemAPatch
import com.zcg.apatch.ui.theme.apatch.APatchTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zcg.apatch.APApplication
import com.zcg.apatch.R
import com.zcg.apatch.ui.component.UninstallType
import com.zcg.apatch.ui.navigation.LocalNavigator
import com.zcg.apatch.ui.page.patch.PatchMode
import com.zcg.apatch.util.formatSize

@Composable
fun SettingScreenAPatch(
    modifier: Modifier,
    viewModel: SettingsViewModel,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // SU 请求弹窗确认：开启时请求通知权限（Android 13+），否则前台服务通知不显示。
    val requestNotificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 用户拒绝时仍开启内核侧，只是弹窗体验下降 */ }

    val navigator = LocalNavigator.current

    var showUninstallDialog by remember { mutableStateOf(false) }

    if (showUninstallDialog) {
        UninstallDialogAPatch(
            isJailbreak = uiState.isJailbreak,
            onDismiss = { showUninstallDialog = false },
        )
    }

    APScaffold(
        modifier = modifier,
        topBar = { APTopBar(title = stringResource(R.string.settings)) },
    ) { paddingValues ->
        SettingsDialogOverlay(uiState, viewModel)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = paddingValues.calculateTopPadding() + 6.dp,
                    bottom = paddingValues.calculateBottomPadding() + 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            APSettingsGroup {
                // Global mount
                if (uiState.isKpatchReady && uiState.isApatchReady) {
                    SwitchItem(
                        title = stringResource(R.string.settings_global_namespace_mode),
                        summary = stringResource(R.string.settings_global_namespace_mode_summary),
                        icon = Icons.Filled.Engineering,
                        checked = uiState.isGlobalNamespaceEnabled,
                        onCheckedChange = { viewModel.toggleGlobalNamespace(it) }
                    )
                }

                // SU prompt confirmation (runtime prompt instead of plain allowlist)
                if (uiState.isKpatchReady && uiState.isApatchReady) {
                    SwitchItem(
                        title = stringResource(R.string.settings_su_prompt),
                        summary = stringResource(R.string.settings_su_prompt_summary),
                        icon = Icons.Filled.Security,
                        checked = uiState.suPromptEnabled,
                        onCheckedChange = { enabled ->
                            viewModel.setSuPromptEnabled(enabled)
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                requestNotificationPermission.launch(
                                    Manifest.permission.POST_NOTIFICATIONS
                                )
                            }
                        }
                    )
                }

                // SU prompt: timeout policy + daemon/probe status (fork)
                if (uiState.isKpatchReady && uiState.isApatchReady) {
                    SwitchItem(
                        title = stringResource(R.string.settings_su_prompt_timeout_allow),
                        summary = stringResource(
                            if (uiState.suPromptTimeoutAllows)
                                R.string.settings_su_prompt_timeout_allow_summary
                            else R.string.settings_su_prompt_timeout_deny_summary
                        ),
                        icon = Icons.Filled.Timer,
                        checked = uiState.suPromptTimeoutAllows,
                        onCheckedChange = { viewModel.setSuPromptTimeoutAllows(it) }
                    )
                    SwitchItem(
                        title = stringResource(
                            R.string.settings_su_prompt_seconds,
                            uiState.suPromptTimeoutSeconds
                        ),
                        summary = stringResource(R.string.settings_su_prompt_seconds_summary),
                        icon = Icons.Filled.HourglassBottom,
                        checked = uiState.suPromptTimeoutSeconds == 10,
                        onCheckedChange = { longer ->
                            viewModel.setSuPromptTimeoutSeconds(if (longer) 10 else 5)
                        }
                    )
                    ActionItem(
                        title = stringResource(R.string.settings_su_prompt_daemon),
                        summary = stringResource(
                            if (uiState.suPromptDaemonRunning)
                                R.string.settings_su_prompt_daemon_running
                            else R.string.settings_su_prompt_daemon_stopped
                        ),
                        icon = Icons.Filled.SupervisorAccount,
                        onClick = { viewModel.restartSuPromptDaemon() }
                    )
                    ActionItem(
                        title = stringResource(R.string.settings_su_prompt_probe),
                        summary = when {
                            uiState.suPromptProbeStatus < 0 ->
                                stringResource(R.string.settings_su_prompt_probe_refresh)
                            uiState.suPromptProbeStatus and 1L == 1L ->
                                stringResource(R.string.settings_su_prompt_probe_disabled)
                            else -> stringResource(
                                R.string.settings_su_prompt_probe_working,
                                (uiState.suPromptProbeStatus shr 8).toInt()
                            )
                        },
                        icon = Icons.Filled.Troubleshoot,
                        onClick = { viewModel.refreshSuPromptProbeStatus() }
                    )
                }

                // SELinux mode
                if (uiState.isKpatchReady && uiState.isApatchReady) {
                    val selinuxModeItems = listOf(
                        stringResource(R.string.settings_selinux_mode_magiskpolicy),
                        stringResource(R.string.settings_selinux_mode_hide),
                        stringResource(R.string.settings_selinux_mode_avc),
                    )
                    DropdownItemAPatch(
                        title = stringResource(R.string.settings_selinux_mode),
                        summary = stringResource(R.string.settings_selinux_mode_summary),
                        items = selinuxModeItems,
                        selectedIndex = uiState.selinuxMode.ordinal,
                        icon = Icons.Filled.Security,
                        onSelectedIndexChange = { index ->
                            SelinuxMode.entries.getOrNull(index)?.let {
                                viewModel.requestSelinuxMode(it)
                            }
                        }
                    )
                }

                // WebView Debug
                if (uiState.isApatchReady) {
                    SwitchItem(
                        title = stringResource(R.string.enable_web_debugging),
                        summary = stringResource(R.string.enable_web_debugging_summary),
                        icon = Icons.Filled.DeveloperMode,
                        checked = uiState.enableWebDebugging,
                        onCheckedChange = { viewModel.setWebDebugging(it) }
                    )
                }
                // Check Update
                SwitchItem(
                    title = stringResource(R.string.settings_check_update),
                    summary = stringResource(R.string.settings_check_update_summary),
                    icon = Icons.Filled.Update,
                    checked = uiState.checkUpdate,
                    onCheckedChange = { isChecked ->
                        viewModel.setCheckUpdate(isChecked)
                    }
                )

                // language
                val languagesValues = stringArrayResource(R.array.languages_values)
                DropdownItemAPatch(
                    title = stringResource(R.string.settings_app_language),
                    summary = stringResource(R.string.settings_app_language_summary),
                    items = stringArrayResource(R.array.languages).toList(),
                    selectedIndex = uiState.currentLanguageIndex,
                    icon = Icons.Filled.Translate,
                    onSelectedIndexChange = { index ->
                        val tag = if (index == 0) "" else languagesValues[index]
                        viewModel.updateLanguage(context, tag, index)
                    }
                )
                // Theme
                ActionItem(
                    title = stringResource(R.string.settings_theme),
                    summary = stringResource(R.string.settings_theme_summary),
                    icon = Icons.Rounded.Palette,
                    onClick = { navigator.navigateToTheme() }
                )

                // reset su path
                if (uiState.isKpatchReady) {
                    ActionItem(
                        title = stringResource(R.string.setting_reset_su_path),
                        summary = stringResource(R.string.setting_reset_su_path_summary),
                        icon = Icons.Filled.Commit,
                        onClick = { viewModel.showDialog(SettingDialogType.RESET_SU_PATH) }
                    )
                }

                // save log
                ActionItem(
                    title = stringResource(R.string.send_log),
                    summary = stringResource(R.string.send_log_summary),
                    icon = Icons.Filled.BugReport,
                    onClick = { viewModel.showDialog(SettingDialogType.SEND_LOG) }
                )

                // clean cache
                ActionItem(
                    title = stringResource(R.string.settings_clean_cache),
                    summary = formatSize(uiState.cacheSize),
                    icon = Icons.Filled.CleaningServices,
                    onClick = {
                        if (uiState.cacheSize > 0L) {
                            viewModel.showDialog(SettingDialogType.CLEAR_CACHE)
                        } else {
                            Toast.makeText(context, R.string.no_cache_to_clear, Toast.LENGTH_SHORT).show()
                        }
                    }
                )

                // uninstall
                if (uiState.isApatchInstalled) {
                    ActionItem(
                        title = stringResource(R.string.home_dialog_uninstall_title),
                        summary = stringResource(R.string.mode_uninstall_method_all_summary),
                        icon = Icons.Rounded.DeleteForever,
                        onClick = { showUninstallDialog = true }
                    )
                }

                // about
                ActionItem(
                    title = stringResource(R.string.home_more_menu_about),
                    summary = stringResource(R.string.about_summary),
                    icon = Icons.Filled.Info,
                    onClick = { navigator.navigateToAbout() }
                )
            }
        }
    }
}

@Composable
private fun UninstallDialogAPatch(
    isJailbreak: Boolean = false,
    onDismiss: () -> Unit,
) {
    val navigator = LocalNavigator.current
    val colors = APatchTheme.colors
    var selected by rememberSaveable { mutableStateOf<UninstallType?>(null) }
    val options = if (isJailbreak) {
        listOf(UninstallType.TEMPORARY)
    } else {
        UninstallType.entries.filter { it != UninstallType.NONE }
    }
    val title = stringResource(R.string.home_dialog_uninstall_title)

    val runAction = { type: UninstallType ->
        onDismiss()
        when (type) {
            UninstallType.TEMPORARY -> APApplication.uninstallApatch()
            UninstallType.RESTORE_STOCK_IMAGE -> navigator.navigateToPatches(PatchMode.UNPATCH)
            UninstallType.PERMANENT -> {
                APApplication.uninstallApatch()
                navigator.navigateToPatches(PatchMode.UNPATCH)
            }
            else -> {}
        }
    }

    APDialog(onDismissRequest = onDismiss) {
        APText(
            text = title,
            style = APatchTheme.typography.titleLarge,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        Column(
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            APText(
                text = stringResource(R.string.home_dialog_uninstall_message),
                style = APatchTheme.typography.bodyMedium,
                color = colors.textSecondary,
            )
            APCard(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                containerColor = colors.background,
            ) {
                options.forEachIndexed { index, type ->
                    if (index > 0) {
                        APDivider(Modifier.padding(horizontal = 14.dp))
                    }
                    UninstallOptionRow(
                        title = stringResource(type.titleRes),
                        summary = stringResource(type.summaryRes),
                        selected = selected == type,
                        onClick = { selected = type },
                    )
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        ) {
            APButton(
                onClick = onDismiss,
                variant = APButtonVariant.Secondary,
                modifier = Modifier.weight(1f),
            ) {
                APText(stringResource(android.R.string.cancel), style = APatchTheme.typography.labelLarge)
            }
            APButton(
                onClick = { selected?.let(runAction) },
                enabled = selected != null,
                variant = APButtonVariant.Danger,
                modifier = Modifier.weight(1f),
            ) {
                APText(title, style = APatchTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun UninstallOptionRow(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                interactionSource = null,
                indication = APPressIndication,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        APRadioIndicator(selected = selected)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            APText(title, style = APatchTheme.typography.titleSmall)
            APText(
                summary,
                style = APatchTheme.typography.bodySmall,
                color = APatchTheme.colors.textSecondary,
            )
        }
    }
}
