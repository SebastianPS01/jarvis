package com.jarvis.assistant.agent

import java.io.IOException
import java.util.concurrent.CountDownLatch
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

    /** Starts [block] on a background thread; [onDone] fires at most once, and only if still current. */
    fun start(
        block: (registerCancel: (() -> Unit) -> Unit) -> String,
        onDone: (Result<String>) -> Unit,
    ) {
        val gen = generation.incrementAndGet()
        val delivered = AtomicBoolean(false)
        // Set when the watchdog fires. Registration and the watchdog share [lock] so a
        // cancel callback registered after the timeout (slow thread start under load)
        // is invoked immediately instead of being stored and never called.
        val expired = AtomicBoolean(false)
        val lock = Any()
        // Claim the single delivery slot before any side effect that can unblock the
        // worker (cancelling it): otherwise the worker races back with its late
        // result and can win delivery over the timeout that cancelled it.
        fun claimDelivery(): Boolean =
            generation.get() == gen && delivered.compareAndSet(false, true)
        fun deliver(result: Result<String>) {
            if (claimDelivery()) onDone(result)
        }
        // The timeout counts from when the worker actually starts, not from start():
        // under load (CI) thread creation alone can eat a short timeout before the
        // worker registers its cancel callback, so the watchdog waits for the worker.
        val workerStarted = CountDownLatch(1)
        val watchdog = Thread({
            try {
                workerStarted.await()
                Thread.sleep(timeoutMs)
            } catch (e: InterruptedException) {
                return@Thread
            }
            var toCancel: (() -> Unit)? = null
            var fire = false
            synchronized(lock) {
                if (generation.get() == gen) {
                    expired.set(true)
                    toCancel = cancelCurrent.getAndSet(null)
                    fire = true
                }
            }
            if (fire && claimDelivery()) {
                toCancel?.invoke()
                onDone(Result.failure(ConnectionTestTimeout()))
            }
        }, "connection-test-watchdog").apply { isDaemon = true }
        Thread({
            workerStarted.countDown()
            val result = runCatching {
                block { cancel ->
                    val cancelNow = synchronized(lock) {
                        if (generation.get() == gen && !expired.get()) {
                            cancelCurrent.set(cancel)
                            false
                        } else {
                            true
                        }
                    }
                    if (cancelNow) cancel()
                }
            }
            watchdog.interrupt()
            if (generation.get() == gen) cancelCurrent.set(null)
            deliver(result)
        }, "connection-test").apply { isDaemon = true }.start()
        watchdog.start()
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
