package net.sourceforge.opencamera.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.util.Locale;

/**
 * Vivo/ZEISS-style camera zoom control, modelled after the stock Vivo camera:
 *  - collapsed: a translucent pill of preset zoom values separated by "···"; the active value sits
 *    in a dark circle with gold text (showing the exact current zoom, e.g. "4.2x");
 *  - expanded: a large circular dial whose top segment is visible. A logarithmic scale of tick marks
 *    and preset labels (value + 35mm equivalent, drawn tangentially) rotates so the current zoom is
 *    always under the fixed gold needle at the apex, with a large gold zoom label above it.
 * Swipe up or swipe sideways on the pill to open the dial; drag sideways to zoom continuously over the
 * whole range (the host switches physical lenses as needed). Swipe down or idle to collapse.
 */
public class VivoZoomDialView extends View {

    public interface Listener {
        void onPreset(float effRatio);
        void onDrag(float effRatio);
        /** The dial opened (true) or closed (false); used to hide the side icons under the dial. */
        void onExpandedChanged(boolean expanded);
    }

    // Dial presets (labels around the arc) and their 35mm-equivalent focal lengths ("" = none).
    private float[] ratios = new float[] {0.6f, 1.0f, 2.0f, 3.0f, 5.0f, 10.0f, 20.0f, 50.0f};
    private String[] focals = new String[] {"15", "23", "46", "73", "", "243", "", ""};
    // Pill presets (collapsed state).
    private float[] pillRatios = new float[] {0.6f, 1.0f, 2.0f, 3.0f, 10.0f};
    private float minRatio = 0.6f;
    private float maxRatio = 50.0f;
    private float currentRatio = 1.0f;

    private float morph = 0.0f; // 0 = pill, 1 = dial
    private boolean expanded = false;
    private ValueAnimator morphAnimator;
    private Listener listener;

    private static final int COLLAPSED_HEIGHT_DP = 58;
    private static final int EXPANDED_HEIGHT_DP = 184;
    private static final long IDLE_COLLAPSE_MS = 1800;
    // Degrees of dial rotation per decade of zoom (1x -> 10x).
    private static final float DEG_PER_DECADE = 84f;
    // Space above the dial apex for the big gold zoom label.
    private static final int APEX_Y_DP = 60;
    private static final int BAND_DP = 18;
    // Pill geometry.
    // Pill geometry (20% smaller than before; pill height matches the 34dp EV icon).
    private static final int PILL_ITEM_DP = 40;
    private static final int PILL_HEIGHT_DP = 34;
    private static final int PILL_PAD_DP = 5;
    private static final float PILL_TEXT_DP = 11.6f;

    private final Handler idleHandler = new Handler(Looper.getMainLooper());
    private long lastInteraction;
    private final Runnable idleCollapse = new Runnable() {
        @Override
        public void run() {
            if (pointerDown) {
                return;
            }
            long elapsed = SystemClock.uptimeMillis() - lastInteraction;
            if (elapsed < IDLE_COLLAPSE_MS) {
                idleHandler.postDelayed(this, IDLE_COLLAPSE_MS - elapsed);
                return;
            }
            setExpanded(false, true);
        }
    };

    // touch bookkeeping
    private float downX, downY;
    private boolean expandedOnDown;
    private boolean pointerDown;
    private boolean rotary;
    private float rotaryStartX;
    private float rotaryStartRatio;
    private boolean gestureConsumed;

    // paints
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private LiquidGlass.Painter pillGlass;
    private LiquidGlass.Painter bubbleGlass;
    private final RectF bubbleRect = new RectF();
    private final Paint facePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint goldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final int GOLD = Color.parseColor("#F2C94C");

    private final RectF tmpRect = new RectF();
    private float[] tickValues = new float[0];

    public VivoZoomDialView(Context context) {
        super(context);
        init();
    }

    public VivoZoomDialView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public VivoZoomDialView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        pillPaint.setColor(Color.argb(255, 40, 40, 42));
        float density = getResources().getDisplayMetrics().density;
        pillGlass = new LiquidGlass.Painter(density);
        bubbleGlass = new LiquidGlass.Painter(density);
        bubbleGlass.highlight = 1f; // the active zoom bubble is a brighter, raised glass drop
        bubbleGlass.glint = -0.2f;
        facePaint.setStyle(Paint.Style.FILL);
        facePaint.setColor(Color.rgb(28, 28, 30));
        bandPaint.setStyle(Paint.Style.STROKE);
        bandPaint.setColor(Color.rgb(120, 120, 124));
        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setColor(Color.WHITE);
        circlePaint.setColor(Color.rgb(30, 30, 32));
        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(medium);
        textPaint.setFontFeatureSettings("tnum");
        subTextPaint.setColor(Color.WHITE);
        subTextPaint.setTextAlign(Paint.Align.CENTER);
        subTextPaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        goldPaint.setTextAlign(Paint.Align.CENTER);
        goldPaint.setColor(GOLD);
        goldPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        goldPaint.setFontFeatureSettings("tnum");
        needlePaint.setColor(GOLD);
        needlePaint.setStyle(Paint.Style.STROKE);
        needlePaint.setStrokeCap(Paint.Cap.ROUND);
        tickPaint.setColor(Color.WHITE);
        tickPaint.setStrokeCap(Paint.Cap.ROUND);
        dotPaint.setColor(Color.WHITE);
        setWillNotDraw(false);
        rebuildTicks();
        // Collapse is done purely by translating the view downward; no per-frame relayout.
        morph = 0f;
        expanded = false;
        setTranslationY(dp(EXPANDED_HEIGHT_DP - COLLAPSED_HEIGHT_DP));
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** Sets the dial presets (labels on the arc) and their focal lengths ("" for no mm label). */
    public void setPresets(float[] r, String[] f) {
        if (r != null && f != null && r.length == f.length && r.length > 0) {
            this.ratios = r;
            this.focals = f;
            invalidate();
        }
    }

    /** Sets the presets shown in the collapsed pill. */
    public void setPillPresets(float[] r) {
        if (r != null && r.length > 0) {
            this.pillRatios = r;
            invalidate();
        }
    }

    public void setZoomBounds(float min, float max) {
        float newMax = Math.max(min + 0.01f, max);
        if (Math.abs(min - minRatio) > 0.001f || Math.abs(newMax - maxRatio) > 0.001f) {
            this.minRatio = min;
            this.maxRatio = newMax;
            rebuildTicks();
        }
        this.currentRatio = clampRatio(currentRatio);
        invalidate();
    }

    public void setCurrentRatio(float ratio) {
        if (rotary && pointerDown) {
            return; // the finger owns the dial while dragging
        }
        float r = clampRatio(ratio);
        if (Math.abs(r - currentRatio) > 0.0005f) {
            this.currentRatio = r;
            invalidate();
        }
    }

    // Rotation of the pill labels (degrees) so they stay upright when the phone is turned.
    private float labelRotation = 0f;
    private ValueAnimator labelAnimator;

    public void setLabelRotation(float target, boolean animate) {
        if (labelAnimator != null) {
            labelAnimator.cancel();
            labelAnimator = null;
        }
        float current = ((labelRotation % 360f) + 360f) % 360f;
        float delta = target - current;
        if (delta > 180f) delta -= 360f;
        else if (delta < -180f) delta += 360f;
        if (!animate || Math.abs(delta) < 0.5f) {
            labelRotation = target;
            invalidate();
            return;
        }
        final float start = current;
        final float d = delta;
        labelAnimator = ValueAnimator.ofFloat(0f, 1f);
        labelAnimator.setDuration(250);
        labelAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                labelRotation = start + d * (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        labelAnimator.start();
    }

    public boolean isExpanded() {
        return expanded;
    }

    private float clampRatio(float r) {
        return Math.max(minRatio, Math.min(maxRatio, r));
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** Builds tick values with roughly even angular spacing: finer steps at low zoom. */
    private void rebuildTicks() {
        java.util.ArrayList<Float> list = new java.util.ArrayList<>();
        // {range start, range end, step} in hundredths to avoid float drift
        int[][] ranges = {
                {10, 100, 2},      // 0.1 .. 1   step 0.02
                {100, 200, 5},     // 1 .. 2     step 0.05
                {200, 500, 10},    // 2 .. 5     step 0.1
                {500, 1000, 20},   // 5 .. 10    step 0.2
                {1000, 2000, 50},  // 10 .. 20   step 0.5
                {2000, 5000, 100}, // 20 .. 50   step 1
                {5000, 10000, 200},// 50 .. 100  step 2
                {10000, 20001, 500}// 100 .. 200 step 5
        };
        int minH = Math.round(minRatio * 100f);
        int maxH = Math.round(maxRatio * 100f);
        for (int[] rg : ranges) {
            for (int v = rg[0]; v < rg[1]; v += rg[2]) {
                if (v >= minH && v <= maxH) {
                    list.add(v / 100f);
                }
            }
        }
        if (list.isEmpty() || Math.abs(list.get(list.size() - 1) - maxRatio) > 0.001f) {
            list.add(maxRatio);
        }
        tickValues = new float[list.size()];
        for (int i = 0; i < tickValues.length; i++) {
            tickValues[i] = list.get(i);
        }
    }

    public void setExpanded(boolean expand, boolean animate) {
        idleHandler.removeCallbacks(idleCollapse);
        if (expand == expanded) {
            return;
        }
        expanded = expand;
        if (listener != null) {
            listener.onExpandedChanged(expand);
        }
        final float target = expand ? 1f : 0f;
        final float startMorph = morph;
        final float startTrans = getTranslationY();
        final float endTrans = expand ? 0f : dp(EXPANDED_HEIGHT_DP - COLLAPSED_HEIGHT_DP);
        if (morphAnimator != null) {
            morphAnimator.cancel();
            morphAnimator = null;
        }
        if (!animate) {
            morph = target;
            setTranslationY(endTrans);
            invalidate();
            if (expand && !pointerDown) {
                postIdleCollapse();
            }
            return;
        }
        morphAnimator = ValueAnimator.ofFloat(0f, 1f);
        morphAnimator.setDuration(260);
        morphAnimator.setInterpolator(new DecelerateInterpolator(1.6f));
        morphAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float f = (Float) animation.getAnimatedValue();
                morph = startMorph + (target - startMorph) * f;
                setTranslationY(startTrans + (endTrans - startTrans) * f);
                invalidate();
            }
        });
        morphAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (morphAnimator == animation) {
                    morphAnimator = null;
                }
            }
        });
        morphAnimator.start();
        if (expand && !pointerDown) {
            postIdleCollapse();
        }
    }

    private void postIdleCollapse() {
        // No auto-hide: the dial stays open until the user taps outside it (collapseIfTouchOutside)
        // or swipes down on it.
    }

    /**
     * Called by the activity for every ACTION_DOWN: closes the open dial when the touch lands outside
     * it. Returns true if the dial was closed (the caller should then swallow that gesture).
     */
    public boolean collapseIfTouchOutside(float rawX, float rawY) {
        if (!expanded || getVisibility() != View.VISIBLE) {
            return false;
        }
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        float w = getWidth();
        float h = getHeight();
        float lx = rawX - loc[0];
        float ly = rawY - loc[1];
        if (lx >= 0 && lx <= w && ly >= 0 && ly <= h) {
            // Only the drawn dial (and the gold zoom label above its apex) counts as inside.
            float R = dialRadius(w, h);
            float cx = w / 2f;
            float cy = dialApexY() + R;
            boolean onDial = (lx - cx) * (lx - cx) + (ly - cy) * (ly - cy) <= R * R;
            boolean onLabel = Math.abs(lx - cx) < dp(60);
            if (onDial || onLabel) {
                return false;
            }
        }
        setExpanded(false, true);
        return true;
    }

    private static String ratioLabel(float r) {
        if (r >= 9.95f) {
            float rounded1 = Math.round(r * 10f) / 10f;
            if (Math.abs(rounded1 - Math.round(rounded1)) < 0.05f) {
                return String.valueOf(Math.round(rounded1));
            }
            return String.format(Locale.US, "%.1f", rounded1);
        }
        if (Math.abs(r - Math.round(r)) < 0.05f) {
            return String.valueOf(Math.round(r));
        }
        return String.format(Locale.US, "%.1f", r);
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        if (morph < 0.999f) {
            drawPill(canvas, w, 1f - morph);
        }
        if (morph > 0.001f) {
            drawDial(canvas, w, h, morph);
        }
    }

    /** Pill presets that fall inside the current zoom bounds. */
    private float[] visiblePillRatios() {
        int n = 0;
        for (float r : pillRatios) {
            if (r >= minRatio - 0.02f && r <= maxRatio + 0.02f) n++;
        }
        float[] out = new float[n];
        int i = 0;
        for (float r : pillRatios) {
            if (r >= minRatio - 0.02f && r <= maxRatio + 0.02f) out[i++] = r;
        }
        return out;
    }

    /** Index of the pill slot that represents the current zoom (largest preset <= current). */
    private int pillActiveIndex(float[] pr) {
        int idx = 0;
        for (int i = 0; i < pr.length; i++) {
            if (currentRatio >= pr[i] * 0.985f) {
                idx = i;
            }
        }
        return idx;
    }

    private void pillGeometry(float w, int n, RectF out) {
        float pillW = n * dp(PILL_ITEM_DP) + 2 * dp(PILL_PAD_DP);
        pillW = Math.min(pillW, w - dp(16));
        float pillH = dp(PILL_HEIGHT_DP);
        float left = (w - pillW) / 2f;
        float top = (dp(COLLAPSED_HEIGHT_DP) - pillH) / 2f;
        out.set(left, top, left + pillW, top + pillH);
    }

    private void drawPill(Canvas canvas, float w, float a) {
        float[] pr = visiblePillRatios();
        int n = pr.length;
        if (n == 0) return;
        pillGeometry(w, n, tmpRect);
        float pillH = tmpRect.height();
        pillGlass.draw(canvas, tmpRect, pillH / 2f, a);

        float inner = tmpRect.width() - 2 * dp(PILL_PAD_DP);
        float slot = inner / n;
        float left0 = tmpRect.left + dp(PILL_PAD_DP);
        float cy = tmpRect.centerY();
        int active = pillActiveIndex(pr);

        textPaint.setTextSize(dp(PILL_TEXT_DP));
        goldPaint.setTextSize(dp(PILL_TEXT_DP));
        float textOffset = -(textPaint.ascent() + textPaint.descent()) / 2f;
        for (int i = 0; i < n; i++) {
            float cx = left0 + slot * (i + 0.5f);
            canvas.save();
            canvas.rotate(labelRotation, cx, cy);
            if (i == active) {
                float br = pillH / 2f - dp(2.5f);
                bubbleRect.set(cx - br, cy - br, cx + br, cy + br);
                bubbleGlass.draw(canvas, bubbleRect, br, a);
                goldPaint.setAlpha((int) (255 * a));
                String label = ratioLabel(currentRatio) + "x";
                float tw = goldPaint.measureText(label);
                float maxW = dp(27);
                if (tw > maxW) {
                    goldPaint.setTextSize(dp(PILL_TEXT_DP) * maxW / tw);
                }
                canvas.drawText(label, cx, cy + textOffset, goldPaint);
                goldPaint.setTextSize(dp(PILL_TEXT_DP));
            } else {
                textPaint.setAlpha((int) (255 * a));
                canvas.drawText(ratioLabel(pr[i]), cx, cy + textOffset, textPaint);
            }
            canvas.restore();
            if (i < n - 1) {
                // "···" separator between slots
                float sx = left0 + slot * (i + 1);
                dotPaint.setAlpha((int) (255 * a * 0.55f));
                float gap = dp(3.6f);
                for (int d = -1; d <= 1; d++) {
                    canvas.drawCircle(sx + d * gap, cy, dp(0.9f), dotPaint);
                }
            }
        }
    }

    /** Dial geometry: centre (cx, cy) and radius R of the big circle, apex Y. */
    private float dialApexY() {
        return dp(APEX_Y_DP);
    }

    private float dialRadius(float w, float h) {
        float halfW = w / 2f + dp(6); // the circle leaves through the bottom corners
        float arcH = Math.max(dp(40), h - dialApexY());
        return (halfW * halfW + arcH * arcH) / (2f * arcH);
    }

    private float angleFor(float value) {
        return (float) ((Math.log10(Math.max(0.01, value)) - Math.log10(Math.max(0.01, currentRatio))) * DEG_PER_DECADE);
    }

    private void drawDial(Canvas canvas, float w, float h, float a) {
        float apexY = dialApexY();
        float R = dialRadius(w, h);
        float cx = w / 2f;
        float cy = apexY + R;
        float band = dp(BAND_DP);
        // Visible half-angle where the circle leaves the view at its bottom edge.
        double visHalf = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, (cy - h) / R))));

        // Dial face (dark, translucent) and lighter outer band that carries the ticks.
        facePaint.setAlpha((int) (255 * a * 0.50f));
        canvas.drawCircle(cx, cy, R - band, facePaint);
        bandPaint.setAlpha((int) (255 * a * 0.45f));
        bandPaint.setStrokeWidth(band);
        canvas.drawCircle(cx, cy, R - band / 2f, bandPaint);
        edgePaint.setAlpha((int) (255 * a * 0.18f));
        edgePaint.setStrokeWidth(dp(1));
        canvas.drawCircle(cx, cy, R - dp(0.5f), edgePaint);

        // Tick marks.
        for (float v : tickValues) {
            float ang = angleFor(v);
            if (Math.abs(ang) > visHalf + 3) continue;
            boolean major = isPreset(v);
            float outer = R - dp(4);
            float len = major ? dp(11) : dp(6);
            float fade = edgeFade(ang, visHalf);
            tickPaint.setStrokeWidth(major ? dp(1.8f) : dp(1f));
            tickPaint.setAlpha((int) (255 * a * fade * (major ? 0.95f : 0.45f)));
            double rad = Math.toRadians(ang);
            float sin = (float) Math.sin(rad);
            float cos = (float) Math.cos(rad);
            canvas.drawLine(cx + outer * sin, cy - outer * cos,
                    cx + (outer - len) * sin, cy - (outer - len) * cos, tickPaint);
        }

        // Preset labels drawn tangentially (rotated with the dial).
        textPaint.setTextSize(dp(16));
        subTextPaint.setTextSize(dp(11));
        float valueR = R - band - dp(18);
        float mmR = valueR - dp(15);
        for (int i = 0; i < ratios.length; i++) {
            if (ratios[i] < minRatio - 0.02f || ratios[i] > maxRatio + 0.02f) continue;
            float ang = angleFor(ratios[i]);
            if (Math.abs(ang) > visHalf + 6) continue;
            float fade = edgeFade(ang, visHalf);
            canvas.save();
            canvas.rotate(ang, cx, cy);
            textPaint.setAlpha((int) (255 * a * fade));
            canvas.drawText(ratioLabel(ratios[i]), cx, cy - valueR, textPaint);
            if (focals[i] != null && focals[i].length() > 0) {
                subTextPaint.setAlpha((int) (255 * a * fade * 0.6f));
                canvas.drawText(focals[i] + " mm", cx, cy - mmR, subTextPaint);
            }
            canvas.restore();
        }

        // Fixed gold needle at the apex.
        needlePaint.setAlpha((int) (255 * a));
        needlePaint.setStrokeWidth(dp(2.5f));
        canvas.drawLine(cx, apexY + dp(3), cx, apexY + dp(17), needlePaint);

        // Large gold current-zoom label above the apex.
        goldPaint.setAlpha((int) (255 * a));
        goldPaint.setTextSize(dp(30));
        canvas.drawText(ratioLabel(currentRatio) + "x", cx, apexY - dp(14), goldPaint);
    }

    private static float edgeFade(float ang, double visHalf) {
        double d = visHalf - Math.abs(ang);
        if (d >= 12) return 1f;
        if (d <= -4) return 0f;
        return (float) ((d + 4) / 16.0);
    }

    private boolean isPreset(float v) {
        for (float r : ratios) {
            if (Math.abs(r - v) < 0.011f * Math.max(1f, r)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ touch

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!isTouchOnControl(ev.getX(), ev.getY())) {
                    // Let touches outside the pill / dial fall through to the views underneath
                    // (e.g. the EV button that shares this row).
                    return false;
                }
                downX = ev.getX();
                downY = ev.getRawY();
                pointerDown = true;
                rotary = false;
                gestureConsumed = false;
                expandedOnDown = expanded;
                lastInteraction = SystemClock.uptimeMillis();
                idleHandler.removeCallbacks(idleCollapse);
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE: {
                lastInteraction = SystemClock.uptimeMillis();
                idleHandler.removeCallbacks(idleCollapse);
                float dx = ev.getX() - downX;
                float dy = ev.getRawY() - downY;
                if (rotary) {
                    updateRotary(ev.getX());
                    return true;
                }
                if (gestureConsumed) {
                    return true;
                }
                if (Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    if (!expanded && dy < -dp(16)) {
                        setExpanded(true, true);
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        gestureConsumed = true;
                    } else if (expanded && expandedOnDown && dy > dp(48)) {
                        setExpanded(false, true);
                        gestureConsumed = true;
                    }
                } else if (Math.abs(dx) > dp(8)) {
                    if (!expanded) {
                        // Sideways swipe on the pill opens the dial and starts zooming right away.
                        setExpanded(true, true);
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    rotary = true;
                    rotaryStartX = ev.getX();
                    rotaryStartRatio = currentRatio;
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                pointerDown = false;
                lastInteraction = SystemClock.uptimeMillis();
                float dx = ev.getX() - downX;
                float dy = ev.getRawY() - downY;
                boolean tap = ev.getActionMasked() == MotionEvent.ACTION_UP && !rotary && !gestureConsumed
                        && Math.abs(dx) < dp(8) && Math.abs(dy) < dp(8);
                if (tap) {
                    float preset = expanded ? presetForDialTouch(ev.getX(), ev.getY())
                            : presetForPillTouch(ev.getX(), ev.getY());
                    if (preset > 0f) {
                        currentRatio = clampRatio(preset);
                        invalidate();
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        if (listener != null) {
                            listener.onPreset(currentRatio);
                        }
                    }
                }
                rotary = false;
                gestureConsumed = false;
                if (expanded) {
                    postIdleCollapse();
                }
                return true;
            }
            default:
                return super.onTouchEvent(ev);
        }
    }

    /** True if (x, y) hits the visible control: the pill when collapsed, the dial when expanded. */
    /** True if the screen point lands on the visible zoom pill / dial. */
    public boolean isRawTouchOnControl(float rawX, float rawY) {
        if (getVisibility() != View.VISIBLE)
            return false;
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        return isTouchOnControl(rawX - loc[0], rawY - loc[1]);
    }

    private boolean isTouchOnControl(float x, float y) {
        if (expanded || morph > 0.5f) {
            float w = getWidth();
            float h = getHeight();
            float R = dialRadius(w, h);
            float cx = w / 2f;
            float cy = dialApexY() + R;
            boolean onDial = (x - cx) * (x - cx) + (y - cy) * (y - cy) <= R * R;
            boolean onLabel = Math.abs(x - cx) < dp(60) && y >= 0;
            return onDial || onLabel;
        }
        float[] pr = visiblePillRatios();
        if (pr.length == 0) return false;
        pillGeometry(getWidth(), pr.length, tmpRect);
        return x >= tmpRect.left - dp(8) && x <= tmpRect.right + dp(8)
                && y >= tmpRect.top - dp(14) && y <= tmpRect.bottom + dp(10);
    }

    private void updateRotary(float x) {
        float R = dialRadius(getWidth(), getHeight());
        // Horizontal finger travel along the rim -> dial rotation. Swipe left = zoom in.
        double deltaDeg = Math.toDegrees((x - rotaryStartX) / Math.max(1f, R));
        float ratio = (float) (rotaryStartRatio * Math.pow(10.0, -deltaDeg / DEG_PER_DECADE));
        ratio = clampRatio(ratio);
        // Gentle magnetic snap onto presets (e.g. exact 1x / 3x lens switch points).
        for (float r : ratios) {
            if (Math.abs(Math.log10(ratio / r)) < 0.012) {
                ratio = r;
                break;
            }
        }
        if (Math.abs(ratio - currentRatio) < 0.0005f) {
            return;
        }
        float old = currentRatio;
        currentRatio = ratio;
        for (float r : ratios) {
            if ((old < r && ratio >= r) || (old > r && ratio <= r)) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                break;
            }
        }
        invalidate();
        if (listener != null) {
            listener.onDrag(ratio);
        }
    }

    private float presetForPillTouch(float x, float y) {
        float[] pr = visiblePillRatios();
        if (pr.length == 0) return -1f;
        pillGeometry(getWidth(), pr.length, tmpRect);
        if (y < tmpRect.top - dp(14) || y > tmpRect.bottom + dp(12)) return -1f;
        if (x < tmpRect.left - dp(8) || x > tmpRect.right + dp(8)) return -1f;
        float inner = tmpRect.width() - 2 * dp(PILL_PAD_DP);
        float slot = inner / pr.length;
        int idx = (int) Math.floor((x - tmpRect.left - dp(PILL_PAD_DP)) / slot);
        idx = Math.max(0, Math.min(pr.length - 1, idx));
        return pr[idx];
    }

    private float presetForDialTouch(float x, float y) {
        float w = getWidth();
        float h = getHeight();
        float R = dialRadius(w, h);
        float cx = w / 2f;
        float cy = dialApexY() + R;
        float labelR = R - dp(BAND_DP) - dp(24);
        float best = -1f;
        float bestDist = Float.MAX_VALUE;
        for (float r : ratios) {
            if (r < minRatio - 0.02f || r > maxRatio + 0.02f) continue;
            double rad = Math.toRadians(angleFor(r));
            float lx = (float) (cx + labelR * Math.sin(rad));
            float ly = (float) (cy - labelR * Math.cos(rad));
            float d = (lx - x) * (lx - x) + (ly - y) * (ly - y);
            if (d < bestDist) {
                bestDist = d;
                best = r;
            }
        }
        return (bestDist < dp(36) * dp(36)) ? best : -1f;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        idleHandler.removeCallbacks(idleCollapse);
    }
}
