package io.github.lostininaka.lanbeam.phone;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.Size;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.lostininaka.lanbeam.core.LanDiscovery;
import io.github.lostininaka.lanbeam.core.ShareItem;

/**
 * Single-video visual picker & Wi-Fi pull-streamer for Android phones.
 * Combines 1-tap clickable folder chips, vertical 16:9 thumbnail rows for full filename readability,
 * automatic .srt/.ass subtitle matching, and a slim bottom control dock.
 */
public final class MainActivity extends Activity implements BeamService.StateListener {
    private static final int REQ_VIDEO = 101;
    private static final int REQ_SUB = 102;
    private static final int REQ_PERMS = 103;
    private static final String ALL_FOLDER = "__ALL__";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbs = Executors.newFixedThreadPool(3);
    private final List<MediaVideo> allVideos = new ArrayList<>();
    private final List<FolderItem> folders = new ArrayList<>();

    private LruCache<Long, Bitmap> thumbCache;

    private Uri pickedVideo;
    private String pickedVideoName;
    private Uri pickedSub;
    private String pickedSubName;

    private String selectedFolder = ALL_FOLDER;
    private String searchQuery = "";
    private ShareItem latestLive;
    private int latestClients;

    private View heroDock;
    private TextView statusTitle;
    private TextView statusSub;
    private TextView statusStream;
    private TextView btnPickSub;
    private TextView btnClearSub;
    private TextView btnStart;
    private TextView btnStop;
    private View permCard;
    private View filterControls;
    private EditText searchInput;
    private View btnClearSearch;
    private TextView emptyVideos;
    private FolderAdapter folderAdapter;
    private VideoAdapter videoAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        int cacheKb = (int) Math.min(24 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 8L);
        thumbCache = new LruCache<Long, Bitmap>(Math.max(4096, cacheKb)) {
            @Override
            protected int sizeOf(Long key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };

        heroDock = findViewById(R.id.heroDock);
        statusTitle = findViewById(R.id.statusTitle);
        statusSub = findViewById(R.id.statusSub);
        statusStream = findViewById(R.id.statusStream);
        btnPickSub = findViewById(R.id.btnPickSub);
        btnClearSub = findViewById(R.id.btnClearSub);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        permCard = findViewById(R.id.permCard);
        filterControls = findViewById(R.id.filterControls);
        searchInput = findViewById(R.id.searchInput);
        btnClearSearch = findViewById(R.id.btnClearSearch);
        emptyVideos = findViewById(R.id.emptyVideos);

        findViewById(R.id.btnBrowseFiles).setOnClickListener(v -> openVideoDocumentPicker());
        findViewById(R.id.btnGrantMedia).setOnClickListener(v -> requestPermissionsFlow(true));
        btnPickSub.setOnClickListener(v -> openSubtitleDocumentPicker());
        btnClearSub.setOnClickListener(v -> {
            pickedSub = null;
            pickedSubName = null;
            renderDock();
        });
        btnStart.setOnClickListener(v -> startBeaming());
        btnStop.setOnClickListener(v -> stopService(new Intent(this, BeamService.class)));
        btnClearSearch.setOnClickListener(v -> searchInput.setText(""));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                searchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                btnClearSearch.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                applyFilter();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        RecyclerView chipRv = findViewById(R.id.folderChips);
        folderAdapter = new FolderAdapter(folderKey -> {
            selectedFolder = folderKey;
            applyFilter();
        });
        chipRv.setLayoutManager(new LinearLayoutManager(this, RecyclerView.HORIZONTAL, false));
        chipRv.setAdapter(folderAdapter);

        RecyclerView listRv = findViewById(R.id.videoList);
        videoAdapter = new VideoAdapter();
        listRv.setLayoutManager(new LinearLayoutManager(this));
        listRv.setAdapter(videoAdapter);

        requestPermissionsFlow(false);
        handleShareIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        BeamService.setListener(this);
        refreshGalleryVisibility();
    }

    @Override
    protected void onStop() {
        super.onStop();
        BeamService.setListener(null);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
        thumbs.shutdownNow();
    }

    private boolean hasMediaAccess() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED) {
                return true;
            }
            return Build.VERSION.SDK_INT >= 34
                    && checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED") == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPermissionsFlow(boolean forceMediaPrompt) {
        List<String> req = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (forceMediaPrompt || !hasMediaAccess()) {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                    req.add(Manifest.permission.READ_MEDIA_VIDEO);
                }
            } else if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_PERMS);
        } else {
            refreshGalleryVisibility();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshGalleryVisibility();
    }

    private void refreshGalleryVisibility() {
        boolean granted = hasMediaAccess();
        permCard.setVisibility(granted ? View.GONE : View.VISIBLE);
        filterControls.setVisibility(granted ? View.VISIBLE : View.GONE);
        if (granted) {
            loadVideosAsync();
        } else {
            allVideos.clear();
            videoAdapter.setItems(Collections.emptyList(), pickedVideo, liveFileName());
            emptyVideos.setVisibility(View.GONE);
        }
    }

    private void loadVideosAsync() {
        io.execute(() -> {
            List<MediaVideo> loaded = new ArrayList<>();
            Map<String, Integer> counts = new LinkedHashMap<>();

            String[] cols = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? new String[]{
                        MediaStore.Video.Media._ID,
                        MediaStore.Video.Media.DISPLAY_NAME,
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                        MediaStore.Video.Media.RELATIVE_PATH,
                        MediaStore.Video.Media.DURATION,
                        MediaStore.Video.Media.SIZE,
                        MediaStore.Video.Media.WIDTH,
                        MediaStore.Video.Media.HEIGHT,
                        MediaStore.Video.Media.MIME_TYPE
                    }
                    : new String[]{
                        MediaStore.Video.Media._ID,
                        MediaStore.Video.Media.DISPLAY_NAME,
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                        MediaStore.Video.Media.DURATION,
                        MediaStore.Video.Media.SIZE,
                        MediaStore.Video.Media.WIDTH,
                        MediaStore.Video.Media.HEIGHT,
                        MediaStore.Video.Media.MIME_TYPE
                    };

            try (Cursor c = getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    cols,
                    MediaStore.Video.Media.SIZE + " > 0",
                    null,
                    MediaStore.Video.Media.DATE_MODIFIED + " DESC")) {
                if (c != null) {
                    int cId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
                    int cName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME);
                    int cBucket = c.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME);
                    int cRel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            ? c.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH) : -1;
                    int cDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION);
                    int cSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE);
                    int cW = c.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH);
                    int cH = c.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT);
                    int cMime = c.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE);

                    while (c.moveToNext() && loaded.size() < 500) {
                        long id = c.getLong(cId);
                        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                        MediaVideo mv = new MediaVideo(
                                id,
                                uri,
                                c.getString(cName),
                                c.getString(cBucket),
                                cRel >= 0 ? c.getString(cRel) : "",
                                c.getLong(cDur),
                                c.getLong(cSize),
                                c.getInt(cW),
                                c.getInt(cH),
                                c.getString(cMime));
                        loaded.add(mv);
                        Integer cur = counts.get(mv.bucketName);
                        counts.put(mv.bucketName, cur == null ? 1 : cur + 1);
                    }
                }
            } catch (Exception ignored) {
            }

            List<Map.Entry<String, Integer>> sortedFolders = new ArrayList<>(counts.entrySet());
            Collections.sort(sortedFolders, (a, b) -> Integer.compare(b.getValue(), a.getValue()));

            List<FolderItem> builtFolders = new ArrayList<>();
            builtFolders.add(new FolderItem(ALL_FOLDER, getString(R.string.folder_all, loaded.size())));
            for (Map.Entry<String, Integer> e : sortedFolders) {
                builtFolders.add(new FolderItem(e.getKey(), e.getKey() + " (" + e.getValue() + ")"));
            }

            main.post(() -> {
                allVideos.clear();
                allVideos.addAll(loaded);
                folders.clear();
                folders.addAll(builtFolders);
                boolean folderExists = ALL_FOLDER.equals(selectedFolder);
                if (!folderExists) {
                    for (FolderItem fi : folders) {
                        if (fi.key.equals(selectedFolder)) {
                            folderExists = true;
                            break;
                        }
                    }
                }
                if (!folderExists) selectedFolder = ALL_FOLDER;
                folderAdapter.setFolders(folders, selectedFolder);
                applyFilter();
            });
        });
    }

    private void applyFilter() {
        List<MediaVideo> out = new ArrayList<>();
        for (MediaVideo mv : allVideos) {
            if (!ALL_FOLDER.equals(selectedFolder) && !mv.bucketName.equals(selectedFolder)) continue;
            if (!searchQuery.isEmpty()) {
                String hay = (mv.displayName + " " + mv.bucketName).toLowerCase(Locale.US);
                if (!hay.contains(searchQuery)) continue;
            }
            out.add(mv);
        }
        videoAdapter.setItems(out, pickedVideo, liveFileName());
        emptyVideos.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void selectMediaVideo(MediaVideo video) {
        searchInput.clearFocus();
        pickedVideo = video.uri;
        pickedVideoName = video.displayName;
        pickedSub = null;
        pickedSubName = null;
        videoAdapter.setSelection(pickedVideo, liveFileName());
        renderDock();
        autoMatchSubtitleAsync(video);
    }

    private void autoMatchSubtitleAsync(MediaVideo video) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        final Uri videoUri = video.uri;
        final String stem = video.stem().toLowerCase(Locale.US);
        final String relPath = video.relativePath;
        io.execute(() -> {
            Uri foundUri = null;
            String foundName = null;
            String[] proj = new String[]{
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.RELATIVE_PATH
            };
            String sel = MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE '%.srt' OR "
                    + MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE '%.ass' OR "
                    + MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE '%.ssa' OR "
                    + MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE '%.vtt'";
            try (Cursor c = getContentResolver().query(
                    MediaStore.Files.getContentUri("external"), proj, sel, null, null)) {
                if (c != null) {
                    int cId = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID);
                    int cName = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME);
                    int cRel = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.RELATIVE_PATH);
                    int bestScore = 0;
                    while (c.moveToNext()) {
                        String name = c.getString(cName);
                        if (name == null) continue;
                        String lower = name.toLowerCase(Locale.US);
                        int dot = lower.lastIndexOf('.');
                        String subStem = dot > 0 ? lower.substring(0, dot) : lower;
                        String r = c.getString(cRel);
                        boolean sameFolder = relPath != null && relPath.equals(r);
                        int score = 0;
                        if (subStem.equals(stem) && sameFolder) score = 4;
                        else if (subStem.startsWith(stem) && sameFolder) score = 3;
                        else if (subStem.equals(stem)) score = 2;
                        if (score > bestScore) {
                            Uri cand = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), c.getLong(cId));
                            try (InputStream test = getContentResolver().openInputStream(cand)) {
                                if (test != null) {
                                    bestScore = score;
                                    foundUri = cand;
                                    foundName = name;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            if (foundUri != null) {
                final Uri fUri = foundUri;
                final String fName = foundName;
                main.post(() -> {
                    if (videoUri.equals(pickedVideo) && pickedSub == null) {
                        pickedSub = fUri;
                        pickedSubName = fName;
                        renderDock();
                        Toast.makeText(this, getString(R.string.sub_auto_matched, fName), Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private void openVideoDocumentPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "video/*", "application/x-matroska", "application/mp4", "application/octet-stream"
                })
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_VIDEO);
    }

    private void openSubtitleDocumentPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_SUB);
    }

    @Override
    protected void onActivityResult(int req, int resultCode, Intent data) {
        super.onActivityResult(req, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }
        if (req == REQ_VIDEO) {
            pickedVideo = uri;
            pickedVideoName = displayName(uri, "Video");
            pickedSub = null;
            pickedSubName = null;
            videoAdapter.setSelection(pickedVideo, liveFileName());
            renderDock();
        } else if (req == REQ_SUB) {
            pickedSub = uri;
            pickedSubName = displayName(uri, "subtitle.srt");
            renderDock();
        }
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (stream == null) return;
        pickedVideo = stream;
        pickedVideoName = displayName(stream, "Shared video");
        pickedSub = null;
        pickedSubName = null;
        renderDock();
        startBeaming();
    }

    private void startBeaming() {
        if (pickedVideo == null) return;
        String ip = LanDiscovery.localIpv4Address();
        if (ip == null || ip.isEmpty()) {
            Toast.makeText(this, R.string.no_wifi, Toast.LENGTH_LONG).show();
            return;
        }
        Intent svc = new Intent(this, BeamService.class)
                .setAction(BeamService.ACTION_START)
                .putExtra(BeamService.EXTRA_VIDEO_URI, pickedVideo);
        ClipData clip = ClipData.newRawUri("video", pickedVideo);
        if (pickedSub != null) {
            svc.putExtra(BeamService.EXTRA_SUB_URI, pickedSub);
            clip.addItem(new ClipData.Item(pickedSub));
        }
        svc.setClipData(clip);
        svc.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    private String liveFileName() {
        return latestLive != null ? latestLive.fileName : null;
    }

    @Override
    public void onStateChanged(ShareItem item, int activeClients) {
        latestLive = item;
        latestClients = activeClients;
        videoAdapter.setSelection(pickedVideo, liveFileName());
        renderDock();
    }

    private void renderDock() {
        boolean hasSelection = pickedVideo != null || latestLive != null;
        heroDock.setVisibility(hasSelection ? View.VISIBLE : View.GONE);
        if (!hasSelection) return;

        boolean liveSameAsPicked = latestLive != null && pickedVideoName != null
                && pickedVideoName.equals(latestLive.fileName);

        if (pickedVideo != null && !liveSameAsPicked) {
            statusTitle.setText(pickedVideoName);
            statusSub.setText(pickedSubName != null
                    ? getString(R.string.sub_attached, pickedSubName)
                    : getString(R.string.sub_none));
            btnPickSub.setText(pickedSub != null ? R.string.change_sub : R.string.pick_sub);
            btnClearSub.setVisibility(pickedSub != null ? View.VISIBLE : View.GONE);
            btnStart.setVisibility(View.VISIBLE);
            btnStart.setText(latestLive != null ? R.string.switch_beam : R.string.start_beam);
            btnStop.setVisibility(latestLive != null ? View.VISIBLE : View.GONE);
            if (latestLive != null) {
                statusStream.setVisibility(View.VISIBLE);
                statusStream.setText("TV live");
            } else {
                statusStream.setVisibility(View.GONE);
            }
        } else if (latestLive != null) {
            statusTitle.setText(getString(R.string.status_live, latestLive.fileName));
            if (pickedSub != null && pickedSubName != null && !pickedSubName.equals(latestLive.subName)) {
                statusSub.setText("Pending sub: " + pickedSubName);
                btnStart.setVisibility(View.VISIBLE);
                btnStart.setText(R.string.switch_beam);
            } else {
                statusSub.setText(latestLive.hasSubtitle()
                        ? getString(R.string.sub_attached, latestLive.subName)
                        : getString(R.string.sub_none));
                btnStart.setVisibility(View.GONE);
            }
            btnPickSub.setText(pickedSub != null ? R.string.change_sub : R.string.pick_sub);
            btnClearSub.setVisibility(pickedSub != null ? View.VISIBLE : View.GONE);
            btnStop.setVisibility(View.VISIBLE);
            statusStream.setVisibility(View.VISIBLE);
            statusStream.setText(latestClients > 0 ? "Streaming (" + latestClients + ")" : "Ready on TV");
        }
    }

    private Bitmap decodeThumb(Uri uri, long mediaId) {
        try {
            if (mediaId >= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return getContentResolver().loadThumbnail(uri, new Size(480, 270), null);
            }
        } catch (Exception ignored) {
        }
        if (mediaId >= 0) {
            try {
                @SuppressWarnings("deprecation")
                Bitmap legacy = MediaStore.Video.Thumbnails.getThumbnail(
                        getContentResolver(), mediaId, MediaStore.Video.Thumbnails.MINI_KIND, null);
                if (legacy != null) return legacy;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String displayName(Uri uri, String fallback) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private static final class FolderItem {
        final String key;
        final String label;

        FolderItem(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    private static final class FolderAdapter extends RecyclerView.Adapter<FolderAdapter.VH> {
        interface OnFolder { void pick(String key); }

        private final List<FolderItem> items = new ArrayList<>();
        private final OnFolder listener;
        private String activeKey = ALL_FOLDER;

        FolderAdapter(OnFolder listener) {
            this.listener = listener;
        }

        void setFolders(List<FolderItem> next, String selected) {
            items.clear();
            items.addAll(next);
            activeKey = selected;
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView tv = (TextView) LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_folder_chip, parent, false);
            return new VH(tv);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            FolderItem item = items.get(pos);
            h.chip.setText(item.label);
            h.chip.setSelected(item.key.equals(activeKey));
            h.chip.setOnClickListener(v -> {
                activeKey = item.key;
                notifyDataSetChanged();
                listener.pick(item.key);
            });
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        static final class VH extends RecyclerView.ViewHolder {
            final TextView chip;
            VH(TextView v) { super(v); chip = v; }
        }
    }

    private final class VideoAdapter extends RecyclerView.Adapter<VideoAdapter.VH> {
        private final List<MediaVideo> items = new ArrayList<>();
        private Uri selected;
        private String liveName;

        void setItems(List<MediaVideo> next, Uri sel, String liveName) {
            items.clear();
            items.addAll(next);
            selected = sel;
            this.liveName = liveName;
            notifyDataSetChanged();
        }

        void setSelection(Uri sel, String liveName) {
            selected = sel;
            this.liveName = liveName;
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_video_card, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            MediaVideo mv = items.get(pos);
            boolean isSel = mv.uri.equals(selected);
            boolean isLive = liveName != null && liveName.equals(mv.displayName);
            h.card.setSelected(isSel || isLive);
            h.title.setText(mv.displayName);
            String q = mv.qualityTag();
            h.meta.setText((q.isEmpty() ? "" : q + " · ")
                    + mv.formattedSize() + " · " + mv.extensionTag() + " · " + mv.bucketName);
            h.duration.setText(mv.formattedDuration());
            h.liveTag.setVisibility(isLive ? View.VISIBLE : View.GONE);

            if (q.isEmpty()) {
                h.quality.setVisibility(View.GONE);
            } else {
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText(q);
            }

            h.thumb.setTag(mv.id);
            Bitmap cached = thumbCache.get(mv.id);
            if (cached != null) {
                h.thumb.setAlpha(1f);
                h.thumb.setImageBitmap(cached);
            } else {
                h.thumb.setImageDrawable(null);
                h.thumb.setAlpha(0f);
                thumbs.execute(() -> {
                    Bitmap bmp = decodeThumb(mv.uri, mv.id);
                    if (bmp == null) return;
                    thumbCache.put(mv.id, bmp);
                    main.post(() -> {
                        if (Long.valueOf(mv.id).equals(h.thumb.getTag())) {
                            h.thumb.setImageBitmap(bmp);
                            h.thumb.animate().alpha(1f).setDuration(140).start();
                        }
                    });
                });
            }

            h.card.setOnClickListener(v -> selectMediaVideo(mv));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        final class VH extends RecyclerView.ViewHolder {
            final View card;
            final ImageView thumb;
            final TextView quality, duration, title, meta, liveTag;

            VH(View v) {
                super(v);
                card = v.findViewById(R.id.videoCard);
                thumb = v.findViewById(R.id.thumbImage);
                quality = v.findViewById(R.id.qualityBadge);
                duration = v.findViewById(R.id.durationBadge);
                title = v.findViewById(R.id.videoTitle);
                meta = v.findViewById(R.id.videoMeta);
                liveTag = v.findViewById(R.id.videoLiveTag);
            }
        }
    }
}
