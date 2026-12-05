package cc.ptoe.easytier.compose.transport.vpn

import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnLifecyclePolicyTest {
    private val policy = VpnLifecyclePolicy()
    private val profileId = "vpn-profile"
    private val cidr = "10.10.0.1/24"
    private val routes = listOf("10.10.0.0/24")

    private fun begin(): Long = policy.begin(profileId, TunMode.VPN_SERVICE)

    private fun establish(cidr: String = this.cidr, routes: List<String> = this.routes): Long {
        var request = -1L
        policy.establish(profileId, cidr, routes) { request = it }
        return request
    }

    @Test
    fun `enqueueing service does not claim VPN readiness`() {
        begin()
        val request = establish()

        assertEquals(RuntimeState.STARTING, policy.status.value.state)
        assertEquals(cidr, policy.status.value.virtualIpv4)
        assertNull(policy.status.value.tunDevice)

        policy.ready(request, "Android VPN")
        assertEquals(RuntimeState.RUNNING, policy.status.value.state)
        assertEquals("Android VPN", policy.status.value.tunDevice)
    }

    @Test
    fun `repeated polls do not enqueue duplicate service starts`() {
        begin()
        val request = establish()
        policy.establish(profileId, cidr, routes) { error("duplicate start") }
        assertEquals(RuntimeState.STARTING, policy.status.value.state)

        policy.ready(request, "Android VPN")
        policy.establish(profileId, cidr, routes) { error("duplicate start") }
        assertEquals(RuntimeState.RUNNING, policy.status.value.state)
    }

    @Test
    fun `changed routes wait for new tunnel and ignore superseded readiness`() {
        begin()
        val oldRequest = establish()
        policy.ready(oldRequest, "Android VPN")
        val newRequest = establish(routes = routes + "192.168.1.0/24")

        policy.ready(oldRequest, "Android VPN")
        assertEquals(RuntimeState.STARTING, policy.status.value.state)
        assertNull(policy.status.value.tunDevice)
        policy.ready(newRequest, "Android VPN")
        assertEquals(RuntimeState.RUNNING, policy.status.value.state)
    }

    @Test
    fun `interface or native attach failure stays visible after destruction and polling`() {
        begin()
        val request = establish()
        policy.terminated(request, "setTunFd=1")
        policy.terminated(request)
        policy.ready(request, "Android VPN")
        policy.establish(profileId, "10.10.0.2/24", routes) { error("failed session restarted") }

        assertEquals(RuntimeState.ERROR, policy.status.value.state)
        assertEquals("setTunFd=1", policy.status.value.error)
        assertNull(policy.status.value.tunDevice)
    }

    @Test
    fun `revocation or unexpected destruction cannot be resurrected by resolved address`() {
        begin()
        val request = establish()
        policy.ready(request, "Android VPN")
        policy.terminated(request)
        policy.establish(profileId, "10.10.0.2/24", routes) { error("revoked VPN restarted") }

        assertEquals(RuntimeState.STOPPED, policy.status.value.state)
        assertNull(policy.status.value.tunDevice)
        assertFalse(policy.runIfCurrent(request) { error("stale service command executed") })
    }

    @Test
    fun `foreground launch failure is terminal even when routes change`() {
        begin()
        policy.establish(profileId, cidr, routes) { throw IllegalStateException("FGS denied") }
        policy.establish(profileId, cidr, routes + "192.168.1.0/24") { error("launch failure retried") }

        assertEquals(RuntimeState.ERROR, policy.status.value.state)
        assertEquals("FGS denied", policy.status.value.error)
    }

    @Test
    fun `stop invalidates pending consent and queued service callbacks`() {
        val session = begin()
        val request = establish()
        policy.stop { }
        policy.ready(request, "Android VPN")
        policy.terminated(request, "late failure")
        policy.failSession(session, "late permission denial")
        policy.establish(profileId, cidr, routes) { error("stopped VPN restarted") }

        assertEquals(RuntimeStatus.Stopped, policy.status.value)
        assertFalse(policy.isSessionCurrent(session))
        assertFalse(policy.runIfCurrent(request) { error("queued service started after stop") })
    }

    @Test
    fun `explicit restart recovers but old service cannot change new attempt`() {
        val oldSession = begin()
        val oldRequest = establish()
        policy.terminated(oldRequest, "establish failed")
        val newSession = begin()
        val newRequest = establish()
        assertTrue(newRequest > oldRequest)
        assertTrue(policy.isSessionCurrent(newSession))

        policy.failSession(oldSession, "old permission result")
        policy.terminated(oldRequest)
        policy.ready(oldRequest, "Android VPN")
        assertEquals(RuntimeState.STARTING, policy.status.value.state)
        assertNull(policy.status.value.error)
        assertTrue(policy.runIfCurrent(newRequest) { policy.ready(newRequest, "Android VPN") })
        assertEquals(RuntimeState.RUNNING, policy.status.value.state)
    }

    @Test
    fun `consent result from earlier start cannot enqueue service for replacement session`() {
        val oldSession = begin()
        val currentSession = begin()
        policy.establish(profileId, cidr, routes, oldSession) { error("stale consent started VPN") }

        assertEquals(RuntimeState.STARTING, policy.status.value.state)
        assertNull(policy.status.value.virtualIpv4)
        var dispatched = false
        policy.establish(profileId, cidr, routes, currentSession) { dispatched = true }
        assertTrue(dispatched)
    }

    @Test
    fun `existing service destruction stops a pending route replacement in the same session`() {
        begin()
        val request = establish()
        policy.runIfCurrent(request) { policy.ready(request, "Android VPN") }
        val replacement = establish(routes = routes + "192.168.1.0/24")
        policy.terminated(request)

        assertEquals(RuntimeState.STOPPED, policy.status.value.state)
        assertFalse(policy.runIfCurrent(replacement) { error("destroyed service was restarted") })
    }

    @Test
    fun `stop releases a system-bound VPN before requesting service destruction`() {
        begin()
        val request = establish()
        val events = mutableListOf<String>()
        policy.runIfCurrent(request, onStop = { events += "close tun and foreground" }) {
            policy.ready(request, "Android VPN")
        }

        policy.stop { events += "stop started service" }

        assertEquals(listOf("close tun and foreground", "stop started service"), events)
        assertFalse(policy.runIfCurrent(request) { error("late command recreated tun") })
        policy.terminated(request)
        assertEquals(2, events.size)
    }

    @Test
    fun `revocation and interface failure release a bound service exactly once`() {
        for (error in listOf(null, "setTunFd=1")) {
            begin()
            val request = establish()
            var closes = 0
            policy.runIfCurrent(request, onStop = { closes++ }) {
                policy.ready(request, "Android VPN")
            }

            policy.terminated(request, error)
            policy.terminated(request)
            assertEquals(1, closes)
            assertEquals(if (error == null) RuntimeState.STOPPED else RuntimeState.ERROR, policy.status.value.state)
            policy.stop { }
            assertEquals(1, closes)
        }
    }

    @Test
    fun `old service destruction cannot close explicitly restarted tunnel`() {
        begin()
        val oldRequest = establish()
        var oldCloses = 0
        policy.runIfCurrent(oldRequest, onStop = { oldCloses++ }) { policy.ready(oldRequest, "old") }
        policy.stop { }
        begin()
        val newRequest = establish()
        var newCloses = 0
        policy.runIfCurrent(newRequest, onStop = { newCloses++ }) { policy.ready(newRequest, "new") }

        policy.terminated(oldRequest)
        assertEquals(1, oldCloses)
        assertEquals(0, newCloses)
        assertEquals(RuntimeState.RUNNING, policy.status.value.state)
        policy.stop { }
        assertEquals(1, newCloses)
    }
}
