package com.yicam.app;

import android.content.Context;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Where the camera is and how to log in to it. Kept in the app's private files/camera.json. */
public class Cam {
    public String host = "192.168.1.103";
    public String user = "admin";
    public String pass = "";
    /** The camera's MAC (from its status page): proves a scanned host is really our camera. */
    public String mac = "";

    private static File file(Context c) {
        return new File(c.getFilesDir(), "camera.json");
    }

    public static Cam load(Context c) {
        Cam cam = new Cam();
        try (InputStream in = new FileInputStream(file(c))) {
            JSONObject o = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8));
            cam.host = o.optString("host", cam.host);
            cam.user = o.optString("user", cam.user);
            cam.pass = o.optString("password", "");
            cam.mac = o.optString("mac", "");
        } catch (Exception ignored) {
            // not set up yet
        }
        return cam;
    }

    public void save(Context c) throws Exception {
        JSONObject o = new JSONObject();
        o.put("host", host);
        o.put("user", user);
        o.put("password", pass);
        o.put("mac", mac);
        try (FileOutputStream out = new FileOutputStream(file(c))) {
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    public boolean configured() {
        return !host.isEmpty() && !pass.isEmpty();
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    public String rtspUrl() {
        return "rtsp://" + enc(user) + ":" + enc(pass) + "@" + host + "/ch0_0.h264";
    }

    public String httpUrl(String path) {
        return "http://" + host + "/" + path;
    }

    public String auth() {
        return "Basic " + Base64.encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    /** Blocking GET with basic auth. Call off the main thread. */
    public byte[] get(String path, int timeoutMs) throws IOException {
        HttpURLConnection con = (HttpURLConnection) new URL(httpUrl(path)).openConnection();
        con.setConnectTimeout(timeoutMs);
        con.setReadTimeout(timeoutMs);
        con.setRequestProperty("Authorization", auth());
        try {
            int code = con.getResponseCode();
            if (code == 401) throw new IOException("auth");
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = con.getInputStream()) {
                return readAll(in);
            }
        } finally {
            con.disconnect();
        }
    }

    public String getText(String path) throws IOException {
        return new String(get(path, 10000), StandardCharsets.UTF_8);
    }

    /** Is the camera's RTSP port answering at its saved address? */
    public static boolean reachable(String host, int port, int timeoutMs) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Reads the camera's status page at host with our login; null if it isn't our yi-hack camera. */
    JSONObject status(String atHost) {
        try {
            HttpURLConnection con = (HttpURLConnection) new URL("http://" + atHost + "/cgi-bin/status.json").openConnection();
            con.setConnectTimeout(3000);
            con.setReadTimeout(5000);
            con.setRequestProperty("Authorization", auth());
            try {
                if (con.getResponseCode() != 200) return null;
                try (InputStream in = con.getInputStream()) {
                    JSONObject o = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8));
                    return "yi-hack".equals(o.optString("hostname")) ? o : null;
                }
            } finally {
                con.disconnect();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** No credentials: does host show the yi-hack login prompt? */
    private static boolean looksLikeYi(String atHost) {
        try {
            HttpURLConnection con = (HttpURLConnection) new URL("http://" + atHost + "/").openConnection();
            con.setConnectTimeout(2000);
            con.setReadTimeout(3000);
            try {
                String a = con.getHeaderField("WWW-Authenticate");
                return con.getResponseCode() == 401 && a != null && a.contains("Web Server Authentication");
            } finally {
                con.disconnect();
            }
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The router may hand the camera a new address (after a power cut). Scan the /24 of the saved
     * address: RTSP port open + yi-hack login prompt (no credentials sent), then confirm with our
     * login and the remembered MAC. Returns the new address or null. Blocking: call off the main thread.
     */
    public String find() {
        int dot = host.lastIndexOf('.');
        if (dot < 0) return null;
        String base = host.substring(0, dot + 1);
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(48);
        java.util.List<java.util.concurrent.Future<String>> fs = new java.util.ArrayList<>();
        for (int i = 1; i < 255; i++) {
            final String ip = base + i;
            fs.add(ex.submit(() -> reachable(ip, 554, 700) ? ip : null));
        }
        java.util.List<String> hits = new java.util.ArrayList<>();
        for (java.util.concurrent.Future<String> f : fs) {
            try {
                String ip = f.get();
                if (ip != null) hits.add(ip);
            } catch (Exception ignored) {
            }
        }
        ex.shutdownNow();
        for (String ip : hits) {
            if (!looksLikeYi(ip)) continue;
            JSONObject st = status(ip);
            if (st == null) continue;
            String m = st.optString("mac_addr", "").toLowerCase(java.util.Locale.ROOT);
            if (!mac.isEmpty() && !mac.equals(m)) continue;  // another yi-hack camera, not ours
            if (mac.isEmpty()) mac = m;
            return ip;
        }
        return null;
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
