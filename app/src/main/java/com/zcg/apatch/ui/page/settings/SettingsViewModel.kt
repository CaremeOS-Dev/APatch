package com.zcg.apatch.ui.page.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import android.util.Log
import androidx.core.app.LocaleManagerCompat
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.zcg.apatch.APApplication
import com.zcg.apatch.Natives
import com.zcg.apatch.R
import com.zcg.apatch.apApp
import com.zcg.apatch.data.repository.SettingsRepository
import com.zcg.apatch.data.repository.SettingsRepositoryImpl
import com.zcg.apatch.su.SuPromptBootReceiver
import com.zcg.apatch.su.SuPromptDaemon
import com.zcg.apatch.su.SuPromptPrefs
import com.zcg.apatch.util.APConfig
import com.zcg.apatch.util.getKernelVersionCode
import com.zcg.apatch.util.isGkiKernel
import com.zcg.apatch.util.isJailbreakMode

class SettingsViewModel(
    private val settingsRepo: SettingsRepository = SettingsRepositoryImpl
) : ViewModel() {
    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState = _uiState.asStateFlow()

    init {
        loadPersistentSettings()
        observeApatchState()
        refreshCacheSize()
        refreshSuPath()
        refreshJailbreakState()
        refreshConfigSettings()
    }

    private fun refreshJailbreakState() {
        viewModelScope.launch(Dispatchers.IO) {
            val jailbreak = isJailbreakMode()
            _uiState.update { it.copy(isJailbreak = jailbreak) }
        }
    }

    private fun loadPersistentSettings() {
        val languagesValues = apApp.resources.getStringArray(R.array.languages_values)
        // Read the persisted override first so the displayed language stays in
        // sync on API < 33, where LocaleManager persistence is unavailable.
        val tag = apApp.getSharedPreferences(APApplication.SP_NAME, Context.MODE_PRIVATE)
            .getString("app_lang", "")
        val currentTag = if (tag.isNullOrEmpty()) {
            val currentLocales = LocaleManagerCompat.getApplicationLocales(apApp)
            if (currentLocales.isEmpty) null else currentLocales.get(0)?.toLanguageTag()
        } else {
            tag
        }

        _uiState.update {
            it.copy(
                enableWebDebugging = settingsRepo.getBoolean("enable_web_debugging", false),
                checkUpdate = settingsRepo.getBoolean("check_update", true),
                suPromptEnabled = runCatching {
                    APApplication.sharedPreferences.getBoolean(
                        SuPromptBootReceiver.KEY_SU_PROMPT_ENABLED, false
                    )
                }.getOrDefault(false),
                currentLanguageIndex = languagesValues.indexOf(tag).coerceAtLeast(0),
                kernelVersionCode = getKernelVersionCode(),
                isGki = isGkiKernel()
            )
        }
    }

    private fun observeApatchState() {
        viewModelScope.launch {
            APApplication.apStateLiveData.asFlow().collectLatest { state ->
                val kReady = state != APApplication.State.UNKNOWN_STATE
                val aReady = state in listOf(
                    APApplication.State.ANDROIDPATCH_INSTALLING,
                    APApplication.State.ANDROIDPATCH_INSTALLED,
                    APApplication.State.ANDROIDPATCH_NEED_UPDATE
                )

                // Publish ready flags immediately so a slow or wedged root shell never hides Settings options.
                _uiState.update {
                    it.copy(
                        isKpatchReady = kReady,
                        isApatchReady = aReady,
                        isApatchInstalled = state == APApplication.State.ANDROIDPATCH_INSTALLED ||
                                state == APApplication.State.ANDROIDPATCH_NEED_UPDATE,
                    )
                }

                val config = if (kReady && aReady) {
                    withContext(Dispatchers.IO) {
                        APConfig.readAll()
                    }
                } else {
                    emptyMap()
                }
                _uiState.update {
                    it.copy(
                        isGlobalNamespaceEnabled = if (kReady && aReady) {
                            APConfig.isGlobalNamespaceEnabled(config)
                        } else {
                            false
                        },
                        selinuxMode = if (kReady && aReady) {
                            SelinuxMode.fromConfigValue(config[APConfig.KEY_SELINUX_MODE])
                        } else {
                            SelinuxMode.MAGISKPOLICY
                        }
                    )
                }
            }
        }
    }

    fun refreshCacheSize() {
        viewModelScope.launch(Dispatchers.IO) {
            val size = settingsRepo.calculateCacheSize()
            _uiState.update { it.copy(cacheSize = size) }
        }
    }

    fun refreshSuPath() {
        viewModelScope.launch(Dispatchers.IO) {
            val suPath = Natives.suPath()
            _uiState.update { it.copy(suPath = suPath) }
        }
    }

    fun toggleGlobalNamespace(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val success = settingsRepo.setGlobalNamespaceEnabled(enabled)
            if (success) {
                _uiState.update { it.copy(isGlobalNamespaceEnabled = enabled) }
            }
        }
    }

    /**
     * SU 请求弹窗确认：把授权从内核白名单改为运行时询问。
     *
     * 内核侧由 su_prompt feature 开关控制（Natives.controlFeature），用户选择记在
     * SharedPreferences 里供开机恢复；确认框由 root 守护进程 `apd su-prompt` 拉起
     * （SuPromptDaemon），App 侧不轮询、不起前台服务。
     */
    fun setSuPromptEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val rc = Natives.controlFeature("su_prompt", enabled)
            if (rc >= 0) {
                APApplication.sharedPreferences.edit {
                    putBoolean(SuPromptBootReceiver.KEY_SU_PROMPT_ENABLED, enabled)
                }
                val up = if (enabled) {
                    // restore() also re-syncs su_prompt_timeout and (re)starts the daemon.
                    runCatching { SuPromptDaemon.restore(apApp) }.getOrDefault(false)
                } else {
                    runCatching { SuPromptDaemon.stop() }.getOrDefault(false)
                }
                _uiState.update { it.copy(suPromptEnabled = enabled, suPromptDaemonRunning = up) }
            }
        }
    }

    /** 超时策略：没人应答时自动允许（true）还是拒绝（false）。 */
    fun setSuPromptTimeoutAllows(allow: Boolean) {
        SuPromptPrefs.setTimeoutAllows(apApp, allow)
        _uiState.update { it.copy(suPromptTimeoutAllows = allow) }
        viewModelScope.launch(Dispatchers.IO) {
            // 同步给内核：0=拒绝 1=允许
            Natives.controlFeature("su_prompt_timeout", allow)
        }
    }

    /** 倒计时长度（5 或 10 秒；内核等待上限 10 秒，弹窗实际取 min(值, 9)）。 */
    fun setSuPromptTimeoutSeconds(seconds: Int) {
        SuPromptPrefs.setTimeoutSeconds(apApp, seconds)
        _uiState.update { it.copy(suPromptTimeoutSeconds = seconds) }
    }

    /** 手动重启授权守护进程（apd su-prompt）。 */
    fun restartSuPromptDaemon() {
        viewModelScope.launch(Dispatchers.IO) {
            val up = runCatching { SuPromptDaemon.restart(apApp) }.getOrDefault(false)
            _uiState.update { it.copy(suPromptDaemonRunning = up) }
        }
    }

    /** 读取内核 which 探针计数（只读；-1 = 尚未读取）。 */
    fun refreshSuPromptProbeStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            val probe = runCatching { Natives.controlFeature("su_probe_status", -1) }.getOrDefault(-1L)
            _uiState.update { it.copy(suPromptProbeStatus = probe) }
        }
    }

    /** 页面进入时刷新 su prompt 的本地偏好 + 守护进程/探针状态（有 root 调用，放 IO）。 */
    private fun refreshSuPromptState() {
        viewModelScope.launch(Dispatchers.IO) {
            val enabled = runCatching {
                APApplication.sharedPreferences.getBoolean(
                    SuPromptBootReceiver.KEY_SU_PROMPT_ENABLED, false
                )
            }.getOrDefault(false)
            val timeoutAllows = runCatching { SuPromptPrefs.timeoutAllows(apApp) }.getOrDefault(false)
            val timeoutSeconds = runCatching { SuPromptPrefs.timeoutSeconds(apApp) }.getOrDefault(10)
            val daemonUp = runCatching { SuPromptDaemon.isRunning() }.getOrDefault(false)
            val probe = runCatching { Natives.controlFeature("su_probe_status", -1) }.getOrDefault(-1L)
            _uiState.update {
                it.copy(
                    suPromptEnabled = enabled,
                    suPromptTimeoutAllows = timeoutAllows,
                    suPromptTimeoutSeconds = timeoutSeconds,
                    suPromptDaemonRunning = daemonUp,
                    suPromptProbeStatus = probe,
                )
            }
        }
    }

    fun refreshConfigSettings() {
        refreshSuPromptState()
        viewModelScope.launch(Dispatchers.IO) {
            val config = APConfig.readAll()
            val mode = SelinuxMode.fromConfigValue(config[APConfig.KEY_SELINUX_MODE])
            val globalMount = APConfig.isGlobalNamespaceEnabled(config)
            _uiState.update {
                it.copy(
                    selinuxMode = mode,
                    isGlobalNamespaceEnabled = globalMount
                )
            }
        }
    }

    /**
     * Selecting SELinux hide on an untested kernel asks for confirmation first;
     * other modes are applied immediately.
     */
    fun requestSelinuxMode(mode: SelinuxMode) {
        if (mode == _uiState.value.selinuxMode) return
        if (mode == SelinuxMode.SELINUX_HIDE && _uiState.value.selinuxHideNeedsWarning) {
            showDialog(SettingDialogType.SELINUX_HIDE_WARNING)
        } else {
            applySelinuxMode(mode)
        }
    }

    fun confirmSelinuxHide() {
        dismissDialog()
        applySelinuxMode(SelinuxMode.SELINUX_HIDE)
    }

    private fun applySelinuxMode(mode: SelinuxMode) {
        viewModelScope.launch(Dispatchers.IO) {
            val success = APConfig.set(APConfig.KEY_SELINUX_MODE, mode.configValue)
            Log.d("SelinuxMode", "set ${mode.configValue} result: $success")
            if (success) {
                _uiState.update { it.copy(selinuxMode = mode) }
            } else {
                refreshConfigSettings()
            }
        }
    }

    fun setWebDebugging(enabled: Boolean) {
        settingsRepo.setBoolean("enable_web_debugging", enabled)
        _uiState.update { it.copy(enableWebDebugging = enabled) }
    }

    fun setCheckUpdate(enabled: Boolean) {
        settingsRepo.setBoolean("check_update", enabled)
        _uiState.update { it.copy(checkUpdate = enabled) }
    }

    fun showDialog(dialogType: SettingDialogType) {
        if (dialogType == SettingDialogType.RESET_SU_PATH) {
            refreshSuPath()
        }
        _uiState.update { it.copy(currentDialog = dialogType) }
    }

    fun dismissDialog() {
        _uiState.update { it.copy(currentDialog = SettingDialogType.NONE) }
    }

    fun resetSuPath(newPath: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val success = settingsRepo.resetSuPath(newPath)
            withContext(Dispatchers.Main) {
                onResult(success)
            }
        }
    }

    fun updateLanguage(context: Context, localeTag: String, index: Int) {
        _uiState.update { it.copy(currentLanguageIndex = index) }

        // Persist the override so attachBaseContext() on MainActivity can apply
        // it on API < 33 (LocaleManager handles persistence natively on 33+).
        APApplication.sharedPreferences.edit {
            putString("app_lang", localeTag)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val localeManager = context.getSystemService(LocaleManager::class.java)
            val locales = if (localeTag.isEmpty()) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(localeTag)
            }
            // Native API 33+ handles persistence and lifecycle automatically.
            localeManager.applicationLocales = locales
        } else {
            // Recreate the activity so attachBaseContext() re-applies the locale.
            (context as? Activity)?.recreate()
        }
    }
}
