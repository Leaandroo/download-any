package io.github.leaandroo.downloadany.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPlayerLifecycleGuardTest {

    private class FakePlayer(
        val id: String,
        val failClearListeners: Throwable? = null,
        val failStop: Throwable? = null,
        val failReset: Throwable? = null,
    ) {
        val events = mutableListOf<String>()
        var clearListenersCount = 0
        var stopCount = 0
        var resetCount = 0
        var releaseCount = 0
        var startCount = 0

        fun start() {
            startCount++
            events.add("start")
        }
    }

    private class FakeAdapter : MediaPlayerAdapter<FakePlayer> {
        override fun clearListeners(player: FakePlayer) {
            player.clearListenersCount++
            player.events.add("clearListeners")
            player.failClearListeners?.let { throw it }
        }

        override fun stop(player: FakePlayer) {
            player.stopCount++
            player.events.add("stop")
            player.failStop?.let { throw it }
        }

        override fun reset(player: FakePlayer) {
            player.resetCount++
            player.events.add("reset")
            player.failReset?.let { throw it }
        }

        override fun release(player: FakePlayer) {
            player.releaseCount++
            player.events.add("release")
        }
    }

    @Test
    fun releaseIsCalledEvenWhenStopThrowsIllegalStateException() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val player = FakePlayer(
            id = "preparing",
            failStop = IllegalStateException("stop() called in Preparing state"),
        )

        val token = guard.attach(player)
        assertNotEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, token)

        guard.releaseCurrent()

        assertEquals(1, player.clearListenersCount)
        assertEquals(1, player.stopCount)
        assertEquals(1, player.resetCount)
        assertEquals(1, player.releaseCount)
        assertEquals(listOf("clearListeners", "stop", "reset", "release"), player.events)
        assertEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, guard.currentToken)
    }

    @Test
    fun releaseIsCalledEvenWhenStopAndResetBothThrow() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val player = FakePlayer(
            id = "errored",
            failClearListeners = IllegalStateException("listener teardown failed"),
            failStop = IllegalStateException("stop failed"),
            failReset = RuntimeException("reset failed"),
        )

        guard.attach(player)
        guard.dispose()

        assertEquals(1, player.clearListenersCount)
        assertEquals(1, player.stopCount)
        assertEquals(1, player.resetCount)
        assertEquals(1, player.releaseCount)
        assertTrue(guard.isDisposed)
    }

    @Test
    fun disposeIsIdempotentAndNeverReleasesSamePlayerTwice() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val player = FakePlayer(id = "single")

        guard.attach(player)
        guard.dispose()
        guard.dispose()
        guard.releaseCurrent()

        assertEquals(1, player.releaseCount)
        assertTrue(guard.isDisposed)
        assertEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, guard.currentToken)
    }

    @Test
    fun lateOnPreparedAfterDisposeNeverStartsAndDoesNotDoubleReleaseAttachedPlayer() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val player = FakePlayer(
            id = "attached-before-dispose",
            failStop = IllegalStateException("still preparing"),
        )

        val token = guard.attach(player)
        guard.dispose()

        var readyInvoked = false
        val accepted = guard.onPrepared(token, player) { ready ->
            readyInvoked = true
            ready.start()
        }

        assertFalse(accepted)
        assertFalse(readyInvoked)
        assertEquals(0, player.startCount)
        assertEquals(1, player.releaseCount)
    }

    @Test
    fun lateOnPreparedAfterDisposeImmediatelyReleasesUntrackedPlayerAndNeverStarts() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val orphan = FakePlayer(
            id = "orphan-after-dispose",
            failStop = IllegalStateException("never started"),
        )

        guard.dispose()

        var readyInvoked = false
        val accepted = guard.onPrepared(token = 99L, player = orphan) { ready ->
            readyInvoked = true
            ready.start()
        }

        assertFalse(accepted)
        assertFalse(readyInvoked)
        assertEquals(0, orphan.startCount)
        assertEquals(1, orphan.releaseCount)

        // A second stale callback for the same orphan must remain idempotent
        val acceptedAgain = guard.onPrepared(token = 99L, player = orphan) { ready ->
            readyInvoked = true
            ready.start()
        }
        assertFalse(acceptedAgain)
        assertFalse(readyInvoked)
        assertEquals(1, orphan.releaseCount)
    }

    @Test
    fun attachAfterDisposeImmediatelyReleasesIncomingPlayer() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val latePlayer = FakePlayer(id = "late-attach")

        guard.dispose()
        val token = guard.attach(latePlayer)

        assertEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, token)
        assertEquals(1, latePlayer.releaseCount)
    }

    @Test
    fun replacingActivePlayerReleasesPreviousAndIgnoresStaleOnPreparedWithoutAffectingNewPlayer() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val oldPlayer = FakePlayer(
            id = "old",
            failStop = IllegalStateException("still preparing"),
        )
        val newPlayer = FakePlayer(id = "new")
        val untrackedStale = FakePlayer(id = "untracked-stale")

        val oldToken = guard.attach(oldPlayer)
        val newToken = guard.attach(newPlayer)

        assertTrue(newToken > oldToken)
        assertEquals(1, oldPlayer.releaseCount)
        assertEquals(0, newPlayer.releaseCount)

        // Stale callback from replaced player must not start or affect newPlayer
        var oldReadyCalled = false
        val oldAccepted = guard.onPrepared(oldToken, oldPlayer) {
            oldReadyCalled = true
            it.start()
        }
        assertFalse(oldAccepted)
        assertFalse(oldReadyCalled)
        assertEquals(0, oldPlayer.startCount)
        assertEquals(1, oldPlayer.releaseCount)
        assertEquals(0, newPlayer.releaseCount)
        assertTrue(guard.isTokenActive(newToken))

        // Stale callback carrying an untracked player instance must release it immediately
        val untrackedAccepted = guard.onPrepared(oldToken, untrackedStale) {
            it.start()
        }
        assertFalse(untrackedAccepted)
        assertEquals(0, untrackedStale.startCount)
        assertEquals(1, untrackedStale.releaseCount)
        assertEquals(0, newPlayer.releaseCount)

        // Active callback for newPlayer runs normally
        val newAccepted = guard.onPrepared(newToken, newPlayer) {
            it.start()
        }
        assertTrue(newAccepted)
        assertEquals(1, newPlayer.startCount)
        assertEquals(0, newPlayer.releaseCount)
    }

    @Test
    fun staleOnErrorDoesNotAffectNewPlayerWhileActiveOnErrorReleasesCurrent() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val oldPlayer = FakePlayer(id = "old")
        val newPlayer = FakePlayer(id = "new")

        val oldToken = guard.attach(oldPlayer)
        val newToken = guard.attach(newPlayer)

        var staleErrorHandled = false
        assertFalse(
            guard.onError(oldToken, oldPlayer) { staleErrorHandled = true },
        )
        assertFalse(staleErrorHandled)
        assertEquals(0, newPlayer.releaseCount)
        assertTrue(guard.isTokenActive(newToken))

        var activeErrorHandled = false
        assertTrue(
            guard.onError(newToken, newPlayer) { activeErrorHandled = true },
        )
        assertTrue(activeErrorHandled)
        assertEquals(1, newPlayer.releaseCount)
        assertFalse(guard.isTokenActive(newToken))
    }

    @Test
    fun preparationFailureImmediatelyReleasesCreatedPlayerAndKeepsGuardReusable() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val failingPlayer = FakePlayer(
            id = "failing-prepare",
            failStop = IllegalStateException("stop invalid after setDataSource failure"),
        )
        var capturedError: Throwable? = null

        val failedToken = guard.prepare(
            create = { failingPlayer },
            configure = { _, _ ->
                throw IllegalArgumentException("Unreadable data source")
            },
            onFailure = { capturedError = it },
        )

        assertEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, failedToken)
        assertTrue(capturedError is IllegalArgumentException)
        assertEquals(1, failingPlayer.releaseCount)
        assertFalse(guard.isDisposed)
        assertEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, guard.currentToken)

        // Guard remains reusable for a subsequent valid preview session
        val healthyPlayer = FakePlayer(id = "healthy")
        val healthyToken = guard.prepare(
            create = { healthyPlayer },
            configure = { _, _ -> },
        )
        assertNotEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, healthyToken)
        assertTrue(guard.onPrepared(healthyToken, healthyPlayer) { it.start() })
        assertEquals(1, healthyPlayer.startCount)
        assertEquals(0, healthyPlayer.releaseCount)
    }

    @Test
    fun failureInsideOnPreparedCallbackReleasesPlayerAndReportsError() {
        val guard = MediaPlayerLifecycleGuard(FakeAdapter())
        val player = FakePlayer(id = "bad-start")
        val token = guard.attach(player)
        var failed = false

        val accepted = guard.onPrepared(
            token = token,
            player = player,
            onFailure = { failed = true },
        ) {
            throw IllegalStateException("start failed")
        }

        assertFalse(accepted)
        assertTrue(failed)
        assertEquals(1, player.releaseCount)
        assertFalse(guard.isTokenActive(token))
    }
}
