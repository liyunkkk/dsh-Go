package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.Os
import java.io.File
import java.nio.file.Files

/** Production chroot planner, plus the real Linux-host fallback. Never execute the privileged plan. */
fun main(args: Array<String>) {
    check(AndroidProcess.myUid() != 0 && args[1] == "chroot-plan-and-fallback")
    val base = Files.createTempDirectory(File(args[0]).toPath(), "chroot-policy-").toFile()
    val root = File(base, "rootfs").apply { mkdirs() }
    val context = Context(base)
    val bin = context.applicationInfo.nativeLibraryDir
    val prefix = listOf("$bin/libproot.so", "--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-0", "--rootfs=${root.path}", "--cwd=/root")
    val binds = listOf("/dev", "/dev/urandom:/dev/random", "/proc", "/proc/self/fd:/dev/fd", "/proc/self/fd/0:/dev/stdin",
        "/proc/self/fd/1:/dev/stdout", "/proc/self/fd/2:/dev/stderr", "/sys", "${root.path}/var/lib/dsh-app/empty:/sys/fs/selinux",
        "${root.path}/var/lib/dsh-app/shm:/dev/shm", "/system", "/apex")
    val argv = prefix + binds.flatMap { listOf("-b", it) } + listOf("/usr/bin/env", "-i", "HOME=/root", "/bin/true")
    try {
        val plan = ChrootLaunch.prepare(root.path, bin, argv, mapOf("PATH" to "/bin", "PROOT_TMP_DIR" to "/old"), 12001, 12002, listOf(12003))
        check(plan.argv.take(2) == listOf("su", "-c") && plan.environment == mapOf("PATH" to "/bin"))
        check("--reuid=12001 --regid=12002" in plan.scriptContent && "12003" in plan.groupText)
        check(plan.scriptContent.contains("'/usr/bin/env' '-i' 'HOME=/root' '/bin/true'"))
        check(!plan.scriptFile.exists())
        check(runCatching { ChrootLaunch.prepare(root.path, bin, argv.drop(1), emptyMap(), 1, 1, emptyList()) }.exceptionOrNull() is ChrootLaunch.Unsupported)

        // On the non-Android CI runner the chroot tools are absent. The original PRoot branch still spawns.
        check(ChrootLaunch.unavailable(root) == ChrootLaunch.TOOLS_UNAVAILABLE)
        Os.beforeStat = { pid -> if (pid != null) Os.foreignUid += pid }
        var exit = -1
        val p = DshProcess(context, RuntimeManifest(launchArgv = listOf("/bin/true")), root, object : DshProcess.Listener {
            override fun onLog(line: String, stream: String, storageLine: String) {}
            override fun onReady(source: DshProcess, baseUrl: String, token: String) = error("unexpected ready")
            override fun onStartupFailure(source: DshProcess) = error("unexpected startup failure")
            override fun onExit(source: DshProcess, code: Int, expected: Boolean) { exit = code }
        })
        p.start(emptyMap(), chrootEngine = true)
        check(p.awaitExit(10000) && exit == 0 && p.launchDiagnostics.spawned && p.launchDiagnostics.selectedMode == "proot")
        check(p.directFallbackReason == ChrootLaunch.TOOLS_UNAVAILABLE && !p.chroot && !p.droidspaces && Os.signalledPids.isEmpty())
        println("{\"case\":\"${args[1]}\",\"passed\":true}")
    } finally { Os.beforeStat = null; base.deleteRecursively() }
}
