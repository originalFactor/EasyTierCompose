package cc.ptoe.easytier.compose

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import cc.ptoe.easytier.compose.tile.EasyTierTileService
import cc.ptoe.easytier.compose.tile.TileAction
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import cc.ptoe.easytier.compose.core.EasyTierRuntimeCoordinator
import cc.ptoe.easytier.compose.data.GlobalSettingsRepository
import cc.ptoe.easytier.compose.data.ProfileRepository
import cc.ptoe.easytier.compose.transport.vpn.VpnPermissionViewModel
import cc.ptoe.easytier.compose.ui.EasyTierApp
import cc.ptoe.easytier.compose.ui.EasyTierViewModel
import cc.ptoe.easytier.compose.ui.theme.EasyTierTheme

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: EasyTierViewModel

    private lateinit var permissionModel: VpnPermissionViewModel

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        permissionModel.requests.resolve(result.resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        permissionModel = ViewModelProvider(this)[VpnPermissionViewModel::class.java]
        // Factory.create is skipped for a retained ViewModel; rebind on every creation.
        val coordinator = EasyTierRuntimeCoordinator.getInstance(applicationContext, permissionModel.requester)
        viewModel = ViewModelProvider(this, Factory(applicationContext, coordinator))[EasyTierViewModel::class.java]
        setContent {
            EasyTierTheme {
                EasyTierApp(viewModel = viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        permissionModel.requests.bind { vpnPermission.launch(it) }
        handleTileIntent(intent)
    }

    override fun onStop() {
        // Consent itself stops this Activity. Keep the waiter, release only the launcher.
        permissionModel.requests.unbind()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            handleTileIntent(intent)
        }
    }

    private fun handleTileIntent(intent: Intent) {
        // Only the non-exported alias may issue connection commands. The launcher
        // activity remains exported without exposing a cross-app start/stop API.
        if (intent.component?.className != "$packageName.TileActionActivity") return
        val command = when (intent.action) {
            EasyTierTileService.ACTION_CONNECT -> TileAction.CONNECT
            EasyTierTileService.ACTION_DISCONNECT -> TileAction.DISCONNECT
            EasyTierTileService.ACTION_RECOVER -> TileAction.RECOVER_AND_TOGGLE
            else -> return
        }
        // Consume before suspending: rotation must not replay a user command.
        intent.action = null
        val appContext = applicationContext
        viewModel.launchTileAction(command) {
            Toast.makeText(appContext, R.string.tile_no_profile, Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        // Deliberately does not auto-connect: consent/root flow must be explicit.
    }

    private class Factory(
        private val context: Context,
        private val coordinator: EasyTierRuntimeCoordinator,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = EasyTierViewModel(
            ProfileRepository(context),
            coordinator,
            GlobalSettingsRepository(context),
        ) as T
    }
}
