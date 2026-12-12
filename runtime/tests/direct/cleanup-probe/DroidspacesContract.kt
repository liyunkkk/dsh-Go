package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

// Only the external container adapter is substituted. Default to unavailable. The DS probe
// explicitly installs a harmless JVM fixture plan and records every signal without sending one.
object DroidspacesRuntime {
    const val MODE = "droidspaces"
    data class Config(val containerName: String = "ubuntu", val user: String = "", val binaryPath: String = "/data/local/Droidspaces/bin/droidspaces",
                      val workdir: String = "/root/workspace", val appId: String = "io.github.ccch1mneyyy.dsh_app") {
        val effectiveContainerName get() = containerName.trim().ifEmpty { "ubuntu" }
        val effectiveUser get() = user.trim()
        val effectiveBinaryPath get() = binaryPath.trim().ifEmpty { "/data/local/Droidspaces/bin/droidspaces" }
        val effectiveWorkdir get() = workdir.trim().ifEmpty { "/root/workspace" }
    }
    class Unsupported(message: String) : IllegalArgumentException(message)
    data class Plan(val argv: List<String>, val environment: Map<String, String>, val connectHost: String = "127.0.0.1",
                    val launchInput: ByteArray = byteArrayOf())
    var planner: ((Config, List<String>, String) -> Plan)? = null
    var signal: (Config, String, String) -> Boolean = { _, _, _ -> error("Unconfigured guest signal") }
    fun unavailable(): String? = if (planner == null) "droidspacesToolsUnavailable" else null
    /** The probe's process surface logs fixed markers only; the contract stub exposes none. */
    fun safeGuestDiagnostic(line: String): String? = null
    fun markerFile(rootfs: File) = File(rootfs.canonicalFile.parentFile, "droidspaces.active")
    fun validateConfig(config: Config) {
        require(config.containerName.matches(Regex("[a-zA-Z0-9_][a-zA-Z0-9_.-]*")))
        require(config.binaryPath.startsWith('/') && config.binaryPath.endsWith("/droidspaces"))
    }
    fun prepare(config: Config, prootArgv: List<String>, hostEnvironment: Map<String, String>,
                containerIp: String? = null, netHost: Boolean = false, suBinary: String = "unused", runId: String): Plan =
        checkNotNull(planner)(config, prootArgv, runId)
    fun signalOwned(config: Config, signal: String, runId: String, timeoutSec: Long = 5L) = this.signal(config, signal, runId)
}

// Same directory durability boundary as RuntimeInstaller, without the APK installer dependency.
internal fun syncDirectory(directory: File) {
    FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
}
