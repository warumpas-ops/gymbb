package com.gymbb.app;

import android.app.Activity;
import android.content.Context;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class SyncHelper {

    private static final String PREFS = "gymbb_sync_prefs";
    private static final String KEY_SERVER = "server_addr";

    public interface SyncCallback {
        void onSuccess(int sessions, int exercises);
        void onError(String message);
    }

    public static String getSavedServer(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SERVER, "192.168.1.100:8766");
    }

    public static void saveServer(Context ctx, String addr) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SERVER, addr.trim()).commit();
    }

    public static void syncToServer(final Activity activity, final String serverAddress, final SyncCallback cb) {
        saveServer(activity, serverAddress);
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    File dbFile = activity.getDatabasePath("gymbb.db");
                    if (!dbFile.exists() || dbFile.length() == 0) {
                        postErr(activity, cb, "No local database found yet.");
                        return;
                    }

                    byte[] bytes = new byte[(int) dbFile.length()];
                    FileInputStream fis = new FileInputStream(dbFile);
                    int offset = 0;
                    while (offset < bytes.length) {
                        int r = fis.read(bytes, offset, bytes.length - offset);
                        if (r < 0) break;
                        offset += r;
                    }
                    fis.close();

                    String endpoint = serverAddress.trim();
                    if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
                        endpoint = "http://" + endpoint;
                    }
                    if (!endpoint.endsWith("/api/sync")) {
                        if (endpoint.endsWith("/")) {
                            endpoint += "api/sync";
                        } else {
                            endpoint += "/api/sync";
                        }
                    }

                    URL url = new URL(endpoint);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/octet-stream");
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setConnectTimeout(8000);
                    conn.setReadTimeout(15000);
                    conn.setDoOutput(true);
                    conn.setDoInput(true);
                    conn.setFixedLengthStreamingMode(bytes.length);

                    OutputStream os = conn.getOutputStream();
                    os.write(bytes);
                    os.flush();
                    os.close();

                    int code = conn.getResponseCode();
                    if (code != 200 && code != 201) {
                        postErr(activity, cb, "Server returned HTTP " + code);
                        return;
                    }

                    BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                    br.close();

                    JSONObject json = new JSONObject(sb.toString());
                    if (!json.optBoolean("ok", false)) {
                        postErr(activity, cb, json.optString("error", "Sync rejected by server"));
                        return;
                    }

                    final int sessions = json.optInt("sessions", 0);
                    final int exercises = json.optInt("exercises", 0);
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (cb != null) cb.onSuccess(sessions, exercises);
                        }
                    });
                } catch (Exception e) {
                    postErr(activity, cb, e.getMessage() != null ? e.getMessage() : "Connection failed");
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }).start();
    }

    private static void postErr(Activity activity, final SyncCallback cb, final String msg) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onError(msg);
            }
        });
    }
}
