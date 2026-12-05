package net.sourceforge.opencamera.ui;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

/**
 * iOS 26 style "Liquid Glass" (level 2: drawn glass, no live blur).
 *
 * The glass is a translucent tinted body with a soft top sheen, a rim light that is brighter at the
 * top and bottom edges (light refracting through the edge), and a faint inner glow at the bottom.
 * Pressing grows the button slightly and the sheen slides; releasing springs back with a small
 * overshoot.
 */
public final class LiquidGlass {

    private LiquidGlass() {
    }

    /** Applies a circular glass background plus the press "bounce" to a button. */
    public static void applyCircle(View v) {
        apply(v, -1f);
    }

    /** Applies a rounded-rect glass background (cornerRadiusPx; negative = fully round). */
    public static void apply(View v, float cornerRadiusPx) {
        if (!(v.getBackground() instanceof GlassDrawable)) {
            GlassDrawable d = new GlassDrawable(v.getResources().getDisplayMetrics().density, cornerRadiusPx);
            v.setBackground(d);
        }
        attachBounce(v);
    }

    /** Clips the view's content (e.g. a gallery thumbnail) to the glass shape. */
    public static void clipToShape(View v, final float cornerRadiusPx) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = cornerRadiusPx < 0 ? Math.min(view.getWidth(), view.getHeight()) / 2f : cornerRadiusPx;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        v.setClipToOutline(true);
    }

    /** Press = grow 7% quickly; release = spring back with a small overshoot. */
    public static void attachBounce(View v) {
        StateListAnimator sla = new StateListAnimator();
        AnimatorSet down = new AnimatorSet();
        down.playTogether(ObjectAnimator.ofFloat(v, View.SCALE_X, 1.07f), ObjectAnimator.ofFloat(v, View.SCALE_Y, 1.07f));
        down.setDuration(140);
        down.setInterpolator(new DecelerateInterpolator(2f));
        AnimatorSet up = new AnimatorSet();
        up.playTogether(ObjectAnimator.ofFloat(v, View.SCALE_X, 1f), ObjectAnimator.ofFloat(v, View.SCALE_Y, 1f));
        up.setDuration(420);
        up.setInterpolator(new OvershootInterpolator(3.2f));
        sla.addState(new int[]{android.R.attr.state_pressed, android.R.attr.state_enabled}, down);
        sla.addState(new int[]{}, up);
        v.setStateListAnimator(sla);
    }

    /** Draws the glass into any canvas rect (used by custom views such as the zoom pill). */
    public static final class Painter {
        private final float density;
        private final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF last = new RectF();
        private float lastRadius = Float.NaN;
        private float lastGlint = Float.NaN;

        /** 0..1 body brightness boost (pressed / selected). */
        public float highlight = 0f;
        /** -1..1 horizontal position of the top sheen. */
        public float glint = -0.35f;

        public Painter(float density) {
            this.density = density;
            rim.setStyle(Paint.Style.STROKE);
        }

        private float dp(float v) {
            return v * density;
        }

        public void draw(Canvas canvas, RectF r, float radius, float alpha) {
            if (r.width() <= 0 || r.height() <= 0 || alpha <= 0f)
                return;
            if (!r.equals(last) || radius != lastRadius || glint != lastGlint)
                rebuild(r, radius);
            int a = Math.round(255 * Math.max(0f, Math.min(1f, alpha)));

            // tinted translucent body: dark base so white icons stay readable over bright scenes
            int bodyAlpha = (int) ((92 + 40 * highlight) * a / 255f);
            body.setColor(Color.argb(bodyAlpha, 26, 26, 30));
            canvas.drawRoundRect(r, radius, radius, body);
            int milk = (int) ((22 + 34 * highlight) * a / 255f);
            body.setColor(Color.argb(milk, 255, 255, 255));
            canvas.drawRoundRect(r, radius, radius, body);

            canvas.save();
            canvas.clipPath(clip);
            sheen.setAlpha(a);
            canvas.drawRect(r, sheen);
            glow.setAlpha(a);
            canvas.drawRect(r, glow);
            canvas.restore();

            rim.setAlpha(a);
            float inset = rim.getStrokeWidth() / 2f;
            RectF rr = new RectF(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset);
            canvas.drawRoundRect(rr, Math.max(0, radius - inset), Math.max(0, radius - inset), rim);
        }

        private void rebuild(RectF r, float radius) {
            last.set(r);
            lastRadius = radius;
            lastGlint = glint;
            clip.reset();
            clip.addRoundRect(r, radius, radius, Path.Direction.CW);

            // soft elliptical sheen near the top, offset horizontally by glint
            float sx = r.centerX() + glint * r.width() * 0.28f;
            float sr = Math.max(r.width(), r.height()) * 0.62f;
            sheen.setShader(new RadialGradient(sx, r.top - r.height() * 0.18f, sr,
                    new int[]{Color.argb(78, 255, 255, 255), Color.argb(22, 255, 255, 255), Color.argb(0, 255, 255, 255)},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));

            // faint refracted glow along the bottom edge
            glow.setShader(new LinearGradient(0, r.top + r.height() * 0.55f, 0, r.bottom,
                    Color.argb(0, 255, 255, 255), Color.argb(30, 255, 255, 255), Shader.TileMode.CLAMP));

            // rim: bright at top, dim at the sides, light again at the bottom
            rim.setStrokeWidth(Math.max(1f, dp(0.9f)));
            rim.setShader(new LinearGradient(0, r.top, 0, r.bottom,
                    new int[]{Color.argb(170, 255, 255, 255), Color.argb(38, 255, 255, 255), Color.argb(30, 255, 255, 255), Color.argb(105, 255, 255, 255)},
                    new float[]{0f, 0.35f, 0.65f, 1f}, Shader.TileMode.CLAMP));
        }
    }

    /** Background drawable for buttons. */
    public static final class GlassDrawable extends Drawable {
        private final Painter painter;
        private final float cornerRadius;
        private final RectF rect = new RectF();
        private boolean pressed;
        private ValueAnimator anim;
        private int alpha = 255;

        GlassDrawable(float density, float cornerRadius) {
            this.painter = new Painter(density);
            this.cornerRadius = cornerRadius;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            rect.set(b);
            float r = cornerRadius < 0 ? Math.min(rect.width(), rect.height()) / 2f : cornerRadius;
            painter.draw(canvas, rect, r, alpha / 255f);
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean p = false;
            for (int s : state)
                if (s == android.R.attr.state_pressed)
                    p = true;
            if (p == pressed)
                return false;
            pressed = p;
            if (anim != null)
                anim.cancel();
            final float h0 = painter.highlight, g0 = painter.glint;
            final float h1 = p ? 1f : 0f, g1 = p ? 0.35f : -0.35f;
            anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(p ? 140 : 380);
            anim.setInterpolator(new DecelerateInterpolator(1.8f));
            anim.addUpdateListener(va -> {
                float t = (float) va.getAnimatedValue();
                painter.highlight = h0 + (h1 - h0) * t;
                painter.glint = g0 + (g1 - g0) * t;
                invalidateSelf();
            });
            anim.start();
            return true;
        }

        @Override
        public void getOutline(Outline outline) {
            Rect b = getBounds();
            float r = cornerRadius < 0 ? Math.min(b.width(), b.height()) / 2f : cornerRadius;
            outline.setRoundRect(b, r);
            outline.setAlpha(0f);
        }

        @Override
        public void setAlpha(int a) {
            alpha = a;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
