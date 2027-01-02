package io.github.ccch1mneyyy.dsh_app.runtime

import java.util.concurrent.Executor

/** A settings-only estimate; neither Flutter's status read nor engine startup should walk a legacy rootfs. */
internal class LegacyRootfsEstimate(
    private val executor: Executor,
    private val scan: () -> Int,
    private val changed: () -> Unit,
) {
    @Volatile var megabytes = 0
        private set
    private var revision = 0

    fun refresh() {
        val request = synchronized(this) { ++revision }
        executor.execute {
            val size = runCatching(scan).getOrNull() ?: return@execute
            synchronized(this) {
                if (request != revision || megabytes == size) return@execute
                megabytes = size
            }
            changed()
        }
    }
}
