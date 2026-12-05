package cc.ptoe.easytier.compose.core

import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.TunMode

import kotlinx.coroutines.CancellationException

internal suspend fun restoreRuntimeSafely(
    onFailure: (Exception) -> Unit,
    restore: suspend () -> Unit,
) {
    try {
        restore()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        // Unreachable is not STOPPED. Keep the last actual runtime status intact.
        onFailure(failure)
    }
}

internal suspend fun restoreConfiguredRoot(
    profiles: List<EasyTierProfile>,
    restore: suspend () -> Unit,
) {
    if (profiles.any { it.tunMode == TunMode.ROOT_TUN }) restore()
}
