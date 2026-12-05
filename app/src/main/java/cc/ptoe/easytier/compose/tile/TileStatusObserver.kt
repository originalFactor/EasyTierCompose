package cc.ptoe.easytier.compose.tile

import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect

/** Retries only the initial reconciliation; status changes are observed after recovery succeeds. */
internal suspend fun observeTileStatus(
    refresh: suspend () -> RuntimeStatus,
    status: StateFlow<RuntimeStatus>,
    retryDelay: suspend () -> Unit,
    onRefreshFailure: (Exception) -> Unit,
    onRender: (RuntimeState, unavailable: Boolean) -> Unit,
) {
    while (true) {
        try {
            refresh()
            break
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onRefreshFailure(error)
            onRender(RuntimeState.ERROR, true)
            retryDelay()
        }
    }

    status.map { it.state }.distinctUntilChanged().collect { state -> onRender(state, false) }
}
