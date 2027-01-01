package cc.ptoe.easytier.compose.core
import androidx.annotation.StringRes

import android.content.Context
import android.util.Log
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.data.mergeInto
import cc.ptoe.easytier.compose.transport.root.RootTunTransport
import cc.ptoe.easytier.compose.transport.vpn.VpnPermissionRequester
import cc.ptoe.easytier.compose.transport.vpn.VpnTunTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EasyTierRuntimeCoordinator private constructor(
    private val context: Context,
    permissionRequester: VpnPermissionRequester,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val vpn = VpnTunTransport(context, permissionRequester)
    private val root = RootTunTransport(context)
    private val mutableStatus = MutableStateFlow(RuntimeStatus.Stopped)
    val status: StateFlow<RuntimeStatus> = mutableStatus.asStateFlow()
    private var activeProfile: EasyTierProfile? = null
    private var pollJob: Job? = null
    private var managedSession: ConfigServerSession? = null
    private val rootRecovery = RootSessionRecovery(
        query = { root.attach() },
        profileId = { it.profileId },
        adopt = root::adopt,
        stop = { root.stop() },
    )

    /**
     * Swaps the VPN permission requester. BootCompletedReceiver binds a no-op requester
     * (background context can't launch the consent dialog); when MainActivity comes up it
     * swaps in the real activity-backed requester so a foreground connect() can prompt.
     */
    fun updatePermissionRequester(requester: VpnPermissionRequester) {
        vpn.updatePermissionRequester(requester)
    }

    companion object {
        private const val TAG = "EasyTierCoordinator"

        // Process-wide singleton: BootCompletedReceiver and MainActivity must share one
        // coordinator. Two instances would each run their own poll loops and transports
        // against the same global native instance / root daemon, so a stop() from the
        // activity would be overridden by the boot receiver's still-polling loop, leaving
        // the VPN service running with no way to disconnect it.
        @Volatile private var instance: EasyTierRuntimeCoordinator? = null

        @Synchronized
        fun getInstance(context: Context, permissionRequester: VpnPermissionRequester? = null): EasyTierRuntimeCoordinator {
            val current = instance
            if (current != null) {
                // Adopt the caller's requester so a boot-created singleton can prompt
                // once the activity is foregrounded.
                if (permissionRequester != null) current.updatePermissionRequester(permissionRequester)
                return current
            }
            return EasyTierRuntimeCoordinator(context.applicationContext, permissionRequester ?: VpnPermissionRequester { false }).also { instance = it }
        }
    }

    // Public lifecycle operations are main-safe; the scope only dispatches poll jobs.
    suspend fun start(profile: EasyTierProfile, globalSettings: GlobalSettings = GlobalSettings()): RuntimeStatus =
        startInternal(profile, globalSettings, background = false)

    /** Tile preflight can race a foreground connect; never replace a session it just started. */
    suspend fun startFromTile(profile: EasyTierProfile, globalSettings: GlobalSettings): RuntimeStatus =
        startInternal(profile, globalSettings, background = true)

    /** Boot auto-start runs headless and must never clobber a session the user already started. */
    suspend fun startFromBoot(profile: EasyTierProfile, globalSettings: GlobalSettings): RuntimeStatus =
        startInternal(profile, globalSettings, background = true)

    private suspend fun startInternal(profile: EasyTierProfile, globalSettings: GlobalSettings, background: Boolean): RuntimeStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (background && mutableStatus.value.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING, RuntimeState.STOPPING)) {
                return@withLock mutableStatus.value
            }
            // Auto-fill hostname from the Android device name when the profile leaves it blank,
            // so peers see a recognizable identity without forcing the user to configure it.
            // Global overrides are merged on top afterwards; build/validate merge again
            // internally, which is idempotent.
            val effectiveProfile = globalSettings.mergeInto(profile.withDeviceHostnameIfBlank(context))
            val errors = ProfileValidator().validate(effectiveProfile, globalSettings)
            if (errors.isNotEmpty()) return@withLock failure(effectiveProfile, errors.values.first().resolve(context))
            val toml = if (effectiveProfile.configServer == null) TomlConfigBuilder.build(effectiveProfile, globalSettings) else ""
            stopLocked()
            activeProfile = effectiveProfile
            mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, effectiveProfile.id, effectiveProfile.tunMode, null, null, null)
            if (effectiveProfile.configServer != null && effectiveProfile.tunMode != TunMode.ROOT_TUN) {
                return@withLock startManaged(effectiveProfile, allowConsent = !background)
            }
            return@withLock when (effectiveProfile.tunMode) {
                // No TUN mode: run the EasyTier core with no TUN device at all, in
                // the app process. VpnService and RootTun are both skipped.
                TunMode.NO_TUN -> startNoTun(effectiveProfile, toml)
                TunMode.VPN_SERVICE -> startVpn(effectiveProfile, toml, globalSettings, allowConsent = !background)
                TunMode.ROOT_TUN -> startRoot(effectiveProfile, toml, globalSettings)
            }
        }
    }

    /**
     * Launches [start] in the coordinator's own [scope] (SupervisorJob + Dispatchers.IO),
     * decoupled from the caller's coroutine context. The returned [Job] can be awaited
     * for completion but cancelling it does NOT abort the start operation — the
     * SupervisorJob keeps [start] running until it settles on its own.
     *
     * Used by [BootCompletedReceiver] so its 8s `withTimeoutOrNull` wait only abandons
     * *waiting* for the result, not the start operation itself. This ensures `bind()`
     * and `remote.start(...)` complete even when boot-time root process startup is slow.
     */
    fun startDetached(profile: EasyTierProfile, globalSettings: GlobalSettings = GlobalSettings()): Job =
        scope.launch { start(profile, globalSettings) }

    suspend fun stop(): RuntimeStatus = withContext(Dispatchers.IO) {
        mutex.withLock { stopLocked() }
    }

    /**
     * Reconciles root ownership against the daemon, including an existing local root
     * session whose binder may have died. Never creates a tunnel. A missing daemon
     * clears stale local state; a deleted profile stops the orphan as before.
     * Active in-process VPN/no-TUN sessions are left untouched.
     */
    suspend fun attachOrphanRoot(profileLookup: suspend (String) -> EasyTierProfile?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val recovered = rootRecovery.recover(activeProfile, profileLookup) ?: return@withLock
            pollJob?.cancelAndJoin()
            pollJob = null
            activeProfile = recovered.profile
            mutableStatus.value = recovered.status
            if (recovered.profile != null) pollRoot()
        }
    }

    /**
     * Attempts to adopt an EasyTier instance already running in-process (started by
     * BootCompletedReceiver in VPN_SERVICE or no_tun mode). Detects a running instance
     * via collectNetworkInfos, matches its profileId via [profileLookup], and resumes
     * polling without re-establishing the TUN/VPN interface.
     *
     * Safe to call on every app launch: it is a no-op when no in-process instance is
     * running (collectNetworkInfos returns null/empty) and when the active transport
     * is ROOT_TUN (handled by [attachOrphanRoot] instead, since the EasyTier core in
     * ROOT_TUN mode lives in the root daemon process, not in the app process).
     */
    suspend fun attachRunningInstance(
        globalSettings: GlobalSettings,
        profileLookup: suspend (String) -> EasyTierProfile?,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (activeProfile != null) return@withLock
            val raw = runCatching { EasyTierJni.collectNetworkInfos(1) }.getOrNull() ?: return@withLock
            val map = runCatching {
                Json.parseToJsonElement(raw).jsonObject["map"]?.jsonObject
            }.getOrNull() ?: return@withLock
            if (map.isEmpty()) return@withLock
            // Find the first running instance without an error.
            val entry = map.entries.firstOrNull { (_, value) ->
                val obj = value.jsonObject
                obj["error_msg"]?.jsonPrimitive?.content.isNullOrBlank()
            } ?: return@withLock
            val profileId = entry.key
            val profile = profileLookup(profileId) ?: run {
                // Instance running but profile deleted — release it so it doesn't linger.
                EasyTierJni.retainNetworkInstance(null)
                return@withLock
            }
            activeProfile = profile
            val info = raw.networkInfo(profileId)
            when (profile.tunMode) {
                // In-process no_tun adoption only applies to NO_TUN sessions.
                TunMode.NO_TUN -> {
                    mutableStatus.value = RuntimeStatus(
                        state = RuntimeState.RUNNING,
                        profileId = profile.id,
                        tunMode = profile.tunMode,
                        virtualIpv4 = info?.virtualIpv4,
                        tunDevice = null,
                        error = null,
                        peers = info?.peers.orEmpty(),
                        hostname = info?.hostname,
                        natType = info?.natType,
                    )
                    pollNoTun()
                }
                TunMode.VPN_SERVICE -> {
                    val status = vpn.adopt(profile)
                    mutableStatus.value = status
                    if (status.state == RuntimeState.RUNNING || status.state == RuntimeState.STARTING) pollVpn()
                    else runCatching { EasyTierJni.retainNetworkInstance(null) }
                }
                else -> {
                    // ROOT_TUN should not reach here (EasyTier runs in the root daemon
                    // process, not in-process). Clear state so attachOrphanRoot can handle it.
                    activeProfile = null
                }
            }
        }
    }

    private fun startManaged(owner: EasyTierProfile, allowConsent: Boolean): RuntimeStatus = try {
        val session = ConfigServerSession()
        managedSession = session
        session.start(requireNotNull(owner.configServer), owner.hostname, ConfigServerIdentity.get(context))
        mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, owner.id, owner.tunMode, null, null, null,
            configServerConnected = false)
        pollJob = scope.launch {
            var attached: Triple<String, Long, String>? = null
            while (true) {
                val generation = session.generation()
                try {
                    val network = session.snapshot(owner)
                    val info = network?.info
                    val cidr = info?.virtualIpv4
                    val key = if (network != null && !network.noTun && cidr != null)
                        Triple(network.profile.id, network.revision, network.config + cidr) else null
                    if (key != attached) {
                        vpn.stop()
                        attached = null
                        if (key != null && network != null) {
                            val prepared = vpn.start(network.profile, "", GlobalSettings(), allowConsent)
                            check(prepared.state != RuntimeState.ERROR) { prepared.error.orEmpty() }
                            attached = key
                        }
                    }
                    val transport = if (attached != null && network != null && cidr != null)
                        vpn.establishWhenResolved(network.profile, cidr, info.routes + network.profile.manualRoutes)
                        else null
                    if (transport?.state == RuntimeState.ERROR || transport?.state == RuntimeState.STOPPED) {
                        runCatching { session.stop() }
                        mutableStatus.value = transport.copy(profileId = owner.id, tunMode = owner.tunMode)
                        return@launch
                    }
                    val ready = network != null && (network.noTun || transport?.state == RuntimeState.RUNNING)
                    mutableStatus.value = RuntimeStatus(
                        state = if (ready) RuntimeState.RUNNING else RuntimeState.STARTING,
                        profileId = owner.id,
                        tunMode = owner.tunMode,
                        virtualIpv4 = cidr,
                        tunDevice = transport?.tunDevice,
                        error = null,
                        peers = info?.peers.orEmpty(),
                        hostname = info?.hostname,
                        natType = info?.natType,
                        configServerConnected = session.connected(),
                        managedNetworkName = network?.profile?.networkName,
                    )
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    vpn.stop()
                    if (session.generation() != generation) {
                        attached = null
                        mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, owner.id, owner.tunMode, null, null, null,
                            configServerConnected = session.connected())
                        delay(2_000)
                        continue
                    }
                    runCatching { session.stop() }
                    val message = when (error) {
                        is MultipleManagedNetworksException -> context.getString(R.string.error_config_server_multiple)
                        is LocalizedCoreException -> context.getString(error.messageRes)
                        else -> error.message ?: context.getString(R.string.error_easytier_start_failed)
                    }
                    failure(owner, message)
                    return@launch
                }
                delay(2_000)
            }
        }
        mutableStatus.value
    } catch (error: Throwable) {
        runCatching { managedSession?.stop() }
        managedSession = null
        failure(owner, when (error) {
            is LocalizedCoreException -> context.getString(error.messageRes)
            else -> error.message ?: context.getString(R.string.error_easytier_start_failed)
        })
    }

    private suspend fun startVpn(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings, allowConsent: Boolean): RuntimeStatus = try {
        EasyTierJni.retainNetworkInstance(null)
        require(EasyTierJni.runNetworkInstance(toml) == 0) { nativeError(R.string.error_easytier_start_failed) }
        vpn.start(profile, toml, globalSettings, allowConsent).also {
            mutableStatus.value = it
            if (it.state == RuntimeState.STARTING || it.state == RuntimeState.RUNNING) pollVpn()
        }
    } catch (cancellation: CancellationException) {
        // External cancellation (e.g. BootCompletedReceiver's 8s budget): the EasyTier
        // core is already running in-process — do NOT release it or stop the VPN. The
        // caller intentionally bailed without waiting; a later app launch re-attaches
        // via attachRunningInstance().
        throw cancellation
    } catch (error: Throwable) {
        vpn.stop()
        runCatching { EasyTierJni.retainNetworkInstance(null) }
        failure(profile, error.message ?: nativeError(R.string.error_easytier_start_failed))
    }

    private suspend fun startRoot(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings): RuntimeStatus {
        val status = root.start(profile, toml, globalSettings)
        mutableStatus.value = status
        if (status.state == RuntimeState.RUNNING || status.state == RuntimeState.STARTING) pollRoot()
        return status
    }

    /**
     * no_tun path: start the EasyTier core only, with no VpnService/RootTun attached.
     * The core still publishes virtual_ipv4 / peers / hostname / natType via
     * collectNetworkInfos, so we poll those for UI updates — but never call
     * establishWhenResolved() or root.setTunFd(), leaving the system without a TUN.
     */
    private suspend fun startNoTun(profile: EasyTierProfile, toml: String): RuntimeStatus = try {
        EasyTierJni.retainNetworkInstance(null)
        require(EasyTierJni.runNetworkInstance(toml) == 0) { nativeError(R.string.error_easytier_start_failed) }
        mutableStatus.value = RuntimeStatus(RuntimeState.RUNNING, profile.id, profile.tunMode, null, null, null)
        pollNoTun()
        mutableStatus.value
    } catch (cancellation: CancellationException) {
        // External cancellation (e.g. BootCompletedReceiver's 8s budget): the EasyTier
        // core is already running in-process — do NOT release it. The caller
        // intentionally bailed without waiting; a later app launch re-attaches via
        // attachRunningInstance().
        throw cancellation
    } catch (error: Throwable) {
        runCatching { EasyTierJni.retainNetworkInstance(null) }
        failure(profile, error.message ?: nativeError(R.string.error_easytier_start_failed))
    }

    private suspend fun stopLocked(): RuntimeStatus {
        // cancelAndJoin (instead of cancel) ensures the poll coroutine has fully
        // terminated before we call stopService(). Otherwise a late establishWhenResolved()
        // call could post a startForegroundService intent AFTER stopService(), causing
        // EasyTierVpnService to be re-activated and leaving the system VPN up.
        pollJob?.cancelAndJoin()
        pollJob = null
        val profile = activeProfile
        if (managedSession != null) {
            vpn.stop()
            runCatching { managedSession?.stop() }
            managedSession = null
        }
        when (profile?.tunMode) {
            // no_tun sessions started in-process (NO_TUN mode) release the
            // EasyTier instance here; ROOT_TUN sessions always live in the root
            // daemon and are stopped via root.stop() below.
            TunMode.NO_TUN -> {
                mutableStatus.value = mutableStatus.value.copy(state = RuntimeState.STOPPING)
                runCatching { EasyTierJni.retainNetworkInstance(null) }
            }
            TunMode.VPN_SERVICE -> {
                mutableStatus.value = mutableStatus.value.copy(state = RuntimeState.STOPPING)
                vpn.stop()
                runCatching { EasyTierJni.retainNetworkInstance(null) }
            }
            TunMode.ROOT_TUN -> {
                mutableStatus.value = mutableStatus.value.copy(state = RuntimeState.STOPPING)
                root.stop()
            }
            null -> return mutableStatus.value.takeIf { it.state == RuntimeState.STOPPED } ?: RuntimeStatus.Stopped
        }
        activeProfile = null
        return RuntimeStatus.Stopped.also { mutableStatus.value = it }
    }

    private fun pollVpn() {
        pollJob?.cancel()
        val profile = activeProfile ?: return
        pollJob = scope.launch {
            val exitDetector = CoreExitDetector()
            while (mutableStatus.value.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) {
                val transport = vpn.status.value
                if (transport.state == RuntimeState.ERROR || transport.state == RuntimeState.STOPPED) {
                    mutableStatus.value = transport
                    runCatching { EasyTierJni.retainNetworkInstance(null) }
                    return@launch
                }
                // A null collect result (JNI threw) feeds the exit detector too:
                // silently skipping it previously left the VPN up forever when the
                // core was gone.
                val info = runCatching { EasyTierJni.collectNetworkInfos(1)?.networkInfo(profile.id) }
                    .onFailure { Log.w(TAG, "collectNetworkInfos failed: ${it.message}") }
                    .getOrNull()
                if (exitDetector.onPoll(info)) {
                    Log.w(TAG, "core for profile ${profile.id} is gone; tearing down VPN")
                    failure(profile, context.getString(R.string.error_core_stopped))
                    vpn.stop()
                    runCatching { EasyTierJni.retainNetworkInstance(null) }
                    return@launch
                }
                if (info != null) {
                    if (!info.error.isNullOrBlank()) {
                        failure(profile, info.error)
                        vpn.stop()
                        EasyTierJni.retainNetworkInstance(null)
                        return@launch
                    }
                    if (!info.virtualIpv4.isNullOrBlank()) {
                        val status = vpn.establishWhenResolved(profile, info.virtualIpv4, info.routes)
                        mutableStatus.value = status.copy(peers = info.peers, hostname = info.hostname, natType = info.natType)
                    } else {
                        mutableStatus.value = mutableStatus.value.copy(hostname = info.hostname, natType = info.natType)
                    }
                    refreshWireGuardPortal(profile)
                }
                // STARTING polls faster to resolve the virtual IPv4 quickly; steady-state
                // peers/latency change slowly, so 5s is enough and cuts JNI + JSON overhead.
                delay(if (mutableStatus.value.state == RuntimeState.RUNNING) 5_000 else 2_000)
            }
        }
    }

    private fun pollRoot() {
        pollJob?.cancel()
        pollJob = scope.launch { root.status.collect { mutableStatus.value = it } }
    }

    /**
     * Refreshes the WireGuard VPN portal info for profiles with an enabled portal.
     * collectNetworkInfos does not include the portal client config, so it is
     * queried via VpnPortalRpc and attached to the current status. No-op when
     * the portal is disabled or not started yet (fetch returns null).
     */
    private fun refreshWireGuardPortal(profile: EasyTierProfile) {
        if (profile.vpnPortal?.enabled != true) return
        if (mutableStatus.value.state != RuntimeState.RUNNING) return
        WireGuardPortalClient.fetch(profile.id)?.let { portal ->
            mutableStatus.value = mutableStatus.value.copy(wireguardPortal = portal)
        }
    }

    private fun pollNoTun() {
        pollJob?.cancel()
        val profile = activeProfile ?: return
        pollJob = scope.launch {
            val exitDetector = CoreExitDetector()
            while (mutableStatus.value.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) {
                val info = runCatching { EasyTierJni.collectNetworkInfos(1)?.networkInfo(profile.id) }
                    .onFailure { Log.w(TAG, "collectNetworkInfos failed: ${it.message}") }
                    .getOrNull()
                if (exitDetector.onPoll(info)) {
                    Log.w(TAG, "core for profile ${profile.id} is gone; clearing no-tun session")
                    failure(profile, context.getString(R.string.error_core_stopped))
                    runCatching { EasyTierJni.retainNetworkInstance(null) }
                    return@launch
                }
                // No TUN to establish: just surface runtime metadata for the UI.
                // EasyTier still assigns a virtual IPv4 even without a TUN device,
                // so propagate it (the poll only sets it when resolved, preserving
                // the previous value when collectNetworkInfos returns null).
                info?.let {
                    it.virtualIpv4?.let { ipv4 ->
                        mutableStatus.value = mutableStatus.value.copy(virtualIpv4 = ipv4)
                    }
                    mutableStatus.value = mutableStatus.value.copy(
                        peers = it.peers,
                        hostname = it.hostname,
                        natType = it.natType,
                    )
                    refreshWireGuardPortal(profile)
                }
                delay(5_000)
            }
        }
    }

    private fun failure(profile: EasyTierProfile, error: String): RuntimeStatus =
        RuntimeStatus(RuntimeState.ERROR, profile.id, profile.tunMode, null, null, error).also { mutableStatus.value = it }

    private fun nativeError(@StringRes fallbackRes: Int) = EasyTierJni.getLastError() ?: context.getString(fallbackRes)
}
