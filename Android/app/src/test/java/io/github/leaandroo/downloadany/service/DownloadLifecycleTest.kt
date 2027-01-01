package io.github.leaandroo.downloadany.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadLifecycleTest {

    private class FakeJob(val id: String) {
        var cancelCount: Int = 0
        fun cancel() {
            cancelCount++
        }
    }

    @Test
    fun staleFinallyFromPreviousProcessIdDoesNotClearNewSessionOrStopService() {
        val tracker = DownloadSessionTracker<FakeJob>()
        val job1 = FakeJob("job-1")
        val job2 = FakeJob("job-2")
        var serviceStopCalls = 0

        val session1 = tracker.tryStartSession("dl-1")
        assertNotNull(session1)
        assertTrue(tracker.attachJob(session1!!, job1) { it.cancel() })

        // Download 1 is cancelled (or ends its work) and starts slow temp cleanup
        val cancelled = tracker.cancelActive("Descarga cancelada.")
        assertNotNull(cancelled)
        assertEquals("dl-1", cancelled!!.processId)
        assertSame(job1, cancelled.job)

        // Before Download 1's finally finishes, Download 2 starts
        val session2 = tracker.tryStartSession("dl-2")
        assertNotNull(session2)
        assertTrue(tracker.attachJob(session2!!, job2) { it.cancel() })
        assertEquals("dl-2", tracker.currentProcessId)
        assertSame(job2, tracker.currentJob)
        assertFalse(session2.isCancelled)

        // Download 1's lagging finally runs after workDir.deleteRecursively()
        val shouldStopForSession1 = tracker.finishSession(session1)
        if (shouldStopForSession1) {
            serviceStopCalls++
        }

        assertFalse(shouldStopForSession1)
        assertEquals(0, serviceStopCalls)
        assertEquals("dl-2", tracker.currentProcessId)
        assertSame(job2, tracker.currentJob)
        assertTrue(tracker.isCurrent(session2))
        assertTrue(tracker.isCurrentProcess("dl-2"))
        assertFalse(tracker.isCurrent(session1))
        assertTrue(tracker.hasRunningSession())

        // Later, Download 2 finishes normally and DOES clear state and stop the service
        val shouldStopForSession2 = tracker.finishSession(session2)
        if (shouldStopForSession2) {
            serviceStopCalls++
        }

        assertTrue(shouldStopForSession2)
        assertEquals(1, serviceStopCalls)
        assertNull(tracker.currentProcessId)
        assertNull(tracker.currentJob)
        assertFalse(tracker.hasRunningSession())
    }

    @Test
    fun activeDownloadFinallyClearsProcessIdJobAndStopsService() {
        val tracker = DownloadSessionTracker<FakeJob>()
        val job = FakeJob("job-active")
        var serviceStopCalls = 0

        val session = tracker.tryStartSession("dl-active")
        assertNotNull(session)
        assertTrue(tracker.attachJob(session!!, job) { it.cancel() })
        assertEquals("dl-active", tracker.currentProcessId)
        assertSame(job, tracker.currentJob)
        assertTrue(tracker.hasRunningSession())

        // While active, a second concurrent start is rejected
        assertNull(tracker.tryStartSession("dl-duplicate"))

        // Active download finishes normally
        tracker.markWorkEnded(session)
        val shouldStop = tracker.finishSession(session)
        if (shouldStop) {
            serviceStopCalls++
        }

        assertTrue(shouldStop)
        assertEquals(1, serviceStopCalls)
        assertNull(tracker.currentProcessId)
        assertNull(tracker.currentJob)
        assertFalse(tracker.hasRunningSession())
    }

    @Test
    fun cancelActiveCapturesOnlyCurrentSessionAndDoesNotAffectReplacement() {
        val tracker = DownloadSessionTracker<FakeJob>()
        val job1 = FakeJob("job-1")
        val job2 = FakeJob("job-2")

        val session1 = tracker.tryStartSession("dl-1")!!
        tracker.attachJob(session1, job1) { it.cancel() }

        val cancelResult = tracker.cancelActive()
        assertNotNull(cancelResult)
        assertEquals("dl-1", cancelResult!!.processId)
        assertSame(job1, cancelResult.job)
        assertTrue(session1.isCancelled)

        // Start a replacement download before retry loop checks isCurrent
        val session2 = tracker.tryStartSession("dl-2")!!
        tracker.attachJob(session2, job2) { it.cancel() }

        assertFalse(tracker.isCurrent(session1))
        assertTrue(tracker.isCurrent(session2))
        assertFalse(session2.isCancelled)
        assertEquals(0, job2.cancelCount)
    }

    @Test
    fun attachJobAfterCancelImmediatelyCancelsJobAndPreservesReason() {
        val tracker = DownloadSessionTracker<FakeJob>()
        val job = FakeJob("late-job")

        val session = tracker.tryStartSession("dl-race")!!
        val cancelResult = tracker.cancelActive(FOREGROUND_TIMEOUT_CANCEL_REASON)
        assertNotNull(cancelResult)
        assertNull(cancelResult!!.job)
        assertEquals(FOREGROUND_TIMEOUT_CANCEL_REASON, cancelResult.reason)
        assertEquals(FOREGROUND_TIMEOUT_CANCEL_REASON, session.cancelReason)

        val attached = tracker.attachJob(session, job) { it.cancel() }
        assertFalse(attached)
        assertEquals(1, job.cancelCount)
    }

    @Test
    fun cancelActiveAfterMarkWorkEndedDoesNotClobberCompletedDownload() {
        val tracker = DownloadSessionTracker<FakeJob>()
        val job = FakeJob("done-job")

        val session = tracker.tryStartSession("dl-done")!!
        tracker.attachJob(session, job) { it.cancel() }
        tracker.markWorkEnded(session)

        assertNull(tracker.cancelActive("late cancel"))
        assertFalse(session.isCancelled)
        assertTrue(tracker.finishSession(session))
    }

    @Test
    fun onStartCommandWithActionCancelPromotesToForegroundBeforeStopping() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        controller.handleStartCommand(
            command = ForegroundServiceCommand.CANCEL,
            promoteForeground = {
                events.add("promoteForeground")
                true
            },
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
            startObserving = { events.add("startObserving") },
        )

        assertEquals(
            listOf("promoteForeground", "cancelDownload", "stopForegroundAndSelf"),
            events,
        )
        assertFalse(controller.isCurrentlyForeground)
        assertFalse(controller.isStopPending)
    }

    @Test
    fun onStartCommandWithActionStopPromotesToForegroundBeforeStopping() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        controller.handleStartCommand(
            command = ForegroundServiceCommand.STOP,
            promoteForeground = {
                events.add("promoteForeground")
                true
            },
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
            startObserving = { events.add("startObserving") },
        )

        assertEquals(
            listOf("promoteForeground", "stopForegroundAndSelf"),
            events,
        )
        assertFalse(controller.isCurrentlyForeground)
        assertFalse(controller.isStopPending)
    }

    @Test
    fun onStartCommandWithNullOrUnknownActionPromotesToForegroundBeforeStopping() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        controller.handleStartCommand(
            command = parseForegroundServiceCommand(null),
            promoteForeground = {
                events.add("promoteForeground")
                true
            },
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
            startObserving = { events.add("startObserving") },
        )

        assertEquals(
            listOf("promoteForeground", "stopForegroundAndSelf"),
            events,
        )
        assertFalse(controller.isCurrentlyForeground)
    }

    @Test
    fun stopBeforeOnStartCommandDefersStopServiceAndPromotesThenStopsImmediately() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        // DownloadEngine calls DownloadForegroundService.start()
        val gen = controller.requestStart()
        assertEquals(1L, gen)
        assertEquals(1, controller.pendingStartCount)

        // Download fails/finishes BEFORE Android invokes onStartCommand()
        val stopDecision = controller.requestStop()
        assertEquals(StopRequestDecision.DEFER_UNTIL_PROMOTED, stopDecision)
        assertTrue(controller.isStopPending)

        // Android now delivers onStartCommand(ACTION_START): must promote first, then immediately stop
        controller.handleStartCommand(
            command = ForegroundServiceCommand.START,
            promoteForeground = {
                events.add("promoteForeground")
                true
            },
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
            startObserving = { events.add("startObserving") },
        )

        assertEquals(
            listOf("promoteForeground", "stopForegroundAndSelf"),
            events,
        )
        assertEquals(0, controller.pendingStartCount)
        assertFalse(controller.isCurrentlyForeground)
        assertFalse(controller.isStopPending)
    }

    @Test
    fun stopDuringInFlightPromotionDefersStopServiceAndStopsRightAfterPromote() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        controller.requestStart()

        controller.handleStartCommand(
            command = ForegroundServiceCommand.START,
            promoteForeground = {
                events.add("promoteForeground")
                // Simulate another thread calling DownloadForegroundService.stop()
                // right while startForeground() is still executing.
                val stopDecision = controller.requestStop()
                assertEquals(StopRequestDecision.DEFER_UNTIL_PROMOTED, stopDecision)
                true
            },
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
            startObserving = { events.add("startObserving") },
        )

        assertEquals(
            listOf("promoteForeground", "stopForegroundAndSelf"),
            events,
        )
        assertFalse(controller.isCurrentlyForeground)
        assertFalse(controller.isStopPending)
    }

    @Test
    fun startDispatchFailureRollsBackPendingCountSoStopIsNoOp() {
        val controller = ForegroundServiceLifecycleController()

        val gen = controller.requestStart()
        assertEquals(1, controller.pendingStartCount)

        // Simulate ForegroundServiceStartNotAllowedException / SecurityException in start()
        controller.onStartDispatchFailed(gen)
        assertEquals(0, controller.pendingStartCount)
        assertEquals(StopRequestDecision.NO_OP, controller.requestStop())
    }

    @Test
    fun failedPromotionInOnStartCommandStopsCleanlyWithoutObserving() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        controller.requestStart()
        controller.handleStartCommand(
            command = ForegroundServiceCommand.START,
            promoteForeground = {
                events.add("promoteForegroundFailed")
                false
            },
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
            startObserving = { events.add("startObserving") },
        )

        assertEquals(
            listOf("promoteForegroundFailed", "stopForegroundAndSelf"),
            events,
        )
        assertFalse(controller.isCurrentlyForeground)
        assertEquals(0, controller.pendingStartCount)
    }

    @Test
    fun rapidRestartCancelsPendingStopAndKeepsNewDownloadRunning() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        // Download 1 starts and immediately stops before onStartCommand
        controller.requestStart()
        assertEquals(StopRequestDecision.DEFER_UNTIL_PROMOTED, controller.requestStop())

        // Download 2 starts before Download 1's onStartCommand runs
        controller.requestStart()
        assertEquals(2, controller.pendingStartCount)
        assertFalse(controller.isStopPending)

        // First onStartCommand arrives: must promote and keep running for Download 2
        controller.handleStartCommand(
            command = ForegroundServiceCommand.START,
            promoteForeground = {
                events.add("promote1")
                true
            },
            cancelDownload = { events.add("cancel1") },
            stopForegroundAndSelf = { events.add("stop1") },
            startObserving = { events.add("observe1") },
        )
        assertEquals(listOf("promote1", "observe1"), events)
        assertTrue(controller.isCurrentlyForeground)
        assertEquals(1, controller.pendingStartCount)
        // Observer must not stop while second start command is still pending
        assertFalse(controller.canStopFromObserver())

        // Second onStartCommand arrives
        controller.handleStartCommand(
            command = ForegroundServiceCommand.START,
            promoteForeground = {
                events.add("promote2")
                true
            },
            cancelDownload = { events.add("cancel2") },
            stopForegroundAndSelf = { events.add("stop2") },
            startObserving = { events.add("observe2") },
        )
        assertEquals(0, controller.pendingStartCount)
        assertTrue(controller.isCurrentlyForeground)
        assertTrue(controller.canStopFromObserver())

        // Now external stop() can safely call stopService()
        assertEquals(StopRequestDecision.STOP_SERVICE_NOW, controller.requestStop())
        controller.onServiceDestroyed()
        assertFalse(controller.isCurrentlyForeground)
        assertEquals(StopRequestDecision.NO_OP, controller.requestStop())
    }

    @Test
    fun onTimeoutCancelsDownloadAndStopsForegroundAndService() {
        val controller = ForegroundServiceLifecycleController()
        val events = mutableListOf<String>()

        controller.requestStart()
        controller.handleStartCommand(
            command = ForegroundServiceCommand.START,
            promoteForeground = { true },
            cancelDownload = {},
            stopForegroundAndSelf = {},
            startObserving = {},
        )
        assertTrue(controller.isCurrentlyForeground)

        controller.handleTimeout(
            cancelDownload = { events.add("cancelDownload") },
            stopForegroundAndSelf = { events.add("stopForegroundAndSelf") },
        )

        assertEquals(
            listOf("cancelDownload", "stopForegroundAndSelf"),
            events,
        )
        assertFalse(controller.isCurrentlyForeground)
        assertEquals(0, controller.pendingStartCount)
    }

    @Test
    fun parseForegroundServiceCommandMapsAllActions() {
        assertEquals(
            ForegroundServiceCommand.START,
            parseForegroundServiceCommand(FOREGROUND_ACTION_START),
        )
        assertEquals(
            ForegroundServiceCommand.CANCEL,
            parseForegroundServiceCommand(FOREGROUND_ACTION_CANCEL),
        )
        assertEquals(
            ForegroundServiceCommand.STOP,
            parseForegroundServiceCommand(FOREGROUND_ACTION_STOP),
        )
        assertEquals(
            ForegroundServiceCommand.UNKNOWN,
            parseForegroundServiceCommand(null),
        )
        assertEquals(
            ForegroundServiceCommand.UNKNOWN,
            parseForegroundServiceCommand("io.github.leaandroo.downloadany.action.OTHER"),
        )
    }

    @Test
    fun multiSessionTrackerIsolatesCancellationAndStopsServiceOnlyAfterLastSessionFinishes() {
        val tracker = DownloadSessionTracker<FakeJob>(defaultMaxConcurrent = 2)
        val job1 = FakeJob("job-1")
        val job2 = FakeJob("job-2")
        val job3 = FakeJob("job-3")

        val s1 = tracker.tryStartSession("dl-1", maxConcurrent = 2)
        val s2 = tracker.tryStartSession("dl-2", maxConcurrent = 2)
        assertNotNull(s1)
        assertNotNull(s2)
        assertTrue(tracker.attachJob(s1!!, job1) { it.cancel() })
        assertTrue(tracker.attachJob(s2!!, job2) { it.cancel() })
        assertEquals(2, tracker.runningCount())

        // Capacity reached: third concurrent start is rejected
        assertNull(tracker.tryStartSession("dl-3", maxConcurrent = 2))

        // Cancelling ONLY session 1 leaves session 2 completely intact
        val cancelled1 = tracker.cancelSession("dl-1", "Cancelado por el usuario")
        assertNotNull(cancelled1)
        assertEquals("dl-1", cancelled1!!.processId)
        assertSame(job1, cancelled1.job)
        assertTrue(s1.isCancelled)
        assertFalse(s2.isCancelled)
        assertTrue(tracker.isCurrent(s2))
        assertEquals(1, tracker.runningCount())

        // Slot freed immediately so session 3 can start while session 1 cleans up
        val s3 = tracker.tryStartSession("dl-3", maxConcurrent = 2)
        assertNotNull(s3)
        assertTrue(tracker.attachJob(s3!!, job3) { it.cancel() })
        assertEquals(2, tracker.runningCount())

        // Late finally for session 1 must NOT stop foreground service
        assertFalse(tracker.finishSession(s1))
        assertTrue(tracker.isCurrent(s2))
        assertTrue(tracker.isCurrent(s3))

        // Finishing session 2 leaves session 3 running -> still must NOT stop service
        assertFalse(tracker.finishSession(s2))
        assertTrue(tracker.isCurrent(s3))
        assertTrue(tracker.hasRunningSession())

        // Finishing last active session 3 -> NOW safe to stop service
        assertTrue(tracker.finishSession(s3))
        assertFalse(tracker.hasRunningSession())
        assertEquals(0, tracker.runningCount())
    }
}
