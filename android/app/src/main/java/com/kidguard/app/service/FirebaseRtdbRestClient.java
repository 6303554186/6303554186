package com.kidguard.app.service;

import android.util.Log;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

final class FirebaseRtdbRestClient {
    private static final String TAG = "KidGuardNativeRTDB";
    private static final String TRUSTED_DATABASE_URL =
            "https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app";
    private final String apiKey;
    private final String databaseUrl;
    private final String expectedUid;
    private String refreshToken;
    private String idToken;
    private long idTokenExpiresAt;

    FirebaseRtdbRestClient(String apiKey, String databaseUrl, String refreshToken, String expectedUid) {
        this.apiKey = apiKey;
        String normalizedUrl = databaseUrl.replaceAll("/+$", "");
        if (!TRUSTED_DATABASE_URL.equals(normalizedUrl)) {
            throw new IllegalArgumentException("Native streaming is restricted to the configured Firebase database.");
        }
        this.databaseUrl = normalizedUrl;
        this.refreshToken = refreshToken;
        this.expectedUid = expectedUid;
    }

    synchronized void clearCredentials() {
        refreshToken = "";
        idToken = null;
        idTokenExpiresAt = 0;
    }

    synchronized JSONObject get(String path) throws IOException {
        String response = request("GET", path, null);
        if (response == null || "null".equals(response)) return null;
        try {
            return new JSONObject(response);
        } catch (Exception error) {
            throw new IOException("Realtime Database returned invalid JSON.", error);
        }
    }

    synchronized void patch(String path, JSONObject data) throws IOException {
        request("PATCH", path, data.toString());
    }

    synchronized void put(String path, JSONObject data) throws IOException {
        request("PUT", path, data.toString());
    }

    private String request(String method, String path, String body) throws IOException {
        String token = getIdToken();
        String cleanPath = path.replaceAll("^/+", "");
        URL url = new URL(databaseUrl + "/" + cleanPath + ".json?auth=" + encode(token));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("Accept", "application/json");
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(connection.getOutputStream(), StandardCharsets.UTF_8))) {
                writer.write(body);
            }
        }

        int status = connection.getResponseCode();
        InputStream input = status >= 200 && status < 300
                ? connection.getInputStream()
                : connection.getErrorStream();
        String response = readFully(input);
        connection.disconnect();
        if (status < 200 || status >= 300) {
            Log.e(TAG, "Realtime Database request failed with HTTP " + status + ".");
            throw new IOException("Realtime Database request failed with HTTP " + status + ".");
        }
        return response;
    }

    private String getIdToken() throws IOException {
        if (idToken != null && System.currentTimeMillis() < idTokenExpiresAt - 60_000) {
            return idToken;
        }

        URL url = new URL("https://securetoken.googleapis.com/v1/token?key=" + encode(apiKey));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        String body = "grant_type=refresh_token&refresh_token=" + encode(refreshToken);
        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(connection.getOutputStream(), StandardCharsets.UTF_8))) {
            writer.write(body);
        }

        int status = connection.getResponseCode();
        InputStream input = status >= 200 && status < 300
                ? connection.getInputStream()
                : connection.getErrorStream();
        String response = readFully(input);
        connection.disconnect();
        if (status < 200 || status >= 300) {
            Log.e(TAG, "Firebase token refresh failed with HTTP " + status + ".");
            throw new IOException("Firebase token refresh failed with HTTP " + status + ".");
        }

        try {
            JSONObject tokens = new JSONObject(response);
            if (!expectedUid.equals(tokens.getString("user_id"))) {
                throw new IOException("Firebase native stream user does not match the device owner.");
            }
            idToken = tokens.getString("id_token");
            refreshToken = tokens.getString("refresh_token");
            long expiresIn = Long.parseLong(tokens.getString("expires_in"));
            idTokenExpiresAt = System.currentTimeMillis() + expiresIn * 1000;
            return idToken;
        } catch (Exception error) {
            throw new IOException("Firebase token refresh returned an invalid response.", error);
        }
    }

    private static String readFully(InputStream input) throws IOException {
        if (input == null) return "";
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) result.append(line);
        }
        return result.toString();
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }
}
