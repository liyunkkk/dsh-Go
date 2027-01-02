package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
    private val startupTimeoutMinutes: Int = DEFAULT_STARTUP_TIMEOUT_MINUTES,
    private val knownProotTraceFailure: Boolean = false,
) {
    interface Listener {
        /** Raw display line and a separate copy with streamed private-key bodies removed. */
        fun onLog(line: String, stream: String, storageLine: String = line)
        /** The selected launcher actually started. No output can have reported readiness yet. */
        fun onSpawned(source: DshProcess) {}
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

    var host: String = "127.0.0.1"
        private set

    @Volatile var startupError: String? = null
        private set

    @Volatile var startupTimedOut: Boolean = false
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

    /** This process runs inside a Droidspaces native Linux container ([DroidspacesRuntime]). */
    var droidspaces: Boolean = false
        private set

    /** Launch-captured Droidspaces config; never re-read from mutable preferences during stop/writes. */
    var launchedDroidspacesConfig: DroidspacesRuntime.Config? = null
        private set

    @Volatile private var droidspacesInstanceId: String? = null
    @Volatile private var droidspacesPidFile: String? = null
    @Volatile private var droidspacesLaunchScript: String? = null
    @Volatile internal var storagePending = false
        private set
    private var containerSpawnedAt = 0L
    @Volatile private var webStartedAt = 0L

    /** True only once tawcroot-specific launch setup (dev-view or process spawn) begins. */
    @Volatile var tawcLaunchAttempted: Boolean = false

    val launchDiagnostics = LaunchDiagnostics()
    val executionMode: String? get() = launchDiagnostics.currentMode(process?.isAlive == true)

    // A matching port, pid file or deployment marker alone is never evidence of a live run.
    internal val liveForReattach: Boolean
        get() = readyReported && !stopping && startupError == null && process?.isAlive == true

    var directFallbackReason: String? = null
        private set

    /**
     * [binds] are extra proot `-b host:guest` mounts, inserted before the guest command.
     * [safe] boots the rescue profile instead of `web` (see [SafeMode.profileArg]).
     */
    fun start(guestEnv: Map<String, String>, binds: List<String> = emptyList(), safe: Boolean = false, phone: Boolean = false, directEngine: Boolean = false, directFailed: Boolean = false, searchOverlay: Boolean = false, authOverlay: Boolean = false, speechOverlay: Boolean = false, tawcEngine: Boolean = false, tawcFailed: Boolean = false, chrootEngine: Boolean = false, chrootFailed: Boolean = false, droidspacesEngine: Boolean = false, droidspacesFailed: Boolean = false, droidspacesConfig: DroidspacesRuntime.Config? = null, droidspacesProbe: DroidspacesRuntime.ProbeResult? = null, runtimeVersion: String? = null, phoneStorage: Boolean = false, agentsMdText: (() -> String)? = null, onLaunchMethod: ((Boolean) -> Unit)? = null) {
        check(process == null) { "already started" }
        // Priority: droidspaces > chroot > tawcroot > Direct > PRoot; safe mode stays PRoot unless droidspacesOnly.
        val dsConfig = droidspacesConfig ?: DroidspacesRuntime.Config()
        val droidspacesWanted = manifest.droidspacesOnly || (droidspacesEngine && !safe)
        val droidspacesMissing = if (droidspacesWanted) DroidspacesRuntime.unavailable(dsConfig) else null
        val droidspacesNotRunning = if (droidspacesWanted && droidspacesMissing == null && !droidspacesFailed &&
            droidspacesProbe != null && !droidspacesProbe.containerRunning) DroidspacesRuntime.CONTAINER_NOT_RUNNING else null
        val willUseDroidspaces = droidspacesWanted && droidspacesMissing == null &&
            (manifest.droidspacesOnly || (!droidspacesFailed && droidspacesNotRunning == null))
        // Clean up any orphaned Droidspaces instance from a previous sudden app kill.
        // If launching into the same Droidspaces container, defer cleanup into syncLaunchFiles()
        // so we save one full `su -c droidspaces` round-trip (~150-200ms).
        val dsMarkerFile = DroidspacesRuntime.markerFile(rootfs)
        var deferredStaleMarker: DroidspacesRuntime.ActiveMarker? = null
        if (dsMarkerFile.exists()) {
            val stale = runCatching { DroidspacesRuntime.ActiveMarker.parse(dsMarkerFile.readText()) }.getOrNull()
            if (stale != null) {
                val sameContainer = willUseDroidspaces &&
                    stale.containerName == dsConfig.effectiveContainerName &&
                    stale.binaryPath == dsConfig.effectiveBinaryPath
                if (sameContainer) {
                    deferredStaleMarker = stale
                } else {
                    DroidspacesRuntime.signalInstance(
                        config = stale.toConfig(),
                        instanceId = stale.instanceId,
                        pidFile = stale.pidFile,
                        signal = "KILL",
                        launchScriptPath = stale.launchScriptPath,
                    )
                }
            }
            // Keep the marker until the same-container sync actually cleaned it up.
            if (deferredStaleMarker == null) runCatching { dsMarkerFile.delete() }
        }
        if (manifest.droidspacesOnly) {
            if (droidspacesMissing != null) {
                throw IllegalStateException("当前 Droidspaces 配置不可用（$droidspacesMissing），请检查容器名称与路径")
            }
            if (droidspacesProbe != null && !droidspacesProbe.containerRunning) {
                throw IllegalStateException(
                    droidspacesProbe.error ?: "Droidspaces 容器「${dsConfig.effectiveContainerName}」未运行，请先启动容器",
                )
            }
            startInDroidspaces(
                dsConfig = dsConfig,
                probe = droidspacesProbe,
                runtimeVersion = runtimeVersion ?: manifest.runtimeVersion,
                guestEnv = guestEnv,
                safe = safe,
                phone = phone,
                searchOverlay = searchOverlay,
                authOverlay = authOverlay,
                speechOverlay = speechOverlay,
                phoneStorage = phoneStorage,
                agentsMdText = agentsMdText,
                dsMarkerFile = dsMarkerFile,
                staleMarker = deferredStaleMarker,
                onLaunchMethod = onLaunchMethod,
            )
            return
        }
        val droidspacesReady = droidspacesWanted && !droidspacesFailed && droidspacesMissing == null && droidspacesNotRunning == null
        if (droidspacesReady) {
            startInDroidspaces(
                dsConfig = dsConfig,
                probe = droidspacesProbe,
                runtimeVersion = runtimeVersion ?: manifest.runtimeVersion,
                guestEnv = guestEnv,
                safe = false,
                phone = phone,
                searchOverlay = searchOverlay,
                authOverlay = authOverlay,
                speechOverlay = speechOverlay,
                phoneStorage = phoneStorage,
                agentsMdText = agentsMdText,
                dsMarkerFile = dsMarkerFile,
                staleMarker = deferredStaleMarker,
                onLaunchMethod = onLaunchMethod,
            )
            return
        }
        val chrootWanted = chrootEngine && !safe
        val chrootMissing = if (chrootWanted) ChrootLaunch.unavailable(rootfs) else null
        val chrootReady = chrootWanted && !chrootFailed && chrootMissing == null
        val tawcWanted = !chrootReady && tawcEngine && !safe
        val tawcMissing = if (tawcWanted) TawcrootLaunch.unavailable(context.applicationInfo.nativeLibraryDir, android.os.Build.VERSION.SDK_INT) else null
        val tawcReady = tawcWanted && !tawcFailed && tawcMissing == null
        val chrootMarker = ChrootLaunch.markerFile(rootfs)
        if (chrootMarker.exists()) {
            val stalePid = runCatching { File(rootfs, "tmp/dsh-web.pid").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }.getOrNull()
            val maybeAlive = (stalePid != null && File("/proc/$stalePid").exists()) || canConnect(DEFAULT_PORT)
            if (maybeAlive) {
                ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL", pidHint = stalePid)
            }
            runCatching { chrootMarker.delete() }
        }
        val cleanup = reapStrays(allowObservationGap = true)
        if (cleanup.complete && manifest.launchEnv["PROOT_L2S_DIR"] == "{ROOTFS}/root/.l2s") {
            try {
                L2sMigration.recoverStore(rootfs)?.let { listener.onLog("[dsh-app] $it", "system") }
            } catch (e: IOException) {
                listener.onLog("[dsh-app] check /root/.l2s in the terminal: ${e.javaClass.simpleName}", "system")
            }
        }
        var selection = if (chrootReady || tawcReady) DirectLaunch.select(rootfs, requested = true, safe = false)
            else DirectLaunch.select(rootfs, directEngine, safe, directFailed)
        // Only PRoot's fake hard links stand in the way: tidy them once no runtime process is left.
        val tidy = selection.fallbackReason == DirectLaunch.INCOMPATIBLE
        if (tidy && cleanup.complete) selection = tidyLinks(binds)
        chroot = chrootReady && selection.direct
        tawc = tawcReady && selection.direct
        direct = selection.direct && !chrootReady && !tawcReady
        directFallbackReason = selection.fallbackReason ?: when {
            droidspacesWanted && droidspacesFailed -> DroidspacesRuntime.FAILED
            droidspacesMissing != null -> droidspacesMissing
            droidspacesNotRunning != null -> droidspacesNotRunning
            chrootWanted && chrootFailed -> ChrootLaunch.FAILED
            chrootMissing != null -> chrootMissing
            tawcWanted && tawcFailed -> TawcrootLaunch.FAILED
            tawcMissing != null -> tawcMissing
            (directEngine || tawcEngine || chrootEngine || droidspacesEngine) && safe -> "safeRecovery"
            else -> null
        }
        launchDiagnostics.selected(if (chroot) "chroot" else if (tawc) "tawcroot" else if (direct) "direct" else "proot", directFallbackReason)
        check(!cleanup.ownedRemaining) { "runtime cleanup incomplete; stop the engine and retry" }
        if (!cleanup.complete) listener.onLog("[dsh-app] starting with incomplete process observation; no captured runtime identities remain", "system")
        val pidFile = File(rootfs, "tmp/dsh-web.pid")
        pidFile.delete() // also removes a stale/dangling symlink; never reuse a previous run's PID
        check(!java.nio.file.Files.exists(pidFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "cannot remove stale runtime pid file" }
        port = pickPort()
        val tmp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        if (cleanup.canPruneTemp) {
            val reclaimed = ProotTempFiles.prune(tmp) { pid -> ProcessReader.uid(pid) == null }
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
        manifest.launchEnv.forEach { (k, v) -> env[k] = expand(v) }
        if (!guestEnvPlaced) env.putAll(effectiveGuestEnv)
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
        // tawcroot's stored hard links are only readable under tawcroot: make them files first.
        if (!tawc && TawcrootLinks.pending(rootfs)) {
            check(cleanup.complete) { "runtime cleanup incomplete; stop the engine and retry" }
            untangleTawcroot()
        }
        if (!direct && cleanup.complete) {
            try {
                if (restoreEngineShimMode(rootfs, manifest.shimSha256)) {
                    listener.onLog("[dsh-app] restored owner execute permission on the bundled DSH launcher", "system")
                }
                if (restoreMissingGuestShell(rootfs)) {
                    listener.onLog("[dsh-app] restored missing /bin/sh link to dash", "system")
                }
            } catch (e: IOException) {
                listener.onLog("[dsh-app] checking guest launch files: ${e.javaClass.simpleName}", "system")
            }
        }
        if (direct) {
            val plan = DirectLaunch.prepare(rootfs, manifest.abi, argv, env.toMap())
            builder.command(plan.argv).directory(plan.cwd)
            env.clear()
            env.putAll(plan.environment)
        }
        if (tawcPlan != null) {
            tawcLaunchAttempted = true
            if (sameBind in launchArgv && !TawcrootLaunch.prepareAliasParents(rootfs)) {
                listener.onLog("[dsh-app] tawcroot: could not prepare parent directories for legacy Direct paths", "system")
            }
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

        if (!direct && !tawc && !chroot) {
            val kernel = Os.uname().release
            DirectLaunch.prepareProotHost(builder.command(), env, kernel, File("/apex").isDirectory, knownProotTraceFailure)
            if (env["PROOT_NO_SECCOMP"] == "1") {
                listener.onLog("[dsh-app] PRoot: standard syscall tracing (kernel $kernel, runtime ${manifest.abi})", "system")
            }
        }

        readyReported = false
        if (directFallbackReason == DirectLaunch.INCOMPATIBLE) listener.onLog("[dsh-app] direct fallback: proot hard-link backing files need compatible launch; user preference and data retained", "system")
        if (directFallbackReason == DirectLaunch.FAILED) listener.onLog("[dsh-app] direct fallback: direct launch failed before with this runtime; turn Direct on again to retry", "system")
        if (directFallbackReason == TawcrootLaunch.FAILED) listener.onLog("[dsh-app] tawcroot fallback: tawcroot failed to start before with this runtime; turn tawcroot on again to retry", "system")
        if (directFallbackReason == ChrootLaunch.FAILED) listener.onLog("[dsh-app] chroot fallback: chroot failed to start before with this runtime; turn chroot on again to retry", "system")
        if (directFallbackReason == DroidspacesRuntime.FAILED) listener.onLog("[dsh-app] droidspaces fallback: droidspaces failed to start before with this runtime; turn Droidspaces on again to retry", "system")
        if (directFallbackReason == DroidspacesRuntime.CONTAINER_NOT_RUNNING) listener.onLog("[dsh-app] droidspaces fallback: target container is not running; compatible launch this time", "system")
        listener.onLog("[dsh-app] launch method: ${if (chroot) "chroot" else if (tawc) "tawcroot" else if (direct) "direct-glibc" else "proot"}${if ((directEngine || tawcEngine || chrootEngine || droidspacesEngine) && safe) " (safe recovery)" else ""}", "system")
        listener.onLog("[dsh-app] launching ${builder.command().joinToString(" ") { redactLaunchArgument(it) }}", "system")
        // stop() came in while this was being prepared: don't launch at all.
        if (stopping) {
            chrootPlan?.scriptFile?.delete()
            listener.onExit(this, 0, true)
            return
        }
        onLaunchMethod?.invoke(direct)
        if (chroot) runCatching { chrootMarker.writeText("1") }
        if (tawcPlan != null) tawcLaunchAttempted = true
        val p = try {
            builder.start()
        } catch (e: Throwable) {
            chrootPlan?.scriptFile?.delete()
            if (chroot) runCatching { chrootMarker.delete() }
            throw e
        }
        process = p
        launchDiagnostics.spawned()
        listener.onSpawned(this)
        val out = pump(p.inputStream.bufferedReader(), "stdout")
        val err = pump(p.errorStream.bufferedReader(), "stderr")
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
                if (chroot) ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL")
                killStrays()
            }
            chrootPlan?.scriptFile?.delete()
            if (chroot) runCatching { chrootMarker.delete() }
            listener.onExit(this, code, expectedExit)
        }
        // The port deadline starts only after a token. A stuck loader/Node can emit nothing.
        thread(name = "dsh-start-deadline", isDaemon = true) {
            val failure = awaitStartupToken(startupSignal, startupTimeoutMinutes) ?: return@thread
            synchronized(this) {
                // Token detection and stop share this lock; a late deadline cannot retire either.
                if (process === p && p.isAlive && !readyReported && !stopping) {
                    failStart(failure, timedOut = true)
                }
            }
        }
        if (stopping) stop()
    }

    private fun startInDroidspaces(
        dsConfig: DroidspacesRuntime.Config,
        probe: DroidspacesRuntime.ProbeResult?,
        runtimeVersion: String,
        guestEnv: Map<String, String>,
        safe: Boolean,
        phone: Boolean,
        searchOverlay: Boolean,
        authOverlay: Boolean,
        speechOverlay: Boolean,
        phoneStorage: Boolean,
        agentsMdText: (() -> String)?,
        dsMarkerFile: File,
        staleMarker: DroidspacesRuntime.ActiveMarker? = null,
        onLaunchMethod: ((Boolean) -> Unit)?,
    ) {
        droidspaces = true
        chroot = false
        tawc = false
        direct = false
        directFallbackReason = null
        launchDiagnostics.selected(DroidspacesRuntime.MODE_DROIDSPACES, null)
        // Reap any lingering local rootfs processes before taking over the port.
        val cleanup = reapStrays(allowObservationGap = true)
        check(!cleanup.ownedRemaining) { "runtime cleanup incomplete; stop the engine and retry" }

        port = pickPort()
        val hostNetwork = probe?.hostNetwork != false
        val containerIp = probe?.containerIp?.takeIf { it.isNotBlank() && it != "127.0.0.1" }
        val hostBind: String
        if (hostNetwork) {
            hostBind = "127.0.0.1"
            host = "127.0.0.1"
        } else {
            listener.onLog("[dsh-app] droidspaces: container '${dsConfig.effectiveContainerName}' is not using --net=host; recommend enabling --net=host for Phone Control MCP and loopback access", "system")
            if (containerIp != null) {
                hostBind = "0.0.0.0"
                host = containerIp
            } else {
                hostBind = "127.0.0.1"
                host = "127.0.0.1"
            }
        }

        if (manifest.droidspacesOnly) {
            DroidspacesRuntime.verifyEngineInstalled(
                config = dsConfig,
                probe = probe,
                onLog = { listener.onLog(it, "system") },
            )
        } else {
            DroidspacesRuntime.ensureEngineDeployed(
                config = dsConfig,
                rootfs = rootfs,
                runtimeVersion = runtimeVersion,
                alreadyDeployed = probe?.engineDeployed == true,
                onLog = { listener.onLog(it, "system") },
            )
        }

        val patchPaths = if (safe) emptyList() else buildList {
            if (phone && File(rootfs, PhoneGuest.PATCH.removePrefix("/")).isFile) {
                add(PhoneGuest.PATCH)
                phoneMounted = true
            }
            if (searchOverlay && SessionSearchGuest.file(rootfs).isFile) add(SessionSearchGuest.PATCH)
            if (authOverlay && AppAuthGuest.file(rootfs).isFile) add(AppAuthGuest.PATCH)
            if (speechOverlay && SpeechGuest.file(rootfs).isFile) add(SpeechGuest.PATCH)
        }

        val instanceId = DroidspacesRuntime.newInstanceId()
        val pidFile = "/tmp/dsh-go-web-$instanceId.pid"
        val launchScriptPath = "/tmp/.dsh-go-launch-$instanceId.sh"
        val launchScript = DroidspacesRuntime.buildLaunchScript(
            config = dsConfig,
            hostBind = hostBind,
            port = port,
            instanceId = instanceId,
            pidFile = pidFile,
            guestEnv = guestEnv,
            patchPaths = patchPaths,
            safe = safe,
        )

        val renderedAgents = agentsMdText?.invoke()
        // Sync overlays, AGENTS.md, and transient 0700 launch script in one single su/tar invocation.
        val syncAt = SystemClock.elapsedRealtime()
        DroidspacesRuntime.syncLaunchFiles(
            config = dsConfig,
            rootfs = rootfs,
            agentsMdText = renderedAgents,
            phoneStorage = phoneStorage,
            launchScriptPath = launchScriptPath,
            launchScriptContent = launchScript,
            staleMarker = staleMarker,
        )
        val syncedAt = SystemClock.elapsedRealtime()
        if (staleMarker != null) runCatching { dsMarkerFile.delete() }

        val hostCmd = DroidspacesRuntime.buildDroidspacesCommand(
            config = dsConfig,
            guestArgs = listOf("/bin/sh", launchScriptPath),
            asRoot = false,
            // Hold stdin open as a kernel-level lifecycle tether: if the Android app dies
            // (even via SIGKILL), the pipe EOF immediately stops dsh web inside the container.
            forwardStdin = true,
        )
        val builder = ProcessBuilder(hostCmd).directory(context.filesDir)
        val env = builder.environment()
        env.clear()
        env["PATH"] = "/system/bin:/system/xbin"
        env["HOME"] = context.filesDir.absolutePath
        env["ANDROID_ROOT"] = System.getenv("ANDROID_ROOT") ?: "/system"
        env["ANDROID_DATA"] = System.getenv("ANDROID_DATA") ?: "/data"

        readyReported = false
        listener.onLog("[dsh-app] launch method: droidspaces (container=${dsConfig.effectiveContainerName}, net=${if (hostNetwork) "host" else "nat:$host"}, dshHome=${dsConfig.dshHomeDir})", "system")
        listener.onLog("[dsh-app] launching ${builder.command().joinToString(" ") { redactLaunchArgument(it) }}", "system")

        if (stopping) {
            DroidspacesRuntime.signalInstance(dsConfig, instanceId, pidFile, "KILL", launchScriptPath)
            listener.onExit(this, 0, true)
            return
        }

        launchedDroidspacesConfig = dsConfig
        droidspacesInstanceId = instanceId
        droidspacesPidFile = pidFile
        droidspacesLaunchScript = launchScriptPath
        onLaunchMethod?.invoke(false)

        val marker = DroidspacesRuntime.ActiveMarker(
            containerName = dsConfig.effectiveContainerName,
            user = dsConfig.effectiveUser,
            binaryPath = dsConfig.effectiveBinaryPath,
            instanceId = instanceId,
            pidFile = pidFile,
            launchScriptPath = launchScriptPath,
        )
        runCatching { dsMarkerFile.writeText(marker.toJson()) }

        val spawnAt = SystemClock.elapsedRealtime()
        val p = try {
            builder.start()
        } catch (e: Throwable) {
            DroidspacesRuntime.signalInstance(dsConfig, instanceId, pidFile, "KILL", launchScriptPath)
            runCatching { dsMarkerFile.delete() }
            throw e
        }
        process = p
        containerSpawnedAt = SystemClock.elapsedRealtime()
        launchDiagnostics.spawned()
        listener.onSpawned(this)
        listener.onLog("[dsh-app] startup-stage: sync ${syncedAt - syncAt} ms, spawn ${containerSpawnedAt - spawnAt} ms", "system")
        val out = pump(p.inputStream.bufferedReader(), "stdout")
        val err = pump(p.errorStream.bufferedReader(), "stderr")
        waiter = thread(name = "dsh-wait", isDaemon = true) {
            val code = try { p.waitFor() } catch (_: InterruptedException) { -1 }
            startupSignal.countDown()
            try {
                out.join(2000)
                err.join(2000)
            } catch (_: InterruptedException) {
            }
            val stopThread = synchronized(this) {
                process = null
                stopper
            }
            stopThread?.join()
            if (stopThread == null) {
                DroidspacesRuntime.signalInstance(dsConfig, instanceId, pidFile, "KILL", launchScriptPath)
            }
            runCatching { dsMarkerFile.delete() }
            listener.onExit(this, code, expectedExit)
        }
        thread(name = "dsh-start-deadline", isDaemon = true) {
            val failure = awaitStartupToken(startupSignal, startupTimeoutMinutes) ?: return@thread
            synchronized(this) {
                if (process === p && p.isAlive && !readyReported && !stopping) {
                    failStart(failure, timedOut = true)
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
    @Synchronized fun failStart(message: String, timedOut: Boolean = false) {
        if (stopping) {
            // STOP may have preceded spawn, then setup failed before start's final stop().
            // Preserve its expected-exit/error facts while cleaning any process now present.
            stop(expected = false)
            return
        }
        startupTimedOut = timedOut
        startupError = message
        listener.onLog("[dsh-app] start failed: $message", "system")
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
            try {
                if (droidspaces) {
                    val dsCfg = launchedDroidspacesConfig
                    val dsId = droidspacesInstanceId
                    val dsPid = droidspacesPidFile
                    val dsScript = droidspacesLaunchScript
                    // Closing stdin immediately wakes the container-side EOF watchdog (zero extra su latency).
                    runCatching { p.outputStream.close() }
                    if (dsCfg != null && dsId != null && dsPid != null && p.isAlive) {
                        DroidspacesRuntime.signalInstance(dsCfg, dsId, dsPid, "TERM")
                    }
                    if (!waitExit(p, 5000)) {
                        if (dsCfg != null && dsId != null && dsPid != null) {
                            DroidspacesRuntime.signalInstance(dsCfg, dsId, dsPid, "KILL", dsScript)
                        }
                    }
                } else {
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
                }
            } finally {
                try {
                    if (p.isAlive) p.destroyForcibly()
                } finally {
                    if (droidspaces) {
                        val dsCfg = launchedDroidspacesConfig
                        val dsId = droidspacesInstanceId
                        val dsPid = droidspacesPidFile
                        val dsScript = droidspacesLaunchScript
                        if (dsCfg != null && dsId != null && dsPid != null) {
                            DroidspacesRuntime.signalInstance(dsCfg, dsId, dsPid, "KILL", dsScript)
                        }
                    } else {
                        // Reap tracees before waiting: an OEM Process.waitFor may not
                        // return until they exit. The waiter still retains this owner.
                        val clean = killStrays()
                        if (chroot && (!clean || p.isAlive)) ChrootLaunch.signalOwnedByRoot(rootfs.canonicalPath, "KILL")
                    }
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

    private fun guestPid(): Int? =
        File(rootfs, "tmp/dsh-web.pid").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()

    /** Diagnostics must not change the set of processes retained for cleanup. */
    internal fun memoryKb(): Map<String, Long> = runCatching {
        if (process?.isAlive != true) return emptyMap()
        val pid = guestPid() ?: return emptyMap()
        RuntimeProcessOwnership.memoryKb(
            processSnapshot().records, setOf(rootfs.absolutePath, rootfs.canonicalPath),
            AndroidProcess.myPid(), pid, Os.sysconf(OsConstants._SC_PAGESIZE),
        )
    }.getOrDefault(emptyMap())

    private fun captureGuestRecord(): RuntimeProcessRecord? {
        return try {
            val pid = guestPid() ?: return null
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
                    if (droidspaces && !readyReported && stream == "stdout" && webStartedAt == 0L) {
                        when (line) {
                            DroidspacesRuntime.STORAGE_PENDING -> {
                                storagePending = true
                                return@forEach
                            }
                            DroidspacesRuntime.WEB_STARTED -> {
                                webStartedAt = SystemClock.elapsedRealtime()
                                listener.onLog("[dsh-app] startup-stage: container to web ${webStartedAt - containerSpawnedAt} ms", "system")
                                return@forEach
                            }
                        }
                    }
                    listener.onLog(line, stream, redactor.line(line))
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
        val urlAt = SystemClock.elapsedRealtime()
        startupSignal.countDown()
        val base = "http://$host:$port"
        thread(name = "dsh-ready", isDaemon = true) {
            val deadline = System.currentTimeMillis() + 90_000
            var delayMs = 20L
            while (System.currentTimeMillis() < deadline && !stopping && process?.isAlive == true) {
                if (canConnect(port, host)) {
                    if (droidspaces) {
                        val acceptedAt = SystemClock.elapsedRealtime()
                        val web = webStartedAt.takeIf { it > 0L && it <= urlAt }
                        val webTime = if (web == null) "" else "web to URL ${urlAt - web} ms, "
                        listener.onLog("[dsh-app] startup-stage: ${webTime}URL to listening ${acceptedAt - urlAt} ms", "system")
                    }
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
                failStart("token seen but $host:$port never accepted connections", timedOut = true)
            }
        }
    }

    /** Reads only this app's uid. Environment values are used for ownership, never logged. */
    internal object ProcessReader : RuntimeProcessReader {
        override fun pids(): List<Int> = (File("/proc").listFiles() ?: throw IOException("cannot enumerate /proc"))
            .mapNotNull { it.name.toIntOrNull() }
        override fun uid(pid: Int): Int? = try {
            Os.stat("/proc/$pid").st_uid
        } catch (error: ErrnoException) {
            when (error.errno) {
                OsConstants.ENOENT, OsConstants.ESRCH -> null
                OsConstants.EACCES, OsConstants.EPERM -> RuntimeProcessOwnership.statusUid(text(pid, "status")) ?: throw error
                else -> throw error
            }
        } catch (_: NoSuchFileException) { null }
        private fun text(pid: Int, name: String): String = Files.readAllBytes(File("/proc/$pid/$name").toPath()).toString(Charsets.UTF_8)
        override fun stat(pid: Int): String = text(pid, "stat")
        override fun command(pid: Int): String = text(pid, "cmdline")
        override fun environment(pid: Int): String = text(pid, "environ")
        override fun cwd(pid: Int): String = Os.readlink("/proc/$pid/cwd")
    }

    private fun processSnapshot(known: Set<Int> = emptySet()): RuntimeProcessSnapshot =
        RuntimeProcessOwnership.scan(ProcessReader, AndroidProcess.myUid(), AndroidProcess.myPid(), known)

    private fun remember(snapshot: RuntimeProcessSnapshot) {
        snapshot.retired.forEach { cleanupKnown.remove(it) }
        for (record in snapshot.records) {
            if (cleanupKnown[record.pid]?.let { it != record.started } == true) cleanupKnown.remove(record.pid)
        }
    }

    /** Reap a captured process tree before releasing #17 ownership to another launch. */
    @Synchronized fun killStrays(): Boolean = reapStrays().complete

    internal data class CleanupResult(
        val complete: Boolean,
        val ownedRemaining: Boolean,
        val canPruneTemp: Boolean = false,
        // A retained identity still blocks startup, but only a live match proves it is running.
        private val observedOwned: Boolean = ownedRemaining,
    ) {
        fun requireStoppedForUpgrade() {
            if (!complete) throw RuntimeUpgradeBlocked(if (observedOwned) "running" else "observation_failed")
        }
    }

    /** Unknown ambient processes are not proof of ownership. Startup may
     * continue after reaping every captured identity, while
     * killStrays itself still reports the observation as incomplete. */
    @Synchronized internal fun reapStrays(allowObservationGap: Boolean = false): CleanupResult = synchronized(cleanupState) {
        reapStraysLocked(allowObservationGap)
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
                    (if (snapshot.uncertain.isNotEmpty()) "; first missing: ${snapshot.missingSummary}" else "") +
                    if (snapshot.enumerationFailed) "; /proc enumeration unavailable" else "", "system")
                return CleanupResult(false, ownedRemaining, observedOwned = owned.isNotEmpty())
            }
            Thread.sleep(25)
        }
    }

    companion object {
        const val DEFAULT_PORT = 3080
        const val GUEST_ENV = "{GUEST_ENV}"
        // Bootstrap budget (not a device measurement); token-to-port retains its own 90 seconds.
        const val DEFAULT_STARTUP_TIMEOUT_MINUTES = 3

        internal fun awaitStartupToken(signal: CountDownLatch, minutes: Int): String? {
            val seconds = TimeUnit.MINUTES.toSeconds(minutes.toLong())
            if (signal.await(seconds, TimeUnit.SECONDS)) return null
            return "no startup token received within ${seconds}s"
        }

        private val TOKEN_URL = Regex("""https?://[^\s'"]*[?&#]token=[A-Za-z0-9._~%-]+""")
        private val TOKEN_PARAM = Regex("""[?&#]token=([A-Za-z0-9._~%-]+)""")
        private val SECRET_KEY = Regex("(?i)(key|token|secret|password|_proxy$)")
        private val EMBEDDED_SECRET = Regex("""(?i)\b([A-Za-z0-9_]*(?:key|token|secret|password|_proxy)[A-Za-z0-9_]*)=[^\s'"]+""")

        internal fun redactLaunchArgument(arg: String): String {
            val eq = arg.indexOf('=')
            if (eq > 0 && !arg.substring(0, eq).contains(' ')) {
                val key = arg.substring(0, eq)
                if (SECRET_KEY.containsMatchIn(key)) return "$key=***"
            }
            return EMBEDDED_SECRET.replace(arg) { m -> "${m.groupValues[1]}=***" }
        }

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

/** One sync(2): finished copies and renames are on disk before anything depends on them. */
internal fun syncFilesystems() {
    val sync = ProcessBuilder("/system/bin/sync").redirectErrorStream(true).start()
    sync.inputStream.use { it.readBytes() }
    val code = sync.waitFor()
    if (code != 0) throw IOException("sync exited with $code")
}
