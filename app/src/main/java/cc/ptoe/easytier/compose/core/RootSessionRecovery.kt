package cc.ptoe.easytier.compose.core

import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode

internal data class RecoveredRootSession(val profile: EasyTierProfile?, val status: RuntimeStatus)

/** Reconciles process-local ownership against the daemon; querying never starts a tunnel. */
internal class RootSessionRecovery<Snapshot>(
    private val query: suspend () -> Snapshot?,
    private val profileId: (Snapshot) -> String?,
    private val adopt: (Snapshot, EasyTierProfile) -> RuntimeStatus,
    private val stop: suspend () -> Unit,
) {
    suspend fun recover(
        activeProfile: EasyTierProfile?,
        lookup: suspend (String) -> EasyTierProfile?,
    ): RecoveredRootSession? {
        if (activeProfile != null && activeProfile.tunMode != TunMode.ROOT_TUN) return null
        val snapshot = query() ?: return RecoveredRootSession(null, RuntimeStatus.Stopped)
        val profile = profileId(snapshot)?.let { lookup(it) }
        if (profile == null) {
            stop()
            return RecoveredRootSession(null, RuntimeStatus.Stopped)
        }
        return RecoveredRootSession(profile, adopt(snapshot, profile))
    }
}
