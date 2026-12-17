package com.framelite.recorder.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.framelite.recorder.R
import com.framelite.recorder.model.RecordingState
import com.framelite.recorder.ui.MainActivity

class FrameLiteTileService : TileService() {

    companion object {
        private const val TAG = "FrameLiteTileService"
        private const val REQUEST_CODE_QUICK_START = 2001

        fun requestTileUpdate(context: Context) {
            try {
                val appContext = context.applicationContext
                requestListeningState(
                    appContext,
                    ComponentName(appContext, FrameLiteTileService::class.java)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to request Quick Settings tile update", e)
            }
        }
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        when (ScreenRecordService.state.value) {
            is RecordingState.Countdown,
            is RecordingState.Recording,
            is RecordingState.Paused -> {
                try {
                    startService(
                        Intent(this, ScreenRecordService::class.java).apply {
                            action = ScreenRecordService.ACTION_STOP
                        }
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to send ACTION_STOP from Quick Settings tile", e)
                }
            }
            is RecordingState.Stopping -> Unit
            is RecordingState.Idle,
            is RecordingState.Error -> launchMainActivityQuickStart()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchMainActivityQuickStart() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ScreenRecordService.EXTRA_QUICK_START, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_QUICK_START,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        when (ScreenRecordService.state.value) {
            is RecordingState.Countdown,
            is RecordingState.Recording -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.app_name)
                tile.subtitle = "Recording"
            }
            is RecordingState.Paused -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.app_name)
                tile.subtitle = "Paused"
            }
            is RecordingState.Idle,
            is RecordingState.Stopping,
            is RecordingState.Error -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.app_name)
                tile.subtitle = "60 FPS Ready"
            }
        }
        tile.updateTile()
    }
}
