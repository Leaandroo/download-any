package io.github.leaandroo.downloadany.ui

import android.media.MediaPlayer
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight lifecycle adapter for a media player implementation.
 * Kept free of Android runtime calls so [MediaPlayerLifecycleGuard] can be
 * tested directly on the JVM with JUnit 4 without Robolectric.
 */
interface MediaPlayerAdapter<T : Any> {
    fun clearListeners(player: T)
    fun stop(player: T)
    fun reset(player: T)
    fun release(player: T)
}

/**
 * Guards the lifecycle of a single active media player instance:
 * - Clears listeners and invokes `stop()`, `reset()`, and `release()` in
 *   independent `runCatching` blocks so `release()` is always called even when
 *   `stop()` or `reset()` throw `IllegalStateException`.
 * - Tracks released instances so every player is released at most once
 *   (idempotent `releaseCurrent()` and `dispose()`).
 * - Uses a monotonic generation token and a `disposed` flag so late async
 *   callbacks (`onPrepared`, `onError`, `onCompletion`) for disposed or
 *   replaced players never start orphaned playback and safely release any
 *   untracked player instance.
 */
class MediaPlayerLifecycleGuard<T : Any>(
    private val adapter: MediaPlayerAdapter<T>,
) {
    private class ManagedEntry<T : Any>(
        val token: Long,
        val player: T,
        val released: AtomicBoolean = AtomicBoolean(false),
    )

    private val lock = Any()
    private var generation: Long = 0L
    private var disposed: Boolean = false
    private var activeEntry: ManagedEntry<T>? = null
    private val releasedRefs = ArrayList<WeakReference<T>>()

    val isDisposed: Boolean
        get() = synchronized(lock) { disposed }

    val currentToken: Long
        get() = synchronized(lock) { activeEntry?.token ?: INVALID_TOKEN }

    fun isTokenActive(token: Long): Boolean = synchronized(lock) {
        !disposed && token != INVALID_TOKEN && activeEntry?.token == token
    }

    /**
     * Registers [player] as the active instance and returns its monotonic generation token.
     * Any previously active player is safely released.
     * If this guard is already disposed, [player] is released immediately and
     * [INVALID_TOKEN] is returned.
     */
    fun attach(player: T): Long {
        var previous: ManagedEntry<T>? = null
        var releaseIncoming = false
        val token: Long
        synchronized(lock) {
            if (disposed) {
                releaseIncoming = markReleasedLocked(player)
                token = INVALID_TOKEN
            } else {
                val current = activeEntry
                if (current != null && current.player === player) {
                    return current.token
                }
                previous = current
                token = ++generation
                activeEntry = ManagedEntry(token, player)
            }
        }
        if (releaseIncoming) {
            safeRelease(player)
            return INVALID_TOKEN
        }
        previous?.let { releaseEntry(it) }
        return token
    }

    /**
     * Safely releases any active player, creates and registers a new player via [create],
     * and invokes [configure] with its generation token.
     *
     * If [create] or [configure] fails, the newly created player is immediately released
     * safely, [onFailure] is called, and [INVALID_TOKEN] is returned.
     * [CancellationException] still releases the player safely before being rethrown.
     */
    fun prepare(
        create: () -> T,
        configure: (token: Long, player: T) -> Unit,
        onFailure: (Throwable) -> Unit = {},
    ): Long {
        releaseCurrent()
        if (isDisposed) return INVALID_TOKEN

        val player = try {
            create()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onFailure(t)
            return INVALID_TOKEN
        }

        val token = attach(player)
        if (token == INVALID_TOKEN) {
            return INVALID_TOKEN
        }

        return try {
            configure(token, player)
            token
        } catch (ce: CancellationException) {
            releaseIfActive(token)
            ensureReleased(player)
            throw ce
        } catch (t: Throwable) {
            releaseIfActive(token)
            ensureReleased(player)
            onFailure(t)
            INVALID_TOKEN
        }
    }

    /**
     * Guards a prepared callback for [token] and [player].
     *
     * If the guard has been disposed or [token] is no longer the active generation for
     * [player], [onReady] is NOT invoked and [player] is released immediately if not
     * already released. Returns `true` only if [onReady] ran without throwing.
     */
    fun onPrepared(
        token: Long,
        player: T,
        onFailure: (Throwable) -> Unit = {},
        onReady: (T) -> Unit,
    ): Boolean {
        val active = synchronized(lock) {
            val entry = activeEntry
            !disposed &&
                token != INVALID_TOKEN &&
                entry != null &&
                entry.token == token &&
                entry.player === player
        }
        if (!active) {
            ensureReleased(player)
            return false
        }
        return try {
            onReady(player)
            true
        } catch (ce: CancellationException) {
            releaseIfActive(token)
            ensureReleased(player)
            throw ce
        } catch (t: Throwable) {
            releaseIfActive(token)
            ensureReleased(player)
            onFailure(t)
            false
        }
    }

    /**
     * Guards an error callback for [token] and [player].
     *
     * If [token] is still active and not disposed, releases the active player safely
     * and invokes [onActiveError]. Otherwise ensures [player] is safely released without
     * affecting any newer active player or calling [onActiveError].
     */
    fun onError(
        token: Long,
        player: T,
        onActiveError: () -> Unit = {},
    ): Boolean {
        val entryToRelease = synchronized(lock) {
            val entry = activeEntry
            if (
                !disposed &&
                token != INVALID_TOKEN &&
                entry != null &&
                entry.token == token &&
                entry.player === player
            ) {
                activeEntry = null
                ++generation
                entry
            } else {
                null
            }
        }
        if (entryToRelease != null) {
            releaseEntry(entryToRelease)
            onActiveError()
            return true
        }
        ensureReleased(player)
        return false
    }

    /**
     * Invokes [action] with the active player only if the guard is not disposed and
     * [token] matches the current active generation.
     */
    fun runIfActive(token: Long, action: (T) -> Unit): Boolean {
        val player = synchronized(lock) {
            val entry = activeEntry
            if (!disposed && token != INVALID_TOKEN && entry != null && entry.token == token) {
                entry.player
            } else {
                null
            }
        } ?: return false
        action(player)
        return true
    }

    /**
     * Invokes [action] with the currently active player if one exists and the guard is not disposed.
     */
    fun withActivePlayer(action: (T) -> Unit): Boolean {
        val player = synchronized(lock) {
            if (disposed) null else activeEntry?.player
        } ?: return false
        action(player)
        return true
    }

    /**
     * Safely releases the active player only if its generation token matches [token].
     */
    fun releaseIfActive(token: Long): Boolean {
        val entryToRelease = synchronized(lock) {
            val entry = activeEntry
            if (token != INVALID_TOKEN && entry != null && entry.token == token) {
                activeEntry = null
                ++generation
                entry
            } else {
                null
            }
        } ?: return false
        releaseEntry(entryToRelease)
        return true
    }

    /**
     * Safely releases the currently active player (if any) and advances the generation
     * counter so any in-flight callbacks become stale. Keeps the guard usable for
     * subsequent sessions until [dispose] is called.
     */
    fun releaseCurrent() {
        val entryToRelease = synchronized(lock) {
            val entry = activeEntry
            activeEntry = null
            if (entry != null) {
                ++generation
            }
            entry
        }
        if (entryToRelease != null) {
            releaseEntry(entryToRelease)
        }
    }

    /**
     * Permanently disposes this guard, invalidating all generation tokens and safely
     * releasing any active player. Idempotent across repeated calls.
     */
    fun dispose() {
        val entryToRelease = synchronized(lock) {
            disposed = true
            val entry = activeEntry
            activeEntry = null
            ++generation
            entry
        }
        if (entryToRelease != null) {
            releaseEntry(entryToRelease)
        }
    }

    private fun releaseEntry(entry: ManagedEntry<T>) {
        if (!entry.released.compareAndSet(false, true)) return
        val shouldRelease = synchronized(lock) {
            markReleasedLocked(entry.player)
        }
        if (shouldRelease) {
            safeRelease(entry.player)
        }
    }

    private fun ensureReleased(player: T) {
        val shouldRelease = synchronized(lock) {
            val current = activeEntry
            if (current != null && current.player === player) {
                false
            } else {
                markReleasedLocked(player)
            }
        }
        if (shouldRelease) {
            safeRelease(player)
        }
    }

    private fun markReleasedLocked(player: T): Boolean {
        val iter = releasedRefs.iterator()
        while (iter.hasNext()) {
            val existing = iter.next().get()
            if (existing == null) {
                iter.remove()
            } else if (existing === player) {
                return false
            }
        }
        releasedRefs.add(WeakReference(player))
        return true
    }

    private fun safeRelease(player: T) {
        runCatching { adapter.clearListeners(player) }
        runCatching { adapter.stop(player) }
        runCatching { adapter.reset(player) }
        runCatching { adapter.release(player) }
    }

    companion object {
        const val INVALID_TOKEN: Long = 0L
    }
}

object AndroidMediaPlayerAdapter : MediaPlayerAdapter<MediaPlayer> {
    override fun clearListeners(player: MediaPlayer) {
        runCatching { player.setOnPreparedListener(null) }
        runCatching { player.setOnErrorListener(null) }
        runCatching { player.setOnCompletionListener(null) }
        runCatching { player.setOnVideoSizeChangedListener(null) }
    }

    override fun stop(player: MediaPlayer) {
        player.stop()
    }

    override fun reset(player: MediaPlayer) {
        player.reset()
    }

    override fun release(player: MediaPlayer) {
        player.release()
    }
}

fun createAndroidMediaPlayerGuard(): MediaPlayerLifecycleGuard<MediaPlayer> =
    MediaPlayerLifecycleGuard(AndroidMediaPlayerAdapter)
