package io.github.ccch1mneyyy.dsh_app.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.ccch1mneyyy.dsh_app.runtime.RootAccess
import io.github.ccch1mneyyy.dsh_app.runtime.RootMode
import java.io.File

/**
 * 用 root 的 `screencap` 取一帧画面，不经过无障碍服务。
 *
 * 这是「识别也能不用无障碍」的一半：截图走 uid 0，读回来后解成 Bitmap。
 * 另一半是元素树——那需要 `uiautomator dump` 或无障碍的 `rootInActiveWindow`，
 * Android 没有给 shell 用户公开的「读任意窗口节点」接口，所以树暂时只能走无障碍。
 *
 * 只在没有无障碍服务、或者 [RootCapture.usable] 为真时才会被用到；
 * 走 root 时每帧会多一个进程启动（约 100–200 ms）和一次文件读写。
 */
object RootCapture {
    private const val TIMEOUT_MS = 12_000L
    private const val NAME = "dsh-cap.png"

    /** 上次失败的时刻：短时间内的重复调用不再等 su，直接回落到无障碍。 */
    @Volatile private var lastFailureAt = 0L
    private const val FAIL_BACKOFF_MS = 5_000L

    fun usable(context: Context): Boolean = try {
        RootAccess.mode(context) != RootMode.OFF &amp;&amp;
            RootAccess.lastProbe(context)?.available == true
    } catch (_: Exception) {
        false
    }

    /**
     * 拍一帧。[display] 0 表示主屏；`-d &lt;id&gt;` 可以拍别的虚拟屏。
     * 返回 null 表示拿不到（无 root、超时、编码失败、或刚失败过）。
     */
    fun capture(context: Context, display: Int = 0): Bitmap? {
        if (!usable(context)) return null
        // A device that just failed (secure window, no screencap, su timeout) must not pay the
        // process spawn again on every frame: the caller falls back to the accessibility path.
        val now = System.currentTimeMillis()
        if (now - lastFailureAt &lt; FAIL_BACKOFF_MS) return null
        val out = File(context.cacheDir, NAME)
        try {
            out.delete()
            // -p 是 PNG 直出；不指定会写到一个不可用的流。写到 app 缓存目录，
            // 由 uid 0 写、app 读，所以最后要放开读权限。
            val line = "screencap -p -d $display " + RootAccess.quote(out.absolutePath) +
                " &amp;&amp; chmod 0644 " + RootAccess.quote(out.absolutePath)
            RootAccess.run(context, line, TIMEOUT_MS) ?: run {
                lastFailureAt = now
                return null
            }
            if (!out.isFile || out.length() &lt;= 0L) {
                lastFailureAt = now
                return null
            }
            return BitmapFactory.decodeFile(out.absolutePath) ?: run {
                lastFailureAt = now
                null
            }
        } catch (_: Exception) {
            lastFailureAt = now
            return null
        } finally {
            out.delete()
        }
    }
}