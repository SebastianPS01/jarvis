package com.jarvis.assistant.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ConnectionTestRunnerTest {

    @Test
    fun changingModelCancelsAndIgnoresStaleResult() {
        val runner = ConnectionTestRunner(timeoutMs = 5_000)
        val cancelled = AtomicBoolean(false)
        val delivered = AtomicReference<Result<String>?>(null)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        runner.start(
            block = { registerCancel ->
                registerCancel { cancelled.set(true); release.countDown() }
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                "old model result"
            },
            onDone = { delivered.set(it) },
        )
        assertTrue(started.await(2, TimeUnit.SECONDS))

        // The user edits the model/provider while the old test is still running.
        runner.invalidate()

        assertTrue(cancelled.get())
        Thread.sleep(150)
        assertEquals(null, delivered.get())
    }

    @Test
    fun timeoutCancelsAndReportsOnce() {
        val runner = ConnectionTestRunner(timeoutMs = 100)
        val cancelled = AtomicBoolean(false)
        val cancelLatch = CountDownLatch(1)
        val delivered = AtomicReference<Result<String>?>(null)
        val done = CountDownLatch(1)
        val release = CountDownLatch(1)

        runner.start(
            block = { registerCancel ->
                registerCancel {
                    cancelled.set(true)
                    cancelLatch.countDown()
                    release.countDown()
                }
                release.await(2, TimeUnit.SECONDS)
                "late result"
            },
            onDone = { delivered.set(it); done.countDown() },
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        // Under load the worker thread may register its cancel callback after the
        // 100 ms watchdog already reported (CI rerun) the timeout; wait for the real cancel
        // instead of asserting it happened before the timeout was delivered.
        assertTrue(cancelLatch.await(2, TimeUnit.SECONDS))
        assertTrue(cancelled.get())
        assertTrue(delivered.get()?.exceptionOrNull() is ConnectionTestTimeout)
        Thread.sleep(150)
        assertTrue(delivered.get()?.exceptionOrNull() is ConnectionTestTimeout)
    }

    @Test
    fun successfulResultIsDelivered() {
        val runner = ConnectionTestRunner(timeoutMs = 5_000)
        val delivered = AtomicReference<Result<String>?>(null)
        val done = CountDownLatch(1)

        runner.start(block = { "OK" }, onDone = { delivered.set(it); done.countDown() })

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals("OK", delivered.get()?.getOrNull())
    }
}
