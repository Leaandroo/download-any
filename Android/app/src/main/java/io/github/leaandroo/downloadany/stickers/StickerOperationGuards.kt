package io.github.leaandroo.downloadany.stickers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Fixed-capacity ring buffer that retains only the last [maxBytes] bytes written to it.
 *
 * Used to drain FFmpeg combined stdout/stderr streams without risking pipe deadlocks
 * or unbounded heap growth on long-running conversions.
 */
class BoundedTailByteBuffer(
    val maxBytes: Int = DEFAULT_MAX_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_BYTES: Int = 16 * 1024
        private const val DEFAULT_CHUNK_SIZE: Int = 4 * 1024
    }

    init {
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    private val lock = Any()
    private val buffer = ByteArray(maxBytes)
    private var writePos: Int = 0
    private var filled: Int = 0
    private var totalWritten: Long = 0L

    val size: Int
        get() = synchronized(lock) { filled }

    val totalBytesWritten: Long
        get() = synchronized(lock) { totalWritten }

    val wasTruncated: Boolean
        get() = synchronized(lock) { totalWritten > maxBytes.toLong() }

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length == 0) return
        require(offset >= 0 && length > 0 && offset + length <= bytes.size) {
            "Invalid slice offset=$offset length=$length for array size=${bytes.size}"
        }
        synchronized(lock) {
            totalWritten += length.toLong()
            if (length >= maxBytes) {
                val start = offset + (length - maxBytes)
                System.arraycopy(bytes, start, buffer, 0, maxBytes)
                writePos = 0
                filled = maxBytes
                return
            }
            val firstPart = minOf(length, maxBytes - writePos)
            System.arraycopy(bytes, offset, buffer, writePos, firstPart)
            val remaining = length - firstPart
            if (remaining > 0) {
                System.arraycopy(bytes, offset + firstPart, buffer, 0, remaining)
            }
            writePos = (writePos + length) % maxBytes
            filled = minOf(maxBytes, filled + length)
        }
    }

    fun drainFrom(input: InputStream, chunkSize: Int = DEFAULT_CHUNK_SIZE) {
        require(chunkSize > 0) { "chunkSize must be positive" }
        val chunk = ByteArray(chunkSize)
        while (true) {
            val read = input.read(chunk)
            if (read == -1) break
            if (read > 0) {
                append(chunk, 0, read)
            }
        }
    }

    fun toByteArray(): ByteArray = synchronized(lock) {
        if (filled == 0) return ByteArray(0)
        if (filled < maxBytes) {
            return buffer.copyOfRange(0, filled)
        }
        val out = ByteArray(maxBytes)
        val tailLen = maxBytes - writePos
        System.arraycopy(buffer, writePos, out, 0, tailLen)
        if (writePos > 0) {
            System.arraycopy(buffer, 0, out, tailLen, writePos)
        }
        out
    }

    fun toUtf8String(): String {
        val snapshot: ByteArray
        val truncated: Boolean
        synchronized(lock) {
            truncated = totalWritten > maxBytes.toLong()
            snapshot = when {
                filled == 0 -> ByteArray(0)
                filled < maxBytes -> buffer.copyOfRange(0, filled)
                else -> {
                    val out = ByteArray(maxBytes)
                    val tailLen = maxBytes - writePos
                    System.arraycopy(buffer, writePos, out, 0, tailLen)
                    if (writePos > 0) {
                        System.arraycopy(buffer, 0, out, tailLen, writePos)
                    }
                    out
                }
            }
        }
        if (snapshot.isEmpty()) return ""
        var start = 0
        if (truncated) {
            // Skip orphaned UTF-8 continuation bytes (10xxxxxx) if the head was sliced mid-codepoint.
            while (start < snapshot.size && (snapshot[start].toInt() and 0xC0) == 0x80) {
                start++
            }
        }
        return String(snapshot, start, snapshot.size - start, Charsets.UTF_8)
    }
}

/**
 * Lock-free, token-based mutual exclusion gate using [AtomicReference.compareAndSet].
 *
 * Ensures only a single exclusive operation can run at a time and prevents a stale
 * or non-owning caller from releasing another operation's lock.
 */
class ExclusiveOperationGate {

    class Token internal constructor(
        val id: Long,
        val operationName: String,
    )

    private val nextId = AtomicLong(0L)
    private val activeToken = AtomicReference<Token?>(null)

    val isBusy: Boolean
        get() = activeToken.get() != null

    val currentOperationName: String?
        get() = activeToken.get()?.operationName

    fun tryAcquire(operationName: String = "operation"): Token? {
        val candidate = Token(
            id = nextId.incrementAndGet(),
            operationName = operationName,
        )
        return if (activeToken.compareAndSet(null, candidate)) {
            candidate
        } else {
            null
        }
    }

    fun isOwner(token: Token?): Boolean {
        if (token == null) return false
        return activeToken.get() === token
    }

    fun release(token: Token?): Boolean {
        if (token == null) return false
        return activeToken.compareAndSet(token, null)
    }
}

/**
 * Minimal process abstraction to allow deterministic JVM testing of process
 * cancellation, forced termination, stream draining, and timeouts without
 * depending on Android API 26+ [Process] methods.
 */
interface ManagedProcess {
    val inputStream: InputStream
    fun pollExitCode(): Int?
    fun destroyGracefully()
    fun destroyForcibly()
    fun closeStreams()
}

data class ProcessRunResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
)

sealed class AttemptOutcome<out T> {
    data class Accepted<T>(val value: T) : AttemptOutcome<T>()
    data class Retry(val errorDetail: String = "") : AttemptOutcome<Nothing>()
}

sealed class ProcessAttemptsResult<out T> {
    data class Succeeded<T>(
        val value: T,
        val attemptsUsed: Int,
    ) : ProcessAttemptsResult<T>()

    data class TimedOut(
        val message: String,
        val output: String,
        val attemptsUsed: Int,
    ) : ProcessAttemptsResult<Nothing>()

    data class Exhausted(
        val lastError: String,
        val attemptsUsed: Int,
    ) : ProcessAttemptsResult<Nothing>()
}

object CancellableProcessRunner {

    const val DEFAULT_TIMEOUT_MS: Long = 90_000L
    const val DEFAULT_POLL_INTERVAL_MS: Long = 25L
    const val DEFAULT_GRACEFUL_DESTROY_WAIT_MS: Long = 150L
    const val DEFAULT_MAX_OUTPUT_BYTES: Int = BoundedTailByteBuffer.DEFAULT_MAX_BYTES
    const val TIMEOUT_ERROR_MESSAGE: String = "FFmpeg superó el tiempo límite."

    fun run(
        process: ManagedProcess,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        gracefulDestroyWaitMs: Long = DEFAULT_GRACEFUL_DESTROY_WAIT_MS,
        isCancelled: () -> Boolean = { false },
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    ): ProcessRunResult {
        val tailBuffer = BoundedTailByteBuffer(maxOutputBytes)
        val readerThread = startOutputDrainThread(process, tailBuffer)
        val safePollMs = pollIntervalMs.coerceAtLeast(1L)
        val deadlineMs = nowMs() + timeoutMs.coerceAtLeast(1L)

        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                terminateProcess(
                    process = process,
                    readerThread = readerThread,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    pollIntervalMs = safePollMs,
                    nowMs = nowMs,
                    sleepMs = sleepMs,
                )
                throw CancellationException("Operación cancelada.")
            }

            val exitCode = process.pollExitCode()
            if (exitCode != null) {
                runCatching { readerThread.join(1_000L) }
                runCatching { process.closeStreams() }
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw CancellationException("Operación cancelada.")
                }
                return ProcessRunResult(
                    exitCode = exitCode,
                    output = tailBuffer.toUtf8String(),
                    timedOut = false,
                )
            }

            val remainingMs = deadlineMs - nowMs()
            if (remainingMs <= 0L) {
                terminateProcess(
                    process = process,
                    readerThread = readerThread,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    pollIntervalMs = safePollMs,
                    nowMs = nowMs,
                    sleepMs = sleepMs,
                )
                return ProcessRunResult(
                    exitCode = -1,
                    output = tailBuffer.toUtf8String(),
                    timedOut = true,
                )
            }

            val stepMs = minOf(safePollMs, remainingMs)
            try {
                sleepMs(stepMs)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                terminateProcess(
                    process = process,
                    readerThread = readerThread,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    pollIntervalMs = safePollMs,
                    nowMs = nowMs,
                    sleepMs = ::sleepBriefUninterruptibly,
                )
                throw CancellationException("Operación cancelada.").apply { initCause(ie) }
            }
        }
    }

    suspend fun runSuspend(
        process: ManagedProcess,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        gracefulDestroyWaitMs: Long = DEFAULT_GRACEFUL_DESTROY_WAIT_MS,
        isCancelled: () -> Boolean = { false },
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ): ProcessRunResult {
        val tailBuffer = BoundedTailByteBuffer(maxOutputBytes)
        val readerThread = startOutputDrainThread(process, tailBuffer)
        val safePollMs = pollIntervalMs.coerceAtLeast(1L)
        val deadlineMs = nowMs() + timeoutMs.coerceAtLeast(1L)

        while (true) {
            if (!currentCoroutineContext().isActive || Thread.currentThread().isInterrupted || isCancelled()) {
                terminateProcess(
                    process = process,
                    readerThread = readerThread,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    pollIntervalMs = safePollMs,
                    nowMs = nowMs,
                    sleepMs = ::sleepBriefUninterruptibly,
                )
                throw CancellationException("Operación cancelada.")
            }

            val exitCode = process.pollExitCode()
            if (exitCode != null) {
                runCatching { readerThread.join(1_000L) }
                runCatching { process.closeStreams() }
                currentCoroutineContext().ensureActive()
                if (Thread.currentThread().isInterrupted || isCancelled()) {
                    throw CancellationException("Operación cancelada.")
                }
                return ProcessRunResult(
                    exitCode = exitCode,
                    output = tailBuffer.toUtf8String(),
                    timedOut = false,
                )
            }

            val remainingMs = deadlineMs - nowMs()
            if (remainingMs <= 0L) {
                terminateProcess(
                    process = process,
                    readerThread = readerThread,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    pollIntervalMs = safePollMs,
                    nowMs = nowMs,
                    sleepMs = ::sleepBriefUninterruptibly,
                )
                return ProcessRunResult(
                    exitCode = -1,
                    output = tailBuffer.toUtf8String(),
                    timedOut = true,
                )
            }

            try {
                delay(minOf(safePollMs, remainingMs))
            } catch (ce: CancellationException) {
                terminateProcess(
                    process = process,
                    readerThread = readerThread,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    pollIntervalMs = safePollMs,
                    nowMs = nowMs,
                    sleepMs = ::sleepBriefUninterruptibly,
                )
                throw ce
            }
        }
    }

    fun <A, T> runAttempts(
        attempts: List<A>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        gracefulDestroyWaitMs: Long = DEFAULT_GRACEFUL_DESTROY_WAIT_MS,
        isCancelled: () -> Boolean = { false },
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
        onBeforeAttempt: (index: Int, attempt: A) -> Unit = { _, _ -> },
        startProcess: (index: Int, attempt: A) -> ManagedProcess,
        evaluate: (index: Int, attempt: A, result: ProcessRunResult) -> AttemptOutcome<T>,
        onAbortCleanup: () -> Unit = {},
    ): ProcessAttemptsResult<T> {
        var lastError = ""
        var attemptsUsed = 0
        try {
            for ((index, attempt) in attempts.withIndex()) {
                checkNotCancelledBlocking(isCancelled)
                onBeforeAttempt(index, attempt)
                checkNotCancelledBlocking(isCancelled)
                attemptsUsed++
                val process = startProcess(index, attempt)
                val result = run(
                    process = process,
                    timeoutMs = timeoutMs,
                    maxOutputBytes = maxOutputBytes,
                    pollIntervalMs = pollIntervalMs,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    isCancelled = isCancelled,
                    nowMs = nowMs,
                    sleepMs = sleepMs,
                )
                checkNotCancelledBlocking(isCancelled)
                if (result.timedOut) {
                    onAbortCleanup()
                    return ProcessAttemptsResult.TimedOut(
                        message = TIMEOUT_ERROR_MESSAGE,
                        output = result.output,
                        attemptsUsed = attemptsUsed,
                    )
                }
                when (val outcome = evaluate(index, attempt, result)) {
                    is AttemptOutcome.Accepted -> {
                        return ProcessAttemptsResult.Succeeded(
                            value = outcome.value,
                            attemptsUsed = attemptsUsed,
                        )
                    }

                    is AttemptOutcome.Retry -> {
                        if (outcome.errorDetail.isNotBlank()) {
                            lastError = outcome.errorDetail
                        }
                    }
                }
            }
            onAbortCleanup()
            return ProcessAttemptsResult.Exhausted(
                lastError = lastError,
                attemptsUsed = attemptsUsed,
            )
        } catch (ce: CancellationException) {
            onAbortCleanup()
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            onAbortCleanup()
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        }
    }

    suspend fun <A, T> runAttemptsSuspend(
        attempts: List<A>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        gracefulDestroyWaitMs: Long = DEFAULT_GRACEFUL_DESTROY_WAIT_MS,
        isCancelled: () -> Boolean = { false },
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        onBeforeAttempt: (index: Int, attempt: A) -> Unit = { _, _ -> },
        startProcess: (index: Int, attempt: A) -> ManagedProcess,
        evaluate: (index: Int, attempt: A, result: ProcessRunResult) -> AttemptOutcome<T>,
        onAbortCleanup: () -> Unit = {},
    ): ProcessAttemptsResult<T> {
        var lastError = ""
        var attemptsUsed = 0
        try {
            for ((index, attempt) in attempts.withIndex()) {
                checkNotCancelledSuspend(isCancelled)
                onBeforeAttempt(index, attempt)
                checkNotCancelledSuspend(isCancelled)
                attemptsUsed++
                val process = startProcess(index, attempt)
                val result = runSuspend(
                    process = process,
                    timeoutMs = timeoutMs,
                    maxOutputBytes = maxOutputBytes,
                    pollIntervalMs = pollIntervalMs,
                    gracefulDestroyWaitMs = gracefulDestroyWaitMs,
                    isCancelled = isCancelled,
                    nowMs = nowMs,
                )
                checkNotCancelledSuspend(isCancelled)
                if (result.timedOut) {
                    onAbortCleanup()
                    return ProcessAttemptsResult.TimedOut(
                        message = TIMEOUT_ERROR_MESSAGE,
                        output = result.output,
                        attemptsUsed = attemptsUsed,
                    )
                }
                when (val outcome = evaluate(index, attempt, result)) {
                    is AttemptOutcome.Accepted -> {
                        return ProcessAttemptsResult.Succeeded(
                            value = outcome.value,
                            attemptsUsed = attemptsUsed,
                        )
                    }

                    is AttemptOutcome.Retry -> {
                        if (outcome.errorDetail.isNotBlank()) {
                            lastError = outcome.errorDetail
                        }
                    }
                }
            }
            onAbortCleanup()
            return ProcessAttemptsResult.Exhausted(
                lastError = lastError,
                attemptsUsed = attemptsUsed,
            )
        } catch (ce: CancellationException) {
            onAbortCleanup()
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            onAbortCleanup()
            throw CancellationException("Operación cancelada.").apply { initCause(ie) }
        }
    }

    private fun checkNotCancelledBlocking(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Operación cancelada.")
        }
    }

    private suspend fun checkNotCancelledSuspend(isCancelled: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Operación cancelada.")
        }
    }

    private fun startOutputDrainThread(
        process: ManagedProcess,
        tailBuffer: BoundedTailByteBuffer,
    ): Thread = Thread(
        {
            try {
                tailBuffer.drainFrom(process.inputStream)
            } catch (_: Throwable) {
                // Stream closed or process terminated.
            }
        },
        "ffmpeg-output-reader",
    ).apply {
        isDaemon = true
        start()
    }

    private fun terminateProcess(
        process: ManagedProcess,
        readerThread: Thread,
        gracefulDestroyWaitMs: Long,
        pollIntervalMs: Long,
        nowMs: () -> Long,
        sleepMs: (Long) -> Unit,
    ) {
        runCatching { process.destroyGracefully() }
        val waitLimit = gracefulDestroyWaitMs.coerceAtLeast(0L)
        if (waitLimit > 0L && process.pollExitCode() == null) {
            val waitDeadline = nowMs() + waitLimit
            while (process.pollExitCode() == null) {
                val before = nowMs()
                val remaining = waitDeadline - before
                if (remaining <= 0L) break
                val step = minOf(pollIntervalMs.coerceAtLeast(1L), remaining)
                runCatching { sleepMs(step) }
                if (nowMs() <= before) break
            }
        }
        if (process.pollExitCode() == null) {
            runCatching { process.destroyForcibly() }
        }
        runCatching { process.closeStreams() }
        readerThread.interrupt()
        runCatching { readerThread.join(250L) }
    }

    private fun sleepBriefUninterruptibly(millis: Long) {
        if (millis <= 0L) return
        val wasInterrupted = Thread.interrupted()
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
