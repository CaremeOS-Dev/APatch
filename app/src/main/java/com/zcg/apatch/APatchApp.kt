package com.zcg.apatch

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.topjohnwu.superuser.CallbackList
import com.zcg.apatch.ui.CrashHandleActivity
import com.zcg.apatch.util.APatchCli
import com.zcg.apatch.util.APatchKeyHelper
import com.zcg.apatch.util.RootIo
import com.zcg.apatch.util.SuUnavailableException
import com.zcg.apatch.util.Version
import com.zcg.apatch.util.getRootShell
import com.zcg.apatch.util.rootShellForResult
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.system.exitProcess

lateinit var apApp: APApplication

const val TAG = "APatch"

class APApplication : Application(), Thread.UncaughtExceptionHandler {
    lateinit var okhttpClient: OkHttpClient

    init {
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    enum class State {
        UNKNOWN_STATE,

        KERNELPATCH_INSTALLED, KERNELPATCH_NEED_UPDATE, KERNELPATCH_NEED_REBOOT, KERNELPATCH_UNINSTALLING,

        ANDROIDPATCH_NOT_INSTALLED, ANDROIDPATCH_INSTALLED, ANDROIDPATCH_INSTALLING, ANDROIDPATCH_NEED_UPDATE, ANDROIDPATCH_UNINSTALLING,
    }


    companion object {
        const val APD_PATH = "/data/adb/apd"

        @Deprecated("No more KPatch ELF from 0.11.0-dev")
        const val KPATCH_PATH = "/data/adb/kpatch"
        const val SUPERCMD = "/system/bin/truncate"
        const val APATCH_FOLDER = "/data/adb/ap/"
        internal const val APATCH_BIN_FOLDER = APATCH_FOLDER + "bin/"
        private const val APATCH_LOG_FOLDER = APATCH_FOLDER + "log/"
        private const val APD_LINK_PATH = APATCH_BIN_FOLDER + "apd"
        const val PACKAGE_CONFIG_FILE = APATCH_FOLDER + "package_config"
        const val SU_PATH_FILE = APATCH_FOLDER + "su_path"
        const val SAFEMODE_FILE = "/dev/.safemode"
        private const val NEED_REBOOT_FILE = "/dev/.need_reboot"
        const val CONFIG_FILE = APATCH_FOLDER + "config"
        const val JAILBREAK_FILE = APATCH_FOLDER + "jailbreak"
        const val JAILBREAK_KO_PATH = APATCH_FOLDER + "kernelpatch.ko"
        /** Persisted, file-backed KPMs. Each module lives in <id>/<id>.kpm. */
        const val KPMS_DIR = APATCH_FOLDER + "kpm/"

        /**
         * The APK's own busybox executable.
         *
         * jniLibs ships busybox as `libbusybox.so`; with extractNativeLibs=true Android
         * unpacks it into nativeLibraryDir with the executable bit set. The XTC Z11/Z12
         * vendor ROM restricts toybox -- its `cp` in particular refuses some destination
         * paths, which is why `/data/adb/ap/bin/busybox` never got created and
         * `apd module install` failed with "binary missing". File copies for APatch go
         * through this busybox instead of the system applets.
         */
        val BUSYBOX_EXEC: String
            get() = apApp.applicationInfo.nativeLibraryDir + File.separator + "libbusybox.so"

        @Deprecated("Use 'apd -V'")
        const val APATCH_VERSION_PATH = APATCH_FOLDER + "version"
        private const val MAGISKPOLICY_BIN_PATH = APATCH_BIN_FOLDER + "magiskpolicy"
        private const val BUSYBOX_BIN_PATH = APATCH_BIN_FOLDER + "busybox"
        private const val RESETPROP_BIN_PATH = APATCH_BIN_FOLDER + "resetprop"
        private const val KPTOOLS_BIN_PATH = APATCH_BIN_FOLDER + "kptools"
        const val DEFAULT_SCONTEXT = "u:r:untrusted_app:s0"
        const val MAGISK_SCONTEXT = "u:r:magisk:s0"

        private const val DEFAULT_SU_PATH = "/system/bin/kp"
        private const val LEGACY_SU_PATH = "/system/bin/su"

        const val SP_NAME = "config"
        private const val SHOW_BACKUP_WARN = "show_backup_warning"
        lateinit var sharedPreferences: SharedPreferences

        private val logCallback: CallbackList<String?> = object : CallbackList<String?>() {
            override fun onAddElement(s: String?) {
                Log.d(TAG, s.toString())
            }
        }

        private val _kpStateLiveData = MutableLiveData(State.UNKNOWN_STATE)
        val kpStateLiveData: LiveData<State> = _kpStateLiveData

        private val _apStateLiveData = MutableLiveData(State.UNKNOWN_STATE)
        val apStateLiveData: LiveData<State> = _apStateLiveData

        @Suppress("DEPRECATION")
        fun uninstallApatch() {
            if (_apStateLiveData.value != State.ANDROIDPATCH_INSTALLED) return
            _apStateLiveData.value = State.ANDROIDPATCH_UNINSTALLING

            Natives.resetSuPath(DEFAULT_SU_PATH)

            // rm from the bundled busybox: the vendor toybox is restricted on the XTC ROMs.
            val bb = BUSYBOX_EXEC
            val cmds = arrayOf(
                "$bb rm -f $APD_PATH",
                "$bb rm -f $KPATCH_PATH",
                "$bb rm -rf $APATCH_BIN_FOLDER",
                "$bb rm -rf $APATCH_LOG_FOLDER",
                "$bb rm -rf $APATCH_VERSION_PATH",
            )

            val shell = getRootShell()
            shell.newJob().add(*cmds).to(logCallback, logCallback).exec()

            Log.d(TAG, "APatch uninstalled...")
            if (_kpStateLiveData.value == State.UNKNOWN_STATE) {
                _apStateLiveData.postValue(State.UNKNOWN_STATE)
            } else {
                _apStateLiveData.postValue(State.ANDROIDPATCH_NOT_INSTALLED)
            }
        }

        @Suppress("DEPRECATION")
        fun installApatch() {
            val state = _apStateLiveData.value
            if (state != State.ANDROIDPATCH_NOT_INSTALLED && state != State.ANDROIDPATCH_NEED_UPDATE) {
                return
            }
            _apStateLiveData.value = State.ANDROIDPATCH_INSTALLING
            val nativeDir = apApp.applicationInfo.nativeLibraryDir
            val bb = BUSYBOX_EXEC

            Natives.resetSuPath(LEGACY_SU_PATH)

            // Every file operation runs through the bundled busybox, not the system
            // applets: on the XTC Z11/Z12 ROMs the vendor's toybox `cp` refuses some
            // destination paths, so the previous `mkdir -p` + `cp` sequence left
            // /data/adb/ap/bin empty and `apd` then failed every command with
            // "binary missing".
            val cmds = arrayOf(
                "$bb mkdir -p $APATCH_BIN_FOLDER",
                "$bb mkdir -p $APATCH_LOG_FOLDER",

                "$bb cp -f ${nativeDir}/libapd.so $APD_PATH",
                "$bb chmod 0755 $APD_PATH",
                "$bb ln -sf $APD_PATH $APD_LINK_PATH",
                "restorecon $APD_PATH",

                "$bb rm -f $MAGISKPOLICY_BIN_PATH",
                "$bb ln -sf $APD_PATH $MAGISKPOLICY_BIN_PATH",
                "$bb rm -f $RESETPROP_BIN_PATH",
                "$bb ln -sf $APD_PATH $RESETPROP_BIN_PATH",

                "$bb cp -f ${nativeDir}/libbusybox.so $BUSYBOX_BIN_PATH",
                "$bb chmod 0755 $BUSYBOX_BIN_PATH",
                "$bb cp -f ${nativeDir}/libkptools.so $KPTOOLS_BIN_PATH",
                "$bb chmod 0755 $KPTOOLS_BIN_PATH",

                "$bb touch $PACKAGE_CONFIG_FILE",
                "$bb touch $SU_PATH_FILE",
                "[ -s $SU_PATH_FILE ] || echo $LEGACY_SU_PATH > $SU_PATH_FILE",
                "echo ${Version.getManagerVersion().second} > $APATCH_VERSION_PATH",
                "restorecon -R $APATCH_FOLDER",

                // This APK does not ship libmagiskpolicy.so: the magiskpolicy symlink
                // above is apd's multicall entry (argv[0] ends with "magiskpolicy").
                "$MAGISKPOLICY_BIN_PATH --magisk --live",
            )

            val shell = getRootShell()
            shell.newJob().add(*cmds).to(logCallback, logCallback).exec()

            // clear shell cache
            APatchCli.refresh()

            Log.d(TAG, "APatch installed...")
            _apStateLiveData.postValue(State.ANDROIDPATCH_INSTALLED)
        }

        fun markNeedReboot() {
            val result = rootShellForResult("${BUSYBOX_EXEC} touch $NEED_REBOOT_FILE")
            _kpStateLiveData.postValue(State.KERNELPATCH_NEED_REBOOT)
            Log.d(TAG, "mark reboot ${result.code}")
        }


        var superKey: String = ""
            set(value) {
                field = value
                val ready = Natives.nativeReady(value)
                _kpStateLiveData.value =
                    if (ready) State.KERNELPATCH_INSTALLED else State.UNKNOWN_STATE
                _apStateLiveData.value =
                    if (ready) State.ANDROIDPATCH_NOT_INSTALLED else State.UNKNOWN_STATE
                Log.d(TAG, "state: " + _kpStateLiveData.value)
                if (!ready) return

                thread {
                    // Never elevate this thread with Natives.su(): Version checks invoke
                    // createRootShell()/getRootShell() and create app files, which would make
                    // libsu's pooled Shell.EXECUTOR threads (and cache/main.jar) permanently
                    // uid=0 and later break RootService with EACCES on non-root pool threads.
                    val needReboot = try {
                        RootIo.withRootBlocking { File(NEED_REBOOT_FILE).exists() }
                    } catch (_: SuUnavailableException) {
                        Log.e(TAG, "Native.su failed")
                        return@thread
                    }

                    // KernelPatch version
                    //val buildV = Version.buildKPVUInt()
                    //val installedV = Version.installedKPVUInt()
                    //use build time to check update
                    val buildV = Version.getKpImg()
                    val installedV = Version.installedKPTime()


                    Log.d(TAG, "kp installed version: ${installedV}, build version: $buildV")

                    // use != instead of > to enable downgrade,
                    if (buildV != installedV) {
                        _kpStateLiveData.postValue(State.KERNELPATCH_NEED_UPDATE)
                    }
                    Log.d(TAG, "kp state: " + _kpStateLiveData.value)

                    if (needReboot) {
                        _kpStateLiveData.postValue(State.KERNELPATCH_NEED_REBOOT)
                    }
                    Log.d(TAG, "kp state: " + _kpStateLiveData.value)

                    // AndroidPatch version
                    val mgv = Version.getManagerVersion().second
                    val installedApdVInt = Version.installedApdVUInt()
                    Log.d(TAG, "manager version: $mgv, installed apd version: $installedApdVInt")

                    if (Version.installedApdVInt > 0) {
                        _apStateLiveData.postValue(State.ANDROIDPATCH_INSTALLED)
                    }

                    if (Version.installedApdVInt > 0 && mgv.toInt() != Version.installedApdVInt) {
                        _apStateLiveData.postValue(State.ANDROIDPATCH_NEED_UPDATE)
                        // su path
                        val suPath = runCatching {
                            RootIo.withRootBlocking {
                                File(SU_PATH_FILE).takeIf { it.exists() }
                                    ?.readLines()?.firstOrNull()?.trim()
                            }
                        }.getOrNull()
                        if (!suPath.isNullOrEmpty() && Natives.suPath() != suPath) {
                            Log.d(TAG, "su path: $suPath")
                            Natives.resetSuPath(suPath)
                        }
                    }
                    Log.d(TAG, "ap state: " + _apStateLiveData.value)

                    return@thread
                }
            }

        /**
         * Resolve the SuperKey used to authenticate against the running kernel.
         *
         * `nativeReady("su")` is NOT proof that "su" is the real superkey: the
         * 0.14.0 kernel admits a trusted-manager uid through the supercall gate
         * even when the supplied key is wrong. Relying on it made a legacy
         * superkey kernel resolve to "su"; the manager's own supercalls and
         * `truncate` root shell still worked via the trusted uid, but root
         * daemons such as `apd su-prompt` (uid 0, not trusted) got -EPERM from
         * SUPERCALL_SU_PENDING_POLL, so no prompt ever appeared.
         *
         * 1. A stored legacy key: try it first; if its hash matches the preset
         *    root key the kernel resets its runtime superkey to it.
         * 2. Otherwise ask the kernel for its current runtime superkey. On a
         *    legacy preset that is the per-boot random plaintext key (valid for
         *    uid-0 callers); on a signature-auth kernel it is "su".
         * 3. Old heuristic only when the kernel does not answer SKEY_GET.
         */
        private fun resolveSuperKey(): String {
            APatchKeyHelper.setSharedPreferences(sharedPreferences)
            val savedKey = APatchKeyHelper.readSPSuperKey()

            // A matching stored legacy key pins the kernel's runtime superkey to it.
            if (!savedKey.isNullOrEmpty()) {
                runCatching { Natives.nativeReady(savedKey) }
            }

            val liveKey = runCatching {
                Natives.getSuperKey(savedKey?.takeIf { it.isNotEmpty() } ?: "su")
            }.getOrNull()
            if (!liveKey.isNullOrEmpty()) {
                Log.i(TAG, "using kernel superkey (len=${liveKey.length}, stored=${!savedKey.isNullOrEmpty()})")
                return liveKey
            }

            // Kernels without SKEY_GET or without the trusted-manager uid bypass.
            if (!savedKey.isNullOrEmpty() && Natives.nativeReady(savedKey)) {
                Log.i(TAG, "fallback to legacy stored SuperKey for upgrade")
                return savedKey
            }

            return "su"
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The app-zygote for the jailbreak MagicaService runs without a UserManager,
        // so shared prefs and other context-dependent setup are unavailable there.
        // AppZygotePreload drives the jailbreak via JNI directly; skip init here.
        if (getSystemService(Context.USER_SERVICE) == null) {
            return
        }
        apApp = this

        // 32-bit-only devices (e.g. MSM8937 / XTC ARMv7-A) report only
        // armeabi-v7a in SUPPORTED_ABIS.  APatch now ships an arm32 apd and an
        // arm32 JNI library and the kernel AArch32 supercall path is ported, so
        // accept both 64-bit and 32-bit ABIs instead of refusing to start.
        val isSupportedAbi =
            Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "armeabi-v7a" }
        if (!isSupportedAbi) {
            Toast.makeText(applicationContext, "Unsupported architecture!", Toast.LENGTH_LONG)
                .show()
            Thread.sleep(5000)
            exitProcess(0)
        }

        // TODO: We can't totally protect superkey from be stolen by root or LSPosed-like injection tools in user space, the only way is don't use superkey,
        // TODO: 1. make me root by kernel
        // TODO: 2. remove all usage of superkey
        sharedPreferences = getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        superKey = resolveSuperKey()

        okhttpClient =
            OkHttpClient.Builder().cache(Cache(File(cacheDir, "okhttp"), 10 * 1024 * 1024))
                .addInterceptor { block ->
                    block.proceed(
                        block.request().newBuilder()
                            .header("User-Agent", "APatch/${BuildConfig.VERSION_CODE}")
                            .header("Accept-Language", Locale.getDefault().toLanguageTag()).build()
                    )
                }.build()

        restoreSuPromptIfEnabled()
    }

    /**
     * The kernel's su_prompt switch is RAM state: it is gone after every reboot, and
     * the boot receiver may fire before root is available (or not fire at all if the
     * app was force-stopped). Re-apply it whenever the process starts, with a few
     * retries, so "prompt is enabled" survives a reboot instead of silently degrading
     * into "every su reports not found".
     */
    private fun restoreSuPromptIfEnabled() {
        if (!sharedPreferences.getBoolean(
                com.zcg.apatch.su.SuPromptBootReceiver.KEY_SU_PROMPT_ENABLED, false
            )
        ) return

        Thread {
            repeat(5) { attempt ->
                val ok = runCatching { com.zcg.apatch.su.SuPromptDaemon.restore(this) }
                    .getOrDefault(false)
                Log.d("SuPromptRestore", "attempt ${attempt + 1}: ok=$ok")
                if (ok) return@Thread
                Thread.sleep(10_000)
            }
        }.apply { isDaemon = true; name = "su-prompt-restore" }.start()
    }

    fun getBackupWarningState(): Boolean {
        return sharedPreferences.getBoolean(SHOW_BACKUP_WARN, true)
    }

    fun updateBackupWarningState(state: Boolean) {
        sharedPreferences.edit { putBoolean(SHOW_BACKUP_WARN, state) }
    }

    override fun uncaughtException(t: Thread, e: Throwable) {
        val exceptionMessage = Log.getStackTraceString(e)
        val threadName = t.name
        Log.e(TAG, "Error on thread $threadName:\n $exceptionMessage")
        val intent = Intent(this, CrashHandleActivity::class.java).apply {
            putExtra("exception_message", exceptionMessage)
            putExtra("thread", threadName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
        exitProcess(10)
    }
}
