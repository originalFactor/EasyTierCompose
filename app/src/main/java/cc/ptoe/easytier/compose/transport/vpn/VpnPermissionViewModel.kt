package cc.ptoe.easytier.compose.transport.vpn

import android.content.Intent
import androidx.lifecycle.ViewModel

/** Retains consent across configuration changes without retaining the Activity. */
internal class VpnPermissionViewModel : ViewModel() {
    val requests = PermissionRequestSession<Intent>()
    val requester = VpnPermissionRequester { requests.request(it) }

    override fun onCleared() {
        requests.close()
    }
}
