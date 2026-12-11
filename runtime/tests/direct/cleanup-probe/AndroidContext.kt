package android.content

import java.io.File

class ApplicationInfo(val nativeLibraryDir: String)
class Context(val filesDir: File, val packageName: String = "io.github.ccch1mneyyy.dsh_app") {
    val noBackupFilesDir: File get() = File(filesDir, "no_backup").apply { mkdirs() }
    val cacheDir: File = File(filesDir, "cache")
    val applicationInfo = ApplicationInfo(File(filesDir, "lib").path)
}
