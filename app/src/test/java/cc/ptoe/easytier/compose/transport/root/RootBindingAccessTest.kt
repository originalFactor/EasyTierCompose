package cc.ptoe.easytier.compose.transport.root

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RootBindingAccessTest {
    private data class Binder(val alive: Boolean)

    @Test fun `cold observation binds daemon instead of assuming it is unreachable`() = runBlocking {
        var binds = 0
        val binder = Binder(true)
        val access = RootBindingAccess<Binder>({ null }, { it.alive }, { binds++; binder })
        assertSame(binder, access.attachExisting())
        assertEquals(1, binds)
    }

    @Test fun `dead cached binder reconnects to the daemon during observation`() = runBlocking {
        var binds = 0
        val replacement = Binder(true)
        val access = RootBindingAccess({ Binder(false) }, { it.alive }, { binds++; replacement })
        assertSame(replacement, access.attachExisting())
        assertEquals(1, binds)
    }

    @Test fun `live binder remains usable for passive daemon status queries`() = runBlocking {
        val binder = Binder(true)
        val access = RootBindingAccess({ binder }, { it.alive }, { error("unexpected root bootstrap") })
        assertSame(binder, access.attachExisting())
    }

    @Test fun `explicit connection reuses an already live binder`() = runBlocking {
        var current: Binder? = null
        var starts = 0
        val binder = Binder(true)
        val access = RootBindingAccess({ current }, { it.alive }, { starts++; binder })
        assertSame(binder, access.connect())
        current = binder
        assertSame(binder, access.connect())
        assertEquals(1, starts)
    }

    @Test fun `failed daemon binding propagates unknown rather than a fabricated stopped state`() = runBlocking {
        val denied = SecurityException("root denied")
        val access = RootBindingAccess<Binder>({ null }, { it.alive }, { throw denied })
        assertSame(denied, runCatching { access.attachExisting() }.exceptionOrNull())
        val timedOut = RootBindingAccess<Binder>({ null }, { it.alive }, { null })
        assertTrue(runCatching { timedOut.attachExisting() }.exceptionOrNull() is IllegalStateException)
    }
}
