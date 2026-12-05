package cc.ptoe.easytier.compose.transport.root

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows

class RootAttachSessionTest {
    private enum class DaemonState { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

    private class FakeDaemon(var status: DaemonState) {
        var startCalls = 0
        var callback: ((DaemonState) -> Unit)? = null
        var unregisterCalls = 0

        fun start() {
            startCalls++
        }
    }

    private fun session(published: MutableList<DaemonState> = mutableListOf()) =
        RootAttachSession<DaemonState>(
            isAttachable = { it == DaemonState.STARTING || it == DaemonState.RUNNING || it == DaemonState.STOPPING },
            onStatus = published::add,
        )

    private fun attach(session: RootAttachSession<DaemonState>, daemon: FakeDaemon, unbound: () -> Unit = {}): DaemonState? =
        runBlocking {
            session.attach(
                readStatus = { daemon.status },
                registerCallback = { daemon.callback = it },
                unregisterCallback = {
                    daemon.unregisterCalls++
                    daemon.callback = null
                },
                unbind = unbound,
            )
        }

    @Test
    fun coldAttachAdoptsExistingRunningDaemonWithoutStartingIt() {
        val daemon = FakeDaemon(DaemonState.RUNNING)
        val lifecycle = session()
        var unbinds = 0

        val current = attach(lifecycle, daemon) { unbinds++ }

        assertEquals(DaemonState.RUNNING, current)
        assertEquals(0, daemon.startCalls)
        assertEquals(0, unbinds)
        assertEquals(DaemonState.RUNNING, lifecycle.adopt(DaemonState.RUNNING))
    }

    @Test
    fun stoppedAndErrorDaemonsAreNotAdoptedAndBindingIsReleased() {
        listOf(DaemonState.STOPPED, DaemonState.ERROR).forEach { state ->
            val daemon = FakeDaemon(state)
            val lifecycle = session()
            var unbinds = 0

            assertNull(attach(lifecycle, daemon) { unbinds++ })
            assertEquals(1, unbinds)
            assertEquals(1, daemon.unregisterCalls)
            assertEquals(0, daemon.startCalls)
        }
    }

    @Test
    fun stoppingDaemonRemainsAttachable() {
        val daemon = FakeDaemon(DaemonState.STOPPING)
        val lifecycle = session()

        assertEquals(DaemonState.STOPPING, attach(lifecycle, daemon))
        assertEquals(DaemonState.STOPPING, lifecycle.adopt(DaemonState.STOPPING))
    }

    @Test
    fun statusReadFailureUnregistersCallbackAndUnbindsBeforePropagating() {
        val daemon = FakeDaemon(DaemonState.RUNNING)
        val lifecycle = session()
        var unbinds = 0
        val failure = IllegalStateException("daemon disappeared")

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                lifecycle.attach(
                    readStatus = { throw failure },
                    registerCallback = { daemon.callback = it },
                    unregisterCallback = {
                        daemon.unregisterCalls++
                        daemon.callback = null
                    },
                    unbind = { unbinds++ },
                )
            }
        }

        assertSame(failure, thrown)
        assertEquals(1, daemon.unregisterCalls)
        assertNull(daemon.callback)
        assertEquals(1, unbinds)
    }
    @Test
    fun callbackRegistrationFailureUnregistersAndUnbindsBeforePropagating() {
        val lifecycle = session()
        var unregisters = 0
        var unbinds = 0
        val failure = IllegalStateException("binder died during callback registration")

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                lifecycle.attach(
                    readStatus = { DaemonState.RUNNING },
                    registerCallback = { throw failure },
                    unregisterCallback = { unregisters++ },
                    unbind = { unbinds++ },
                )
            }
        }

        assertSame(failure, thrown)
        assertEquals(1, unregisters)
        assertEquals(1, unbinds)
    }

    @Test
    fun cancelledAttachStillCompletesClientUnbind() = runBlocking {
        val lifecycle = session()
        var unbinds = 0
        val attaching = launch {
            val job = currentCoroutineContext()[Job]!!
            try {
                lifecycle.attach(
                    readStatus = { job.cancel(); throw CancellationException("attach cancelled") },
                    registerCallback = {},
                    unregisterCallback = {},
                    unbind = { withContext(Dispatchers.Default) { unbinds++ } },
                )
            } catch (_: CancellationException) {
            }
        }

        attaching.join()

        assertEquals(1, unbinds)
    }

    @Test
    fun cancelledBindingWaitRunsOnlyTheClientCleanup() = runBlocking {
        var unbinds = 0
        val waitingForCancellation = CompletableDeferred<Unit>()
        val waiting = launch {
            try {
                withRootBindingCancellationCleanup(
                    cleanup = { withContext(Dispatchers.Default) { unbinds++ } },
                    block = { waitingForCancellation.complete(Unit); awaitCancellation() },
                )
            } catch (_: CancellationException) {
            }
        }
        waitingForCancellation.await()

        waiting.cancelAndJoin()

        assertEquals(1, unbinds)
    }


    @Test
    fun callbackNewerThanStatusReadWinsWhenAdopted() {
        val daemon = FakeDaemon(DaemonState.RUNNING)
        val published = mutableListOf<DaemonState>()
        val lifecycle = session(published)
        val read = attach(lifecycle, daemon)
        daemon.callback!!.invoke(DaemonState.ERROR)

        assertEquals(DaemonState.ERROR, lifecycle.adopt(read!!))
        assertEquals(listOf(DaemonState.ERROR), published)
    }

    @Test
    fun disconnectRejectsOldCallbackAndRebindAcceptsNewCallback() {
        val oldDaemon = FakeDaemon(DaemonState.RUNNING)
        val published = mutableListOf<DaemonState>()
        val lifecycle = session(published)
        var unbinds = 0
        attach(lifecycle, oldDaemon) { unbinds++ }
        val staleCallback = oldDaemon.callback!!

        lifecycle.disconnect()
        assertEquals(1, oldDaemon.unregisterCalls)
        assertNull(oldDaemon.callback)
        assertEquals(0, unbinds)

        val newDaemon = FakeDaemon(DaemonState.STARTING)
        assertEquals(DaemonState.STARTING, attach(lifecycle, newDaemon))
        staleCallback(DaemonState.ERROR)
        assertEquals(DaemonState.STARTING, lifecycle.adopt(DaemonState.STARTING))
        assertEquals(listOf(DaemonState.STARTING), published)
        assertFalse(newDaemon.unregisterCalls > 0)
        assertTrue(oldDaemon.unregisterCalls > 0)
    }

    @Test
    fun callbackDuringReadSupersedesTheOlderReadSnapshot() {
        val daemon = FakeDaemon(DaemonState.RUNNING)
        val lifecycle = session()
        val result = runBlocking {
            lifecycle.attach(
                readStatus = {
                    daemon.callback!!.invoke(DaemonState.STARTING)
                    DaemonState.RUNNING
                },
                registerCallback = { daemon.callback = it },
                unregisterCallback = { daemon.callback = null },
                unbind = {},
            )
        }

        assertEquals(DaemonState.STARTING, result)
    }
}
