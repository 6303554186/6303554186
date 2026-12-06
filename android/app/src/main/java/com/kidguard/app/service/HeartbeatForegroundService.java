package com.kidguard.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public class HeartbeatForegroundService extends Service {
    public static final String ACTION_START = "com.kidguard.app.heartbeat.START";
    public static final String ACTION_STOP = "com.kidguard.app.heartbeat.STOP";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_REFRESH_TOKEN = "refreshToken";
    public static final String EXTRA_API_KEY = "apiKey";

    private static final String TAG = "KidGuardHeartbeat";
    private static final String CHANNEL_ID = "hb";
    private static final int NOTIFICATION_ID = 1042;
    private static final long INTERVAL_MS = 20_000L;
    private static final long TOKEN_LIFETIME_MS = 50 * 60_000L;
    private static final String DB_URL =
            "https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService io;
    private volatile boolean running;
    private volatile String cachedToken = "";
    private volatile long tokenExpiresAt;

    private final Runnable heartbeatLoop = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            String code = getCode(HeartbeatForegroundService.this);
            if (!isValidCode(code)) {
                stopServiceCleanly();
                return;
            }
            sendHeartbeatAsync(code);
            handler.postDelayed(this, INTERVAL_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        io = Executors.newSingleThreadExecutor();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopServiceCleanly();
            return START_NOT_STICKY;
        }

        startForegroundSafe(notification());
        if (intent != null) {
            String code = intent.getStringExtra(EXTRA_CODE);
            String token = intent.getStringExtra(EXTRA_TOKEN);
            String refreshToken = intent.getStringExtra(EXTRA_REFRESH_TOKEN);
            String apiKey = intent.getStringExtra(EXTRA_API_KEY);

            if (code != null && !code.trim().isEmpty()) {
                saveCode(this, code.trim().toUpperCase());
            }
            if (token != null && !token.trim().isEmpty()) {
                cachedToken = token.trim();
                tokenExpiresAt = System.currentTimeMillis() + TOKEN_LIFETIME_MS;
                saveToken(this, cachedToken);
            }
            if (refreshToken != null && !refreshToken.trim().isEmpty()) {
                saveRefreshToken(this, refreshToken.trim());
            }
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                saveApiKey(this, apiKey.trim());
            }
        }

        if (!isValidCode(getCode(this))) {
            stopServiceCleanly();
            return START_NOT_STICKY;
        }
        if (io == null || io.isShutdown()) {
            io = Executors.newSingleThreadExecutor();
        }
        running = true;
        handler.removeCallbacks(heartbeatLoop);
        handler.post(heartbeatLoop);
        return START_STICKY;
    }

    private void startForegroundSafe(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void stopServiceCleanly() {
        running = false;
        handler.removeCallbacks(heartbeatLoop);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private String resolveToken(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && !cachedToken.isEmpty() && now < tokenExpiresAt) {
            return cachedToken;
        }

        String stored = getToken(this);
        if (!forceRefresh && !stored.isEmpty() && now < tokenExpiresAt) {
            cachedToken = stored;
            return stored;
        }

        String refreshToken = getRefreshToken(this);
        String apiKey = getApiKey(this);
        if (!refreshToken.isEmpty() && !apiKey.isEmpty()) {
            try {
                JSONObject refreshed = refreshIdToken(apiKey, refreshToken);
                String freshToken = refreshed.optString("id_token", "");
                if (!freshToken.isEmpty()) {
                    cachedToken = freshToken;
                    tokenExpiresAt = System.currentTimeMillis() + TOKEN_LIFETIME_MS;
                    saveToken(this, freshToken);
                    String rotatedRefreshToken = refreshed.optString("refresh_token", "");
                    if (!rotatedRefreshToken.isEmpty()) {
                        saveRefreshToken(this, rotatedRefreshToken);
                    }
                    return freshToken;
                }
                Log.w(TAG, "Firebase token refresh returned no ID token.");
            } catch (IOException | JSONException error) {
                Log.w(TAG, "Unable to refresh the Firebase ID token.", error);
            }
        }

        if (!stored.isEmpty()) {
            cachedToken = stored;
            return stored;
        }
        return "";
    }

    private JSONObject refreshIdToken(String apiKey, String refreshToken)
            throws IOException, JSONException {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(
                    "https://securetoken.googleapis.com/v1/token?key=" +
                            URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name())
            );
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setDoOutput(true);
            connection.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-urlencoded"
            );

            String formBody = "grant_type=refresh_token&refresh_token=" +
                    URLEncoder.encode(refreshToken, StandardCharsets.UTF_8.name());
            try (OutputStream output = connection.getOutputStream()) {
                output.write(formBody.getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("Firebase token refresh failed with HTTP " + status + ".");
            }
            return new JSONObject(readAll(connection.getInputStream()));
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void sendHeartbeatAsync(String code) {
        if (io == null || io.isShutdown()) {
            io = Executors.newSingleThreadExecutor();
        }
        try {
            io.execute(() -> {
                int status = patchHeartbeat(code, resolveToken(false));
                if (status == 401 || status == 403) {
                    status = patchHeartbeat(code, resolveToken(true));
                }
                if (status < 200 || status >= 300) {
                    Log.w(TAG, "Heartbeat request failed with HTTP status " + status + ".");
                }
            });
        } catch (RejectedExecutionException error) {
            if (running) Log.w(TAG, "Heartbeat request could not be queued.", error);
        }
    }

    private int patchHeartbeat(String code, String token) {
        HttpURLConnection connection = null;
        try {
            String query = token.isEmpty()
                    ? ""
                    : "?auth=" + URLEncoder.encode(token, StandardCharsets.UTF_8.name());
            URL url = new URL(DB_URL + "/devices/" + code + ".json" + query);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setDoOutput(true);
            connection.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            long now = System.currentTimeMillis();
            String body = "{\"online\":true,\"isOnline\":true,\"lastHeartbeat\":" + now +
                    ",\"ts\":" + now +
                    ",\"presence\":{\"online\":true,\"heartbeatAt\":" + now + "}}";
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.getBytes(StandardCharsets.UTF_8));
            }
            return connection.getResponseCode();
        } catch (IOException error) {
            Log.w(TAG, "Unable to send the device heartbeat.", error);
            return -1;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String readAll(InputStream input) throws IOException {
        if (input == null) return "";
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                result.append(line);
            }
        }
        return result.toString();
    }

    private static SharedPreferences preferences(Context context) {
        Context storageContext = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                ? context.createDeviceProtectedStorageContext()
                : context;
        return storageContext.getSharedPreferences("hb", Context.MODE_PRIVATE);
    }

    public static void saveCode(Context context, String code) {
        if (context == null || code == null) return;
        preferences(context).edit().putString("c", code.trim().toUpperCase()).apply();
    }

    public static String getCode(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("c", "");
        return value != null ? value.trim().toUpperCase() : "";
    }

    public static void saveToken(Context context, String token) {
        if (context == null || token == null) return;
        preferences(context).edit().putString("t", token.trim()).apply();
    }

    public static String getToken(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("t", "");
        return value != null ? value.trim() : "";
    }

    public static void saveRefreshToken(Context context, String refreshToken) {
        if (context == null || refreshToken == null) return;
        preferences(context).edit().putString("rt", refreshToken.trim()).apply();
    }

    public static String getRefreshToken(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("rt", "");
        return value != null ? value.trim() : "";
    }

    public static void saveApiKey(Context context, String apiKey) {
        if (context == null || apiKey == null) return;
        preferences(context).edit().putString("ak", apiKey.trim()).apply();
    }

    public static String getApiKey(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("ak", "");
        return value != null ? value.trim() : "";
    }

    private static boolean isValidCode(String code) {
        return code != null && code.matches("[A-Z0-9-]{4,64}");
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "KidGuard Sync",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private Notification notification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("KidGuard Active")
                .setContentText("Online sync running")
                .setOngoing(true)
                .build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        String code = getCode(this);
        if (!isValidCode(code)) return;

        Intent serviceIntent = new Intent(getApplicationContext(), HeartbeatForegroundService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CODE, code)
                .putExtra(EXTRA_TOKEN, getToken(this))
                .putExtra(EXTRA_REFRESH_TOKEN, getRefreshToken(this))
                .putExtra(EXTRA_API_KEY, getApiKey(this));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                getApplicationContext().startForegroundService(serviceIntent);
            } else {
                getApplicationContext().startService(serviceIntent);
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to restart the heartbeat service after task removal.", error);
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(heartbeatLoop);
        if (io != null) {
            io.shutdownNow();
            io = null;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
