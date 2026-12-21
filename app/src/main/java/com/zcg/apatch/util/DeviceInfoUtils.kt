package com.zcg.apatch.util

import android.os.Build
import android.util.Log
import com.topjohnwu.superuser.Shell
import com.zcg.apatch.APApplication
import java.io.File
import java.util.concurrent.TimeUnit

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

fun getSELinuxStatus(): String {
    // Prefer the direct probes (bundled busybox getenforce -> /sys/fs/selinux/enforce
    // -> plain shell): the XTC Z11/Z12 vendor toybox restricts the plain `sh -c
    // getenforce` round trip. Fall back to the root shell, as upstream did.
    val (ok, out) = querySELinuxStatus()
    if (ok && out.isNotEmpty()) return out
    val shell = getRootShell()
    val list = ArrayList<String>()
    val result = shell.newJob().add("getenforce").to(list, list).exec()
    val output = result.out.joinToString("\n").trim()

    return if (result.isSuccess && output.isNotEmpty()) output
    else if (output.endsWith("Permission denied")) "Enforcing"
    else "Unknown"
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

fun getSystemVersion(): String {
    return "${Build.VERSION.RELEASE} ${if (Build.VERSION.PREVIEW_SDK_INT != 0) "Preview" else ""} (API ${Build.VERSION.SDK_INT})"
}

fun getDeviceInfo(): String {
    var manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
    if (!Build.BRAND.equals(Build.MANUFACTURER, ignoreCase = true)) {
        manufacturer += " " + Build.BRAND.replaceFirstChar { it.uppercase() }
    }
    return "$manufacturer ${Build.MODEL} "
}
