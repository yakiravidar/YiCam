package com.yicam.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.ui.PlayerView;

import org.json.JSONObject;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Live view, full screen. Tap the picture (or press OK on the TV remote) for the buttons. */
@OptIn(markerClass = UnstableApi.class)
public class MainActivity extends androidx.appcompat.app.AppCompatActivity {
    private static final String TAG = "YiCam";

    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private PlayerView view;
    private TextView status;
    private LinearLayout panel;
    private Button bSound;
    private ExoPlayer player;
    private Cam cam;
    private boolean muted = true;
    private int failures = 0;
    private volatile boolean searching = false;
    private volatile long lastSearch = 0;

    private final Runnable hidePanel = () -> panel.setVisibility(View.GONE);
    private final Runnable reconnect = this::connect;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        view = findViewById(R.id.player);
        status = findViewById(R.id.status);
        panel = findViewById(R.id.panel);
        bSound = findViewById(R.id.bSound);

        view.setOnClickListener(v -> togglePanel());
        bSound.setOnClickListener(v -> { setMuted(!muted); keepPanel(); });
        findViewById(R.id.bSnap).setOnClickListener(v -> { snapshot(); keepPanel(); });
        findViewById(R.id.bRec).setOnClickListener(v -> startActivity(new Intent(this, RecordsActivity.class)));
        findViewById(R.id.bCanon).setOnClickListener(v -> startActivity(new Intent(this, CanonActivity.class)));
        findViewById(R.id.bCam).setOnClickListener(v -> { hidePanelNow(); cameraSettings(); });
        findViewById(R.id.bRetry).setOnClickListener(v -> { failures = 0; connect(); keepPanel(); });
        muted = getPreferences(MODE_PRIVATE).getBoolean("muted", true);
        setMuted(muted);
        setupCast();
    }

    // ------------------------------------------------------------ cast to TV
    private com.google.android.gms.cast.framework.CastContext castCtx;
    private final com.google.android.gms.cast.framework.SessionManagerListener<com.google.android.gms.cast.framework.CastSession> castListener =
            new com.google.android.gms.cast.framework.SessionManagerListener<com.google.android.gms.cast.framework.CastSession>() {
                @Override public void onSessionStarted(com.google.android.gms.cast.framework.CastSession s, String id) { castTo(s); }
                @Override public void onSessionResumed(com.google.android.gms.cast.framework.CastSession s, boolean b) { }
                @Override public void onSessionStarting(com.google.android.gms.cast.framework.CastSession s) { }
                @Override public void onSessionStartFailed(com.google.android.gms.cast.framework.CastSession s, int e) { Ui.toast(MainActivity.this, "החיבור לטלוויזיה נכשל"); }
                @Override public void onSessionEnding(com.google.android.gms.cast.framework.CastSession s) { }
                @Override public void onSessionEnded(com.google.android.gms.cast.framework.CastSession s, int e) { }
                @Override public void onSessionResuming(com.google.android.gms.cast.framework.CastSession s, String id) { }
                @Override public void onSessionResumeFailed(com.google.android.gms.cast.framework.CastSession s, int e) { }
                @Override public void onSessionSuspended(com.google.android.gms.cast.framework.CastSession s, int r) { }
            };

    /** Cast button in the corner (phone only; the TV is itself the screen). */
    private void setupCast() {
        if (getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) return;
        try {
            castCtx = com.google.android.gms.cast.framework.CastContext.getSharedInstance(this);
            androidx.mediarouter.app.MediaRouteButton b = findViewById(R.id.castBtn);
            com.google.android.gms.cast.framework.CastButtonFactory.setUpMediaRouteButton(getApplicationContext(), b);
            b.setVisibility(View.VISIBLE);
        } catch (Exception e) {
            Log.w(TAG, "cast unavailable", e);
            castCtx = null;
        }
    }

    private void castTo(com.google.android.gms.cast.framework.CastSession s) {
        final Cam c = cam;
        Ui.toast(this, "מכין שידור לטלוויזיה…");
        new Thread(() -> {
            String key = Caster.key(c.pass);
            String pc = Caster.findPc(this, c, key);
            h.post(() -> {
                if (pc == null) {
                    Ui.toast(this, "לשידור לטלוויזיה צריך שאפליקציית YiCam במחשב תפעל");
                    return;
                }
                Caster.load(s, Caster.url(pc, key));
            });
        }, "cast").start();
    }

    @Override
    protected void onStart() {
        super.onStart();
        Ui.immersive(this);
        cam = Cam.load(this);
        if (castCtx != null) castCtx.getSessionManager().addSessionManagerListener(castListener, com.google.android.gms.cast.framework.CastSession.class);
        if (cam.configured()) startPlayer();
        else connectionDialog();
    }

    @Override
    protected void onStop() {
        super.onStop();
        h.removeCallbacks(reconnect);
        releasePlayer();
        if (castCtx != null) castCtx.getSessionManager().removeSessionManagerListener(castListener, com.google.android.gms.cast.framework.CastSession.class);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Ui.immersive(this);
    }

    // ------------------------------------------------------------ player
    private void startPlayer() {
        releasePlayer();
        DefaultLoadControl lc = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(1000, 4000, 500, 500)
                .build();
        player = new ExoPlayer.Builder(this).setLoadControl(lc).build();
        player.setVolume(muted ? 0f : 1f);
        view.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) {
                    failures = 0;
                    status.setVisibility(View.GONE);
                    learnMac();
                } else if (state == Player.STATE_ENDED) {
                    retryLater("השידור נקטע");
                }
            }

            @Override
            public void onPlayerError(PlaybackException e) {
                Log.w(TAG, "live error: " + e.getErrorCodeName(), e);
                retryLater(Ui.why(e));
            }
        });
        connect();
    }

    private void connect() {
        if (player == null) return;
        h.removeCallbacks(reconnect);
        showStatus("מתחבר למצלמה…");
        checkCamera(this::play);
    }

    /** Start the stream; only after checkCamera() saw the RTSP port answer (a dead address hangs RTSP for minutes). */
    private void play() {
        if (player == null) return;
        RtspMediaSource src = new RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)      // TCP survives Tailscale and the TV's router
                .setTimeoutMs(10000)
                .createMediaSource(MediaItem.fromUri(cam.rtspUrl()));
        player.setMediaSource(src);
        player.prepare();
        player.setPlayWhenReady(true);
    }

    /** Remember the camera's MAC once, so a later scan can recognise it. */
    private void learnMac() {
        if (!cam.mac.isEmpty()) return;
        final Cam c = cam;
        new Thread(() -> {
            org.json.JSONObject st = c.status(c.host);
            if (st == null || st.optString("mac_addr").isEmpty()) return;
            c.mac = st.optString("mac_addr").toLowerCase(java.util.Locale.ROOT);
            try { c.save(this); } catch (Exception ignored) { }
        }, "learn-mac").start();
    }

    /**
     * Is the camera answering at its address? If not, look for it on the network (after a power cut
     * the router may give it a new one). A dead address can hang the RTSP connect for minutes, so this
     * runs on every connect, not only after errors. The scan itself runs at most once a minute.
     */
    private void checkCamera(Runnable then) {
        if (searching) return;
        searching = true;
        final Cam c = cam;
        new Thread(() -> {
            boolean ok = Cam.reachable(c.host, 554, 3000);
            String found = null;
            if (!ok && System.currentTimeMillis() - lastSearch > 60000) {
                lastSearch = System.currentTimeMillis();
                found = c.find();
            }
            final boolean here = ok;
            final String ip = found;
            h.post(() -> {
                searching = false;
                if (cam != c || player == null) return;
                if (ip != null && !ip.equals(c.host)) {
                    Log.i(TAG, "camera moved " + c.host + " -> " + ip);
                    c.host = ip;
                    try { c.save(this); } catch (Exception ignored) { }
                    failures = 0;
                }
                if (here || ip != null) then.run();
                else retryLater("המצלמה לא עונה ברשת (" + c.host + ")");
            });
        }, "find-camera").start();
    }

    private void retryLater(String why) {
        failures++;
        long delay = Math.min(15000, 2000L * failures);
        showStatus(why + "\n\nמנסה שוב בעוד " + (delay / 1000) + " שניות…");
        h.removeCallbacks(reconnect);
        h.postDelayed(reconnect, delay);
    }

    private void releasePlayer() {
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private void showStatus(String s) {
        status.setText(s);
        status.setVisibility(View.VISIBLE);
    }

    private void setMuted(boolean m) {
        muted = m;
        if (player != null) player.setVolume(m ? 0f : 1f);
        bSound.setText(m ? "🔇 קול" : "🔊 קול");
        getPreferences(MODE_PRIVATE).edit().putBoolean("muted", m).apply();
    }

    // ------------------------------------------------------------ buttons panel
    private void togglePanel() {
        if (panel.getVisibility() == View.VISIBLE) hidePanelNow();
        else showPanel();
    }

    private void showPanel() {
        panel.setVisibility(View.VISIBLE);
        bSound.requestFocus();
        keepPanel();
    }

    private void keepPanel() {
        h.removeCallbacks(hidePanel);
        h.postDelayed(hidePanel, 7000);
    }

    private void hidePanelNow() {
        h.removeCallbacks(hidePanel);
        panel.setVisibility(View.GONE);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (panel.getVisibility() == View.VISIBLE) keepPanel();
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (panel.getVisibility() != View.VISIBLE) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_MENU:
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    showPanel();
                    return true;
            }
        } else if (code == KeyEvent.KEYCODE_BACK) {
            hidePanelNow();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    // ------------------------------------------------------------ snapshot
    private void snapshot() {
        Ui.toast(this, "מצלם…");
        io.execute(() -> {
            try {
                byte[] jpg = cam.get("cgi-bin/snapshot.sh?res=high&watermark=no", 15000);
                String name = "YiCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/YiCam");
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new Exception("no media store");
                try (OutputStream out = cr.openOutputStream(uri)) {
                    out.write(jpg);
                }
                Ui.toast(this, "התמונה נשמרה בגלריה (Pictures/YiCam)");
            } catch (Exception e) {
                Log.w(TAG, "snapshot", e);
                Ui.toast(this, "הצילום נכשל: " + Ui.why(e));
            }
        });
    }

    // ------------------------------------------------------------ camera settings
    private static final String[][] SWITCHES = {
            {"switch_on", "המצלמה פועלת"},
            {"save_video_on_motion", "שמירת וידאו בכרטיס כשיש תנועה"},
            {"ir", "ראיית לילה (אינפרא-אדום)"},
            {"led", "נורית במצלמה"},
            {"sound_detection", "זיהוי קול"},
            {"baby_crying_detect", "זיהוי בכי תינוק"},
            {"rotate", "היפוך תמונה (מצלמה הפוכה)"},
    };

    private void cameraSettings() {
        Ui.toast(this, "טוען הגדרות…");
        io.execute(() -> {
            try {
                JSONObject cfg = new JSONObject(cam.getText("cgi-bin/get_configs.sh?conf=camera"));
                runOnUiThread(() -> showSettings(cfg));
            } catch (Exception e) {
                Log.w(TAG, "settings", e);
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("אין חיבור למצלמה")
                        .setMessage(Ui.why(e))
                        .setPositiveButton("פרטי חיבור", (d, w) -> connectionDialog())
                        .setNegativeButton("סגור", null)
                        .show());
            }
        });
    }

    private void showSettings(JSONObject cfg) {
        int pad = dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(8), pad, dp(8));

        for (String[] s : SWITCHES) {
            String key = s[0];
            if (!cfg.has(key.toUpperCase(Locale.US))) continue;
            Switch sw = new Switch(this);
            sw.setText(s[1]);
            sw.setTextSize(17);
            sw.setPadding(0, dp(10), 0, dp(10));
            sw.setChecked("yes".equalsIgnoreCase(cfg.optString(key.toUpperCase(Locale.US))));
            sw.setOnCheckedChangeListener((b, on) -> setCam(key, on ? "yes" : "no", () -> b.setChecked(!on)));
            box.addView(sw, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        if (cfg.has("SENSITIVITY")) {
            TextView t = new TextView(this);
            t.setText("רגישות לתנועה");
            t.setTextSize(17);
            t.setPadding(0, dp(14), 0, dp(4));
            box.addView(t);
            RadioGroup g = new RadioGroup(this);
            g.setOrientation(RadioGroup.HORIZONTAL);
            String cur = cfg.optString("SENSITIVITY").toLowerCase(Locale.US);
            String[][] lv = {{"low", "נמוכה"}, {"medium", "בינונית"}, {"high", "גבוהה"}};
            for (String[] l : lv) {
                RadioButton r = new RadioButton(this);
                r.setText(l[1]);
                r.setTextSize(16);
                r.setId(View.generateViewId());
                g.addView(r);
                if (l[0].equals(cur)) r.setChecked(true);
                r.setOnClickListener(v -> setCam("sensitivity", l[0], null));
            }
            box.addView(g);
        }

        Button conn = new Button(this);
        conn.setText("פרטי חיבור למצלמה");
        conn.setOnClickListener(v -> connectionDialog());
        box.addView(conn);

        Button reboot = new Button(this);
        reboot.setText("הפעלה מחדש של המצלמה");
        reboot.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("להפעיל מחדש את המצלמה? זה לוקח כדקה.")
                .setPositiveButton("כן", (d, w) -> io.execute(() -> {
                    try {
                        cam.get("cgi-bin/reboot.sh", 10000);
                        Ui.toast(this, "המצלמה עולה מחדש…");
                    } catch (Exception e) {
                        Ui.toast(this, "לא הצלחתי: " + Ui.why(e));
                    }
                }))
                .setNegativeButton("לא", null)
                .show());
        box.addView(reboot);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("הגדרות מצלמה")
                .setView(sv)
                .setPositiveButton("סגור", null)
                .setOnDismissListener(d -> Ui.immersive(this))
                .show();
    }

    private void setCam(String key, String value, Runnable revert) {
        io.execute(() -> {
            try {
                String r = cam.getText("cgi-bin/camera_settings.sh?" + key + "=" + value);
                if (r.contains("\"error\":\"true\"") || r.contains("\"error\": \"true\"")) throw new Exception("camera refused");
                if (key.equals("switch_on") || key.equals("rotate")) {
                    runOnUiThread(() -> { failures = 0; h.postDelayed(this::connect, 1500); });
                }
            } catch (Exception e) {
                Log.w(TAG, "set " + key, e);
                Ui.toast(this, "השינוי לא נשמר: " + Ui.why(e));
                if (revert != null) runOnUiThread(revert);
            }
        });
    }

    // ------------------------------------------------------------ connection details
    private void connectionDialog() {
        int pad = dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(8), pad, 0);
        EditText host = field(box, "כתובת המצלמה", cam.host, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText user = field(box, "שם משתמש", cam.user, InputType.TYPE_CLASS_TEXT);
        EditText pass = field(box, "סיסמה", cam.pass, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this)
                .setTitle("חיבור למצלמה")
                .setView(box)
                .setCancelable(cam.configured())
                .setPositiveButton("שמור", (d, w) -> {
                    String newHost = host.getText().toString().trim();
                    if (!newHost.equals(cam.host)) cam.mac = "";  // maybe another camera: learn it again
                    cam.host = newHost;
                    cam.user = user.getText().toString().trim();
                    cam.pass = pass.getText().toString();
                    try {
                        cam.save(this);
                    } catch (Exception e) {
                        Ui.toast(this, "השמירה נכשלה");
                    }
                    failures = 0;
                    startPlayer();
                })
                .setOnDismissListener(d -> Ui.immersive(this))
                .show();
    }

    private EditText field(LinearLayout box, String label, String value, int type) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setPadding(0, dp(10), 0, 0);
        box.addView(t);
        EditText e = new EditText(this);
        e.setText(value);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setGravity(Gravity.START);
        box.addView(e);
        return e;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
