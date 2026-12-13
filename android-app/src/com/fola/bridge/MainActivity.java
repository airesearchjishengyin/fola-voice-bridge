package com.fola.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.autofill.AutofillManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 10;

    private TextView routePill;
    private TextView gateBanner;
    private TextView statusText;
    private TextView audioRouteText;
    private TextView wakeDetailText;
    private TextView netDetailText;
    private Button connectBtn;
    private Button pttBtn;
    private Button muteSpkBtn;
    private ProgressBar upBar;
    private ProgressBar downBar;
    private Switch wakeSwitch;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundedBox(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    private LinearLayout makeCard(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(roundedBox(0xFF111C33, 0x3394A3B8, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(card, lp);
        return card;
    }

    private Button makePillButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(14);
        b.setTypeface(null, Typeface.BOLD);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setBackground(roundedBox(bgColor, 0x3394A3B8, 12));
        return b;
    }

    private void addRowButtons(LinearLayout parent, Button left, Button right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        LinearLayout.LayoutParams blp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        blp1.rightMargin = dp(8);
        LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(left, blp1);
        row.addView(right, blp2);
        parent.addView(row, rlp);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF0B1120);
        getWindow().setNavigationBarColor(0xFF0B1120);
        getWindow().getDecorView().setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        AutofillManager afm = getSystemService(AutofillManager.class);
        if (afm != null) afm.cancel();

        prefs = getSharedPreferences("fola", MODE_PRIVATE);
        migratePrefsIfNeeded();

        // Allow one-time token handoff via intent extra without hardcoding secrets into APK
        if (getIntent() != null && getIntent().hasExtra("initial_token")) {
            String t = getIntent().getStringExtra("initial_token");
            if (t != null && !t.trim().isEmpty()) {
                prefs.edit().putString("token", t.trim()).apply();
            }
            getIntent().removeExtra("initial_token");
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0B1120);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        root.setPadding(dp(16), dp(24), dp(16), dp(28));
        scroll.addView(root);
        setContentView(scroll);

        // Apply Android 15 edge-to-edge safe insets so title never collides with status bar
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            root.setPadding(dp(16), top + dp(14), dp(16), bottom + dp(24));
            return insets;
        });

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(14);

        TextView title = new TextView(this);
        title.setText("Fola 耳机语音桥");
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(0xFFF1F5F9);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        routePill = new TextView(this);
        routePill.setText("未连接");
        routePill.setTextSize(12);
        routePill.setTextColor(0xFF94A3B8);
        routePill.setPadding(dp(10), dp(4), dp(10), dp(4));
        routePill.setBackground(roundedBox(0xFF1E293B, 0x4494A3B8, 99));
        header.addView(routePill);
        root.addView(header, hlp);

        // Card 1: Connection + PTT Pad + Meters
        LinearLayout mainCard = makeCard(root);

        gateBanner = new TextView(this);
        gateBanner.setText("⚪ 闭麦待机（仅门控 Antigravity，不影响微信/电话）");
        gateBanner.setTextSize(13);
        gateBanner.setTextColor(0xFFCBD5E1);
        mainCard.addView(gateBanner);

        statusText = new TextView(this);
        statusText.setText("未连接");
        statusText.setTextSize(15);
        statusText.setTypeface(null, Typeface.BOLD);
        statusText.setTextColor(0xFF38BDF8);
        statusText.setPadding(0, dp(6), 0, dp(4));
        mainCard.addView(statusText);

        audioRouteText = new TextView(this);
        audioRouteText.setText("音频设备：连接后自动识别蓝牙耳机或扬声器");
        audioRouteText.setTextSize(12);
        audioRouteText.setTextColor(0xFF94A3B8);
        audioRouteText.setPadding(0, 0, 0, dp(10));
        mainCard.addView(audioRouteText);

        connectBtn = makePillButton("连接语音（Tailscale 广域网）", 0xFF0EA5E9, 0xFF04131C);
        connectBtn.setTextSize(16);
        connectBtn.setPadding(dp(14), dp(14), dp(14), dp(14));
        connectBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                stopService(new Intent(this, VoiceService.class));
            } else {
                ensurePermissionsAndStart();
            }
        });
        mainCard.addView(connectBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Huge thumb-friendly Hold-to-Talk PTT Pad
        pttBtn = new Button(this);
        pttBtn.setText("按住说话\n松手自动闭麦 · 手机放口袋请说「嗨谷歌 / Hey Google」");
        pttBtn.setAllCaps(false);
        pttBtn.setTextSize(17);
        pttBtn.setTypeface(null, Typeface.BOLD);
        pttBtn.setTextColor(0xFFE2E8F0);
        pttBtn.setMinHeight(dp(116));
        pttBtn.setPadding(dp(16), dp(20), dp(16), dp(20));
        pttBtn.setBackground(roundedBox(0xFF172542, 0x5538BDF8, 18));
        LinearLayout.LayoutParams pttLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pttLp.topMargin = dp(12);
        mainCard.addView(pttBtn, pttLp);

        pttBtn.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
                VoiceService svc = VoiceService.instance;
                if (svc == null || !svc.connected) {
                    Toast.makeText(this, "请先点击上方「连接语音」", Toast.LENGTH_SHORT).show();
                    return true;
                }
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                svc.ptt(true);
                refreshUi();
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                VoiceService svc = VoiceService.instance;
                if (svc != null) svc.ptt(false);
                refreshUi();
                return true;
            }
            return true;
        });

        // Quick action row
        Button sleepBtn = makePillButton("立刻闭麦待机", 0xFF172542, 0xFFE2E8F0);
        sleepBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) VoiceService.instance.syncGateConfig(true);
        });
        muteSpkBtn = makePillButton("扬声器/耳机：开", 0xFF172542, 0xFFE2E8F0);
        muteSpkBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.setSpeakerMuted(!VoiceService.speakerMuted);
                refreshUi();
            }
        });
        addRowButtons(mainCard, sleepBtn, muteSpkBtn);

        // Live VU meters
        upBar = addMeterRow(mainCard, "我的麦克风", 0xFF38BDF8);
        downBar = addMeterRow(mainCard, "Fola 声音", 0xFF22C55E);

        netDetailText = new TextView(this);
        netDetailText.setText("未连接");
        netDetailText.setTextSize(11);
        netDetailText.setTextColor(0xFF64748B);
        netDetailText.setPadding(0, dp(8), 0, 0);
        mainCard.addView(netDetailText);

        // Card 2: Wake-word & Fola session controls
        LinearLayout wakeCard = makeCard(root);

        wakeSwitch = new Switch(this);
        wakeSwitch.setText("口袋提示语唤醒（嗨谷歌 / Hey Google）");
        wakeSwitch.setTextColor(0xFFF1F5F9);
        wakeSwitch.setTextSize(14);
        wakeSwitch.setChecked(prefs.getBoolean("wake", true));
        wakeSwitch.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("wake", checked).apply();
            if (VoiceService.instance != null) VoiceService.instance.syncGateConfig(false);
        });
        wakeCard.addView(wakeSwitch);

        wakeDetailText = new TextView(this);
        wakeDetailText.setText("开启后：放口袋戴蓝牙耳机说「嗨谷歌」或「Hey Google」响「叮咚」后直接说，静默 15 秒或说「闭麦」自动回到待机。按蓝牙耳机播放/暂停键也可一键开麦。");
        wakeDetailText.setTextSize(12);
        wakeDetailText.setTextColor(0xFF94A3B8);
        wakeDetailText.setPadding(0, dp(8), 0, dp(6));
        wakeCard.addView(wakeDetailText);

        Button testToneBtn = makePillButton("测试手机出声", 0xFF172542, 0xFFBAE6FD);
        testToneBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/test-tone", "{}");
                Toast.makeText(this, "已发送测试音", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        Button newChatBtn = makePillButton("开启全新对话", 0xFF14532D, 0xFFBBF7D0);
        newChatBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/voice-agent/start", "{\"force_restart\":true,\"continue_last\":false}");
                Toast.makeText(this, "正在开启全新 Fola 对话（清空旧上下文）...", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        addRowButtons(wakeCard, testToneBtn, newChatBtn);

        Button restartFolaBtn = makePillButton("重启续聊 Fola", 0xFF3B2A14, 0xFFFDE68A);
        restartFolaBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/voice-agent/start", "{\"force_restart\":true,\"continue_last\":true}");
                Toast.makeText(this, "正在重启续聊 Fola...", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        Button stopFolaBtn = makePillButton("结束 Fola 会话", 0xFF172542, 0xFFE2E8F0);
        stopFolaBtn.setOnClickListener(v -> {
            if (VoiceService.instance != null) {
                VoiceService.instance.api("/api/voice-agent/stop", "{}");
                Toast.makeText(this, "已发送结束 Fola 会话", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "请先连接语音", Toast.LENGTH_SHORT).show();
            }
        });
        addRowButtons(wakeCard, restartFolaBtn, stopFolaBtn);

        // Card 3: Settings & Battery
        LinearLayout cfgCard = makeCard(root);
        Button connSettingsBtn = makePillButton("连接与唤醒词设置", 0xFF172542, 0xFFE2E8F0);
        connSettingsBtn.setOnClickListener(v -> showSettingsDialog());
        Button batteryBtn = makePillButton("后台防休眠设置", 0xFF172542, 0xFFE2E8F0);
        batteryBtn.setOnClickListener(v -> startActivity(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));
        addRowButtons(cfgCard, connSettingsBtn, batteryBtn);

        handler.post(uiTicker);
    }

    private ProgressBar addMeterRow(LinearLayout parent, String label, int color) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(8);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTextColor(0xFF94A3B8);
        row.addView(tv, new LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT));

        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setProgress(0);
        pb.getProgressDrawable().setTint(color);
        row.addView(pb, new LinearLayout.LayoutParams(0, dp(10), 1f));
        parent.addView(row, rlp);
        return pb;
    }

    private void migratePrefsIfNeeded() {
        // Always default to Tailscale WAN (no LAN IP / local proxy dependency)
        String wan = prefs.getString("wan_url", "");
        if (wan.isEmpty() || wan.startsWith("https://192.168.")) {
            prefs.edit().putString("wan_url", VoiceService.DEFAULT_WAN_URL).apply();
        }
        if (!prefs.getBoolean("wan_only_v1", false)) {
            prefs.edit()
                    .putString("wan_url", VoiceService.DEFAULT_WAN_URL)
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

        EditText wanEdit = makeDialogInput(box, "广域网地址（5G/外出自动用，推荐 Tailscale）",
                prefs.getString("wan_url", VoiceService.DEFAULT_WAN_URL), false);
        EditText lanEdit = makeDialogInput(box, "可选：家里局域网极速地址（留空则纯走广域网）",
                prefs.getString("lan_url", VoiceService.DEFAULT_LAN_URL), false);
        EditText tokenEdit = makeDialogInput(box, "访问令牌",
                prefs.getString("token", ""), true);
        EditText wakeEdit = makeDialogInput(box, "唤醒词（逗号分隔）",
                prefs.getString("wake_words", VoiceService.DEFAULT_WAKE_WORDS), false);

        Switch lanPrefer = new Switch(this);
        lanPrefer.setText("在家优先走局域网（关闭则始终直连 Tailscale 广域网）");
        lanPrefer.setChecked(prefs.getBoolean("prefer_lan", false));
        box.addView(lanPrefer);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        new AlertDialog.Builder(this)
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
        tv.setPadding(0, dp(8), 0, dp(2));
        parent.addView(tv);

        EditText et = new EditText(this);
        et.setSingleLine(true);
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
            handler.postDelayed(this, 120);
        }
    };

    private void refreshUi() {
        VoiceService svc = VoiceService.instance;
        boolean running = (svc != null);
        boolean conn = (svc != null && svc.connected);

        statusText.setText(VoiceService.status);
        audioRouteText.setText("音频路由：" + VoiceService.audioDeviceLabel);
        netDetailText.setText(VoiceService.details.isEmpty() ? "未连接" : VoiceService.details);
        upBar.setProgress(Math.min(100, Math.round(VoiceService.uplinkLevel * 100f)));
        downBar.setProgress(Math.min(100, Math.round(VoiceService.downlinkLevel * 100f)));

        if (conn) {
            routePill.setText(VoiceService.routeLabel);
            routePill.setTextColor(0xFF86EFAC);
            routePill.setBackground(roundedBox(0xFF14532D, 0x8822C55E, 99));
        } else if (running) {
            routePill.setText("连接中...");
            routePill.setTextColor(0xFF7DD3FC);
            routePill.setBackground(roundedBox(0xFF0C4A6E, 0x8838BDF8, 99));
        } else {
            routePill.setText("未连接");
            routePill.setTextColor(0xFF94A3B8);
            routePill.setBackground(roundedBox(0xFF1E293B, 0x4494A3B8, 99));
        }

        if (running) {
            connectBtn.setText("断开语音连接");
            connectBtn.setTextColor(Color.WHITE);
            connectBtn.setBackground(roundedBox(0xFFDC2626, 0x88F87171, 12));
        } else {
            connectBtn.setText("连接语音（Tailscale 广域网）");
            connectBtn.setTextColor(0xFF04131C);
            connectBtn.setBackground(roundedBox(0xFF38BDF8, 0x887DD3FC, 12));
        }

        muteSpkBtn.setText(VoiceService.speakerMuted ? "扬声器/耳机：已静音" : "扬声器/耳机：开");
        muteSpkBtn.setBackground(roundedBox(VoiceService.speakerMuted ? 0xFF451A03 : 0xFF172542, 0x4494A3B8, 12));

        boolean open = conn && (VoiceService.micOpen || (svc != null && svc.held));
        if (svc != null && svc.held) {
            gateBanner.setText("🟢 按住说话中（松手自动闭麦 · 本地播放已静音防回声）");
            pttBtn.setText(svc.confirmed ? "正在听 · 松手结束" : "正在开麦 · 松手结束");
            pttBtn.setTextColor(0xFFDCFCE7);
            pttBtn.setBackground(roundedBox(0xFF166534, 0xFF22C55E, 18));
        } else if (conn && "wake_active".equals(VoiceService.gateState)) {
            gateBanner.setText("🟢 提示语已唤醒（开麦中 · 静默 " + VoiceService.wakeRemainingSec + "s 自动闭麦）");
            pttBtn.setText("已唤醒对话中\n直接说话即可 · 说「闭麦」结束");
            pttBtn.setTextColor(0xFFDCFCE7);
            pttBtn.setBackground(roundedBox(0xFF14532D, 0xFF22C55E, 18));
        } else if (open) {
            gateBanner.setText("🟢 麦克风已打开");
            pttBtn.setText("开麦中");
            pttBtn.setTextColor(0xFFDCFCE7);
            pttBtn.setBackground(roundedBox(0xFF14532D, 0xFF22C55E, 18));
        } else {
            gateBanner.setText("⚪ 闭麦待机中（Fola 听不到环境杂音）");
            pttBtn.setText("按住说话\n松手自动闭麦 · 口袋里说「嗨谷歌 / Hey Google」");
            pttBtn.setTextColor(0xFFE2E8F0);
            pttBtn.setBackground(roundedBox(0xFF172542, 0x5538BDF8, 18));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("门控状态：").append(VoiceService.lastEvent.isEmpty() ? "闭麦待机" : VoiceService.lastEvent);
        if (!VoiceService.lastHeard.isEmpty()) {
            sb.append("\n最近离线识别：「").append(VoiceService.lastHeard).append("」");
        }
        wakeDetailText.setText(sb.toString());
    }

    @Override
    protected void onResume() {
        super.onResume();
        AutofillManager afm = getSystemService(AutofillManager.class);
        if (afm != null) afm.cancel();
    }

    @Override
    protected void onPause() {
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
