package com.zcg.apatch.util

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.stringResource
import com.topjohnwu.superuser.Shell
import com.zcg.apatch.APApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import com.zcg.apatch.R

/**
 * Reads the SELinux mode.
 *
 * Tries, in order:
 *  1. the APK's bundled busybox `getenforce` -- the XTC Z11/Z12 vendor ROM restricts the
 *     system toybox, so the plain `sh -c getenforce` round trip cannot be relied on there;
 *  2. `/sys/fs/selinux/enforce` directly;
 *  3. the system shell, as before.
 */
fun querySELinuxStatus(): Pair<Boolean, String> {
    runCatching {
        val process = ProcessBuilder(APApplication.BUSYBOX_EXEC, "getenforce")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        if (process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0 && output.isNotEmpty()) {
            return true to output
        }
    }
    runCatching {
        when (File("/sys/fs/selinux/enforce").readText().trim()) {
            "1" -> return true to "Enforcing"
            "0" -> return true to "Permissive"
        }
    }
    Shell.Builder.create().build("sh").use { shell ->
        val list = ArrayList<String>()
        val result = shell.newJob().add("getenforce").to(list, list).exec()
        return result.isSuccess to result.out.joinToString("\n").trim()
    }
}

@Composable
fun getSELinuxStatus(): String {
    // The getenforce shell round trip runs once on the IO dispatcher, not on
    // every recomposition of the caller.
    val status by produceState<Pair<Boolean, String>?>(null) {
        value = withContext(Dispatchers.IO) { querySELinuxStatus() }
    }
    val (success, output) = status ?: return stringResource(R.string.home_selinux_status_unknown)
    if (success) {
        return when (output) {
            "Enforcing" -> stringResource(R.string.home_selinux_status_enforcing)
            "Permissive" -> stringResource(R.string.home_selinux_status_permissive)
            "Disabled" -> stringResource(R.string.home_selinux_status_disabled)
            else -> stringResource(R.string.home_selinux_status_unknown)
        }
    }

    return if (output.endsWith("Permission denied")) {
        stringResource(R.string.home_selinux_status_enforcing)
    } else {
        stringResource(R.string.home_selinux_status_unknown)
    }
}

private fun getSystemProperty(key: String): Boolean {
    try {
        val c = Class.forName("android.os.SystemProperties")
        val get = c.getMethod(
            "getBoolean",
            String::class.java,
            Boolean::class.javaPrimitiveType
        )
        return get.invoke(c, key, false) as Boolean
    } catch (e: Exception) {
        Log.e("APatch", "[DeviceUtils] Failed to get system property: ", e)
    }
    return false
}

// Check to see if device supports A/B (seamless) system updates
fun isABDevice(): Boolean {
    return getSystemProperty("ro.build.ab_update")
}