package cc.ptoe.easytier.compose.transport.vpn

import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-local authority shared by the transport and its Android service. */
internal class VpnLifecyclePolicy {
    private val mutableStatus = MutableStateFlow(RuntimeStatus.Stopped)
    val status = mutableStatus.asStateFlow()
    private var session = 0L
    private var requestSequence = 0L
    private var request: Long? = null
    private var serviceRequest: Long? = null
    private var serviceCleanup: (() -> Unit)? = null
    private var requestedIpv4: String? = null
    private var requestedRoutes: List<String> = emptyList()

    @Synchronized
    fun begin(profileId: String, tunMode: TunMode): Long {
        session++
        request = null
        serviceRequest = null
        requestedIpv4 = null
        requestedRoutes = emptyList()
        mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, profileId, tunMode, null, null, null)
        return session
    }

    @Synchronized
    fun isSessionCurrent(expected: Long): Boolean = expected == session && isActive()

    @Synchronized
    fun failSession(expected: Long, error: String): RuntimeStatus {
        if (isSessionCurrent(expected)) {
            mutableStatus.value = mutableStatus.value.copy(state = RuntimeState.ERROR, tunDevice = null, error = error)
        }
        return mutableStatus.value
    }

    @Synchronized
    fun establish(
        profileId: String,
        ipv4Cidr: String,
        routes: List<String>,
        expectedSession: Long? = null,
        launch: (Long) -> Unit,
    ): RuntimeStatus {
        if (!isActive() || mutableStatus.value.profileId != profileId ||
            (expectedSession != null && expectedSession != session)
        ) return mutableStatus.value
        if (requestedIpv4 == ipv4Cidr && requestedRoutes == routes) return mutableStatus.value
        requestedIpv4 = ipv4Cidr
        requestedRoutes = routes.toList()
        val next = ++requestSequence
        request = next
        mutableStatus.value = mutableStatus.value.copy(
            state = RuntimeState.STARTING,
            virtualIpv4 = ipv4Cidr,
            tunDevice = null,
            error = null,
        )
        try {
            launch(next)
        } catch (error: Exception) {
            terminated(next, error.message ?: error.javaClass.simpleName)
        }
        return mutableStatus.value
    }

    @Synchronized
    fun runIfCurrent(expected: Long, onStop: (() -> Unit)? = null, action: () -> Unit): Boolean {
        if (request != expected || !isActive()) return false
        serviceRequest = expected
        serviceCleanup = onStop
        action()
        return true
    }

    @Synchronized
    fun ready(expected: Long, device: String) {
        if (request == expected && isActive()) {
            mutableStatus.value = mutableStatus.value.copy(state = RuntimeState.RUNNING, tunDevice = device)
        }
    }

    @Synchronized
    fun terminated(expected: Long, error: String? = null) {
        if ((request != expected && serviceRequest != expected) || !isActive()) return
        mutableStatus.value = mutableStatus.value.copy(
            state = if (error == null) RuntimeState.STOPPED else RuntimeState.ERROR,
            tunDevice = null,
            error = error,
        )
        releaseService()
    }

    @Synchronized
    fun stop(stopService: () -> Unit) {
        request = null
        serviceRequest = null
        requestedIpv4 = null
        requestedRoutes = emptyList()
        mutableStatus.value = RuntimeStatus.Stopped
        try {
            releaseService()
        } finally {
            stopService()
        }
    }

    private fun releaseService() {
        val cleanup = serviceCleanup
        serviceCleanup = null
        cleanup?.invoke()
    }

    private fun isActive() = mutableStatus.value.state == RuntimeState.STARTING ||
        mutableStatus.value.state == RuntimeState.RUNNING
}
