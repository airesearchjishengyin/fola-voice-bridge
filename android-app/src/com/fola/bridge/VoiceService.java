package com.fola.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Proxy;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

public class VoiceService extends Service {
    private static final String TAG = "FolaVoice";
    private static final String CHANNEL_ID = "fola_voice_v2";
    private static final int NOTIF_ID = 7;

    public static final String DEFAULT_WAN_URL = "https://your-mac.your-tailnet.ts.net/voice";
    public static final String DEFAULT_LAN_URL = "https://192.168.1.100:8766";
    public static final String DEFAULT_WAKE_WORDS = "hey google,ok google,嗨谷歌,嘿谷歌,你好谷歌,fola,你好 Fola,嘿 Fola,嗨 Fola,唤醒 Fola,开始 Fola,开始对话,唤醒语音,小助手,你好助手,开始语音,打开语音助手";

    public static volatile VoiceService instance;
    public static volatile String status = "未连接";
    public static volatile String details = "";
    public static volatile String routeLabel = "未连接";
    public static volatile String audioDeviceLabel = "待检测";
    public static volatile String gateState = "standby";
    public static volatile String agentStatus = "待机";
    public static volatile String lastHeard = "";
    public static volatile String lastEvent = "闭麦待机";
    public static volatile int wakeRemainingSec = 0;
    public static volatile float uplinkLevel = 0f;
    public static volatile float downlinkLevel = 0f;
    public static volatile boolean liveReady = false;
    public static volatile boolean micOpen = false;
    public static volatile boolean speakerMuted = false;
    public static volatile long rttMs = -1;

    public volatile boolean connected = false;
    public volatile boolean held = false;
    public volatile boolean confirmed = false;

    private volatile boolean running = false;
    private volatile String activeBaseUrl = DEFAULT_WAN_URL;
    private volatile boolean usingLan = false;
    private volatile WebSocket ws;
    private volatile long sentFrames = 0;
    private volatile long receivedBytes = 0;
    private volatile long lastRxMs = 0;

    private String wanUrl = DEFAULT_WAN_URL;
    private String lanUrl = DEFAULT_LAN_URL;
    private String token = "";
    private int retries = 0;
    private boolean autoStartSent = false;
    private volatile boolean reconnectScheduled = false;
    private volatile boolean aecActive = false;
    private Runnable pendingReconnect;

    // Screen-off fallback volume long-press detector (works even without Accessibility)
    private BroadcastReceiver volumeReceiver;
    private long volBurstStartMs = 0L;
    private int volBurstCount = 0;
    private int volBurstStream = -1;
    private int volRestoreLevel = -1;
    private long ignoringVolumeRestoreUntil = 0L;
    private long lastScreenOffWakeMs = 0L;

    private Thread captureThread;
    private Thread playbackThread;
    private AudioRecord mic;
    private AudioTrack speaker;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor ns;
    private AudioManager audioManager;
    private AudioDeviceCallback deviceCallback;
    private MediaSession mediaSession;
    private PowerManager.WakeLock wakeLock;

    private final Handler handler = new Handler(Looper.getMainLooper());
    // 60ms downlink chunks: 14 frames (~840ms max jitter tolerance, smooth over WAN)
    private final LinkedBlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>(14);

    // Disable OkHttp RFC6455 pingInterval (Tailscale Funnel + 50fps binary PCM caused false 40s pong timeouts);
    // rely on our own application-level 5s JSON ping/pong + 250ms server levels watchdog instead.
    private final OkHttpClient wanClient = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient lanClient = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient lanProbeClient = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(900, TimeUnit.MILLISECONDS)
            .readTimeout(900, TimeUnit.MILLISECONDS)
            .build();

    private final Runnable pingRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            WebSocket w = ws;
            long now = System.currentTimeMillis();
            if (connected && w != null) {
                // True dead-socket watchdog: server sends levels every 250ms; 25s silence means genuinely dead
                if (lastRxMs > 0 && now - lastRxMs > 25000L) {
                    Log.w(TAG, "Watchdog: no RX for " + (now - lastRxMs) + "ms, reconnecting");
                    w.cancel();
                    onConnectionLost(w, "网络无响应，自动重连中...", false);
                } else {
                    w.send("{\"type\":\"ping\",\"t\":" + now + "}");
                }
            }
            handler.postDelayed(this, 5000);
        }
    };

    private OkHttpClient activeHttpClient() {
        return usingLan ? lanClient : wanClient;
    }

    private void updateStatus(String text) {
        if (text == null || text.equals(status)) return;
        status = text;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Intent stopIntent = new Intent(this, VoiceService.class).setAction("stop");
        Intent toggleIntent = new Intent(this, VoiceService.class).setAction("toggle_wake");
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent togglePi = PendingIntent.getService(
                this, 2, toggleIntent, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Fola 语音 · " + routeLabel)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "切换开麦", togglePi).build())
                .addAction(new Notification.Action.Builder(null, "断开", stopPi).build())
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && "toggle_wake".equals(intent.getAction())) {
            toggleWake("通知栏");
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Fola 语音后台连接", NotificationManager.IMPORTANCE_LOW));
        }
        startForeground(NOTIF_ID, buildNotification("正在初始化音频与网络..."));

        instance = this;
        running = true;
        autoStartSent = false;
        retries = 0;

        SharedPreferences prefs = getSharedPreferences("fola", MODE_PRIVATE);
        wanUrl = normalizeUrl(prefs.getString("wan_url", DEFAULT_WAN_URL));
        if (wanUrl.isEmpty()) wanUrl = DEFAULT_WAN_URL;
        lanUrl = normalizeUrl(prefs.getString("lan_url", DEFAULT_LAN_URL));
        token = prefs.getString("token", "").trim();

        if (!wanUrl.startsWith("https://") || token.isEmpty()) {
            updateStatus("请先在连接设置中填写 HTTPS 地址和访问令牌");
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fola:voice");
                wakeLock.acquire();
            }

            setupAudioRouting();
            setupAudioHardware();
            setupMediaSession();
            registerScreenOffVolumeReceiver();

            captureThread = new Thread(this::captureLoop, "fola-mic");
            captureThread.setPriority(Thread.MAX_PRIORITY);
            captureThread.start();

            playbackThread = new Thread(this::playbackLoop, "fola-player");
            playbackThread.setPriority(Thread.MAX_PRIORITY);
            playbackThread.start();

            handler.postDelayed(pingRunnable, 5000);
            pickRouteAndConnect();
        } catch (Exception e) {
            Log.e(TAG, "Failed to start VoiceService", e);
            updateStatus("音频启动失败: " + e.getMessage());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private String normalizeUrl(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("/+$", "");
    }

    private void setupAudioRouting() {
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audioManager == null) return;
        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        applyBestCommunicationDevice();

        deviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                if (running) applyBestCommunicationDevice();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                if (running) applyBestCommunicationDevice();
            }
        };
        audioManager.registerAudioDeviceCallback(deviceCallback, handler);
    }

    private void applyBestCommunicationDevice() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
                AudioDeviceInfo btBle = null;
                AudioDeviceInfo btSco = null;
                AudioDeviceInfo wired = null;
                AudioDeviceInfo builtinSpeaker = null;
                for (AudioDeviceInfo d : devices) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_BLE_HEADSET) btBle = d;
                    else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) btSco = d;
                    else if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_USB_HEADSET) wired = d;
                    else if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) builtinSpeaker = d;
                }
                AudioDeviceInfo chosen = btBle != null ? btBle : (btSco != null ? btSco : (wired != null ? wired : builtinSpeaker));
                if (chosen != null) {
                    boolean accepted = audioManager.setCommunicationDevice(chosen);
                    AudioDeviceInfo actual = audioManager.getCommunicationDevice();
                    if (!accepted || actual == null || actual.getId() != chosen.getId()) {
                        audioDeviceLabel = actual == null ? "系统默认音频（路由切换失败）" : "系统当前音频（路由切换失败）";
                        Log.w(TAG, "Requested audio route was not applied. accepted=" + accepted + " actual=" + actual);
                        return;
                    }
                    String name = actual.getProductName() != null ? actual.getProductName().toString() : "";
                    if (actual.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET || actual.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        audioDeviceLabel = "蓝牙耳机" + (name.isEmpty() ? "" : " (" + name + ")");
                    } else if (actual.getType() == AudioDeviceInfo.TYPE_WIRED_HEADSET || actual.getType() == AudioDeviceInfo.TYPE_USB_HEADSET) {
                        audioDeviceLabel = "有线耳机" + (name.isEmpty() ? "" : " (" + name + ")");
                    } else {
                        audioDeviceLabel = aecActive ? "手机扬声器（已开硬件回声消除）" : "手机扬声器";
                    }
                    Log.i(TAG, "Audio route -> " + audioDeviceLabel + " type=" + chosen.getType());
                    return;
                }
            }
            // Fallback for Android 8-11
            audioManager.setSpeakerphoneOn(true);
            audioDeviceLabel = "手机扬声器";
        } catch (Exception e) {
            Log.w(TAG, "applyBestCommunicationDevice failed", e);
            audioDeviceLabel = "系统默认音频";
        }
    }

    private void setupAudioHardware() {
        // Native 16kHz mono Int16 matches both agy MIC and Whisper directly (33% less WAN bandwidth, zero resampling)
        AudioFormat inFmt = new AudioFormat.Builder()
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        int minIn = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        mic = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(inFmt)
                .setBufferSizeInBytes(Math.max(7680, minIn * 2))
                .build();
        if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("麦克风初始化失败");
        }

        int sessionId = mic.getAudioSessionId();
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) {
                    aec.setEnabled(true);
                    aecActive = aec.getEnabled();
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) ns.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "AudioFX init warning", e);
        }
        if (aecActive && "手机扬声器".equals(audioDeviceLabel)) {
            audioDeviceLabel = "手机扬声器（已开硬件回声消除）";
        }

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioFormat outFmt = new AudioFormat.Builder()
                .setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        int minOut = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        speaker = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(outFmt)
                .setBufferSizeInBytes(Math.max(4800, minOut * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setSessionId(sessionId)
                .build();

        mic.startRecording();
        speaker.play();
    }

    private void setupMediaSession() {
        try {
            mediaSession = new MediaSession(this, "FolaVoiceSession");
            mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    toggleWake("耳机按键");
                }

                @Override
                public void onPause() {
                    toggleWake("耳机按键");
                }

                @Override
                public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                    KeyEvent ke = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                    if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN) {
                        int code = ke.getKeyCode();
                        if (code == KeyEvent.KEYCODE_HEADSETHOOK
                                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                                || code == KeyEvent.KEYCODE_MEDIA_PLAY
                                || code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                            toggleWake("耳机按键");
                            return true;
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }
            });
            PlaybackState ps = new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_PLAYING, 0, 1.0f)
                    .build();
            mediaSession.setPlaybackState(ps);
            mediaSession.setActive(true);
        } catch (Exception e) {
            Log.w(TAG, "MediaSession setup warning", e);
        }
    }

    private static float computePcm16Rms(byte[] buf, int len) {
        int samples = len / 2;
        if (samples <= 0) return 0f;
        double sum = 0.0;
        for (int i = 0; i < samples; i++) {
            int lo = buf[i * 2] & 0xFF;
            int hi = buf[i * 2 + 1];
            short s = (short) ((hi << 8) | lo);
            double f = s / 32768.0;
            sum += f * f;
        }
        return (float) Math.sqrt(sum / samples);
    }

    private void captureLoop() {
        // 60ms @ 16kHz Int16 mono = 1920 bytes (~16.6 fps, 32 KB/s — eliminates WAN TCP congestion)
        byte[] buf = new byte[1920];
        java.util.ArrayDeque<byte[]> preRoll = new java.util.ArrayDeque<>(4);
        int standbyTailFrames = 0; // ~14 frames = 840ms trailing silence after wake speech
        while (running) {
            try {
                int n = mic.read(buf, 0, buf.length);
                if (n <= 0) continue;
                WebSocket socket = ws;
                if (!connected || socket == null) continue;

                boolean activeTalk = held || micOpen;
                boolean wakeEnabled = getSharedPreferences("fola", MODE_PRIVATE).getBoolean("wake", true);

                if (activeTalk) {
                    // Actively talking to Fola: NEVER drop mid-sentence frames (256KB buffer allowance)
                    standbyTailFrames = 0;
                    preRoll.clear();
                    if (socket.queueSize() < 262144) {
                        socket.send(ByteString.of(buf, 0, n));
                        sentFrames++;
                    }
                    continue;
                }

                // Standby mode: if wake-word disabled, send 0 bytes/sec
                if (!wakeEnabled) {
                    preRoll.clear();
                    standbyTailFrames = 0;
                    continue;
                }

                // Standby with wake-word ON: only stream when speech energy is detected + 240ms pre-roll + 840ms tail
                float rms = computePcm16Rms(buf, n);
                if (rms >= 0.010f) {
                    if (standbyTailFrames == 0) {
                        while (!preRoll.isEmpty()) {
                            byte[] pr = preRoll.pollFirst();
                            if (pr != null && socket.queueSize() < 262144) {
                                socket.send(ByteString.of(pr, 0, pr.length));
                                sentFrames++;
                            }
                        }
                    }
                    standbyTailFrames = 14;
                    if (socket.queueSize() < 262144) {
                        socket.send(ByteString.of(buf, 0, n));
                        sentFrames++;
                    }
                } else if (standbyTailFrames > 0) {
                    standbyTailFrames--;
                    if (socket.queueSize() < 262144) {
                        socket.send(ByteString.of(buf, 0, n));
                        sentFrames++;
                    }
                } else {
                    byte[] copy = new byte[n];
                    System.arraycopy(buf, 0, copy, 0, n);
                    if (preRoll.size() >= 4) preRoll.pollFirst();
                    preRoll.addLast(copy);
                }
            } catch (Exception e) {
                if (running) Log.w(TAG, "captureLoop err", e);
                break;
            }
        }
    }

    private void playbackLoop() {
        while (running) {
            try {
                byte[] chunk = audioQueue.poll(500, TimeUnit.MILLISECONDS);
                if (chunk == null || !running) continue;
                // Half-duplex silence when holding PTT or speaker muted so speaker never feeds back while you talk
                if (speakerMuted || held) continue;
                speaker.write(chunk, 0, chunk.length);
            } catch (InterruptedException ignored) {
                break;
            } catch (Exception e) {
                if (running) updateStatus("播放异常: " + e.getMessage());
            }
        }
    }

    private void pickRouteAndConnect() {
        if (!running) return;
        SharedPreferences prefs = getSharedPreferences("fola", MODE_PRIVATE);
        boolean preferLan = prefs.getBoolean("prefer_lan", false);
        if (preferLan && lanUrl.startsWith("https://")) {
            updateStatus("正在探测最佳网络线路...");
            Request probe = new Request.Builder().url(lanUrl + "/api/health").get().build();
            lanProbeClient.newCall(probe).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    if (!running) return;
                    usingLan = false;
                    activeBaseUrl = wanUrl;
                    routeLabel = "广域网 Tailscale";
                    handler.post(() -> connectWebSocket());
                }

                @Override
                public void onResponse(Call call, Response response) {
                    boolean ok = response.isSuccessful();
                    response.close();
                    if (!running) return;
                    if (ok) {
                        usingLan = true;
                        activeBaseUrl = lanUrl;
                        routeLabel = "局域网直连";
                    } else {
                        usingLan = false;
                        activeBaseUrl = wanUrl;
                        routeLabel = "广域网 Tailscale";
                    }
                    handler.post(() -> connectWebSocket());
                }
            });
        } else {
            usingLan = false;
            activeBaseUrl = wanUrl;
            routeLabel = "广域网 Tailscale";
            connectWebSocket();
        }
    }

    private void connectWebSocket() {
        if (!running) return;
        if (pendingReconnect != null) {
            handler.removeCallbacks(pendingReconnect);
            pendingReconnect = null;
        }
        reconnectScheduled = false;
        updateStatus("正在连接 Mac（" + routeLabel + "）...");
        String wsUrl = activeBaseUrl.replaceFirst("^https://", "wss://")
                + "/ws?client=android&mode=auto&in_rate=16000&token=" + Uri.encode(token);

        WebSocket prev = ws;
        ws = null;
        if (prev != null) {
            try { prev.cancel(); } catch (Exception ignored) {}
        }

        Request req = new Request.Builder().url(wsUrl).build();
        ws = activeHttpClient().newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket w, Response r) {
                if (w != ws || !running) {
                    w.cancel();
                    return;
                }
                connected = true;
                retries = 0;
                reconnectScheduled = false;
                lastRxMs = System.currentTimeMillis();
                audioQueue.clear();
                updateStatus("已连接（" + routeLabel + "），等待 Fola 状态...");
                syncGateConfig(false);
                if (!autoStartSent) {
                    autoStartSent = true;
                    api("/api/voice-agent/start", "{\"continue_last\":true}");
                }
            }

            @Override
            public void onMessage(WebSocket w, String text) {
                if (w != ws || !running) return;
                lastRxMs = System.currentTimeMillis();
                try {
                    JSONObject j = new JSONObject(text);
                    String type = j.optString("type");
                    if ("gate".equals(type)) {
                        applyGateJson(j.optJSONObject("gate"));
                        confirmed = held && "ptt_held".equals(gateState);
                        if (confirmed) updateStatus("正在开麦（按住说话）");
                    } else if ("levels".equals(type)) {
                        uplinkLevel = (float) j.optDouble("uplink", 0.0);
                        downlinkLevel = (float) j.optDouble("downlink", 0.0);
                        liveReady = j.optBoolean("live_ready", false);
                        agentStatus = j.optString("agent_status", "待机");
                        applyGateJson(j.optJSONObject("gate"));

                        String stateText = "open".equals(gateState) ? "自由开麦"
                                : ("ptt_held".equals(gateState) ? "按住开麦中"
                                : ("wake_active".equals(gateState) ? "已唤醒开麦 (" + wakeRemainingSec + "s)"
                                : "闭麦待机"));
                        updateStatus(stateText + " · " + (liveReady ? "Fola 已上线" : agentStatus));
                        details = "线路 " + routeLabel
                                + (rttMs >= 0 ? " · 延迟 " + rttMs + "ms" : "")
                                + " · 上行帧 " + sentFrames + " · 下行 " + (receivedBytes / 1024) + "KB";
                    } else if ("pong".equals(type)) {
                        long t = j.optLong("t", 0L);
                        if (t > 0) rttMs = Math.max(0, System.currentTimeMillis() - t);
                    } else if ("error".equals(type)) {
                        updateStatus("错误: " + j.optString("message"));
                    }
                } catch (Exception ignored) {}
            }

            @Override
            public void onMessage(WebSocket w, ByteString bytes) {
                if (w != ws || !running) return;
                lastRxMs = System.currentTimeMillis();
                int sz = bytes.size();
                receivedBytes += sz;
                if (sz == 0) {
                    // Interrupt / clear buffer signal from Fola
                    audioQueue.clear();
                    try {
                        speaker.pause();
                        speaker.flush();
                        speaker.play();
                    } catch (Exception ignored) {}
                    return;
                }
                if (speakerMuted || held) return;
                byte[] raw = bytes.toByteArray();
                if (!audioQueue.offer(raw)) {
                    audioQueue.poll();
                    audioQueue.offer(raw);
                }
            }

            @Override
            public void onFailure(WebSocket w, Throwable t, Response r) {
                Log.w(TAG, "WS onFailure: " + (t != null ? t.toString() : "null"));
                boolean unauthorized = r != null && r.code() == 401;
                onConnectionLost(w, unauthorized ? "访问令牌无效，请检查连接设置" : "网络波动，准备重连: " + (t != null ? t.getMessage() : ""), unauthorized);
            }

            @Override
            public void onClosed(WebSocket w, int code, String reason) {
                Log.w(TAG, "WS onClosed: code=" + code + " reason=" + reason);
                boolean terminal = (code == 4000 || code == 4401);
                onConnectionLost(w, terminal ? ("连接已关闭 (" + code + ") " + reason) : "连接断开，自动重连中...", terminal);
            }

            @Override
            public void onClosing(WebSocket w, int code, String reason) {
                w.close(code, reason);
            }
        });
    }

    private void applyGateJson(JSONObject g) {
        if (g == null) return;
        gateState = g.optString("state", "standby");
        micOpen = g.optBoolean("mic_open", false);
        wakeRemainingSec = g.optInt("wake_remaining_sec", 0);
        lastHeard = g.optString("last_heard", "");
        lastEvent = g.optString("last_event", "");
    }

    private void onConnectionLost(WebSocket w, String msg, boolean terminal) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(() -> onConnectionLost(w, msg, terminal));
            return;
        }
        if (w == null || w != ws || !running) return;
        ws = null;
        connected = false;
        held = false;
        confirmed = false;
        micOpen = false;
        gateState = "standby";
        rttMs = -1;
        updateStatus(msg);
        audioQueue.clear();
        if (terminal) {
            stopSelf();
            return;
        }
        if (reconnectScheduled) return;
        reconnectScheduled = true;
        long delay = Math.min(10000L, 800L * (1L << Math.min(4, retries++)));
        pendingReconnect = () -> {
            pendingReconnect = null;
            if (!running || connected) return;
            reconnectScheduled = false;
            pickRouteAndConnect();
        };
        handler.postDelayed(pendingReconnect, delay);
    }

    public void syncGateConfig(boolean sleepNow) {
        WebSocket w = ws;
        if (w == null || !connected) return;
        SharedPreferences prefs = getSharedPreferences("fola", MODE_PRIVATE);
        boolean wakeOn = prefs.getBoolean("wake", true);
        String rawWords = prefs.getString("wake_words", DEFAULT_WAKE_WORDS);
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "gate_config");
            obj.put("mode", wakeOn ? "ptt_wake" : "ptt_only");
            obj.put("sleep_now", sleepNow);
            JSONArray arr = new JSONArray();
            for (String part : rawWords.split("[,，\\n]")) {
                String s = part.trim();
                if (!s.isEmpty()) arr.put(s);
            }
            obj.put("wake_words", arr);
            w.send(obj.toString());
        } catch (Exception ignored) {}
    }

    public void ptt(boolean active) {
        if (!connected) {
            if (active) updateStatus("尚未连接，请先点「连接语音」");
            return;
        }
        if (active == held) return;
        confirmed = false;
        held = active;
        if (active) {
            // Immediately mute/flush speaker on press so phone never plays echo while you speak
            audioQueue.clear();
            try {
                speaker.pause();
                speaker.flush();
                speaker.play();
            } catch (Exception ignored) {}
        }
        WebSocket w = ws;
        if (w != null && connected) {
            w.send("{\"type\":\"ptt\",\"active\":" + active + ",\"source\":\"android_ptt\"}");
        }
        if (active) updateStatus("正在开麦...");
    }

    public void toggleWake(String source) {
        WebSocket w = ws;
        if (w != null && connected) {
            w.send("{\"type\":\"toggle_wake\",\"source\":\"" + source + "\"}");
        }
    }

    public void vibrateFeedback(boolean opening) {
        try {
            Vibrator vib = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = getSystemService(VibratorManager.class);
                if (vm != null) vib = vm.getDefaultVibrator();
            } else {
                vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            }
            if (vib == null || !vib.hasVibrator()) return;
            if (opening) {
                vib.vibrate(VibrationEffect.createOneShot(55L, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vib.vibrate(VibrationEffect.createWaveform(new long[]{0L, 35L, 65L, 35L}, -1));
            }
        } catch (Exception ignored) {}
    }

    /**
     * Called when the configured volume key is held >= 420ms (from AccessibilityService or foreground Activity).
     * Returns true if hold-to-talk (PTT) was engaged so caller should call onVolumeKeyLongPressEnd() on key up.
     */
    public boolean onVolumeKeyLongPressStart(String source) {
        if (!connected) return false;
        SharedPreferences prefs = getSharedPreferences("fola", MODE_PRIVATE);
        boolean wakeMode = prefs.getBoolean("wake", true);
        if (wakeMode) {
            boolean currentlyAwake = "wake_active".equals(gateState);
            vibrateFeedback(!currentlyAwake);
            toggleWake(source);
            return false;
        } else {
            vibrateFeedback(true);
            ptt(true);
            return true;
        }
    }

    public void onVolumeKeyLongPressEnd() {
        if (held) {
            vibrateFeedback(false);
            ptt(false);
        }
    }

    private void registerScreenOffVolumeReceiver() {
        volumeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!running || !connected || intent == null) return;
                SharedPreferences prefs = getSharedPreferences("fola", MODE_PRIVATE);
                if (!prefs.getBoolean("vol_key_wake", true)) return;

                long now = SystemClock.uptimeMillis();
                if (now < ignoringVolumeRestoreUntil) return;
                if (now - VolumeKeyAccessibilityService.lastConsumedKeyMs < 850L) return;

                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null && pm.isInteractive()) {
                    // Only act as fallback when screen is OFF; screen-on uses Activity/Accessibility cleanly
                    volBurstCount = 0;
                    return;
                }

                int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                int newVol = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
                int oldVol = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1);
                if (stream < 0 || newVol < 0 || oldVol < 0) return;

                String which = prefs.getString("vol_key_which", "down");
                boolean wantDown = !"up".equals(which);
                int maxVol = audioManager != null ? audioManager.getStreamMaxVolume(stream) : 15;
                boolean matchDir = wantDown
                        ? (newVol < oldVol || (newVol == 0 && oldVol == 0))
                        : (newVol > oldVol || (newVol == maxVol && oldVol == maxVol));
                if (!matchDir) {
                    volBurstCount = 0;
                    return;
                }

                if (now - volBurstStartMs > 750L || stream != volBurstStream) {
                    volBurstStartMs = now;
                    volBurstCount = 1;
                    volBurstStream = stream;
                    volRestoreLevel = oldVol;
                } else {
                    volBurstCount++;
                }

                if (volBurstCount >= 3 && now - lastScreenOffWakeMs > 1200L) {
                    volBurstCount = 0;
                    lastScreenOffWakeMs = now;
                    if (audioManager != null && volRestoreLevel >= 0) {
                        ignoringVolumeRestoreUntil = now + 500L;
                        try {
                            audioManager.setStreamVolume(stream, volRestoreLevel, 0);
                        } catch (Exception ignored) {}
                    }
                    if (prefs.getBoolean("wake", true)) {
                        boolean currentlyAwake = "wake_active".equals(gateState);
                        vibrateFeedback(!currentlyAwake);
                        toggleWake("息屏音量键");
                        Log.i(TAG, "Screen-off volume burst triggered Fola wake toggle");
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(volumeReceiver, filter);
            }
        } catch (Exception e) {
            Log.w(TAG, "registerScreenOffVolumeReceiver warning", e);
        }
    }

    public void setSpeakerMuted(boolean muted) {
        speakerMuted = muted;
        if (muted) audioQueue.clear();
    }

    public void api(String path, String jsonBody) {
        String base = activeBaseUrl != null && !activeBaseUrl.isEmpty() ? activeBaseUrl : wanUrl;
        Request req = new Request.Builder()
                .url(base + path)
                .header("X-Bridge-Token", token)
                .post(RequestBody.create(MediaType.parse("application/json"), jsonBody))
                .build();
        activeHttpClient().newCall(req).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                updateStatus("指令请求失败: " + e.getMessage());
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!response.isSuccessful()) {
                        updateStatus("指令返回 HTTP " + response.code());
                    }
                } finally {
                    response.close();
                }
            }
        });
    }

    @Override
    public void onDestroy() {
        ptt(false);
        running = false;
        connected = false;
        handler.removeCallbacksAndMessages(null);

        if (ws != null) {
            try { ws.close(1000, "User disconnected"); } catch (Exception ignored) {}
            ws = null;
        }
        if (mic != null) { try { mic.stop(); } catch (Exception ignored) {} }
        if (speaker != null) { try { speaker.pause(); speaker.flush(); } catch (Exception ignored) {} }
        for (Thread t : new Thread[]{captureThread, playbackThread}) {
            if (t != null) {
                t.interrupt();
                try { t.join(1000); } catch (InterruptedException ignored) {}
            }
        }
        if (aec != null) { try { aec.release(); } catch (Exception ignored) {} aec = null; }
        if (ns != null) { try { ns.release(); } catch (Exception ignored) {} ns = null; }
        if (mic != null) { try { mic.release(); } catch (Exception ignored) {} mic = null; }
        if (speaker != null) { try { speaker.release(); } catch (Exception ignored) {} speaker = null; }

        if (mediaSession != null) {
            try { mediaSession.setActive(false); mediaSession.release(); } catch (Exception ignored) {}
            mediaSession = null;
        }
        if (volumeReceiver != null) {
            try { unregisterReceiver(volumeReceiver); } catch (Exception ignored) {}
            volumeReceiver = null;
        }
        if (audioManager != null) {
            try {
                if (deviceCallback != null) audioManager.unregisterAudioDeviceCallback(deviceCallback);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice();
                } else {
                    audioManager.setSpeakerphoneOn(false);
                }
                audioManager.setMode(AudioManager.MODE_NORMAL);
            } catch (Exception ignored) {}
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }

        wanClient.dispatcher().cancelAll();
        lanClient.dispatcher().cancelAll();
        instance = null;
        status = "已断开";
        routeLabel = "未连接";
        gateState = "standby";
        micOpen = false;
        uplinkLevel = 0f;
        downlinkLevel = 0f;
        rttMs = -1;
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
