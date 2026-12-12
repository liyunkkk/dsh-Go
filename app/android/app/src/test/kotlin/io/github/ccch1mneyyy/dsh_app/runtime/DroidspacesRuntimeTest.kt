package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.io.File
import java.nio.file.Files
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class DroidspacesRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    private fun checkedExecutable(path: String): Pair<Int, String> = DroidspacesCommand.run(
        listOf("sh", "-c", DroidspacesRuntime.executableCheck(path) + "\nexec \"\$b\" show --json"), 5)

    @Test fun configuredExecutableAcceptsSymlinksAndUserOwnedInstallations() {
        val directory = temp.newFolder("user owned CLI")
        val executable = File(directory, "actual CLI").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\"\n")
            check(setExecutable(true))
        }
        val link = File(directory, "droidspaces")
        Files.createSymbolicLink(link.toPath(), executable.toPath())
        assertEquals(0 to "show --json\n", checkedExecutable(link.path))
        val linkedDirectory = File(temp.root, "linked directory")
        Files.createSymbolicLink(linkedDirectory.toPath(), directory.toPath())
        assertEquals(0 to "show --json\n", checkedExecutable(File(linkedDirectory, "droidspaces").path))
        val plan = DroidspacesRuntime.prepare(cfg.copy(binaryPath = link.path), argv(), emptyMap(), netHost = true, runId = run)
        assertTrue(plan.argv.last().contains(DroidspacesRuntime.executableCheck(link.path)))
        assertFalse(plan.argv.last().contains("/system/bin/stat"))
    }

    @Test fun configuredExecutableRejectsMissingNonExecutableAndDirectory() {
        val file = temp.newFile("not executable").apply { writeText("#!/bin/sh\nexit 0\n"); check(setExecutable(false, false)) }
        for (path in listOf(file.path, File(temp.root, "missing").path, temp.root.path)) {
            val (code, text) = checkedExecutable(path)
            assertEquals(127, code)
            assertEquals("Droidspaces executable not found or not executable\n", text)
        }
    }

    @Test fun configuredExecutableQuotesShellMetacharactersAndPreservesCliExit() {
        val cli = temp.newFile("droidspaces ' \$ value").apply {
            writeText("#!/bin/sh\nexit 126\n")
            check(setExecutable(true))
        }
        val (code, output) = checkedExecutable(cli.path)
        assertEquals(126, code)
        val message = DroidspacesRuntime.commandFailure("container-list", code, output).message!!
        assertTrue(message.contains("exit 126"))
        assertFalse(message.contains("ownership"))
        assertFalse(message.contains(cli.path))
    }

    private val run = "4f3da566-3f6e-42cb-831c-2ff3aa4b2cab"
    private val cfg = DroidspacesRuntime.Config()
    private val command = "echo \$\$ > /tmp/dsh-web.pid; exec /usr/local/bin/dsh web --patch /etc/dsh-app/dsh-web.patch.yml --host 127.0.0.1 --port 3080 --no-open"
    private fun argv(cmd: String = command) = listOf("/usr/bin/env", "-i", "TZ=UTC", "/bin/sh", "-c", cmd)

    @Test fun containerListAcceptsDroidspacesPrefix() {
        val json = """{"running":[{"name":"ubuntu","os":"Ubuntu","ip":"172.28.0.2","pid":4242,"uptime":"2h","ram_used_kb":204800}]}"""
        assertEquals(listOf(DroidspacesRuntime.ContainerInfo("ubuntu", "Ubuntu", "172.28.0.2", 4242, "2h", 204800)),
            DroidspacesRuntime.parseRunningContainersJson("banner\n$json"))
    }

    @Test fun identityIsNativeQualifiedAndUnknownIsNotRoot() {
        assertNull(DroidspacesRuntime.ProbeResult().guestUid)
        assertFalse(DroidspacesRuntime.ProbeResult().netHost)
        assertFalse(cfg.toMap().containsKey("appId"))
        assertEquals("droidspaces:io.github.ccch1mneyyy.dsh_app:ubuntu:$run", DroidspacesRuntime.runtimeMarker(cfg, run))
        assertNotEquals(DroidspacesRuntime.runtimeMarker(cfg, run), DroidspacesRuntime.runtimeMarker(cfg.copy(appId = cfg.appId + ".run"), run))
        for (bad in listOf(cfg.copy(user = ".."), cfg.copy(containerName = "x;y"), cfg.copy(workdir = "relative"),
            cfg.copy(binaryPath = "/system/bin/sh"), cfg.copy(appId = "../../wrong"))) {
            assertThrows(IllegalArgumentException::class.java) { DroidspacesRuntime.validateConfig(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { DroidspacesRuntime.runtimeMarker(cfg, "") }
        assertFalse(DroidspacesRuntime.signalOwned(cfg, "TERM", runId = "../old")) // before any host invocation
    }

    @Test fun hostOnlyAndKnownManifestRequired() {
        assertThrows(DroidspacesRuntime.Unsupported::class.java) {
            DroidspacesRuntime.prepare(cfg, argv(), emptyMap(), containerIp = "127.0.0.1", runId = run)
        }
        assertThrows(DroidspacesRuntime.Unsupported::class.java) {
            DroidspacesRuntime.prepare(cfg, argv(), emptyMap(), containerIp = "172.28.0.2", netHost = false, runId = run)
        }
        for (bad in listOf(command.replace("127.0.0.1", "0.0.0.0"), command.replace("--port 3080", "--port 0"),
            command.replace("--host", "--patch /other.patch.yml --host"), command + "; echo unexpected")) {
            assertThrows(DroidspacesRuntime.Unsupported::class.java) {
                DroidspacesRuntime.prepare(cfg, argv(bad), emptyMap(), netHost = true, runId = run)
            }
        }
        val plan = DroidspacesRuntime.prepare(cfg, argv(), mapOf("PATH" to "/system/bin", "PROOT_TMP_DIR" to "/tmp", "LD_LIBRARY_PATH" to "/lib"), netHost = true, runId = run)
        assertEquals("127.0.0.1", plan.connectHost)
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), plan.environment)
    }

    @Test fun namespacesAreReadByThePrivilegedHostShellNotTheAndroidApp() {
        val plan = DroidspacesRuntime.prepare(cfg, argv(), emptyMap(), netHost = true, runId = run)
        val shell = plan.argv.last()
        assertTrue(shell.contains("ds_net=\$(/system/bin/readlink /proc/self/ns/net)"))
        assertTrue(shell.contains("ds_user=\$(/system/bin/readlink /proc/self/ns/user)"))
        assertTrue(shell.substringAfter("exec \"\$b\" ").contains("\"\$ds_net\" \"\$ds_user\""))
        assertTrue(shell.indexOf("ds_net=") < shell.indexOf("exec \"\$b\""))
    }

    @Test fun failureDetailsExposeStagesAndFixedReasonsButNotGuestSecrets() {
        val secret = "synthetic-sensitive-output"
        val error = DroidspacesRuntime.commandFailure("engine-deploy", 1, "PermissionError: $secret")
        assertTrue(error.message!!.contains("engine-deploy"))
        assertTrue(error.message!!.contains("PermissionError"))
        assertFalse(error.message!!.contains(secret))
        assertTrue(DroidspacesRuntime.commandFailure("probe", 125, secret).message!!.contains("namespace lookup"))
        assertTrue(DroidspacesRuntime.commandFailure("probe", 1, "host network required\n$secret").message!!.contains("host network required"))
        assertFalse(DroidspacesRuntime.failureMessage("bridges", IllegalStateException(secret)).contains(secret))
        assertEquals(error.message, DroidspacesRuntime.failureMessage("spawn", error))
    }

    @Test fun guestEnvironmentNeverAppearsInProcessArguments() {
        val sample = "synthetic-guest-env-for-cloud-test"
        val args = listOf("/usr/bin/env", "-i", "DSH_FIXTURE=$sample", "/bin/sh", "-c", command)
        val plan = DroidspacesRuntime.prepare(cfg, args, emptyMap(), netHost = true, runId = run)
        assertFalse(plan.argv.joinToString().contains(sample))
        assertFalse(plan.toString().contains(sample))
        assertEquals(sample, org.json.JSONObject(String(plan.launchInput, Charsets.UTF_8)).getString("DSH_FIXTURE"))
    }

    @Test fun prootDnsImportRemovedWithoutDroppingOtherNodeFlags() {
        assertEquals("--dns-result-order=ipv4first --max-old-space-size=512", DroidspacesRuntime.stripProotDnsOption(
            "--dns-result-order=ipv4first --import=/opt/dsh-go/direct/proot-dns.mjs --max-old-space-size=512"))
        assertNull(DroidspacesRuntime.stripProotDnsOption("--import=/opt/dsh-go/direct/proot-dns.mjs"))
    }

    @Test fun drainsOutputWhilePumpingInputAndBoundsCapture() {
        val program = "import sys; sys.stdout.buffer.write(b'x' * 524288); sys.stdout.flush(); sys.exit(0 if len(sys.stdin.buffer.read()) == 1048576 else 4)"
        val (code, text) = DroidspacesCommand.run(listOf("python3", "-I", "-c", program), 10, ByteArray(1048576))
        assertEquals(0, code)
        assertEquals(128 * 1024, text.length)
    }

    @Test(timeout = 6000) fun blockedStdinHasAnActualDeadline() {
        val start = System.nanoTime()
        val result = DroidspacesCommand.run(listOf("python3", "-I", "-c", "import time; time.sleep(15)"), 1, ByteArray(1048576))
        assertEquals(-1, result.first)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5000)
    }
}
