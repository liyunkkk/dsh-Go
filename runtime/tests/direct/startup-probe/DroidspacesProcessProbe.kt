package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val SENTINEL = "fixture-only-nested-value-48A"
private data class GuestSignal(val config: DroidspacesRuntime.Config, val runId: String, val signal: String)

/** Actual process lifecycle, authenticated disk marker and both RuntimeLogs destinations. The
 * only mocked boundary is the external container: plans launch ordinary unprivileged children. */
fun main(args: Array<String>) {
    check(AndroidProcess.myUid() != 0)
    val base = Files.createTempDirectory(File(args[0]).toPath(), "ds-process-").toFile()
    val root = File(base, "runtime/rootfs").apply { mkdirs() }
    val app = Context(File(base, "app").apply { mkdirs() }, "io.test.dsh.debug")
    val marker = File(root.parentFile, "droidspaces.active")
    val disk = File(base, "engine.log")
    val delivery = CopyOnWriteArrayList<String>()
    val logs = RuntimeLogs(disk, { 1L }, { it() }, { rows -> delivery.addAll(rows.map { it.line }) })
    val signals = CopyOnWriteArrayList<GuestSignal>()
    val exits = CopyOnWriteArrayList<Int>()
    val ready = CountDownLatch(1)
    val stopFile = File(base, "finish-fixture")
    val src = RuntimeManifest(launchArgv = listOf("/bin/false", "/usr/bin/env", "-i", "{GUEST_ENV}", "{PORT}"))
    val old = DroidspacesRuntime.Config(containerName = "old", user = "builder", binaryPath = "/custom/old/droidspaces",
        workdir = "/home/builder/project one", appId = app.packageName)
    val next = old.copy(containerName = "new", binaryPath = "/custom/new/droidspaces", user = "", workdir = "/work")
    val attempts = mutableListOf<DshProcess>()
    fun process(ctx: Context = app) = DshProcess(ctx, src, root, object : DshProcess.Listener {
        override fun onLog(line: String, stream: String, storageLine: String) = logs.accept(line, stream, storageLine)
        override fun onReady(source: DshProcess, baseUrl: String, token: String) {
            check(baseUrl == "http://127.0.0.1:${source.port}" && token == "fixture-ready")
            ready.countDown()
        }
        override fun onStartupFailure(source: DshProcess) {}
        override fun onExit(source: DshProcess, code: Int, expected: Boolean) { exits += code }
    }).also { attempts += it }
    fun start(p: DshProcess, cfg: DroidspacesRuntime.Config, runId: String? = null, beforeSpawn: (() -> Unit)? = null) =
        p.start(mapOf("BOOTSTRAP_VALUE" to SENTINEL), droidspacesEngine = true, droidspacesConfig = cfg,
            droidspacesRunId = runId, droidspacesNetHost = true, onLaunchMethod = { beforeSpawn?.invoke() })
    var acknowledge = true
    DroidspacesRuntime.signal = { c, sig, id ->
        signals += GuestSignal(c, id, sig)
        if (sig == "TERM") stopFile.writeText("done")
        acknowledge
    }
    var planned = 0
    fun plan(argv: List<String>) {
        DroidspacesRuntime.planner = { _, env, _ ->
            check("BOOTSTRAP_VALUE=$SENTINEL" in env)
            planned++
            DroidspacesRuntime.Plan(argv, emptyMap())
        }
    }
    fun finish(p: DshProcess) { check(p.awaitExit(10000)) { "fixture did not exit" } }
    fun saveUnconfirmed(): Pair<String, ByteArray> {
        acknowledge = false
        plan(listOf("/bin/true"))
        val p = process(); start(p, old); finish(p)
        val id = checkNotNull(p.activeDroidspacesRunId)
        check(UUID.fromString(id).version() == 4 && p.activeDroidspacesConfig == old && marker.isFile)
        check(signals.last() == GuestSignal(old, id, "KILL"))
        return id to marker.readBytes()
    }
    // No other process on the CI host belongs to this fixture's synthetic app.
    Os.beforeStat = { pid -> if (pid != null) Os.foreignUid += pid }
    try {
        when (args[1]) {
            "ds-run-stop" -> {
                val script = """
                    import hashlib, socket, sys, time
                    from pathlib import Path
                    value = sys.stdin.buffer.read()
                    if hashlib.sha256(value).hexdigest() != sys.argv[3]: sys.exit(42)
                    sock = socket.socket(); sock.bind(('127.0.0.1', int(sys.argv[1]))); sock.listen()
                    print('printed nested command: ' + value.decode(), file=sys.stderr, flush=True)
                    print('http://127.0.0.1:' + sys.argv[1] + '/?token=fixture-ready', flush=True)
                    limit = time.monotonic() + 16
                    while not Path(sys.argv[2]).exists() and time.monotonic() < limit: time.sleep(.02)
                    print(value.decode(), flush=True)
                """.trimIndent()
                val id = UUID.randomUUID().toString()
                val input = SENTINEL.toByteArray()
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
                DroidspacesRuntime.planner = { c, argv, bound ->
                    check(c == old && bound == id && "BOOTSTRAP_VALUE=$SENTINEL" in argv)
                    DroidspacesRuntime.Plan(listOf("/usr/bin/python3", "-c", script, argv.last(), stopFile.path, digest), emptyMap(), launchInput = input)
                }
                val localPid = File(root, "tmp/dsh-web.pid").apply { parentFile.mkdirs(); writeText("unrelated-local-run") }
                val p = process(); start(p, old, id)
                check(ready.await(8, TimeUnit.SECONDS) && p.executionMode == "droidspaces")
                check(!p.killStrays() && signals.isEmpty() && localPid.readText() == "unrelated-local-run")
                check(p.activeDroidspacesConfig == old && p.activeDroidspacesRunId == id)
                check(marker.isFile && SENTINEL !in marker.readBytes().toString(Charsets.UTF_8))
                p.stop(); finish(p)
                check(exits == listOf(0) && !marker.exists() && input.all { it == 0.toByte() } && p.killStrays())
                check(signals == listOf(GuestSignal(old, id, "TERM"), GuestSignal(old, id, "KILL")))
            }
            "ds-recover-target" -> {
                val (oldId, before) = saveUnconfirmed()
                signals.clear()
                val blocked = process()
                check(runCatching { start(blocked, next) }.isFailure && !blocked.launchDiagnostics.spawned)
                check(planned == 1 && marker.readBytes().contentEquals(before))
                check(signals == listOf(GuestSignal(old, oldId, "KILL")))
                acknowledge = true; signals.clear()
                val p = process(); start(p, next); finish(p)
                val newId = checkNotNull(p.activeDroidspacesRunId)
                check(newId != oldId && UUID.fromString(newId).version() == 4 && p.activeDroidspacesConfig == next)
                check(planned == 2 && exits == listOf(0, 0) && !marker.exists())
                check(signals == listOf(GuestSignal(old, oldId, "KILL"), GuestSignal(next, newId, "KILL")))
            }
            "ds-untrusted-marker" -> {
                marker.writeText("1") // legacy install, no private witness
                plan(listOf("/bin/true"))
                check(runCatching { start(process(), next) }.isFailure)
                check(planned == 0 && signals.isEmpty() && marker.readText() == "1")
                Files.delete(marker.toPath()) // fixture operator confirms the legacy run was stopped
                val (_, before) = saveUnconfirmed(); signals.clear(); acknowledge = true
                // Validly shaped binary name change with the original MAC (not just a broken parser input).
                val forged = before.clone()
                val at = forged.toString(Charsets.ISO_8859_1).indexOf("/custom/old/"); check(at >= 0)
                forged[at + 8] = 'b'.code.toByte()
                for (bad in listOf("1".toByteArray(), byteArrayOf(), before.copyOf(40), forged)) {
                    marker.writeBytes(bad)
                    val p = process()
                    check(runCatching { start(p, next) }.isFailure && !p.launchDiagnostics.spawned)
                    check(!p.killStrays() && signals.isEmpty() && marker.readBytes().contentEquals(bad))
                }
                marker.writeBytes(before)
                val other = process(Context(app.filesDir, "io.test.other")) // same fixture key, different verified owner
                check(runCatching { start(other, next.copy(appId = "io.test.other")) }.isFailure)
                check(signals.isEmpty() && marker.readBytes().contentEquals(before))
                val target = File(base, "unchanged").apply { writeBytes(before) }
                Files.delete(marker.toPath()); Files.createSymbolicLink(marker.toPath(), target.toPath())
                check(!process().killStrays() && signals.isEmpty() && Files.isSymbolicLink(marker.toPath()))
                check(target.readBytes().contentEquals(before)); Files.delete(marker.toPath())
                check(!process().killStrays() && signals.isEmpty()) // deleted marker, live private witness
                marker.writeBytes(before); check(process().killStrays()); signals.clear()
                val p = process()
                check(runCatching { start(p, next) { marker.writeText("1") } }.isFailure)
                check(!p.launchDiagnostics.spawned && marker.readText() == "1" && signals.isEmpty())
            }
            "ds-active-marker-mismatch" -> {
                val (_, previous) = saveUnconfirmed(); acknowledge = true; signals.clear()
                plan(listOf("/bin/sh", "-c", "while [ ! -f \"\$1\" ]; do /bin/sleep .03; done", "fixture", stopFile.path))
                val p = process(); start(p, old)
                check(signals.size == 1 && !marker.readBytes().contentEquals(previous))
                signals.clear()
                marker.writeBytes(previous) // a valid signature from a different run of the SAME package/container
                stopFile.writeText("done"); finish(p)
                check(!process().killStrays()) // a replacement launcher rejects the replay, too
                check(signals.isEmpty() && marker.readBytes().contentEquals(previous))
            }
            "ds-secret-failure" -> {
                DroidspacesRuntime.planner = { _, argsIn, _ -> throw DroidspacesRuntime.Unsupported(argsIn.joinToString()) }
                val p = process()
                val preparation = runCatching { start(p, old) }.exceptionOrNull()
                check(preparation?.message == "droidspaces: launch plan failed" && !p.launchDiagnostics.spawned)
                check(p.activeDroidspacesConfig == null && !marker.exists() && exits.isEmpty())
                p.failStart("caller echoed $SENTINEL"); check(p.startupError == "droidspaces: launch failed")
                plan(listOf(File(base, SENTINEL).path))
                val spawn = process()
                val error = runCatching { start(spawn, old) }.exceptionOrNull()
                check(error?.message == "droidspaces: spawn failed" && !spawn.launchDiagnostics.spawned && !marker.exists())
                plan(listOf("/bin/sh", "-c", "printf '%s\\n' \"\$1\" >&2; exit 23", "fixture", SENTINEL))
                val nonzero = process(); start(nonzero, old); finish(nonzero)
                check(exits == listOf(23) && !marker.exists())
                val wrong = process(); check(runCatching { start(wrong, old.copy(appId = "io.test.other")) }.isFailure)
                check(!wrong.launchDiagnostics.spawned && signals.size == 1)
            }
            else -> error("unknown DS probe case")
        }
        logs.flush().get(5, TimeUnit.SECONDS)
        val ring = logs.recent(2000)
        val persisted = disk.readText()
        check(ring.any { "droidspaces" in it } && delivery.any { "droidspaces" in it } && "droidspaces" in persisted)
        val surfaces = ring + delivery + persisted + attempts.mapNotNull { it.startupError }
        check(surfaces.none { SENTINEL in it || "BOOTSTRAP_VALUE=" in it || "printed nested command" in it || "fixture-ready" in it })
        check(Os.signalledPids.isEmpty())
        println("{\"case\":\"${args[1]}\",\"passed\":true}")
    } finally {
        stopFile.writeText("done")
        attempts.forEach { it.stop(); it.awaitExit(10000) }
        Os.beforeStat = null
        base.deleteRecursively()
    }
}
