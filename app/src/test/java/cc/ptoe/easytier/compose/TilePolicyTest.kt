package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.tile.TileAction
import cc.ptoe.easytier.compose.tile.TilePolicy
import org.junit.Assert.*
import org.junit.Test

class TilePolicyTest {
    @Test fun `only running is active and transitions cannot be toggled`() {
        for (state in RuntimeState.entries) {
            assertEquals(state == RuntimeState.RUNNING, TilePolicy.isActive(state))
            val expected = when (state) {
                RuntimeState.RUNNING -> TileAction.DISCONNECT
                RuntimeState.STARTING, RuntimeState.STOPPING -> TileAction.NONE
                else -> TileAction.CONNECT
            }
            assertEquals(expected, TilePolicy.action(state))
        }
    }

    @Test fun `delayed and repeated commands never reverse a newer runtime state`() {
        for (state in RuntimeState.entries) {
            assertEquals(state == RuntimeState.STOPPED || state == RuntimeState.ERROR,
                TilePolicy.accept(TileAction.CONNECT, state))
            assertEquals(state == RuntimeState.RUNNING,
                TilePolicy.accept(TileAction.DISCONNECT, state))
            assertFalse(TilePolicy.accept(TileAction.NONE, state))
            assertEquals(state != RuntimeState.STARTING && state != RuntimeState.STOPPING,
                TilePolicy.accept(TileAction.RECOVER_AND_TOGGLE, state))
        }
    }
    @Test fun `saved selection wins and missing selection falls back without inventing a profile`() {
        assertNull(TilePolicy.selectedProfile(emptyList(), null))
        val first = cc.ptoe.easytier.compose.data.EasyTierProfile(
            id = "first", name = "First", networkName = "network", networkSecret = "",
            virtualIpv4 = null, dhcp = true, enableMagicDns = false,
            tunMode = cc.ptoe.easytier.compose.data.TunMode.VPN_SERVICE,
        )
        val selected = first.copy(id = "selected")
        assertEquals(selected, TilePolicy.selectedProfile(listOf(first, selected), "selected"))
        assertEquals(first, TilePolicy.selectedProfile(listOf(first, selected), null))
        assertEquals(first, TilePolicy.selectedProfile(listOf(first, selected), "deleted"))
    }
}
