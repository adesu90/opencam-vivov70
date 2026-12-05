package net.sourceforge.opencamera.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.preference.PreferenceManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.PreferenceKeys;
import net.sourceforge.opencamera.R;
import net.sourceforge.opencamera.preview.Preview;

import java.util.Locale;

/**
 * iOS 26 style camera control drawer for Photo mode: a row of Liquid Glass buttons (Timer, Exposure,
 * Styles, HDR, Grid, RAW). Tapping one swaps the row for that control's options in place (chips, or an
 * exposure ruler); tapping the highlighted button again returns to the row.
 */
public class IosControlDrawer extends FrameLayout {

    private static final int YELLOW = Color.rgb(255, 214, 10); // iOS camera yellow
    private static final int WHITE = Color.WHITE;

    private final MainActivity main_activity;
    private final SharedPreferences prefs;
    private final float density;

    private LinearLayout iconRow;
    private LinearLayout detailRow;
    private boolean open;

    private final String[] timerLabels = {"Off", "3s", "5s", "10s"};
    private final String[] timerValues = {"0", "3", "5", "10"};
    private final String[] styleLabels = {"Sony", "Vivid", "Chrome", "Warm", "Mono", "ZEISS"};
    private final String[] styleValues = {"sony_standard", "a6000_vivid", "classic_chrome", "rich_warm", "monochrome", "zeiss"};

    public IosControlDrawer(MainActivity activity) {
        super(activity);
        this.main_activity = activity;
        this.prefs = PreferenceManager.getDefaultSharedPreferences(activity);
        this.density = activity.getResources().getDisplayMetrics().density;
        setClipChildren(false);
        setClipToPadding(false);
        setVisibility(GONE);
        setClickable(true); // touches inside the drawer don't fall through to the preview
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    public boolean isOpen() {
        return open;
    }

    public void toggle() {
        setOpen(!open);
    }

    public void setOpen(boolean value) {
        if (value == open)
            return;
        open = value;
        animate().cancel();
        if (value) {
            showIconRow(false);
            setVisibility(VISIBLE);
            setAlpha(0f);
            setTranslationY(dp(14));
            setScaleX(0.96f);
            setScaleY(0.96f);
            animate().alpha(1f).translationY(0).scaleX(1f).scaleY(1f).setDuration(260)
                    .setInterpolator(new DecelerateInterpolator(1.8f)).start();
        } else {
            animate().alpha(0f).translationY(dp(10)).scaleX(0.97f).scaleY(0.97f).setDuration(180)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> setVisibility(GONE)).start();
        }
        main_activity.getMainUI().onIosDrawerOpenChanged(value);
    }

    /** Closes immediately (no animation), e.g. when leaving Photo mode. */
    public void closeNow() {
        animate().cancel();
        open = false;
        setVisibility(GONE);
    }

    // ------------------------------------------------------------------ rows

    private void showIconRow(boolean animate) {
        removeAllViews();
        detailRow = null;
        iconRow = new LinearLayout(getContext());
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER);
        iconRow.setClipChildren(false);
        addView(iconRow, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER));

        addIcon(iconRow, iconImage(R.drawable.ic_timer_white_48dp, dp(9)), timerActive(), v -> showTimer());
        addIcon(iconRow, iconImage(R.drawable.ev_icon, dp(9)), exposureActive(), v -> showExposure());
        addIcon(iconRow, iconImage(R.drawable.ic_ios_styles, dp(10)), false, v -> showStyles());
        addIcon(iconRow, iconImage(R.drawable.ic_hdr_on_white_48dp, dp(8)), hdrOn(), v -> showToggle(
                R.drawable.ic_hdr_on_white_48dp, PreferenceKeys.UltraDetailHdrPreferenceKey, "HDR"));
        addIcon(iconRow, iconImage(R.drawable.ic_ios_grid, dp(11)), gridOn(), v -> showGrid());
        addIcon(iconRow, iconText("RAW"), dngOn(), v -> showToggle(0, PreferenceKeys.UltraDetailSaveDngPreferenceKey, "RAW"));
        if (animate)
            fadeIn(iconRow);
    }

    private void showDetail(View leading, View content) {
        removeAllViews();
        iconRow = null;
        detailRow = new LinearLayout(getContext());
        detailRow.setOrientation(LinearLayout.HORIZONTAL);
        detailRow.setGravity(Gravity.CENTER_VERTICAL);
        detailRow.setClipChildren(false);
        detailRow.setPadding(dp(6), 0, dp(6), 0);
        addView(detailRow, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER));

        FrameLayout lead = glassButton(leading, true);
        lead.setOnClickListener(v -> showIconRow(true));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(40), dp(40));
        llp.rightMargin = dp(8);
        detailRow.addView(lead, llp);
        detailRow.addView(content, new LinearLayout.LayoutParams(0, dp(44), 1f));
        fadeIn(detailRow);
    }

    private void fadeIn(View v) {
        v.setAlpha(0f);
        v.setTranslationX(dp(8));
        v.animate().alpha(1f).translationX(0).setDuration(200).setInterpolator(new DecelerateInterpolator(1.6f)).start();
    }

    private void addIcon(LinearLayout row, View content, boolean active, OnClickListener l) {
        FrameLayout b = glassButton(content, active);
        b.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            l.onClick(v);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(40));
        lp.leftMargin = dp(6);
        lp.rightMargin = dp(6);
        row.addView(b, lp);
    }

    private FrameLayout glassButton(View content, boolean active) {
        FrameLayout b = new FrameLayout(getContext());
        LiquidGlass.applyCircle(b);
        b.setClickable(true);
        tint(content, active ? YELLOW : WHITE);
        b.addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return b;
    }

    private static void tint(View content, int color) {
        if (content instanceof ImageView)
            ((ImageView) content).setColorFilter(color, PorterDuff.Mode.SRC_IN);
        else if (content instanceof TextView)
            ((TextView) content).setTextColor(color);
    }

    private ImageView iconImage(int res, int pad) {
        ImageView iv = new ImageView(getContext());
        iv.setImageResource(res);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setPadding(pad, pad, pad, pad);
        return iv;
    }

    private TextView iconText(String text) {
        TextView t = new TextView(getContext());
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLetterSpacing(0.04f);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    // ------------------------------------------------------------------ state

    private boolean timerActive() {
        return !"0".equals(prefs.getString(PreferenceKeys.TimerPreferenceKey, "0"));
    }

    private boolean exposureActive() {
        Preview p = main_activity.getPreview();
        return p != null && p.getCameraController() != null && p.getCurrentExposure() != 0;
    }

    private boolean hdrOn() {
        return prefs.getBoolean(PreferenceKeys.UltraDetailHdrPreferenceKey, false);
    }

    private boolean gridOn() {
        return "preference_grid_3x3".equals(prefs.getString(PreferenceKeys.ShowGridPreferenceKey, "preference_grid_none"));
    }

    private boolean dngOn() {
        return prefs.getBoolean(PreferenceKeys.UltraDetailSaveDngPreferenceKey, false);
    }

    // ------------------------------------------------------------------ controls

    private void showTimer() {
        String cur = prefs.getString(PreferenceKeys.TimerPreferenceKey, "0");
        showDetail(iconImage(R.drawable.ic_timer_white_48dp, dp(9)), chips(timerLabels, timerValues, cur, value -> {
            prefs.edit().putString(PreferenceKeys.TimerPreferenceKey, value).apply();
            main_activity.updateOneUiTimerButton();
        }));
    }

    private void showStyles() {
        String cur = prefs.getString(PreferenceKeys.UltraDetailColorProfilePreferenceKey, "zeiss");
        showDetail(iconImage(R.drawable.ic_ios_styles, dp(10)), chips(styleLabels, styleValues, cur, value -> {
            prefs.edit().putString(PreferenceKeys.UltraDetailColorProfilePreferenceKey, value).apply();
            main_activity.getMainUI().updateColorProfilePreview();
        }));
    }

    private void showToggle(int iconRes, final String key, String label) {
        View lead = iconRes != 0 ? iconImage(iconRes, dp(8)) : iconText(label);
        String cur = prefs.getBoolean(key, false) ? "on" : "off";
        showDetail(lead, chips(new String[]{"Off", "On"}, new String[]{"off", "on"}, cur, value -> {
            prefs.edit().putBoolean(key, "on".equals(value)).apply();
            main_activity.getMainUI().updateOneUiHdrButton();
        }));
    }

    private void showGrid() {
        String cur = gridOn() ? "on" : "off";
        showDetail(iconImage(R.drawable.ic_ios_grid, dp(11)), chips(new String[]{"Off", "On"}, new String[]{"off", "on"}, cur, value -> {
            prefs.edit().putString(PreferenceKeys.ShowGridPreferenceKey,
                    "on".equals(value) ? "preference_grid_3x3" : "preference_grid_none").apply();
            main_activity.getApplicationInterface().getDrawPreview().updateSettings();
        }));
    }

    private void showExposure() {
        Preview p = main_activity.getPreview();
        if (p == null || !p.supportsExposures()) {
            main_activity.getMainUI().showTopNotification("Exposure not supported", 1200);
            return;
        }
        EvRuler ruler = new EvRuler(getContext(), p);
        showDetail(iconImage(R.drawable.ev_icon, dp(9)), ruler);
    }

    private interface ValueListener {
        void onValue(String value);
    }

    /** A centred row of text chips; the selected one sits in a bright glass bubble in yellow. */
    private View chips(final String[] labels, final String[] values, String current, final ValueListener l) {
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        scroll.setClipChildren(false);
        final LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setClipChildren(false);
        scroll.addView(row, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        final TextView[] views = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView t = new TextView(getContext());
            t.setText(labels[i]);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(12), 0, dp(12), 0);
            t.setMinWidth(dp(48));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
            lp.leftMargin = dp(2);
            lp.rightMargin = dp(2);
            row.addView(t, lp);
            views[i] = t;
            t.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                styleChips(views, values, values[idx]);
                l.onValue(values[idx]);
            });
        }
        styleChips(views, values, current);
        return scroll;
    }

    private void styleChips(TextView[] views, String[] values, String selected) {
        for (int i = 0; i < views.length; i++) {
            boolean sel = values[i].equals(selected);
            views[i].setTextColor(sel ? YELLOW : Color.argb(230, 255, 255, 255));
            if (sel) {
                LiquidGlass.apply(views[i], -1f);
            } else {
                views[i].setBackground(null);
                LiquidGlass.attachBounce(views[i]);
            }
        }
    }

    // ------------------------------------------------------------------ exposure ruler

    /** Horizontal tick ruler (iOS style); drag to change exposure compensation, yellow centre needle. */
    private class EvRuler extends View {
        private final Preview preview;
        private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint needle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int min, max;
        private final float step;
        private float value;      // fractional while dragging
        private float downX, downValue;
        private int lastApplied;

        EvRuler(Context c, Preview p) {
            super(c);
            preview = p;
            min = p.getMinimumExposure();
            max = p.getMaximumExposure();
            step = p.getExposureStep() > 0 ? p.getExposureStep() : 1f / 3f;
            value = lastApplied = p.getCurrentExposure();
            tick.setColor(WHITE);
            tick.setStrokeCap(Paint.Cap.ROUND);
            needle.setColor(YELLOW);
            needle.setStrokeCap(Paint.Cap.ROUND);
            needle.setStrokeWidth(dp(2));
            label.setColor(YELLOW);
            label.setTextAlign(Paint.Align.CENTER);
            label.setTextSize(dp(11.5f));
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setFontFeatureSettings("tnum");
        }

        private float spacing() {
            return dp(9);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f;
            float baseY = h - dp(6);
            int perEv = Math.max(1, Math.round(1f / step));
            for (int i = min; i <= max; i++) {
                float x = cx + (i - value) * spacing();
                if (x < -dp(4) || x > w + dp(4))
                    continue;
                boolean major = i % perEv == 0;
                float fade = 1f - Math.min(1f, Math.abs(x - cx) / (w / 2f));
                tick.setAlpha((int) (255 * (0.25f + 0.75f * fade) * (major ? 1f : 0.6f)));
                tick.setStrokeWidth(major ? dp(1.6f) : dp(1f));
                float len = major ? dp(12) : dp(7);
                canvas.drawLine(x, baseY - len, x, baseY, tick);
            }
            canvas.drawLine(cx, baseY - dp(17), cx, baseY + dp(1), needle);
            canvas.drawText(format(Math.round(value)), cx, dp(12), label);
        }

        /** Like Preview.setExposure() but without its toast: the ruler already shows the value. */
        private void applyExposure(int v) {
            net.sourceforge.opencamera.cameracontroller.CameraController cc = preview.getCameraController();
            if (cc == null)
                return;
            v = Math.max(min, Math.min(max, v));
            if (cc.setExposureCompensation(v))
                main_activity.getApplicationInterface().setExposureCompensationPref(v);
        }

                private String format(int v) {
            float ev = v * step;
            if (Math.abs(ev) < 0.001f)
                return "0.0";
            return String.format(Locale.US, "%+.1f", ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    downX = e.getX();
                    downValue = value;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float v = downValue - (e.getX() - downX) / spacing();
                    value = Math.max(min, Math.min(max, v));
                    int iv = Math.round(value);
                    if (iv != lastApplied) {
                        lastApplied = iv;
                        applyExposure(iv);
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    value = Math.round(value);
                    if (Math.abs(e.getX() - downX) < dp(6) && e.getEventTime() - e.getDownTime() < 250) {
                        // a simple tap resets to 0
                        if (e.getActionMasked() == MotionEvent.ACTION_UP && Math.abs(e.getX() - getWidth() / 2f) < dp(24)) {
                            value = 0;
                            lastApplied = 0;
                            applyExposure(0);
                        }
                    }
                    invalidate();
                    return true;
            }
            return super.onTouchEvent(e);
        }
    }
}
