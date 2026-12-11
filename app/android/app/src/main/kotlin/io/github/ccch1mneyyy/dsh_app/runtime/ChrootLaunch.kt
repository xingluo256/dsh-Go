package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * The chroot launch: the same prepared command as PRoot, raised to uid 0 and run inside a real
 * chroot instead of PRoot's ptrace path translation. No `--link2symlink`, no syscall rewriting:
 * hard links are real, `stat`/`rename`/`link` behave as on a desktop, and package installs stop
 * paying PRoot's per-syscall cost.
 *
 * What it needs, all checked before a start:
 *  - the stored root choice actually reaches uid 0 ([RootAccess.state]);
 *  - a `chroot` (or busybox) on the host;
 *  - no PRoot fake hard links left in the tree (the same compatibility check Direct uses).
 *
 * Mounts are the manifest's binds (`/dev`, `/proc`, `/sys`, `/system`, `/apex`, phone storage).
 * They are undone before the tree is entered and again after it exits; a stale mount left by a
 * killed run is cleared by the same undo at the next start, so a crashed launch self-heals.
 */
object ChrootLaunch {
    /** Fallback reasons, reported through the same diagnostic field as Direct/tawcroot. */
    const val FAILED = "chrootFailed"
    const val UNAVAILABLE = "chrootUnavailable"
    const val NO_ROOT = "chrootNeedsRoot"
    const val NO_BINARY = "chrootNoBinary"
    const val INCOMPATIBLE = "chrootNeedsTidy"
    const val UNSUPPORTED = "chrootUnsupported"

    data class Plan(
        val argv: List<String>,
        val script: File,
        val cwd: File,
        /** Host environment for the launcher: PRoot's own variables are dropped, PATH/HOME reset. */
        val environment: Map<String, String>,
    )

    /**
     * Whether this device can run the tree under chroot right now; null when it can.
     * [probe] false only reads what the last probe stored.
     */
    fun unavailable(context: Context, root: RootState, probe: Boolean = true): String? = when {
        !root.available -> if (root.mode == RootMode.OFF) UNAVAILABLE else NO_ROOT
        !RootAccess.hasChroot(context, probe) -> NO_BINARY
        else -> null
    }

    /**
     * Turns the composed PRoot argv ([prootArgv], placeholders already expanded) into a launcher
     * script plus the host argv that runs it as root. Only the runtime's fixed proot prefix and
     * `-b host[:guest]` binds are understood; anything else is [Unsupported] and the caller
     * stays on PRoot.
     */
    fun prepare(
        context: Context,
        rootfs: File,
        prootArgv: List<String>,
        hostEnvironment: Map<String, String>,
        /** The app's own pid; the launcher ends the tree when this process is gone. */
        appPid: Int = 0,
        /** Bind /data, /storage, /mnt and the vendor partitions into the tree. */
        fullDevice: Boolean = false,
    ): Plan {
        val rootPath = rootfs.canonicalPath
        val envAt = prootArgv.indexOf("/usr/bin/env")
        if (envAt < 1 || prootArgv.first() != "${context.applicationInfo.nativeLibraryDir}/libproot.so") {
            throw Unsupported(UNSUPPORTED)
        }
        val tail = prootArgv.drop(envAt)
        if (tail.size < 3 || tail[1] != "-i") throw Unsupported(UNSUPPORTED)
        if (DirectLaunch.compatibilityReason(rootfs) != null) throw Unsupported(INCOMPATIBLE)

        val binds = mutableListOf<Pair<String, String>>()
        var at = 1
        while (at < envAt) {
            val arg = prootArgv[at++]
            val value = when {
                arg == "-b" || arg == "--bind" -> prootArgv.getOrNull(at++) ?: throw Unsupported(UNSUPPORTED)
                arg.startsWith("--bind=") -> arg.substringAfter('=')
                arg == "--kill-on-exit" || arg == "--link2symlink" || arg == "--sysvipc" || arg == "-L" ->
                    continue
                arg == "-0" || arg == "--rootfs=$rootPath" || arg.startsWith("--cwd=") ->
                    continue
                else -> throw Unsupported(UNSUPPORTED)
            }
            val parts = value.split(':')
            if (parts.size !in 1..2 || parts.any { !it.startsWith('/') }) throw Unsupported(UNSUPPORTED)
            val host = parts[0].trimEnd('/').ifEmpty { "/" }
            val guest = parts.getOrElse(1) { parts[0] }.trimEnd('/').ifEmpty { "/" }
            if (guest == "/") throw Unsupported(UNSUPPORTED)
            // The same-path alias bind (rootfs on itself) is a PRoot path trick: in a chroot the
            // tree already sits at the real path, so mounting it onto itself only adds noise.
            if (host == rootPath && guest == rootPath) continue
            binds += host to guest
        }

        val script = File(RootAccess.scriptDirectory(context), "chroot-launch.sh")
        val text = buildString {
            append("#!/system/bin/sh\n")
            append("# dsh-app chroot launcher — rewritten at every start; edits do not survive.\n")
            append("R=").append(quote(rootPath)).append('\n')
            append("UNDO=").append(quote(binds.asReversed().joinToString(" ") { it.second })).append('\n')
            append("undo() { for g in \$UNDO; do umount \"\$R\$g\" 2>/dev/null; done; }\n")
            append("if [ \"\${1:-}\" != __inner ]; then\n")
            append("  if command -v unshare >/dev/null 2>&1 && unshare -m true 2>/dev/null; then\n")
            append("    exec unshare -m /system/bin/sh \"\$0\" __inner\n")
            append("  fi\n")
            append("fi\n")
            // busybox-only devices have no standalone chroot; its applet takes the same arguments.
            append("if command -v chroot >/dev/null 2>&1; then CH=chroot; else CH='busybox chroot'; fi\n")
            // A previous run killed mid-flight can leave its mounts behind: clear them first.
            append("undo\n")
            append("cd ").append(quote("$rootPath/root")).append(" || exit 90\n")
            append("mkdir -p ").append(quote("$rootPath/root/workspace")).append(" 2>/dev/null\n")
            for ((host, guest) in binds) {
                append("mkdir -p ").append(quote("$rootPath$guest")).append(" 2>/dev/null\n")
                append("mount -o bind ").append(quote(host)).append(' ').append(quote("$rootPath$guest"))
                append(" 2>/dev/null\n")
            }
            // Full-device access: the tree runs as uid 0, so it can read every path the kernel
            // exposes. Binding them here is what makes that visible from inside the chroot —
            // without these, /data is the empty directory inside the rootfs and the agent sees
            // nothing while believing it has root. /data holds every app's private storage,
            // /storage and /mnt the SD card and vendor mounts, /vendor and /product the
            // system partitions. Each is best-effort: a path that does not exist on this
            // device just skips.
            if (fullDevice) {
                for (host in listOf("/data", "/storage", "/mnt", "/vendor", "/product", "/odm", "/metadata")) {
                    append("if [ -d ").append(quote(host)).append(" ]; then\n")
                    append("  mkdir -p ").append(quote("$rootPath$host")).append(" 2>/dev/null\n")
                    append("  mount -o bind ").append(quote(host)).append(' ').append(quote("$rootPath$host"))
                    append(" 2>/dev/null\n")
                    append("fi\n")
                }
            }
            // Run the engine in the background so this script stays alive as its supervisor.
            // Without this the tree outlives the app: the engine kept its port and its mounts,
            // and every later start stacked another one on top.
            if (appPid > 0) {
                append("APP=").append(appPid.toString()).append('\n')
                append("\$CH ").append(quote(rootPath))
                for (arg in tail) append(' ').append(quote(arg))
                append(" &\n")
                append("WPID=\$!\n")
                append("while kill -0 \"\$APP\" 2>/dev/null; do\n")
                append("  kill -0 \"\$WPID\" 2>/dev/null || break\n")
                append("  sleep 3\n")
                append("done\n")
                append("for p in /proc/[0-9]*; do\n")
                append("  pid=\${p#/proc/}\n")
                append("  [ \"\$pid\" = \"\$\$\" ] && continue\n")
                append("  r=\$(readlink \"\$p/root\" 2>/dev/null)\n")
                // A `(` outside quotes is shell syntax, so both deletable names come from vars.
                append("  D=\"\$R (deleted)\"\n")
                append("  U=").append(quote(rootfs.name)).append('\n')
                append("  T=\"/files/runtime/\$U\"\n")
                append("  TD=\"\$T (deleted)\"\n")
                append("  case \"\$r\" in \"\$R\"|\"\$D\"|*\"\$T\"|*\"\$TD\")\n")
                append("    kill -9 \"\$pid\" 2>/dev/null\n")
                append("    ;;\n")
                append("  esac\n")
                append("done\n")
                append("wait \"\$WPID\" 2>/dev/null\n")
                append("code=\$?\n")
            } else {
                append("\$CH ").append(quote(rootPath))
                for (arg in tail) append(' ').append(quote(arg))
                append('\n')
                append("code=\$?\n")
            }
            append("undo\n")
            append("exit \$code\n")
        }
        script.writeText(text)
        if (!script.setExecutable(true, true)) throw IOException("chroot launcher cannot be made executable")

        val shellLine = "/system/bin/sh " + quote(script.path)
        val argv = RootAccess.command(context, shellLine) ?: throw Unsupported(NO_ROOT)
        val env = hostEnvironment
            .filterKeys { !it.startsWith("PROOT_") && it != "LD_LIBRARY_PATH" }
            .toMutableMap()
        env["DSH_GO_RUNTIME_ROOT"] = rootPath
        env["DSH_GO_CHROOT"] = "1"
        env["PATH"] = "/system/bin:/system/xbin"
        env["HOME"] = "$rootPath/root"
        return Plan(argv, script, File(rootPath, "root"), env)
    }

    /** POSIX single-quote: an embedded quote is closed, escaped and re-opened. */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Signals one guest pid from the host; the pid came from the guest's own pid file. */
    fun signalRoot(context: Context, pid: Int, signal: String): Boolean {
        if (pid <= 0) return false
        val out = RootAccess.run(context, "kill -$signal $pid 2>&1", 6_000L)
        return out != null && !out.contains("No such process")
    }

    /**
     * Undoes the bind mounts and kills anything still holding the tree; safe to call when idle.
     *
     * Matching is by suffix, not an exact path compare: Android reports a tree that survived an
     * uninstall/reinstall as `<uuid>==deleted==/files/runtime/rootfs (deleted)`, which never
     * equals the current canonical path. Those leftovers keep their ports and mounts forever.
     */
    fun stopLeftovers(context: Context, rootfs: File) {
        val root = try { rootfs.canonicalPath } catch (_: Exception) { rootfs.absolutePath }
        val script = File(RootAccess.scriptDirectory(context), "chroot-cleanup.sh")
        val text = buildString {
            append("#!/system/bin/sh\n")
            append("R=").append(quote(root)).append('\n')
            append("D=\"").append(root.replace("\"", "\\\"")).append(" (deleted)\"\n")
            append("T=/files/runtime/").append(rootfs.name).append('\n')
            append("TD=\"\$T (deleted)\"\n")
            append("# Anything still running inside the tree keeps its mounts busy: end it first.\n")
            append("for p in /proc/[0-9]*; do\n")
            append("  pid=\${p#/proc/}\n")
            append("  [ \"\$pid\" = \"\$\$\" ] && continue\n")
            append("  r=\$(readlink \"\$p/root\" 2>/dev/null)\n")
            append("  case \"\$r\" in \"\$R\"|\"\$D\"|*\"\$T\"|*\"\$TD\")\n")
            append("    kill -9 \"\$pid\" 2>/dev/null\n")
            append("    ;;\n")
            append("  esac\n")
            append("done\n")
            append("for g in /dev/shm /sys/fs/selinux /dev/stdout /dev/stderr /dev/stdin /dev/fd "
                + "/dev/random /dev /proc /sys /system /apex /sdcard /storage /mnt /vendor /product /odm /metadata /data; do\n")
            append("  umount \"\$R\$g\" 2>/dev/null\n")
            append("done\n")
            append("exit 0\n")
        }
        val dir = RootAccess.scriptDirectory(context)
        dir.mkdirs()
        script.writeText(text)
        script.setExecutable(true, true)
        RootAccess.run(context, "/system/bin/sh " + quote(script.path), 15_000L)
    }

    class Unsupported(val reason: String) : IllegalArgumentException("chroot: unsupported launch ($reason)")
}