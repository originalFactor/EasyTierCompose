package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.core.RootSessionRecovery
import cc.ptoe.easytier.compose.core.restoreConfiguredRoot
import cc.ptoe.easytier.compose.core.restoreRuntimeSafely
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.tile.TileAction
import cc.ptoe.easytier.compose.tile.TileCommandController
import cc.ptoe.easytier.compose.tile.TileCommandResult
import cc.ptoe.easytier.compose.tile.TilePolicy
import cc.ptoe.easytier.compose.tile.TileRuntime
import cc.ptoe.easytier.compose.transport.root.RootAttachSession
import cc.ptoe.easytier.compose.transport.root.RootBindingAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RootTileRestorationTest {
    private val rootProfile = EasyTierProfile(
        id = "surviving-root", name = "Root", networkName = "network", networkSecret = "",
        virtualIpv4 = null, dhcp = true, enableMagicDns = false, tunMode = TunMode.ROOT_TUN,
    )

    private class Daemon(var state: RuntimeState = RuntimeState.RUNNING) {
        var alive = true
        var tunnelStarts = 0
        var tunnelStops = 0
        var queries = 0
    }

    /** Runs the production binding, attach, recovery and Tile command seams together. */
    private inner class Client(private val daemon: Daemon) : TileRuntime {
        var binder: Daemon? = null
        var binds = 0
        val access = RootBindingAccess(
            existing = { binder }, isAlive = { it.alive },
            bindDaemon = { binds++; daemon.also { binder = it } },
        )
        override var status = RuntimeStatus.Stopped
        private val attach = RootAttachSession<RuntimeStatus>(
            isAttachable = { it.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING, RuntimeState.STOPPING) },
            onStatus = { status = it },
        )
        private val recovery = RootSessionRecovery(
            query = {
                val remote = access.attachExisting()
                attach.attach(
                    readStatus = {
                        remote.queries++
                        RuntimeStatus(remote.state, rootProfile.id, TunMode.ROOT_TUN, null, null, null)
                    },
                    registerCallback = {}, unregisterCallback = {}, unbind = { binder = null },
                )
            },
            profileId = { it.profileId },
            adopt = { snapshot, _ -> attach.adopt(snapshot)!! },
            stop = { stop() },
        )
        override suspend fun restore() {
            status = recovery.recover(null) { id -> rootProfile.takeIf { it.id == id } }!!.status
        }
        override suspend fun selection() = rootProfile to GlobalSettings()
        override suspend fun needsVpnConsent(profile: EasyTierProfile): Boolean = error("Root must not launch VPN consent")
        override suspend fun start(profile: EasyTierProfile, settings: GlobalSettings) { daemon.tunnelStarts++ }
        override suspend fun stop() {
            daemon.tunnelStops++
            daemon.state = RuntimeState.STOPPED
            status = RuntimeStatus.Stopped
        }
    }

    @Test fun `cold app and recreated tile restore running daemon as active and stop that same runtime`() = runBlocking {
        val daemon = Daemon()
        val coldClient = Client(daemon)
        val controller = TileCommandController(coldClient)
        assertTrue(TilePolicy.isActive(controller.refresh().state))
        assertEquals(1, coldClient.binds)
        // System UI recreates its Tile/controller; daemon is not restarted.
        val recreatedTile = TileCommandController(coldClient)
        assertTrue(TilePolicy.isActive(recreatedTile.refresh().state))
        assertEquals(1, coldClient.binds)
        recreatedTile.execute(TileAction.DISCONNECT)
        assertEquals(1, daemon.tunnelStops)
        assertEquals(0, daemon.tunnelStarts)
        assertFalse(TilePolicy.isActive(coldClient.status.state))
        assertTrue(daemon.queries >= 3)
    }

    @Test fun `cold tile tap stops recovered root daemon instead of toggling stale stopped state`() = runBlocking {
        val daemon = Daemon()
        val coldClient = Client(daemon)
        val controller = TileCommandController(coldClient)

        // Direction comes from the recovered daemon state, never the tile's cold default.
        val command = TilePolicy.commandForClick()
        assertEquals(TileAction.RECOVER_AND_TOGGLE, command)
        assertEquals(TileCommandResult.Done, controller.execute(command))

        assertEquals(1, daemon.tunnelStops)
        assertEquals(0, daemon.tunnelStarts)
        assertEquals(1, coldClient.binds)
        assertFalse(TilePolicy.isActive(coldClient.status.state))
    }

    @Test fun `stopped or failed daemon never renders active and stale disconnect never starts it`() = runBlocking {
        for (state in listOf(RuntimeState.STOPPED, RuntimeState.ERROR)) {
            val daemon = Daemon(state)
            val client = Client(daemon)
            val controller = TileCommandController(client)
            assertFalse(TilePolicy.isActive(controller.refresh().state))
            controller.execute(TileAction.DISCONNECT)
            assertEquals(0, daemon.tunnelStarts)
            assertEquals(0, daemon.tunnelStops)
        }
        val daemon = Daemon()
        val client = Client(daemon)
        val controller = TileCommandController(client)
        assertTrue(TilePolicy.isActive(controller.refresh().state))
        daemon.state = RuntimeState.STOPPED
        assertFalse(TilePolicy.isActive(controller.refresh().state))
        assertEquals(0, daemon.tunnelStarts)
    }

    @Test fun `empty VPN-only and no-TUN configurations do not bind root`() = runBlocking {
        for (profiles in listOf(emptyList(), listOf(rootProfile.copy(tunMode = TunMode.VPN_SERVICE)), listOf(rootProfile.copy(tunMode = TunMode.NO_TUN)))) {
            restoreConfiguredRoot(profiles) { error("gratuitous root bind") }
        }
        val client = Client(Daemon())
        restoreConfiguredRoot(listOf(rootProfile.copy(tunMode = TunMode.VPN_SERVICE), rootProfile)) { client.restore() }
        assertEquals(1, client.binds)
        assertTrue(TilePolicy.isActive(client.status.state))
    }

    @Test fun `binding denial is contained at activity restoration and preserves last actual state`() = runBlocking {
        val denied = SecurityException("root denied")
        val access = RootBindingAccess<Daemon>({ null }, { it.alive }, { throw denied })
        var reported: Exception? = null
        var status = RuntimeStatus(RuntimeState.RUNNING, rootProfile.id, TunMode.ROOT_TUN, null, null, null)
        restoreRuntimeSafely(onFailure = { reported = it }) {
            access.attachExisting()
            status = RuntimeStatus.Stopped
        }
        assertSame(denied, reported)
        assertEquals(RuntimeState.RUNNING, status.state)
    }
}
