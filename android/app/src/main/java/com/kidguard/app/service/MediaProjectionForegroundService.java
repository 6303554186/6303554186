package com.kidguard.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;
import androidx.core.app.NotificationCompat;
import android.content.pm.ServiceInfo;
import com.kidguard.app.MainActivity;
import com.kidguard.app.R;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

public class MediaProjectionForegroundService extends Service {

    public static final String ACTION_START = "com.kidguard.app.screen_capture.START";
    public static final String ACTION_STOP = "com.kidguard.app.screen_capture.STOP";
    public static final String ACTION_EVENT = "com.kidguard.app.screen_capture.EVENT";
    public static final String ACTION_FRAME = "com.kidguard.app.screen_capture.FRAME";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_FRAME = "frame";
    public static final String EXTRA_TIMESTAMP = "timestamp";

    private static final String TAG = "KidGuardScreenCapture";
    private static final String CHANNEL_ID = "screen_capture";
    private static final int NOTIFICATION_ID = 4102;
    private static final long FRAME_INTERVAL_MS = 1000;
    private static final int MAX_FRAME_WIDTH = 480;

    private MediaProjection mediaProjection;
    private MediaProjection.Callback projectionCallback;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private volatile boolean stopping;
    private long lastFrameAt;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            if (mediaProjection != null) sendStatus("stopped", null);
            stopCapture(true);
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(intent.getAction())) return START_NOT_STICKY;
        if (mediaProjection != null) return START_NOT_STICKY;

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData = getResultData(intent);
        if (resultData == null) {
            reportError("Screen sharing permission data was missing.");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            startForegroundCompat();
            MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mediaProjection = manager == null ? null : manager.getMediaProjection(resultCode, resultData);
            if (mediaProjection == null) {
                reportError("Android did not create a screen capture session.");
                stopCapture(false);
                return START_NOT_STICKY;
            }
            startCapture();
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to initialize screen sharing.", error);
            reportError("Unable to initialize screen sharing: " + error.getMessage());
            stopCapture(true);
        }
        return START_NOT_STICKY;
    }

    private Intent getResultData(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
        }
        return intent.getParcelableExtra(EXTRA_RESULT_DATA);
    }

    private void startForegroundCompat() {
        createNotificationChannel();
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void startCapture() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (windowManager == null) {
            reportError("Unable to read display dimensions.");
            stopCapture(true);
            return;
        }
        windowManager.getDefaultDisplay().getRealMetrics(metrics);

        int width = Math.max(1, metrics.widthPixels);
        int height = Math.max(1, metrics.heightPixels);
        int density = Math.max(1, metrics.densityDpi);

        captureThread = new HandlerThread("KidGuardScreenCapture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(this::onImageAvailable, captureHandler);

        projectionCallback =
            new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (!stopping) {
                        sendStatus("stopped", null);
                        stopCapture(false);
                    }
                }
            };
        mediaProjection.registerCallback(projectionCallback, captureHandler);
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "KidGuardScreenCapture",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.getSurface(),
            null,
            captureHandler
        );
        sendStatus("started", null);
    }

    private void onImageAvailable(ImageReader reader) {
        long now = System.currentTimeMillis();
        if (stopping || now - lastFrameAt < FRAME_INTERVAL_MS) {
            Image pending = reader.acquireLatestImage();
            if (pending != null) pending.close();
            return;
        }

        Image image = reader.acquireLatestImage();
        if (image == null) return;
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int width = image.getWidth();
            int height = image.getHeight();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int paddedWidth = rowStride / pixelStride;
            Bitmap padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(buffer);
            Bitmap frame =
                paddedWidth == width ? padded : Bitmap.createBitmap(padded, 0, 0, width, height);
            if (frame != padded) padded.recycle();

            int outputWidth = Math.min(width, MAX_FRAME_WIDTH);
            int outputHeight = Math.max(1, Math.round(height * (outputWidth / (float) width)));
            Bitmap scaled = Bitmap.createScaledBitmap(frame, outputWidth, outputHeight, true);
            if (scaled != frame) frame.recycle();

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 45, output);
            scaled.recycle();
            Intent frameIntent = new Intent(ACTION_FRAME);
            frameIntent.setPackage(getPackageName());
            frameIntent.putExtra(EXTRA_FRAME, Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
            frameIntent.putExtra(EXTRA_TIMESTAMP, now);
            sendBroadcast(frameIntent);
            lastFrameAt = now;
        } catch (RuntimeException error) {
            Log.e(TAG, "Failed to encode a screen frame.", error);
            reportError("Could not encode the captured screen frame.");
            stopCapture(true);
        } finally {
            image.close();
        }
    }

    private void stopCapture(boolean stopProjection) {
        if (stopping) return;
        stopping = true;
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (imageReader != null) {
            imageReader.setOnImageAvailableListener(null, null);
            imageReader.close();
            imageReader = null;
        }
        if (mediaProjection != null) {
            MediaProjection projection = mediaProjection;
            mediaProjection = null;
            if (projectionCallback != null) {
                projection.unregisterCallback(projectionCallback);
                projectionCallback = null;
            }
            if (stopProjection) projection.stop();
        }
        if (captureThread != null) {
            captureThread.quitSafely();
            captureThread = null;
            captureHandler = null;
        }
        stopForeground(true);
        stopSelf();
        stopping = false;
    }

    private void reportError(String message) {
        Log.e(TAG, message);
        sendStatus("error", message);
    }

    private void sendStatus(String status, String message) {
        Intent event = new Intent(ACTION_EVENT);
        event.setPackage(getPackageName());
        event.putExtra(EXTRA_STATUS, status);
        if (message != null) event.putExtra(EXTRA_MESSAGE, message);
        sendBroadcast(event);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID,
            "Screen sharing",
            NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Shows when KidGuard screen sharing is active.");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, MediaProjectionForegroundService.class);
        stopIntent.setAction(ACTION_STOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, pendingFlags);

        Intent openIntent = new Intent(this, MainActivity.class);
        int openFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) openFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentPendingIntent = PendingIntent.getActivity(this, 1, openIntent, openFlags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Screen sharing is active")
            .setContentText("KidGuard is sharing this screen. Tap Stop to end.")
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop sharing", stopPendingIntent)
            .build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (mediaProjection != null) sendStatus("stopped", null);
        stopCapture(true);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (mediaProjection != null || imageReader != null) {
            sendStatus("stopped", null);
            stopCapture(true);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
