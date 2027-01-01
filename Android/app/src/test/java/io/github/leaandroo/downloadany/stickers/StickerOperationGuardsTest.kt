package io.github.leaandroo.downloadany.stickers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class StickerOperationGuardsTest {

    private class FakeManagedProcess(
        override val inputStream: InputStream = ByteArrayInputStream(ByteArray(0)),
        private val exitAfterPolls: Int? = null,
        private val exitCodeWhenFinished: Int = 0,
        private val ignoreGracefulDestroy: Boolean = true,
        private val onClose: () -> Unit = {},
    ) : ManagedProcess {
        private val pollCount = AtomicInteger(0)
        private val resolvedExitCode = AtomicReference<Int?>(null)

        val destroyGracefullyCalls = AtomicInteger(0)
        val destroyForciblyCalls = AtomicInteger(0)
        val closeStreamsCalls = AtomicInteger(0)

        override fun pollExitCode(): Int? {
            resolvedExitCode.get()?.let { return it }
            val polls = pollCount.incrementAndGet()
            if (exitAfterPolls != null && polls >= exitAfterPolls) {
                resolvedExitCode.compareAndSet(null, exitCodeWhenFinished)
                return resolvedExitCode.get()
            }
            return null
        }

        override fun destroyGracefully() {
            destroyGracefullyCalls.incrementAndGet()
            if (!ignoreGracefulDestroy) {
                resolvedExitCode.compareAndSet(null, 143)
            }
        }

        override fun destroyForcibly() {
            destroyForciblyCalls.incrementAndGet()
            resolvedExitCode.compareAndSet(null, 137)
        }

        override fun closeStreams() {
            closeStreamsCalls.incrementAndGet()
            runCatching { inputStream.close() }
            runCatching { onClose() }
        }
    }

    @Test
    fun boundedTailBufferRetainsFullContentWhenWithinLimit() {
        val buffer = BoundedTailByteBuffer(maxBytes = 16 * 1024)
        val payload = "ffmpeg version 6.1\nStream #0:0 -> webp\nConversión exitosa.\n"
        val bytes = payload.toByteArray(Charsets.UTF_8)

        buffer.append(bytes)

        assertEquals(bytes.size, buffer.size)
        assertEquals(bytes.size.toLong(), buffer.totalBytesWritten)
        assertFalse(buffer.wasTruncated)
        assertArrayEquals(bytes, buffer.toByteArray())
        assertEquals(payload, buffer.toUtf8String())
    }

    @Test
    fun boundedTailBufferRetainsExactLast16KbWhenWriting100KbInChunks() {
        val maxBytes = 16 * 1024
        val totalSize = 100 * 1024
        val fullPayload = ByteArray(totalSize) { idx -> ('A'.code + (idx % 26)).toByte() }

        val buffer = BoundedTailByteBuffer(maxBytes = maxBytes)
        var offset = 0
        var stepIndex = 0
        val chunkSizes = intArrayOf(137, 1024, 4096, 20_000, 511)
        while (offset < totalSize) {
            val chunkLen = minOf(chunkSizes[stepIndex % chunkSizes.size], totalSize - offset)
            buffer.append(fullPayload, offset, chunkLen)
            offset += chunkLen
            stepIndex++
        }

        val expectedTail = fullPayload.copyOfRange(totalSize - maxBytes, totalSize)
        assertEquals(maxBytes, buffer.size)
        assertEquals(totalSize.toLong(), buffer.totalBytesWritten)
        assertTrue(buffer.wasTruncated)
        assertArrayEquals(expectedTail, buffer.toByteArray())
        assertEquals(String(expectedTail, Charsets.UTF_8), buffer.toUtf8String())
    }

    @Test
    fun boundedTailBufferDrainsStreamAndProducesValidUtf8AfterTruncation() {
        val line = "Optimización de video: ñoño, áéíóú, música 🎵\n"
        val fullText = buildString {
            repeat(600) { append(line) }
        }
        val maxBytes = 512
        val buffer = BoundedTailByteBuffer(maxBytes = maxBytes)

        buffer.drainFrom(ByteArrayInputStream(fullText.toByteArray(Charsets.UTF_8)), chunkSize = 19)

        val decoded = buffer.toUtf8String()
        assertEquals(maxBytes, buffer.size)
        assertTrue(buffer.wasTruncated)
        assertFalse("UTF-8 tail should not contain replacement chars", decoded.contains('\uFFFD'))
        assertTrue(decoded.endsWith(line))
        assertTrue(decoded.toByteArray(Charsets.UTF_8).size <= maxBytes)
    }

    @Test
    fun exclusiveOperationGateAllowsFirstCallerAndRejectsDoubleTap() {
        val gate = ExclusiveOperationGate()
        assertFalse(gate.isBusy)
        assertNull(gate.currentOperationName)

        val token = gate.tryAcquire("download")
        assertNotNull(token)
        assertTrue(gate.isBusy)
        assertEquals("download", gate.currentOperationName)
        assertTrue(gate.isOwner(token))

        assertNull(gate.tryAcquire("download"))
        assertNull(gate.tryAcquire("update"))
        assertNull(gate.tryAcquire("sticker_trim"))
        assertEquals("download", gate.currentOperationName)
    }

    @Test
    fun exclusiveOperationGateWrongTokenDoesNotReleaseCurrentOwner() {
        val gate = ExclusiveOperationGate()

        val staleToken = gate.tryAcquire("first")
        assertNotNull(staleToken)
        assertTrue(gate.release(staleToken))
        assertFalse(gate.isBusy)

        val activeToken = gate.tryAcquire("second")
        assertNotNull(activeToken)
        assertTrue(gate.isBusy)
        assertTrue(gate.isOwner(activeToken))
        assertFalse(gate.isOwner(staleToken))

        // Stale or null token must NOT release the active owner's lock
        assertFalse(gate.release(staleToken))
        assertFalse(gate.release(null))
        assertTrue(gate.isBusy)
        assertTrue(gate.isOwner(activeToken))
        assertNull(gate.tryAcquire("third"))

        // Correct token releases the lock and re-enables new operations
        assertTrue(gate.release(activeToken))
        assertFalse(gate.isBusy)
        assertFalse(gate.release(activeToken))

        val nextToken = gate.tryAcquire("sticker_trim")
        assertNotNull(nextToken)
        assertEquals("sticker_trim", gate.currentOperationName)
        assertTrue(gate.release(nextToken))
    }

    @Test
    fun exclusiveOperationGateMultiThreadedGrantsExactlyOneOfNConcurrentThreads() {
        val gate = ExclusiveOperationGate()
        val threadCount = 16

        repeat(5) { round ->
            val readyLatch = CountDownLatch(threadCount)
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(threadCount)
            val winners = AtomicInteger(0)
            val winnerToken = AtomicReference<ExclusiveOperationGate.Token?>(null)

            val threads = (0 until threadCount).map { idx ->
                Thread {
                    readyLatch.countDown()
                    startLatch.await(5, TimeUnit.SECONDS)
                    val token = gate.tryAcquire("round-$round-thread-$idx")
                    if (token != null) {
                        winners.incrementAndGet()
                        winnerToken.set(token)
                    }
                    doneLatch.countDown()
                }.apply { start() }
            }

            assertTrue(readyLatch.await(5, TimeUnit.SECONDS))
            startLatch.countDown()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
            threads.forEach { it.join(2_000L) }

            assertEquals("Exactly one thread must acquire the gate in round $round", 1, winners.get())
            assertTrue(gate.isBusy)
            val winning = winnerToken.get()
            assertNotNull(winning)
            assertTrue(gate.release(winning))
            assertFalse(gate.isBusy)
        }
    }

    @Test
    fun processRunnerCancellationCallsDestroyForciblyAndAbortsRetryLoop() {
        val now = AtomicLong(0L)
        val cancelled = AtomicBoolean(false)
        val startedProcesses = mutableListOf<FakeManagedProcess>()
        val cleanupCalls = AtomicInteger(0)
        val sleepTicks = AtomicInteger(0)

        try {
            CancellableProcessRunner.runAttempts(
                attempts = listOf("p1", "p2", "p3", "p4", "p5", "p6", "p7"),
                timeoutMs = 90_000L,
                pollIntervalMs = 25L,
                gracefulDestroyWaitMs = 100L,
                isCancelled = { cancelled.get() },
                nowMs = { now.get() },
                sleepMs = { step ->
                    now.addAndGet(step)
                    if (sleepTicks.incrementAndGet() == 2) {
                        cancelled.set(true)
                    }
                },
                startProcess = { _, _ ->
                    FakeManagedProcess(
                        inputStream = ByteArrayInputStream("encoding frame 12...\n".toByteArray()),
                        exitAfterPolls = null,
                        ignoreGracefulDestroy = true,
                    ).also { startedProcesses.add(it) }
                },
                evaluate = { _, _, _ -> AttemptOutcome.Retry("should not evaluate") },
                onAbortCleanup = { cleanupCalls.incrementAndGet() },
            )
            fail("Expected CancellationException to be thrown and not swallowed")
        } catch (_: CancellationException) {
            // Expected
        }

        assertEquals("Must abort without launching further retry presets", 1, startedProcesses.size)
        val proc = startedProcesses.single()
        assertEquals(1, proc.destroyGracefullyCalls.get())
        assertEquals(1, proc.destroyForciblyCalls.get())
        assertTrue(proc.closeStreamsCalls.get() >= 1)
        assertEquals(1, cleanupCalls.get())
    }

    @Test
    fun processRunnerTimeoutDestroysProcessAndReturnsTimeoutFailure() {
        val now = AtomicLong(1_000L)
        val startedProcesses = mutableListOf<FakeManagedProcess>()
        val cleanupCalls = AtomicInteger(0)

        val result = CancellableProcessRunner.runAttempts(
            attempts = listOf("p1", "p2", "p3"),
            timeoutMs = 90_000L,
            pollIntervalMs = 100L,
            gracefulDestroyWaitMs = 150L,
            nowMs = { now.get() },
            sleepMs = { step -> now.addAndGet(step) },
            startProcess = { _, _ ->
                FakeManagedProcess(
                    inputStream = ByteArrayInputStream("ffmpeg stalled on frame 42\n".toByteArray()),
                    exitAfterPolls = null,
                    ignoreGracefulDestroy = true,
                ).also { startedProcesses.add(it) }
            },
            evaluate = { _, _, _ -> AttemptOutcome.Accepted("unexpected") },
            onAbortCleanup = { cleanupCalls.incrementAndGet() },
        )

        assertTrue("Expected TimedOut result, got $result", result is ProcessAttemptsResult.TimedOut)
        val timedOut = result as ProcessAttemptsResult.TimedOut
        assertEquals(CancellableProcessRunner.TIMEOUT_ERROR_MESSAGE, timedOut.message)
        assertEquals(1, timedOut.attemptsUsed)
        assertEquals(1, startedProcesses.size)
        val proc = startedProcesses.single()
        assertEquals(1, proc.destroyGracefullyCalls.get())
        assertEquals(1, proc.destroyForciblyCalls.get())
        assertTrue(proc.closeStreamsCalls.get() >= 1)
        assertEquals(1, cleanupCalls.get())
    }

    @Test
    fun processRunnerSuspendCancelsImmediatelyWhenCoroutineJobIsCancelled() = runBlocking {
        val processStartedLatch = CountDownLatch(1)
        val startedProcesses = mutableListOf<FakeManagedProcess>()
        val cleanupCalls = AtomicInteger(0)

        val job = launch(Dispatchers.Default) {
            CancellableProcessRunner.runAttemptsSuspend(
                attempts = listOf("preset-1", "preset-2", "preset-3"),
                timeoutMs = 90_000L,
                pollIntervalMs = 25L,
                gracefulDestroyWaitMs = 50L,
                startProcess = { _, _ ->
                    val pipedOut = PipedOutputStream()
                    val pipedIn = PipedInputStream(pipedOut)
                    pipedOut.write("ffmpeg running...\n".toByteArray())
                    pipedOut.flush()
                    FakeManagedProcess(
                        inputStream = pipedIn,
                        exitAfterPolls = null,
                        ignoreGracefulDestroy = true,
                        onClose = { runCatching { pipedOut.close() } },
                    ).also {
                        startedProcesses.add(it)
                        processStartedLatch.countDown()
                    }
                },
                evaluate = { _, _, _ -> AttemptOutcome.Retry("never reached") },
                onAbortCleanup = { cleanupCalls.incrementAndGet() },
            )
        }

        assertTrue(processStartedLatch.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(1, startedProcesses.size)
        val proc = startedProcesses.single()
        assertEquals(1, proc.destroyGracefullyCalls.get())
        assertEquals(1, proc.destroyForciblyCalls.get())
        assertTrue(proc.closeStreamsCalls.get() >= 1)
        assertEquals(1, cleanupCalls.get())
    }

    @Test
    fun processRunnerRetriesUntilAcceptedPresetAndCapsOutputMemory() {
        val now = AtomicLong(0L)
        val startedCount = AtomicInteger(0)
        val noisyStderr = "X".repeat(32 * 1024) + "TAIL_MARKER"

        val result = CancellableProcessRunner.runAttempts(
            attempts = listOf("preset-1", "preset-2", "preset-3"),
            timeoutMs = 90_000L,
            maxOutputBytes = 16 * 1024,
            pollIntervalMs = 10L,
            nowMs = { now.get() },
            sleepMs = { step -> now.addAndGet(step) },
            startProcess = { index, _ ->
                startedCount.incrementAndGet()
                val streamData = if (index == 0) noisyStderr else "ok"
                FakeManagedProcess(
                    inputStream = ByteArrayInputStream(streamData.toByteArray(Charsets.UTF_8)),
                    exitAfterPolls = 1,
                    exitCodeWhenFinished = if (index == 0) 1 else 0,
                )
            },
            evaluate = { index, preset, runResult ->
                if (index == 0) {
                    assertTrue(runResult.output.length <= 16 * 1024)
                    assertTrue(runResult.output.endsWith("TAIL_MARKER"))
                    AttemptOutcome.Retry(runResult.output.takeLast(64))
                } else {
                    AttemptOutcome.Accepted(preset)
                }
            },
        )

        assertTrue(result is ProcessAttemptsResult.Succeeded)
        val succeeded = result as ProcessAttemptsResult.Succeeded
        assertEquals("preset-2", succeeded.value)
        assertEquals(2, succeeded.attemptsUsed)
        assertEquals(2, startedCount.get())
    }
}
