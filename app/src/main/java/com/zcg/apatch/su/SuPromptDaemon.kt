package com.zcg.apatch.su

import android.content.Context
import com.zcg.apatch.APApplication
import com.zcg.apatch.Natives
import com.zcg.apatch.util.getRootShell

/**
 * su 授权守护进程（`apd su-prompt`）——**唯一的**请求轮询者与弹窗发起者。
 *
 * 架构刻意只有一条链路，和 Magisk 一样：
 *
 * ```
 * 内核：非白名单 su → 写 PENDING → 挂住 execve
 * apd su-prompt：轮询 → am start SuPromptActivity（root 进程，不受后台启动限制）
 * Activity：用户点选 → suDecision
 * 内核：放行 / 拒绝
 * ```
 *
 * App 侧不轮询、不起前台服务：多一条链路只会让「谁在弹窗」变得不确定。
 * App 只负责（a）开关内核 flag，（b）启停这个守护进程。
 */
object SuPromptDaemon {
    private const val TAG = "SuPromptDaemon"
    // Must actually occur in the daemon's cmdline:
    //   /data/adb/apd --superkey <key> su-prompt --package <pkg> --uid <uid>
    // The old "apd su-prompt" never matched (--superkey sits between the two
    // words), so pkill left old daemons alive, pgrep always said "down" and
    // restore() retried 5 times, spawning a duplicate daemon per attempt.
    // The [s] keeps pgrep/pkill's own command line from matching the pattern.
    private const val MARKER = "[s]u-prompt --package"

    // Boot receiver (`su-prompt-boot`) and Application.onCreate
    // (`su-prompt-restore`) both call restore() within milliseconds right after
    // boot. Unserialized, their pkill/nohup sequences interleave and can leave
    // two daemons polling: one request then gets two dialogs. All daemon
    // lifecycle operations take this object's monitor so the last restart wins
    // and exactly one daemon remains.
    /** 守护进程是否在跑。 */
    @Synchronized
    fun isRunning(): Boolean = try {
        val out = getRootShell().newJob()
            .add("${APApplication.BUSYBOX_EXEC} pgrep -f \"$MARKER\" >/dev/null 2>&1 && echo up || echo down")
            .to(ArrayList(), null).exec().out.joinToString("")
        out.contains("up")
    } catch (_: Throwable) {
        false
    }

    /**
     * 恢复内核状态并确保守护进程在跑。开机 / App 启动 / 开关打开都走这里：
     * 内核的 su_prompt 标志是内存态，每次开机都得重新写一遍。
     */
    @Synchronized
    fun restore(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = APApplication.sharedPreferences ?: return false
        if (!prefs.getBoolean(SuPromptBootReceiver.KEY_SU_PROMPT_ENABLED, false)) return false

        return try {
            Natives.controlFeature("su_prompt", true)
            Natives.controlFeature("su_prompt_timeout", SuPromptPrefs.timeoutAllows(app))
            restart(app)
        } catch (t: Throwable) {
            false
        }
    }

    /** 重启：先杀旧的，再以 root 身份后台拉起一个新的。 */
    @Synchronized
    fun restart(context: Context): Boolean = try {
        val pkg = context.packageName
        val key = APApplication.superKey
        // pgrep/pkill/nohup/sleep from the bundled busybox: the vendor toybox is
        // restricted on the XTC Z11/Z12 ROMs.
        val bb = APApplication.BUSYBOX_EXEC
        getRootShell().newJob().add(
            "$bb pkill -f \"$MARKER\" 2>/dev/null; " +
                "$bb nohup ${APApplication.APD_PATH} --superkey '$key' su-prompt --package $pkg --uid ${android.os.Process.myUid()} " +
                ">/dev/null 2>&1 &",
            "$bb sleep 1",
            "$bb pgrep -f \"$MARKER\" >/dev/null 2>&1 && echo up || echo down"
        ).to(ArrayList(), null).exec().out.joinToString("").contains("up")
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun stop(): Boolean = try {
        getRootShell().newJob().add("${APApplication.BUSYBOX_EXEC} pkill -f \"$MARKER\" 2>/dev/null; true")
            .to(ArrayList(), null).exec()
        true
    } catch (_: Throwable) {
        false
    }
}
