package io.github.ccch1mneyyy.dsh_app.phone

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.runtime.RootAccess
import io.github.ccch1mneyyy.dsh_app.runtime.RootMode

/**
 * 手机操控的 root 注入：点击、滑动、文本、按键都走宿主 `input` 命令，不经过无障碍服务。
 *
 * 识别（读屏树、截图、OCR）仍然是无障碍的活：`input` 只能“动手”，看不见东西。所以这条通道
 * 是「除识别以外不用无障碍」——动作由 uid 0 注入，观察照旧。
 *
 * 开关与 [RootAccess] 的档位放在同一份 preferences（`dsh-root`）里：root 关掉时这里自动失效，
 * 不需要两处各关一次。每次动作前只读缓存结论，不在 UI 线程上起 `su`。
 */
object RootInput {
    private const val KEY_ENABLED = "rootInput"
    private const val TIMEOUT_MS = 8_000L

    fun saved(context: Context): Boolean =
        context.getSharedPreferences("dsh-root", Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setSaved(context: Context, enabled: Boolean) {
        context.getSharedPreferences("dsh-root", Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 开关开着、root 档位不是 off、并且上一次探测真的拿到了 uid 0。只读缓存，绝不在动作路径上起 su。 */
    fun usable(context: Context): Boolean = try {
        saved(context) &&
            RootAccess.mode(context) != RootMode.OFF &&
            RootAccess.lastProbe(context)?.available == true
    } catch (_: Exception) {
        false
    }

    fun tap(context: Context, x: Int, y: Int, long: Boolean = false): Boolean {
        if (x < 0 || y < 0) return false
        // `input swipe x y x y <ms>` 按住不动就是长按；短按用 tap。
        val line = if (long) "input swipe $x $y $x $y 700" else "input tap $x $y"
        return run(context, line)
    }

    fun swipe(context: Context, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 350): Boolean {
        val ms = durationMs.coerceIn(30L, 3_000L)
        return run(context, "input swipe $x1 $y1 $x2 $y2 $ms")
    }

    /** [input text] 的空格是 `%s`；单引号包起来，内嵌单引号按 POSIX 规则断开转义。 */
    fun text(context: Context, value: String): Boolean {
        if (value.isEmpty()) return true
        val escaped = value.replace(" ", "%s").replace("'", "'\\''")
        return run(context, "input text '$escaped'")
    }

    /** KEYCODE_BACK 4、HOME 3、APP_SWITCH 187、NOTIFICATION 83 等。 */
    fun key(context: Context, code: Int): Boolean = run(context, "input keyevent $code")

    /** 回车：输入法上屏、搜索框提交。 */
    fun enter(context: Context): Boolean = key(context, 66) || key(context, 160)

    private fun run(context: Context, line: String): Boolean = try {
        // RootAccess.run 走用户选的 su 模板；null 表示 su 没给答复，当作没执行。
        val out = RootAccess.run(context, line, TIMEOUT_MS)
        out != null && !out.contains("Error") && !out.contains("Exception")
    } catch (_: Exception) {
        false
    }
}

/** [PhoneAction.GlobalKey] 对应的 `input keyevent` 键值。 */
internal val PhoneAction.GlobalKey.keyCode: Int
    get() = when (this) {
        PhoneAction.GlobalKey.BACK -> 4
        PhoneAction.GlobalKey.HOME -> 3
        PhoneAction.GlobalKey.RECENTS -> 187
        PhoneAction.GlobalKey.NOTIFICATIONS -> 83
    }