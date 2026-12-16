package com.shike.rec

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class RecordingTileService : TileService() {

    companion object {
        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, RecordingTileService::class.java)
                )
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTileUi(RecordingStateHolder.isRecordingNow())
    }

    override fun onClick() {
        super.onClick()
        if (RecordingStateHolder.isRecordingNow()) {
            AudioRecorderService.stopRecording(this)
            syncTileUi(false)
            return
        }

        val intent = Intent(this, ToggleRecordingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                301,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivityLegacy(intent)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun syncTileUi(recording: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (recording) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (recording) "停止记录" else getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (recording) "点击保存" else "点击开始"
        }
        tile.updateTile()
    }
}
