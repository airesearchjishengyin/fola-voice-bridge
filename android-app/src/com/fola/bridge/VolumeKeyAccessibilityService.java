package com.fola.bridge;

import android.accessibilityservice.AccessibilityService;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * 仅用于跨应用/息屏监听长按音量键唤醒 Fola 语音。
 * 不订阅窗口事件，不读取任何屏幕内容；短按自动透传正常调节音量。
 */
public class VolumeKeyAccessibilityService extends AccessibilityService {
    private static final String TAG = "FolaVolKey";
    private static final long LONG_PRESS_MS = 420L;

    public static volatile boolean serviceRunning = false;
    public static volatile long lastConsumedKeyMs = 0L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean keyDown = false;
    private boolean longPressTriggered = false;
    private boolean pttModeActive = false;
    private int activeKeyCode = KeyEvent.KEYCODE_VOLUME_DOWN;

    private final Runnable longPressTask = () -> {
        if (!keyDown) return;
        VoiceService svc = VoiceService.instance;
        if (svc == null || !svc.connected) return;
        longPressTriggered = true;
        lastConsumedKeyMs = SystemClock.uptimeMillis();
        pttModeActive = svc.onVolumeKeyLongPressStart("音量键");
        Log.i(TAG, "Volume key long press triggered, pttMode=" + pttModeActive);
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        serviceRunning = true;
        Log.i(TAG, "VolumeKeyAccessibilityService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentionally unused: never reads screen content.
    }

    @Override
    public void onInterrupt() {
        cancelPending();
    }

    @Override
    public void onDestroy() {
        cancelPending();
        serviceRunning = false;
        super.onDestroy();
    }

    private void cancelPending() {
        handler.removeCallbacks(longPressTask);
        if (pttModeActive) {
            VoiceService svc = VoiceService.instance;
            if (svc != null) svc.onVolumeKeyLongPressEnd();
            pttModeActive = false;
        }
        keyDown = false;
        longPressTriggered = false;
    }

    private int configuredKeyCode() {
        SharedPreferences prefs = getSharedPreferences("fola", MODE_PRIVATE);
        if (!prefs.getBoolean("vol_key_wake", true)) return -1;
        String which = prefs.getString("vol_key_which", "down");
        if ("up".equals(which)) return KeyEvent.KEYCODE_VOLUME_UP;
        return KeyEvent.KEYCODE_VOLUME_DOWN;
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        VoiceService svc = VoiceService.instance;
        if (svc == null || !svc.connected) {
            cancelPending();
            return false;
        }

        int targetKey = configuredKeyCode();
        if (targetKey < 0 || event.getKeyCode() != targetKey) {
            return false;
        }

        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN) {
            lastConsumedKeyMs = SystemClock.uptimeMillis();
            if (!keyDown) {
                keyDown = true;
                longPressTriggered = false;
                pttModeActive = false;
                activeKeyCode = targetKey;
                handler.removeCallbacks(longPressTask);
                handler.postDelayed(longPressTask, LONG_PRESS_MS);
            }
            return true;
        } else if (action == KeyEvent.ACTION_UP) {
            lastConsumedKeyMs = SystemClock.uptimeMillis();
            handler.removeCallbacks(longPressTask);
            boolean wasDown = keyDown;
            boolean wasLong = longPressTriggered;
            boolean wasPtt = pttModeActive;
            keyDown = false;
            longPressTriggered = false;
            pttModeActive = false;

            if (!wasDown) return false;

            if (wasLong) {
                if (wasPtt) {
                    svc.onVolumeKeyLongPressEnd();
                }
            } else {
                // Short tap: adjust volume normally so regular volume control still works seamlessly
                AudioManager am = getSystemService(AudioManager.class);
                if (am != null) {
                    int dir = (activeKeyCode == KeyEvent.KEYCODE_VOLUME_UP)
                            ? AudioManager.ADJUST_RAISE
                            : AudioManager.ADJUST_LOWER;
                    am.adjustStreamVolume(AudioManager.USE_DEFAULT_STREAM_TYPE, dir, AudioManager.FLAG_SHOW_UI);
                }
            }
            return true;
        }
        return false;
    }
}
