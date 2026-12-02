package io.github.ccch1mneyyy.dsh_app.runtime

import android.system.Os
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Optional Root chroot launch: runs the same prepared Ubuntu rootfs and guest command
 * inside a private kernel mount namespace (`unshare -m` + `mount -o rprivate none /`)
 * with native `chroot`, then drops back to the app's own UID/GID/groups via Ubuntu's
 * `/usr/bin/setpriv`.
 *
 * Keeping the app's own UID/GID guarantees every newly created session, log and cache
 * file keeps identical ownership to PRoot/tawcroot so switching modes never breaks
 * permissions or loses user data. The private mount namespace also ensures all bind
 * mounts dissolve automatically when the engine process tree exits.
 */
object ChrootLaunch {
    /** Fallback reasons. */
    const val FAILED = "chrootFailed"
    const val UNSUPPORTED = "chrootUnsupported"
    const val TOOLS_UNAVAILABLE = "chrootToolsUnavailable"
    const val SETPRIV_MISSING = "chrootSetprivMissing"

    private const val AID_INET = 3003
    private const val AID_MEDIA_RW = 1023
    private const val AID_EVERYBODY = 9997

    /** Values in [scriptContent] may contain prepared guest credentials; never log it. */
    data class Plan(
        val argv: List<String>,
        val environment: Map<String, String>,
        val cwd: File,
        val scriptFile: File,
        val scriptContent: String,
        val mountPoints: List<File>,
        val identityDir: File,
        val passwdText: String,
        val groupText: String,
    )

    class Unsupported(reason: String) : IllegalArgumentException("chroot: unsupported launch ($reason)")

    /**
     * Fast synchronous availability check (never invokes `su` so status reads never
     * block or trigger a Root permission dialog, and KernelSU's hooked `su` does not
     * exist as a regular file on disk).
     */
    fun unavailable(rootfs: File? = null): String? {
        if (!File("/system/bin/sh").exists()) return TOOLS_UNAVAILABLE
        val hasToybox = File("/system/bin/toybox").exists()
        val hasChroot = hasToybox || File("/system/bin/chroot").exists()
        val hasUnshare = hasToybox || File("/system/bin/unshare").exists()
        val hasMount = hasToybox || File("/system/bin/mount").exists()
        if (!hasChroot || !hasUnshare || !hasMount) return TOOLS_UNAVAILABLE
        if (rootfs != null && rootfs.isDirectory && !File(rootfs, "usr/bin/setpriv").isFile) {
            return SETPRIV_MISSING
        }
        return null
    }

    /** Marker next to rootfs noting the last launch used chroot (survives sudden kills). */
    fun markerFile(rootfs: File): File = File(rootfs.canonicalFile.parentFile, "chroot.active")

    /**
     * Reads this process's supplementary groups from `/proc/self/status` and ensures
     * Android's `AID_INET` (3003) is included so network sockets work after dropping UID.
     */
    fun readProcessGroups(): List<Int> {
        val groups = linkedSetOf<Int>()
        runCatching {
            File("/proc/self/status").forEachLine { line ->
                if (line.startsWith("Groups:")) {
                    line.substringAfter(':').trim().split(Regex("\\s+")).forEach { token ->
                        token.toIntOrNull()?.let { if (it >= 0) groups += it }
                    }
                }
            }
        }
        groups += AID_INET
        return groups.toList()
    }

    /**
     * Maps the prepared PRoot command ([prootArgv], placeholders already expanded) onto
     * a private-namespace `chroot` + `setpriv` launch. Only the runtime's fixed binds,
     * the rootfs alias and phone storage are understood; anything else throws [Unsupported].
     */
    fun prepare(
        rootfs: String,
        nativeLibraryDir: String,
        prootArgv: List<String>,
        hostEnvironment: Map<String, String>,
        appUid: Int,
        appGid: Int,
        appGroups: List<Int>,
    ): Plan {
        if (!absolutePath(rootfs) || rootfs.lastIndexOf('/') == 0 || !absolutePath(nativeLibraryDir)) {
            throw Unsupported("path")
        }
        if (appUid < 0 || appGid < 0) throw Unsupported("uid")
        val prefix = listOf(
            "$nativeLibraryDir/libproot.so", "--kill-on-exit", "--link2symlink",
            "--sysvipc", "-L", "-0", "--rootfs=$rootfs", "--cwd=/root",
        )
        if (prootArgv.take(prefix.size) != prefix) throw Unsupported("prefix")
        val envAt = prootArgv.indexOf("/usr/bin/env")
        if (envAt < prefix.size || prootArgv.getOrNull(envAt + 1) != "-i" || envAt + 2 >= prootArgv.size) {
            throw Unsupported("command")
        }

        val fixed = setOf(
            "/dev",
            "/dev/urandom:/dev/random",
            "/proc",
            "/proc/self/fd:/dev/fd",
            "/proc/self/fd/0:/dev/stdin",
            "/proc/self/fd/1:/dev/stdout",
            "/proc/self/fd/2:/dev/stderr",
            "/sys",
            "$rootfs/var/lib/dsh-app/empty:/sys/fs/selinux",
            "$rootfs/var/lib/dsh-app/shm:/dev/shm",
            "/system",
            "/apex",
        )
        val remaining = fixed.toMutableSet()
        val guests = mutableSetOf<String>()
        var sdcardHost: String? = null
        var hasStorage = false
        var hasAlias = false

        var at = prefix.size
        while (at < envAt) {
            if (prootArgv[at] != "-b" || at + 1 >= envAt) throw Unsupported("bind")
            val value = prootArgv[at + 1]
            if (value in fixed) {
                if (!remaining.remove(value)) throw Unsupported("bind")
            } else {
                val parts = value.split(':')
                if (parts.size !in 1..2 || parts.any { !absolutePath(it) }) throw Unsupported("bind")
                val host = parts[0]
                val guest = parts.getOrElse(1) { host }
                val alias = host == rootfs && guest == rootfs
                if (!alias && guest != "/sdcard" && guest != "/storage") throw Unsupported("bind")
                if (!guests.add(guest)) throw Unsupported("bind")
                when {
                    alias -> hasAlias = true
                    guest == "/sdcard" -> sdcardHost = host
                    guest == "/storage" -> hasStorage = true
                }
            }
            at += 2
        }
        if (remaining.isNotEmpty()) throw Unsupported("bind")

        val guestArgv = prootArgv.drop(envAt)
        val runtimeDir = rootfs.substringBeforeLast('/')
        val identityDir = File("$runtimeDir/chroot-etc")
        val scriptFile = File("$runtimeDir/chroot-run.sh")
        val rootDir = File(rootfs)

        val mountPoints = mutableListOf(
            File(rootDir, "dev"),
            File(rootDir, "proc"),
            File(rootDir, "sys"),
            File(rootDir, "system"),
            File(rootDir, "apex"),
        )
        if (sdcardHost != null) mountPoints += File(rootDir, "sdcard")
        if (hasStorage) mountPoints += File(rootDir, "storage")
        if (hasAlias) mountPoints += File(rootDir, rootfs.removePrefix("/"))

        val basePasswd = runCatching { File(rootDir, "etc/passwd").readText() }.getOrDefault("")
        val baseGroup = runCatching { File(rootDir, "etc/group").readText() }.getOrDefault("")
        val passwdText = buildPasswd(basePasswd, appUid, appGid)
        val groupText = buildGroup(baseGroup, appGid, appGroups)

        val normalizedGroups = (appGroups + AID_INET).filter { it >= 0 }.distinct()
        val mediaGroups = (normalizedGroups + AID_MEDIA_RW).distinct()

        val scriptContent = buildScript(
            rootfs = rootfs,
            scriptPath = scriptFile.path,
            identityDirPath = identityDir.path,
            sdcardHost = sdcardHost,
            hasStorage = hasStorage,
            hasAlias = hasAlias,
            appUid = appUid,
            appGid = appGid,
            groups = normalizedGroups,
            mediaGroups = mediaGroups,
            guestArgv = guestArgv,
        )

        val environment = hostEnvironment.filterKeys { !it.startsWith("PROOT_") && it != "LD_LIBRARY_PATH" }
        val argv = listOf("su", "-c", "/system/bin/sh ${quote(scriptFile.path)}")
        return Plan(
            argv = argv,
            environment = environment,
            cwd = rootDir,
            scriptFile = scriptFile,
            scriptContent = scriptContent,
            mountPoints = mountPoints,
            identityDir = identityDir,
            passwdText = passwdText,
            groupText = groupText,
        )
    }

    /**
     * Creates empty mountpoint directories, temporary passwd/group overlays (outside rootfs),
     * and the 0600 launcher script using the app's own UID so rootfs never gains root-owned entries.
     */
    fun writePreparedFiles(plan: Plan) {
        for (dir in plan.mountPoints) {
            if (!Files.isSymbolicLink(dir.toPath()) && !dir.exists()) {
                dir.mkdirs()
            }
        }
        check(!Files.isSymbolicLink(plan.identityDir.toPath()) && (plan.identityDir.isDirectory || plan.identityDir.mkdirs())) {
            "chroot: cannot create ${plan.identityDir.name}"
        }
        val passwdFile = File(plan.identityDir, "passwd")
        if (!passwdFile.isFile || runCatching { passwdFile.readText() }.getOrNull() != plan.passwdText) {
            passwdFile.writeText(plan.passwdText)
        }
        val groupFile = File(plan.identityDir, "group")
        if (!groupFile.isFile || runCatching { groupFile.readText() }.getOrNull() != plan.groupText) {
            groupFile.writeText(plan.groupText)
        }
        plan.scriptFile.parentFile?.mkdirs()
        plan.scriptFile.writeText(plan.scriptContent)
        runCatching { Os.chmod(plan.scriptFile.path, 384) } // 0600
    }

    /**
     * Sends [signal] (e.g. `TERM` or `KILL`) via `su` only to processes owned by [appUid]
     * (excluding [excludePid]) whose `/proc/<pid>/environ` explicitly contains
     * `DSH_GO_RUNTIME_ROOT=<rootfsCanonical>`.
     *
     * Filtering by [appUid] with one `/system/bin/stat` call avoids forking per-process
     * across 1000+ unrelated system PIDs (completes in ~25 ms instead of timing out).
     */
    fun signalOwnedByRoot(
        rootfsCanonical: String,
        signal: String,
        pidHint: Int? = null,
        appUid: Int = Os.getuid(),
        excludePid: Int = android.os.Process.myPid(),
    ): Boolean {
        if (!absolutePath(rootfsCanonical)) return false
        if (signal != "TERM" && signal != "KILL") return false
        val rootQ = quote(rootfsCanonical)
        val hintLine = if (pidHint != null && pidHint > 1) {
            "try_kill $pidHint\n"
        } else ""
        val script = """
            ROOT=$rootQ
            SIG=$signal
            APP_UID=$appUid
            EXCL_PID=$excludePid
            MARKER="DSH_GO_RUNTIME_ROOT=${'$'}ROOT"
            matched() {
              [ -r "/proc/${'$'}1/environ" ] || return 1
              /system/bin/tr '\0' '\n' < "/proc/${'$'}1/environ" 2>/dev/null | /system/bin/grep -Fx "${'$'}MARKER" >/dev/null 2>&1
            }
            try_kill() {
              [ "${'$'}1" = "${'$'}EXCL_PID" ] && return 0
              [ "${'$'}1" = "$$" ] && return 0
              if matched "${'$'}1"; then
                /system/bin/kill "-${'$'}SIG" "${'$'}1" 2>/dev/null || true
              fi
            }
            $hintLine
            /system/bin/stat -c '%u %n' /proc/[0-9]* 2>/dev/null | while read u d; do
              [ "${'$'}u" = "${'$'}APP_UID" ] || continue
              p="${'$'}{d#/proc/}"
              try_kill "${'$'}p"
            done
        """.trimIndent()
        return runCatching {
            val proc = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
            proc.inputStream.use { it.readBytes() }
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            finished && proc.exitValue() == 0
        }.getOrDefault(false)
    }

    internal fun buildPasswd(base: String, appUid: Int, appGid: Int): String {
        val lines = base.lines().toMutableList()
        val hasUid = lines.any { line ->
            val parts = line.split(':')
            parts.size >= 3 && parts[2].toIntOrNull() == appUid
        }
        val sb = StringBuilder(base)
        if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
        if (!hasUid) {
            sb.append("dsh:x:").append(appUid).append(':').append(appGid).append(":root:/root:/bin/bash\n")
        }
        return sb.toString()
    }

    internal fun buildGroup(base: String, appGid: Int, appGroups: List<Int>): String {
        val existingGids = base.lines().mapNotNull { line ->
            val parts = line.split(':')
            if (parts.size >= 3) parts[2].toIntOrNull() else null
        }.toMutableSet()
        val sb = StringBuilder(base)
        if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
        val required = linkedMapOf(
            appGid to "dsh",
            AID_INET to "aid_inet",
            AID_MEDIA_RW to "aid_media_rw",
            AID_EVERYBODY to "aid_everybody",
        )
        for (g in appGroups) {
            if (g >= 0 && !required.containsKey(g)) required[g] = "aid_$g"
        }
        for ((gid, name) in required) {
            if (gid >= 0 && existingGids.add(gid)) {
                sb.append(name).append(":x:").append(gid).append(":dsh\n")
            }
        }
        return sb.toString()
    }

    private fun buildScript(
        rootfs: String,
        scriptPath: String,
        identityDirPath: String,
        sdcardHost: String?,
        hasStorage: Boolean,
        hasAlias: Boolean,
        appUid: Int,
        appGid: Int,
        groups: List<Int>,
        mediaGroups: List<Int>,
        guestArgv: List<String>,
    ): String {
        val r = quote(rootfs)
        val sc = quote(scriptPath)
        val idDir = quote(identityDirPath)
        val cmdLine = guestArgv.joinToString(" ") { quote(it) }
        val baseGroupsArg = if (groups.isEmpty()) "--clear-groups" else "--groups=${groups.joinToString(",")}"
        val mediaGroupsArg = "--groups=${mediaGroups.joinToString(",")}"

        val sb = StringBuilder()
        sb.appendLine("#!/system/bin/sh")
        sb.appendLine("set -e")
        sb.appendLine("if [ \"\$1\" != \"--in-ns\" ]; then")
        sb.appendLine("  exec /system/bin/unshare -m -- /system/bin/sh \"\$0\" --in-ns")
        sb.appendLine("fi")
        // Isolate mount propagation inside this private namespace; fail closed so host mounts are never touched.
        sb.appendLine("/system/bin/mount -o rprivate none / 2>/dev/null || /system/bin/mount -o rslave none /")
        sb.appendLine("ROOT=$r")
        // Private /dev tmpfs: create standard char devices with mknod (toybox mount -o bind
        // misclassifies char-dev-on-file as a loop mount) so host /dev is never touched.
        sb.appendLine("/system/bin/mount -t tmpfs -o mode=755,dev tmpfs \"\$ROOT/dev\"")
        sb.appendLine("umask 000")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/null\" c 1 3")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/zero\" c 1 5")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/full\" c 1 7")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/random\" c 1 9")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/urandom\" c 1 9")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/tty\" c 5 0")
        sb.appendLine("/system/bin/mknod -m 666 \"\$ROOT/dev/ptmx\" c 5 2")
        sb.appendLine("umask 022")
        sb.appendLine("/system/bin/chcon u:object_r:null_device:s0 \"\$ROOT/dev/null\" 2>/dev/null || true")
        sb.appendLine("/system/bin/chcon u:object_r:zero_device:s0 \"\$ROOT/dev/zero\" 2>/dev/null || true")
        sb.appendLine("/system/bin/chcon u:object_r:random_device:s0 \"\$ROOT/dev/random\" \"\$ROOT/dev/urandom\" 2>/dev/null || true")
        sb.appendLine("/system/bin/chcon u:object_r:ptmx_device:s0 \"\$ROOT/dev/ptmx\" 2>/dev/null || true")
        sb.appendLine("/system/bin/mkdir -p \"\$ROOT/dev/pts\" \"\$ROOT/dev/shm\"")
        sb.appendLine("if [ -d /dev/pts ]; then")
        sb.appendLine("  /system/bin/mount -o bind /dev/pts \"\$ROOT/dev/pts\" || true")
        sb.appendLine("fi")
        sb.appendLine("if [ -d \"\$ROOT/var/lib/dsh-app/shm\" ]; then")
        sb.appendLine("  /system/bin/mount -o bind \"\$ROOT/var/lib/dsh-app/shm\" \"\$ROOT/dev/shm\" || true")
        sb.appendLine("fi")
        sb.appendLine("/system/bin/ln -sf /proc/self/fd \"\$ROOT/dev/fd\"")
        sb.appendLine("/system/bin/ln -sf /proc/self/fd/0 \"\$ROOT/dev/stdin\"")
        sb.appendLine("/system/bin/ln -sf /proc/self/fd/1 \"\$ROOT/dev/stdout\"")
        sb.appendLine("/system/bin/ln -sf /proc/self/fd/2 \"\$ROOT/dev/stderr\"")
        // Standard system binds.
        sb.appendLine("/system/bin/mount -o bind /proc \"\$ROOT/proc\"")
        sb.appendLine("/system/bin/mount -o bind /sys \"\$ROOT/sys\"")
        sb.appendLine("if [ -d \"\$ROOT/sys/fs/selinux\" ] && [ -d \"\$ROOT/var/lib/dsh-app/empty\" ]; then")
        sb.appendLine("  /system/bin/mount -o bind \"\$ROOT/var/lib/dsh-app/empty\" \"\$ROOT/sys/fs/selinux\" || true")
        sb.appendLine("fi")
        sb.appendLine("if [ -d /system ] && [ -d \"\$ROOT/system\" ]; then")
        sb.appendLine("  /system/bin/mount -o bind /system \"\$ROOT/system\" || true")
        sb.appendLine("fi")
        sb.appendLine("if [ -d /apex ] && [ -d \"\$ROOT/apex\" ]; then")
        sb.appendLine("  /system/bin/mount -o bind /apex \"\$ROOT/apex\" || true")
        sb.appendLine("fi")
        // Ephemeral /etc/passwd and /etc/group overlays so ssh/git/whoami resolve the app UID without editing rootfs.
        sb.appendLine("ID_DIR=$idDir")
        sb.appendLine("if [ -f \"\$ID_DIR/passwd\" ] && [ -f \"\$ROOT/etc/passwd\" ]; then")
        sb.appendLine("  /system/bin/mount -o bind \"\$ID_DIR/passwd\" \"\$ROOT/etc/passwd\" || true")
        sb.appendLine("fi")
        sb.appendLine("if [ -f \"\$ID_DIR/group\" ] && [ -f \"\$ROOT/etc/group\" ]; then")
        sb.appendLine("  /system/bin/mount -o bind \"\$ID_DIR/group\" \"\$ROOT/etc/group\" || true")
        sb.appendLine("fi")

        // Phone shared storage (/sdcard & /storage) compatible with both app and global mount namespaces.
        sb.appendLine("GROUPS_ARG=${quote(baseGroupsArg)}")
        if (sdcardHost != null || hasStorage) {
            val hostSd = quote(sdcardHost ?: "/storage/emulated/0")
            sb.appendLine("SD_SRC=\"\"")
            sb.appendLine("for cand in $hostSd /mnt/user/0/emulated/0 /mnt/androidwritable/0/emulated/0; do")
            sb.appendLine("  if [ -d \"\$cand/Android\" ] || [ -d \"\$cand/Download\" ]; then")
            sb.appendLine("    SD_SRC=\"\$cand\"")
            sb.appendLine("    break")
            sb.appendLine("  fi")
            sb.appendLine("done")
            sb.appendLine("if [ -z \"\$SD_SRC\" ]; then")
            sb.appendLine("  for cand in $hostSd /mnt/user/0/emulated/0 /mnt/androidwritable/0/emulated/0; do")
            sb.appendLine("    if [ -d \"\$cand\" ] && [ -n \"\$(/system/bin/ls -A \"\$cand\" 2>/dev/null | /system/bin/head -n 1)\" ]; then")
            sb.appendLine("      SD_SRC=\"\$cand\"")
            sb.appendLine("      break")
            sb.appendLine("    fi")
            sb.appendLine("  done")
            sb.appendLine("fi")
            sb.appendLine("if [ -z \"\$SD_SRC\" ] && [ -d /data/media/0 ]; then")
            sb.appendLine("  SD_SRC=\"/data/media/0\"")
            sb.appendLine("  GROUPS_ARG=${quote(mediaGroupsArg)}")
            sb.appendLine("fi")
            sb.appendLine("if [ -z \"\$SD_SRC\" ] && [ -d $hostSd ]; then")
            sb.appendLine("  SD_SRC=$hostSd")
            sb.appendLine("fi")
            if (sdcardHost != null) {
                sb.appendLine("if [ -n \"\$SD_SRC\" ] && [ -d \"\$ROOT/sdcard\" ]; then")
                sb.appendLine("  /system/bin/mount -o bind \"\$SD_SRC\" \"\$ROOT/sdcard\" || true")
                sb.appendLine("fi")
            }
            if (hasStorage) {
                sb.appendLine("if [ -d \"\$ROOT/storage\" ]; then")
                sb.appendLine("  if [ \"\$SD_SRC\" = \"/storage/emulated/0\" ] && [ -d /storage ]; then")
                sb.appendLine("    /system/bin/mount -o rbind /storage \"\$ROOT/storage\" || true")
                sb.appendLine("  elif [ -n \"\$SD_SRC\" ]; then")
                sb.appendLine("    /system/bin/mount -t tmpfs -o mode=755 tmpfs \"\$ROOT/storage\" && /system/bin/mkdir -p \"\$ROOT/storage/emulated/0\" && /system/bin/mount -o bind \"\$SD_SRC\" \"\$ROOT/storage/emulated/0\" || true")
                sb.appendLine("  fi")
                sb.appendLine("fi")
            }
        }
        if (hasAlias) {
            sb.appendLine("if [ -d \"\$ROOT\$ROOT\" ]; then")
            sb.appendLine("  /system/bin/mount -o bind \"\$ROOT\" \"\$ROOT\$ROOT\" || true")
            sb.appendLine("fi")
        }
        sb.appendLine("/system/bin/rm -f $sc 2>/dev/null || true")
        sb.appendLine("cd \"\$ROOT\"")
        sb.appendLine("exec /system/bin/chroot \"\$ROOT\" /usr/bin/setpriv --reuid=$appUid --regid=$appGid \"\$GROUPS_ARG\" /bin/sh -c 'cd /root && exec \"\$@\"' -- $cmdLine")
        return sb.toString()
    }

    internal fun quote(value: String): String {
        if ('\u0000' in value || '\n' in value || '\r' in value) throw Unsupported("arg")
        return "'" + value.replace("'", "'\\''") + "'"
    }

    private fun absolutePath(value: String): Boolean =
        value.startsWith('/') && value != "/" &&
            value.none { it == ':' || it == '\n' || it == '\u0000' } &&
            value.substring(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." }
}
