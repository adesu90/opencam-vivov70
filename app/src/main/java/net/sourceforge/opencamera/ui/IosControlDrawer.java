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
    private final String[] styleLabels = {"Vivid", "Sony", "Chrome", "Warm", "Mono", "ZEISS"};
    private final String[] styleValues = {"vivid", "sony_standard", "classic_chrome", "rich_warm", "monochrome", "zeiss"};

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
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        scroll.setClipChildren(false);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);
        iconRow = new LinearLayout(getContext());
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER);
        iconRow.setClipChildren(false);
        iconRow.setPadding(dp(6), 0, dp(6), 0);
        scroll.addView(iconRow, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)));
        addView(scroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER));

        Preview pv = main_activity.getPreview();
        builtForVideo = pv != null && pv.isVideo();
        if (main_activity.getMainUI().iosFlashChoices()[1].length > 1) {
            String fv = pv != null ? pv.getCurrentFlashValue() : null;
            addIcon(iconRow, iconImage(main_activity.getMainUI().flashIconRes(fv), dp(9)), MainUI.iosFlashLit(fv), v -> showFlash());
        }
        addIcon(iconRow, iconImage(R.drawable.ic_timer_white_48dp, dp(9)), timerActive(), v -> showTimer());
        addIcon(iconRow, iconImage(R.drawable.ev_icon, dp(9)), exposureActive(), v -> showExposure());
        if (builtForVideo) {
            if (pv.supportsVideoStabilization())
                addIcon(iconRow, iconImage(R.drawable.ic_ios_stabilization, dp(9)), stabilizationOn(), v -> showStabilization());
            addIcon(iconRow, iconImage(audioOn() ? R.drawable.ic_mic_white_48dp : R.drawable.ic_mic_off_white_48dp, dp(10)),
                    !audioOn(), v -> showAudio());
            addIcon(iconRow, iconText("LOG"), logOn(), v -> showLog());
            addIcon(iconRow, iconText(formatLabel()), !"preference_video_output_format_default".equals(videoFormat()), v -> showFormat());
            addIcon(iconRow, iconImage(R.drawable.ic_ios_grid, dp(11)), gridOn(), v -> showGrid());
        } else {
            addIcon(iconRow, iconImage(R.drawable.ic_ios_styles, dp(10)), false, v -> showStyles());
            boolean isPortraitMode = prefs.getBoolean(PreferenceKeys.PortraitBokeh3DPreferenceKey, false);
            if (!isPortraitMode) {
                addIcon(iconRow, iconImage(R.drawable.ic_hdr_on_white_48dp, dp(8)), hdrOn(), v -> showToggle(
                        R.drawable.ic_hdr_on_white_48dp, PreferenceKeys.UltraDetailHdrPreferenceKey, "HDR"));
            }
            addIcon(iconRow, iconImage(R.drawable.ic_ios_grid, dp(11)), gridOn(), v -> showGrid());
            addIcon(iconRow, iconText("RAW"), dngOn(), v -> showToggle(0, PreferenceKeys.UltraDetailSaveDngPreferenceKey, "RAW"));
        }
        if (pv != null && pv.supportsISORange()) {
            addIcon(iconRow, iconText(manualIso() ? isoLabel(currentIso()) : "ISO"), manualIso(), v -> showIso());
            if (pv.supportsExposureTime())
                addIcon(iconRow, iconText(manualIso() ? shutterLabel(currentShutter()) : "S"), manualIso(), v -> showShutter());
        }
        if (supportsManualFocus())
            addIcon(iconRow, iconText(manualFocus() ? "MF" : "AF"), manualFocus(), v -> showFocus());
        if (animate)
            fadeIn(iconRow);
    }

    private void showDetail(View leading, View content) {
        removeAllViews();
        iconRow = null;
        detailRow = new LinearLayout(getContext());
        detailRow.setOrientation(LinearLayout.HORIZONTAL);
        detailRow.setGravity(Gravity.CENTER_VERTICAL);
        // clip children: the scrolling options must stop at the leading button (in hardware rendering
        // a child's own bounds clip comes from its parent's clipChildren)
        detailRow.setClipChildren(true);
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
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, text.length() > 4 ? 9f : 10.5f);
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
        if ("iphone".equals(cur)) cur = "vivid";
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

    private void showFlash() {
        Preview pv = main_activity.getPreview();
        String fv = pv != null ? pv.getCurrentFlashValue() : null;
        String[][] c = main_activity.getMainUI().iosFlashChoices();
        showDetail(iconImage(main_activity.getMainUI().flashIconRes(fv), dp(9)), chips(c[0], c[1], fv == null ? "" : fv,
                value -> main_activity.getMainUI().setIosFlash(value)));
    }

    // ------------------------------------------------------------------ video

    private boolean builtForVideo;

    /** True if the drawer's buttons were built for the other capture mode (photo vs video). */
    public boolean builtFor(boolean video) {
        return builtForVideo == video;
    }

    private boolean stabilizationOn() {
        return prefs.getBoolean(PreferenceKeys.VideoStabilizationPreferenceKey, false);
    }

    private boolean audioOn() {
        return prefs.getBoolean(PreferenceKeys.RecordAudioPreferenceKey, true);
    }

    private boolean logOn() {
        return "log".equals(prefs.getString(PreferenceKeys.VideoDynamicRangePreferenceKey, "off"));
    }

    private String videoFormat() {
        return prefs.getString(PreferenceKeys.VideoFormatPreferenceKey, "preference_video_output_format_default");
    }

    private String formatLabel() {
        switch (videoFormat()) {
            case "preference_video_output_format_mpeg4_hevc":
                return "HEVC";
            case "preference_video_output_format_mpeg4_h264":
                return "H.264";
            default:
                return "FMT";
        }
    }

    /** Settings that need the camera reconfigured (stabilization, dynamic range). */
    private void reconfigure() {
        main_activity.updateForSettings(true, "", false, false);
    }

    private void showStabilization() {
        showDetail(iconImage(R.drawable.ic_ios_stabilization, dp(9)), chips(new String[]{"Off", "On"},
                new String[]{"off", "on"}, stabilizationOn() ? "on" : "off", value -> {
                    prefs.edit().putBoolean(PreferenceKeys.VideoStabilizationPreferenceKey, "on".equals(value)).apply();
                    reconfigure();
                }));
    }

    private void showAudio() {
        String cur = audioOn() ? prefs.getString(PreferenceKeys.RecordAudioSourcePreferenceKey, "audio_src_camcorder") : "off";
        showDetail(iconImage(R.drawable.ic_mic_white_48dp, dp(10)), chips(
                new String[]{"Off", "Camcorder", "External", "Default", "Raw"},
                new String[]{"off", "audio_src_camcorder", "audio_src_mic", "audio_src_default", "audio_src_unprocessed"}, cur, value -> {
                    SharedPreferences.Editor e = prefs.edit();
                    if ("off".equals(value)) {
                        e.putBoolean(PreferenceKeys.RecordAudioPreferenceKey, false);
                    } else {
                        e.putBoolean(PreferenceKeys.RecordAudioPreferenceKey, true);
                        e.putString(PreferenceKeys.RecordAudioSourcePreferenceKey, value);
                    }
                    e.apply();
                }));
    }

    private void showLog() {
        showDetail(iconText("LOG"), chips(new String[]{"SDR", "10-bit Log"}, new String[]{"off", "log"},
                logOn() ? "log" : "off", value -> {
                    prefs.edit().putString(PreferenceKeys.VideoDynamicRangePreferenceKey, value).apply();
                    reconfigure();
                }));
    }

    private void showFormat() {
        showDetail(iconText(formatLabel()), chips(new String[]{"Auto", "H.264", "HEVC"},
                new String[]{"preference_video_output_format_default", "preference_video_output_format_mpeg4_h264",
                        "preference_video_output_format_mpeg4_hevc"}, videoFormat(), value -> {
                    prefs.edit().putString(PreferenceKeys.VideoFormatPreferenceKey, value).apply();
                    reconfigure();
                }));
    }

    // ------------------------------------------------------------------ manual ISO / shutter / focus

    private static final int[] ISO_STEPS = {50, 100, 200, 400, 800, 1600, 3200, 6400};
    private static final long[] SHUTTER_STEPS = { // nanoseconds
            1000000000L / 4000, 1000000000L / 2000, 1000000000L / 1000, 1000000000L / 500, 1000000000L / 250,
            1000000000L / 125, 1000000000L / 60, 1000000000L / 30, 1000000000L / 15, 1000000000L / 8,
            1000000000L / 4, 1000000000L / 2, 1000000000L};

    private boolean manualIso() {
        return !net.sourceforge.opencamera.cameracontroller.CameraController.ISO_DEFAULT.equals(
                prefs.getString(PreferenceKeys.ISOPreferenceKey, net.sourceforge.opencamera.cameracontroller.CameraController.ISO_DEFAULT));
    }

    private int currentIso() {
        try {
            return Integer.parseInt(prefs.getString(PreferenceKeys.ISOPreferenceKey, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private long currentShutter() {
        return prefs.getLong(PreferenceKeys.ExposureTimePreferenceKey,
                net.sourceforge.opencamera.cameracontroller.CameraController.EXPOSURE_TIME_DEFAULT);
    }

    private static String isoLabel(int iso) {
        return iso > 0 ? String.valueOf(iso) : "ISO";
    }

    private static String shutterLabel(long ns) {
        if (ns <= 0)
            return "S";
        double sec = ns / 1e9;
        if (sec >= 0.95)
            return Math.round(sec) + "s";
        return "1/" + Math.round(1.0 / sec);
    }

    private boolean supportsManualFocus() {
        Preview p = main_activity.getPreview();
        java.util.List<String> f = p != null ? p.getSupportedFocusValues() : null;
        return f != null && f.contains("focus_mode_manual2");
    }

    private boolean manualFocus() {
        Preview p = main_activity.getPreview();
        return p != null && "focus_mode_manual2".equals(p.getCurrentFocusValue());
    }

    private void showIso() {
        Preview p = main_activity.getPreview();
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<String> values = new java.util.ArrayList<>();
        labels.add("Auto");
        values.add("auto");
        for (int iso : ISO_STEPS) {
            if (iso >= p.getMinimumISO() && iso <= p.getMaximumISO()) {
                labels.add(String.valueOf(iso));
                values.add(String.valueOf(iso));
            }
        }
        String cur = manualIso() ? nearest(values, String.valueOf(currentIso())) : "auto";
        showDetail(iconText("ISO"), chips(labels.toArray(new String[0]), values.toArray(new String[0]), cur, value -> {
            if ("auto".equals(value))
                main_activity.getMainUI().setAutoExposureMode();
            else
                main_activity.getMainUI().applyManualExposure(Integer.parseInt(value), -1);
        }));
    }

    private void showShutter() {
        Preview p = main_activity.getPreview();
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<String> values = new java.util.ArrayList<>();
        labels.add("Auto");
        values.add("auto");
        for (long ns : SHUTTER_STEPS) {
            if (ns >= p.getMinimumExposureTime() && ns <= p.getMaximumExposureTime()) {
                labels.add(shutterLabel(ns));
                values.add(String.valueOf(ns));
            }
        }
        String cur = manualIso() ? nearest(values, String.valueOf(currentShutter())) : "auto";
        showDetail(iconText("S"), chips(labels.toArray(new String[0]), values.toArray(new String[0]), cur, value -> {
            if ("auto".equals(value))
                main_activity.getMainUI().setAutoExposureMode();
            else
                main_activity.getMainUI().applyManualExposure(-1, Long.parseLong(value));
        }));
    }

    private void showFocus() {
        String cur = manualFocus() ? "mf" : "af";
        showDetail(iconText(manualFocus() ? "MF" : "AF"), chips(new String[]{"Auto", "Manual"}, new String[]{"af", "mf"}, cur, value ->
                main_activity.getMainUI().setManualFocusMode("mf".equals(value))));
    }

    /** The value in values (numeric strings, first may be "auto") closest to target. */
    private static String nearest(java.util.List<String> values, String target) {
        double t;
        try {
            t = Double.parseDouble(target);
        } catch (NumberFormatException e) {
            return values.get(0);
        }
        String best = values.get(0);
        double bestD = Double.MAX_VALUE;
        for (String v : values) {
            if ("auto".equals(v))
                continue;
            double d = Math.abs(Math.log(Double.parseDouble(v)) - Math.log(Math.max(1e-9, t)));
            if (d < bestD) {
                bestD = d;
                best = v;
            }
        }
        return best;
    }

    private interface ValueListener {
        void onValue(String value);
    }

    /** A centred row of text chips; the selected one sits in a bright glass bubble in yellow. */
    private View chips(final String[] labels, final String[] values, String current, final ValueListener l) {
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        scroll.setClipChildren(true); // chips must not slide under the leading button
        scroll.setFadingEdgeLength(dp(18));
        scroll.setHorizontalFadingEdgeEnabled(true);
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
        // bring the selected value into the middle of the row
        int sel = -1;
        for (int i = 0; i < values.length; i++)
            if (values[i].equals(current))
                sel = i;
        if (sel > 0) {
            final View target = views[sel];
            scroll.post(() -> scroll.scrollTo(Math.max(0,
                    target.getLeft() + target.getWidth() / 2 - scroll.getWidth() / 2), 0));
        }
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
