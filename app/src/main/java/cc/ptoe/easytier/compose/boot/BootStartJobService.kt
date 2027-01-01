package cc.ptoe.easytier.compose.boot

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.core.EasyTierRuntimeCoordinator
import cc.ptoe.easytier.compose.core.restoreRuntimeSafely
import cc.ptoe.easytier.compose.data.GlobalSettingsRepository
import cc.ptoe.easytier.compose.data.ProfileRepository
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.transport.vpn.VpnPermissionRequester
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Network-constrained JobService scheduled by [BootCompletedReceiver].
 *
 * Unlike a BroadcastReceiver's short `goAsync()` window (which often fires before
 * Wi-Fi/cellular/proxy routes are ready and gets frozen by Android/OEM power managers
 * as soon as `pendingResult.finish()` runs), JobScheduler:
 *  1. Waits until an active network (`NETWORK_TYPE_ANY`) is actually available.
 *  2. Holds an active Job execution lease while root daemon binding, config-server
 *     connection, or DHCP/VPN setup settles.
 *  3. Automatically retries with exponential backoff if early-boot network or root
 *     initialization fails transiently.
 */
class BootStartJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = serviceScope.launch {
            var reschedule = false
            try {
                reschedule = executeBootStart()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "boot start job failed unexpectedly", t)
                reschedule = readAttemptCount(applicationContext) < BootStartPolicy.MAX_ATTEMPTS
            } finally {
                jobFinished(params, reschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        // System preempted us before we finished settling; reschedule if under cap.
        return readAttemptCount(applicationContext) < BootStartPolicy.MAX_ATTEMPTS
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun executeBootStart(): Boolean {
        val appContext = applicationContext
        val repo = ProfileRepository(appContext)
        val profiles = repo.profiles.first()
        val selectedId = repo.selectedProfileId.first()
        val settings = GlobalSettingsRepository(appContext).settings.first()
        val profile = BootStartPolicy.selectBootProfile(profiles, selectedId, settings) ?: run {
            Log.i(TAG, "startOnBoot is disabled or no profile found; skipping")
            return false
        }

        val coordinator = EasyTierRuntimeCoordinator.getInstance(appContext, NO_OP_REQUESTER)
        if (BootStartPolicy.shouldSkipBecauseActive(coordinator.status.value.state)) {
            Log.i(TAG, "session already ${coordinator.status.value.state}; skipping boot start")
            return false
        }

        // If a ROOT_TUN daemon is already running (e.g. started manually or by QS tile),
        // adopt it rather than restarting it.
        if (profile.tunMode == TunMode.ROOT_TUN) {
            restoreRuntimeSafely(onFailure = { Log.w(TAG, "orphan root check failed during boot job", it) }) {
                coordinator.attachOrphanRoot { id -> profiles.firstOrNull { it.id == id } }
            }
            if (BootStartPolicy.shouldSkipBecauseActive(coordinator.status.value.state)) {
                Log.i(TAG, "adopted active root daemon (${coordinator.status.value.state}); boot start complete")
                return false
            }
        }

        val attempt = incrementAttemptCount(appContext)
        val hasConfigServer = profile.configServer != null
        Log.i(TAG, "attempt $attempt/${BootStartPolicy.MAX_ATTEMPTS}: starting profile=${profile.id} mode=${profile.tunMode} configServer=$hasConfigServer")

        val initial = coordinator.startFromBoot(profile, settings)
        val settled = if (BootStartPolicy.isSettledSuccess(initial, hasConfigServer) ||
            initial.state == RuntimeState.ERROR || initial.state == RuntimeState.STOPPED
        ) {
            initial
        } else {
            withTimeoutOrNull(BootStartPolicy.SETTLE_TIMEOUT_MS) {
                coordinator.status.first { status ->
                    BootStartPolicy.isSettledSuccess(status, hasConfigServer) ||
                        status.state == RuntimeState.ERROR ||
                        status.state == RuntimeState.STOPPED
                }
            } ?: coordinator.status.value
        }

        val vpnDeniedMsg = appContext.getString(R.string.error_vpn_permission_denied)
        val nonRetryable = settled.state == RuntimeState.ERROR && settled.error == vpnDeniedMsg

        return when (BootStartPolicy.evaluate(settled, hasConfigServer, attempt, BootStartPolicy.MAX_ATTEMPTS, nonRetryable)) {
            BootStartOutcome.COMPLETE -> {
                Log.i(TAG, "boot start finished: state=${settled.state} configServerConnected=${settled.configServerConnected} error=${settled.error}")
                false
            }
            BootStartOutcome.RETRY -> {
                Log.w(TAG, "boot start attempt $attempt ended in ${settled.state} (${settled.error}); scheduling retry")
                true
            }
            BootStartOutcome.STOP_AND_RETRY -> {
                Log.w(TAG, "boot start attempt $attempt did not settle within ${BootStartPolicy.SETTLE_TIMEOUT_MS}ms (state=${settled.state}, configServerConnected=${settled.configServerConnected}); resetting and retrying")
                runCatching { coordinator.stop() }
                true
            }
        }
    }

    companion object {
        private const val TAG = "BootStartJobService"
        private const val JOB_ID = 0x4554B007
        private const val PREFS_NAME = "boot_start_job_state"
        private const val KEY_BOOT_ID = "boot_id"
        private const val KEY_ATTEMPTS = "attempts"
        private val NO_OP_REQUESTER = VpnPermissionRequester { false }

        fun schedule(context: Context): Boolean {
            val appContext = context.applicationContext
            resetAttemptsForCurrentBoot(appContext)
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return false
            val jobInfo = JobInfo.Builder(JOB_ID, ComponentName(appContext, BootStartJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(BootStartPolicy.INITIAL_BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(false)
                .build()
            val result = scheduler.schedule(jobInfo)
            Log.i(TAG, "scheduled boot auto-start job (result=$result, requiresNetwork=ANY)")
            return result == JobScheduler.RESULT_SUCCESS
        }

        private fun currentBootId(): String = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrDefault("unknown")

        private fun resetAttemptsForCurrentBoot(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_BOOT_ID, currentBootId())
                .putInt(KEY_ATTEMPTS, 0)
                .apply()
        }

        private fun readAttemptCount(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return if (prefs.getString(KEY_BOOT_ID, null) == currentBootId()) prefs.getInt(KEY_ATTEMPTS, 0) else 0
        }

        private fun incrementAttemptCount(context: Context): Int {
            val bootId = currentBootId()
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val next = if (prefs.getString(KEY_BOOT_ID, null) == bootId) prefs.getInt(KEY_ATTEMPTS, 0) + 1 else 1
            prefs.edit().putString(KEY_BOOT_ID, bootId).putInt(KEY_ATTEMPTS, next).apply()
            return next
        }
    }
}
