package com.yicam.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sends the camera to a Cast device. Cast receivers can't play RTSP, so the PC app (YiCam on port 8770)
 * turns the camera stream into HLS at /cast/<key>/live.m3u8. The key is derived from the camera password,
 * which both the phone and the PC know.
 */
final class Caster {
    static final int PC_PORT = 8770;

    private Caster() {}

    /** PBKDF2-HMAC-SHA256(password, "yicam-cast", 20000), first 16 bytes as hex -- same as yicam.py cast_key(). */
    static String key(String password) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(password.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] salt = "yicam-cast".getBytes(StandardCharsets.UTF_8);
            mac.update(salt);
            mac.update(new byte[]{0, 0, 0, 1});
            byte[] u = mac.doFinal();
            byte[] t = u.clone();
            for (int i = 1; i < 20000; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < t.length; j++) t[j] ^= u[j];
            }
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 16; j++) sb.append(String.format("%02x", t[j] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean ping(String host, String key) {
        try {
            HttpURLConnection con = (HttpURLConnection) new URL(
                    "http://" + host + ":" + PC_PORT + "/cast/" + key + "/ping").openConnection();
            con.setConnectTimeout(1500);
            con.setReadTimeout(2500);
            try {
                if (con.getResponseCode() != 200) return false;
                try (InputStream in = con.getInputStream()) {
                    return "yicam".equals(new String(Cam.readAll(in), StandardCharsets.UTF_8).trim());
                }
            } finally {
                con.disconnect();
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** Finds the PC running YiCam: the last known address first, else a scan of the camera's /24. Blocking. */
    static String findPc(Context ctx, Cam cam, String key) {
        SharedPreferences p = ctx.getSharedPreferences("cast", Context.MODE_PRIVATE);
        String last = p.getString("pc", "");
        if (!last.isEmpty() && ping(last, key)) return last;
        int dot = cam.host.lastIndexOf('.');
        if (dot < 0) return null;
        String base = cam.host.substring(0, dot + 1);
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(48);
        java.util.List<java.util.concurrent.Future<String>> fs = new java.util.ArrayList<>();
        for (int i = 1; i < 255; i++) {
            final String ip = base + i;
            fs.add(ex.submit(() -> Cam.reachable(ip, PC_PORT, 700) ? ip : null));
        }
        String found = null;
        for (java.util.concurrent.Future<String> f : fs) {
            try {
                String ip = f.get();
                if (ip != null && found == null && ping(ip, key)) found = ip;
            } catch (Exception ignored) {
            }
        }
        ex.shutdownNow();
        if (found != null) p.edit().putString("pc", found).apply();
        return found;
    }

    static String url(String pc, String key) {
        return "http://" + pc + ":" + PC_PORT + "/cast/" + key + "/live.m3u8";
    }

    /** Main thread: start the live stream on the connected Cast device. */
    static void load(CastSession s, String url) {
        RemoteMediaClient rmc = s.getRemoteMediaClient();
        if (rmc == null) return;
        MediaMetadata md = new MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE);
        md.putString(MediaMetadata.KEY_TITLE, "YiCam – שידור חי");
        MediaInfo info = new MediaInfo.Builder(url)
                .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
                .setContentType("application/x-mpegURL")
                .setMetadata(md)
                .build();
        rmc.load(new MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build());
    }
}
