package cc.ptoe.easytier.compose.tile

import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test

class TileCommandControllerTest {
    private class Runtime : TileRuntime {
        override var status = RuntimeStatus.Stopped
        var profile: EasyTierProfile? = EasyTierProfile(id = "selected", name = "Selected", networkName = "network", networkSecret = "", virtualIpv4 = null, dhcp = true, enableMagicDns = false, tunMode = TunMode.VPN_SERVICE)
        val settings = GlobalSettings(mtu = 1400)
        var consent = false
        var consentChecks = 0
        var starts = 0
        var stops = 0
        var restores = 0
        var restored: RuntimeStatus? = null
        var restoreGate: CompletableDeferred<Unit>? = null
        var startGate: CompletableDeferred<Unit>? = null
        var failStart = false
        var revokeDuringStart = false
        override suspend fun restore() {
            restores++
            restoreGate?.await()
            restored?.let { status = it }
        }
        override suspend fun selection() = profile?.let { it to settings }
        override suspend fun needsVpnConsent(profile: EasyTierProfile): Boolean { consentChecks++; return consent }
        override suspend fun start(profile: EasyTierProfile, settings: GlobalSettings) {
            assertEquals(this.profile, profile)
            assertEquals(this.settings, settings)
            starts++
            startGate?.await()
            if (failStart) throw IllegalStateException("start failed")
            if (revokeDuringStart) {
                consent = true
                status = RuntimeStatus(RuntimeState.ERROR, profile.id, profile.tunMode, null, null, "permission revoked")
            } else {
                status = RuntimeStatus(RuntimeState.RUNNING, profile.id, profile.tunMode, null, null, null)
            }
        }
        override suspend fun stop() { stops++; status = RuntimeStatus.Stopped }
    }

    @Test fun `cold granted VPN and root connect headlessly with saved settings`() = runBlocking {
        for (mode in listOf(TunMode.VPN_SERVICE, TunMode.ROOT_TUN)) {
            val runtime = Runtime().apply { profile = profile!!.copy(tunMode = mode) }
            val controller = TileCommandController(runtime)
            assertEquals(TileCommandResult.Done, controller.execute(TileAction.CONNECT))
            assertEquals(1, runtime.starts)
            assertEquals(if (mode == TunMode.VPN_SERVICE) 1 else 0, runtime.consentChecks)
            assertEquals(1, runtime.restores)
        }
    }

    @Test fun `only missing VPN permission requests foreground and never starts prematurely`() = runBlocking {
        for (command in listOf(TileAction.CONNECT, TileAction.RECOVER_AND_TOGGLE)) {
            val runtime = Runtime().apply { consent = true }
            val controller = TileCommandController(runtime)
            assertEquals(TileCommandResult.ConsentRequired(TileAction.CONNECT), controller.execute(command))
            assertEquals(0, runtime.starts)
            assertEquals(1, runtime.consentChecks)
            runtime.consent = false
            assertEquals(TileCommandResult.Done, controller.execute(command))
            assertEquals(1, runtime.starts)
        }
    }

    @Test fun `permission revoked between preflight and start returns explicit consent fallback`() = runBlocking {
        val runtime = Runtime().apply { revokeDuringStart = true }
        assertEquals(TileCommandResult.ConsentRequired(TileAction.CONNECT), TileCommandController(runtime).execute(TileAction.CONNECT))
        assertEquals(1, runtime.starts)
        assertEquals(RuntimeState.ERROR, runtime.status.state)
    }

    @Test fun `tap waits for initial reconciliation and uses the restored state`() = runBlocking {
        val runtime = Runtime().apply {
            profile = profile!!.copy(tunMode = TunMode.ROOT_TUN)
            restored = RuntimeStatus(RuntimeState.RUNNING, "daemon-profile", TunMode.ROOT_TUN, null, "easytier0", null)
            restoreGate = CompletableDeferred()
        }
        val controller = TileCommandController(runtime)
        val initialRefresh = async(start = CoroutineStart.UNDISPATCHED) { controller.refresh() }
        val tap = async(start = CoroutineStart.UNDISPATCHED) {
            controller.execute(TileAction.RECOVER_AND_TOGGLE)
        }
        assertFalse("tap must wait for the initial reconciliation", tap.isCompleted)
        runtime.restoreGate!!.complete(Unit)
        assertTrue(TilePolicy.isActive(initialRefresh.await().state))
        assertEquals(TileCommandResult.Done, tap.await())
        assertEquals(1, runtime.stops)
        assertEquals(0, runtime.starts)
        assertEquals(0, runtime.consentChecks)
    }

    @Test fun `recreated tile ignores duplicate toggle while first waits for initial reconciliation`() = runBlocking {
        for (initialState in listOf(RuntimeState.STOPPED, RuntimeState.RUNNING)) {
            val runtime = Runtime().apply {
                profile = profile!!.copy(tunMode = TunMode.ROOT_TUN)
                restoreGate = CompletableDeferred()
            }
            val controller = TileCommandController(runtime)
            val initialRefresh = async(start = CoroutineStart.UNDISPATCHED) { controller.refresh() }
            // The command belongs to the process; destroying its service only cancels the observer.
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                controller.execute(TileAction.RECOVER_AND_TOGGLE)
            }
            val oldService = launch(start = CoroutineStart.UNDISPATCHED) { first.await() }
            oldService.cancelAndJoin()
            assertFalse("first toggle must wait, not be suppressed by refresh", first.isCompleted)
            assertEquals(0, runtime.starts + runtime.stops)
            val recreatedServiceClick = async(start = CoroutineStart.UNDISPATCHED) {
                controller.execute(TileAction.RECOVER_AND_TOGGLE)
            }
            assertTrue("duplicate must be ignored, not queued behind recovery", recreatedServiceClick.isCompleted)
            assertEquals(TileCommandResult.Done, recreatedServiceClick.await())
            runtime.status = RuntimeStatus(initialState, runtime.profile!!.id, TunMode.ROOT_TUN, null, null, null)
            runtime.restoreGate!!.complete(Unit)
            assertEquals(initialState, initialRefresh.await().state)
            assertEquals(TileCommandResult.Done, first.await())
            val finalState = controller.refresh().state
            assertEquals(if (initialState == RuntimeState.STOPPED) RuntimeState.RUNNING else RuntimeState.STOPPED, finalState)
            assertEquals(if (initialState == RuntimeState.STOPPED) 1 else 0, runtime.starts)
            assertEquals(if (initialState == RuntimeState.RUNNING) 1 else 0, runtime.stops)
            assertEquals("ignored click must never reconcile or execute later", 3, runtime.restores)
            // A new intentional click after completion must still work.
            assertEquals(TileCommandResult.Done, controller.execute(TileAction.RECOVER_AND_TOGGLE))
            assertEquals(1, runtime.starts)
            assertEquals(1, runtime.stops)
        }
    }

    @Test fun `cancelled toggle waiting for refresh releases admission for a later click`() = runBlocking {
        val runtime = Runtime().apply { restoreGate = CompletableDeferred() }
        val controller = TileCommandController(runtime)
        val initialRefresh = async(start = CoroutineStart.UNDISPATCHED) { controller.refresh() }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            controller.execute(TileAction.RECOVER_AND_TOGGLE)
        }
        cancelled.cancelAndJoin()
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            controller.execute(TileAction.RECOVER_AND_TOGGLE)
        }
        assertFalse(next.isCompleted)
        runtime.restoreGate!!.complete(Unit)
        initialRefresh.await()
        assertEquals(TileCommandResult.Done, next.await())
        assertEquals(1, runtime.starts)
        assertEquals(0, runtime.stops)
    }

    @Test fun `duplicate toggle during start is ignored until the admitted command finishes`() = runBlocking {
        val runtime = Runtime().apply { startGate = CompletableDeferred() }
        val controller = TileCommandController(runtime)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            controller.execute(TileAction.RECOVER_AND_TOGGLE)
        }
        assertEquals(1, runtime.starts)
        assertFalse(first.isCompleted)
        assertEquals(TileCommandResult.Done, controller.execute(TileAction.RECOVER_AND_TOGGLE))
        runtime.startGate!!.complete(Unit)
        assertEquals(TileCommandResult.Done, first.await())
        assertEquals(RuntimeState.RUNNING, controller.refresh().state)
        assertEquals(1, runtime.starts)
        assertEquals(0, runtime.stops)
    }

    @Test fun `cold live root restore renders active and disconnects existing tunnel without start or consent`() = runBlocking {
        val runtime = Runtime().apply { restored = RuntimeStatus(RuntimeState.RUNNING, "daemon-profile", TunMode.ROOT_TUN, null, "easytier0", null) }
        val controller = TileCommandController(runtime)
        assertTrue(TilePolicy.isActive(controller.refresh().state))
        assertEquals(TileCommandResult.Done, controller.execute(TileAction.DISCONNECT))
        assertEquals(1, runtime.stops)
        assertEquals(0, runtime.starts)
        assertEquals(0, runtime.consentChecks)
    }

    @Test fun `stale disconnect cannot create a new tunnel after daemon disappears`() = runBlocking {
        val runtime = Runtime()
        val controller = TileCommandController(runtime)
        assertFalse(TilePolicy.isActive(controller.refresh().state))
        assertEquals(TileCommandResult.Done, controller.execute(TileAction.DISCONNECT))
        assertEquals(0, runtime.starts)
        assertEquals(0, runtime.stops)
    }

    @Test fun `missing saved profile and transitional runtime do not request UI or start`() = runBlocking {
        val runtime = Runtime().apply { profile = null }
        val controller = TileCommandController(runtime)
        assertEquals(TileCommandResult.MissingProfile, controller.execute(TileAction.CONNECT))
        for (state in listOf(RuntimeState.STARTING, RuntimeState.STOPPING)) {
            runtime.status = RuntimeStatus(state, "existing", TunMode.ROOT_TUN, null, null, null)
            assertEquals(TileCommandResult.Done, controller.execute(TileAction.CONNECT))
            assertEquals(TileCommandResult.Done, controller.execute(TileAction.RECOVER_AND_TOGGLE))
        }
        assertEquals(0, runtime.starts)
        assertEquals(0, runtime.consentChecks)
    }

    @Test fun `duplicate connect waits for in-flight start and does not start twice`() = runBlocking {
        val runtime = Runtime().apply { startGate = CompletableDeferred() }
        val controller = TileCommandController(runtime)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { controller.execute(TileAction.CONNECT) }
        assertEquals(1, runtime.starts)
        val duplicate = async(start = CoroutineStart.UNDISPATCHED) { controller.execute(TileAction.CONNECT) }
        assertFalse("duplicate command must queue behind the active command", duplicate.isCompleted)
        runtime.startGate!!.complete(Unit)
        assertEquals(TileCommandResult.Done, pending.await())
        assertEquals(TileCommandResult.Done, duplicate.await())
        assertEquals(1, runtime.starts)
    }

    @Test fun `command cancellation releases serialization for a later click`() = runBlocking {
        val runtime = Runtime().apply { startGate = CompletableDeferred() }
        val controller = TileCommandController(runtime)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { controller.execute(TileAction.CONNECT) }
        assertEquals(1, runtime.starts)
        pending.cancelAndJoin()
        runtime.status = RuntimeStatus.Stopped
        runtime.startGate = null
        assertEquals(TileCommandResult.Done, controller.execute(TileAction.CONNECT))
        assertEquals(2, runtime.starts)
    }

    @Test fun `start failure releases serialization for next explicit click`() = runBlocking {
        for (command in listOf(TileAction.CONNECT, TileAction.RECOVER_AND_TOGGLE)) {
            val runtime = Runtime().apply { failStart = true }
            val controller = TileCommandController(runtime)
            try {
                controller.execute(command)
                fail("expected failure")
            } catch (_: IllegalStateException) { }
            runtime.failStart = false
            assertEquals(TileCommandResult.Done, controller.execute(command))
            assertEquals(2, runtime.starts)
        }
    }
    @Test fun `tile retries transient refresh failure and never reports stopped while unavailable`() = runBlocking {
        val status = MutableStateFlow(RuntimeStatus.Stopped)
        var attempts = 0
        var retries = 0
        val rendered = mutableListOf<Pair<RuntimeState, Boolean>>()
        val recovered = RuntimeStatus(RuntimeState.RUNNING, "root-profile", TunMode.ROOT_TUN, null, "easytier0", null)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            observeTileStatus(
                refresh = {
                    attempts++
                    if (attempts == 1) throw IllegalStateException("temporary status query failure")
                    status.value = recovered
                    recovered
                },
                status = status,
                retryDelay = { retries++ },
                onRefreshFailure = {},
                onRender = { state, unavailable -> rendered += state to unavailable },
            )
        }

        assertEquals(2, attempts)
        assertEquals(1, retries)
        assertEquals(listOf(RuntimeState.ERROR to true, RuntimeState.RUNNING to false), rendered)
        assertFalse(rendered.any { it.first == RuntimeState.STOPPED })
        observer.cancelAndJoin()
    }
    @Test fun `tile retry delay is cancelled with the listening observer`() = runBlocking {
        var attempts = 0
        val waitingForRetry = CompletableDeferred<Unit>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            observeTileStatus(
                refresh = {
                    attempts++
                    throw IllegalStateException("temporary status query failure")
                },
                status = MutableStateFlow(RuntimeStatus.Stopped),
                retryDelay = {
                    waitingForRetry.complete(Unit)
                    awaitCancellation()
                },
                onRefreshFailure = {},
                onRender = { _, _ -> },
            )
        }

        waitingForRetry.await()
        observer.cancelAndJoin()
        assertEquals(1, attempts)
    }
    @Test fun `tile click during status retry runs its own authoritative toggle`() = runBlocking {
        val runtime = Runtime()
        val controller = TileCommandController(runtime)
        val status = MutableStateFlow(RuntimeStatus.Stopped)
        val retryStarted = CompletableDeferred<Unit>()
        val continueRetry = CompletableDeferred<Unit>()
        var refreshAttempts = 0
        val rendered = mutableListOf<Pair<RuntimeState, Boolean>>()
        val recoveredStatusObserved = CompletableDeferred<Unit>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            observeTileStatus(
                refresh = {
                    refreshAttempts++
                    if (refreshAttempts == 1) throw IllegalStateException("temporary status query failure")
                    controller.refresh().also { status.value = it }
                },
                status = status,
                retryDelay = {
                    retryStarted.complete(Unit)
                    continueRetry.await()
                },
                onRefreshFailure = {},
                onRender = { state, unavailable ->
                    rendered += state to unavailable
                    if (state == RuntimeState.RUNNING && !unavailable) recoveredStatusObserved.complete(Unit)
                },
            )
        }

        retryStarted.await()
        assertEquals(TileCommandResult.Done, controller.execute(TileAction.RECOVER_AND_TOGGLE))
        assertEquals(1, runtime.starts)
        status.value = runtime.status
        continueRetry.complete(Unit)
        recoveredStatusObserved.await()
        assertEquals(listOf(RuntimeState.ERROR to true, RuntimeState.RUNNING to false), rendered)
        assertEquals(2, refreshAttempts)
        observer.cancelAndJoin()
    }
}
