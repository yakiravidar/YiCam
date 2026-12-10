package com.yicam.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Canon PowerShot (SX60 HS) Wi-Fi remote control.
 * 1. Pretends to be the Canon Camera Connect phone app (UPnP device + IMINK HTTP) so the camera pairs with us.
 * 2. Switches the camera to RemoteCapture, opens PTP/IP and drives it with Canon EOS operations.
 * All PTP work happens on one worker thread; the UI only posts requests.
 */
final class CanonLink {
    interface Listener {
        void onStatus(String text);
        void onFrame(Bitmap frame);
        void onInfo(int battery, int shotsLeft, int zoom, int zoomMax);
        void onShot(String name, boolean saved);
        void onClosed(String why);
    }

    static final String NAME = "YiCam";
    final String name;
    private static final String SVC = "urn:schemas-canon-com:service:CameraConnectedMobileService:1";
    private static final String CAM_SVC = "urn:schemas-canon-com:service:MobileConnectedCameraService:1";
    private static final String GROUP = "239.255.255.250";

    private static final int P_ZOOM = 0xD055, P_BATTERY = 0xD111, P_SHOTS = 0xD11B, P_EVF = 0xD1B0, P_DRIVE = 0xD106;
    static final int P_FLASH = 0xD056;

    private static final String TAG = "YiCamCanon";
    private final Listener ui;
    private final String uuid;
    private final byte[] guid;
    private volatile boolean running = true;
    private volatile String myIp, camIp;
    private volatile boolean capSeen;
    private final List<java.io.Closeable> closeables = Collections.synchronizedList(new ArrayList<>());

    // requests from the UI, applied by the worker thread
    private volatile int wantZoom = -1, wantDrive = -1, zoomTarget = -1, zoomStepMs = 350;
    private int zoomCmd, zoomFrom;
    private long zoomLast;
    private volatile int drive = -1;
    private volatile int[] driveOpts = new int[0];
    private final java.util.concurrent.ConcurrentHashMap<Integer, Integer> props = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Integer, int[]> avail = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<int[]> wantProps = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile boolean zoomEase = true;
    private volatile boolean wantShot;
    volatile boolean saveToPhone = true;
    private final Saver saver;

    interface Saver { boolean save(String name, byte[] jpeg); }

    // camera state
    private int zoom, zoomMax = 201, battery = -1, shotsLeft = -1;
    private Ptp ptp;

    CanonLink(String uuid, String name, Listener ui, Saver saver) {
        this.uuid = uuid;
        this.name = name;
        this.ui = ui;
        this.saver = saver;
        UUID u = UUID.fromString(uuid);
        guid = ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
    }

    void start(String lastCamIp) {
        camIp = lastCamIp;
        Thread t = new Thread(this::run, "canon");
        t.setDaemon(true);
        t.start();
    }

    String cameraIp() { return camIp; }

    void zoomTo(int z) { zoomTarget = -1; wantZoom = Math.max(0, Math.min(zoomMax, z)); }

    /** Cinematic zoom: walk one lens step at a time toward z, easing in and out. stepMs = time per step. */
    void zoomSmooth(int z, int stepMs) {
        wantZoom = -1;
        zoomStepMs = stepMs;
        zoomEase = true;
        if (zoomTarget < 0) { zoomCmd = zoom; zoomFrom = zoom; }
        zoomTarget = Math.max(0, Math.min(zoomMax, z));
    }

    boolean zoomMoving() { return zoomTarget >= 0; }

    /** Zoom rocker held: keep moving one lens step every stepMs until zoomRelease(). */
    void zoomHold(int dir, int stepMs) {
        wantZoom = -1;
        zoomStepMs = stepMs;
        zoomEase = false;
        if (zoomTarget < 0) { zoomCmd = zoom; zoomFrom = zoom; }
        zoomTarget = dir > 0 ? zoomMax : 0;
    }

    /** Rocker released: stop right after the step in progress. */
    void zoomRelease() {
        if (zoomTarget < 0 || zoomEase) return;
        int c = zoomCmd;
        zoomTarget = Math.max(0, Math.min(zoomMax, c + (zoomTarget > c ? 1 : zoomTarget < c ? -1 : 0)));
    }

    /** Where the lens is heading (our last command while moving, else the camera's report). */
    int zoomPos() { return zoomTarget >= 0 ? zoomCmd : zoom; }

    int zoomTarget() { return zoomTarget; }

    Integer prop(int code) { return props.get(code); }

    int[] options(int code) { int[] o = avail.get(code); return o == null ? new int[0] : o; }

    void setProp(int code, int v) { wantProps.add(new int[]{code, v}); }

    int drive() { return drive; }

    int[] driveOptions() { return driveOpts; }

    void setDrive(int v) { wantDrive = v; }

    // ---- jobs run on the camera thread between live-view frames (gallery, downloads)
    interface Job<T> { T run(Ptp p) throws IOException; }

    private static final class Box {
        final Job<?> job;
        Object res;
        Exception err;
        final CountDownLatch done = new CountDownLatch(1);
        Box(Job<?> j) { job = j; }
    }

    private final LinkedBlockingQueue<Box> jobs = new LinkedBlockingQueue<>();
    private volatile boolean live;

    boolean isLive() { return live && running; }

    @SuppressWarnings("unchecked")
    <T> T call(Job<T> j, long timeoutMs) throws IOException {
        if (!isLive()) throw new IOException("המצלמה לא מחוברת");
        Box b = new Box(j);
        jobs.add(b);
        try {
            if (!b.done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw new IOException("המצלמה עסוקה");
        } catch (InterruptedException e) {
            throw new IOException("interrupted");
        }
        if (b.err instanceof IOException) throw (IOException) b.err;
        if (b.err != null) throw new IOException(b.err.getMessage());
        return (T) b.res;
    }

    private void runJobs() throws IOException {
        long end = System.currentTimeMillis() + 1000;
        while (System.currentTimeMillis() < end) {
            Box b = jobs.poll();
            if (b == null) return;
            try {
                b.res = b.job.run(ptp);
            } catch (IOException e) {
                b.err = e;
                b.done.countDown();
                throw e;
            } catch (Exception e) {
                b.err = e;
            }
            b.done.countDown();
        }
    }

    private void failJobs() {
        Box b;
        while ((b = jobs.poll()) != null) { b.err = new IOException("המצלמה התנתקה"); b.done.countDown(); }
    }

    void shoot() { wantShot = true; }

    /** Release the camera (buttons unlock, its Wi-Fi session ends). Safe to call from any thread. */
    void stop() {
        if (!running) return;
        running = false;
    }

    // ------------------------------------------------------------------ worker
    private void run() {
        String closeWhy = "";
        try {
            myIp = wifiIp();
            if (myIp == null) throw new IOException("nowifi");
            startHttp(49152);
            startHttp(8615);
            Thread s = new Thread(this::ssdp, "canon-ssdp");
            s.setDaemon(true);
            s.start();

            ui.onStatus("ממתין למצלמה…\n\nבמצלמת ה-Canon:\n▶ (צפייה) ← ▲ (Wi-Fi) ← סמל הטלפון\n← Add a Device ← בחרו " + name);
            boolean announced = false;
            while (running && !capSeen) {           // ask the camera for our pairing until it pushes CapabilityInfo
                String cam = camIp;
                if (cam != null) {
                    try {
                        String r = http("GET", "http://" + cam + ":49152/desc_iml/MobileConnectedCamera.xml?uuid=" + uuid, null, 5000);
                        Log.d(TAG, "ping " + cam + " -> " + (r.contains("actionList") ? "actionList" : r.replace('\n', ' ')));
                        if (r.contains("<errorCode>801") && !announced) {
                            ui.onStatus("המצלמה נמצאה.\nבחרו " + name + " במסך המצלמה…");
                            announced = true;
                        }
                    } catch (IOException e) {
                        Log.d(TAG, "ping " + cam + " failed: " + e);
                    }
                } else Log.d(TAG, "camera not found yet");
                sleep(2500);
            }
            if (!running) return;
            Log.d(TAG, "paired, camera " + camIp);
            ui.onStatus("מתחבר לשליטה מרחוק…");
            sleep(3000);
            usecase("Run");
            sleep(3000);                              // never probe 15740 first: one connection attempt only
            ptp = new Ptp(camIp, guid, name);
            ok(ptp.op(0x1002, 1), "OpenSession");
            ptp.op(0x9114, 0x15);
            ok(ptp.op(0x9115, 1), "SetEventMode");
            events();
            ptp.op(0x9101);
            ptp.op(0x9115, 2);
            ptp.setProp(P_EVF, 8);
            wakeUp();
            ui.onStatus("מפעיל תצוגה חיה…");
            loop();
        } catch (Exception e) {
            Log.w(TAG, "worker stopped", e);
            closeWhy = reason(e);
        } finally {
            Log.d(TAG, "releasing; running=" + running);
            release();
            for (Object c : closeables.toArray()) {
                try { ((java.io.Closeable) c).close(); } catch (IOException ignored) { }
            }
            ui.onClosed(closeWhy);
        }
    }

    /** The sequence that extends the lens and starts the viewfinder on the SX60 HS. */
    private void wakeUp() throws IOException {
        ptp.op(0x9114, 0x11);
        sleep(1500);
        ptp.op(0x9114, 0x15);
        sleep(1500);
        events();
    }

    private void loop() throws IOException {
        long lastEvents = 0;
        int notReady = 0, kicks = 0;
        boolean first = true;
        while (running) {
            if (wantZoom >= 0) {
                int z = wantZoom;
                wantZoom = -1;
                ptp.setProp(P_ZOOM, z);
            }
            if (zoomTarget >= 0) zoomStep();
            if (wantDrive >= 0) {
                int v = wantDrive;
                wantDrive = -1;
                Ptp.Resp sr = ptp.setProp(P_DRIVE, v);
                Log.d(TAG, String.format(Locale.US, "set drive %d -> 0x%04x", v, sr.code));
                events();
            }
            for (int[] w; (w = wantProps.poll()) != null; ) {
                Ptp.Resp sr = ptp.setProp(w[0], w[1]);
                Log.d(TAG, String.format(Locale.US, "set 0x%04x=%d -> 0x%04x", w[0], w[1], sr.code));
                events();
            }
            runJobs();
            if (wantShot) {
                wantShot = false;
                doShot();
            }
            Ptp.Resp r = ptp.op(0x9153, 0x00200000, 0, 0);
            if (r.code == Ptp.OK) {
                notReady = 0;
                Bitmap bm = jpeg(r.data);
                if (bm != null) {
                    if (first) { live = true; ui.onStatus(""); first = false; }
                    ui.onFrame(bm);
                }
            } else if (r.code == Ptp.NOT_READY || r.code == Ptp.BUSY) {
                sleep(150);
                if (++notReady > 40) {               // ~8 s without a frame: kick the remote mode again
                    notReady = 0;
                    if (++kicks > 3) throw new IOException("nolive");
                    ptp.op(0x9114, 1);
                    sleep(800);
                    wakeUp();
                }
            } else {
                throw new IOException(String.format(Locale.US, "lv 0x%04x", r.code));
            }
            long now = System.currentTimeMillis();
            if (now - lastEvents > 700) {
                lastEvents = now;
                events();
            }
        }
    }

    private void zoomStep() throws IOException {
        int tgt = zoomTarget, cur = zoomCmd;
        if (tgt < 0) return;
        if (cur == tgt) { zoomTarget = -1; ui.onInfo(battery, shotsLeft, zoom, zoomMax); return; }
        int done = Math.abs(cur - zoomFrom), left = Math.abs(tgt - cur);
        double ease = zoomEase ? 1 + 1.5 * Math.max(0, 1 - Math.min(done, left) / 8.0) : 1;   // slower first/last 8 steps
        long now = System.currentTimeMillis();
        if (now - zoomLast < zoomStepMs * ease) return;
        zoomCmd = cur + (tgt > cur ? 1 : -1);
        zoomLast = now;
        ptp.setProp(P_ZOOM, zoomCmd);
    }

    private void doShot() throws IOException {
        ptp.op(0x9128, 3, 0);
        String name = null;
        int handle = 0;
        long t0 = System.currentTimeMillis();
        long wait = 4000 + (drive == 16 ? 11000 : drive == 17 ? 3000 : 0);   // self-timer delays the shot
        while (System.currentTimeMillis() - t0 < wait) {
            int[] h = new int[1];
            String n = events(h);
            if (n != null) { name = n; handle = h[0]; }
            if (name != null && System.currentTimeMillis() - t0 > 800) break;
            sleep(200);
        }
        ptp.op(0x9129, 3);
        boolean saved = false;
        if (name != null && saveToPhone && saver != null) {
            Ptp.Resp o = ptp.op(0x1009, handle);
            if (o.code == Ptp.OK && o.data.length > 0) saved = saver.save(name, o.data);
        }
        ui.onShot(name, saved);
    }

    private void events() throws IOException { events(null); }

    /** Polls EOS GetEvent; updates props. Returns a new image file name if one was added. */
    private String events(int[] handleOut) throws IOException {
        Ptp.Resp r = ptp.op(0x9116);
        String added = null;
        boolean changed = false;
        ByteBuffer b = ByteBuffer.wrap(r.data).order(ByteOrder.LITTLE_ENDIAN);
        while (b.remaining() >= 8) {
            int start = b.position();
            int size = b.getInt(), type = b.getInt();
            if (size < 8 || start + size > r.data.length || (type == 0 && size == 8)) break;
            int body = start + 8, blen = size - 8;
            if (type == 0xC189 && blen >= 8) {                // property value changed
                int prop = b.getInt(body), val = b.getInt(body + 4);
                if (blen == 8) props.put(prop, val);
                if (prop == P_FLASH) changed = true;
                if (prop == P_ZOOM) { zoom = val; changed = true; }
                else if (prop == P_BATTERY) { battery = val; changed = true; }
                else if (prop == P_SHOTS) { shotsLeft = val; changed = true; }
                else if (prop == P_DRIVE) { drive = val; changed = true; }
            } else if (type == 0xC18A && blen >= 16) {        // allowed values changed
                int prop = b.getInt(body), n = b.getInt(body + 8);
                if (n >= 1 && n < 512 && blen == 12 + 4 * n) {
                    int[] o = new int[n];
                    for (int i = 0; i < n; i++) o[i] = b.getInt(body + 12 + 4 * i);
                    avail.put(prop, o);
                    Log.d(TAG, String.format(Locale.US, "avail 0x%04x: %s", prop, java.util.Arrays.toString(o)));
                    changed = true;
                }
                if (prop == P_ZOOM && n >= 1) { zoomMax = b.getInt(body + 12 + 4 * (n - 1)); changed = true; }
                if (prop == P_DRIVE && n >= 1 && blen >= 12 + 4 * n) {
                    int[] o = new int[n];
                    for (int i = 0; i < n; i++) o[i] = b.getInt(body + 12 + 4 * i);
                    driveOpts = o;
                    changed = true;
                }
            } else if (type == 0xC181 && blen > 33) {          // object added: handle ... file name at +32
                int handle = b.getInt(body);
                int nameAt = body + 32;
                int end = nameAt;
                while (end < start + size && r.data[end] != 0) end++;
                added = new String(r.data, nameAt, end - nameAt, StandardCharsets.US_ASCII);
                if (handleOut != null) handleOut[0] = handle;
            }
            b.position(start + size);
        }
        if (changed) ui.onInfo(battery, shotsLeft, zoom, zoomMax);
        return added;
    }

    private void release() {
        live = false;
        failJobs();
        Ptp p = ptp;
        if (p != null) {
            try {
                p.setProp(P_EVF, 0);
                p.op(0x9114, 1);
                p.op(0x1003);
            } catch (IOException ignored) {
            }
            p.close();
            ptp = null;
        }
        if (capSeen && camIp != null) {
            try { usecase("Stop"); } catch (IOException ignored) { }
        }
    }

    // ------------------------------------------------------------------ helpers
    private void usecase(String status) throws IOException {
        http("POST", "http://" + camIp + ":8615/MobileConnectedCamera/UsecaseStatus?Name=RemoteCapture&MajorVersion=1&MinorVersion=0",
                "<?xml version=\"1.0\"?>\n<ParamSet xmlns=\"" + CAM_SVC + "\">\n  <Status>" + status + "</Status>\n</ParamSet>\n", 10000);
    }

    private static Bitmap jpeg(byte[] d) {
        if (d.length >= 8) {
            ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
            int size = b.getInt(0);
            if (size > 8 && size <= d.length && (d[8] & 0xff) == 0xFF && (d[9] & 0xff) == 0xD8)
                return BitmapFactory.decodeByteArray(d, 8, size - 8);
        }
        for (int i = 0; i + 1 < d.length; i++)
            if ((d[i] & 0xff) == 0xFF && (d[i + 1] & 0xff) == 0xD8) return BitmapFactory.decodeByteArray(d, i, d.length - i);
        return null;
    }

    private static void ok(Ptp.Resp r, String what) throws IOException {
        if (r.code != Ptp.OK) throw new IOException(what + String.format(Locale.US, " 0x%04x", r.code));
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    static String wifiIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || !(ni.getName().startsWith("wlan") || ni.getName().startsWith("eth"))) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address) return a.getHostAddress();
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static String reason(Exception e) {
        String m = String.valueOf(e.getMessage());
        if (m.equals("nowifi")) return "הטלפון לא מחובר ל-Wi-Fi של הבית";
        if (m.equals("nolive")) return "המצלמה לא מוסרת תצוגה חיה";
        if (m.contains("Address already in use") || m.contains("EADDRINUSE")) return "מסך ה-Canon כבר פתוח";
        return "החיבור למצלמה נותק";
    }

    private static String http(String method, String url, String body, int timeout) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestMethod(method);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml ; charset=utf-8");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream o = c.getOutputStream()) { o.write(b); }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String s = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        c.disconnect();
        if (code >= 400 && !s.contains("<errorCode>")) throw new IOException("HTTP " + code);
        return s;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        return o.toByteArray();
    }

    // ------------------------------------------------------------------ fake "phone" (UPnP device + IMINK)
    private String devDesc(int port) {
        return "<?xml version=\"1.0\"?>\n<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>\n"
                + "<URLBase>http://" + myIp + ":" + port + "/</URLBase>\n<device>\n"
                + "<deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>\n"
                + "<friendlyName>" + name + "</friendlyName>\n<manufacturer>YiCam</manufacturer>\n"
                + "<manufacturerURL>http://www.canon.com/</manufacturerURL>\n<modelDescription>Canon Mobile Device</modelDescription>\n"
                + "<modelName>" + name + "</modelName>\n<UDN>uuid:" + uuid + "</UDN>\n<serviceList>\n<service>\n"
                + "<serviceType>" + SVC + "</serviceType>\n"
                + "<serviceId>urn:schemas-canon-com:serviceId:CameraConnectedMobile</serviceId>\n"
                + "<SCPDURL>desc/CameraConnectedMobile.xml</SCPDURL>\n<controlURL>CameraConnectedMobile/</controlURL>\n"
                + "<eventSubURL> </eventSubURL>\n"
                + "<ns:X_SCPDURL xmlns:ns=\"urn:schemas-canon-com:schema-imink\">desc_iml/CameraConnectedMobile.xml</ns:X_SCPDURL>\n"
                + "<ns:X_ExtActionVer xmlns:ns=\"urn:schemas-canon-com:schema-imink\">1.0</ns:X_ExtActionVer>\n"
                + "<ns:X_VendorExtVer xmlns:ns=\"urn:schemas-canon-com:schema-imink\">1-1402.0.0.0</ns:X_VendorExtVer>\n"
                + "</service>\n</serviceList>\n<presentationURL>/</presentationURL>\n</device>\n</root>\n";
    }

    private static final String SCPD_IML;
    static {
        String[][] actions = {{"GetObjRecvCapability", "Get", "ObjRecvCapability"}, {"SetUsecaseStatus", "Set", "UsecaseStatus"},
                {"SetSendObjInfo", "Set", "SendObjInfo"}, {"SetObjData", "Set", "ObjData"}, {"SetMovieExtProperty", "Set", "MovieExtProperty"}};
        StringBuilder s = new StringBuilder("<?xml version=\"1.0\"?>\n<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\" "
                + "xmlns:ns=\"urn:schemas-canon-com:schema-imink\">\n<specVersion><major>1</major><minor>0</minor></specVersion>\n<actionList>\n");
        for (String[] a : actions)
            s.append("<action><name>").append(a[0]).append("</name><ns:X_actKind>").append(a[1])
                    .append("</ns:X_actKind><ns:X_resourceName>").append(a[2]).append("</ns:X_resourceName></action>\n");
        SCPD_IML = s.append("</actionList>\n</scpd>\n").toString();
    }
    private static final String SCPD = "<?xml version=\"1.0\"?>\n<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">\n"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>\n<serviceStateTable><stateVariable sendEvents=\"no\">"
            + "<name>Dummy</name><dataType>string</dataType></stateVariable></serviceStateTable>\n</scpd>\n";

    private void startHttp(int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        closeables.add(ss);
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = ss.accept();
                    Thread h = new Thread(() -> serveConn(s, port), "canon-http");
                    h.setDaemon(true);
                    h.start();
                } catch (IOException e) {
                    return;
                }
            }
        }, "canon-http-" + port);
        t.setDaemon(true);
        t.start();
    }

    private void serveConn(Socket s, int port) {
        try (Socket sock = s) {
            sock.setSoTimeout(30000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            while (running) {
                String head = readHead(in);
                if (head == null) return;
                String[] lines = head.split("\r\n");
                String[] req = lines[0].split(" ");
                if (req.length < 2) return;
                int len = 0;
                for (String l : lines) {
                    int c = l.indexOf(':');
                    if (c > 0 && l.substring(0, c).trim().equalsIgnoreCase("Content-Length"))
                        len = Integer.parseInt(l.substring(c + 1).trim());
                }
                byte[] body = new byte[len];
                int got = 0;
                while (got < len) {
                    int n = in.read(body, got, len - got);
                    if (n < 0) return;
                    got += n;
                }
                String b = new String(body, StandardCharsets.UTF_8);
                String path = req[1].split("\\?")[0].replace("//", "/");
                Log.d(TAG, "camera " + sock.getInetAddress().getHostAddress() + " -> :" + port + " " + lines[0]
                        + (b.isEmpty() ? "" : " | " + b.replace("\n", " ")));
                int code = 200;
                String type = "text/xml; charset=utf-8", resp;
                if (path.endsWith("/MobileDevDesc.xml") || path.equals("/")) resp = devDesc(port);
                else if (path.endsWith("desc_iml/CameraConnectedMobile.xml")) resp = SCPD_IML;
                else if (path.endsWith("desc/CameraConnectedMobile.xml")) resp = SCPD;
                else if (path.endsWith("/CapabilityInfo")) { capSeen = true; resp = ""; }
                else if (path.endsWith("/UsecaseStatus")) {
                    String st = b.contains("<Status>Run</Status>") ? "Run" : "Stop";
                    resp = "<?xml version=\"1.0\"?>\n<ResultSet xmlns=\"" + SVC + "\"><Status>" + st
                            + "</Status><MajorVersion>0</MajorVersion><MinorVersion>1</MinorVersion></ResultSet>";
                } else if (path.endsWith("/ObjRecvCapability")) {
                    resp = "<?xml version=\"1.0\"?>\n<ResultSet xmlns=\"" + SVC + "\"><TotalBufferSize>9223372036854775807"
                            + "</TotalBufferSize><MaxDataSize>2147483647</MaxDataSize></ResultSet>";
                } else if (path.endsWith("/SendObjInfo") || path.endsWith("/ObjData") || path.endsWith("/MovieExtProperty")) resp = "";
                else { code = 404; type = "text/html"; resp = "<html><body>Not Found.</body></html>"; }
                if (camIp == null) camIp = sock.getInetAddress().getHostAddress();
                byte[] rb = resp.getBytes(StandardCharsets.UTF_8);
                String h = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\nContent-Type: " + type
                        + "\r\nContent-Length: " + rb.length + "\r\n\r\n";
                out.write(h.getBytes(StandardCharsets.US_ASCII));
                out.write(rb);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int state = 0, c;
        while ((c = in.read()) >= 0) {
            o.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) ? state + 1 : (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) return o.toString("US-ASCII");
            if (o.size() > 16384) return null;
        }
        return null;
    }

    private String[][] targets() {
        String root = "uuid:" + uuid;
        return new String[][]{{"upnp:rootdevice", root + "::upnp:rootdevice"}, {root, root},
                {"urn:schemas-upnp-org:device:Basic:1", root + "::urn:schemas-upnp-org:device:Basic:1"}, {SVC, root + "::" + SVC}};
    }

    private void ssdp() {
        try {
            InetAddress group = InetAddress.getByName(GROUP);
            NetworkInterface ni = NetworkInterface.getByInetAddress(InetAddress.getByName(myIp));
            MulticastSocket ms = new MulticastSocket(null);
            ms.setReuseAddress(true);
            ms.bind(new InetSocketAddress(1900));
            closeables.add(ms);
            ms.setNetworkInterface(ni);
            ms.setTimeToLive(4);
            ms.joinGroup(new InetSocketAddress(group, 1900), ni);
            ms.setSoTimeout(500);
            long last = 0;
            byte[] buf = new byte[4096];
            while (running) {
                if (System.currentTimeMillis() - last > 3000) {
                    for (String[] t : targets()) {
                        byte[] d = ("NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: max-age=1800\r\n"
                                + "LOCATION: http://" + myIp + ":49152/MobileDevDesc.xml\r\nNT: " + t[0] + "\r\nNTS: ssdp:alive\r\n"
                                + "SERVER: Android/4.4 UPnP/1.0 " + name + "/1.0\r\nUSN: " + t[1] + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                        ms.send(new DatagramPacket(d, d.length, group, 1900));
                    }
                    last = System.currentTimeMillis();
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ms.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                String from = p.getAddress().getHostAddress();
                if (from.equals(myIp)) continue;
                if ((msg.contains("CameraDevDesc.xml") || msg.contains(CAM_SVC)) && !from.equals(camIp)) {
                    camIp = from;
                    Log.d(TAG, "camera found by SSDP at " + from);
                }
                if (msg.startsWith("M-SEARCH")) Log.d(TAG, "M-SEARCH from " + from + ": " + msg.replace('\r', ' ').replace('\n', '|'));
                if (msg.startsWith("M-SEARCH")) {
                    String st = "ssdp:all";
                    for (String l : msg.split("\r\n"))
                        if (l.toUpperCase(Locale.US).startsWith("ST:")) st = l.substring(3).trim();
                    for (String[] t : targets()) {
                        if (!st.equals("ssdp:all") && !st.equals(t[0])) continue;
                        byte[] d = ("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: http://" + myIp
                                + ":49152/MobileDevDesc.xml\r\nSERVER: Android/4.4 UPnP/1.0 " + name + "/1.0\r\nST: " + t[0]
                                + "\r\nUSN: " + t[1] + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                        ms.send(new DatagramPacket(d, d.length, p.getAddress(), p.getPort()));
                    }
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "ssdp stopped", e);
        }
    }
}
