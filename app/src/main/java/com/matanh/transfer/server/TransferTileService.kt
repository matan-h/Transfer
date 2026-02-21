package com.matanh.transfer.server

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.matanh.transfer.MainActivity
import com.matanh.transfer.util.Constants

@RequiresApi(Build.VERSION_CODES.N)
class TransferTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val isRunning = FileServerService.isServerRunning

        val intent = Intent(this, FileServerService::class.java).apply {
            action = if (isRunning) Constants.ACTION_STOP_SERVICE else Constants.ACTION_START_SERVICE
        }

        if (isRunning) {
            startService(intent)
        } else {
            val prefs = getSharedPreferences(Constants.SHARED_PREFS_NAME, MODE_PRIVATE)
            val folderUriString = prefs.getString(Constants.EXTRA_FOLDER_URI, null)
            
            if (folderUriString != null) {
                intent.putExtra(Constants.EXTRA_FOLDER_URI, folderUriString)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            } else {
                // If no folder selected yet, open the app
                val openIntent = Intent(this, MainActivity::class.java)
                openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivityAndCollapse(openIntent)
                return
            }
        }
        
        // Optimistic update
        updateTileState(!isRunning)
    }

    private fun updateTileState(optimisticRunning: Boolean? = null) {
        val running = optimisticRunning ?: FileServerService.isServerRunning
        val tile = qsTile ?: return

        if (running) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "Transfer On"
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "Transfer Off"
        }
        tile.updateTile()
    }
}
