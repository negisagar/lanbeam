package io.github.lostininaka.lanbeam.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.lostininaka.lanbeam.core.LanDiscovery;
import io.github.lostininaka.lanbeam.core.ShareItem;
import io.github.lostininaka.lanbeam.core.SingleFileHttpServer;

/**
 * Keeps the single-file HTTP range server and LAN discovery alive while screen is off or other apps run.
 * Performs all socket and ContentResolver work on a dedicated worker thread so main thread never blocks or crashes.
 */
public final class BeamService extends Service {
    static final String ACTION_START = "io.github.lostininaka.lanbeam.phone.START";
    static final String ACTION_STOP = "io.github.lostininaka.lanbeam.phone.STOP";
    static final String EXTRA_VIDEO_URI = "video_uri";
    static final String EXTRA_SUB_URI = "sub_uri";

    private static final String CHANNEL_ID = "lanbeam_active";
    private static final int NOTIF_ID = 2101;

    interface StateListener {
        void onStateChanged(ShareItem item, int activeClients);
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile ShareItem currentItem;
    private static volatile int currentClients;
    private static volatile StateListener uiListener;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private SingleFileHttpServer httpServer;
    private LanDiscovery.Broadcaster broadcaster;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private long activeGeneration;

    static ShareItem currentItem() {
        return currentItem;
    }

    static int currentClients() {
        return currentClients;
    }

    static void setListener(StateListener l) {
        uiListener = l;
        if (l != null) main.post(() -> l.onStateChanged(currentItem, currentClients));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            final long gen = ++activeGeneration;
            currentItem = null;
            currentClients = 0;
            notifyState();
            stopForeground(true);
            worker.execute(() -> {
                if (gen == activeGeneration) {
                    stopSharingResourcesOnly();
                }
            });
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            Uri videoUri = intent.getParcelableExtra(EXTRA_VIDEO_URI);
            Uri subUri = intent.getParcelableExtra(EXTRA_SUB_URI);
            if (videoUri != null) {
                Notification notif = buildNotification("Preparing stream...");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
                final long gen = ++activeGeneration;
                worker.execute(() -> startSharingAsync(gen, videoUri, subUri));
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        currentItem = null;
        currentClients = 0;
        notifyState();
        worker.execute(this::stopSharingResourcesOnly);
        worker.shutdown();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startSharingAsync(long gen, Uri videoUri, Uri subUri) {
        stopSharingResourcesOnly();
        if (gen != activeGeneration) return;
        acquireLocks();

        try {
            String ip = LanDiscovery.localIpv4Address();
            if (ip == null || ip.isEmpty()) throw new IOException("No Wi-Fi IP");
            UriByteSource video = UriByteSource.open(this, videoUri, "video.mp4", null);
            UriByteSource sub = subUri != null
                    ? UriByteSource.open(this, subUri, "subtitle.srt", "application/x-subrip") : null;
            if (gen != activeGeneration) return;

            httpServer = new SingleFileHttpServer(video, sub, clients -> {
                currentClients = clients;
                notifyState();
            });
            int port = httpServer.start();
            String token = httpServer.token();

            String videoUrl = "http://" + ip + ":" + port + "/v/" + token + "/" + ShareItem.urlEncode(video.fileName());
            String subUrl = sub == null ? ""
                    : "http://" + ip + ":" + port + "/s/" + token + "/" + ShareItem.urlEncode(sub.fileName());

            ShareItem item = new ShareItem(
                    UUID.randomUUID().toString(),
                    deviceLabel(),
                    "android",
                    video.fileName(),
                    video.size(),
                    video.mimeType(),
                    videoUrl,
                    sub != null ? sub.fileName() : "",
                    subUrl,
                    System.currentTimeMillis());

            if (gen != activeGeneration) {
                stopSharingResourcesOnly();
                return;
            }

            currentItem = item;
            currentClients = 0;
            broadcaster = new LanDiscovery.Broadcaster(this, item, ip, port, token);
            broadcaster.start();

            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(item.fileName + " (" + item.formattedSize() + ")"));
            }
            notifyState();
        } catch (IOException | SecurityException e) {
            stopSharingResourcesOnly();
            currentItem = null;
            currentClients = 0;
            notifyState();
            main.post(() -> {
                stopForeground(true);
                stopSelf();
            });
        }
    }

    private void stopSharingResourcesOnly() {
        if (broadcaster != null) {
            broadcaster.stop();
            broadcaster = null;
        }
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
        releaseLocks();
    }

    private void acquireLocks() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WifiManager.WIFI_MODE_FULL_HIGH_PERF : WifiManager.WIFI_MODE_FULL;
            wifiLock = wm.createWifiLock(mode, "lanbeam:wifi");
            wifiLock.setReferenceCounted(false);
            try {
                wifiLock.acquire();
            } catch (Exception ignored) {
            }
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lanbeam:cpu");
            wakeLock.setReferenceCounted(false);
            try {
                wakeLock.acquire();
            } catch (Exception ignored) {
            }
        }
    }

    private void releaseLocks() {
        if (wifiLock != null && wifiLock.isHeld()) {
            try {
                wifiLock.release();
            } catch (Exception ignored) {
            }
        }
        wifiLock = null;
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
        wakeLock = null;
    }

    private void notifyState() {
        StateListener l = uiListener;
        if (l != null) {
            ShareItem item = currentItem;
            int clients = currentClients;
            main.post(() -> l.onStateChanged(item, clients));
        }
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "LANBeam Streaming",
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, BeamService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lanbeam)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(contentPi)
                .addAction(new Notification.Action.Builder(null, getString(R.string.notif_stop), stopPi).build())
                .build();
    }

    private static String deviceLabel() {
        String model = Build.MODEL != null ? Build.MODEL.trim() : "Android";
        return model.isEmpty() ? "Android Phone" : model;
    }
}
