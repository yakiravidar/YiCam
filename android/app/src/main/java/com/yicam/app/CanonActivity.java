package com.yicam.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Canon PowerShot SX60 HS remote over Wi-Fi: live view, hold-to-zoom (smooth), self-timer, flash, interval
 *  series, grid, and the camera's photo/video gallery. Phone (touch + volume keys) and TV (remote) share it. */
public class CanonActivity extends Activity implements CanonLink.Listener {
    private ImageView live;
    private TextView status, info, note;
    private View zoomBox, gridView;
    private Button shootBtn, saveBtn, timerBtn, flashBtn, cineBtn, galBtn, intervalBtn, gridBtn;
    private ZoomBar zoomBar;
    private CanonLink link;
    private CanonStore store;
    private WifiManager.MulticastLock mlock;
    private SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean closed, isLive;
    private int zoomMax = 201, zoom, battery = -1, shotsLeft = -1, dragTarget = -1;

    // zoom speed: milliseconds per lens step (0 = straight to the target at the motor's own speed)
    private static final int[] SPEED_MS = {0, 60, 130, 260};
    private static final String[] SPEED_LABEL = {"🎬 גלישה", "🎬 צעדים מהירים", "🎬 צעדים", "🎬 צעדים איטיים"};
    private int speed;

    // interval series (shot every N seconds, run by the app)
    private static final int[] INTERVAL_S = {0, 5, 10, 30, 60};
    private int interval, seriesShots;
    private boolean seriesOn;

    // gallery
    private View gal, viewer;
    private TextView gFolder, gState, vMsg, vDl, vPlay;
    private GridView grid;
    private ImageView vImg;
    private VideoView vVid;
    private final List<CanonStore.Item> folders = new ArrayList<>(), items = new ArrayList<>();
    private int folderIdx, folderTotal, viewIdx = -1;
    private boolean loading;
    private CanonStore.Item viewing;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();      // listing + thumbnails + photos
    private final ExecutorService dl = Executors.newSingleThreadExecutor();      // downloads, one at a time
    private final LruCache<Integer, Bitmap> thumbs = new LruCache<>(400);
    private final java.util.Set<Integer> thumbPending = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final ArrayDeque<String> queued = new ArrayDeque<>();
    private volatile String dlNow = "";
    private GalleryAdapter adapter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_canon);
        Ui.immersive(this);
        live = findViewById(R.id.live);
        status = findViewById(R.id.cStatus);
        info = findViewById(R.id.cInfo);
        note = findViewById(R.id.cNote);
        zoomBox = findViewById(R.id.zoomBox);
        zoomBar = findViewById(R.id.zoom);
        gridView = findViewById(R.id.grid);
        shootBtn = findViewById(R.id.cShoot);
        saveBtn = findViewById(R.id.cSave);
        timerBtn = findViewById(R.id.cTimer);
        flashBtn = findViewById(R.id.cFlash);
        cineBtn = findViewById(R.id.cCine);
        galBtn = findViewById(R.id.cGal);
        intervalBtn = findViewById(R.id.cInterval);
        gridBtn = findViewById(R.id.cGrid);
        prefs = getSharedPreferences("canon", MODE_PRIVATE);
        info.setVisibility(View.GONE);

        String uuid = prefs.getString("uuid", null);
        if (uuid == null) {
            uuid = UUID.randomUUID().toString().toUpperCase(Locale.US);
            prefs.edit().putString("uuid", uuid).apply();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        mlock = wm.createMulticastLock("yicam-canon");
        mlock.setReferenceCounted(false);
        mlock.acquire();

        boolean tv = getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK);
        link = new CanonLink(uuid, tv ? "YiCam-TV" : CanonLink.NAME, this, this::savePhoto);
        store = new CanonStore(link);
        link.saveToPhone = prefs.getBoolean("save", true);
        speed = Math.min(SPEED_MS.length - 1, prefs.getInt("speed2", 0));
        showSave();
        cineBtn.setText(SPEED_LABEL[speed]);
        gridView.setVisibility(prefs.getBoolean("grid", false) ? View.VISIBLE : View.GONE);

        findViewById(R.id.cBack).setOnClickListener(v -> finish());
        saveBtn.setOnClickListener(v -> {
            link.saveToPhone = !link.saveToPhone;
            prefs.edit().putBoolean("save", link.saveToPhone).apply();
            showSave();
            note(link.saveToPhone ? "💾 כל תמונה תישמר גם במכשיר" : "💾 התמונות יישמרו רק בכרטיס");
        });
        shootBtn.setOnClickListener(v -> onShutter());
        timerBtn.setOnClickListener(v -> cycleTimer());
        flashBtn.setOnClickListener(v -> cycleFlash());
        cineBtn.setOnClickListener(v -> {
            speed = (speed + 1) % SPEED_MS.length;
            prefs.edit().putInt("speed2", speed).apply();
            cineBtn.setText(SPEED_LABEL[speed]);
            note(speed == 0 ? "🎬 גלישה: מחזיקים ▲▼ לבחור יעד, משחררים – העדשה גולשת אליו ברצף" : "🎬 צעדים: העדשה זזה צעד-צעד כל עוד מחזיקים");
        });
        intervalBtn.setOnClickListener(v -> {
            if (seriesOn) stopSeries();
            interval = (interval + 1) % INTERVAL_S.length;
            intervalBtn.setText(interval == 0 ? "⏲ סדרה: כבוי" : "⏲ כל " + INTERVAL_S[interval] + " שנ׳");
            if (interval > 0) note("⏲ לחיצה על ◉ מתחילה סדרה, לחיצה נוספת עוצרת");
        });
        gridBtn.setOnClickListener(v -> {
            boolean on = gridView.getVisibility() != View.VISIBLE;
            gridView.setVisibility(on ? View.VISIBLE : View.GONE);
            prefs.edit().putBoolean("grid", on).apply();
        });
        galBtn.setOnClickListener(v -> openGallery());
        holdToZoom(findViewById(R.id.zIn), +1);
        holdToZoom(findViewById(R.id.zOut), -1);
        zoomBar.setListener((z, done) -> {
            dragTarget = done ? -1 : z;
            if (done) goZoom(z);
        });
        setupGallery();
        link.start(prefs.getString("camIp", null));
        h.post(tick);
    }

    // ---------------------------------------------------------------- zoom
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (isLive) {
                int pos = link.zoomPos();
                zoomBar.set(pos, dragTarget >= 0 ? dragTarget : link.zoomMoving() ? link.zoomTarget() : -1, zoomMax);
                showInfo(pos);
            }
            h.postDelayed(this, 120);
        }
    };

    private void goZoom(int z) {
        if (SPEED_MS[speed] == 0) link.zoomTo(z);
        else link.zoomSmooth(z, SPEED_MS[speed]);
    }

    private int holdMs() { return SPEED_MS[speed]; }

    private int glideDir;
    private final Runnable glideTick = new Runnable() {
        @Override public void run() {
            if (glideDir == 0) return;
            int from = dragTarget >= 0 ? dragTarget : link.zoomPos();
            dragTarget = Math.max(0, Math.min(zoomMax, from + glideDir * Math.max(1, zoomMax / 60)));
            h.postDelayed(this, 50);
        }
    };

    /** Zoom control pressed (dir != 0) or released (dir == 0). */
    private void zoomKey(int dir) {
        if (SPEED_MS[speed] > 0) {                     // step mode: lens moves while held
            if (dir != 0) link.zoomHold(dir, holdMs()); else link.zoomRelease();
            return;
        }
        if (dir != 0) {                                // glide mode: choose the target while held
            if (glideDir == 0) { glideDir = dir; h.post(glideTick); }
            return;
        }
        glideDir = 0;
        h.removeCallbacks(glideTick);
        if (dragTarget >= 0) { link.zoomTo(dragTarget); dragTarget = -1; }
    }

    private void holdToZoom(View v, int dir) {
        v.setOnTouchListener((view, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) { view.setPressed(true); zoomKey(dir); }
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) { view.setPressed(false); zoomKey(0); }
            return true;
        });
    }

    // ---------------------------------------------------------------- shutter, timer, flash, series
    private void onShutter() {
        if (seriesOn) { stopSeries(); return; }
        if (INTERVAL_S[interval] > 0) {
            seriesOn = true;
            seriesShots = 0;
            shootBtn.setText("■");
            note("⏲ סדרה התחילה – צילום כל " + INTERVAL_S[interval] + " שנ׳");
        }
        shoot();
    }

    private void shoot() {
        shootBtn.setEnabled(seriesOn);
        Integer d = link.prop(0xD106);
        if (d != null && (d == 16 || d == 17)) note("⏱ מצלם בעוד " + (d == 16 ? 10 : 2) + " שנ׳…");
        link.shoot();
    }

    private final Runnable nextInSeries = () -> { if (seriesOn && isLive) shoot(); };

    private void stopSeries() {
        seriesOn = false;
        h.removeCallbacks(nextInSeries);
        shootBtn.setText("◉");
        shootBtn.setEnabled(true);
        note("⏲ הסדרה נעצרה אחרי " + seriesShots + " תמונות");
    }

    private void cycleTimer() {
        int[] opts = link.options(0xD106);
        if (opts.length < 2) opts = new int[]{0, 17, 16};
        Integer cur = link.prop(0xD106);
        int i = 0;
        for (int k = 0; k < opts.length; k++) if (cur != null && opts[k] == cur) i = k;
        int v = opts[(i + 1) % opts.length];
        link.setDrive(v);
        timerBtn.setText(driveLabel(v));
        note(v == 16 ? "⏱ טיימר 10 שניות" : v == 17 ? "⏱ טיימר 2 שניות" : "⏱ טיימר כבוי");
    }

    private static String driveLabel(Integer v) {
        if (v == null) return "⏱ כבוי";
        return v == 16 ? "⏱ 10 שנ׳" : v == 17 ? "⏱ 2 שנ׳" : v == 7 ? "⏱ רצף" : "⏱ כבוי";
    }

    private static String flashLabel(Integer v) {
        if (v == null) return "⚡ —";
        return v == 0 ? "⚡ כבוי" : v == 2 ? "⚡ מופעל" : "⚡ אוטו";
    }

    private void cycleFlash() {
        int[] opts = link.options(CanonLink.P_FLASH);
        if (opts.length < 2) {
            note("⚡ המצלמה מאפשרת כרגע רק " + flashLabel(link.prop(CanonLink.P_FLASH)).substring(2) + " – אם הפלאש סגור, הרימו אותו");
            return;
        }
        Integer cur = link.prop(CanonLink.P_FLASH);
        int i = 0;
        for (int k = 0; k < opts.length; k++) if (cur != null && opts[k] == cur) i = k;
        int v = opts[(i + 1) % opts.length];
        link.setProp(CanonLink.P_FLASH, v);
        flashBtn.setText(flashLabel(v));
    }

    private void showSave() { saveBtn.setText(link.saveToPhone ? "💾 כן" : "💾 לא"); }

    private void showInfo(int pos) {
        String bat = battery < 0 ? "" : "🔋 " + (battery >= 2 ? "מלאה" : battery == 1 ? "בינונית" : "חלשה") + "   ";
        String shots = shotsLeft < 0 ? "" : "📷 " + shotsLeft + "   ";
        info.setText(bat + shots + "🔍 " + (zoomMax > 0 ? (100 * pos / zoomMax) : 0) + "%" + (seriesOn ? "   ⏲ " + seriesShots : ""));
    }

    private final Runnable hideNote = () -> note.setVisibility(View.GONE);

    private void note(String text) {
        note.setText(text);
        note.setVisibility(View.VISIBLE);
        h.removeCallbacks(hideNote);
        h.postDelayed(hideNote, 3500);
    }

    // ---------------------------------------------------------------- keys (phone volume keys, TV remote)
    private boolean overlay() { return gal.getVisibility() == View.VISIBLE || viewer.getVisibility() == View.VISIBLE; }

    private static int zoomDir(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_VOLUME_UP: case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_ZOOM_IN: case KeyEvent.KEYCODE_PAGE_UP: return +1;
            case KeyEvent.KEYCODE_DPAD_DOWN: case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_ZOOM_OUT: case KeyEvent.KEYCODE_PAGE_DOWN: return -1;
            default: return 0;
        }
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (viewer.getVisibility() == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) { step(-1); return true; }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { step(+1); return true; }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) { if (viewing != null) queueDownload(viewing); return true; }
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                if (viewing != null && viewing.video) playVideo(viewing);
                return true;
            }
            return super.onKeyDown(code, e);
        }
        if (overlay() || !isLive) return super.onKeyDown(code, e);
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_CAMERA) {   // hardware shutter
            if (e.getRepeatCount() == 0 && shootBtn.isEnabled()) onShutter();
            return true;
        }
        int dir = zoomDir(code);
        if (dir != 0) {
            if (e.getRepeatCount() == 0) zoomKey(dir);
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (!overlay() && zoomDir(code) != 0) { zoomKey(0); return true; }
        if (!overlay() && (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_CAMERA)) return true;
        return super.onKeyUp(code, e);
    }

    @Override
    public void onBackPressed() {
        if (viewer.getVisibility() == View.VISIBLE) { closeViewer(); return; }
        if (gal.getVisibility() == View.VISIBLE) { gal.setVisibility(View.GONE); galBtn.requestFocus(); return; }
        super.onBackPressed();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) finish();   // leaving the screen always releases the camera
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        h.removeCallbacksAndMessages(null);
        link.stop();
        bg.shutdownNow();
        dl.shutdownNow();
        if (mlock.isHeld()) mlock.release();
    }

    // ---------------------------------------------------------------- CanonLink.Listener (worker thread)
    @Override
    public void onStatus(String text) {
        runOnUiThread(() -> {
            status.setText(text);
            status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
            if (text.isEmpty() && !isLive) {
                isLive = true;
                for (View v : new View[]{zoomBox, shootBtn, cineBtn, galBtn, info, timerBtn, flashBtn, intervalBtn, gridBtn})
                    v.setVisibility(View.VISIBLE);
                shootBtn.requestFocus();
                note("▲▼ להחזיק = יעד זום, לשחרר = גלישה · ◀ ▶ כפתורים · ◉ צילום");
                String ip = link.cameraIp();
                if (ip != null) prefs.edit().putString("camIp", ip).apply();
            }
        });
    }

    @Override
    public void onFrame(Bitmap frame) {
        runOnUiThread(() -> live.setImageBitmap(frame));
    }

    @Override
    public void onInfo(int bat, int shots, int z, int zMax) {
        runOnUiThread(() -> {
            zoomMax = zMax;
            zoom = z;
            battery = bat;
            shotsLeft = shots;
            timerBtn.setText(driveLabel(link.prop(0xD106)));
            flashBtn.setText(flashLabel(link.prop(CanonLink.P_FLASH)));
        });
    }

    @Override
    public void onShot(String name, boolean saved) {
        store.invalidate();
        runOnUiThread(() -> {
            if (seriesOn) {
                if (name != null) seriesShots++;
                note("⏲ " + seriesShots + " · " + (name == null ? "לא צולם" : name) + " · הבא בעוד " + INTERVAL_S[interval] + " שנ׳");
                h.postDelayed(nextInSeries, Math.max(500, INTERVAL_S[interval] * 1000L - 1500));
                return;
            }
            shootBtn.setEnabled(true);
            if (name == null) note("המצלמה לא צילמה (אולי לא נמצא פוקוס)");
            else note("✓ " + name + (saved ? " · נשמר גם במכשיר" : ""));
        });
    }

    @Override
    public void onClosed(String why) {
        runOnUiThread(() -> {
            if (closed || isFinishing()) return;
            closed = true;
            isLive = false;
            seriesOn = false;
            h.removeCallbacks(nextInSeries);
            for (View v : new View[]{zoomBox, shootBtn, cineBtn, galBtn, timerBtn, flashBtn, intervalBtn, gridBtn, gal})
                v.setVisibility(View.GONE);
            closeViewer();
            status.setVisibility(View.VISIBLE);
            status.setText((why.isEmpty() ? "החיבור הסתיים" : why) + "\n\nכדי להתחבר שוב: צאו מהמסך הזה ופתחו אותו מחדש.");
        });
    }

    /** Called on the worker thread with the full-size JPEG from the camera. */
    private boolean savePhoto(String name, byte[] jpeg) {
        try {
            Uri uri = newMedia(name, false);
            if (uri == null) return false;
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(jpeg);
            }
            finishMedia(uri, name);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private Uri newMedia(String name, boolean video) {
        ContentValues v = new ContentValues();
        ContentResolver cr = getContentResolver();
        if (video) {
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, name.toUpperCase(Locale.US).endsWith(".MOV") ? "video/quicktime" : "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Canon");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            return cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        }
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Canon");
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        return cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
    }

    private void finishMedia(Uri uri, String name) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, v, null, null);
        prefs.edit().putString("dl:" + name, uri.toString()).apply();
    }

    private Uri localUri(CanonStore.Item it) {
        String u = prefs.getString("dl:" + it.name, null);
        if (u == null) return null;
        Uri uri = Uri.parse(u);
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            return in != null ? uri : null;
        } catch (Exception e) {
            prefs.edit().remove("dl:" + it.name).apply();       // deleted from the gallery since
            return null;
        }
    }

    // ---------------------------------------------------------------- gallery
    private void setupGallery() {
        gal = findViewById(R.id.gal);
        viewer = findViewById(R.id.viewer);
        gFolder = findViewById(R.id.gFolder);
        gState = findViewById(R.id.gState);
        grid = findViewById(R.id.gGrid);
        vMsg = findViewById(R.id.vMsg);
        vImg = findViewById(R.id.vImg);
        vVid = findViewById(R.id.vVid);
        vDl = findViewById(R.id.vDl);
        vPlay = findViewById(R.id.vPlay);
        adapter = new GalleryAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, v, pos, id) -> openViewer(pos));
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView v, int s) { }
            @Override public void onScroll(AbsListView v, int first, int visible, int total) {
                if (total > 0 && first + visible >= total - 6) loadMore();
            }
        });
        findViewById(R.id.gClose).setOnClickListener(v -> { gal.setVisibility(View.GONE); galBtn.requestFocus(); });
        findViewById(R.id.gNewer).setOnClickListener(v -> switchFolder(-1));
        findViewById(R.id.gOlder).setOnClickListener(v -> switchFolder(+1));
        findViewById(R.id.gAll).setOnClickListener(v -> downloadFolder());
        findViewById(R.id.vClose).setOnClickListener(v -> closeViewer());
        findViewById(R.id.vPrev).setOnClickListener(v -> step(-1));
        findViewById(R.id.vNext).setOnClickListener(v -> step(+1));
        vDl.setOnClickListener(v -> { if (viewing != null) queueDownload(viewing); });
        vPlay.setOnClickListener(v -> { if (viewing != null) playVideo(viewing); });
        GestureDetector swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (a == null || Math.abs(vx) < Math.abs(vy) || Math.abs(b.getX() - a.getX()) < dp(40)) return false;
                step(b.getX() < a.getX() ? +1 : -1);                    // swipe left = next
                return true;
            }
        });
        vImg.setOnTouchListener((v, e) -> swipe.onTouchEvent(e));
    }

    private void openGallery() {
        gal.setVisibility(View.VISIBLE);
        findViewById(R.id.gClose).requestFocus();
        if (folders.isEmpty()) {
            gFolder.setText("טוען…");
            bg.execute(() -> {
                try {
                    List<CanonStore.Item> fs = store.folders();
                    runOnUiThread(() -> {
                        folders.clear();
                        folders.addAll(fs);
                        folderIdx = 0;
                        if (fs.isEmpty()) gFolder.setText("אין תיקיות בכרטיס");
                        else loadFolder();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> gFolder.setText("שגיאה בקריאת הכרטיס"));
                }
            });
        } else {
            store.invalidate();
            loadFolder();                                  // refresh: new shots appear on top
        }
    }

    private void switchFolder(int d) {
        if (folders.isEmpty()) return;
        int n = folderIdx + d;
        if (n < 0 || n >= folders.size()) return;
        folderIdx = n;
        loadFolder();
    }

    private void loadFolder() {
        items.clear();
        folderTotal = 0;
        adapter.notifyDataSetChanged();
        CanonStore.Item f = folders.get(folderIdx);
        gFolder.setText("📁 " + f.name + "  (" + (folderIdx + 1) + "/" + folders.size() + ")");
        loading = false;
        loadMore();
    }

    private void loadMore() {
        if (loading || folders.isEmpty() || (folderTotal > 0 && items.size() >= folderTotal)) return;
        loading = true;
        CanonStore.Item f = folders.get(folderIdx);
        int off = items.size();
        bg.execute(() -> {
            try {
                int[] total = new int[1];
                List<CanonStore.Item> page = store.files(f, off, 48, total);
                runOnUiThread(() -> {
                    if (folders.isEmpty() || folders.get(folderIdx) != f) return;
                    folderTotal = total[0];
                    items.addAll(page);
                    adapter.notifyDataSetChanged();
                    loading = false;
                    showQueue();
                    if (viewer.getVisibility() == View.VISIBLE && viewIdx + 1 < items.size() && pendingNext) {
                        pendingNext = false;
                        openViewer(viewIdx + 1);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> { loading = false; gState.setText("שגיאה: " + e.getMessage()); });
            }
        });
    }

    private boolean pendingNext;

    private void downloadFolder() {
        if (folders.isEmpty()) return;
        CanonStore.Item f = folders.get(folderIdx);
        gState.setText("מכין רשימה…");
        bg.execute(() -> {
            try {
                int[] total = new int[1];
                List<CanonStore.Item> all = store.files(f, 0, 100000, total);
                runOnUiThread(() -> {
                    int n = 0;
                    for (CanonStore.Item it : all) if (localUri(it) == null) { queueDownload(it); n++; }
                    gState.setText(n == 0 ? "כל הקבצים בתיקייה כבר הורדו" : n + " קבצים בתור להורדה");
                });
            } catch (Exception e) {
                runOnUiThread(() -> gState.setText("שגיאה: " + e.getMessage()));
            }
        });
    }

    private void queueDownload(CanonStore.Item it) {
        if (queued.contains(it.name) || it.name.equals(dlNow)) return;
        if (localUri(it) != null) { viewerMsg("✓ כבר שמור במכשיר"); return; }
        queued.add(it.name);
        showQueue();
        viewerMsg("⬇ נכנס לתור ההורדה");
        dl.execute(() -> {
            runOnUiThread(() -> queued.remove(it.name));
            dlNow = it.name;
            Uri uri = null;
            try {
                uri = newMedia(it.name, it.video);
                if (uri == null) throw new Exception("אין מקום שמירה");
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    store.download(it, out, (done, total) -> runOnUiThread(() -> showProgress(it.name, done, total)));
                }
                finishMedia(uri, it.name);
                runOnUiThread(() -> {
                    gState.setText("✓ " + it.name + " נשמר ב" + (it.video ? "Movies/Canon" : "Pictures/Canon"));
                    adapter.notifyDataSetChanged();
                    if (viewing == it) { showViewerButtons(); viewerMsg("✓ נשמר במכשיר"); }
                });
            } catch (Exception e) {
                if (uri != null) getContentResolver().delete(uri, null, null);
                runOnUiThread(() -> gState.setText("ההורדה של " + it.name + " נכשלה"));
            } finally {
                dlNow = "";
                runOnUiThread(this::showQueue);
            }
        });
    }

    private void showProgress(String name, long done, long total) {
        String t = "⬇ " + name + " " + (100 * done / Math.max(1, total)) + "%" + (queued.isEmpty() ? "" : "  (+" + queued.size() + " בתור)");
        gState.setText(t);
        if (viewing != null && viewing.name.equals(name)) vMsg.setText(t);
    }

    private void showQueue() {
        if (dlNow.isEmpty() && !queued.isEmpty()) gState.setText("⬇ " + queued.size() + " בתור");
        else if (dlNow.isEmpty() && folderTotal > 0 && !gState.getText().toString().startsWith("✓")) gState.setText(folderTotal + " קבצים");
    }

    private void step(int d) {
        int n = viewIdx + d;
        if (n < 0) return;
        if (n >= items.size()) {
            if (items.size() < folderTotal) { pendingNext = true; loadMore(); viewerMsg("טוען…"); }
            else viewerMsg("זו התמונה האחרונה בתיקייה");
            return;
        }
        openViewer(n);
    }

    private void viewerMsg(String t) {
        if (viewer.getVisibility() == View.VISIBLE) vMsg.setText(t);
    }

    private void openViewer(int idx) {
        CanonStore.Item it = items.get(idx);
        viewIdx = idx;
        viewing = it;
        grid.setSelection(idx);
        viewer.setVisibility(View.VISIBLE);
        vVid.stopPlayback();
        vVid.setVisibility(View.GONE);
        vImg.setVisibility(View.VISIBLE);
        vImg.setImageBitmap(thumbs.get(it.handle));
        vMsg.setText((idx + 1) + "/" + folderTotal + "   " + it.label().replace("\n", "   "));
        showViewerButtons();
        viewer.requestFocus();
        if (it.video) return;                             // videos: thumbnail until downloaded, then ▶
        Uri local = localUri(it);
        bg.execute(() -> {
            if (viewing != it) return;                    // user already moved on
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 2;
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap bm;
                if (local != null) {
                    try (InputStream in = getContentResolver().openInputStream(local)) { bm = BitmapFactory.decodeStream(in, null, o); }
                } else {
                    byte[] d = store.object(it.handle);
                    bm = d == null ? null : BitmapFactory.decodeByteArray(d, 0, d.length, o);
                }
                Bitmap fbm = bm;
                runOnUiThread(() -> { if (viewing == it && fbm != null) vImg.setImageBitmap(fbm); });
            } catch (Exception e) {
                runOnUiThread(() -> { if (viewing == it) vMsg.setText("לא הצלחתי לטעון את התמונה"); });
            }
        });
    }

    private void showViewerButtons() {
        if (viewing == null) return;
        boolean have = localUri(viewing) != null;
        vDl.setVisibility(have ? View.GONE : View.VISIBLE);
        vPlay.setVisibility(viewing.video && have ? View.VISIBLE : View.GONE);
    }

    private void playVideo(CanonStore.Item it) {
        Uri u = localUri(it);
        if (u == null) { viewerMsg("🎬 סרטון – קודם מורידים (⬇ / ▼), ואז ▶"); return; }
        vImg.setVisibility(View.GONE);
        vVid.setVisibility(View.VISIBLE);
        vVid.setVideoURI(u);
        vVid.setOnPreparedListener(mp -> vVid.start());
    }

    private void closeViewer() {
        if (viewer == null) return;
        vVid.stopPlayback();
        vVid.setVisibility(View.GONE);
        viewer.setVisibility(View.GONE);
        viewing = null;
        if (gal.getVisibility() == View.VISIBLE) grid.requestFocus();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private final class GalleryAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return items.get(i).handle; }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            LinearLayout box;
            ImageView img;
            TextView txt;
            if (cv == null) {
                box = new LinearLayout(CanonActivity.this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(dp(4), dp(4), dp(4), dp(4));
                img = new ImageView(CanonActivity.this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                img.setBackgroundColor(0xff0b0f13);
                box.addView(img, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110)));
                txt = new TextView(CanonActivity.this);
                txt.setTextColor(0xffffffff);
                txt.setTextSize(11);
                txt.setGravity(Gravity.START);
                txt.setMaxLines(2);
                box.addView(txt);
            } else {
                box = (LinearLayout) cv;
                img = (ImageView) box.getChildAt(0);
                txt = (TextView) box.getChildAt(1);
            }
            CanonStore.Item it = items.get(pos);
            boolean have = prefs.contains("dl:" + it.name);
            txt.setText((have ? "✓ " : "") + it.label());
            img.setTag(it.handle);
            Bitmap t = thumbs.get(it.handle);
            img.setImageBitmap(t);
            if (t == null && thumbPending.add(it.handle)) {
                bg.execute(() -> {
                    try {
                        byte[] d = store.thumb(it.handle);
                        Bitmap bm = d == null ? null : BitmapFactory.decodeByteArray(d, 0, d.length);
                        if (bm == null) return;
                        thumbs.put(it.handle, bm);
                        runOnUiThread(() -> { if (Integer.valueOf(it.handle).equals(img.getTag())) img.setImageBitmap(bm); });
                    } catch (Exception ignored) {
                    } finally {
                        thumbPending.remove(it.handle);
                    }
                });
            }
            return box;
        }
    }
}
