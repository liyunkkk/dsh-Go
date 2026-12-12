package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs `dsh web` through proot, the optional direct glibc planner or the optional
 * tawcroot launcher, using the same composed manifest configuration. Reports ready
 * after the token and socket.
 */
class DshProcess(
    private val context: Context,
    private val manifest: RuntimeManifest,
    private val rootfs: File,
    private val listener: Listener,
) {
    interface Listener {
        /** Raw display line and a separate copy with streamed private-key bodies removed. */
        fun onLog(line: String, stream: String, storageLine: String = line)
        fun onReady(source: DshProcess, baseUrl: String, token: String)
        fun onExit(source: DshProcess, code: Int, expected: Boolean)
        /** Called under the process monitor: enqueue owner updates without waiting for its lock. */
        fun onStartupFailure(source: DshProcess)
        /** The start is busy turning PRoot's fake hard links into real files (true), or done (false). */
        fun onTidying(active: Boolean) {}
    }

    @Volatile private var process: Process? = null
    @Volatile private var stopping = false
    @Volatile private var expectedExit = false
    @Volatile private var readyReported = false
    private val startupSignal = CountDownLatch(1)
    @Volatile private var waiter: Thread? = null
    @Volatile private var stopper: Thread? = null
    // Share captured identities across launcher replacement within this app
    // process. Both capture and cleanup use the shared state's monitor.
    private val cleanupState by lazy {
        RuntimeProcessOwnership.cleanupState(rootfs.canonicalPath, AndroidProcess.myUid())
    }
    private val cleanupKnown get() = cleanupState.known
    var port: Int = DEFAULT_PORT
        private set

    @Volatile var startupError: String? = null
        private set

    @Volatile var startupTokenTimedOut: Boolean = false
        private set

    /** The launch command got the phone-control overlay (see [PhoneGuest.launchArg]). */
    var phoneMounted: Boolean = false
        private set

    /** Actual method for this process, fixed before it can be spawned. Safe mode stays proot. */
    var direct: Boolean = false
        private set

    /** This process runs under tawcroot ([TawcrootLaunch]); fixed before it can be spawned. */
    var tawc: Boolean = false
        private set

    /** This process runs under Root chroot ([ChrootLaunch]); fixed before it can be spawned. */
    var chroot: Boolean = false
        private set

    /** This process runs inside a Droidspaces container ([DroidspacesRuntime]); fixed before spawn. */
    var droidspaces: Boolean = false
        private set

    @Volatile private var droidspacesRun: DroidspacesRun? = null
    private var retiredDroidspacesRunId: String? = null // guarded by cleanupState
    /** The target actually launched by this owner, independent of later preference edits. */
    val activeDroidspacesConfig: DroidspacesRuntime.Config? get() = droidspacesRun?.config
    val activeDroidspacesRunId: String? get() = droidspacesRun?.runId
    private val dsMarker by lazy {
        DroidspacesRunMarker(rootfs, context.packageName) { context.noBackupFilesDir }
    }
    private var connectHost: String = "127.0.0.1"

    /** True only once tawcroot-specific launch setup (dev-view or process spawn) begins. */
    @Volatile var tawcLaunchAttempted: Boolean = false

    val launchDiagnostics = LaunchDiagnostics()
    val executionMode: String? get() = launchDiagnostics.currentMode(process?.isAlive == true)

    var directFallbackReason: String? = null
        private set

    /**
     * [binds] are extra proot `-b host:guest` mounts, inserted before the guest command.
     * [safe] boots the rescue profile instead of `web` (see [SafeMode.profileArg]).
     */
    fun start(guestEnv: Map<String, String>, binds: List<String> = emptyList(), safe: Boolean = false, phone: Boolean = false, directEngine: Boolean = false, directFailed: Boolean = false, searchOverlay: Boolean = false, authOverlay: Boolean = false, speechOverlay: Boolean = false, tawcEngine: Boolean = false, tawcFailed: Boolean = false, chrootEngine: Boolean = false, chrootFailed: Boolean = false, droidspacesEngine: Boolean = false, droidspacesFailed: Boolean = false, droidspacesConfig: DroidspacesRuntime.Config = DroidspacesRuntime.Config(), droidspacesContainerIp: String? = null, droidspacesNetHost: Boolean = false, droidspacesRunId: String? = null, onLaunchMethod: ((Boolean) -> Unit)? = null) {
        check(process == null && droidspacesRun == null) { "already started" }
        // Priority: droidspaces > chroot > tawcroot > Direct > PRoot; non-PRoot local modes need PRoot's fake hard links gone.
        val dsReady = droidspacesEngine
        if (dsReady) {
            launchDiagnostics.selected(DroidspacesRuntime.MODE, null)
            check(!safe && !droidspacesFailed && DroidspacesRuntime.unavailable() == null) {
                "droidspaces: selected backend unavailable"
            }
        }
        val chrootWanted = !dsReady && chrootEngine && !safe
        val chrootMissing = if (chrootWanted) ChrootLaunch.unavailable(rootfs) else null
        val chrootReady = chrootWanted && !chrootFailed && chrootMissing == null
        val tawcWanted = !dsReady && !chrootReady && tawcEngine && !safe
        val tawcMissing = if (tawcWanted) TawcrootLaunch.unavailable(context.applicationInfo.nativeLibraryDir, android.os.Build.VERSION.SDK_INT) else null
        val tawcReady = tawcWanted && !tawcFailed && tawcMissing == null
        var selection = if (dsReady) DirectLaunch.Selection(true, null)
            else if (chrootReady || tawcReady) DirectLaunch.select(rootfs, requested = true, safe = false)
            else DirectLaunch.select(rootfs, directEngine, safe, directFailed)
        // Only PRoot's fake hard links stand in the way: tidy them once no runtime process is left.
        val tidy = !dsReady && selection.fallbackReason == DirectLaunch.INCOMPATIBLE
        // A saved target belongs to the previous run, even when this start requests PRoot.
        check(signalDroidspaces(null, "KILL", retire = true)) { DS_CLEANUP_PENDING }
        val chrootMarker = ChrootLaunch.markerFile(rootfs)
        if (!dsReady && chrootMarker.exists()) {
            val stalePid = runCatching { File(rootfs, "tmp/dsh-web.pid").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }.getOrNull()
            val maybeAlive = (stalePid != null && File("/proc/$stalePid").exists()) || canConnect(DEFAULT_PORT)
            if (maybeAlive) {
                ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL", pidHint = stalePid)
            }
            runCatching { chrootMarker.delete() }
        }
        // A container launch has no authority over processes identified only by the built-in rootfs.
        val cleanup = if (dsReady) CleanupResult(true, false)
            else synchronized(cleanupState) { reapStraysLocked(allowObservationGap = true) }
        if (tidy && cleanup.complete) selection = tidyLinks(binds)
        droidspaces = dsReady
        chroot = chrootReady && selection.direct
        tawc = tawcReady && selection.direct
        direct = selection.direct && !dsReady && !chrootReady && !tawcReady
        directFallbackReason = selection.fallbackReason ?: when {
            chrootWanted && chrootFailed -> ChrootLaunch.FAILED
            chrootMissing != null -> chrootMissing
            tawcWanted && tawcFailed -> TawcrootLaunch.FAILED
            tawcMissing != null -> tawcMissing
            (directEngine || tawcEngine || chrootEngine || droidspacesEngine) && safe -> "safeRecovery"
            else -> null
        }
        launchDiagnostics.selected(if (droidspaces) DroidspacesRuntime.MODE else if (chroot) "chroot" else if (tawc) "tawcroot" else if (direct) "direct" else "proot", directFallbackReason)
        check(!cleanup.ownedRemaining) { "runtime cleanup incomplete; stop the engine and retry" }
        if (!cleanup.complete) listener.onLog("[dsh-app] starting with incomplete process observation; no captured runtime identities remain", "system")
        if (!droidspaces) {
            val pidFile = File(rootfs, "tmp/dsh-web.pid")
            pidFile.delete() // also removes a stale/dangling symlink; never reuse a previous run's PID
            check(!Files.exists(pidFile.toPath(), NOFOLLOW_LINKS)) { "cannot remove stale runtime pid file" }
        }
        port = pickPort()
        val tmp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        if (cleanup.canPruneTemp) {
            val reclaimed = ProotTempFiles.prune(tmp) { pid -> processReader.uid(pid) == null }
            if (reclaimed.removed > 0) listener.onLog("[dsh-app] reclaimed ${reclaimed.removed} stale proot temporary directories", "system")
            if (reclaimed.incomplete) listener.onLog("[dsh-app] proot temporary cleanup incomplete; retained entries for a later start", "system")
        }
        val vars = mapOf(
            "{NATIVE_LIB_DIR}" to context.applicationInfo.nativeLibraryDir,
            "{ROOTFS}" to rootfs.canonicalPath,
            "{TMP}" to tmp.absolutePath,
            "{PORT}" to port.toString(),
        )
        fun expand(s: String) = vars.entries.fold(s) { acc, (k, v) -> acc.replace(k, v) }

        val argv = ArrayList<String>()
        val sameBind = DirectLaunch.samePathBind(rootfs)
        val launchArgv = DirectLaunch.prootArguments(rootfs, manifest.launchArgv, direct)
        val allBinds = binds.filterNot { expand(it) == sameBind }.distinct()
        // PRoot's Node resolves through glibc, which fails A with a refused AAAA (#152): add Direct's resolver.
        val effectiveGuestEnv = guestEnv + ("DSH_GO_RUNTIME_ROOT" to rootfs.canonicalPath) +
            listOfNotNull(if (direct) null else "NODE_OPTIONS" to DirectLaunch.prootNodeOptions(guestEnv["NODE_OPTIONS"]))
        var guestEnvPlaced = false
        check(manifest.launchArgv.isNotEmpty()) { "runtime manifest has no launch.argv" }
        var bindsPlaced = false
        var profileSelected = false
        // Only overlays successfully prepared for this launch; cleanup may leave an old file behind.
        // Also require the file in place (a missing --patch file stops DSH).
        var searchPending = !safe && searchOverlay && SessionSearchGuest.file(rootfs).isFile
        // Subscription sign-in: the same rule for the auth bridge overlay.
        var authPending = !safe && authOverlay && AppAuthGuest.file(rootfs).isFile
        // On-device voice input: the recognizer's phone settings, same rule.
        var speechPending = !safe && speechOverlay && SpeechGuest.file(rootfs).isFile
        for (arg in launchArgv) {
            if (!bindsPlaced && arg == "/usr/bin/env") {
                allBinds.forEach { argv += "-b"; argv += it }
                bindsPlaced = true
            }
            if (arg == GUEST_ENV) {
                effectiveGuestEnv.forEach { (k, v) -> argv += "$k=$v" }
                guestEnvPlaced = true
            } else {
                val selected = SafeMode.profileArg(arg, safe)
                if (selected != null) profileSelected = true
                // Phone control: add its --patch overlay to `dsh web` (never in safe mode).
                val withPhone = if (phone && !safe && !phoneMounted) PhoneGuest.launchArg(selected ?: arg) else null
                if (withPhone != null) phoneMounted = true
                val withSearch = if (searchPending) SessionSearchGuest.launchArg(withPhone ?: selected ?: arg) else null
                if (withSearch != null) searchPending = false
                val withAuth = if (authPending) AppAuthGuest.launchArg(withSearch ?: withPhone ?: selected ?: arg) else null
                if (withAuth != null) authPending = false
                val withSpeech = if (speechPending) SpeechGuest.launchArg(withAuth ?: withSearch ?: withPhone ?: selected ?: arg) else null
                if (withSpeech != null) speechPending = false
                argv += expand(withSpeech ?: withAuth ?: withSearch ?: withPhone ?: selected ?: arg)
            }
        }
        check(!safe || profileSelected) { "safe mode: this runtime's launch command has no `dsh web` to replace" }

        val builder = ProcessBuilder(argv).directory(context.filesDir)
        val env = builder.environment()
        env.clear()
        env["PATH"] = "/system/bin:/system/xbin"
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = tmp.absolutePath
        env["ANDROID_ROOT"] = System.getenv("ANDROID_ROOT") ?: "/system"
        env["ANDROID_DATA"] = System.getenv("ANDROID_DATA") ?: "/data"
        env["PROOT_TMP_DIR"] = tmp.absolutePath
        try {
            manifest.launchEnv.forEach { (k, v) -> env[k] = expand(v) }
            if (!guestEnvPlaced) env.putAll(effectiveGuestEnv)
        } catch (_: IllegalArgumentException) {
            throw IllegalStateException("invalid launch environment")
        }
        val tawcPlan = if (!tawc) null else try {
            TawcrootLaunch.prepare(rootfs.canonicalPath, context.applicationInfo.nativeLibraryDir, argv, env.toMap())
        } catch (e: TawcrootLaunch.Unsupported) {
            listener.onLog("[dsh-app] tawcroot fallback: ${e.message}; compatible launch this time", "system")
            tawc = false
            directFallbackReason = TawcrootLaunch.UNSUPPORTED
            launchDiagnostics.selected("proot", directFallbackReason)
            null
        }
        val chrootPlan = if (!chroot) null else try {
            ChrootLaunch.prepare(
                rootfs = rootfs.canonicalPath,
                nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
                prootArgv = argv,
                hostEnvironment = env.toMap(),
                appUid = Os.getuid(),
                appGid = Os.getgid(),
                appGroups = ChrootLaunch.readProcessGroups(),
            )
        } catch (e: ChrootLaunch.Unsupported) {
            listener.onLog("[dsh-app] chroot fallback: ${e.message}; compatible launch this time", "system")
            chroot = false
            directFallbackReason = ChrootLaunch.UNSUPPORTED
            launchDiagnostics.selected("proot", directFallbackReason)
            null
        }
        val dsRun = if (droidspaces) dsMarker.newRun(droidspacesConfig, droidspacesRunId ?: UUID.randomUUID().toString()) else null
        val dsPlan = if (dsRun == null) null else try {
            DroidspacesRuntime.prepare(
                config = dsRun.config,
                runId = dsRun.runId,
                prootArgv = argv,
                hostEnvironment = env.toMap(),
                containerIp = droidspacesContainerIp,
                netHost = droidspacesNetHost,
            )
        } catch (_: Exception) {
            // A planner error can quote its source environment or nested shell command.
            throw IllegalStateException("droidspaces: launch plan failed")
        }
        // tawcroot's stored hard links are only readable under tawcroot: make them files first.
        if (!tawc && !droidspaces && TawcrootLinks.pending(rootfs)) {
            check(cleanup.complete) { "runtime cleanup incomplete; stop the engine and retry" }
            untangleTawcroot()
        }
        if (direct) {
            val plan = DirectLaunch.prepare(rootfs, manifest.abi, argv, env.toMap())
            builder.command(plan.argv).directory(plan.cwd)
            env.clear()
            env.putAll(plan.environment)
        }
        if (tawcPlan != null) {
            tawcLaunchAttempted = true
            TawcrootLaunch.writeDevView(tawcPlan.devView)
            tawcLaunchAttempted = false
            builder.command(tawcPlan.argv).directory(File(tawcPlan.cwd))
            env.clear()
            env.putAll(tawcPlan.environment)
        }
        if (chrootPlan != null) {
            ChrootLaunch.writePreparedFiles(chrootPlan)
            builder.command(chrootPlan.argv).directory(chrootPlan.cwd)
            env.clear()
            env.putAll(chrootPlan.environment)
        }
        if (dsPlan != null) {
            connectHost = dsPlan.connectHost
            try {
                builder.command(dsPlan.argv).directory(context.filesDir)
                env.clear()
                env.putAll(dsPlan.environment)
            } catch (_: Exception) {
                throw IllegalStateException("droidspaces: launch environment failed")
            }
        }

        readyReported = false
        if (directFallbackReason == DirectLaunch.INCOMPATIBLE) listener.onLog("[dsh-app] direct fallback: proot hard-link backing files need compatible launch; user preference and data retained", "system")
        if (directFallbackReason == DirectLaunch.FAILED) listener.onLog("[dsh-app] direct fallback: direct launch failed before with this runtime; turn Direct on again to retry", "system")
        if (directFallbackReason == TawcrootLaunch.FAILED) listener.onLog("[dsh-app] tawcroot fallback: tawcroot failed to start before with this runtime; turn tawcroot on again to retry", "system")
        if (directFallbackReason == ChrootLaunch.FAILED) listener.onLog("[dsh-app] chroot fallback: chroot failed to start before with this runtime; turn chroot on again to retry", "system")
        listener.onLog("[dsh-app] launch method: ${if (droidspaces) "droidspaces(${droidspacesConfig.effectiveContainerName})" else if (chroot) "chroot" else if (tawc) "tawcroot" else if (direct) "direct-glibc" else "proot"}${if ((directEngine || tawcEngine || chrootEngine || droidspacesEngine) && safe) " (safe recovery)" else ""}", "system")
        // stop() came in while this was being prepared: don't launch at all.
        if (stopping) {
            chrootPlan?.scriptFile?.delete()
            listener.onExit(this, 0, true)
            return
        }
        onLaunchMethod?.invoke(direct)
        if (chroot) runCatching { chrootMarker.writeText("1") }
        if (dsRun != null) synchronized(cleanupState) { dsMarker.claim(dsRun) }
        if (tawcPlan != null) tawcLaunchAttempted = true
        val p = try {
            builder.start()
        } catch (e: Throwable) {
            chrootPlan?.scriptFile?.delete()
            if (chroot) runCatching { chrootMarker.delete() }
            if (dsRun != null) {
                // start() returned no child. Retire only our still-authenticated reservation.
                synchronized(cleanupState) { dsMarker.remove(dsRun) }
                throw IOException("droidspaces: spawn failed")
            }
            throw e
        }
        droidspacesRun = dsRun
        process = p
        launchDiagnostics.spawned()
        val out = pump(p.inputStream.bufferedReader(), "stdout")
        val err = pump(p.errorStream.bufferedReader(), "stderr")
        if (dsPlan != null) {
            // Read by the guest launcher before exec. Keep the startup deadline active even if the pipe is full.
            thread(name = "dsh-launch-input", isDaemon = true) {
                try {
                    p.outputStream.use { it.write(dsPlan.launchInput) }
                } catch (_: IOException) {
                    if (!stopping && p.isAlive) failStart("droidspaces: launch input unavailable")
                } finally { dsPlan.launchInput.fill(0) }
            }
        }
        waiter = thread(name = "dsh-wait", isDaemon = true) {
            val code = try { p.waitFor() } catch (_: InterruptedException) { -1 }
            startupSignal.countDown()
            // The fatal message is usually the last output: let the pumps drain it before reporting.
            try {
                out.join(2000)
                err.join(2000)
            } catch (_: InterruptedException) {
            }
            // Report after a running stop() has finished: its killStrays() must not hit the next launch.
            val stopThread = synchronized(this) {
                process = null
                stopper
            }
            stopThread?.join()
            // An unexpected parent exit can leave tracees behind too. Keep the
            // controller's ownership until this UID sweep has finished.
            if (stopThread == null) {
                if (dsRun != null) signalDroidspaces(dsRun, "KILL", retire = true)
                else {
                    if (chroot) ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL")
                    killStrays()
                }
            }
            chrootPlan?.scriptFile?.delete()
            if (chroot) runCatching { chrootMarker.delete() }
            listener.onExit(this, code, expectedExit)
        }
        // The port deadline starts only after a token. A stuck loader/Node can emit nothing.
        thread(name = "dsh-start-deadline", isDaemon = true) {
            if (startupSignal.await(TOKEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return@thread
            synchronized(this) {
                // Token detection and stop share this lock; a late deadline cannot retire either.
                if (process === p && p.isAlive && !readyReported && !stopping) {
                    startupTokenTimedOut = true
                    failStart("no startup token received within ${TOKEN_TIMEOUT_MS / 1000}s")
                }
            }
        }
        if (stopping) stop()
    }

    /**
     * Direct was asked for and PRoot's fake hard links are the only obstacle: make
     * them real files ([L2sMigration]). Short of room or on an error this start stays
     * on PRoot with every name intact, and the next start carries on from there.
     */
    private fun tidyLinks(binds: List<String>): DirectLaunch.Selection {
        val started = System.nanoTime()
        // Every bind a PRoot launch may have used: this one's, plus the rootfs alias of earlier ones.
        val guestBinds = L2sMigration.bindTargets(
            DirectLaunch.prootArguments(rootfs, manifest.launchArgv, direct = false),
            binds + DirectLaunch.samePathBind(rootfs),
        )
        val result = try {
            L2sMigration(rootfs, ::syncFilesystems, guestBinds = guestBinds).run(onSlow = { listener.onTidying(true) })
        } catch (e: Exception) {
            listener.onLog("[dsh-app] direct fallback: tidying PRoot links stopped (${e.javaClass.simpleName}: ${e.message}); compatible launch this time, the next start continues", "system")
            return DirectLaunch.Selection(false, DirectLaunch.MIGRATION_FAILED)
        } finally {
            listener.onTidying(false)
        }
        if (result is L2sMigration.Result.NotEnoughSpace) {
            listener.onLog("[dsh-app] direct fallback: tidying PRoot links needs ${result.need shr 20} MB plus ${L2sMigration.MARGIN shr 20} MB spare, ${result.free shr 20} MB free; compatible launch this time", "system")
            return DirectLaunch.Selection(false, DirectLaunch.NOT_ENOUGH_SPACE)
        }
        listener.onLog("[dsh-app] direct: moved ${(result as L2sMigration.Result.Done).links} PRoot links to real files in ${(System.nanoTime() - started) / 1_000_000} ms", "system")
        val reason = DirectLaunch.compatibilityReason(rootfs)
        return DirectLaunch.Selection(reason == null, reason)
    }

    /**
     * PRoot or Direct is next and tawcroot left emulated hard links: turn them into
     * files ([TawcrootLinks]). Without room this start fails with what to do; nothing
     * is lost, tawcroot can still read every name.
     */
    private fun untangleTawcroot() {
        val started = System.nanoTime()
        val result = try {
            TawcrootLinks(rootfs, ::syncFilesystems).run(onSlow = { listener.onTidying(true) })
        } finally {
            listener.onTidying(false)
        }
        if (result is TawcrootLinks.Result.NotEnoughSpace) {
            throw IllegalStateException("files from the tawcroot launch need ${result.need shr 20} MB plus " +
                "${L2sMigration.MARGIN shr 20} MB spare to switch back, ${result.free shr 20} MB free; free up space or turn tawcroot on again")
        }
        val done = result as TawcrootLinks.Result.Done
        listener.onLog("[dsh-app] tawcroot: turned ${done.names} linked names into files in ${(System.nanoTime() - started) / 1_000_000} ms", "system")
        if (done.unseen) {
            listener.onLog(
                "[dsh-app] tawcroot: conversion incomplete (${done.unreadableDirs} unreadable path(s), ${done.missingObjects} missing object(s)); kept link store so data can still be recovered",
                "system",
            )
        }
    }

    /** Waits for cleanup and exit reporting; zero waits until completion. */
    fun awaitExit(millis: Long = 0): Boolean {
        // The waiter joins the stopper before reporting exit. Startup can fail
        // after spawning but before allocating it, so await the stopper then.
        val ending = waiter ?: stopper
        ending?.join(millis)
        return ending?.isAlive != true
    }

    /** Preserve a startup failure through cleanup and the service's later STOP. */
    @Synchronized fun failStart(message: String) {
        if (stopping) {
            // STOP may have preceded spawn, then setup failed before start's final stop().
            // Preserve its expected-exit/error facts while cleaning any process now present.
            stop(expected = false)
            return
        }
        val detail = when {
            !droidspaces -> message
            startupTokenTimedOut -> "droidspaces: startup token timeout"
            readyReported -> "droidspaces: readiness failed"
            else -> "droidspaces: launch failed"
        }
        startupError = detail
        listener.onLog("[dsh-app] start failed: $detail", "system")
        listener.onStartupFailure(this)
        stop(expected = false)
    }

    /**
     * proot ignores SIGTERM, so stop DSH itself first (pid file written by the launch
     * command), then SIGQUIT proot, which kills every remaining tracee.
     */
    @Synchronized fun stop(expected: Boolean = true) {
        stopping = true
        startupSignal.countDown()
        if (expected) expectedExit = true
        if (stopper != null) return
        val p = process ?: return
        stopper = thread(name = "dsh-stop", isDaemon = true) {
            val run = droidspacesRun
            if (run != null) {
                try {
                    if (p.isAlive) {
                        signalDroidspaces(run, "TERM")
                        if (!waitExit(p, 5000)) signalDroidspaces(run, "KILL")
                    }
                } finally {
                    // Only our host launcher handle, never a PID read from the container.
                    if (p.isAlive) p.destroyForcibly()
                    p.waitFor()
                    // A launcher can exit after TERM with guest descendants still running.
                    signalDroidspaces(run, "KILL", retire = true)
                }
                return@thread
            }
            try {
                val node = if (p.isAlive) guestRecord() else null
                val proot = if (direct || tawc || chroot) null else node?.let { child -> processSnapshot().records.firstOrNull { it.pid == child.parent && it.proot } }
                if (node != null) signalOwned(node, OsConstants.SIGTERM)
                else if ((direct || tawc) && p.isAlive) p.destroy() // loader/preload may fail before writing its pid file
                if (chroot && p.isAlive) {
                    val pidHint = runCatching { File(rootfs, "tmp/dsh-web.pid").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }.getOrNull()
                    ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "TERM", pidHint)
                }
                if (!waitExit(p, 5000)) {
                    if (proot != null) signalOwned(proot, OsConstants.SIGQUIT)
                    if (chroot) ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL")
                }
                // Tawcroot/chroot need no extra QUIT grace; retain PRoot and Direct's existing wait.
                if (!tawc && !chroot) waitExit(p, 2000)
            } finally {
                try {
                    if (p.isAlive) p.destroyForcibly()
                } finally {
                    // Reap tracees before waiting: an OEM Process.waitFor may not
                    // return until they exit. The waiter still retains this owner.
                    val clean = killStrays()
                    if (chroot && (!clean || p.isAlive)) ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL")
                    p.waitFor()
                }
            }
        }
    }

    private fun waitExit(p: Process, millis: Long): Boolean {
        val deadline = System.nanoTime() + millis * 1_000_000L
        while (p.isAlive && System.nanoTime() < deadline) Thread.sleep(100)
        return !p.isAlive
    }

    /** Guest `dsh web` identity, retained through the final pre-signal PID-reuse check. */
    @Synchronized private fun guestRecord(): RuntimeProcessRecord? = synchronized(cleanupState) {
        captureGuestRecord()
    }

    private fun captureGuestRecord(): RuntimeProcessRecord? {
        return try {
            val pid = File(rootfs, "tmp/dsh-web.pid").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return null
            val records = processSnapshot().records
            val owned = RuntimeProcessOwnership.owned(records, setOf(rootfs.absolutePath, rootfs.canonicalPath), AndroidProcess.myPid())
            owned.forEach { cleanupKnown[it.pid] = it.started }
            val record = owned.firstOrNull { it.pid == pid } ?: return null
            if (record.argv.any { it.contains("/opt/node") || it.contains("dsh") }) record else null
        } catch (_: Exception) {
            null
        }
    }

    private fun signalOwned(record: RuntimeProcessRecord, value: Int) = runCatching {
        val current = RuntimeProcessOwnership.stat(File("/proc/${record.pid}/stat").readText())
        if (current?.second == record.started && Os.stat("/proc/${record.pid}").st_uid == AndroidProcess.myUid()) {
            Os.kill(record.pid, value)
        }
    }

    private fun pump(reader: java.io.BufferedReader, stream: String) = thread(name = "dsh-$stream", isDaemon = true) {
        val redactor = LogRedactor()
        try {
            reader.useLines { lines ->
                lines.forEach { line ->
                    // su and the guest share both pipes. A launcher error can echo its entire
                    // nested command even as the engine exits. Only expose host-known phases and
                    // fixed guest diagnostics (stage markers, exception types), never payload text.
                    if (!droidspaces) listener.onLog(line, stream, redactor.line(line))
                    else DroidspacesRuntime.safeGuestDiagnostic(line)?.let { listener.onLog(it, "system") }
                    if (!readyReported) detectToken(line)
                }
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized private fun detectToken(line: String) {
        if (readyReported || stopping) return
        val match = TOKEN_URL.find(line) ?: return
        val url = match.value
        val token = TOKEN_PARAM.find(url)?.groupValues?.get(1) ?: return
        readyReported = true
        startupSignal.countDown()
        val base = "http://$connectHost:$port"
        thread(name = "dsh-ready", isDaemon = true) {
            val deadline = System.currentTimeMillis() + 90_000
            var delayMs = 20L
            while (System.currentTimeMillis() < deadline && !stopping && process?.isAlive == true) {
                if (canConnect(port, connectHost)) {
                    listener.onReady(this, base, token)
                    return@thread
                }
                Thread.sleep(delayMs)
                delayMs = when {
                    delayMs < 50L -> 50L
                    delayMs < 100L -> 100L
                    else -> 250L
                }
            }
            if (!stopping && process?.isAlive == true) {
                failStart("token seen but port $port never accepted connections")
            }
        }
    }

    /** Reads only this app's uid. Environment values are used for ownership, never logged. */
    private val processReader = object : RuntimeProcessReader {
        override fun pids(): List<Int> = (File("/proc").listFiles() ?: throw IOException("cannot enumerate /proc"))
            .mapNotNull { it.name.toIntOrNull() }
        override fun uid(pid: Int): Int? = try {
            Os.stat("/proc/$pid").st_uid
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT || error.errno == OsConstants.ESRCH) null else throw error
        } catch (_: NoSuchFileException) { null }
        private fun text(pid: Int, name: String): String = Files.readAllBytes(File("/proc/$pid/$name").toPath()).toString(Charsets.UTF_8)
        override fun stat(pid: Int): String = text(pid, "stat")
        override fun command(pid: Int): String = text(pid, "cmdline")
        override fun environment(pid: Int): String = text(pid, "environ")
        override fun cwd(pid: Int): String = Os.readlink("/proc/$pid/cwd")
    }

    private fun processSnapshot(known: Set<Int> = emptySet()): RuntimeProcessSnapshot =
        RuntimeProcessOwnership.scan(processReader, AndroidProcess.myUid(), AndroidProcess.myPid(), known)

    private fun remember(snapshot: RuntimeProcessSnapshot) {
        snapshot.retired.forEach { cleanupKnown.remove(it) }
        for (record in snapshot.records) {
            if (cleanupKnown[record.pid]?.let { it != record.started } == true) cleanupKnown.remove(record.pid)
        }
    }

    /** Reap a captured process tree before releasing #17 ownership to another launch. */
    @Synchronized fun killStrays(): Boolean = reapStrays().complete

    internal data class CleanupResult(val complete: Boolean, val ownedRemaining: Boolean, val canPruneTemp: Boolean = false)

    /** Unknown ambient processes are not proof of ownership. Startup may
     * continue after reaping every captured identity, while
     * killStrays itself still reports the observation as incomplete. */
    @Synchronized internal fun reapStrays(allowObservationGap: Boolean = false): CleanupResult = synchronized(cleanupState) {
        // Reset, upgrade and recovery also create a fresh launcher to check for strays.
        if (droidspacesRun != null && process?.isAlive == true) CleanupResult(false, true) // stop() owns the live launcher
        else if (!signalDroidspaces(droidspacesRun, "KILL", retire = true)) CleanupResult(false, false)
        else if (droidspacesRun != null) CleanupResult(true, false)
        else reapStraysLocked(allowObservationGap)
    }

    private fun reapStraysLocked(allowObservationGap: Boolean): CleanupResult {
        val myPid = AndroidProcess.myPid()
        val roots = setOf(rootfs.absolutePath, rootfs.canonicalPath)
        val deadline = System.nanoTime() + 2_000_000_000L
        var first = true
        while (true) {
            // A persisted bare PID can be reused by a hidden, unrelated process.
            // Only captured identities supplement the current /proc enumeration.
            val snapshot = processSnapshot(cleanupKnown.keys)
            remember(snapshot)
            val owned = RuntimeProcessOwnership.owned(snapshot.records, roots, myPid, cleanupKnown)
            owned.forEach { cleanupKnown[it.pid] = it.started }
            val ownedRemaining = owned.isNotEmpty() || cleanupKnown.isNotEmpty()
            if (!ownedRemaining && snapshot.observed) {
                // This cache is shared across rootfs instances. Another engine may still use its glue.
                val temp = File(context.cacheDir, "proot-tmp").absolutePath
                val idle = snapshot.records.none { it.proot || it.marker != null || RuntimeProcessOwnership.within(it.cwd, temp) }
                return CleanupResult(true, false, canPruneTemp = idle)
            }
            owned.filter { it.proot }.forEach { signalOwned(it, if (first) OsConstants.SIGQUIT else OsConstants.SIGKILL) }
            owned.filterNot { it.proot }.forEach { signalOwned(it, OsConstants.SIGKILL) }
            first = false
            if ((!ownedRemaining && allowObservationGap) || System.nanoTime() >= deadline) {
                listener.onLog("[dsh-app] cleanup incomplete: ${owned.size} owned process(es) remain; " +
                    "${snapshot.uncertain.size} process observation(s) unavailable" +
                    if (snapshot.enumerationFailed) "; /proc enumeration unavailable" else "", "system")
                return CleanupResult(false, ownedRemaining)
            }
            Thread.sleep(25)
        }
    }

    /** Only a verified marker is an authority for a guest signal, never a current preference or PID. */
    private fun signalDroidspaces(expected: DroidspacesRun?, signal: String, retire: Boolean = false): Boolean =
        synchronized(cleanupState) {
            try {
                // Rechecking a finished launcher must not consult or retire its successor's marker.
                if (expected != null && retiredDroidspacesRunId == expected.runId) return@synchronized true
                val saved = dsMarker.read()
                check(expected == null || expected == saved)
                if (saved != null) {
                    check(DroidspacesRuntime.signalOwned(saved.config, signal, runId = saved.runId))
                    if (retire) {
                        dsMarker.remove(saved)
                        if (expected != null) retiredDroidspacesRunId = expected.runId
                    }
                }
                true
            } catch (_: Exception) {
                listener.onLog("[dsh-app] $DS_CLEANUP_PENDING", "system")
                false
            }
        }

    companion object {
        const val DEFAULT_PORT = 3080
        const val GUEST_ENV = "{GUEST_ENV}"
        // Bootstrap budget (not a device measurement); token-to-port retains its own 90 seconds.
        private const val TOKEN_TIMEOUT_MS = 180_000L
        private val TOKEN_URL = Regex("""https?://[^\s'"]*[?&#]token=[A-Za-z0-9._~%-]+""")
        private val TOKEN_PARAM = Regex("""[?&#]token=([A-Za-z0-9._~%-]+)""")
        private const val DS_CLEANUP_PENDING = "droidspaces: previous run cleanup unconfirmed; retry with the previous container available. For a legacy or damaged record, verify the old engine is stopped before manually clearing files/runtime/droidspaces.active and no_backup/droidspaces-run.hmac in the app's data directory"

        fun canConnect(port: Int, host: String = "127.0.0.1"): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(host, port), 500); true }
        } catch (_: Exception) {
            false
        }

        fun pickPort(): Int {
            for (candidate in DEFAULT_PORT..DEFAULT_PORT + 20) {
                try {
                    ServerSocket(candidate, 1, InetAddress.getByName("127.0.0.1")).close()
                    return candidate
                } catch (_: Exception) {
                }
            }
            return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }
    }
}

private data class DroidspacesRun(val config: DroidspacesRuntime.Config, val runId: String)

/** The marker is beside rootfs; its signing key stays in Android's app-private no-backup dir.
 * Only an authenticated original target can become a root command after a process restart. */
private class DroidspacesRunMarker(rootfs: File, private val owner: String, private val privateDir: () -> File) {
    private val file = DroidspacesRuntime.markerFile(rootfs)
    private val scope = rootfs.canonicalPath.toByteArray(Charsets.UTF_8)

    fun newRun(config: DroidspacesRuntime.Config, runId: String): DroidspacesRun {
        val run = DroidspacesRun(config.copy(containerName = config.effectiveContainerName, user = config.effectiveUser,
            binaryPath = config.effectiveBinaryPath, workdir = config.effectiveWorkdir), runId)
        payload(run) // Reject invalid targets before either planning or saving them.
        return run
    }

    private fun payload(run: DroidspacesRun): ByteArray {
        val c = run.config
        val fields = listOf("dsh-go-run-1", c.appId, c.containerName, c.binaryPath, c.user, c.workdir, run.runId)
        val id = runCatching { UUID.fromString(run.runId) }.getOrNull()
        require(c.appId == owner && id != null && id.version() == 4 && id.variant() == 2 && id.toString() == run.runId &&
            fields.none { s -> s.any { it.isISOControl() } } &&
            c.containerName == c.effectiveContainerName && c.user == c.effectiveUser &&
            c.workdir == c.effectiveWorkdir && c.binaryPath == c.effectiveBinaryPath &&
            runCatching { DroidspacesRuntime.validateConfig(c) }.isSuccess) { "droidspaces: invalid run identity" }
        return fields.joinToString("\n").toByteArray(Charsets.UTF_8).also {
            require(it.size + TAG_BYTES <= MAX_BYTES) { "droidspaces: invalid run identity" }
        }
    }

    fun claim(run: DroidspacesRun) {
        val body = payload(run)
        val key = ByteArray(TAG_BYTES).also { SecureRandom().nextBytes(it) }
        // A fresh private key pins *this* record: replay of a previously valid run is not authority.
        // Neither file can replace an existing entry. Both are durable before the child can spawn.
        try {
            check(Files.notExists(keyFile.toPath(), NOFOLLOW_LINKS))
            publishNew(file, mac(body, key) + body)
            publishNew(keyFile, key)
        } catch (_: Exception) {
            throw IOException("droidspaces: ownership marker could not be reserved; verify the previous run before retrying")
        }
    }

    fun read(): DroidspacesRun? {
        val bytes = readBounded(file, MAX_BYTES)
        if (bytes == null) {
            // A missing marker with a live private witness is corruption, not an empty slot.
            check(Files.notExists(keyFile.toPath(), NOFOLLOW_LINKS))
            return null
        }
        check(bytes.size > TAG_BYTES)
        val key = checkNotNull(readBounded(keyFile, TAG_BYTES))
        val body = bytes.copyOfRange(TAG_BYTES, bytes.size)
        check(key.size == TAG_BYTES && MessageDigest.isEqual(bytes.copyOfRange(0, TAG_BYTES), mac(body, key)))
        val f = body.toString(Charsets.UTF_8).split('\n')
        check(f.size == 7)
        val run = DroidspacesRun(DroidspacesRuntime.Config(appId = f[1], containerName = f[2], binaryPath = f[3],
            user = f[4], workdir = f[5]), f[6])
        check(body.contentEquals(payload(run))) // version, semantic constraints and canonical encoding
        return run
    }

    fun remove(run: DroidspacesRun) {
        check(read() == run) { "droidspaces: ownership marker changed; cleanup unconfirmed" }
        Files.delete(file.toPath())
        syncDirectory(file.parentFile!!)
        Files.delete(keyFile.toPath())
        syncDirectory(keyFile.parentFile!!)
    }

    private val keyFile by lazy { File(privateDir(), "droidspaces-run.hmac") }
    private fun mac(body: ByteArray, key: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, algorithm)); update(scope); update(0.toByte()); doFinal(body)
    }

    private fun readBounded(f: File, max: Int): ByteArray? {
        val p = f.toPath()
        val attrs = try { Files.readAttributes(p, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
            catch (_: NoSuchFileException) { return null }
        check(attrs.isRegularFile && attrs.size() in 1L..max.toLong())
        return DataInputStream(Files.newInputStream(p, NOFOLLOW_LINKS)).use { input ->
            ByteArray(attrs.size().toInt()).also { input.readFully(it); check(input.read() == -1) }
        }
    }

    private fun publishNew(target: File, bytes: ByteArray) {
        val parent = target.parentFile!!
        val tmp = Files.createTempFile(parent.toPath(), ".dsh-run-", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { it.write(bytes); it.fd.sync() }
            Files.createLink(target.toPath(), tmp) // atomic CREATE_NEW, including against dangling symlinks
            syncDirectory(parent)
        } finally { Files.delete(tmp) }
    }

    companion object {
        private const val TAG_BYTES = 32
        private const val MAX_BYTES = 16 * 1024
    }
}

/** One sync(2): finished copies and renames are on disk before anything depends on them. */
internal fun syncFilesystems() {
    val sync = ProcessBuilder("/system/bin/sync").redirectErrorStream(true).start()
    sync.inputStream.use { it.readBytes() }
    val code = sync.waitFor()
    if (code != 0) throw IOException("sync exited with $code")
}
