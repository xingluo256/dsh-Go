package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * How this app may ask the system for uid 0.
 *
 * Off by default: without a selection every launch stays on the unprivileged paths (PRoot,
 * tawcroot, Direct). [AUTO] runs `su -c '<command>'`. [CUSTOM] runs the person's own template
 * with `{cmd}` (or `$CMD`) replaced by the single-quoted command — Magisk `su`, `sudo`,
 * KernelSU's `ksud`, or a wrapper script.
 */
enum class RootMode(val wire: String) {
    OFF("off"),
    AUTO("auto"),
    CUSTOM("custom");

    companion object {
        fun parse(value: String?): RootMode = values().firstOrNull { it.wire == value } ?: OFF
    }
}

/** The stored choice plus what one probe of it said. */
data class RootState(
    val mode: RootMode,
    val template: String,
    val available: Boolean,
    /** `ok`, `off`, `notRooted`, `denied`, `timeout`, `noCommand`, `badTemplate`. */
    val detail: String,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "mode" to mode.wire,
        "template" to template,
        "available" to available,
        "detail" to detail,
    )
}

/**
 * Persistence and the one probe behind 「Root 权限」. Nothing here runs a guest command:
 * callers hand it an already-escaped shell line and get the host argv that raises it to 0.
 */
object RootAccess {
    const val DEFAULT_TEMPLATE = "su -c {cmd}"
    private const val PREFS = "dsh-root"
    private const val KEY_MODE = "rootMode"
    private const val KEY_TEMPLATE = "rootTemplate"
    private const val KEY_CHROOT = "chrootEngine"
    private const val KEY_FULL_DEVICE = "chrootFullDevice"
    private const val KEY_CHROOT_FAILED = "chrootEngineFailedRuntime"
    private const val KEY_DETAIL = "rootDetail"
    private const val KEY_AVAILABLE = "rootAvailable"
    private const val KEY_CHROOT_BIN = "rootHasChroot"
    /** A `su` prompt that never answers must not hold a start for longer than this. */
    private const val PROBE_TIMEOUT_MS = 8_000L

    @Volatile private var cached: RootState? = null

    /** `command -v chroot || command -v busybox`, cached per mode/template. */
    @Volatile private var cachedChrootBinary: Pair<String, Boolean>? = null

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(context: Context): RootMode = RootMode.parse(prefs(context).getString(KEY_MODE, null))

    fun template(context: Context): String =
        prefs(context).getString(KEY_TEMPLATE, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_TEMPLATE

    /** The chroot launch switch: saved here so the settings page, a start and a restart agree. */
    fun chrootSaved(context: Context): Boolean = prefs(context).getBoolean(KEY_CHROOT, false)

    @Synchronized fun setChrootSaved(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CHROOT, enabled).apply()
    }

    /**
     * Whether the chroot tree binds the whole device (`/data`, `/storage`, `/mnt`, vendor
     * partitions). On, the Linux side sees and can modify every path the kernel exposes; off,
     * only the phone's shared storage is reachable. Only meaningful with the chroot launch.
     */
    fun fullDeviceSaved(context: Context): Boolean = prefs(context).getBoolean(KEY_FULL_DEVICE, false)

    @Synchronized fun setFullDeviceSaved(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FULL_DEVICE, enabled).apply()
    }

    /** Runtime version the chroot launch never got DSH up with; null means no failure on record. */
    fun chrootFailedRuntime(context: Context): String? =
        prefs(context).getString(KEY_CHROOT_FAILED, null)?.takeIf { it.isNotBlank() }

    @Synchronized fun markChrootFailed(context: Context, runtimeVersion: String) {
        prefs(context).edit().putString(KEY_CHROOT_FAILED, runtimeVersion).apply()
    }

    /** An explicit on/off clears the failure so turning it back on tries once more. */
    @Synchronized fun clearChrootFailed(context: Context) {
        prefs(context).edit().remove(KEY_CHROOT_FAILED).apply()
    }

    @Synchronized fun setMode(context: Context, mode: RootMode) {
        prefs(context).edit().putString(KEY_MODE, mode.wire).apply()
        cached = null
        cachedChrootBinary = null
    }

    @Synchronized fun setTemplate(context: Context, template: String) {
        prefs(context).edit().putString(KEY_TEMPLATE, template.trim().ifEmpty { DEFAULT_TEMPLATE }).apply()
        cached = null
        cachedChrootBinary = null
    }

    /**
     * Whether the host has a `chroot` (or busybox) reachable through the current root command.
     * [probe] false only reads what the last probe stored: a status read must never spawn `su`.
     */
    @Synchronized fun hasChroot(context: Context, probe: Boolean = false): Boolean {
        val current = mode(context)
        if (current == RootMode.OFF) return false
        val templateText = template(context)
        val key = "${current.wire}\u0000$templateText"
        cachedChrootBinary?.let { if (it.first == key) return it.second }
        if (!probe) return prefs(context).getBoolean(KEY_CHROOT_BIN, false)
        val out = run(context, "command -v chroot || command -v busybox", 6_000L) ?: ""
        val found = out.lineSequence().any { it.trim().isNotEmpty() }
        cachedChrootBinary = key to found
        prefs(context).edit().putBoolean(KEY_CHROOT_BIN, found).apply()
        return found
    }

    /** The last probe, without running one: status reads must never spawn `su`. */
    fun lastProbe(context: Context): RootState? {
        cached?.let { return it }
        // A probe from an earlier run survives in prefs, so a restart does not look "not rooted".
        val current = mode(context)
        if (current == RootMode.OFF) return RootState(current, template(context), false, "off")
        val detail = prefs(context).getString(KEY_DETAIL, null) ?: return null
        val available = prefs(context).getBoolean(KEY_AVAILABLE, false)
        return RootState(current, template(context), available, detail)
    }

    /**
     * The stored choice and whether it actually reaches uid 0. [force] re-probes; the result is
     * cached per mode and template, so the settings page and a start share one `su` call.
     */
    @Synchronized fun state(context: Context, force: Boolean = false): RootState {
        val current = mode(context)
        val templateText = template(context)
        val hit = cached
        if (!force && hit != null && hit.mode == current && hit.template == templateText) return hit
        val result = when (current) {
            RootMode.OFF -> RootState(current, templateText, false, "off")
            else -> probe(context, current, templateText)
        }
        cached = result
        // Persist the answer: a later launch and the settings page read it without another `su`.
        prefs(context).edit()
            .putString(KEY_DETAIL, result.detail)
            .putBoolean(KEY_AVAILABLE, result.available)
            .apply()
        return result
    }

    private fun probe(context: Context, mode: RootMode, templateText: String): RootState {
        val argv = command(context, "/system/bin/id -u")
            ?: return RootState(mode, templateText, false, "badTemplate")
        return try {
            val process = ProcessBuilder(argv).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { reader ->
                val text = StringBuilder()
                val deadline = System.nanoTime() + PROBE_TIMEOUT_MS * 1_000_000L
                while (System.nanoTime() < deadline) {
                    if (reader.ready()) {
                        val chunk = CharArray(256)
                        val read = reader.read(chunk)
                        if (read < 0) break
                        text.append(chunk, 0, read)
                        if (text.contains('\n')) break
                    } else if (!process.isAlive) {
                        break
                    } else {
                        Thread.sleep(20)
                    }
                }
                text.toString()
            }
            val finished = process.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return RootState(mode, templateText, false, "timeout")
            }
            val uid = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            when {
                uid == "0" -> RootState(mode, templateText, true, "ok")
                uid == null -> RootState(mode, templateText, false, "denied")
                uid.contains("not found") || uid.contains("inaccessible") ->
                    RootState(mode, templateText, false, "noCommand")
                else -> RootState(mode, templateText, false, "notRooted")
            }
        } catch (_: Exception) {
            RootState(mode, templateText, false, "denied")
        }
    }

    /**
     * Host argv for one already-escaped shell line, or null when the choice is off or the
     * template has nowhere to put the command. A template without `{cmd}` / `$CMD` is refused
     * rather than appended to, so nothing else can end up running as root by accident.
     */
    fun command(context: Context, shellLine: String): List<String>? {
        val current = mode(context)
        if (current == RootMode.OFF) return null
        val templateText = template(context)
        val quoted = quote(shellLine)
        val line = when {
            templateText.contains("{cmd}") -> templateText.replace("{cmd}", quoted)
            templateText.contains("\$CMD") -> templateText.replace("\$CMD", quoted)
            else -> return null
        }
        return listOf("/system/bin/sh", "-c", line)
    }

    /** Single-quote for the Android shell; an embedded quote is closed and re-opened. */
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Runs one shell line as root and returns its combined output, or null when it never ran. */
    fun run(context: Context, shellLine: String, timeoutMs: Long = 20_000L): String? {
        val argv = command(context, shellLine) ?: return null
        return try {
            val process = ProcessBuilder(argv).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                null
            } else {
                text
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Where the chroot launcher's pages live: root reads them through the same inode. */
    fun scriptDirectory(context: Context): File =
        File(context.filesDir, "root-launch").apply { mkdirs() }
}