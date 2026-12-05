package cc.ptoe.easytier.compose.transport.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionRequestSessionTest {
    @Test
    fun `recreated activity resolves retained request without replay for grant and denial`() = runBlocking {
        for (granted in listOf(true, false)) {
            val session = PermissionRequestSession<String>()
            val oldLaunches = mutableListOf<String>()
            val newLaunches = mutableListOf<String>()
            val command = Mutex()
            var completedCommands = 0
            session.bind { oldLaunches += it }
            val retained = async(start = CoroutineStart.UNDISPATCHED) {
                command.withLock {
                    session.request("first").also { completedCommands++ }
                }
            }
            session.unbind() // Permission UI stops the Activity; this must not cancel consent.
            assertFalse(retained.isCompleted)
            session.bind { newLaunches += it }
            session.resolve(granted)
            assertEquals(granted, withTimeout(1_000) { retained.await() })
            assertEquals(1, completedCommands)
            assertFalse(command.isLocked)
            assertEquals(listOf("first"), oldLaunches)
            assertTrue(newLaunches.isEmpty())

            val next = async(start = CoroutineStart.UNDISPATCHED) { session.request("next") }
            assertEquals(listOf("next"), newLaunches)
            session.resolve(true)
            assertTrue(withTimeout(1_000) { next.await() })
            session.unbind()
            assertFalse(session.request("background"))
            assertEquals(listOf("first"), oldLaunches)
            assertEquals(listOf("next"), newLaunches)
        }
    }

    @Test
    fun `cancelled waiter releases command lock and late result cannot authorize another request`() = runBlocking {
        val session = PermissionRequestSession<String>()
        val launches = mutableListOf<String>()
        val command = Mutex()
        session.bind { launches += it }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            command.withLock { session.request("cancelled") }
        }
        cancelled.cancelAndJoin()
        assertFalse(command.isLocked)
        // The system dialog still exists. Drain its callback before accepting another request.
        assertFalse(session.request("too early"))
        session.unbind()
        session.bind { launches += it }
        session.resolve(true)
        val next = async(start = CoroutineStart.UNDISPATCHED) { command.withLock { session.request("next") } }
        assertFalse(next.isCompleted)
        session.resolve(false)
        assertFalse(withTimeout(1_000) { next.await() })
        assertFalse(command.isLocked)
        assertEquals(listOf("cancelled", "next"), launches)
    }

    @Test
    fun `launch failure clears pending state so current launcher can retry`() = runBlocking {
        val session = PermissionRequestSession<String>()
        val command = Mutex()
        val failure = IllegalStateException("launcher unavailable")
        session.bind { throw failure }
        try {
            command.withLock { session.request("failure") }
            throw AssertionError("launch must fail")
        } catch (error: IllegalStateException) {
            assertTrue(error === failure)
        }
        assertFalse(command.isLocked)
        session.bind { session.resolve(true) }
        assertTrue(session.request("retry"))
    }

    @Test
    fun `cancellation during launch clears pending state and releases command lock`() = runBlocking {
        val session = PermissionRequestSession<String>()
        val command = Mutex()
        session.bind { throw CancellationException("launch cancelled") }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            command.withLock { session.request("cancelled launch") }
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertFalse(command.isLocked)
        session.bind { session.resolve(true) }
        assertTrue(command.withLock { session.request("retry") })
    }

    @Test
    fun `clearing owner cancels waiting consent and removes activity launcher`() = runBlocking {
        val session = PermissionRequestSession<String>()
        var launches = 0
        session.bind { launches++ }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { session.request("consent") }
        session.close()
        withTimeout(1_000) { waiting.join() }
        assertTrue(waiting.isCancelled)
        session.resolve(true)
        assertFalse(session.request("destroyed"))
        assertEquals(1, launches)
    }

    @Test
    fun `already cancelled command cannot launch consent`() = runBlocking {
        val session = PermissionRequestSession<String>()
        var launches = 0
        session.bind { launches++ }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            session.request("destroyed owner")
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(0, launches)
        session.bind { session.resolve(true) }
        assertTrue(session.request("current owner"))
    }
}
