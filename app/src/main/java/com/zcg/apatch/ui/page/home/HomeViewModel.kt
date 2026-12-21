package com.zcg.apatch.ui.page.home

import android.os.Build
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.zcg.apatch.APApplication
import com.zcg.apatch.Natives
import com.zcg.apatch.data.repository.ApModuleRepository
import com.zcg.apatch.data.repository.ApModuleRepositoryImpl
import com.zcg.apatch.data.repository.KPModuleRepository
import com.zcg.apatch.data.repository.KPModuleRepositoryImpl
import com.zcg.apatch.util.checkNewVersion
import com.zcg.apatch.util.getDeviceInfo
import com.zcg.apatch.util.getKernelRelease
import com.zcg.apatch.util.getSELinuxStatus
import com.zcg.apatch.util.getSystemVersion
import com.zcg.apatch.util.isJailbreakMode

class HomeViewModel(
    private val apRepo: ApModuleRepository = ApModuleRepositoryImpl,
    private val kpRepo: KPModuleRepository = KPModuleRepositoryImpl
) : ViewModel() {
    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState = _uiState.asStateFlow()

    init {
        _uiState.update {
            it.copy(
                deviceInfo = getDeviceInfo(),
                kernelVersion = getKernelRelease().orEmpty(),
                androidVersion = getSystemVersion(),
                fingerprint = Build.FINGERPRINT
            )
        }

        viewModelScope.launch {
            combine(
                APApplication.kpStateLiveData.asFlow(),
                APApplication.apStateLiveData.asFlow()
            ) { kp, ap ->
                Pair(kp, ap)
            }.collect { (kp, ap) ->
                _uiState.update { it.copy(kpState = kp, apState = ap) }
            }
        }

        viewModelScope.launch { refreshCounts() }
        refreshSystemInfoAsync()

        viewModelScope.launch {
            ModuleCountsRefresher.events.collect {
                try {
                    refreshCounts()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("HomeViewModel", "refresh counts failed", e)
                }
            }
        }
    }

    private suspend fun refreshCounts() = withContext(Dispatchers.IO) {
        val apm = apRepo.getModuleCount().coerceAtLeast(0)
        val kpm = kpRepo.getModuleCount().coerceAtLeast(0)
        val su = Natives.suUids().size
        _uiState.update { it.copy(apmCount = apm, kpmCount = kpm, suCount = su) }
    }

    private fun refreshSystemInfoAsync() = viewModelScope.launch(Dispatchers.IO) {
        val seStatus = getSELinuxStatus()
        val jailbreak = isJailbreakMode()
        val suPath = Natives.suPath()
        _uiState.update { it.copy(selinux = seStatus, isJailbreak = jailbreak, suPath = suPath) }
    }

    fun checkUpdate() = viewModelScope.launch(Dispatchers.IO) {
        _uiState.update { it.copy(isCheckingUpdate = true) }
        val info = checkNewVersion()
        _uiState.update { it.copy(newVersionInfo = info, isCheckingUpdate = false) }
    }
}
