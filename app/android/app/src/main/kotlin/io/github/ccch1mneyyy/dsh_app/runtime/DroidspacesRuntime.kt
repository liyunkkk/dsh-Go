package io.github.ccch1mneyyy.dsh_app.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Droidspaces native Linux container backend for DSH Go (Root kernel namespaces + cgroups).
 *
 * Key invariants:
 * - Isolated engine installation under `/opt/dsh-go-runtime/releases/<version>` with an atomic
 *   `/opt/dsh-go-runtime/current` symlink. Never overwrites the container's `/opt/node`,
 *   `/opt/dsh`, `/opt/dsh-go`, `/etc/dsh-app`, or `/usr/local/bin/` so shared containers (e.g.
 *   running AGY Go or user toolchains) remain untouched.
 * - Pure POSIX `sh` + standard `tar -xf -` streaming via `droidspaces --stdin run`, using an
 *   internal POSIX USTAR+PAX tar writer (zero Python dependency, handles paths/linkpaths > 99 B).
 * - Launch secrets are written to a container-side `0600` script unlinked immediately on exec,
 *   so secrets never appear in Android host `su -c` argv or runtime logs.
 * - Process stop/cleanup is bound to a per-launch `DSH_GO_INSTANCE_ID` marker and launch-captured
 *   [Config], never touching unrelated container processes.
 */
object DroidspacesRuntime {

    const val MODE_DROIDSPACES = "droidspaces"
    const val DEFAULT_BINARY_PATH = "/data/local/Droidspaces/bin/droidspaces"
    const val DEFAULT_CONTAINER_NAME = "ubuntu"
    const val DEFAULT_WORKDIR = "/root/workspace"

    const val RUNTIME_ROOT = "/opt/dsh-go-runtime"
    const val RUNTIME_CURRENT = "$RUNTIME_ROOT/current"
    const val VERSION_FILE = ".dsh-go-version"
    const val DSH_WEB_PATCH_REL = "etc/dsh-app/dsh-web.droidspaces.patch.yml"

    /** Fallback reason codes (mapped to localized UI strings). */
    const val FAILED = "droidspacesFailed"
    const val UNSUPPORTED = "droidspacesUnsupported"
    const val UNAVAILABLE = "droidspacesUnavailable"
    const val CONTAINER_NOT_RUNNING = "droidspacesContainerNotRunning"

    private const val AGENTS_MARKER = "<!-- dsh-app:managed"
    private const val MANAGED_SKILL_MARKER = "# dsh-go:managed"
    private val FRONT_MATTER = Regex("^---\\r?\\n([\\s\\S]*?)\\r?\\n---")

    private val SAFE_IDENTIFIER = Regex("^[A-Za-z0-9._-]+$")
    private val SAFE_PATH = Regex("^/[A-Za-z0-9._/@+\\-]+$")
    private val SAFE_WORKDIR = Regex("^/[A-Za-z0-9._/@+\\- ]+$")
    private val SAFE_VERSION = Regex("^[A-Za-z0-9._-]+$")

    private val SU_CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/vendor/bin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
    )

    private val ENGINE_SUBDIRS = listOf(
        "opt/node",
        "opt/dsh",
        "opt/dsh-go",
        "etc/dsh-app",
        "usr/local/lib/node_modules/pnpm",
    )

    data class Config(
        val containerName: String = DEFAULT_CONTAINER_NAME,
        val user: String = "",
        val binaryPath: String = DEFAULT_BINARY_PATH,
        val workdir: String = DEFAULT_WORKDIR,
    ) {
        val effectiveContainerName: String
            get() = containerName.trim().ifEmpty { DEFAULT_CONTAINER_NAME }

        val effectiveUser: String
            get() = user.trim()

        val effectiveBinaryPath: String
            get() = binaryPath.trim().ifEmpty { DEFAULT_BINARY_PATH }

        val effectiveWorkdir: String
            get() {
                val raw = workdir.trim()
                return if (raw.startsWith("/")) raw else DEFAULT_WORKDIR
            }

        val guestHomeDir: String
            get() {
                val u = effectiveUser
                return if (u.isEmpty() || u == "root") "/root" else "/home/$u"
            }

        val dshHomeDir: String
            get() = "$guestHomeDir/.dsh"

        fun toMap(): Map<String, Any?> = mapOf(
            "containerName" to effectiveContainerName,
            "user" to effectiveUser,
            "binaryPath" to effectiveBinaryPath,
            "workdir" to effectiveWorkdir,
        )
    }

    data class ContainerInfo(
        val name: String,
        val os: String,
        val ip: String,
        val pid: Int,
        val uptime: String,
        val ramUsedKb: Long,
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "name" to name,
            "os" to os,
            "ip" to ip,
            "pid" to pid,
            "uptime" to uptime,
            "ramUsedKb" to ramUsedKb,
        )
    }

    data class ProbeResult(
        val suAvailable: Boolean = false,
        val binaryFound: Boolean = false,
        val containers: List<ContainerInfo> = emptyList(),
        val containerRunning: Boolean = false,
        val hostNetwork: Boolean = false,
        val containerIp: String? = null,
        val guestUid: Int = 0,
        val engineDeployed: Boolean = false,
        val deployedVersion: String? = null,
        val error: String? = null,
        val storagePending: Boolean = false,
    ) {
        fun toMap(config: Config): Map<String, Any?> = mapOf(
            "suAvailable" to suAvailable,
            "binaryFound" to binaryFound,
            "containers" to containers.map { it.toMap() },
            "containerName" to config.effectiveContainerName,
            "containerRunning" to containerRunning,
            "hostNetwork" to hostNetwork,
            "containerIp" to containerIp,
            "guestUid" to guestUid,
            "engineDeployed" to engineDeployed,
            "deployedVersion" to deployedVersion,
            "error" to error,
        )
    }

    data class ActiveMarker(
        val containerName: String,
        val user: String,
        val binaryPath: String,
        val instanceId: String,
        val pidFile: String,
        val launchScriptPath: String,
    ) {
        fun toConfig(): Config = Config(
            containerName = containerName,
            user = user,
            binaryPath = binaryPath,
        )

        fun toJson(): String = JSONObject(
            mapOf(
                "containerName" to containerName,
                "user" to user,
                "binaryPath" to binaryPath,
                "instanceId" to instanceId,
                "pidFile" to pidFile,
                "launchScriptPath" to launchScriptPath,
            ),
        ).toString()

        companion object {
            fun parse(raw: String): ActiveMarker? = runCatching {
                val obj = JSONObject(raw)
                val containerName = obj.optString("containerName", "").trim()
                val binaryPath = obj.optString("binaryPath", "").trim()
                val instanceId = obj.optString("instanceId", "").trim()
                val pidFile = obj.optString("pidFile", "").trim()
                val launchScriptPath = obj.optString("launchScriptPath", "").trim()
                if (containerName.isEmpty() || binaryPath.isEmpty() || instanceId.isEmpty() || pidFile.isEmpty()) {
                    return null
                }
                ActiveMarker(
                    containerName = containerName,
                    user = obj.optString("user", "").trim(),
                    binaryPath = binaryPath,
                    instanceId = instanceId,
                    pidFile = pidFile,
                    launchScriptPath = launchScriptPath,
                )
            }.getOrNull()
        }
    }

    /**
     * Fast synchronous availability check (never invokes `su` so status reads never block or
     * trigger a Root prompt, and `/data/local/Droidspaces` is not readable by unprivileged UIDs).
     */
    fun unavailable(config: Config = Config()): String? {
        if (!File("/system/bin/sh").exists()) return UNAVAILABLE
        return try {
            validateConfig(config)
            null
        } catch (_: IllegalArgumentException) {
            UNSUPPORTED
        }
    }

    fun findSuBinary(): String {
        for (path in SU_CANDIDATES) {
            val f = File(path)
            if (f.exists() && f.canExecute()) return path
        }
        return "su"
    }

    fun validateConfig(config: Config) {
        val name = config.effectiveContainerName
        if (!SAFE_IDENTIFIER.matches(name)) {
            throw IllegalArgumentException("invalid Droidspaces container name: $name")
        }
        val user = config.effectiveUser
        if (user.isNotEmpty() && !SAFE_IDENTIFIER.matches(user)) {
            throw IllegalArgumentException("invalid Droidspaces user: $user")
        }
        val bin = config.effectiveBinaryPath
        if (!SAFE_PATH.matches(bin)) {
            throw IllegalArgumentException("invalid Droidspaces binary path: $bin")
        }
        val workdir = config.effectiveWorkdir
        if (!SAFE_WORKDIR.matches(workdir) || workdir.contains("..")) {
            throw IllegalArgumentException("invalid Droidspaces workdir: $workdir")
        }
    }

    fun sanitizeVersion(version: String): String {
        val cleaned = version.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(cleaned.isNotEmpty() && SAFE_VERSION.matches(cleaned)) { "invalid runtime version: $version" }
        return cleaned
    }

    fun newInstanceId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    fun markerFile(rootfs: File): File = File(rootfs.canonicalFile.parentFile, "droidspaces.active")

    fun shellQuote(arg: String): String {
        if ('\u0000' in arg) throw IllegalArgumentException("NUL byte in shell argument")
        return "'" + arg.replace("'", "'\"'\"'") + "'"
    }

    fun parseRunningContainersJson(rawJson: String): List<ContainerInfo> {
        val trimmed = rawJson.trim()
        val jsonStart = trimmed.indexOf('{')
        if (jsonStart < 0) return emptyList()
        val json = JSONObject(trimmed.substring(jsonStart))
        val arr = json.optJSONArray("running") ?: JSONArray()
        val out = ArrayList<ContainerInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optString("name", "").trim()
            if (name.isEmpty()) continue
            out.add(
                ContainerInfo(
                    name = name,
                    os = item.optString("os", ""),
                    ip = item.optString("ip", ""),
                    pid = item.optInt("pid", 0),
                    uptime = item.optString("uptime", ""),
                    ramUsedKb = item.optLong("ram_used_kb", 0L),
                ),
            )
        }
        return out
    }

    /**
     * Builds the Android host `su -c` invocation to execute [guestCommand] via `droidspaces run`.
     * All Droidspaces flags (`--name`, `--user`, `--stdin`) precede `run --` as required.
     */
    fun buildDroidspacesCommand(
        config: Config,
        guestArgs: List<String>,
        asRoot: Boolean = false,
        forwardStdin: Boolean = false,
        suBinary: String = findSuBinary(),
    ): List<String> {
        validateConfig(config)
        val dsParts = buildList {
            add(shellQuote(config.effectiveBinaryPath))
            add("--name=${shellQuote(config.effectiveContainerName)}")
            if (!asRoot && config.effectiveUser.isNotEmpty()) {
                add("--user=${shellQuote(config.effectiveUser)}")
            }
            if (forwardStdin) {
                add("--stdin")
            }
            add("run")
            add("--")
            guestArgs.forEach { add(shellQuote(it)) }
        }
        return listOf(suBinary, "-c", dsParts.joinToString(" "))
    }

    internal const val STORAGE_PENDING = "__DS_WORKDIR_PENDING__"
    internal const val STORAGE_EXIT = 75
    internal const val WEB_STARTED = "__DS_WEB_STARTED__"
    internal const val STORAGE_HINT = "Droidspaces 容器正在运行，但工作目录或手机存储尚未就绪。请解锁手机，检查挂载及软链接后重试。"
    internal class StoragePending : IOException(STORAGE_HINT)

    internal fun storagePending(output: String) = output.lineSequence().any { it.trim() == STORAGE_PENDING }

    internal fun storageRetryMs(elapsedMs: Long): Long? =
        (60_000L - elapsedMs).takeIf { it > 0 }?.coerceAtMost(3_000L)

    // Before unlock the container can see a tmpfs placeholder, even at the end of a valid link.
    // Never create a second workspace on that mount or overwrite a broken user link.
    internal fun launchDirectoryScript(home: String, workdir: String, create: Boolean): String {
        val mkdir = if (create) "mkdir -p -- \"\$dir\" || exit 1" else ":"
        return """
            for dir in ${shellQuote(home)} ${shellQuote(workdir.trimEnd('/').ifEmpty { "/" })}; do
              resolved=$(readlink -m -- "${'$'}dir" 2>/dev/null || printf '%s' "${'$'}dir")
              case "${'$'}resolved" in
                /storage/emulated/0|/storage/emulated/0/*) mount=/storage/emulated/0 ;;
                /sdcard|/sdcard/*) mount=/sdcard ;;
                *) mount= ;;
              esac
              if [ -n "${'$'}mount" ]; then
                fs=$(stat -f -c %T "${'$'}mount" 2>/dev/null || true)
                case "${'$'}fs" in tmpfs|'') echo $STORAGE_PENDING; exit $STORAGE_EXIT ;; esac
              fi
              if [ -d "${'$'}dir" ]; then
                [ -x "${'$'}dir" ] || { echo 'Droidspaces: directory access denied'; exit 1; }
              elif [ -e "${'$'}dir" ]; then
                echo 'Droidspaces: workspace or home is not a directory'; exit 1
              elif [ -L "${'$'}dir" ]; then
                echo $STORAGE_PENDING; exit $STORAGE_EXIT
              else
                $mkdir
              fi
            done
        """.trimIndent()
    }

    /**
     * Probes Root access, Droidspaces CLI, running containers, network namespace (`--net=host`),
     * guest UID, and whether DSH Go's isolated engine runtime is deployed in the target container.
     */
    fun probe(
        config: Config,
        expectedRuntimeVersion: String? = null,
        timeoutSec: Long = 10L,
    ): ProbeResult {
        try {
            validateConfig(config)
        } catch (e: IllegalArgumentException) {
            return ProbeResult(error = e.message)
        }

        val suBin = findSuBinary()
        val dsBin = config.effectiveBinaryPath
        val targetName = config.effectiveContainerName
        val probeScript = """
            echo "GUEST_UID=$(id -u 2>/dev/null || echo 0)"
            echo "GUEST_NETNS=$(readlink /proc/1/ns/net 2>/dev/null || readlink /proc/self/ns/net 2>/dev/null || true)"
            if [ -x ${shellQuote("$RUNTIME_CURRENT/bin/dsh")} ] && [ -x ${shellQuote("$RUNTIME_CURRENT/opt/node/bin/node")} ]; then
              echo "ENGINE_BIN_OK=1"
              echo "DEPLOYED_VER=$(head -n 1 ${shellQuote("$RUNTIME_CURRENT/$VERSION_FILE")} 2>/dev/null || true)"
            else
              echo "ENGINE_BIN_OK=0"
              echo "DEPLOYED_VER="
            fi
            ${launchDirectoryScript(config.dshHomeDir, config.effectiveWorkdir, create = false)}
        """.trimIndent()
        val userArg = if (config.effectiveUser.isNotEmpty()) "--user=${shellQuote(config.effectiveUser)} " else ""
        // Single su invocation: check host netns, list running containers, and probe target container in one shot.
        val combinedCmd = listOf(
            suBin,
            "-c",
            "HOST_NETNS=\$(readlink /proc/1/ns/net 2>/dev/null || true); " +
                "echo \"__DS_HOST_NETNS__=\$HOST_NETNS\"; " +
                "if [ ! -x ${shellQuote(dsBin)} ]; then echo __DS_NO_BIN__; exit 0; fi; " +
                "SHOW_OUT=\$(${shellQuote(dsBin)} show --json 2>&1); SHOW_RC=\$?; " +
                "echo __DS_SHOW_BEGIN__; printf '%s\\n' \"\$SHOW_OUT\"; echo __DS_SHOW_END__; " +
                "if [ \"\$SHOW_RC\" -ne 0 ]; then exit \"\$SHOW_RC\"; fi; " +
                "echo __DS_PROBE_BEGIN__; " +
                "${shellQuote(dsBin)} --name=${shellQuote(targetName)} ${userArg}run -- /bin/sh -c ${shellQuote(probeScript)} 2>&1 || echo \"__DS_PROBE_ERR__=\$?\"",
        )
        val (showCode, fullOut) = runHostCommand(combinedCmd, timeoutSec)
        if (showCode != 0 && fullOut.isBlank()) {
            return ProbeResult(
                suAvailable = false,
                error = "未获取到 Root 权限，请在 KernelSU / Magisk 中授予 Root 权限",
            )
        }
        val hostNetNs = fullOut.lineSequence()
            .firstOrNull { it.startsWith("__DS_HOST_NETNS__=") }
            ?.removePrefix("__DS_HOST_NETNS__=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (fullOut.contains("__DS_NO_BIN__")) {
            return ProbeResult(
                suAvailable = true,
                binaryFound = false,
                error = "未找到 Droidspaces：$dsBin",
            )
        }

        val showBlock = fullOut.substringAfter("__DS_SHOW_BEGIN__", fullOut)
            .substringBefore("__DS_SHOW_END__")
        val containers = try {
            parseRunningContainersJson(showBlock)
        } catch (e: Exception) {
            return ProbeResult(
                suAvailable = showCode == 0,
                binaryFound = showCode == 0,
                error = if (showCode != 0) {
                    "无法执行 su / droidspaces（exit $showCode）：${showBlock.trim().take(160)}"
                } else {
                    "解析 Droidspaces 容器列表失败：${e.message}"
                },
            )
        }

        val info = containers.firstOrNull { it.name == targetName }
        if (info == null) {
            return ProbeResult(
                suAvailable = true,
                binaryFound = true,
                containers = containers,
                containerRunning = false,
                error = if (containers.isEmpty()) {
                    "没有正在运行的 Droidspaces 容器，请先启动容器"
                } else {
                    "容器「$targetName」未运行（运行中：${containers.joinToString(", ") { it.name }}）"
                },
            )
        }

        val probeOut = fullOut.substringAfter("__DS_PROBE_BEGIN__", "")
        val probeErrLine = probeOut.lineSequence().firstOrNull { it.startsWith("__DS_PROBE_ERR__=") }
        if (probeErrLine != null && !probeOut.contains("GUEST_UID=")) {
            val probeCode = probeErrLine.removePrefix("__DS_PROBE_ERR__=").trim()
            return ProbeResult(
                suAvailable = true,
                binaryFound = true,
                containers = containers,
                containerRunning = true,
                containerIp = info.ip.takeIf { it.isNotBlank() },
                error = "无法进入容器「$targetName」（exit $probeCode）",
            )
        }

        var guestUid = 0
        var guestNetNs: String? = null
        var deployedVer: String? = null
        var engineBinOk = false
        for (line in probeOut.lineSequence()) {
            when {
                line.startsWith("GUEST_UID=") -> {
                    guestUid = line.removePrefix("GUEST_UID=").trim().toIntOrNull() ?: 0
                }
                line.startsWith("GUEST_NETNS=") -> {
                    guestNetNs = line.removePrefix("GUEST_NETNS=").trim().takeIf { it.isNotEmpty() }
                }
                line.startsWith("ENGINE_BIN_OK=") -> {
                    engineBinOk = line.removePrefix("ENGINE_BIN_OK=").trim() == "1"
                }
                line.startsWith("DEPLOYED_VER=") -> {
                    deployedVer = line.removePrefix("DEPLOYED_VER=").trim().takeIf { it.isNotEmpty() }
                }
            }
        }

        val hostNetwork = when {
            hostNetNs != null && guestNetNs != null -> hostNetNs == guestNetNs
            info.ip.isBlank() || info.ip == "127.0.0.1" -> true
            else -> false
        }
        val expectedSanitized = expectedRuntimeVersion?.let { runCatching { sanitizeVersion(it) }.getOrNull() }
        val engineDeployed = engineBinOk && (expectedSanitized == null || deployedVer == expectedSanitized)
        val pending = storagePending(probeOut)

        return ProbeResult(
            suAvailable = true,
            binaryFound = true,
            containers = containers,
            containerRunning = true,
            hostNetwork = hostNetwork,
            containerIp = info.ip.takeIf { it.isNotBlank() },
            guestUid = guestUid,
            engineDeployed = engineDeployed,
            deployedVersion = deployedVer,
            storagePending = pending,
            error = when {
                pending -> STORAGE_HINT
                probeErrLine != null -> "Droidspaces 工作目录或引擎目录不可访问，请检查目录类型和权限"
                else -> null
            },
        )
    }

    /**
     * Ensures DSH Go's read-only Node/DSH/pnpm/bridge stack for [runtimeVersion] is installed in
     * the isolated prefix `/opt/dsh-go-runtime/releases/<version>` and linked at `current`.
     *
     * Skips deployment immediately when the matching version is already active in the container.
     */
    fun ensureEngineDeployed(
        config: Config,
        rootfs: File,
        runtimeVersion: String,
        alreadyDeployed: Boolean = false,
        onLog: ((String) -> Unit)? = null,
        timeoutSec: Long = 180L,
    ) {
        validateConfig(config)
        val safeVer = sanitizeVersion(runtimeVersion)
        if (alreadyDeployed) {
            onLog?.invoke("[dsh-app] droidspaces: isolated runtime $safeVer already active in ${config.effectiveContainerName}")
            return
        }

        // Double-check inside container in case probe wasn't run with expectedVersion.
        val checkScript = """
            if [ -f ${shellQuote("$RUNTIME_CURRENT/$VERSION_FILE")} ] &&
               [ "$(head -n 1 ${shellQuote("$RUNTIME_CURRENT/$VERSION_FILE")} 2>/dev/null || true)" = ${shellQuote(safeVer)} ] &&
               [ -x ${shellQuote("$RUNTIME_CURRENT/bin/dsh")} ] &&
               [ -x ${shellQuote("$RUNTIME_CURRENT/opt/node/bin/node")} ]; then
              echo __DS_ENGINE_OK__
            fi
        """.trimIndent()
        val (checkCode, checkOut) = runHostCommand(
            buildDroidspacesCommand(config, listOf("/bin/sh", "-c", checkScript), asRoot = true),
            timeoutSec = 10L,
        )
        if (checkCode == 0 && checkOut.contains("__DS_ENGINE_OK__")) {
            onLog?.invoke("[dsh-app] droidspaces: isolated runtime $safeVer already active in ${config.effectiveContainerName}")
            return
        }

        onLog?.invoke("[dsh-app] droidspaces: deploying isolated engine $safeVer into ${config.effectiveContainerName} ($RUNTIME_ROOT)")
        val startedAt = System.currentTimeMillis()
        val unpackScript = buildEngineUnpackScript(safeVer)
        val cmd = buildDroidspacesCommand(
            config = config,
            guestArgs = listOf("/bin/sh", "-c", unpackScript),
            asRoot = true,
            forwardStdin = true,
        )

        val (code, output) = streamTarToCommand(cmd, timeoutSec) { tar ->
            for (relDir in ENGINE_SUBDIRS) {
                val src = File(rootfs, relDir)
                if (src.exists()) {
                    tar.addTree(src, relDir)
                }
            }
            // Generated isolated shims in <release>/bin/ (never touches container's /usr/local/bin).
            tar.addDirectory("bin", 0b111_101_101)
            tar.addFileBytes("bin/dsh", buildDshShim().toByteArray(StandardCharsets.UTF_8), 0b111_101_101)
            for (name in listOf("node", "npm", "npx", "corepack")) {
                tar.addSymlink("bin/$name", "../opt/node/bin/$name")
            }
            val pnpmMap = mapOf(
                "pnpm" to "pnpm.mjs",
                "pnpx" to "pnpx.mjs",
                "pn" to "pnpm.mjs",
                "pnx" to "pnpx.mjs",
            )
            for ((binName, targetJs) in pnpmMap) {
                if (File(rootfs, "usr/local/lib/node_modules/pnpm/bin/$targetJs").exists()) {
                    tar.addSymlink("bin/$binName", "../usr/local/lib/node_modules/pnpm/bin/$targetJs")
                }
            }
            // Rewrite dsh-web.patch.yml so dsh-go-bridge resolves from the isolated prefix.
            val origPatch = File(rootfs, "etc/dsh-app/dsh-web.patch.yml")
            if (origPatch.isFile) {
                val rewritten = rewriteWebPatchForIsolatedPrefix(origPatch.readText(StandardCharsets.UTF_8))
                tar.addFileBytes(DSH_WEB_PATCH_REL, rewritten.toByteArray(StandardCharsets.UTF_8), 0b110_100_100)
            }
        }
        if (code != 0) {
            throw IOException("droidspaces engine deploy failed (exit $code): ${output.trim().take(240)}")
        }
        val elapsedMs = System.currentTimeMillis() - startedAt
        onLog?.invoke("[dsh-app] droidspaces: isolated engine $safeVer ready in ${elapsedMs}ms")
    }

    /**
     * Verifies that a standalone DSH engine is already installed inside the container at
     * `/opt/dsh-go-runtime/current` (used by slim schema-3 Droidspaces-only APKs).
     */
    fun verifyEngineInstalled(
        config: Config,
        probe: ProbeResult?,
        onLog: ((String) -> Unit)? = null,
    ) {
        validateConfig(config)
        if (probe?.engineDeployed == true) {
            val ver = probe.deployedVersion ?: "current"
            onLog?.invoke("[dsh-app] droidspaces: using container engine $ver in ${config.effectiveContainerName}")
            return
        }
        val checkScript = """
            if [ -x ${shellQuote("$RUNTIME_CURRENT/bin/dsh")} ] && [ -x ${shellQuote("$RUNTIME_CURRENT/opt/node/bin/node")} ]; then
              echo "__DS_ENGINE_OK__=$(head -n 1 ${shellQuote("$RUNTIME_CURRENT/$VERSION_FILE")} 2>/dev/null || echo current)"
            fi
        """.trimIndent()
        val (checkCode, checkOut) = runHostCommand(
            buildDroidspacesCommand(config, listOf("/bin/sh", "-c", checkScript), asRoot = true),
            timeoutSec = 10L,
        )
        val okLine = checkOut.lineSequence().firstOrNull { it.startsWith("__DS_ENGINE_OK__=") }
        if (checkCode == 0 && okLine != null) {
            val ver = okLine.removePrefix("__DS_ENGINE_OK__=").trim().ifEmpty { "current" }
            onLog?.invoke("[dsh-app] droidspaces: using container engine $ver in ${config.effectiveContainerName}")
            return
        }
        throw IOException(
            "容器「${config.effectiveContainerName}」内尚未安装 DSH 引擎（缺少 $RUNTIME_CURRENT/bin/dsh），" +
                "请在本机引擎页点击「导入容器引擎包」",
        )
    }

    /**
     * Installs or upgrades `/opt/dsh-go-runtime/current` inside the container from a standalone
     * `dsh-engine-*.tar.xz` / `.tar.gz` / `.tar` archive. Reads directly from Android storage
     * when readable, otherwise falls back to reading [archivePath] inside the container (e.g.
     * `/storage/emulated/0/Download/dsh-engine-arm64-v8a.tar.xz`).
     */
    fun installEngineArchive(
        config: Config,
        archivePath: String,
        fallbackVersion: String,
        onLog: ((String) -> Unit)? = null,
        timeoutSec: Long = 240L,
    ) {
        validateConfig(config)
        val trimmed = archivePath.trim()
        require(trimmed.startsWith("/") && !trimmed.contains("..") && !trimmed.contains('\u0000')) {
            "引擎包路径必须为绝对路径：$trimmed"
        }
        val safeFallback = sanitizeVersion(fallbackVersion)
        val tarFlag = when {
            trimmed.endsWith(".tar.xz", ignoreCase = true) || trimmed.endsWith(".txz", ignoreCase = true) -> "-xJf"
            trimmed.endsWith(".tar.gz", ignoreCase = true) || trimmed.endsWith(".tgz", ignoreCase = true) -> "-xzf"
            trimmed.endsWith(".tar", ignoreCase = true) -> "-xf"
            else -> "-xf"
        }
        val hostFile = File(trimmed)
        val streamFromHost = hostFile.isFile && hostFile.canRead()
        val unpackScript = buildArchiveInstallScript(
            safeFallback = safeFallback,
            tarFlag = tarFlag,
            sourceArg = if (streamFromHost) "-" else trimmed,
        )
        onLog?.invoke("[dsh-app] droidspaces: installing standalone engine archive $trimmed into ${config.effectiveContainerName}")
        val startedAt = System.currentTimeMillis()
        val (code, output) = if (streamFromHost) {
            val cmd = buildDroidspacesCommand(
                config = config,
                guestArgs = listOf("/bin/sh", "-c", unpackScript),
                asRoot = true,
                forwardStdin = true,
            )
            streamFileToCommand(cmd, hostFile, timeoutSec)
        } else {
            val cmd = buildDroidspacesCommand(
                config = config,
                guestArgs = listOf("/bin/sh", "-c", unpackScript),
                asRoot = true,
                forwardStdin = false,
            )
            runHostCommand(cmd, timeoutSec)
        }
        if (code != 0) {
            throw IOException("导入容器引擎失败（exit $code）：${output.trim().take(240)}")
        }
        val elapsedMs = System.currentTimeMillis() - startedAt
        onLog?.invoke("[dsh-app] droidspaces: standalone engine installed in ${elapsedMs}ms")
    }

    internal fun buildArchiveInstallScript(
        safeFallback: String,
        tarFlag: String,
        sourceArg: String,
    ): String {
        val baseQ = shellQuote(RUNTIME_ROOT)
        val fallbackQ = shellQuote(safeFallback)
        val srcQ = if (sourceArg == "-") "-" else shellQuote(sourceArg)
        val checkSrc = if (sourceArg == "-") "" else "[ -f $srcQ ] || { printf 'engine archive not found: %s\\n' $srcQ >&2; exit 10; }\n"
        return """
            set -e
            BASE=$baseQ
            STAGE="${'$'}BASE/.stage-import-${'$'}${'$'}"
            rm -rf "${'$'}STAGE"
            mkdir -p "${'$'}STAGE" "${'$'}BASE/releases"
            ${checkSrc}tar $tarFlag $srcQ -C "${'$'}STAGE"
            [ -x "${'$'}STAGE/opt/node/bin/node" ] || { echo "missing node binary in archive" >&2; rm -rf "${'$'}STAGE"; exit 11; }
            [ -x "${'$'}STAGE/bin/dsh" ] || { echo "missing bin/dsh shim in archive" >&2; rm -rf "${'$'}STAGE"; exit 12; }
            VER=""
            if [ -f "${'$'}STAGE/$VERSION_FILE" ]; then
              VER=$(head -n 1 "${'$'}STAGE/$VERSION_FILE" 2>/dev/null | tr -cd 'A-Za-z0-9._-' || true)
            fi
            if [ -z "${'$'}VER" ]; then
              VER=$fallbackQ
              printf '%s\n' "${'$'}VER" > "${'$'}STAGE/$VERSION_FILE"
            fi
            REL="${'$'}BASE/releases/${'$'}VER"
            rm -rf "${'$'}REL"
            mv "${'$'}STAGE" "${'$'}REL"
            ln -sfn "releases/${'$'}VER" "${'$'}BASE/.current.tmp.${'$'}${'$'}"
            mv -Tf "${'$'}BASE/.current.tmp.${'$'}${'$'}" "${'$'}BASE/current" 2>/dev/null || ln -sfn "releases/${'$'}VER" "${'$'}BASE/current"
            for d in "${'$'}BASE/releases"/*; do
              [ "${'$'}d" = "${'$'}REL" ] && continue
              rm -rf "${'$'}d" 2>/dev/null || true
            done
        """.trimIndent()
    }

    internal fun buildDshShim(): String = """
        #!/bin/sh
        CUR=${'$'}(readlink -f $RUNTIME_CURRENT 2>/dev/null || echo $RUNTIME_CURRENT)
        if [ "${'$'}1" = web ]; then
          if [ -z "${'$'}{NODE_COMPILE_CACHE:-}" ]; then
            CC_DIR="/var/cache/dsh-node-compile-cache"
            if mkdir -p "${'$'}CC_DIR" 2>/dev/null && [ -w "${'$'}CC_DIR" ]; then
              export NODE_COMPILE_CACHE="${'$'}CC_DIR"
            elif [ -n "${'$'}{HOME:-}" ]; then
              CC_DIR="${'$'}HOME/.cache/dsh-node-compile-cache"
              mkdir -p "${'$'}CC_DIR" 2>/dev/null && [ -w "${'$'}CC_DIR" ] && export NODE_COMPILE_CACHE="${'$'}CC_DIR"
            fi
          fi
          TARGET="${'$'}${'$'}"
          BIG=""
          ALL=""
          # The inherited cpuset may be narrower than all CPUs on this device.
          while read -r field value; do
            if [ "${'$'}field" = Cpus_allowed_list: ]; then ALL=${'$'}value; break; fi
          done < /proc/self/status
          if command -v taskset >/dev/null 2>&1; then
            MIN_F=""
            for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
              [ -r "${'$'}f" ] || continue
              read -r v < "${'$'}f" || continue
              [ -z "${'$'}MIN_F" ] || [ "${'$'}v" -lt "${'$'}MIN_F" ] && MIN_F="${'$'}v"
            done
            for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
              [ -r "${'$'}f" ] || continue
              d=${'$'}{f%/cpufreq/cpuinfo_max_freq}
              c=${'$'}{d##*cpu}
              read -r v < "${'$'}f" || continue
              [ "${'$'}v" -gt "${'$'}MIN_F" ] && BIG="${'$'}{BIG:+${'$'}BIG,}${'$'}c"
            done
          fi
          BOOSTED=0
          # Do not change nice permanently. Node threads inherit the launch thread's nice level.
          if [ -n "${'$'}BIG" ] && [ -n "${'$'}ALL" ]; then
            taskset -pc "${'$'}BIG" "${'$'}TARGET" >/dev/null 2>&1 && BOOSTED=1 || true
          fi
          if command -v uclampset >/dev/null 2>&1; then
            uclampset -m 1024 -p "${'$'}TARGET" >/dev/null 2>&1 && BOOSTED=1 || true
          fi
          if [ "${'$'}BOOSTED" = 1 ]; then
            # The preloader signals readiness inside this private per-launch directory.
            # A failed or disabled preloader must not leave the process pinned.
            SIGNAL_DIR=${'$'}(mktemp -d "/tmp/dsh-boot-${'$'}TARGET.XXXXXXXX" 2>/dev/null) || SIGNAL_DIR=''
            export DSH_GO_BOOST_DIR="${'$'}SIGNAL_DIR"
            ( (
              ticks=0
              while [ "${'$'}ticks" -lt 32 ] && kill -0 "${'$'}TARGET" 2>/dev/null; do
                [ -n "${'$'}SIGNAL_DIR" ] && [ -d "${'$'}SIGNAL_DIR/ready" ] && break
                sleep 0.25 || break
                ticks=${'$'}((ticks + 1))
              done
              if [ -n "${'$'}SIGNAL_DIR" ]; then rmdir "${'$'}SIGNAL_DIR/ready" "${'$'}SIGNAL_DIR" 2>/dev/null || true; fi
              [ "${'$'}(readlink /proc/"${'$'}TARGET"/exe)" = "${'$'}CUR/opt/node/bin/node" ] || exit 0
              for cp in "${'$'}TARGET" ${'$'}(pgrep -P "${'$'}TARGET" 2>/dev/null || true); do
                [ -n "${'$'}ALL" ] && taskset -apc "${'$'}ALL" "${'$'}cp" >/dev/null 2>&1 || true
                command -v uclampset >/dev/null 2>&1 && uclampset -a -m 0 -p "${'$'}cp" >/dev/null 2>&1 || true
              done
            ) </dev/null >/dev/null 2>&1 & )
          fi
          exec "${'$'}CUR/opt/node/bin/node" --import="${'$'}CUR/opt/dsh-go/boot-cache.mjs" "${'$'}CUR/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "${'$'}@"
        fi
        exec "${'$'}CUR/opt/node/bin/node" "${'$'}CUR/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "${'$'}@"
    """.trimIndent() + "\n"

    internal fun rewriteWebPatchForIsolatedPrefix(originalYaml: String): String =
        originalYaml.replace("/opt/dsh-go/dsh-go-bridge", "$RUNTIME_CURRENT/opt/dsh-go/dsh-go-bridge")

    internal fun buildEngineUnpackScript(safeVer: String): String {
        val baseQ = shellQuote(RUNTIME_ROOT)
        val verQ = shellQuote(safeVer)
        return """
            set -e
            BASE=$baseQ
            VER=$verQ
            REL="${'$'}BASE/releases/${'$'}VER"
            STAGE="${'$'}BASE/.stage-${'$'}VER-${'$'}${'$'}"
            rm -rf "${'$'}STAGE"
            mkdir -p "${'$'}STAGE" "${'$'}BASE/releases"
            tar -xf - -C "${'$'}STAGE"
            [ -x "${'$'}STAGE/opt/node/bin/node" ] || { echo "missing node binary" >&2; rm -rf "${'$'}STAGE"; exit 11; }
            [ -x "${'$'}STAGE/bin/dsh" ] || { echo "missing dsh shim" >&2; rm -rf "${'$'}STAGE"; exit 12; }
            printf '%s\n' "${'$'}VER" > "${'$'}STAGE/$VERSION_FILE"
            rm -rf "${'$'}REL"
            mv "${'$'}STAGE" "${'$'}REL"
            ln -sfn "releases/${'$'}VER" "${'$'}BASE/.current.tmp.${'$'}${'$'}"
            mv -Tf "${'$'}BASE/.current.tmp.${'$'}${'$'}" "${'$'}BASE/current" 2>/dev/null || ln -sfn "releases/${'$'}VER" "${'$'}BASE/current"
            for d in "${'$'}BASE/releases"/*; do
              [ "${'$'}d" = "${'$'}REL" ] && continue
              rm -rf "${'$'}d" 2>/dev/null || true
            done
        """.trimIndent()
    }

    /**
     * Syncs per-launch DSH-Go-owned overlays (`/opt/dsh-app/`, `/var/lib/dsh-app/phone/bridge.json`),
     * managed `$DSH_HOME/AGENTS.md` (preserving user-owned edits), and optional `/sdcard` shortcut
     * in a single fast tar stream. Never recursively chowns user workdirs.
     */
    fun syncLaunchFiles(
        config: Config,
        rootfs: File,
        agentsMdText: String?,
        phoneStorage: Boolean,
        launchScriptPath: String? = null,
        launchScriptContent: String? = null,
        staleMarker: ActiveMarker? = null,
        timeoutSec: Long = 20L,
    ) {
        validateConfig(config)
        val guestHome = config.guestHomeDir
        val dshHome = config.dshHomeDir
        val workdir = config.effectiveWorkdir
        val user = config.effectiveUser
        val chownUserLine = if (user.isNotEmpty() && user != "root") {
            val uq = shellQuote(user)
            "chown -R $uq ${shellQuote(dshHome)} 2>/dev/null || true"
        } else ""

        val bridgeChmod = if (user.isNotEmpty() && user != "root") {
            "chown ${shellQuote(user)} /var/lib/dsh-app/phone/bridge.json 2>/dev/null || true; chmod 600 /var/lib/dsh-app/phone/bridge.json 2>/dev/null || true"
        } else {
            "chmod 600 /var/lib/dsh-app/phone/bridge.json 2>/dev/null || true"
        }

        val storageLine = if (phoneStorage) {
            """
            SD_TARGET=""
            if [ -d /storage/emulated/0 ]; then SD_TARGET=/storage/emulated/0
            elif [ -d /sdcard ]; then SD_TARGET=/sdcard
            fi
            if [ -n "${'$'}SD_TARGET" ]; then
              if [ -L ${shellQuote("$guestHome/手机存储")} ] || [ ! -e ${shellQuote("$guestHome/手机存储")} ]; then
                ln -sfn "${'$'}SD_TARGET" ${shellQuote("$guestHome/手机存储")}
              fi
            fi
            """.trimIndent()
        } else {
            "if [ -L ${shellQuote("$guestHome/手机存储")} ]; then rm -f ${shellQuote("$guestHome/手机存储")}; fi"
        }

        val agentsInstall = if (agentsMdText != null) {
            val targetAgents = shellQuote("$dshHome/AGENTS.md")
            """
            if [ -f "${'$'}STAGE/AGENTS.md" ]; then
              if [ ! -e $targetAgents ] || head -n 1 $targetAgents 2>/dev/null | grep -Fq ${shellQuote(AGENTS_MARKER)}; then
                mv -f "${'$'}STAGE/AGENTS.md" $targetAgents
                chmod 644 $targetAgents 2>/dev/null || true
              fi
            fi
            """.trimIndent()
        } else ""

        val scriptInstall = if (launchScriptPath != null && launchScriptContent != null) {
            val spQ = shellQuote(launchScriptPath)
            val ownerCmd = if (user.isNotEmpty() && user != "root") {
                "chown ${shellQuote(user)} $spQ && "
            } else ""
            """
            if [ -f "${'$'}STAGE/launch.sh" ]; then
              mv -f "${'$'}STAGE/launch.sh" $spQ
              ${ownerCmd}chmod 700 $spQ
            fi
            """.trimIndent()
        } else ""

        val staleCleanup = if (staleMarker != null) {
            val staleMarkerQ = shellQuote("DSH_GO_INSTANCE_ID=${staleMarker.instanceId}")
            val stalePidQ = shellQuote(staleMarker.pidFile)
            val staleScriptClean = if (staleMarker.launchScriptPath.isNotEmpty()) {
                "rm -f ${shellQuote(staleMarker.launchScriptPath)} 2>/dev/null || true"
            } else ""
            """
            if [ -f $stalePidQ ]; then
              STALE_PID=$(cat $stalePidQ 2>/dev/null || true)
              [ -n "${'$'}STALE_PID" ] && kill -KILL "${'$'}STALE_PID" 2>/dev/null || true
              rm -f $stalePidQ 2>/dev/null || true
              for d in /proc/[0-9]*; do
                p="${'$'}{d#/proc/}"
                [ -r "/proc/${'$'}p/environ" ] || continue
                if tr '\0' '\n' < "/proc/${'$'}p/environ" 2>/dev/null | grep -Fx $staleMarkerQ >/dev/null 2>&1; then
                  kill -KILL "${'$'}p" 2>/dev/null || true
                fi
              done
            fi
            $staleScriptClean
            """.trimIndent()
        } else ""

        val script = """
            set -e
            # Consume the tar on failure too; a broken pipe would hide the mount status.
            (
              ${launchDirectoryScript(dshHome, workdir, create = true)}
            ) || { rc=${'$'}?; cat >/dev/null; exit "${'$'}rc"; }
            $staleCleanup
            STAGE="/tmp/.dsh-go-sync-${'$'}${'$'}"
            rm -rf "${'$'}STAGE"
            mkdir -p "${'$'}STAGE" /opt/dsh-app /var/lib/dsh-app/phone
            tar -xf - -C "${'$'}STAGE"
            if [ -d "${'$'}STAGE/opt/dsh-app" ]; then
              rm -rf /opt/dsh-app
              mv "${'$'}STAGE/opt/dsh-app" /opt/dsh-app
              chmod -R a+rX /opt/dsh-app 2>/dev/null || true
            fi
            if [ -f "${'$'}STAGE/var/lib/dsh-app/phone/bridge.json" ]; then
              mkdir -p /var/lib/dsh-app/phone
              mv -f "${'$'}STAGE/var/lib/dsh-app/phone/bridge.json" /var/lib/dsh-app/phone/bridge.json
              $bridgeChmod
            else
              rm -f /var/lib/dsh-app/phone/bridge.json
            fi
            $agentsInstall
            $scriptInstall
            $storageLine
            $chownUserLine
            rm -rf "${'$'}STAGE"
        """.trimIndent()

        val cmd = buildDroidspacesCommand(
            config = config,
            guestArgs = listOf("/bin/sh", "-c", script),
            asRoot = true,
            forwardStdin = true,
        )
        val (code, output) = streamTarToCommand(cmd, timeoutSec) { tar ->
            val dshAppDir = File(rootfs, "opt/dsh-app")
            if (dshAppDir.isDirectory) {
                tar.addTree(dshAppDir, "opt/dsh-app")
                val searchPatch = File(dshAppDir, "search.patch.yml")
                if (dshHome != "/root/.dsh" && searchPatch.isFile) {
                    val rewritten = searchPatch.readText(StandardCharsets.UTF_8)
                        .replace("/root/.dsh/session-search.sqlite", "$dshHome/session-search.sqlite")
                    tar.addFileBytes("opt/dsh-app/search.patch.yml", rewritten.toByteArray(StandardCharsets.UTF_8), 0b110_100_100)
                }
            }
            val bridgeJson = File(rootfs, "var/lib/dsh-app/phone/bridge.json")
            if (bridgeJson.isFile) {
                tar.addFileBytes("var/lib/dsh-app/phone/bridge.json", bridgeJson.readBytes(), 0b110_000_000)
            }
            if (agentsMdText != null) {
                tar.addFileBytes("AGENTS.md", agentsMdText.toByteArray(StandardCharsets.UTF_8), 0b110_100_100)
            }
            if (launchScriptPath != null && launchScriptContent != null) {
                tar.addFileBytes("launch.sh", launchScriptContent.toByteArray(StandardCharsets.UTF_8), 0b111_000_000)
            }
        }
        if (code != 0) {
            if (storagePending(output)) throw StoragePending()
            throw IOException("droidspaces launch sync failed (exit $code): ${output.trim().take(240)}")
        }
    }

    /**
     * Builds the container-side launch script (`0600`, unlinked immediately when executed).
     * Guest secrets (API keys, SIWC secret, etc.) live only inside this transient script, never
     * in host `ProcessBuilder.command()` or logs.
     */
    fun buildLaunchScript(
        config: Config,
        hostBind: String,
        port: Int,
        instanceId: String,
        pidFile: String,
        guestEnv: Map<String, String>,
        patchPaths: List<String>,
        safe: Boolean = false,
    ): String {
        validateConfig(config)
        val guestHome = config.guestHomeDir
        val dshHome = config.dshHomeDir
        val workdir = config.effectiveWorkdir
        val mergedEnv = LinkedHashMap<String, String>()
        mergedEnv["HOME"] = guestHome
        mergedEnv["USER"] = config.effectiveUser.ifEmpty { "root" }
        mergedEnv["LOGNAME"] = config.effectiveUser.ifEmpty { "root" }
        mergedEnv["SHELL"] = "/bin/bash"
        mergedEnv["PATH"] = "$RUNTIME_CURRENT/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$guestHome/.local/bin"
        mergedEnv["LANG"] = "C.UTF-8"
        mergedEnv["TERM"] = "xterm-256color"
        mergedEnv["TMPDIR"] = "/tmp"
        mergedEnv["DSH_HOME"] = dshHome
        mergedEnv["XDG_DATA_DIRS"] = "/usr/local/share:/usr/share:/system"
        mergedEnv["pnpm_config_registry"] = "https://registry.npmmirror.com/"
        mergedEnv["UV_USE_IO_URING"] = "0"
        mergedEnv["NARB_DISABLE_NATIVE_CACHE"] = "1"
        mergedEnv["NODE_OPTIONS"] = "--dns-result-order=ipv4first"
        for ((k, v) in guestEnv) {
            if (k.isBlank()) continue
            // Never override DSH_HOME or container PATH with Android-side rootfs paths.
            if (k == "DSH_HOME" || k == "HOME" || k == "PATH" || k == "DSH_GO_RUNTIME_ROOT") continue
            mergedEnv[k] = v
        }
        if (safe) {
            mergedEnv["DSH_HOME"] = "$dshHome/safe-home"
            mergedEnv["DSH_APP_ORIGINAL_HOME"] = dshHome
            mergedEnv["DSH_APP_SAFE_MODE"] = "1"
        }
        mergedEnv["DSH_GO_INSTANCE_ID"] = instanceId

        val patchArgs = if (safe) {
            listOf("--patch", "$RUNTIME_CURRENT/$DSH_WEB_PATCH_REL")
        } else {
            buildList {
                add("--patch")
                add("$RUNTIME_CURRENT/$DSH_WEB_PATCH_REL")
                for (p in patchPaths) {
                    add("--patch")
                    add(p)
                }
            }
        }

        val sb = StringBuilder()
        sb.appendLine("#!/bin/sh")
        sb.appendLine("set -e")
        sb.appendLine("rm -f \"\$0\" 2>/dev/null || true")
        sb.appendLine(launchDirectoryScript(mergedEnv["DSH_HOME"] ?: dshHome, workdir, create = true))
        sb.appendLine("cd ${shellQuote(workdir)}")
        for ((k, v) in mergedEnv) {
            if (k == "DSH_GO_INSTANCE_ID") continue
            if (!Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(k)) continue
            sb.append("export ").append(k).append('=').append(shellQuote(v)).append('\n')
        }
        val dshCmd = buildList {
            add("$RUNTIME_CURRENT/bin/dsh")
            if (safe) {
                add("--profile")
                add(SafeMode.PROFILE)
                add("--from-default-profile")
                add("web")
            } else {
                add("web")
            }
            addAll(patchArgs)
            add("--host")
            add(hostBind)
            add("--port")
            add(port.toString())
            add("--no-open")
        }.joinToString(" ") { shellQuote(it) }
        val marker = shellQuote("DSH_GO_INSTANCE_ID=$instanceId")
        val pidQ = shellQuote(pidFile)
        // Kernel stdin-EOF watchdog (0% CPU): when Android kills or swipes away the app
        // (even via SIGKILL), the kernel closes the --stdin pipe immediately and the
        // watchdog gracefully stops dsh web + any children carrying this instance marker.
        // Note: POSIX non-interactive /bin/sh (dash) redirects stdin of background jobs `&`
        // to /dev/null automatically, so duplicate fd 0 onto fd 3 first and read `<&3`.
        sb.appendLine("PID_FILE=$pidQ")
        sb.appendLine("MARKER=$marker")
        sb.appendLine("exec 3<&0")
        // Scope DSH_GO_INSTANCE_ID strictly to dsh web and its descendants so the watchdog itself never matches MARKER.
        sb.appendLine("DSH_GO_INSTANCE_ID=${shellQuote(instanceId)} $dshCmd </dev/null 3<&- &")
        sb.appendLine("DSH_PID=\$!")
        sb.appendLine("echo $WEB_STARTED")
        sb.appendLine("echo \"\$DSH_PID\" > \"\$PID_FILE\"")
        sb.appendLine("kill_instance() {")
        sb.appendLine("  SIG=\"\$1\"")
        sb.appendLine("  for d in /proc/[0-9]*; do")
        sb.appendLine("    p=\"\${d#/proc/}\"")
        sb.appendLine("    [ \"\$p\" = \"\$\$\" ] && continue")
        sb.appendLine("    [ -r \"/proc/\$p/environ\" ] || continue")
        sb.appendLine("    if tr '\\0' '\\n' < \"/proc/\$p/environ\" 2>/dev/null | grep -Fx \"\$MARKER\" >/dev/null 2>&1; then")
        sb.appendLine("      kill \"-\$SIG\" \"\$p\" 2>/dev/null || true")
        sb.appendLine("    fi")
        sb.appendLine("  done")
        sb.appendLine("}")
        sb.appendLine("(")
        sb.appendLine("  cat <&3 >/dev/null 2>&1 || true")
        sb.appendLine("  kill -TERM \"\$DSH_PID\" 2>/dev/null || true")
        sb.appendLine("  i=0")
        sb.appendLine("  while [ \"\$i\" -lt 15 ]; do")
        sb.appendLine("    kill -0 \"\$DSH_PID\" 2>/dev/null || break")
        sb.appendLine("    sleep 0.2 2>/dev/null || sleep 1")
        sb.appendLine("    i=\$((i + 1))")
        sb.appendLine("  done")
        sb.appendLine("  rm -f \"\$PID_FILE\" 2>/dev/null || true")
        sb.appendLine("  kill -KILL \"\$DSH_PID\" 2>/dev/null || true")
        sb.appendLine("  kill_instance KILL")
        sb.appendLine(") &")
        sb.appendLine("WATCH_PID=\$!")
        sb.appendLine("exec 3<&-")
        sb.appendLine("set +e")
        sb.appendLine("wait \"\$DSH_PID\"")
        sb.appendLine("RC=\$?")
        sb.appendLine("kill \"\$WATCH_PID\" 2>/dev/null || true")
        sb.appendLine("rm -f \"\$PID_FILE\" 2>/dev/null || true")
        sb.appendLine("exit \"\$RC\"")
        return sb.toString()
    }

    /** Writes the transient `0600` launch script into the container via stdin. */
    fun writeLaunchScript(
        config: Config,
        scriptPath: String,
        scriptContent: String,
        timeoutSec: Long = 10L,
    ) {
        validateConfig(config)
        val user = config.effectiveUser
        val ownerCmd = if (user.isNotEmpty() && user != "root") {
            "chown ${shellQuote(user)} ${shellQuote(scriptPath)} && "
        } else ""
        val writeCmd = "umask 077 && cat > ${shellQuote(scriptPath)} && ${ownerCmd}chmod 700 ${shellQuote(scriptPath)}"
        val cmd = buildDroidspacesCommand(
            config = config,
            guestArgs = listOf("/bin/sh", "-c", writeCmd),
            asRoot = true,
            forwardStdin = true,
        )
        val (code, output) = streamBytesToCommand(cmd, scriptContent.toByteArray(StandardCharsets.UTF_8), timeoutSec)
        if (code != 0) {
            throw IOException("droidspaces write launch script failed (exit $code): ${output.trim().take(200)}")
        }
    }

    /**
     * Sends [signal] (`TERM` or `KILL`) inside the captured container ONLY to processes carrying
     * `DSH_GO_INSTANCE_ID=<instanceId>` in `/proc/<pid>/environ` (plus cleans up the pid/script
     * files on `KILL`). Never touches AGY Go or any other container process.
     */
    fun signalInstance(
        config: Config,
        instanceId: String,
        pidFile: String,
        signal: String,
        launchScriptPath: String? = null,
        timeoutSec: Long = 5L,
    ): Boolean {
        if (signal != "TERM" && signal != "KILL") return false
        if (instanceId.isBlank() || !SAFE_IDENTIFIER.matches(instanceId)) return false
        val marker = "DSH_GO_INSTANCE_ID=$instanceId"
        val cleanLine = if (signal == "KILL") {
            val rmScript = launchScriptPath?.takeIf { it.startsWith("/tmp/") }
                ?.let { "rm -f ${shellQuote(it)} 2>/dev/null || true" } ?: ""
            "rm -f ${shellQuote(pidFile)} 2>/dev/null || true\n$rmScript"
        } else ""

        val script = """
            MARKER=${shellQuote(marker)}
            SIG=$signal
            PID_FILE=${shellQuote(pidFile)}
            matched() {
              [ -r "/proc/${'$'}1/environ" ] || return 1
              tr '\0' '\n' < "/proc/${'$'}1/environ" 2>/dev/null | grep -Fx "${'$'}MARKER" >/dev/null 2>&1
            }
            try_kill() {
              [ -z "${'$'}1" ] && return 0
              [ "${'$'}1" = "${'$'}${'$'}" ] && return 0
              if matched "${'$'}1"; then
                kill "-${'$'}SIG" "${'$'}1" 2>/dev/null || true
              fi
            }
            if [ -f "${'$'}PID_FILE" ]; then
              P=$(head -n 1 "${'$'}PID_FILE" 2>/dev/null | tr -cd '0-9' || true)
              try_kill "${'$'}P"
            fi
            for d in /proc/[0-9]*; do
              p="${'$'}{d#/proc/}"
              try_kill "${'$'}p"
            done
            $cleanLine
        """.trimIndent()

        return runCatching {
            val cmd = buildDroidspacesCommand(
                config = config,
                guestArgs = listOf("/bin/sh", "-c", script),
                asRoot = true,
                forwardStdin = false,
            )
            val (code, _) = runHostCommand(cmd, timeoutSec)
            code == 0
        }.getOrDefault(false)
    }

    /** Mirrors a diagnostics markdown snapshot into the container's `$DSH_HOME/dsh-app/`. */
    fun writeDiagnostics(config: Config, markdown: String, manual: Boolean): Boolean = runCatching {
        validateConfig(config)
        val dir = "${config.dshHomeDir}/dsh-app"
        val name = if (manual) "diagnostics-manual.md" else "diagnostics.md"
        val target = "$dir/$name"
        val tmp = "$dir/.$name.dsh-tmp"
        val script = "mkdir -p ${shellQuote(dir)} && cat > ${shellQuote(tmp)} && chmod 644 ${shellQuote(tmp)} && mv -f ${shellQuote(tmp)} ${shellQuote(target)}"
        val cmd = buildDroidspacesCommand(
            config = config,
            guestArgs = listOf("/bin/sh", "-c", script),
            asRoot = false,
            forwardStdin = true,
        )
        val (code, _) = streamBytesToCommand(cmd, markdown.toByteArray(StandardCharsets.UTF_8), 10L)
        code == 0
    }.getOrDefault(false)

    /**
     * Installs a bundled managed skill into the Droidspaces container's `$DSH_HOME/skills/<name>`,
     * preserving user-owned skills when `# dsh-go:managed` is absent.
     *
     * Declared `internal` because [ManagedSkillRequest] and [ManagedSkillOutcome] are `internal`.
     */
    internal fun installManagedSkill(
        config: Config,
        request: ManagedSkillRequest,
        current: () -> Boolean,
    ): ManagedSkillOutcome {
        if (!current()) return ManagedSkillOutcome(reason = "cancelled")
        val skillMd = request.files["SKILL.md"] ?: return ManagedSkillOutcome(reason = "invalid")
        val isManaged = FRONT_MATTER.find(skillMd)?.groupValues?.get(1)
            ?.lineSequence()?.any { it.trimStart().startsWith(MANAGED_SKILL_MARKER) } == true
        if (!isManaged) return ManagedSkillOutcome(reason = "invalid")

        return try {
            validateConfig(config)
            val dshHome = config.dshHomeDir
            val skillDir = "$dshHome/skills/${request.name}"
            val checkScript = """
                if [ ! -d ${shellQuote(dshHome)} ]; then echo "__NO_HOME__"; exit 0; fi
                if [ -f ${shellQuote("$skillDir/SKILL.md")} ]; then
                  if grep -Fq ${shellQuote(MANAGED_SKILL_MARKER)} ${shellQuote("$skillDir/SKILL.md")} 2>/dev/null; then
                    echo "__EXISTED_MANAGED__"
                  else
                    echo "__USER_OWNED__"
                  fi
                else
                  echo "__NEW__"
                fi
            """.trimIndent()
            val (chkCode, chkOut) = runHostCommand(
                buildDroidspacesCommand(config, listOf("/bin/sh", "-c", checkScript), asRoot = false),
                timeoutSec = 10L,
            )
            if (!current()) return ManagedSkillOutcome(reason = "cancelled")
            if (chkCode != 0) return ManagedSkillOutcome(reason = "io")
            when {
                chkOut.contains("__NO_HOME__") -> return ManagedSkillOutcome("noHome")
                chkOut.contains("__USER_OWNED__") -> return ManagedSkillOutcome("userOwned")
            }
            val existed = chkOut.contains("__EXISTED_MANAGED__")
            val unpackScript = """
                set -e
                mkdir -p ${shellQuote(skillDir)}
                tar -xf - -C ${shellQuote(skillDir)}
            """.trimIndent()
            val cmd = buildDroidspacesCommand(
                config = config,
                guestArgs = listOf("/bin/sh", "-c", unpackScript),
                asRoot = false,
                forwardStdin = true,
            )
            val (code, _) = streamTarToCommand(cmd, 15L) { tar ->
                val ordered = request.files.keys.filter { it != "SKILL.md" } + "SKILL.md"
                for (path in ordered) {
                    val data = request.files.getValue(path).toByteArray(StandardCharsets.UTF_8)
                    tar.addFileBytes(path, data, 0b110_100_100)
                }
            }
            if (code != 0) ManagedSkillOutcome(reason = "io")
            else ManagedSkillOutcome(if (existed) "updated" else "installed")
        } catch (_: Exception) {
            ManagedSkillOutcome(reason = "io")
        }
    }

    /**
     * Best-effort mirror of a newly saved phone skill directory from Android [rootfs] into the
     * container's `$DSH_HOME/skills/<name>`. Declared `internal` to stay aligned with skill internals.
     */
    internal fun syncPhoneSkill(config: Config, rootfs: File, skillName: String): Boolean {
        if (!SAFE_IDENTIFIER.matches(skillName)) return false
        val srcDir = File(rootfs, "root/.dsh/skills/$skillName")
        if (!srcDir.isDirectory) return false
        return runCatching {
            validateConfig(config)
            val targetDir = "${config.dshHomeDir}/skills/$skillName"
            val script = "mkdir -p ${shellQuote(targetDir)} && tar -xf - -C ${shellQuote(targetDir)}"
            val cmd = buildDroidspacesCommand(
                config = config,
                guestArgs = listOf("/bin/sh", "-c", script),
                asRoot = false,
                forwardStdin = true,
            )
            val (code, _) = streamTarToCommand(cmd, 15L) { tar ->
                tar.addTree(srcDir, ".")
            }
            code == 0
        }.getOrDefault(false)
    }

    private fun streamTarToCommand(
        cmd: List<String>,
        timeoutSec: Long,
        populate: (PosixTarWriter) -> Unit,
    ): Pair<Int, String> {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = startDrainThread(proc, out, "ds-tar-reader")
        try {
            BufferedOutputStream(proc.outputStream, 64 * 1024).use { bos ->
                val writer = PosixTarWriter(bos)
                populate(writer)
                writer.finish()
                bos.flush()
            }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(500)
                return -1 to "command timed out (${timeoutSec}s)"
            }
            reader.join(1000)
            return proc.exitValue() to out.toString()
        } catch (t: Throwable) {
            runCatching { proc.destroyForcibly() }
            reader.join(500)
            return -1 to (out.toString().ifBlank { t.message ?: t.javaClass.simpleName })
        } finally {
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
        }
    }

    private fun streamFileToCommand(
        cmd: List<String>,
        file: File,
        timeoutSec: Long,
    ): Pair<Int, String> {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = startDrainThread(proc, out, "ds-file-reader")
        try {
            proc.outputStream.use { os ->
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = fis.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                    }
                }
                os.flush()
            }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(500)
                return -1 to "command timed out (${timeoutSec}s)"
            }
            reader.join(1000)
            return proc.exitValue() to out.toString()
        } catch (t: Throwable) {
            runCatching { proc.destroyForcibly() }
            reader.join(500)
            return -1 to (out.toString().ifBlank { t.message ?: t.javaClass.simpleName })
        } finally {
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
        }
    }

    private fun streamBytesToCommand(
        cmd: List<String>,
        bytes: ByteArray,
        timeoutSec: Long,
    ): Pair<Int, String> {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = startDrainThread(proc, out, "ds-stdin-reader")
        try {
            proc.outputStream.use { os ->
                os.write(bytes)
                os.flush()
            }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(500)
                return -1 to "command timed out (${timeoutSec}s)"
            }
            reader.join(1000)
            return proc.exitValue() to out.toString()
        } catch (t: Throwable) {
            runCatching { proc.destroyForcibly() }
            reader.join(500)
            return -1 to (out.toString().ifBlank { t.message ?: t.javaClass.simpleName })
        } finally {
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
        }
    }

    private fun startDrainThread(proc: Process, out: StringBuilder, name: String): Thread =
        Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { r ->
                    val buf = CharArray(2048)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        if (out.length < 128 * 1024) out.append(buf, 0, n)
                    }
                }
            } catch (_: Exception) {
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun runHostCommand(cmd: List<String>, timeoutSec: Long): Pair<Int, String> {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            runCatching { proc.outputStream.close() }
            val out = StringBuilder()
            val reader = startDrainThread(proc, out, "ds-cmd-reader")
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(500)
                return -1 to "command timed out (${timeoutSec}s)"
            }
            reader.join(1000)
            proc.exitValue() to out.toString()
        } catch (t: Throwable) {
            runCatching { proc?.destroyForcibly() }
            -1 to (t.message ?: t.javaClass.simpleName)
        } finally {
            proc?.let { p ->
                runCatching { p.inputStream.close() }
                runCatching { p.errorStream.close() }
                runCatching { p.outputStream.close() }
            }
        }
    }

    /**
     * Minimal, spec-compliant POSIX USTAR + PAX (`x`) tar stream writer.
     *
     * Handles arbitrary-length UTF-8 paths and symlink targets (> 99 bytes via PAX extended
     * headers), regular files, directories, symlinks, and exact Unix modes, with zero external
     * dependencies.
     */
    internal class PosixTarWriter(private val out: OutputStream) {
        private val zeroBlock = ByteArray(512)
        private val copyBuf = ByteArray(64 * 1024)
        private var paxSeq = 0

        fun addDirectory(rawPath: String, mode: Int = 0b111_101_101) {
            val clean = normalizePath(rawPath).trimEnd('/')
            if (clean.isEmpty() || clean == ".") return
            writeHeader("$clean/", '5'.code.toByte(), 0L, mode, "")
        }

        fun addSymlink(rawPath: String, target: String) {
            val clean = normalizePath(rawPath).trimEnd('/')
            if (clean.isEmpty()) return
            writeHeader(clean, '2'.code.toByte(), 0L, 0b111_111_111, target)
        }

        fun addFileBytes(rawPath: String, data: ByteArray, mode: Int = 0b110_100_100) {
            val clean = normalizePath(rawPath).trimEnd('/')
            if (clean.isEmpty()) return
            writeHeader(clean, '0'.code.toByte(), data.size.toLong(), mode, "")
            out.write(data)
            padToBlock(data.size.toLong())
        }

        fun addFile(rawPath: String, file: File, mode: Int) {
            val clean = normalizePath(rawPath).trimEnd('/')
            if (clean.isEmpty()) return
            val size = file.length()
            writeHeader(clean, '0'.code.toByte(), size, mode, "")
            var written = 0L
            FileInputStream(file).use { fis ->
                while (written < size) {
                    val toRead = minOf(copyBuf.size.toLong(), size - written).toInt()
                    val n = fis.read(copyBuf, 0, toRead)
                    if (n <= 0) break
                    out.write(copyBuf, 0, n)
                    written += n
                }
            }
            if (written != size) {
                throw IOException("short read while packing $clean ($written != $size)")
            }
            padToBlock(size)
        }

        fun addTree(root: File, tarPrefix: String) {
            val prefix = normalizePath(tarPrefix).trimEnd('/')
            fun walk(current: File, relPath: String) {
                val p: Path = current.toPath()
                when {
                    Files.isSymbolicLink(p) -> {
                        val target = Files.readSymbolicLink(p).toString()
                        addSymlink(relPath, target)
                    }
                    Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) -> {
                        if (relPath.isNotEmpty() && relPath != ".") {
                            addDirectory(relPath, 0b111_101_101)
                        }
                        val children = current.listFiles()?.sortedBy { it.name } ?: return
                        for (child in children) {
                            val childRel = if (relPath.isEmpty() || relPath == ".") child.name else "$relPath/${child.name}"
                            walk(child, childRel)
                        }
                    }
                    Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) -> {
                        val mode = if (current.canExecute()) 0b111_101_101 else 0b110_100_100
                        addFile(relPath, current, mode)
                    }
                }
            }
            walk(root, prefix)
        }

        fun finish() {
            out.write(zeroBlock)
            out.write(zeroBlock)
        }

        private fun normalizePath(path: String): String =
            path.replace('\\', '/').trimStart('/').let { p ->
                if (p.startsWith("./")) p.removePrefix("./") else p
            }

        private fun writeHeader(path: String, typeFlag: Byte, size: Long, mode: Int, linkTarget: String) {
            val pathBytes = path.toByteArray(StandardCharsets.UTF_8)
            val linkBytes = linkTarget.toByteArray(StandardCharsets.UTF_8)
            val needPax = pathBytes.size > 99 || linkBytes.size > 99 ||
                pathBytes.any { (it.toInt() and 0x80) != 0 } ||
                linkBytes.any { (it.toInt() and 0x80) != 0 }

            if (needPax) {
                val pax = ByteArrayOutputStream()
                if (pathBytes.size > 99 || pathBytes.any { (it.toInt() and 0x80) != 0 }) {
                    writePaxRecord(pax, "path", path)
                }
                if (linkTarget.isNotEmpty() && (linkBytes.size > 99 || linkBytes.any { (it.toInt() and 0x80) != 0 })) {
                    writePaxRecord(pax, "linkpath", linkTarget)
                }
                val paxBytes = pax.toByteArray()
                val paxName = "PaxHeaders.0/e${++paxSeq}"
                writeUstarBlock(paxName, 'x'.code.toByte(), paxBytes.size.toLong(), 0b110_100_100, "")
                out.write(paxBytes)
                padToBlock(paxBytes.size.toLong())
            }

            val shortPath = truncateAscii(path, 99)
            val shortLink = truncateAscii(linkTarget, 99)
            writeUstarBlock(shortPath, typeFlag, size, mode, shortLink)
        }

        private fun writePaxRecord(dst: ByteArrayOutputStream, key: String, value: String) {
            val body = " $key=$value\n".toByteArray(StandardCharsets.UTF_8)
            var len = body.size + 1
            while (true) {
                val prefix = len.toString().toByteArray(StandardCharsets.US_ASCII)
                val total = prefix.size + body.size
                if (total == len) {
                    dst.write(prefix)
                    dst.write(body)
                    return
                }
                len = total
            }
        }

        private fun writeUstarBlock(name: String, typeFlag: Byte, size: Long, mode: Int, linkName: String) {
            val header = ByteArray(512)
            putAscii(header, 0, 100, name)
            putOctal(header, 100, 8, mode.toLong())
            putOctal(header, 108, 8, 0L) // uid
            putOctal(header, 116, 8, 0L) // gid
            putOctal(header, 124, 12, size)
            putOctal(header, 136, 12, 1767225600L) // fixed mtime (2026-01-01)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = typeFlag
            putAscii(header, 157, 100, linkName)
            putAscii(header, 257, 6, "ustar")
            header[263] = '0'.code.toByte()
            header[264] = '0'.code.toByte()
            putAscii(header, 265, 32, "root")
            putAscii(header, 297, 32, "root")
            var sum = 0L
            for (b in header) sum += (b.toInt() and 0xFF)
            val chk = String.format("%06o", sum)
            for (i in 0 until 6) header[148 + i] = chk[i].code.toByte()
            header[154] = 0
            header[155] = ' '.code.toByte()
            out.write(header)
        }

        private fun putAscii(buf: ByteArray, offset: Int, maxLen: Int, text: String) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            val n = minOf(bytes.size, maxLen)
            System.arraycopy(bytes, 0, buf, offset, n)
        }

        private fun putOctal(buf: ByteArray, offset: Int, width: Int, value: Long) {
            val digits = width - 1
            val s = value.toString(8).padStart(digits, '0')
            val start = maxOf(0, s.length - digits)
            for (i in 0 until digits) {
                buf[offset + i] = s[start + i].code.toByte()
            }
            buf[offset + digits] = 0
        }

        private fun truncateAscii(text: String, maxBytes: Int): String {
            val sb = StringBuilder()
            var count = 0
            for (ch in text) {
                val safe = if (ch.code in 0x20..0x7E) ch else '_'
                if (count + 1 > maxBytes) break
                sb.append(safe)
                count++
            }
            return sb.toString()
        }

        private fun padToBlock(size: Long) {
            val rem = (size % 512L).toInt()
            if (rem != 0) {
                out.write(zeroBlock, 0, 512 - rem)
            }
        }
    }
}
