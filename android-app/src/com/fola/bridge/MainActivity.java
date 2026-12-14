package com.fola.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.autofill.AutofillManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 10;

    private LiquidAuroraView auroraView;
    private View topBarContainer;
    private View bottomDockContainer;

    private View statusDot;
    private TextView statusPillText;
    private TextView powerBtn;
    private TextView stateTitleText;
    private TextView stateSubText;
    private View upGlowBar;
    private View downGlowBar;

    private LinearLayout wakePillBtn;
    private View wakeDot;
    private TextView wakePillText;
    private TextView pttDockBtn;

    private View sheetScrim;
    private LinearLayout sheetPanel;
    private TextView sheetTelemetryText;
    private TextView sheetMuteSpkBtn;
    private TextView sheetVolKeyBtn;
    private TextView sheetVolPermBtn;
    private boolean sheetOpen = false;
    private boolean orbPressed = false;
    private long lastDownlinkActiveMs = 0L;

    // Foreground zero-permission volume key long-press state
    private boolean fgVolDown = false;
    private boolean fgVolLongTriggered = false;
    private boolean fgVolPttActive = false;
    private int fgVolKeyCode = KeyEvent.KEYCODE_VOLUME_DOWN;
    private final Runnable fgVolLongTask = () -> {
        if (!fgVolDown) return;
        VoiceService svc = VoiceService.instance;
        if (svc == null || !svc.connected) return;
        fgVolLongTriggered = true;
        fgVolPttActive = svc.onVolumeKeyLongPressStart("音量键");
        refreshUi();
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable pill(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private GradientDrawable gradientPill(int startColor, int endColor, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{startColor, endColor});
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        getWindow().getDecorView().setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        AutofillManager afm = getSystemService(AutofillManager.class);
        if (afm != null) afm.cancel();

        prefs = getSharedPreferences("fola", MODE_PRIVATE);
        migratePrefsIfNeeded();

        if (getIntent() != null && getIntent().hasExtra("initial_token")) {
            String t = getIntent().getStringExtra("initial_token");
            if (t != null && !t.trim().isEmpty()) {
                prefs.edit().putString("token", t.trim()).apply();
            }
            getIntent().removeExtra("initial_token");
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF030509);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        setContentView(root);

        // Layer 0: Full-bleed Liquid Aurora fluid canvas
        auroraView = new LiquidAuroraView(this);
        root.addView(auroraView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Layer 1: Center blind-operable Hold-to-Talk orb touch zone
        View orbHitZone = new View(this);
        orbHitZone.setBackgroundColor(Color.TRANSPARENT);
        FrameLayout.LayoutParams hitLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        hitLp.topMargin = dp(84);
        hitLp.bottomMargin = dp(126);
        root.addView(orbHitZone, hitLp);
        bindPttTouch(orbHitZone, true);

        // Layer 2: Top minimal floating chrome
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(20), dp(42), dp(20), dp(10));
        topBarContainer = topBar;

        // Left glass status capsule
        LinearLayout statusPill = new LinearLayout(this);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setPadding(dp(14), dp(9), dp(14), dp(9));
        statusPill.setBackground(pill(0x14FFFFFF, 0x22FFFFFF, 99));
        statusPill.setOnClickListener(v -> toggleConnection());

        statusDot = new View(this);
        statusDot.setBackground(pill(0xFF64748B, 0, 99));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(8);
        statusPill.addView(statusDot, dotLp);

        statusPillText = new TextView(this);
        statusPillText.setText("未连接 · 点击连接");
        statusPillText.setTextSize(12.5f);
        statusPillText.setTypeface(Typeface.MONOSPACE);
        statusPillText.setTextColor(0xFFE2E8F0);
        statusPillText.setMaxLines(1);
        statusPillText.setEllipsize(TextUtils.TruncateAt.END);
        statusPill.addView(statusPillText);

        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        pillLp.rightMargin = dp(10);
        topBar.addView(statusPill, pillLp);

        // Right circular connect/disconnect button
        powerBtn = makeCircleIconButton("连接", 0x1638BDF8, 0x4438BDF8, 0xFF7DD3FC);
        powerBtn.setTextSize(12);
        powerBtn.setOnClickListener(v -> toggleConnection());
        LinearLayout.LayoutParams pwrLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        pwrLp.rightMargin = dp(8);
        topBar.addView(powerBtn, pwrLp);

        // Right circular drawer button
        TextView moreBtn = makeCircleIconButton("···", 0x14FFFFFF, 0x24FFFFFF, 0xFFE2E8F0);
        moreBtn.setTextSize(16);
        moreBtn.setOnClickListener(v -> setSheetOpen(true));
        topBar.addView(moreBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));

        root.addView(topBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Layer 3: Center-lower state typography & ultra-thin dual audio bar (below orb, non-interactive)
        LinearLayout captionBox = new LinearLayout(this);
        captionBox.setOrientation(LinearLayout.VERTICAL);
        captionBox.setGravity(Gravity.CENTER_HORIZONTAL);
        captionBox.setPadding(dp(28), 0, dp(28), 0);

        stateTitleText = new TextView(this);
        stateTitleText.setText("点击光球连接");
        stateTitleText.setTextSize(24);
        stateTitleText.setLetterSpacing(0.03f);
        stateTitleText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        stateTitleText.setTextColor(0xF5F8FAFC);
        stateTitleText.setGravity(Gravity.CENTER);
        captionBox.addView(stateTitleText);

        stateSubText = new TextView(this);
        stateSubText.setText("Tailscale 直连 · 零串音进程独立通道");
        stateSubText.setTextSize(13);
        stateSubText.setTextColor(0xFF94A3B8);
        stateSubText.setGravity(Gravity.CENTER);
        stateSubText.setPadding(0, dp(7), 0, dp(14));
        stateSubText.setMaxLines(2);
        stateSubText.setEllipsize(TextUtils.TruncateAt.END);
        captionBox.addView(stateSubText);

        // Ultra-thin glowing micro-energy strip (uplink cyan + downlink indigo)
        LinearLayout microMeters = new LinearLayout(this);
        microMeters.setOrientation(LinearLayout.HORIZONTAL);
        microMeters.setGravity(Gravity.CENTER);
        FrameLayout upTrack = new FrameLayout(this);
        upTrack.setBackground(pill(0x18FFFFFF, 0, 99));
        upGlowBar = new View(this);
        upGlowBar.setBackground(pill(0xFF22D3EE, 0, 99));
        upTrack.addView(upGlowBar, new FrameLayout.LayoutParams(dp(4), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END));

        FrameLayout downTrack = new FrameLayout(this);
        downTrack.setBackground(pill(0x18FFFFFF, 0, 99));
        downGlowBar = new View(this);
        downGlowBar.setBackground(pill(0xFF818CF8, 0, 99));
        downTrack.addView(downGlowBar, new FrameLayout.LayoutParams(dp(4), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START));

        LinearLayout.LayoutParams mtLp1 = new LinearLayout.LayoutParams(dp(64), dp(3));
        mtLp1.rightMargin = dp(6);
        LinearLayout.LayoutParams mtLp2 = new LinearLayout.LayoutParams(dp(64), dp(3));
        microMeters.addView(upTrack, mtLp1);
        microMeters.addView(downTrack, mtLp2);
        captionBox.addView(microMeters);

        FrameLayout.LayoutParams capLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        capLp.bottomMargin = dp(136);
        root.addView(captionBox, capLp);

        // Layer 4: Bottom Floating Minimal Dock
        LinearLayout bottomDock = new LinearLayout(this);
        bottomDock.setOrientation(LinearLayout.HORIZONTAL);
        bottomDock.setGravity(Gravity.CENTER_VERTICAL);
        bottomDock.setPadding(dp(20), dp(10), dp(20), dp(28));
        bottomDockContainer = bottomDock;

        // Left glass wake-word pill
        wakePillBtn = new LinearLayout(this);
        wakePillBtn.setOrientation(LinearLayout.HORIZONTAL);
        wakePillBtn.setGravity(Gravity.CENTER);
        wakePillBtn.setBackground(pill(0x14FFFFFF, 0x24FFFFFF, 22));
        wakePillBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            boolean next = !prefs.getBoolean("wake", true);
            prefs.edit().putBoolean("wake", next).apply();
            if (VoiceService.instance != null) VoiceService.instance.syncGateConfig(false);
            refreshUi();
        });

        wakeDot = new View(this);
        wakeDot.setBackground(pill(0xFF22D3EE, 0, 99));
        LinearLayout.LayoutParams wdLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        wdLp.rightMargin = dp(8);
        wakePillBtn.addView(wakeDot, wdLp);

        wakePillText = new TextView(this);
        wakePillText.setText("口袋唤醒 · 开");
        wakePillText.setTextSize(13.5f);
        wakePillText.setTypeface(null, Typeface.BOLD);
        wakePillText.setTextColor(0xFFCFFAFE);
        wakePillBtn.addView(wakePillText);

        LinearLayout.LayoutParams wakeLp = new LinearLayout.LayoutParams(0, dp(54), 1f);
        wakeLp.rightMargin = dp(12);
        bottomDock.addView(wakePillBtn, wakeLp);

        // Right primary Hold-to-Talk / Connect pill
        pttDockBtn = new TextView(this);
        pttDockBtn.setText("连接语音");
        pttDockBtn.setGravity(Gravity.CENTER);
        pttDockBtn.setTextSize(15);
        pttDockBtn.setTypeface(null, Typeface.BOLD);
        pttDockBtn.setTextColor(0xFF04101A);
        pttDockBtn.setBackground(gradientPill(0xFF67E8F9, 0xFF818CF8, 0x44FFFFFF, 22));
        bindPttTouch(pttDockBtn, true);

        LinearLayout.LayoutParams pttDockLp = new LinearLayout.LayoutParams(0, dp(54), 1.12f);
        bottomDock.addView(pttDockBtn, pttDockLp);

        root.addView(bottomDock, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // Layer 5: Slide-up Frosted Glass Control Sheet
        buildControlSheet(root);

        // Edge-to-edge safe insets for Android 14/15
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            topBarContainer.setPadding(dp(20), top + dp(12), dp(20), dp(10));
            bottomDockContainer.setPadding(dp(20), dp(10), dp(20), bottom + dp(20));
            FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) captionBox.getLayoutParams();
            clp.bottomMargin = bottom + dp(112);
            captionBox.setLayoutParams(clp);
            sheetPanel.setPadding(dp(18), dp(16), dp(18), bottom + dp(18));
            return insets;
        });

    }

    private TextView makeCircleIconButton(String text, int bg, int stroke, int fg) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(fg);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setBackground(pill(bg, stroke, 99));
        return tv;
    }

    private TextView makeSheetTile(String label, int bg, int stroke, int fg) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(13.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(fg);
        tv.setPadding(dp(10), dp(13), dp(10), dp(13));
        tv.setBackground(pill(bg, stroke, 15));
        return tv;
    }

    private void addSheetRow(LinearLayout parent, View left, View right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(10);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(left, lp1);
        row.addView(right, lp2);
        parent.addView(row, rlp);
    }

    private void buildControlSheet(FrameLayout root) {
        sheetScrim = new View(this);
        sheetScrim.setBackgroundColor(0x99000000);
        sheetScrim.setVisibility(View.GONE);
        sheetScrim.setAlpha(0f);
        sheetScrim.setOnClickListener(v -> setSheetOpen(false));
        root.addView(sheetScrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        sheetPanel = new LinearLayout(this);
        sheetPanel.setOrientation(LinearLayout.VERTICAL);
        sheetPanel.setPadding(dp(18), dp(16), dp(18), dp(26));
        sheetPanel.setBackground(pill(0xF20A101E, 0x2A94A3B8, 28));
        sheetPanel.setVisibility(View.GONE);
        sheetPanel.setOnClickListener(v -> {}); // consume taps inside panel

        // Handle pill
        View handle = new View(this);
        handle.setBackground(pill(0x44CBD5E1, 0, 99));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(38), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(14);
        sheetPanel.addView(handle, hlp);

        // Header
        LinearLayout sh = new LinearLayout(this);
        sh.setOrientation(LinearLayout.HORIZONTAL);
        sh.setGravity(Gravity.CENTER_VERTICAL);
        TextView shTitle = new TextView(this);
        shTitle.setText("会话与设备控制");
        shTitle.setTextSize(15);
        shTitle.setTypeface(null, Typeface.BOLD);
        shTitle.setTextColor(0xFFF1F5F9);
        sh.addView(shTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = new TextView(this);
        closeBtn.setText("收起");
        closeBtn.setTextSize(13);
        closeBtn.setTextColor(0xFF94A3B8);
        closeBtn.setPadding(dp(10), dp(4), dp(4), dp(4));
        closeBtn.setOnClickListener(v -> setSheetOpen(false));
        sh.addView(closeBtn);
        sheetPanel.addView(sh);

        sheetTelemetryText = new TextView(this);
        sheetTelemetryText.setText("未连接 · 音频设备待检测");
        sheetTelemetryText.setTextSize(11.5f);
        sheetTelemetryText.setTypeface(Typeface.MONOSPACE);
        sheetTelemetryText.setTextColor(0xFF94A3B8);
        sheetTelemetryText.setPadding(0, dp(6), 0, dp(4));
        sheetPanel.addView(sheetTelemetryText);

        // Row 1: New chat | Restart continue
        TextView newChat = makeSheetTile("开启全新对话", 0x2610B981, 0x5534D399, 0xFFA7F3D0);
        newChat.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/voice-agent/start", "{\"force_restart\":true,\"continue_last\":false}");
                Toast.makeText(this, "正在开启全新 Fola 对话（清空旧上下文）...", Toast.LENGTH_SHORT).show();
                setSheetOpen(false);
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        TextView restartChat = makeSheetTile("重启续聊 Fola", 0x26F59E0B, 0x55FBBF24, 0xFFFDE68A);
        restartChat.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/voice-agent/start", "{\"force_restart\":true,\"continue_last\":true}");
                Toast.makeText(this, "正在重启续聊 Fola...", Toast.LENGTH_SHORT).show();
                setSheetOpen(false);
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        addSheetRow(sheetPanel, newChat, restartChat);

        // Row 2: Sleep standby | Speaker mute
        TextView sleepBtn = makeSheetTile("立刻闭麦待机", 0x16FFFFFF, 0x22FFFFFF, 0xFFE2E8F0);
        sleepBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.syncGateConfig(true);
                Toast.makeText(this, "已切回闭麦待机", Toast.LENGTH_SHORT).show();
                setSheetOpen(false);
            }
        });
        sheetMuteSpkBtn = makeSheetTile("扬声器/耳机：开", 0x16FFFFFF, 0x22FFFFFF, 0xFFE2E8F0);
        sheetMuteSpkBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.setSpeakerMuted(!VoiceService.speakerMuted);
                refreshUi();
            }
        });
        addSheetRow(sheetPanel, sleepBtn, sheetMuteSpkBtn);

        // Row 3: Test tone | Stop Fola
        TextView testTone = makeSheetTile("测试手机出声", 0x1638BDF8, 0x3338BDF8, 0xFFBAE6FD);
        testTone.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/test-tone", "{}");
                Toast.makeText(this, "已发送测试音", Toast.LENGTH_SHORT).show();
                setSheetOpen(false);
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        TextView stopFola = makeSheetTile("结束 Fola 会话", 0x22F43F5E, 0x44FB7185, 0xFFFDA4AF);
        stopFola.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/voice-agent/stop", "{}");
                Toast.makeText(this, "已结束 Fola 会话", Toast.LENGTH_SHORT).show();
                setSheetOpen(false);
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        addSheetRow(sheetPanel, testTone, stopFola);

        // Row 4: Settings | Battery
        TextView cfgBtn = makeSheetTile("连接与唤醒词设置", 0x14FFFFFF, 0x20FFFFFF, 0xFFCBD5E1);
        cfgBtn.setOnClickListener(v -> {
            setSheetOpen(false);
            showSettingsDialog();
        });
        TextView batteryBtn = makeSheetTile("后台防休眠设置", 0x14FFFFFF, 0x20FFFFFF, 0xFFCBD5E1);
        batteryBtn.setOnClickListener(v -> {
            setSheetOpen(false);
            startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        });
        addSheetRow(sheetPanel, cfgBtn, batteryBtn);

        // Row 5: Volume key long-press wake | Accessibility permission for cross-app/screen-off
        sheetVolKeyBtn = makeSheetTile("长按音量下键：开", 0x1638BDF8, 0x3338BDF8, 0xFFBAE6FD);
        sheetVolKeyBtn.setOnClickListener(v -> {
            boolean enabled = prefs.getBoolean("vol_key_wake", true);
            String which = prefs.getString("vol_key_which", "down");
            if (!enabled) {
                prefs.edit().putBoolean("vol_key_wake", true).putString("vol_key_which", "down").apply();
            } else if ("down".equals(which)) {
                prefs.edit().putBoolean("vol_key_wake", true).putString("vol_key_which", "up").apply();
            } else {
                prefs.edit().putBoolean("vol_key_wake", false).apply();
            }
            refreshUi();
        });
        sheetVolPermBtn = makeSheetTile("息屏/跨应用键权", 0x14FFFFFF, 0x20FFFFFF, 0xFFCBD5E1);
        sheetVolPermBtn.setOnClickListener(v -> {
            setSheetOpen(false);
            Toast.makeText(this, "请在「已下载的应用」中开启「Fola 音量键长按唤醒」", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        });
        addSheetRow(sheetPanel, sheetVolKeyBtn, sheetVolPermBtn);

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        slp.leftMargin = dp(10);
        slp.rightMargin = dp(10);
        slp.bottomMargin = dp(10);
        root.addView(sheetPanel, slp);
    }

    private void setSheetOpen(boolean open) {
        if (sheetOpen == open) return;
        sheetOpen = open;
        if (open) {
            sheetScrim.setVisibility(View.VISIBLE);
            sheetPanel.setVisibility(View.VISIBLE);
            sheetPanel.setTranslationY(dp(320));
            sheetPanel.setAlpha(0f);
            sheetScrim.animate().alpha(1f).setDuration(220).start();
            sheetPanel.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(280)
                    .setInterpolator(new DecelerateInterpolator(2.0f))
                    .start();
        } else {
            sheetScrim.animate().alpha(0f).setDuration(180).withEndAction(() -> {
                if (!sheetOpen) sheetScrim.setVisibility(View.GONE);
            }).start();
            sheetPanel.animate()
                    .translationY(dp(320))
                    .alpha(0f)
                    .setDuration(220)
                    .withEndAction(() -> {
                        if (!sheetOpen) sheetPanel.setVisibility(View.GONE);
                    }).start();
        }
    }

    private void toggleConnection() {
        if (VoiceService.instance != null) {
            stopService(new Intent(this, VoiceService.class));
        } else {
            ensurePermissionsAndStart();
        }
        refreshUi();
    }

    private void bindPttTouch(View target, boolean tapConnectWhenIdle) {
        target.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                VoiceService svc = VoiceService.instance;
                if (svc == null) {
                    if (tapConnectWhenIdle) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        ensurePermissionsAndStart();
                    }
                    return true;
                }
                if (!svc.connected) {
                    Toast.makeText(this, "正在建立连接，请稍候...", Toast.LENGTH_SHORT).show();
                    return true;
                }
                orbPressed = true;
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                svc.ptt(true);
                refreshUi();
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                orbPressed = false;
                VoiceService svc = VoiceService.instance;
                if (svc != null && svc.held) {
                    svc.ptt(false);
                }
                refreshUi();
                return true;
            }
            return true;
        });
    }

    private void migratePrefsIfNeeded() {
        String wan = prefs.getString("wan_url", "");
        if (wan.isEmpty() || wan.contains("your-mac.your-tailnet.ts.net")) {
            prefs.edit().putString("wan_url", VoiceService.DEFAULT_WAN_URL).apply();
        }
        String savedWakeWords = prefs.getString("wake_words", "");
        if ("hey google,ok google,嗨谷歌,嘿谷歌,你好谷歌,fola".equals(savedWakeWords)) {
            prefs.edit().putString("wake_words", VoiceService.DEFAULT_WAKE_WORDS).apply();
        }
        if (!prefs.getBoolean("wan_only_v1", false)) {
            prefs.edit()
                    .putBoolean("prefer_lan", false)
                    .putBoolean("wan_only_v1", true)
                    .apply();
        }
        if (!prefs.contains("lan_url")) {
            prefs.edit().putString("lan_url", VoiceService.DEFAULT_LAN_URL).apply();
        }
        if (!prefs.contains("wake_words")) {
            prefs.edit().putString("wake_words", VoiceService.DEFAULT_WAKE_WORDS).apply();
        }
    }

    private void ensurePermissionsAndStart() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(android.Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            needed.add(android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMS);
            return;
        }
        startForegroundService(new Intent(this, VoiceService.class));
    }

    private void showSettingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        box.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        EditText wanEdit = makeDialogInput(box, "广域网地址（推荐 Tailscale Serve/Funnel）",
                prefs.getString("wan_url", VoiceService.DEFAULT_WAN_URL), false);
        EditText lanEdit = makeDialogInput(box, "可选：家里局域网地址（留空则纯走广域网）",
                prefs.getString("lan_url", VoiceService.DEFAULT_LAN_URL), false);
        EditText tokenEdit = makeDialogInput(box, "访问令牌",
                prefs.getString("token", ""), true);
        EditText wakeEdit = makeDialogInput(box, "唤醒词（逗号分隔）",
                prefs.getString("wake_words", VoiceService.DEFAULT_WAKE_WORDS), false);

        Switch lanPrefer = new Switch(this);
        lanPrefer.setText("在家优先走局域网（关闭则始终直连 Tailscale）");
        lanPrefer.setTextColor(0xFFE2E8F0);
        lanPrefer.setChecked(prefs.getBoolean("prefer_lan", false));
        box.addView(lanPrefer);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("连接与唤醒设置")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> {
                    prefs.edit()
                            .putString("wan_url", wanEdit.getText().toString().trim().replaceAll("/+$", ""))
                            .putString("lan_url", lanEdit.getText().toString().trim().replaceAll("/+$", ""))
                            .putString("token", tokenEdit.getText().toString().trim())
                            .putString("wake_words", wakeEdit.getText().toString().trim())
                            .putBoolean("prefer_lan", lanPrefer.isChecked())
                            .apply();
                    if (VoiceService.instance != null) {
                        VoiceService.instance.syncGateConfig(false);
                    }
                    Toast.makeText(this, "设置已保存（若修改网址请重新连接）", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText makeDialogInput(LinearLayout parent, String label, String value, boolean secret) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTextColor(0xFF94A3B8);
        tv.setPadding(0, dp(8), 0, dp(2));
        parent.addView(tv);

        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setTextColor(0xFFF8FAFC);
        et.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if (secret) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setText(value);
        parent.addView(et);
        return et;
    }

    private final Runnable uiTicker = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 80);
        }
    };

    private String shortDeviceLabel() {
        String raw = VoiceService.audioDeviceLabel;
        if (raw == null || raw.isEmpty() || "待检测".equals(raw)) return "自动音频";
        if (raw.contains("蓝牙")) return "蓝牙耳机";
        if (raw.contains("有线")) return "有线耳机";
        if (raw.contains("听筒")) return "手机听筒";
        if (raw.contains("扬声器")) return "手机扬声器";
        return raw.length() > 10 ? raw.substring(0, 10) : raw;
    }

    private void refreshUi() {
        VoiceService svc = VoiceService.instance;
        boolean running = (svc != null);
        boolean conn = (svc != null && svc.connected);
        boolean wakeOn = prefs.getBoolean("wake", true);

        float up = Math.max(0f, Math.min(1f, VoiceService.uplinkLevel));
        float down = Math.max(0f, Math.min(1f, VoiceService.downlinkLevel));
        long now = System.currentTimeMillis();
        if (conn && down > 0.035f) {
            lastDownlinkActiveMs = now;
        }
        boolean folaSpeaking = conn && (now - lastDownlinkActiveMs < 900L);

        // Top pill & power button
        if (conn) {
            statusDot.setBackground(pill(0xFF34D399, 0, 99));
            String rttPart = VoiceService.rttMs >= 0 ? (VoiceService.rttMs + "ms") : "已直连";
            statusPillText.setText(rttPart + " · " + shortDeviceLabel());
            powerBtn.setText("断开");
            powerBtn.setTextColor(0xFFFDA4AF);
            powerBtn.setBackground(pill(0x22F43F5E, 0x44FB7185, 99));
        } else if (running) {
            statusDot.setBackground(pill(0xFF38BDF8, 0, 99));
            statusPillText.setText("正在连接...");
            powerBtn.setText("取消");
            powerBtn.setTextColor(0xFFFDE68A);
            powerBtn.setBackground(pill(0x22F59E0B, 0x44FBBF24, 99));
        } else {
            statusDot.setBackground(pill(0xFF64748B, 0, 99));
            statusPillText.setText("未连接 · 点击光球开始");
            powerBtn.setText("连接");
            powerBtn.setTextColor(0xFF7DD3FC);
            powerBtn.setBackground(pill(0x1C38BDF8, 0x4438BDF8, 99));
        }

        // Bottom wake pill
        if (wakeOn) {
            wakeDot.setBackground(pill(0xFF22D3EE, 0, 99));
            wakePillText.setText("口袋唤醒 · 开");
            wakePillText.setTextColor(0xFFCFFAFE);
            wakePillBtn.setBackground(pill(0x1822D3EE, 0x3367E8F9, 22));
        } else {
            wakeDot.setBackground(pill(0xFF64748B, 0, 99));
            wakePillText.setText("口袋唤醒 · 关");
            wakePillText.setTextColor(0xFF94A3B8);
            wakePillBtn.setBackground(pill(0x10FFFFFF, 0x1EFFFFFF, 22));
        }

        // Determine fluid visual mode & primary captions
        int visualMode;
        float visualEnergy;
        float wakeFrac = 0f;

        if (!running) {
            visualMode = LiquidAuroraView.MODE_DISCONNECTED;
            visualEnergy = 0f;
            stateTitleText.setText("点击光球连接");
            stateSubText.setText("Tailscale 直连 · 零串音独立音频通道");
            pttDockBtn.setText("连接语音");
            pttDockBtn.setTextColor(0xFF04101A);
            pttDockBtn.setBackground(gradientPill(0xFF38BDF8, 0xFF818CF8, 0x44FFFFFF, 22));
        } else if (!conn) {
            visualMode = LiquidAuroraView.MODE_CONNECTING;
            visualEnergy = 0.25f;
            stateTitleText.setText("正在连接 Fola…");
            stateSubText.setText(VoiceService.status);
            pttDockBtn.setText("连接中…");
            pttDockBtn.setTextColor(0xFFE2E8F0);
            pttDockBtn.setBackground(pill(0x1AFFFFFF, 0x30FFFFFF, 22));
        } else if (svc.held) {
            visualMode = LiquidAuroraView.MODE_LISTENING;
            visualEnergy = Math.max(0.25f, up);
            stateTitleText.setText(svc.confirmed ? "正在聆听…" : "正在开麦…");
            stateSubText.setText("松手自动闭麦 · 本地播放已静音防回声");
            pttDockBtn.setText("正在听 · 松手结束");
            pttDockBtn.setTextColor(0xFF042F2E);
            pttDockBtn.setBackground(gradientPill(0xFF34D399, 0xFF22D3EE, 0x66A7F3D0, 22));
        } else if (!VoiceService.liveReady) {
            visualMode = LiquidAuroraView.MODE_CONNECTING;
            visualEnergy = Math.max(0.08f, up * 0.3f);
            stateTitleText.setText("语音链路已连接");
            stateSubText.setText(VoiceService.agentStatus == null || VoiceService.agentStatus.isEmpty()
                    ? "等待 Fola 启动并加入会话"
                    : VoiceService.agentStatus);
            pttDockBtn.setText("按住说话");
            pttDockBtn.setTextColor(0xFFE2E8F0);
            pttDockBtn.setBackground(pill(0x1AFFFFFF, 0x30FFFFFF, 22));
        } else if ("wake_active".equals(VoiceService.gateState)) {
            visualMode = folaSpeaking ? LiquidAuroraView.MODE_SPEAKING : LiquidAuroraView.MODE_WAKE;
            visualEnergy = Math.max(up, down);
            wakeFrac = Math.min(1f, Math.max(0f, VoiceService.wakeRemainingSec / 15f));
            stateTitleText.setText(folaSpeaking
                    ? "Fola 回复中"
                    : ("口袋已唤醒 · " + VoiceService.wakeRemainingSec + "s"));
            stateSubText.setText(folaSpeaking
                    ? "长按光球可随时打断插话"
                    : "请直接说话 · 说「闭麦」立刻回到待机");
            pttDockBtn.setText("按住说话");
            pttDockBtn.setTextColor(0xFF04101A);
            pttDockBtn.setBackground(gradientPill(0xFF67E8F9, 0xFF818CF8, 0x44FFFFFF, 22));
        } else if (folaSpeaking) {
            visualMode = LiquidAuroraView.MODE_SPEAKING;
            visualEnergy = down;
            stateTitleText.setText("Fola 回复中");
            stateSubText.setText("长按光球或底部按钮可随时打断说话");
            pttDockBtn.setText("按住打断说话");
            pttDockBtn.setTextColor(0xFF04101A);
            pttDockBtn.setBackground(gradientPill(0xFF67E8F9, 0xFF818CF8, 0x44FFFFFF, 22));
        } else if (VoiceService.micOpen) {
            visualMode = LiquidAuroraView.MODE_LISTENING;
            visualEnergy = Math.max(0.22f, up);
            stateTitleText.setText("麦克风已开启");
            stateSubText.setText(VoiceService.lastEvent.isEmpty()
                    ? "当前正在开麦，可点右上角「···」立刻闭麦"
                    : VoiceService.lastEvent);
            pttDockBtn.setText("按住说话");
            pttDockBtn.setTextColor(0xFF042F2E);
            pttDockBtn.setBackground(gradientPill(0xFF34D399, 0xFF22D3EE, 0x66A7F3D0, 22));
        } else {
            visualMode = LiquidAuroraView.MODE_STANDBY;
            visualEnergy = wakeOn ? up * 0.6f : 0f;
            stateTitleText.setText("闭麦待机");
            if (!VoiceService.lastHeard.isEmpty()) {
                stateSubText.setText("最近识别：「" + VoiceService.lastHeard + "」· 长按光球或音量键");
            } else {
                boolean volOn = prefs.getBoolean("vol_key_wake", true);
                String volName = "up".equals(prefs.getString("vol_key_which", "down")) ? "音量上键" : "音量下键";
                if (wakeOn && volOn) {
                    stateSubText.setText("长按光球或" + volName + "唤醒 · 也可说「嗨谷歌」");
                } else if (volOn) {
                    stateSubText.setText("长按光球或" + volName + "说话 · 松手自动闭麦");
                } else if (wakeOn) {
                    stateSubText.setText("长按光球说话 · 说「嗨谷歌 / Hey Google」唤醒");
                } else {
                    stateSubText.setText("长按光球说话 · 松手自动闭麦");
                }
            }
            pttDockBtn.setText("按住说话");
            pttDockBtn.setTextColor(0xFF04101A);
            pttDockBtn.setBackground(gradientPill(0xFF67E8F9, 0xFF818CF8, 0x44FFFFFF, 22));
        }

        auroraView.setVisualState(visualMode, visualEnergy, wakeFrac, orbPressed || (svc != null && svc.held));

        // Update ultra-thin micro bars
        int maxBarPx = dp(64);
        FrameLayout.LayoutParams ulp = (FrameLayout.LayoutParams) upGlowBar.getLayoutParams();
        ulp.width = Math.max(dp(3), Math.round(maxBarPx * up));
        upGlowBar.setLayoutParams(ulp);

        FrameLayout.LayoutParams dlp = (FrameLayout.LayoutParams) downGlowBar.getLayoutParams();
        dlp.width = Math.max(dp(3), Math.round(maxBarPx * down));
        downGlowBar.setLayoutParams(dlp);

        // Update control sheet fields
        sheetMuteSpkBtn.setText(VoiceService.speakerMuted ? "扬声器/耳机：已静音" : "扬声器/耳机：开");
        sheetMuteSpkBtn.setBackground(pill(
                VoiceService.speakerMuted ? 0x33F59E0B : 0x16FFFFFF,
                VoiceService.speakerMuted ? 0x66FBBF24 : 0x22FFFFFF,
                15));

        boolean volWakeOn = prefs.getBoolean("vol_key_wake", true);
        String volWhich = prefs.getString("vol_key_which", "down");
        if (!volWakeOn) {
            sheetVolKeyBtn.setText("长按音量键：关");
            sheetVolKeyBtn.setTextColor(0xFF94A3B8);
            sheetVolKeyBtn.setBackground(pill(0x14FFFFFF, 0x20FFFFFF, 15));
        } else if ("up".equals(volWhich)) {
            sheetVolKeyBtn.setText("长按音量上键：开");
            sheetVolKeyBtn.setTextColor(0xFFBAE6FD);
            sheetVolKeyBtn.setBackground(pill(0x1638BDF8, 0x3338BDF8, 15));
        } else {
            sheetVolKeyBtn.setText("长按音量下键：开");
            sheetVolKeyBtn.setTextColor(0xFFBAE6FD);
            sheetVolKeyBtn.setBackground(pill(0x1638BDF8, 0x3338BDF8, 15));
        }
        boolean accOn = VolumeKeyAccessibilityService.serviceRunning;
        sheetVolPermBtn.setText(accOn ? "跨应用键权：已开" : "跨应用键权：去开");
        sheetVolPermBtn.setTextColor(accOn ? 0xFFA7F3D0 : 0xFFFDE68A);
        sheetVolPermBtn.setBackground(pill(
                accOn ? 0x2410B981 : 0x24F59E0B,
                accOn ? 0x5534D399 : 0x55FBBF24,
                15));

        String detailLine = VoiceService.details.isEmpty() ? "未连接" : VoiceService.details;
        sheetTelemetryText.setText(detailLine + " · " + VoiceService.audioDeviceLabel);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (!VolumeKeyAccessibilityService.serviceRunning && prefs.getBoolean("vol_key_wake", true)) {
            VoiceService svc = VoiceService.instance;
            int targetKey = "up".equals(prefs.getString("vol_key_which", "down"))
                    ? KeyEvent.KEYCODE_VOLUME_UP
                    : KeyEvent.KEYCODE_VOLUME_DOWN;
            if (svc != null && svc.connected && event.getKeyCode() == targetKey) {
                int action = event.getAction();
                if (action == KeyEvent.ACTION_DOWN) {
                    if (!fgVolDown) {
                        fgVolDown = true;
                        fgVolLongTriggered = false;
                        fgVolPttActive = false;
                        fgVolKeyCode = targetKey;
                        handler.removeCallbacks(fgVolLongTask);
                        handler.postDelayed(fgVolLongTask, 420L);
                    }
                    return true;
                } else if (action == KeyEvent.ACTION_UP) {
                    handler.removeCallbacks(fgVolLongTask);
                    boolean wasDown = fgVolDown;
                    boolean wasLong = fgVolLongTriggered;
                    boolean wasPtt = fgVolPttActive;
                    fgVolDown = false;
                    fgVolLongTriggered = false;
                    fgVolPttActive = false;
                    if (wasDown) {
                        if (wasLong) {
                            if (wasPtt) svc.onVolumeKeyLongPressEnd();
                        } else {
                            AudioManager am = getSystemService(AudioManager.class);
                            if (am != null) {
                                int dir = (fgVolKeyCode == KeyEvent.KEYCODE_VOLUME_UP)
                                        ? AudioManager.ADJUST_RAISE
                                        : AudioManager.ADJUST_LOWER;
                                am.adjustStreamVolume(AudioManager.USE_DEFAULT_STREAM_TYPE, dir, AudioManager.FLAG_SHOW_UI);
                            }
                        }
                        return true;
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (sheetOpen) {
            setSheetOpen(false);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (auroraView != null) auroraView.setAnimating(true);
        handler.removeCallbacks(uiTicker);
        handler.post(uiTicker);
        AutofillManager afm = getSystemService(AutofillManager.class);
        if (afm != null) afm.cancel();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(uiTicker);
        handler.removeCallbacks(fgVolLongTask);
        if (fgVolPttActive && VoiceService.instance != null) {
            VoiceService.instance.onVolumeKeyLongPressEnd();
        }
        fgVolDown = false;
        fgVolLongTriggered = false;
        fgVolPttActive = false;
        orbPressed = false;
        if (auroraView != null) auroraView.setAnimating(false);
        if (VoiceService.instance != null) VoiceService.instance.ptt(false);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startForegroundService(new Intent(this, VoiceService.class));
            } else {
                Toast.makeText(this, "需要麦克风权限才能语音对话", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
