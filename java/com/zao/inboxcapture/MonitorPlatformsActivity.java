package com.zao.inboxcapture;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Choose the platforms that may trigger the automatic capture prompt. */
public final class MonitorPlatformsActivity extends Activity {
    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        setTitle("监听平台");
        getWindow().setStatusBarColor(UiKit.PAPER_BG);
        getWindow().setNavigationBarColor(UiKit.PAPER_BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(UiKit.PAPER_BG);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(4), dp(20), dp(6));
        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(32);
        back.setTextColor(UiKit.PAPER_INK);
        back.setGravity(Gravity.CENTER);
        back.setContentDescription("返回收纳设置");
        back.setFocusable(true);
        back.setBackground(UiKit.rippleWrap(UiKit.roundRect(this, UiKit.PAPER_BG, 24), 0x1F474640));
        back.setOnClickListener(view -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView heading = new TextView(this);
        heading.setText(getTitle());
        heading.setTextSize(25);
        heading.setTextColor(UiKit.PAPER_INK);
        heading.setTypeface(Typeface.create("serif", Typeface.BOLD));
        heading.setAccessibilityHeading(true);
        bar.addView(heading);
        page.addView(bar);

        ScrollView scroll = new ScrollView(this);
        scroll.setPadding(dp(20), dp(8), dp(20), dp(20));
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(12), dp(2), dp(12), dp(2));
        rows.setBackground(UiKit.roundRect(this, UiKit.PAPER_SHEET, 14));
        ColorStateList tint = new ColorStateList(
                new int[][] { {android.R.attr.state_checked}, {} },
                new int[] { UiKit.CORAL_ACCENT, UiKit.PAPER_SECOND });
        for (String platform : Prefs.MONITOR_PLATFORMS) {
            if (rows.getChildCount() != 0) {
                View rule = new View(this);
                rule.setBackgroundColor(UiKit.PAPER_DIVIDER);
                rows.addView(rule, new LinearLayout.LayoutParams(-1, 1));
            }
            CheckBox choice = new CheckBox(this);
            choice.setText(NoteWriter.platformLabel(platform));
            choice.setTextSize(16);
            choice.setTextColor(UiKit.PAPER_INK);
            choice.setButtonTintList(tint);
            choice.setMinHeight(dp(56));
            choice.setPadding(dp(10), dp(6), dp(8), dp(6));
            choice.setChecked(Prefs.isPlatformMonitored(this, platform));
            choice.setOnCheckedChangeListener((button, checked) ->
                    Prefs.setPlatformMonitored(this, platform, checked));
            rows.addView(choice, new LinearLayout.LayoutParams(-1, -2));
        }
        scroll.addView(rows);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(page);
    }

    private int dp(int value) {
        return UiKit.dp(this, value);
    }
}
