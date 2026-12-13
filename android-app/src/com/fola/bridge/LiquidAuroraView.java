package com.fola.bridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.view.View;

/**
 * 方案一：液态极光球（Liquid Aurora）原生硬件加速流体视图。
 * 60-120fps 实时响应通话状态、麦克风上行能量、Fola 下行声波与唤醒倒计时。
 */
public class LiquidAuroraView extends View {
    public static final int MODE_DISCONNECTED = 0;
    public static final int MODE_CONNECTING = 1;
    public static final int MODE_STANDBY = 2;
    public static final int MODE_LISTENING = 3;
    public static final int MODE_SPEAKING = 4;
    public static final int MODE_WAKE = 5;

    private static final int BLOB_POINTS = 72;
    private static final float TWO_PI = (float) (Math.PI * 2.0);

    private int mode = MODE_DISCONNECTED;
    private float targetAudioEnergy = 0f;
    private float smoothEnergy = 0.12f;
    private float smoothScale = 1.0f;
    private float wakeProgress = 0f; // 0..1 countdown ring during wake_active
    private boolean pressed = false;

    private long startTimeMs = SystemClock.uptimeMillis();
    private boolean animating = true;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint auraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path blobPath = new Path();
    private final Matrix shaderMatrix = new Matrix();
    private final RectF arcRect = new RectF();
    private final RectF layerRect = new RectF();

    private final float[] cosTable = new float[BLOB_POINTS + 1];
    private final float[] sinTable = new float[BLOB_POINTS + 1];

    private int lastW = 0;
    private int lastH = 0;
    private int lastPaletteMode = -1;

    // Reusable radial gradients per palette to keep per-frame allocations near zero
    private final RadialGradient[] layerGradients = new RadialGradient[3];
    private RadialGradient bgGradient;
    private RadialGradient auraGradient;
    private RadialGradient coreGradient;
    private SweepGradient connectingSweep;

    public LiquidAuroraView(Context context) {
        super(context);
        for (int i = 0; i <= BLOB_POINTS; i++) {
            double a = (i / (double) BLOB_POINTS) * Math.PI * 2.0;
            cosTable[i] = (float) Math.cos(a);
            sinTable[i] = (float) Math.sin(a);
        }

        blobPaint.setStyle(Paint.Style.FILL);
        blobPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));

        ripplePaint.setStyle(Paint.Style.STROKE);
        rimPaint.setStyle(Paint.Style.STROKE);

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setVisualState(int newMode, float audioEnergy, float wakeFrac, boolean isPressed) {
        this.mode = newMode;
        this.targetAudioEnergy = Math.max(0f, Math.min(1f, audioEnergy));
        this.wakeProgress = Math.max(0f, Math.min(1f, wakeFrac));
        this.pressed = isPressed;
    }

    public void setAnimating(boolean active) {
        this.animating = active;
        if (active) postInvalidateOnAnimation();
    }

    public float getOrbCenterX() {
        return getWidth() * 0.5f;
    }

    public float getOrbCenterY() {
        return getHeight() * 0.41f;
    }

    public float getOrbBaseRadius() {
        return Math.min(getWidth(), getHeight()) * 0.255f;
    }

    private void rebuildShaders(int w, int h, int paletteMode) {
        if (w <= 0 || h <= 0) return;
        float cx = w * 0.5f;
        float cy = h * 0.41f;
        float baseR = Math.min(w, h) * 0.255f;

        if (w != lastW || h != lastH || bgGradient == null) {
            bgGradient = new RadialGradient(
                    cx, cy, Math.max(w, h) * 0.85f,
                    new int[]{0xFF0E1B33, 0xFF060A13, 0xFF020408},
                    new float[]{0f, 0.52f, 1f},
                    Shader.TileMode.CLAMP);
            bgPaint.setShader(bgGradient);

            coreGradient = new RadialGradient(
                    -baseR * 0.24f, -baseR * 0.28f, baseR * 0.95f,
                    new int[]{0x99FFFFFF, 0x33E0F2FE, 0x00FFFFFF},
                    new float[]{0f, 0.30f, 1f},
                    Shader.TileMode.CLAMP);
            corePaint.setShader(coreGradient);

            connectingSweep = new SweepGradient(
                    0, 0,
                    new int[]{0x0038BDF8, 0xCC67E8F9, 0xCC818CF8, 0x00818CF8},
                    new float[]{0f, 0.35f, 0.7f, 1f});

            lastW = w;
            lastH = h;
        }

        if (paletteMode != lastPaletteMode || layerGradients[0] == null) {
            int[][] colors;
            int[] auraColors;
            switch (paletteMode) {
                case MODE_LISTENING:
                    colors = new int[][]{
                            {0xCC22D3EE, 0x6610B981, 0x00000000},
                            {0xBB67E8F9, 0x553B82F6, 0x00000000},
                            {0xAA34D399, 0x5506B6D4, 0x00000000}
                    };
                    auraColors = new int[]{0x5822D3EE, 0x2410B981, 0x0004060B};
                    break;
                case MODE_SPEAKING:
                    colors = new int[][]{
                            {0xCC60A5FA, 0x66A855F7, 0x00000000},
                            {0xBB38BDF8, 0x666366F1, 0x00000000},
                            {0xAAC084FC, 0x5522D3EE, 0x00000000}
                    };
                    auraColors = new int[]{0x62818CF8, 0x2A38BDF8, 0x0004060B};
                    break;
                case MODE_WAKE:
                    colors = new int[][]{
                            {0xCC38BDF8, 0x666366F1, 0x00000000},
                            {0xBB2DD4BF, 0x553B82F6, 0x00000000},
                            {0xAAA78BFA, 0x5506B6D4, 0x00000000}
                    };
                    auraColors = new int[]{0x5038BDF8, 0x22A855F7, 0x0004060B};
                    break;
                case MODE_CONNECTING:
                    colors = new int[][]{
                            {0xAA38BDF8, 0x554F46E5, 0x00000000},
                            {0x9922D3EE, 0x443B82F6, 0x00000000},
                            {0x88818CF8, 0x440EA5E9, 0x00000000}
                    };
                    auraColors = new int[]{0x4238BDF8, 0x1A6366F1, 0x0004060B};
                    break;
                case MODE_STANDBY:
                    colors = new int[][]{
                            {0x990EA5E9, 0x441D4ED8, 0x00000000},
                            {0x881E40AF, 0x440F766E, 0x00000000},
                            {0x7738BDF8, 0x33312E81, 0x00000000}
                    };
                    auraColors = new int[]{0x2E38BDF8, 0x121E3A8A, 0x0004060B};
                    break;
                default: // DISCONNECTED
                    colors = new int[][]{
                            {0x66334155, 0x331E293B, 0x00000000},
                            {0x551E3A8A, 0x220F172A, 0x00000000},
                            {0x44475569, 0x221E293B, 0x00000000}
                    };
                    auraColors = new int[]{0x1E475569, 0x0C1E293B, 0x0004060B};
                    break;
            }
            for (int i = 0; i < 3; i++) {
                layerGradients[i] = new RadialGradient(
                        0f, 0f, baseR * 1.25f,
                        colors[i],
                        new float[]{0f, 0.62f, 1f},
                        Shader.TileMode.CLAMP);
            }
            auraGradient = new RadialGradient(
                    cx, cy, baseR * 2.45f,
                    auraColors,
                    new float[]{0f, 0.48f, 1f},
                    Shader.TileMode.CLAMP);
            auraPaint.setShader(auraGradient);
            lastPaletteMode = paletteMode;
        }
    }

    private float baseEnergyForMode(int m) {
        switch (m) {
            case MODE_LISTENING: return 0.78f;
            case MODE_SPEAKING: return 0.62f;
            case MODE_WAKE: return 0.48f;
            case MODE_CONNECTING: return 0.42f;
            case MODE_STANDBY: return 0.14f;
            default: return 0.08f;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        rebuildShaders(w, h, mode);

        float t = (SystemClock.uptimeMillis() - startTimeMs) * 0.001f;
        float desired = Math.min(1.15f, baseEnergyForMode(mode) + targetAudioEnergy * 0.65f);
        smoothEnergy += (desired - smoothEnergy) * 0.12f;

        float desiredScale = pressed ? 1.07f : (1.0f + smoothEnergy * 0.05f);
        smoothScale += (desiredScale - smoothScale) * 0.15f;

        float cx = w * 0.5f;
        float cy = h * 0.41f;
        float baseR = Math.min(w, h) * 0.255f * smoothScale;
        float dp = getResources().getDisplayMetrics().density;

        // 1. Deep obsidian space backdrop
        canvas.drawRect(0, 0, w, h, bgPaint);

        // 2. Reactive ambient aura glow
        canvas.drawRect(0, 0, w, h, auraPaint);

        // 3. Expanding concentric ripple rings when active
        if (smoothEnergy > 0.24f && mode != MODE_DISCONNECTED) {
            int rippleRgb = (mode == MODE_LISTENING) ? Color.rgb(103, 232, 249) : Color.rgb(165, 180, 252);
            ripplePaint.setStrokeWidth(1.25f * dp);
            for (int r = 0; r < 2; r++) {
                float phase = ((t * (0.42f + smoothEnergy * 0.34f) + r * 0.5f) % 1.0f);
                float rr = baseR * (1.06f + phase * 0.92f);
                int alpha = Math.max(0, Math.min(255, Math.round((1f - phase) * 72f)));
                ripplePaint.setColor(Color.argb(alpha, Color.red(rippleRgb), Color.green(rippleRgb), Color.blue(rippleRgb)));
                canvas.drawCircle(cx, cy, rr, ripplePaint);
            }
        }

        // 4. Layered organic fluid plasma blobs inside an offscreen layer for clean ADD blending
        float pad = baseR * 1.6f;
        layerRect.set(cx - pad, cy - pad, cx + pad, cy + pad);
        int saveCount = canvas.saveLayer(layerRect, null);
        for (int layer = 0; layer < 3; layer++) {
            float speed = 0.68f + smoothEnergy * 1.95f + layer * 0.36f;
            float wobble = baseR * (0.036f + smoothEnergy * 0.115f);
            float layerBase = baseR * (0.85f + layer * 0.085f);

            blobPath.reset();
            for (int i = 0; i <= BLOB_POINTS; i++) {
                float a = (i / (float) BLOB_POINTS) * TWO_PI;
                float n1 = (float) Math.sin(a * 3f + t * speed + layer * 2.1f);
                float n2 = (float) Math.cos(a * 5f - t * speed * 0.72f + layer * 1.3f);
                float n3 = (float) Math.sin(a * 2f + t * 0.85f - layer);
                float rad = layerBase + (n1 * 0.55f + n2 * 0.30f + n3 * 0.15f) * wobble;
                float x = cx + cosTable[i] * rad;
                float y = cy + sinTable[i] * rad;
                if (i == 0) {
                    blobPath.moveTo(x, y);
                } else {
                    blobPath.lineTo(x, y);
                }
            }
            blobPath.close();

            float ox = (float) Math.cos(t * 0.82f + layer * 2.0f) * baseR * 0.34f;
            float oy = (float) Math.sin(t * 0.71f + layer * 2.0f) * baseR * 0.34f;
            shaderMatrix.reset();
            shaderMatrix.setTranslate(cx + ox, cy + oy);
            layerGradients[layer].setLocalMatrix(shaderMatrix);
            blobPaint.setShader(layerGradients[layer]);
            canvas.drawPath(blobPath, blobPaint);
        }

        // Specular liquid-glass core highlight
        shaderMatrix.reset();
        shaderMatrix.setTranslate(cx, cy);
        coreGradient.setLocalMatrix(shaderMatrix);
        canvas.drawCircle(cx, cy, baseR * 0.88f, corePaint);
        canvas.restoreToCount(saveCount);

        // 5. Delicate frosted glass rim
        rimPaint.setStrokeWidth(1.0f * dp);
        rimPaint.setColor(mode == MODE_LISTENING ? 0x5567E8F9 : (mode == MODE_DISCONNECTED ? 0x2694A3B8 : 0x38E2E8F0));
        canvas.drawCircle(cx, cy, baseR * 0.94f, rimPaint);

        // 6. Connecting spinner arc OR Wake countdown progress arc
        if (mode == MODE_CONNECTING) {
            float r = baseR * 1.16f;
            arcRect.set(cx - r, cy - r, cx + r, cy + r);
            arcPaint.setStrokeWidth(2.2f * dp);
            shaderMatrix.reset();
            shaderMatrix.setRotate((t * 140f) % 360f);
            shaderMatrix.postTranslate(cx, cy);
            connectingSweep.setLocalMatrix(shaderMatrix);
            arcPaint.setShader(connectingSweep);
            canvas.drawArc(arcRect, 0, 360, false, arcPaint);
            arcPaint.setShader(null);
        } else if (mode == MODE_WAKE && wakeProgress > 0.01f) {
            float r = baseR * 1.15f;
            arcRect.set(cx - r, cy - r, cx + r, cy + r);
            arcPaint.setShader(null);
            arcPaint.setStrokeWidth(2.2f * dp);
            arcPaint.setColor(0x2838BDF8);
            canvas.drawCircle(cx, cy, r, arcPaint);
            arcPaint.setColor(0xDD67E8F9);
            canvas.drawArc(arcRect, -90f, 360f * wakeProgress, false, arcPaint);
        }

        if (animating) {
            postInvalidateOnAnimation();
        }
    }
}
