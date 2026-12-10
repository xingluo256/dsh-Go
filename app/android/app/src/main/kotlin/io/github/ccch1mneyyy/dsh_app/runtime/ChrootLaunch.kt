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
        /** The app's own pid; the launcher exits the tree when this process is gone. */
        appPid: Int,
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
            append("U=").append(quote(rootPath.substringAfterLast('/'))).append('\n')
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
            // Run the engine in the background so this script stays alive as its supervisor.
            // The app's own pid is watched here: a tree that outlives the app keeps its port and
            // its mounts, and the next start would stack a second engine on top of it. When the
            // app is gone, or the engine exits on its own, everything still rooted in this tree
            // is killed and the mounts are undone before this script returns.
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
            // `(` inside a case pattern is syntax, so both deletable names are built once and
            // quoted; matching stays a glob on the whole string.
            append("  D=\"\$R (deleted)\"\n")
            append("  T=\"/files/runtime/\$U\"\n")
            append("  TD=\"\$T (deleted)\"\n")
            append("  case \"\$r\" in \"\$R\"|\"\$D\"|*\"\$T\"|*\"\$TD\")\n")
            append("    kill -9 \"\$pid\" 2>/dev/null\n")
            append("    ;;\n")
            append("  esac\n")
            append("done\n")
            append("wait \"\$WPID\" 2>/dev/null\n")
            append("code=\$?\n")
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
     * Ends every process whose root is this tree, whatever its uid, and undoes the mounts.
     * The app-uid sweep ([DshProcess.reapStrays]) cannot see a chroot tree: those processes
     * run as uid 0, so a start that only trusts that sweep happily launches a second copy
     * while the first keeps running.
     *
     * Matching is by suffix, not by an exact path compare: Android reports a tree that survived
     * an uninstall/reinstall as `/data/user/0/<uuid>==deleted==/files/runtime/rootfs (deleted)`,
     * and an exact compare against the current canonical path never matches those. Left alone
     * they keep listening on their ports and holding their mounts across reinstalls.
     *
     * Returns the number of processes ended, or **null when the root command never ran** (su
     * refused, timed out, or no template). The caller must treat null as "unknown, not zero":
     * silently reporting 0 would make a failed sweep look like an empty tree.
     */
    fun stopLeftovers(context: Context, rootfs: File): Int? {
        val root = try { rootfs.canonicalPath } catch (_: Exception) { rootfs.absolutePath }
        val script = File(RootAccess.scriptDirectory(context), "chroot-cleanup.sh")
        val text = buildString {
            append("#!/system/bin/sh\n")
            append("R=").append(quote(root)).append('\n')
            // Both a live and a `(deleted)` tree end with this tail; specific enough that another
            // app's own rootfs (proot-distro keeps one under a different name) never matches.
            append("T=/files/runtime/").append(rootfs.name).append("\n")
            append("D=").append(quote("$root (deleted)")).append("\n")
            append("TD=\"/files/runtime/").append(rootfs.name).append(" (deleted)\"\n")
            append("n=0\n")
            append("# Anything still running inside the tree keeps its mounts busy: end it first.\n")
            append("for p in /proc/[0-9]*; do\n")
            append("  pid=\${p#/proc/}\n")
            append("  [ \"\$pid\" = \"\$\$\" ] && continue\n")
            append("  r=\$(readlink \"\$p/root\" 2>/dev/null)\n")
            append("  case \"\$r\" in\n")
            append("    \"\$R\"|\"\$D\"|*\"\$T\"|*\"\$TD\")\n")
            append("      n=\$((n+1))\n")
            append("      kill -9 \"\$pid\" 2>/dev/null\n")
            append("      ;;\n")
            append("  esac\n")
            append("done\n")
            append("for g in /dev/shm /sys/fs/selinux /dev/stdout /dev/stderr /dev/stdin /dev/fd ")
            append("+ \"/dev/random /dev /proc /sys /system /apex /sdcard /storage\"; do\n")
            append("  umount \"\$R\$g\" 2>/dev/null\n")
            append("done\n")
            append("echo \"cleaned=\$n\"\n")
            append("exit 0\n")
        }
        val dir = RootAccess.scriptDirectory(context)
        dir.mkdirs()
        script.writeText(text)
        script.setExecutable(true, true)
        val out = RootAccess.run(context, "/system/bin/sh " + quote(script.path), 15_000L) ?: return null
        return Regex("cleaned=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** How many processes still hold the tree; a cheap read for the settings page. */
    fun holdCount(context: Context, rootfs: File): Int = try {
        val root = try { rootfs.canonicalPath } catch (_: Exception) { rootfs.absolutePath }
        val out = RootAccess.run(
            context,
            buildString {
                append("n=0; R=").append(quote(root)).append("; ")
                // A `(` outside quotes is shell syntax even inside a case pattern, so every
                // pattern that may end in ` (deleted)` is assembled from variables.
                append("D=\"\$R\"; TD=\"\$R (deleted)\"; ")
                append("SFX=\"*/files/runtime/").append(rootfs.name).append("\"; ")
                append("SFD=\"\$SFX (deleted)\"; ")
                append("for p in /proc/[0-9]*; do ")
                append("r=\$(readlink \"\$p/root\" 2>/dev/null); ")
                append("case \"\$r\" in \"\$D\"|\"\$TD\"|\"\$SFX\"|\"\$SFD\") n=\$((n+1));; esac; ")
                append("done; echo \"n=\$n\"")
            },
            8_000L,
        ) ?: ""
        // The whole line above is validated as shell by hand; this keeps the parse honest.
        Regex("n=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    } catch (_: Exception) {
        0
    }

    class Unsupported(val reason: String) : IllegalArgumentException("chroot: unsupported launch ($reason)")
}