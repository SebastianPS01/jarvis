package com.jarvis.assistant.agent

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The connection test took too long; the UI shows this in the user's language. */
class ConnectionTestTimeout : IOException("Connection test timed out")

/**
 * Runs one model connection test at a time.
 *
 * Editing the model/provider (or leaving the screen) calls [invalidate]: the in-flight
 * request is cancelled and its late result is dropped instead of overwriting the screen
 * with the previous model's error. A test that hangs (rate-limit waits, a saturated
 * provider) is cancelled after [timeoutMs] and reported once as [ConnectionTestTimeout].
 */
class ConnectionTestRunner(private val timeoutMs: Long = DEFAULT_TIMEOUT_MS) {

    private val generation = AtomicInteger(0)
    private val cancelCurrent = AtomicReference<(() -> Unit)?>(null)
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "connection-test-watchdog").apply { isDaemon = true }
    }

    /** Starts [block] on a background thread; [onDone] fires at most once, and only if still current. */
    fun start(
        block: (registerCancel: (() -> Unit) -> Unit) -> String,
        onDone: (Result<String>) -> Unit,
    ) {
        val gen = generation.incrementAndGet()
        val delivered = AtomicBoolean(false)
        fun deliver(result: Result<String>) {
            if (generation.get() == gen && delivered.compareAndSet(false, true)) onDone(result)
        }
        val timeout = watchdog.schedule({
            if (generation.get() == gen) {
                cancelCurrent.getAndSet(null)?.invoke()
                deliver(Result.failure(ConnectionTestTimeout()))
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)
        Thread({
            val result = runCatching {
                block { cancel ->
                    if (generation.get() == gen) cancelCurrent.set(cancel) else cancel()
                }
            }
            timeout.cancel(false)
            if (generation.get() == gen) cancelCurrent.set(null)
            deliver(result)
        }, "connection-test").apply { isDaemon = true }.start()
    }

    /** Cancels the in-flight test, if any, and drops its result. */
    fun invalidate() {
        generation.incrementAndGet()
        cancelCurrent.getAndSet(null)?.invoke()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
    }
}
