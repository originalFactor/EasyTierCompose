package cc.ptoe.easytier.compose.tile

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.data.RuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Passive tile: System UI binds while visible; no persisted copy of runtime state. */
class EasyTierTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime by lazy { EasyTierTileRuntime.getInstance(applicationContext) }
    private var listening: Job? = null
    private var ready = false
    private var executing = false

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        ready = false
        executing = false
        listening = scope.launch {
            try {
                observeTileStatus(
                    refresh = { runtime.commands.refresh() },
                    status = runtime.status,
                    retryDelay = { delay(STATUS_REFRESH_RETRY_DELAY_MILLIS) },
                    onRefreshFailure = { Log.w(TAG, "Tile status recovery failed", it) },
                    onRender = { state, unavailable ->
                        ready = !unavailable
                        render(state, unavailable)
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Tile status observation failed", error)
                ready = false
                render(RuntimeState.ERROR, unavailable = true)
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        ready = false
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (executing) return
        val command = TilePolicy.commandForClick()
        executing = true
        if (!ready) render(RuntimeState.ERROR, unavailable = true)
        val run = Runnable {
            val operation = runtime.execute(command)
            scope.launch {
                try {
                    val result = operation.await()
                    render(runtime.status.value.state)
                    when (result) {
                        is TileCommandResult.ConsentRequired -> openActivity(result.command)
                        TileCommandResult.MissingProfile -> Toast.makeText(applicationContext, R.string.tile_no_profile, Toast.LENGTH_LONG).show()
                        TileCommandResult.Done -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Tile command failed", error)
                    render(RuntimeState.ERROR, unavailable = true)
                } finally {
                    executing = false
                }
            }
        }
        if (isLocked) unlockAndRun(run) else run.run()
    }

    private fun openActivity(command: TileAction) {
        val intent = Intent().setClassName(this, "$packageName.TileActionActivity")
            .setAction(when (command) {
                TileAction.CONNECT -> ACTION_CONNECT
                TileAction.DISCONNECT -> ACTION_DISCONNECT
                else -> ACTION_RECOVER
            })
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else {
            // The PendingIntent overload does not exist before API 34.
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun render(runtime: RuntimeState, unavailable: Boolean = false) {
        val text = getString(when (runtime) {
            RuntimeState.STOPPED -> R.string.status_stopped
            RuntimeState.STARTING -> R.string.status_starting
            RuntimeState.RUNNING -> R.string.status_running
            RuntimeState.STOPPING -> R.string.status_stopping
            RuntimeState.ERROR -> R.string.status_error
        })
        qsTile?.apply {
            label = getString(R.string.app_name)
            state = when {
                unavailable -> Tile.STATE_UNAVAILABLE
                TilePolicy.isActive(runtime) -> Tile.STATE_ACTIVE
                TilePolicy.action(runtime) == TileAction.NONE -> Tile.STATE_UNAVAILABLE
                else -> Tile.STATE_INACTIVE
            }
            contentDescription = "${getString(R.string.app_name)}, $text"
            if (Build.VERSION.SDK_INT >= 29) subtitle = text
            if (Build.VERSION.SDK_INT >= 30) stateDescription = text
            updateTile()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "EasyTierTile"
        private const val STATUS_REFRESH_RETRY_DELAY_MILLIS = 1_000L
        internal const val ACTION_CONNECT = "cc.ptoe.easytier.compose.tile.CONNECT"
        internal const val ACTION_DISCONNECT = "cc.ptoe.easytier.compose.tile.DISCONNECT"
        internal const val ACTION_RECOVER = "cc.ptoe.easytier.compose.tile.RECOVER"
    }
}
