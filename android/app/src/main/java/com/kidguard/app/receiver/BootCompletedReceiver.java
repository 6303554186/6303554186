package com.kidguard.app.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.kidguard.app.service.HeartbeatForegroundService;

public class BootCompletedReceiver extends BroadcastReceiver {
    private static final String TAG = "BootCompletedReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        Intent serviceIntent = new Intent(context, HeartbeatForegroundService.class)
                .setAction(HeartbeatForegroundService.ACTION_START);
        try {
            ContextCompat.startForegroundService(context, serviceIntent);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to start the heartbeat service after boot.", error);
        }
    }
}
