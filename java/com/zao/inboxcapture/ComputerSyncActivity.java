package com.zao.inboxcapture;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ComputerSyncActivity extends Activity {
    private static final int MATCH = -1, WRAP = -2, PICK_TREE = 79;
    private static final int INK = UiKit.PAPER_INK, SOFT = UiKit.PAPER_SECOND, CORAL = UiKit.CORAL_ACCENT;
    private static final String[] MODES = {SyncPairing.READ, SyncPairing.WRITE, SyncPairing.BOTH};
    private static final String[] MODE_NAMES = {"只读", "只写", "读+写"};
    private static final String[] DIRECTIONS = {"电脑 → 手机", "手机 → 电脑", "手机 ↔ 电脑"};
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::refresh;
    private final Map<String, LinearLayout> views = new LinkedHashMap<>();
    private final Map<String,String> retryInputs = new LinkedHashMap<>();
    private TitleEditor titleEditor;
    private MobileLinkStore store;
    private SyncPairing.State state;
    private LinearLayout requests, links, backgroundDetails;
    private TextView localId, copyId, empty, serviceStatus;
    private ScrollView scroll;
    private String requestKey = "";
    private String pickDraft = "", offerPeer = "", offerId = "", offerUri = "", offerDraft = "", offerMode = SyncPairing.BOTH;
    private boolean waitingForAccess, reviewingOffer, visible, reading, working;
    private long enteredAt, lastSnapshotAt;
    private int missedReads;
    private boolean staleSnapshot;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = new MobileLinkStore(this);
        if (saved != null) {
            pickDraft = saved.getString("pickDraft", "");
            offerPeer = saved.getString("offerPeer", "");
            offerId = saved.getString("offerId", "");
            offerUri = saved.getString("offerUri", "");
            offerDraft = saved.getString("offerDraft", "");
            offerMode = saved.getString("offerMode", SyncPairing.BOTH);
            waitingForAccess = saved.getBoolean("waiting");
            reviewingOffer = saved.getBoolean("review");
        }
        getWindow().setStatusBarColor(UiKit.PAPER_BG);
        getWindow().setNavigationBarColor(UiKit.PAPER_BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        LinearLayout page = column();
        page.setBackgroundColor(UiKit.PAPER_BG);
        LinearLayout bar = row();
        inset(bar, 8, 4, 14, 6);
        bar.addView(icon("‹", "返回", this::finish));
        bar.addView(heading("连接电脑", 25), weight());
        TextView addLink = icon("＋", "新建链接", () -> {
            MobileLinkStore.Draft draft = store.add();
            if (state != null) { draft.mode = state.defaultMode; store.save(); }
            updateLinks();
            LinearLayout card = views.get("d:" + draft.id);
            if (card != null) scroll.post(() -> scroll.smoothScrollTo(0, links.getTop() + card.getTop()));
        });
        bar.addView(addLink);
        page.addView(bar);
        scroll = new ScrollView(this);
        LinearLayout body = column();
        body.setFocusableInTouchMode(true);
        inset(body, 18, 4, 18, 28);
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        LinearLayout identity = panel();
        LinearLayout idLine = row();
        idLine.addView(heading("本手机设备 ID", 15), weight());
        copyId = action("复制", () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            String id = SyncEngine.deviceId(this);
            if (clipboard != null && !id.isEmpty()) {
                clipboard.setPrimaryClip(ClipData.newPlainText("本手机设备 ID", id));
                toast("已复制设备 ID");
            }
        });
        idLine.addView(copyId);
        identity.addView(idLine);
        localId = text("", 14, INK);
        localId.setTypeface(Typeface.MONOSPACE);
        localId.setTextIsSelectable(true);
        identity.addView(localId);
        body.addView(identity);
        serviceStatus = text("正在启动同步服务…", 13, SOFT);
        inset(serviceStatus, 2, 8, 0, 0);
        body.addView(serviceStatus);
        LinearLayout linkSection = column();
        body.addView(linkSection);
        requests = column();
        linkSection.addView(requests);
        section(linkSection, "我的链接");
        links = column();
        linkSection.addView(links);
        empty = text("暂无链接", 14, SOFT);
        inset(empty, 2, 4, 0, 16);
        linkSection.addView(empty);
        LinearLayout background = panel();
        LinearLayout bgRow = row();
        bgRow.addView(heading("后台同步", 16), weight());
        Switch backgroundToggle = new Switch(this);
        backgroundToggle.setMinHeight(dp(44));
        backgroundToggle.setContentDescription("后台同步");
        backgroundToggle.setChecked(SyncService.background(this));
        bgRow.addView(backgroundToggle);
        background.addView(bgRow);
        backgroundDetails = column();
        background.addView(backgroundDetails);
        backgroundToggle.setOnCheckedChangeListener((button, enabled) -> {
            SyncService.setBackground(this, enabled);
            if (enabled) SyncService.requestAlerts(this);
            updatePower();
        });
        body.addView(background);
        body.addView(action("开源许可", this::showLicense));
        setContentView(page);
        showIdentity();
        updateLinks();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("pickDraft", pickDraft);
        out.putString("offerPeer", offerPeer);
        out.putString("offerId", offerId);
        out.putString("offerUri", offerUri);
        out.putString("offerDraft", offerDraft);
        out.putString("offerMode", offerMode);
        out.putBoolean("waiting", waitingForAccess);
        out.putBoolean("review", reviewingOffer);
    }
    @Override protected void onResume() {
        super.onResume();
        visible = true;
        enteredAt = SystemClock.elapsedRealtime();
        SyncService.pairScreen(this, true);
        SyncService.enter(this);
        if (SyncService.background(this)) SyncService.requestAlerts(this);
        showIdentity();
        updatePower();
        refresh();
    }
    @Override protected void onPause() {
        visible = false;
        handler.removeCallbacks(poll);
        SyncService.pairScreen(this, false);
        SyncService.leave(this);
        super.onPause();
    }
    private void updatePower() {
        backgroundDetails.removeAllViews();
        if (SyncService.background(this)) backgroundDetails.addView(SyncPowerSettings.link(this));
    }

    private void showIdentity() {
        String id = SyncEngine.deviceId(this);
        localId.setText(id.isEmpty() ? "正在读取…" : id);
        copyId.setEnabled(!id.isEmpty());
    }

    private void refresh() {
        handler.removeCallbacks(poll);
        if (!visible || reading || working) return;
        reading = true;
        WORK.execute(() -> {
            SyncPairing.State snapshot = null;
            try { snapshot = SyncPairing.read(getApplicationContext()); } catch (Exception ignored) {}
            final SyncPairing.State fresh = snapshot;
            handler.post(() -> {
                reading = false;
                if (!visible || working || isDestroyed()) return;
                long now = SystemClock.elapsedRealtime();
                if (fresh != null) {
                    state = fresh;
                    lastSnapshotAt = now;
                    missedReads = 0;
                    staleSnapshot = false;
                    serviceStatus.setVisibility(View.GONE);
                    if (!state.local.contentEquals(localId.getText())) localId.setText(state.local);
                    copyId.setEnabled(!state.local.isEmpty());
                } else if (state != null) {
                    missedReads++;
                    staleSnapshot = missedReads >= 3 || now - lastSnapshotAt >= 12000;
                    serviceStatus.setText(staleSnapshot ? "连接状态待确认，正在重连…" : "正在重新连接同步服务…");
                    serviceStatus.setVisibility(View.VISIBLE);
                } else {
                    String error = SyncEngine.failure();
                    boolean starting = error.isEmpty() && now - enteredAt < 15000;
                    serviceStatus.setText(starting ? "正在启动同步服务…" : error.isEmpty() ? "暂时无法读取同步服务，正在重试" : error);
                    serviceStatus.setVisibility(View.VISIBLE);
                    copyId.setEnabled(!SyncEngine.deviceId(this).isEmpty());
                }
                updateRequests();
                updateLinks();
                if (fresh != null) resumeOffer();
                handler.postDelayed(poll, fresh != null ? 3500 : state == null ? 1200 : 2500);
            });
        });
    }
    private interface Operation { void run() throws Exception; }
    private void run(Operation op, Runnable done) {
        if (working) { toast("正在处理上一个操作"); return; }
        working = true;
        handler.removeCallbacks(poll);
        WORK.execute(() -> {
            String message = "";
            try { op.run(); } catch (Exception e) {
                message = e.getMessage();
                if (message == null || message.isEmpty()) message = "操作未完成，请重试";
            }
            final String error = message;
            handler.post(() -> {
                working = false;
                if (isDestroyed() || isFinishing()) return;
                if (error.isEmpty()) {
                    if (done != null) done.run();
                } else if (visible) alert(error);
                refresh();
            });
        });
    }
    private SyncPairing.Peer peer(String id) {
        if (state != null) for (SyncPairing.Peer p : state.peers) if (p.id.equals(id)) return p;
        return null;
    }
    private String peerName(String id, String name) {
        return name.isEmpty() || name.equalsIgnoreCase("localhost") || name.equalsIgnoreCase(id)
                ? "电脑" : name;
    }
    private String source(String id) {
        SyncPairing.Peer p = peer(id);
        return peerName(id, p == null ? "" : p.name) + "\n" + id;
    }
    private void updateRequests() {
        StringBuilder key = new StringBuilder();
        if (state != null) {
            for (SyncPairing.DeviceRequest req : state.requests) key.append("D").append(req.id).append(req.name);
            for (SyncPairing.Offer offer : state.offers) key.append("F").append(offer.id).append(offer.label).append(source(offer.peer));
        }
        if (key.toString().equals(requestKey)) return;
        requestKey = key.toString();
        requests.removeAllViews();
        if (requestKey.isEmpty()) return;
        section(requests, "待处理申请");
        for (SyncPairing.DeviceRequest req : state.requests) {
            String name = peerName(req.id, req.name);
            requestCard("设备连接申请", name, req.id, () -> run(() -> SyncPairing.acceptDevice(this, req.id), null),
                    () -> run(() -> SyncPairing.dismissDevice(this, req.id), null));
        }
        for (SyncPairing.Offer offer : state.offers) {
            requestCard("文件夹共享申请", offer.label.isEmpty() ? offer.id : offer.label, source(offer.peer),
                    () -> beginOffer(offer), () -> run(() -> SyncPairing.dismissOffer(this, offer.peer, offer.id), null));
        }
    }
    private void requestCard(String kind, String name, String info, Runnable accept, Runnable ignore) {
        LinearLayout box = panel();
        box.addView(text(kind, 13, CORAL));
        box.addView(heading(name, 17));
        TextView details = text(info, 13, SOFT);
        details.setTextIsSelectable(true);
        box.addView(details);
        LinearLayout buttons = row();
        buttons.addView(action("接受", accept));
        buttons.addView(action("忽略", ignore));
        box.addView(buttons);
        addCard(requests, box);
    }
    private void updateLinks() {
        Set<String> shown = new HashSet<>();
        Set<String> draftedPeers = new HashSet<>();
        for (MobileLinkStore.Draft d : store.drafts) {
            draftedPeers.add(d.peer);
            drawLink("d:" + d.id, d, peer(d.peer), null, shown);
        }
        if (state != null) for (SyncPairing.Peer p : state.peers) {
            if (p.folders.isEmpty() && !draftedPeers.contains(p.id)) drawLink("p:" + p.id, null, p, null, shown);
            for (SyncPairing.Folder f : p.folders) drawLink("f:" + p.id + ":" + f.id, null, p, f, shown);
        }
        for (String key : new HashSet<>(views.keySet())) if (!shown.contains(key)) {
            if (titleEditor != null && titleEditor.key.equals(key)) {
                if (state == null) { shown.add(key); continue; }
                titleEditor.finish(false, false);
            }
            links.removeView(views.remove(key));
        }
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
    }
    private void drawLink(String key, MobileLinkStore.Draft draft, SyncPairing.Peer p, SyncPairing.Folder f, Set<String> shown) {
        shown.add(key);
        String id = draft == null ? p.id : draft.peer;
        String folder = f == null ? "" : f.id;
        String title = draft == null ? store.title(id, folder) : draft.title;
        String natural = f != null ? (f.label.isEmpty() ? f.id : f.label)
                : (draft != null && !draft.uri.isEmpty() ? leaf(uriPath(draft.uri))
                : id.isEmpty() ? "新链接" : peerName(id, p == null ? "" : p.name));
        String actualTitle = title.isEmpty() ? natural : title;
        String path = f != null ? f.path : draft == null ? "" : draftPath(draft);
        String mode = draft != null ? draft.mode : f != null ? f.mode : state.defaultMode;
        boolean online = !staleSnapshot && p != null && p.connected;
        String status = id.isEmpty() ? "待连接" : staleSnapshot || state == null ? "状态待确认" : p != null && p.paused ? "已关闭" : online ? "已连接"
                : p != null && p.confirmed ? "离线" : "等待连接";
        String signature = android.text.TextUtils.join("\u0001", new Object[]{actualTitle, title, path, mode, id, status,
                p == null ? "" : p.name, f == null ? "" : f.problem});
        LinearLayout box = views.get(key);
        if (box != null) {
            TextView badge = box.findViewWithTag("connectionState");
            if (!status.contentEquals(badge.getText())) {
                badge.setText(status);
                badge.setTextColor(online ? UiKit.OK_GREEN : SOFT);
            }
            TextView toggle = box.findViewWithTag("peerToggle");
            if (toggle != null && p != null) {
                toggle.setText(p.paused ? "打开连接" : "关闭连接");
                toggle.setEnabled(!staleSnapshot);
            }
            if (signature.equals(box.getTag()) || titleEditor != null && titleEditor.key.equals(key)) return;
        }
        if (box == null) { box = panel(); views.put(key, box); addCard(links, box); }
        box.setTag(signature);
        box.removeAllViews();
        LinearLayout top = row();
        TextView name = heading(actualTitle, 18);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setMinimumHeight(dp(44));
        name.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleSlot = column();
        Runnable rename = () -> {
            if (titleEditor != null) titleEditor.finish(true, false);
            titleEditor = new TitleEditor(key, titleSlot, name, draft, id, folder, natural);
            titleEditor.begin();
        };
        name.setOnLongClickListener(v -> { rename.run(); return true; });
        name.setFocusable(true);
        name.setOnClickListener(new View.OnClickListener() {
            long last;
            public void onClick(View v) {
                long time = SystemClock.elapsedRealtime();
                if (time - last <= android.view.ViewConfiguration.getDoubleTapTimeout()) { last = 0; rename.run(); }
                else last = time;
            }
        });
        name.setContentDescription(actualTitle + "，双击或长按重命名");
        titleSlot.addView(name);
        top.addView(titleSlot, weight());
        TextView badge = text(status, 13, online ? UiKit.OK_GREEN : SOFT);
        badge.setTag("connectionState");
        top.addView(badge);
        if (draft != null) top.addView(icon("×", "移除草稿", () -> {
            store.remove(draft);
            updateLinks();
        }));
        box.addView(top);
        box.addView(text("手机文件夹", 13, SOFT));
        if (f != null) box.addView(text(path, 15, INK));
        else box.addView(action(path.isEmpty() ? "选择文件夹" : path + "  ›", () -> {
            MobileLinkStore.Draft target = draft == null ? draftForPeer(id, mode) : draft;
            chooseDraftFolder(target);
        }));
        label(box, "电脑");
        if (id.isEmpty() && draft != null) connectionInput(box, draft);
        else {
            LinearLayout row = row();
            row.addView(text(peerName(id, p == null ? "" : p.name), 16, INK), weight());
            if (p != null) {
                TextView toggle = action(p.paused ? "打开连接" : "关闭连接", () -> {
                    SyncPairing.Peer current = peer(id);
                    if (current != null && !staleSnapshot)
                        run(() -> SyncPairing.setDevicePaused(this,id,!current.paused),null);
                });
                toggle.setTag("peerToggle");
                toggle.setEnabled(!staleSnapshot);
                row.addView(toggle);
            }
            row.addView(icon("×", f == null ? "解除电脑连接" : "解除本链接的文件夹共享", () -> disconnect(draft, id, folder, actualTitle)));
            box.addView(row);
            TextView identifier = text(id, 12, SOFT);
            identifier.setTypeface(Typeface.MONOSPACE);
            identifier.setTextIsSelectable(true);
            box.addView(identifier);
            if (p != null && !p.connected && !p.paused && !staleSnapshot) {
                LinearLayout retry = row();
                EditText hint = input(retryInputs.getOrDefault(id,""),"电脑配对信息（可选）");
                retry.addView(hint,weight());
                hint.addTextChangedListener(new TextWatcher() {
                    public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
                    public void afterTextChanged(Editable s) {}
                    public void onTextChanged(CharSequence s,int start,int before,int count) {
                        retryInputs.put(id,s.toString());
                    }
                });
                retry.addView(action("重试连接",() -> {
                    String value = hint.getText().toString().trim();
                    run(() -> SyncPairing.retryDevice(this,id,value),() -> {
                        hint.setText("");
                        retryInputs.remove(id);
                        toast("已重新请求连接");
                    });
                }));
                box.addView(retry);
            }
            if (f == null && online) box.addView(text("等待电脑共享文件夹", 13, SOFT));
        }
        label(box, "同步方式");
        box.addView(modes(mode, selected -> {
            if (f != null) run(() -> SyncPairing.setMode(this, id, folder, selected), null);
            else {
                MobileLinkStore.Draft target = draft == null ? draftForPeer(id, mode) : draft;
                target.mode = selected;
                store.save();
                updateLinks();
            }
        }));
        if (f != null && !f.problem.isEmpty()) box.addView(text(f.problem, 13, UiKit.WARN_AMBER));
    }
    private MobileLinkStore.Draft draftForPeer(String peer, String mode) {
        MobileLinkStore.Draft d = store.add();
        d.peer = peer;
        d.mode = mode;
        d.title = store.title(peer, "");
        store.save();
        return d;
    }
    private void connectionInput(LinearLayout box, MobileLinkStore.Draft draft) {
        LinearLayout line = row();
        EditText input = input(draft.input, "粘贴电脑设备 ID 或配对信息");
        line.addView(input, weight());
        Runnable connect = () -> {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) return;
            InputMethodManager ime = getSystemService(InputMethodManager.class);
            if (ime != null) ime.hideSoftInputFromWindow(input.getWindowToken(), 0);
            String[] accepted = {""};
            run(() -> accepted[0] = SyncPairing.configureDevice(this, raw), () -> {
                if (store.find(draft.id) == null) return;
                draft.peer = accepted[0];
                draft.input = "";
                store.save();
                updateLinks();
            });
        };
        TextView confirm = action("确认连接", connect);
        confirm.setEnabled(!draft.input.trim().isEmpty());
        confirm.setAlpha(confirm.isEnabled() ? 1f : .45f);
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void afterTextChanged(Editable s) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                draft.input = s.toString();
                store.save();
                confirm.setEnabled(!draft.input.trim().isEmpty());
                confirm.setAlpha(confirm.isEnabled() ? 1f : .45f);
            }
        });
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            connect.run(); return true;
        });
        line.addView(confirm);
        box.addView(line);
    }
    private final class TitleEditor {
        final String key, peer, folder, fallback;
        final MobileLinkStore.Draft draft;
        final LinearLayout slot;
        final TextView label;
        EditText field;

        TitleEditor(String key, LinearLayout slot, TextView label, MobileLinkStore.Draft draft,
                    String peer, String folder, String fallback) {
            this.key = key; this.slot = slot; this.label = label; this.draft = draft;
            this.peer = peer; this.folder = folder; this.fallback = fallback;
        }
        void begin() {
            field = new EditText(ComputerSyncActivity.this) {
                @Override public boolean onKeyPreIme(int code, KeyEvent event) {
                    if (code == KeyEvent.KEYCODE_BACK && titleEditor == TitleEditor.this) {
                        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) finish(false, true);
                        return true;
                    }
                    return super.onKeyPreIme(code, event);
                }
            };
            field.setSingleLine(true);
            field.setInputType(InputType.TYPE_CLASS_TEXT);
            field.setImeOptions(EditorInfo.IME_ACTION_DONE);
            field.setTextSize(17);
            field.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            field.setTextColor(INK);
            field.setContentDescription("链接名称");
            field.setHint(fallback);
            field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
            String current = draft != null ? draft.title : store.title(peer, folder);
            field.setText(current.isEmpty() ? fallback : current);
            field.setMinHeight(dp(44));
            inset(field, 6, 0, 6, 0);
            slot.removeView(label);
            slot.addView(field);
            field.requestFocus();
            field.selectAll();
            field.setOnFocusChangeListener((v, focused) -> { if (!focused) finish(true, false); });
            field.setOnKeyListener((v, code, event) -> {
                if (code == KeyEvent.KEYCODE_ESCAPE) {
                    if (event.getAction() == KeyEvent.ACTION_UP) finish(false, true);
                    return true;
                }
                return false;
            });
            field.setOnEditorActionListener((v, action, event) -> {
                boolean enter = event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER);
                if (action != EditorInfo.IME_ACTION_DONE && !enter) return false;
                if (enter && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.getText()) >= 0)
                    return false;
                if (!enter || event.getAction() == KeyEvent.ACTION_DOWN) finish(true, true);
                return true;
            });
            field.post(() -> {
                InputMethodManager ime = getSystemService(InputMethodManager.class);
                if (titleEditor == this && ime != null) ime.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
            });
        }
        void finish(boolean save, boolean hideIme) {
            if (titleEditor != this) return;
            titleEditor = null;
            field.setOnFocusChangeListener(null);
            if (save) {
                String title = field.getText().toString().trim();
                if (draft != null) { draft.title = title; store.save(); }
                else store.title(peer, folder, title);
                String shown = title.isEmpty() ? fallback : title;
                label.setText(shown);
                label.setContentDescription(shown + "，双击或长按重命名");
            }
            InputMethodManager ime = getSystemService(InputMethodManager.class);
            if (hideIme && ime != null) ime.hideSoftInputFromWindow(field.getWindowToken(), 0);
            slot.removeView(field);
            slot.addView(label);
        }
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (titleEditor != null && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            android.graphics.Rect bounds = new android.graphics.Rect();
            titleEditor.field.getGlobalVisibleRect(bounds);
            if (!bounds.contains((int) event.getRawX(), (int) event.getRawY())) titleEditor.finish(true, true);
        }
        return super.dispatchTouchEvent(event);
    }
    @Override public void onBackPressed() {
        if (titleEditor != null) titleEditor.finish(false, true);
        else super.onBackPressed();
    }
    private void disconnect(MobileLinkStore.Draft draft, String peer, String folder, String title) {
        SyncPairing.Peer p = peer(peer);
        boolean anotherDraft = false;
        for (MobileLinkStore.Draft d : store.drafts) if (d != draft && peer.equals(d.peer)) anotherDraft = true;
        boolean clearOnlyDraft = draft != null && (anotherDraft || p != null && !p.folders.isEmpty());
        String question = !folder.isEmpty() ? "解除这个文件夹的共享？" : clearOnlyDraft ? "从这个草稿移除电脑？" : "解除这台电脑的连接？";
        Runnable clear = () -> {
            if (draft != null) { draft.peer = draft.input = ""; store.save(); }
            updateLinks();
        };
        new AlertDialog.Builder(this).setTitle(question).setMessage(title + "\n" + peer)
                .setNegativeButton("取消", null).setPositiveButton("解除", (d, w) -> {
                    if (clearOnlyDraft) clear.run();
                    else run(() -> SyncPairing.disconnect(this, peer, folder), clear);
                }).show();
    }
    private void chooseDraftFolder(MobileLinkStore.Draft draft) {
        if (Prefs.treeUri(this).isEmpty()) { pickTree(draft.id); return; }
        new AlertDialog.Builder(this).setTitle("手机文件夹")
                .setItems(new String[]{destination(""), "选择其他文件夹…"}, (d, n) -> {
                    if (n == 1) pickTree(draft.id);
                    else { draft.uri = ""; draft.useCapture = true; store.save(); updateLinks(); }
                }).show();
    }
    private void pickTree(String draft) {
        pickDraft = draft;
        reviewingOffer = false;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try { startActivityForResult(intent, PICK_TREE); }
        catch (android.content.ActivityNotFoundException e) { toast("无法打开系统文件夹选择器"); }
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_TREE) return;
        String target = pickDraft;
        pickDraft = "";
        boolean forOffer = target.isEmpty() && !offerId.isEmpty();
        if (forOffer) reviewingOffer = true;
        if (result == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            try {
                if (!"com.android.externalstorage.documents".equals(uri.getAuthority())
                        || !DocumentsContract.isTreeUri(uri) || (data.getFlags() & flags) != flags)
                    throw new IllegalArgumentException();
                String treeId = DocumentsContract.getTreeDocumentId(uri);
                if (treeId.indexOf(':') < 1 || treeId.endsWith(":")) throw new IllegalArgumentException();
                getContentResolver().takePersistableUriPermission(uri, flags);
                if (forOffer) offerUri = uri.toString();
                else {
                    MobileLinkStore.Draft d = store.find(target);
                    if (d != null) { d.uri = uri.toString(); d.useCapture = false; store.save(); }
                }
            } catch (RuntimeException e) { toast("请选择手机存储或 SD 卡中可读写的文件夹"); }
        }
        updateLinks();
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 86) refresh();
    }
    private void beginOffer(SyncPairing.Offer offer) {
        offerPeer = offer.peer;
        offerId = offer.id;
        offerDraft = offerUri = "";
        offerMode = state.defaultMode;
        MobileLinkStore.Draft only = null;
        for (MobileLinkStore.Draft d : store.drafts) if (d.peer.equals(offer.peer)) {
            if (only != null) { only = null; break; }
            only = d;
        }
        if (only != null) { offerDraft = only.id; offerUri = only.uri; offerMode = only.mode; }
        SyncPairing.Folder existing = existingFolder(offerId);
        if (existing != null) offerMode = existing.mode;
        reviewingOffer = true;
        showOffer(offer);
    }
    private SyncPairing.Folder existingFolder(String id) {
        if (state != null) for (SyncPairing.Peer p : state.peers) for (SyncPairing.Folder folder : p.folders)
            if (id.equals(folder.id)) return folder;
        return null;
    }
    private AlertDialog offerDialog;
    private void resumeOffer() {
        if (state == null || offerId.isEmpty() || !visible) return;
        if (waitingForAccess) {
            waitingForAccess = false;
            if (!SyncStorage.needsAllFilesAccess(this)) reviewingOffer = true;
            else toast("仍需文件访问权限才能共享");
        }
        if (!reviewingOffer || offerDialog != null && offerDialog.isShowing()) return;
        for (SyncPairing.Offer o : state.offers) if (o.peer.equals(offerPeer) && o.id.equals(offerId)) {
            showOffer(o); return;
        }
        clearOffer();
    }
    private void clearOffer() {
        offerId = offerPeer = offerUri = offerDraft = "";
        reviewingOffer = waitingForAccess = false;
    }
    private void showOffer(SyncPairing.Offer offer) {
        reviewingOffer = true;
        LinearLayout body = column();
        inset(body, 22, 8, 22, 4);
        body.addView(heading(offer.label.isEmpty() ? offer.id : offer.label, 17));
        body.addView(text(source(offer.peer), 13, SOFT));
        label(body, "手机文件夹");
        SyncPairing.Folder existing = existingFolder(offer.id);
        if (existing != null) body.addView(text("此共享已使用 " + existing.path, 13, SOFT));
        String path = destination(offerUri);
        body.addView(action(path.isEmpty() ? "选择文件夹  ›" : path + "  ›", () -> {
            reviewingOffer = false;
            offerDialog.dismiss();
            chooseOfferDestination(offer);
        }));
        label(body, "同步方式");
        LinearLayout strip = modes(offerMode, selected -> {
            if (existing != null) { toast("这个文件夹已与其他电脑共享，请沿用原同步方式"); return; }
            offerMode = selected;
            offerDialog.dismiss();
            showOffer(offer);
        });
        body.addView(strip);
        offerDialog = new AlertDialog.Builder(this).setTitle("接受文件夹共享").setView(body)
                .setNegativeButton("取消", (d, w) -> clearOffer())
                .setPositiveButton("确认共享", (d, w) -> approveOffer(offer))
                .setOnCancelListener(d -> clearOffer()).create();
        offerDialog.show();
        offerDialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!path.isEmpty());
    }
    private void chooseOfferDestination(SyncPairing.Offer offer) {
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        java.util.ArrayList<MobileLinkStore.Draft> options = new java.util.ArrayList<>();
        if (!Prefs.treeUri(this).isEmpty()) { names.add(destination("")); options.add(null); }
        for (MobileLinkStore.Draft d : store.drafts) if (d.peer.equals(offer.peer) && !draftPath(d).isEmpty()) {
            names.add((d.title.isEmpty() ? "链接草稿" : d.title) + " · " + draftPath(d));
            options.add(d);
        }
        if (options.isEmpty()) { pickTree(""); return; }
        names.add("选择其他文件夹…");
        new AlertDialog.Builder(this).setTitle("手机文件夹").setItems(names.toArray(new String[0]), (dialog, i) -> {
            if (i == options.size()) { pickTree(""); return; }
            MobileLinkStore.Draft selected = options.get(i);
            offerDraft = selected == null ? "" : selected.id;
            offerUri = selected == null ? "" : selected.uri;
            if (selected != null && existingFolder(offer.id) == null) offerMode = selected.mode;
            showOffer(offer);
        }).setOnCancelListener(d -> showOffer(offer)).show();
    }
    private void approveOffer(SyncPairing.Offer offer) {
        reviewingOffer = false;
        if (SyncStorage.needsAllFilesAccess(this)) {
            new AlertDialog.Builder(this).setTitle("允许访问同步文件夹")
                    .setMessage("同步引擎需要系统文件访问权限，才能读写所选的手机文件夹。")
                    .setNegativeButton("取消", (d, w) -> clearOffer())
                    .setPositiveButton("去授权", (d, w) -> {
                        waitingForAccess = true;
                        try { SyncStorage.requestAccess(this); }
                        catch (RuntimeException e) { waitingForAccess = false; toast("请在系统设置中允许文件访问"); }
                    }).show();
            return;
        }
        String id = offerDraft, peer = offer.peer, folder = offer.id, mode = offerMode, uri = offerUri;
        run(() -> SyncPairing.accept(this, peer, folder, mode, uri), () -> {
            MobileLinkStore.Draft d = store.find(id);
            String title = d == null ? store.title(peer, "") : d.title;
            if (!title.isEmpty()) store.title(peer, folder, title);
            if (d != null) store.remove(d);
            clearOffer();
        });
    }
    private String destination(String uri) {
        String value = uri.isEmpty() ? Prefs.treeUri(this) : uri;
        return value.isEmpty() ? "" : uriPath(value);
    }
    private String draftPath(MobileLinkStore.Draft draft) {
        return draft.uri.isEmpty() && !draft.useCapture ? "" : destination(draft.uri);
    }
    private String uriPath(String value) {
        try {
            String id = DocumentsContract.getTreeDocumentId(Uri.parse(value));
            int colon = id.indexOf(':');
            if (colon > 0) return (id.substring(0, colon).equalsIgnoreCase("primary") ? "手机存储" : id.substring(0, colon))
                    + "/" + id.substring(colon + 1);
            return id;
        } catch (RuntimeException e) { return value; }
    }
    private static String leaf(String name) { return name.substring(name.lastIndexOf('/') + 1); }
    private interface ModeSelection { void select(String value); }
    private LinearLayout modes(String selected, ModeSelection onSelect) {
        LinearLayout group = row();
        group.setBackground(UiKit.roundRect(this, UiKit.PAPER_MUTED_BG, 8));
        inset(group, 3, 3, 3, 3);
        for (int i = 0; i < MODES.length; i++) {
            String mode = MODES[i];
            boolean active = mode.equals(selected);
            TextView item = text(MODE_NAMES[i], 14, active ? CORAL : SOFT);
            item.setGravity(Gravity.CENTER);
            item.setMinHeight(dp(44));
            item.setSelected(active);
            item.setFocusable(true);
            item.setContentDescription(MODE_NAMES[i] + "，" + DIRECTIONS[i] + (active ? "，已选择" : ""));
            if (active) item.setBackground(UiKit.roundRect(this, UiKit.PAPER_SHEET, 6));
            item.setOnClickListener(v -> { if (!active) onSelect.select(mode); });
            group.addView(item, weight());
        }
        return group;
    }
    private void showLicense() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                getAssets().open("syncthing/NOTICE.txt"), StandardCharsets.UTF_8))) {
            StringBuilder notice = new StringBuilder(); String line;
            while ((line = in.readLine()) != null) notice.append(line).append('\n');
            TextView copy = text(notice.toString(), 13, INK);
            inset(copy, 20, 12, 20, 12);
            copy.setTextIsSelectable(true);
            android.text.util.Linkify.addLinks(copy, android.text.util.Linkify.WEB_URLS);
            ScrollView contents = new ScrollView(this); contents.addView(copy);
            new AlertDialog.Builder(this).setTitle("开源许可").setView(contents).setPositiveButton("完成", null).show();
        } catch (java.io.IOException e) { toast("无法读取许可文件"); }
    }
    private int dp(int n) { return UiKit.dp(this, n); }
    private void inset(View v, int left, int top, int right, int bottom) { v.setPadding(dp(left), dp(top), dp(right), dp(bottom)); }
    private LinearLayout column() { LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL); return v; }
    private LinearLayout row() { LinearLayout v = new LinearLayout(this); v.setGravity(Gravity.CENTER_VERTICAL); return v; }
    private LinearLayout panel() {
        LinearLayout box = column();
        inset(box, 15, 9, 15, 14);
        box.setBackground(UiKit.roundRectBordered(this, UiKit.PAPER_SHEET, 14, UiKit.PAPER_DIVIDER, 1));
        return box;
    }
    private void addCard(LinearLayout parent, LinearLayout box) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.bottomMargin = dp(10); parent.addView(box, params);
    }
    private void section(LinearLayout parent, String name) {
        TextView title = heading(name, 18); inset(title, 2, 20, 0, 8); parent.addView(title);
    }
    private void label(LinearLayout parent, String name) {
        TextView title = text(name, 13, SOFT); inset(title, 0, 12, 0, 4); parent.addView(title);
    }
    private LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, WRAP, 1); }
    private TextView text(String value, int size, int color) {
        TextView v = new TextView(this); v.setText(value); v.setTextSize(size); v.setTextColor(color); return v;
    }
    private TextView heading(String name, int size) {
        TextView v = text(name, size, INK); v.setTypeface(Typeface.DEFAULT, Typeface.BOLD); return v;
    }
    private TextView action(String name, Runnable run) {
        TextView v = text(name, 14, CORAL);
        v.setGravity(Gravity.CENTER_VERTICAL); v.setMinHeight(dp(44)); inset(v, 6, 0, 6, 0);
        v.setFocusable(true); v.setOnClickListener(btn -> run.run()); return v;
    }
    private TextView icon(String glyph, String name, Runnable run) {
        TextView v = action(glyph, run);
        v.setGravity(Gravity.CENTER); v.setMinWidth(dp(44)); v.setTextSize(24); v.setContentDescription(name); return v;
    }
    private EditText input(String value, String hint) {
        EditText v = new EditText(this);
        v.setSingleLine(true); v.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        v.setTextSize(14); v.setTextColor(INK); v.setHintTextColor(SOFT); v.setText(value); v.setHint(hint);
        inset(v, 9, 3, 9, 3); v.setMinimumHeight(dp(44));
        v.setBackground(UiKit.roundRectBordered(this, UiKit.PAPER_SHEET, 8, UiKit.PAPER_DIVIDER, 1));
        return v;
    }
    private void alert(String message) { new AlertDialog.Builder(this).setMessage(message).setPositiveButton("好", null).show(); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }
}
