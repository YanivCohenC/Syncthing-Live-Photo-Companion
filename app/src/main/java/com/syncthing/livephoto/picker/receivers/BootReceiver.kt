package com.syncthing.livephoto.picker.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.syncthing.livephoto.picker.services.LivePhotoSyncService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val serviceIntent = Intent(context, LivePhotoSyncService::class.java)
            context.startForegroundService(serviceIntent)
        }
    }
}