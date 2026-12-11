package io.github.ccch1mneyyy.dsh_app.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Optional Droidspaces native Linux container backend (Root namespaces + cgroups).
 *
 * Reuses an existing running Droidspaces container (e.g. `ubuntu`) via
 * `su -c "<droidspaces> --name=<container> [--user=<user>] run -- ..."`, syncing only
 * DSH Go's patched engine stack (`/opt/node`, `/opt/dsh`, `/opt/dsh-go`, `/etc/dsh-app`,
 * `/usr/local/bin/dsh`) and per-launch overlays without modifying the user's container
 * binaries or configuration.
 */
object DroidspacesRuntime {
    const val MODE = "droidspaces"
    const val FAILED = "droidspacesFailed"
    const val UNSUPPORTED = "droidspacesUnsupported"
    const val UNAVAILABLE = "droidspacesUnavailable"
    const val TOOLS_UNAVAILABLE = "droidspacesToolsUnavailable"

    const val DEFAULT_BINARY_PATH = "/data/local/Droidspaces/bin/droidspaces"
    const val DEFAULT_CONTAINER_NAME = "ubuntu"
    const val DEFAULT_WORKDIR = "/root/workspace"
    const val ENGINE_VERSION_FILE = "/etc/dsh-app/.droidspaces-version"
    const val PID_FILE = "/tmp/dsh-web-ds.pid"
    const val PNPM_BIN_DIR = "/opt/dsh-go/bin"

    private const val AGENTS_MARKER = "<!-- dsh-app:managed"
    private val SAFE_IDENTIFIER = Regex("^[A-Za-z0-9._-]+$")
    private val SAFE_PATH = Regex("^/[A-Za-z0-9._/@+\\-\\s]+$")

    private val SU_CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/vendor/bin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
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
                return if (raw.startsWith("/") && !raw.startsWith("/data/user/") && !raw.startsWith("/data/data/")) {
                    raw
                } else {
                    DEFAULT_WORKDIR
                }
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
        val containerIp: String? = null,
        val netHost: Boolean = true,
        val guestUid: Int = 0,
        val engineInstalled: Boolean = false,
        val engineVersion: String? = null,
        val engineUpToDate: Boolean = false,
        val error: String? = null,
    ) {
        fun toMap(config: Config): Map<String, Any?> = mapOf(
            "suAvailable" to suAvailable,
            "binaryFound" to binaryFound,
            "containers" to containers.map { it.toMap() },
            "containerName" to config.effectiveContainerName,
            "containerRunning" to containerRunning,
            "containerIp" to containerIp,
            "netHost" to netHost,
            "guestUid" to guestUid,
            "engineInstalled" to engineInstalled,
            "engineVersion" to engineVersion,
            "engineUpToDate" to engineUpToDate,
            "error" to error,
        )
    }

    /** Values in [argv] may contain prepared guest credentials; never log unredacted. */
    data class Plan(
        val argv: List<String>,
        val environment: Map<String, String>,
        val connectHost: String,
        val marker: String,
    )

    class Unsupported(reason: String) : IllegalArgumentException("droidspaces: unsupported launch ($reason)")

    /**
     * Fast synchronous host tool check (never invokes `su`, so status reads never block
     * or trigger a Root permission dialog).
     */
    fun unavailable(): String? {
        if (!File("/system/bin/sh").exists()) return TOOLS_UNAVAILABLE
        val hasTar = File("/system/bin/tar").exists() || File("/system/bin/toybox").exists()
        if (!hasTar) return TOOLS_UNAVAILABLE
        return null
    }

    fun findSuBinary(): String {
        for (path in SU_CANDIDATES) {
            val f = File(path)
            if (f.exists() && f.canExecute()) return path
        }
        return "su"
    }

    internal fun hostTarCommand(): String =
        if (File("/system/bin/tar").exists()) "/system/bin/tar" else "/system/bin/toybox tar"

    fun runtimeMarker(config: Config): String = "droidspaces:${config.effectiveContainerName}"

    fun validateConfig(config: Config) {
        val name = config.effectiveContainerName
        if (!SAFE_IDENTIFIER.matches(name)) {
            throw IllegalArgumentException("无效的 Droidspaces 容器名称: $name")
        }
        val user = config.effectiveUser
        if (user.isNotEmpty() && !SAFE_IDENTIFIER.matches(user)) {
            throw IllegalArgumentException("无效的容器用户名: $user")
        }
        val bin = config.effectiveBinaryPath
        if (!SAFE_PATH.matches(bin)) {
            throw IllegalArgumentException("无效的 droidspaces 路径: $bin")
        }
        val workdir = config.effectiveWorkdir
        if (!SAFE_PATH.matches(workdir)) {
            throw IllegalArgumentException("无效的工作目录路径: $workdir")
        }
    }

    fun shellQuote(arg: String): String {
        if ('\u0000' in arg) throw Unsupported("nul")
        return "'" + arg.replace("'", "'\"'\"'") + "'"
    }

    /** Marker next to rootfs noting the last launch used Droidspaces (survives sudden kills). */
    fun markerFile(rootfs: File): File = File(rootfs.canonicalFile.parentFile, "droidspaces.active")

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
     * Builds the host `su -c ...` command to run [guestCommand] inside the configured container.
     * All Droidspaces flags (`--name`, `--user`, `--stdin`) are placed strictly before `run --`.
     */
    fun buildRunCommand(
        config: Config,
        guestCommand: String,
        forwardStdin: Boolean = false,
        asRoot: Boolean = false,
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
            add("/bin/sh")
            add("-c")
            add(shellQuote(guestCommand))
        }
        return listOf(suBinary, "-c", dsParts.joinToString(" "))
    }

    /**
     * Probes Root access, Droidspaces binary, running containers, network namespace mode,
     * and whether the bundled DSH Go runtime stack has been synced into the target container.
     */
    fun probe(
        config: Config,
        expectedVersion: String? = null,
        timeoutSec: Long = 10L,
    ): ProbeResult {
        try {
            validateConfig(config)
        } catch (e: IllegalArgumentException) {
            return ProbeResult(error = e.message)
        }

        val suBin = findSuBinary()
        val dsBin = config.effectiveBinaryPath
        val showCmd = listOf(
            suBin,
            "-c",
            "if [ ! -x ${shellQuote(dsBin)} ]; then echo __DS_NO_BIN__; exit 0; fi; " +
                "echo \"__HOST_NETNS__=\$(readlink /proc/1/ns/net 2>/dev/null || true)\"; " +
                "${shellQuote(dsBin)} show --json",
        )
        val (showCode, showOut) = runHostCommand(showCmd, timeoutSec)
        if (showCode != 0 && showOut.isBlank()) {
            return ProbeResult(
                suAvailable = false,
                error = "未获取到 Root 权限，请在 KernelSU / Magisk 中为 DSH Go 授予 Root 权限",
            )
        }
        if (showOut.contains("__DS_NO_BIN__")) {
            return ProbeResult(
                suAvailable = true,
                binaryFound = false,
                error = "未找到 Droidspaces 二进制文件：$dsBin",
            )
        }

        val hostNetNs = showOut.lineSequence()
            .firstOrNull { it.startsWith("__HOST_NETNS__=") }
            ?.removePrefix("__HOST_NETNS__=")
            ?.trim()
            .orEmpty()

        val containers = try {
            parseRunningContainersJson(showOut)
        } catch (e: Exception) {
            return ProbeResult(
                suAvailable = showCode == 0,
                binaryFound = showCode == 0,
                error = if (showCode != 0) {
                    "无法执行 su / droidspaces（exit $showCode）：${showOut.trim().take(180)}"
                } else {
                    "解析 Droidspaces 容器列表失败：${e.message}"
                },
            )
        }

        val targetName = config.effectiveContainerName
        val match = containers.firstOrNull { it.name == targetName }
        if (match == null) {
            return ProbeResult(
                suAvailable = true,
                binaryFound = true,
                containers = containers,
                containerRunning = false,
                error = if (containers.isEmpty()) {
                    "当前没有正在运行的 Droidspaces 容器，请先启动容器。"
                } else {
                    "容器「$targetName」未运行（运行中：${containers.joinToString(", ") { it.name }}）"
                },
            )
        }

        val uidCmd = if (config.effectiveUser.isEmpty() || config.effectiveUser == "root") {
            "echo \"GUEST_UID=0\""
        } else {
            "echo \"GUEST_UID=\$(id -u ${shellQuote(config.effectiveUser)} 2>/dev/null || echo 0)\""
        }
        val probeScript = """
            if [ -x /usr/local/bin/dsh ] && [ -x /opt/node/bin/node ] && [ -d /opt/dsh ]; then
              echo "DSH_OK=1"
            else
              echo "DSH_OK=0"
            fi
            if [ -f ${shellQuote(ENGINE_VERSION_FILE)} ]; then
              echo "DSH_VER=${'$'}(cat ${shellQuote(ENGINE_VERSION_FILE)} 2>/dev/null | head -n 1)"
            fi
            echo "GUEST_NETNS=${'$'}(readlink /proc/self/ns/net 2>/dev/null || true)"
            $uidCmd
        """.trimIndent()
        val probeCmd = buildRunCommand(
            config = config,
            guestCommand = probeScript,
            forwardStdin = false,
            asRoot = true,
            suBinary = suBin,
        )
        val (probeCode, probeOut) = runHostCommand(probeCmd, timeoutSec)
        if (probeCode != 0 && probeOut.isBlank()) {
            return ProbeResult(
                suAvailable = true,
                binaryFound = true,
                containers = containers,
                containerRunning = true,
                containerIp = match.ip.ifEmpty { null },
                error = "探测容器内 DSH 引擎失败（exit $probeCode）",
            )
        }

        var dshOk = false
        var version: String? = null
        var guestNetNs = ""
        var guestUid = 0
        for (line in probeOut.lineSequence()) {
            when {
                line.trim() == "DSH_OK=1" -> dshOk = true
                line.startsWith("DSH_VER=") -> {
                    version = line.removePrefix("DSH_VER=").trim().takeIf { it.isNotEmpty() }
                }
                line.startsWith("GUEST_NETNS=") -> {
                    guestNetNs = line.removePrefix("GUEST_NETNS=").trim()
                }
                line.startsWith("GUEST_UID=") -> {
                    guestUid = line.removePrefix("GUEST_UID=").trim().toIntOrNull() ?: 0
                }
            }
        }

        val netHost = when {
            hostNetNs.isNotEmpty() && guestNetNs.isNotEmpty() -> hostNetNs == guestNetNs
            else -> match.ip.isBlank() || match.ip == "127.0.0.1" || match.ip.equals("host", ignoreCase = true)
        }
        val upToDate = dshOk && (expectedVersion == null || version == expectedVersion)

        return ProbeResult(
            suAvailable = true,
            binaryFound = true,
            containers = containers,
            containerRunning = true,
            containerIp = match.ip.ifEmpty { null },
            netHost = netHost,
            guestUid = guestUid,
            engineInstalled = dshOk,
            engineVersion = version,
            engineUpToDate = upToDate,
            error = null,
        )
    }

    /**
     * Streams DSH Go's patched read-only runtime stack (`/opt/node`, `/opt/dsh`, `/opt/dsh-go`,
     * `/etc/dsh-app`, `/usr/local/bin/dsh`, plus isolated `pnpm`) from the app's unpacked
     * [localRootfs] into the target Droidspaces container in a single host->container tar pipe.
     *
     * Existing user binaries such as `/usr/local/bin/node`, `/usr/local/bin/npm`, and
     * `/usr/local/bin/pnpm` inside the container are never overwritten.
     */
    fun syncEngineToContainer(
        config: Config,
        localRootfs: File,
        expectedVersion: String,
        force: Boolean = false,
        timeoutSec: Long = 180L,
        onLog: ((String) -> Unit)? = null,
    ): Boolean {
        validateConfig(config)
        val rootPath = localRootfs.canonicalPath
        val required = listOf("opt/node/bin/node", "opt/dsh", "opt/dsh-go", "etc/dsh-app", "usr/local/bin/dsh")
        for (rel in required) {
            if (!File(localRootfs, rel).exists()) {
                throw IllegalStateException("本地运行时不完整（缺少 $rel），请先完成本机引擎安装")
            }
        }

        if (!force) {
            val check = probe(config, expectedVersion, timeoutSec = 10L)
            if (!check.containerRunning) {
                throw IllegalStateException(check.error ?: "目标 Droidspaces 容器未运行")
            }
            if (check.engineUpToDate) {
                onLog?.invoke("[dsh-app] droidspaces: container engine already up to date ($expectedVersion)")
                return false
            }
        }

        val suBin = findSuBinary()
        val tarCmd = hostTarCommand()
        val dsBin = shellQuote(config.effectiveBinaryPath)
        val dsName = shellQuote(config.effectiveContainerName)
        onLog?.invoke("[dsh-app] droidspaces: syncing DSH engine stack ($expectedVersion) into container '${config.effectiveContainerName}'...")

        val extractScript = """
            set -e
            rm -rf /opt/node /opt/dsh /opt/dsh-go /etc/dsh-app
            mkdir -p /opt /etc /usr/local/bin /opt/dsh-go/bin
            tar -xf - -C /
            chmod 755 /usr/local/bin/dsh /opt/node/bin/node 2>/dev/null || true
            printf '%s\n' ${shellQuote(expectedVersion)} > ${shellQuote(ENGINE_VERSION_FILE)}
        """.trimIndent()

        val corePipe = "$tarCmd -cf - -C ${shellQuote(rootPath)} opt/node opt/dsh opt/dsh-go etc/dsh-app usr/local/bin/dsh | " +
            "$dsBin --name=$dsName --stdin run -- /bin/sh -c ${shellQuote(extractScript)}"
        val (coreCode, coreOut) = runHostCommand(listOf(suBin, "-c", corePipe), timeoutSec)
        if (coreCode != 0) {
            throw IllegalStateException("向容器同步 DSH 引擎失败（exit $coreCode）：${coreOut.trim().take(240)}")
        }

        val pnpmDir = File(localRootfs, "usr/local/lib/node_modules/pnpm")
        if (pnpmDir.isDirectory) {
            val pnpmParent = pnpmDir.parentFile!!.canonicalPath
            val pnpmScript = """
                set -e
                rm -rf /opt/dsh-go/pnpm
                mkdir -p /opt/dsh-go/bin
                tar -xf - -C /opt/dsh-go
                ln -sf /opt/dsh-go/pnpm/bin/pnpm.mjs /opt/dsh-go/bin/pnpm
                ln -sf /opt/dsh-go/pnpm/bin/pnpx.mjs /opt/dsh-go/bin/pnpx
                ln -sf /opt/dsh-go/pnpm/bin/pnpm.mjs /opt/dsh-go/bin/pn
                ln -sf /opt/dsh-go/pnpm/bin/pnpx.mjs /opt/dsh-go/bin/pnx
                chmod 755 /opt/dsh-go/pnpm/bin/pnpm.mjs /opt/dsh-go/pnpm/bin/pnpx.mjs 2>/dev/null || true
            """.trimIndent()
            val pnpmPipe = "$tarCmd -cf - -C ${shellQuote(pnpmParent)} pnpm | " +
                "$dsBin --name=$dsName --stdin run -- /bin/sh -c ${shellQuote(pnpmScript)}"
            val (pnpmCode, pnpmOut) = runHostCommand(listOf(suBin, "-c", pnpmPipe), 60L)
            if (pnpmCode != 0) {
                onLog?.invoke("[dsh-app] droidspaces: pnpm sync warning (exit $pnpmCode): ${pnpmOut.trim().take(160)}")
            }
        }

        onLog?.invoke("[dsh-app] droidspaces: engine sync completed ($expectedVersion)")
        return true
    }

    /**
     * Syncs per-launch runtime overlays (`/opt/dsh-app`, `/var/lib/dsh-app/phone/bridge.json`),
     * managed `AGENTS.md`, and optional phone-storage shortcut into the target container in
     * one host->container tar pipe.
     */
    fun syncLaunchOverlays(
        config: Config,
        localRootfs: File,
        phoneMounted: Boolean,
        phoneStorage: Boolean,
        agentsMdContent: String?,
        timeoutSec: Long = 20L,
        onLog: ((String) -> Unit)? = null,
    ) {
        validateConfig(config)
        val rootPath = localRootfs.canonicalPath
        val entries = ArrayList<String>()
        if (File(localRootfs, "opt/dsh-app").exists()) entries += "opt/dsh-app"
        if (phoneMounted && File(localRootfs, "var/lib/dsh-app/phone/bridge.json").isFile) {
            entries += "var/lib/dsh-app/phone/bridge.json"
        }

        val guestHome = config.guestHomeDir
        val dshHome = config.dshHomeDir
        val workdir = config.effectiveWorkdir
        val user = config.effectiveUser
        val chownLine = if (user.isNotEmpty() && user != "root") {
            "chown -R ${shellQuote(user)} ${shellQuote(dshHome)} ${shellQuote(workdir)} /var/lib/dsh-app/phone 2>/dev/null || true"
        } else ""
        val bridgeLine = if (phoneMounted) {
            "chmod 600 /var/lib/dsh-app/phone/bridge.json 2>/dev/null || true"
        } else {
            "rm -f /var/lib/dsh-app/phone/bridge.json 2>/dev/null || true"
        }
        val storageLine = if (phoneStorage) {
            """
            if [ -d /storage/emulated/0 ]; then
              ln -sfn /storage/emulated/0 ${shellQuote("$guestHome/手机存储")} 2>/dev/null || true
            elif [ -d /sdcard ]; then
              ln -sfn /sdcard ${shellQuote("$guestHome/手机存储")} 2>/dev/null || true
            fi
            """.trimIndent()
        } else {
            "if [ -L ${shellQuote("$guestHome/手机存储")} ]; then rm -f ${shellQuote("$guestHome/手机存储")} 2>/dev/null || true; fi"
        }

        val postScript = buildString {
            appendLine("set -e")
            appendLine("mkdir -p /opt/dsh-app /var/lib/dsh-app/phone ${shellQuote(dshHome)} ${shellQuote(workdir)}")
            if (entries.isNotEmpty()) {
                appendLine("tar -xf - -C /")
            }
            appendLine(bridgeLine)
            appendLine(storageLine)
            if (chownLine.isNotEmpty()) appendLine(chownLine)
        }

        val suBin = findSuBinary()
        val dsBin = shellQuote(config.effectiveBinaryPath)
        val dsName = shellQuote(config.effectiveContainerName)
        val cmd = if (entries.isNotEmpty()) {
            val tarCmd = hostTarCommand()
            val entryArgs = entries.joinToString(" ") { shellQuote(it) }
            listOf(
                suBin,
                "-c",
                "$tarCmd -cf - -C ${shellQuote(rootPath)} $entryArgs | " +
                    "$dsBin --name=$dsName --stdin run -- /bin/sh -c ${shellQuote(postScript)}",
            )
        } else {
            buildRunCommand(config, postScript, forwardStdin = false, asRoot = true, suBinary = suBin)
        }

        val (code, out) = runHostCommand(cmd, timeoutSec)
        if (code != 0) {
            throw IllegalStateException("向容器同步运行配置失败（exit $code）：${out.trim().take(200)}")
        }

        if (!agentsMdContent.isNullOrEmpty()) {
            runCatching {
                writeManagedAgentsMd(config, agentsMdContent, timeoutSec = 10L)
            }.onFailure { e ->
                onLog?.invoke("[dsh-app] droidspaces: sync AGENTS.md skipped: ${e.message}")
            }
        }
    }

    /**
     * Writes `$DSH_HOME/AGENTS.md` inside the container only when missing or still carrying
     * the managed header marker, preserving user customizations.
     */
    fun writeManagedAgentsMd(config: Config, content: String, timeoutSec: Long = 10L) {
        validateConfig(config)
        val target = "${config.dshHomeDir}/AGENTS.md"
        val tmp = "$target.dsh-app.tmp"
        val user = config.effectiveUser
        val chown = if (user.isNotEmpty() && user != "root") {
            "chown ${shellQuote(user)} ${shellQuote(target)} 2>/dev/null || true"
        } else ""
        val script = """
            TARGET=${shellQuote(target)}
            TMP=${shellQuote(tmp)}
            mkdir -p ${shellQuote(config.dshHomeDir)}
            if [ -f "${'$'}TARGET" ]; then
              FIRST=${'$'}(head -n 1 "${'$'}TARGET" 2>/dev/null || true)
              case "${'$'}FIRST" in
                ${shellQuote(AGENTS_MARKER)}*) ;;
                *) cat >/dev/null; exit 0 ;;
              esac
            fi
            cat > "${'$'}TMP"
            chmod 644 "${'$'}TMP"
            mv -f "${'$'}TMP" "${'$'}TARGET"
            $chown
        """.trimIndent()
        val cmd = buildRunCommand(config, script, forwardStdin = true, asRoot = true)
        val (code, out) = runHostCommandWithStdin(cmd, content.toByteArray(Charsets.UTF_8), timeoutSec)
        if (code != 0) {
            throw IllegalStateException("AGENTS.md sync exit $code: ${out.trim().take(120)}")
        }
    }

    /**
     * Translates the prepared PRoot launch argv (`prootArgv`, placeholders already expanded)
     * into a Droidspaces container launch plan.
     */
    fun prepare(
        config: Config,
        prootArgv: List<String>,
        hostEnvironment: Map<String, String>,
        containerIp: String? = null,
        netHost: Boolean = true,
        suBinary: String = findSuBinary(),
    ): Plan {
        validateConfig(config)
        val envAt = prootArgv.indexOf("/usr/bin/env")
        if (envAt < 0 || prootArgv.getOrNull(envAt + 1) != "-i" || envAt + 2 >= prootArgv.size) {
            throw Unsupported("command")
        }

        val parsedEnv = LinkedHashMap<String, String>()
        var cmdStart = envAt + 2
        while (cmdStart < prootArgv.size) {
            val token = prootArgv[cmdStart]
            val eq = token.indexOf('=')
            if (eq > 0 && !token.startsWith("/")) {
                parsedEnv[token.substring(0, eq)] = token.substring(eq + 1)
                cmdStart++
            } else {
                break
            }
        }
        val tailCmd = prootArgv.drop(cmdStart)
        if (tailCmd.isEmpty()) throw Unsupported("command")

        val guestHome = config.guestHomeDir
        val effectiveUser = config.effectiveUser.ifEmpty { "root" }
        val marker = runtimeMarker(config)
        val connectHost = if (netHost || containerIp.isNullOrBlank()) "127.0.0.1" else containerIp.trim()

        val guestEnv = LinkedHashMap<String, String>()
        for ((k, v) in parsedEnv) {
            if (k.startsWith("PROOT_")) continue
            guestEnv[k] = v
        }
        guestEnv["HOME"] = guestHome
        guestEnv["USER"] = effectiveUser
        guestEnv["LOGNAME"] = effectiveUser
        guestEnv["DSH_HOME"] = config.dshHomeDir
        guestEnv["DSH_GO_RUNTIME_ROOT"] = marker
        guestEnv["TMPDIR"] = "/tmp"
        guestEnv["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:$PNPM_BIN_DIR:/opt/node/bin"
        val cleanedNodeOpts = stripProotDnsOption(guestEnv["NODE_OPTIONS"])
        if (cleanedNodeOpts.isNullOrBlank()) guestEnv.remove("NODE_OPTIONS")
        else guestEnv["NODE_OPTIONS"] = cleanedNodeOpts

        val rewrittenTail = tailCmd.map { arg ->
            var next = arg.replace("/tmp/dsh-web.pid", PID_FILE)
            if (connectHost != "127.0.0.1") {
                next = next.replace("--host 127.0.0.1", "--host $connectHost")
            }
            next
        }

        val envArgs = guestEnv.entries.joinToString(" ") { (k, v) -> "${shellQuote("$k=$v")}" }
        val tailStr = rewrittenTail.joinToString(" ") { shellQuote(it) }
        val workdir = config.effectiveWorkdir
        val innerCommand = "mkdir -p ${shellQuote(workdir)} ${shellQuote(config.dshHomeDir)} && " +
            "cd ${shellQuote(workdir)} && exec /usr/bin/env -i $envArgs $tailStr"

        val argv = buildRunCommand(
            config = config,
            guestCommand = innerCommand,
            forwardStdin = false,
            asRoot = false,
            suBinary = suBinary,
        )
        val cleanHostEnv = hostEnvironment.filterKeys { !it.startsWith("PROOT_") && it != "LD_LIBRARY_PATH" }
        return Plan(
            argv = argv,
            environment = cleanHostEnv,
            connectHost = connectHost,
            marker = marker,
        )
    }

    /**
     * Sends [signal] (`TERM` or `KILL`) inside the Droidspaces container only to processes whose
     * `/proc/<pid>/environ` explicitly carries `DSH_GO_RUNTIME_ROOT=droidspaces:<name>`.
     */
    fun signalOwned(
        config: Config,
        signal: String,
        timeoutSec: Long = 5L,
    ): Boolean {
        if (signal != "TERM" && signal != "KILL") return false
        return runCatching {
            validateConfig(config)
            val marker = "DSH_GO_RUNTIME_ROOT=${runtimeMarker(config)}"
            val script = """
                MARKER=${shellQuote(marker)}
                SIG=$signal
                matched() {
                  [ -r "/proc/${'$'}1/environ" ] || return 1
                  tr '\0' '\n' < "/proc/${'$'}1/environ" 2>/dev/null | grep -Fx "${'$'}MARKER" >/dev/null 2>&1
                }
                try_kill() {
                  [ -n "${'$'}1" ] || return 0
                  [ "${'$'}1" = "1" ] && return 0
                  [ "${'$'}1" = "$$" ] && return 0
                  if matched "${'$'}1"; then
                    kill "-${'$'}SIG" "${'$'}1" 2>/dev/null || true
                  fi
                }
                if [ -f ${shellQuote(PID_FILE)} ]; then
                  PID=${'$'}(cat ${shellQuote(PID_FILE)} 2>/dev/null | tr -cd '0-9')
                  try_kill "${'$'}PID"
                fi
                for d in /proc/[0-9]*; do
                  p="${'$'}{d#/proc/}"
                  try_kill "${'$'}p"
                done
                if [ "${'$'}SIG" = "KILL" ]; then
                  rm -f ${shellQuote(PID_FILE)} 2>/dev/null || true
                fi
            """.trimIndent()
            val cmd = buildRunCommand(config, script, forwardStdin = false, asRoot = true)
            val (code, _) = runHostCommand(cmd, timeoutSec)
            code == 0
        }.getOrDefault(false)
    }

    /** Writes a single file atomically inside the target Droidspaces container. */
    fun writeFileToContainer(
        config: Config,
        guestPath: String,
        bytes: ByteArray,
        chmodMode: String = "644",
        overwrite: Boolean = true,
        timeoutSec: Long = 10L,
    ) {
        validateConfig(config)
        val parentDir = File(guestPath).parent ?: config.guestHomeDir
        val tmpPath = "$guestPath.dsh-app.tmp"
        val user = config.effectiveUser
        val chown = if (user.isNotEmpty() && user != "root") {
            "chown ${shellQuote(user)} ${shellQuote(guestPath)} 2>/dev/null || true"
        } else ""
        val script = if (overwrite) {
            "set -e; mkdir -p ${shellQuote(parentDir)}; cat > ${shellQuote(tmpPath)}; chmod $chmodMode ${shellQuote(tmpPath)}; mv -f ${shellQuote(tmpPath)} ${shellQuote(guestPath)}; $chown"
        } else {
            "set -e; if [ -e ${shellQuote(guestPath)} ]; then cat >/dev/null; exit 42; fi; mkdir -p ${shellQuote(parentDir)}; cat > ${shellQuote(tmpPath)}; chmod $chmodMode ${shellQuote(tmpPath)}; mv -f ${shellQuote(tmpPath)} ${shellQuote(guestPath)}; $chown"
        }
        val cmd = buildRunCommand(config, script, forwardStdin = true, asRoot = true)
        val (code, out) = runHostCommandWithStdin(cmd, bytes, timeoutSec)
        if (code == 42 && !overwrite) throw FileAlreadyExistsInContainerException(guestPath)
        if (code != 0) throw IllegalStateException("容器写入失败 ($guestPath, exit $code): ${out.trim().take(160)}")
    }

    class FileAlreadyExistsInContainerException(path: String) : Exception("already exists: $path")

    /** Publishes diagnostics markdown inside `$DSH_HOME/dsh-app/` in the container. */
    fun syncDiagnostics(config: Config, manual: Boolean, markdown: String) {
        val name = if (manual) "diagnostics-manual.md" else "diagnostics.md"
        val guestPath = "${config.dshHomeDir}/dsh-app/$name"
        writeFileToContainer(config, guestPath, markdown.toByteArray(Charsets.UTF_8), chmodMode = "644", overwrite = true)
    }

    /**
     * Installs or updates a bundled managed skill (`dsh-go-ui`, `dsh-go-guide`, etc.) directly
     * into `$DSH_HOME/skills/<name>` inside the Droidspaces container, respecting the managed marker.
     */
    fun installManagedSkill(
        config: Config,
        request: ManagedSkillRequest,
    ): ManagedSkillOutcome {
        return try {
            validateConfig(config)
            val skillDir = "${config.dshHomeDir}/skills/${request.name}"
            val checkCmd = buildRunCommand(
                config = config,
                guestCommand = """
                    F=${shellQuote("$skillDir/SKILL.md")}
                    if [ ! -e "${'$'}F" ]; then echo "__STATE__=missing"; exit 0; fi
                    if grep -Fq '# dsh-go:managed' "${'$'}F" 2>/dev/null; then
                      echo "__STATE__=managed"
                    else
                      echo "__STATE__=user"
                    fi
                """.trimIndent(),
                asRoot = true,
            )
            val (checkCode, checkOut) = runHostCommand(checkCmd, 10L)
            if (checkCode != 0) return ManagedSkillOutcome(reason = "io")
            val state = checkOut.lineSequence()
                .firstOrNull { it.startsWith("__STATE__=") }
                ?.removePrefix("__STATE__=")
                ?.trim()
            if (state == "user") return ManagedSkillOutcome(result = "kept")

            val ordered = request.files.entries.sortedBy { if (it.key == "SKILL.md") 1 else 0 }
            for ((rel, text) in ordered) {
                writeFileToContainer(
                    config = config,
                    guestPath = "$skillDir/$rel",
                    bytes = text.toByteArray(Charsets.UTF_8),
                    chmodMode = "644",
                    overwrite = true,
                )
            }
            ManagedSkillOutcome(result = if (state == "missing") "installed" else "updated")
        } catch (_: Exception) {
            ManagedSkillOutcome(reason = "io")
        }
    }

    /** Installs a user phone skill draft into `$DSH_HOME/skills/<name>/SKILL.md` without overwriting. */
    fun installPhoneSkill(
        config: Config,
        skillName: String,
        markdown: String,
    ): PhoneSkillInstallResult {
        return try {
            validateConfig(config)
            val guestPath = "${config.dshHomeDir}/skills/$skillName/SKILL.md"
            writeFileToContainer(
                config = config,
                guestPath = guestPath,
                bytes = markdown.toByteArray(Charsets.UTF_8),
                chmodMode = "644",
                overwrite = false,
            )
            PhoneSkillInstallResult.Saved(skillName)
        } catch (_: FileAlreadyExistsInContainerException) {
            PhoneSkillInstallResult.Refused.CONFLICT
        } catch (_: Exception) {
            PhoneSkillInstallResult.Refused.IO
        }
    }

    internal fun stripProotDnsOption(nodeOptions: String?): String? {
        if (nodeOptions.isNullOrBlank()) return nodeOptions
        val kept = nodeOptions.trim().split(Regex("\\s+")).filter { token ->
            token.isNotEmpty() && !(token.startsWith("--import=") && token.endsWith("proot-dns.mjs"))
        }
        return if (kept.isEmpty()) null else kept.joinToString(" ")
    }

    private fun runHostCommand(cmd: List<String>, timeoutSec: Long): Pair<Int, String> =
        runHostCommandWithStdin(cmd, null, timeoutSec)

    private fun runHostCommandWithStdin(
        cmd: List<String>,
        stdinBytes: ByteArray?,
        timeoutSec: Long,
    ): Pair<Int, String> {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            if (stdinBytes != null) {
                proc.outputStream.use { out ->
                    out.write(stdinBytes)
                    out.flush()
                }
            } else {
                runCatching { proc.outputStream.close() }
            }
            val out = StringBuilder()
            val reader = Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { r ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            if (out.length < 128 * 1024) out.append(buf, 0, n)
                        }
                    }
                } catch (_: Exception) {}
            }, "ds-cmd-reader").apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                reader.join(500)
                return -1 to "命令超时（${timeoutSec}s）"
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
}
