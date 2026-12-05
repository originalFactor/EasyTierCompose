package cc.ptoe.easytier.compose.transport.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import cc.ptoe.easytier.compose.R
import androidx.core.content.ContextCompat
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.transport.RuntimeTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class VpnTunTransport(
    private val context: Context,
    permissionRequester: VpnPermissionRequester,
) : RuntimeTransport {
    // @Volatile: the requester is swapped at runtime when the app moves from a
    // background (boot, no-op) to a foreground (MainActivity, consent dialog)
    // context, so a late start() from the boot receiver must see the latest one.
    @Volatile private var permissionRequester: VpnPermissionRequester = permissionRequester
    private val lifecycle = EasyTierVpnService.lifecycle
    override val status: StateFlow<RuntimeStatus> = lifecycle.status

    /** Replaces the permission requester (e.g. swap boot no-op for the activity one). */
    fun updatePermissionRequester(requester: VpnPermissionRequester) {
        permissionRequester = requester
    }

    override suspend fun start(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings): RuntimeStatus =
        start(profile, toml, globalSettings, allowConsent = true)

    /** Background commands must not borrow a requester retained by a foreground Activity. */
    suspend fun start(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings, allowConsent: Boolean): RuntimeStatus {
        val session = lifecycle.begin(profile.id, profile.tunMode)
        val ipv4Cidr = profile.virtualIpv4?.takeIf { !profile.usesDhcpIpv4 }
        val prepared = VpnService.prepare(context)
        if (prepared != null) {
            // Synchronously request VPN permission. In the foreground this launches
            // the system consent dialog via the injected requester; from a background
            // context (e.g. boot) the no-op requester returns false and we surface
            // an ERROR — the user must open the app once to grant permission.
            val granted = allowConsent && withContext(Dispatchers.Main.immediate) {
                permissionRequester.request(prepared)
            }
            if (!granted) {
                return lifecycle.failSession(session, context.getString(R.string.error_vpn_permission_denied))
            }
        }
        if (ipv4Cidr == null) return status.value
        return establish(profile, ipv4Cidr, emptyList(), session)
    }

    /** Adopts only service-confirmed state; a native IPv4 does not prove TUN readiness. */
    fun adopt(profile: EasyTierProfile): RuntimeStatus =
        status.value.takeIf { it.profileId == profile.id } ?: RuntimeStatus.Stopped

    fun establishWhenResolved(profile: EasyTierProfile, ipv4Cidr: String, routes: List<String>): RuntimeStatus =
        establish(profile, ipv4Cidr, routes)

    private fun establish(
        profile: EasyTierProfile,
        ipv4Cidr: String,
        routes: List<String>,
        session: Long? = null,
    ): RuntimeStatus = lifecycle.establish(profile.id, ipv4Cidr, routes, session) { request ->
        ContextCompat.startForegroundService(
            context,
            EasyTierVpnService.intent(context, profile.id, ipv4Cidr, routes, profile.enableMagicDns, profile.mtu, request),
        )
    }

    override suspend fun stop() {
        // Invalidate queued starts under the same lock used to dispatch service intents.
        lifecycle.stop { context.stopService(Intent(context, EasyTierVpnService::class.java)) }
    }
}
