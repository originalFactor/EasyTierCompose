package cc.ptoe.easytier.compose.transport.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Main-thread-only bridge; the owner survives Activity recreation, the launcher does not. */
internal class PermissionRequestSession<Request> {
    private var launcher: ((Request) -> Unit)? = null
    private var pending: CompletableDeferred<Boolean>? = null
    // A cancelled waiter cannot dismiss the system dialog. Drain its result before reuse.
    private var awaitingResult = false

    fun bind(launcher: (Request) -> Unit) {
        this.launcher = launcher
    }

    fun unbind() {
        launcher = null
    }

    fun resolve(granted: Boolean) {
        awaitingResult = false
        val result = pending
        pending = null
        result?.complete(granted)
    }

    suspend fun request(request: Request): Boolean {
        currentCoroutineContext().ensureActive()
        val result = launch(request) ?: return false
        try {
            return result.await()
        } finally {
            if (pending === result) pending = null
        }
    }

    // Keep the Activity-backed launcher out of the suspended coroutine's local state.
    private fun launch(request: Request): CompletableDeferred<Boolean>? {
        val currentLauncher = launcher ?: return null
        if (awaitingResult) return null
        val result = CompletableDeferred<Boolean>()
        pending = result
        awaitingResult = true
        try {
            currentLauncher(request)
        } catch (error: Throwable) {
            awaitingResult = false
            pending = null
            result.cancel()
            throw error
        }
        return result
    }

    fun close() {
        unbind()
        awaitingResult = false
        pending?.cancel()
        pending = null
    }
}
