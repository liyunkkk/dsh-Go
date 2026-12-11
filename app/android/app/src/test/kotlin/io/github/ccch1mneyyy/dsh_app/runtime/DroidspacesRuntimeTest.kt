package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class DroidspacesRuntimeTest {
    private val command =
        "echo \$\$ > /tmp/dsh-web.pid; exec /usr/local/bin/dsh web --patch /etc/dsh-app/dsh-web.patch.yml --host 127.0.0.1 --port 3080 --no-open"

    private val prootArgv = listOf(
        "/data/app/x/lib/arm64/libproot.so",
        "--kill-on-exit",
        "--link2symlink",
        "--rootfs=/data/user/0/pkg/files/runtime/rootfs",
        "--cwd=/root",
        "-b", "/dev",
        "/usr/bin/env",
        "-i",
        "HOME=/root",
        "USER=root",
        "TZ=Asia/Shanghai",
        "DSH_HOME=/root/.dsh",
        "DSH_GO_RUNTIME_ROOT=/data/user/0/pkg/files/runtime/rootfs",
        "NODE_OPTIONS=--dns-result-order=ipv4first --import=/opt/dsh-go/direct/proot-dns.mjs",
        "/bin/sh",
        "-c",
        command,
    )

    private val hostEnv = linkedMapOf(
        "PATH" to "/system/bin:/system/xbin",
        "HOME" to "/files",
        "PROOT_TMP_DIR" to "/tmp",
        "PROOT_LOADER" to "/lib/libproot-loader.so",
        "LD_LIBRARY_PATH" to "/lib",
    )

    @Test fun parseRunningContainersHandlesJsonWithPrefix() {
        val raw = """
            __HOST_NETNS__=net:[4026531840]
            {"running":[{"name":"ubuntu","os":"Ubuntu 24.04","ip":"172.28.0.2","pid":4242,"uptime":"2h","ram_used_kb":204800}]}
        """.trimIndent()
        val list = DroidspacesRuntime.parseRunningContainersJson(raw)
        assertEquals(1, list.size)
        assertEquals("ubuntu", list[0].name)
        assertEquals("Ubuntu 24.04", list[0].os)
        assertEquals("172.28.0.2", list[0].ip)
        assertEquals(4242, list[0].pid)
        assertEquals(204800L, list[0].ramUsedKb)
    }

    @Test fun validateConfigRejectsUnsafeInputs() {
        DroidspacesRuntime.validateConfig(DroidspacesRuntime.Config(containerName = "ubuntu-24.04", user = "dev_1"))
        assertThrows(IllegalArgumentException::class.java) {
            DroidspacesRuntime.validateConfig(DroidspacesRuntime.Config(containerName = "ubuntu;rm -rf /"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DroidspacesRuntime.validateConfig(DroidspacesRuntime.Config(user = "root && id"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DroidspacesRuntime.validateConfig(DroidspacesRuntime.Config(binaryPath = "relative/droidspaces"))
        }
    }

    @Test fun prepareHostNetTranslatesEnvStripsProotAndUsesDsPidFile() {
        val cfg = DroidspacesRuntime.Config(containerName = "ubuntu", workdir = "/root/workspace")
        val plan = DroidspacesRuntime.prepare(cfg, prootArgv, hostEnv, containerIp = null, netHost = true, suBinary = "/system/bin/su")
        assertEquals("127.0.0.1", plan.connectHost)
        assertEquals("droidspaces:ubuntu", plan.marker)
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin", "HOME" to "/files"), plan.environment)
        assertEquals("/system/bin/su", plan.argv[0])
        assertEquals("-c", plan.argv[1])
        val cmdStr = plan.argv[2]
        assertTrue(cmdStr.contains("--name='ubuntu' run -- /bin/sh -c"))
        assertTrue(cmdStr.contains("DSH_GO_RUNTIME_ROOT=droidspaces:ubuntu"))
        assertTrue(cmdStr.contains("DSH_HOME=/root/.dsh"))
        assertTrue(cmdStr.contains("/tmp/dsh-web-ds.pid"))
        assertFalse(cmdStr.contains("proot-dns.mjs"))
        assertTrue(cmdStr.contains("--dns-result-order=ipv4first"))
        assertTrue(cmdStr.contains("--host 127.0.0.1"))
    }

    @Test fun prepareNatModeRewritesHostAndSupportsCustomUser() {
        val cfg = DroidspacesRuntime.Config(containerName = "ubuntu", user = "dev", workdir = "/home/dev/work")
        val plan = DroidspacesRuntime.prepare(cfg, prootArgv, hostEnv, containerIp = "172.28.0.5", netHost = false, suBinary = "/system/bin/su")
        assertEquals("172.28.0.5", plan.connectHost)
        val cmdStr = plan.argv[2]
        assertTrue(cmdStr.contains("--name='ubuntu' --user='dev' run --"))
        assertTrue(cmdStr.contains("HOME=/home/dev"))
        assertTrue(cmdStr.contains("DSH_HOME=/home/dev/.dsh"))
        assertTrue(cmdStr.contains("--host 172.28.0.5"))
    }

    @Test fun prepareRejectsMalformedProotArgv() {
        assertThrows(DroidspacesRuntime.Unsupported::class.java) {
            DroidspacesRuntime.prepare(DroidspacesRuntime.Config(), listOf("/bin/sh", "-c", "echo hi"), hostEnv)
        }
    }

    @Test fun stripProotDnsOptionPreservesOtherNodeFlags() {
        assertEquals(
            "--dns-result-order=ipv4first --max-old-space-size=512",
            DroidspacesRuntime.stripProotDnsOption("--dns-result-order=ipv4first --import=/opt/dsh-go/direct/proot-dns.mjs --max-old-space-size=512"),
        )
        assertNull(DroidspacesRuntime.stripProotDnsOption("--import=/opt/dsh-go/direct/proot-dns.mjs"))
    }
}
