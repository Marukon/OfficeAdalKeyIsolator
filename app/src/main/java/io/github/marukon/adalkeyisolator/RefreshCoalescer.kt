package io.github.marukon.adalkeyisolator

import java.util.concurrent.atomic.AtomicBoolean

data class RefreshRequest(
    val pingRunning: Boolean = false,
    val retryIncomplete: Boolean = false,
) {
    fun merge(other: RefreshRequest): RefreshRequest = RefreshRequest(
        pingRunning = pingRunning || other.pingRunning,
        retryIncomplete = retryIncomplete || other.retryIncomplete,
    )
}

class RefreshCoalescer(
    private val submit: (request: RefreshRequest, onComplete: () -> Unit) -> Unit,
) {

    private val lock = Any()
    private var inFlight = false
    private var pending: RefreshRequest? = null
    private var cancelled = false

    fun request(req: RefreshRequest) {
        synchronized(lock) {
            if (cancelled) return
            if (inFlight) {
                pending = pending?.merge(req) ?: req
                return
            }
            inFlight = true
        }
        dispatch(req)
    }

    fun cancel() {
        synchronized(lock) {
            cancelled = true
            pending = null
            inFlight = false
        }
    }

    fun isInFlight(): Boolean = synchronized(lock) { inFlight }

    private fun dispatch(initial: RefreshRequest) {
        var current: RefreshRequest? = initial
        val dispatchThread = Thread.currentThread()
        while (current != null) {
            var completedSynchronously = false
            var nextSync: RefreshRequest? = null
            var inSubmit = true
            val completed = AtomicBoolean(false)
            val onComplete: () -> Unit = {
                if (completed.compareAndSet(false, true)) {
                    if (Thread.currentThread() === dispatchThread && inSubmit) {
                        completedSynchronously = true
                        nextSync = finishAndTakeNext()
                    } else {
                        val nextAsync = finishAndTakeNext()
                        if (nextAsync != null) {
                            dispatch(nextAsync)
                        }
                    }
                }
            }
            try {
                submit(current, onComplete)
            } catch (t: Throwable) {
                if (completed.compareAndSet(false, true)) {
                    finishAndTakeNext()
                }
                throw t
            } finally {
                inSubmit = false
            }
            current = if (completedSynchronously) nextSync else null
        }
    }

    private fun finishAndTakeNext(): RefreshRequest? = synchronized(lock) {
        if (cancelled) {
            inFlight = false
            pending = null
            return null
        }
        val next = pending
        if (next != null) {
            pending = null
            next
        } else {
            inFlight = false
            null
        }
    }
}
