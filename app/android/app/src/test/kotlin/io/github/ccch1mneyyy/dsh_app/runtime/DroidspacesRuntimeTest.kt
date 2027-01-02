package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class DroidspacesRuntimeTest {

    @Test fun namedLaunchSkipsFleetDiscoveryOnlyForHostNetworking() {
        val dir = Files.createTempDirectory("ds probe ").toFile()
        try {
            val binary = File(dir, "fake ds").apply {
                writeText("#!/bin/sh\necho listed >> actions\necho '{\"running\":[]}'\n")
                setExecutable(true)
            }
            fun probe(guest: String, launch: Boolean = true, hostNs: String = "net:[123]"): String {
                val actions = File(dir, "actions").apply { writeText("") }
                val run = "/bin/sh -c " + DroidspacesRuntime.shellQuote("echo ran >> actions\necho GUEST_UID=1000\n$guest")
                // CI's unprivileged runner cannot necessarily inspect PID 1. Model a
                // denied /proc/1 and a separately readable (or hidden) own namespace.
                val mockHost = "readlink() { [ \"\$1\" = /proc/self/ns/net ] || return 1; echo '$hostNs'; }\n"
                val script = mockHost + DroidspacesLaunchProbe.script(binary.path, run, launch)
                val proc = ProcessBuilder("/bin/sh", "-c", script).directory(dir).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().use { it.readText() }
                assertEquals(out, 0, proc.waitFor())
                assertEquals(1, actions.readLines().count { it == "ran" })
                assertEquals(out.contains("__DS_SHOW_BEGIN__"), actions.readLines().contains("listed"))
                return out
            }
            val host = "echo 'GUEST_NETNS=net:[123]'"
            val direct = probe(host)
            assertTrue(direct, direct.contains(DroidspacesLaunchProbe.DIRECT))
            assertFalse(direct, direct.contains("__DS_SHOW_BEGIN__"))
            assertTrue(probe(host, launch = false).contains("__DS_SHOW_BEGIN__"))
            assertTrue(probe(host, hostNs = "").contains("__DS_SHOW_BEGIN__"))
            assertTrue(probe("echo GUEST_NETNS=other").contains("__DS_SHOW_BEGIN__"))
            assertTrue(probe("echo GUEST_NETNS=").contains("__DS_SHOW_BEGIN__"))
            val pending = probe("$host\necho __DS_WORKDIR_PENDING__\nexit 75")
            assertTrue(pending.contains("__DS_PROBE_ERR__=75"))
            assertTrue(DroidspacesRuntime.storagePending(pending))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun configDefaultsAndValidation() {
        val cfg = DroidspacesRuntime.Config()
        assertEquals("ubuntu", cfg.effectiveContainerName)
        assertEquals("", cfg.effectiveUser)
        assertEquals("/data/local/Droidspaces/bin/droidspaces", cfg.effectiveBinaryPath)
        assertEquals("/root/workspace", cfg.effectiveWorkdir)
        assertEquals("/root", cfg.guestHomeDir)
        assertEquals("/root/.dsh", cfg.dshHomeDir)
        DroidspacesRuntime.validateConfig(cfg)

        val userCfg = DroidspacesRuntime.Config(containerName = "dev-box", user = "alice", workdir = "/storage/emulated/0/Download/DSH worker")
        assertEquals("/home/alice", userCfg.guestHomeDir)
        assertEquals("/home/alice/.dsh", userCfg.dshHomeDir)
        DroidspacesRuntime.validateConfig(userCfg)

        val badCases = listOf(
            DroidspacesRuntime.Config(containerName = "bad;rm -rf /"),
            DroidspacesRuntime.Config(user = "bad user"),
            DroidspacesRuntime.Config(binaryPath = "relative/droidspaces"),
            DroidspacesRuntime.Config(binaryPath = "/bin/ds;id"),
            DroidspacesRuntime.Config(workdir = "/tmp/ok;id"),
            DroidspacesRuntime.Config(workdir = "/tmp/../etc"),
        )
        for (bad in badCases) {
            var threw = false
            try {
                DroidspacesRuntime.validateConfig(bad)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected validation failure for $bad", threw)
        }
    }

    @Test
    fun parsesRunningContainersJsonWithLeadingNoise() {
        val raw = """
            __DS_HOST_NETNS__=net:[4026531840]
            {"running":[
              {"name":"ubuntu","os":"Ubuntu 24.04","ip":"127.0.0.1","pid":1234,"uptime":"2h","ram_used_kb":65536},
              {"name":"debian","os":"Debian 12","ip":"10.0.3.22","pid":5678,"uptime":"10m","ram_used_kb":32768}
            ]}
        """.trimIndent()
        val list = DroidspacesRuntime.parseRunningContainersJson(raw)
        assertEquals(2, list.size)
        assertEquals("ubuntu", list[0].name)
        assertEquals("127.0.0.1", list[0].ip)
        assertEquals(1234, list[0].pid)
        assertEquals("debian", list[1].name)
        assertEquals("10.0.3.22", list[1].ip)
    }

    @Test
    fun buildDroidspacesCommandPlacesFlagsBeforeRun() {
        val cfg = DroidspacesRuntime.Config(containerName = "ubuntu", user = "dev", binaryPath = "/opt/ds/bin/droidspaces")
        val cmd = DroidspacesRuntime.buildDroidspacesCommand(
            config = cfg,
            guestArgs = listOf("/bin/sh", "/tmp/launch.sh"),
            asRoot = false,
            forwardStdin = true,
            suBinary = "/system/bin/su",
        )
        assertEquals("/system/bin/su", cmd[0])
        assertEquals("-c", cmd[1])
        val shell = cmd[2]
        val runIdx = shell.indexOf(" run -- ")
        assertTrue(runIdx > 0)
        assertTrue(shell.indexOf("--name='ubuntu'") in 0 until runIdx)
        assertTrue(shell.indexOf("--user='dev'") in 0 until runIdx)
        assertTrue(shell.indexOf("--stdin") in 0 until runIdx)
        assertTrue(shell.substring(runIdx).contains("'/bin/sh' '/tmp/launch.sh'"))

        val rootCmd = DroidspacesRuntime.buildDroidspacesCommand(
            config = cfg,
            guestArgs = listOf("/bin/sh", "-c", "id"),
            asRoot = true,
            forwardStdin = false,
            suBinary = "/system/bin/su",
        )
        assertFalse(rootCmd[2].contains("--user="))
    }

    private fun checkDirectories(home: File, workdir: File, create: Boolean, prefix: String = ""): Pair<Int, String> {
        val script = DroidspacesRuntime.launchDirectoryScript(home.path, workdir.path, create)
        val proc = ProcessBuilder("/bin/sh", "-c", "set -e\n$prefix\n$script").redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        return proc.waitFor() to output
    }

    @Test fun handlesExistingNewAndDanglingWorkspacePathsWithoutReplacingFiles() {
        org.junit.Assume.assumeTrue(File("/bin/sh").canExecute())
        val root = Files.createTempDirectory("ds-workspace").toFile()
        try {
            val target = File(root, "a user's workspace")
            val link = File(root, "link")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            for (create in listOf(false, true)) {
                for ((home, work) in listOf(root to link, link to root)) {
                    val (code, output) = checkDirectories(home, work, create)
                    assertEquals(output, DroidspacesRuntime.STORAGE_EXIT, code)
                    assertTrue(DroidspacesRuntime.storagePending(output))
                    assertFalse(output.contains("File exists"))
                    assertFalse(target.exists())
                    assertTrue(Files.isSymbolicLink(link.toPath()))
                }
            }
            assertEquals(0, checkDirectories(root, target, create = false).first)
            assertFalse(target.exists())
            assertEquals(0, checkDirectories(root, target, create = true).first)
            assertTrue(target.isDirectory)
            assertEquals(0, checkDirectories(root, link, create = true).first)
            assertEquals(target.toPath(), Files.readSymbolicLink(link.toPath()))
            val file = File(root, "existing").apply { writeText("keep") }
            val (code, output) = checkDirectories(root, file, create = true)
            assertEquals(1, code)
            assertFalse(DroidspacesRuntime.storagePending(output))
            assertEquals("keep", file.readText())
        } finally {
            Files.deleteIfExists(File(root, "link").toPath())
            root.deleteRecursively()
        }
    }

    @Test fun mountProbeDistinguishesTmpfsFromRealSharedStorage() {
        org.junit.Assume.assumeTrue(File("/bin/sh").canExecute())
        val root = Files.createTempDirectory("ds-mount").toFile()
        try {
            val workspace = File(root, "workspace").apply { mkdir() }
            for (mount in listOf("/sdcard", "/storage/emulated/0")) {
                val fake = "readlink() { echo '$mount/Download/DSH worker'; }\n"
                val (code, output) = checkDirectories(root, workspace, false, fake + "stat() { echo tmpfs; }")
                assertEquals(DroidspacesRuntime.STORAGE_EXIT, code)
                assertTrue(DroidspacesRuntime.storagePending("GUEST_UID=0\n${output}__DS_PROBE_ERR__=$code"))
                assertEquals(0, checkDirectories(root, workspace, false, fake + "stat() { echo fuseblk; }").first)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun storageRetryEndsAfterOneMinuteAndNeverExceedsTheRemainingBudget() {
        assertEquals(3_000L, DroidspacesRuntime.storageRetryMs(0L))
        assertEquals(250L, DroidspacesRuntime.storageRetryMs(59_750L))
        assertNull(DroidspacesRuntime.storageRetryMs(60_000L))
        assertNull(DroidspacesRuntime.storageRetryMs(61_000L))
    }

    @Test
    fun buildLaunchScriptUsesIsolatedPrefixAndProtectsContainerPaths() {
        val cfg = DroidspacesRuntime.Config(containerName = "ubuntu", user = "", workdir = "/root/workspace")
        val script = DroidspacesRuntime.buildLaunchScript(
            config = cfg,
            hostBind = "127.0.0.1",
            port = 3080,
            instanceId = "abcdef0123456789",
            pidFile = "/tmp/dsh-go-web-abcdef0123456789.pid",
            guestEnv = mapOf(
                "DEEPSEEK_API_KEY" to "sk-test-secret",
                "DSH_HOME" to "/data/user/0/fake/rootfs/root/.dsh",
                "PATH" to "/bad/android/path",
                "TZ" to "Asia/Shanghai",
            ),
            patchPaths = listOf("/opt/dsh-app/phone/phone.patch.yml", "/opt/dsh-app/search.patch.yml"),
        )
        assertTrue(script.contains("rm -f \"\$0\""))
        assertTrue(script.contains("export DSH_HOME='/root/.dsh'"))
        assertTrue(script.contains("export PATH='/opt/dsh-go-runtime/current/bin:"))
        assertTrue(script.contains("DSH_GO_INSTANCE_ID='abcdef0123456789' '/opt/dsh-go-runtime/current/bin/dsh' 'web'"))
        assertTrue(script.contains("export DEEPSEEK_API_KEY='sk-test-secret'"))
        assertTrue(script.contains("export TZ='Asia/Shanghai'"))
        assertFalse(script.contains("/data/user/0/fake/rootfs"))
        assertTrue(script.contains("'/opt/dsh-go-runtime/current/bin/dsh' 'web'"))
        assertTrue(script.contains("'--patch' '/opt/dsh-go-runtime/current/etc/dsh-app/dsh-web.droidspaces.patch.yml'"))
        assertTrue(script.contains("'--patch' '/opt/dsh-app/phone/phone.patch.yml'"))
        assertTrue(script.contains("'--host' '127.0.0.1' '--port' '3080' '--no-open' </dev/null 3<&- &"))
        assertTrue(script.contains("exec 3<&0"))
        assertTrue(script.indexOf("echo ${DroidspacesRuntime.WEB_STARTED}") > script.indexOf("DSH_PID=\$!"))
        assertTrue(script.contains(DroidspacesRuntime.STORAGE_PENDING))
        assertFalse(script.contains("mkdir -p '/root/.dsh' '/root/workspace'"))
        assertTrue(script.contains("cat <&3 >/dev/null 2>&1 || true"))
        assertTrue(script.contains("exec 3<&-"))
        assertTrue(script.contains("kill_instance KILL"))
    }

    @Test
    fun rewriteWebPatchTargetsIsolatedRuntimePrefix() {
        val original = """
            - insert:
                - id: dsh-go-bridge
                  name: /opt/dsh-go/dsh-go-bridge/lib/index.js
        """.trimIndent()
        val rewritten = DroidspacesRuntime.rewriteWebPatchForIsolatedPrefix(original)
        assertTrue(rewritten.contains("/opt/dsh-go-runtime/current/opt/dsh-go/dsh-go-bridge/lib/index.js"))
    }

    @Test
    fun activeMarkerRoundTrip() {
        val marker = DroidspacesRuntime.ActiveMarker(
            containerName = "ubuntu",
            user = "",
            binaryPath = "/data/local/Droidspaces/bin/droidspaces",
            instanceId = "1234567890abcdef",
            pidFile = "/tmp/dsh-go-web-1234567890abcdef.pid",
            launchScriptPath = "/tmp/.dsh-go-launch-1234567890abcdef.sh",
        )
        val parsed = DroidspacesRuntime.ActiveMarker.parse(marker.toJson())
        assertEquals(marker, parsed)
        assertNull(DroidspacesRuntime.ActiveMarker.parse("not-json"))
        assertNull(DroidspacesRuntime.ActiveMarker.parse("{}"))
    }

    @Test
    fun posixTarWriterRoundTripsLongPathsSymlinksModesAndUtf8WithSystemTar() {
        val tarBin = listOf("/bin/tar", "/usr/bin/tar").firstOrNull { File(it).canExecute() } ?: return
        val srcRoot = Files.createTempDirectory("ds-tar-src").toFile()
        val dstRoot = Files.createTempDirectory("ds-tar-dst").toFile()
        try {
            // 1. Deep path > 150 chars (like node_modules/@deepseek-ai/...)
            val longRel = "opt/dsh/node_modules/@deepseek-ai/very-long-package-name-for-pax-verification/dist/subpath/deeply/nested/module/index.mjs"
            assertTrue(longRel.length > 120)
            val longFile = File(srcRoot, longRel).apply {
                parentFile!!.mkdirs()
                writeText("export const ok = true;\n", StandardCharsets.UTF_8)
            }
            // 2. Executable script
            val execFile = File(srcRoot, "bin/run.sh").apply {
                parentFile!!.mkdirs()
                writeText("#!/bin/sh\necho hi\n", StandardCharsets.UTF_8)
                setExecutable(true, false)
            }
            // 3. Relative symlink + long symlink target > 110 chars
            val linkPath: Path = File(srcRoot, "bin/node-link").toPath()
            Files.createSymbolicLink(linkPath, Path.of("../opt/node/bin/node"))
            val longTarget = "../" + "segment-".repeat(16) + "target.js"
            assertTrue(longTarget.length > 110)
            val longLinkPath: Path = File(srcRoot, "bin/long-link").toPath()
            Files.createSymbolicLink(longLinkPath, Path.of(longTarget))
            // 4. UTF-8 filename
            val utf8File = File(srcRoot, "docs/手机配置.txt").apply {
                parentFile!!.mkdirs()
                writeText("你好 Droidspaces\n", StandardCharsets.UTF_8)
            }

            val bytes = ByteArrayOutputStream().also { bos ->
                val writer = DroidspacesRuntime.PosixTarWriter(bos)
                writer.addTree(srcRoot, ".")
                writer.finish()
            }.toByteArray()

            val proc = ProcessBuilder(tarBin, "-xf", "-", "-C", dstRoot.absolutePath)
                .redirectErrorStream(true)
                .start()
            proc.outputStream.use { os ->
                ByteArrayInputStream(bytes).copyTo(os)
            }
            val tarOut = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val code = proc.waitFor()
            assertEquals("tar failed: $tarOut", 0, code)

            val extractedLong = File(dstRoot, longRel)
            assertTrue(extractedLong.isFile)
            assertEquals(longFile.readText(StandardCharsets.UTF_8), extractedLong.readText(StandardCharsets.UTF_8))

            val extractedExec = File(dstRoot, "bin/run.sh")
            assertTrue(extractedExec.isFile)
            assertTrue("Executable bit should survive tar round-trip", extractedExec.canExecute())

            val extractedLink = File(dstRoot, "bin/node-link").toPath()
            assertTrue(Files.isSymbolicLink(extractedLink))
            assertEquals("../opt/node/bin/node", Files.readSymbolicLink(extractedLink).toString())

            val extractedLongLink = File(dstRoot, "bin/long-link").toPath()
            assertTrue(Files.isSymbolicLink(extractedLongLink))
            assertEquals(longTarget, Files.readSymbolicLink(extractedLongLink).toString())

            val extractedUtf8 = File(dstRoot, "docs/手机配置.txt")
            assertTrue(extractedUtf8.isFile)
            assertEquals(utf8File.readText(StandardCharsets.UTF_8), extractedUtf8.readText(StandardCharsets.UTF_8))
        } finally {
            srcRoot.deleteRecursively()
            dstRoot.deleteRecursively()
        }
    }

    @Test
    fun schema3ManifestParsesDroidspacesOnlyAndRejectsLegacyFields() {
        val raw = org.json.JSONObject(
            """
            {
              "schema": 3,
              "runtimeFlavor": "work-only",
              "runtimeMode": "droidspaces",
              "abi": "arm64-v8a",
              "runtimeVersion": "r20-work-dsh0.3.0-rc.2-node24.22.3-droidspaces",
              "dshVersion": "0.3.0-rc.2",
              "nodeVersion": "24.22.3",
              "jniLibs": {},
              "launch": {"argv": [], "env": {}}
            }
            """.trimIndent(),
        )
        val manifest = RuntimeManifest.fromJson(raw)
        assertTrue(manifest.droidspacesOnly)
        assertTrue(manifest.archives.isEmpty())
        assertTrue(manifest.archivesForInstall(false).isEmpty())
        assertEquals("0.3.0-rc.2", manifest.dshVersion)

        val bad = org.json.JSONObject(raw.toString()).put("rootfs", "rootfs-arm64-v8a.tar.xz")
        var blocked = false
        try {
            RuntimeManifest.fromJson(bad)
        } catch (_: RuntimeUpgradeBlocked) {
            blocked = true
        }
        assertTrue("schema 3 with rootfs must be rejected", blocked)
    }

    @Test
    fun buildLaunchScriptSupportsSafeModeAndArchiveInstallScriptHandlesStdinOrPath() {
        val cfg = DroidspacesRuntime.Config(containerName = "ubuntu", user = "", workdir = "/root/workspace")
        val safeScript = DroidspacesRuntime.buildLaunchScript(
            config = cfg,
            hostBind = "127.0.0.1",
            port = 3080,
            instanceId = "abcdef0123456789",
            pidFile = "/tmp/dsh-go-web-abcdef0123456789.pid",
            guestEnv = emptyMap(),
            patchPaths = listOf("/opt/dsh-app/phone/phone.patch.yml"),
            safe = true,
        )
        assertTrue(safeScript.contains("export DSH_APP_SAFE_MODE='1'"))
        assertTrue(safeScript.contains("'--profile' 'dsh-app-safe' '--from-default-profile' 'web'"))
        assertFalse(safeScript.contains("phone.patch.yml"))

        val stdinInstall = DroidspacesRuntime.buildArchiveInstallScript("r16-custom", "-xJf", "-")
        assertTrue(stdinInstall.contains("tar -xJf - -C"))
        assertFalse(stdinInstall.contains("engine archive not found"))

        val pathInstall = DroidspacesRuntime.buildArchiveInstallScript("r16-custom", "-xzf", "/sdcard/Download/dsh-engine.tar.gz")
        assertTrue(pathInstall.contains("tar -xzf '/sdcard/Download/dsh-engine.tar.gz' -C"))
        assertTrue(pathInstall.contains("engine archive not found"))
    }
}
