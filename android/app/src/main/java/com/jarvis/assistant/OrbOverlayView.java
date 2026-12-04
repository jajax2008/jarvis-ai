package com.jarvis.assistant;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * The floating orb.
 *
 * <p>A single hardware-accelerated {@link View} that paints the whole energy
 * ball: a deep navy aura, an electric-blue halo, counter-rotating energy rings,
 * a white-hot cyan core and voice-driven ripples. Everything is derived from one
 * time base so the motion stays smooth at the display's refresh rate and nothing
 * flickers the way a second activity or WebView would.</p>
 *
 * <p>Phases: listening breathes with a cyan halo, thinking swirls fast, speaking
 * expands and contracts with the voice.</p>
 */
public class OrbOverlayView extends View {

    public static final int PHASE_IDLE = 0;
    public static final int PHASE_LISTENING = 1;
    public static final int PHASE_THINKING = 2;
    public static final int PHASE_SPEAKING = 3;

    /** Bright cyan core, electric-blue mid glow, deep navy outer aura. */
    private static final int CORE = Color.rgb(124, 232, 255);
    private static final int MID = Color.rgb(0, 149, 255);
    private static final int AURA = Color.rgb(0, 43, 89);
    private static final int THINK_TINT = Color.rgb(150, 240, 255);

    private final Paint auraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint plasmaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();

    private long origin = System.nanoTime();
    private int phase = PHASE_IDLE;
    private int accent = MID;
    private float radius = 120f;

    public OrbOverlayView(Context context) {
        super(context);
        init();
    }

    public OrbOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setLayerType(LAYER_TYPE_HARDWARE, null);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        plasmaPaint.setStyle(Paint.Style.STROKE);
        plasmaPaint.setStrokeCap(Paint.Cap.ROUND);
        ripplePaint.setStyle(Paint.Style.STROKE);
        dotPaint.setColor(Color.WHITE);
        setClickable(true);
    }

    public void setPhase(int next) {
        if (phase == next) return;
        phase = next;
        accent = (next == PHASE_THINKING) ? THINK_TINT : MID;
        rebuildShaders();
        invalidate();
    }

    public int getPhase() {
        return phase;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        radius = Math.min(w, h) * 0.30f;
        rebuildShaders();
    }

    private void rebuildShaders() {
        if (radius <= 0f) return;
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;

        /* deep navy outer aura */
        auraPaint.setShader(new RadialGradient(
                cx, cy, radius * 2.4f,
                new int[]{
                        withAlpha(AURA, 210),
                        withAlpha(AURA, 120),
                        withAlpha(MID, 40),
                        withAlpha(MID, 0)
                },
                new float[]{0f, 0.42f, 0.72f, 1f},
                Shader.TileMode.CLAMP));

        /* electric-blue halo */
        haloPaint.setShader(new RadialGradient(
                cx, cy, radius * 1.65f,
                new int[]{
                        withAlpha(accent, 90),
                        withAlpha(accent, 34),
                        withAlpha(accent, 0)
                },
                new float[]{0f, 0.46f, 1f},
                Shader.TileMode.CLAMP));

        /* cyan plasma core: white hot centre melting into electric blue */
        corePaint.setShader(new RadialGradient(
                cx, cy, radius * 0.52f,
                new int[]{
                        Color.WHITE,
                        CORE,
                        withAlpha(accent, 210),
                        withAlpha(AURA, 90),
                        withAlpha(AURA, 0)
                },
                new float[]{0f, 0.24f, 0.52f, 0.78f, 1f},
                Shader.TileMode.CLAMP));

        ringPaint.setColor(accent);
        plasmaPaint.setColor(CORE);
        ripplePaint.setColor(CORE);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w / 2f;
        float cy = h / 2f;
        float t = (System.nanoTime() - origin) / 1_000_000_000f;

        boolean listening = phase == PHASE_LISTENING;
        boolean thinking = phase == PHASE_THINKING;
        boolean speaking = phase == PHASE_SPEAKING;
        boolean excited = thinking || speaking;

        /* speaking: the whole orb breathes with the voice ------------------ */
        float voice = speaking
                ? 1f + 0.055f * (float) Math.sin(t * 7.4f) + 0.02f * (float) Math.sin(t * 13.1f)
                : 1f;

        canvas.save();
        canvas.scale(voice, voice, cx, cy);

        /* outer aura ------------------------------------------------------ */
        float auraBreathe = listening
                ? 0.96f + 0.09f * (float) Math.sin(t * 1.35f)
                : (speaking ? 1.02f + 0.10f * (float) Math.sin(t * 7.4f) : 0.97f + 0.05f * (float) Math.sin(t * 1.05f));
        canvas.save();
        canvas.scale(auraBreathe, auraBreathe, cx, cy);
        canvas.drawCircle(cx, cy, radius * 2.25f, auraPaint);
        canvas.restore();

        /* cyan halo ------------------------------------------------------- */
        float haloBreathe = 0.94f + 0.06f * (float) Math.sin(t * (excited ? 2.4 : 1.15));
        canvas.save();
        canvas.scale(haloBreathe, haloBreathe, cx, cy);
        canvas.drawCircle(cx, cy, radius * 1.5f, haloPaint);
        canvas.restore();

        /* voice ripples --------------------------------------------------- */
        if (listening || speaking) {
            ripplePaint.setStyle(Paint.Style.STROKE);
            float speed = speaking ? 0.86f : 0.42f;
            int count = speaking ? 3 : 2;
            for (int i = 0; i < count; i++) {
                float progress = ((t * speed) + i * (1f / count)) % 1f;
                float rr = radius * (0.60f + progress * 1.10f);
                ripplePaint.setStrokeWidth(dp(1.2f + (1f - progress) * 1.4f));
                ripplePaint.setAlpha((int) ((speaking ? 170 : 130) * (1f - progress)));
                canvas.drawCircle(cx, cy, rr, ripplePaint);
            }
        }

        /* rotating energy rings ------------------------------------------- */
        float outer = radius * 1.0f;
        arcRect.set(cx - outer, cy - outer, cx + outer, cy + outer);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(2.2f));
        ringPaint.setAlpha(240);
        float spin = (t * (thinking ? 260f : (speaking ? 96f : 34f))) % 360f;
        canvas.save();
        canvas.rotate(spin, cx, cy);
        canvas.drawArc(arcRect, 0f, 112f, false, ringPaint);
        canvas.drawArc(arcRect, 180f, 112f, false, ringPaint);
        canvas.restore();

        /* inner plasma: fast swirling arcs --------------------------------- */
        float plasmaR = radius * 0.74f;
        arcRect.set(cx - plasmaR, cy - plasmaR, cx + plasmaR, cy + plasmaR);
        plasmaPaint.setStrokeWidth(dp(thinking ? 3.4f : 2.4f));
        plasmaPaint.setAlpha(thinking ? 235 : 170);
        float plasmaSpin = -(t * (thinking ? 420f : (speaking ? 150f : 60f))) % 360f;
        canvas.save();
        canvas.rotate(plasmaSpin, cx, cy);
        canvas.drawArc(arcRect, 12f, 74f, false, plasmaPaint);
        canvas.drawArc(arcRect, 132f, 74f, false, plasmaPaint);
        canvas.drawArc(arcRect, 252f, 74f, false, plasmaPaint);
        canvas.restore();

        /* dashed counter-rotating guide ring ------------------------------- */
        float middle = radius * 0.86f;
        arcRect.set(cx - middle, cy - middle, cx + middle, cy + middle);
        ringPaint.setStrokeWidth(dp(1.1f));
        ringPaint.setAlpha(115);
        ringPaint.setPathEffect(new DashPathEffect(new float[]{dp(7f), dp(11f)}, 0f));
        canvas.save();
        canvas.rotate(-(t * (excited ? 120f : 24f)) % 360f, cx, cy);
        canvas.drawArc(arcRect, 0f, 360f, false, ringPaint);
        canvas.restore();
        ringPaint.setPathEffect(null);

        /* inner crisp ring ------------------------------------------------- */
        float inner = radius * 0.58f;
        arcRect.set(cx - inner, cy - inner, cx + inner, cy + inner);
        ringPaint.setStrokeWidth(dp(1.6f));
        ringPaint.setAlpha(200);
        canvas.save();
        canvas.rotate((t * (excited ? 240f : 56f)) % 360f, cx, cy);
        canvas.drawArc(arcRect, 40f, 220f, false, ringPaint);
        canvas.restore();

        /* core ------------------------------------------------------------- */
        float pulseSpeed = listening ? 2.6f : (thinking ? 4.2f : (speaking ? 7.4f : 1.15f));
        float pulse = 0.93f + 0.07f * (float) Math.sin(t * pulseSpeed);
        if (speaking) pulse += 0.05f * (float) Math.sin(t * 13.1f);
        dotPaint.setColor(Color.argb(235, 255, 255, 255));
        canvas.save();
        canvas.scale(pulse, pulse, cx, cy);
        canvas.drawCircle(cx, cy, radius * 0.46f, corePaint);
        canvas.drawCircle(cx, cy, radius * 0.125f, dotPaint);
        canvas.restore();

        canvas.restore();

        if (isAttachedToWindow() && getVisibility() == VISIBLE) {
            postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        origin = System.nanoTime();
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        setLayerType(LAYER_TYPE_NONE, null);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
