package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineReleasesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun archiveMustMatchTheSignedPin() {
        val bytes = "fixture".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val zip = temp.newFile("download.zip")
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("dsh-engine-arm64-v8a.tar.xz"))
            it.write(bytes)
            it.closeEntry()
        }
        val tar = temp.newFile("engine.tar.xz")
        EngineDownload("123", digest, bytes.size.toLong()).extract(zip, tar)
        assertArrayEquals(bytes, tar.readBytes())
        val wrong = EngineDownload("123", "0".repeat(64), bytes.size.toLong())
        assertTrue(runCatching { wrong.extract(zip, tar) }.exceptionOrNull() is IOException)
    }

    @Test fun switchRollbackAndConfirmationStayInsideFixture() {
        val base = temp.newFolder("test releases")
        val archive = temp.newFile("work engine.tar")
        val tree = temp.newFolder("payload")
        fun run(script: String, expected: Int = 0) {
            val safe = script.replace("BASE='${DroidspacesRuntime.RUNTIME_ROOT}'", "BASE='${base.absolutePath}'")
            require(!safe.contains(DroidspacesRuntime.RUNTIME_ROOT))
            val p = ProcessBuilder("/bin/sh", "-c", safe).directory(base).redirectErrorStream(true).start()
            val messages = p.inputStream.bufferedReader().use { it.readText() }
            assertEquals(messages, expected, p.waitFor())
        }
        fun pack(version: String) {
            File(tree, ".dsh-go-version").writeText(version)
            assertEquals(0, ProcessBuilder("tar", "-cf", archive.path, "-C", tree.path, ".").start().waitFor())
        }
        for (name in listOf("bin/dsh", "opt/node/bin/node", "opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js",
                "etc/dsh-app/dsh-web.droidspaces.patch.yml")) {
            File(tree, name).apply { parentFile.mkdirs(); writeText("fixture"); setExecutable(true) }
        }
        fun current() = Files.readSymbolicLink(File(base, "current").toPath()).toString()
        val install = EngineReleases.install("custom", "-xf", archive.path)
        pack("r18-work")
        run(install)
        val old = current()
        pack("r19-work")
        run(EngineReleases.install("custom", "-xf", archive.path, "bad"), 14)
        assertEquals(old, current())
        run(install)
        val trial = current()
        assertNotEquals(old, trial)
        run(EngineReleases.switchBack("stale"), 16)
        run(EngineReleases.switchBack(trial))
        assertEquals(old, current())
        run(install)
        val good = current()
        run(EngineReleases.confirm(good))
        run(EngineReleases.switchBack(good), 16)
        assertEquals(good, current())
        run(EngineReleases.switchBack(null))
        assertEquals(old, current())
        assertTrue(base.listFiles()!!.none { it.name.startsWith(".stage-") })
    }
}
