package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.IOException

/** Operations are serialized on RuntimeController's engine worker, never on the UI thread. */
internal class EngineMaintenance(private val cache: File, private val manifest: RuntimeManifest) {
    private val update = manifest.raw.optJSONObject("engineUpdate")?.let {
        EngineDownload(it.getString("run"), it.getString("sha256"), it.getLong("bytes"))
    }
    val canDownload get() = update != null

    fun perform(config: DroidspacesRuntime.Config, operation: String, path: String?, log: (String) -> Unit) {
        when (operation) {
            "rollback" -> DroidspacesRuntime.changeRelease(config, EngineReleases.switchBack(null))
            "download" -> {
                val source = checkNotNull(update)
                log("[dsh-app] verifying work-only engine download")
                source.install(cache) { tar ->
                    DroidspacesRuntime.installEngineArchive(config, tar.absolutePath, manifest.runtimeVersion,
                        requiredVersion = manifest.runtimeVersion, onLog = log)
                }
            }
            "import" -> DroidspacesRuntime.installEngineArchive(config, requireNotNull(path), "custom", onLog = log)
            else -> throw IllegalArgumentException("Unknown engine operation")
        }
    }

    companion object {
        // Never include private paths, signed transport URLs or command output in events.
        fun reason(e: Throwable): String = when (e.message) {
            "engine install exit 10" -> "missing"
            "engine digest" -> "digest"
            "engine switch exit 17" -> "previous"
            "engine install exit 11", "engine install exit 12", "engine install exit 13", "engine install exit 14" -> "invalid"
            else -> if (e is IOException && e.message?.startsWith("engine install exit") != true) "transfer" else "install"
        }
    }
}
