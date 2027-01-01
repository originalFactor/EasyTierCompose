package cc.ptoe.easytier.compose.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import cc.ptoe.easytier.compose.core.EasyTierRuntimeCoordinator
import cc.ptoe.easytier.compose.data.GlobalSettingsRepository
import cc.ptoe.easytier.compose.data.ProfileRepository
import cc.ptoe.easytier.compose.transport.vpn.VpnPermissionRequester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Schedules headless EasyTier startup after system boot when the user has
 * enabled "Start on boot" in Settings.
 *
 * Delegates actual startup to [BootStartJobService] (JobScheduler with
 * `NETWORK_TYPE_ANY` + exponential backoff) so startup runs once network
 * connectivity is actually ready instead of failing inside the short
 * `BOOT_COMPLETED` broadcast window and getting frozen by Android/OEM power
 * managers. Falls back to [EasyTierRuntimeCoordinator.startDetached] only if
 * `JobScheduler` rejects scheduling.
 *
 * Does NOT launch MainActivity (BAL-compliant).
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val appContext = context.applicationContext
                val repo = ProfileRepository(appContext)
                val profiles = repo.profiles.first()
                val selectedId = repo.selectedProfileId.first()
                val settings = GlobalSettingsRepository(appContext).settings.first()
                val profile = BootStartPolicy.selectBootProfile(profiles, selectedId, settings) ?: return@launch

                if (BootStartJobService.schedule(appContext)) return@launch

                Log.w(TAG, "JobScheduler unavailable; falling back to direct startDetached")
                val coordinator = EasyTierRuntimeCoordinator.getInstance(appContext, NO_OP_REQUESTER)
                val startJob = coordinator.startDetached(profile, settings)
                withTimeoutOrNull(8_000) { startJob.join() }
                    ?: Log.w(TAG, "coordinator.start did not settle within 8s; leaving it running")
            } catch (e: Throwable) {
                Log.e(TAG, "boot start failed", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootCompletedReceiver"

        private val NO_OP_REQUESTER = VpnPermissionRequester { false }
    }
}
