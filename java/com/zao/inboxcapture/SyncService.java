package com.zao.inboxcapture;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.content.pm.PackageManager;
import android.os.Build;
import java.util.TreeSet;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class SyncService extends Service {
    private static final String CHANNEL = "computer_sync";
    private static final int NOTIFICATION_ID = 3107;
    private static final int INVITATION_ID = 3108;
    private static final String REQUESTS = "computer_requests";
    private static volatile boolean pairPageVisible;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // Shutdown and startup must remain ordered when activities or services are recreated.
    private static final ScheduledExecutorService ENGINE = Executors.newSingleThreadScheduledExecutor();
    private static boolean visible;
    private static Runnable pendingLeave;
    private ScheduledFuture<?> supervision;
    private boolean foreground;
    private ConnectivityManager connectivity;
    private Network defaultNetwork;
    private int transport;
    private final Runnable reconnect = () -> {
        if (foreground) ENGINE.execute(() -> SyncEngine.routeChanged(getApplicationContext()));
    };
    private final ConnectivityManager.NetworkCallback route = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            if (network.equals(defaultNetwork)) return;
            defaultNetwork = network;
            transport = 0;
            scheduleReconnect();
        }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (!network.equals(defaultNetwork)) return;
            int next = bearer(caps);
            if (transport != 0 && next != 0 && transport != next) scheduleReconnect();
            transport = next;
        }
        @Override public void onLost(Network network) {
            if (!network.equals(defaultNetwork)) return;
            defaultNetwork = null;
            transport = 0;
            scheduleReconnect();
        }
    };

    private static int bearer(NetworkCapabilities caps) {
        if (caps == null) return 0;
        int mask = 0;
        for (int type : new int[]{NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_VPN})
            if (caps.hasTransport(type)) mask |= 1 << type;
        return mask;
    }

    private void scheduleReconnect() {
        // A handover can report the old route disappearing just before announcing the replacement.
        MAIN.removeCallbacks(reconnect);
        MAIN.postDelayed(reconnect, 800);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("sync_service", MODE_PRIVATE);
    }

    static boolean isConfigured(Context context) { return prefs(context).getBoolean("paired", false); }
    static boolean background(Context context) { return prefs(context).getBoolean("background", true); }
    static boolean wantsService(Context context) {
        return isConfigured(context) || (background(context) && prefs(context).getBoolean("listenForRequests",false));
    }

    static void pairScreen(Context context,boolean open) {
        pairPageVisible=open;
        Context app=context.getApplicationContext();
        if (open) {
            prefs(app).edit().putBoolean("listenForRequests",true).apply();
            app.getSystemService(NotificationManager.class).cancel(INVITATION_ID);
            SyncLanInvites.open(app);
        } else SyncLanInvites.close();
    }
    static void requestAlerts(Activity activity) {
        if (Build.VERSION.SDK_INT<33 || activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED
                || prefs(activity).getBoolean("alertsAsked",false)) return;
        prefs(activity).edit().putBoolean("alertsAsked",true).apply();
        activity.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},3108);
    }
    static void markPaired(Context context) { prefs(context).edit().putBoolean("paired", true).apply(); }
    static void refreshTransport(Context context) {
        Context app = context.getApplicationContext();
        ENGINE.execute(() -> SyncEngine.pairingChanged(app));
    }
    static void clearPaired(Context context) {
        prefs(context).edit().remove("paired").apply();
        MAIN.post(() -> stopIfHidden(context.getApplicationContext()));
    }

    static void setBackground(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("background", enabled).apply();
        SyncLanInvites.background(context.getApplicationContext(),enabled && wantsService(context));
        if (!enabled) MAIN.post(() -> stopIfHidden(context.getApplicationContext()));
    }

    /** Call when an already-paired app or the pairing screen becomes visible. */
    static void enter(Context context) {
        Context app = context.getApplicationContext();
        visible = true;
        if (pendingLeave != null) MAIN.removeCallbacks(pendingLeave);
        try {
            app.startForegroundService(new Intent(app, SyncService.class));
        } catch (IllegalStateException | SecurityException denied) {
            SyncEngine.setStartDenied();
        }
    }

    static void leave(Context context) {
        visible = false;
        Context app = context.getApplicationContext();
        if (pendingLeave != null) MAIN.removeCallbacks(pendingLeave);
        // Let the next in-app activity resume before treating this as a background exit.
        pendingLeave = () -> stopIfHidden(app);
        MAIN.postDelayed(pendingLeave, 750);
    }

    private static void stopIfHidden(Context app) {
        if (!visible && (!wantsService(app) || !background(app)))
            app.stopService(new Intent(app, SyncService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "电脑同步", NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(REQUESTS, "电脑连接申请", NotificationManager.IMPORTANCE_DEFAULT));
        Intent open = new Intent(this, ComputerSyncActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent action = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setContentTitle("灵感 · 电脑同步").setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(action).setOnlyAlertOnce(true).setOngoing(true).build();
        try {
            startForeground(NOTIFICATION_ID, notification);
            foreground = true;
        } catch (IllegalStateException | SecurityException denied) {
            SyncEngine.setStartDenied();
            stopSelf();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!foreground || (intent == null && (!wantsService(this) || !background(this)))) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        SyncLanInvites.background(getApplicationContext(),background(this) && wantsService(this));
        if (supervision == null) {
            Context app = getApplicationContext();
            connectivity = getSystemService(ConnectivityManager.class);
            defaultNetwork = connectivity.getActiveNetwork();
            transport = defaultNetwork == null ? 0 : bearer(connectivity.getNetworkCapabilities(defaultNetwork));
            connectivity.registerDefaultNetworkCallback(route, MAIN);
            supervision = ENGINE.scheduleWithFixedDelay(() -> {
                SyncEngine.ensureStarted(app);
                if (!pairPageVisible && background(app)) notifyRequests(app);
            }, 0, 15, TimeUnit.SECONDS);
        }
        return START_STICKY;
    }

    private static void notifyRequests(Context app) {
        NotificationManager manager=app.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        try {
            SyncPairing.State state=SyncPairing.read(app);
            TreeSet<String> keys=new TreeSet<>();
            for (SyncPairing.DeviceRequest request:state.requests) keys.add("device/"+request.id);
            for (SyncPairing.Offer offer:state.offers) keys.add("folder/"+offer.peer+"/"+offer.id);
            if (pairPageVisible || !background(app)) return;
            String signature=android.text.TextUtils.join("\n",keys);
            if (signature.equals(prefs(app).getString("lastRequests",""))) return;
            if (keys.isEmpty()) manager.cancel(INVITATION_ID);
            else {
                boolean device=!state.requests.isEmpty();
                String title=device ? "电脑请求连接" : "电脑发来了共享文件夹";
                String label=device ? state.requests.get(0).name : state.offers.get(0).label;
                Intent open=new Intent(app,ComputerSyncActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                PendingIntent action=PendingIntent.getActivity(app,INVITATION_ID,open,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                manager.notify(INVITATION_ID,new Notification.Builder(app,REQUESTS)
                        .setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(title)
                        .setContentText(keys.size()==1 ? label : keys.size()+" 项申请待处理")
                        .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
                        .setContentIntent(action).build());
            }
            prefs(app).edit().putString("lastRequests",signature).apply();
        } catch (Exception unavailable) { /* The next supervision tick retries. */ }
    }

    @Override public void onTimeout(int startId, int type) {
        stopSelf();
    }

    @Override public void onDestroy() {
        foreground = false;
        SyncLanInvites.background(getApplicationContext(),false);
        if (connectivity != null) connectivity.unregisterNetworkCallback(route);
        MAIN.removeCallbacks(reconnect);
        if (supervision != null) {
            supervision.cancel(true);
            Context app = getApplicationContext();
            ENGINE.execute(() -> SyncEngine.stop(app));
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
