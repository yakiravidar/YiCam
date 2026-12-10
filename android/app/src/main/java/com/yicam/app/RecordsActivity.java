package com.yicam.app;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.ui.PlayerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The camera's own motion clips on its SD card: pick an hour, then a clip. Clips play on, one after another. */
@OptIn(markerClass = UnstableApi.class)
public class RecordsActivity extends Activity {
    private static final String TAG = "YiCam";
    private static final String BACK = "⬅  חזרה לרשימת השעות";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Cam cam;
    private ListView list;
    private TextView empty, title;
    private PlayerView view;
    private ExoPlayer player;

    private final List<String[]> hours = new ArrayList<>();   // {dirname, label}
    private final List<String[]> clips = new ArrayList<>();   // {filename, label}, newest first
    private String openHour = null;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_records);
        list = findViewById(R.id.list);
        empty = findViewById(R.id.empty);
        title = findViewById(R.id.title);
        view = findViewById(R.id.player);
        cam = Cam.load(this);
        list.setOnItemClickListener((p, v, pos, id) -> onPick(pos));
    }

    @Override
    protected void onStart() {
        super.onStart();
        Ui.immersive(this);
        player = new ExoPlayer.Builder(this).build();
        view.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException e) {
                Log.w(TAG, "clip error", e);
                Ui.toast(RecordsActivity.this, "לא ניתן לנגן את הקטע: " + Ui.why(e));
            }
        });
        if (openHour == null) loadHours();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) {
            player.release();
            player = null;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Ui.immersive(this);
    }

    @Override
    public void onBackPressed() {
        if (openHour != null) showHours();
        else super.onBackPressed();
    }

    private void loadHours() {
        empty.setText("טוען…");
        empty.setVisibility(View.VISIBLE);
        io.execute(() -> {
            try {
                JSONArray recs = new JSONObject(cam.getText("cgi-bin/eventsdir.sh")).optJSONArray("records");
                List<String[]> out = new ArrayList<>();
                Pattern p = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2}).*?(\\d{2}:\\d{2})");
                for (int i = 0; recs != null && i < recs.length(); i++) {
                    JSONObject r = recs.getJSONObject(i);
                    String dir = r.optString("dirname");
                    Matcher m = p.matcher(r.optString("datetime"));
                    if (dir.isEmpty() || !m.find()) continue;
                    if (Integer.parseInt(m.group(1)) < 2021) continue;   // clock not set yet: junk
                    out.add(new String[]{dir, m.group(3) + "/" + m.group(2) + "   " + m.group(4)});
                }
                runOnUiThread(() -> {
                    hours.clear();
                    hours.addAll(out);
                    showHours();
                });
            } catch (Exception e) {
                Log.w(TAG, "hours", e);
                runOnUiThread(() -> empty.setText(Ui.why(e)));
            }
        });
    }

    private void showHours() {
        openHour = null;
        title.setText("הקלטות מכרטיס המצלמה");
        List<String> labels = new ArrayList<>();
        for (String[] hh : hours) labels.add(hh[1]);
        setItems(labels);
        empty.setText(hours.isEmpty() ? "אין הקלטות בכרטיס.\nהמצלמה שומרת קטע כשיש תנועה." : "");
        empty.setVisibility(hours.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void loadClips(String dir, String label) {
        openHour = dir;
        title.setText(label);
        setItems(Collections.singletonList(BACK));
        empty.setText("טוען…");
        empty.setVisibility(View.VISIBLE);
        io.execute(() -> {
            try {
                JSONArray recs = new JSONObject(cam.getText("cgi-bin/eventsfile.sh?dirname=" + dir)).optJSONArray("records");
                List<String[]> out = new ArrayList<>();
                Pattern p = Pattern.compile("(\\d{2}:\\d{2})");
                for (int i = 0; recs != null && i < recs.length(); i++) {
                    JSONObject r = recs.getJSONObject(i);
                    String f = r.optString("filename");
                    if (!f.endsWith(".mp4")) continue;
                    Matcher m = p.matcher(r.optString("time"));
                    out.add(new String[]{f, "▶  " + (m.find() ? m.group(1) : f)});
                }
                runOnUiThread(() -> {
                    if (!dir.equals(openHour)) return;
                    clips.clear();
                    clips.addAll(out);
                    List<String> labels = new ArrayList<>();
                    labels.add(BACK);
                    for (String[] c : clips) labels.add(c[1]);
                    setItems(labels);
                    empty.setVisibility(clips.isEmpty() ? View.VISIBLE : View.GONE);
                    empty.setText("אין קטעים בשעה הזו");
                    if (!clips.isEmpty()) list.setSelectionFromTop(1, Math.round(56 * getResources().getDisplayMetrics().density));
                });
            } catch (Exception e) {
                Log.w(TAG, "clips", e);
                runOnUiThread(() -> empty.setText(Ui.why(e)));
            }
        });
    }

    private void onPick(int pos) {
        if (openHour == null) {
            if (pos < hours.size()) loadClips(hours.get(pos)[0], hours.get(pos)[1]);
            return;
        }
        if (pos == 0) {
            showHours();
            return;
        }
        play(pos - 1);
    }

    /** Plays the chosen clip and then the later ones in this hour. */
    private void play(int index) {
        if (player == null) return;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(10000)
                .setReadTimeoutMs(15000)
                .setDefaultRequestProperties(Collections.singletonMap("Authorization", cam.auth()));
        // The camera's clips carry odd edit lists that crash the default MP4 parser.
        DefaultExtractorsFactory ex = new DefaultExtractorsFactory()
                .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS);
        ProgressiveMediaSource.Factory f = new ProgressiveMediaSource.Factory(http, ex);
        List<MediaSource> queue = new ArrayList<>();
        for (int i = index; i >= 0; i--) {   // list is newest first, so later clips are above
            String url = cam.httpUrl("record/" + openHour + "/" + clips.get(i)[0]);
            queue.add(f.createMediaSource(MediaItem.fromUri(url)));
        }
        player.setMediaSources(queue);
        player.prepare();
        player.setVolume(1f);
        player.play();
    }

    private void setItems(List<String> labels) {
        ArrayAdapter<String> a = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            @Override
            public View getView(int position, View convert, android.view.ViewGroup parent) {
                TextView t = (TextView) super.getView(position, convert, parent);
                t.setTextColor(0xffffffff);
                t.setTextSize(17);
                return t;
            }
        };
        list.setAdapter(a);
        list.requestFocus();
    }
}
