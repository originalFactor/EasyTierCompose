package cc.ptoe.easytier.compose.transport.root

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal suspend fun <T> withRootBindingCancellationCleanup(
    cleanup: suspend () -> Unit,
    block: suspend () -> T,
): T {
    try {
        return block()
    } catch (cancellation: CancellationException) {
        try {
            withContext(NonCancellable) { cleanup() }
        } catch (cleanupFailure: Throwable) {
            cancellation.addSuppressed(cleanupFailure)
        }
        throw cancellation
    }
}

/** Injectable root attach seam. Kept Android-free so lifecycle regressions run on the JVM. */
internal class RootAttachSession<T : Any>(
    private val isAttachable: (T) -> Boolean,
    private val onStatus: (T) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var callbackRevision = 0L
    private var callbackStatus: T? = null
    private var snapshotRevision = 0L
    private var active = false
    private var adopted = false
    private var unregisterCurrent: (() -> Unit)? = null
    private var unbindCurrent: (suspend () -> Unit)? = null

    suspend fun attach(
        readStatus: () -> T,
        registerCallback: ((T) -> Unit) -> Unit,
        unregisterCallback: () -> Unit,
        unbind: suspend () -> Unit,
    ): T? {
        close()
        val attachGeneration = synchronized(lock) {
            generation++
            callbackRevision = 0L
            callbackStatus = null
            snapshotRevision = 0L
            adopted = false
            active = true
            unregisterCurrent = unregisterCallback
            unbindCurrent = unbind
            generation
        }

        try {
            registerCallback { status -> receive(attachGeneration, status) }
            val revisionAtRead = synchronized(lock) {
                if (!active || generation != attachGeneration) {
                    throw IllegalStateException("Root service disconnected while attaching")
                }
                callbackRevision
            }
            val queried = readStatus()
            val current = synchronized(lock) {
                if (!active || generation != attachGeneration) {
                    throw IllegalStateException("Root service disconnected while attaching")
                }
                snapshotRevision = revisionAtRead
                callbackStatus?.takeIf { callbackRevision > revisionAtRead } ?: queried
            }
            if (!isAttachable(current)) {
                closeAndUnbind()
                return null
            }
            return current
        } catch (failure: Throwable) {
            try {
                closeAndUnbind()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    fun adopt(root: T): T? = synchronized(lock) {
        if (!active) return@synchronized null
        val current = if (callbackRevision > snapshotRevision) callbackStatus ?: root else root
        adopted = true
        onStatus(current)
        current
    }

    /** Invalidate callbacks from a disconnected binder, but let Android keep the binding. */
    fun disconnect() = close()

    /** Invalidate callbacks and unregister; the owner controls binding teardown. */
    fun close() {
        val unregister = takeCleanup().first
        runCatching { unregister?.invoke() }
    }

    private fun receive(attachGeneration: Long, status: T) = synchronized(lock) {
        if (!active || generation != attachGeneration) return@synchronized
        callbackRevision++
        callbackStatus = status
        if (adopted) onStatus(status)
    }

    private suspend fun closeAndUnbind() {
        val (unregister, unbind) = takeCleanup()
        runCatching { unregister?.invoke() }
        if (unbind != null) withContext(NonCancellable) { unbind() }
    }

    private fun takeCleanup(): Pair<(() -> Unit)?, (suspend () -> Unit)?> = synchronized(lock) {
        val cleanup = unregisterCurrent to unbindCurrent
        generation++
        active = false
        adopted = false
        callbackStatus = null
        callbackRevision = 0L
        snapshotRevision = 0L
        unregisterCurrent = null
        unbindCurrent = null
        cleanup
    }
}

