package cc.ptoe.easytier.compose.tile

import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.TunMode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface TileRuntime {
    val status: RuntimeStatus
    suspend fun restore()
    suspend fun selection(): Pair<EasyTierProfile, GlobalSettings>?
    suspend fun needsVpnConsent(profile: EasyTierProfile): Boolean
    suspend fun start(profile: EasyTierProfile, settings: GlobalSettings)
    suspend fun stop()
}

internal sealed interface TileCommandResult {
    data object Done : TileCommandResult
    data object MissingProfile : TileCommandResult
    data class ConsentRequired(val command: TileAction) : TileCommandResult
}

/** Shared by TileService instances; it never owns an Activity or a TileService. */
internal class TileCommandController(private val runtime: TileRuntime) {
    private val commandMutex = Mutex()
    private val toggleMutex = Mutex()
    suspend fun refresh(): RuntimeStatus = commandMutex.withLock {
        runtime.restore()
        runtime.status
    }

    suspend fun execute(command: TileAction): TileCommandResult {
        if (command != TileAction.RECOVER_AND_TOGGLE) return executeSerialized(command)
        // Admit once before waiting for recovery; refresh must not consume this guard.
        if (!toggleMutex.tryLock()) return TileCommandResult.Done
        try {
            return executeSerialized(command)
        } finally {
            toggleMutex.unlock()
        }
    }

    private suspend fun executeSerialized(command: TileAction): TileCommandResult = commandMutex.withLock {
        runtime.restore()
        if (!TilePolicy.accept(command, runtime.status.state)) return@withLock TileCommandResult.Done
        val action = if (command == TileAction.RECOVER_AND_TOGGLE) TilePolicy.action(runtime.status.state) else command
        if (action == TileAction.DISCONNECT) {
            runtime.stop()
            return@withLock TileCommandResult.Done
        }
        val (profile, settings) = runtime.selection() ?: return@withLock TileCommandResult.MissingProfile
        if (profile.tunMode == TunMode.VPN_SERVICE && runtime.needsVpnConsent(profile)) {
            return@withLock TileCommandResult.ConsentRequired(TileAction.CONNECT)
        }
        runtime.start(profile, settings)
        if (profile.tunMode == TunMode.VPN_SERVICE && runtime.status.state == RuntimeState.ERROR && runtime.needsVpnConsent(profile)) {
            return@withLock TileCommandResult.ConsentRequired(TileAction.CONNECT)
        }
        TileCommandResult.Done
    }
}
