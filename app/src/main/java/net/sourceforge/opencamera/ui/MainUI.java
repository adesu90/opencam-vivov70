package net.sourceforge.opencamera.ui;

import net.sourceforge.opencamera.MyApplicationInterface;
import net.sourceforge.opencamera.cameracontroller.CameraController;
import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.PreferenceKeys;
import net.sourceforge.opencamera.preview.ApplicationInterface;
import net.sourceforge.opencamera.preview.Preview;
import net.sourceforge.opencamera.R;

import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.preference.PreferenceManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver.OnGlobalLayoutListener;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationSet;
import android.view.animation.AnimationUtils;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.ScaleAnimation;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;

/**
 * This contains functionality related to the main UI.
 */
public class MainUI {
    private static final String TAG = "MainUI";

    private final MainActivity main_activity;

    private volatile boolean popup_view_is_open; // must be volatile for test project reading the state
    private PopupView popup_view;
    private final static boolean cache_popup = true; // if false, we recreate the popup each time
    private boolean force_destroy_popup = false; // if true, then the popup isn't cached for only the next time the
                                                 // popup is closed

    private int current_orientation;

    enum UIPlacement {
        UIPLACEMENT_RIGHT,
        UIPLACEMENT_LEFT,
        UIPLACEMENT_TOP
    }

    private UIPlacement ui_placement = UIPlacement.UIPLACEMENT_RIGHT;
    private View top_icon = null;
    private int navigation_gap_landscape_align_parent_bottom;
    private int navigation_gap_reverse_landscape_align_parent_bottom;
    private boolean view_rotate_animation;
    private float view_rotate_animation_start; // for MainActivity.lock_to_landscape==false
    private final static int view_rotate_animation_duration = 100; // duration in ms of the icon rotation animation
    public final static int privacy_indicator_gap_dp = 24;

    private boolean immersive_mode;
    private boolean show_gui_photo = true; // result of call to showGUI() - false means a "reduced" GUI is displayed,
                                           // whilst taking photo or video
    private boolean show_gui_video = true;

    private boolean keydown_volume_up;
    private boolean keydown_volume_down;

    // For remote control: keep track of the currently highlighted
    // line and icon within the line
    private boolean remote_control_mode; // whether remote control mode is enabled
    private int mPopupLine = 0;
    private int mPopupIcon = 0;
    private LinearLayout mHighlightedLine;
    private View mHighlightedIcon;
    private boolean mSelectingIcons = false;
    private boolean mSelectingLines = false;
    private int mExposureLine = 0;
    private boolean mSelectingExposureUIElement = false;
    private final int highlightColor = Color.rgb(183, 28, 28); // Red 900
    private final int highlightColorExposureUIElement = Color.rgb(244, 67, 54); // Red 500

    // One UI 8.5 HUD state
    private boolean oneui_quick_drawer_open = false;
    private boolean oneui_zoom_slider_expanded = false;
    private final List<TextView> oneui_zoom_chips = new ArrayList<>();
    private final List<Float> oneui_zoom_chip_ratios = new ArrayList<>();
    private final List<Integer> oneui_zoom_chip_indices = new ArrayList<>();
    private final List<Integer> oneui_optical_lens_cam_ids = new ArrayList<>();
    private final List<Float> oneui_preset_sensor_zooms = new ArrayList<>();
    private boolean oneui_optical_lens_mode = false;
    private int oneui_superzoom_cam_id = -1;
    private int oneui_pending_zoom_cam_id = -1;
    private float oneui_pending_zoom_ratio = -1f;
    private float oneui_selected_effective_zoom = 1.0f;
    private float oneui_current_lens_base_ratio = 1.0f;
    // Vivo/ZEISS zoom dial: physical-lens ids for preset mapping + one-time listener set
    private int oneui_ultra_cam_id = -1;
    private int oneui_main_cam_id = -1;
    private int oneui_tele_cam_id = -1;
    private float oneui_tele_base_ratio = 3.0f;
    private boolean vivo_dial_listener_set = false;
    private int oneui_cached_camera_id = -1;
    private int oneui_cached_zoom_max = -1;
    private float oneui_cached_min_zoom_ratio = -1f;
    private final android.os.Handler oneui_top_toast_handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable oneui_top_toast_hide_runnable = null;

    // for testing:
    private final Map<String, View> test_ui_buttons = new Hashtable<>();
    public int test_saved_popup_width;
    public int test_saved_popup_height;
    public volatile int test_navigation_gap;
    public volatile int test_navigation_gap_landscape;
    public volatile int test_navigation_gap_reversed_landscape;

    public MainUI(MainActivity main_activity) {
        if (MyDebug.LOG)
            Log.d(TAG, "MainUI");
        this.main_activity = main_activity;

        this.setSeekbarColors();
        this.initOneUiControls();
    }

    private void initOneUiControls() {
        // Circular clipping on gallery thumbnail button matching Samsung One UI
        final View galleryButton = main_activity.findViewById(R.id.gallery);
        if (galleryButton != null) {
            galleryButton.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            galleryButton.setClipToOutline(true);
        }

        // One UI / iOS bottom mode switcher (PORTRAIT | PHOTO [Auto] | VIDEO)
        final View portraitTab = main_activity.findViewById(R.id.oneui_mode_portrait);
        if (portraitTab != null) {
            portraitTab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview preview = main_activity.getPreview();
                    if (preview == null || preview.isVideoRecording()) return;
                    oneui_pro_mode = false;
                    oneui_portrait_mode = true;
                    PreferenceManager.getDefaultSharedPreferences(main_activity).edit()
                            .putBoolean(PreferenceKeys.PortraitBokeh3DPreferenceKey, true).apply();
                    closeExposureUI();
                    if (preview.isVideo()) {
                        main_activity.clickedSwitchVideo(v);
                    }
                    ensureFastAutoFocus(preview, false);
                    setAutoExposureMode();
                    updateOneUiModeBar();
                    destroyPopup();
                }
            });
        }
        final View photoTab = main_activity.findViewById(R.id.oneui_mode_photo);
        if (photoTab != null) {
            photoTab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview preview = main_activity.getPreview();
                    if (preview == null || preview.isVideoRecording()) return;
                    oneui_pro_mode = false;
                    oneui_portrait_mode = false;
                    PreferenceManager.getDefaultSharedPreferences(main_activity).edit()
                            .putBoolean(PreferenceKeys.PortraitBokeh3DPreferenceKey, false).apply();
                    closeExposureUI();
                    if (preview.isVideo()) {
                        main_activity.clickedSwitchVideo(v);
                    }
                    // Mode Auto: fast Continuous AF + automatic ISO & shutter speed
                    ensureFastAutoFocus(preview, false);
                    setAutoExposureMode();
                    updateOneUiModeBar();
                    destroyPopup();
                }
            });
        }
        final View videoTab = main_activity.findViewById(R.id.oneui_mode_video);
        if (videoTab != null) {
            videoTab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview preview = main_activity.getPreview();
                    if (preview == null) return;
                    oneui_pro_mode = false;
                    oneui_portrait_mode = false;
                    closeExposureUI();
                    setAutoExposureMode();
                    if (!preview.isVideo()) {
                        main_activity.clickedSwitchVideo(v);
                    }
                    updateOneUiModeBar();
                    destroyPopup();
                }
            });
        }
        final View proTab = main_activity.findViewById(R.id.oneui_mode_pro);
        if (proTab != null) {
            proTab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview preview = main_activity.getPreview();
                    if (preview == null || preview.isVideoRecording()) return;
                    oneui_pro_mode = true;
                    if (preview.isVideo()) {
                        main_activity.clickedSwitchVideo(v);
                    }
                    updateOneUiModeBar();
                    destroyPopup();
                    openProPanelWhenReady(0);
                }
            });
        }

        // Top-bar Natural HDR toggle (PHOTO Auto mode only)
        final View hdrBtn = main_activity.findViewById(R.id.oneui_hdr);
        if (hdrBtn != null) {
            hdrBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
                    boolean next = !prefs.getBoolean(PreferenceKeys.UltraDetailHdrPreferenceKey, false);
                    prefs.edit().putBoolean(PreferenceKeys.UltraDetailHdrPreferenceKey, next).apply();
                    updateOneUiHdrButton();
                    showTopNotification(next ? "HDR On" : "HDR Off", 1400);
                }
            });
        }

        // Direct AF / MF buttons inside PRO sliders panel
        final TextView proAfBtn = main_activity.findViewById(R.id.oneui_pro_focus_af);
        final TextView proMfBtn = main_activity.findViewById(R.id.oneui_pro_focus_mf);
        if (proAfBtn != null) {
            proAfBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview preview = main_activity.getPreview();
                    if (preview == null) return;
                    ensureFastAutoFocus(preview, preview.isVideo());
                    updateProFocusToggleUI();
                    showTopNotification("Auto Focus", 1200);
                }
            });
        }
        if (proMfBtn != null) {
            proMfBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview preview = main_activity.getPreview();
                    if (preview == null) return;
                    List<String> supported = preview.getSupportedFocusValues();
                    if (supported != null && supported.contains("focus_mode_manual2")) {
                        preview.updateFocus("focus_mode_manual2", false, false);
                        syncFocusSliderPosition();
                        updateProFocusToggleUI();
                        showTopNotification("Manual Focus", 1200);
                    }
                }
            });
        }

        // One UI 4-dot Quick Options toggle (bottom-right) opens the main PopupView modal
        final View drawerToggle = main_activity.findViewById(R.id.oneui_quick_drawer_toggle);
        if (drawerToggle != null) {
            drawerToggle.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    main_activity.clickedPopupSettings(v);
                }
            });
        }

        // Dedicated top-bar Flash / Lightning button (next to Timer)
        final View flashBtn = main_activity.findViewById(R.id.oneui_flash);
        if (flashBtn != null) {
            flashBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    cycleIosFlash();
                }
            });
        }

        // One UI top-left Video Size (720p/1080p/2K/4K) & FPS pill popover
        final View statusPill = main_activity.findViewById(R.id.oneui_status_pill);
        if (statusPill instanceof TextView)
            setupIosVideoBadge((TextView) statusPill);

        main_activity.updateOneUiTimerButton();
    }

    private void setSeekbarColors() {
        if (MyDebug.LOG)
            Log.d(TAG, "setSeekbarColors");
        // Custom One UI amber/glass SeekBar drawables (oneui_seekbar_progress & oneui_seekbar_thumb)
        // are configured directly in XML so we intentionally avoid overriding tints with flat gray.
    }

    /**
     * Similar view.setRotation(ui_rotation), but achieves this via an animation.
     */
    private void setViewRotation(View view, float ui_rotation) {
        if (!view_rotate_animation) {
            view.setRotation(ui_rotation);
        }
        if (!MainActivity.lock_to_landscape) {
            float start_rotation = view_rotate_animation_start + ui_rotation;
            if (start_rotation >= 360.0f)
                start_rotation -= 360.0f;
            view.setRotation(start_rotation);
        }
        float rotate_by = ui_rotation - view.getRotation();
        if (rotate_by > 181.0f)
            rotate_by -= 360.0f;
        else if (rotate_by < -181.0f)
            rotate_by += 360.0f;
        // view.animate() modifies the view's rotation attribute, so it ends up
        // equivalent to view.setRotation()
        // we use rotationBy() instead of rotation(), so we get the minimal rotation for
        // clockwise vs anti-clockwise
        /*
         * if( main_activity.is_test && Build.VERSION.SDK_INT <=
         * Build.VERSION_CODES.JELLY_BEAN_MR2 ) {
         * // We randomly get a java.lang.ArrayIndexOutOfBoundsException crash when
         * running MainTests suite
         * // on Android emulator with Android 4.3, from deep below
         * ViewPropertyAnimator.start().
         * // Unclear why this is - I haven't seen this on real devices and can't find
         * out info about it.
         * view.setRotation(ui_rotation);
         * }
         * else
         */ {
            view.animate().rotationBy(rotate_by).setDuration(view_rotate_animation_duration)
                    .setInterpolator(new AccelerateDecelerateInterpolator()).start();
        }
    }

    public void layoutUI() {
        layoutUI(false);
    }

    public void layoutUIWithRotation(float view_rotate_animation_start) {
        if (MyDebug.LOG)
            Log.d(TAG, "layoutUIWithRotation: " + view_rotate_animation_start);
        this.view_rotate_animation = true;
        this.view_rotate_animation_start = view_rotate_animation_start;
        layoutUI();
        view_rotate_animation = false;
        this.view_rotate_animation_start = 0.0f;
    }

    private UIPlacement computeUIPlacement() {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        String ui_placement_string = sharedPreferences.getString(PreferenceKeys.UIPlacementPreferenceKey, "ui_top");
        switch (ui_placement_string) {
            case "ui_left":
                return UIPlacement.UIPLACEMENT_LEFT;
            case "ui_top":
                return UIPlacement.UIPLACEMENT_TOP;
            default:
                return UIPlacement.UIPLACEMENT_RIGHT;
        }
    }

    // stores with width and height of the last time we laid out the UI
    public int layoutUI_display_w = -1;
    public int layoutUI_display_h = -1;

    private int dp(float dps) {
        final float scale = main_activity.getResources().getDisplayMetrics().density;
        return (int) (dps * scale + 0.5f);
    }

    private static void clearRelativeRules(RelativeLayout.LayoutParams lp) {
        lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT, 0);
        lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT, 0);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, 0);
        lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, 0);
        lp.addRule(RelativeLayout.CENTER_HORIZONTAL, 0);
        lp.addRule(RelativeLayout.CENTER_VERTICAL, 0);
        lp.addRule(RelativeLayout.CENTER_IN_PARENT, 0);
        lp.addRule(RelativeLayout.ABOVE, 0);
        lp.addRule(RelativeLayout.BELOW, 0);
        lp.addRule(RelativeLayout.LEFT_OF, 0);
        lp.addRule(RelativeLayout.RIGHT_OF, 0);
        lp.addRule(RelativeLayout.ALIGN_TOP, 0);
        lp.addRule(RelativeLayout.ALIGN_BOTTOM, 0);
        lp.addRule(RelativeLayout.ALIGN_LEFT, 0);
        lp.addRule(RelativeLayout.ALIGN_RIGHT, 0);
    }

    private void layoutUI(boolean popup_container_only) {
        layoutOneUI(popup_container_only);
        // layoutOneUI resets view rotations for the (locked) portrait layout; re-apply icon rotation.
        applyIconRotation(false);
    }

    // ---- Portrait-locked UI: icons rotate in place with the device ----

    /** Current icon rotation in degrees (0, 90, 180, 270), applied with View.setRotation(). */
    private int icon_rotation = 0;
    private int icon_device_orientation = 0;

    private static final int[] ROTATING_ICON_IDS = new int[]{
            R.id.settings, R.id.oneui_timer, R.id.oneui_hdr, R.id.oneui_flash,
            R.id.exposure, R.id.oneui_quick_drawer_toggle,
            R.id.gallery, R.id.switch_camera, R.id.switch_multi_camera,
            R.id.pause_video, R.id.take_photo_when_video_recording, R.id.cancel_panorama,
            R.id.trash, R.id.share, R.id.kraken_icon
    };

    /**
     * Called with raw OrientationEventListener values while the activity is locked to portrait.
     * Snaps to the nearest 90 degrees (with hysteresis) and rotates the icons so they stay upright.
     */
    public void onDeviceOrientationForIcons(int orientation) {
        if (orientation == android.view.OrientationEventListener.ORIENTATION_UNKNOWN) {
            return;
        }
        int diff = Math.abs(orientation - icon_device_orientation);
        if (diff > 180) diff = 360 - diff;
        if (diff <= 60) {
            return; // not far enough from the current snapped orientation
        }
        int snapped = ((orientation + 45) / 90 * 90) % 360;
        if (snapped == icon_device_orientation) {
            return;
        }
        icon_device_orientation = snapped;
        icon_rotation = (360 - snapped) % 360;
        applyIconRotation(true);
    }

    private void applyIconRotation(boolean animate) {
        if (MainActivity.lock_to_landscape) {
            return;
        }
        for (int id : ROTATING_ICON_IDS) {
            View v = main_activity.findViewById(id);
            if (v != null) {
                rotateIconTo(v, icon_rotation, animate);
            }
        }
        VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null) {
            dial.setLabelRotation(icon_rotation, animate);
        }
    }

    private static void rotateIconTo(View v, float target, boolean animate) {
        v.animate().cancel();
        float current = v.getRotation() % 360f;
        if (current < 0) current += 360f;
        float delta = target - current;
        if (delta > 180f) delta -= 360f;
        else if (delta < -180f) delta += 360f;
        v.setRotation(current);
        if (!animate || Math.abs(delta) < 0.5f) {
            v.setRotation(target);
            return;
        }
        v.animate().rotation(current + delta).setDuration(250)
                .setInterpolator(new AccelerateDecelerateInterpolator()).start();
    }

    /**
     * Samsung One UI 8.5 inspired ergonomic layout for Portrait, Landscape, and Reverse Landscape.
     * Preserves all existing Open Camera OMT features, view IDs, and click callbacks.
     */
    private void layoutOneUI(boolean popup_container_only) {
        long debug_time = 0;
        if (MyDebug.LOG) {
            Log.d(TAG, "layoutOneUI: popup_only=" + popup_container_only);
            debug_time = System.currentTimeMillis();
        }

        MainActivity.SystemOrientation system_orientation = main_activity.getSystemOrientation();
        boolean is_portrait = system_orientation == MainActivity.SystemOrientation.PORTRAIT;
        boolean is_rev_land = system_orientation == MainActivity.SystemOrientation.REVERSE_LANDSCAPE;

        this.ui_placement = computeUIPlacement();
        int relative_orientation = 0;
        if (MainActivity.lock_to_landscape) {
            int rotation = main_activity.getWindowManager().getDefaultDisplay().getRotation();
            int degrees = 0;
            switch (rotation) {
                case Surface.ROTATION_90:
                    degrees = 90;
                    break;
                case Surface.ROTATION_180:
                    degrees = 180;
                    break;
                case Surface.ROTATION_270:
                    degrees = 270;
                    break;
                default:
                    break;
            }
            relative_orientation = (current_orientation + degrees) % 360;
        }
        final int ui_rotation = (360 - relative_orientation) % 360;
        main_activity.getPreview().setUIRotation(ui_rotation);

        Point display_size = new Point();
        main_activity.getApplicationInterface().getDisplaySize(display_size, true);
        this.layoutUI_display_w = display_size.x;
        this.layoutUI_display_h = display_size.y;
        final int display_height = Math.min(display_size.x, display_size.y);

        int navigation_gap = main_activity.getNavigationGap();
        int navigation_gap_landscape = main_activity.getNavigationGapLandscape();
        int navigation_gap_reverse_landscape = main_activity.getNavigationGapReverseLandscape();
        this.navigation_gap_landscape_align_parent_bottom = navigation_gap_landscape;
        this.navigation_gap_reverse_landscape_align_parent_bottom = navigation_gap_reverse_landscape;
        test_navigation_gap = navigation_gap;
        test_navigation_gap_landscape = navigation_gap_landscape;
        test_navigation_gap_reversed_landscape = navigation_gap_reverse_landscape;

        final int top_inset = is_portrait ? dp(6) : dp(8);
        final int bottom_inset = is_portrait ? (navigation_gap + dp(12))
                : (Math.max(navigation_gap_landscape, navigation_gap_reverse_landscape) + dp(10));
        final int side_margin = dp(16);

        if (!popup_container_only) {
            top_icon = main_activity.findViewById(R.id.settings);

            // Anchor preview to the top-left in Landscape and top-center in Portrait so the
            // viewfinder box never drifts toward the middle of the screen when the phone is rotated.
            View previewContainer = main_activity.findViewById(R.id.preview);
            if (previewContainer != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) previewContainer.getLayoutParams();
                clearRelativeRules(lp);
                if (is_rev_land) {
                    lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT, RelativeLayout.TRUE);
                } else if (!is_portrait) {
                    lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT, RelativeLayout.TRUE);
                } else {
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                }
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                // Drop the viewfinder below the top icon row so HDR/flash/timer/settings sit outside it.
                lp.setMargins(0, top_inset + dp(44), 0, 0);
                previewContainer.setLayoutParams(lp);
            }

            // Top & bottom subtle legibility scrims
            View topScrim = main_activity.findViewById(R.id.oneui_top_scrim);
            if (topScrim != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) topScrim.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = RelativeLayout.LayoutParams.MATCH_PARENT;
                lp.height = is_portrait ? (top_inset + dp(56)) : dp(72);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.setMargins(0, 0, 0, 0);
                topScrim.setLayoutParams(lp);
            }
            View bottomScrim = main_activity.findViewById(R.id.oneui_bottom_scrim);
            if (bottomScrim != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) bottomScrim.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = RelativeLayout.LayoutParams.MATCH_PARENT;
                lp.height = is_portrait ? (bottom_inset + dp(210)) : (bottom_inset + dp(108));
                lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                lp.setMargins(0, 0, 0, 0);
                bottomScrim.setLayoutParams(lp);
            }

            // -------- TOP BAR (Status Pill, Settings, Popup, Remote, Review Trash/Share) --------
            int top_right_edge = is_rev_land ? RelativeLayout.ALIGN_PARENT_LEFT : RelativeLayout.ALIGN_PARENT_RIGHT;
            int top_left_edge = is_rev_land ? RelativeLayout.ALIGN_PARENT_RIGHT : RelativeLayout.ALIGN_PARENT_LEFT;
            int top_inward_from_right = is_rev_land ? RelativeLayout.RIGHT_OF : RelativeLayout.LEFT_OF;
            int top_inward_from_left = is_rev_land ? RelativeLayout.LEFT_OF : RelativeLayout.RIGHT_OF;
            int side_nav_inset = is_portrait ? side_margin : (navigation_gap + dp(16));

            View settingsBtn = main_activity.findViewById(R.id.settings);
            if (settingsBtn != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) settingsBtn.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(39);
                lp.height = dp(39);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_right_edge, RelativeLayout.TRUE);
                lp.setMargins(is_rev_land ? side_nav_inset : 0, top_inset, is_rev_land ? 0 : side_nav_inset, 0);
                settingsBtn.setLayoutParams(lp);
                setViewRotation(settingsBtn, ui_rotation);
            }

            View popupBtn = main_activity.findViewById(R.id.popup);
            if (popupBtn != null) {
                popupBtn.setVisibility(View.GONE);
            }

            View timerBtn = main_activity.findViewById(R.id.oneui_timer);
            if (timerBtn != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) timerBtn.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(39);
                lp.height = dp(39);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_inward_from_right, R.id.settings);
                lp.setMargins(is_rev_land ? dp(4) : 0, top_inset, is_rev_land ? 0 : dp(4), 0);
                timerBtn.setLayoutParams(lp);
                setViewRotation(timerBtn, ui_rotation);
            }

            View flashBtn = main_activity.findViewById(R.id.oneui_flash);
            if (flashBtn != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) flashBtn.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(39);
                lp.height = dp(39);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_inward_from_right, R.id.oneui_timer);
                lp.setMargins(is_rev_land ? dp(4) : 0, top_inset, is_rev_land ? 0 : dp(4), 0);
                flashBtn.setLayoutParams(lp);
                setViewRotation(flashBtn, ui_rotation);
            }

            View hdrTopBtn = main_activity.findViewById(R.id.oneui_hdr);
            if (hdrTopBtn != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) hdrTopBtn.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(39);
                lp.height = dp(39);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_inward_from_right, R.id.oneui_flash);
                lp.setMargins(is_rev_land ? dp(4) : 0, top_inset, is_rev_land ? 0 : dp(4), 0);
                hdrTopBtn.setLayoutParams(lp);
                setViewRotation(hdrTopBtn, ui_rotation);
            }
            layoutIosChevron(top_inset);

            View flashPopover = main_activity.findViewById(R.id.oneui_flash_popover);
            if (flashPopover != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) flashPopover.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = RelativeLayout.LayoutParams.WRAP_CONTENT;
                lp.height = RelativeLayout.LayoutParams.WRAP_CONTENT;
                lp.addRule(RelativeLayout.BELOW, R.id.oneui_flash);
                lp.addRule(is_rev_land ? RelativeLayout.ALIGN_PARENT_LEFT : RelativeLayout.ALIGN_PARENT_RIGHT,
                        RelativeLayout.TRUE);
                int sidePad = is_portrait ? dp(14) : (navigation_gap + dp(14));
                lp.setMargins(is_rev_land ? sidePad : dp(12), dp(8), is_rev_land ? dp(12) : sidePad, 0);
                flashPopover.setLayoutParams(lp);
            }

            View trashBtn = main_activity.findViewById(R.id.trash);
            if (trashBtn != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) trashBtn.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(44);
                lp.height = dp(44);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_inward_from_right, R.id.oneui_flash);
                lp.setMargins(is_rev_land ? dp(8) : 0, top_inset, is_rev_land ? 0 : dp(8), 0);
                trashBtn.setLayoutParams(lp);
                setViewRotation(trashBtn, ui_rotation);
            }

            View shareBtn = main_activity.findViewById(R.id.share);
            if (shareBtn != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) shareBtn.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(44);
                lp.height = dp(44);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_inward_from_right, R.id.trash);
                lp.setMargins(is_rev_land ? dp(8) : 0, top_inset, is_rev_land ? 0 : dp(8), 0);
                shareBtn.setLayoutParams(lp);
                setViewRotation(shareBtn, ui_rotation);
            }

            View statusPill = main_activity.findViewById(R.id.oneui_status_pill);
            if (statusPill != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) statusPill.getLayoutParams();
                clearRelativeRules(lp);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_left_edge, RelativeLayout.TRUE);
                int statusSide = is_portrait ? side_margin : dp(20);
                lp.setMargins(is_rev_land ? 0 : statusSide, top_inset + dp(5), is_rev_land ? statusSide : 0, 0);
                statusPill.setLayoutParams(lp);
                setViewRotation(statusPill, ui_rotation);
            }

            View videoSizePopover = main_activity.findViewById(R.id.oneui_video_size_popover);
            if (videoSizePopover != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) videoSizePopover.getLayoutParams();
                clearRelativeRules(lp);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_left_edge, RelativeLayout.TRUE);
                int popSide = is_portrait ? side_margin : dp(20);
                lp.setMargins(is_rev_land ? 0 : popSide, top_inset + dp(46), is_rev_land ? popSide : 0, 0);
                videoSizePopover.setLayoutParams(lp);
            }

            View krakenIcon = main_activity.findViewById(R.id.kraken_icon);
            if (krakenIcon != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) krakenIcon.getLayoutParams();
                clearRelativeRules(lp);
                lp.width = dp(40);
                lp.height = dp(40);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(top_inward_from_left, R.id.oneui_status_pill);
                lp.setMargins(is_rev_land ? 0 : dp(8), top_inset + dp(2), is_rev_land ? dp(8) : 0, 0);
                krakenIcon.setLayoutParams(lp);
                setViewRotation(krakenIcon, ui_rotation);
            }

            View topToast = main_activity.findViewById(R.id.oneui_top_toast);
            if (topToast != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) topToast.getLayoutParams();
                clearRelativeRules(lp);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                lp.setMargins(0, top_inset + dp(52), 0, 0);
                topToast.setLayoutParams(lp);
            }

            View omtStatus = main_activity.findViewById(R.id.omt_status_text);
            if (omtStatus != null) {
                RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) omtStatus.getLayoutParams();
                clearRelativeRules(lp);
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
                lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                lp.setMargins(0, top_inset + dp(48), 0, 0);
                omtStatus.setLayoutParams(lp);
            }

            // -------- SHUTTER, MODE BAR, CONTEXT ROW & FLOATING CAPSULES --------
            View modeBar = main_activity.findViewById(R.id.oneui_mode_bar);
            View takePhoto = main_activity.findViewById(R.id.take_photo);
            View gallery = main_activity.findViewById(R.id.gallery);
            View switchCamera = main_activity.findViewById(R.id.switch_camera);
            View switchMultiCam = main_activity.findViewById(R.id.switch_multi_camera);
            View pauseVideo = main_activity.findViewById(R.id.pause_video);
            View videoSnap = main_activity.findViewById(R.id.take_photo_when_video_recording);
            View cancelPano = main_activity.findViewById(R.id.cancel_panorama);
            View exposureBtn = main_activity.findViewById(R.id.exposure);
            View zoomPill = main_activity.findViewById(R.id.oneui_zoom_pill_scroll);
            View quickToggle = main_activity.findViewById(R.id.oneui_quick_drawer_toggle);
            View quickDrawer = main_activity.findViewById(R.id.oneui_quick_drawer);
            View zoomSeek = main_activity.findViewById(R.id.zoom_seekbar);
            View focusSeek = main_activity.findViewById(R.id.focus_seekbar);
            View focusTargetSeek = main_activity.findViewById(R.id.focus_bracketing_target_seekbar);
            View slidersContainer = main_activity.findViewById(R.id.sliders_container);

            // Always keep legacy switch_video hidden (modeBar replaces it cleanly)
            View legacySwitchVideo = main_activity.findViewById(R.id.switch_video);
            if (legacySwitchVideo != null) {
                legacySwitchVideo.setVisibility(View.GONE);
            }

            if (is_portrait) {
                // Shutter sits at the very bottom; the mode bar (PHOTO|VIDEO|PRO) sits just above it.
                int shutter_bottom = bottom_inset + dp(6);
                int side_btn_bottom = shutter_bottom + dp(18);
                int side_btn_gap = dp(34);
                int mode_bar_gap = dp(6);

                if (takePhoto != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) takePhoto.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, shutter_bottom);
                    takePhoto.setLayoutParams(lp);
                    setViewRotation(takePhoto, ui_rotation);
                }

                // Mode bar + 4-dot options are positioned later, centred between preview and shutter.
                if (gallery != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) gallery.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.LEFT_OF, R.id.take_photo);
                    lp.setMargins(0, 0, side_btn_gap, side_btn_bottom);
                    gallery.setLayoutParams(lp);
                    setViewRotation(gallery, ui_rotation);
                }

                if (pauseVideo != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) pauseVideo.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.LEFT_OF, R.id.take_photo);
                    lp.setMargins(0, 0, side_btn_gap, side_btn_bottom);
                    pauseVideo.setLayoutParams(lp);
                    setViewRotation(pauseVideo, ui_rotation);
                }

                if (cancelPano != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) cancelPano.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.LEFT_OF, R.id.take_photo);
                    lp.setMargins(0, 0, side_btn_gap, side_btn_bottom);
                    cancelPano.setLayoutParams(lp);
                    setViewRotation(cancelPano, ui_rotation);
                }

                if (switchCamera != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) switchCamera.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.RIGHT_OF, R.id.take_photo);
                    lp.setMargins(side_btn_gap, 0, 0, side_btn_bottom);
                    switchCamera.setLayoutParams(lp);
                    setViewRotation(switchCamera, ui_rotation);
                }

                if (videoSnap != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) videoSnap.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.RIGHT_OF, R.id.take_photo);
                    lp.setMargins(side_btn_gap, 0, 0, side_btn_bottom);
                    videoSnap.setLayoutParams(lp);
                    setViewRotation(videoSnap, ui_rotation);
                }

                if (switchMultiCam != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) switchMultiCam.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(40);
                    lp.height = dp(40);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.RIGHT_OF, R.id.switch_camera);
                    lp.setMargins(dp(8), 0, 0, side_btn_bottom + dp(4));
                    switchMultiCam.setLayoutParams(lp);
                    setViewRotation(switchMultiCam, ui_rotation);
                }

                // Context row sits above the mode bar (which is above the shutter).
                int context_bottom = shutter_bottom + dp(84) + mode_bar_gap + dp(38) + dp(10);

                // EV / zoom dial / 4-dot row: positioned by applyBottomControlRow() via
                // layoutModeRowBetweenPreviewAndShutter() below.

                if (zoomPill != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) zoomPill.getLayoutParams();
                    clearRelativeRules(lp);
                    int zoom_side_margin = side_margin + dp(44) + dp(8);
                    lp.width = RelativeLayout.LayoutParams.MATCH_PARENT;
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_LEFT, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT, RelativeLayout.TRUE);
                    lp.setMargins(zoom_side_margin, 0, zoom_side_margin, context_bottom + dp(4));
                    zoomPill.setLayoutParams(lp);
                    setViewRotation(zoomPill, ui_rotation);
                }

                // Photo/Video/Pro row + 4-dot options, vertically centred between preview and shutter.
                layoutModeRowBetweenPreviewAndShutter(modeBar, quickToggle, side_margin, context_bottom, ui_rotation);

                if (quickDrawer != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) quickDrawer.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(dp(14), 0, dp(14), context_bottom + dp(52));
                    quickDrawer.setLayoutParams(lp);
                }

                // Floating zoom & focus seekbars cleanly above context row
                if (zoomSeek != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) zoomSeek.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(216);
                    lp.height = dp(34);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, context_bottom + dp(50));
                    zoomSeek.setLayoutParams(lp);
                    zoomSeek.setRotation(180.0f); // progress is inverted (max - zoom): 180deg makes dragging right zoom in
                }

                if (focusSeek != null) {
                    placeManualFocusSeekbarVertical(focusSeek);
                }

                if (focusTargetSeek != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) focusTargetSeek.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(240);
                    lp.height = dp(34);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, context_bottom + dp(130));
                    focusTargetSeek.setLayoutParams(lp);
                    focusTargetSeek.setRotation(0.0f);
                }

                // PRO / exposure panel: positioned by applyBottomControlRow() (above the EV/zoom row).
            } else {
                // LANDSCAPE & REVERSE LANDSCAPE: right/left thumb rail + bottom-center mode & zoom pills
                int rail_edge = is_rev_land ? RelativeLayout.ALIGN_PARENT_LEFT : RelativeLayout.ALIGN_PARENT_RIGHT;
                int rail_inward = is_rev_land ? RelativeLayout.RIGHT_OF : RelativeLayout.LEFT_OF;
                int rail_margin = navigation_gap + dp(14);

                if (takePhoto != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) takePhoto.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(rail_edge, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE);
                    lp.setMargins(is_rev_land ? rail_margin : 0, 0, is_rev_land ? 0 : rail_margin, 0);
                    takePhoto.setLayoutParams(lp);
                    setViewRotation(takePhoto, ui_rotation);
                }

                int rail_side_margin = rail_margin + dp(18);
                if (switchCamera != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) switchCamera.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(rail_edge, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.ABOVE, R.id.take_photo);
                    lp.setMargins(is_rev_land ? rail_side_margin : 0, 0, is_rev_land ? 0 : rail_side_margin, dp(22));
                    switchCamera.setLayoutParams(lp);
                    setViewRotation(switchCamera, ui_rotation);
                }

                if (pauseVideo != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) pauseVideo.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(rail_edge, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.ABOVE, R.id.take_photo);
                    lp.setMargins(is_rev_land ? rail_side_margin : 0, 0, is_rev_land ? 0 : rail_side_margin, dp(22));
                    pauseVideo.setLayoutParams(lp);
                    setViewRotation(pauseVideo, ui_rotation);
                }

                if (cancelPano != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) cancelPano.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(rail_edge, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.ABOVE, R.id.take_photo);
                    lp.setMargins(is_rev_land ? rail_side_margin : 0, 0, is_rev_land ? 0 : rail_side_margin, dp(22));
                    cancelPano.setLayoutParams(lp);
                    setViewRotation(cancelPano, ui_rotation);
                }

                if (gallery != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) gallery.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(rail_edge, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.BELOW, R.id.take_photo);
                    lp.setMargins(is_rev_land ? rail_side_margin : 0, dp(22), is_rev_land ? 0 : rail_side_margin, 0);
                    gallery.setLayoutParams(lp);
                    setViewRotation(gallery, ui_rotation);
                }

                if (videoSnap != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) videoSnap.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(48);
                    lp.height = dp(48);
                    lp.addRule(rail_edge, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.BELOW, R.id.take_photo);
                    lp.setMargins(is_rev_land ? rail_side_margin : 0, dp(22), is_rev_land ? 0 : rail_side_margin, 0);
                    videoSnap.setLayoutParams(lp);
                    setViewRotation(videoSnap, ui_rotation);
                }

                if (switchMultiCam != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) switchMultiCam.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(40);
                    lp.height = dp(40);
                    lp.addRule(rail_inward, R.id.switch_camera);
                    lp.addRule(RelativeLayout.ALIGN_TOP, R.id.switch_camera);
                    lp.setMargins(is_rev_land ? dp(8) : 0, dp(4), is_rev_land ? 0 : dp(8), 0);
                    switchMultiCam.setLayoutParams(lp);
                    setViewRotation(switchMultiCam, ui_rotation);
                }

                if (modeBar != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) modeBar.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, bottom_inset);
                    modeBar.setLayoutParams(lp);
                    setViewRotation(modeBar, ui_rotation);
                }

                int land_context_bottom = bottom_inset + dp(44);
                if (zoomPill != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) zoomPill.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, land_context_bottom);
                    zoomPill.setLayoutParams(lp);
                    setViewRotation(zoomPill, ui_rotation);
                }

                VivoZoomDialView vdial = main_activity.findViewById(R.id.vivo_zoom_dial);
                if (vdial != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) vdial.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = RelativeLayout.LayoutParams.MATCH_PARENT;
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(dp(60), 0, dp(60), land_context_bottom);
                    vdial.setLayoutParams(lp);
                    setViewRotation(vdial, ui_rotation);
                }

                if (exposureBtn != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) exposureBtn.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(34);
                    lp.height = dp(34);
                    exposureBtn.setPadding(dp(7), dp(7), dp(7), dp(7));
                    lp.addRule(rail_inward, R.id.take_photo);
                    lp.addRule(RelativeLayout.ALIGN_TOP, R.id.take_photo);
                    lp.setMargins(is_rev_land ? dp(14) : 0, dp(0), is_rev_land ? 0 : dp(14), 0);
                    exposureBtn.setLayoutParams(lp);
                    setViewRotation(exposureBtn, ui_rotation);
                }

                if (quickToggle != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) quickToggle.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(44);
                    lp.height = dp(44);
                    lp.addRule(rail_inward, R.id.take_photo);
                    lp.addRule(RelativeLayout.BELOW, R.id.exposure);
                    lp.setMargins(is_rev_land ? dp(14) : 0, dp(10), is_rev_land ? 0 : dp(14), 0);
                    quickToggle.setLayoutParams(lp);
                    setViewRotation(quickToggle, ui_rotation);
                }

                if (quickDrawer != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) quickDrawer.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, land_context_bottom + dp(44));
                    quickDrawer.setLayoutParams(lp);
                }

                if (zoomSeek != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) zoomSeek.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(240);
                    lp.height = dp(34);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, land_context_bottom + dp(44));
                    zoomSeek.setLayoutParams(lp);
                    zoomSeek.setRotation(180.0f);
                }

                if (focusSeek != null) {
                    placeManualFocusSeekbarVertical(focusSeek);
                }

                if (focusTargetSeek != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) focusTargetSeek.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.width = dp(260);
                    lp.height = dp(34);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, land_context_bottom + dp(124));
                    focusTargetSeek.setLayoutParams(lp);
                    focusTargetSeek.setRotation(0.0f);
                }

                if (slidersContainer != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) slidersContainer.getLayoutParams();
                    clearRelativeRules(lp);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                    lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                    lp.setMargins(0, 0, 0, land_context_bottom + dp(44));
                    slidersContainer.setLayoutParams(lp);
                    slidersContainer.setRotation(0.0f);
                    slidersContainer.setTranslationX(0.0f);
                    slidersContainer.setTranslationY(0.0f);
                }
            }

            // Size manual seekbars inside sliders_container cleanly (leaving room for live numeric readout)
            int width_pixels = is_portrait
                    ? Math.max(dp(150), proPanelWidthPx() - dp(28) - dp(28) - dp(60))
                    : dp(240);
            int height_pixels = dp(36);
            int[] manualSeekIds = {
                    R.id.exposure_seekbar,
                    R.id.iso_seekbar,
                    R.id.exposure_time_seekbar,
                    R.id.white_balance_seekbar
            };
            for (int id : manualSeekIds) {
                View sb = main_activity.findViewById(id);
                if (sb != null) {
                    RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) sb.getLayoutParams();
                    lp.width = width_pixels;
                    lp.height = height_pixels;
                    sb.setLayoutParams(lp);
                }
            }

            // Refresh One UI dynamic pills & drawer state
            updateOneUiStatusPill();
            updateZoomPresets();
            updateOneUiQuickDrawerToggle();
            syncZoomSliderVisibility();
            syncFocusSliderPosition();
            updateExposureButtonStyle();
            updateOneUiFlashIcon();
            updateOneUiHdrButton();
            updateColorProfilePreview();
        }

        // -------- POPUP SHEET POSITIONING (anchored above bottom-right 4-dot button) --------
        if (popupIsOpen()) {
            final View view = main_activity.findViewById(R.id.popup_container);
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) view.getLayoutParams();
            clearRelativeRules(lp);
            int topSafe = top_inset + dp(56);
            if (is_portrait) {
                lp.addRule(RelativeLayout.ABOVE, R.id.oneui_quick_drawer_toggle);
                lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
                lp.width = RelativeLayout.LayoutParams.WRAP_CONTENT;
                lp.height = RelativeLayout.LayoutParams.WRAP_CONTENT;
                lp.setMargins(dp(12), topSafe, dp(12), dp(10));
            } else {
                lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
                lp.addRule(is_rev_land ? RelativeLayout.ALIGN_PARENT_LEFT : RelativeLayout.ALIGN_PARENT_RIGHT,
                        RelativeLayout.TRUE);
                int sidePad = navigation_gap + dp(14);
                lp.width = RelativeLayout.LayoutParams.WRAP_CONTENT;
                lp.height = RelativeLayout.LayoutParams.WRAP_CONTENT;
                lp.setMargins(is_rev_land ? sidePad : dp(12), topSafe, is_rev_land ? dp(12) : sidePad, bottom_inset + dp(62));
            }
            view.setLayoutParams(lp);

            View quickToggle = main_activity.findViewById(R.id.oneui_quick_drawer_toggle);
            int portraitAvailH = (quickToggle != null && quickToggle.getTop() > topSafe + dp(180))
                    ? (quickToggle.getTop() - topSafe - dp(12))
                    : (display_size.y - topSafe - (bottom_inset + dp(224)));
            final int maxPopupHeight = Math.max(dp(180),
                    is_portrait ? portraitAvailH : (display_size.y - topSafe - (bottom_inset + dp(72))));
            view.getViewTreeObserver().addOnGlobalLayoutListener(new OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    view.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                    if (view.getHeight() > maxPopupHeight) {
                        RelativeLayout.LayoutParams clamped = (RelativeLayout.LayoutParams) view.getLayoutParams();
                        clamped.height = maxPopupHeight;
                        view.setLayoutParams(clamped);
                    }
                    setPopupViewRotation(ui_rotation, display_height);
                }
            });
        }

        if (!popup_container_only) {
            setTakePhotoIcon();
        }

        if (MyDebug.LOG) {
            Log.d(TAG, "layoutOneUI: total time: " + (System.currentTimeMillis() - debug_time));
        }
    }

    private boolean oneui_pro_mode = false;

    public boolean isOneUiProMode() {
        return oneui_pro_mode;
    }

    private void ensureFastAutoFocus(Preview preview, boolean isVideo) {
        if (preview == null) return;
        List<String> supported = preview.getSupportedFocusValues();
        if (supported == null) return;
        String target = isVideo ? "focus_mode_continuous_video" : "focus_mode_continuous_picture";
        if (!supported.contains(target)) {
            target = "focus_mode_auto";
        }
        if (supported.contains(target) && !target.equals(preview.getCurrentFocusValue())) {
            preview.updateFocus(target, false, false);
        }
    }

    private void updateProFocusToggleUI() {
        View row = main_activity.findViewById(R.id.oneui_pro_focus_row);
        TextView afBtn = main_activity.findViewById(R.id.oneui_pro_focus_af);
        TextView mfBtn = main_activity.findViewById(R.id.oneui_pro_focus_mf);
        Preview preview = main_activity.getPreview();
        if (row == null || afBtn == null || mfBtn == null || preview == null) return;
        List<String> supported = preview.getSupportedFocusValues();
        boolean canMf = (oneui_pro_mode && !preview.isVideo()
                && supported != null && supported.contains("focus_mode_manual2"));
        row.setVisibility(canMf ? View.VISIBLE : View.GONE);
        if (!canMf) return;
        boolean isMf = "focus_mode_manual2".equals(preview.getCurrentFocusValue());
        int activeColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
        int normalColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);
        styleIosSegment(afBtn, !isMf);
        styleIosSegment(mfBtn, isMf);
    }

    private void styleIosSegment(TextView t, boolean selected) {
        if (selected) {
            android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
            d.setColor(0xFF636366);
            d.setCornerRadius(dp(7));
            t.setBackground(d);
            t.setTextColor(0xFFFFFFFF);
        } else {
            t.setBackground(null);
            t.setTextColor(0xB3EBEBF5);
        }
    }

    private boolean oneui_portrait_mode = false;

    /** Updates the iOS/One UI bottom PORTRAIT | PHOTO | VIDEO mode bar. */
    public void updateOneUiModeBar() {
        TextView portraitTab = main_activity.findViewById(R.id.oneui_mode_portrait);
        TextView photoTab = main_activity.findViewById(R.id.oneui_mode_photo);
        TextView videoTab = main_activity.findViewById(R.id.oneui_mode_video);
        TextView proTab = main_activity.findViewById(R.id.oneui_mode_pro);
        if (photoTab == null || videoTab == null || main_activity.getPreview() == null) {
            return;
        }
        boolean isVideo = main_activity.getPreview().isVideo();
        // PRO mode was folded into the iOS control drawer (ISO / S / Focus): the tab is gone
        oneui_pro_mode = false;
        if (proTab != null)
            proTab.setVisibility(View.GONE);
        if (isVideo) {
            oneui_portrait_mode = false;
        } else {
            oneui_portrait_mode = PreferenceManager.getDefaultSharedPreferences(main_activity)
                    .getBoolean(PreferenceKeys.PortraitBokeh3DPreferenceKey, false);
        }
        boolean isPortrait = (!isVideo && oneui_portrait_mode);
        boolean isPhotoAuto = (!isVideo && !isPortrait);
        int modeIndex = isPortrait ? 0 : (isVideo ? 2 : 1);
        if (modeIndex != ios_last_mode_index) {
            if (ios_last_mode_index != -1 && main_activity.getApplicationInterface().getDrawPreview().isIosAeAfLocked()) {
                ios_focus_before_lock = null; // the new mode sets its own focus
                setIosAeAfLock(false, 0, 0);
            }
            ios_last_mode_index = modeIndex;
            applyPortraitZoomCap(); // Portrait limits zoom to 5x; Photo/Video lift the limit
        }
        // iOS camera mode strip: plain text, active mode in yellow and slid to the centre over the shutter
        final int activeColor = Color.rgb(255, 214, 10);
        final int inactiveColor = Color.argb(225, 255, 255, 255);
        Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        TextView[] tabs = {portraitTab, photoTab, videoTab};
        boolean[] act = {isPortrait, isPhotoAuto, isVideo};
        int activeIndex = 1;
        for (int i = 0; i < tabs.length; i++) {
            if (tabs[i] == null)
                continue;
            tabs[i].setBackground(null);
            tabs[i].setTypeface(medium);
            tabs[i].setTextColor(act[i] ? activeColor : inactiveColor);
            if (act[i])
                activeIndex = i;
        }
        View modeBar = main_activity.findViewById(R.id.oneui_mode_bar);
        if (modeBar != null) {
            int n = 3; // PORTRAIT | PHOTO | VIDEO
            float tabW = main_activity.getResources().getDimension(R.dimen.oneui_mode_tab_width);
            float shift = ((n - 1) / 2f - activeIndex) * tabW;
            if (modeBar.getWidth() == 0 || Math.abs(modeBar.getTranslationX() - shift) < 1f) {
                modeBar.animate().cancel();
                modeBar.setTranslationX(shift);
            } else {
                modeBar.animate().translationX(shift).setDuration(300)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
            }
        }
        updateExposureButtonStyle();
        updateOneUiHdrButton();
    }

    /** Opens the PRO ISO / shutter panel, retrying while the camera restarts (e.g. coming from Video). */
    private void openProPanelWhenReady(final int attempt) {
        Preview preview = main_activity.getPreview();
        if (preview == null || !oneui_pro_mode || preview.isVideo())
            return;
        if (preview.getCameraController() != null && !preview.isPreviewStarting()
                && main_activity.supportsExposureButton()) {
            if (!isExposureUIOpen())
                openManualIsoShutterUI();
        } else if (attempt < 12) {
            main_activity.getWindow().getDecorView().postDelayed(() -> openProPanelWhenReady(attempt + 1), 250);
        }
    }

    /** Swipe on the viewfinder: direction +1 = next mode to the right (PORTRAIT -> PHOTO -> VIDEO). */
    public void switchModeBySwipe(int direction) {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.isVideoRecording())
            return;
        int cur = preview.isVideo() ? 2 : (oneui_portrait_mode ? 0 : 1);
        int[] ids = {R.id.oneui_mode_portrait, R.id.oneui_mode_photo, R.id.oneui_mode_video};
        int next = cur + direction;
        if (next < 0 || next >= ids.length)
            return;
        View tab = main_activity.findViewById(ids[next]);
        if (tab != null && tab.getVisibility() == View.VISIBLE) {
            tab.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            tab.performClick();
        }
    }

    /** True if (rawX, rawY) is on the zoom pill / EV / 4-dot row at the bottom of the viewfinder. */
    public boolean touchOnBottomControls(float rawX, float rawY) {
        VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null && dial.getVisibility() == View.VISIBLE) {
            if (dial.isRawTouchOnControl(rawX, rawY))
                return true;
            // Collapsed pill sits at the TOP of VivoZoomDialView (0..58dp) because collapse translates the view downward.
            int[] loc = new int[2];
            dial.getLocationOnScreen(loc);
            if (rawY >= loc[1] - dp(8) && rawY <= loc[1] + dp(64))
                return true;
        }
        for (int id : new int[]{R.id.oneui_zoom_pill_scroll, R.id.exposure, R.id.oneui_quick_drawer_toggle}) {
            if (hitVisible(main_activity.findViewById(id), rawX, rawY))
                return true;
        }
        return false;
    }

    private String ios_focus_before_lock;
    private int ios_last_mode_index = -1;

    /** iOS AE/AF LOCK: lock exposure and hold focus at the pressed point; false restores auto. */
    public void setIosAeAfLock(boolean lock, float viewX, float viewY) {
        Preview preview = main_activity.getPreview();
        DrawPreview drawPreview = main_activity.getApplicationInterface().getDrawPreview();
        if (preview == null || preview.getCameraController() == null)
            return;
        if (lock) {
            if (!preview.isExposureLocked())
                preview.toggleExposureLock();
            List<String> supported = preview.getSupportedFocusValues();
            String cur = preview.getCurrentFocusValue();
            if (supported != null && supported.contains("focus_mode_auto") && cur != null
                    && cur.startsWith("focus_mode_continuous")) {
                ios_focus_before_lock = cur;
                preview.updateFocus("focus_mode_auto", true, false);
            }
            drawPreview.onIosTap(viewX, viewY);
            drawPreview.setIosAeAfLocked(true);
        } else {
            if (preview.isExposureLocked())
                preview.toggleExposureLock();
            if (ios_focus_before_lock != null) {
                List<String> supported = preview.getSupportedFocusValues();
                if (supported != null && supported.contains(ios_focus_before_lock))
                    preview.updateFocus(ios_focus_before_lock, true, false);
                ios_focus_before_lock = null;
            }
            drawPreview.setIosAeAfLocked(false);
        }
        updateExposureLockIcon();
    }

    /** True if (rawX, rawY) lands on an open control that handles its own horizontal drags. */
    public boolean touchOnInteractiveOverlay(float rawX, float rawY) {
        int[] ids = {R.id.sliders_container, R.id.popup_container, R.id.focus_seekbar,
                R.id.oneui_zoom_pill_scroll, R.id.oneui_video_size_popover, R.id.oneui_flash_popover};
        for (int id : ids) {
            View v = main_activity.findViewById(id);
            if (hitVisible(v, rawX, rawY))
                return true;
        }
        VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null && (dial.isRawTouchOnControl(rawX, rawY) || (dial.isExpanded() && hitVisible(dial, rawX, rawY))))
            return true;
        return hitVisible(ios_drawer, rawX, rawY);
    }

    private static boolean hitVisible(View v, float x, float y) {
        if (v == null || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f)
            return false;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return x >= loc[0] && x <= loc[0] + v.getWidth() * v.getScaleX() && y >= loc[1] && y <= loc[1] + v.getHeight() * v.getScaleY();
    }

    /** Shows Natural HDR button strictly in PHOTO Auto mode (hidden in PORTRAIT, VIDEO & PRO). */
    public void updateOneUiHdrButton() {
        ImageButton hdrBtn = main_activity.findViewById(R.id.oneui_hdr);
        if (hdrBtn == null) return;
        Preview preview = main_activity.getPreview();
        boolean showHdr = (preview != null && !preview.isVideo() && !oneui_pro_mode
                && !oneui_portrait_mode && !inImmersiveMode() && show_gui_photo);
        hdrBtn.setVisibility(showHdr ? View.VISIBLE : View.GONE);
        if (!showHdr) {
            applyIosPhotoChrome();
            return;
        }
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        boolean enabled = prefs.getBoolean(PreferenceKeys.UltraDetailHdrPreferenceKey, false);
        if (enabled) {
            hdrBtn.setColorFilter(ContextCompat.getColor(main_activity, R.color.oneui_accent_amber));
        } else {
            hdrBtn.setColorFilter(ContextCompat.getColor(main_activity, R.color.oneui_text_primary));
        }
        hdrBtn.setBackground(null);
        applyIosPhotoChrome();
    }

    /** Updates the top One UI status pill with active camera quality/FPS/HDR strictly from existing state. */
    public void updateOneUiStatusPill() {
        TextView pill = main_activity.findViewById(R.id.oneui_status_pill);
        if (pill == null) {
            return;
        }
        Preview preview = main_activity.getPreview();
        if (preview == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (preview.isVideo()) {
            try {
                net.sourceforge.opencamera.preview.VideoProfile profile = preview.getVideoProfile();
                if (profile != null) {
                    if (profile.videoFrameHeight >= 2160) {
                        sb.append("4K");
                    } else if (profile.videoFrameHeight >= 1440) {
                        sb.append("QHD");
                    } else if (profile.videoFrameHeight >= 1080) {
                        sb.append("FHD");
                    } else if (profile.videoFrameHeight > 0) {
                        sb.append(profile.videoFrameHeight).append("p");
                    } else {
                        sb.append("VIDEO");
                    }
                    int fps = profile.videoFrameRate > 0 ? profile.videoFrameRate : 30;
                    sb.append(" · ").append(fps);
                } else {
                    sb.append("VIDEO");
                }
            } catch (Throwable ignored) {
                sb.append("VIDEO");
            }
            String dr = main_activity.getApplicationInterface().getVideoDynamicRangePref();
            if ("hlg10".equals(dr)) {
                sb.append(" · HLG10");
            } else if ("hdr10".equals(dr)) {
                sb.append(" · HDR10");
            }
            if (preview.getCameraController() != null && preview.getCameraController().isManualISO()) {
                sb.append(" · M");
            }
        } else {
            // Ultra Detail is the single photo mode; hide the top-left ULTRA badge for a clean viewfinder
            pill.setVisibility(View.GONE);
            return;
        }
        if (!inImmersiveMode() && show_gui_photo && show_gui_video) {
            pill.setVisibility(View.VISIBLE);
        }
        pill.setText(sb.toString());
    }

    /** Shows a minimalist semi-transparent text pill centered below the top bar (no icon). */
    public void showTopNotification(final String message, final long durationMs) {
        main_activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                final TextView toast = main_activity.findViewById(R.id.oneui_top_toast);
                if (toast == null || message == null || message.isEmpty()) return;
                if (oneui_top_toast_hide_runnable != null) {
                    oneui_top_toast_handler.removeCallbacks(oneui_top_toast_hide_runnable);
                    oneui_top_toast_hide_runnable = null;
                }
                toast.animate().cancel();
                toast.setText(message);
                if (toast.getVisibility() != View.VISIBLE) {
                    toast.setAlpha(0f);
                    toast.setVisibility(View.VISIBLE);
                }
                toast.animate().alpha(1f).setDuration(120).start();
                if (durationMs > 0) {
                    oneui_top_toast_hide_runnable = new Runnable() {
                        @Override
                        public void run() {
                            toast.animate().alpha(0f).setDuration(220).withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    toast.setVisibility(View.GONE);
                                }
                            }).start();
                        }
                    };
                    oneui_top_toast_handler.postDelayed(oneui_top_toast_hide_runnable, durationMs);
                }
            }
        });
    }

    /** Applies a real-time GPU ColorMatrix filter to the live TextureView viewfinder matching the active Film Profile. */
    public void updateColorProfilePreview() {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getView() == null) return;
        View pv = preview.getView();
        if (!(pv instanceof android.view.TextureView)) return;
        android.view.TextureView tv = (android.view.TextureView) pv;

        if (preview.isVideo()) {
            tv.setLayerPaint(null);
            return;
        }
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        String profile = prefs.getString(PreferenceKeys.UltraDetailColorProfilePreferenceKey, "zeiss");
        preview.refreshSubjectTracker();
        boolean isFrontCam = (preview.getCameraController() != null
                && preview.getCameraController().getFacing() == CameraController.Facing.FACING_FRONT);
        if (profile == null || "sony_standard".equals(profile)
                || (!isFrontCam && ("vivid".equals(profile) || "iphone".equals(profile)))) {
            tv.setLayerPaint(null);
            return;
        }
        android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix();
        if ("monochrome".equals(profile)) {
            // Leica Monochrom / Acros orange-filter B&W + crisp silver contrast
            float c = 1.12f;
            float b = -10f;
            cm.set(new float[] {
                    0.36f * c, 0.56f * c, 0.08f * c, 0, b,
                    0.36f * c, 0.56f * c, 0.08f * c, 0, b,
                    0.36f * c, 0.56f * c, 0.08f * c, 0, b,
                    0,         0,         0,         1, 0
            });
        } else if ("a6000_vivid".equals(profile)) {
            // Sony α6000 Vivid (Natural Pop): crisp blacks, clean D65 whites, deep cobalt/emerald/floral color
            cm.setSaturation(1.18f);
            android.graphics.ColorMatrix tone = new android.graphics.ColorMatrix(new float[] {
                    1.055f, 0,      0,      0, -5f,
                    0,      1.060f, 0,      0, -5f,
                    0,      0,      1.075f, 0, -4f,
                    0,      0,      0,      1,  0
            });
            cm.postConcat(tone);
        } else if ("classic_chrome".equals(profile)) {
            // Fujifilm Classic Chrome: restrained saturation + cool documentary depth
            cm.setSaturation(0.78f);
            android.graphics.ColorMatrix tone = new android.graphics.ColorMatrix(new float[] {
                    1.02f, 0,     0,     0, -5f,
                    0,     1.04f, 0,     0, -5f,
                    0,     0,     1.07f, 0, -4f,
                    0,     0,     0,     1,  0
            });
            cm.postConcat(tone);
        } else if ("rich_warm".equals(profile)) {
            // Kodak Portra / Golden-Hour: creamy warm golden tint + open shadows
            cm.set(new float[] {
                    1.07f, 0,     0,     0, 5f,
                    0,     1.02f, 0,     0, 3f,
                    0,     0,     0.91f, 0, 2f,
                    0,     0,     0,     1, 0
            });
        } else if ("iphone".equals(profile) || (isFrontCam && "vivid".equals(profile))) {
            // iPhone look approximation for the live preview: brighter, more colourful, cooler-blue
            // skies and richer greens (the saved photo gets the full per-hue / face processing)
            cm.setSaturation(1.16f);
            android.graphics.ColorMatrix tone = new android.graphics.ColorMatrix(new float[] {
                    1.04f, 0,     0,     0, 6f,
                    0,     1.05f, 0,     0, 6f,
                    0,     0,     1.06f, 0, 5f,
                    0,     0,     0,     1, 0
            });
            cm.postConcat(tone);
        } else if ("zeiss".equals(profile)) {
            // ZEISS rendering approximation for the live preview (the saved photo uses the exact
            // ZEISS-vs-normal CCM delta from the device tuning in the native RAW pipeline).
            cm.set(new float[] {
                    1.02073f, -0.00653f, -0.01419f, 0, 0,
                    0.06952f,  0.91587f,  0.01461f, 0, 0,
                    0.03110f,  0.01289f,  0.95593f, 0, 0,
                    0,         0,         0,         1, 0
            });
        } else {
            tv.setLayerPaint(null);
            return;
        }
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setColorFilter(new android.graphics.ColorMatrixColorFilter(cm));
        tv.setLayerPaint(paint);
    }

    /** Closes the dedicated Video Size & FPS popover if open. */
    public void closeOneUiVideoSizePopover() {
        View popover = main_activity.findViewById(R.id.oneui_video_size_popover);
        if (popover != null && popover.getVisibility() == View.VISIBLE) {
            popover.setVisibility(View.GONE);
        }
    }

    /** Closes the dedicated top-bar Flash / Lightning popover if open. */
    public void closeOneUiFlashPopover() {
        View popover = main_activity.findViewById(R.id.oneui_flash_popover);
        if (popover != null && popover.getVisibility() == View.VISIBLE) {
            popover.setVisibility(View.GONE);
            updateOneUiFlashIcon();
        }
    }

    private List<String> getFilteredFlashValues() {
        Preview preview = main_activity.getPreview();
        if (preview == null) return null;
        List<String> supported = preview.getSupportedFlashValues();
        if (supported == null) return null;
        if (preview.isVideo()) {
            List<String> filtered = new ArrayList<>();
            for (String fv : supported) {
                if (Preview.isFlashSupportedForVideo(fv)) {
                    filtered.add(fv);
                }
            }
            return filtered;
        }
        return supported;
    }

    // iOS flash: one tap cycles (Photo: Auto -> On -> Off, Video: Off -> Torch); yellow when lit

    private static final String[] IOS_FLASH_PHOTO = {"flash_auto", "flash_on", "flash_off",
            "flash_frontscreen_auto", "flash_frontscreen_on"};
    private static final String[] IOS_FLASH_VIDEO = {"flash_off", "flash_torch", "flash_frontscreen_torch"};

    /** {labels, values} of the flash modes offered in the current capture mode, in iOS order. */
    public String[][] iosFlashChoices() {
        Preview preview = main_activity.getPreview();
        List<String> supported = getFilteredFlashValues();
        List<String> labels = new ArrayList<>(), values = new ArrayList<>();
        if (preview != null && supported != null) {
            for (String v : preview.isVideo() ? IOS_FLASH_VIDEO : IOS_FLASH_PHOTO) {
                if (supported.contains(v) && !values.contains(v)) {
                    values.add(v);
                    labels.add(iosFlashLabel(v));
                }
            }
        }
        return new String[][]{labels.toArray(new String[0]), values.toArray(new String[0])};
    }

    private static String iosFlashLabel(String v) {
        if (v.endsWith("auto"))
            return "Auto";
        if (v.endsWith("torch"))
            return "Torch";
        if (v.endsWith("on"))
            return "On";
        return "Off";
    }

    public static boolean iosFlashLit(String v) {
        return v != null && (v.endsWith("_on") || v.endsWith("torch"));
    }

    public void setIosFlash(String value) {
        Preview p = main_activity.getPreview();
        if (p == null || value == null)
            return;
        p.updateFlash(value);
        closeOneUiFlashPopover();
        setPopupIcon();
        destroyPopup();
        updateOneUiFlashIcon(); // Preview.updateFlash already shows the "Flash Auto" / "Torch" label
    }

    private void cycleIosFlash() {
        Preview p = main_activity.getPreview();
        if (p == null || p.getCameraController() == null)
            return;
        String[] values = iosFlashChoices()[1];
        if (values.length < 2)
            return;
        String cur = p.getCurrentFlashValue();
        int idx = -1;
        for (int i = 0; i < values.length; i++)
            if (values[i].equals(cur))
                idx = i;
        setIosFlash(values[(idx + 1) % values.length]);
    }

    public int flashIconRes(String flashValue) {
        return resolveFlashIconRes(flashValue);
    }

    private int resolveFlashIconRes(String flashValue) {
        if (flashValue == null) return R.drawable.flash_off;
        String[] values = main_activity.getResources().getStringArray(R.array.flash_values);
        String[] icons = main_activity.getResources().getStringArray(R.array.flash_icons);
        for (int i = 0; i < values.length && i < icons.length; i++) {
            if (flashValue.equals(values[i])) {
                int resId = main_activity.getResources().getIdentifier(
                        icons[i], null, main_activity.getPackageName());
                if (resId != 0) return resId;
            }
        }
        return R.drawable.flash_off;
    }

    /** Syncs top-bar Flash / Lightning button visibility, icon, and active highlight. */
    public void updateOneUiFlashIcon() {
        ImageButton flashBtn = main_activity.findViewById(R.id.oneui_flash);
        if (flashBtn == null) return;
        List<String> supported = getFilteredFlashValues();
        Preview preview = main_activity.getPreview();
        boolean canShow = supported != null && supported.size() > 1
                && !inImmersiveMode() && show_gui_photo;
        if (!canShow) {
            flashBtn.setVisibility(View.GONE);
            View popover = main_activity.findViewById(R.id.oneui_flash_popover);
            if (popover != null) popover.setVisibility(View.GONE);
            return;
        }
        flashBtn.setVisibility(View.VISIBLE);
        String current = preview != null ? preview.getCurrentFlashValue() : "flash_off";
        flashBtn.setImageResource(resolveFlashIconRes(current));
        View popover = main_activity.findViewById(R.id.oneui_flash_popover);
        boolean popoverOpen = popover != null && popover.getVisibility() == View.VISIBLE;
        if (iosFlashChoices()[1].length < 2) {
            flashBtn.setVisibility(View.GONE);
            return;
        }
        LiquidGlass.applyCircle(flashBtn);
        flashBtn.setPadding(dp(9), dp(9), dp(9), dp(9));
        flashBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        flashBtn.setColorFilter(iosFlashLit(current) ? Color.rgb(255, 214, 10) : Color.WHITE);
    }

    /** Toggles the dedicated Flash / Lightning dropdown popover underneath the top-bar Flash button. */
    public void toggleOneUiFlashPopover() {
        LinearLayout popover = main_activity.findViewById(R.id.oneui_flash_popover);
        if (popover == null) return;
        if (popover.getVisibility() == View.VISIBLE) {
            closeOneUiFlashPopover();
            return;
        }
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null) return;
        List<String> supported = getFilteredFlashValues();
        if (supported == null || supported.size() <= 1) return;

        closePopup();
        closeOneUiVideoSizePopover();
        closeExposureUI();
        oneui_zoom_slider_expanded = false;
        syncZoomSliderVisibility();

        popover.removeAllViews();
        final String current = preview.getCurrentFlashValue();
        final int activeColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
        final int normalColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);
        final String[] values = main_activity.getResources().getStringArray(R.array.flash_values);
        final String[] entries = main_activity.getResources().getStringArray(R.array.flash_entries);

        for (int i = 0; i < supported.size(); i++) {
            final String fv = supported.get(i);
            final boolean selected = fv.equals(current);
            ImageButton item = new ImageButton(main_activity);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(39), dp(39));
            if (i > 0) ilp.leftMargin = dp(4);
            item.setLayoutParams(ilp);
            item.setBackground(null);
            item.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            item.setPadding(dp(9), dp(9), dp(9), dp(9));
            item.setImageResource(resolveFlashIconRes(fv));
            item.setColorFilter(selected ? activeColor : normalColor);
            String desc = fv;
            for (int k = 0; k < values.length && k < entries.length; k++) {
                if (fv.equals(values[k])) {
                    desc = entries[k];
                    break;
                }
            }
            item.setContentDescription(desc);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Preview p = main_activity.getPreview();
                    if (p != null) {
                        p.updateFlash(fv);
                    }
                    closeOneUiFlashPopover();
                    setPopupIcon();
                    destroyPopup();
                }
            });
            popover.addView(item);
        }

        popover.setVisibility(View.VISIBLE);
        popover.setAlpha(0f);
        popover.setTranslationY(-dp(8));
        popover.animate().alpha(1f).translationY(0f).setDuration(150)
                .setInterpolator(new DecelerateInterpolator()).start();
        updateOneUiFlashIcon();
    }

    /** Toggles the dedicated Video Size (720p / 1080p / 2K / 4K) & FPS popover under the top-left pill. */
    public void toggleOneUiVideoSizePopover() {
        LinearLayout popover = main_activity.findViewById(R.id.oneui_video_size_popover);
        if (popover == null) {
            return;
        }
        if (popover.getVisibility() == View.VISIBLE) {
            popover.setVisibility(View.GONE);
            return;
        }
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null || !preview.isVideo()
                || preview.isVideoRecording()) {
            return;
        }
        closePopup();
        closeOneUiFlashPopover();
        closeOneUiQuickDrawer();
        closeExposureUI();
        oneui_zoom_slider_expanded = false;
        syncZoomSliderVisibility();

        populateOneUiVideoSizePopover(popover);
        popover.setVisibility(View.VISIBLE);
        popover.setAlpha(0f);
        popover.setTranslationY(-dp(8));
        popover.animate().alpha(1f).translationY(0f).setDuration(150)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    private void populateOneUiVideoSizePopover(final LinearLayout popover) {
        popover.removeAllViews();
        final Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null || !preview.isVideo()) {
            return;
        }
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        final int activeColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
        final int normalColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);
        final int labelColor = ContextCompat.getColor(main_activity, R.color.oneui_text_secondary);

        // ---- Section 1: Video Resolution (720p, 1080p, 2K, 4K) ----
        List<String> allQualities = preview.getVideoQualityHander().getSupportedVideoQuality();
        String savedQuality = main_activity.getApplicationInterface().getVideoQualityPref();
        String currentQuality = (savedQuality != null && !savedQuality.isEmpty())
                ? savedQuality
                : preview.getVideoQualityHander().getCurrentVideoQuality();
        int currentHeight = 0;
        if (currentQuality != null && !currentQuality.isEmpty()) {
            try {
                android.media.CamcorderProfile curCp = preview.getCamcorderProfile(currentQuality);
                if (curCp != null) {
                    currentHeight = curCp.videoFrameHeight;
                }
            } catch (Throwable ignored) {
            }
        }
        if (currentHeight == 0) {
            try {
                net.sourceforge.opencamera.preview.VideoProfile curProf = preview.getVideoProfile();
                if (curProf != null) {
                    currentHeight = curProf.videoFrameHeight;
                }
            } catch (Throwable ignored) {
            }
        }

        final String[] resLabels = new String[] { "720p", "1080p", "2K", "4K" };
        final int[] resHeights = new int[] { 720, 1080, 1440, 2160 };
        final String[] matchedQualities = new String[resHeights.length];
        if (allQualities != null) {
            for (int r = 0; r < resHeights.length; r++) {
                int targetH = resHeights[r];
                int bestAspectDiff = Integer.MAX_VALUE;
                for (String q : allQualities) {
                    try {
                        android.media.CamcorderProfile cp = preview.getCamcorderProfile(q);
                        if (cp != null && cp.videoFrameHeight == targetH) {
                            // Prefer standard 16:9 width for each height bucket
                            int expectedW = (targetH * 16) / 9;
                            int diff = Math.abs(cp.videoFrameWidth - expectedW);
                            if (diff < bestAspectDiff) {
                                bestAspectDiff = diff;
                                matchedQualities[r] = q;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        TextView resHeader = new TextView(main_activity);
        resHeader.setText("RESOLUTION");
        resHeader.setTextColor(labelColor);
        resHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        resHeader.setLetterSpacing(0.06f);
        resHeader.setPadding(dp(2), 0, dp(2), dp(6));
        popover.addView(resHeader);

        LinearLayout resRow = new LinearLayout(main_activity);
        resRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int r = 0; r < resLabels.length; r++) {
            final String qualityValue = matchedQualities[r];
            if (qualityValue == null) {
                continue;
            }
            boolean selected = qualityValue.equals(currentQuality) || currentHeight == resHeights[r];
            TextView chip = createOneUiPopoverChip(resLabels[r], selected, activeColor, normalColor);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String key = PreferenceKeys.getVideoQualityPreferenceKey(
                            preview.getCameraId(),
                            main_activity.getApplicationInterface().getCameraIdSPhysicalPref(),
                            main_activity.getApplicationInterface().fpsIsHighSpeed());
                    prefs.edit().putString(key, qualityValue).apply();
                    main_activity.updateForSettings(true, "", true, false);
                    // Highlight the tapped chip immediately, then refresh once the camera has been
                    // reconfigured (setupCamera runs on a short postDelayed inside updateForSettings).
                    populateOneUiVideoSizePopover(popover);
                    popover.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            updateOneUiStatusPill();
                            if (popover.getVisibility() == View.VISIBLE) {
                                populateOneUiVideoSizePopover(popover);
                            }
                        }
                    }, 600);
                }
            });
            resRow.addView(chip);
        }
        popover.addView(resRow);

        // ---- Section 2: Frame Rate (Auto, 24, 30, 60) ----
        TextView fpsHeader = new TextView(main_activity);
        fpsHeader.setText("FPS");
        fpsHeader.setTextColor(labelColor);
        fpsHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        fpsHeader.setLetterSpacing(0.06f);
        fpsHeader.setPadding(dp(2), dp(10), dp(2), dp(6));
        popover.addView(fpsHeader);

        String currentFps = main_activity.getApplicationInterface().getVideoFPSPref();
        if (currentFps == null || currentFps.isEmpty()) {
            currentFps = "default";
        }
        final String[] fpsValues = new String[] { "default", "24", "30", "60" };
        final String[] fpsLabels = new String[] { "Auto", "24", "30", "60" };

        LinearLayout fpsRow = new LinearLayout(main_activity);
        fpsRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int f = 0; f < fpsValues.length; f++) {
            final String fpsVal = fpsValues[f];
            if (!"default".equals(fpsVal)) {
                List<String> supportedForFps = preview.getSupportedVideoQuality(fpsVal);
                if (supportedForFps == null || supportedForFps.isEmpty()) {
                    continue;
                }
            }
            boolean selected = fpsVal.equals(currentFps);
            TextView chip = createOneUiPopoverChip(fpsLabels[f], selected, activeColor, normalColor);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String key = PreferenceKeys.getVideoFPSPreferenceKey(
                            preview.getCameraId(),
                            main_activity.getApplicationInterface().getCameraIdSPhysicalPref());
                    prefs.edit().putString(key, fpsVal).apply();
                    main_activity.updateForSettings(true, "", true, false);
                    updateOneUiStatusPill();
                    populateOneUiVideoSizePopover(popover);
                }
            });
            fpsRow.addView(chip);
        }
        popover.addView(fpsRow);
    }

    private TextView createOneUiPopoverChip(String label, boolean selected, int activeColor, int normalColor) {
        TextView chip = new TextView(main_activity);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        lp.setMargins(dp(2), 0, dp(4), 0);
        chip.setLayoutParams(lp);
        chip.setMinWidth(dp(48));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(10), 0, dp(10), 0);
        chip.setText(label);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.0f);
        chip.setFontFeatureSettings("tnum");
        chip.setTypeface(null, Typeface.NORMAL);
        chip.setTextColor(selected ? activeColor : normalColor);
        chip.setBackgroundResource(selected
                ? R.drawable.oneui_popup_option_selected
                : R.drawable.oneui_popup_option_normal);
        return chip;
    }

    /** Populates clean 1-tap physical-lens zoom presets (0.6 · 1 · 2 · 3 · 5 · 10 · 20 · 50 · 100). */
    public void updateZoomPresets() {
        android.widget.HorizontalScrollView scroll = main_activity.findViewById(R.id.oneui_zoom_pill_scroll);
        LinearLayout pill = main_activity.findViewById(R.id.oneui_zoom_pill);
        if (pill == null || scroll == null) {
            return;
        }
        final Preview preview = main_activity.getPreview();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        boolean showZoom = prefs.getBoolean(PreferenceKeys.ShowZoomSliderControlsPreferenceKey, true);
        if (preview == null || !showZoom || inImmersiveMode()
                || !(show_gui_photo && show_gui_video)) {
            scroll.setVisibility(View.GONE);
            configureVivoDial(false);
            return;
        }
        if (preview.getCameraController() == null) {
            return;
        }

        final int curCamId = preview.getCameraId();
        // Apply pending sensor zoom once the newly selected physical lens finishes opening
        if (oneui_pending_zoom_ratio > 0f && curCamId == oneui_pending_zoom_cam_id
                && preview.supportsZoom() && preview.getMaxZoom() > 0) {
            float targetSensorZoom = oneui_pending_zoom_ratio;
            oneui_pending_zoom_ratio = -1f;
            oneui_pending_zoom_cam_id = -1;
            int idx = findClosestZoomIndex(preview, preview.getMaxZoom(), targetSensorZoom);
            preview.zoomTo(idx, false, false);
        }

        net.sourceforge.opencamera.cameracontroller.CameraControllerManager camMgr = preview.getCameraControllerManager();
        boolean isBackCam = (camMgr.getFacing(curCamId) == CameraController.Facing.FACING_BACK);
        List<Integer> backCamIds = new ArrayList<>();
        if (isBackCam && camMgr instanceof net.sourceforge.opencamera.cameracontroller.CameraControllerManager2) {
            int nCams = camMgr.getNumberOfCameras();
            for (int i = 0; i < nCams; i++) {
                if (camMgr.getFacing(i) == CameraController.Facing.FACING_BACK) {
                    backCamIds.add(i);
                }
            }
        }

        if (backCamIds.size() >= 2) {
            scroll.setVisibility(View.GONE); // replaced by VivoZoomDialView
            configureVivoDial(true);
            View switchMultiCam = main_activity.findViewById(R.id.switch_multi_camera);
            if (switchMultiCam != null) {
                switchMultiCam.setVisibility(View.GONE);
            }
            final net.sourceforge.opencamera.cameracontroller.CameraControllerManager2 mgr2 =
                    (net.sourceforge.opencamera.cameracontroller.CameraControllerManager2) camMgr;

            // Identify physical Ultrawide (.6x), Main (1x), and Telephoto (3x) back cameras
            int mainCamId = backCamIds.get(0);
            float mainEqFl = mgr2.getEquivalentFocalLength35mm(mainCamId);
            if (mainEqFl <= 0f) mainEqFl = 24.0f;
            int ultraCamId = -1;
            int teleCamId = -1;
            float teleBaseRatio = 3.0f;
            for (int cid : backCamIds) {
                float fl = mgr2.getEquivalentFocalLength35mm(cid);
                float r = (fl > 0f) ? (fl / mainEqFl) : 1.0f;
                if (r < 0.78f) {
                    ultraCamId = cid;
                } else if (r > 1.8f) {
                    teleCamId = cid;
                    teleBaseRatio = Math.round(r);
                }
            }

            // Track base optical ratio of whichever physical lens is currently open
            if (curCamId == ultraCamId) {
                oneui_current_lens_base_ratio = 0.6f;
            } else if (curCamId == teleCamId) {
                oneui_current_lens_base_ratio = teleBaseRatio;
            } else {
                oneui_current_lens_base_ratio = 1.0f;
            }
            // Remember physical lens ids for the Vivo/ZEISS zoom dial preset mapping.
            oneui_ultra_cam_id = ultraCamId;
            oneui_main_cam_id = mainCamId;
            oneui_tele_cam_id = teleCamId;
            oneui_tele_base_ratio = teleBaseRatio;
            setVivoDialRange(ultraCamId >= 0 ? 0.6f : 1.0f, teleCamId >= 0 ? VIVO_MAX_ZOOM : 10.0f);

            if (!oneui_optical_lens_mode || oneui_zoom_chips.isEmpty()) {
                oneui_optical_lens_mode = true;
                oneui_cached_camera_id = curCamId;
                oneui_last_selected_chip_index = -1;
                oneui_zoom_chips.clear();
                oneui_zoom_chip_ratios.clear();
                oneui_zoom_chip_indices.clear();
                oneui_optical_lens_cam_ids.clear();
                oneui_preset_sensor_zooms.clear();
                pill.removeAllViews();

                final float[] presets = new float[] { 0.6f, 1.0f, 2.0f, 3.0f, 5.0f, 10.0f, 20.0f, 50.0f };
                for (final float effRatio : presets) {
                    final int targetCamId;
                    final float baseOptical;
                    if (effRatio < 0.9f) {
                        if (ultraCamId < 0) continue;
                        targetCamId = ultraCamId;
                        baseOptical = 0.6f;
                    } else if (effRatio < teleBaseRatio - 0.1f || teleCamId < 0) {
                        targetCamId = mainCamId;
                        baseOptical = 1.0f;
                    } else {
                        targetCamId = teleCamId;
                        baseOptical = teleBaseRatio;
                    }
                    final float sensorZoom = Math.max(1.0f, effRatio / baseOptical);

                    TextView chip = new TextView(main_activity);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30));
                    clp.setMargins(dp(2), 0, dp(2), 0);
                    chip.setLayoutParams(clp);
                    chip.setMinWidth(dp(38));
                    chip.setPadding(dp(6), 0, dp(6), 0);
                    chip.setGravity(Gravity.CENTER);
                    chip.setSingleLine(true);
                    chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                    chip.setFontFeatureSettings("tnum");
                    chip.setText(formatZoomLabel(effRatio, false));
                    chip.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            if (preview.getCameraController() == null || preview.isOpeningCamera()) {
                                return;
                            }
                            oneui_selected_effective_zoom = effRatio;
                            if (preview.getCameraId() == targetCamId) {
                                float extraScale = 1.0f;
                                if (preview.supportsZoom() && preview.getMaxZoom() > 0) {
                                    float hwMax = preview.getMaxZoomRatio();
                                    float hwTarget = Math.min(hwMax, sensorZoom);
                                    int idx = findClosestZoomIndex(preview, preview.getMaxZoom(), hwTarget);
                                    animateZoomToIndex(preview, idx);
                                    if (sensorZoom > hwMax * 1.05f) {
                                        extraScale = Math.min(2.5f, sensorZoom / hwMax);
                                    }
                                }
                                applyExtraPreviewZoomScale(preview, extraScale);
                                updateZoomPresetSelection(effRatio);
                            } else if (preview.canSwitchCamera()) {
                                cancelSmoothZoomAnimator();
                                main_activity.closePopup();
                                boolean zoomingIn = (effRatio > oneui_current_lens_base_ratio);
                                startLensSwitchTransition(preview, zoomingIn);
                                applyExtraPreviewZoomScale(preview, 1.0f);
                                oneui_pending_zoom_cam_id = targetCamId;
                                oneui_pending_zoom_ratio = sensorZoom;
                                updateZoomPresetSelection(effRatio);
                                main_activity.userSwitchToOpticalLens(targetCamId);
                            }
                        }
                    });
                    pill.addView(chip);
                    oneui_zoom_chips.add(chip);
                    oneui_zoom_chip_ratios.add(effRatio);
                    oneui_zoom_chip_indices.add(0);
                    oneui_optical_lens_cam_ids.add(targetCamId);
                    oneui_preset_sensor_zooms.add(sensorZoom);
                }
            }
            // Apply matching extra preview zoom scale if user selected 50x beyond 30x hardware cap
            float hwMaxCur = preview.supportsZoom() ? preview.getMaxZoomRatio() : 1.0f;
            float desiredSensor = oneui_selected_effective_zoom / Math.max(0.5f, oneui_current_lens_base_ratio);
            float extraScale = (desiredSensor > hwMaxCur * 1.05f) ? Math.min(2.5f, desiredSensor / hwMaxCur) : 1.0f;
            applyExtraPreviewZoomScale(preview, extraScale);

            // Keep selected highlight aligned with user's tapped preset:
            // - While a lens switch is still in flight (oneui_pending_zoom_cam_id >= 0), keep the tapped preset!
            // - Once switched, only allow selected > curEff when on 50x (hardware Tele maxed at ~30x).
            if (oneui_pending_zoom_cam_id >= 0 && curCamId != oneui_pending_zoom_cam_id) {
                updateZoomPresetSelection(oneui_selected_effective_zoom);
            } else {
                float curEff = getEffectiveZoomRatio();
                boolean isExtraTeleZoom = (oneui_selected_effective_zoom > curEff * 1.15f
                        && preview.supportsZoom() && preview.getZoomRatio() >= 9.5f);
                if (Math.abs(oneui_selected_effective_zoom - curEff) < 0.25f || isExtraTeleZoom) {
                    updateZoomPresetSelection(oneui_selected_effective_zoom);
                } else {
                    oneui_selected_effective_zoom = curEff;
                    updateZoomPresetSelection(curEff);
                }
            }
            syncVivoDialCurrent();
            return;
        }

        // Front / single-lens camera fallback: standard 1-tap preset chips
        applyExtraPreviewZoomScale(preview, 1.0f);
        if (!preview.supportsZoom() || preview.getMaxZoom() <= 0) {
            scroll.setVisibility(View.GONE);
            return;
        }
        int maxZoom = preview.getMaxZoom();
        float minRatio = preview.getMinZoomRatio();
        float maxRatio = preview.getMaxZoomRatio();
        scroll.setVisibility(View.GONE); // replaced by VivoZoomDialView
        oneui_ultra_cam_id = -1;
        oneui_main_cam_id = -1;
        oneui_tele_cam_id = -1;
        oneui_current_lens_base_ratio = 1.0f;
        if (oneui_optical_lens_mode || oneui_cached_camera_id != curCamId || maxZoom != oneui_cached_zoom_max
                || Math.abs(minRatio - oneui_cached_min_zoom_ratio) > 0.01f
                || oneui_zoom_chips.isEmpty()) {
            oneui_optical_lens_mode = false;
            oneui_cached_camera_id = curCamId;
            oneui_last_selected_chip_index = -1;
            oneui_cached_zoom_max = maxZoom;
            oneui_cached_min_zoom_ratio = minRatio;
            oneui_zoom_chips.clear();
            oneui_zoom_chip_ratios.clear();
            oneui_zoom_chip_indices.clear();
            oneui_optical_lens_cam_ids.clear();
            oneui_preset_sensor_zooms.clear();
            pill.removeAllViews();

            final float[] presets = new float[] { 0.6f, 1.0f, 2.0f, 3.0f, 5.0f, 10.0f };
            int lastIndex = -1;
            for (final float target : presets) {
                if (target < minRatio - 0.05f || target > maxRatio + 0.05f) continue;
                int bestIdx = findClosestZoomIndex(preview, maxZoom, target);
                if (bestIdx == lastIndex) continue;
                lastIndex = bestIdx;
                final int zoomIndex = bestIdx;
                TextView chip = new TextView(main_activity);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, dp(30));
                clp.setMargins(dp(2), 0, dp(2), 0);
                chip.setLayoutParams(clp);
                chip.setMinWidth(dp(34));
                chip.setPadding(dp(7), 0, dp(7), 0);
                chip.setGravity(Gravity.CENTER);
                chip.setSingleLine(true);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                chip.setFontFeatureSettings("tnum");
                chip.setText(formatZoomLabel(target, false));
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (preview.getCameraController() == null) return;
                        oneui_selected_effective_zoom = target;
                        preview.zoomTo(zoomIndex, false, true);
                        updateZoomPresetSelection(target);
                    }
                });
                pill.addView(chip);
                oneui_zoom_chips.add(chip);
                oneui_zoom_chip_ratios.add(target);
                oneui_zoom_chip_indices.add(zoomIndex);
            }
        }
        configureVivoDial(true);
        setVivoDialRange(minRatio, maxRatio);
        syncVivoDialCurrent();
        updateZoomPresetSelection();
    }

    private void configureVivoDial(boolean visible) {
        final VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial == null) return;
        if (!vivo_dial_listener_set) {
            vivo_dial_listener_set = true;
            dial.setListener(new VivoZoomDialView.Listener() {
                @Override
                public void onPreset(float effRatio) {
                    vivoZoomPreset(effRatio);
                }

                @Override
                public void onDrag(float effRatio) {
                    vivoZoomDrag(effRatio);
                }

                @Override
                public void onExpandedChanged(boolean expanded) {
                    // EV and the 4-dot button sit on the same row as the dial: hide them while it is open.
                    for (int id : new int[]{R.id.exposure, R.id.oneui_quick_drawer_toggle}) {
                        View v = main_activity.findViewById(id);
                        if (v == null) continue;
                        v.animate().cancel();
                        v.animate().alpha(expanded ? 0f : 1f).setDuration(180).start();
                        v.setEnabled(!expanded);
                    }
                }
            });
            dial.setPresets(new float[]{0.6f, 1.0f, 2.0f, 3.0f, 5.0f, 10.0f, 20.0f, 50.0f},
                    new String[]{"15", "23", "46", "73", "", "243", "", ""});
            dial.setPillPresets(new float[]{0.6f, 1.0f, 3.0f, 5.0f});
            dial.setZoomBounds(0.6f, VIVO_MAX_ZOOM);
        }
        dial.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) syncVivoDialCurrent();
    }

    private static final float VIVO_MAX_ZOOM = 50.0f;

    // Portrait mode: effective zoom (all lenses) is limited to 5x.
    private static final float PORTRAIT_MAX_ZOOM = 5.0f;
    private float vivo_dial_min = 0.6f, vivo_dial_max = VIVO_MAX_ZOOM;

    private boolean portraitZoomCapActive() {
        Preview preview = main_activity.getPreview();
        return preview != null && !preview.isVideo()
                && PreferenceManager.getDefaultSharedPreferences(main_activity)
                        .getBoolean(PreferenceKeys.PortraitBokeh3DPreferenceKey, false);
    }

    private float capPortraitZoom(float effRatio) {
        return portraitZoomCapActive() ? Math.min(effRatio, PORTRAIT_MAX_ZOOM) : effRatio;
    }

    private void setVivoDialRange(float min, float max) {
        vivo_dial_min = min;
        vivo_dial_max = max;
        final VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null) dial.setZoomBounds(min, portraitZoomCapActive() ? Math.min(max, PORTRAIT_MAX_ZOOM) : max);
    }

    /**
     * Applies (or lifts) the Portrait 5x zoom limit: dial range, pinch/zoomTo sensor cap for the lens
     * that is open, and zooms back to 5x if the current zoom is above it.
     */
    public void applyPortraitZoomCap() {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null) return;
        final boolean active = portraitZoomCapActive();
        final float base = oneui_optical_lens_mode ? Math.max(0.5f, oneui_current_lens_base_ratio) : 1.0f;
        preview.setZoomRatioCap(active ? Math.max(1.0f, PORTRAIT_MAX_ZOOM / base) : 0.0f);
        setVivoDialRange(vivo_dial_min, vivo_dial_max);
        if (active && (getEffectiveZoomRatio() > PORTRAIT_MAX_ZOOM + 0.02f
                || oneui_selected_effective_zoom > PORTRAIT_MAX_ZOOM + 0.02f)) {
            vivoZoomPreset(PORTRAIT_MAX_ZOOM);
        }
        syncVivoDialCurrent();
    }

    /** Physical lens for an effective zoom: [0]=camera id, [1]=its base optical ratio. */
    private float[] vivoLensFor(float effRatio) {
        if (effRatio < 0.98f && oneui_ultra_cam_id >= 0) {
            return new float[]{oneui_ultra_cam_id, 0.6f};
        }
        if (oneui_tele_cam_id >= 0 && effRatio >= oneui_tele_base_ratio - 0.02f) {
            return new float[]{oneui_tele_cam_id, oneui_tele_base_ratio};
        }
        return new float[]{oneui_main_cam_id, 1.0f};
    }

    private void syncVivoDialCurrent() {
        final VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null) dial.setCurrentRatio(getEffectiveZoomRatio());
    }

    /** Vivo/ZEISS dial preset selection (mirrors the legacy chip tap incl. physical lens switch). */
    private void vivoZoomPreset(float effRatio) {
        effRatio = capPortraitZoom(effRatio);
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null || preview.isOpeningCamera()) {
            return;
        }
        oneui_selected_effective_zoom = effRatio;
        if (oneui_optical_lens_mode) {
            float[] lens = vivoLensFor(effRatio);
            int targetCamId = (int) lens[0];
            float baseOptical = lens[1];
            if (targetCamId < 0) return;
            final float sensorZoom = Math.max(1.0f, effRatio / baseOptical);
            if (preview.getCameraId() == targetCamId) {
                float extraScale = 1.0f;
                if (preview.supportsZoom() && preview.getMaxZoom() > 0) {
                    float hwMax = preview.getMaxZoomRatio();
                    float hwTarget = Math.min(hwMax, sensorZoom);
                    int idx = findClosestZoomIndex(preview, preview.getMaxZoom(), hwTarget);
                    animateZoomToIndex(preview, idx);
                    if (sensorZoom > hwMax * 1.05f) {
                        extraScale = Math.min(2.5f, sensorZoom / hwMax);
                    }
                }
                applyExtraPreviewZoomScale(preview, extraScale);
                updateZoomPresetSelection(effRatio);
            } else if (preview.canSwitchCamera()) {
                cancelSmoothZoomAnimator();
                main_activity.closePopup();
                boolean zoomingIn = (effRatio > oneui_current_lens_base_ratio);
                startLensSwitchTransition(preview, zoomingIn);
                applyExtraPreviewZoomScale(preview, 1.0f);
                oneui_pending_zoom_cam_id = targetCamId;
                oneui_pending_zoom_ratio = sensorZoom;
                updateZoomPresetSelection(effRatio);
                main_activity.userSwitchToOpticalLens(targetCamId);
            }
        } else if (preview.supportsZoom() && preview.getMaxZoom() > 0) {
            int idx = findClosestZoomIndex(preview, preview.getMaxZoom(), effRatio);
            animateZoomToIndex(preview, idx);
            updateZoomPresetSelection(effRatio);
        }
    }

    /**
     * Continuous zoom from dragging the dial over the full 0.6x..50x range. The physical lens follows
     * the zoom value: ultra-wide below 1x, main from 1x, telephoto from its base ratio (3x); beyond the
     * telephoto's hardware maximum the preview is additionally scaled (as for the 50x preset).
     */
    private void vivoZoomDrag(float effRatio) {
        effRatio = capPortraitZoom(effRatio);
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null) {
            return;
        }
        oneui_selected_effective_zoom = effRatio;
        if (!oneui_optical_lens_mode) {
            if (!preview.supportsZoom()) return;
            int idx = findClosestZoomIndex(preview, preview.getMaxZoom(), effRatio);
            preview.zoomTo(idx, false, false);
            return;
        }
        float[] lens = vivoLensFor(effRatio);
        int targetCamId = (int) lens[0];
        float base = lens[1];
        if (targetCamId < 0) return;
        float sensorZoom = Math.max(1.0f, effRatio / base);

        boolean switching = oneui_pending_zoom_cam_id >= 0 || preview.isOpeningCamera();
        if (preview.getCameraId() != targetCamId) {
            if (switching) {
                // A lens switch is already in flight: just retarget the zoom it will apply on open.
                if (oneui_pending_zoom_cam_id == targetCamId) {
                    oneui_pending_zoom_ratio = sensorZoom;
                }
                return;
            }
            if (!preview.canSwitchCamera()) return;
            cancelSmoothZoomAnimator();
            main_activity.closePopup();
            boolean zoomingIn = (effRatio > oneui_current_lens_base_ratio);
            startLensSwitchTransition(preview, zoomingIn);
            applyExtraPreviewZoomScale(preview, 1.0f);
            oneui_pending_zoom_cam_id = targetCamId;
            oneui_pending_zoom_ratio = sensorZoom;
            main_activity.userSwitchToOpticalLens(targetCamId);
            return;
        }
        if (switching || !preview.supportsZoom() || preview.getMaxZoom() <= 0) {
            return;
        }
        cancelSmoothZoomAnimator();
        float hwMax = preview.getMaxZoomRatio();
        int idx = findClosestZoomIndex(preview, preview.getMaxZoom(), Math.min(hwMax, sensorZoom));
        preview.zoomTo(idx, false, false);
        float extraScale = (sensorZoom > hwMax * 1.02f) ? Math.min(2.5f, sensorZoom / hwMax) : 1.0f;
        applyExtraPreviewZoomScale(preview, extraScale);
    }

    private ValueAnimator oneui_zoom_animator = null;
    private final Runnable oneui_lens_cover_timeout_runnable = new Runnable() {
        @Override
        public void run() {
            finishLensSwitchTransition();
        }
    };

    private void cancelSmoothZoomAnimator() {
        if (oneui_zoom_animator != null) {
            oneui_zoom_animator.cancel();
            oneui_zoom_animator = null;
        }
    }

    private void animateZoomToIndex(final Preview preview, final int targetIndex) {
        cancelSmoothZoomAnimator();
        if (preview == null || preview.getCameraController() == null || !preview.supportsZoom()) {
            return;
        }
        int startIndex = preview.getCameraController().getZoom();
        if (Math.abs(targetIndex - startIndex) <= 1) {
            preview.zoomTo(targetIndex, false, true);
            return;
        }
        final int targetCamId = preview.getCameraId();
        oneui_zoom_animator = ValueAnimator.ofInt(startIndex, targetIndex);
        oneui_zoom_animator.setDuration(160);
        oneui_zoom_animator.setInterpolator(new DecelerateInterpolator());
        oneui_zoom_animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            private int lastApplied = Integer.MIN_VALUE;

            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (preview.getCameraController() == null || preview.isOpeningCamera()
                        || preview.getCameraId() != targetCamId) {
                    animation.cancel();
                    return;
                }
                int val = (Integer) animation.getAnimatedValue();
                if (val != lastApplied) {
                    lastApplied = val;
                    preview.zoomTo(val, false, true);
                }
            }
        });
        oneui_zoom_animator.start();
    }

    private void startLensSwitchTransition(Preview preview, boolean zoomingIn) {
        final ImageView cover = main_activity.findViewById(R.id.oneui_lens_transition_cover);
        if (cover == null || preview == null || !(preview.getView() instanceof android.view.TextureView)) {
            return;
        }
        try {
            android.view.TextureView tv = (android.view.TextureView) preview.getView();
            int w = tv.getWidth();
            int h = tv.getHeight();
            if (w <= 0 || h <= 0) return;
            Bitmap snap = tv.getBitmap(Math.max(1, w / 4), Math.max(1, h / 4));
            if (snap == null) return;
            oneui_top_toast_handler.removeCallbacks(oneui_lens_cover_timeout_runnable);
            cover.animate().cancel();
            cover.setImageBitmap(snap);
            cover.setAlpha(1f);
            cover.setScaleX(1f);
            cover.setScaleY(1f);
            cover.setVisibility(View.VISIBLE);
            float endScale = zoomingIn ? 1.04f : 0.96f;
            cover.animate().scaleX(endScale).scaleY(endScale).setDuration(220)
                    .setInterpolator(new DecelerateInterpolator()).start();
            // Safety fallback: ensure cover always fades away even if camera callback delays
            oneui_top_toast_handler.postDelayed(oneui_lens_cover_timeout_runnable, 900);
        } catch (Throwable ignored) {
        }
    }

    private void finishLensSwitchTransition() {
        oneui_top_toast_handler.removeCallbacks(oneui_lens_cover_timeout_runnable);
        final ImageView cover = main_activity.findViewById(R.id.oneui_lens_transition_cover);
        if (cover == null || cover.getVisibility() != View.VISIBLE) {
            return;
        }
        cover.animate().cancel();
        cover.animate().alpha(0f).setDuration(180).setInterpolator(new DecelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        cover.setVisibility(View.GONE);
                        cover.setImageDrawable(null);
                        cover.setScaleX(1f);
                        cover.setScaleY(1f);
                    }
                }).start();
    }

    private void applyExtraPreviewZoomScale(Preview preview, float scale) {
        if (preview == null || preview.getView() == null) return;
        View pv = preview.getView();
        float clamped = Math.max(1.0f, Math.min(2.5f, scale));
        if (Math.abs(pv.getScaleX() - clamped) > 0.01f) {
            pv.animate().scaleX(clamped).scaleY(clamped).setDuration(140).start();
        }
    }

    private static int findClosestZoomIndex(Preview preview, int maxZoom, float targetRatio) {
        int best = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i <= maxZoom; i++) {
            float diff = Math.abs(preview.getZoomRatio(i) - targetRatio);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    private static String formatZoomLabel(float ratio, boolean active) {
        String s;
        if (ratio >= 9.95f || Math.abs(ratio - Math.round(ratio)) < 0.08f) {
            s = String.valueOf(Math.round(ratio));
        } else {
            s = String.format(java.util.Locale.US, "%.1f", ratio);
        }
        return active ? (s + "x") : s;
    }

    private int oneui_last_selected_chip_index = -1;

    private void updateZoomPresetSelection() {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null) {
            return;
        }
        // Keep highlight locked on user's tapped chip during smooth zoom animation or optical lens switch
        if ((oneui_zoom_animator != null && oneui_zoom_animator.isRunning())
                || oneui_pending_zoom_cam_id >= 0) {
            updateZoomPresetSelection(oneui_selected_effective_zoom);
            return;
        }
        if (oneui_optical_lens_mode) {
            float curEff = getEffectiveZoomRatio();
            boolean isExtraTeleZoom = (oneui_selected_effective_zoom > curEff * 1.15f
                    && preview.supportsZoom() && preview.getZoomRatio() >= 9.5f);
            updateZoomPresetSelection(isExtraTeleZoom ? oneui_selected_effective_zoom : curEff);
        } else {
            updateZoomPresetSelection(preview.getZoomRatio());
        }
    }

    private void updateZoomPresetSelection(float curRatio) {
        final VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null) dial.setCurrentRatio(curRatio);
        if (oneui_zoom_chips.isEmpty()) {
            return;
        }
        int activeColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
        int normalColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);
        int bestChip = 0;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < oneui_zoom_chip_ratios.size(); i++) {
            float diff = Math.abs(oneui_zoom_chip_ratios.get(i) - curRatio);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestChip = i;
            }
        }
        if (bestChip == oneui_last_selected_chip_index) {
            return;
        }
        oneui_last_selected_chip_index = bestChip;
        for (int i = 0; i < oneui_zoom_chips.size(); i++) {
            TextView chip = oneui_zoom_chips.get(i);
            boolean isSelected = (i == bestChip);
            chip.setBackgroundResource(isSelected ? R.drawable.oneui_zoom_chip_selected : 0);
            chip.setTextColor(isSelected ? activeColor : normalColor);
            chip.setTypeface(null, isSelected ? Typeface.BOLD : Typeface.NORMAL);
            chip.setText(formatZoomLabel(oneui_zoom_chip_ratios.get(i), isSelected));
        }
        final android.widget.HorizontalScrollView scroll = main_activity.findViewById(R.id.oneui_zoom_pill_scroll);
        final TextView activeChip = oneui_zoom_chips.get(bestChip);
        if (scroll != null && activeChip != null) {
            scroll.post(new Runnable() {
                @Override
                public void run() {
                    int targetX = activeChip.getLeft() - (scroll.getWidth() - activeChip.getWidth()) / 2;
                    scroll.smoothScrollTo(Math.max(0, targetX), 0);
                }
            });
        }
    }

    private void toggleOneUiQuickDrawer() {
        if (oneui_quick_drawer_open) {
            closeOneUiQuickDrawer();
        } else {
            closePopup();
            closeExposureUI();
            oneui_zoom_slider_expanded = false;
            oneui_quick_drawer_open = true;
            View drawer = main_activity.findViewById(R.id.oneui_quick_drawer);
            if (drawer != null) {
                drawer.setVisibility(View.VISIBLE);
                drawer.setAlpha(0f);
                drawer.setTranslationY(dp(10));
                drawer.animate().alpha(1f).translationY(0f).setDuration(180)
                        .setInterpolator(new DecelerateInterpolator()).start();
            }
            updateOneUiQuickDrawerToggle();
            syncZoomSliderVisibility();
        }
    }

    public void closeOneUiQuickDrawer() {
        if (!oneui_quick_drawer_open) {
            return;
        }
        oneui_quick_drawer_open = false;
        View drawer = main_activity.findViewById(R.id.oneui_quick_drawer);
        if (drawer != null) {
            drawer.setVisibility(View.GONE);
        }
        updateOneUiQuickDrawerToggle();
        syncZoomSliderVisibility();
    }

    private void updateOneUiQuickDrawerToggle() {
        ImageButton toggle = main_activity.findViewById(R.id.oneui_quick_drawer_toggle);
        if (toggle == null) {
            return;
        }
        View drawer = main_activity.findViewById(R.id.oneui_quick_drawer);
        if (drawer != null) {
            drawer.setVisibility(View.GONE);
        }
        oneui_quick_drawer_open = false;

        if (inImmersiveMode() || !show_gui_photo || iosChromeActive()) {
            toggle.setVisibility(View.GONE);
            applyIosPhotoChrome();
            return;
        }
        toggle.setVisibility(View.VISIBLE);
        if (popupIsOpen()) {
            toggle.setImageResource(R.drawable.oneui_ic_close);
        } else {
            toggle.setImageResource(R.drawable.oneui_ic_quick_dots);
        }
        LiquidGlass.applyCircle(toggle);
    }

    private void syncZoomSliderVisibility() {
        // Zoom is controlled cleanly via 1-tap preset chips (0.6..100); keep legacy slider hidden.
        View zoomSeek = main_activity.findViewById(R.id.zoom_seekbar);
        if (zoomSeek != null) {
            zoomSeek.setVisibility(View.GONE);
        }
        syncFocusSliderPosition();
    }

    /** Manual focus slider lives vertically on the right edge (up/down), clear of the zoom dial. */
    public void syncFocusSliderPosition() {
        View focusSeek = main_activity.findViewById(R.id.focus_seekbar);
        if (focusSeek == null) {
            return;
        }
        placeManualFocusSeekbarVertical(focusSeek);
    }

    private void placeManualFocusSeekbarVertical(View focusSeek) {
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) focusSeek.getLayoutParams();
        clearRelativeRules(lp);
        // Slim iOS-style capsule: 210dp long, 34dp thick, 10dp in from the preview's right edge.
        final int len = dp(210);
        final int thick = dp(34);
        lp.width = len;
        lp.height = thick;
        lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT, RelativeLayout.TRUE);
        lp.addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE);
        lp.setMargins(0, 0, 0, 0);
        focusSeek.setLayoutParams(lp);
        focusSeek.setPadding(dp(17), 0, dp(17), 0);
        // Rotate 90° so the horizontal SeekBar becomes a vertical (up/down) slider; after rotation
        // its visual right edge sits (len - thick) / 2 left of the parent edge, so shift it back.
        focusSeek.setRotation(90.0f);
        focusSeek.setTranslationX((len - thick) / 2f - dp(10));
        // Center vertically on the preview area (between its top and bottom), not the whole screen.
        int dy = 0;
        View preview = main_activity.findViewById(R.id.preview);
        View parent = (View) focusSeek.getParent();
        if (preview != null && parent != null) {
            int pTop = preview.getTop();
            int pBottom = preview.getBottom();
            int parentH = parent.getHeight();
            if (pBottom > pTop && parentH > 0) {
                // centre at 35% of the (4:3) preview height so it stays clear of the PRO panel
                int ph43 = Math.min(pBottom - pTop, Math.round(preview.getWidth() * 4f / 3f));
                dy = pTop + Math.round(ph43 * 0.35f) - parentH / 2;
            }
        }
        focusSeek.setTranslationY(dy);
    }

    private boolean mode_row_retry_pending = false;

    /**
     * Centres the Photo/Video/Pro mode bar vertically in the gap between the preview's bottom edge
     * and the shutter's top edge, and keeps the 4-dot options button on the right at the same level.
     */
    private void layoutModeRowBetweenPreviewAndShutter(View modeBar, View quickToggle,
            int sideMargin, int fallbackContextBottom, int ui_rotation) {
        if (modeBar == null) {
            return;
        }
        bottom_row_ui_rotation = ui_rotation;
        View preview = main_activity.findViewById(R.id.preview);
        View shutter = main_activity.findViewById(R.id.take_photo);
        View parent = (View) modeBar.getParent();
        int pb = preview != null ? preview.getBottom() : 0;
        int st = shutter != null ? shutter.getTop() : 0;
        int pH = parent != null ? parent.getHeight() : 0;
        boolean measured = preview != null && shutter != null && parent != null
                && pb > 0 && st > 0 && pH > 0;
        if (!measured) {
            // Fallback until measured: stack above the shutter, then retry once laid out.
            applyModeBarAboveShutter(modeBar, ui_rotation);
            applyBottomControlRow(false, ui_rotation);
            if (parent != null && !mode_row_retry_pending) {
                mode_row_retry_pending = true;
                parent.post(new Runnable() {
                    @Override
                    public void run() {
                        mode_row_retry_pending = false;
                        layoutModeRowBetweenPreviewAndShutter(modeBar, quickToggle,
                                sideMargin, fallbackContextBottom, ui_rotation);
                    }
                });
            }
            return;
        }
        mode_row_retry_pending = false;
        int mbH = modeBar.getHeight() > 0 ? modeBar.getHeight() : dp(38);
        // The mode bar sits at the SAME height in every mode: centred in the gap between the
        // shutter and where a 4:3 (Photo) preview ends, whatever the current preview aspect is.
        int pb43 = preview.getTop() + Math.round(preview.getWidth() * 4f / 3f);
        int centerY = (Math.min(pb43, st - mbH) + st) / 2;
        int mbTop = Math.max(0, centerY - mbH / 2);
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) modeBar.getLayoutParams();
        clearRelativeRules(lp);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
        lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
        lp.setMargins(0, mbTop, 0, 0);
        modeBar.setLayoutParams(lp);
        setViewRotation(modeBar, ui_rotation);
        // EV / zoom / 4-dot row: on the preview's bottom edge when that is above the mode bar
        // (Photo), otherwise (Video 16:9, preview runs into the controls) directly above the mode bar.
        // The EV / zoom / 4-dot row also sits at the SAME height in every mode: where a 4:3 (Photo)
        // preview ends, i.e. exactly as in Photo, even when the Video preview is taller. Placed as an
        // explicit distance from the parent bottom (an ABOVE rule on the mode bar resolved wrongly).
        int rowBottomY = Math.min(pb43, mbTop - dp(4));
        bottom_row_offset_px = Math.max(0, pH - rowBottomY);
        applyBottomControlRow(true, ui_rotation);
        ensurePreviewBottomListener();
    }

    private int bottom_row_ui_rotation = 0;
    private int bottom_row_offset_px = 0; // parent bottom -> mode bar top
    private boolean bottom_row_above_mode_bar = false;
    private boolean preview_bottom_listener_set = false;

    private void applyModeBarAboveShutter(View modeBar, int ui_rotation) {
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) modeBar.getLayoutParams();
        clearRelativeRules(lp);
        lp.addRule(RelativeLayout.ABOVE, R.id.take_photo);
        lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
        lp.setMargins(0, 0, 0, dp(10));
        modeBar.setLayoutParams(lp);
        setViewRotation(modeBar, ui_rotation);
    }

    /**
     * Places EV (left), the zoom dial (centre) and the 4-dot button (right) on one row: either on the
     * preview's bottom edge, or directly above the Photo/Video/Pro bar when the preview is too tall.
     * The 34dp side icons are centred on the 58dp collapsed zoom band (centre 29dp above its bottom).
     */
    private void applyBottomControlRow(boolean aboveModeBar, int ui_rotation) {
        bottom_row_above_mode_bar = aboveModeBar;
        applyLiquidGlass();
        int rowBottom = aboveModeBar ? bottom_row_offset_px : 0; // bottom of the zoom band
        int iconBottom = rowBottom + dp(12);
        View exposureBtn = main_activity.findViewById(R.id.exposure);
        View quickToggle = main_activity.findViewById(R.id.oneui_quick_drawer_toggle);
        VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        View preview = main_activity.findViewById(R.id.preview);
        if (exposureBtn != null) {
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) exposureBtn.getLayoutParams();
            clearRelativeRules(lp);
            lp.width = dp(34);
            lp.height = dp(34);
            anchorRowBottom(lp, aboveModeBar);
            lp.addRule(RelativeLayout.ALIGN_LEFT, R.id.preview);
            lp.setMargins(dp(12), 0, 0, iconBottom);
            exposureBtn.setPadding(dp(7), dp(7), dp(7), dp(7));
            exposureBtn.setLayoutParams(lp);
            setViewRotation(exposureBtn, ui_rotation);
        }
        if (quickToggle != null) {
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) quickToggle.getLayoutParams();
            clearRelativeRules(lp);
            lp.width = dp(34);
            lp.height = dp(34);
            anchorRowBottom(lp, aboveModeBar);
            lp.addRule(RelativeLayout.ALIGN_RIGHT, R.id.preview);
            lp.setMargins(0, 0, dp(12), iconBottom);
            quickToggle.setPadding(dp(8), dp(8), dp(8), dp(8));
            quickToggle.setLayoutParams(lp);
            setViewRotation(quickToggle, ui_rotation);
        }
        View sliders = main_activity.findViewById(R.id.sliders_container);
        if (sliders != null) {
            // PRO / exposure panel: translucent card right above the EV / zoom row so it never covers
            // those controls, and the preview stays visible around and through it.
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) sliders.getLayoutParams();
            clearRelativeRules(lp);
            lp.width = proPanelWidthPx();
            lp.height = RelativeLayout.LayoutParams.WRAP_CONTENT;
            anchorRowBottom(lp, aboveModeBar);
            lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
            lp.setMargins(0, 0, 0, rowBottom + dp(58) + dp(4));
            sliders.setLayoutParams(lp);
            sliders.setRotation(0.0f);
            sliders.setTranslationX(0.0f);
            sliders.setTranslationY(0.0f);
        }
        IosControlDrawer drawer = ensureIosDrawer();
        if (drawer != null) {
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) drawer.getLayoutParams();
            clearRelativeRules(lp);
            int pw = preview != null ? preview.getWidth() : 0;
            lp.width = pw > 0 ? pw : RelativeLayout.LayoutParams.MATCH_PARENT;
            lp.height = dp(52);
            anchorRowBottom(lp, aboveModeBar);
            lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
            lp.setMargins(0, 0, 0, rowBottom + dp(58) + dp(2));
            drawer.setLayoutParams(lp);
        }
        applyIosPhotoChrome();
        if (dial != null) {
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) dial.getLayoutParams();
            clearRelativeRules(lp);
            int pw = preview != null ? preview.getWidth() : 0;
            lp.width = pw > 0 ? pw : RelativeLayout.LayoutParams.MATCH_PARENT;
            lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
            anchorRowBottom(lp, aboveModeBar);
            lp.setMargins(0, 0, 0, rowBottom);
            dial.setLayoutParams(lp);
            setViewRotation(dial, ui_rotation);
        }
    }

    // ---------------------------------------------------------------- iOS 26 Photo chrome

    private IosControlDrawer ios_drawer;
    private ImageButton ios_chevron;

    /** True in plain Photo mode (not Video / PRO), where the iOS control drawer replaces EV & 4-dot. */
    public boolean iosPhotoChromeActive() {
        Preview preview = main_activity.getPreview();
        return preview != null && !preview.isVideo() && !oneui_pro_mode && show_gui_photo && !inImmersiveMode();
    }

    /** Photo or Video (not while recording): the chevron + control drawer replace EV, 4-dot & timer. */
    public boolean iosChromeActive() {
        Preview preview = main_activity.getPreview();
        return preview != null && !oneui_pro_mode && show_gui_photo && !inImmersiveMode()
                && !preview.isVideoRecording();
    }

    private IosControlDrawer ensureIosDrawer() {
        if (ios_drawer == null) {
            View anchor = main_activity.findViewById(R.id.exposure);
            if (anchor == null || !(anchor.getParent() instanceof RelativeLayout))
                return null;
            RelativeLayout parent = (RelativeLayout) anchor.getParent();
            ios_drawer = new IosControlDrawer(main_activity);
            ios_drawer.setElevation(dp(2));
            parent.addView(ios_drawer, new RelativeLayout.LayoutParams(RelativeLayout.LayoutParams.MATCH_PARENT, dp(52)));
        }
        return ios_drawer;
    }

    private ImageButton ensureIosChevron() {
        if (ios_chevron == null) {
            View anchor = main_activity.findViewById(R.id.settings);
            if (anchor == null || !(anchor.getParent() instanceof RelativeLayout))
                return null;
            RelativeLayout parent = (RelativeLayout) anchor.getParent();
            ios_chevron = new ImageButton(main_activity);
            ios_chevron.setImageResource(R.drawable.ic_ios_chevron_up);
            ios_chevron.setScaleType(ImageView.ScaleType.FIT_CENTER);
            ios_chevron.setPadding(dp(14), dp(6), dp(14), dp(6));
            ios_chevron.setContentDescription("Camera controls");
            LiquidGlass.apply(ios_chevron, -1f);
            ios_chevron.setOnClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                toggleIosDrawer();
            });
            parent.addView(ios_chevron, new RelativeLayout.LayoutParams(dp(50), dp(28)));
        }
        return ios_chevron;
    }

    public void toggleIosDrawer() {
        IosControlDrawer d = ensureIosDrawer();
        if (d != null && iosChromeActive())
            d.toggle();
    }

    public void setIosDrawerOpen(boolean open) {
        IosControlDrawer d = ensureIosDrawer();
        if (d != null && (iosChromeActive() || !open))
            d.setOpen(open);
    }

    public boolean isIosDrawerOpen() {
        return ios_drawer != null && ios_drawer.isOpen();
    }

    /**
     * A touch outside the open drawer (and its chevron) closes it. Returns true if the gesture should
     * then be swallowed: a tap on bare viewfinder only closes the drawer (no focus), while a touch on
     * a control (zoom pill, shutter, buttons, sliders) still goes through to it.
     */
    public boolean closeIosDrawerIfTouchOutside(float rawX, float rawY) {
        View videoPop = main_activity.findViewById(R.id.oneui_video_size_popover);
        if (videoPop != null && videoPop.getVisibility() == View.VISIBLE) {
            View statusPill = main_activity.findViewById(R.id.oneui_status_pill);
            if (!hitVisible(videoPop, rawX, rawY) && !hitVisible(statusPill, rawX, rawY)) {
                closeOneUiVideoSizePopover();
                if (hitVisible(main_activity.findViewById(R.id.preview), rawX, rawY))
                    return true;
            }
        }
        if (ios_drawer == null || !ios_drawer.isOpen())
            return false;
        if (hitVisible(ios_drawer, rawX, rawY) || hitVisible(ios_chevron, rawX, rawY))
            return false;
        ios_drawer.setOpen(false);
        VivoZoomDialView dial = main_activity.findViewById(R.id.vivo_zoom_dial);
        if (dial != null && dial.isRawTouchOnControl(rawX, rawY))
            return false;
        for (int id : new int[]{R.id.focus_seekbar, R.id.sliders_container, R.id.oneui_status_pill}) {
            if (hitVisible(main_activity.findViewById(id), rawX, rawY))
                return false;
        }
        return hitVisible(main_activity.findViewById(R.id.preview), rawX, rawY);
    }

    /** Called by the drawer: flip the chevron (up = closed, down = open). */
    public void onIosDrawerOpenChanged(boolean open) {
        if (ios_chevron != null)
            ios_chevron.animate().rotation(open ? 180f : 0f).setDuration(240).start();
        if (open) {
            if (isExposureUIOpen())
                closeExposureUI();
            if (popupIsOpen())
                closePopup();
        }
    }

    /** Photo mode: hide EV, 4-dot, top HDR & timer (they live in the drawer); show the chevron. */
    private void applyIosPhotoChrome() {
        boolean active = iosChromeActive();
        Preview pv = main_activity.getPreview();
        boolean video = pv != null && pv.isVideo();
        ImageButton chevron = ensureIosChevron();
        if (chevron != null)
            chevron.setVisibility(active ? View.VISIBLE : View.GONE);
        // switching Photo <-> Video or starting a recording closes the drawer; merely hiding the GUI
        // (e.g. while a photo is being taken) keeps it
        boolean recording = pv != null && pv.isVideoRecording();
        if (ios_drawer != null && ios_drawer.isOpen() && (recording || oneui_pro_mode || !ios_drawer.builtFor(video))) {
            ios_drawer.closeNow();
            if (ios_chevron != null)
                ios_chevron.setRotation(0f);
        }
        updateIosRecordingTimer();
        if (!active && !(recording && !oneui_pro_mode))
            return;
        int[] hidden = {R.id.exposure, R.id.oneui_quick_drawer_toggle, R.id.oneui_hdr, R.id.oneui_timer};
        for (int id : hidden) {
            View v = main_activity.findViewById(id);
            if (v != null)
                v.setVisibility(View.GONE);
        }
    }

    /** Video recording started / stopped: swap the chevron for the red timer and back. */
    public void onIosRecordingStateChanged() {
        applyIosPhotoChrome();
        oneui_top_toast_handler.postDelayed(this::applyIosPhotoChrome, 150);
    }

    /** Lays out the chevron in the middle of the top bar. */
    private void layoutIosChevron(int topInset) {
        ImageButton chevron = ensureIosChevron();
        if (chevron == null)
            return;
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) chevron.getLayoutParams();
        clearRelativeRules(lp);
        lp.width = dp(50);
        lp.height = dp(28);
        lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
        lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
        lp.setMargins(0, topInset + dp(5.5f), 0, 0);
        chevron.setLayoutParams(lp);
    }

    // ---------------------------------------------------------------- iOS video: badge & timer

    private float ios_badge_touch_x = -1f;

    /** Video badge ("4K · 60"): tap to open direct Resolution (720p/1080p/2K/4K) & FPS (Auto/24/30/60) picker below it. */
    private void setupIosVideoBadge(final TextView pill) {
        LiquidGlass.apply(pill, -1f);
        pill.setOnTouchListener(null);
        pill.setOnClickListener(v -> {
            Preview preview = main_activity.getPreview();
            if (preview == null || preview.getCameraController() == null || !preview.isVideo() || preview.isVideoRecording())
                return;
            v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            toggleOneUiVideoSizePopover();
        });
    }

    private void cycleIosVideoResolution(Preview preview) {
        List<String> all = preview.getVideoQualityHander().getSupportedVideoQuality();
        if (all == null)
            return;
        int[] heights = {720, 1080, 1440, 2160};
        List<String> qualities = new ArrayList<>();
        List<Integer> qHeights = new ArrayList<>();
        for (int h : heights) {
            String best = null;
            int bestDiff = Integer.MAX_VALUE;
            for (String q : all) {
                try {
                    android.media.CamcorderProfile cp = preview.getCamcorderProfile(q);
                    if (cp != null && cp.videoFrameHeight == h) {
                        int diff = Math.abs(cp.videoFrameWidth - h * 16 / 9);
                        if (diff < bestDiff) {
                            bestDiff = diff;
                            best = q;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (best != null) {
                qualities.add(best);
                qHeights.add(h);
            }
        }
        if (qualities.size() < 2)
            return;
        int curH = 0;
        try {
            net.sourceforge.opencamera.preview.VideoProfile prof = preview.getVideoProfile();
            if (prof != null)
                curH = prof.videoFrameHeight;
        } catch (Throwable ignored) {
        }
        int idx = qHeights.indexOf(curH);
        String next = qualities.get((idx + 1) % qualities.size());
        String key = PreferenceKeys.getVideoQualityPreferenceKey(preview.getCameraId(),
                main_activity.getApplicationInterface().getCameraIdSPhysicalPref(),
                main_activity.getApplicationInterface().fpsIsHighSpeed());
        PreferenceManager.getDefaultSharedPreferences(main_activity).edit().putString(key, next).apply();
        applyIosVideoFormatChange();
    }

    private void cycleIosVideoFps(Preview preview) {
        String[] options = {"24", "30", "60"};
        List<String> supported = new ArrayList<>();
        for (String f : options) {
            List<String> q = preview.getSupportedVideoQuality(f);
            if (q != null && !q.isEmpty())
                supported.add(f);
        }
        if (supported.size() < 2)
            return;
        int cur = 30;
        try {
            net.sourceforge.opencamera.preview.VideoProfile prof = preview.getVideoProfile();
            if (prof != null && prof.videoFrameRate > 0)
                cur = prof.videoFrameRate;
        } catch (Throwable ignored) {
        }
        int idx = supported.indexOf(String.valueOf(cur));
        String next = supported.get((idx + 1) % supported.size());
        String key = PreferenceKeys.getVideoFPSPreferenceKey(preview.getCameraId(),
                main_activity.getApplicationInterface().getCameraIdSPhysicalPref());
        PreferenceManager.getDefaultSharedPreferences(main_activity).edit().putString(key, next).apply();
        applyIosVideoFormatChange();
    }

    private void applyIosVideoFormatChange() {
        main_activity.updateForSettings(true, "", false, false);
        final View pill = main_activity.findViewById(R.id.oneui_status_pill);
        if (pill != null) {
            pill.postDelayed(this::updateOneUiStatusPill, 350);
            pill.postDelayed(this::updateOneUiStatusPill, 900);
        }
    }

    private TextView ios_rec_timer;
    private final Runnable ios_rec_tick = new Runnable() {
        @Override
        public void run() {
            updateIosRecordingTimer();
        }
    };

    public boolean iosRecordingTimerShown() {
        return ios_rec_timer != null && ios_rec_timer.getVisibility() == View.VISIBLE;
    }

    /** iOS: red "00:00:12" capsule at the top centre while recording (replaces the chevron). */
    public void updateIosRecordingTimer() {
        Preview preview = main_activity.getPreview();
        boolean recording = preview != null && preview.isVideoRecording();
        if (ios_rec_timer == null) {
            if (!recording)
                return;
            View anchor = main_activity.findViewById(R.id.settings);
            if (anchor == null || !(anchor.getParent() instanceof RelativeLayout))
                return;
            ios_rec_timer = new TextView(main_activity);
            ios_rec_timer.setTextColor(Color.WHITE);
            ios_rec_timer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            ios_rec_timer.setFontFeatureSettings("tnum");
            ios_rec_timer.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            ios_rec_timer.setGravity(Gravity.CENTER);
            ios_rec_timer.setPadding(dp(10), 0, dp(10), 0);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(6));
            ios_rec_timer.setBackground(bg);
            ((RelativeLayout) anchor.getParent()).addView(ios_rec_timer);
        }
        oneui_top_toast_handler.removeCallbacks(ios_rec_tick);
        if (!recording) {
            ios_rec_timer.setVisibility(View.GONE);
            return;
        }
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) ios_rec_timer.getLayoutParams();
        if (ios_chevron != null && ios_chevron.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
            RelativeLayout.LayoutParams clp = (RelativeLayout.LayoutParams) ios_chevron.getLayoutParams();
            lp.width = RelativeLayout.LayoutParams.WRAP_CONTENT;
            lp.height = dp(28);
            clearRelativeRules(lp);
            lp.addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE);
            lp.addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE);
            lp.setMargins(0, clp.topMargin, 0, 0);
            ios_rec_timer.setLayoutParams(lp);
        }
        boolean paused = preview.isVideoRecordingPaused();
        long secs = preview.getVideoTime(false) / 1000;
        ios_rec_timer.setText(String.format(java.util.Locale.US, "%02d:%02d:%02d", secs / 3600, (secs / 60) % 60, secs % 60));
        ((android.graphics.drawable.GradientDrawable) ios_rec_timer.getBackground())
                .setColor(paused ? Color.argb(150, 40, 40, 44) : Color.rgb(255, 59, 48)); // iOS systemRed
        boolean blinkOff = paused && (System.currentTimeMillis() / 500) % 2 == 1;
        ios_rec_timer.setAlpha(blinkOff ? 0.35f : 1f);
        ios_rec_timer.setElevation(dp(3));
        ios_rec_timer.setVisibility(View.VISIBLE);
        oneui_top_toast_handler.postDelayed(ios_rec_tick, 250);
    }

    /** iOS 26 "Liquid Glass" look for the camera's round buttons and the gallery thumbnail. */
    private void applyLiquidGlass() {
        int[] circles = {R.id.exposure, R.id.oneui_quick_drawer_toggle, R.id.switch_camera, R.id.pause_video,
                R.id.cancel_panorama, R.id.switch_multi_camera, R.id.take_photo_when_video_recording};
        for (int id : circles) {
            View v = main_activity.findViewById(id);
            if (v != null)
                LiquidGlass.applyCircle(v);
        }
        View gallery = main_activity.findViewById(R.id.gallery);
        if (gallery != null) {
            LiquidGlass.apply(gallery, dp(11));
            LiquidGlass.clipToShape(gallery, dp(11));
        }
        View shutter = main_activity.findViewById(R.id.take_photo);
        if (shutter != null && shutter.getStateListAnimator() == null)
            LiquidGlass.attachBounce(shutter);
        // iOS: the viewfinder has softly rounded corners (TextureView, so clipping is cheap)
        for (int id : new int[]{R.id.preview, R.id.oneui_lens_transition_cover}) {
            View v = main_activity.findViewById(id);
            if (v != null && !v.getClipToOutline())
                LiquidGlass.clipToShape(v, dp(14));
        }
    }

    /** Width of the PRO / exposure panel: preview width minus 12dp on each side. */
    private int proPanelWidthPx() {
        View preview = main_activity.findViewById(R.id.preview);
        int pw = preview != null && preview.getWidth() > 0 ? preview.getWidth()
                : main_activity.getResources().getDisplayMetrics().widthPixels;
        return pw - dp(24);
    }

    private void anchorRowBottom(RelativeLayout.LayoutParams lp, boolean aboveModeBar) {
        if (aboveModeBar) {
            lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE);
        } else {
            lp.addRule(RelativeLayout.ALIGN_BOTTOM, R.id.preview);
        }
    }

    /** Re-evaluates the bottom row when the preview's height changes (e.g. Photo 4:3 <-> Video 16:9). */
    private void ensurePreviewBottomListener() {
        if (preview_bottom_listener_set) return;
        final View preview = main_activity.findViewById(R.id.preview);
        if (preview == null) return;
        preview_bottom_listener_set = true;
        preview.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (b == ob && (r - l) == (or - ol)) return;
                v.post(new Runnable() {
                    @Override
                    public void run() {
                        View modeBar = main_activity.findViewById(R.id.oneui_mode_bar);
                        View shutter = main_activity.findViewById(R.id.take_photo);
                        if (modeBar == null || shutter == null) return;
                        if (main_activity.getSystemOrientation() != MainActivity.SystemOrientation.PORTRAIT) return;
                        int mbH = modeBar.getHeight() > 0 ? modeBar.getHeight() : dp(38);
                        if (bottom_row_above_mode_bar && bottom_row_offset_px > 0) return;
                        View quickToggle = main_activity.findViewById(R.id.oneui_quick_drawer_toggle);
                        layoutModeRowBetweenPreviewAndShutter(modeBar, quickToggle, dp(16), 0,
                                bottom_row_ui_rotation);
                    }
                });
            }
        });
    }

    /** Formats exposure time (ns) into clean mirrorless shutter notation (e.g. 1/1000s, 1/60s, 0.5s, 2.0s). */
    public static String formatShutterSpeedLabel(long exposureTimeNs) {
        if (exposureTimeNs <= 0L) {
            return "Auto";
        }
        double sec = exposureTimeNs / 1_000_000_000.0;
        if (sec >= 0.95) {
            long rounded = Math.round(sec);
            if (Math.abs(sec - rounded) < 0.08) {
                return rounded + "s";
            }
            return String.format(java.util.Locale.US, "%.1fs", sec);
        }
        if (sec >= 0.45) {
            return String.format(java.util.Locale.US, "%.1fs", sec);
        }
        int denom = Math.max(1, (int) Math.round(1.0 / sec));
        return "1/" + denom + "s";
    }

    /** Updates ISO/Exposure button visibility & active styling (amber when panel open OR manual ISO/Shutter active). */
    public void updateExposureButtonStyle() {
        ImageButton btn = main_activity.findViewById(R.id.exposure);
        if (btn == null) {
            return;
        }
        Preview preview = main_activity.getPreview();
        boolean canShow = preview != null && main_activity.supportsExposureButton()
                && !inImmersiveMode() && show_gui_photo;
        btn.setVisibility(canShow ? View.VISIBLE : View.GONE);
        if (!canShow || iosChromeActive()) {
            applyIosPhotoChrome();
            return;
        }
        boolean manualActive = preview != null && preview.getCameraController() != null
                && preview.getCameraController().isManualISO();
        boolean isProMode = (oneui_pro_mode && preview != null && !preview.isVideo());
        boolean active = isExposureUIOpen() || manualActive;
        btn.setImageResource(isProMode ? R.drawable.iso_icon : R.drawable.ev_icon);
        if (active) {
            btn.setColorFilter(ContextCompat.getColor(main_activity, R.color.oneui_accent_amber));
        } else {
            btn.setColorFilter(ContextCompat.getColor(main_activity, R.color.oneui_text_primary));
        }
        btn.setBackground(null);
    }

    private final List<TextView> shutterPresetChips = new ArrayList<>();
    private final List<Long> shutterPresetValuesNs = new ArrayList<>();

    private void populateShutterPresetChips() {
        LinearLayout row = main_activity.findViewById(R.id.shutter_presets_row);
        View scroll = main_activity.findViewById(R.id.shutter_presets_scroll);
        Preview preview = main_activity.getPreview();
        if (row == null || scroll == null || preview == null || !preview.supportsExposureTime()) {
            if (scroll != null) scroll.setVisibility(View.GONE);
            return;
        }
        scroll.setVisibility(View.VISIBLE);
        row.removeAllViews();
        shutterPresetChips.clear();
        shutterPresetValuesNs.clear();

        final long minExp = preview.getMinimumExposureTime();
        final long maxExp = preview.getMaximumExposureTime();
        // Full Pro shutter speed presets from 1/2000s down to 32s (Sony IMX766 hardware max ~31.97s)
        final String[] labels = new String[] {
                "1/2000", "1/1000", "1/500", "1/250", "1/125", "1/60", "1/30", "1/15", "1/4",
                "1s", "2s", "4s", "8s", "15s", "30s", "32s"
        };
        final long[] presetNsList = new long[] {
                1_000_000_000L / 2000L,
                1_000_000_000L / 1000L,
                1_000_000_000L / 500L,
                1_000_000_000L / 250L,
                1_000_000_000L / 125L,
                1_000_000_000L / 60L,
                1_000_000_000L / 30L,
                1_000_000_000L / 15L,
                1_000_000_000L / 4L,
                1_000_000_000L,
                2_000_000_000L,
                4_000_000_000L,
                8_000_000_000L,
                15_000_000_000L,
                30_000_000_000L,
                32_000_000_000L
        };
        final int activeColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
        final int normalColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);

        for (int idx = 0; idx < labels.length; idx++) {
            long ns = presetNsList[idx];
            // Snap 32s preset cleanly to sensor hardware max (~31.97s on Vivo V70 IMX766)
            if (ns == 32_000_000_000L && maxExp >= 30_500_000_000L && maxExp < 32_000_000_000L) {
                ns = maxExp;
            }
            if (ns < minExp || ns > maxExp) {
                continue;
            }
            final long targetNs = ns;
            TextView chip = new TextView(main_activity);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(28));
            clp.setMargins(dp(2), 0, dp(3), 0);
            chip.setLayoutParams(clp);
            chip.setMinWidth(dp(44));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(8), 0, dp(8), 0);
            chip.setText(labels[idx]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            chip.setFontFeatureSettings("tnum");
            chip.setTextColor(normalColor);
            chip.setBackgroundResource(R.drawable.oneui_popup_option_normal);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    SeekBar shutterSeek = main_activity.findViewById(R.id.exposure_time_seekbar);
                    if (shutterSeek != null) {
                        main_activity.getManualSeekbars().setShutterProgressBarToClosest(shutterSeek, targetNs);
                    }
                    preview.setExposureTime(targetNs);
                    updateManualExposureValueLabels();
                }
            });
            row.addView(chip);
            shutterPresetChips.add(chip);
            shutterPresetValuesNs.add(targetNs);
        }
        updateManualExposureValueLabels();
    }

    /** Refreshes live numeric value labels (ISO, Shutter Speed, EV, WB) and active shutter preset chip. */
    public void updateManualExposureValueLabels() {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null) {
            return;
        }
        CameraController cc = preview.getCameraController();
        TextView isoTv = main_activity.findViewById(R.id.iso_value_text);
        if (isoTv != null) {
            int iso = cc.getISO();
            if (iso <= 0 && cc.captureResultHasIso()) {
                iso = cc.captureResultIso();
            }
            isoTv.setText(iso > 0 ? ("ISO " + iso) : "AUTO");
        }
        TextView shutterTv = main_activity.findViewById(R.id.shutter_value_text);
        long expNs = cc.getExposureTime();
        if (expNs <= 0L && cc.captureResultHasExposureTime()) {
            expNs = cc.captureResultExposureTime();
        }
        if (shutterTv != null) {
            shutterTv.setText(formatShutterSpeedLabel(expNs));
        }
        if (!shutterPresetChips.isEmpty() && expNs > 0L) {
            final int activeColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
            final int normalColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);
            for (int i = 0; i < shutterPresetChips.size(); i++) {
                long presetNs = shutterPresetValuesNs.get(i);
                double ratio = (double) expNs / (double) Math.max(1L, presetNs);
                boolean matched = ratio >= 0.88 && ratio <= 1.14;
                TextView chip = shutterPresetChips.get(i);
                chip.setTextColor(matched ? activeColor : normalColor);
                chip.setBackgroundResource(matched
                        ? R.drawable.oneui_popup_option_selected
                        : R.drawable.oneui_popup_option_normal);
            }
        }
        TextView evTv = main_activity.findViewById(R.id.exposure_value_text);
        if (evTv != null && preview.supportsExposures()) {
            float ev = preview.getCurrentExposure() * preview.getExposureStep();
            evTv.setText(String.format(java.util.Locale.US, "%+.1f EV", ev));
        }
        TextView wbTv = main_activity.findViewById(R.id.wb_value_text);
        if (wbTv != null && preview.supportsWhiteBalanceTemperature()) {
            wbTv.setText(cc.getWhiteBalanceTemperature() + "K");
        }
        updateOneUiStatusPill();
        updateExposureButtonStyle();
    }

    @SuppressWarnings("unused")
    private void layoutUI_legacy_unused(boolean popup_container_only) {
        long debug_time = 0;
        if (MyDebug.LOG) {
            Log.d(TAG, "layoutUI");
            debug_time = System.currentTimeMillis();
        }

        MainActivity.SystemOrientation system_orientation = main_activity.getSystemOrientation();
        boolean system_orientation_portrait = system_orientation == MainActivity.SystemOrientation.PORTRAIT;
        boolean system_orientation_reversed_landscape = system_orientation == MainActivity.SystemOrientation.REVERSE_LANDSCAPE;
        if (MyDebug.LOG) {
            Log.d(TAG, "    system_orientation = " + system_orientation);
            Log.d(TAG, "    system_orientation_portrait? " + system_orientation_portrait);
        }

        // we cache the preference_ui_placement to save having to check it in the draw()
        // method
        this.ui_placement = computeUIPlacement();
        if (MyDebug.LOG)
            Log.d(TAG, "ui_placement: " + ui_placement);
        int relative_orientation;
        if (MainActivity.lock_to_landscape) {
            // new code for orientation fixed to landscape
            // the display orientation should be locked to landscape, but how many degrees
            // is that?
            int rotation = main_activity.getWindowManager().getDefaultDisplay().getRotation();
            int degrees = 0;
            switch (rotation) {
                case Surface.ROTATION_0:
                    degrees = 0;
                    break;
                case Surface.ROTATION_90:
                    degrees = 90;
                    break;
                case Surface.ROTATION_180:
                    degrees = 180;
                    break;
                case Surface.ROTATION_270:
                    degrees = 270;
                    break;
                default:
                    break;
            }
            // getRotation is anti-clockwise, but current_orientation is clockwise, so we
            // add rather than subtract
            // relative_orientation is clockwise from landscape-left
            // int relative_orientation = (current_orientation + 360 - degrees) % 360;
            relative_orientation = (current_orientation + degrees) % 360;
            if (MyDebug.LOG) {
                Log.d(TAG, "    current_orientation = " + current_orientation);
                Log.d(TAG, "    degrees = " + degrees);
                Log.d(TAG, "    relative_orientation = " + relative_orientation);
            }
        } else {
            relative_orientation = 0;
        }
        final int ui_rotation = (360 - relative_orientation) % 360;
        main_activity.getPreview().setUIRotation(ui_rotation);
        // naming convention for variables is for system_orientation==LANDSCAPE,
        // right-handed UI
        int align_left = system_orientation_portrait ? RelativeLayout.ALIGN_TOP : RelativeLayout.ALIGN_LEFT;
        int align_right = system_orientation_portrait ? RelativeLayout.ALIGN_BOTTOM : RelativeLayout.ALIGN_RIGHT;
        int align_top = system_orientation_portrait ? RelativeLayout.ALIGN_RIGHT : RelativeLayout.ALIGN_TOP;
        int align_bottom = system_orientation_portrait ? RelativeLayout.ALIGN_LEFT : RelativeLayout.ALIGN_BOTTOM;
        int left_of = system_orientation_portrait ? RelativeLayout.ABOVE : RelativeLayout.LEFT_OF;
        int right_of = system_orientation_portrait ? RelativeLayout.BELOW : RelativeLayout.RIGHT_OF;
        int above = system_orientation_portrait ? RelativeLayout.RIGHT_OF : RelativeLayout.ABOVE;
        int below = system_orientation_portrait ? RelativeLayout.LEFT_OF : RelativeLayout.BELOW;
        int ui_independent_left_of = left_of;
        int ui_independent_right_of = right_of;
        int ui_independent_above = above;
        int ui_independent_below = below;
        int align_parent_left = system_orientation_portrait ? RelativeLayout.ALIGN_PARENT_TOP
                : RelativeLayout.ALIGN_PARENT_LEFT;
        int align_parent_right = system_orientation_portrait ? RelativeLayout.ALIGN_PARENT_BOTTOM
                : RelativeLayout.ALIGN_PARENT_RIGHT;
        int align_parent_top = system_orientation_portrait ? RelativeLayout.ALIGN_PARENT_RIGHT
                : RelativeLayout.ALIGN_PARENT_TOP;
        int align_parent_bottom = system_orientation_portrait ? RelativeLayout.ALIGN_PARENT_LEFT
                : RelativeLayout.ALIGN_PARENT_BOTTOM;
        int center_horizontal = system_orientation_portrait ? RelativeLayout.CENTER_VERTICAL
                : RelativeLayout.CENTER_HORIZONTAL;
        int center_vertical = system_orientation_portrait ? RelativeLayout.CENTER_HORIZONTAL
                : RelativeLayout.CENTER_VERTICAL;

        int iconpanel_left_of = left_of;
        int iconpanel_right_of = right_of;
        int iconpanel_above = above;
        int iconpanel_below = below;
        int iconpanel_align_parent_left = align_parent_left;
        int iconpanel_align_parent_right = align_parent_right;
        int iconpanel_align_parent_top = align_parent_top;
        int iconpanel_align_parent_bottom = align_parent_bottom;

        if (system_orientation_reversed_landscape) {
            int temp = align_left;
            align_left = align_right;
            align_right = temp;
            temp = align_top;
            align_top = align_bottom;
            align_bottom = temp;
            temp = left_of;
            left_of = right_of;
            right_of = temp;
            temp = above;
            above = below;
            below = temp;

            ui_independent_left_of = left_of;
            ui_independent_right_of = right_of;
            ui_independent_above = above;
            ui_independent_below = below;

            temp = align_parent_left;
            align_parent_left = align_parent_right;
            align_parent_right = temp;
            temp = align_parent_top;
            align_parent_top = align_parent_bottom;
            align_parent_bottom = temp;

            iconpanel_left_of = left_of;
            iconpanel_right_of = right_of;
            iconpanel_above = above;
            iconpanel_below = below;
            iconpanel_align_parent_left = align_parent_left;
            iconpanel_align_parent_right = align_parent_right;
            iconpanel_align_parent_top = align_parent_top;
            iconpanel_align_parent_bottom = align_parent_bottom;
        }

        if (ui_placement == UIPlacement.UIPLACEMENT_LEFT) {
            int temp = above;
            above = below;
            below = temp;
            temp = align_parent_top;
            align_parent_top = align_parent_bottom;
            align_parent_bottom = temp;
            iconpanel_align_parent_top = align_parent_top;
            iconpanel_align_parent_bottom = align_parent_bottom;
        } else if (ui_placement == UIPlacement.UIPLACEMENT_TOP) {
            iconpanel_left_of = below;
            iconpanel_right_of = above;
            iconpanel_above = left_of;
            iconpanel_below = right_of;
            // noinspection SuspiciousNameCombination
            iconpanel_align_parent_left = align_parent_bottom;
            // noinspection SuspiciousNameCombination
            iconpanel_align_parent_right = align_parent_top;
            // noinspection SuspiciousNameCombination
            iconpanel_align_parent_top = align_parent_left;
            // noinspection SuspiciousNameCombination
            iconpanel_align_parent_bottom = align_parent_right;
        }

        Point display_size = new Point();
        main_activity.getApplicationInterface().getDisplaySize(display_size, true);
        this.layoutUI_display_w = display_size.x;
        this.layoutUI_display_h = display_size.y;
        if (MyDebug.LOG) {
            Log.d(TAG, "layoutUI_display_w: " + layoutUI_display_w);
            Log.d(TAG, "layoutUI_display_h: " + layoutUI_display_h);
        }
        final int display_height = Math.min(display_size.x, display_size.y);

        final float scale = main_activity.getResources().getDisplayMetrics().density;
        if (MyDebug.LOG)
            Log.d(TAG, "scale: " + scale);

        /*
         * int navigation_gap = 0;
         * if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 ) {
         * final int display_width = Math.max(display_size.x, display_size.y);
         * Point real_display_size = new Point();
         * display.getRealSize(real_display_size);
         * final int real_display_width = Math.max(real_display_size.x,
         * real_display_size.y);
         * navigation_gap = real_display_width - display_width;
         * if( MyDebug.LOG ) {
         * Log.d(TAG, "display_width: " + display_width);
         * Log.d(TAG, "real_display_width: " + real_display_width);
         * Log.d(TAG, "navigation_gap: " + navigation_gap);
         * }
         * }
         */
        int navigation_gap = main_activity.getNavigationGap();
        int navigation_gap_landscape = main_activity.getNavigationGapLandscape();
        int navigation_gap_reverse_landscape = main_activity.getNavigationGapReverseLandscape();
        // navigation gaps for UI elements that are aligned to align_parent_bottom (the
        // landscape edge, or reversed landscape edge if left-handed):
        this.navigation_gap_landscape_align_parent_bottom = navigation_gap_landscape;
        this.navigation_gap_reverse_landscape_align_parent_bottom = navigation_gap_reverse_landscape;
        if (ui_placement == UIPlacement.UIPLACEMENT_LEFT) {
            navigation_gap_landscape_align_parent_bottom = 0;
        } else {
            navigation_gap_reverse_landscape_align_parent_bottom = 0;
        }
        int gallery_navigation_gap = navigation_gap;

        int gallery_top_gap = 0;
        {
            // Leave space for the Android 12+ camera privacy indicator, as gallery icon
            // would
            // otherwise overlap when in landscape orientation.
            // In theory we should use WindowInsets.getPrivacyIndicatorBounds() for this,
            // but it seems
            // to give a much larger value when required (leaving to a much larger gap), as
            // well as
            // obviously changing depending on orientation - but whilst this is only an
            // issue for
            // landscape orientation, it looks better to keep the position consistent for
            // any
            // orientation (otherwise the icons jump about when changing orientation, which
            // looks
            // especially bad for UIPLACEMENT_RIGHT.
            // Not needed for UIPLACEMENT_LEFT - although still adjust the right hand side
            // margin
            // for consistency.
            // We do for all Android versions for consistency (avoids testing overhead due
            // to
            // different behaviour on different Android versions).
            if (ui_placement != UIPlacement.UIPLACEMENT_LEFT) {
                // if we did want to do this for UIPLACEMENT_LEFT for consistency, it'd be the
                // "bottom" margin we need to change.
                gallery_top_gap = (int) (privacy_indicator_gap_dp * scale + 0.5f); // convert dps to pixels
            }
            int privacy_indicator_gap = (int) (privacy_indicator_gap_dp * scale + 0.5f); // convert dps to pixels
            gallery_navigation_gap += privacy_indicator_gap;
        }
        test_navigation_gap = navigation_gap;
        test_navigation_gap_landscape = navigation_gap_landscape;
        test_navigation_gap_reversed_landscape = navigation_gap_reverse_landscape;
        if (MyDebug.LOG) {
            Log.d(TAG, "navigation_gap: " + navigation_gap);
            Log.d(TAG, "gallery_navigation_gap: " + gallery_navigation_gap);
        }

        if (!popup_container_only) {
            // reset:
            top_icon = null;

            // we use a dummy view, so that the GUI buttons keep their positioning even if
            // the Settings button is hidden (visibility set to View.GONE)
            View view = main_activity.findViewById(R.id.gui_anchor);
            RelativeLayout.LayoutParams layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(iconpanel_align_parent_left, 0);
            layoutParams.addRule(iconpanel_align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(iconpanel_align_parent_top, RelativeLayout.TRUE);
            layoutParams.addRule(iconpanel_align_parent_bottom, 0);
            layoutParams.addRule(iconpanel_above, 0);
            layoutParams.addRule(iconpanel_below, 0);
            layoutParams.addRule(iconpanel_left_of, 0);
            layoutParams.addRule(iconpanel_right_of, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);
            View previous_view = view;

            List<View> buttons_permanent = new ArrayList<>();
            if (ui_placement == UIPlacement.UIPLACEMENT_TOP) {
                // not part of the icon panel in TOP mode
                view = main_activity.findViewById(R.id.gallery);
                layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
                layoutParams.addRule(align_parent_left, 0);
                layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
                layoutParams.addRule(align_parent_top, RelativeLayout.TRUE);
                layoutParams.addRule(align_parent_bottom, 0);
                layoutParams.addRule(above, 0);
                layoutParams.addRule(below, 0);
                layoutParams.addRule(left_of, 0);
                layoutParams.addRule(right_of, 0);
                setMarginsForSystemUI(layoutParams, 0, gallery_top_gap, gallery_navigation_gap, 0);
                view.setLayoutParams(layoutParams);
                setViewRotation(view, ui_rotation);
            } else {
                buttons_permanent.add(main_activity.findViewById(R.id.gallery));
            }
            buttons_permanent.add(main_activity.findViewById(R.id.settings));
            buttons_permanent.add(main_activity.findViewById(R.id.popup));
            buttons_permanent.add(main_activity.findViewById(R.id.exposure));
            // buttons_permanent.add(main_activity.findViewById(R.id.switch_video));
            // buttons_permanent.add(main_activity.findViewById(R.id.switch_camera));
            buttons_permanent.add(main_activity.findViewById(R.id.exposure_lock));
            buttons_permanent.add(main_activity.findViewById(R.id.white_balance_lock));
            buttons_permanent.add(main_activity.findViewById(R.id.cycle_raw));
            buttons_permanent.add(main_activity.findViewById(R.id.store_location));
            buttons_permanent.add(main_activity.findViewById(R.id.text_stamp));
            buttons_permanent.add(main_activity.findViewById(R.id.stamp));
            buttons_permanent.add(main_activity.findViewById(R.id.focus_peaking));
            buttons_permanent.add(main_activity.findViewById(R.id.auto_level));
            buttons_permanent.add(main_activity.findViewById(R.id.cycle_flash));
            buttons_permanent.add(main_activity.findViewById(R.id.face_detection));
            buttons_permanent.add(main_activity.findViewById(R.id.audio_control));
            buttons_permanent.add(main_activity.findViewById(R.id.kraken_icon));
            buttons_permanent.add(main_activity.findViewById(R.id.omt_streaming));

            List<View> buttons_all = new ArrayList<>(buttons_permanent);
            // icons which only sometimes show on the icon panel:
            buttons_all.add(main_activity.findViewById(R.id.trash));
            buttons_all.add(main_activity.findViewById(R.id.share));

            for (View this_view : buttons_all) {
                layoutParams = (RelativeLayout.LayoutParams) this_view.getLayoutParams();
                layoutParams.addRule(iconpanel_align_parent_left, 0);
                layoutParams.addRule(iconpanel_align_parent_right, 0);
                layoutParams.addRule(iconpanel_align_parent_top, RelativeLayout.TRUE);
                layoutParams.addRule(iconpanel_align_parent_bottom, 0);
                layoutParams.addRule(iconpanel_above, 0);
                layoutParams.addRule(iconpanel_below, 0);
                layoutParams.addRule(iconpanel_left_of, previous_view.getId());
                layoutParams.addRule(iconpanel_right_of, 0);
                this_view.setLayoutParams(layoutParams);
                setViewRotation(this_view, ui_rotation);
                previous_view = this_view;
            }

            int button_size = main_activity.getResources().getDimensionPixelSize(R.dimen.onscreen_button_size);
            if (ui_placement == UIPlacement.UIPLACEMENT_TOP) {
                // need to dynamically lay out the permanent icons

                int count = 0;
                View first_visible_view = null;
                View last_visible_view = null;
                for (View this_view : buttons_permanent) {
                    if (this_view.getVisibility() == View.VISIBLE) {
                        if (first_visible_view == null)
                            first_visible_view = this_view;
                        last_visible_view = this_view;
                        count++;
                    }
                }
                // count = 10; // test
                if (MyDebug.LOG) {
                    Log.d(TAG, "count: " + count);
                    Log.d(TAG, "display_height: " + display_height);
                }
                if (count > 0) {
                    /*
                     * int button_size = display_height / count;
                     * if( MyDebug.LOG )
                     * Log.d(TAG, "button_size: " + button_size);
                     * for(View this_view : buttons) {
                     * if( this_view.getVisibility() == View.VISIBLE ) {
                     * layoutParams = (RelativeLayout.LayoutParams)this_view.getLayoutParams();
                     * layoutParams.width = button_size;
                     * layoutParams.height = button_size;
                     * this_view.setLayoutParams(layoutParams);
                     * }
                     * }
                     */
                    int total_button_size = count * button_size;
                    int margin = 0;
                    if (total_button_size > display_height) {
                        if (MyDebug.LOG)
                            Log.d(TAG, "need to reduce button size");
                        button_size = display_height / count;
                    } else {
                        if (MyDebug.LOG)
                            Log.d(TAG, "need to increase margin");
                        if (count > 1)
                            margin = (display_height - total_button_size) / (count - 1);
                    }
                    if (MyDebug.LOG) {
                        Log.d(TAG, "button_size: " + button_size);
                        Log.d(TAG, "total_button_size: " + total_button_size);
                        Log.d(TAG, "margin: " + margin);
                    }
                    for (View this_view : buttons_permanent) {
                        if (this_view.getVisibility() == View.VISIBLE) {
                            if (MyDebug.LOG) {
                                Log.d(TAG, "set view layout for: " + this_view.getContentDescription());
                                if (this_view == first_visible_view) {
                                    Log.d(TAG, "    first visible view");
                                }
                            }
                            // this_view.setPadding(0, margin/2, 0, margin/2);
                            layoutParams = (RelativeLayout.LayoutParams) this_view.getLayoutParams();
                            // be careful if we change how the margins are laid out: it looks nicer when
                            // only the settings icon
                            // is displayed (when taking a photo) if it is still shown left-most, rather
                            // than centred; also
                            // needed for "pause preview" trash/icons to be shown properly (test by rotating
                            // the phone to update
                            // the layout)
                            int margin_first = this_view == first_visible_view ? navigation_gap_reverse_landscape
                                    : margin / 2;
                            int margin_last = this_view == last_visible_view ? navigation_gap_landscape : margin / 2;
                            // avoid risk of privacy dot appearing on top of icon - in practice this is only
                            // a risk when in
                            // reverse landscape mode, but we apply in all orientations to avoid icons
                            // jumping about;
                            // similarly, as noted above we use a hardcoded dp rather than
                            // WindowInsets.getPrivacyIndicatorBounds(), as we want the icons to stay in the
                            // same location even as
                            // the device is rotated
                            final int privacy_gap_left = (int) (12 * scale + 0.5f); // convert dps to pixels
                            setMarginsForSystemUI(layoutParams, privacy_gap_left, margin_first, 0, margin_last);
                            layoutParams.width = button_size;
                            layoutParams.height = button_size;
                            this_view.setLayoutParams(layoutParams);
                        }
                    }
                    top_icon = first_visible_view;
                }
            } else {
                // need to reset size/margins to their default
                // except for gallery, which still needs its margins set for navigation gap!
                // (and we
                // shouldn't change it's size, which isn't necessarily button_size)
                // other icons still needs margins set for navigation_gap_landscape and
                // navigation_gap_reverse_landscape
                view = main_activity.findViewById(R.id.gallery);
                layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
                setMarginsForSystemUI(layoutParams, 0, Math.max(gallery_top_gap, navigation_gap_reverse_landscape),
                        gallery_navigation_gap, navigation_gap_landscape);
                view.setLayoutParams(layoutParams);
                for (View this_view : buttons_permanent) {
                    if (this_view != view) {
                        layoutParams = (RelativeLayout.LayoutParams) this_view.getLayoutParams();
                        setMarginsForSystemUI(layoutParams, 0, navigation_gap_reverse_landscape, 0,
                                navigation_gap_landscape);
                        layoutParams.width = button_size;
                        layoutParams.height = button_size;
                        this_view.setLayoutParams(layoutParams);
                    }
                }
            }

            // end icon panel

            view = main_activity.findViewById(R.id.take_photo);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, 0);
            layoutParams.addRule(center_vertical, RelativeLayout.TRUE);
            layoutParams.addRule(center_horizontal, 0);
            setMarginsForSystemUI(layoutParams, 0, 0, navigation_gap, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.switch_camera);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, 0);
            layoutParams.addRule(ui_independent_above, R.id.take_photo);
            layoutParams.addRule(ui_independent_below, 0);
            layoutParams.addRule(ui_independent_left_of, 0);
            layoutParams.addRule(ui_independent_right_of, 0);
            setMarginsForSystemUI(layoutParams, 0, 0, navigation_gap, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.switch_multi_camera);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(ui_independent_above, 0);
            layoutParams.addRule(ui_independent_below, 0);
            layoutParams.addRule(ui_independent_left_of, R.id.switch_camera);
            layoutParams.addRule(ui_independent_right_of, 0);
            layoutParams.addRule(align_top, R.id.switch_camera);
            layoutParams.addRule(align_bottom, R.id.switch_camera);
            layoutParams.addRule(align_left, 0);
            layoutParams.addRule(align_right, 0);
            {
                int margin = (int) (5 * scale + 0.5f); // convert dps to pixels
                setMarginsForSystemUI(layoutParams, 0, 0, margin, 0);
            }
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.pause_video);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, 0);
            layoutParams.addRule(ui_independent_above, R.id.take_photo);
            layoutParams.addRule(ui_independent_below, 0);
            layoutParams.addRule(ui_independent_left_of, 0);
            layoutParams.addRule(ui_independent_right_of, 0);
            setMarginsForSystemUI(layoutParams, 0, 0, navigation_gap, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.cancel_panorama);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, 0);
            layoutParams.addRule(above, R.id.take_photo);
            layoutParams.addRule(below, 0);
            layoutParams.addRule(left_of, 0);
            layoutParams.addRule(right_of, 0);
            setMarginsForSystemUI(layoutParams, 0, 0, navigation_gap, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.switch_video);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, 0);
            layoutParams.addRule(ui_independent_above, 0);
            layoutParams.addRule(ui_independent_below, R.id.take_photo);
            layoutParams.addRule(ui_independent_left_of, 0);
            layoutParams.addRule(ui_independent_right_of, 0);
            setMarginsForSystemUI(layoutParams, 0, 0, navigation_gap, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.take_photo_when_video_recording);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, 0);
            layoutParams.addRule(ui_independent_above, 0);
            layoutParams.addRule(ui_independent_below, R.id.take_photo);
            layoutParams.addRule(ui_independent_left_of, 0);
            layoutParams.addRule(ui_independent_right_of, 0);
            setMarginsForSystemUI(layoutParams, 0, 0, navigation_gap, 0);
            view.setLayoutParams(layoutParams);
            setViewRotation(view, ui_rotation);

            view = main_activity.findViewById(R.id.zoom_seekbar);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            // align close to the edge of screen
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, RelativeLayout.TRUE);
            // margins set below in setFixedRotation()
            // need to clear the others, in case we turn zoom controls on/off
            layoutParams.addRule(above, 0);
            layoutParams.addRule(below, 0);
            layoutParams.addRule(left_of, 0);
            layoutParams.addRule(right_of, 0);
            view.setLayoutParams(layoutParams);
            int margin = (int) (20 * scale + 0.5f); // convert dps to pixels
            setFixedRotation(main_activity.findViewById(R.id.zoom_seekbar), 0,
                    navigation_gap_reverse_landscape_align_parent_bottom, margin + navigation_gap,
                    navigation_gap_landscape_align_parent_bottom);

            view = main_activity.findViewById(R.id.focus_seekbar);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(left_of, R.id.zoom_seekbar);
            layoutParams.addRule(right_of, 0);
            layoutParams.addRule(above, 0);
            layoutParams.addRule(below, 0);
            layoutParams.addRule(align_parent_top, 0);
            layoutParams.addRule(align_parent_bottom, RelativeLayout.TRUE);
            layoutParams.addRule(align_parent_left, 0);
            layoutParams.addRule(align_parent_right, 0);
            view.setLayoutParams(layoutParams);

            view = main_activity.findViewById(R.id.focus_bracketing_target_seekbar);
            layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            layoutParams.addRule(left_of, R.id.zoom_seekbar);
            layoutParams.addRule(right_of, 0);
            layoutParams.addRule(above, R.id.focus_seekbar);
            layoutParams.addRule(below, 0);
            view.setLayoutParams(layoutParams);

            setFocusSeekbarsRotation();
        }

        if (!popup_container_only) {
            // set seekbar info
            int width_dp;
            if (!system_orientation_portrait && (ui_rotation == 0 || ui_rotation == 180)) {
                // landscape
                width_dp = 350;
            } else {
                // portrait
                width_dp = 250;
                // prevent being too large on smaller devices (e.g., Galaxy Nexus or smaller)
                int max_width_dp = getMaxHeightDp(true);
                if (width_dp > max_width_dp)
                    width_dp = max_width_dp;
            }
            if (MyDebug.LOG)
                Log.d(TAG, "width_dp: " + width_dp);
            int height_dp = 50;
            int width_pixels = (int) (width_dp * scale + 0.5f); // convert dps to pixels
            int height_pixels = (int) (height_dp * scale + 0.5f); // convert dps to pixels

            View view = main_activity.findViewById(R.id.sliders_container);
            setViewRotation(view, ui_rotation);
            view.setTranslationX(0.0f);
            view.setTranslationY(0.0f);

            if (system_orientation_portrait || ui_rotation == 90 || ui_rotation == 270) {
                // portrait
                if (system_orientation_portrait)
                    view.setTranslationY(2 * height_pixels);
                else
                    view.setTranslationX(2 * height_pixels);
            } else if (ui_rotation == 0) {
                // landscape
                view.setTranslationY(height_pixels);
            } else {
                // upside-down landscape
                view.setTranslationY(-1 * height_pixels);
            }

            /*
             * // align sliders_container
             * RelativeLayout.LayoutParams lp =
             * (RelativeLayout.LayoutParams)view.getLayoutParams();
             * if( system_orientation_portrait || ui_rotation == 90 || ui_rotation == 270 )
             * {
             * // portrait
             * if( system_orientation_portrait )
             * view.setTranslationY(2*height_pixels);
             * else
             * view.setTranslationX(2*height_pixels);
             * lp.addRule(left_of, 0);
             * lp.addRule(right_of, 0);
             * lp.addRule(above, 0);
             * lp.addRule(below, 0);
             * lp.addRule(align_parent_top, 0);
             * lp.addRule(align_parent_bottom, 0);
             * }
             * else if( ui_rotation == (ui_placement == UIPlacement.UIPLACEMENT_LEFT ? 180 :
             * 0) ) {
             * // landscape (or upside-down landscape if ui-left)
             * view.setTranslationY(0);
             * lp.addRule(left_of, R.id.zoom_seekbar);
             * lp.addRule(right_of, 0);
             * 
             * if( main_activity.showManualFocusSeekbar(true) ) {
             * lp.addRule(above, R.id.focus_bracketing_target_seekbar);
             * lp.addRule(below, 0);
             * lp.addRule(align_parent_top, 0);
             * lp.addRule(align_parent_bottom, 0);
             * }
             * else if( main_activity.showManualFocusSeekbar(false) ) {
             * lp.addRule(above, R.id.focus_seekbar);
             * lp.addRule(below, 0);
             * lp.addRule(align_parent_top, 0);
             * lp.addRule(align_parent_bottom, 0);
             * }
             * else {
             * lp.addRule(above, 0);
             * lp.addRule(below, 0);
             * lp.addRule(align_parent_top, 0);
             * lp.addRule(align_parent_bottom, RelativeLayout.TRUE);
             * }
             * }
             * else {
             * // upside-down landscape (or landscape if ui-left)
             * if( ui_rotation == 0 )
             * view.setTranslationY(height_pixels);
             * else
             * view.setTranslationY(-1*height_pixels);
             * lp.addRule(left_of, 0);
             * lp.addRule(right_of, 0);
             * lp.addRule(above, 0);
             * lp.addRule(below, 0);
             * lp.addRule(align_parent_bottom, 0);
             * }
             * view.setLayoutParams(lp);
             */

            view = main_activity.findViewById(R.id.exposure_seekbar);
            RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) view.getLayoutParams();
            lp.width = width_pixels;
            lp.height = height_pixels;
            view.setLayoutParams(lp);

            view = main_activity.findViewById(R.id.iso_seekbar);
            lp = (RelativeLayout.LayoutParams) view.getLayoutParams();
            lp.width = width_pixels;
            lp.height = height_pixels;
            view.setLayoutParams(lp);

            view = main_activity.findViewById(R.id.exposure_time_seekbar);
            lp = (RelativeLayout.LayoutParams) view.getLayoutParams();
            lp.width = width_pixels;
            lp.height = height_pixels;
            view.setLayoutParams(lp);

            view = main_activity.findViewById(R.id.white_balance_seekbar);
            lp = (RelativeLayout.LayoutParams) view.getLayoutParams();
            lp.width = width_pixels;
            lp.height = height_pixels;
            view.setLayoutParams(lp);
        }

        if (popupIsOpen()) {
            final View view = main_activity.findViewById(R.id.popup_container);
            RelativeLayout.LayoutParams layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
            if (ui_placement == UIPlacement.UIPLACEMENT_TOP) {
                layoutParams.addRule(align_right, 0);
                layoutParams.addRule(align_bottom, 0);
                layoutParams.addRule(align_left, 0);
                layoutParams.addRule(align_top, 0);
                layoutParams.addRule(above, 0);
                layoutParams.addRule(below, 0);
                layoutParams.addRule(left_of, 0);
                layoutParams.addRule(right_of, R.id.popup);
                layoutParams.addRule(align_parent_top, system_orientation_portrait ? 0 : RelativeLayout.TRUE);
                layoutParams.addRule(align_parent_bottom, system_orientation_portrait ? 0 : RelativeLayout.TRUE);
                layoutParams.addRule(align_parent_left, 0);
                layoutParams.addRule(align_parent_right, 0);
            } else {
                layoutParams.addRule(align_right, R.id.popup);
                layoutParams.addRule(align_bottom, 0);
                layoutParams.addRule(align_left, 0);
                layoutParams.addRule(align_top, 0);
                layoutParams.addRule(above, 0);
                layoutParams.addRule(below, R.id.popup);
                layoutParams.addRule(left_of, 0);
                layoutParams.addRule(right_of, 0);
                layoutParams.addRule(align_parent_top, 0);
                layoutParams.addRule(align_parent_bottom, system_orientation_portrait ? 0 : RelativeLayout.TRUE);
                layoutParams.addRule(align_parent_left, 0);
                layoutParams.addRule(align_parent_right, 0);
            }
            if (system_orientation_portrait) {
                // limit height so doesn't take up full height of screen
                layoutParams.height = display_height;
            }
            view.setLayoutParams(layoutParams);

            // setPopupViewRotation(ui_rotation, display_height);
            view.getViewTreeObserver().addOnGlobalLayoutListener(
                    new OnGlobalLayoutListener() {
                        @Override
                        public void onGlobalLayout() {
                            if (MyDebug.LOG)
                                Log.d(TAG, "onGlobalLayout()");
                            // We need to call setPopupViewRotation after the above layout param changes
                            // have taken effect, otherwise we can have problems due to popup_height being
                            // incorrect.
                            // Example bugs:
                            // Left-handed UI, portrait: Restart and open popup, it doesn't appear until
                            // device is rotated.
                            // Top UI, reverse-portrait: Restart and open popup, it appears in wrong
                            // location.
                            // Top UI, reverse-landscape: Restart and open popup, it appears in wrong
                            // location.
                            setPopupViewRotation(ui_rotation, display_height);

                            // stop listening - only want to call this once!
                            view.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        }
                    });
        }

        if (!popup_container_only) {
            setTakePhotoIcon();
            // no need to call setSwitchCameraContentDescription()
        }

        if (MyDebug.LOG) {
            Log.d(TAG, "layoutUI: total time: " + (System.currentTimeMillis() - debug_time));
        }
    }

    /**
     * Wrapper for layoutParams.setMargins, but where the margins are supplied for
     * landscape orientation,
     * and if in portrait these are automatically rotated.
     */
    void setMarginsForSystemUI(RelativeLayout.LayoutParams layoutParams, int left, int top, int right, int bottom) {
        MainActivity.SystemOrientation system_orientation = main_activity.getSystemOrientation();
        if (system_orientation == MainActivity.SystemOrientation.PORTRAIT) {
            // noinspection SuspiciousNameCombination
            layoutParams.setMargins(bottom, left, top, right);
        } else if (system_orientation == MainActivity.SystemOrientation.REVERSE_LANDSCAPE) {
            layoutParams.setMargins(right, bottom, left, top);
        } else {
            layoutParams.setMargins(left, top, right, bottom);
        }
    }

    /**
     * Some views (e.g. seekbars and zoom controls) are ones where we want to have a
     * fixed
     * orientation as if in landscape mode, even if the system UI is portrait. So
     * this method
     * sets a rotation so that the view appears as if in landscape orentation, and
     * also sets
     * margins.
     * Note that Android has poor support for a rotated seekbar - we use
     * view.setRotation(), but
     * this doesn't affect the bounds of the view! So as a hack, we modify the
     * margins so the
     * view is positioned correctly. For this to work, the view must have a
     * specified width
     * (which can be computed programmatically), rather than having both left and
     * right sides being
     * aligned to another view.
     * The left/top/right/bottom margins should be supply for landscape orientation
     * - these will
     * be automatically rotated if we're actually in portrait orientation.
     */
    private void setFixedRotation(View view, int left, int top, int right, int bottom) {
        MainActivity.SystemOrientation system_orientation = main_activity.getSystemOrientation();
        int rotation = (360 - MainActivity.getRotationFromSystemOrientation(system_orientation)) % 360;
        view.setRotation(rotation);
        // set margins due to rotation
        RelativeLayout.LayoutParams layoutParams = (RelativeLayout.LayoutParams) view.getLayoutParams();
        if (system_orientation == MainActivity.SystemOrientation.PORTRAIT) {
            int diff = (layoutParams.width - layoutParams.height) / 2;
            if (MyDebug.LOG)
                Log.d(TAG, "diff: " + diff);
            setMarginsForSystemUI(layoutParams, diff + left, -diff + top, diff + right, -diff + bottom);
        } else {
            setMarginsForSystemUI(layoutParams, left, top, right, bottom);
        }
        view.setLayoutParams(layoutParams);
    }

    void setFocusSeekbarsRotation() {
        View focusSeek = main_activity.findViewById(R.id.focus_seekbar);
        if (focusSeek != null) {
            // Manual focus stays vertical on the right edge, centered on the preview.
            placeManualFocusSeekbarVertical(focusSeek);
        }
        View focusTargetSeek = main_activity.findViewById(R.id.focus_bracketing_target_seekbar);
        if (focusTargetSeek != null) {
            focusTargetSeek.setRotation(0.0f);
        }
    }

    private void setPopupViewRotation(int ui_rotation, int display_height) {
        if (MyDebug.LOG)
            Log.d(TAG, "setPopupViewRotation");
        View view = main_activity.findViewById(R.id.popup_container);
        setViewRotation(view, ui_rotation);
        // reset:
        view.setTranslationX(0.0f);
        view.setTranslationY(0.0f);

        int popup_width = view.getWidth();
        int popup_height = view.getHeight();
        test_saved_popup_width = popup_width;
        test_saved_popup_height = popup_height;
        if (MyDebug.LOG) {
            Log.d(TAG, "popup_width: " + popup_width);
            Log.d(TAG, "popup_height: " + popup_height);
            if (popup_view != null)
                Log.d(TAG, "popup total width: " + popup_view.getTotalWidth());
        }
        if (popup_view != null && popup_width > popup_view.getTotalWidth() * 1.2) {
            // This is a workaround for the rare but annoying bug where the popup window is
            // too large
            // (and appears partially off-screen). Unfortunately have been unable to fix -
            // and trying
            // to force the popup container to have a particular width just means some of
            // the contents
            // (e.g., Timer) are missing. But at least stop caching it, so that reopening
            // the popup
            // should fix it, rather than having to restart or pause/resume Open Camera.
            // Also note, normally we should expect popup_width ==
            // popup_view.getTotalWidth(), but
            // have put a fudge factor of 1.2 just in case it's normally slightly larger on
            // some
            // devices.
            Log.e(TAG, "### popup view is too big?!");
            force_destroy_popup = true;
            /*
             * popup_width = popup_view.getTotalWidth();
             * ViewGroup.LayoutParams params = new RelativeLayout.LayoutParams(
             * popup_width,
             * RelativeLayout.LayoutParams.WRAP_CONTENT);
             * view.setLayoutParams(params);
             */
        } else {
            force_destroy_popup = false;
        }

        if (ui_rotation == 0 || ui_rotation == 180) {
            view.setPivotX(popup_width / 2.0f);
            view.setPivotY(popup_height / 2.0f);
        } else if (ui_placement == UIPlacement.UIPLACEMENT_TOP) {
            view.setPivotX(0.0f);
            view.setPivotY(0.0f);
            if (ui_rotation == 90) {
                // noinspection SuspiciousNameCombination
                view.setTranslationX(popup_height);
            } else if (ui_rotation == 270) {
                view.setTranslationY(display_height);
            }
        } else {
            view.setPivotX(popup_width);
            view.setPivotY(ui_placement == UIPlacement.UIPLACEMENT_RIGHT ? 0.0f : popup_height);
            if (ui_placement == UIPlacement.UIPLACEMENT_RIGHT) {
                if (ui_rotation == 90) {
                    // noinspection SuspiciousNameCombination
                    view.setTranslationY(popup_width);
                } else if (ui_rotation == 270)
                    view.setTranslationX(-popup_height);
            } else {
                if (ui_rotation == 90)
                    view.setTranslationX(-popup_height);
                else if (ui_rotation == 270)
                    view.setTranslationY(-popup_width);
            }
        }
    }

    /**
     * Set icons for taking photos vs videos.
     * Also handles content descriptions for the take photo button and switch video
     * button.
     */
    public void setTakePhotoIcon() {
        if (MyDebug.LOG)
            Log.d(TAG, "setTakePhotoIcon()");
        if (main_activity.getPreview() != null) {
            ImageButton view = main_activity.findViewById(R.id.take_photo);
            int resource;
            int content_description;
            int switch_video_content_description;
            if (main_activity.getPreview().isVideo()) {
                if (MyDebug.LOG)
                    Log.d(TAG, "set icon to video");
                resource = main_activity.getPreview().isVideoRecording() ? R.drawable.take_video_recording
                        : R.drawable.take_video_selector;
                content_description = main_activity.getPreview().isVideoRecording() ? R.string.stop_video
                        : R.string.start_video;
                switch_video_content_description = R.string.switch_to_photo;
            } else if (main_activity.getApplicationInterface()
                    .getPhotoMode() == MyApplicationInterface.PhotoMode.Panorama &&
                    main_activity.getApplicationInterface().getGyroSensor().isRecording()) {
                if (MyDebug.LOG)
                    Log.d(TAG, "set icon to recording panorama");
                resource = R.drawable.baseline_check_white_48;
                content_description = R.string.finish_panorama;
                switch_video_content_description = R.string.switch_to_video;
            } else {
                if (MyDebug.LOG)
                    Log.d(TAG, "set icon to photo");
                resource = R.drawable.take_photo_selector;
                content_description = R.string.take_photo;
                switch_video_content_description = R.string.switch_to_video;
            }
            view.setImageResource(resource);
            view.setContentDescription(main_activity.getResources().getString(content_description));
            view.setTag(resource); // for testing

            view = main_activity.findViewById(R.id.switch_video);
            view.setContentDescription(main_activity.getResources().getString(switch_video_content_description));
            resource = main_activity.getPreview().isVideo() ? R.drawable.take_photo : R.drawable.take_video;
            view.setImageResource(resource);
            view.setTag(resource); // for testing
            view.setVisibility(View.GONE);

            updateOneUiModeBar();
            updateOneUiStatusPill();
        }
    }

    /**
     * Set content description for switch camera button.
     */
    public void setSwitchCameraContentDescription() {
        if (MyDebug.LOG)
            Log.d(TAG, "setSwitchCameraContentDescription()");
        if (main_activity.getPreview() != null && main_activity.getPreview().canSwitchCamera()) {
            ImageButton view = main_activity.findViewById(R.id.switch_camera);
            int content_description;
            int cameraId = main_activity.getNextCameraId();
            switch (main_activity.getPreview().getCameraControllerManager().getFacing(cameraId)) {
                case FACING_FRONT:
                    content_description = R.string.switch_to_front_camera;
                    break;
                case FACING_BACK:
                    content_description = R.string.switch_to_back_camera;
                    break;
                case FACING_EXTERNAL:
                    content_description = R.string.switch_to_external_camera;
                    break;
                default:
                    content_description = R.string.switch_to_unknown_camera;
                    break;
            }
            if (MyDebug.LOG)
                Log.d(TAG, "content_description: " + main_activity.getResources().getString(content_description));
            view.setContentDescription(main_activity.getResources().getString(content_description));
        }
    }

    /**
     * Set content description for pause video button.
     */
    public void setPauseVideoContentDescription() {
        if (MyDebug.LOG)
            Log.d(TAG, "setPauseVideoContentDescription()");
        ImageButton pauseVideoButton = main_activity.findViewById(R.id.pause_video);
        int content_description;
        if (main_activity.getPreview().isVideoRecordingPaused()) {
            content_description = R.string.resume_video;
            pauseVideoButton.setImageResource(R.drawable.ic_play_circle_outline_white_48dp);
        } else {
            content_description = R.string.pause_video;
            pauseVideoButton.setImageResource(R.drawable.ic_pause_circle_outline_white_48dp);
        }
        if (MyDebug.LOG)
            Log.d(TAG, "content_description: " + main_activity.getResources().getString(content_description));
        pauseVideoButton.setContentDescription(main_activity.getResources().getString(content_description));
    }

    UIPlacement getUIPlacement() {
        return this.ui_placement;
    }

    public void updateRemoteConnectionIcon() {
        View remoteConnectedIcon = main_activity.findViewById(R.id.kraken_icon);
        if (main_activity.getBluetoothRemoteControl().remoteConnected()) {
            if (MyDebug.LOG)
                Log.d(TAG, "Remote control connected");
            remoteConnectedIcon.setVisibility(View.VISIBLE);
        } else {
            if (MyDebug.LOG)
                Log.d(TAG, "Remote control DISconnected");
            remoteConnectedIcon.setVisibility(View.GONE);
        }

    }

    // ParameterCanBeLocal warning suppressed as it's incorrect here! (Or
    // possibly it's due to effect of MainActivity.lock_to_landscape always
    // being false.)
    public void onOrientationChanged(@SuppressWarnings("ParameterCanBeLocal") int orientation) {
        /*
         * if( MyDebug.LOG ) {
         * Log.d(TAG, "onOrientationChanged()");
         * Log.d(TAG, "orientation: " + orientation);
         * Log.d(TAG, "current_orientation: " + current_orientation);
         * }
         */
        if (!MainActivity.lock_to_landscape)
            return;
        // if locked to landscape, we need to handle the orientation change ourselves
        if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN)
            return;
        int diff = Math.abs(orientation - current_orientation);
        if (diff > 180)
            diff = 360 - diff;
        // only change orientation when sufficiently changed
        if (diff > 60) {
            orientation = (orientation + 45) / 90 * 90;
            orientation = orientation % 360;
            if (orientation != current_orientation) {
                this.current_orientation = orientation;
                if (MyDebug.LOG) {
                    Log.d(TAG, "current_orientation is now: " + current_orientation);
                }
                view_rotate_animation = true;
                layoutUI();
                view_rotate_animation = false;

                // Call DrawPreview.updateSettings() so that we reset calculations that depend
                // on
                // getLocationOnScreen() - since the result is affected by a View's rotation, we
                // need
                // to recompute - this also means we need to delay slightly until after the
                // rotation
                // animation is complete.
                // To reproduce issues, rotate from upside-down-landscape to portrait, and
                // observe
                // the info-text placement (when using icons-along-top), or with on-screen angle
                // displayed when in 16:9 preview.
                // Potentially we could use Animation.setAnimationListener(), but we set a
                // separate
                // animation for every icon.
                // Note, this seems to be unneeded due to the fix in DrawPreview for
                // "getRotation() == 180.0f", but good to clear the cached values (e.g., in case
                // we
                // compute them during when the icons are being rotated).
                final Handler handler = new Handler();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (MyDebug.LOG)
                            Log.d(TAG, "onOrientationChanged->postDelayed()");

                        main_activity.getApplicationInterface().getDrawPreview().updateSettings();
                    }
                }, view_rotate_animation_duration + 20);
            }
        }
    }

    public boolean showExposureLockIcon() {
        if (!main_activity.getPreview().supportsExposureLock())
            return false;
        if (main_activity.getApplicationInterface().isCameraExtensionPref()) {
            // not supported for camera extensions
            return false;
        }
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowExposureLockPreferenceKey, true);
    }

    public boolean showWhiteBalanceLockIcon() {
        if (!main_activity.getPreview().supportsWhiteBalanceLock())
            return false;
        if (main_activity.getApplicationInterface().isCameraExtensionPref()) {
            // not supported for camera extensions
            return false;
        }
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowWhiteBalanceLockPreferenceKey, false);
    }

    public boolean showCycleRawIcon() {
        if (!main_activity.getPreview().supportsRaw())
            return false;
        if (!main_activity.getApplicationInterface()
                .isRawAllowed(main_activity.getApplicationInterface().getPhotoMode()))
            return false;
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowCycleRawPreferenceKey, false);
    }

    public boolean showStoreLocationIcon() {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowStoreLocationPreferenceKey, false);
    }

    public boolean showTextStampIcon() {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowTextStampPreferenceKey, false);
    }

    public boolean showStampIcon() {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowStampPreferenceKey, false);
    }

    public boolean showFocusPeakingIcon() {
        if (!main_activity.supportsPreviewBitmaps())
            return false;
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowFocusPeakingPreferenceKey, false);
    }

    public boolean showAutoLevelIcon() {
        // Auto level icon removed from preview.
        return false;
    }

    public boolean showCycleFlashIcon() {
        if (!main_activity.getPreview().supportsFlash())
            return false;
        if (main_activity.getPreview().isVideo())
            return false; // no point showing flash icon in video mode, as we only allow flash auto and
                          // flash torch, and we don't support torch on the on-screen cycle flash icon
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        return sharedPreferences.getBoolean(PreferenceKeys.ShowCycleFlashPreferenceKey, false);
    }

    public boolean showFaceDetectionIcon() {
        // Face detection icon removed from preview (detection itself stays natively active in Photo mode).
        return false;
    }

    public void setImmersiveMode(final boolean immersive_mode) {
        if (MyDebug.LOG)
            Log.d(TAG, "setImmersiveMode: " + immersive_mode);
        this.immersive_mode = immersive_mode;
        main_activity.runOnUiThread(new Runnable() {
            public void run() {
                SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                // if going into immersive mode, the we should set GONE the ones that are set
                // GONE in showGUI(false)
                // final int visibility_gone = immersive_mode ? View.GONE : View.VISIBLE;
                final int visibility = immersive_mode ? View.GONE : View.VISIBLE;
                if (MyDebug.LOG)
                    Log.d(TAG, "setImmersiveMode: set visibility: " + visibility);
                // n.b., don't hide share and trash buttons, as they require immediate user
                // input for us to continue
                View switchCameraButton = main_activity.findViewById(R.id.switch_camera);
                View switchMultiCameraButton = main_activity.findViewById(R.id.switch_multi_camera);
                View switchVideoButton = main_activity.findViewById(R.id.switch_video);
                View exposureButton = main_activity.findViewById(R.id.exposure);
                View exposureLockButton = main_activity.findViewById(R.id.exposure_lock);
                View whiteBalanceLockButton = main_activity.findViewById(R.id.white_balance_lock);
                View cycleRawButton = main_activity.findViewById(R.id.cycle_raw);
                View storeLocationButton = main_activity.findViewById(R.id.store_location);
                View textStampButton = main_activity.findViewById(R.id.text_stamp);
                View stampButton = main_activity.findViewById(R.id.stamp);
                View focusPeakingButton = main_activity.findViewById(R.id.focus_peaking);
                View autoLevelButton = main_activity.findViewById(R.id.auto_level);
                View cycleFlashButton = main_activity.findViewById(R.id.cycle_flash);
                View faceDetectionButton = main_activity.findViewById(R.id.face_detection);
                View audioControlButton = main_activity.findViewById(R.id.audio_control);
                View popupButton = main_activity.findViewById(R.id.popup);
                View galleryButton = main_activity.findViewById(R.id.gallery);
                View settingsButton = main_activity.findViewById(R.id.settings);
                View zoomSeekBar = main_activity.findViewById(R.id.zoom_seekbar);
                View focusSeekBar = main_activity.findViewById(R.id.focus_seekbar);
                View focusBracketingTargetSeekBar = main_activity.findViewById(R.id.focus_bracketing_target_seekbar);
                if (main_activity.getPreview().getCameraControllerManager().getNumberOfCameras() > 1)
                    switchCameraButton.setVisibility(visibility);
                if (main_activity.showSwitchMultiCamIcon())
                    switchMultiCameraButton.setVisibility(visibility);
                switchVideoButton.setVisibility(View.GONE);
                View modeBar = main_activity.findViewById(R.id.oneui_mode_bar);
                if (modeBar != null) {
                    modeBar.setVisibility(immersive_mode ? View.INVISIBLE : View.VISIBLE);
                }
                View statusPill = main_activity.findViewById(R.id.oneui_status_pill);
                if (statusPill != null) {
                    statusPill.setVisibility(main_activity.getPreview().isVideo() ? visibility : View.GONE);
                }
                View topScrim = main_activity.findViewById(R.id.oneui_top_scrim);
                if (topScrim != null) {
                    topScrim.setVisibility(visibility);
                }
                View bottomScrim = main_activity.findViewById(R.id.oneui_bottom_scrim);
                if (bottomScrim != null) {
                    bottomScrim.setVisibility(visibility);
                }
                if (main_activity.supportsExposureButton())
                    exposureButton.setVisibility(visibility);
                if (showExposureLockIcon())
                    exposureLockButton.setVisibility(visibility);
                if (showWhiteBalanceLockIcon())
                    whiteBalanceLockButton.setVisibility(visibility);
                if (showCycleRawIcon())
                    cycleRawButton.setVisibility(visibility);
                if (showStoreLocationIcon())
                    storeLocationButton.setVisibility(visibility);
                if (showTextStampIcon())
                    textStampButton.setVisibility(visibility);
                if (showStampIcon())
                    stampButton.setVisibility(visibility);
                if (showFocusPeakingIcon())
                    focusPeakingButton.setVisibility(visibility);
                if (showAutoLevelIcon())
                    autoLevelButton.setVisibility(visibility);
                if (showCycleFlashIcon())
                    cycleFlashButton.setVisibility(visibility);
                if (showFaceDetectionIcon())
                    faceDetectionButton.setVisibility(visibility);
                if (main_activity.hasAudioControl())
                    audioControlButton.setVisibility(visibility);
                popupButton.setVisibility(View.GONE);
                galleryButton.setVisibility(visibility);
                settingsButton.setVisibility(visibility);
                if (MyDebug.LOG) {
                    Log.d(TAG, "has_zoom: " + main_activity.getPreview().supportsZoom());
                }
                if (main_activity.getPreview().supportsZoom()
                        && sharedPreferences.getBoolean(PreferenceKeys.ShowZoomSliderControlsPreferenceKey, true)) {
                    zoomSeekBar.setVisibility(visibility);
                }
                if (main_activity.showManualFocusSeekbar(false))
                    focusSeekBar.setVisibility(visibility);
                if (main_activity.showManualFocusSeekbar(true))
                    focusBracketingTargetSeekBar.setVisibility(visibility);
                String pref_immersive_mode = sharedPreferences.getString(PreferenceKeys.ImmersiveModePreferenceKey,
                        "immersive_mode_off");
                if (pref_immersive_mode.equals("immersive_mode_everything")) {
                    if (sharedPreferences.getBoolean(PreferenceKeys.ShowTakePhotoPreferenceKey, true)) {
                        View takePhotoButton = main_activity.findViewById(R.id.take_photo);
                        takePhotoButton.setVisibility(visibility);
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            && main_activity.getPreview().isVideoRecording()) {
                        View pauseVideoButton = main_activity.findViewById(R.id.pause_video);
                        pauseVideoButton.setVisibility(visibility);
                    }
                    if (main_activity.getPreview().supportsPhotoVideoRecording()
                            && main_activity.getApplicationInterface().usePhotoVideoRecording()
                            && main_activity.getPreview().isVideoRecording()) {
                        View takePhotoVideoButton = main_activity.findViewById(R.id.take_photo_when_video_recording);
                        takePhotoVideoButton.setVisibility(visibility);
                    }
                    if (main_activity.getApplicationInterface().getGyroSensor().isRecording()) {
                        View cancelPanoramaButton = main_activity.findViewById(R.id.cancel_panorama);
                        cancelPanoramaButton.setVisibility(visibility);
                    }
                }
                if (!immersive_mode) {
                    // make sure the GUI is set up as expected
                    showGUI();
                }
            }
        });
    }

    public boolean inImmersiveMode() {
        return immersive_mode;
    }

    public void showGUI(final boolean show, final boolean is_video) {
        if (MyDebug.LOG) {
            Log.d(TAG, "showGUI: " + show);
            Log.d(TAG, "is_video: " + is_video);
        }
        if (is_video)
            this.show_gui_video = show;
        else
            this.show_gui_photo = show;
        showGUI();
    }

    public void showGUI() {
        if (MyDebug.LOG) {
            Log.d(TAG, "showGUI");
            Log.d(TAG, "show_gui_photo: " + show_gui_photo);
            Log.d(TAG, "show_gui_video: " + show_gui_video);
        }
        if (inImmersiveMode())
            return;
        if ((show_gui_photo || show_gui_video) && main_activity.usingKitKatImmersiveMode()) {
            // call to reset the timer
            main_activity.initImmersiveMode();
        }
        main_activity.runOnUiThread(new Runnable() {
            public void run() {
                final boolean is_panorama_recording = main_activity.getApplicationInterface().getGyroSensor()
                        .isRecording();
                final int visibility = is_panorama_recording ? View.GONE
                        : (show_gui_photo && show_gui_video) ? View.VISIBLE : View.GONE; // for UI that is hidden while
                                                                                         // taking photo or video
                final int visibility_video = is_panorama_recording ? View.GONE
                        : show_gui_photo ? View.VISIBLE : View.GONE; // for UI that is only hidden while taking photo
                View settingsButton = main_activity.findViewById(R.id.settings);
                View switchCameraButton = main_activity.findViewById(R.id.switch_camera);
                View switchMultiCameraButton = main_activity.findViewById(R.id.switch_multi_camera);
                View switchVideoButton = main_activity.findViewById(R.id.switch_video);
                View exposureButton = main_activity.findViewById(R.id.exposure);
                View exposureLockButton = main_activity.findViewById(R.id.exposure_lock);
                View whiteBalanceLockButton = main_activity.findViewById(R.id.white_balance_lock);
                View cycleRawButton = main_activity.findViewById(R.id.cycle_raw);
                View storeLocationButton = main_activity.findViewById(R.id.store_location);
                View textStampButton = main_activity.findViewById(R.id.text_stamp);
                View stampButton = main_activity.findViewById(R.id.stamp);
                View focusPeakingButton = main_activity.findViewById(R.id.focus_peaking);
                View autoLevelButton = main_activity.findViewById(R.id.auto_level);
                View cycleFlashButton = main_activity.findViewById(R.id.cycle_flash);
                View faceDetectionButton = main_activity.findViewById(R.id.face_detection);
                View audioControlButton = main_activity.findViewById(R.id.audio_control);
                View popupButton = main_activity.findViewById(R.id.popup);
                settingsButton.setVisibility(visibility_video); // still allow settings when recording video - arguably
                                                                // we shouldn't, but looks wierd given that the other
                                                                // default icons aren't hidden when recording video
                if (main_activity.getPreview().getCameraControllerManager().getNumberOfCameras() > 1)
                    switchCameraButton.setVisibility(visibility);
                if (main_activity.showSwitchMultiCamIcon())
                    switchMultiCameraButton.setVisibility(visibility);
                switchVideoButton.setVisibility(View.GONE);
                View modeBar = main_activity.findViewById(R.id.oneui_mode_bar);
                if (modeBar != null) {
                    modeBar.setVisibility(visibility == View.VISIBLE ? View.VISIBLE : View.INVISIBLE);
                }
                View galleryButton = main_activity.findViewById(R.id.gallery);
                if (galleryButton != null) {
                    galleryButton.setVisibility(visibility == View.VISIBLE ? View.VISIBLE : View.INVISIBLE);
                }
                View statusPill = main_activity.findViewById(R.id.oneui_status_pill);
                if (statusPill != null) {
                    statusPill.setVisibility(main_activity.getPreview().isVideo() ? visibility_video : View.GONE);
                }
                View topScrim = main_activity.findViewById(R.id.oneui_top_scrim);
                if (topScrim != null) {
                    topScrim.setVisibility(visibility_video);
                }
                View bottomScrim = main_activity.findViewById(R.id.oneui_bottom_scrim);
                if (bottomScrim != null) {
                    bottomScrim.setVisibility(visibility_video);
                }
                if (main_activity.supportsExposureButton())
                    exposureButton.setVisibility(visibility_video); // still allow exposure when recording video
                if (showExposureLockIcon())
                    exposureLockButton.setVisibility(visibility_video); // still allow exposure lock when recording
                                                                        // video
                if (showWhiteBalanceLockIcon())
                    whiteBalanceLockButton.setVisibility(visibility_video); // still allow white balance lock when
                                                                            // recording video
                if (showCycleRawIcon())
                    cycleRawButton.setVisibility(visibility);
                if (showStoreLocationIcon())
                    storeLocationButton.setVisibility(visibility);
                if (showTextStampIcon())
                    textStampButton.setVisibility(visibility);
                if (showStampIcon())
                    stampButton.setVisibility(visibility);
                if (showFocusPeakingIcon())
                    focusPeakingButton.setVisibility(visibility);
                if (showAutoLevelIcon())
                    autoLevelButton.setVisibility(visibility);
                if (showCycleFlashIcon())
                    cycleFlashButton.setVisibility(visibility);
                if (showFaceDetectionIcon())
                    faceDetectionButton.setVisibility(visibility);
                if (main_activity.hasAudioControl())
                    audioControlButton.setVisibility(visibility);
                if (!(show_gui_photo && show_gui_video)) {
                    closePopup(); // we still allow the popup when recording video, but need to update the UI (so
                                  // it only shows flash options), so easiest to just close
                    closeOneUiVideoSizePopover();
                }

                View remoteConnectedIcon = main_activity.findViewById(R.id.kraken_icon);
                if (main_activity.getBluetoothRemoteControl().remoteConnected()) {
                    if (MyDebug.LOG)
                        Log.d(TAG, "Remote control connected");
                    remoteConnectedIcon.setVisibility(View.VISIBLE);
                } else {
                    if (MyDebug.LOG)
                        Log.d(TAG, "Remote control DISconnected");
                    remoteConnectedIcon.setVisibility(View.GONE);
                }
                popupButton.setVisibility(View.GONE); // moved to bottom-right 4-dot button (oneui_quick_drawer_toggle)
                applyIosPhotoChrome();

                if (show_gui_photo && show_gui_video) {
                    layoutUI(); // needed for "top" UIPlacement, to auto-arrange the buttons
                } else {
                    closeOneUiQuickDrawer();
                    updateOneUiQuickDrawerToggle();
                    updateZoomPresets();
                    syncZoomSliderVisibility();
                }
            }
        });
    }

    public void updateExposureLockIcon() {
        ImageButton view = main_activity.findViewById(R.id.exposure_lock);
        boolean enabled = main_activity.getPreview().isExposureLocked();
        view.setImageResource(enabled ? R.drawable.exposure_locked : R.drawable.exposure_unlocked);
        view.setBackgroundResource(enabled ? R.drawable.oneui_popup_option_selected : R.drawable.oneui_popup_option_normal);
        view.setContentDescription(
                main_activity.getResources().getString(enabled ? R.string.exposure_unlock : R.string.exposure_lock));
    }

    public void updateWhiteBalanceLockIcon() {
        ImageButton view = main_activity.findViewById(R.id.white_balance_lock);
        boolean enabled = main_activity.getPreview().isWhiteBalanceLocked();
        view.setImageResource(enabled ? R.drawable.white_balance_locked : R.drawable.white_balance_unlocked);
        view.setBackgroundResource(enabled ? R.drawable.oneui_popup_option_selected : R.drawable.oneui_popup_option_normal);
        view.setContentDescription(main_activity.getResources()
                .getString(enabled ? R.string.white_balance_unlock : R.string.white_balance_lock));
    }

    public void updateCycleRawIcon() {
        ApplicationInterface.RawPref raw_pref = main_activity.getApplicationInterface().getRawPref();
        ImageButton view = main_activity.findViewById(R.id.cycle_raw);
        if (raw_pref == ApplicationInterface.RawPref.RAWPREF_JPEG_DNG) {
            if (main_activity.getApplicationInterface().isRawOnly()) {
                // actually RAW only
                view.setImageResource(R.drawable.raw_only_icon);
            } else {
                view.setImageResource(R.drawable.raw_icon);
            }
        } else {
            view.setImageResource(R.drawable.raw_off_icon);
        }
    }

    public void updateStoreLocationIcon() {
        ImageButton view = main_activity.findViewById(R.id.store_location);
        boolean enabled = main_activity.getApplicationInterface().getGeotaggingPref();
        view.setImageResource(enabled ? R.drawable.ic_gps_fixed_red_48dp : R.drawable.ic_gps_fixed_white_48dp);
        view.setContentDescription(main_activity.getResources()
                .getString(enabled ? R.string.preference_location_disable : R.string.preference_location_enable));
    }

    public void updateTextStampIcon() {
        ImageButton view = main_activity.findViewById(R.id.text_stamp);
        boolean enabled = !main_activity.getApplicationInterface().getTextStampPref().isEmpty();
        view.setImageResource(
                enabled ? R.drawable.baseline_text_fields_red_48 : R.drawable.baseline_text_fields_white_48);
    }

    public void updateStampIcon() {
        ImageButton view = main_activity.findViewById(R.id.stamp);
        boolean enabled = main_activity.getApplicationInterface().getStampPref().equals("preference_stamp_yes");
        view.setImageResource(enabled ? R.drawable.ic_text_format_red_48dp : R.drawable.ic_text_format_white_48dp);
        view.setContentDescription(
                main_activity.getResources().getString(enabled ? R.string.stamp_disable : R.string.stamp_enable));
    }

    public void updateFocusPeakingIcon() {
        ImageButton view = main_activity.findViewById(R.id.focus_peaking);
        boolean enabled = main_activity.getApplicationInterface().getFocusPeakingPref();
        view.setImageResource(enabled ? R.drawable.key_visualizer_red : R.drawable.key_visualizer);
        view.setContentDescription(main_activity.getResources()
                .getString(enabled ? R.string.focus_peaking_disable : R.string.focus_peaking_enable));
    }

    public void updateAutoLevelIcon() {
        ImageButton view = main_activity.findViewById(R.id.auto_level);
        boolean enabled = main_activity.getApplicationInterface().getAutoStabilisePref();
        view.setImageResource(enabled ? R.drawable.auto_stabilise_icon_red : R.drawable.auto_stabilise_icon);
        view.setContentDescription(main_activity.getResources()
                .getString(enabled ? R.string.auto_level_disable : R.string.auto_level_enable));
    }

    public void updateCycleFlashIcon() {
        // n.b., read from preview rather than saved application preference - so the
        // icon updates correctly when in flash
        // auto mode, but user switches to manual ISO where flash auto isn't supported
        String flash_value = main_activity.getPreview().getCurrentFlashValue();
        if (flash_value != null) {
            ImageButton view = main_activity.findViewById(R.id.cycle_flash);
            switch (flash_value) {
                case "flash_off":
                    view.setImageResource(R.drawable.flash_off);
                    break;
                case "flash_auto":
                case "flash_frontscreen_auto":
                    view.setImageResource(R.drawable.flash_auto);
                    break;
                case "flash_on":
                case "flash_frontscreen_on":
                    view.setImageResource(R.drawable.flash_on);
                    break;
                case "flash_torch":
                case "flash_frontscreen_torch":
                    view.setImageResource(R.drawable.baseline_highlight_white_48);
                    break;
                case "flash_red_eye":
                    view.setImageResource(R.drawable.baseline_remove_red_eye_white_48);
                    break;
                default:
                    // just in case??
                    Log.e(TAG, "unknown flash value " + flash_value);
                    view.setImageResource(R.drawable.flash_off);
                    break;
            }
        } else {
            ImageButton view = main_activity.findViewById(R.id.cycle_flash);
            view.setImageResource(R.drawable.flash_off);
        }
    }

    public void updateFaceDetectionIcon() {
        ImageButton view = main_activity.findViewById(R.id.face_detection);
        boolean enabled = main_activity.getApplicationInterface().getFaceDetectionPref();
        view.setImageResource(enabled ? R.drawable.ic_face_red_48dp : R.drawable.ic_face_white_48dp);
        view.setContentDescription(main_activity.getResources()
                .getString(enabled ? R.string.face_detection_disable : R.string.face_detection_enable));
    }

    public void updateOnScreenIcons() {
        if (MyDebug.LOG)
            Log.d(TAG, "updateOnScreenIcons");
        this.updateExposureLockIcon();
        this.updateWhiteBalanceLockIcon();
        this.updateCycleRawIcon();
        this.updateStoreLocationIcon();
        this.updateTextStampIcon();
        this.updateStampIcon();
        this.updateFocusPeakingIcon();
        this.updateAutoLevelIcon();
        this.updateCycleFlashIcon();
        this.updateFaceDetectionIcon();
        this.updateOmtStreamingIcon();
    }

    /**
     * Update the OMT streaming button visibility based on preferences.
     */
    public void updateOmtStreamingIcon() {
        View button = main_activity.findViewById(R.id.omt_streaming);
        if (button != null) {
            SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
            boolean enabled = sharedPreferences.getBoolean(PreferenceKeys.OmtStreamingEnabledKey, true);
            button.setVisibility(enabled ? View.VISIBLE : View.GONE);
        }
        updateOneUiQuickDrawerToggle();
    }

    public void audioControlStarted() {
        ImageButton view = main_activity.findViewById(R.id.audio_control);
        view.setImageResource(R.drawable.ic_mic_red_48dp);
        view.setContentDescription(main_activity.getResources().getString(R.string.audio_control_stop));
    }

    public void audioControlStopped() {
        ImageButton view = main_activity.findViewById(R.id.audio_control);
        view.setImageResource(R.drawable.ic_mic_white_48dp);
        view.setContentDescription(main_activity.getResources().getString(R.string.audio_control_start));
    }

    public boolean isExposureUIOpen() {
        View exposure_seek_bar = main_activity.findViewById(R.id.exposure_container);
        int exposure_visibility = exposure_seek_bar.getVisibility();
        View manual_exposure_seek_bar = main_activity.findViewById(R.id.manual_exposure_container);
        int manual_exposure_visibility = manual_exposure_seek_bar.getVisibility();
        return exposure_visibility == View.VISIBLE || manual_exposure_visibility == View.VISIBLE;
    }

    /**
     * Opens or close the exposure settings (ISO, white balance, etc)
     */
    public void toggleExposureUI() {
        if (MyDebug.LOG)
            Log.d(TAG, "toggleExposureUI");
        closePopup();
        mSelectingExposureUIElement = false;
        if (isExposureUIOpen()) {
            closeExposureUI();
        } else if (main_activity.getPreview().getCameraController() != null
                && !main_activity.getPreview().isPreviewStarting() && main_activity.supportsExposureButton()) {
            // make sure preview is not starting - risk here is if preview is currently
            // opening on
            // background thread - don't want to open exposure UI that would allow being
            // able to change settings that would then require restarting the preview
            setupExposureUI();
            if (main_activity.getBluetoothRemoteControl().remoteEnabled()) {
                initRemoteControlForExposureUI();
            }
        }
    }

    /**
     * Activates Manual ISO & Shutter Speed (preserving current metered ISO & exposure time so
     * preview brightness doesn't jump) and immediately opens the ISO & Shutter slider panel.
     */
    public void openManualIsoShutterUI() {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null || !preview.supportsISORange()) {
            return;
        }
        closePopup();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        String oldIso = prefs.getString(PreferenceKeys.ISOPreferenceKey, CameraController.ISO_DEFAULT);
        if (oldIso.equals(CameraController.ISO_DEFAULT)) {
            SharedPreferences.Editor editor = prefs.edit();
            int iso = preview.getCameraController().captureResultHasIso()
                    ? preview.getCameraController().captureResultIso() : 200;
            iso = Math.max(preview.getMinimumISO(), Math.min(preview.getMaximumISO(), iso));
            editor.putString(PreferenceKeys.ISOPreferenceKey, String.valueOf(iso));
            if (preview.getCameraController().captureResultHasExposureTime()) {
                editor.putLong(PreferenceKeys.ExposureTimePreferenceKey,
                        preview.getCameraController().captureResultExposureTime());
            }
            editor.apply();
            main_activity.updateForSettings(true, "");
        }
        setupExposureUI();
    }

    /**
     * Manual exposure from the iOS drawer. iso / exposureTimeNs of -1 keep the current (or metered)
     * value. Switching from auto needs a camera reconfigure; once manual, values apply live.
     */
    public void applyManualExposure(int iso, long exposureTimeNs) {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null || !preview.supportsISORange())
            return;
        CameraController cc = preview.getCameraController();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        boolean wasAuto = prefs.getString(PreferenceKeys.ISOPreferenceKey, CameraController.ISO_DEFAULT)
                .equals(CameraController.ISO_DEFAULT);
        if (wasAuto) {
            int newIso = iso > 0 ? iso : (cc.captureResultHasIso() ? cc.captureResultIso() : 200);
            newIso = Math.max(preview.getMinimumISO(), Math.min(preview.getMaximumISO(), newIso));
            long newTime = exposureTimeNs > 0 ? exposureTimeNs
                    : (cc.captureResultHasExposureTime() ? cc.captureResultExposureTime() : 1000000000L / 60);
            prefs.edit().putString(PreferenceKeys.ISOPreferenceKey, String.valueOf(newIso))
                    .putLong(PreferenceKeys.ExposureTimePreferenceKey, newTime).apply();
            main_activity.updateForSettings(true, "");
        } else {
            if (iso > 0) {
                int v = Math.max(preview.getMinimumISO(), Math.min(preview.getMaximumISO(), iso));
                if (cc.setISO(v))
                    main_activity.getApplicationInterface().setISOPref(String.valueOf(v));
            }
            if (exposureTimeNs > 0 && preview.supportsExposureTime()) {
                long v = Math.max(preview.getMinimumExposureTime(), Math.min(preview.getMaximumExposureTime(), exposureTimeNs));
                if (cc.setExposureTime(v))
                    main_activity.getApplicationInterface().setExposureTimePref(v);
            }
        }
        updateManualExposureValueLabels();
    }

    /** AF (continuous) or MF (shows the manual focus slider) from the iOS drawer. */
    public void setManualFocusMode(boolean manual) {
        Preview preview = main_activity.getPreview();
        if (preview == null)
            return;
        if (manual) {
            List<String> supported = preview.getSupportedFocusValues();
            if (supported != null && supported.contains("focus_mode_manual2"))
                preview.updateFocus("focus_mode_manual2", false, false);
        } else {
            ensureFastAutoFocus(preview, preview.isVideo());
        }
        syncFocusSliderPosition();
    }

    /** Resets Manual ISO & Shutter Speed back to Auto Exposure. */
    public void setAutoExposureMode() {
        Preview preview = main_activity.getPreview();
        if (preview == null) return;
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(main_activity);
        String oldIso = prefs.getString(PreferenceKeys.ISOPreferenceKey, CameraController.ISO_DEFAULT);
        boolean hwManual = (preview.getCameraController() != null && preview.getCameraController().isManualISO());
        if (!oldIso.equals(CameraController.ISO_DEFAULT) || hwManual) {
            SharedPreferences.Editor editor = prefs.edit();
            editor.putString(PreferenceKeys.ISOPreferenceKey, CameraController.ISO_DEFAULT);
            editor.putLong(PreferenceKeys.ExposureTimePreferenceKey, CameraController.EXPOSURE_TIME_DEFAULT);
            editor.apply();
            main_activity.updateForSettings(true, "");
        }
        if (isExposureUIOpen()) {
            setupExposureUI();
        } else {
            updateManualExposureValueLabels();
        }
    }

    private void initRemoteControlForExposureUI() {
        if (MyDebug.LOG)
            Log.d(TAG, "initRemoteControlForExposureUI");
        if (isExposureUIOpen()) { // just in case
            remote_control_mode = true;
            mExposureLine = 0;
            highlightExposureUILine(true);
        }
    }

    private void clearRemoteControlForExposureUI() {
        if (MyDebug.LOG)
            Log.d(TAG, "clearRemoteControlForExposureUI");
        if (isExposureUIOpen() && remote_control_mode) {
            remote_control_mode = false;
            resetExposureUIHighlights();
        }
    }

    private void resetExposureUIHighlights() {
        if (MyDebug.LOG)
            Log.d(TAG, "resetExposureUIHighlights");
        ViewGroup iso_buttons_container = main_activity.findViewById(R.id.iso_buttons); // Shown when Camera API2
                                                                                        // enabled
        View exposure_seek_bar = main_activity.findViewById(R.id.exposure_container);
        View shutter_seekbar = main_activity.findViewById(R.id.exposure_time_seekbar);
        View iso_seekbar = main_activity.findViewById(R.id.iso_seekbar);
        View wb_seekbar = main_activity.findViewById(R.id.white_balance_seekbar);
        // Set all lines to black
        iso_buttons_container.setBackgroundColor(Color.TRANSPARENT);
        exposure_seek_bar.setBackgroundColor(Color.TRANSPARENT);
        shutter_seekbar.setBackgroundColor(Color.TRANSPARENT);
        iso_seekbar.setBackgroundColor(Color.TRANSPARENT);
        wb_seekbar.setBackgroundColor(Color.TRANSPARENT);
    }

    /**
     * Highlights the relevant line on the Exposure UI based on
     * the value of mExposureLine
     *
     */
    private void highlightExposureUILine(boolean selectNext) {
        if (MyDebug.LOG)
            Log.d(TAG, "highlightExposureUILine: " + selectNext);
        if (!isExposureUIOpen()) { // Safety check
            return;
        }
        ViewGroup iso_buttons_container = main_activity.findViewById(R.id.iso_buttons); // Shown when Camera API2
                                                                                        // enabled
        View exposure_seek_bar = main_activity.findViewById(R.id.exposure_container);
        View shutter_seekbar = main_activity.findViewById(R.id.exposure_time_seekbar);
        View iso_seekbar = main_activity.findViewById(R.id.iso_seekbar);
        View wb_seekbar = main_activity.findViewById(R.id.white_balance_seekbar);
        // Our order for lines is:
        // - ISO buttons
        // - ISO slider
        // - Shutter speed
        // - exposure seek bar
        if (MyDebug.LOG)
            Log.d(TAG, "mExposureLine: " + mExposureLine);
        mExposureLine = (mExposureLine + 5) % 5;
        if (MyDebug.LOG)
            Log.d(TAG, "mExposureLine modulo: " + mExposureLine);
        if (selectNext) {
            if (mExposureLine == 0 && !iso_buttons_container.isShown())
                mExposureLine++;
            if (mExposureLine == 1 && !iso_seekbar.isShown())
                mExposureLine++;
            if (mExposureLine == 2 && !shutter_seekbar.isShown())
                mExposureLine++;
            if ((mExposureLine == 3) && !exposure_seek_bar.isShown())
                mExposureLine++;
            if ((mExposureLine == 4) && !wb_seekbar.isShown())
                mExposureLine++;
        } else {
            // Select previous
            if (mExposureLine == 4 && !wb_seekbar.isShown())
                mExposureLine--;
            if (mExposureLine == 3 && !exposure_seek_bar.isShown())
                mExposureLine--;
            if (mExposureLine == 2 && !shutter_seekbar.isShown())
                mExposureLine--;
            if (mExposureLine == 1 && !iso_seekbar.isShown())
                mExposureLine--;
            if (mExposureLine == 0 && !iso_buttons_container.isShown())
                mExposureLine--;
        }
        if (MyDebug.LOG)
            Log.d(TAG, "after skipping: mExposureLine: " + mExposureLine);
        mExposureLine = (mExposureLine + 5) % 5;
        if (MyDebug.LOG)
            Log.d(TAG, "after skipping: mExposureLine modulo: " + mExposureLine);
        resetExposureUIHighlights();

        if (mExposureLine == 0) {
            iso_buttons_container.setBackgroundColor(highlightColor);
            // iso_buttons_container.setAlpha(0.5f);
        } else if (mExposureLine == 1) {
            iso_seekbar.setBackgroundColor(highlightColor);
            // iso_seekbar.setAlpha(0.5f);
        } else if (mExposureLine == 2) {
            shutter_seekbar.setBackgroundColor(highlightColor);
            // shutter_seekbar.setAlpha(0.5f);
        } else if (mExposureLine == 3) { //
            exposure_seek_bar.setBackgroundColor(highlightColor);
            // exposure_seek_bar.setAlpha(0.5f);
        } else if (mExposureLine == 4) {
            wb_seekbar.setBackgroundColor(highlightColor);
            // wb_seekbar.setAlpha(0.5f);
        }
    }

    private void nextExposureUILine() {
        mExposureLine++;
        highlightExposureUILine(true);
    }

    private void previousExposureUILine() {
        mExposureLine--;
        highlightExposureUILine(false);
    }

    /**
     * Our order for lines is:
     * -0: ISO buttons
     * -1: ISO slider
     * -2: Shutter speed
     * -3: exposure seek bar
     */
    private void nextExposureUIItem() {
        if (MyDebug.LOG)
            Log.d(TAG, "nextExposureUIItem");
        switch (mExposureLine) {
            case 0:
                nextIsoItem(false);
                break;
            case 1:
                changeSeekbar(R.id.iso_seekbar, 10);
                break;
            case 2:
                changeSeekbar(R.id.exposure_time_seekbar, 5);
                break;
            case 3:
                // changeSeekbar(R.id.exposure_seekbar, 1);
                // call via MainActivity.changeExposure(), to handle repeated zeroes
                main_activity.changeExposure(1);
                break;
            case 4:
                changeSeekbar(R.id.white_balance_seekbar, 3);
                break;
        }
    }

    private void previousExposureUIItem() {
        if (MyDebug.LOG)
            Log.d(TAG, "previousExposureUIItem");
        switch (mExposureLine) {
            case 0:
                nextIsoItem(true);
                break;
            case 1:
                changeSeekbar(R.id.iso_seekbar, -10);
                break;
            case 2:
                changeSeekbar(R.id.exposure_time_seekbar, -5);
                break;
            case 3:
                // changeSeekbar(R.id.exposure_seekbar, -1);
                // call via MainActivity.changeExposure(), to handle repeated zeroes
                main_activity.changeExposure(-1);
                break;
            case 4:
                changeSeekbar(R.id.white_balance_seekbar, -3);
                break;
        }
    }

    private void nextIsoItem(boolean previous) {
        if (MyDebug.LOG)
            Log.d(TAG, "nextIsoItem: " + previous);
        // Find current ISO
        final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        String current_iso = sharedPreferences.getString(PreferenceKeys.ISOPreferenceKey, CameraController.ISO_DEFAULT);
        int count = iso_buttons.size();
        int step = previous ? -1 : 1;
        boolean found = false;
        for (int i = 0; i < count; i++) {
            Button button = (Button) iso_buttons.get(i);
            String button_text = String.valueOf(button.getText());
            if (ISOTextEquals(button_text, current_iso)) {
                found = true;
                // Select next one, unless it's "Manual", which we skip since
                // it's not practical in remote mode.
                Button nextButton = (Button) iso_buttons.get((i + count + step) % count);
                String nextButton_text = String.valueOf(nextButton.getText());
                if (nextButton_text.contains("m")) {
                    nextButton = (Button) iso_buttons.get((i + count + 2 * step) % count);
                }
                nextButton.callOnClick();
                break;
            }
        }
        if (!found) {
            // For instance, we are in ISO manual mode and "M" is selected. default
            // back to "Auto" to avoid being stuck since we're with a remote control
            iso_buttons.get(0).callOnClick();
        }
    }

    /**
     * Select element on exposure UI. Based on the value of mExposureLine
     * // Our order for lines is:
     * // - ISO buttons
     * // - ISO slider
     * // - Shutter speed
     * // - exposure seek bar
     */
    private void selectExposureUILine() {
        if (MyDebug.LOG)
            Log.d(TAG, "selectExposureUILine");
        if (!isExposureUIOpen()) { // Safety check
            return;
        }

        if (mExposureLine == 0) { // ISO presets
            ViewGroup iso_buttons_container = main_activity.findViewById(R.id.iso_buttons);
            iso_buttons_container.setBackgroundColor(highlightColorExposureUIElement);
            // iso_buttons_container.setAlpha(1f);
            final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
            String current_iso = sharedPreferences.getString(PreferenceKeys.ISOPreferenceKey,
                    CameraController.ISO_DEFAULT);
            // if the manual ISO value isn't one of the "preset" values, then instead
            // highlight the manual ISO icon
            boolean found = false;
            Button manualButton = null;
            for (View view : iso_buttons) {
                Button button = (Button) view;
                String button_text = String.valueOf(button.getText());
                if (ISOTextEquals(button_text, current_iso)) {
                    PopupView.setButtonSelected(button, true);
                    // button.setBackgroundColor(highlightColorExposureUIElement);
                    // button.setAlpha(0.3f);
                    found = true;
                } else {
                    if (button_text.contains("m")) {
                        manualButton = button;
                    }
                    PopupView.setButtonSelected(button, false);
                    button.setBackgroundColor(Color.TRANSPARENT);
                }
            }
            if (!found && manualButton != null) {
                // We are in manual ISO, highlight the "M" button
                PopupView.setButtonSelected(manualButton, true);
                manualButton.setBackgroundColor(highlightColorExposureUIElement);
                // manualButton.setAlpha(0.3f);
            }
            mSelectingExposureUIElement = true;
        } else if (mExposureLine == 1) {
            // ISO seek bar - change color
            View seek_bar = main_activity.findViewById(R.id.iso_seekbar);
            // seek_bar.setAlpha(0.1f);
            seek_bar.setBackgroundColor(highlightColorExposureUIElement);
            mSelectingExposureUIElement = true;
        } else if (mExposureLine == 2) {
            // ISO seek bar - change color
            View seek_bar = main_activity.findViewById(R.id.exposure_time_seekbar);
            // seek_bar.setAlpha(0.1f);
            seek_bar.setBackgroundColor(highlightColorExposureUIElement);
            mSelectingExposureUIElement = true;
        } else if (mExposureLine == 3) {
            // Exposure compensation
            View container = main_activity.findViewById(R.id.exposure_container);
            // container.setAlpha(0.1f);
            container.setBackgroundColor(highlightColorExposureUIElement);
            mSelectingExposureUIElement = true;
        } else if (mExposureLine == 4) {
            // Manual white balance
            View container = main_activity.findViewById(R.id.white_balance_seekbar);
            // container.setAlpha(0.1f);
            container.setBackgroundColor(highlightColorExposureUIElement);
            mSelectingExposureUIElement = true;
        }
    }

    /**
     * Returns the height of the device in dp (or width in portrait mode), allowing
     * for space for the
     * on-screen UI icons.
     * 
     * @param centred If true, then find the max height for a view that will be
     *                centred.
     */
    int getMaxHeightDp(boolean centred) {
        // ensure we have display for landscape orientation (even if we ever allow Open
        // Camera
        Point display_size = new Point();
        main_activity.getApplicationInterface().getDisplaySize(display_size, true);

        // normally we should always have heightPixels < widthPixels, but good not to
        // assume we're running in landscape orientation
        int smaller_dim = Math.min(display_size.x, display_size.y);
        // the smaller dimension should limit the width, due to when held in portrait
        final float scale = main_activity.getResources().getDisplayMetrics().density;
        int dpHeight = (int) (smaller_dim / scale);
        if (MyDebug.LOG) {
            Log.d(TAG, "display size: " + display_size.x + " x " + display_size.y);
            Log.d(TAG, "dpHeight: " + dpHeight);
        }
        // allow space for the icons at top/right of screen
        int margin = centred ? 120 : 50;
        dpHeight -= margin;
        return dpHeight;
    }

    public boolean isSelectingExposureUIElement() {
        if (MyDebug.LOG)
            Log.d(TAG, "isSelectingExposureUIElement returns:" + mSelectingExposureUIElement);
        return mSelectingExposureUIElement;
    }

    /**
     * Process a press to the "Up" button on a remote. Called from MainActivity.
     * 
     * @return true if an action was taken
     */
    public boolean processRemoteUpButton() {
        if (MyDebug.LOG)
            Log.d(TAG, "processRemoteUpButton");
        boolean didProcess = false;
        if (popupIsOpen()) {
            didProcess = true;
            if (selectingIcons()) {
                previousPopupIcon();
            } else if (selectingLines()) {
                previousPopupLine();
            }
        } else if (isExposureUIOpen()) {
            didProcess = true;
            if (isSelectingExposureUIElement()) {
                nextExposureUIItem();
            } else {
                previousExposureUILine();
            }
        }
        return didProcess;
    }

    /**
     * Process a press to the "Down" button on a remote. Called from MainActivity.
     * 
     * @return true if an action was taken
     */
    public boolean processRemoteDownButton() {
        if (MyDebug.LOG)
            Log.d(TAG, "processRemoteDownButton");
        boolean didProcess = false;
        if (popupIsOpen()) {
            if (selectingIcons()) {
                nextPopupIcon();
            } else if (selectingLines()) {
                nextPopupLine();
            }
            didProcess = true;
        } else if (isExposureUIOpen()) {
            if (isSelectingExposureUIElement()) {
                previousExposureUIItem();
            } else {
                nextExposureUILine();
            }
            didProcess = true;
        }
        return didProcess;
    }

    private List<View> iso_buttons;
    private int iso_button_manual_index = -1;
    private final static String manual_iso_value = "m";

    /**
     * Opens the exposure UI if not already open, and sets up or updates the UI.
     */
    public void setupExposureUI() {
        if (MyDebug.LOG)
            Log.d(TAG, "setupExposureUI");
        test_ui_buttons.clear();
        final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
        final Preview preview = main_activity.getPreview();
        closeOneUiQuickDrawer();
        oneui_zoom_slider_expanded = false;
        ImageButton view = main_activity.findViewById(R.id.exposure);
        boolean isProModeBtn = (oneui_pro_mode && preview != null && !preview.isVideo());
        view.setImageResource(isProModeBtn ? R.drawable.iso_icon : R.drawable.ev_icon);
        view.setColorFilter(ContextCompat.getColor(main_activity, R.color.oneui_accent_amber));
        LiquidGlass.applyCircle(view);
        View sliders_container = main_activity.findViewById(R.id.sliders_container);
        sliders_container.setVisibility(View.VISIBLE);
        updateProFocusToggleUI();
        syncZoomSliderVisibility();
        Animation animation = AnimationUtils.loadAnimation(main_activity, R.anim.fade_in);
        sliders_container.startAnimation(animation);
        ViewGroup iso_buttons_container = main_activity.findViewById(R.id.iso_buttons);
        iso_buttons_container.removeAllViews();
        List<String> supported_isos;
        if (preview.isVideoRecording()) {
            supported_isos = null;
        } else if (preview.supportsISORange()) {
            if (MyDebug.LOG)
                Log.d(TAG, "supports ISO range");
            int min_iso = preview.getMinimumISO();
            int max_iso = preview.getMaximumISO();
            List<String> values = new ArrayList<>();
            values.add(CameraController.ISO_DEFAULT);
            iso_button_manual_index = -1;
            int[] iso_values = { 50, 100, 200, 400, 800, 1600, 3200, 6400 };
            values.add(ISOToButtonText(min_iso));
            for (int iso_value : iso_values) {
                if (iso_value > min_iso && iso_value < max_iso) {
                    values.add(ISOToButtonText(iso_value));
                }
            }
            values.add(ISOToButtonText(max_iso));
            supported_isos = values;
        } else {
            supported_isos = preview.getSupportedISOs();
            iso_button_manual_index = -1;
        }
        String current_iso = sharedPreferences.getString(PreferenceKeys.ISOPreferenceKey, CameraController.ISO_DEFAULT);
        // if the manual ISO value isn't one of the "preset" values, then instead
        // highlight the manual ISO icon
        if (!current_iso.equals(CameraController.ISO_DEFAULT) && supported_isos != null
                && supported_isos.contains(manual_iso_value) && !supported_isos.contains(current_iso))
            current_iso = manual_iso_value;

        // Compact tactile One UI pill chips for ISO (Auto · 50 · 100 · 200 · 400 · 800 · 1600 · 3200)
        iso_buttons = new ArrayList<>();
        if (supported_isos != null) {
            final int activeIsoColor = ContextCompat.getColor(main_activity, R.color.oneui_accent_amber);
            final int normalIsoColor = ContextCompat.getColor(main_activity, R.color.oneui_text_primary);
            for (int i = 0; i < supported_isos.size(); i++) {
                final String option = supported_isos.get(i);
                final boolean selected = option.equals(current_iso);
                Button btn = new Button(main_activity);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
                blp.setMargins(dp(2), 0, dp(4), 0);
                btn.setLayoutParams(blp);
                btn.setMinimumWidth(dp(44));
                btn.setMinWidth(dp(44));
                btn.setMinimumHeight(dp(32));
                btn.setMinHeight(dp(32));
                btn.setPadding(dp(10), 0, dp(10), 0);
                btn.setAllCaps(false);
                btn.setSingleLine(true);
                btn.setGravity(Gravity.CENTER);
                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                btn.setFontFeatureSettings("tnum");
                String label = CameraController.ISO_DEFAULT.equals(option) ? "Auto" : option.replace("ISO", "");
                btn.setText(label);
                btn.setTextColor(selected ? activeIsoColor : normalIsoColor);
                btn.setBackgroundResource(selected
                        ? R.drawable.oneui_popup_option_selected
                        : R.drawable.oneui_popup_option_normal);
                btn.setTag(option);
                btn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        String old_iso = sharedPreferences.getString(PreferenceKeys.ISOPreferenceKey,
                                CameraController.ISO_DEFAULT);
                        editor.putString(PreferenceKeys.ISOPreferenceKey, option);
                        String toast_option = option;

                        if (preview.supportsISORange()) {
                            if (option.equals(CameraController.ISO_DEFAULT)) {
                                editor.putLong(PreferenceKeys.ExposureTimePreferenceKey,
                                        CameraController.EXPOSURE_TIME_DEFAULT);
                                editor.apply();
                                preview.showToast(null, "ISO: Auto", 0, true);
                                main_activity.updateForSettings(true, "");
                            } else if (old_iso.equals(CameraController.ISO_DEFAULT)) {
                                if (preview.getCameraController() != null
                                        && preview.getCameraController().captureResultHasExposureTime()) {
                                    long exposure_time = preview.getCameraController().captureResultExposureTime();
                                    // Preserve live metered exposure brightness when switching from Auto -> Manual ISO
                                    int chosenIso = preview.parseManualISOValue(option);
                                    if (chosenIso > 0 && preview.getCameraController().captureResultHasIso()) {
                                        int meteredIso = preview.getCameraController().captureResultIso();
                                        if (meteredIso > 0) {
                                            long compensated = Math.round(exposure_time * ((double) meteredIso / (double) chosenIso));
                                            exposure_time = Math.max(preview.getMinimumExposureTime(),
                                                    Math.min(preview.getMaximumExposureTime(), compensated));
                                        }
                                    }
                                    editor.putLong(PreferenceKeys.ExposureTimePreferenceKey, exposure_time);
                                }
                                editor.apply();
                                preview.showToast(null, "ISO: " + toast_option, 0, true);
                                main_activity.updateForSettings(true, "");
                            } else {
                                editor.apply();
                                int iso = preview.parseManualISOValue(option);
                                if (iso >= 0) {
                                    SeekBar iso_seek_bar = main_activity.findViewById(R.id.iso_seekbar);
                                    main_activity.getManualSeekbars().setISOProgressBarToClosest(iso_seek_bar, iso);
                                }
                            }
                        } else {
                            editor.apply();
                            if (preview.getCameraController() != null) {
                                preview.getCameraController().setISO(option);
                            }
                        }
                        setupExposureUI();
                    }
                });
                iso_buttons_container.addView(btn);
                iso_buttons.add(btn);
            }
        }
        final boolean isProMode = (oneui_pro_mode && !preview.isVideo());
        View iso_container_view = main_activity.findViewById(R.id.iso_container);
        if (iso_container_view != null) {
            // ISO is now controlled via the ISO slider only (numeric preset chips removed).
            iso_container_view.setVisibility(View.GONE);
        }

        View exposure_seek_bar = main_activity.findViewById(R.id.exposure_container);
        View manual_exposure_seek_bar = main_activity.findViewById(R.id.manual_exposure_container);
        String iso_value = main_activity.getApplicationInterface().getISOPref();
        if (isProMode && main_activity.getPreview().usingCamera2API() && !iso_value.equals(CameraController.ISO_DEFAULT)) {
            exposure_seek_bar.setVisibility(View.GONE);

            // with Camera2 API, when using manual ISO we instead show sliders for ISO range
            // and exposure time
            if (main_activity.getPreview().supportsISORange()) {
                manual_exposure_seek_bar.setVisibility(View.VISIBLE);
                SeekBar exposure_time_seek_bar = main_activity.findViewById(R.id.exposure_time_seekbar);
                View shutter_val = main_activity.findViewById(R.id.shutter_value_text);
                View shutter_icon = main_activity.findViewById(R.id.exposure_time_seekbar_text);
                if (main_activity.getPreview().supportsExposureTime()) {
                    exposure_time_seek_bar.setVisibility(View.VISIBLE);
                    if (shutter_val != null) shutter_val.setVisibility(View.VISIBLE);
                    if (shutter_icon != null) shutter_icon.setVisibility(View.VISIBLE);
                    // Shutter speed uses only the slider now (numeric preset chips removed).
                    View shutterScroll = main_activity.findViewById(R.id.shutter_presets_scroll);
                    if (shutterScroll != null) shutterScroll.setVisibility(View.GONE);
                } else {
                    exposure_time_seek_bar.setVisibility(View.GONE);
                    if (shutter_val != null) shutter_val.setVisibility(View.GONE);
                    if (shutter_icon != null) shutter_icon.setVisibility(View.GONE);
                    View shutterScroll = main_activity.findViewById(R.id.shutter_presets_scroll);
                    if (shutterScroll != null) shutterScroll.setVisibility(View.GONE);
                }
            } else {
                manual_exposure_seek_bar.setVisibility(View.GONE);
            }
        } else {
            manual_exposure_seek_bar.setVisibility(View.GONE);

            if (main_activity.getPreview().supportsExposures()) {
                exposure_seek_bar.setVisibility(View.VISIBLE);
            } else {
                exposure_seek_bar.setVisibility(View.GONE);
            }
        }

        View manual_white_balance_seek_bar = main_activity.findViewById(R.id.manual_white_balance_container);
        if (main_activity.getPreview().supportsWhiteBalanceTemperature()) {
            // we also show slider for manual white balance, if in that mode
            String white_balance_value = main_activity.getApplicationInterface().getWhiteBalancePref();
            if (main_activity.getPreview().usingCamera2API() && white_balance_value.equals("manual")) {
                manual_white_balance_seek_bar.setVisibility(View.VISIBLE);
            } else {
                manual_white_balance_seek_bar.setVisibility(View.GONE);
            }
        } else {
            manual_white_balance_seek_bar.setVisibility(View.GONE);
        }

        updateManualExposureValueLabels();
        syncFocusSliderPosition();
    }

    /**
     * Returns whether the ISO button with the supplied text is a match for the
     * supplied iso.
     * Should only be used for Preview.supportsISORange()==true (i.e., full manual
     * ISO).
     */
    public static boolean ISOTextEquals(String button_text, String iso) {
        // Can't use equals(), due to the \n that Popupview.getButtonOptionString()
        // inserts, and
        // also good to make this general in case in future we support other text
        // formats.
        // We really want to check that iso is the last word in button_text.
        if (button_text.endsWith(iso)) {
            return button_text.length() == iso.length()
                    || Character.isWhitespace(button_text.charAt(button_text.length() - iso.length() - 1));
        }
        return false;
    }

    /**
     * Returns the ISO button text for the supplied iso.
     * Should only be used for Preview.supportsISORange()==true (i.e., full manual
     * ISO).
     */
    public static String ISOToButtonText(int iso) {
        // n.b., if we change how the ISO is converted to a string for the button, will
        // also need
        // to update updateSelectedISOButton()
        return String.valueOf(iso);
    }

    /**
     * If the exposure panel is open, updates the selected ISO button to match the
     * current ISO value,
     * if a continuous range of ISO values are supported by the camera.
     */
    public void updateSelectedISOButton() {
        if (MyDebug.LOG)
            Log.d(TAG, "updateSelectedISOButton");
        Preview preview = main_activity.getPreview();
        if (preview.supportsISORange() && isExposureUIOpen()) {
            SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
            String current_iso = sharedPreferences.getString(PreferenceKeys.ISOPreferenceKey,
                    CameraController.ISO_DEFAULT);
            // if the manual ISO value isn't one of the "preset" values, then instead
            // highlight the manual ISO icon
            if (MyDebug.LOG)
                Log.d(TAG, "current_iso: " + current_iso);
            boolean found = false;
            for (View view : iso_buttons) {
                Button button = (Button) view;
                if (MyDebug.LOG)
                    Log.d(TAG, "button: " + button.getText());
                String button_text = String.valueOf(button.getText());
                if (ISOTextEquals(button_text, current_iso)) {
                    PopupView.setButtonSelected(button, true);
                    found = true;
                } else {
                    PopupView.setButtonSelected(button, false);
                }
            }
            if (!found && !current_iso.equals(CameraController.ISO_DEFAULT)) {
                if (MyDebug.LOG)
                    Log.d(TAG, "must be manual");
                if (iso_button_manual_index >= 0 && iso_button_manual_index < iso_buttons.size()) {
                    Button button = (Button) iso_buttons.get(iso_button_manual_index);
                    PopupView.setButtonSelected(button, true);
                }
            }
        }
    }

    public void setSeekbarZoom(int new_zoom) {
        if (MyDebug.LOG)
            Log.d(TAG, "setSeekbarZoom: " + new_zoom);
        SeekBar zoomSeekBar = main_activity.findViewById(R.id.zoom_seekbar);
        if (MyDebug.LOG)
            Log.d(TAG, "progress was: " + zoomSeekBar.getProgress());
        zoomSeekBar.setProgress(main_activity.getPreview().getMaxZoom() - new_zoom);
        if (MyDebug.LOG)
            Log.d(TAG, "progress is now: " + zoomSeekBar.getProgress());
        updateZoomPresetSelection();
    }

    public void changeSeekbar(int seekBarId, int change) {
        if (MyDebug.LOG)
            Log.d(TAG, "changeSeekbar: " + change);
        SeekBar seekBar = main_activity.findViewById(seekBarId);
        int value = seekBar.getProgress();
        int new_value = value + change;
        if (new_value < 0)
            new_value = 0;
        else if (new_value > seekBar.getMax())
            new_value = seekBar.getMax();
        if (MyDebug.LOG) {
            Log.d(TAG, "value: " + value);
            Log.d(TAG, "new_value: " + new_value);
            Log.d(TAG, "max: " + seekBar.getMax());
        }
        if (new_value != value) {
            seekBar.setProgress(new_value);
        }
    }

    /**
     * Closes the exposure UI.
     */
    public void closeExposureUI() {
        ImageButton image_button = main_activity.findViewById(R.id.exposure);
        image_button.setImageResource(R.drawable.ic_exposure_white_48dp);
        image_button.clearColorFilter();
        LiquidGlass.applyCircle(image_button);

        clearRemoteControlForExposureUI(); // must be called before we actually close the exposure panel
        View view = main_activity.findViewById(R.id.sliders_container);
        view.setVisibility(View.GONE);
        view = main_activity.findViewById(R.id.iso_container);
        view.setVisibility(View.GONE);
        view = main_activity.findViewById(R.id.exposure_container);
        view.setVisibility(View.GONE);
        view = main_activity.findViewById(R.id.manual_exposure_container);
        view.setVisibility(View.GONE);
        view = main_activity.findViewById(R.id.manual_white_balance_container);
        view.setVisibility(View.GONE);
        syncZoomSliderVisibility();
        updateExposureButtonStyle();
    }

    public void setPopupIcon() {
        if (MyDebug.LOG)
            Log.d(TAG, "setPopupIcon");
        ImageButton popup = main_activity.findViewById(R.id.popup);
        updateOneUiFlashIcon();
        String flash_value = main_activity.getPreview().getCurrentFlashValue();
        if (MyDebug.LOG)
            Log.d(TAG, "flash_value: " + flash_value);
        if (main_activity.getMainUI().showCycleFlashIcon()) {
            popup.setImageResource(R.drawable.popup);
        } else if (flash_value != null && flash_value.equals("flash_off")) {
            popup.setImageResource(R.drawable.popup_flash_off);
        } else if (flash_value != null
                && (flash_value.equals("flash_torch") || flash_value.equals("flash_frontscreen_torch"))) {
            popup.setImageResource(R.drawable.popup_flash_torch);
        } else if (flash_value != null
                && (flash_value.equals("flash_auto") || flash_value.equals("flash_frontscreen_auto"))) {
            popup.setImageResource(R.drawable.popup_flash_auto);
        } else if (flash_value != null
                && (flash_value.equals("flash_on") || flash_value.equals("flash_frontscreen_on"))) {
            popup.setImageResource(R.drawable.popup_flash_on);
        } else if (flash_value != null && flash_value.equals("flash_red_eye")) {
            popup.setImageResource(R.drawable.popup_flash_red_eye);
        } else {
            popup.setImageResource(R.drawable.popup);
        }
    }

    public void closePopup() {
        if (MyDebug.LOG)
            Log.d(TAG, "close popup");

        closeOneUiVideoSizePopover();
        closeOneUiFlashPopover();
        main_activity.enablePopupOnBackPressedCallback(false);

        if (popupIsOpen()) {
            clearRemoteControlForPopup(); // must be called before we set popup_view_is_open to false; and before
                                          // clearSelectionState() so we know which highlighting to disable
            clearSelectionState();

            popup_view_is_open = false;
            /*
             * Not destroying the popup doesn't really gain any performance.
             * Also there are still outstanding bugs to fix if we wanted to do this:
             * - Not resetting the popup menu when switching between photo and video mode.
             * See test testVideoPopup().
             * - When changing options like flash/focus, the new option isn't selected when
             * reopening the popup menu. See test
             * testPopup().
             * - Changing settings potentially means we have to recreate the popup, so the
             * natural place to do this is in
             * MainActivity.updateForSettings(), but doing so makes the popup close when
             * checking photo or video resolutions!
             * See test testSwitchResolution().
             */
            if (cache_popup && !force_destroy_popup) {
                popup_view.setVisibility(View.GONE);
            } else {
                destroyPopup();
            }
            View popup_container = main_activity.findViewById(R.id.popup_container);
            if (popup_container != null) {
                popup_container.setVisibility(View.GONE);
            }
            updateOneUiQuickDrawerToggle();
            main_activity.initImmersiveMode(); // to reset the timer when closing the popup
        }
    }

    public float getEffectiveZoomRatio() {
        Preview preview = main_activity.getPreview();
        if (preview == null || preview.getCameraController() == null) {
            return 1.0f;
        }
        float rawZoom = preview.supportsZoom() ? preview.getZoomRatio() : 1.0f;
        if (oneui_optical_lens_mode) {
            float eff = oneui_current_lens_base_ratio * rawZoom;
            // If user selected 50x or 100x on 3x Telephoto (beyond hardware 10x = 30x), report selected target
            float hwMax = preview.supportsZoom() ? preview.getMaxZoomRatio() : 1.0f;
            if (oneui_selected_effective_zoom > eff * 1.02f && rawZoom >= hwMax * 0.98f) {
                return oneui_selected_effective_zoom;
            }
            return eff;
        }
        return rawZoom;
    }

    /** Returns the desired sensor-relative crop factor for Ultra Detail RAW (supports 50x / 100x on 3x Tele). */
    public float getDesiredSensorDigitalCrop() {
        if (oneui_optical_lens_mode && oneui_current_lens_base_ratio > 0f) {
            return Math.max(1.0f, oneui_selected_effective_zoom / oneui_current_lens_base_ratio);
        }
        return 1.0f;
    }

    public void onZoomChanged() {
        updateZoomPresetSelection();
    }

    public void onZoomSetup() {
        Preview preview = main_activity.getPreview();
        if (preview != null && preview.getCameraController() != null) {
            Log.i(TAG, "onZoomSetup camId=" + preview.getCameraId()
                    + " maxZoom=" + preview.getMaxZoom()
                    + " range=" + preview.getMinZoomRatio() + ".." + preview.getMaxZoomRatio());
        }
        updateZoomPresets();
        applyPortraitZoomCap();
        syncZoomSliderVisibility();
        oneui_top_toast_handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                finishLensSwitchTransition();
            }
        }, 120);
    }

    public boolean popupIsOpen() {
        return popup_view_is_open;
    }

    public boolean selectingIcons() {
        return mSelectingIcons;
    }

    public boolean selectingLines() {
        return mSelectingLines;
    }

    public void destroyPopup() {
        if (MyDebug.LOG)
            Log.d(TAG, "destroyPopup");
        force_destroy_popup = false;
        if (popupIsOpen()) {
            closePopup();
        }
        ViewGroup popup_container = main_activity.findViewById(R.id.popup_container);
        popup_container.removeAllViews();
        popup_view = null;
    }

    /**
     * Higlights the next LinearLayout view
     */
    private void highlightPopupLine(boolean highlight, boolean goUp) {
        if (MyDebug.LOG) {
            Log.d(TAG, "highlightPopupLine");
            Log.d(TAG, "highlight: " + highlight);
            Log.d(TAG, "goUp: " + goUp);
        }
        if (!popupIsOpen()) { // Safety check
            clearSelectionState();
            return;
        }
        final ViewGroup popup_container = main_activity.findViewById(R.id.popup_container);
        Rect scrollBounds = new Rect();
        popup_container.getDrawingRect(scrollBounds);
        final LinearLayout inside = (LinearLayout) popup_container.getChildAt(0);
        if (inside == null)
            return; // Safety check
        int count = inside.getChildCount();
        boolean foundLine = false;
        while (!foundLine) {
            // Ensure we stay within our bounds:
            mPopupLine = (mPopupLine + count) % count;
            View v = inside.getChildAt(mPopupLine);
            if (MyDebug.LOG)
                Log.d(TAG, "line: " + mPopupLine + " view: " + v);
            // to test example with HorizontalScrollView, see popup menu on Nokia 8 with
            // Camera2 API, the flash icons row uses a HorizontalScrollView
            if (v instanceof HorizontalScrollView && ((HorizontalScrollView) v).getChildCount() > 0)
                v = ((HorizontalScrollView) v).getChildAt(0);
            if (v.isShown() && v instanceof LinearLayout) {
                if (highlight) {
                    v.setBackgroundColor(highlightColor);
                    // v.setAlpha(0.3f);
                    if (v.getBottom() > scrollBounds.bottom || v.getTop() < scrollBounds.top)
                        popup_container.scrollTo(0, v.getTop());
                    mHighlightedLine = (LinearLayout) v;
                } else {
                    v.setBackgroundColor(Color.TRANSPARENT);
                    v.setAlpha(1f);
                }
                foundLine = true;
                if (MyDebug.LOG)
                    Log.d(TAG, "found at line: " + foundLine);
            } else {
                mPopupLine += goUp ? -1 : 1;
            }
        }
        if (MyDebug.LOG)
            Log.d(TAG, "Current line: " + mPopupLine);
    }

    /**
     * Highlights an icon on a horizontal line, such as flash mode,
     * focus mode, etc. Checks that the popup is open in case it is
     * wrongly called, so that it doesn't crash the app.
     */
    private void highlightPopupIcon(boolean highlight, boolean goLeft) {
        if (MyDebug.LOG) {
            Log.d(TAG, "highlightPopupIcon");
            Log.d(TAG, "highlight: " + highlight);
            Log.d(TAG, "goLeft: " + goLeft);
        }
        if (!popupIsOpen()) { // Safety check
            clearSelectionState();
            return;
        }
        highlightPopupLine(false, false);
        int count = mHighlightedLine.getChildCount();
        boolean foundIcon = false;
        while (!foundIcon) {
            // Ensure we stay within our bounds:
            // (careful, modulo in Java will allow negative numbers, hence the line below:
            mPopupIcon = (mPopupIcon + count) % count;
            View v = mHighlightedLine.getChildAt(mPopupIcon);
            if (MyDebug.LOG)
                Log.d(TAG, "row: " + mPopupIcon + " view: " + v);
            if (v instanceof ImageButton || v instanceof Button) {
                if (highlight) {
                    v.setBackgroundColor(highlightColor);
                    // v.setAlpha(0.5f);
                    mHighlightedIcon = v;
                    mSelectingIcons = true;
                } else {
                    v.setBackgroundColor(Color.TRANSPARENT);
                }
                if (MyDebug.LOG)
                    Log.d(TAG, "found icon at row: " + mPopupIcon);
                foundIcon = true;
            } else {
                mPopupIcon += goLeft ? -1 : 1;
            }
        }
    }

    /**
     * Select the next line on the settings popup. Called by MainActivity
     * when receiving a remote control command.
     */
    private void nextPopupLine() {
        highlightPopupLine(false, false);
        mPopupLine++;
        highlightPopupLine(true, false);
    }

    private void previousPopupLine() {
        highlightPopupLine(false, true);
        mPopupLine--;
        highlightPopupLine(true, true);
    }

    private void nextPopupIcon() {
        highlightPopupIcon(false, false);
        mPopupIcon++;
        highlightPopupIcon(true, false);
    }

    private void previousPopupIcon() {
        highlightPopupIcon(false, true);
        mPopupIcon--;
        highlightPopupIcon(true, true);
    }

    /**
     * Simulates a press on the currently selected icon
     */
    private void clickSelectedIcon() {
        if (MyDebug.LOG)
            Log.d(TAG, "clickSelectedIcon: " + mHighlightedIcon);
        if (mHighlightedIcon != null) {
            mHighlightedIcon.callOnClick();
        }
    }

    /**
     * Ensure all our selection tracking variables are cleared when we
     * exit menu selection (used in remote control mode)
     */
    private void clearSelectionState() {
        if (MyDebug.LOG)
            Log.d(TAG, "clearSelectionState");
        mPopupLine = 0;
        mPopupIcon = 0;
        mSelectingIcons = false;
        mSelectingLines = false;
        mHighlightedIcon = null;
        mHighlightedLine = null;
    }

    /**
     * Opens or closes the settings popup on the camera preview. The popup that
     * differs depending whether we're in photo or video mode
     */
    public void togglePopupSettings() {
        closeOneUiVideoSizePopover();
        closeOneUiFlashPopover();
        final ViewGroup popup_container = main_activity.findViewById(R.id.popup_container);
        if (popupIsOpen()) {
            closePopup();
            return;
        }
        if (main_activity.getPreview().getCameraController() == null) {
            if (MyDebug.LOG)
                Log.d(TAG, "camera not opened!");
            return;
        } else if (main_activity.getPreview().isPreviewStarting()) {
            if (MyDebug.LOG)
                Log.d(TAG, "preview is starting!");
            // risk if preview is currently opening on background thread - don't want to
            // open popup menu that would allow being
            // able to change settings that would then require restarting the preview
            // still allow opening popup if preview is not started (but not starting in
            // background) - in practice this means the
            // preview failed to start, so can be useful to allow opening the popup to
            // change modes (in case failing to start is
            // due to a specific photo mode or other setting)
            return;
        }

        if (MyDebug.LOG)
            Log.d(TAG, "open popup");

        main_activity.enablePopupOnBackPressedCallback(true); // so that back button will close the popup instead of
                                                              // exiting the application

        closeExposureUI();
        closeOneUiQuickDrawer();
        oneui_zoom_slider_expanded = false;
        syncZoomSliderVisibility();
        main_activity.getPreview().cancelTimer(); // best to cancel any timer, in case we take a photo while settings
                                                  // window is open, or when changing settings
        main_activity.stopAudioListeners();

        final long time_s = System.currentTimeMillis();

        {
            // Frosted One UI rounded sheet surface
            popup_container.setBackgroundResource(R.drawable.ios_popup_sheet_bg);
            popup_container.setAlpha(1.0f);
            popup_container.setVisibility(View.VISIBLE);
        }

        if (popup_view == null) {
            if (MyDebug.LOG)
                Log.d(TAG, "create new popup_view");
            test_ui_buttons.clear();
            popup_view = new PopupView(main_activity);
            popup_container.addView(popup_view);
        } else {
            if (MyDebug.LOG)
                Log.d(TAG, "use cached popup_view");
            popup_view.setVisibility(View.VISIBLE);
        }
        popup_view_is_open = true;
        updateOneUiQuickDrawerToggle();

        if (main_activity.getBluetoothRemoteControl().remoteEnabled()) {
            initRemoteControlForPopup();
        }

        // need to call layoutUI to make sure the new popup is oriented correctly
        // but need to do after the layout has been done, so we have a valid
        // width/height to use
        // n.b., even though we only need the portion of layoutUI for the popup
        // container, there
        // doesn't seem to be any performance benefit in only calling that part
        popup_container.getViewTreeObserver().addOnGlobalLayoutListener(
                new OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (MyDebug.LOG)
                            Log.d(TAG, "onGlobalLayout()");
                        if (MyDebug.LOG)
                            Log.d(TAG, "time after global layout: " + (System.currentTimeMillis() - time_s));
                        layoutUI(true);
                        if (MyDebug.LOG)
                            Log.d(TAG, "time after layoutUI: " + (System.currentTimeMillis() - time_s));
                        // stop listening - only want to call this once!
                        popup_container.getViewTreeObserver().removeOnGlobalLayoutListener(this);

                        UIPlacement ui_placement = computeUIPlacement();
                        MainActivity.SystemOrientation system_orientation = main_activity.getSystemOrientation();
                        float pivot_x;
                        float pivot_y;
                        switch (ui_placement) {
                            case UIPLACEMENT_TOP:
                                if (main_activity.getPreview().getUIRotation() == 270) {
                                    // portrait (when not locked)
                                    pivot_x = 0.0f;
                                    pivot_y = 1.0f;
                                } else if (system_orientation == MainActivity.SystemOrientation.REVERSE_LANDSCAPE) {
                                    pivot_x = 1.0f;
                                    pivot_y = 1.0f;
                                } else {
                                    pivot_x = 0.0f;
                                    pivot_y = 0.0f;
                                }
                                break;
                            case UIPLACEMENT_LEFT:
                                if (system_orientation == MainActivity.SystemOrientation.PORTRAIT) {
                                    pivot_x = 0.0f;
                                    pivot_y = 1.0f;
                                } else if (system_orientation == MainActivity.SystemOrientation.REVERSE_LANDSCAPE) {
                                    pivot_x = 0.0f;
                                    pivot_y = 0.0f;
                                } else {
                                    pivot_x = 1.0f;
                                    pivot_y = 1.0f;
                                }
                                break;
                            default:
                                if (system_orientation == MainActivity.SystemOrientation.PORTRAIT) {
                                    pivot_x = 1.0f;
                                    pivot_y = 1.0f;
                                } else if (system_orientation == MainActivity.SystemOrientation.REVERSE_LANDSCAPE) {
                                    pivot_x = 0.0f;
                                    pivot_y = 1.0f;
                                } else {
                                    pivot_x = 1.0f;
                                    pivot_y = 0.0f;
                                }
                                break;
                        }
                        ScaleAnimation animation = new ScaleAnimation(0.0f, 1.0f, 0.0f, 1.0f,
                                Animation.RELATIVE_TO_SELF, pivot_x, Animation.RELATIVE_TO_SELF, pivot_y);
                        animation.setDuration(200);
                        // popup_container.setAnimation(animation);
                        AlphaAnimation fade_animation = new AlphaAnimation(0.0f, 1.0f);
                        fade_animation.setDuration(200);
                        AnimationSet animation_set = new AnimationSet(false);
                        animation_set.addAnimation(animation);
                        animation_set.addAnimation(fade_animation);
                        popup_container.setAnimation(animation_set);
                    }
                });

        if (MyDebug.LOG)
            Log.d(TAG, "time to create popup: " + (System.currentTimeMillis() - time_s));
    }

    private void initRemoteControlForPopup() {
        if (MyDebug.LOG)
            Log.d(TAG, "initRemoteControlForPopup");
        if (popupIsOpen()) { // just in case
            // For remote control, we want to highlight lines and icons on the popup view
            // so that we can control those just with the up/down buttons and "OK"
            clearSelectionState();
            remote_control_mode = true;
            mSelectingLines = true;
            highlightPopupLine(true, false);
        }
    }

    private void clearRemoteControlForPopup() {
        if (MyDebug.LOG)
            Log.d(TAG, "clearRemoteControlForPopup");
        if (popupIsOpen() && remote_control_mode) {
            remote_control_mode = false;

            // reset highlighting
            final ViewGroup popup_container = main_activity.findViewById(R.id.popup_container);
            Rect scrollBounds = new Rect();
            popup_container.getDrawingRect(scrollBounds);
            final LinearLayout inside = (LinearLayout) popup_container.getChildAt(0);
            if (inside == null)
                return; // Safety check
            View v = inside.getChildAt(mPopupLine);
            if (v.isShown() && v instanceof LinearLayout) {
                if (MyDebug.LOG)
                    Log.d(TAG, "reset " + mPopupLine + "th view: " + v);
                v.setBackgroundColor(Color.TRANSPARENT);
                v.setAlpha(1f);
            }
            if (mHighlightedLine != null) {
                v = mHighlightedLine.getChildAt(mPopupIcon);
                if (v instanceof ImageButton || v instanceof Button) {
                    v.setBackgroundColor(Color.TRANSPARENT);
                }
            }
            /*
             * for(int i=0;i<inside.getChildCount();i++) {
             * View v = inside.getChildAt(i);
             * if( v.isShown() && v instanceof LinearLayout ) {
             * if( MyDebug.LOG )
             * Log.d(TAG, "reset " + i + "th view: " + v);
             * v.setBackgroundColor(Color.TRANSPARENT);
             * v.setAlpha(1f);
             * }
             * }
             */
        }
    }

    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (MyDebug.LOG)
            Log.d(TAG, "onKeyDown: " + keyCode);
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: // media codes are for "selfie sticks" buttons
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP: {
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP)
                    keydown_volume_up = true;
                else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                    keydown_volume_down = true;

                SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                String volume_keys = sharedPreferences.getString(PreferenceKeys.VolumeKeysPreferenceKey,
                        "volume_take_photo");

                if ((keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        || keyCode == KeyEvent.KEYCODE_MEDIA_STOP)
                        && !(volume_keys.equals("volume_take_photo"))) {
                    AudioManager audioManager = (AudioManager) main_activity.getSystemService(Context.AUDIO_SERVICE);
                    if (audioManager == null)
                        break;
                    if (!audioManager.isWiredHeadsetOn())
                        break; // isWiredHeadsetOn() is deprecated, but comment says "Use only to check is a
                               // headset is connected or not."
                }

                switch (volume_keys) {
                    case "volume_take_photo":
                        boolean done = false;
                        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                                && main_activity.getPreview().isVideoRecording()) {
                            done = true;
                            main_activity.pauseVideo();
                        }
                        if (!done) {
                            main_activity.takePicture(false);
                        }
                        return true;
                    case "volume_focus":
                        if (keydown_volume_up && keydown_volume_down) {
                            if (MyDebug.LOG)
                                Log.d(TAG, "take photo rather than focus, as both volume keys are down");
                            main_activity.takePicture(false);
                        } else if (main_activity.getPreview().getCurrentFocusValue() != null
                                && main_activity.getPreview().getCurrentFocusValue().equals("focus_mode_manual2")) {
                            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP)
                                main_activity.changeFocusDistance(-1, false);
                            else
                                main_activity.changeFocusDistance(1, false);
                        } else {
                            // important not to repeatedly request focus, even though
                            // main_activity.getPreview().requestAutoFocus() will cancel, as causes problem
                            // if key is held down (e.g., flash gets stuck on)
                            // also check DownTime vs EventTime to prevent repeated focusing whilst the key
                            // is held down
                            if (event.getDownTime() == event.getEventTime()
                                    && !main_activity.getPreview().isFocusWaiting()) {
                                if (MyDebug.LOG)
                                    Log.d(TAG, "request focus due to volume key");
                                main_activity.getPreview().requestAutoFocus();
                            }
                        }
                        return true;
                    case "volume_zoom":
                        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP)
                            main_activity.zoomIn();
                        else
                            main_activity.zoomOut();
                        return true;
                    case "volume_exposure":
                        if (main_activity.getPreview().getCameraController() != null) {
                            String value = sharedPreferences.getString(PreferenceKeys.ISOPreferenceKey,
                                    CameraController.ISO_DEFAULT);
                            boolean manual_iso = !value.equals(CameraController.ISO_DEFAULT);
                            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                                if (manual_iso) {
                                    main_activity.changeISO(1);
                                } else
                                    main_activity.changeExposure(1);
                            } else {
                                if (manual_iso) {
                                    main_activity.changeISO(-1);
                                } else
                                    main_activity.changeExposure(-1);
                            }
                        }
                        return true;
                    case "volume_auto_stabilise":
                        // Auto level feature removed.
                        return true;
                    case "volume_really_nothing":
                        // do nothing, but still return true so we don't change volume either
                        return true;
                }
                // else do nothing here, but still allow changing of volume (i.e., the default
                // behaviour)
                break;
            }
            case KeyEvent.KEYCODE_MENU: {
                // needed to support hardware menu button
                // tested successfully on Samsung S3 (via RTL)
                // see
                // http://stackoverflow.com/questions/8264611/how-to-detect-when-user-presses-menu-key-on-their-android-device
                main_activity.openSettings();
                return true;
            }
            case KeyEvent.KEYCODE_CAMERA: {
                if (event.getRepeatCount() == 0) {
                    main_activity.takePicture(false);
                    return true;
                }
            }
            case KeyEvent.KEYCODE_FOCUS: {
                // important not to repeatedly request focus, even though
                // main_activity.getPreview().requestAutoFocus() will cancel - causes problem
                // with hardware camera key where a half-press means to focus
                // also check DownTime vs EventTime to prevent repeated focusing whilst the key
                // is held down - see https://sourceforge.net/p/opencamera/tickets/174/ ,
                // or same issue above for volume key focus
                if (event.getDownTime() == event.getEventTime() && !main_activity.getPreview().isFocusWaiting()) {
                    if (MyDebug.LOG)
                        Log.d(TAG, "request focus due to focus key");
                    main_activity.getPreview().requestAutoFocus();
                }
                return true;
            }
            case KeyEvent.KEYCODE_ZOOM_IN:
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_NUMPAD_ADD: {
                main_activity.zoomIn();
                return true;
            }
            case KeyEvent.KEYCODE_ZOOM_OUT:
            case KeyEvent.KEYCODE_MINUS:
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: {
                main_activity.zoomOut();
                return true;
            }
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_NUMPAD_5: {
                if (isExposureUIOpen() && remote_control_mode) {
                    commandMenuExposure();
                    return true;
                } else if (popupIsOpen() && remote_control_mode) {
                    commandMenuPopup();
                    return true;
                } else if (event.getRepeatCount() == 0) {
                    main_activity.takePicture(false);
                    return true;
                }
                break;
            }
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_NUMPAD_8:
                // case KeyEvent.KEYCODE_VOLUME_UP: // test
                if (!remote_control_mode) {
                    if (popupIsOpen()) {
                        initRemoteControlForPopup();
                        return true;
                    } else if (isExposureUIOpen()) {
                        initRemoteControlForExposureUI();
                        return true;
                    }
                } else if (processRemoteUpButton())
                    return true;
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_NUMPAD_2:
                // case KeyEvent.KEYCODE_VOLUME_DOWN: // test
                if (!remote_control_mode) {
                    if (popupIsOpen()) {
                        initRemoteControlForPopup();
                        return true;
                    } else if (isExposureUIOpen()) {
                        initRemoteControlForExposureUI();
                        return true;
                    }
                } else if (processRemoteDownButton())
                    return true;
                break;
            case KeyEvent.KEYCODE_FUNCTION:
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY:
                togglePopupSettings();
                break;
            case KeyEvent.KEYCODE_SLASH:
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE:
                toggleExposureUI();
                break;
        }
        return false;
    }

    public void onKeyUp(int keyCode, KeyEvent event) {
        if (MyDebug.LOG)
            Log.d(TAG, "onKeyUp: " + keyCode);
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP)
            keydown_volume_up = false;
        else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
            keydown_volume_down = false;
    }

    /**
     * If the exposure menu is open, selects a current line or option. Else does
     * nothing.
     */
    public void commandMenuExposure() {
        if (MyDebug.LOG)
            Log.d(TAG, "commandMenuExposure");
        if (isExposureUIOpen()) {
            if (isSelectingExposureUIElement()) {
                // Close Exposure UI if new press on MENU
                // while already selecting
                toggleExposureUI();
            } else {
                // Select current element in Exposure UI
                selectExposureUILine();
            }
        }
    }

    /**
     * If the popup menu is open, selects a current line or option. Else does
     * nothing.
     */
    public void commandMenuPopup() {
        if (MyDebug.LOG)
            Log.d(TAG, "commandMenuPopup");
        if (popupIsOpen()) {
            if (selectingIcons()) {
                clickSelectedIcon();
            } else {
                highlightPopupIcon(true, false);
            }
        }
    }

    /**
     * Shows an information dialog, with a button to request not to show again.
     * Note it's up to the caller to check whether the info_preference_key (to not
     * show again) was
     * already set.
     * 
     * @param title_id            Resource id for title string.
     * @param info_id             Resource id for dialog text string.
     * @param info_preference_key Preference key to set in SharedPreferences if the
     *                            user selects to
     *                            not show the dialog again.
     * @return The AlertDialog that was created.
     */
    public AlertDialog showInfoDialog(int title_id, int info_id, final String info_preference_key) {
        AlertDialog.Builder alertDialog = new AlertDialog.Builder(main_activity);
        alertDialog.setTitle(title_id);
        if (info_id != 0)
            alertDialog.setMessage(info_id);
        else {
            // Setting an empty string here is still needed to allow setting a message later
            // after it's been created.
            // Needed for MagneticSensor's dialog
            alertDialog.setMessage("");
        }
        alertDialog.setPositiveButton(android.R.string.ok, null);
        alertDialog.setNegativeButton(R.string.dont_show_again, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                if (MyDebug.LOG)
                    Log.d(TAG, "user clicked dont_show_again for info dialog");
                final SharedPreferences sharedPreferences = PreferenceManager
                        .getDefaultSharedPreferences(main_activity);
                SharedPreferences.Editor editor = sharedPreferences.edit();
                editor.putBoolean(info_preference_key, true);
                editor.apply();
            }
        });

        // main_activity.showPreview(false);
        // main_activity.setWindowFlagsForSettings(false); // set set_lock_protect to
        // false, otherwise if screen is locked, user will need to unlock to see the
        // info dialog!

        AlertDialog alert = alertDialog.create();
        // AlertDialog.Builder.setOnDismissListener() requires API level 17, so do it
        // this way instead
        alert.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface arg0) {
                if (MyDebug.LOG)
                    Log.d(TAG, "info dialog dismissed");
                // main_activity.setWindowFlagsForCamera();
                // main_activity.showPreview(true);
            }
        });
        // main_activity.showAlert(alert);
        alert.show();
        return alert;
    }

    /**
     * Returns a (possibly translated) user readable string for a white balance
     * preference value.
     * If the value is not recognised (this can happen for the old Camera API, some
     * devices can
     * have device-specific options), then the received value is returned.
     */
    public String getEntryForWhiteBalance(String value) {
        int id = -1;
        switch (value) {
            case CameraController.WHITE_BALANCE_DEFAULT:
                id = R.string.white_balance_auto;
                break;
            case "cloudy-daylight":
                id = R.string.white_balance_cloudy;
                break;
            case "daylight":
                id = R.string.white_balance_daylight;
                break;
            case "fluorescent":
                id = R.string.white_balance_fluorescent;
                break;
            case "incandescent":
                id = R.string.white_balance_incandescent;
                break;
            case "shade":
                id = R.string.white_balance_shade;
                break;
            case "twilight":
                id = R.string.white_balance_twilight;
                break;
            case "warm-fluorescent":
                id = R.string.white_balance_warm;
                break;
            case "manual":
                id = R.string.white_balance_manual;
                break;
            default:
                break;
        }
        String entry;
        if (id != -1) {
            entry = main_activity.getResources().getString(id);
        } else {
            entry = value;
        }
        return entry;
    }

    /**
     * Returns a (possibly translated) user readable string for a scene mode
     * preference value.
     * If the value is not recognised (this can happen for the old Camera API, some
     * devices can
     * have device-specific options), then the received value is returned.
     */
    public String getEntryForSceneMode(String value) {
        int id = -1;
        switch (value) {
            case "action":
                id = R.string.scene_mode_action;
                break;
            case "barcode":
                id = R.string.scene_mode_barcode;
                break;
            case "beach":
                id = R.string.scene_mode_beach;
                break;
            case "candlelight":
                id = R.string.scene_mode_candlelight;
                break;
            case CameraController.SCENE_MODE_DEFAULT:
                id = R.string.scene_mode_auto;
                break;
            case "fireworks":
                id = R.string.scene_mode_fireworks;
                break;
            case "landscape":
                id = R.string.scene_mode_landscape;
                break;
            case "night":
                id = R.string.scene_mode_night;
                break;
            case "night-portrait":
                id = R.string.scene_mode_night_portrait;
                break;
            case "party":
                id = R.string.scene_mode_party;
                break;
            case "portrait":
                id = R.string.scene_mode_portrait;
                break;
            case "snow":
                id = R.string.scene_mode_snow;
                break;
            case "sports":
                id = R.string.scene_mode_sports;
                break;
            case "steadyphoto":
                id = R.string.scene_mode_steady_photo;
                break;
            case "sunset":
                id = R.string.scene_mode_sunset;
                break;
            case "theatre":
                id = R.string.scene_mode_theatre;
                break;
            default:
                break;
        }
        String entry;
        if (id != -1) {
            entry = main_activity.getResources().getString(id);
        } else {
            entry = value;
        }
        return entry;
    }

    /**
     * Returns a (possibly translated) user readable string for a color effect
     * preference value.
     * If the value is not recognised (this can happen for the old Camera API, some
     * devices can
     * have device-specific options), then the received value is returned.
     */
    public String getEntryForColorEffect(String value) {
        int id = -1;
        switch (value) {
            case "aqua":
                id = R.string.color_effect_aqua;
                break;
            case "blackboard":
                id = R.string.color_effect_blackboard;
                break;
            case "mono":
                id = R.string.color_effect_mono;
                break;
            case "negative":
                id = R.string.color_effect_negative;
                break;
            case CameraController.COLOR_EFFECT_DEFAULT:
                id = R.string.color_effect_none;
                break;
            case "posterize":
                id = R.string.color_effect_posterize;
                break;
            case "sepia":
                id = R.string.color_effect_sepia;
                break;
            case "solarize":
                id = R.string.color_effect_solarize;
                break;
            case "whiteboard":
                id = R.string.color_effect_whiteboard;
                break;
            default:
                break;
        }
        String entry;
        if (id != -1) {
            entry = main_activity.getResources().getString(id);
        } else {
            entry = value;
        }
        return entry;
    }

    /**
     * Returns a (possibly translated) user readable string for an antibanding
     * preference value.
     * If the value is not recognised, then the received value is returned.
     */
    public String getEntryForAntiBanding(String value) {
        int id = -1;
        switch (value) {
            case CameraController.ANTIBANDING_DEFAULT:
                id = R.string.anti_banding_auto;
                break;
            case "50hz":
                id = R.string.anti_banding_50hz;
                break;
            case "60hz":
                id = R.string.anti_banding_60hz;
                break;
            case "off":
                id = R.string.anti_banding_off;
                break;
            default:
                break;
        }
        String entry;
        if (id != -1) {
            entry = main_activity.getResources().getString(id);
        } else {
            entry = value;
        }
        return entry;
    }

    /**
     * Returns a (possibly translated) user readable string for an noise reduction
     * mode preference value.
     * If the value is not recognised, then the received value is returned.
     * Also used for edge mode.
     */
    public String getEntryForNoiseReductionMode(String value) {
        int id = -1;
        switch (value) {
            case CameraController.NOISE_REDUCTION_MODE_DEFAULT:
                id = R.string.noise_reduction_mode_default;
                break;
            case "off":
                id = R.string.noise_reduction_mode_off;
                break;
            case "minimal":
                id = R.string.noise_reduction_mode_minimal;
                break;
            case "fast":
                id = R.string.noise_reduction_mode_fast;
                break;
            case "high_quality":
                id = R.string.noise_reduction_mode_high_quality;
                break;
            default:
                break;
        }
        String entry;
        if (id != -1) {
            entry = main_activity.getResources().getString(id);
        } else {
            entry = value;
        }
        return entry;
    }

    View getTopIcon() {
        return this.top_icon;
    }

    // for testing
    public View getUIButton(String key) {
        if (MyDebug.LOG) {
            Log.d(TAG, "getPopupButton(" + key + "): " + test_ui_buttons.get(key));
            Log.d(TAG, "this: " + this);
            Log.d(TAG, "popup_buttons: " + test_ui_buttons);
        }
        return test_ui_buttons.get(key);
    }

    Map<String, View> getTestUIButtonsMap() {
        return test_ui_buttons;
    }

    public PopupView getPopupView() {
        return popup_view;
    }

    public boolean testGetRemoteControlMode() {
        return remote_control_mode;
    }

    public int testGetPopupLine() {
        return mPopupLine;
    }

    public int testGetPopupIcon() {
        return mPopupIcon;
    }

    public int testGetExposureLine() {
        return mExposureLine;
    }
}
