package com.kidguard.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.content.pm.ServiceInfo;
import androidx.core.app.NotificationCompat;
import com.kidguard.app.MainActivity;
import com.kidguard.app.R;

public class CameraForegroundService extends Service {

    public static final String ACTION_START = "com.kidguard.app.camera_service.START";
    public static final String ACTION_STOP = "com.kidguard.app.camera_service.STOP";
    public static final String ACTION_EVENT = "com.kidguard.app.camera_service.EVENT";
    public static final String EXTRA_STATUS = "status";

    private static final String TAG = "KidGuardCameraService";
    private static final String CHANNEL_ID = "camera_stream";
    private static final int NOTIFICATION_ID = 4103;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            sendStatus("stop_requested");
            stopForeground(true);
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            createNotificationChannel();
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                );
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            sendStatus("started");
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to start camera foreground service.", error);
            sendStatus("error");
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID,
            "Active camera stream",
            NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Shows while the camera and microphone stream is active.");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, CameraForegroundService.class);
        stopIntent.setAction(ACTION_STOP);
        int stopFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) stopFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPendingIntent =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? PendingIntent.getForegroundService(this, 0, stopIntent, stopFlags)
                : PendingIntent.getService(this, 0, stopIntent, stopFlags);

        Intent openIntent = new Intent(this, MainActivity.class);
        int openFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) openFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentPendingIntent = PendingIntent.getActivity(this, 1, openIntent, openFlags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Camera stream is active")
            .setContentText("KidGuard camera and microphone are in use.")
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop stream", stopPendingIntent)
            .build();
    }

    private void sendStatus(String status) {
        Intent event = new Intent(ACTION_EVENT);
        event.setPackage(getPackageName());
        event.putExtra(EXTRA_STATUS, status);
        sendBroadcast(event);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        sendStatus("task_removed");
        stopForeground(true);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
