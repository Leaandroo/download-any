package io.github.leaandroo.downloadany.service

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val FOREGROUND_ACTION_START = "io.github.leaandroo.downloadany.action.START"
internal const val FOREGROUND_ACTION_CANCEL = "io.github.leaandroo.downloadany.action.CANCEL"
internal const val FOREGROUND_ACTION_STOP = "io.github.leaandroo.downloadany.action.STOP"

internal const val FOREGROUND_TIMEOUT_CANCEL_REASON =
    "La descarga superó el límite de tiempo en segundo plano de Android y fue cancelada."

internal enum class ForegroundServiceCommand {
    START,
    CANCEL,
    STOP,
    UNKNOWN,
}

internal fun parseForegroundServiceCommand(action: String?): ForegroundServiceCommand = when (action) {
    FOREGROUND_ACTION_START -> ForegroundServiceCommand.START
    FOREGROUND_ACTION_CANCEL -> ForegroundServiceCommand.CANCEL
    FOREGROUND_ACTION_STOP -> ForegroundServiceCommand.STOP
    else -> ForegroundServiceCommand.UNKNOWN
}

internal enum class StopRequestDecision {
    /** No service is active and no start command is pending. */
    NO_OP,

    /**
     * At least one `startForegroundService()` or in-flight `startForeground()`
     * promotion has not completed yet. Do not call `stopService()` yet; let
     * `onStartCommand` / promotion completion promote first and then stop
     * cleanly to avoid `ForegroundServiceDidNotStartInTimeException`.
     */
    DEFER_UNTIL_PROMOTED,

    /**
     * Service is alive with no unfulfilled foreground start promise in flight;
     * safe to invoke `stopService()`.
     */
    STOP_SERVICE_NOW,
}

internal data class StartCommandPlan(
    val shouldPromoteForeground: Boolean,
    val shouldCancelDownload: Boolean,
    val shouldStopAfterPromote: Boolean,
    val shouldObserveEngine: Boolean,
)

internal enum class PostPromotionDecision {
    CONTINUE_RUNNING,
    STOP_NOW,
}

internal data class TimeoutPlan(
    val shouldCancelDownload: Boolean,
    val shouldStopForeground: Boolean,
    val shouldStopSelf: Boolean,
)

/**
 * Pure, thread-safe state machine coordinating [DownloadForegroundService]
 * start/stop/promotion/timeout transitions across threads without risking
 * `ForegroundServiceDidNotStartInTimeException` on Android 8-15.
 */
internal class ForegroundServiceLifecycleController {
    private val lock = Any()
    private var generation: Long = 0L
    private var pendingStartCommands: Int = 0
    private var inFlightPromotions: Int = 0
    private var isServiceCreated: Boolean = false
    private var isForeground: Boolean = false
    private var stopRequested: Boolean = false

    val isCurrentlyForeground: Boolean
        get() = synchronized(lock) { isForeground }

    val pendingStartCount: Int
        get() = synchronized(lock) { pendingStartCommands }

    val isStopPending: Boolean
        get() = synchronized(lock) { stopRequested }

    /**
     * Records an outgoing `ContextCompat.startForegroundService()` call and
     * returns a monotonically increasing generation token.
     */
    fun requestStart(): Long = synchronized(lock) {
        generation += 1L
        stopRequested = false
        pendingStartCommands += 1
        generation
    }

    /**
     * Rolls back a pending start recorded by [requestStart] if
     * `startForegroundService()` threw before reaching the OS.
     */
    fun onStartDispatchFailed(startGeneration: Long) {
        synchronized(lock) {
            pendingStartCommands = (pendingStartCommands - 1).coerceAtLeast(0)
            if (startGeneration == generation && pendingStartCommands == 0 && !isForeground) {
                stopRequested = false
            }
        }
    }

    /**
     * Decides how an external `DownloadForegroundService.stop(context)` call
     * should proceed.
     */
    fun requestStop(): StopRequestDecision = synchronized(lock) {
        if (pendingStartCommands > 0 || inFlightPromotions > 0) {
            stopRequested = true
            StopRequestDecision.DEFER_UNTIL_PROMOTED
        } else if (isForeground || isServiceCreated) {
            stopRequested = true
            StopRequestDecision.STOP_SERVICE_NOW
        } else {
            stopRequested = false
            StopRequestDecision.NO_OP
        }
    }

    fun onServiceCreated() {
        synchronized(lock) {
            isServiceCreated = true
        }
    }

    fun onStartCommand(command: ForegroundServiceCommand): StartCommandPlan = synchronized(lock) {
        isServiceCreated = true
        when (command) {
            ForegroundServiceCommand.START -> {
                pendingStartCommands = (pendingStartCommands - 1).coerceAtLeast(0)
                val mustStop = stopRequested
                inFlightPromotions += 1
                StartCommandPlan(
                    shouldPromoteForeground = true,
                    shouldCancelDownload = false,
                    shouldStopAfterPromote = mustStop,
                    shouldObserveEngine = !mustStop,
                )
            }

            ForegroundServiceCommand.CANCEL -> {
                stopRequested = true
                val needsPromote = !isForeground || pendingStartCommands > 0
                if (needsPromote) {
                    inFlightPromotions += 1
                }
                StartCommandPlan(
                    shouldPromoteForeground = needsPromote,
                    shouldCancelDownload = true,
                    shouldStopAfterPromote = true,
                    shouldObserveEngine = false,
                )
            }

            ForegroundServiceCommand.STOP -> {
                stopRequested = true
                val needsPromote = !isForeground || pendingStartCommands > 0
                if (needsPromote) {
                    inFlightPromotions += 1
                }
                StartCommandPlan(
                    shouldPromoteForeground = needsPromote,
                    shouldCancelDownload = false,
                    shouldStopAfterPromote = true,
                    shouldObserveEngine = false,
                )
            }

            ForegroundServiceCommand.UNKNOWN -> {
                stopRequested = true
                val needsPromote = !isForeground || pendingStartCommands > 0
                if (needsPromote) {
                    inFlightPromotions += 1
                }
                StartCommandPlan(
                    shouldPromoteForeground = needsPromote,
                    shouldCancelDownload = false,
                    shouldStopAfterPromote = true,
                    shouldObserveEngine = false,
                )
            }
        }
    }

    fun onForegroundPromotionResult(
        promoted: Boolean,
        planRequiresStop: Boolean,
    ): PostPromotionDecision = synchronized(lock) {
        inFlightPromotions = (inFlightPromotions - 1).coerceAtLeast(0)
        if (promoted) {
            isForeground = true
        }
        if (!promoted || planRequiresStop || stopRequested) {
            PostPromotionDecision.STOP_NOW
        } else {
            PostPromotionDecision.CONTINUE_RUNNING
        }
    }

    fun handleStartCommand(
        command: ForegroundServiceCommand,
        promoteForeground: () -> Boolean,
        cancelDownload: () -> Unit,
        stopForegroundAndSelf: () -> Unit,
        startObserving: () -> Unit,
    ) {
        val plan = onStartCommand(command)
        if (plan.shouldPromoteForeground) {
            val promoted = promoteForeground()
            if (plan.shouldCancelDownload) {
                cancelDownload()
            }
            when (onForegroundPromotionResult(promoted, plan.shouldStopAfterPromote)) {
                PostPromotionDecision.STOP_NOW -> {
                    onStoppingSelf()
                    stopForegroundAndSelf()
                }

                PostPromotionDecision.CONTINUE_RUNNING -> {
                    if (plan.shouldObserveEngine) {
                        startObserving()
                    }
                }
            }
        } else {
            if (plan.shouldCancelDownload) {
                cancelDownload()
            }
            if (plan.shouldStopAfterPromote) {
                onStoppingSelf()
                stopForegroundAndSelf()
            } else if (plan.shouldObserveEngine) {
                startObserving()
            }
        }
    }

    fun canStopFromObserver(): Boolean = synchronized(lock) {
        pendingStartCommands == 0 && inFlightPromotions == 0
    }

    fun onStoppingSelf() {
        synchronized(lock) {
            isForeground = false
            if (pendingStartCommands == 0 && inFlightPromotions == 0) {
                stopRequested = false
            }
        }
    }

    fun onTimeout(): TimeoutPlan = synchronized(lock) {
        stopRequested = true
        isForeground = false
        pendingStartCommands = 0
        inFlightPromotions = 0
        TimeoutPlan(
            shouldCancelDownload = true,
            shouldStopForeground = true,
            shouldStopSelf = true,
        )
    }

    fun handleTimeout(
        cancelDownload: () -> Unit,
        stopForegroundAndSelf: () -> Unit,
    ) {
        val plan = onTimeout()
        if (plan.shouldCancelDownload) {
            cancelDownload()
        }
        if (plan.shouldStopForeground || plan.shouldStopSelf) {
            stopForegroundAndSelf()
        }
    }

    fun onServiceDestroyed() {
        synchronized(lock) {
            isServiceCreated = false
            isForeground = false
            inFlightPromotions = 0
            if (pendingStartCommands == 0) {
                stopRequested = false
            }
        }
    }
}

/**
 * Per-download execution token owned by [DownloadEngine].
 * Isolates cancellation state and `processId` identity so a late `finally` or
 * stale callback from an older download can never interfere with a newer one.
 */
internal class DownloadSession<J : Any>(
    val processId: String,
) {
    private val cancelledFlag = AtomicBoolean(false)
    private val finishedFlag = AtomicBoolean(false)
    private val cancelReasonRef = AtomicReference<String?>(null)

    @Volatile
    internal var job: J? = null

    val isCancelled: Boolean
        get() = cancelledFlag.get()

    val isFinished: Boolean
        get() = finishedFlag.get()

    val cancelReason: String?
        get() = cancelReasonRef.get()

    internal fun markCancelled(reason: String?) {
        if (!reason.isNullOrBlank()) {
            cancelReasonRef.compareAndSet(null, reason)
        }
        cancelledFlag.set(true)
    }

    internal fun markFinished() {
        finishedFlag.set(true)
    }
}

internal data class CancelSessionResult<J : Any>(
    val session: DownloadSession<J>,
    val processId: String,
    val job: J?,
    val reason: String?,
)

/**
 * Thread-safe registry for active [DownloadSession]s with configurable concurrency.
 * Isolates every download by `processId` / session instance so cancelling or
 * finishing one item never interferes with sibling downloads.
 */
internal class DownloadSessionTracker<J : Any>(
    private val defaultMaxConcurrent: Int = 1,
) {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, DownloadSession<J>>()
    private var lastStartedProcessId: String? = null

    val currentProcessId: String?
        get() = synchronized(lock) {
            sessions[lastStartedProcessId]?.processId ?: sessions.values.lastOrNull()?.processId
        }

    val currentJob: J?
        get() = synchronized(lock) {
            sessions[lastStartedProcessId]?.job ?: sessions.values.lastOrNull()?.job
        }

    fun runningCount(): Int = synchronized(lock) {
        sessions.values.count { !it.isCancelled && !it.isFinished }
    }

    fun hasRunningSession(): Boolean = synchronized(lock) {
        sessions.values.any { !it.isCancelled && !it.isFinished }
    }

    /**
     * Starts a new session if live (non-cancelled, non-finished) sessions are
     * below [maxConcurrent]. Prunes already-cancelled or finished sessions first
     * so a replacement download can start immediately while an older one cleans
     * up its temp directory in `finally`.
     */
    fun tryStartSession(
        processId: String,
        maxConcurrent: Int = defaultMaxConcurrent,
    ): DownloadSession<J>? = synchronized(lock) {
        val limit = maxConcurrent.coerceAtLeast(1)
        val iter = sessions.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (entry.isCancelled || entry.isFinished) {
                iter.remove()
            }
        }
        if (sessions.size >= limit || sessions.containsKey(processId)) {
            return null
        }
        val created = DownloadSession<J>(processId)
        sessions[processId] = created
        lastStartedProcessId = processId
        created
    }

    /**
     * Attaches [job] to [session]. If [session] was already cancelled or
     * replaced before [job] was attached, invokes [onAlreadyCancelled] with
     * [job] and returns `false`.
     */
    fun attachJob(
        session: DownloadSession<J>,
        job: J,
        onAlreadyCancelled: (J) -> Unit = {},
    ): Boolean {
        val cancelImmediately = synchronized(lock) {
            session.job = job
            session.isCancelled || sessions[session.processId] !== session
        }
        if (cancelImmediately) {
            onAlreadyCancelled(job)
            return false
        }
        return true
    }

    fun isCurrent(session: DownloadSession<J>): Boolean = synchronized(lock) {
        sessions[session.processId] === session
    }

    fun isCurrentProcess(processId: String): Boolean = synchronized(lock) {
        sessions.containsKey(processId)
    }

    /**
     * Marks [session] as having completed its work (e.g. before slow temp-dir
     * cleanup in `finally`) so a subsequent download can start immediately.
     */
    fun markWorkEnded(session: DownloadSession<J>) {
        synchronized(lock) {
            session.markFinished()
        }
    }

    /**
     * Cancels a specific active non-finished session by [processId] without
     * affecting any sibling sessions.
     */
    fun cancelSession(
        processId: String,
        reason: String? = null,
    ): CancelSessionResult<J>? = synchronized(lock) {
        val target = sessions[processId] ?: return null
        if (target.isFinished) return null
        target.markCancelled(reason)
        CancelSessionResult(
            session = target,
            processId = target.processId,
            job = target.job,
            reason = target.cancelReason,
        )
    }

    /**
     * Cancels the most recent active non-finished session and returns a snapshot
     * of its `processId`, `job`, and `reason`, or `null` if none is cancellable.
     */
    fun cancelActive(reason: String? = null): CancelSessionResult<J>? = synchronized(lock) {
        val current = sessions[lastStartedProcessId]?.takeIf { !it.isFinished }
            ?: sessions.values.lastOrNull { !it.isFinished }
            ?: return null
        current.markCancelled(reason)
        CancelSessionResult(
            session = current,
            processId = current.processId,
            job = current.job,
            reason = current.cancelReason,
        )
    }

    /**
     * Cancels every active non-finished session and returns their snapshots.
     */
    fun cancelAllActive(reason: String? = null): List<CancelSessionResult<J>> = synchronized(lock) {
        val cancelled = mutableListOf<CancelSessionResult<J>>()
        for (session in sessions.values) {
            if (!session.isFinished) {
                session.markCancelled(reason)
                cancelled.add(
                    CancelSessionResult(
                        session = session,
                        processId = session.processId,
                        job = session.job,
                        reason = session.cancelReason,
                    ),
                )
            }
        }
        cancelled
    }

    /**
     * Finalizes [session] from a `finally` block.
     *
     * Removes ONLY [session] if it still owns its slot, and returns `true` ONLY
     * when [session] was removed AND no other sessions remain tracked so the
     * caller does not stop the foreground service while sibling downloads run.
     */
    fun finishSession(session: DownloadSession<J>): Boolean = synchronized(lock) {
        session.markFinished()
        val removed = if (sessions[session.processId] === session) {
            sessions.remove(session.processId)
            true
        } else {
            false
        }
        if (lastStartedProcessId == session.processId) {
            lastStartedProcessId = sessions.values.lastOrNull()?.processId
        }
        removed && sessions.isEmpty()
    }
}
