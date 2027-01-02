package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection

/** Trust only the engine pinned by this signed APK. The public artifact relay is just a transport. */
internal class EngineDownload(val run: String, val digest: String, val size: Long) {
    init {
        require(run.matches(Regex("[0-9]{1,20}")) && digest.matches(Regex("[0-9a-f]{64}")) && size in 1L..536870912L)
    }

    fun install(cache: File, apply: (File) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory(cache.toPath(), "work-engine-").toFile()
        try {
            val zip = File(dir, "engine.zip")
            val url = URL("https://nightly.link/liyunkkk/dsh-go-build/actions/runs/$run/dsh-engine-arm64-v8a.zip")
            fetch(url, zip)
            val tar = File(dir, "dsh-engine-arm64-v8a.tar.xz")
            extract(zip, tar)
            apply(tar)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun fetch(start: URL, file: File) {
        var url = start
        repeat(5) {
            val host = url.host.lowercase()
            if (url.protocol != "https" || url.userInfo != null || url.port !in listOf(-1, 443) ||
                !(host == "nightly.link" || host.endsWith(".blob.core.windows.net") ||
                    host.endsWith(".githubusercontent.com") || host.endsWith(".actions.githubusercontent.com"))) {
                throw IOException("engine download origin")
            }
            val conn = url.openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15000
                conn.readTimeout = 45000
                conn.useCaches = false
                when (conn.responseCode) {
                    200 -> {
                        conn.inputStream.buffered().use { copyBounded(it, file, size + 1024 * 1024) }
                        return
                    }
                    301, 302, 303, 307, 308 -> url = URL(url, conn.getHeaderField("Location") ?: throw IOException("no location"))
                    else -> throw IOException("engine download HTTP ${conn.responseCode}")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("engine download redirects")
    }

    internal fun extract(zip: File, tar: File) {
        val hash = MessageDigest.getInstance("SHA-256")
        ZipFile(zip).use { archive ->
            val entry = archive.getEntry("dsh-engine-arm64-v8a.tar.xz") ?: throw IOException("engine digest")
            if (entry.size != size) throw IOException("engine digest")
            archive.getInputStream(entry).use { copyBounded(it, tar, size, hash) }
        }
        if (tar.length() != size || hash.digest().joinToString("") { "%02x".format(it) } != digest) {
            throw IOException("engine digest")
        }
    }

    private fun copyBounded(input: InputStream, file: File, limit: Long, hash: MessageDigest? = null) {
        file.outputStream().buffered().use { out ->
            val buf = ByteArray(65536)
            var copied = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                copied += n
                if (copied > limit) throw IOException("engine digest")
                hash?.update(buf, 0, n)
                out.write(buf, 0, n)
            }
        }
    }
}
