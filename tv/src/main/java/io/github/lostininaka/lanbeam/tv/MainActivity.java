package io.github.lostininaka.lanbeam.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.lostininaka.lanbeam.core.LanDiscovery;
import io.github.lostininaka.lanbeam.core.ShareItem;

/**
 * TV receiver screen: listens for LANBeam single-file HTTP broadcasts from Phone or Mac and opens
 * the selected stream in Next Player, Just Player, NOVA, VLC, or any installed video player.
 */
public final class MainActivity extends Activity {
    private static final String PREFS = "lanbeam_tv";
    private static final String KEY_PLAYER_PKG = "preferred_player_pkg";
    private static final String PKG_NEXT = "dev.anilbeesetti.nextplayer";
    private static final String PKG_JUST = "com.brouken.player";
    private static final String PKG_NOVA = "org.courville.nova";
    private static final String PKG_VLC = "org.videolan.vlc";
    private static final String FILE_AUTHORITY = "io.github.lostininaka.lanbeam.tv.fileprovider";
    private static final long STALE_MS = 6500L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, ShareItem> activeMap = new LinkedHashMap<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private RecyclerView shareList;
    private View emptyState;
    private TextView ipStatus;
    private TextView btnScan;
    private TextView btnPlayerPref;
    private ShareAdapter adapter;
    private LanDiscovery.Receiver receiver;
    private SharedPreferences prefs;

    private SoundPool soundPool;
    private int navSoundId;
    private int selectSoundId;
    private long lastDpadAt;
    private long lastMoveSoundAt;
    private boolean userFocusedTop;
    private boolean pendingFocusFirst;

    private final Runnable expiryTick = new Runnable() {
        @Override
        public void run() {
            pruneStale();
            main.postDelayed(this, 2000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        ipStatus = findViewById(R.id.ipStatus);
        btnScan = findViewById(R.id.btnScan);
        btnPlayerPref = findViewById(R.id.btnPlayerPref);
        shareList = findViewById(R.id.shareList);
        emptyState = findViewById(R.id.emptyState);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        soundPool = new SoundPool.Builder().setMaxStreams(3).setAudioAttributes(attrs).build();
        navSoundId = soundPool.load(this, R.raw.sfx_nav, 1);
        selectSoundId = soundPool.load(this, R.raw.sfx_select, 1);

        adapter = new ShareAdapter(this::onShareClicked, () -> {
            userFocusedTop = false;
            onFocusAudio();
        });
        shareList.setLayoutManager(new LinearLayoutManager(this));
        shareList.setAdapter(adapter);
        shareList.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                if (pendingFocusFirst && (shareList.getChildAdapterPosition(view) == 0
                        || shareList.indexOfChild(view) == 0)) {
                    pendingFocusFirst = false;
                    view.post(() -> {
                        if (!userFocusedTop && view.isAttachedToWindow()) {
                            view.requestFocus();
                        }
                    });
                }
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {}
        });

        String ip = LanDiscovery.localIpv4Address();
        if (ip != null && !ip.isEmpty()) {
            ipStatus.setText("Ready on Wi-Fi (" + ip + ") · Zero copy pull-streaming");
        }

        btnScan.setOnClickListener(v -> {
            playSelect();
            if (receiver != null) receiver.probe();
            Toast.makeText(this, "Scanning local Wi-Fi...", Toast.LENGTH_SHORT).show();
        });
        btnPlayerPref.setOnClickListener(v -> {
            playSelect();
            cyclePlayerPref();
        });
        for (View pill : new View[]{btnScan, btnPlayerPref}) {
            pill.setOnFocusChangeListener((v, focused) -> {
                v.animate().scaleX(focused ? 1.045f : 1f).scaleY(focused ? 1.045f : 1f)
                        .setDuration(130).start();
                if (focused) {
                    if (v == btnPlayerPref) userFocusedTop = true;
                    onFocusAudio();
                }
            });
        }
        updatePlayerButton();

        receiver = new LanDiscovery.Receiver(this, new LanDiscovery.Receiver.Callback() {
            @Override
            public void onShareSeen(ShareItem item) {
                main.post(() -> {
                    ShareItem prev = activeMap.put(item.id, item);
                    if (prev == null || !sameShareContent(prev, item)) {
                        refreshList();
                    }
                });
            }

            @Override
            public void onShareGone(String id) {
                main.post(() -> {
                    if (activeMap.remove(id) != null) refreshList();
                });
            }
        });
        refreshList();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (receiver != null) receiver.start();
        main.removeCallbacks(expiryTick);
        main.postDelayed(expiryTick, 2000L);
    }

    @Override
    protected void onStop() {
        super.onStop();
        main.removeCallbacks(expiryTick);
        if (receiver != null) receiver.stop();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (soundPool != null) {
            soundPool.release();
            soundPool = null;
        }
        io.shutdownNow();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                lastDpadAt = SystemClock.uptimeMillis();
                if (code == KeyEvent.KEYCODE_DPAD_UP) userFocusedTop = true;
                else if (code == KeyEvent.KEYCODE_DPAD_DOWN) userFocusedTop = false;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void onFocusAudio() {
        if (soundPool == null || lastDpadAt == 0 || lastMoveSoundAt == lastDpadAt) return;
        if (SystemClock.uptimeMillis() - lastDpadAt > 260L) return;
        lastMoveSoundAt = lastDpadAt;
        soundPool.play(navSoundId, 0.30f, 0.30f, 1, 0, 1f);
    }

    private void playSelect() {
        if (soundPool != null) soundPool.play(selectSoundId, 0.34f, 0.34f, 2, 0, 1f);
    }

    private void pruneStale() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, ShareItem> e : activeMap.entrySet()) {
            if (now - e.getValue().lastSeenMs > STALE_MS) {
                stale.add(e.getKey());
            }
        }
        for (String id : stale) {
            activeMap.remove(id);
            changed = true;
        }
        if (changed) refreshList();
    }

    private static boolean sameShareContent(ShareItem a, ShareItem b) {
        return Objects.equals(a.id, b.id)
                && Objects.equals(a.url, b.url)
                && Objects.equals(a.fileName, b.fileName)
                && a.fileSize == b.fileSize
                && Objects.equals(a.mimeType, b.mimeType)
                && Objects.equals(a.deviceName, b.deviceName)
                && Objects.equals(a.platform, b.platform)
                && Objects.equals(a.subUrl, b.subUrl)
                && Objects.equals(a.subName, b.subName);
    }

    private void refreshList() {
        List<ShareItem> list = new ArrayList<>(activeMap.values());
        Collections.reverse(list);
        adapter.setItems(list);
        boolean empty = list.isEmpty();
        emptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
        shareList.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (!empty) {
            if (!userFocusedTop && !shareList.hasFocus()) {
                View first = shareList.getChildAt(0);
                if (first != null && first.isAttachedToWindow()) {
                    pendingFocusFirst = false;
                    first.requestFocus();
                } else {
                    pendingFocusFirst = true;
                    shareList.post(() -> {
                        if (pendingFocusFirst && !userFocusedTop) {
                            View v0 = shareList.getChildAt(0);
                            if (v0 != null) {
                                pendingFocusFirst = false;
                                v0.requestFocus();
                            }
                        }
                    });
                }
            }
        } else {
            userFocusedTop = false;
            pendingFocusFirst = false;
            if (getCurrentFocus() == null) {
                btnScan.requestFocus();
            }
        }
    }

    private List<String> installedCandidates() {
        List<String> out = new ArrayList<>();
        out.add("");
        for (String pkg : new String[]{PKG_NEXT, PKG_JUST, PKG_NOVA, PKG_VLC}) {
            if (isPackageInstalled(pkg)) out.add(pkg);
        }
        return out;
    }

    private void cyclePlayerPref() {
        List<String> choices = installedCandidates();
        String cur = prefs.getString(KEY_PLAYER_PKG, "");
        int idx = choices.indexOf(cur);
        String next = choices.get((idx + 1) % choices.size());
        prefs.edit().putString(KEY_PLAYER_PKG, next).apply();
        updatePlayerButton();
    }

    private void updatePlayerButton() {
        String cur = prefs.getString(KEY_PLAYER_PKG, "");
        if (PKG_NEXT.equals(cur) && isPackageInstalled(PKG_NEXT)) {
            btnPlayerPref.setText(getString(R.string.player_mode_custom, "Next Player"));
        } else if (PKG_JUST.equals(cur) && isPackageInstalled(PKG_JUST)) {
            btnPlayerPref.setText(R.string.player_mode_just);
        } else if (PKG_NOVA.equals(cur) && isPackageInstalled(PKG_NOVA)) {
            btnPlayerPref.setText(getString(R.string.player_mode_custom, "NOVA"));
        } else if (PKG_VLC.equals(cur) && isPackageInstalled(PKG_VLC)) {
            btnPlayerPref.setText(getString(R.string.player_mode_custom, "VLC"));
        } else {
            if (!cur.isEmpty()) prefs.edit().putString(KEY_PLAYER_PKG, "").apply();
            btnPlayerPref.setText(R.string.player_mode_ask);
        }
    }

    private void onShareClicked(ShareItem item) {
        playSelect();
        String preferred = prefs.getString(KEY_PLAYER_PKG, "");
        if (!preferred.isEmpty() && isPackageInstalled(preferred)) {
            prepareAndOpen(item, preferred);
            return;
        }
        showPlayerChooser(item);
    }

    private void showPlayerChooser(ShareItem item) {
        PackageManager pm = getPackageManager();
        Intent probe = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse(item.url), item.mimeType);
        List<ResolveInfo> matches = pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY);
        List<String> pkgs = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (ResolveInfo ri : matches) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg.contains("frameworkpackagestubs")) continue;
            if (!pkgs.contains(pkg)) {
                pkgs.add(pkg);
                labels.add(ri.loadLabel(pm).toString());
            }
        }
        if (pkgs.isEmpty()) {
            Toast.makeText(this, R.string.no_player, Toast.LENGTH_SHORT).show();
            return;
        }
        if (pkgs.size() == 1) {
            prepareAndOpen(item, pkgs.get(0));
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.choose_player)
                .setItems(labels.toArray(new String[0]), (d, which) -> prepareAndOpen(item, pkgs.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void prepareAndOpen(ShareItem item, String targetPkg) {
        if (!item.hasSubtitle() || PKG_NEXT.equals(targetPkg)) {
            openPlayer(item, targetPkg, item.hasSubtitle() ? Uri.parse(item.subUrl) : null);
            return;
        }
        io.execute(() -> {
            Uri localSub = cacheSubtitle(item);
            main.post(() -> openPlayer(item, targetPkg, localSub));
        });
    }

    private Uri cacheSubtitle(ShareItem item) {
        HttpURLConnection conn = null;
        try {
            File dir = new File(getCacheDir(), "subs");
            if (!dir.exists()) dir.mkdirs();
            String safeName = item.subName.replaceAll("[^a-zA-Z0-9._-]", "_");
            if (safeName.isEmpty()) safeName = "subtitle.srt";
            File outFile = new File(dir, safeName);
            URL u = new URL(item.subUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(outFile)) {
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 4 * 1024 * 1024) break;
                    fos.write(buf, 0, n);
                }
            }
            return FileProvider.getUriForFile(this, FILE_AUTHORITY, outFile);
        } catch (Exception e) {
            return Uri.parse(item.subUrl);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void openPlayer(ShareItem item, String targetPkg, Uri subUri) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(Uri.parse(item.url), item.mimeType);
        intent.setPackage(targetPkg);
        intent.putExtra("title", item.fileName);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        if (subUri != null) {
            if ("content".equals(subUri.getScheme())) {
                grantUriPermission(targetPkg, subUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                intent.setClipData(ClipData.newRawUri("subtitle", subUri));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            if (PKG_NEXT.equals(targetPkg)) {
                intent.putExtra("subs", new Uri[]{subUri});
                intent.putExtra("subs.name", new String[]{item.subName});
                intent.putExtra("subs.filename", new String[]{item.subName});
                intent.putExtra("subs.enable", new Uri[]{subUri});
            } else {
                intent.putExtra("subs", new Parcelable[]{subUri});
                intent.putExtra("subs.name", new String[]{item.subName});
                intent.putExtra("subs.filename", new String[]{item.subName});
                intent.putExtra("subs.enable", new boolean[]{true});
                if (PKG_JUST.equals(targetPkg)) {
                    Toast.makeText(this, getString(R.string.sub_note, item.subName), Toast.LENGTH_LONG).show();
                }
            }
        }
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, R.string.no_player, Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static final class ShareAdapter extends RecyclerView.Adapter<ShareAdapter.VH> {
        interface OnClick { void click(ShareItem item); }

        private final List<ShareItem> items = new ArrayList<>();
        private final OnClick onClick;
        private final Runnable onFocus;

        ShareAdapter(OnClick onClick, Runnable onFocus) {
            this.onClick = onClick;
            this.onFocus = onFocus;
        }

        void setItems(List<ShareItem> next) {
            items.clear();
            items.addAll(next);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_share, parent, false);
            return new VH(v, onFocus);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            ShareItem item = items.get(pos);
            h.platformBadge.setText("mac".equalsIgnoreCase(item.platform) ? "MAC" : "PHONE");
            h.deviceLabel.setText("From " + item.deviceName);
            h.subBadge.setVisibility(item.hasSubtitle() ? View.VISIBLE : View.GONE);
            h.fileName.setText(item.fileName);
            String size = item.formattedSize();
            Uri parsed = Uri.parse(item.url);
            String host = parsed.getHost() != null ? parsed.getHost() : "";
            h.metaLine.setText((size.isEmpty() ? "" : size + " · ") + host + ":" + parsed.getPort()
                    + (item.hasSubtitle() ? " · " + item.subName : ""));
            h.itemView.setOnClickListener(v -> onClick.click(item));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        static final class VH extends RecyclerView.ViewHolder {
            final TextView platformBadge, deviceLabel, subBadge, fileName, metaLine;

            VH(View v, Runnable onFocus) {
                super(v);
                platformBadge = v.findViewById(R.id.platformBadge);
                deviceLabel = v.findViewById(R.id.deviceLabel);
                subBadge = v.findViewById(R.id.subBadge);
                fileName = v.findViewById(R.id.fileName);
                metaLine = v.findViewById(R.id.metaLine);
                v.setOnFocusChangeListener((view, focused) -> {
                    view.animate().scaleX(focused ? 1.028f : 1f).scaleY(focused ? 1.028f : 1f)
                            .translationZ(focused ? 6f : 0f)
                            .setDuration(focused ? 150 : 100)
                            .setInterpolator(new DecelerateInterpolator(1.5f)).start();
                    if (focused && onFocus != null) onFocus.run();
                });
            }
        }
    }
}
