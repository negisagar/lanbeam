package io.github.lostininaka.lanbeam.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** Immutable descriptor of one actively shared media file on the LAN. */
public final class ShareItem {
    public static final String MAGIC = "LANBEAM1";
    public static final int UDP_PORT = 48721;
    public static final String MDNS_TYPE = "_lanbeam._tcp.";

    public final String id;
    public final String deviceName;
    public final String platform;
    public final String fileName;
    public final long fileSize;
    public final String mimeType;
    public final String url;
    public final String subName;
    public final String subUrl;
    public final long lastSeenMs;

    public ShareItem(String id, String deviceName, String platform, String fileName, long fileSize,
                     String mimeType, String url, String subName, String subUrl, long lastSeenMs) {
        this.id = nonNull(id);
        this.deviceName = nonNull(deviceName);
        this.platform = nonNull(platform);
        this.fileName = nonNull(fileName);
        this.fileSize = Math.max(0L, fileSize);
        this.mimeType = mimeType == null || mimeType.isEmpty() ? "video/*" : mimeType;
        this.url = nonNull(url);
        this.subName = nonNull(subName);
        this.subUrl = nonNull(subUrl);
        this.lastSeenMs = lastSeenMs;
    }

    public boolean hasSubtitle() {
        return !subUrl.isEmpty() && !subName.isEmpty();
    }

    public String formattedSize() {
        if (fileSize <= 0) return "";
        if (fileSize < 1024L * 1024L) {
            return String.format(Locale.US, "%.0f KB", fileSize / 1024.0);
        }
        if (fileSize < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", fileSize / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.2f GB", fileSize / (1024.0 * 1024.0 * 1024.0));
    }

    public static String inferVideoMime(String name) {
        if (name == null) return "video/mp4";
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".ts") || lower.endsWith(".m2ts")) return "video/mp2t";
        if (lower.endsWith(".m4v")) return "video/x-m4v";
        return "video/mp4";
    }

    public static String toBeaconJson(String type, ShareItem item, String hostIp, int port, String token) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("magic", MAGIC);
            obj.put("type", type);
            obj.put("id", item.id);
            obj.put("device", item.deviceName);
            obj.put("platform", item.platform);
            obj.put("name", item.fileName);
            obj.put("size", item.fileSize);
            obj.put("mime", item.mimeType);
            obj.put("ip", hostIp);
            obj.put("port", port);
            obj.put("token", token);
            obj.put("url", item.url);
            obj.put("subName", item.subName);
            obj.put("subUrl", item.subUrl);
            return obj.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    public static ShareItem fromBeaconJson(String json, String sourceIp, long nowMs) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(json);
            if (!MAGIC.equals(obj.optString("magic"))) return null;
            String type = obj.optString("type");
            if (!"announce".equals(type)) return null;
            String id = obj.optString("id", "").trim();
            String fileName = obj.optString("name", "").trim();
            String url = obj.optString("url", "").trim();
            if (url.isEmpty()) {
                String ip = obj.optString("ip", sourceIp);
                int port = obj.optInt("port", 0);
                String token = obj.optString("token", "");
                if (!ip.isEmpty() && port > 0 && !token.isEmpty()) {
                    url = "http://" + ip + ":" + port + "/v/" + token + "/" + urlEncode(fileName);
                }
            }
            if (id.isEmpty() || fileName.isEmpty() || url.isEmpty()) return null;
            String subName = obj.optString("subName", "").trim();
            String subUrl = obj.optString("subUrl", "").trim();
            if (subUrl.isEmpty() && !subName.isEmpty()) {
                String ip = obj.optString("ip", sourceIp);
                int port = obj.optInt("port", 0);
                String token = obj.optString("token", "");
                if (!ip.isEmpty() && port > 0 && !token.isEmpty()) {
                    subUrl = "http://" + ip + ":" + port + "/s/" + token + "/" + urlEncode(subName);
                }
            }
            return new ShareItem(
                    id,
                    obj.optString("device", "Device"),
                    obj.optString("platform", "device"),
                    fileName,
                    obj.optLong("size", 0L),
                    obj.optString("mime", inferVideoMime(fileName)),
                    url,
                    subName,
                    subUrl,
                    nowMs);
        } catch (JSONException e) {
            return null;
        }
    }

    public static boolean isByeJson(String json, String[] outId) {
        if (json == null || json.isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(json);
            if (!MAGIC.equals(obj.optString("magic"))) return false;
            if (!"bye".equals(obj.optString("type"))) return false;
            if (outId != null && outId.length > 0) outId[0] = obj.optString("id", "");
            return true;
        } catch (JSONException e) {
            return false;
        }
    }

    public static boolean isProbeJson(String json) {
        if (json == null || json.isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(json);
            return MAGIC.equals(obj.optString("magic")) && "probe".equals(obj.optString("type"));
        } catch (JSONException e) {
            return false;
        }
    }

    public static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(nonNull(s), "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return nonNull(s);
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
