package cc.ptoe.easytier.compose.tile

import android.content.Context
import android.net.VpnService
import cc.ptoe.easytier.compose.core.EasyTierRuntimeCoordinator
import cc.ptoe.easytier.compose.core.restoreConfiguredRoot
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.GlobalSettingsRepository
import cc.ptoe.easytier.compose.data.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first

/** Process-owned commands continue when System UI unbinds/destroys its TileService. */
internal class EasyTierTileRuntime private constructor(context: Context) {
    private val coordinator = EasyTierRuntimeCoordinator.getInstance(context)
    private val profiles = ProfileRepository(context)
    private val settings = GlobalSettingsRepository(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val status = coordinator.status
    val commands = TileCommandController(object : TileRuntime {
        override val status get() = coordinator.status.value

        override suspend fun restore() {
            val saved = profiles.profiles.first()
            coordinator.attachRunningInstance(settings.settings.first()) { id -> saved.firstOrNull { it.id == id } }
            // Binding may bootstrap libsu's helper, never the tunnel. Avoid it when
            // no saved Root configuration could own a surviving runtime.
            restoreConfiguredRoot(saved) {
                coordinator.attachOrphanRoot { id -> saved.firstOrNull { it.id == id } }
            }
        }

        override suspend fun selection(): Pair<EasyTierProfile, GlobalSettings>? {
            val profile = TilePolicy.selectedProfile(profiles.profiles.first(), profiles.selectedProfileId.first()) ?: return null
            return profile to settings.settings.first()
        }

        override suspend fun needsVpnConsent(profile: EasyTierProfile) = VpnService.prepare(context) != null

        override suspend fun start(profile: EasyTierProfile, settings: GlobalSettings) {
            coordinator.startFromTile(profile, settings)
        }

        override suspend fun stop() { coordinator.stop() }
    })

    fun execute(command: TileAction) = scope.async { commands.execute(command) }

    companion object {
        @Volatile private var instance: EasyTierTileRuntime? = null

        @Synchronized
        fun getInstance(context: Context): EasyTierTileRuntime = instance
            ?: EasyTierTileRuntime(context.applicationContext).also { instance = it }
    }
}
