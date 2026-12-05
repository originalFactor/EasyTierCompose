package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.core.restoreRuntimeSafely
import cc.ptoe.easytier.compose.data.RuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeRestorationTest {
    @Test fun `failed restore reports denial or timeout without escaping activity initialization`() = runBlocking {
        for (failure in listOf(SecurityException("root denied"), IllegalStateException("helper timed out"))) {
            var reported: Exception? = null
            restoreRuntimeSafely(onFailure = { reported = it }) { throw failure }
            assertSame(failure, reported)
        }
    }

    @Test fun `restoration cancellation propagates unchanged and is not reported as failure`() = runBlocking {
        val cancellation = CancellationException("activity cleared")
        var reports = 0
        val thrown = runCatching {
            restoreRuntimeSafely(onFailure = { reports++ }) { throw cancellation }
        }.exceptionOrNull()
        assertSame(cancellation, thrown)
        assertEquals(0, reports)
    }

    @Test fun `successful restoration publishes its real result`() = runBlocking {
        var state = RuntimeState.STOPPED
        restoreRuntimeSafely(onFailure = { throw AssertionError(it) }) { state = RuntimeState.RUNNING }
        assertEquals(RuntimeState.RUNNING, state)
    }
}
