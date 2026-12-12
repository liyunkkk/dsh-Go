package io.github.ccch1mneyyy.dsh_app.runtime

import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.R
import android.content.Context
import io.github.ccch1mneyyy.dsh_app.files.saf.RootMaintenanceActiveException
import io.github.ccch1mneyyy.dsh_app.files.saf.SafSharePrefs
import io.github.ccch1mneyyy.dsh_app.performance.PerformancePolicy
import android.content.Intent
import android.net.LinkProperties
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import io.github.ccch1mneyyy.dsh_app.phone.DiagnosticsTool
import org.json.JSONArray
import org.json.JSONObject
import io.github.ccch1mneyyy.dsh_app.phone.skills.PhoneSkillStore
import io.github.ccch1mneyyy.dsh_app.phone.skills.PhoneSkillValidation
import io.github.ccch1mneyyy.dsh_app.phone.skills.PhoneSkillProblem
import io.github.ccch1mneyyy.dsh_app.phone.skills.PhoneSkillRoute
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/**
 * Process-wide owner of the local runtime: install state, the DSH process, logs, and the
 * failure detection / safe mode around it.
 * The Flutter plugin and the foreground service both talk to this singleton.
 */
class RuntimeController private constructor(private val app: Context) : DshProcess.Listener {

    enum class Phase(val wire: String) {
        NOT_INSTALLED("notInstalled"), INSTALLING("installing"), INSTALLED("installed"),
        STARTING("starting"), RUNNING("running"), STOPPING("stopping"), ERROR("error"),
    }

    fun interface EventSink {
        fun emit(event: Map<String, Any?>)
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "dsh-runtime") }
    private val sinks = LinkedHashSet<EventSink>()
    private val statusPublishLock = Any()
    private val logDir = File(app.filesDir, "runtime/logs")
    private val runtimeLogs = RuntimeLogs(
        File(logDir, "dsh.log"), SystemClock::elapsedRealtime,
        post = { action -> main.post { action() } },
        deliver = { entries ->
            val event = mapOf("type" to "logs", "entries" to entries.map { it.toMap() })
            val targets = synchronized(sinks) { sinks.toList() }
            targets.forEach { it.emit(event) }
        },
    )
    private val lkgFile = File(app.filesDir, "runtime/lkg/lkg.json")
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val safShare = SafSharePrefs.get(app)
    private val workspaceRecovery = WorkspaceRecoveryMode(prefs.getBoolean(K_WORKSPACE_RECOVERY, false))
    private val serviceRecovery = RuntimeServiceRecovery(
        RuntimeServiceRecovery.Snapshot.decode(prefs.getInt(K_SERVICE_RECOVERY, -1)),
    ) { snapshot ->
        runCatching {
            val edit = prefs.edit()
            if (snapshot == null) edit.remove(K_SERVICE_RECOVERY) else edit.putInt(K_SERVICE_RECOVERY, snapshot.encode())
            edit.apply()
            true
        }.getOrElse {
            note("[dsh-app] service recovery hint update failed; system recreation disabled")
            false
        }
    }

    val manifest: RuntimeManifest by lazy { RuntimeManifest.load(app) }
    private val installer by lazy { RuntimeInstaller(app, manifest, ::note) }
    @Volatile private var process: DshProcess? = null
    @Volatile private var launchQueued = false
    @Volatile private var eagerStartGen = 0
    @Volatile private var lastLaunch: LaunchDiagnostics? = null
    /** The start in progress is turning PRoot's fake hard links into real files (see [L2sMigration]). */
    @Volatile private var tidyingFiles = false
    @Volatile private var droidspacesProbe: Pair<DroidspacesRuntime.Config, DroidspacesRuntime.ProbeResult>? = null
    // Set before queuing a manual deployment and released after its verification finishes.
    @Volatile private var droidspacesSyncing = false
    private val droidspacesIo = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dsh-droidspaces-io").apply { isDaemon = true }
    }

    @Volatile var phase: Phase = Phase.NOT_INSTALLED
        private set
    @Volatile private var baseUrl: String? = null
    @Volatile private var token: String? = null
    @Volatile private var error: String? = null
    @Volatile private var pendingEnv: Map<String, String> = emptyMap()
    @Volatile private var pendingPhoneStorage = false
    /** Whether the managed AGENTS.md tells the model about ```dsh-ui views (settings, on by default). */
    @Volatile private var pendingVisualReplies = true

    // Safe mode and failure detection. State that must survive the app being killed lives in [prefs].
    @Volatile private var safeState = SafeState.parse(prefs.getString(K_SAFE_STATE, null))
    @Volatile private var safeReason: String? = prefs.getString(K_SAFE_REASON, null)
    @Volatile private var strikes = prefs.getInt(K_STRIKES, 0)
    /** Latest unexpected exit; the failure card shows it until a later run gets going. */
    @Volatile private var failure: RunFailure? = readFailure(K_FAILURE)

    /** Latest failure of the main profile (normal mode): what safe mode is there to fix. */
    @Volatile private var mainFailure: RunFailure? = readFailure(K_MAIN_FAILURE)

    /** Mode of the current (or last) launched process. */
    @Volatile private var runSafe = false
    @Volatile private var runGen = 0
    @Volatile private var stopGen = -1
    @Volatile private var resetting = false
    // A phone draft save may stage only within the ready runtime captured by its button press.
    // Independent of bundled-skill attachment grants; it never borrows their write permission.
    @Volatile private var phoneSkillStoppedGeneration = -1
    // Retire skill writes at the stop request, before the Service receives ACTION_STOP.
    // This gate does not change process lifecycle or A5's ownership/launch decisions.
    private val managedSkillGate = ManagedSkillRuntimeGate()
    private val managedSkills = ManagedSkillQueue(
        execute = { action -> worker.execute { action() } },
        deliver = { action ->
            if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post { action() }
        },
    )
    private val autoRestarts = ArrayDeque<Long>()
    @Volatile private var readyAt: Long? = null
    @Volatile private var healthyAt: Long? = null

    /** The main profile as it was when the current normal run booted; becomes the LKG when healthy. */
    @Volatile private var bootProfile: ProfileSnapshot? = null
    private val runTail = ArrayDeque<String>()
    private val networkAccess = NetworkAccess()
    private val dnsLog = DnsConfigLog()

    /** Start → spawn → listening, logged in one line when DSH comes up. */
    private val timeline = StartupTimeline.forThisProcess()

    /** The process being started or running is a safe-mode one. */
    val safeRun: Boolean get() = runSafe

    init {
        phase = try {
            if (installer.isCurrent()) Phase.INSTALLED else Phase.NOT_INSTALLED
        } catch (e: Exception) {
            error = "manifest: ${e.message}"
            Phase.ERROR
        }
        if (safShare.state.rootMaintenanceEnabled) {
            serviceRecovery.clear()
            worker.execute {
                synchronized(this) { safShare.state.beginRootChange() }
                try {
                    checkMaintenanceStopped()
                    safShare.state.confirmRootStopped()
                } catch (e: Exception) {
                    note("[dsh-app] root maintenance is waiting for runtime cleanup: ${e.message}")
                } finally {
                    safShare.state.endRootChange()
                    SafSharePrefs.notifyRootsChanged(app)
                    emitStatus()
                }
            }
        }
    }

    fun addSink(sink: EventSink) = synchronized(sinks) { sinks += sink }
    fun removeSink(sink: EventSink) = synchronized(sinks) { sinks -= sink }

    internal fun shouldAutoStart(autoStart: Boolean): Boolean =
        !safShare.state.runtimeBlocked &&
            LaunchStart.shouldStart(autoStart, phase.wire, safeState.wire, autoSafe(), strikes)

    fun status(): Map<String, Any?> {
        val direct = directEngine()
        val tawc = tawcEngine()
        val chroot = chrootEngine()
        val droidspaces = droidspacesEngine()
        val dsCfg = droidspacesConfig()
        return mapOf(
            "abi" to (runCatching { manifest.abi }.getOrNull() ?: Build.SUPPORTED_ABIS.firstOrNull()),
            "bundledVersion" to runCatching { manifest.runtimeVersion }.getOrNull(),
            "installedVersion" to runCatching { installer.installedVersion() }.getOrNull(),
            "dshVersion" to runCatching { manifest.dshVersion }.getOrNull(),
            "nodeVersion" to runCatching { manifest.nodeVersion }.getOrNull(),
            "phase" to phase.wire,
            "baseUrl" to baseUrl,
            "token" to token,
            "managedSkillGeneration" to managedSkillGate.generationFor(token),
            "error" to error,
            "mode" to if (currentModeSafe()) "safe" else "normal",
            "safeState" to safeState.wire,
            "safeReason" to safeReason,
            "strikes" to strikes,
            "autoSafe" to autoSafe(),
            "workspaceRecovery" to workspaceRecovery.enabled,
            "safShareAvailable" to true,
            "workspaceShareEnabled" to safShare.state.workspaceEnabled,
            "rootMaintenanceEnabled" to safShare.state.rootMaintenanceEnabled,
            "documentsAuthority" to SafSharePrefs.authority(app),
            "failure" to failure?.toMap(),
            "mainFailure" to mainFailure?.toMap(),
            "healthyAt" to healthyAt,
            "networkBlocked" to networkAccess.isBlocked,
            "networkBlockedAt" to networkAccess.blockedAt,
            "directEngineEnabled" to direct.enabled,
            "directEngineAvailable" to direct.available,
            "directEngineActive" to (process?.executionMode == "direct"),
            "directEngineFallbackReason" to (if (droidspaces.saved == true && droidspaces.failed) DroidspacesRuntime.FAILED else lastLaunch?.fallbackReason),
            "tawcEngineEnabled" to tawc.enabled,
            "tawcEngineAvailable" to tawc.available,
            "tawcEngineActive" to (process?.executionMode == "tawcroot"),
            "tawcRecoveryAvailable" to (failure?.prootCompatibilityFailure == true && !currentModeSafe() &&
                tawc.saved != true && tawc.available),
            "chrootEngineEnabled" to chroot.enabled,
            "chrootEngineAvailable" to chroot.available,
            "chrootEngineActive" to (process?.executionMode == "chroot"),
            "droidspacesEngineEnabled" to (droidspaces.saved == true),
            "droidspacesEngineAvailable" to droidspaces.available,
            "droidspacesEngineActive" to (process?.executionMode == DroidspacesRuntime.MODE),
            "droidspacesConfig" to dsCfg.toMap(),
            "droidspacesProbe" to droidspacesProbe?.takeIf { it.first == dsCfg }?.second?.toMap(dsCfg),
            "currentExecutionMode" to process?.executionMode,
            "launchSelectedMode" to lastLaunch?.selectedMode,
            "launchSpawned" to (lastLaunch?.spawned == true),
            "launchFailureReason" to lastLaunch?.failureReason,
            "tidyingFiles" to tidyingFiles,
        )
    }

    private fun directEngine() = DirectLaunch.Preference(
        saved = if (prefs.contains(K_DIRECT_ENGINE)) prefs.getBoolean(K_DIRECT_ENGINE, false) else null,
        available = directEngineAvailable(),
        failedRuntime = prefs.getString(K_DIRECT_FAILED, null),
        runtime = runCatching { manifest.runtimeVersion }.getOrNull(),
    )
    private fun tawcEngine(): DirectLaunch.Preference {
        val available = tawcEngineUnavailable() == null
        return DirectLaunch.Preference(
            // On by default where this build can run it, unless Direct, chroot or Droidspaces was chosen. A start that
            // never gets DSH up falls back to PRoot for this runtime (K_TAWC_FAILED).
            saved = if (prefs.contains(K_TAWC_ENGINE)) prefs.getBoolean(K_TAWC_ENGINE, false)
                else available && !prefs.getBoolean(K_DIRECT_ENGINE, false) &&
                    !prefs.getBoolean(K_CHROOT_ENGINE, false) &&
                    !prefs.getBoolean(K_DROIDSPACES_ENGINE, false),
            available = available,
            failedRuntime = prefs.getString(K_TAWC_FAILED, null),
            runtime = runCatching { manifest.runtimeVersion }.getOrNull(),
        )
    }
    private fun tawcEngineUnavailable(): String? =
        TawcrootLaunch.unavailable(app.applicationInfo.nativeLibraryDir, android.os.Build.VERSION.SDK_INT)

    private fun chrootEngine(): DirectLaunch.Preference {
        val available = chrootEngineUnavailable() == null
        return DirectLaunch.Preference(
            // Opt-in only (requires Root `su`); never overrides existing users' tawcroot/PRoot defaults.
            saved = if (prefs.contains(K_CHROOT_ENGINE)) prefs.getBoolean(K_CHROOT_ENGINE, false) else false,
            available = available,
            failedRuntime = prefs.getString(K_CHROOT_FAILED, null),
            runtime = runCatching { manifest.runtimeVersion }.getOrNull(),
        )
    }
    private fun chrootEngineUnavailable(): String? =
        ChrootLaunch.unavailable(installer.rootfs.takeIf { it.isDirectory })

    fun droidspacesConfig(): DroidspacesRuntime.Config = DroidspacesRuntime.Config(
        appId = app.packageName,
        containerName = prefs.getString(K_DS_CONTAINER, DroidspacesRuntime.DEFAULT_CONTAINER_NAME)
            ?: DroidspacesRuntime.DEFAULT_CONTAINER_NAME,
        user = prefs.getString(K_DS_USER, "") ?: "",
        binaryPath = prefs.getString(K_DS_BIN, DroidspacesRuntime.DEFAULT_BINARY_PATH)
            ?: DroidspacesRuntime.DEFAULT_BINARY_PATH,
        workdir = prefs.getString(K_DS_WORKDIR, DroidspacesRuntime.DEFAULT_WORKDIR)
            ?: DroidspacesRuntime.DEFAULT_WORKDIR,
    )

    private fun droidspacesEngine(): DirectLaunch.Preference {
        val available = DroidspacesRuntime.unavailable() == null
        return DirectLaunch.Preference(
            // Opt-in only (requires Root `su` + Droidspaces); never overrides existing defaults.
            saved = if (prefs.contains(K_DROIDSPACES_ENGINE)) prefs.getBoolean(K_DROIDSPACES_ENGINE, false) else false,
            available = available,
            failedRuntime = prefs.getString(K_DROIDSPACES_FAILED, null),
            runtime = runCatching { manifest.runtimeVersion }.getOrNull(),
        )
    }

    // A failed/absent selected backend must still protect the other data store.
    internal fun privateRootProtected(): Boolean = prefs.getBoolean(K_DROIDSPACES_ENGINE, false) || process?.droidspaces == true

    private fun requireTargetIdle() {
        if (!maintenanceStopped() || launchQueued || serviceRecovery.startPending || droidspacesSyncing) throw RuntimeNotStoppedException()
    }

    private fun directEngineAvailable(): Boolean = runCatching {
        manifest.raw.optJSONObject("directEngine")?.optInt("schema") == 2
    }.getOrDefault(false)

    /**
     * An App-local option, on by default; a running process never changes its execution world.
     * Any explicit choice also forgets an earlier failed Direct launch, so turning it on tries again.
     */
    @Synchronized fun setDirectEngine(enabled: Boolean) {
        requireTargetIdle()
        check(!enabled || directEngineAvailable()) { "this bundled runtime does not support direct launch" }
        val edit = prefs.edit().putBoolean(K_DIRECT_ENGINE, enabled).remove(K_DIRECT_FAILED)
        if (enabled) edit.putBoolean(K_TAWC_ENGINE, false).putBoolean(K_CHROOT_ENGINE, false).putBoolean(K_DROIDSPACES_ENGINE, false)
        edit.apply()
        emitStatus()
    }

    /**
     * The tawcroot launch, on by default; same rules as [setDirectEngine]. At most one
     * launch accelerator is on at a time. Turning it on forgets an earlier failed tawcroot start.
     */
    @Synchronized fun setTawcEngine(enabled: Boolean) {
        requireTargetIdle()
        check(!enabled || tawcEngineUnavailable() == null) { "this build does not include tawcroot" }
        val edit = prefs.edit().putBoolean(K_TAWC_ENGINE, enabled).remove(K_TAWC_FAILED)
        if (enabled) edit.putBoolean(K_DIRECT_ENGINE, false).putBoolean(K_CHROOT_ENGINE, false).putBoolean(K_DROIDSPACES_ENGINE, false)
        edit.apply()
        emitStatus()
    }

    /**
     * Optional Root chroot launch (off by default); mutually exclusive with Direct, tawcroot and Droidspaces.
     * Turning it on forgets an earlier failed chroot start so the user can retry.
     */
    @Synchronized fun setChrootEngine(enabled: Boolean) {
        requireTargetIdle()
        check(!enabled || chrootEngineUnavailable() == null) { "this device or runtime cannot run chroot launch" }
        val edit = prefs.edit().putBoolean(K_CHROOT_ENGINE, enabled).remove(K_CHROOT_FAILED)
        if (enabled) edit.putBoolean(K_DIRECT_ENGINE, false).putBoolean(K_TAWC_ENGINE, false).putBoolean(K_DROIDSPACES_ENGINE, false)
        edit.apply()
        emitStatus()
    }

    /**
     * Optional Droidspaces native Linux container launch (off by default); mutually exclusive
     * with Direct, tawcroot and chroot. Turning it on forgets an earlier failed start so the user can retry.
     */
    @Synchronized fun setDroidspacesEngine(enabled: Boolean) {
        requireTargetIdle()
        if (enabled) safShare.state.requireRuntimeAvailable()
        check(!enabled || DroidspacesRuntime.unavailable() == null) { "this device cannot run Droidspaces launch" }
        val edit = prefs.edit().putBoolean(K_DROIDSPACES_ENGINE, enabled).remove(K_DROIDSPACES_FAILED)
        if (enabled) edit.putBoolean(K_DIRECT_ENGINE, false).putBoolean(K_TAWC_ENGINE, false).putBoolean(K_CHROOT_ENGINE, false)
        edit.apply()
        emitStatus()
        diagnosticsTool.invalidate()
        if (enabled) probeDroidspaces { }
    }

    @Synchronized fun setDroidspacesConfig(
        containerName: String?,
        user: String?,
        binaryPath: String?,
        workdir: String?,
    ): DroidspacesRuntime.Config {
        requireTargetIdle()
        val current = droidspacesConfig()
        val next = current.copy(
            containerName = containerName ?: current.containerName,
            user = user ?: current.user,
            binaryPath = binaryPath ?: current.binaryPath,
            workdir = workdir ?: current.workdir,
        )
        DroidspacesRuntime.validateConfig(next)
        diagnosticsTool.invalidate()
        droidspacesProbe = null
        prefs.edit()
            .putString(K_DS_CONTAINER, next.effectiveContainerName)
            .putString(K_DS_USER, next.effectiveUser)
            .putString(K_DS_BIN, next.effectiveBinaryPath)
            .putString(K_DS_WORKDIR, next.effectiveWorkdir)
            .remove(K_DROIDSPACES_FAILED)
            .apply()
        emitStatus()
        return next
    }

    fun probeDroidspaces(onDone: (Map<String, Any?>) -> Unit) {
        val cfg = droidspacesConfig()
        val expected = runCatching { manifest.runtimeVersion }.getOrNull()
        droidspacesIo.execute {
            val res = DroidspacesRuntime.probe(cfg, expectedVersion = expected)
            main.post {
                if (cfg == droidspacesConfig()) {
                    droidspacesProbe = cfg to res
                    emitStatus()
                    onDone(res.toMap(cfg))
                } else onDone(DroidspacesRuntime.ProbeResult(error = "configuration changed").toMap(cfg))
            }
        }
    }

    @Synchronized fun syncDroidspacesEngine(force: Boolean = true, onDone: (Map<String, Any?>?, Throwable?) -> Unit) {
        try {
            requireTargetIdle()
            safShare.state.requireRuntimeAvailable()
            check(privateRootProtected()) { "Select Droidspaces before syncing" }
        } catch (e: Exception) { onDone(null, e); return }
        val cfg = droidspacesConfig()
        droidspacesSyncing = true
        worker.execute {
            try {
                check(installer.isCurrent()) { "Install the bundled engine before syncing" }
                val expected = manifest.runtimeVersion
                checkContainerProbe(DroidspacesRuntime.probe(cfg, expectedVersion = expected))
                DroidspacesRuntime.syncEngineToContainer(cfg, installer.rootfs, expected, force = force) { log(it, "system") }
                val res = DroidspacesRuntime.probe(cfg, expectedVersion = expected)
                checkContainerProbe(res)
                check(res.engineUpToDate) { "Installed engine version was not verified" }
                droidspacesProbe = cfg to res
                prefs.edit().remove(K_DROIDSPACES_FAILED).apply()
                main.post { onDone(res.toMap(cfg), null) }
            } catch (e: Exception) {
                val detail = DroidspacesRuntime.failureMessage("engine-deploy", e)
                log("[dsh-app] $detail", "system")
                main.post { onDone(null, IllegalStateException(detail)) }
            } finally {
                droidspacesSyncing = false
                emitStatus()
            }
        }
    }

    private fun checkContainerProbe(probe: DroidspacesRuntime.ProbeResult) {
        if (probe.error != null) throw DroidspacesRuntime.Failure("probe", probe.error)
        if (!probe.containerRunning) throw DroidspacesRuntime.Failure("probe", "selected container is not running")
        if (!probe.netHost) throw DroidspacesRuntime.Failure("probe", "host networking is required for HTTP and phone bridges")
        if (probe.guestUid == null) throw DroidspacesRuntime.Failure("probe", "guest UID was not verified")
    }

    /** Selects a separate workspace index for the next launch; never opens either index here. */
    fun setWorkspaceRecovery(enabled: Boolean, onDone: (Throwable?) -> Unit) {
        if (privateRootProtected()) return onDone(DroidspacesLocalDataProtected())
        worker.execute {
            try {
                try {
                    checkRecoveryWrite(mainProfileOnly = false)
                } catch (e: Exception) {
                    // A failed observation is not proof that the old writer has stopped.
                    throw if (e is RuntimeNotStoppedException || e is DroidspacesLocalDataProtected) e
                    else RuntimeNotStoppedException().apply { initCause(e) }
                }
                workspaceRecovery.set(enabled) { next ->
                    prefs.edit().putBoolean(K_WORKSPACE_RECOVERY, next).commit()
                }
                emitStatus()
                main.post { onDone(null) }
            } catch (e: Throwable) {
                main.post { onDone(e) }
            }
        }
    }

    fun setWorkspaceShare(enabled: Boolean, onDone: (Throwable?) -> Unit) {
        if (enabled && privateRootProtected()) return onDone(DroidspacesLocalDataProtected())
        val closing = if (enabled) null else safShare.state.requestClose("workspace")
        try {
            worker.execute {
                val error = try {
                    if (enabled && privateRootProtected()) throw DroidspacesLocalDataProtected()
                    safShare.setWorkspace(enabled)
                    null
                } catch (e: Throwable) { e }
                finally { closing?.close() }
                val publishError = runCatching { emitStatus() }.exceptionOrNull()
                main.post { onDone(error ?: publishError) }
            }
        } catch (error: Throwable) {
            closing?.close()
            main.post { onDone(error) }
        }
    }

    fun setRootMaintenance(enabled: Boolean, onDone: (Throwable?) -> Unit) {
        if (enabled && privateRootProtected()) return onDone(DroidspacesLocalDataProtected())
        val closing = if (enabled) null else safShare.state.requestClose("rootfs")
        try {
            worker.execute {
                val error = try {
                    // Do not hold the controller monitor during the UID sweep or preference IO.
                    // The barrier refuses starts until the checked state has been committed.
                    synchronized(this) {
                        if (enabled && privateRootProtected()) throw DroidspacesLocalDataProtected()
                        safShare.state.beginRootChange()
                    }
                    try {
                        safShare.setRootMaintenance(enabled,
                            checkStopped = ::checkMaintenanceStopped,
                            onEnabled = { synchronized(this) { serviceRecovery.clear() } },
                        )
                    } finally { safShare.state.endRootChange() }
                    null
                } catch (e: Throwable) { e }
                finally { closing?.close() }
                val publishError = runCatching {
                    SafSharePrefs.notifyRootsChanged(app)
                    emitStatus()
                }.exceptionOrNull()
                main.post { onDone(error ?: publishError) }
            }
        } catch (error: Throwable) {
            closing?.close()
            main.post { onDone(error) }
        }
    }

    @Synchronized fun isRootfsSafeForMaintenance(): Boolean =
        safShare.state.rootMaintenanceReady && maintenanceStopped()

    internal fun rootMaintenanceBlocksRuntime(): Boolean = safShare.state.runtimeBlocked

    private fun maintenanceStopped(): Boolean = process == null && !resetting && phase !in setOf(
        Phase.STARTING, Phase.RUNNING, Phase.STOPPING, Phase.INSTALLING,
    )

    private fun checkMaintenanceStopped() {
        try {
            checkRecoveryWrite(mainProfileOnly = false)
            synchronized(this) {
                if (!maintenanceStopped()) throw RuntimeNotStoppedException()
            }
        } catch (e: Exception) {
            throw if (e is RuntimeNotStoppedException || e is DroidspacesLocalDataProtected) e
            else RuntimeNotStoppedException().apply { initCause(e) }
        }
    }

    /** While a process is up: its mode; otherwise the mode the next start will use. */
    private fun currentModeSafe(): Boolean {
        val active = process != null || phase == Phase.STARTING || phase == Phase.RUNNING || phase == Phase.STOPPING
        return !privateRootProtected() && (if (active) runSafe else safeState == SafeState.ON)
    }

    /** [dropKept]: give up what a reset kept but cannot be put back (see [KeepFailed]). */
    @Synchronized fun install(dropKept: Boolean = false, onDone: (Throwable?) -> Unit) {
        if (safShare.state.runtimeBlocked) return onDone(RootMaintenanceActiveException())
        if (droidspacesSyncing) return onDone(RuntimeNotStoppedException())
        if (dropKept && privateRootProtected()) return onDone(DroidspacesLocalDataProtected())
        if (phase == Phase.INSTALLING) return onDone(null)
        val current = runCatching { installer.isCurrent() }.getOrElse { return onDone(it) }
        if (current && phase != Phase.ERROR && !resetting) {
            if (phase == Phase.NOT_INSTALLED) setPhase(Phase.INSTALLED)
            return onDone(null)
        }
        if (process != null || resetting || phase in setOf(Phase.STARTING, Phase.RUNNING, Phase.STOPPING)) {
            return onDone(RuntimeUpgradeBlocked("running"))
        }
        setPhase(Phase.INSTALLING)
        worker.execute {
            try {
                log("[dsh-app] unpacking runtime ${manifest.runtimeVersion} (${manifest.abi})", "system")
                val started = System.currentTimeMillis()
                if (installer.rootfs.exists() &&
                    !DshProcess(app, manifest, installer.rootfs, this).killStrays()) {
                    throw RuntimeUpgradeBlocked("running")
                }
                if (dropKept) log("[dsh-app] installing without what could not be kept", "system")
                safShare.withRootMutation {
                    installer.install(dropKept) { done, total ->
                        emit(mapOf("type" to "progress", "step" to "extract", "done" to done, "total" to total))
                    }
                }
                log("[dsh-app] runtime ready in ${(System.currentTimeMillis() - started) / 1000}s", "system")
                error = null
                // A new runtime may well fix what failed before.
                strikes = 0
                failure = null
                prefs.edit().putInt(K_STRIKES, 0).remove(K_FAILURE).apply()
                setPhase(Phase.INSTALLED)
                main.post { onDone(null) }
            } catch (e: Throwable) {
                error = "install failed: ${e.message}"
                log("[dsh-app] ${error}", "system")
                setPhase(Phase.ERROR)
                main.post { onDone(e) }
            }
        }
    }

    /**
     * Starts the foreground service, which calls [startProcess]. [mode] is "safe", "normal"
     * (leaving safe mode starts a two-minute trial) or null to keep the current mode.
     */
    @Synchronized fun start(
        env: Map<String, String>,
        phoneStorage: Boolean = false,
        mode: String? = null,
        visualReplies: Boolean = pendingVisualReplies,
        eager: Boolean = false,
    ) {
        safShare.state.requireRuntimeAvailable()
        if (droidspacesSyncing) throw RuntimeNotStoppedException()
        if (privateRootProtected() && mode == "safe") throw DroidspacesLocalDataProtected()
        pendingPhoneStorage = phoneStorage
        pendingVisualReplies = visualReplies
        if (phase == Phase.RUNNING || phase == Phase.STARTING) {
            serviceRecovery.request(RuntimeServiceRecovery.Snapshot(phoneStorage, visualReplies), pendingEnv.isNotEmpty(), newStart = false)
            return
        }
        pendingEnv = env.toMap()
        serviceRecovery.request(RuntimeServiceRecovery.Snapshot(phoneStorage, visualReplies), pendingEnv.isNotEmpty())
        if (pendingEnv.isNotEmpty()) note("[dsh-app] temporary launch environment; system service recreation disabled")
        val next = SafePolicy.onStartRequest(safeState, mode)
        if (!privateRootProtected() && next != safeState) {
            setSafeState(next, if (next == SafeState.ON) SafePolicy.REASON_MANUAL else safeReason)
        }
        val intent = Intent(app, DshService::class.java).setAction(DshService.ACTION_START)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent) else app.startService(intent)
        } catch (e: Exception) {
            serviceRecovery.clear()
            throw e
        }
        if (eager) {
            startProcess()
            eagerStartGen = runGen
        }
    }

    /** Called by DshService once foreground notification and network watch are attached. */
    @Synchronized internal fun onServiceStartReady(recreated: Boolean): Boolean {
        if (!recreated && eagerStartGen != 0 && eagerStartGen == runGen) {
            eagerStartGen = 0
            return phase == Phase.STARTING || phase == Phase.RUNNING
        }
        eagerStartGen = 0
        startProcess()
        return phase == Phase.STARTING || phase == Phase.RUNNING
    }

    @Synchronized internal fun prepareServiceStart(recreated: Boolean): Boolean {
        if (safShare.state.runtimeBlocked || droidspacesSyncing) return false
        if (resetting || phase == Phase.INSTALLING || phase == Phase.STOPPING) return false
        val options = serviceRecovery.optionsForStart(recreated) ?: run {
            if (recreated) note("[dsh-app] service recreation skipped: no recoverable launch options")
            return false
        }
        pendingPhoneStorage = options.phoneStorage
        pendingVisualReplies = options.visualReplies
        return true
    }

    internal fun canRecreateService(): Boolean = !safShare.state.runtimeBlocked && serviceRecovery.canRecreate && !resetting &&
        phase in setOf(Phase.STARTING, Phase.RUNNING)

    @Synchronized internal fun clearServiceRecovery() = serviceRecovery.clear()

    // The attached Flutter engine owns collection; detaching it revokes only its callback.
    @Volatile private var diagnosticsRefresh: (() -> Boolean)? = null
    val diagnosticsTool = DiagnosticsTool {
        val callback = diagnosticsRefresh ?: throw DiagnosticsTool.Failure("diagnostics_unavailable")
        callback() && diagnosticsRefresh === callback
    }

    @Synchronized internal fun attachDiagnosticsRefresh(callback: () -> Boolean) { diagnosticsRefresh = callback }
    @Synchronized internal fun detachDiagnosticsRefresh(callback: () -> Boolean) {
        if (diagnosticsRefresh === callback) diagnosticsRefresh = null
    }

    /**
     * Writes the app's diagnostics snapshot where the engine's agent can read it
     * (`$DSH_HOME/dsh-app/diagnostics.md`). A few KB on the platform thread, after the
     * engine came up or when the person asks from 设置 → 诊断. Null when the runtime is
     * not installed or the write failed.
     */
    @Synchronized fun publishDiagnostics(markdown: String, manual: Boolean = false, collectedAt: Any? = null,
        sections: Any? = null, onDone: (Map<String, Any?>?) -> Unit) {
        val owner = process
        val cfg = owner?.activeDroidspacesConfig
        if (privateRootProtected()) {
            if (owner == null || cfg == null || phase != Phase.RUNNING) return onDone(null)
            val gen = runGen
            fun current() = process === owner && runGen == gen && stopGen < gen && !resetting && phase == Phase.RUNNING
            // Serialize with start/stop. Only a successful write to this same home can be acknowledged.
            worker.execute {
                val path = if (!current()) null else try {
                    DroidspacesRuntime.syncDiagnostics(cfg, manual, markdown)
                } catch (_: Exception) { null }
                main.post {
                    if (path == null || !current()) onDone(null) else {
                        diagnosticsTool.published(collectedAt, sections, manual, path)
                        onDone(mapOf("path" to path, "bytes" to markdown.toByteArray(Charsets.UTF_8).size))
                    }
                }
            }
            return
        }
        onDone(try {
            if (safShare.state.runtimeBlocked || !installer.isCurrent()) null else {
                val file = GuestSetup.writeDiagnostics(installer.rootfs, markdown, safe = currentModeSafe(), manual = manual)
                diagnosticsTool.published(collectedAt, sections, manual)
                mapOf("path" to file.absolutePath, "bytes" to file.length())
            }
        } catch (_: Exception) { null })
    }

    fun stop() {
        synchronized(this) {
            serviceRecovery.clear()
            phoneSkillStoppedGeneration = maxOf(phoneSkillStoppedGeneration, runGen)
        }
        managedSkillGate.stop(runGen)
        val intent = Intent(app, DshService::class.java).setAction(DshService.ACTION_STOP)
        app.startService(intent)
    }

    /** Private bundled-skill transaction; never falls back to a different executor/root. */
    internal fun installManagedSkill(owner: ManagedSkillOwner, raw: Any?, onDone: (Map<String, Any?>) -> Unit) {
        val request = ManagedSkillRequest.parse(raw)
        val run = request?.let { managedSkillGate.capture(owner, it.expectedToken, it.expectedGeneration) }
        if (request == null || run == null) {
            onDone(mapOf("result" to null, "current" to false, "reason" to if (request == null) "invalid" else "stale"))
            return
        }
        val source = process
        val dsCfg = source?.activeDroidspacesConfig
        if (source == null || (privateRootProtected() && dsCfg == null)) {
            onDone(mapOf("current" to false, "result" to null, "reason" to "stale"))
            return
        }
        managedSkills.submit(
            owner,
            request,
            installer.rootfs,
            current = {
                source === process && managedSkillGate.current(run) && phase == Phase.RUNNING && runGen == run.runtimeGeneration &&
                    stopGen < run.runtimeGeneration && !resetting && token == run.token
            },
            onDone = onDone,
            installAction = if (dsCfg != null) {
                { _, req, isCurrent ->
                    if (!isCurrent()) ManagedSkillOutcome(reason = "stale")
                    else DroidspacesRuntime.installManagedSkill(dsCfg, req)
                }
            } else ManagedSkillInstaller::install,
        )
    }

    internal fun cancelManagedSkill(owner: ManagedSkillOwner, requestId: String? = null) {
        managedSkills.cancel(owner, requestId)
    }

    /** Original Runtime/root captured at the trusted local button request, never after queueing.
     * This is a read origin, not an invocation or permission to execute a phone action. */
    internal class PhoneSkillOrigin internal constructor(
        internal val runtime: RuntimeController,
        internal val generation: Int,
        internal val root: File,
        internal val container: DroidspacesRuntime.Config? = null,
    )

    @Synchronized internal fun capturePhoneSkillOrigin(): PhoneSkillOrigin? =
        if (phase == Phase.RUNNING && !runSafe && !resetting && stopGen < runGen &&
            phoneSkillStoppedGeneration < runGen) PhoneSkillOrigin(this, runGen, installer.rootfs, process?.activeDroidspacesConfig) else null

    // Read-only generation fence for physical action gates; never acquires the Runtime monitor.
    // The final generation read rejects mixed fields across an unexpected-exit/restart.
    internal fun phoneSkillOriginCurrent(origin: PhoneSkillOrigin): Boolean =
        origin.runtime === this && phase == Phase.RUNNING && !runSafe && !resetting &&
            runGen == origin.generation && stopGen < origin.generation &&
            phoneSkillStoppedGeneration < origin.generation && runGen == origin.generation

    /** One rootfs owner for native UI mutations, learned-skill reads, reset and publication. */
    internal fun <T> phoneSkills(origin: PhoneSkillOrigin?, work: (PhoneSkillStore) -> T):
        CompletableFuture<T> {
        val result = CompletableFuture<T>()
        worker.execute {
            try {
                if (privateRootProtected() || safShare.state.runtimeBlocked || resetting || origin != null && !phoneSkillOriginCurrent(origin)) {
                    throw PhoneSkillProblem("unavailable", "Runtime retired.")
                }
                val store = PhoneSkillStore(phoneSkillRoot(installer.baseDir), File(app.filesDir, "phone-skills"),
                    PhoneSkillValidation::clean,
                    PhoneSkillValidation::redactLegacy)
                result.complete(work(store))
            } catch (e: Exception) { result.completeExceptionally(e) }
        }
        return result
    }

    /** Return an exact prepared invocation to this worker even after retirement. A false flag
     * permits memory-only close, never storage access. No replacement store/root is constructed. */
    internal fun <T> completePhoneSkill(origin: PhoneSkillOrigin, work: (Boolean) -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        worker.execute {
            try { result.complete(work(phoneSkillOriginCurrent(origin))) }
            catch (e: Exception) { result.completeExceptionally(e) }
        }
        return result
    }

    /** Uses the existing rootfs worker. The only descriptor input is the native reviewed table;
     * private UI/JSON never supplies it. An empty table has no executable App registration.
     * Caller keeps this same origin for pending/claim checks, outside registry/Tasks locks. */
    internal fun readPhoneSkillBundle(origin: PhoneSkillOrigin, name: String, revision: String?,
        descriptors: Map<String, PhoneSkillRoute.Descriptor>,
        onDone: (PhoneSkillBundleReader.Read) -> Unit) {
        val reviewed = java.util.Collections.unmodifiableMap(LinkedHashMap(descriptors))
        worker.execute {
            val result = if (origin.container != null || !phoneSkillOriginCurrent(origin)) {
                PhoneSkillBundleReader.Read.Rejected(PhoneSkillBundleReader.Reason.UNAVAILABLE)
            } else PhoneSkillBundleReader.read(origin.root, name, revision, reviewed)
            main.post {
                onDone(if (phoneSkillOriginCurrent(origin)) result
                    else PhoneSkillBundleReader.Read.Rejected(PhoneSkillBundleReader.Reason.UNAVAILABLE))
            }
        }
    }

    /** User-selected phone draft only. Lock order: Controller -> write; no IO under either. */
    internal fun savePhoneSkill(write: PhoneSkillWrite, onDone: (PhoneSkillInstallResult) -> Unit) {
        val origin = capturePhoneSkillOrigin()?.let(write::bindSaveOrigin)
        if (origin == null) {
            val result = PhoneSkillInstallResult.Refused.STALE
            write.finish(result)
            main.post { onDone(result) }
            return
        }
        try { worker.execute {
            fun current(): Boolean = phoneSkillOriginCurrent(origin)
            var result: PhoneSkillInstallResult? = null
            try {
                val bundle = write.bundle
                val dsCfg = origin.container
                result = if (dsCfg != null && bundle != null) PhoneSkillInstallResult.Refused.NO_HOME
                else if (dsCfg != null) {
                    val canStageNow = synchronized(this) { current() && write.canStage() }
                    if (!canStageNow) PhoneSkillInstallResult.Refused.STALE
                    else if (!synchronized(this) { current() && write.beginCommit() }) PhoneSkillInstallResult.Refused.STALE
                    else DroidspacesRuntime.installPhoneSkill(dsCfg, write.document.skillName, write.document.markdown)
                } else if (bundle == null) PhoneSkillInstaller.install(origin.root, write.document,
                    canStage = { synchronized(this) { current() && write.canStage() } },
                    beginCommit = { synchronized(this) { current() && write.beginCommit() } },
                ) else when (val saved = PhoneSkillBundleInstaller.install(origin.root, bundle,
                    canStage = { synchronized(this) { current() && write.canStage() } },
                    beginCommit = { synchronized(this) { current() && write.beginCommit() } },
                )) {
                    is PhoneSkillBundleInstaller.Result.Saved -> PhoneSkillInstallResult.BundleSaved(saved.identity)
                    is PhoneSkillBundleInstaller.Result.Unverified -> PhoneSkillInstallResult.BundleUnverified(
                        saved.identity, saved.publication, saved.code)
                    PhoneSkillBundleInstaller.Result.Refused.STALE -> PhoneSkillInstallResult.Refused.STALE
                    PhoneSkillBundleInstaller.Result.Refused.NO_HOME -> PhoneSkillInstallResult.Refused.NO_HOME
                    PhoneSkillBundleInstaller.Result.Refused.CONFLICT -> PhoneSkillInstallResult.Refused.CONFLICT
                    PhoneSkillBundleInstaller.Result.Refused.IO, PhoneSkillBundleInstaller.Result.Refused.INVALID -> PhoneSkillInstallResult.Refused.IO
                }
            } finally {
                // Physical completion precedes any UI callback. A permit already consumed is
                // not proof of zero publication when the operation fails without a result.
                val finished = result ?: write.bundle?.takeIf { write.phase() == PhoneSkillWrite.Phase.COMMITTING }?.let {
                    PhoneSkillInstallResult.BundleUnverified(it.identity, PhoneSkillBundleInstaller.Publication.UNKNOWN,
                        PhoneSkillBundleInstaller.Verification.VERIFICATION_UNAVAILABLE)
                } ?: PhoneSkillInstallResult.Refused.IO
                write.finish(finished)
                main.post { onDone(finished) }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Submission failed: this job cannot enter the reader/installer.
            val result = PhoneSkillInstallResult.Refused.IO
            write.finish(result)
            main.post { onDone(result) }
        }
    }

    /** Original worker/root only. Completion runs in the physical job's finally, NOT on main.
     * The caller clears its Receipt pin there before separately delivering UI callbacks. */
    internal fun checkPhoneSkillSave(binding: PhoneSkillWrite.SaveBinding,
        publication: PhoneSkillBundleInstaller.Publication, onDone: (PhoneSkillInstallResult) -> Unit) {
        fun unverified(code: PhoneSkillBundleInstaller.Verification) =
            PhoneSkillInstallResult.BundleUnverified(binding.identity, publication, code)
        try { worker.execute {
            var result: PhoneSkillInstallResult = unverified(PhoneSkillBundleInstaller.Verification.VERIFICATION_UNAVAILABLE)
            try {
                val origin = binding.origin
                result = if (origin == null || origin.container != null || !phoneSkillOriginCurrent(origin)) {
                    unverified(PhoneSkillBundleInstaller.Verification.ORIGIN_UNAVAILABLE)
                } else {
                    val identity = binding.identity
                    val read = PhoneSkillBundleReader.read(origin.root, identity.name, identity.revision, binding.descriptors)
                    when {
                        !phoneSkillOriginCurrent(origin) -> unverified(PhoneSkillBundleInstaller.Verification.ORIGIN_UNAVAILABLE)
                        read is PhoneSkillBundleReader.Read.Accepted && PhoneSkillBundleInstaller.matches(identity, read) ->
                            PhoneSkillInstallResult.BundleSaved(identity)
                        read is PhoneSkillBundleReader.Read.Rejected && read.reason == PhoneSkillBundleReader.Reason.IO ->
                            unverified(PhoneSkillBundleInstaller.Verification.VERIFICATION_UNAVAILABLE)
                        else -> unverified(PhoneSkillBundleInstaller.Verification.BUNDLE_INVALID)
                    }
                }
            } finally { onDone(result) }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            onDone(unverified(PhoneSkillBundleInstaller.Verification.ORIGIN_UNAVAILABLE))
        }
    }

    internal fun attachManagedSkillOwner(): ManagedSkillOwner {
        val owner = ManagedSkillOwner()
        // Gate attachment and the last unretired real ready share a short lock.
        // Do not replay a phase/token observation across onReady or retirement.
        managedSkillGate.attach(owner)?.let { managedSkills.cancel(it) }
        return owner
    }

    internal fun detachManagedSkillOwner(owner: ManagedSkillOwner) {
        managedSkillGate.detach(owner)
        managedSkills.cancel(owner)
    }

    @Synchronized internal fun startProcess(): Boolean {
        if (safShare.state.runtimeBlocked || droidspacesSyncing) return false
        if (process != null || launchQueued || phase == Phase.INSTALLING || phase == Phase.STOPPING) return true
        serviceRecovery.beginRun()
        lastLaunch = null
        val problem = try {
            if (installer.isCurrent()) null else "runtime not installed"
        } catch (e: Exception) {
            "runtime check failed: ${e.message}"
        }
        if (problem != null) {
            error = problem
            setPhase(Phase.ERROR)
            DshService.stopSelfIfRunning(app, runGen, serviceRecovery.runStopOwner)
            return false
        }
        baseUrl = null
        token = null
        error = null
        // A different backend means a different data home. Never silently boot the old home instead.
        val dsActive = prefs.getBoolean(K_DROIDSPACES_ENGINE, false)
        val dsCfg = droidspacesConfig()
        val dsRunId = if (dsActive) java.util.UUID.randomUUID().toString() else null
        val safe = !dsActive && safeState == SafeState.ON
        runSafe = safe
        val gen = ++runGen
        diagnosticsTool.invalidate()
        readyAt = null
        healthyAt = null
        synchronized(runTail) { runTail.clear() }
        launchQueued = true
        setPhase(Phase.STARTING)
        timeline.requested()
        worker.execute {
            var launched: DshProcess? = null
            var siwcStore: SiwcStoreBridge? = null
            var dsStage = "prepare"
            try {
                try {
                    installer.cleanupCommittedUpgrade()
                } catch (e: Exception) {
                    // The new engine is ready; a later start can retry only the retired payload.
                    log("[dsh-app] completed engine cleanup failed: ${e.message}", "system")
                }
                val storage = pendingPhoneStorage && PhoneStorage.isGranted(app) && PhoneStorage.binds().isNotEmpty()
                if (!dsActive) {
                    noteDns(GuestSetup.writeResolvConf(app, installer.rootfs), DnsConfigSource.START)
                    PhoneStorage.syncShortcut(installer.rootfs, storage)
                }
                val dsProbe = if (dsActive) {
                    check(DroidspacesRuntime.unavailable() == null) { "Droidspaces tools unavailable" }
                    val version = manifest.runtimeVersion
                    dsStage = "probe"
                    log("[dsh-app] droidspaces: checking selected container", "system")
                    var verified = DroidspacesRuntime.probe(dsCfg, expectedVersion = version)
                    droidspacesProbe = dsCfg to verified
                    checkContainerProbe(verified)
                    if (!verified.engineUpToDate) {
                        dsStage = "engine-deploy"
                        log("[dsh-app] droidspaces: automatically deploying bundled engine", "system")
                        DroidspacesRuntime.syncEngineToContainer(dsCfg, installer.rootfs, version, force = false) { log(it, "system") }
                        verified = DroidspacesRuntime.probe(dsCfg, expectedVersion = version)
                        checkContainerProbe(verified)
                        check(verified.engineUpToDate) { "Installed Droidspaces engine did not verify" }
                        droidspacesProbe = dsCfg to verified
                    }
                    prefs.edit().remove(K_DROIDSPACES_FAILED).apply()
                    emitStatus()
                    verified
                } else null
                val dsAllowedUid = dsProbe?.guestUid

                dsStage = "bridges"
                // Phone control: bridge up and guest files written before DSH starts; off in safe mode.
                val phone = PhoneControl.get(app).prepareLaunch(
                    rootfs = installer.rootfs,
                    safe = safe,
                    extraAllowedUid = dsAllowedUid,
                    onConfigUpdated = if (dsRunId != null) { ep ->
                        worker.execute {
                            if (gen == runGen && stopGen < gen && phase == Phase.RUNNING &&
                                process?.activeDroidspacesConfig == dsCfg) {
                                try {
                                    DroidspacesRuntime.updatePhoneConfig(dsCfg, runId = dsRunId,
                                        bytes = PhoneGuest.config(ep).toByteArray(Charsets.UTF_8))
                                } catch (_: Exception) { note("[dsh-app] droidspaces: phone bridge update failed") }
                            }
                        }
                    } else null,
                ) { log(it, "system") }
                val searchOverlay = !safe && SessionSearchGuest.writeFiles(installer.rootfs)
                if (!safe && !searchOverlay) {
                    log("[dsh-app] message search overlay not written; searching matches titles only", "system")
                }
                val authOverlay = !safe && AppAuthGuest.writeFiles(app, installer.rootfs)
                if (!safe && !authOverlay) {
                    log("[dsh-app] subscription sign-in overlay not written; ChatGPT / Claude sign-in is unavailable", "system")
                }
                val speechOverlay = !safe && SpeechGuest.writeFiles(installer.rootfs)
                if (!safe && !speechOverlay) {
                    log("[dsh-app] voice input overlay not written; the voice model keeps DSH's defaults", "system")
                }
                if (pendingPhoneStorage && !storage) log("[dsh-app] phone storage requested but permission not granted", "system")
                val env = LinkedHashMap<String, String>()
                env["TZ"] = java.util.TimeZone.getDefault().id
                env.putAll(pendingEnv)
                if (!dsActive) workspaceRecovery.applyEnvironment(env)
                PerformancePolicy.applyEngineEnvironment(app, env, manifest.launchArgv, manifest.launchEnv)
                if (safe) {
                    SafeMode.prepare(installer.rootfs, briefing())
                    env.putAll(SafeMode.GUEST_ENV)
                    bootProfile = null
                    log("[dsh-app] safe mode: booting profile ${SafeMode.PROFILE} rebuilt from the web template, plugins off", "system")
                } else {
                    bootProfile = if (dsActive) null else try {
                        LastKnownGood.read(installer.rootfs)
                    } catch (_: Exception) {
                        null
                    }
                }
                // Only the installed native endpoint may advertise SIWC for this launch.
                env.remove(SiwcStoreBridge.ENV)
                val launchStore = if (authOverlay && AppAuthGuest.writeSiwcFiles(app, installer.rootfs)) {
                    try { SiwcStoreBridge.start(app, extraAllowedUid = dsAllowedUid) } catch (_: Exception) { null }
                } else null
                siwcStore = launchStore
                if (launchStore != null) env[SiwcStoreBridge.ENV] = launchStore.endpoint
                else if (authOverlay) log("[dsh-app] OpenAI SIWC secure storage not mounted", "system")

                if (dsActive) {
                    val dsAgentsMd = GuestSetup.renderAgentsMd(
                        rootfs = installer.rootfs,
                        phoneStorage = storage,
                        phoneControl = phone && PhoneControl.switchedOn(app),
                        visualReplies = pendingVisualReplies,
                        directEngine = false,
                        droidspacesContainer = dsCfg.effectiveContainerName,
                        droidspacesWorkdir = dsCfg.effectiveWorkdir,
                        nativeLocale = if (AppStrings.isEnglish(app)) "en" else "zh-CN",
                    )
                    dsStage = "launch-overlays"
                    log("[dsh-app] droidspaces: preparing launch bridges", "system")
                    DroidspacesRuntime.syncLaunchOverlays(
                        config = dsCfg, localRootfs = installer.rootfs,
                        phoneMounted = phone, phoneStorage = storage, agentsMdContent = dsAgentsMd,
                        runId = requireNotNull(dsRunId), expectedUid = requireNotNull(dsAllowedUid),
                        searchOverlay = searchOverlay, authOverlay = authOverlay,
                        speechOverlay = speechOverlay, siwc = launchStore != null,
                    ) { log(it, "system") }
                }

                // startProcess advances runGen under this same monitor. Publish only while
                // this queued launch still owns that generation; once published, its non-null
                // process prevents another start from advancing the generation underneath it.
                val p = synchronized(this@RuntimeController) {
                    if (stopGen >= gen || gen != runGen) null
                    else DshProcess(
                        app, manifest, installer.rootfs,
                        object : DshProcess.Listener by this@RuntimeController {
                            override fun onExit(source: DshProcess, code: Int, expected: Boolean) {
                                launchStore?.close()
                                this@RuntimeController.onExit(source, code, expected)
                            }

                            override fun onLog(line: String, stream: String, storageLine: String) {
                                if (stream != "system") {
                                    synchronized(runTail) {
                                        if (gen == runGen) {
                                            runTail.addLast(storageLine)
                                            while (runTail.size > CrashClassifier.TAIL_LINES) runTail.removeFirst()
                                        }
                                    }
                                }
                                this@RuntimeController.onLog(line, stream, storageLine)
                            }
                        },
                    ).also {
                        launched = it
                        lastLaunch = it.launchDiagnostics
                        process = it
                        launchQueued = false
                    }
                } ?: run {
                    synchronized(this) { if (gen == runGen) launchQueued = false }
                    launchStore?.close()
                    PhoneControl.get(app).onEngineStopped()
                    return@execute
                }
                timeline.spawned()
                val direct = directEngine()
                val tawc = tawcEngine()
                val chroot = chrootEngine()
                dsStage = "spawn"
                p.start(env, if (storage) PhoneStorage.binds() else emptyList(), safe, phone, direct.requested, direct.failed, searchOverlay, authOverlay, speechOverlay,
                    tawcEngine = tawc.saved == true, tawcFailed = tawc.failed,
                    chrootEngine = chroot.saved == true, chrootFailed = chroot.failed,
                    droidspacesEngine = dsActive, droidspacesFailed = false, droidspacesRunId = dsRunId,
                    droidspacesConfig = dsCfg, droidspacesContainerIp = dsProbe?.containerIp, droidspacesNetHost = dsProbe?.netHost == true) { actualDirect ->
                    // SafeMode.prepare writes its own briefing; Droidspaces already synced its AGENTS.md into the container.
                    if (!safe && !dsActive) GuestSetup.writeAgentsMd(
                        installer.rootfs, storage, phone && PhoneControl.switchedOn(app), pendingVisualReplies, actualDirect,
                        nativeLocale = if (AppStrings.isEnglish(app)) "en" else "zh-CN",
                    )
                }
                if (phone) PhoneControl.get(app).launched(p.phoneMounted)
            } catch (e: Throwable) {
                siwcStore?.close()
                // Keep ownership while the old UID sweep runs, including a
                // failure after spawning but before the waiter was allocated.
                launched?.launchDiagnostics?.failed("startFailed")
                val startReason = if (dsActive) DroidspacesRuntime.failureMessage(dsStage, e) else e.message ?: e.javaClass.simpleName
                launched?.let { p -> p.failStart(startReason); p.awaitExit() }
                synchronized(this) {
                    if (gen != runGen) return@execute
                    launchQueued = false
                    process = null
                    PhoneControl.get(app).onEngineStopped()
                    if (dsActive && stopGen < gen && !resetting) {
                        prefs.edit().putString(K_DROIDSPACES_FAILED, manifest.runtimeVersion).apply()
                        error = startReason
                        setPhase(Phase.ERROR)
                        note("[dsh-app] $startReason; old data target retained")
                        DshService.stopSelfIfRunning(app, gen, serviceRecovery.runStopOwner)
                        return@execute
                    }
                    if (launched?.chroot == true && stopGen < gen && !resetting) {
                        val runtime = manifest.runtimeVersion
                        if (prefs.getString(K_CHROOT_FAILED, null) != runtime) {
                            prefs.edit().putString(K_CHROOT_FAILED, runtime).apply()
                            log("[dsh-app] chroot launch failed (${e.message ?: e.javaClass.simpleName}); starting again with compatible launch", "system")
                            error = null
                            setPhase(Phase.STARTING)
                            restartNow("with compatible launch")
                        }
                        return@execute
                    }
                    val failedProcess = launched
                    if (failedProcess != null &&
                        SafePolicy.tawcStartExceptionFailed(e, failedProcess.tawc, failedProcess.tawcLaunchAttempted) &&
                        stopGen < gen && !resetting) {
                        // A tawcroot start that threw: the same fallback as onExit's, unless
                        // onExit (through awaitExit) already took it.
                        val runtime = manifest.runtimeVersion
                        if (prefs.getString(K_TAWC_FAILED, null) != runtime) {
                            prefs.edit().putString(K_TAWC_FAILED, runtime).apply()
                            log("[dsh-app] tawcroot launch failed (${e.message ?: e.javaClass.simpleName}); starting again with compatible launch", "system")
                            error = null
                            setPhase(Phase.STARTING)
                            restartNow("with compatible launch")
                        }
                        return@execute
                    }
                    val startupError = launched?.startupError
                    if (startupError == null && stopGen >= gen) {
                        // A cancelled preparation can throw before a waiter exists.
                        if (!resetting && phase == Phase.STOPPING) setPhase(Phase.INSTALLED)
                        return@execute
                    }
                    publishStartupFailure(startupError ?: e.message ?: e.javaClass.simpleName, ownerReleased = true)
                    log("[dsh-app] $error", "system")
                    if (!resetting) DshService.stopSelfIfRunning(app, gen, serviceRecovery.runStopOwner)
                }
            }
        }
        return true
    }

    @Synchronized internal fun stopProcess(expectedGeneration: Int? = null, expectedOwner: String? = null): Boolean {
        // An automatic stop can arrive after a new request but before its START is consumed.
        // Check under the same monitor that accepts starts and advances runGen.
        if (!RuntimeServiceRecovery.acceptsStop(expectedGeneration, runGen, expectedOwner, serviceRecovery.stopOwner)) return false
        if (phase == Phase.INSTALLING) return false
        serviceRecovery.clear()
        stopGen = runGen
        val p = process
        if (p == null) {
            if (phase == Phase.STARTING) {
                // The launch is still queued on the worker: finish the stop behind it.
                setPhase(Phase.STOPPING)
                worker.execute {
                    val launched = process
                    if (launched != null) launched.stop() else if (!resetting && phase == Phase.STOPPING) setPhase(Phase.INSTALLED)
                }
            } else if (!resetting && phase != Phase.NOT_INSTALLED && phase != Phase.ERROR) {
                // Keep ERROR: the service's own stop after a crash must not hide the failure.
                setPhase(Phase.INSTALLED)
            }
            return true
        }
        setPhase(Phase.STOPPING)
        p.stop()
        return true
    }

    /** The default network changed: point the guest's resolv.conf at its DNS. */
    internal fun refreshDns(watch: NetworkAccess.Watch, properties: LinkProperties) {
        val gen = runGen
        val servers = GuestSetup.pickDns(properties.dnsServers)
        worker.execute {
            if (phase == Phase.RUNNING || phase == Phase.STARTING) {
                // Check ownership where this queued write executes, not only in the callback.
                // If a stop/start follows this check, its startup DNS write is later on this worker.
                if (privateRootProtected() || gen != runGen || stopGen >= gen || !networkAccess.isCurrent(watch)) return@execute
                noteDns(GuestSetup.writeResolvConf(installer.rootfs, servers), DnsConfigSource.NETWORK)
            }
        }
    }

    private fun noteDns(report: DnsConfigReport, source: DnsConfigSource) {
        dnsLog.line(report, source, System.currentTimeMillis(), SystemClock.elapsedRealtime())?.let { log(it, "system") }
    }

    /** The system blocked or restored this app's network (DshService's default network callback). */
    internal fun onNetworkBlocked(watch: NetworkAccess.Watch, blocked: Boolean, inForeground: Boolean) {
        val line = networkAccess.onBlocked(watch, blocked, inForeground) ?: return
        log(line, "system")
        emitStatus()
    }

    internal fun onNetworkWatchStarted() = networkAccess.startWatch()

    /** Retire only this registration; a late old service must not reset its replacement. */
    internal fun onNetworkWatchStopped(watch: NetworkAccess.Watch) = networkAccess.reset(watch)

    /** A line of the app's own into the runtime log. */
    internal fun note(line: String) = log(line, "system")

    /**
     * Stops DSH and waits for it to exit, then deletes the runtime with everything in /root except
     * [keep], which the next install puts back.
     */
    @Synchronized fun reset(keep: Set<ResetKeep> = emptySet(), onDone: (Throwable?) -> Unit) {
        if (privateRootProtected()) return onDone(DroidspacesLocalDataProtected())
        if (safShare.state.runtimeBlocked) return onDone(RootMaintenanceActiveException())
        serviceRecovery.clear()
        stopGen = runGen
        resetting = true
        setPhase(Phase.STOPPING)
        worker.execute {
            try {
                process?.let { p ->
                    p.stop()
                    check(p.awaitExit(15_000)) { "runtime stop incomplete; retry reset after cleanup" }
                }
                // A finished waiter may have reported incomplete cleanup. Captured identities
                // outlive its launcher; do not retire their rootfs while any still remain.
                val cleanup = DshProcess(app, manifest, installer.rootfs, this).reapStrays()
                check(cleanup.complete) { "runtime stop incomplete; retry reset after cleanup" }
                lastLaunch = null
                try {
                    check(runtimeLogs.pauseDisk()) { "log reset pause timed out" }
                    safShare.withRootMutation { installer.reset(keep.flatMap { it.paths }) }
                } finally {
                    runtimeLogs.resumeDisk()
                }
                if (keep.isNotEmpty()) log("[dsh-app] reset keeps ${keep.joinToString { it.wire }}", "system")
                // The runtime is gone. Its safe-mode and failure record goes with it, in
                // memory first: the edit below drops the same keys from the preference
                // cache even when its commit, or the rollback's, fails.
                synchronized(this) {
                    // A fresh start: even kept plugins get a clean slate (auto safe mode still guards it).
                    strikes = 0
                    failure = null
                    mainFailure = null
                    safeState = SafeState.OFF
                    safeReason = null
                }
                workspaceRecovery.set(false) { next ->
                    val edit = prefs.edit().remove(K_SAFE_STATE).remove(K_SAFE_REASON).remove(K_STRIKES).remove(K_FAILURE)
                        .remove(K_MAIN_FAILURE).remove(K_MOVED)
                    if (next) edit.putBoolean(K_WORKSPACE_RECOVERY, true) else edit.remove(K_WORKSPACE_RECOVERY)
                    edit.commit()
                }
                synchronized(this) {
                    baseUrl = null
                    token = null
                    error = null
                    resetting = false
                    setPhase(Phase.NOT_INSTALLED)
                }
                main.post { onDone(null) }
            } catch (e: Throwable) {
                log("[dsh-app] reset failed: ${e.message}", "system")
                // Still stopping while the old process hasn't exited (its exit report moves the
                // phase on); otherwise the runtime is either still whole or gone.
                val installed = runCatching { installer.isCurrent() }.getOrDefault(false)
                synchronized(this) {
                    resetting = false
                    setPhase(when {
                        process != null -> Phase.STOPPING
                        installed -> Phase.INSTALLED
                        else -> Phase.NOT_INSTALLED
                    })
                }
                main.post { onDone(e) }
            }
        }
    }

    fun recentLogs(lines: Int): List<String> = runtimeLogs.recent(lines)
    fun logSnapshot(lines: Int): Map<String, Any?> = runtimeLogs.snapshot(lines).toMap()

    // ── Safe mode / last known good (called by RuntimePlugin) ───────────────────────

    fun autoSafe(): Boolean = prefs.getBoolean(K_AUTO_SAFE, true)

    fun setAutoSafe(enabled: Boolean) {
        prefs.edit().putBoolean(K_AUTO_SAFE, enabled).apply()
        emitStatus()
    }

    /** Hides the failure card; the strike count stays. */
    fun clearFailure() {
        failure = null
        prefs.edit().remove(K_FAILURE).apply()
        emitStatus()
    }

    /** Output around the failure on the card, else around the main profile's last failure (tokens masked). */
    fun failureLog(): List<String> {
        val name = when {
            failure != null -> LATEST_FAILURE_LOG
            mainFailure != null -> MAIN_FAILURE_LOG
            else -> return emptyList()
        }
        return try {
            File(logDir, name).readLines()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** What [restoreLastKnownGood] would change: `{available, at, disable, enable, changed, patchChanged, empty}`. */
    fun lastKnownGoodStatus(onDone: (Map<String, Any?>) -> Unit) {
        worker.execute {
            val result: Map<String, Any?> = if (privateRootProtected()) mapOf("available" to false) else try {
                val lkg = LastKnownGood.load(lkgFile)
                val current = LastKnownGood.read(installer.rootfs)
                if (lkg == null || current == null) {
                    mapOf("available" to false, "at" to lkg?.at)
                } else {
                    LkgPlan.of(lkg.snapshot, current).toMap() + mapOf("available" to true, "at" to lkg.at)
                }
            } catch (e: Exception) {
                mapOf("available" to false, "error" to e.message)
            }
            main.post { onDone(result) }
        }
    }

    /** Puts the main profile's bundle list and settings layer back to the last good run's. */
    fun restoreLastKnownGood(onDone: (Map<String, Any?>?, Throwable?) -> Unit) {
        if (privateRootProtected()) return onDone(null, DroidspacesLocalDataProtected())
        worker.execute {
            try {
                safShare.state.requireRuntimeAvailable()
                checkRecoveryWrite(mainProfileOnly = true)
                val lkg = LastKnownGood.load(lkgFile) ?: throw IllegalStateException(AppStrings.get(app, R.string.safe_no_good_config))
                val plan = LastKnownGood.restore(installer.rootfs, lkg.snapshot, SafeMode.stamp(),
                    AppStrings.get(app, R.string.safe_config_missing), AppStrings.get(app, R.string.safe_config_busy))
                log(
                    "[dsh-app] restored the last good plugin set from ${SafeMode.formatTime(lkg.at)}: " +
                        "disabled ${plan.disable}, enabled ${plan.enable}, settings layer ${if (plan.patchChanged) "restored" else "unchanged"}",
                    "system",
                )
                main.post { onDone(plan.toMap(), null) }
            } catch (e: Throwable) {
                log("[dsh-app] restoring the last good plugin set failed: ${e.message}", "system")
                main.post { onDone(null, e) }
            }
        }
    }

    /** Home-level files that would also break the safe profile. */
    fun safePreflight(onDone: (List<Map<String, Any?>>) -> Unit) {
        worker.execute {
            val hazards = if (privateRootProtected()) emptyList() else try {
                SafeMode.preflight(installer.rootfs, AppStrings.get(app, R.string.safe_patch_hazard)) { names ->
                    AppStrings.get(app, R.string.safe_env_hazard, names.joinToString(if (AppStrings.isEnglish(app)) ", " else "、"))
                }.map { it.toMap() }
            } catch (_: Exception) {
                emptyList()
            }
            main.post { onDone(hazards) }
        }
    }

    /** Renames the given preflight files to `.off-<time>`; the briefing tells the agent about it. */
    fun moveAside(paths: List<String>, onDone: (List<Map<String, Any?>>?, Throwable?) -> Unit) {
        if (privateRootProtected()) return onDone(null, DroidspacesLocalDataProtected())
        worker.execute {
            try {
                safShare.state.requireRuntimeAvailable()
                checkRecoveryWrite(mainProfileOnly = false)
                val outcome = SafeMode.moveAside(installer.rootfs, paths, SafeMode.stamp())
                val moved = outcome.moved
                if (moved.isNotEmpty()) {
                    val record = JSONArray(movedAside() + moved.map { (from, to) -> "$from → $to" })
                    prefs.edit().putString(K_MOVED, record.toString()).apply()
                    moved.forEach { (from, to) -> log("[dsh-app] moved $from aside to $to", "system") }
                }
                outcome.failure?.let { throw it }
                main.post { onDone(moved.map { (from, to) -> mapOf("from" to from, "to" to to) }, null) }
            } catch (e: Throwable) {
                main.post { onDone(null, e) }
            }
        }
    }

    /** Worker-only: another physical launch or disk action cannot interleave with the write. */
    private fun checkRecoveryWrite(mainProfileOnly: Boolean) {
        val state = synchronized(this) {
            RuntimeRecoveryGate.State(phase, process != null, runSafe, resetting, privateRootProtected())
        }
        RuntimeRecoveryGate.check(state, mainProfileOnly) {
            // onExit can follow an incomplete sweep; inspect the shared captured identities again.
            DshProcess(app, manifest, installer.rootfs, this).killStrays()
        }
    }

    private fun movedAside(): List<String> = try {
        val array = JSONArray(prefs.getString(K_MOVED, null) ?: "[]")
        List(array.length()) { array.getString(it) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun briefing(): SafeMode.Briefing {
        val lkg = LastKnownGood.load(lkgFile)
        val log = try {
            File(logDir, MAIN_FAILURE_LOG).readLines()
        } catch (_: Exception) {
            emptyList()
        }
        val mainFailure = mainFailure
        return SafeMode.Briefing(
            failure = mainFailure,
            reason = safeReason,
            moved = movedAside(),
            lkgAt = lkg?.at,
            lkgBundles = lkg?.snapshot?.bundles ?: emptyList(),
            lkgVersions = lkg?.snapshot?.versions ?: emptyMap(),
            failureLog = if (mainFailure == null) emptyList() else log,
        )
    }

    private fun setSafeState(next: SafeState, reason: String?) {
        safeState = next
        safeReason = if (next == SafeState.OFF) null else reason
        val edit = prefs.edit().putString(K_SAFE_STATE, next.wire).putString(K_SAFE_REASON, safeReason)
        if (next == SafeState.OFF) edit.remove(K_MOVED)
        edit.apply()
    }

    /** Called two minutes after the login line if the same run is still up. */
    private fun onHealthy() {
        healthyAt = null
        if (process?.droidspaces == true) { emitStatus(); return }
        if (runSafe) return
        val recovered = safeState == SafeState.PROBATION
        strikes = 0
        failure = null
        mainFailure = null
        prefs.edit().putInt(K_STRIKES, 0).remove(K_FAILURE).remove(K_MAIN_FAILURE).apply()
        if (safeState != SafeState.OFF) setSafeState(SafeState.OFF, null)
        val booted = bootProfile
        worker.execute {
            try {
                if (LastKnownGood.pinBooted(booted) { LastKnownGood.save(lkgFile, it, System.currentTimeMillis()) }) {
                    log("[dsh-app] DSH has been up for 2 minutes; recorded its plugin set as the last good one", "system")
                }
            } catch (e: Exception) {
                log("[dsh-app] could not record the last good plugin set: ${e.message}", "system")
            }
        }
        if (recovered) notice(AppStrings.get(app, R.string.safe_normal_recovered))
        emitStatus()
    }

    /** Bundles enabled or upgraded since the last good run: the first suspects of a new failure. */
    private fun recentChanges(): List<String> = try {
        val lkg = LastKnownGood.load(lkgFile)
        val current = bootProfile ?: LastKnownGood.read(installer.rootfs)
        if (lkg == null || current == null) {
            emptyList()
        } else {
            val plan = LkgPlan.of(lkg.snapshot, current)
            (plan.disable + plan.changed).distinct()
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun recordFailure(f: RunFailure, tail: List<String>) {
        // A later kill from outside says nothing about the profile: keep the plugin failure it followed.
        val main = !f.safeMode && (f.kind != FailureKind.KILLED || mainFailure == null)
        File(logDir, LATEST_FAILURE_LOG).delete()
        if (main) File(logDir, MAIN_FAILURE_LOG).delete()
        failure = f
        val json = JSONObject(f.toMap()).toString()
        val edit = prefs.edit().putString(K_FAILURE, json)
        if (main) {
            mainFailure = f
            edit.putString(K_MAIN_FAILURE, json)
        }
        edit.apply()
        try {
            logDir.mkdirs()
            val text = tail.joinToString("\n", postfix = "\n") { LogRedactor.redact(it) }
            File(logDir, LATEST_FAILURE_LOG).writeText(text)
            if (main) File(logDir, MAIN_FAILURE_LOG).writeText(text)
        } catch (_: Exception) {
        }
    }

    private fun readFailure(key: String): RunFailure? = try {
        prefs.getString(key, null)?.let { text ->
            val json = JSONObject(text)
            val kind = FailureKind.parse(json.optString("kind")) ?: return@let null
            fun list(name: String): List<String> {
                val array = json.optJSONArray(name) ?: return emptyList()
                return List(array.length()) { array.optString(it) }
            }
            RunFailure(
                kind = kind,
                exitCode = json.optInt("exitCode"),
                at = json.optLong("at"),
                safeMode = json.optBoolean("safeMode"),
                summary = if (json.isNull("summary")) null else json.optString("summary"),
                requiredRows = list("requiredRows"),
                suspects = list("suspects"),
                recent = list("recent"),
                diagnostics = if (json.isNull("diagnostics")) null else json.optString("diagnostics"),
                upSeconds = if (json.isNull("upSeconds")) null else json.optLong("upSeconds"),
                prootCompatibilityFailure = json.optBoolean("prootCompatibilityFailure"),
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun notice(text: String) = emit(mapOf("type" to "notice", "text" to text))

    // DshProcess.Listener

    override fun onLog(line: String, stream: String, storageLine: String) {
        log(line, stream, storageLine)
    }

    override fun onTidying(active: Boolean) {
        if (tidyingFiles == active) return
        tidyingFiles = active
        emitStatus()
    }

    override fun onStartupFailure(source: DshProcess) {
        // failStart holds the process monitor; stopProcess takes controller -> process.
        // Never take the controller monitor synchronously on that callback thread.
        main.post {
            synchronized(this) {
                if (source !== process) return@synchronized
                source.launchDiagnostics.failed("startFailed")
                publishStartupFailure(source.startupError, ownerReleased = false)
            }
        }
    }

    /** Local startup errors supersede only the latest card, not the main-profile history or strikes. */
    private fun publishStartupFailure(message: String?, ownerReleased: Boolean): Boolean {
        val next = StartupFailureState.of(message, ownerReleased, resetting) ?: return false
        error = next.error
        if (failure != null) {
            failure = null
            prefs.edit().remove(K_FAILURE).apply()
        }
        setPhase(next.phase)
        return true
    }

    @Synchronized override fun onReady(source: DshProcess, baseUrl: String, token: String) {
        // A late report from a stopped or replaced process.
        if (source !== process || phase == Phase.STOPPING || source.startupError != null ||
            stopGen >= runGen || resetting) return
        DshService.cancelStoppedAlert(app)
        this.baseUrl = baseUrl
        this.token = token
        if ((phase == Phase.STARTING || phase == Phase.RUNNING) &&
            stopGen < runGen && !resetting) {
            managedSkillGate.ready(runGen, token)
        }
        readyAt = SystemClock.elapsedRealtime()
        if (failure != null) {
            // This run got going, so the previous failure card is stale; strikes reset only when healthy.
            failure = null
            prefs.edit().remove(K_FAILURE).apply()
        }
        if (!runSafe && !source.droidspaces) {
            // First boot creates the profile after startProcess reads it. Capture it before
            // RUNNING lets the app change it; a later disk read would not describe this boot.
            bootProfile = LastKnownGood.bootedAtReady(bootProfile) { LastKnownGood.read(installer.rootfs) }
        }
        if (!runSafe) healthyAt = System.currentTimeMillis() + SafePolicy.HEALTHY_MS
        log("[dsh-app] DSH is listening at $baseUrl${if (runSafe) " (safe mode)" else ""}", "system")
        timeline.ready()?.let { log(it, "system") }
        setPhase(Phase.RUNNING)
        PhoneControl.get(app).onEngineReady()
        val gen = runGen
        main.postDelayed({
            synchronized(this) {
                if (gen == runGen && phase == Phase.RUNNING && process != null) onHealthy()
            }
        }, SafePolicy.HEALTHY_MS)
    }

    @Synchronized override fun onExit(source: DshProcess, code: Int, expected: Boolean) {
        if (source !== process) return
        try {
            if (source.startupError != null) source.launchDiagnostics.failed("startFailed")
            else if (!expected && stopGen < runGen) source.launchDiagnostics.failed("exit:$code")
            process = null
            PhoneControl.get(app).onEngineStopped()
            baseUrl = null
            token = null
            healthyAt = null
            log("[dsh-app] DSH exited with code $code", "system")
            if (source.droidspaces && !expected && stopGen < runGen) {
                prefs.edit().putString(K_DROIDSPACES_FAILED, manifest.runtimeVersion).apply()
                error = "Droidspaces exited (code $code); the built-in data store was not opened"
                setPhase(Phase.ERROR)
                note("[dsh-app] droidspaces: engine stopped; no automatic switch of data target")
                DshService.postStoppedAlert(app)
                DshService.stopSelfIfRunning(app, runGen, serviceRecovery.runStopOwner)
                return
            }
            if (source.chroot && readyAt == null && !expected && stopGen < runGen) {
                // chroot never got DSH up: fall back cleanly without a failure card or safe-mode strike.
                prefs.edit().putString(K_CHROOT_FAILED, manifest.runtimeVersion).apply()
                log("[dsh-app] chroot launch failed (exit $code${source.startupError?.let { ": $it" } ?: ""}); starting again with compatible launch", "system")
                error = null
                setPhase(Phase.STARTING)
                restartNow("with compatible launch")
                return
            }
            val tail = synchronized(runTail) { runTail.toList() }
            var f = CrashClassifier.classify(code, readyAt, SystemClock.elapsedRealtime(), System.currentTimeMillis(), tail, runSafe, source.direct)
            if (readyAt == null && !expected && stopGen < runGen &&
                SafePolicy.tawcLaunchFailed(f, source.tawc, source.tawcLaunchAttempted)) {
                // tawcroot never got DSH up: PRoot from now on with this runtime, no failure card,
                // no strike. A new runtime, or turning tawcroot on again, gives it another try.
                prefs.edit().putString(K_TAWC_FAILED, manifest.runtimeVersion).apply()
                log("[dsh-app] tawcroot launch failed (exit $code${source.startupError?.let { ": $it" } ?: ""}); starting again with compatible launch", "system")
                // A startup deadline already published its card and STOPPING: this retry replaces both.
                error = null
                setPhase(Phase.STARTING)
                restartNow("with compatible launch")
                return
            }
            val startupError = source.startupError
            // A token deadline must not hide crash evidence already in the tail (#75); a silent
            // loader or a STOP that followed still ends as a plain startup failure.
            val classifyStartup = startupError != null && !expected && stopGen < runGen &&
                CrashClassifier.classifyAfterTokenTimeout(source.startupTokenTimedOut, f)
            if (!classifyStartup && publishStartupFailure(startupError, ownerReleased = true)) {
                // An accepted failure survives a later STOP. Reset still owns its final state.
                // Neither a deadline nor a local launch error is evidence against a plugin.
                if (!resetting) DshService.postStoppedAlert(app)
                DshService.stopSelfIfRunning(app, runGen, serviceRecovery.runStopOwner)
                return
            }
            if (expected || stopGen >= runGen) {
                if (!resetting && phase == Phase.STOPPING) setPhase(Phase.INSTALLED)
                DshService.stopSelfIfRunning(app, runGen, serviceRecovery.runStopOwner)
                return
            }
            if (SafePolicy.directLaunchFailed(f, source.direct)) {
                // Direct can't launch on this device: PRoot from now on with this runtime, no failure card,
                // no strike. A new runtime, or the user turning Direct on again, gives it another try.
                prefs.edit().putString(K_DIRECT_FAILED, manifest.runtimeVersion).apply()
                log("[dsh-app] direct launch failed (${f.summary}); starting again with compatible launch", "system")
                restartNow("with compatible launch")
                return
            }
            if (!runSafe) f = f.copy(
                recent = recentChanges(),
                prootCompatibilityFailure = source.launchDiagnostics.selectedMode == "proot" &&
                    CrashClassifier.isProotCompatibilityFailure(f, tail),
            )
            val outcome = SafePolicy.onFailure(safeState, strikes, f, autoSafe(),
                AppStrings.get(app, R.string.safe_probation_failed), AppStrings.get(app, R.string.safe_auto_started))
            val now = SystemClock.elapsedRealtime()
            val delay = SafePolicy.autoRestartDelay(f.kind, code, readyAt?.let { now - it }, autoRestarts.toList(), now)
            if (!outcome.restartSafe && delay != null && DshService.isRunning) {
                // Killed from outside after a good run (memory pressure, a phantom-process sweep): try again.
                autoRestarts.removeAll { now - it >= 600_000L }
                autoRestarts.addLast(now)
                val gen = runGen
                setPhase(Phase.STARTING)
                log("[dsh-app] killed from outside; restarting in ${delay / 1000}s", "system")
                main.postDelayed({
                    if (gen == runGen && stopGen < gen && phase == Phase.STARTING && process == null && DshService.isRunning) {
                        startProcess()
                    }
                }, delay)
                return
            }
            recordFailure(f, tail)
            strikes = outcome.strikes
            prefs.edit().putInt(K_STRIKES, strikes).apply()
            if (outcome.state != safeState) setSafeState(outcome.state, outcome.reason ?: safeReason)
            log("[dsh-app] classified as ${f.kind.wire}${if (f.safeMode) " (safe mode)" else ""}; consecutive failures: $strikes", "system")
            error = startupError?.let { "start failed: $it" } ?: "DSH exited unexpectedly (code $code)"
            if (outcome.restartSafe) {
                log("[dsh-app] restarting in safe mode", "system")
                outcome.notice?.let { notice(it) }
                restartNow("in safe mode")
            } else {
                setPhase(Phase.ERROR)
                DshService.postStoppedAlert(app)
                DshService.stopSelfIfRunning(app, runGen, serviceRecovery.runStopOwner)
            }
        } finally {
            runtimeLogs.flush()
        }
    }

    /** Starts again right away; [startProcess] picks the mode. [how] names it if that fails. */
    private fun restartNow(how: String) {
        val gen = runGen
        main.post {
            if (gen != runGen || stopGen >= gen) return@post
            if (DshService.isRunning) {
                startProcess()
            } else {
                phase = Phase.INSTALLED
                try {
                    start(pendingEnv, pendingPhoneStorage)
                } catch (e: Exception) {
                    log("[dsh-app] could not restart $how: ${e.message}", "system")
                    setPhase(Phase.ERROR)
                }
            }
        }
    }

    private fun log(line: String, stream: String, storageLine: String = line) = runtimeLogs.accept(line, stream, storageLine)

    private fun setPhase(next: Phase) {
        if (next == Phase.ERROR && serviceRecovery.canRecreate) note("[dsh-app] runtime failed; system service recreation disabled")
        if (next in setOf(Phase.INSTALLED, Phase.NOT_INSTALLED, Phase.INSTALLING, Phase.ERROR)) serviceRecovery.clear()
        if (next != Phase.RUNNING) managedSkillGate.retire()
        phase = next
        emitStatus()
        main.post { AndroidBackgroundProtection.get(app).refresh() }
        DshService.updateNotification(app)
    }

    private fun emitStatus() = synchronized(statusPublishLock) {
        emit(mapOf("type" to "status", "status" to status()))
    }

    private fun emit(event: Map<String, Any?>) {
        val targets = synchronized(sinks) { sinks.toList() }
        if (targets.isEmpty()) return
        main.post { targets.forEach { it.emit(event) } }
    }

    companion object {
        private const val PREFS = "dsh_runtime"
        private const val K_SAFE_STATE = "safeState"
        private const val K_SAFE_REASON = "safeReason"
        private const val K_STRIKES = "strikes"
        private const val K_FAILURE = "failure"
        private const val K_MAIN_FAILURE = "mainFailure"
        private const val K_MOVED = "movedAside"
        private const val K_AUTO_SAFE = "autoSafe"
        private const val K_WORKSPACE_RECOVERY = "workspaceRecovery"
        private const val K_SERVICE_RECOVERY = "serviceRecoveryOptions"
        private const val K_DIRECT_ENGINE = "directEngine"
        /** Runtime version Direct failed to launch with (see [SafePolicy.directLaunchFailed]). */
        private const val K_DIRECT_FAILED = "directEngineFailedRuntime"
        private const val K_TAWC_ENGINE = "tawcEngine"
        /** Runtime version tawcroot failed to start DSH with. */
        private const val K_TAWC_FAILED = "tawcEngineFailedRuntime"
        private const val K_CHROOT_ENGINE = "chrootEngine"
        /** Runtime version chroot failed to start DSH with. */
        private const val K_CHROOT_FAILED = "chrootEngineFailedRuntime"
        private const val K_DROIDSPACES_ENGINE = "droidspacesEngine"
        /** Runtime version Droidspaces failed to start DSH with. */
        private const val K_DROIDSPACES_FAILED = "droidspacesEngineFailedRuntime"
        private const val K_DS_CONTAINER = "droidspacesContainer"
        private const val K_DS_USER = "droidspacesUser"
        private const val K_DS_BIN = "droidspacesBinPath"
        private const val K_DS_WORKDIR = "droidspacesWorkdir"
        private const val MAIN_FAILURE_LOG = "failure-normal.log"
        private const val LATEST_FAILURE_LOG = "failure-latest.log"

        @Volatile private var instance: RuntimeController? = null

        /** Current phase without instantiating the controller (null when never created yet). */
        fun peekPhase(): Phase? = instance?.phase

        fun get(context: Context): RuntimeController =
            instance ?: synchronized(this) {
                instance ?: RuntimeController(context.applicationContext).also { instance = it }
            }
    }
}

/** The same accepted local failure while cleaning, after exit, or while reset still owns the disk. */
internal data class StartupFailureState(val error: String, val phase: RuntimeController.Phase) {
    companion object {
        fun of(message: String?, ownerReleased: Boolean, resetting: Boolean): StartupFailureState? {
            if (message == null) return null
            val phase = if (ownerReleased && !resetting) RuntimeController.Phase.ERROR
                else RuntimeController.Phase.STOPPING
            return StartupFailureState("start failed: $message", phase)
        }
    }
}

internal class WorkspaceRecoverySaveException(cause: Throwable? = null) :
    IllegalStateException("could not save workspace recovery mode; retry before starting", cause)

/** Worker-owned changes; status and launch use only the last successfully committed value. */
internal class WorkspaceRecoveryMode(initial: Boolean) {
    @Volatile var enabled: Boolean = initial
        private set

    fun set(next: Boolean, persist: (Boolean) -> Boolean) {
        val previous = enabled
        try {
            if (!persist(next)) throw WorkspaceRecoverySaveException()
        } catch (error: Exception) {
            // SharedPreferences updates its memory cache even when commit returns false.
            // Best-effort rollback avoids a later unrelated edit persisting that failed change.
            // A failed rollback still does not change this runtime owner's confirmed value.
            runCatching { persist(previous) }
            throw if (error is WorkspaceRecoverySaveException) error else WorkspaceRecoverySaveException(error)
        }
        enabled = next
    }

    fun applyEnvironment(environment: MutableMap<String, String>) {
        environment["DSH_APP_WORKSPACE_RECOVERY"] = if (enabled) "1" else "0"
    }
}
