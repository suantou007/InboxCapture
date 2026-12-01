package com.zao.inboxcapture;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Paint;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.TextView;
import android.widget.Toast;

final class SyncPowerSettings {
    private SyncPowerSettings() {}

    static TextView link(Activity activity) {
        return new PowerLink(activity);
    }

    static boolean isExempt(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        return power != null && power.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    static boolean open(Activity activity) {
        Uri app = Uri.fromParts("package", activity.getPackageName(), null);
        boolean exempt = isExempt(activity);
        boolean canRequest = activity.checkSelfPermission(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                == PackageManager.PERMISSION_GRANTED;
        if (!exempt && canRequest &&
                launch(activity, new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app))) {
            return true;
        }
        // AOSP Settings exports this package-specific battery screen. Other systems may omit it.
        Intent powerPage = new Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", app)
                .setPackage("com.android.settings");
        if (launch(activity, powerPage)) return true;
        if (launch(activity, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))) {
            Toast.makeText(activity, exempt ? "在「电池」中恢复电池优化" : "在「电池」中允许后台运行",
                    Toast.LENGTH_SHORT).show();
            return true;
        }
        Toast.makeText(activity, "请在系统设置中打开「灵感」的电池设置", Toast.LENGTH_LONG).show();
        return false;
    }

    private static boolean launch(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    private static final class PowerLink extends TextView {
        PowerLink(Activity activity) {
            super(activity);
            setTextSize(14);
            setMinHeight(UiKit.dp(activity, 48));
            setGravity(Gravity.CENTER_VERTICAL);
            setFocusable(true);
            setPaintFlags(getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
            setOnClickListener(v -> {
                UiKit.hapticTick(v);
                open(activity);
            });
            refresh();
        }

        @Override public void onWindowFocusChanged(boolean hasFocus) {
            super.onWindowFocusChanged(hasFocus);
            if (hasFocus) refresh();
        }

        private void refresh() {
            boolean exempt = isExempt(getContext());
            String label = exempt ? "后台运行已打开" : "关闭省电限制";
            setText(label);
            setTextColor(exempt ? UiKit.OK_GREEN : UiKit.CORAL_ACCENT);
            setContentDescription(label + "，打开系统电池设置");
        }
    }
}
