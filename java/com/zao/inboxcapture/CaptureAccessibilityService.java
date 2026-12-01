package com.zao.inboxcapture;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;
import java.util.Locale;

/**
 * 监听“复制”动作，弹出收纳窗。
 *
 * Android 10+ 后台不能直接读剪贴板，所以这里只负责发现复制动作；
 * 真正的读取发生在悬浮窗获得焦点之后。
 */
public class CaptureAccessibilityService extends AccessibilityService {
    private static final String[] COPY_LABELS = {"复制", "複製", "Copy link"};
    private final Handler main = new Handler(Looper.getMainLooper());
    private long lastProbe;
    private boolean capturing;
    private boolean destroyed;
    private String foregroundPackage = "";
    private ClipboardManager clipboardManager;

    private final ClipboardManager.OnPrimaryClipChangedListener clipListener =
            new ClipboardManager.OnPrimaryClipChangedListener() {
                @Override
                public void onPrimaryClipChanged() {
                    if (!canProbe(foregroundPackage)) return;
                    AccessibilityNodeInfo root = getRootInActiveWindow();
                    String pkg = root == null || root.getPackageName() == null
                            ? foregroundPackage : root.getPackageName().toString();
                    if (root != null) root.recycle();
                    probeNow(isSystemShareUi(pkg) ? foregroundPackage : pkg);
                }
            };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (clipboardManager != null) {
            clipboardManager.removePrimaryClipChangedListener(clipListener);
        }
        clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboardManager != null) {
            clipboardManager.addPrimaryClipChangedListener(clipListener);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            handleEvent(event);
        } catch (Exception ignored) {
            // 个别 App 的节点会抛异常，不能让无障碍服务崩掉。
        }
    }

    private void handleEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();
        CharSequence reported = event.getPackageName();
        String sourcePackage = reported == null ? "" : reported.toString();
        // 剪贴板探测和收纳悬浮窗也属于本应用，不能把它们记作复制来源。
        if (getPackageName().equals(sourcePackage)) return;
        // 系统分享面板和“已复制”提示代替原应用发事件，保留发起复制的应用。
        if (sourcePackage.isEmpty() || isSystemShareUi(sourcePackage)) {
            sourcePackage = foregroundPackage;
        } else if (type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            foregroundPackage = sourcePackage;
        }
        if (!canProbe(sourcePackage)) return;

        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            String toastText = collectText(event).toLowerCase(Locale.ROOT);
            if (toastText.contains("已复制") || toastText.contains("复制成功")
                    || toastText.contains("链接已复制") || toastText.contains("已复制到")
                    || toastText.contains("链接复制成功") || toastText.contains("复制链接成功")
                    || toastText.contains("已複製") || toastText.contains("複製成功")
                    || toastText.contains("copied")) {
                scheduleProbe(sourcePackage, 120);
                scheduleProbe(sourcePackage, 650);
            }
            return;
        }
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED
                && type != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) {
            return;
        }

        StringBuilder haystack = new StringBuilder();
        if (event.getText() != null) {
            for (CharSequence text : event.getText()) {
                haystack.append(' ').append(text);
            }
        }
        if (event.getContentDescription() != null) {
            haystack.append(' ').append(event.getContentDescription());
        }

        AccessibilityNodeInfo clickedNode = event.getSource();
        AccessibilityNodeInfo node = clickedNode;
        for (int depth = 0; depth < 4 && node != null; depth++) {
            if (node.getText() != null) {
                haystack.append(' ').append(node.getText());
            }
            if (node.getContentDescription() != null) {
                haystack.append(' ').append(node.getContentDescription());
            }
            String viewId = node.getViewIdResourceName();
            if (viewId != null) {
                haystack.append(' ').append(viewId);
            }
            node = node.getParent();
        }

        String lower = haystack.toString().toLowerCase(Locale.ROOT);
        if (lower.contains("复制") || lower.contains("複製") || lower.contains("拷贝")
                || lower.contains("拷貝") || lower.contains("copy") || hasCopyChild(clickedNode)) {
            // 点按“复制”时剪贴板可能还没写入，稍等再读。
            scheduleProbe(sourcePackage, 320);
        }
    }

    // YouTube 和系统分享面板有时让整块选项接收点击，文字只在子节点上。
    private static boolean hasCopyChild(AccessibilityNodeInfo clickedNode) {
        if (clickedNode == null) return false;
        for (String label : COPY_LABELS) {
            List<AccessibilityNodeInfo> matches = clickedNode.findAccessibilityNodeInfosByText(label);
            if (matches != null && !matches.isEmpty()) {
                for (AccessibilityNodeInfo match : matches) match.recycle();
                return true;
            }
        }
        return false;
    }

    private static boolean isSystemShareUi(String pkg) {
        return "android".equals(pkg) || "com.android.systemui".equals(pkg)
                || "com.android.intentresolver".equals(pkg);
    }

    private static String platformForPackage(String pkg) {
        switch (pkg) {
            case "com.google.android.youtube": return "youtube";
            case "com.ss.android.ugc.aweme":
            case "com.ss.android.ugc.aweme.lite": return "douyin";
            case "com.xingin.xhs": return "xiaohongshu";
            case "com.tencent.mm": return "wechat";
            case "tv.danmaku.bili":
            case "tv.danmaku.bilibilihd":
            case "com.bilibili.app.in":
            case "com.bilibili.app.blue": return "bilibili";
            default: return "";
        }
    }

    private boolean canProbe(String sourcePackage) {
        if (destroyed || getPackageName().equals(sourcePackage)) return false;
        String platform = platformForPackage(sourcePackage);
        return platform.isEmpty() ? Prefs.hasMonitoredPlatforms(this)
                : Prefs.isPlatformMonitored(this, platform);
    }

    private boolean canContinueProbe(String sourcePackage) {
        return canProbe(sourcePackage)
                && (sourcePackage.equals(foregroundPackage) || canProbe(foregroundPackage));
    }

    private void scheduleProbe(final String sourcePackage, long delayMs) {
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                probeNow(sourcePackage);
            }
        }, delayMs);
    }

    private String collectText(AccessibilityEvent event) {
        StringBuilder builder = new StringBuilder();
        if (event.getText() != null) {
            for (CharSequence text : event.getText()) {
                builder.append(' ').append(text);
            }
        }
        if (event.getContentDescription() != null) {
            builder.append(' ').append(event.getContentDescription());
        }
        AccessibilityNodeInfo source = event.getSource();
        for (int depth = 0; depth < 2 && source != null; depth++) {
            if (source.getText() != null) {
                builder.append(' ').append(source.getText());
            }
            source = source.getParent();
        }
        return builder.toString();
    }

    private void probeNow(final String sourcePackage) {
        if (!canContinueProbe(sourcePackage)) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastProbe < 700) {
            return;
        }
        lastProbe = now;
        final CaptureAccessibilityService service = this;
        ClipboardProbe.read(this, new ClipboardProbe.Callback() {
            @Override
            public void onText(String text) {
                if (!canContinueProbe(sourcePackage) || !PopupController.shouldShow(service, text)) {
                    return;
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    PopupController.show(service, text);
                    return;
                }
                if (capturing) {
                    return;
                }
                capturing = true;
                ScreenshotCapture.capture(service, service, new ScreenshotCapture.Callback() {
                    @Override
                    public void onCaptured(CapturedShot shot) {
                        capturing = false;
                        if (!canContinueProbe(sourcePackage)
                                || !PopupController.shouldShow(service, text)) {
                            ShotStore.delete(shot);
                            return;
                        }
                        try {
                            PopupController.show(service, text, shot);
                        } catch (Exception ignored) {
                            ShotStore.delete(shot);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void onInterrupt() {
        // 不需要处理。
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        capturing = false;
        if (clipboardManager != null) {
            clipboardManager.removePrimaryClipChangedListener(clipListener);
        }
        PopupController.dismissCurrent();
        super.onDestroy();
    }
}
