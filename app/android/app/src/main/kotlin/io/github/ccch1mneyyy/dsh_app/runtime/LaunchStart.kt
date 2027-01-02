package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.performance.DevicePerformance
import io.github.ccch1mneyyy.dsh_app.performance.DeviceProfile
import io.github.ccch1mneyyy.dsh_app.performance.PerformancePolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 「打开 App 时自动启动」 as soon as the activity is created. The app root (RootGate,
 * app/lib/ui/shell/root_gate.dart) asks for the same start once Flutter is up, settings and the
 * runtime status have loaded and the first frame is out: about half a second later on an
 * emulator, more on a phone. Starting here boots DSH alongside Flutter; RootGate's own start()
 * then finds the engine starting and changes nothing.
 */
object LaunchStart {
    /** Flutter's shared_preferences store and its keys (app/lib/state/settings_state.dart). */
    private const val FLUTTER_PREFS = "FlutterSharedPreferences"
    private const val K_PHONE_STORAGE = "flutter.phone_storage"
    private const val K_VISUAL_REPLIES = "flutter.visual_replies"

    @Volatile private var tried = false
    private val decisionLatch = CountDownLatch(1)

    /**
     * This process's own start of the engine: true once it asked for one, false when the rule said
     * no (or it failed, or a pending start was stopped); null before it has decided. The launch screen reads it
     * (launch/LaunchScreen.kt): a start under way is a cold start, worth covering.
     */
    @Volatile var decided: Boolean? = null
        private set

    /** Waits up to [timeoutMs] for [decided] without busy-polling; returns immediately once decided. */
    fun awaitDecision(timeoutMs: Long): Boolean? {
        if (decided != null || !tried || timeoutMs <= 0L) return decided
        runCatching { decisionLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        return decided
    }

    /** STOP and the final launch decision are serialized by the controller monitor. */
    internal fun cancelPending() {
        if (!tried || decided != null) return
        decided = false
        decisionLatch.countDown()
    }

    /**
     * RootGate's rule: the setting is on, the runtime is installed and idle, and the failure card
     * is not waiting for the user (EngineControl.shouldAutoStart: two failures in a row with
     * automatic safe mode off).
     */
    fun shouldStart(autoStart: Boolean, phase: String?, safeState: String?, autoSafe: Boolean, strikes: Int): Boolean =
        autoStart && phase == RuntimeController.Phase.INSTALLED.wire &&
            !(safeState == SafeState.OFF.wire && !autoSafe && strikes >= 2)

    /** Cold policy runs once. A returning Activity can only reattach to a live managed run. */
    fun onActivityCreate(context: Context) {
        val existing = RuntimeController.peek()
        if (existing != null && existing.phase == RuntimeController.Phase.RUNNING) {
            if (!tried) {
                tried = true
                decided = false
                decisionLatch.countDown()
            }
            existing.onActivityReturn()
            return
        }
        if (tried) return
        tried = true
        val app = context.applicationContext
        // Start the install probe before reading sysfs, without waiting on Flutter's first frame.
        thread(name = "dsh-launch-policy", isDaemon = true) {
            val controller = runCatching { RuntimeController.get(app) }.getOrNull()
            val profile = runCatching { DevicePerformance.read(app) }.getOrDefault(DeviceProfile())
            controller?.awaitInitialProbe()
            startIfAllowed(app, profile, controller)
        }
    }

    private fun startIfAllowed(context: Context, profile: DeviceProfile, controller: RuntimeController?) {
        try {
            // The policy respects a restored remote host unless auto-start was explicitly selected.
            if (controller == null || !PerformancePolicy.autoStart(context, profile)) {
                decided = false
                return
            }
            val prefs = context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)
            synchronized(controller) {
                if (decided != null) return
                if (!controller.shouldAutoStart(autoStart = true)) {
                    decided = false
                    return
                }
                controller.start(
                    emptyMap(),
                    phoneStorage = prefs.getBoolean(K_PHONE_STORAGE, false),
                    mode = null,
                    visualReplies = prefs.getBoolean(K_VISUAL_REPLIES, true),
                    eager = true,
                )
                decided = true
            }
        } catch (_: Exception) {
            // RootGate starts it a moment later.
            decided = false
        } finally {
            decisionLatch.countDown()
        }
    }
}
