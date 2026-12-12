package io.github.ccch1mneyyy.dsh_app.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** An optional host-network backend in an existing Droidspaces guest. No mounts or global guest installs. */
object DroidspacesRuntime {
    const val MODE = "droidspaces"
    const val FAILED = "droidspacesFailed"
    const val UNSUPPORTED = "droidspacesUnsupported"
    const val UNAVAILABLE = "droidspacesUnavailable"
    const val TOOLS_UNAVAILABLE = "droidspacesToolsUnavailable"
    const val DEFAULT_BINARY_PATH = "/data/local/Droidspaces/bin/droidspaces"
    const val DEFAULT_CONTAINER_NAME = "ubuntu"
    const val DEFAULT_WORKDIR = "/root/workspace"

    private val identifier = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,62}")
    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val uuid = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
    private val suCandidates = listOf("/system/bin/su", "/system/xbin/su", "/vendor/bin/su", "/sbin/su",
        "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su")

    data class Config(
        val containerName: String = DEFAULT_CONTAINER_NAME,
        val user: String = "",
        val binaryPath: String = DEFAULT_BINARY_PATH,
        val workdir: String = DEFAULT_WORKDIR,
        val appId: String = "io.github.ccch1mneyyy.dsh_app",
    ) {
        val effectiveContainerName get() = containerName.trim().ifEmpty { DEFAULT_CONTAINER_NAME }
        val effectiveUser get() = user.trim()
        val effectiveBinaryPath get() = binaryPath.trim().ifEmpty { DEFAULT_BINARY_PATH }
        val effectiveWorkdir get() = workdir.trim().ifEmpty { DEFAULT_WORKDIR }
        fun toMap(): Map<String, Any?> = mapOf("containerName" to effectiveContainerName, "user" to effectiveUser,
            "binaryPath" to effectiveBinaryPath, "workdir" to effectiveWorkdir)
    }

    data class ContainerInfo(val name: String, val os: String, val ip: String, val pid: Int, val uptime: String, val ramUsedKb: Long) {
        fun toMap(): Map<String, Any?> = mapOf("name" to name, "os" to os, "ip" to ip, "pid" to pid,
            "uptime" to uptime, "ramUsedKb" to ramUsedKb)
    }

    data class ProbeResult(
        val suAvailable: Boolean = false, val binaryFound: Boolean = false, val containers: List<ContainerInfo> = emptyList(),
        val containerRunning: Boolean = false, val containerIp: String? = null, val netHost: Boolean = false,
        val guestUid: Int? = null, val engineInstalled: Boolean = false, val engineVersion: String? = null,
        val engineUpToDate: Boolean = false, val error: String? = null,
    ) {
        fun toMap(config: Config): Map<String, Any?> = mapOf(
            "suAvailable" to suAvailable, "binaryFound" to binaryFound, "containers" to containers.map { it.toMap() },
            "containerName" to config.effectiveContainerName, "containerRunning" to containerRunning,
            "containerIp" to containerIp, "netHost" to netHost, "guestUid" to guestUid,
            "engineInstalled" to engineInstalled, "engineVersion" to engineVersion, "engineUpToDate" to engineUpToDate, "error" to error,
        )
    }

    /** No guest secrets in the cross-process command line or data-class toString(). */
    class Plan(val argv: List<String>, val environment: Map<String, String>, val connectHost: String, val marker: String,
               internal val launchInput: ByteArray)
    class Unsupported(reason: String) : IllegalArgumentException("droidspaces: unsupported launch ($reason)")

    internal class Failure(stage: String, detail: String) : IllegalStateException("Droidspaces $stage: $detail")

    /** Keep a useful failure reason without echoing guest output, launch env or credential paths. */
    internal fun commandFailure(stage: String, code: Int, output: String): Failure {
        val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val knownReasons = mapOf(
            "host network required" to "host network required",
            "guest UID namespace mismatch" to "guest UID namespace mismatch",
            "guest UID mismatch" to "guest UID mismatch",
            "untrusted home ancestry" to "untrusted container home ancestry",
            "guest does not own its home" to "container home is not owned by the selected user",
            "unsupported passwd home" to "unsupported container home path",
            "unowned private directory" to "Droidspaces private directory has unexpected ownership or permissions",
            "unowned regular file" to "Droidspaces deployment marker has unexpected ownership",
            "deployment owner mismatch" to "Droidspaces deployment belongs to a different app/container/user",
            "unowned current pointer" to "Droidspaces engine pointer has unexpected ownership",
            "unowned engine" to "Droidspaces engine release ownership could not be verified",
            "unowned launch" to "Droidspaces launch record ownership could not be verified",
            "invalid deployment marker" to "Droidspaces deployment marker is invalid",
            "invalid engine pointer" to "Droidspaces engine pointer is invalid",
            "incomplete transfer" to "engine archive transfer ended early",
            "transfer digest mismatch" to "engine archive transfer checksum mismatch",
            "deployment deadline expired" to "engine deployment exceeded its time limit",
            "invalid transfer frame" to "engine archive transfer frame is invalid",
            "unsupported archive link" to "engine archive contains an unsupported link",
            "invalid archive member" to "engine archive contains an invalid or duplicate path",
            "unexpected archive member" to "engine archive contains an unexpected path",
            "incomplete archive" to "engine archive is missing required files",
            "invalid hard link" to "engine archive contains an invalid hard link",
            "archive link outside deployment" to "engine archive link points outside the deployment",
            "missing overlay target" to "packaged engine references a missing file",
            "unsupported packaged launcher" to "packaged DSH launcher does not match this runtime",
            "runtime manifest version mismatch" to "bundled runtime version does not match the requested deployment",
            "missing packaged bridge" to "bundled DSH bridge is missing",
            "command timeout" to "Droidspaces command timed out",
            "pipe timeout" to "engine archive pipe timed out",
            "pipe failed" to "engine archive pipe failed",
            "Droidspaces executable not found or not executable" to "Droidspaces executable not found or not executable",
        )
        val hostTar = lines.asReversed().firstNotNullOfOrNull { line ->
            line.removePrefix("dsh-host-tar-exit:").takeIf { line.startsWith("dsh-host-tar-exit:") && it.toIntOrNull() != null }
        }?.let { "local engine archive creation failed (tar exit $it)" }
        val reason = hostTar ?: lines.firstNotNullOfOrNull(knownReasons::get)
            ?: lines.asReversed().firstNotNullOfOrNull { line ->
                val errno = ERRNO.find(line)?.groupValues?.get(1)?.toIntOrNull()
                val type = TRACEBACK_TYPE.find(line)?.groupValues?.get(1)?.substringAfterLast('.')
                when {
                    errno == 2 -> "required file or directory is missing"
                    errno == 5 -> "container filesystem I/O error"
                    errno == 13 -> "container filesystem permission denied (PermissionError)"
                    errno == 17 -> "deployment target already exists (FileExistsError)"
                    errno == 20 || errno == 21 -> "container path has the wrong file type"
                    errno == 28 -> "container storage is full (ENOSPC)"
                    errno == 30 -> "container filesystem is read-only (EROFS)"
                    errno == 38 -> "container kernel does not support a required file operation (ENOSYS)"
                    errno == 1 -> "container kernel denied a required file operation (EPERM)"
                    errno == 22 -> "container kernel rejected a required file operation (EINVAL)"
                    errno != null -> "container file operation failed (errno $errno)"
                    type == "FileNotFoundError" -> "required file or directory is missing"
                    type == "PermissionError" -> "container filesystem permission denied (PermissionError)"
                    type == "FileExistsError" -> "deployment target already exists (FileExistsError)"
                    type == "NotADirectoryError" || type == "IsADirectoryError" -> "container path has the wrong file type"
                    type == "CalledProcessError" -> "a deployment step exited unsuccessfully (CalledProcessError)"
                    type == "TimeoutExpired" -> "a deployment step timed out (TimeoutExpired)"
                    type == "ReadError" || type == "StreamError" || type == "ExtractError" || type == "CompressionError" ->
                        "engine archive could not be unpacked"
                    type == "JSONDecodeError" -> "packaged engine metadata is not valid JSON"
                    type == "UnicodeDecodeError" -> "packaged engine file is not valid UTF-8"
                    type == "KeyError" -> "packaged engine metadata is missing a required field"
                    else -> null
                }
            }
        val exceptionType = lines.asReversed().firstNotNullOfOrNull { line ->
            TRACEBACK_TYPE.find(line)?.groupValues?.get(1)?.substringAfterLast('.')
                ?.takeIf { it.endsWith("Error") || it.endsWith("Exception") }
        }
        val detail = when (code) {
            125 -> "host namespace lookup failed"
            126 -> "Droidspaces command could not execute"
            127 -> reason ?: "Droidspaces executable or guest python3 not found"
            else -> reason ?: exceptionType?.let { "guest deployment failed ($it)" } ?: "guest deployment failed without a diagnostic"
        }
        val phase = lines.asReversed().firstNotNullOfOrNull { line ->
            line.removePrefix(DEPLOY_STAGE).takeIf { line.startsWith(DEPLOY_STAGE) && it in DEPLOY_STAGES }
        }
        val where = phase?.let { " while $it" } ?: ""
        return Failure(stage, "$detail$where (exit $code)")
    }

    // Python prints `package.ExceptionType:`; the module prefix must not defeat the match.
    private val TRACEBACK_TYPE = Regex("^([A-Za-z_][A-Za-z0-9_.]*):")
    private val ERRNO = Regex("\\[Errno (\\d+)]")
    private const val DEPLOY_STAGE = "dsh-deploy-stage:"
    private val DEPLOY_STAGES = setOf("scope", "transfer", "verify", "smoke", "publish")
    private val GUEST_DIAGNOSTIC_TYPES = setOf("FileNotFoundError", "PermissionError", "FileExistsError", "NotADirectoryError",
        "IsADirectoryError", "CalledProcessError", "TimeoutExpired", "ReadError", "StreamError", "ExtractError",
        "CompressionError", "JSONDecodeError", "UnicodeDecodeError", "KeyError", "OSError")

    /** A guest line safe to show: fixed stage markers and known exception types only, never payload text. */
    internal fun safeGuestDiagnostic(line: String): String? {
        val text = line.trim()
        if (text.startsWith(DEPLOY_STAGE)) return text.take(DEPLOY_STAGE.length + 24).takeIf { it.substringAfter(DEPLOY_STAGE) in DEPLOY_STAGES }
        val type = TRACEBACK_TYPE.find(text)?.groupValues?.get(1)?.substringAfterLast('.') ?: return null
        return if (type in GUEST_DIAGNOSTIC_TYPES) "dsh-guest-error: $type" else null
    }

    internal fun failureMessage(stage: String, error: Throwable): String =
        if (error is Failure) requireNotNull(error.message) else "Droidspaces $stage: ${error.javaClass.simpleName}"

    fun validateConfig(config: Config) {
        require(identifier.matches(config.effectiveContainerName)) { "无效的 Droidspaces 容器名称" }
        require(config.effectiveUser.isEmpty() || identifier.matches(config.effectiveUser)) { "无效的容器用户名" }
        require(config.appId.length <= 150 && packageName.matches(config.appId)) { "无效的应用标识" }
        val bin = config.effectiveBinaryPath
        require(bin.startsWith('/') && bin.endsWith("/droidspaces") && bin.split('/').drop(1).all { it.isNotEmpty() && it != "." && it != ".." && it.none(Char::isISOControl) }) { "无效的 Droidspaces 程序路径" }
        val wd = config.effectiveWorkdir
        require(wd.startsWith('/') && wd.none(Char::isISOControl) && wd.split('/').none { it == ".." } &&
            !wd.startsWith("/data/user/") && !wd.startsWith("/data/data/")) { "无效的容器工作目录" }
    }

    private fun checkRun(runId: String) = require(uuid.matches(runId)) { "invalid Droidspaces run ID" }
    fun runtimeMarker(config: Config, runId: String): String {
        validateConfig(config)
        checkRun(runId)
        return "droidspaces:${config.appId}:${config.effectiveContainerName}:$runId"
    }
    fun markerFile(rootfs: File): File = File(rootfs.canonicalFile.parentFile, "droidspaces.active")
    fun unavailable(): String? = if (File("/system/bin/sh").exists() &&
        (File("/system/bin/tar").exists() || File("/system/bin/toybox").exists())) null else TOOLS_UNAVAILABLE
    fun findSuBinary(): String = suCandidates.firstOrNull { File(it).canExecute() } ?: "su"

    internal fun shellQuote(arg: String): String {
        if ('\u0000' in arg) throw Unsupported("nul")
        return "'" + arg.replace("'", "'\"'\"'") + "'"
    }

    internal fun hostNamespace(kind: String): String = runCatching { Files.readSymbolicLink(File("/proc/self/ns/$kind").toPath()).toString() }
        .getOrNull()?.takeIf { Regex("$kind:\\[[0-9]+]").matches(it) } ?: throw Unsupported("未能核实 Android $kind 命名空间")

    // The CLI path is explicitly configured by the user and run through their su grant, as in AGY.
    // Do not reject valid installations based on ancestor ownership or symbolic links.
    internal fun executableCheck(binaryPath: String): String = """
        b=${shellQuote(binaryPath)}
        if [ ! -f "${'$'}b" ] || [ ! -x "${'$'}b" ]; then
            echo 'Droidspaces executable not found or not executable' >&2
            exit 127
        fi
    """.trimIndent()

    private fun host(config: Config, flags: List<String>, suBinary: String = findSuBinary(),
                     guestArgs: List<String>? = null): List<String> {
        validateConfig(config)
        // Android may deny an ordinary app access to /proc/self/ns even when su is granted.
        // Capture the host namespaces in the same privileged host shell that enters the guest.
        val namespaces = if (guestArgs == null) "" else """
            ds_net=${'$'}(/system/bin/readlink /proc/self/ns/net) || exit 125
            ds_user=${'$'}(/system/bin/readlink /proc/self/ns/user) || exit 125
            [ -n "${'$'}ds_net" ] && [ -n "${'$'}ds_user" ] || exit 125
        """.trimIndent()
        val suffix = if (guestArgs == null) "" else
            " \"${'$'}ds_net\" \"${'$'}ds_user\" " + guestArgs.joinToString(" ", transform = ::shellQuote)
        val checked = """
            ${executableCheck(config.effectiveBinaryPath)}
            $namespaces
            exec "${'$'}b" ${flags.joinToString(" ", transform = ::shellQuote)}$suffix
        """.trimIndent()
        return listOf(suBinary, "-c", checked)
    }

    private fun guest(config: Config, body: String, args: List<String> = emptyList(), stdin: Boolean = false,
                      suBinary: String = findSuBinary()): List<String> = host(config, buildList {
        add("--name=${config.effectiveContainerName}")
        if (config.effectiveUser.isNotEmpty()) add("--user=${config.effectiveUser}")
        if (stdin) add("--stdin")
        addAll(listOf("run", "--", "/usr/bin/python3", "-I", "-c", DroidspacesGuest.scope + "\n" + body,
            config.appId, config.effectiveContainerName, config.effectiveUser.ifEmpty { "root" }))
    }, suBinary, guestArgs = args)

    fun parseRunningContainersJson(rawJson: String): List<ContainerInfo> {
        val start = rawJson.indexOf('{')
        if (start < 0) return emptyList()
        val running = JSONObject(rawJson.substring(start)).getJSONArray("running")
        return (0 until running.length()).mapNotNull { i ->
            val item = running.optJSONObject(i) ?: return@mapNotNull null
            val name = item.optString("name").trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
            ContainerInfo(name, item.optString("os"), item.optString("ip"), item.optInt("pid"),
                item.optString("uptime"), item.optLong("ram_used_kb"))
        }
    }

    fun probe(config: Config, expectedVersion: String? = null, timeoutSec: Long = 10L): ProbeResult {
        try { validateConfig(config) } catch (e: IllegalArgumentException) { return ProbeResult(error = e.message) }
        val (code, text) = DroidspacesCommand.run(host(config, listOf("show", "--json")), timeoutSec)
        if (code != 0) return ProbeResult(suAvailable = code == 126 || code == 127,
            error = commandFailure("container-list", code, text).message)
        val containers = try { parseRunningContainersJson(text) } catch (_: Exception) {
            return ProbeResult(suAvailable = true, binaryFound = true, error = "Droidspaces 容器列表格式错误")
        }
        val info = containers.firstOrNull { it.name == config.effectiveContainerName }
        val found = ProbeResult(suAvailable = true, binaryFound = true, containers = containers,
            containerRunning = info != null, containerIp = info?.ip?.ifEmpty { null })
        if (info == null) return found.copy(error = "所选 Droidspaces 容器未运行")
        val cmd = try { guest(config, DroidspacesGuest.probe) } catch (e: Unsupported) { return found.copy(error = e.message) }
        val (probeCode, out) = DroidspacesCommand.run(cmd, timeoutSec)
        if (probeCode != 0) return found.copy(error = commandFailure("guest-probe", probeCode, out).message)
        return try {
            val result = JSONObject(out.lineSequence().last { it.startsWith('{') })
            val uid = (result.opt("uid") as? Int)?.takeIf { it >= 0 } ?: return found.copy(error = "来宾 UID 未核实")
            val version = if (result.isNull("version")) null else result.getString("version")
            found.copy(netHost = true, guestUid = uid, engineInstalled = version != null, engineVersion = version,
                engineUpToDate = version != null && (expectedVersion == null || version == expectedVersion))
        } catch (_: Exception) { found.copy(error = "来宾 UID 或引擎状态未核实") }
    }

    internal val engineEntries = listOf("opt/node", "opt/dsh", "opt/dsh-go/boot-cache.mjs", "opt/dsh-go/dsh-go-bridge",
        "etc/dsh-app/runtime.json", "etc/dsh-app/dsh-web.patch.yml", "usr/local/bin/dsh", "usr/local/lib/node_modules/pnpm")
    private val phone = "opt/dsh-app/phone"
    private val auth = "opt/dsh-app/auth"
    internal fun overlayEntries(phoneMounted: Boolean, searchOverlay: Boolean, authOverlay: Boolean,
                                speechOverlay: Boolean, siwc: Boolean): List<String> = buildList {
        require(!siwc || authOverlay)
        if (phoneMounted) addAll(listOf("$phone/relay.cjs", "$phone/skills.mjs", "$phone/diagnostics-policy.mjs",
            "$phone/phone.patch.yml", "var/lib/dsh-app/phone/bridge.json"))
        if (searchOverlay) add("opt/dsh-app/search.patch.yml")
        if (authOverlay) addAll(listOf("$auth/auth.patch.yml", "$auth/index.mjs", "$auth/bridge.mjs"))
        if (siwc) addAll(listOf("$auth/siwc/oauth.mjs", "$auth/siwc/store.mjs", "$auth/siwc/provider.mjs"))
        if (speechOverlay) add("opt/dsh-app/speech.patch.yml")
    }

    private fun transfer(config: Config, root: File, entries: List<String>, body: String, args: List<String>, timeout: Long) {
        val rootPath = root.canonicalFile.toPath()
        for (rel in entries) {
            val p = rootPath.resolve(rel)
            check(p.toFile().canonicalFile.toPath() == p && (Files.isDirectory(p, NOFOLLOW_LINKS) || Files.isRegularFile(p, NOFOLLOW_LINKS))) {
                "本机引擎打包文件缺失或为链接：$rel"
            }
        }
        val tar = if (entries.isEmpty()) null else {
            val exe = if (File("/system/bin/tar").canExecute()) listOf("/system/bin/tar") else listOf("/system/bin/toybox", "tar")
            exe + listOf("-cf", "-", "-C", rootPath.toString()) + entries
        }
        val deadline = (System.currentTimeMillis() / 1000.0 + timeout).toString()
        val (code, output) = DroidspacesCommand.run(guest(config, DroidspacesGuest.archive + "\n" + body, args + deadline, stdin = tar != null), timeout, tar = tar)
        if (code != 0) throw commandFailure(if (body == DroidspacesGuest.engine) "engine-deploy" else "launch-overlays", code, output)
    }

    fun syncEngineToContainer(config: Config, localRootfs: File, expectedVersion: String, force: Boolean = false,
                              timeoutSec: Long = 180L, onLog: ((String) -> Unit)? = null): Boolean {
        val state = probe(config, expectedVersion)
        if (state.error != null || !state.netHost || state.guestUid == null)
            throw Failure("probe", state.error ?: "guest account and host networking were not verified")
        if (!force && state.engineUpToDate) return false
        transfer(config, localRootfs, engineEntries, DroidspacesGuest.engine, listOf(expectedVersion, JSONArray(engineEntries).toString()), timeoutSec)
        onLog?.invoke("[dsh-app] droidspaces: private engine activated")
        return true
    }

    fun syncLaunchOverlays(config: Config, localRootfs: File, phoneMounted: Boolean, phoneStorage: Boolean,
                           agentsMdContent: String?, runId: String, searchOverlay: Boolean, authOverlay: Boolean,
                           speechOverlay: Boolean, siwc: Boolean, expectedUid: Int, timeoutSec: Long = 30L, onLog: ((String) -> Unit)? = null) {
        checkRun(runId)
        val entries = overlayEntries(phoneMounted, searchOverlay, authOverlay, speechOverlay, siwc)
        require(expectedUid >= 0)
        transfer(config, localRootfs, entries, DroidspacesGuest.overlay,
            listOf(runId, JSONArray(entries).toString(), phoneStorage.toString(), expectedUid.toString()), timeoutSec)
        if (!agentsMdContent.isNullOrEmpty()) writeData(config, "agents", emptyList(), agentsMdContent.toByteArray())
        onLog?.invoke("[dsh-app] droidspaces: launch overlays ready")
    }

    /** Accept exactly the normal rtbuild launch grammar. Nothing from the manifest is evaluated by a guest shell. */
    @Suppress("UNUSED_PARAMETER")
    fun prepare(config: Config, prootArgv: List<String>, hostEnvironment: Map<String, String>, containerIp: String? = null,
                netHost: Boolean = false, suBinary: String = findSuBinary(), runId: String): Plan {
        val marker = runtimeMarker(config, runId)
        if (!netHost) throw Unsupported("host network required")
        val i = prootArgv.indexOf("/usr/bin/env")
        if (i < 0 || prootArgv.getOrNull(i + 1) != "-i") throw Unsupported("env")
        val env = linkedMapOf<String, String>()
        var at = i + 2
        while (at < prootArgv.size && prootArgv[at] != "/bin/sh") {
            val arg = prootArgv[at++]
            val key = arg.substringBefore('=')
            if ('=' !in arg || !Regex("[A-Za-z_][A-Za-z0-9_]*").matches(key)) throw Unsupported("env")
            if (!key.startsWith("PROOT_") && key != "LD_LIBRARY_PATH") env[key] = arg.substringAfter('=')
        }
        if (prootArgv.size != at + 3 || prootArgv[at] != "/bin/sh" || prootArgv[at + 1] != "-c") throw Unsupported("command")
        val words = prootArgv.last().split(' ')
        val head = listOf("echo", "\$\$", ">", "/tmp/dsh-web.pid;", "exec", "/usr/local/bin/dsh", "web", "--patch", "/etc/dsh-app/dsh-web.patch.yml")
        if (words.take(head.size) != head) throw Unsupported("packaged launcher")
        val known = overlayEntries(true, true, true, true, true).filter { it.endsWith(".yml") }.map { "/$it" }
        val patches = mutableListOf<String>()
        var j = head.size
        while (words.getOrNull(j) == "--patch") {
            val path = words.getOrNull(j + 1) ?: throw Unsupported("patch")
            if (path !in known || path in patches) throw Unsupported("patch")
            patches += path
            j += 2
        }
        val port = words.getOrNull(j + 3)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw Unsupported("port")
        if (words.drop(j) != listOf("--host", "127.0.0.1", "--port", port.toString(), "--no-open")) throw Unsupported("listen")
        val options = stripProotDnsOption(env["NODE_OPTIONS"])
        if (options.isNullOrBlank()) env.remove("NODE_OPTIONS") else env["NODE_OPTIONS"] = options
        val input = JSONObject(env as Map<*, *>).toString().toByteArray(Charsets.UTF_8)
        if (input.size > 128 * 1024) throw Unsupported("environment size")
        val argv = guest(config, DroidspacesGuest.launch, listOf(runId, config.effectiveWorkdir, port.toString(),
            JSONArray(patches).toString()), stdin = true, suBinary = suBinary)
        val hostEnv = hostEnvironment.filterKeys { it in setOf("ANDROID_ROOT", "ANDROID_DATA", "HOME", "TMPDIR") } + ("PATH" to "/system/bin:/system/xbin")
        return Plan(argv, hostEnv, "127.0.0.1", marker, input)
    }

    fun signalOwned(config: Config, signal: String, runId: String, timeoutSec: Long = 5L): Boolean {
        if (signal !in setOf("TERM", "KILL")) return false
        return runCatching {
            checkRun(runId)
            DroidspacesCommand.run(guest(config, DroidspacesGuest.signalOwned, listOf(runId, signal)), timeoutSec).first == 0
        }.getOrDefault(false)
    }

    private fun writeData(config: Config, op: String, params: List<String>, bytes: ByteArray): String {
        val (code, text) = DroidspacesCommand.run(guest(config, DroidspacesGuest.writeData, listOf(op) + params, stdin = true), 15L, bytes)
        if (code == 42 && op == "phone-skill") throw java.nio.file.FileAlreadyExistsException("skill")
        check(code == 0) { "Droidspaces 私有文件写入失败（exit $code）" }
        return text.trim().lineSequence().last()
    }

    fun updatePhoneConfig(config: Config, runId: String, bytes: ByteArray) {
        checkRun(runId)
        writeData(config, "phone-config", listOf(runId), bytes)
    }
    fun syncDiagnostics(config: Config, manual: Boolean, markdown: String): String {
        val path = writeData(config, "diagnostic", listOf(manual.toString()), markdown.toByteArray())
        val name = if (manual) "diagnostics-manual.md" else "diagnostics.md"
        check(path.startsWith('/') && path.endsWith("/dsh-app/$name") && path.none(Char::isISOControl)) { "invalid guest diagnostic receipt" }
        return path
    }

    internal fun installManagedSkill(config: Config, request: ManagedSkillRequest): ManagedSkillOutcome {
        val sizes = request.files.values.map { it.toByteArray().size }
        if (sizes.any { it > ManagedSkillRequest.MAX_FILE_BYTES } || sizes.sum() > ManagedSkillRequest.MAX_BYTES) return ManagedSkillOutcome(reason = "invalid")
        return try {
            val result = writeData(config, "managed-skill", listOf(request.name), JSONObject(request.files as Map<*, *>).toString().toByteArray())
            if (result in setOf("installed", "unchanged", "updated", "userOwned")) ManagedSkillOutcome(result = result) else ManagedSkillOutcome(reason = "io")
        } catch (_: Exception) { ManagedSkillOutcome(reason = "io") }
    }

    internal fun installPhoneSkill(config: Config, skillName: String, markdown: String): PhoneSkillInstallResult = try {
        require(identifier.matches(skillName))
        writeData(config, "phone-skill", listOf(skillName), markdown.toByteArray())
        PhoneSkillInstallResult.Saved(skillName)
    } catch (_: java.nio.file.FileAlreadyExistsException) { PhoneSkillInstallResult.Refused.CONFLICT }
      catch (_: Exception) { PhoneSkillInstallResult.Refused.IO }

    internal fun stripProotDnsOption(nodeOptions: String?): String? = nodeOptions?.trim()?.split(Regex("\\s+"))
        ?.filter { it.isNotEmpty() && !(it.startsWith("--import=") && it.endsWith("proot-dns.mjs")) }
        ?.joinToString(" ")?.ifEmpty { null }
}
