package io.github.leaandroo.downloadany.ui

import kotlinx.coroutines.delay

/**
 * Pure state holder for debounced setting edits with safe flush-on-dispose
 * and echo-safe synchronization against upstream persisted values.
 *
 * Kept free of Android runtime calls so it can be unit-tested directly on the JVM.
 */
class DebouncedSettingSaver<T>(
    initialValue: T,
    val debounceMillis: Long = DEFAULT_DEBOUNCE_MILLIS,
) {
    init {
        require(debounceMillis >= 0L) { "debounceMillis must be >= 0" }
    }

    private var lastExternalValue: T = initialValue
    private var persistedValue: T = initialValue

    var draftValue: T = initialValue
        private set

    val hasPendingChanges: Boolean
        get() = draftValue != persistedValue

    fun onDraftChanged(newValue: T) {
        draftValue = newValue
    }

    /**
     * Reconciles a new upstream [externalValue] without clobbering newer local keystrokes
     * when the upstream value is simply the echo of our own persisted edit.
     *
     * @return the current [draftValue] after reconciliation.
     */
    fun syncExternalValue(externalValue: T): T {
        if (externalValue == lastExternalValue) {
            return draftValue
        }
        lastExternalValue = externalValue
        if (externalValue == persistedValue) {
            return draftValue
        }
        persistedValue = externalValue
        draftValue = externalValue
        return draftValue
    }

    /**
     * Persists [draftValue] immediately if it differs from the last persisted value.
     *
     * @return `true` if [onPersist] was invoked, `false` if there were no pending changes.
     */
    fun flushIfDirty(onPersist: (T) -> Unit): Boolean {
        val currentDraft = draftValue
        if (currentDraft == persistedValue) {
            return false
        }
        onPersist(currentDraft)
        persistedValue = currentDraft
        return true
    }

    /**
     * Waits [debounceMillis] and persists [draftValue] if it is still dirty and unchanged
     * since scheduling. If cancelled before the delay elapses, nothing is persisted here
     * (callers should pair with [flushIfDirty] on dispose).
     */
    suspend fun awaitAndPersist(onPersist: (T) -> Unit): Boolean {
        if (!hasPendingChanges) return false
        val scheduledDraft = draftValue
        if (debounceMillis > 0L) {
            delay(debounceMillis)
        }
        if (draftValue != scheduledDraft) return false
        return flushIfDirty(onPersist)
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MILLIS: Long = 350L
    }
}
