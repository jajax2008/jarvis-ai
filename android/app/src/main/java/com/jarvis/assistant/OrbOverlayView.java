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
 * <p>A plain hardware-accelerated {@link View}: three rotating arcs, a breathing
 * halo, a pulsing core and expanding ripples, all drawn from a single time base
 * so the motion stays perfectly smooth at the display's refresh rate. Drawing a
 * view is dramatically cheaper (and never flickers) compared with starting an
 * activity or a second WebView over somebody else's app.</p>
 */
public class OrbOverlayView extends View {

    public static final int PHASE_IDLE = 0;
    public static final int PHASE_LISTENING = 1;
    public static final int PHASE_THINKING = 2;
    public static final int PHASE_SPEAKING = 3;

    private static final int CYAN = Color.rgb(0, 230, 255);
    private static final int GOLD = Color.rgb(255, 195, 64);

    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();

    private long origin = System.nanoTime();
    private int phase = PHASE_IDLE;
    private int accent = CYAN;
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
        ripplePaint.setStyle(Paint.Style.STROKE);
        dotPaint.setColor(Color.WHITE);
        setClickable(true);
    }

    public void setPhase(int next) {
        if (phase == next) return;
        phase = next;
        accent = (next == PHASE_THINKING || next == PHASE_SPEAKING) ? GOLD : CYAN;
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

        haloPaint.setShader(new RadialGradient(
                cx, cy, radius * 2.2f,
                new int[]{
                        withAlpha(accent, 70),
                        withAlpha(accent, 26),
                        withAlpha(accent, 0)
                },
                new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP));

        corePaint.setShader(new RadialGradient(
                cx, cy, radius * 0.46f,
                new int[]{
                        Color.WHITE,
                        withAlpha(accent, 235),
                        withAlpha(accent, 70),
                        withAlpha(accent, 0)
                },
                new float[]{0f, 0.3f, 0.66f, 1f},
                Shader.TileMode.CLAMP));

        ringPaint.setColor(accent);
        ripplePaint.setColor(accent);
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
        boolean excited = phase == PHASE_THINKING || phase == PHASE_SPEAKING;

        /* halo ---------------------------------------------------------- */
        float breathe = 0.94f + 0.06f * (float) Math.sin(t * (excited ? 2.2 : 1.05));
        haloPaint.setAlpha(200);
        canvas.save();
        canvas.scale(breathe, breathe, cx, cy);
        canvas.drawCircle(cx, cy, radius * 1.55f, haloPaint);
        canvas.restore();

        /* ripples ------------------------------------------------------- */
        if (phase == PHASE_LISTENING || phase == PHASE_SPEAKING) {
            ripplePaint.setStyle(Paint.Style.STROKE);
            ripplePaint.setStrokeWidth(dp(1.4f));
            float speed = phase == PHASE_SPEAKING ? 0.62f : 0.42f;
            for (int i = 0; i < 2; i++) {
                float progress = ((t * speed) + i * 0.5f) % 1f;
                float rr = radius * (0.62f + progress * 1.05f);
                ripplePaint.setAlpha((int) (140 * (1f - progress)));
                canvas.drawCircle(cx, cy, rr, ripplePaint);
            }
        }

        /* outer ring (two opposing arcs) -------------------------------- */
        float outer = radius * 1.0f;
        arcRect.set(cx - outer, cy - outer, cx + outer, cy + outer);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(2f));
        ringPaint.setShader(null);
        ringPaint.setAlpha(235);
        float spin = (t * (excited ? 130f : 32f)) % 360f;
        canvas.save();
        canvas.rotate(spin, cx, cy);
        canvas.drawArc(arcRect, 0f, 118f, false, ringPaint);
        canvas.drawArc(arcRect, 180f, 118f, false, ringPaint);
        canvas.restore();

        /* dashed counter-rotating ring ---------------------------------- */
        float middle = radius * 0.84f;
        arcRect.set(cx - middle, cy - middle, cx + middle, cy + middle);
        ringPaint.setStrokeWidth(dp(1.2f));
        ringPaint.setAlpha(120);
        ringPaint.setPathEffect(new DashPathEffect(new float[]{dp(7f), dp(11f)}, 0f));
        canvas.save();
        canvas.rotate(-(t * (excited ? 95f : 22f)) % 360f, cx, cy);
        canvas.drawArc(arcRect, 0f, 360f, false, ringPaint);
        canvas.restore();
        ringPaint.setPathEffect(null);

        /* inner crisp ring ---------------------------------------------- */
        float inner = radius * 0.6f;
        arcRect.set(cx - inner, cy - inner, cx + inner, cy + inner);
        ringPaint.setStrokeWidth(dp(1.6f));
        ringPaint.setAlpha(190);
        canvas.save();
        canvas.rotate((t * (excited ? 210f : 54f)) % 360f, cx, cy);
        canvas.drawArc(arcRect, 40f, 220f, false, ringPaint);
        canvas.restore();

        /* core ---------------------------------------------------------- */
        float pulseSpeed = phase == PHASE_LISTENING ? 2.6f : (excited ? 3.4f : 1.15f);
        float pulse = 0.93f + 0.07f * (float) Math.sin(t * pulseSpeed);
        dotPaint.setColor(Color.argb(230, 255, 255, 255));
        canvas.save();
        canvas.scale(pulse, pulse, cx, cy);
        canvas.drawCircle(cx, cy, radius * 0.40f, corePaint);
        canvas.drawCircle(cx, cy, radius * 0.135f, dotPaint);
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
