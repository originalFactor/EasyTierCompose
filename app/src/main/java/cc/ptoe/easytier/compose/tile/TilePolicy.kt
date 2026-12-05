package cc.ptoe.easytier.compose.tile

import cc.ptoe.easytier.compose.data.RuntimeState

internal enum class TileAction { CONNECT, DISCONNECT, RECOVER_AND_TOGGLE, NONE }

internal object TilePolicy {
    fun selectedProfile(profiles: List<cc.ptoe.easytier.compose.data.EasyTierProfile>, selectedId: String?) =
        profiles.firstOrNull { it.id == selectedId } ?: profiles.firstOrNull()
    fun isActive(state: RuntimeState) = state == RuntimeState.RUNNING

    fun action(state: RuntimeState): TileAction = when (state) {
        RuntimeState.RUNNING -> TileAction.DISCONNECT
        RuntimeState.STARTING, RuntimeState.STOPPING -> TileAction.NONE
        RuntimeState.STOPPED, RuntimeState.ERROR -> TileAction.CONNECT
    }
    /** Resolve the toggle only after the serialized runtime recovery. */
    fun commandForClick() = TileAction.RECOVER_AND_TOGGLE

    // Commands describe the observed intent, not a toggle evaluated later.
    fun accept(command: TileAction, state: RuntimeState) =
        command != TileAction.NONE && (command == action(state) ||
            (command == TileAction.RECOVER_AND_TOGGLE && action(state) != TileAction.NONE))
}
