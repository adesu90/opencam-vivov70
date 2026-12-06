package net.sourceforge.opencamera;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.preference.PreferenceManager;
import android.text.Html;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import net.sourceforge.opencamera.ui.IosSwitchView;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

/**
 * Builds the camera's Settings screen in an iOS "inset grouped" style: large title, grey rounded
 * cards, green switches, chevron rows and pages that slide in from the right. Hosted inside
 * {@link MyPreferenceFragment} so opening / closing settings works exactly as before.
 */
class IosSettingsUI {
    private static final String TAG = "IosSettingsUI";

    // iOS dark-mode system colours
    private static final int BG = Color.BLACK;
    private static final int CARD = Color.rgb(28, 28, 30);          // secondarySystemGroupedBackground
    private static final int CARD_PRESSED = Color.rgb(44, 44, 46);
    private static final int SEPARATOR = Color.rgb(56, 56, 58);
    private static final int LABEL = Color.WHITE;
    private static final int SECONDARY = Color.rgb(142, 142, 147);  // systemGray
    private static final int TERTIARY = Color.rgb(90, 90, 94);
    private static final int BODY = Color.argb(235, 235, 235, 245);
    private static final int TINT = Color.rgb(10, 132, 255);        // systemBlue (dark)

    interface Host {
        void closeSettings();
        void showPrivacyPolicyOnline();
        void showLicencesOnline();
    }

    private final Activity activity;
    private final Host host;
    private final SharedPreferences prefs;
    private final float density;

    private FrameLayout root;
    private FrameLayout pageContainer;
    private final List<View> pageStack = new ArrayList<>();
    private final List<Runnable> refreshers = new ArrayList<>();

    IosSettingsUI(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
        this.prefs = PreferenceManager.getDefaultSharedPreferences(activity);
        this.density = activity.getResources().getDisplayMetrics().density;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    /** Creates the root view. Contains a hidden ListView so PreferenceFragment can still bind. */
    View createView() {
        root = new FrameLayout(activity);
        root.setBackgroundColor(BG);
        ListView hiddenList = new ListView(activity);
        hiddenList.setId(android.R.id.list);
        hiddenList.setVisibility(View.GONE);
        root.addView(hiddenList, new FrameLayout.LayoutParams(1, 1));

        pageContainer = new FrameLayout(activity);
        pageContainer.setBackgroundColor(BG);
        root.addView(pageContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View main = buildMainPage();
        pageContainer.addView(main);
        pageStack.add(main);
        return root;
    }

    boolean canGoBack() {
        return pageStack.size() > 1;
    }

    /** Pops the top sub-page with an iOS-style slide. Returns false if already on the main page. */
    boolean goBack() {
        if (pageStack.size() <= 1)
            return false;
        final View top = pageStack.remove(pageStack.size() - 1);
        View under = pageStack.get(pageStack.size() - 1);
        for (Runnable r : refreshers)
            r.run();
        under.setVisibility(View.VISIBLE);
        under.setTranslationX(-pageContainer.getWidth() * 0.3f);
        under.animate().translationX(0).setDuration(280).setInterpolator(new DecelerateInterpolator(1.6f)).start();
        top.animate().translationX(pageContainer.getWidth()).setDuration(280)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .withEndAction(() -> pageContainer.removeView(top)).start();
        return true;
    }

    private void pushPage(View page) {
        final View under = pageStack.get(pageStack.size() - 1);
        pageContainer.addView(page);
        pageStack.add(page);
        int w = pageContainer.getWidth() > 0 ? pageContainer.getWidth() : activity.getResources().getDisplayMetrics().widthPixels;
        page.setTranslationX(w);
        page.animate().translationX(0).setDuration(300).setInterpolator(new DecelerateInterpolator(1.6f)).start();
        under.animate().translationX(-w * 0.3f).setDuration(300).setInterpolator(new DecelerateInterpolator(1.6f))
                .withEndAction(() -> under.setVisibility(View.INVISIBLE)).start();
    }

    // ---------------------------------------------------------------- pages

    private View buildMainPage() {
        Page page = new Page(activity.getString(R.string.settings_ios_title), null, true);

        LinearLayout card = page.section(activity.getString(R.string.settings_ios_camera), null);
        addSwitchRow(card, R.string.settings_ios_shutter_sound, PreferenceKeys.ShutterSoundPreferenceKey, true, false);

        final String[] volValues = {"volume_take_photo", "volume_focus", "volume_zoom", "volume_exposure", "volume_nothing"};
        final String[] volLabels = {
                activity.getString(R.string.settings_ios_volume_take_photo),
                activity.getString(R.string.settings_ios_volume_focus),
                activity.getString(R.string.settings_ios_volume_zoom),
                activity.getString(R.string.settings_ios_volume_exposure),
                activity.getString(R.string.settings_ios_volume_device),
        };
        addChoiceRow(card, R.string.settings_ios_volume_buttons, PreferenceKeys.VolumeKeysPreferenceKey,
                "volume_take_photo", volValues, volLabels, activity.getString(R.string.settings_ios_volume_footer), true);

        addMirrorRow(card, true);
        addSwitchRow(card, R.string.settings_ios_face_detection, PreferenceKeys.FaceDetectionPreferenceKey, false, true);
        addSwitchRow(card, R.string.settings_ios_portrait_bokeh, PreferenceKeys.PortraitBokeh3DPreferenceKey, false, true);
        addSwitchRow(card, R.string.settings_ios_location, PreferenceKeys.LocationPreferenceKey, false, false);
        page.footer(activity.getString(R.string.settings_ios_location_footer));

        LinearLayout about = page.section(activity.getString(R.string.settings_ios_about), null);
        addNavRow(about, activity.getString(R.string.settings_ios_privacy_policy), null, true,
                () -> pushPage(buildPrivacyPage()));
        addNavRow(about, activity.getString(R.string.settings_ios_licences), null, false,
                () -> pushPage(buildLicencesPage()));

        page.centeredFooter(activity.getString(R.string.app_name) + "\n" + versionName());
        return page.view;
    }

    private View buildChoicePage(int titleRes, final String key, final String def, final String[] values,
                                 final String[] labels, String footer) {
        Page page = new Page(activity.getString(titleRes), activity.getString(R.string.settings_ios_title), false);
        LinearLayout card = page.section(null, null);
        final List<TextView> checks = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            final String value = values[i];
            LinearLayout row = newRow(card, i < values.length - 1);
            TextView title = rowTitle(labels[i]);
            row.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView check = new TextView(activity);
            check.setText("✓");
            check.setTextColor(TINT);
            check.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            check.setTag(value);
            row.addView(check);
            checks.add(check);
            row.setOnClickListener(v -> {
                prefs.edit().putString(key, value).apply();
                v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                updateChecks(checks, value);
            });
        }
        updateChecks(checks, prefs.getString(key, def));
        if (footer != null)
            page.footer(footer);
        return page.view;
    }

    private static void updateChecks(List<TextView> checks, String selected) {
        for (TextView c : checks)
            c.setVisibility(selected.equals(c.getTag()) ? View.VISIBLE : View.INVISIBLE);
    }

    private View buildPrivacyPage() {
        Page page = new Page(activity.getString(R.string.settings_ios_privacy_policy), activity.getString(R.string.settings_ios_title), false);
        LinearLayout card = page.section(null, null);
        TextView body = new TextView(activity);
        String html = activity.getString(R.string.preference_privacy_policy_text);
        Spanned span = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY);
        body.setText(span);
        body.setTextColor(BODY);
        body.setLinkTextColor(TINT);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        body.setLineSpacing(dp(3), 1f);
        body.setMovementMethod(LinkMovementMethod.getInstance());
        body.setPadding(dp(16), dp(14), dp(16), dp(16));
        card.addView(body);

        LinearLayout links = page.section(null, null);
        addLinkRow(links, activity.getString(R.string.settings_ios_privacy_online), false, host::showPrivacyPolicyOnline);
        return page.view;
    }

    private View buildLicencesPage() {
        Page page = new Page(activity.getString(R.string.settings_ios_licences_short), activity.getString(R.string.settings_ios_title), false);
        LinearLayout card = page.section(null, null);
        addNavRow(card, activity.getString(R.string.preference_licence_open_camera), "GPL v3", true,
                () -> pushPage(buildLicenceTextPage(R.string.preference_licence_open_camera,
                        R.string.preference_licence_open_camera_text, "gpl-3.0.txt")));
        addNavRow(card, activity.getString(R.string.preference_licence_androidx), "Apache 2.0", true,
                () -> pushPage(buildLicenceTextPage(R.string.preference_licence_androidx,
                        R.string.preference_licence_androidx_text, "androidx_LICENSE-2.0.txt")));
        addNavRow(card, activity.getString(R.string.settings_ios_material_icons), "Apache 2.0", false,
                () -> pushPage(buildLicenceTextPage(R.string.settings_ios_material_icons,
                        R.string.preference_licence_google_icons_text, "google_material_design_icons_LICENSE-2.0.txt")));

        LinearLayout links = page.section(null, null);
        addLinkRow(links, activity.getString(R.string.settings_ios_licences_online), false, host::showLicencesOnline);
        return page.view;
    }

    private View buildLicenceTextPage(int titleRes, int summaryRes, String asset) {
        Page page = new Page(activity.getString(titleRes), activity.getString(R.string.settings_ios_licences_short), false);
        String summary = activity.getString(summaryRes)
                .replace(" Tap here for full licence text and terms of service.", "")
                .replace(" Tap here for full licence text.", "");
        page.description(summary);
        LinearLayout card = page.section(null, null);
        TextView body = new TextView(activity);
        body.setText(reflow(readAsset(asset)));
        body.setTextColor(BODY);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        body.setLineSpacing(dp(2), 1f);
        body.setTextIsSelectable(true);
        body.setPadding(dp(16), dp(14), dp(16), dp(16));
        card.addView(body);
        return page.view;
    }

    /** Joins hard-wrapped lines into flowing paragraphs (blank lines stay paragraph breaks). */
    private static String reflow(String text) {
        String[] paragraphs = text.replace("\r", "").split("\n\\s*\n");
        StringBuilder sb = new StringBuilder();
        for (String para : paragraphs) {
            String joined = para.trim().replaceAll("\\s*\n\\s*", " ").replaceAll(" {2,}", " ");
            if (joined.isEmpty())
                continue;
            if (sb.length() > 0)
                sb.append("\n\n");
            sb.append(joined);
        }
        return sb.toString();
    }

    private String readAsset(String file) {
        try (InputStream in = activity.getAssets().open(file); Scanner s = new Scanner(in).useDelimiter("\\A")) {
            return s.hasNext() ? s.next().trim() : "";
        } catch (Exception e) {
            if (MyDebug.LOG)
                Log.e(TAG, "failed to read " + file, e);
            return "";
        }
    }

    private String versionName() {
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return activity.getString(R.string.settings_ios_version, info.versionName);
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- rows

    private void addSwitchRow(LinearLayout card, int titleRes, final String key, boolean def, boolean separator) {
        LinearLayout row = newRow(card, true);
        row.setBackground(new ColorDrawable(CARD)); // switch rows have no press highlight
        row.addView(rowTitle(activity.getString(titleRes)), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final IosSwitchView sw = newSwitch();
        sw.setChecked(prefs.getBoolean(key, def), false);
        sw.setOnToggleListener(checked -> prefs.edit().putBoolean(key, checked).apply());
        row.addView(sw);
        refreshers.add(() -> sw.setChecked(prefs.getBoolean(key, def), false));
        if (!separator)
            markLast(card);
    }

    /** Front-camera mirror as a switch (no / photo). */
    private void addMirrorRow(LinearLayout card, boolean separator) {
        final String key = PreferenceKeys.FrontCameraMirrorKey;
        LinearLayout row = newRow(card, separator);
        row.setBackground(new ColorDrawable(CARD));
        row.addView(rowTitle(activity.getString(R.string.settings_ios_mirror_front)), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        IosSwitchView sw = newSwitch();
        sw.setChecked("preference_front_camera_mirror_photo".equals(prefs.getString(key, "preference_front_camera_mirror_no")), false);
        sw.setOnToggleListener(checked -> prefs.edit().putString(key,
                checked ? "preference_front_camera_mirror_photo" : "preference_front_camera_mirror_no").apply());
        row.addView(sw);
    }

    private void addChoiceRow(LinearLayout card, final int titleRes, final String key, final String def,
                              final String[] values, final String[] labels, final String footer, boolean separator) {
        final TextView value = rowValue();
        addNavRowInternal(card, activity.getString(titleRes), value, separator,
                () -> pushPage(buildChoicePage(titleRes, key, def, values, labels, footer)));
        Runnable refresh = () -> {
            String v = prefs.getString(key, def);
            String label = "";
            for (int i = 0; i < values.length; i++)
                if (values[i].equals(v))
                    label = labels[i];
            value.setText(label);
        };
        refresh.run();
        refreshers.add(refresh);
    }

    private void addNavRow(LinearLayout card, String title, String value, boolean separator, Runnable onClick) {
        TextView v = null;
        if (value != null) {
            v = rowValue();
            v.setText(value);
        }
        addNavRowInternal(card, title, v, separator, onClick);
    }

    private void addNavRowInternal(LinearLayout card, String title, TextView value, boolean separator, final Runnable onClick) {
        LinearLayout row = newRow(card, separator);
        row.addView(rowTitle(title), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (value != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(8);
            row.addView(value, lp);
        }
        TextView chevron = new TextView(activity);
        chevron.setText("›");
        chevron.setTextColor(TERTIARY);
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        chevron.setIncludeFontPadding(false);
        chevron.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(10);
        row.addView(chevron, clp);
        row.setOnClickListener(v -> onClick.run());
    }

    private void addLinkRow(LinearLayout card, String title, boolean separator, final Runnable onClick) {
        LinearLayout row = newRow(card, separator);
        TextView t = rowTitle(title);
        t.setTextColor(TINT);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setOnClickListener(v -> onClick.run());
    }

    /** A 48dp row inside a card. The separator (if any) is drawn under it, inset like iOS. */
    private LinearLayout newRow(LinearLayout card, boolean separator) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(44));
        row.setPadding(dp(16), dp(6), dp(14), dp(6));
        row.setBackground(pressable());
        row.setClickable(true);
        card.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (separator) {
            View sep = new View(activity);
            sep.setBackgroundColor(SEPARATOR);
            sep.setTag("separator");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
            lp.leftMargin = dp(16);
            card.addView(sep, lp);
        }
        return row;
    }

    private static void markLast(LinearLayout card) {
        int n = card.getChildCount();
        if (n > 0 && "separator".equals(card.getChildAt(n - 1).getTag()))
            card.removeViewAt(n - 1);
    }

    private android.graphics.drawable.Drawable pressable() {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, new ColorDrawable(CARD_PRESSED));
        sld.addState(new int[]{}, new ColorDrawable(CARD));
        sld.setExitFadeDuration(250);
        return sld;
    }

    private IosSwitchView newSwitch() {
        IosSwitchView sw = new IosSwitchView(activity);
        sw.setScaleX(0.84f);
        sw.setScaleY(0.84f);
        sw.setPivotX(dp(51));
        sw.setPivotY(dp(15.5f));
        return sw;
    }

    private TextView rowTitle(String text) {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextColor(LABEL);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private TextView rowValue() {
        TextView t = new TextView(activity);
        t.setTextColor(SECONDARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    // ---------------------------------------------------------------- page scaffold

    /** One screen: nav bar (+ large title on the main page) over a scrolling list of inset cards. */
    private class Page {
        final LinearLayout view;
        final LinearLayout content;
        private boolean contentStartsWithCard = true;

        Page(String title, String backLabel, boolean large) {
            view = new LinearLayout(activity);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setBackgroundColor(BG);
            view.setClickable(true); // don't let touches fall through to the page underneath
            view.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            // nav bar
            FrameLayout bar = new FrameLayout(activity);
            view.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
            if (backLabel != null) {
                TextView back = new TextView(activity);
                back.setText("‹ " + backLabel);
                back.setTextColor(TINT);
                back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                back.setGravity(Gravity.CENTER_VERTICAL);
                back.setPadding(dp(10), 0, dp(16), 0);
                back.setSingleLine(true);
                back.setOnClickListener(v -> goBack());
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START);
                bar.addView(back, lp);
            }
            if (!large) {
                TextView t = new TextView(activity);
                t.setText(title);
                t.setTextColor(LABEL);
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                t.setSingleLine(true);
                t.setEllipsize(TextUtils.TruncateAt.END);
                t.setGravity(Gravity.CENTER);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                lp.leftMargin = dp(100);
                lp.rightMargin = dp(100);
                bar.addView(t, lp);
            } else {
                TextView done = new TextView(activity);
                done.setText(R.string.settings_ios_done);
                done.setTextColor(TINT);
                done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                done.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                done.setGravity(Gravity.CENTER_VERTICAL);
                done.setPadding(dp(16), 0, dp(16), 0);
                done.setOnClickListener(v -> host.closeSettings());
                bar.addView(done, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END));
            }

            ScrollView scroll = new ScrollView(activity);
            scroll.setFillViewport(true);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            view.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            content = new LinearLayout(activity);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setPadding(0, 0, 0, dp(40));
            scroll.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            if (large) {
                TextView big = new TextView(activity);
                big.setText(title);
                big.setTextColor(LABEL);
                big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
                big.setTypeface(Typeface.DEFAULT_BOLD);
                big.setPadding(dp(16), 0, dp(16), dp(6));
                content.addView(big);
            }
        }

        /** Adds a section (optional grey caps header) and returns its rounded card. */
        LinearLayout section(String header, String unused) {
            if (header != null) {
                TextView h = new TextView(activity);
                h.setText(header.toUpperCase(java.util.Locale.getDefault()));
                h.setTextColor(SECONDARY);
                h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                h.setLetterSpacing(0.02f);
                h.setPadding(dp(32), dp(contentStartsWithCard ? 18 : 30), dp(32), dp(7));
                content.addView(h);
            } else {
                View gap = new View(activity);
                content.addView(gap, new LinearLayout.LayoutParams(1, dp(contentStartsWithCard ? 16 : 32)));
            }
            contentStartsWithCard = false;
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(CARD);
            bg.setCornerRadius(dp(10));
            card.setBackground(bg);
            card.setClipToOutline(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(16);
            lp.rightMargin = dp(16);
            content.addView(card, lp);
            return card;
        }

        void footer(String text) {
            TextView f = new TextView(activity);
            f.setText(text);
            f.setTextColor(SECONDARY);
            f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            f.setLineSpacing(dp(1), 1f);
            f.setPadding(dp(32), dp(7), dp(32), 0);
            content.addView(f);
        }

        void description(String text) {
            TextView f = new TextView(activity);
            f.setText(text);
            f.setTextColor(SECONDARY);
            f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            f.setLineSpacing(dp(2), 1f);
            f.setPadding(dp(32), dp(10), dp(32), 0);
            content.addView(f);
            contentStartsWithCard = true;
        }

        void centeredFooter(String text) {
            TextView f = new TextView(activity);
            f.setText(text);
            f.setTextColor(TERTIARY);
            f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            f.setGravity(Gravity.CENTER);
            f.setLineSpacing(dp(2), 1f);
            f.setPadding(dp(32), dp(36), dp(32), 0);
            content.addView(f);
        }
    }
}
