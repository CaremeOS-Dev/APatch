package com.zcg.apatch.util

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.autofill.AutofillManager
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Gives Compose an AutofillManager on ROMs that removed the autofill system service.
 *
 * Compose UI (1.8+, and the 1.12 used here) wires an AndroidAutofillManager into every
 * ComposeView and assumes `context.getSystemService(AutofillManager::class.java)` is
 * non-null on API >= 26. When it is null, the first text field or toggle whose semantics
 * carry a ContentDataType makes AndroidAutofillManager call into
 * PlatformAutofillManagerImpl, which throws:
 *
 *     IllegalStateException: Could not locate AutofillManager from context
 *
 * The XTC Z11/Z12 vendor ROM (Android 11) removed the autofill service, so every screen
 * with a search bar, OutlinedTextField or switch would crash. Android's own
 * SystemServiceRegistry normally returns an AutofillManager even without an autofill
 * *provider*; on these ROMs the registration itself is gone, so the lookup returns null.
 *
 * The fix is to hand Compose a real AutofillManager that has no service bound. With
 * `mService == null`, `hasAutofillFeature()` is false and every entry point Compose calls
 * (notifyViewEntered/Exited, notifyValueChanged, notifyViewVisibilityChanged, commit,
 * cancel, requestAutofill) returns without touching anything -- exactly what a device
 * without autofill should do. The activities override
 * [getSystemServiceName]/[getSystemService] and fall back to [serviceName]/[service] when
 * the platform answers null; on devices with the real service nothing is replaced.
 *
 * Android 11's methods were checked against AOSP (frameworks/base, android11-release):
 * the public notify, commit and cancel methods all guard on hasAutofillFeature(), and
 * notifyViewVisibilityChangedInternal only reaches startAutofillIfNeededLocked when
 * `virtual == false`; Compose passes virtual=true.
 *
 * The hidden `(Context, IAutoFillManager)` constructor is invoked through HiddenApiBypass.
 */
object AutofillCompat {
    private const val TAG = "AutofillCompat"

    /** Name the autofill service is registered under in `Context`. */
    const val SERVICE_NAME = "autofill"

    @Volatile
    private var fallback: AutofillManager? = null

    @Volatile
    private var attempted = false

    /**
     * Fallback for `Context.getSystemServiceName(Class)`.
     *
     * Naming the service here is required: `Context.getSystemService(Class)` is final and
     * implemented as "map class -> name, then call getSystemService(name)". When the ROM
     * dropped the registration the map answers null, so without this the string-based
     * override below would never be consulted.
     */
    fun serviceName(serviceClass: Class<*>, base: String?): String? {
        if (base != null) return base
        return if (serviceClass == AutofillManager::class.java) SERVICE_NAME else null
    }

    /** Fallback for `Context.getSystemService(String)`. */
    fun service(context: Context, name: String, base: Any?): Any? {
        if (base != null) return base
        if (name != SERVICE_NAME) return null
        return fallbackManager(context)
    }

    private fun fallbackManager(context: Context): AutofillManager? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        fallback?.let { return it }
        synchronized(this) {
            fallback?.let { return it }
            if (attempted) return null
            attempted = true
            fallback = runCatching { newUnboundManager(context.applicationContext ?: context) }
                .onSuccess {
                    Log.i(TAG, "autofill service unavailable; using unbound AutofillManager fallback")
                }
                .onFailure { Log.w(TAG, "cannot create fallback AutofillManager", it) }
                .getOrNull()
            return fallback
        }
    }

    /**
     * Construct `AutofillManager(context, null)`.
     *
     * The second parameter is deliberately null: it is what makes the instance inert. The
     * constructor and its IAutoFillManager parameter are hidden API, which is why the call
     * goes through [HiddenApiBypass] instead of plain reflection.
     */
    @Suppress("UNCHECKED_CAST")
    private fun newUnboundManager(context: Context): AutofillManager {
        val instance = HiddenApiBypass.newInstance(AutofillManager::class.java, context, null)
        return instance as AutofillManager
    }
}
