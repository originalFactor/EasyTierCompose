package cc.ptoe.easytier.compose.transport.root
import cc.ptoe.easytier.compose.R

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import cc.ptoe.easytier.compose.core.TomlConfigBuilder
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimePeer
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.WireGuardPortalInfo
import cc.ptoe.easytier.compose.transport.RuntimeTransport
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class RootTunTransport(private val context: Context) : RuntimeTransport {
    private val mutableStatus = MutableStateFlow(RuntimeStatus.Stopped)
    override val status: StateFlow<RuntimeStatus> = mutableStatus.asStateFlow()
    // RootService.bind/unbind are main-thread-only, while connection state is read from IO.
    @Volatile private var service: IEasyTierRootService? = null
    @Volatile private var bound = false
    @Volatile private var connectionConnected = false
    @Volatile private var connectionPending = false
    @Volatile private var bindGeneration = 0L
    @Volatile private var connection: ServiceConnection? = null
    @Volatile private var attachSession: RootAttachSession<RootRuntimeStatus>? = null
    @Volatile private var activeProfile: EasyTierProfile? = null
    @Volatile private var callback: IRootStatusCallback? = null
    private val bindingAccess = RootBindingAccess(
        existing = { service },
        isAlive = { connectionConnected && isBinderAlive(it) },
        bindDaemon = { bind() },
    )

    private fun newServiceConnection(generation: Long): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (bindGeneration != generation) return
            val remote = IEasyTierRootService.Stub.asInterface(binder)
            service = remote?.takeIf { it.asBinder().isBinderAlive }
            connectionConnected = service != null
            connectionPending = false
        }

        override fun onServiceDisconnected(name: ComponentName) {
            if (bindGeneration != generation) return
            connectionPending = false
            connectionConnected = false
            val disconnectedService = service
            service = null
            attachSession?.disconnect()
            attachSession = null
            unregisterCallback(disconnectedService)
            if (bound) {
                mutableStatus.value = RuntimeStatus(
                    RuntimeState.ERROR,
                    activeProfile?.id,
                    activeProfile?.tunMode,
                    null,
                    null,
                    context.getString(R.string.error_root_helper_disconnected),
                )
            }
        }
    }

    override suspend fun start(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings): RuntimeStatus {
        activeProfile = profile
        mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null)
        val remote = bindingAccess.connect() ?: return error(profile, context.getString(R.string.error_root_helper_disconnected))
        return try {
            registerCallback(remote)
            val spec = TomlConfigBuilder.rootTunSpec(profile, globalSettings).let {
                if (profile.configServer == null) it else it.copy(
                    managedProfileJson = Json.encodeToString(EasyTierProfile.serializer(), profile),
                    machineId = cc.ptoe.easytier.compose.core.ConfigServerIdentity.get(context),
                )
            }
            remote.start(profile.id, toml, spec)
            // A managed session can wait indefinitely for its first server assignment.
            if (profile.configServer != null) {
                val managed = withTimeoutOrNull(15_000) {
                    mutableStatus.first {
                        (it.profileId == profile.id && it.configServerConnected != null) || it.state == RuntimeState.ERROR
                    }
                } ?: run {
                    stop()
                    return error(profile, context.getString(R.string.error_root_helper_start_timed_out))
                }
                if (managed.state == RuntimeState.ERROR) unbindInternal()
                return managed
            }
            // Wait for the daemon to reach RUNNING or ERROR. registerStatusCallback
            // immediately pushes the daemon's *current* state, which is STOPPED before
            // `remote.start(...)` takes effect — filtering for RUNNING/ERROR skips that
            // initial STOPPED (and the subsequent STARTING) so we don't bail out early
            // while the daemon is still doing DHCP to resolve the virtual IPv4.
            val settled = withTimeoutOrNull(15_000) {
                mutableStatus.first { it.state == RuntimeState.RUNNING || it.state == RuntimeState.ERROR }
            } ?: run {
                // Timed out — stop the daemon so the root process doesn't linger in
                // STARTING, leaving no way for the user to disconnect from ERROR.
                stop()
                return error(profile, context.getString(R.string.error_root_helper_start_timed_out))
            }
            if (settled.state == RuntimeState.ERROR) unbindInternal()
            settled
        } catch (cancellation: CancellationException) {
            // External cancellation (e.g. BootCompletedReceiver's 8s budget): the caller
            // intentionally bailed without waiting for startup to complete. The daemon
            // has already received `remote.start(...)` and will continue initializing in
            // its own root process — do NOT stop it. A later app launch re-attaches via
            // attachOrphanRoot().
            throw cancellation
        } catch (e: Throwable) {
            stop()
            error(profile, e.message ?: context.getString(R.string.error_root_helper_disconnected))
        }
    }

    /**
     * Reconnects to the daemon helper and queries its existing runtime. libsu may
     * request root/start a helper during binding; this path never calls remote.start.
     *
     * @return the daemon's [RootRuntimeStatus] if the reported state is starting, running,
     *  or stopping; `null` only when the queried state is stopped or error. Throws if the
     *  helper binding or status query fails; unknown is not converted to STOPPED.
     *  On a non-null return the transport stays bound and the caller should invoke
     *  [adopt] with the matched profile to receive pushed status updates.
     */
    suspend fun attach(): RootRuntimeStatus? {
        val remote = bindingAccess.attachExisting()

        // Replace a prior listener without dropping this still-live daemon binding.
        attachSession?.close()
        attachSession = null
        unregisterCallback(remote)

        val session = RootAttachSession<RootRuntimeStatus>(
            isAttachable = { root ->
                val state = runCatching { RuntimeState.valueOf(root.state) }.getOrNull()
                state != RuntimeState.STOPPED && state != RuntimeState.ERROR
            },
            onStatus = { root ->
                activeProfile?.let { profile -> mutableStatus.value = root.toRuntimeStatus(profile) }
            },
        )
        attachSession = session
        return try {
            session.attach(
                readStatus = {
                    check(remote.asBinder().isBinderAlive) { "Root service binder is dead" }
                    remote.status
                },
                registerCallback = { sink -> registerCallback(remote, sink, propagateFailure = true) },
                unregisterCallback = { unregisterCallback(remote) },
                unbind = { unbindInternal() },
            ).also { if (it == null && attachSession === session) attachSession = null }
        } catch (failure: Throwable) {
            if (attachSession === session) attachSession = null
            throw failure
        }
    }

    /** Adopts a previously attached root daemon and publishes its latest status. */
    fun adopt(root: RootRuntimeStatus, profile: EasyTierProfile): RuntimeStatus {
        activeProfile = profile
        attachSession?.adopt(root)
        return mutableStatus.value
    }

    override suspend fun stop() {
        // Ask the daemon to stop EasyTier + clean up + stopSelf (exits the daemon process).
        runCatching { service?.stop() }
        // Give the root process a brief moment to run stopRoot() before unbinding,
        // so stopSelf() can take effect and the daemon exits cleanly.
        delay(300)
        unbindInternal()
        activeProfile = null
        mutableStatus.value = RuntimeStatus.Stopped
    }

    private suspend fun unbindInternal() {
        withContext(NonCancellable) {
            val remote = service
            attachSession?.close()
            attachSession = null
            unregisterCallback(remote)
            withContext(Dispatchers.Main) {
                val oldConnection = connection
                bindGeneration++
                if (bound && oldConnection != null) runCatching { RootService.unbind(oldConnection) }
                bound = false
                connectionConnected = false
                connectionPending = false
                connection = null
                service = null
            }
        }
    }

    /**
     * Registers a push-based status callback with the daemon. Every status change
     * (STARTING -> RUNNING, peer list refresh, ERROR, STOPPED) is delivered via
     * [IRootStatusCallback.onStatusUpdated] instead of the app polling getStatus().
     * The daemon also immediately pushes the current status on registration.
     */
    private fun registerCallback(
        remote: IEasyTierRootService,
        onStatus: ((RootRuntimeStatus) -> Unit)? = null,
        propagateFailure: Boolean = false,
    ) {
        if (callback != null) return
        val registered = object : IRootStatusCallback.Stub() {
            override fun onStatusUpdated(root: RootRuntimeStatus) {
                if (service !== remote || callback !== this) return
                if (onStatus != null) {
                    onStatus(root)
                } else {
                    activeProfile?.let { profile -> mutableStatus.value = root.toRuntimeStatus(profile) }
                }
            }
        }
        callback = registered
        try {
            remote.registerStatusCallback(registered)
        } catch (failure: Throwable) {
            if (callback === registered) callback = null
            if (propagateFailure) throw failure
        }
    }

    private fun unregisterCallback(remote: IEasyTierRootService? = service) {
        val registered = callback ?: return
        callback = null
        runCatching { remote?.unregisterStatusCallback(registered) }
    }

    /**
     * Intent used to bind to the root service. Always uses [RootService.CATEGORY_DAEMON_MODE]
     * so the root process runs independently from the app lifecycle: when the app is
     * killed the daemon keeps EasyTier running, and on the next app launch [attach]
     * can reconnect to the same daemon process.
     */
    private fun daemonIntent(): Intent =
        Intent(context, EasyTierRootService::class.java)
            .addCategory(RootService.CATEGORY_DAEMON_MODE)

    private fun isBinderAlive(remote: IEasyTierRootService): Boolean =
        runCatching { remote.asBinder().isBinderAlive }.getOrDefault(false)

    private suspend fun bind(): IEasyTierRootService? = withRootBindingCancellationCleanup(
        cleanup = { unbindInternal() },
        block = { bindOrNull() },
    )

    private suspend fun bindOrNull(): IEasyTierRootService? {
        repeat(2) {
            // A dead binder or a prior onServiceDisconnected leaves bound=true in
            // libsu. Retire that connection and create a fresh one before waiting.
            val reusable = withContext(Dispatchers.Main) {
                val current = service
                if (current != null && connectionConnected && isBinderAlive(current)) {
                    return@withContext current
                }
                if (bound && connectionPending) return@withContext null

                attachSession?.disconnect()
                attachSession = null
                unregisterCallback(current)
                val oldConnection = connection
                if (bound && oldConnection != null) runCatching { RootService.unbind(oldConnection) }
                service = null
                connectionConnected = false
                connectionPending = false
                bound = false
                connection = null

                val generation = bindGeneration + 1
                bindGeneration = generation
                val newConnection = newServiceConnection(generation)
                connection = newConnection
                bound = true
                connectionPending = true
                try {
                    RootService.bind(daemonIntent(), newConnection)
                } catch (failure: Throwable) {
                    runCatching { RootService.unbind(newConnection) }
                    if (bindGeneration == generation) {
                        bindGeneration++
                        connection = null
                        service = null
                        bound = false
                        connectionConnected = false
                        connectionPending = false
                    }
                    throw failure
                }
                null
            }
            if (reusable != null) return reusable

            val connectedService = withTimeoutOrNull(15_000) {
                while (true) {
                    val current = service
                    if (current != null) {
                        if (isBinderAlive(current)) return@withTimeoutOrNull current
                        if (service === current) {
                            service = null
                            connectionConnected = false
                            connectionPending = false
                        }
                        return@withTimeoutOrNull null
                    }
                    if (bound && !connectionPending) return@withTimeoutOrNull null
                    delay(50)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
            if (connectedService != null) return connectedService

            val retryAfterDisconnect = !connectionPending
            unbindInternal()
            if (!retryAfterDisconnect) return null
        }
        return null
    }

    private fun RootRuntimeStatus.toRuntimeStatus(profile: EasyTierProfile): RuntimeStatus {
        val state = runCatching { RuntimeState.valueOf(state) }.getOrDefault(RuntimeState.ERROR)
        val peers = peersJson?.takeIf(String::isNotBlank)?.let { json ->
            runCatching { Json.decodeFromString(ListSerializer(RuntimePeer.serializer()), json) }.getOrDefault(emptyList())
        }.orEmpty()
        val portal = wireguardPortalJson?.takeIf(String::isNotBlank)?.let { json ->
            runCatching { Json.decodeFromString(WireGuardPortalInfo.serializer(), json) }.getOrNull()
        }
        // Prefer the profileId reported by the daemon (matches the running instance);
        // fall back to the caller-supplied profile for the start flow where the daemon
        // hasn't reported yet.
        val effectiveProfileId = profileId ?: profile.id
        return RuntimeStatus(state, effectiveProfileId, profile.tunMode, virtualIpv4, tunDevice, error, peers, hostname, natType, portal, configServerConnected, managedNetworkName)
    }

    private fun error(profile: EasyTierProfile, message: String): RuntimeStatus =
        RuntimeStatus(RuntimeState.ERROR, profile.id, profile.tunMode, null, null, message).also { mutableStatus.value = it }
}
