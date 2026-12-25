package io.github.lostininaka.lanbeam.core;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Dual-mode LAN service discovery (UDP broadcast + NSD/mDNS) so phone, Mac, and TV find active
 * single-file streams within a second even when home routers filter multicast across bands.
 */
public final class LanDiscovery {

    public static String localIpv4Address() {
        String siteLocalFallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                String name = nif.getName();
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet")) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null) continue;
                    if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                        return ip;
                    }
                    if (a.isSiteLocalAddress() && siteLocalFallback == null) {
                        siteLocalFallback = ip;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return siteLocalFallback;
    }

    public static List<InetAddress> broadcastTargets() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast instanceof Inet4Address) targets.add(bcast);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        return new ArrayList<>(targets);
    }

    /** Sender side: broadcasts active ShareItem over UDP + responds to TV probes + registers NSD. */
    public static final class Broadcaster {
        private final Context ctx;
        private final ShareItem item;
        private final String hostIp;
        private final int port;
        private final String token;
        private ScheduledExecutorService timer;
        private DatagramSocket probeSocket;
        private NsdManager nsdManager;
        private NsdManager.RegistrationListener nsdListener;
        private volatile boolean active;

        public Broadcaster(Context ctx, ShareItem item, String hostIp, int port, String token) {
            this.ctx = ctx.getApplicationContext();
            this.item = item;
            this.hostIp = hostIp;
            this.port = port;
            this.token = token;
        }

        public void start() {
            if (active) return;
            active = true;
            timer = Executors.newSingleThreadScheduledExecutor();
            timer.scheduleWithFixedDelay(this::sendAnnounce, 0, 1500, TimeUnit.MILLISECONDS);
            Thread responder = new Thread(this::listenForProbes, "lanbeam-probe-reply");
            responder.setDaemon(true);
            responder.start();
            registerNsd();
        }

        public void stop() {
            if (!active) return;
            active = false;
            if (timer != null) {
                timer.shutdownNow();
                timer = null;
            }
            if (probeSocket != null) {
                try {
                    probeSocket.close();
                } catch (Exception ignored) {
                }
                probeSocket = null;
            }
            if (nsdManager != null && nsdListener != null) {
                try {
                    nsdManager.unregisterService(nsdListener);
                } catch (Exception ignored) {
                }
                nsdListener = null;
            }
            Thread byeThread = new Thread(this::sendBye, "lanbeam-bye");
            byeThread.setDaemon(true);
            byeThread.start();
        }

        private void sendAnnounce() {
            if (!active) return;
            byte[] data = ShareItem.toBeaconJson("announce", item, hostIp, port, token)
                    .getBytes(StandardCharsets.UTF_8);
            sendUdp(data);
        }

        private void sendBye() {
            byte[] data = ShareItem.toBeaconJson("bye", item, hostIp, port, token)
                    .getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 2; i++) sendUdp(data);
        }

        private void sendUdp(byte[] data) {
            if (data.length == 0) return;
            try (DatagramSocket sock = new DatagramSocket()) {
                sock.setBroadcast(true);
                for (InetAddress target : broadcastTargets()) {
                    try {
                        sock.send(new DatagramPacket(data, data.length, target, ShareItem.UDP_PORT));
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }

        private void listenForProbes() {
            // Best-effort probe responder when sender can bind 48721; falls back cleanly if another sender holds it.
            try {
                probeSocket = new DatagramSocket(null);
                probeSocket.setReuseAddress(true);
                probeSocket.bind(new InetSocketAddress(ShareItem.UDP_PORT));
                byte[] buf = new byte[512];
                while (active) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    probeSocket.receive(pkt);
                    String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                    if (ShareItem.isProbeJson(msg)) {
                        byte[] reply = ShareItem.toBeaconJson("announce", item, hostIp, port, token)
                                .getBytes(StandardCharsets.UTF_8);
                        probeSocket.send(new DatagramPacket(reply, reply.length, pkt.getAddress(), ShareItem.UDP_PORT));
                    }
                }
            } catch (IOException ignored) {
            }
        }

        private void registerNsd() {
            try {
                nsdManager = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
                if (nsdManager == null) return;
                NsdServiceInfo info = new NsdServiceInfo();
                info.setServiceName("LANBeam-" + item.id.substring(0, Math.min(6, item.id.length())));
                info.setServiceType(ShareItem.MDNS_TYPE);
                info.setPort(port);
                info.setAttribute("id", item.id);
                info.setAttribute("device", item.deviceName);
                info.setAttribute("platform", item.platform);
                info.setAttribute("name", item.fileName);
                info.setAttribute("size", Long.toString(item.fileSize));
                info.setAttribute("mime", item.mimeType);
                info.setAttribute("token", token);
                if (item.hasSubtitle()) {
                    info.setAttribute("subName", item.subName);
                }
                nsdListener = new NsdManager.RegistrationListener() {
                    @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {}
                    @Override public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
                    @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}
                    @Override public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
                };
                nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
            } catch (Exception ignored) {
            }
        }
    }

    /** Receiver side (TV): listens for UDP announcements and NSD services, and sends fast probes. */
    public static final class Receiver {
        public interface Callback {
            void onShareSeen(ShareItem item);
            void onShareGone(String id);
        }

        private final Context ctx;
        private final Callback callback;
        private WifiManager.MulticastLock multicastLock;
        private DatagramSocket udpSocket;
        private NsdManager nsdManager;
        private NsdManager.DiscoveryListener nsdDiscovery;
        private volatile boolean running;

        public Receiver(Context ctx, Callback callback) {
            this.ctx = ctx.getApplicationContext();
            this.callback = callback;
        }

        public void start() {
            if (running) return;
            running = true;
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("lanbeam-mdns");
                multicastLock.setReferenceCounted(false);
                try {
                    multicastLock.acquire();
                } catch (Exception ignored) {
                }
            }
            Thread udpThread = new Thread(this::udpLoop, "lanbeam-udp-listen");
            udpThread.setDaemon(true);
            udpThread.start();
            startNsd();
            probe();
        }

        public void probe() {
            Thread t = new Thread(() -> {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("magic", ShareItem.MAGIC);
                    obj.put("type", "probe");
                    byte[] data = obj.toString().getBytes(StandardCharsets.UTF_8);
                    try (DatagramSocket sock = new DatagramSocket()) {
                        sock.setBroadcast(true);
                        for (InetAddress target : broadcastTargets()) {
                            try {
                                sock.send(new DatagramPacket(data, data.length, target, ShareItem.UDP_PORT));
                            } catch (IOException ignored) {
                            }
                        }
                    }
                } catch (JSONException | IOException ignored) {
                }
            }, "lanbeam-probe");
            t.setDaemon(true);
            t.start();
        }

        public void stop() {
            running = false;
            if (udpSocket != null) {
                udpSocket.close();
                udpSocket = null;
            }
            if (nsdManager != null && nsdDiscovery != null) {
                try {
                    nsdManager.stopServiceDiscovery(nsdDiscovery);
                } catch (Exception ignored) {
                }
                nsdDiscovery = null;
            }
            if (multicastLock != null && multicastLock.isHeld()) {
                try {
                    multicastLock.release();
                } catch (Exception ignored) {
                }
            }
        }

        private void udpLoop() {
            try {
                udpSocket = new DatagramSocket(null);
                udpSocket.setReuseAddress(true);
                udpSocket.bind(new InetSocketAddress(ShareItem.UDP_PORT));
                byte[] buf = new byte[4096];
                while (running) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    udpSocket.receive(pkt);
                    String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                    String srcIp = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "";
                    String[] goneId = new String[1];
                    if (ShareItem.isByeJson(msg, goneId)) {
                        if (!goneId[0].isEmpty()) callback.onShareGone(goneId[0]);
                        continue;
                    }
                    ShareItem item = ShareItem.fromBeaconJson(msg, srcIp, System.currentTimeMillis());
                    if (item != null) callback.onShareSeen(item);
                }
            } catch (IOException ignored) {
            }
        }

        private void startNsd() {
            try {
                nsdManager = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
                if (nsdManager == null) return;
                nsdDiscovery = new NsdManager.DiscoveryListener() {
                    @Override public void onDiscoveryStarted(String regType) {}
                    @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
                    @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
                    @Override public void onDiscoveryStopped(String serviceType) {}

                    @Override
                    public void onServiceFound(NsdServiceInfo serviceInfo) {
                        if (!ShareItem.MDNS_TYPE.equals(serviceInfo.getServiceType())) return;
                        try {
                            nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                                @Override public void onResolveFailed(NsdServiceInfo info, int err) {}

                                @Override
                                public void onServiceResolved(NsdServiceInfo resolved) {
                                    InetAddress host = resolved.getHost();
                                    int port = resolved.getPort();
                                    java.util.Map<String, byte[]> attrs = resolved.getAttributes();
                                    if (host == null || port <= 0 || attrs == null) return;
                                    String id = attr(attrs, "id");
                                    String name = attr(attrs, "name");
                                    String token = attr(attrs, "token");
                                    if (id.isEmpty() || name.isEmpty() || token.isEmpty()) return;
                                    String ip = host.getHostAddress();
                                    String subName = attr(attrs, "subName");
                                    String url = "http://" + ip + ":" + port + "/v/" + token + "/" + ShareItem.urlEncode(name);
                                    String subUrl = subName.isEmpty() ? ""
                                            : "http://" + ip + ":" + port + "/s/" + token + "/" + ShareItem.urlEncode(subName);
                                    long size = 0L;
                                    try { size = Long.parseLong(attr(attrs, "size")); } catch (NumberFormatException ignored) {}
                                    ShareItem item = new ShareItem(
                                            id,
                                            attr(attrs, "device"),
                                            attr(attrs, "platform"),
                                            name,
                                            size,
                                            attr(attrs, "mime"),
                                            url,
                                            subName,
                                            subUrl,
                                            System.currentTimeMillis());
                                    callback.onShareSeen(item);
                                }
                            });
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onServiceLost(NsdServiceInfo serviceInfo) {
                        // Expiry timer cleans lost shares cleanly without bouncing if mDNS hiccups briefly.
                    }
                };
                nsdManager.discoverServices(ShareItem.MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, nsdDiscovery);
            } catch (Exception ignored) {
            }
        }

        private static String attr(java.util.Map<String, byte[]> attrs, String key) {
            byte[] v = attrs.get(key);
            return v == null ? "" : new String(v, StandardCharsets.UTF_8);
        }
    }
}
