package io.github.leaandroo.downloadany.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DebouncedSettingSaverTest {

    @Test
    fun rapidKeystrokesCoalesceIntoSingleSaveAfterDebounceDelay() = runBlocking {
        val saver = DebouncedSettingSaver(initialValue = "", debounceMillis = 150L)
        val persisted = mutableListOf<String>()

        var pendingJob: Job? = null
        for (step in listOf("5", "5M", "5M ")) {
            saver.onDraftChanged(step)
            pendingJob?.cancel()
            pendingJob = launch {
                saver.awaitAndPersist { persisted.add(it) }
            }
            delay(10L)
        }

        // Before the 150ms debounce elapses, nothing should have been persisted yet.
        assertTrue(persisted.isEmpty())
        assertTrue(saver.hasPendingChanges)

        pendingJob?.join()

        assertEquals(listOf("5M "), persisted)
        assertFalse(saver.hasPendingChanges)
    }

    @Test
    fun flushOnDisposePersistsUnsavedDraftImmediatelyWhenCancelledBeforeDebounce() = runBlocking {
        val saver = DebouncedSettingSaver(initialValue = "es,en", debounceMillis = 350L)
        val persisted = mutableListOf<String>()

        saver.onDraftChanged("es,en,pt")
        val debounceJob = launch {
            saver.awaitAndPersist { persisted.add(it) }
        }
        delay(20L)

        // Simulate user switching tabs / leaving Settings before 350ms elapses.
        debounceJob.cancel()
        debounceJob.join()
        assertTrue(persisted.isEmpty())
        assertTrue(saver.hasPendingChanges)

        val flushed = saver.flushIfDirty { persisted.add(it) }

        assertTrue(flushed)
        assertEquals(listOf("es,en,pt"), persisted)
        assertFalse(saver.hasPendingChanges)
    }

    @Test
    fun flushOnDisposeDoesNotDuplicatePersistAfterDebounceAlreadySaved() = runBlocking {
        val saver = DebouncedSettingSaver(initialValue = "", debounceMillis = 30L)
        val persisted = mutableListOf<String>()

        saver.onDraftChanged("--no-mtime")
        val savedByDebounce = saver.awaitAndPersist { persisted.add(it) }

        assertTrue(savedByDebounce)
        assertEquals(listOf("--no-mtime"), persisted)
        assertFalse(saver.hasPendingChanges)

        val flushedOnDispose = saver.flushIfDirty { persisted.add(it) }

        assertFalse(flushedOnDispose)
        assertEquals(listOf("--no-mtime"), persisted)
    }

    @Test
    fun revertingBackToPersistedValueProducesZeroWrites() = runBlocking {
        val saver = DebouncedSettingSaver(initialValue = "es,en", debounceMillis = 30L)
        val persisted = mutableListOf<String>()

        saver.onDraftChanged("es,en,fr")
        assertTrue(saver.hasPendingChanges)

        saver.onDraftChanged("es,en")
        assertFalse(saver.hasPendingChanges)

        assertFalse(saver.awaitAndPersist { persisted.add(it) })
        assertFalse(saver.flushIfDirty { persisted.add(it) })
        assertTrue(persisted.isEmpty())
    }

    @Test
    fun syncExternalValueIgnoresOwnPersistedEchoAndPreservesNewerKeystrokes() {
        val saver = DebouncedSettingSaver(initialValue = "", debounceMillis = 350L)
        val persisted = mutableListOf<String>()

        saver.onDraftChanged("5")
        assertTrue(saver.flushIfDirty { persisted.add(it) })
        assertEquals(listOf("5"), persisted)

        // User types the next character before the upstream StateFlow echo of "5" recomposes.
        saver.onDraftChanged("5M")
        assertTrue(saver.hasPendingChanges)

        val reconciled = saver.syncExternalValue("5")

        assertEquals("5M", reconciled)
        assertEquals("5M", saver.draftValue)
        assertTrue(saver.hasPendingChanges)

        assertTrue(saver.flushIfDirty { persisted.add(it) })
        assertEquals(listOf("5", "5M"), persisted)
    }

    @Test
    fun syncExternalValueAppliesGenuineExternalChangeAndClearsPendingState() {
        val saver = DebouncedSettingSaver(initialValue = "old", debounceMillis = 350L)

        saver.onDraftChanged("local-unsaved")
        assertTrue(saver.hasPendingChanges)

        val reconciled = saver.syncExternalValue("external-reset")

        assertEquals("external-reset", reconciled)
        assertEquals("external-reset", saver.draftValue)
        assertFalse(saver.hasPendingChanges)
    }

    @Test
    fun persistFailureKeepsDraftDirtyForRetryOnDispose() {
        val saver = DebouncedSettingSaver(initialValue = "", debounceMillis = 350L)
        saver.onDraftChanged("10M")

        try {
            saver.flushIfDirty { throw IllegalStateException("disk full") }
            fail("Expected exception to propagate")
        } catch (_: IllegalStateException) {
            // Expected
        }

        assertTrue(saver.hasPendingChanges)

        val retried = mutableListOf<String>()
        assertTrue(saver.flushIfDirty { retried.add(it) })
        assertEquals(listOf("10M"), retried)
        assertFalse(saver.hasPendingChanges)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeDebounceMillisIsRejected() {
        DebouncedSettingSaver(initialValue = "", debounceMillis = -1L)
    }

    @Test
    fun awaitAndPersistSkipsWriteIfDraftChangedWhileWaitingWithoutCancellation() = runBlocking {
        val saver = DebouncedSettingSaver(initialValue = "", debounceMillis = 50L)
        val persisted = mutableListOf<String>()

        saver.onDraftChanged("first")
        val firstAttempt = launch {
            val saved = saver.awaitAndPersist { persisted.add(it) }
            assertFalse(saved)
        }
        delay(15L)
        saver.onDraftChanged("second")
        firstAttempt.join()

        assertTrue(persisted.isEmpty())
        assertTrue(saver.hasPendingChanges)
        assertTrue(saver.flushIfDirty { persisted.add(it) })
        assertEquals(listOf("second"), persisted)
    }

    @Test
    fun prepareAsyncWithLifecycleGuardAppliesLatestMuteStateAndSupportsDisposeInFlight() {
        class FakeAsyncPlayer {
            val events = mutableListOf<String>()
            var preparedListener: ((FakeAsyncPlayer) -> Unit)? = null
            var errorListener: ((FakeAsyncPlayer) -> Boolean)? = null
            var lastVolume: Float = -1f
            var started = false
            var released = false

            fun setVolume(left: Float, right: Float) {
                lastVolume = (left + right) / 2f
                events.add("setVolume($lastVolume)")
            }

            fun prepareAsync() {
                assertTrue(
                    "onPrepared must be registered before prepareAsync()",
                    preparedListener != null,
                )
                assertTrue(
                    "onError must be registered before prepareAsync()",
                    errorListener != null,
                )
                events.add("prepareAsync")
            }

            fun start() {
                started = true
                events.add("start")
            }
        }

        val adapter = object : MediaPlayerAdapter<FakeAsyncPlayer> {
            override fun clearListeners(player: FakeAsyncPlayer) {
                player.preparedListener = null
                player.errorListener = null
            }

            override fun stop(player: FakeAsyncPlayer) {
                if (!player.started) {
                    throw IllegalStateException("stop() called while preparing")
                }
            }

            override fun reset(player: FakeAsyncPlayer) = Unit

            override fun release(player: FakeAsyncPlayer) {
                player.released = true
                player.events.add("release")
            }
        }

        // Case 1: Mute toggled while prepareAsync() is in flight -> onPrepared applies muted volume.
        val guard1 = MediaPlayerLifecycleGuard(adapter)
        val player1 = FakeAsyncPlayer()
        var isMuted = false
        var isPrepared = false

        val token1 = guard1.prepare(
            create = { player1 },
            configure = { token, mp ->
                mp.setVolume(1f, 1f)
                mp.errorListener = { failed ->
                    guard1.onError(token, failed) { isPrepared = false }
                    true
                }
                mp.preparedListener = { readyMp ->
                    guard1.onPrepared(token, readyMp, onFailure = { isPrepared = false }) { ready ->
                        isPrepared = true
                        val vol = if (isMuted) 0f else 1f
                        ready.setVolume(vol, vol)
                        ready.start()
                    }
                }
                mp.prepareAsync()
            },
        )
        assertNotEquals(MediaPlayerLifecycleGuard.INVALID_TOKEN, token1)
        assertFalse(isPrepared)
        assertFalse(player1.started)

        // User mutes before async prepare finishes.
        isMuted = true
        player1.preparedListener?.invoke(player1)

        assertTrue(isPrepared)
        assertTrue(player1.started)
        assertEquals(0f, player1.lastVolume, 0.0001f)
        assertFalse(player1.released)
        guard1.dispose()
        assertTrue(player1.released)

        // Case 2: Dialog dismissed while prepareAsync() is in flight -> late onPrepared never starts.
        val guard2 = MediaPlayerLifecycleGuard(adapter)
        val player2 = FakeAsyncPlayer()
        var lateCallback: ((FakeAsyncPlayer) -> Unit)? = null
        guard2.prepare(
            create = { player2 },
            configure = { token, mp ->
                mp.errorListener = { failed ->
                    guard2.onError(token, failed)
                    true
                }
                val listener: (FakeAsyncPlayer) -> Unit = { readyMp ->
                    guard2.onPrepared(token, readyMp) { ready ->
                        ready.start()
                    }
                }
                mp.preparedListener = listener
                lateCallback = listener
                mp.prepareAsync()
            },
        )

        guard2.dispose()
        assertTrue(player2.released)

        // Simulate queued Main-looper onPrepared arriving after dispose()
        lateCallback?.invoke(player2)
        assertFalse(player2.started)
    }
}
