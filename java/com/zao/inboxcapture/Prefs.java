package com.zao.inboxcapture;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 本地偏好和收纳记录（全部本地 SharedPreferences，不联网）。 */
public final class Prefs {
    private static final String NAME = "inbox_capture";
    private static final String KEY_TREE = "tree_uri";
    private static final String KEY_COUNT = "saved_count";
    private static final String KEY_LAST = "last_saved";

    private static final String KEY_CAPTURE_FEED = "capture_feed_v1";
    private static final String KEY_PLAT_XHS = "plat_xhs";
    private static final String KEY_PLAT_DY = "plat_dy";
    private static final String KEY_PLAT_WX = "plat_wx";
    private static final String KEY_PLAT_BILI = "plat_bili";
    private static final String KEY_MONITOR_PREFIX = "monitor_platform_";
    static final List<String> MONITOR_PLATFORMS = Collections.unmodifiableList(Arrays.asList(
            "douyin", "xiaohongshu", "wechat", "bilibili", "youtube"));

    public static final class CaptureRecord {
        public final String platform;
        public final String title;
        public final String fileName;
        public final long timeMs;
        public final boolean hasShot;
        public final String shotUri;
        public final String docUri;
        public final String shotName;
        public final String url;
        final String captureId;

        public CaptureRecord(String platform, String title, String fileName,
                             long timeMs, boolean hasShot, String shotUri) {
            this(platform, title, fileName, timeMs, hasShot, shotUri, "", "", "");
        }

        public CaptureRecord(String platform, String title, String fileName,
                             long timeMs, boolean hasShot, String shotUri,
                             String docUri, String shotName, String url) {
            this(platform, title, fileName, timeMs, hasShot, shotUri, docUri, shotName, url, "");
        }

        CaptureRecord(String platform, String title, String fileName,
                      long timeMs, boolean hasShot, String shotUri, String docUri,
                      String shotName, String url, String captureId) {
            this.captureId = captureId;
            this.platform = platform == null ? "" : platform;
            this.title = title == null ? "" : title;
            this.fileName = fileName == null ? "" : fileName;
            this.timeMs = timeMs;
            this.hasShot = hasShot;
            this.shotUri = shotUri == null ? "" : shotUri;
            this.docUri = docUri == null ? "" : docUri;
            this.shotName = shotName == null ? "" : shotName;
            this.url = url == null ? "" : url;
        }
    }


    private Prefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    static boolean isPlatformMonitored(Context context, String platform) {
        return MONITOR_PLATFORMS.contains(platform)
                && prefs(context).getBoolean(KEY_MONITOR_PREFIX + platform, true);
    }

    static void setPlatformMonitored(Context context, String platform, boolean monitored) {
        if (!MONITOR_PLATFORMS.contains(platform)) return;
        prefs(context).edit().putBoolean(KEY_MONITOR_PREFIX + platform, monitored).apply();
    }

    static int monitoredPlatformCount(Context context) {
        int count = 0;
        for (String platform : MONITOR_PLATFORMS) {
            if (isPlatformMonitored(context, platform)) count++;
        }
        return count;
    }

    static boolean hasMonitoredPlatforms(Context context) {
        return monitoredPlatformCount(context) != 0;
    }

    public static String treeUri(Context context) {
        return prefs(context).getString(KEY_TREE, "");
    }

    public static void setTreeUri(Context context, String value) {
        prefs(context).edit().putString(KEY_TREE, value).apply();
    }

    public static int savedCount(Context context) {
        return prefs(context).getInt(KEY_COUNT, 0);
    }

    public static void bumpSaved(Context context) {
        prefs(context).edit().putInt(KEY_COUNT, savedCount(context) + 1).apply();
    }

    public static String lastSaved(Context context) {
        return prefs(context).getString(KEY_LAST, "");
    }

    public static void setLastSaved(Context context, String value) {
        prefs(context).edit().putString(KEY_LAST, value).apply();
    }

    public static void recordCapture(Context context, String platform, String title,
                                     String fileName, boolean hasShot) {
        recordCapture(context, platform, title, fileName, hasShot, null, null, null, null);
    }

    public static void recordCapture(Context context, String platform, String title,
                                     String fileName, boolean hasShot, String shotUri) {
        recordCapture(context, platform, title, fileName, hasShot, shotUri, null, null, null);
    }

    public static synchronized void recordCapture(Context context, String platform, String title,
                                     String fileName, boolean hasShot, String shotUri,
                                     String docUri, String shotName, String url) {
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor ed = p.edit();
        String counter = counterKey(platform);
        if (counter != null) ed.putInt(counter, p.getInt(counter, 0) + 1);
        try {
            JSONArray old = new JSONArray(p.getString(KEY_CAPTURE_FEED, "[]"));
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("p", platform == null ? "" : platform);
            item.put("t", title == null ? "" : title);
            item.put("f", fileName == null ? "" : fileName);
            item.put("ms", System.currentTimeMillis());
            item.put("s", hasShot);
            item.put("u", shotUri == null ? "" : shotUri);
            item.put("d", docUri == null ? "" : docUri);
            item.put("sn", shotName == null ? "" : shotName);
            item.put("url", url == null ? "" : url);
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < 30; i++) {
                next.put(old.get(i));
            }
            ed.putString(KEY_CAPTURE_FEED, next.toString());
        } catch (Exception ignored) {
        }
        ed.apply();
    }

    public static synchronized boolean removeCapture(Context context, CaptureRecord target) {
        if (target == null) return false;
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor ed = p.edit();
        boolean removed = false;
        String newFirstFile = "";
        try {
            JSONArray old = new JSONArray(p.getString(KEY_CAPTURE_FEED, "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.getJSONObject(i);
                String storedDoc = o.optString("d", "");
                boolean sameDocument = !storedDoc.isEmpty() && !target.docUri.isEmpty()
                        ? storedDoc.equals(target.docUri) : target.fileName.equals(o.optString("f", ""));
                boolean match = !removed && sameDocument;
                if (match) {
                    removed = true;
                    continue;
                }
                if (newFirstFile.isEmpty()) {
                    newFirstFile = o.optString("f", "");
                }
                next.put(o);
            }
            if (removed) {
                ed.putString(KEY_CAPTURE_FEED, next.toString());
            }
        } catch (Exception ignored) {
        }
        if (removed) {
            int count = p.getInt(KEY_COUNT, 0);
            if (count > 0) {
                ed.putInt(KEY_COUNT, count - 1);
            }
            String counter = counterKey(target.platform);
            if (counter != null) ed.putInt(counter, Math.max(0, p.getInt(counter, 0) - 1));
            if (target.fileName.equals(p.getString(KEY_LAST, ""))) {
                ed.putString(KEY_LAST, newFirstFile);
            }
            ed.apply();
        }
        return removed;
    }

    public static int platformCount(Context context, String platform) {
        String counter = counterKey(platform);
        return counter == null ? 0 : prefs(context).getInt(counter, 0);
    }

    private static String counterKey(String platform) {
        if ("xiaohongshu".equals(platform)) return KEY_PLAT_XHS;
        if ("douyin".equals(platform)) return KEY_PLAT_DY;
        if ("wechat".equals(platform)) return KEY_PLAT_WX;
        if ("bilibili".equals(platform)) return KEY_PLAT_BILI;
        if ("youtube".equals(platform)) return "plat_youtube";
        return null;
    }

    public static List<CaptureRecord> recentCaptures(Context context) {
        List<CaptureRecord> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(context).getString(KEY_CAPTURE_FEED, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new CaptureRecord(
                        o.optString("p", ""),
                        o.optString("t", ""),
                        o.optString("f", ""),
                        o.optLong("ms", 0L),
                        o.optBoolean("s", false),
                        o.optString("u", ""),
                        o.optString("d", ""),
                        o.optString("sn", ""),
                        o.optString("url", "")
                ));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

}
