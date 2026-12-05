package cc.ptoe.easytier.compose.transport.root

/** Connects to the daemon helper; only the transport's explicit start starts a tunnel. */
internal class RootBindingAccess<T : Any>(
    private val existing: () -> T?,
    private val isAlive: (T) -> Boolean,
    private val bindDaemon: suspend () -> T?,
) {
    suspend fun attachExisting(): T = connect()
        ?: error("Root helper could not be reached; runtime state is unknown")

    suspend fun connect(): T? = existing()?.takeIf(isAlive) ?: bindDaemon()
}
