package com.poscafe.pos

import kotlinx.coroutines.CompletableDeferred

/**
 * Review M12: the encrypted preferences (Keystore + Tink) and the services built on them are created on a background
 * thread at process start, not on the main thread. [ready] completes when they are; the activity shows its splash
 * until then. A failure is not swallowed: the activity touches the same objects afterwards and fails the same way it
 * always did, so nothing is hidden behind a blank screen.
 */
object AppStartup {
    private val done = CompletableDeferred<Unit>()

    val isReady: Boolean get() = done.isCompleted

    suspend fun awaitReady() = done.await()

    fun begin(work: () -> Unit) {
        Thread({
            try {
                work()
            } catch (e: Throwable) {
                android.util.Log.e("AppStartup", "background start-up failed", e)
            } finally {
                done.complete(Unit)
            }
        }, "pos-startup").start()
    }
}
