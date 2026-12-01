package com.zao.inboxcapture;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** 悬浮窗：瓷白无内框底部贴片（#FAF9F6），圆角截图 + 平台小圆点 + 珊瑚橙全圆角胶囊按钮。 */
public final class PopupController {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor();
    private static View currentView;
    private static WindowManager currentWm;
    private static String currentHash;
    private static String dismissedHash;
    private static long dismissedAt;
    private static CapturedShot currentShot;
    private static EditText currentPrompt;
    private static Consumer<Configuration> currentLayout;
    private static boolean busy;
    private static Future<?> thumbTask;
    private static final long SUPPRESS_SAME_CLIP_MS = 10_000L;

    private PopupController() {}

    static void onConfigurationChanged(Configuration config) {
        if (currentLayout != null) currentLayout.accept(config);
    }

    static boolean blocksClipboardProbe() {
        return currentView != null && (busy || currentView.hasWindowFocus() || currentShot != null
                || (currentPrompt != null && currentPrompt.length() > 0));
    }

    public static boolean shouldShow(Context context, String text) {
        String url = NoteWriter.findSupportedUrl(text);
        if (url == null || !Prefs.isPlatformMonitored(context, NoteWriter.platformOf(url))) {
            return false;
        }
        String hash = clipHash(text);
        if (currentView != null && hash.equals(currentHash)) {
            return false;
        }
        return !(hash.equals(dismissedHash)
                && System.currentTimeMillis() - dismissedAt < SUPPRESS_SAME_CLIP_MS);
    }

    static void show(final CaptureAccessibilityService service, final String text, final String sourcePackage) {
        if (!shouldShow(service, text)) return;
        final String url = NoteWriter.findSupportedUrl(text);
        final String platform = NoteWriter.platformOf(url);
        final String platformLabel = NoteWriter.platformLabel(platform);
        final Context app = service.getApplicationContext();
        if (!Settings.canDrawOverlays(app)) {
            Toast.makeText(app, "请先在「灵感」里开启悬浮窗权限", Toast.LENGTH_LONG).show();
            return;
        }
        dismissCurrent();
        final WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            return;
        }

        final LinearLayout card = new LinearLayout(app);
        card.setOrientation(LinearLayout.VERTICAL);
        UiKit.applySoftShadow(card, 22, 0x45000000);
        card.setFocusableInTouchMode(true);

        // Dedicated swipe-down handle
        FrameLayout handleArea = new FrameLayout(app);
        handleArea.setPadding(0, UiKit.dp(app, 10), 0, UiKit.dp(app, 14));
        View grab = new View(app);
        grab.setBackground(UiKit.roundRect(app, 0xFFDFDCD5, 999));
        handleArea.addView(grab, new FrameLayout.LayoutParams(
                UiKit.dp(app, 36), UiKit.dp(app, 4), Gravity.CENTER));
        card.addView(handleArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Body row: [68x88 screenshot] + [dot + platform tag / title]
        LinearLayout body = new LinearLayout(app);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setGravity(Gravity.CENTER_VERTICAL);

        final ImageView thumb = new ImageView(app);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackground(UiKit.roundRect(app, UiKit.PAPER_MUTED_BG, 16));
        thumb.setClipToOutline(true);
        thumb.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), UiKit.dpf(app, 16));
            }
        });
        UiKit.applySoftShadow(thumb, 6, 0x2614120E);
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(
                UiKit.dp(app, 66), UiKit.dp(app, 86));
        thumbLp.rightMargin = UiKit.dp(app, 16);
        thumb.setVisibility(View.GONE);
        body.addView(thumb, thumbLp);

        LinearLayout info = new LinearLayout(app);
        info.setOrientation(LinearLayout.VERTICAL);

        LinearLayout tagRow = new LinearLayout(app);
        tagRow.setOrientation(LinearLayout.HORIZONTAL);
        tagRow.setGravity(Gravity.CENTER_VERTICAL);

        final View platDot = new View(app);
        platDot.setBackground(UiKit.roundRect(app, InboxView.platformDotColor(platform), 999));
        LinearLayout.LayoutParams pdLp = new LinearLayout.LayoutParams(
                UiKit.dp(app, 6), UiKit.dp(app, 6));
        pdLp.rightMargin = UiKit.dp(app, 6);
        tagRow.addView(platDot, pdLp);

        final TextView tagTxt = new TextView(app);
        tagTxt.setText(platformLabel);
        tagTxt.setTextSize(12);
        tagTxt.setTypeface(Typeface.DEFAULT_BOLD);
        tagTxt.setTextColor(UiKit.PAPER_SECOND);
        tagTxt.setSingleLine(true);
        tagTxt.setEllipsize(TextUtils.TruncateAt.END);
        tagRow.addView(tagTxt);
        info.addView(tagRow);

        final TextView preview = new TextView(app);
        preview.setTextSize(16);
        preview.setTypeface(Typeface.DEFAULT_BOLD);
        preview.setTextColor(UiKit.PAPER_INK);
        preview.setMaxLines(2);
        preview.setLineSpacing(UiKit.dp(app, 4), 1f);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        preview.setText(NoteWriter.extractTitlePreview(text, url));
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prevLp.topMargin = UiKit.dp(app, 6);
        info.addView(preview, prevLp);

        body.addView(info, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(body);

        LinearLayout promptRow = new LinearLayout(app);
        promptRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText prompt = new EditText(app);
        prompt.setHint("提示词（选填）");
        prompt.setTextSize(15);
        prompt.setTextColor(UiKit.PAPER_INK);
        prompt.setHintTextColor(UiKit.PAPER_SECOND);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        prompt.setMaxLines(3);
        prompt.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        prompt.setPadding(UiKit.dp(app, 14), UiKit.dp(app, 9), UiKit.dp(app, 14), UiKit.dp(app, 9));
        prompt.setMinHeight(UiKit.dp(app, 46));
        prompt.setBackground(UiKit.roundRectBordered(app, UiKit.PAPER_SHEET, 14, UiKit.PAPER_DIVIDER, 1));
        promptRow.addView(prompt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final ImageButton camera = new ImageButton(app);
        camera.setBackground(UiKit.rippleWrap(UiKit.roundRect(app, UiKit.PAPER_MUTED_BG, 14), 0x18000000));
        camera.setScaleType(ImageView.ScaleType.CENTER);
        setCaptureIcon(camera, false);
        LinearLayout.LayoutParams cameraLp = new LinearLayout.LayoutParams(UiKit.dp(app, 48), UiKit.dp(app, 48));
        cameraLp.leftMargin = UiKit.dp(app, 8);
        promptRow.addView(camera, cameraLp);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) camera.setVisibility(View.GONE);
        LinearLayout.LayoutParams promptLp = new LinearLayout.LayoutParams(-1, -2);
        promptLp.topMargin = UiKit.dp(app, 14);
        card.addView(promptRow, promptLp);

        // Action Row: [ 忽略 (quiet text) ]   [ 收纳到 test (coral pill) ]
        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = UiKit.dp(app, 20);

        final TextView ignore = new TextView(app);
        ignore.setText("忽略");
        ignore.setTextSize(15);
        ignore.setTypeface(Typeface.DEFAULT_BOLD);
        ignore.setTextColor(UiKit.PAPER_MUTED);
        ignore.setGravity(Gravity.CENTER);
        ignore.setPadding(UiKit.dp(app, 20), UiKit.dp(app, 14),
                UiKit.dp(app, 20), UiKit.dp(app, 14));
        UiKit.attachSpringPress(ignore);
        LinearLayout.LayoutParams ignoreLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, UiKit.dp(app, 52));
        ignoreLp.rightMargin = UiKit.dp(app, 12);
        row.addView(ignore, ignoreLp);

        final TextView save = UiKit.makePrimaryPill(app, "收纳到 test");
        save.setSingleLine(true);
        save.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0, UiKit.dp(app, 52), 1f);
        row.addView(save, saveLp);
        card.addView(row, rowLp);

        final FrameLayout wrapper = new FrameLayout(app);
        wrapper.setFocusableInTouchMode(true);
        wrapper.addView(card, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        params.setTitle("收纳灵感");

        // Reflow the same editor on rotation so its text, selection and pending screenshot survive.
        final Consumer<Configuration> layout = config -> {
            boolean compact = config.orientation == Configuration.ORIENTATION_LANDSCAPE;
            if (compact && save.getParent() == row) {
                row.removeView(ignore);
                row.removeView(save);
                body.addView(ignore, new LinearLayout.LayoutParams(-2, UiKit.dp(app, 44)));
                LinearLayout.LayoutParams compactSave = new LinearLayout.LayoutParams(-2, UiKit.dp(app, 44));
                compactSave.leftMargin = UiKit.dp(app, 6);
                promptRow.addView(save, compactSave);
            } else if (!compact && save.getParent() != row) {
                body.removeView(ignore);
                promptRow.removeView(save);
                row.addView(ignore, ignoreLp);
                row.addView(save, saveLp);
            }
            handleArea.setVisibility(compact ? View.GONE : View.VISIBLE);
            row.setVisibility(compact ? View.GONE : View.VISIBLE);
            int side = UiKit.dp(app, compact ? 10 : 22);
            card.setPadding(side, UiKit.dp(app, 4), side, UiKit.dp(app, compact ? 8 : 20));
            card.setBackground(UiKit.roundRect(app, 0xFFFAF9F6, compact ? 18 : 36));
            int gutter = UiKit.dp(app, compact ? 4 : 12);
            wrapper.setPadding(gutter, 0, gutter, UiKit.dp(app, compact ? 4 : 14));
            thumbLp.width = UiKit.dp(app, compact ? 33 : 66);
            thumbLp.height = UiKit.dp(app, compact ? 36 : 86);
            thumbLp.rightMargin = UiKit.dp(app, compact ? 6 : 16);
            thumb.setLayoutParams(thumbLp);
            preview.setMaxLines(compact ? 1 : 2);
            preview.setTextSize(compact ? 14 : 16);
            prevLp.topMargin = UiKit.dp(app, compact ? 0 : 6);
            preview.setLayoutParams(prevLp);
            promptLp.topMargin = UiKit.dp(app, compact ? 2 : 14);
            promptRow.setLayoutParams(promptLp);
            prompt.setMaxLines(compact ? 1 : 3);
            prompt.setMinHeight(UiKit.dp(app, compact ? 44 : 46));
            int buttonSize = UiKit.dp(app, compact ? 44 : 48);
            cameraLp.width = buttonSize;
            cameraLp.height = buttonSize;
            cameraLp.leftMargin = UiKit.dp(app, compact ? 4 : 8);
            camera.setLayoutParams(cameraLp);
            int ignoreSide = UiKit.dp(app, compact ? 8 : 20);
            int ignoreTop = UiKit.dp(app, compact ? 0 : 14);
            ignore.setPadding(ignoreSide, ignoreTop, ignoreSide, ignoreTop);
            save.setMinHeight(UiKit.dp(app, compact ? 44 : 52));
            save.setTextSize(compact ? 14 : 15);
            int buttonPad = UiKit.dp(app, compact ? 10 : 0);
            save.setPadding(buttonPad, 0, buttonPad, 0);
            params.width = compact ? UiKit.dp(app, Math.min(312, Math.max(1, config.screenWidthDp - 16)))
                    : WindowManager.LayoutParams.MATCH_PARENT;
            params.gravity = compact ? Gravity.TOP | Gravity.END : Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            params.x = UiKit.dp(app, compact ? 6 : 0);
            params.y = UiKit.dp(app, compact ? 8 : 14);
            if (wrapper.isAttachedToWindow()) wm.updateViewLayout(wrapper, params);
        };
        layout.accept(app.getResources().getConfiguration());
        try {
            wm.addView(wrapper, params);
        } catch (Exception exc) {
            Toast.makeText(app, "悬浮窗打开失败，请检查悬浮窗权限", Toast.LENGTH_LONG).show();
            return;
        }
        currentView = wrapper;
        currentWm = wm;
        currentHash = clipHash(text);
        currentPrompt = prompt;
        currentLayout = layout;
        wrapper.requestFocus();
        card.requestFocus();

        // Spring entrance
        card.setTranslationY(UiKit.dp(app, params.width == WindowManager.LayoutParams.MATCH_PARENT ? 86 : -8));
        card.setAlpha(0f);
        card.animate().translationY(0f).alpha(1f).setDuration(300)
                .setInterpolator(new OvershootInterpolator(0.8f)).start();

        final Runnable dismissWithCleanup = new Runnable() {
            @Override
            public void run() {
                markDismissed(text);
                dismissCurrent();
            }
        };

        // Dedicated swipe-down handle
        final float[] downY = new float[1];
        handleArea.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY[0] = e.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = Math.max(0f, e.getRawY() - downY[0]);
                        card.setTranslationY(dy * 0.8f);
                        card.setAlpha(Math.max(0.25f, 1f - dy / UiKit.dp(app, 200)));
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (card.getTranslationY() > UiKit.dp(app, 50)) {
                            dismissWithCleanup.run();
                        } else {
                            card.animate().translationY(0f).alpha(1f).setDuration(180).start();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        card.animate().translationY(0f).alpha(1f).setDuration(180).start();
                        return true;
                }
                return false;
            }
        });

        IO_EXEC.execute(() -> {
            String folder = NoteWriter.folderName(app);
            MAIN.post(() -> {
                if (currentView == wrapper && !busy) {
                    save.setText(NoteWriter.FOLDER_NAME.equals(folder)
                            ? "收纳到 " + folder : "去选 test 文件夹");
                }
            });
        });

        ignore.setOnClickListener(v -> {
            UiKit.hapticTick(v);
            dismissWithCleanup.run();
        });

        camera.setOnClickListener(v -> {
            if (busy || currentView != wrapper) return;
            UiKit.hapticTick(v);
            if (currentShot != null) {
                ShotStore.delete(currentShot);
                currentShot = null;
                if (thumbTask != null) thumbTask.cancel(true);
                thumb.setImageDrawable(null);
                thumb.setVisibility(View.GONE);
                tagTxt.setText(platformLabel);
                setCaptureIcon(camera, false);
                return;
            }
            busy = true;
            camera.setEnabled(false);
            save.setEnabled(false);
            hideKeyboard(app, wrapper);
            wrapper.requestFocus();
            new ManualScreenshot(service, sourcePackage, wrapper, wm, params, shot -> {
                busy = false;
                camera.setEnabled(true);
                save.setEnabled(true);
                if (shot == null) {
                    tagTxt.setText("未截到原页面，可重试或直接收纳");
                    return;
                }
                currentShot = shot;
                thumb.setVisibility(View.VISIBLE);
                loadThumbAsync(app, Uri.fromFile(shot.file), thumb, wrapper);
                setCaptureIcon(camera, true);
                tagTxt.setText(platformLabel + " · 已添加截图");
            }).start();
        });

        save.setOnClickListener(view -> {
            if (busy || currentView != wrapper) return;
            UiKit.hapticConfirm(app, view);
            busy = true;
            final String promptText = prompt.getText().toString().trim();
            final CapturedShot shot = currentShot;
            // The write owns the attachment until it finishes, even if the overlay closes.
            currentShot = null;
            hideKeyboard(app, wrapper);
            prompt.setEnabled(false);
            camera.setEnabled(false);
            ignore.setEnabled(false);
            save.setEnabled(false);
            save.setText("收纳中…");
            IO_EXEC.execute(() -> {
                try {
                    NoteWriter.Saved saved = NoteWriter.save(app, text, shot, promptText);
                    ShotStore.delete(shot);
                    MAIN.post(() -> {
                        Toast.makeText(app, "已收纳到 test（" + NoteWriter.platformLabel(saved.platform)
                                + "）", Toast.LENGTH_SHORT).show();
                        markDismissed(text);
                        if (currentView == wrapper) dismissCurrent();
                    });
                } catch (NoteWriter.NotConfiguredException exc) {
                    ShotStore.delete(shot);
                    MAIN.post(() -> {
                        if (currentView != wrapper) return;
                        Toast.makeText(app, "请先在「灵感」里选择 test 文件夹", Toast.LENGTH_LONG).show();
                        dismissCurrent();
                        openMain(app);
                    });
                } catch (Exception exc) {
                    MAIN.post(() -> {
                        if (currentView != wrapper) {
                            ShotStore.delete(shot);
                            return;
                        }
                        currentShot = shot;
                        busy = false;
                        tagTxt.setText("写入失败：" + safeMessage(exc));
                        prompt.setEnabled(true);
                        ignore.setEnabled(true);
                        camera.setEnabled(true);
                        save.setText("重试收纳");
                        save.setEnabled(true);
                    });
                }
            });
        });
    }

    private static void loadThumbAsync(final Context app, final Uri uri,
                                       final ImageView target, final View ownerWrapper) {
        if (thumbTask != null) {
            thumbTask.cancel(true);
        }
        thumbTask = IO_EXEC.submit(new Runnable() {
            @Override
            public void run() {
                if (Thread.currentThread().isInterrupted()) return;
                Bitmap bmp = null;
                try {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    try (InputStream is = app.getContentResolver().openInputStream(uri)) {
                        if (is != null) BitmapFactory.decodeStream(is, null, bounds);
                    }
                    int sample = 1;
                    int minSide = Math.min(bounds.outWidth, bounds.outHeight);
                    while (minSide / (sample * 2) >= 220) {
                        sample *= 2;
                    }
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    try (InputStream is = app.getContentResolver().openInputStream(uri)) {
                        if (is != null) bmp = BitmapFactory.decodeStream(is, null, opts);
                    }
                } catch (Exception ignored) {
                }
                final Bitmap result = bmp;
                if (result != null) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (currentView == ownerWrapper && currentShot != null
                                    && Uri.fromFile(currentShot.file).equals(uri)) {
                                target.setImageBitmap(result);
                            } else {
                                result.recycle();
                            }
                        }
                    });
                }
            }
        });
    }

    private static void setCaptureIcon(ImageButton button, boolean attached) {
        Context app = button.getContext();
        int icon = app.getResources().getIdentifier(attached ? "setting_remove" : "capture_screen",
                "drawable", app.getPackageName());
        button.setImageResource(icon);
        button.setContentDescription(attached ? "移除截图" : "截取当前页面");
    }

    private static void hideKeyboard(Context app, View owner) {
        InputMethodManager ime = app.getSystemService(InputMethodManager.class);
        if (ime != null && owner.getWindowToken() != null) {
            ime.hideSoftInputFromWindow(owner.getWindowToken(), 0);
        }
    }

    // Detach the entire overlay and wait for the original app to regain focus before capture.
    private static final class ManualScreenshot {
        final CaptureAccessibilityService service;
        final String sourcePackage;
        final FrameLayout wrapper;
        final WindowManager wm;
        final WindowManager.LayoutParams params;
        final ScreenshotCapture.Callback callback;
        final long deadline = SystemClock.uptimeMillis() + 2000;
        final Runnable timeout = () -> finish(null);
        boolean detached;
        boolean finished;

        ManualScreenshot(CaptureAccessibilityService service, String sourcePackage, FrameLayout wrapper,
                         WindowManager wm, WindowManager.LayoutParams params, ScreenshotCapture.Callback callback) {
            this.service = service;
            this.sourcePackage = sourcePackage;
            this.wrapper = wrapper;
            this.wm = wm;
            this.params = params;
            this.callback = callback;
        }

        void start() {
            if (currentView != wrapper) return;
            WindowInsets insets = wrapper.getRootWindowInsets();
            if (insets != null && insets.isVisible(WindowInsets.Type.ime())) {
                if (SystemClock.uptimeMillis() >= deadline) finish(null);
                else MAIN.postDelayed(this::start, 50);
                return;
            }
            // A window's last buffer may remain on screen during the system exit animation.
            // Commit a transparent frame first, especially for Android 11–13 display capture.
            wrapper.getChildAt(0).setVisibility(View.INVISIBLE);
            MAIN.postDelayed(timeout, 3500);
            if (wrapper.isHardwareAccelerated()) {
                wrapper.getViewTreeObserver().registerFrameCommitCallback(this::detach);
                wrapper.invalidate();
            } else {
                wrapper.postOnAnimation(() -> wrapper.postOnAnimation(this::detach));
            }
        }

        void detach() {
            if (finished || currentView != wrapper) return;
            try {
                wm.removeViewImmediate(wrapper);
                detached = true;
            } catch (RuntimeException exc) {
                finish(null);
                return;
            }
            MAIN.postDelayed(this::captureOriginal, 230);
        }

        void captureOriginal() {
            if (finished || currentView != wrapper) return;
            int windowId = service.sourceWindowId(sourcePackage);
            if (windowId < 0) {
                if (SystemClock.uptimeMillis() >= deadline) finish(null);
                else MAIN.postDelayed(this::captureOriginal, 70);
                return;
            }
            ScreenshotCapture.capture(service, service, windowId, this::finish);
        }

        void finish(CapturedShot shot) {
            MAIN.removeCallbacks(timeout);
            if (finished || currentView != wrapper) {
                ShotStore.delete(shot);
                return;
            }
            finished = true;
            wrapper.getChildAt(0).setVisibility(View.VISIBLE);
            if (detached) {
                try {
                    wm.addView(wrapper, params);
                    wrapper.requestFocus();
                } catch (RuntimeException exc) {
                    ShotStore.delete(shot);
                    dismissCurrent();
                    Toast.makeText(service, "收纳窗已关闭，请重新复制链接", Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            callback.onCaptured(shot);
        }
    }

    private static String safeMessage(Exception exc) {
        String message = exc.getMessage();
        return (message == null || message.isEmpty()) ? "未知错误" : message;
    }

    private static void openMain(Context app) {
        Intent intent = new Intent(app, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    private static void markDismissed(String text) {
        if (text == null) return;
        dismissedHash = clipHash(text);
        dismissedAt = System.currentTimeMillis();
    }

    private static String clipHash(String text) {
        return Integer.toHexString(text.hashCode()) + ":" + text.length();
    }

    public static void dismissCurrent() {
        if (thumbTask != null) {
            thumbTask.cancel(true);
            thumbTask = null;
        }
        View view = currentView;
        WindowManager wm = currentWm;
        currentView = null;
        currentWm = null;
        currentHash = null;
        currentPrompt = null;
        currentLayout = null;
        busy = false;
        ShotStore.delete(currentShot);
        currentShot = null;
        if (view != null && wm != null && view.isAttachedToWindow()) {
            hideKeyboard(view.getContext(), view);
            try {
                wm.removeView(view);
            } catch (Exception ignored) {
            }
        }
    }
}
