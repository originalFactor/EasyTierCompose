package cc.ptoe.easytier.compose.core

import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RootSessionRecoveryTest {
    private val profile = EasyTierProfile(id = "root", name = "Root", networkName = "net", networkSecret = "", virtualIpv4 = null, dhcp = true, enableMagicDns = false, tunMode = TunMode.ROOT_TUN)
    private fun running() = RuntimeStatus.Stopped.copy(state = RuntimeState.RUNNING, profileId = profile.id, tunMode = TunMode.ROOT_TUN)

    @Test fun `cold live daemon is adopted from its own profile without starting or stopping it`() = runBlocking {
        var stops = 0
        var adopted: EasyTierProfile? = null
        val recovery = RootSessionRecovery(query = { running() }, profileId = { it.profileId }, adopt = { raw, p -> adopted = p; raw }, stop = { stops++ })
        val result = recovery.recover(null) { if (it == profile.id) profile else null }
        assertEquals(profile, adopted)
        assertEquals(RuntimeState.RUNNING, result?.status?.state)
        assertEquals(0, stops)
    }

    @Test fun `existing local root ownership does not hide a stopped or disappeared daemon`() = runBlocking {
        var queries = 0
        var snapshot: RuntimeStatus? = running()
        val recovery = RootSessionRecovery(query = { queries++; snapshot }, profileId = { it.profileId }, adopt = { raw, _ -> raw }, stop = {})
        assertEquals(RuntimeState.RUNNING, recovery.recover(profile) { profile }?.status?.state)
        snapshot = null
        val gone = recovery.recover(profile) { profile }
        assertEquals(RuntimeState.STOPPED, gone?.status?.state)
        assertNull(gone?.profile)
        assertEquals(2, queries)
    }

    @Test fun `foreground VPN ownership is left alone without root queries`() = runBlocking {
        var queries = 0
        val recovery = RootSessionRecovery(query = { queries++; running() }, profileId = { it.profileId }, adopt = { raw, _ -> raw }, stop = {})
        assertNull(recovery.recover(profile.copy(tunMode = TunMode.VPN_SERVICE)) { profile })
        assertEquals(0, queries)
    }

    @Test fun `deleted daemon profile is stopped rather than presented as another saved profile`() = runBlocking {
        var stopped = false
        val recovery = RootSessionRecovery(query = { running() }, profileId = { it.profileId }, adopt = { _, _ -> error("must not adopt") }, stop = { stopped = true })
        val result = recovery.recover(null) { null }
        assertTrue(stopped)
        assertNull(result?.profile)
        assertEquals(RuntimeState.STOPPED, result?.status?.state)
    }

    @Test fun `failed daemon query does not fabricate a stopped state`() = runBlocking {
        val recovery = RootSessionRecovery<RuntimeStatus>(query = { throw IllegalStateException("binder failed") }, profileId = { it.profileId }, adopt = { raw, _ -> raw }, stop = {})
        try {
            recovery.recover(profile) { profile }
            fail("expected failure")
        } catch (expected: IllegalStateException) {
            assertEquals("binder failed", expected.message)
        }
    }
}
