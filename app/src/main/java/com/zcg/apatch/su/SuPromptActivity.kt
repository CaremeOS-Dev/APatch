package com.zcg.apatch.su

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.zcg.apatch.APApplication
import com.zcg.apatch.ui.LocalUiMode
import com.zcg.apatch.ui.UiMode
import com.zcg.apatch.ui.theme.APatchAppTheme
import com.zcg.apatch.ui.theme.apatch.APatchTheme
import com.zcg.apatch.ui.theme.readAppThemeSettings
import com.zcg.apatch.util.AutofillCompat
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * su 请求确认弹窗 —— 跟随应用自己的 UI 主题（APatch / Miuix），不再用固定的
 * Material 3 Expressive 深紫配色。适配 320x360 dp @ 320dpi。
 *
 * 视觉（APatch 模式，Z9 当前使用）：
 *   - 浅色画布上的白色 20dp 圆角卡片（1dp 细描边 + 轻阴影），深色模式自动切到
 *     obsidian surface；颜色全部取自 APatchTheme.colors（accent 跟随用户选的
 *     custom_color，本机是 teal）。
 *   - 应用图标放在 accentSubtle 圆角方砖里；「请求超级用户权限」是 accent 的
 *     色块小标签；进度条 / 开关用 accent，最后 3 秒转 warning 橙。
 *   - 按钮沿用 APatchButton 的语汇：允许 = accent 填充 14dp 圆角，拒绝 =
 *     surfaceVariant 底 + 细描边；文案用应用字体（本机为系统手写体）。
 *   - Miuix 模式（ui_mode=miuix）时取 MiuixTheme.colorScheme，同样的结构。
 *
 * 320x360 是这块表的实际可用高度，字号 10~16sp、上下 padding 合计 24dp，
 * 避免在小屏上被裁掉按钮。
 *
 * 交互：内核最多等 SU_PROMPT_TIMEOUT_MS(10s)，倒计时抢在它前面到 0；
 * 到 0 按设置里的「超时动作」自动裁决，且【不记住】。记住只发生在用户主动
 * 点「允许/拒绝」且「记住选择」打开时。
 */
class SuPromptActivity : AppCompatActivity() {
    /** 320x360 @320dpi 上按 200dpi 渲染（详见 ScreenDensity）。系统密度不变。 */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.zcg.apatch.ui.theme.ScreenDensity.wrap(newBase))
    }

    // The dialog contains a Switch, whose ContentDataType semantics reach Compose's
    // autofill listener; on ROMs without the autofill service that lookup is null and
    // Compose throws. See AutofillCompat.
    override fun getSystemServiceName(serviceClass: Class<*>): String? =
        AutofillCompat.serviceName(serviceClass, super.getSystemServiceName(serviceClass))

    override fun getSystemService(name: String): Any? =
        AutofillCompat.service(this, name, super.getSystemService(name))

    companion object {
        const val EXTRA_PID = "pid"
        const val EXTRA_UID = "uid"
        const val EXTRA_SCONTEXT = "scontext"
        const val EXTRA_COMM = "comm"

        /** 内核侧记录最多存活 10s，留 1s 余量回执。 */
        internal const val COUNTDOWN_SECONDS = 9
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setBackgroundBlurRadius(72)
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
        window.setDimAmount(0.45f)

        val pid = intent.getIntExtra(EXTRA_PID, -1)
        val uid = intent.getIntExtra(EXTRA_UID, -1)
        val scontext = intent.getStringExtra(EXTRA_SCONTEXT) ?: ""
        val comm = intent.getStringExtra(EXTRA_COMM) ?: ""

        if (pid < 0) {
            finish()
            return
        }

        val label = SuDecisionStore.labelForUid(this, uid)
        val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull() ?: ""
        val icon = loadIcon(pkg)
        val timeoutAllows = SuPromptPrefs.timeoutAllows(this)
        val countdown = SuPromptPrefs.countdownSeconds(this)

        setContent {
            val settings = remember { readAppThemeSettings(APApplication.sharedPreferences) }
            APatchAppTheme(settings) {
                val palette = if (LocalUiMode.current == UiMode.Miuix) {
                    val m = MiuixTheme.colorScheme
                    PromptPalette(
                        card = m.surface,
                        text = m.onSurface,
                        textSecondary = m.onSurface.copy(alpha = 0.64f),
                        textTertiary = m.onSurface.copy(alpha = 0.45f),
                        accent = m.primary,
                        onAccent = m.onPrimary,
                        accentSubtle = m.primary.copy(alpha = 0.12f),
                        accentBorder = m.primary.copy(alpha = 0.30f),
                        track = m.onSurface.copy(alpha = 0.10f),
                        border = m.onSurface.copy(alpha = 0.12f),
                        warn = m.error,
                        scrim = ComposeColor(0x66000000),
                    )
                } else {
                    val c = APatchTheme.colors
                    PromptPalette(
                        card = c.surface,
                        text = c.textPrimary,
                        textSecondary = c.textSecondary,
                        textTertiary = c.textTertiary,
                        accent = c.accent,
                        onAccent = c.onAccent,
                        accentSubtle = c.accentSubtle,
                        accentBorder = c.accentBorder,
                        track = c.surfaceVariant,
                        border = c.borderStrong,
                        warn = c.warning,
                        scrim = c.scrim,
                    )
                }
                SuPromptCard(
                    palette = palette,
                    label = label,
                    pkg = pkg,
                    comm = comm,
                    pid = pid,
                    uid = uid,
                    icon = icon,
                    timeoutAllows = timeoutAllows,
                    countdownSeconds = countdown,
                    onAllow = { remember ->
                        if (remember) SuDecisionStore.allowAlways(pid, uid, scontext, pkg)
                        else SuDecisionStore.allowOnce(pid)
                        finish()
                    },
                    onDeny = { remember ->
                        if (remember) SuDecisionStore.deny(pid) else SuDecisionStore.denyOnce(pid)
                        finish()
                    },
                    onTimeout = {
                        if (timeoutAllows) SuDecisionStore.allowOnce(pid)
                        else SuDecisionStore.denyOnce(pid)
                        finish()
                    }
                )
            }
        }
    }

    private fun loadIcon(pkg: String): Drawable? = try {
        if (pkg.isEmpty()) null else packageManager.getApplicationIcon(pkg)
    } catch (_: Exception) {
        null
    }

    override fun onBackPressed() {
        // 返回键 = 只拒绝这一次，避免误触永久拉黑
        val pid = intent.getIntExtra(EXTRA_PID, -1)
        if (pid >= 0) SuDecisionStore.denyOnce(pid)
        super.onBackPressed()
    }
}

private data class PromptPalette(
    val card: ComposeColor,
    val text: ComposeColor,
    val textSecondary: ComposeColor,
    val textTertiary: ComposeColor,
    val accent: ComposeColor,
    val onAccent: ComposeColor,
    val accentSubtle: ComposeColor,
    val accentBorder: ComposeColor,
    val track: ComposeColor,
    val border: ComposeColor,
    val warn: ComposeColor,
    val scrim: ComposeColor,
)

@Composable
private fun SuPromptCard(
    palette: PromptPalette,
    label: String,
    pkg: String,
    comm: String,
    pid: Int,
    uid: Int,
    icon: Drawable?,
    timeoutAllows: Boolean,
    countdownSeconds: Int,
    onAllow: (remember: Boolean) -> Unit,
    onDeny: (remember: Boolean) -> Unit,
    onTimeout: () -> Unit,
) {
    var remaining by remember { mutableIntStateOf(countdownSeconds) }
    var remember by remember { mutableStateOf(true) }

    LaunchedEffect(pid) {
        while (remaining > 0) {
            delay(1000)
            remaining -= 1
        }
        onTimeout()
    }

    val shape = RoundedCornerShape(20.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.scrim),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .clip(shape)
                .background(palette.card)
                .border(1.dp, palette.border, shape)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // ---- 应用图标：APatch 卡片里的 accentSubtle 圆角方砖 --------------------
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(palette.accentSubtle),
                contentAlignment = Alignment.Center
            ) {
                val bmp = remember(icon) { icon?.toBitmap(96, 96)?.asImageBitmap() }
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(30.dp)
                    )
                } else {
                    Text("?", fontSize = 18.sp, color = palette.accent, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = label,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = if (pkg.isNotEmpty()) pkg else "uid=$uid",
                fontSize = 10.sp,
                color = palette.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // ---- 用途标签：accent 色块小标签（同 APatch 的 tonal chip） --------------
            Spacer(Modifier.height(7.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accentSubtle)
                    .border(1.dp, palette.accentBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "请求超级用户权限",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accent
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = buildString {
                    append("PID $pid")
                    if (comm.isNotBlank()) append(" · $comm")
                },
                fontSize = 10.sp,
                color = palette.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // ---- 倒计时：accent 进度，最后 3 秒转 warning --------------------------
            Spacer(Modifier.height(8.dp))
            val barColor = if (remaining <= 3) palette.warn else palette.accent
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(palette.track)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(remaining / countdownSeconds.toFloat().coerceAtLeast(1f))
                        .height(4.dp)
                        .background(barColor)
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "$remaining 秒后自动" + if (timeoutAllows) "允许" else "拒绝",
                fontSize = 10.sp,
                color = palette.textSecondary
            )

            // ---- 记住选择 ----------------------------------------------------------
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "记住我的选择",
                    fontSize = 12.sp,
                    color = palette.text
                )
                PromptSwitch(
                    checked = remember,
                    onCheckedChange = { remember = it },
                    accent = palette.accent,
                    onAccent = palette.onAccent,
                    track = palette.track,
                    border = palette.border
                )
            }

            // ---- 按钮：APatchButton 语汇（Primary 填充 / Secondary 描边） -----------
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PromptButton(
                    text = "拒绝",
                    onClick = { onDeny(remember) },
                    modifier = Modifier.weight(1f),
                    container = palette.track,
                    contentColor = palette.text,
                    borderColor = palette.border
                )
                PromptButton(
                    text = "允许",
                    onClick = { onAllow(remember) },
                    modifier = Modifier.weight(1f),
                    container = palette.accent,
                    contentColor = palette.onAccent,
                    borderColor = null
                )
            }
        }
    }
}

@Composable
private fun PromptButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    container: ComposeColor,
    contentColor: ComposeColor,
    borderColor: ComposeColor?,
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(container, shape)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier)
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = contentColor
        )
    }
}

@Composable
private fun PromptSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    accent: ComposeColor,
    onAccent: ComposeColor,
    track: ComposeColor,
    border: ComposeColor,
) {
    Box(
        modifier = Modifier
            .size(width = 46.dp, height = 26.dp)
            .clip(CircleShape)
            .background(if (checked) accent else track, CircleShape)
            .border(1.dp, if (checked) ComposeColor.Transparent else border, CircleShape)
            .clickable { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .padding(start = if (checked) 22.dp else 3.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(if (checked) onAccent else ComposeColor.White, CircleShape)
        )
    }
}
