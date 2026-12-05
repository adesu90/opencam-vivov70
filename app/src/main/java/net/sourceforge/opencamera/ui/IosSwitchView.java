package net.sourceforge.opencamera.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** Small iOS-style toggle switch (51x31dp, green when on, white knob). */
public class IosSwitchView extends View {

    public interface OnToggleListener {
        void onToggle(boolean checked);
    }

    private static final int ON_COLOR = Color.rgb(52, 199, 89);   // iOS systemGreen
    private static final int OFF_COLOR = Color.rgb(57, 57, 61);   // iOS dark-mode track

    private boolean checked;
    private float pos; // 0 = off, 1 = on
    private ValueAnimator animator;
    private OnToggleListener listener;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public IosSwitchView(Context context) {
        super(context);
        knobPaint.setColor(Color.WHITE);
        shadowPaint.setColor(Color.argb(60, 0, 0, 0));
        setClickable(true);
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                setChecked(!checked, true);
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                if (listener != null) {
                    listener.onToggle(checked);
                }
            }
        });
    }

    public void setOnToggleListener(OnToggleListener l) {
        this.listener = l;
    }

    public boolean isChecked() {
        return checked;
    }

    public void setChecked(boolean value, boolean animate) {
        checked = value;
        if (animator != null) {
            animator.cancel();
        }
        float target = value ? 1f : 0f;
        if (!animate) {
            pos = target;
            invalidate();
            return;
        }
        animator = ValueAnimator.ofFloat(pos, target);
        animator.setDuration(200);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                pos = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(dp(51), dp(31));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        rect.set(0, 0, w, h);
        trackPaint.setColor(blend(OFF_COLOR, ON_COLOR, pos));
        canvas.drawRoundRect(rect, h / 2f, h / 2f, trackPaint);
        float inset = dp(2);
        float r = h / 2f - inset;
        float cx = inset + r + (w - 2 * inset - 2 * r) * pos;
        canvas.drawCircle(cx, h / 2f + dp(1), r, shadowPaint);
        canvas.drawCircle(cx, h / 2f, r, knobPaint);
    }

    private static int blend(int a, int b, float t) {
        int r = (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t);
        int g = (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t);
        int bl = (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
        return Color.rgb(r, g, bl);
    }
}
