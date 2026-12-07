package net.sourceforge.opencamera.ui;

import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.MyApplicationInterface;
import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.PreferenceKeys;
import net.sourceforge.opencamera.R;
import net.sourceforge.opencamera.cameracontroller.CameraController;
import net.sourceforge.opencamera.preview.Preview;

import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.os.Handler;
import android.preference.PreferenceManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver.OnGlobalLayoutListener;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.ImageView.ScaleType;

import androidx.appcompat.widget.SwitchCompat;

/** This defines the UI for the "popup" button, that provides quick access to a
 *  range of options.
 */
public class PopupView extends LinearLayout {
    private static final String TAG = "PopupView";
    public static final float ALPHA_BUTTON_SELECTED = 1.0f;
    public static final float ALPHA_BUTTON = 0.6f; // 0.4f tends to be hard to see in bright light

    private static final float button_text_size_dip = 10.5f;
    private static final float title_text_size_dip = 10.0f;
    private static final float standard_text_size_dip = 12.0f;
    private static final float arrow_text_size_dip = 15.0f;
    private static final float arrow_button_w_dp = 36.0f;
    private static final float arrow_button_h_dp = 32.0f;
    private final int arrow_button_w;
    private final int arrow_button_h;

    private int total_width_dp;

    private int picture_size_index = -1;
    private int nr_mode_index = -1;
    private int burst_n_images_index = -1;
    private int video_size_index = -1;
    private int video_capture_rate_index = -1;
    private int timer_index = -1;
    private int repeat_mode_index = -1;
    private int grid_index = -1;

    @SuppressWarnings("FieldCanBeLocal")
    private final DecimalFormat decimal_format_1dp_force0 = new DecimalFormat("0.0");

    public PopupView(Context context) {
        super(context);
        if( MyDebug.LOG )
            Log.d(TAG, "new PopupView: " + this);

        final long debug_time = System.nanoTime();
        if( MyDebug.LOG )
            Log.d(TAG, "PopupView time 1: " + (System.nanoTime() - debug_time));
        this.setOrientation(LinearLayout.VERTICAL);

        final float scale = getResources().getDisplayMetrics().density;
        final int outer_pad_h = (int) (16 * scale + 0.5f);
        final int outer_pad_v = (int) (8 * scale + 0.5f);
        this.outer_pad_h_px = outer_pad_h;
        this.setPadding(outer_pad_h, outer_pad_v, outer_pad_h, outer_pad_v);

        arrow_button_w = (int) (arrow_button_w_dp * scale + 0.5f); // convert dps to pixels
        arrow_button_h = (int) (arrow_button_h_dp * scale + 0.5f); // convert dps to pixels

        final MainActivity main_activity = (MainActivity)this.getContext();

        boolean small_screen = false;
        int screen_w_dp = (int) (getResources().getDisplayMetrics().widthPixels / scale);
        int desired_width_dp = Math.max(280, Math.min(340, screen_w_dp - 44));
        total_width_dp = desired_width_dp;
        int max_width_dp = main_activity.getMainUI().getMaxHeightDp(false);
        if( max_width_dp > 220 && total_width_dp > max_width_dp ) {
            total_width_dp = max_width_dp;
        }
        if( total_width_dp < 240 ) {
            small_screen = true;
        }
        if( MyDebug.LOG ) {
            Log.d(TAG, "max_width_dp: " + max_width_dp);
            Log.d(TAG, "total_width_dp: " + total_width_dp);
            Log.d(TAG, "small_screen: " + small_screen);
        }

		/*{
			int total_width = (int) (total_width_dp * scale + 0.5f); // convert dps to pixels;
			if( MyDebug.LOG )
				Log.d(TAG, "total_width: " + total_width);
			ViewGroup.LayoutParams params = new LayoutParams(
					total_width,
					LayoutParams.WRAP_CONTENT);
			this.setLayoutParams(params);
		}*/

        final Preview preview = main_activity.getPreview();
        boolean is_camera_extension = main_activity.getApplicationInterface().isCameraExtensionPref();
        if( MyDebug.LOG )
            Log.d(TAG, "PopupView time 2: " + (System.nanoTime() - debug_time));

        // Flash / Lightning controls are now on the dedicated top-bar button next to Timer.
        if( MyDebug.LOG )
            Log.d(TAG, "PopupView time 3: " + (System.nanoTime() - debug_time));

        //if( preview.isVideo() && preview.isTakingPhoto() ) {
        if( preview.isVideo() && preview.isVideoRecording() ) {
            // don't add any more options
        }
        else {
            // Focus is automatic in PHOTO/VIDEO and controlled directly via AF/MF inside the PRO panel.
            MyApplicationInterface.PhotoMode photo_mode = main_activity.getApplicationInterface().getPhotoMode();
            if( MyDebug.LOG )
                Log.d(TAG, "PopupView time 4: " + (System.nanoTime() - debug_time));

            // Manual ISO / Shutter controls are accessed directly via the dedicated Exposure/ISO button on the main screen.

            SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);

            // Ultra Detail is the sole photo mode; no redundant Photo Mode row needed in popup.
            if( MyDebug.LOG )
                Log.d(TAG, "PopupView time 7: " + (System.nanoTime() - debug_time));

            if( !preview.isVideo() && photo_mode == MyApplicationInterface.PhotoMode.UltraDetail ) {
                // Quick Film Simulation / Color Profile selector:
                // Both front & rear show "Vivid" (front runs untouched iPhone selfie pipeline; rear is exact clone of Sony).
                final List<String> profile_labels = Arrays.asList("Vivid", "Sony", "Chrome", "Warm", "Mono", "ZEISS");
                final List<String> profile_values = Arrays.asList("vivid", "sony_standard", "classic_chrome", "rich_warm", "monochrome", "zeiss");
                String cur_profile_val = sharedPreferences.getString(
                        PreferenceKeys.UltraDetailColorProfilePreferenceKey, "zeiss");
                if( "iphone".equals(cur_profile_val) ) {
                    cur_profile_val = "vivid";
                }
                int cur_profile_idx = profile_values.indexOf(cur_profile_val);
                String cur_profile_label = (cur_profile_idx >= 0) ? profile_labels.get(cur_profile_idx) : "Sony";
                addIosHeader(getResources().getString(R.string.ultra_detail_color_profile_title));
                addIosSegmented(profile_labels, cur_profile_label, 3, new ButtonOptionsPopupListener() {
                    @Override
                    public void onClick(String option) {
                        int idx = profile_labels.indexOf(option);
                        if( idx >= 0 ) {
                            SharedPreferences.Editor editor = sharedPreferences.edit();
                            editor.putString(PreferenceKeys.UltraDetailColorProfilePreferenceKey, profile_values.get(idx));
                            editor.apply();
                            main_activity.getMainUI().updateColorProfilePreview();
                            main_activity.getMainUI().showTopNotification(option, 1200);
                        }
                    }
                });
            }

            if( !preview.isVideo() && photo_mode == MyApplicationInterface.PhotoMode.NoiseReduction ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "add noise reduction options");

                final String [] nr_mode_values = getResources().getStringArray(R.array.preference_nr_mode_values);
                String [] nr_mode_entries = getResources().getStringArray(R.array.preference_nr_mode_entries);

                if( nr_mode_values.length != nr_mode_entries.length ) {
                    Log.e(TAG, "preference_nr_mode_values and preference_nr_mode_entries are different lengths");
                    throw new RuntimeException();
                }

                //String nr_mode_value = sharedPreferences.getString(PreferenceKeys.NRModePreferenceKey, "preference_nr_mode_normal");
                String nr_mode_value = main_activity.getApplicationInterface().getNRMode();
                nr_mode_index = Arrays.asList(nr_mode_values).indexOf(nr_mode_value);
                if( nr_mode_index == -1 ) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "can't find nr_mode_value " + nr_mode_value + " in nr_mode_values!");
                    nr_mode_index = 0;
                }
                addArrayOptionsToPopup(Arrays.asList(nr_mode_entries), getResources().getString(R.string.preference_nr_mode), true, true, nr_mode_index, false, "NR_MODE", new ArrayOptionsPopupListener() {
                    private void update() {
                        if( nr_mode_index == -1 )
                            return;
                        String new_nr_mode_value = nr_mode_values[nr_mode_index];
                        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        //editor.putString(PreferenceKeys.NRModePreferenceKey, new_nr_mode_value);
                        main_activity.getApplicationInterface().setNRMode(new_nr_mode_value);
                        editor.apply();
                        if( preview.getCameraController() != null ) {
                            preview.setupBurstMode();
                        }
                    }
                    @Override
                    public int onClickPrev() {
                        if( nr_mode_index != -1 && nr_mode_index > 0 ) {
                            nr_mode_index--;
                            update();
                            return nr_mode_index;
                        }
                        return -1;
                    }
                    @Override
                    public int onClickNext() {
                        if( nr_mode_index != -1 && nr_mode_index < nr_mode_values.length-1 ) {
                            nr_mode_index++;
                            update();
                            return nr_mode_index;
                        }
                        return -1;
                    }
                });
            }

            // Auto level feature removed: no auto-stabilise checkbox in the popup.
            if( MyDebug.LOG )
                Log.d(TAG, "PopupView time 8: " + (System.nanoTime() - debug_time));

            // Photo Resolution option removed from popup: Ultra Detail always captures full native RAW resolution.
            if( false && !preview.isVideo() && photo_mode != MyApplicationInterface.PhotoMode.Panorama ) {
                // Only show photo resolutions in photo mode - even if photo snapshots whilst recording video is supported, the
                // resolutions for that won't match what the user has requested for photo mode resolutions.
                // And Panorama mode chooses its own resolution.
                final List<CameraController.Size> picture_sizes = new ArrayList<>(preview.getSupportedPictureSizes(true));
                // take a copy so that we can reorder
                // picture_sizes is sorted high to low, but we want to order low to high
                Collections.reverse(picture_sizes);
                picture_size_index = -1;
                CameraController.Size current_picture_size = preview.getCurrentPictureSize();
                final List<String> picture_size_strings = new ArrayList<>();
                for(int i=0;i<picture_sizes.size();i++) {
                    CameraController.Size picture_size = picture_sizes.get(i);
                    //String size_string = picture_size.width + " x " + picture_size.height;
                    String size_string = picture_size.width + " x " + picture_size.height + " (" + Preview.getMPString(picture_size.width, picture_size.height) +")";
                    picture_size_strings.add(size_string);
                    if( picture_size.equals( current_picture_size ) ) {
                        picture_size_index = i;
                    }
                }
                if( picture_size_index == -1 ) {
                    Log.e(TAG, "couldn't find index of current picture size");
                }
                else {
                    if( MyDebug.LOG )
                        Log.d(TAG, "picture_size_index: " + picture_size_index);
                }
                addArrayOptionsToPopup(picture_size_strings, getResources().getString(R.string.preference_resolution), false, false, picture_size_index, false, "PHOTO_RESOLUTIONS", new ArrayOptionsPopupListener() {
                    final Handler handler = new Handler();
                    final Runnable update_runnable = new Runnable() {
                        @Override
                        public void run() {
                            if (MyDebug.LOG)
                                Log.d(TAG, "update settings due to resolution change");
                            main_activity.updateForSettings(true, "", true, false); // keep the popupview open
                        }
                    };

                    private void update() {
                        if( picture_size_index == -1 )
                            return;
                        CameraController.Size new_size = picture_sizes.get(picture_size_index);
                        String resolution_string = new_size.width + " " + new_size.height;
                        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putString(PreferenceKeys.getResolutionPreferenceKey(preview.getCameraId(), main_activity.getApplicationInterface().getCameraIdSPhysicalPref()), resolution_string);
                        editor.apply();

                        // make it easier to scroll through the list of resolutions without a pause each time
                        // need a longer time for extension modes, due to the need to camera reopening (which will cause the
                        // popup menu to close)
                        final long delay_time = main_activity.getApplicationInterface().isCameraExtensionPref() ? 800 : 400;
                        handler.removeCallbacks(update_runnable);
                        handler.postDelayed(update_runnable, delay_time);
                    }

                    @Override
                    public int onClickPrev() {
                        if( picture_size_index != -1 && picture_size_index > 0 ) {
                            picture_size_index--;
                            update();
                            return picture_size_index;
                        }
                        return -1;
                    }

                    @Override
                    public int onClickNext() {
                        if( picture_size_index != -1 && picture_size_index < picture_sizes.size() - 1 ) {
                            picture_size_index++;
                            update();
                            return picture_size_index;
                        }
                        return -1;
                    }
                });
            }
            if( MyDebug.LOG )
                Log.d(TAG, "PopupView time 9: " + (System.nanoTime() - debug_time));

            // Video resolution is now configured directly from the dedicated top-left Video Size & FPS pill.
            if( MyDebug.LOG )
                Log.d(TAG, "PopupView time 10: " + (System.nanoTime() - debug_time));

            // apertures probably not supported for camera extensions anyway
            if( preview.getSupportedApertures() != null && !is_camera_extension ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "add apertures");

                addTitleToPopup(getResources().getString(R.string.aperture));

                final List<Float> apertures = new ArrayList<>();
                final List<String> apertures_strings = new ArrayList<>();
                float current_aperture = main_activity.getApplicationInterface().getAperturePref();
                String prefix = "F/";

                boolean found_default = false;
                String current_aperture_s = "";
                for(float aperture : preview.getSupportedApertures()) {
                    apertures.add(aperture);
                    String aperture_string = prefix + decimal_format_1dp_force0.format(aperture);
                    apertures_strings.add(aperture_string);
                    if( current_aperture == aperture ) {
                        found_default = true;
                        current_aperture_s = aperture_string;
                    }
                }

                if( !found_default ) {
                    // read from Camera API
                    if( preview.getCameraController() != null && preview.getCameraController().captureResultHasAperture() ) {
                        current_aperture = preview.getCameraController().captureResultAperture();
                        current_aperture_s = prefix + decimal_format_1dp_force0.format(current_aperture);
                    }
                }

                addButtonOptionsToPopup(apertures_strings, -1, -1, "", current_aperture_s, 0, "TEST_APERTURE", new ButtonOptionsPopupListener() {
                    @Override
                    public void onClick(String option) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "clicked aperture: " + option);
                        int index = apertures_strings.indexOf(option);
                        if( index != -1 ) {
                            float new_aperture = apertures.get(index);
                            if( MyDebug.LOG )
                                Log.d(TAG, "new_aperture: " + new_aperture);
                            preview.showToast(null, getResources().getString(R.string.aperture) + ": " + option, true);
                            main_activity.getApplicationInterface().setAperture(new_aperture);
                            if( preview.getCameraController() != null ) {
                                preview.getCameraController().setAperture(new_aperture);
                            }
                        }
                        else {
                            Log.e(TAG, "unknown aperture: " + option);
                        }
                        main_activity.getMainUI().destroyPopup(); // need to recreate popup for new selection
                    }
                });
            }

            if( !preview.isVideo() && photo_mode == MyApplicationInterface.PhotoMode.FastBurst ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "add fast burst options");

                final String [] all_burst_mode_values = getResources().getStringArray(R.array.preference_fast_burst_n_images_values);
                String [] all_burst_mode_entries = getResources().getStringArray(R.array.preference_fast_burst_n_images_entries);

                //String [] burst_mode_values = new String[all_burst_mode_values.length];
                //String [] burst_mode_entries = new String[all_burst_mode_entries.length];
                if( all_burst_mode_values.length != all_burst_mode_entries.length ) {
                    Log.e(TAG, "preference_fast_burst_n_images_values and preference_fast_burst_n_images_entries are different lengths");
                    throw new RuntimeException();
                }

                int max_burst_images = main_activity.getApplicationInterface().getImageSaver().getQueueSize()+1;
                max_burst_images = Math.max(2, max_burst_images); // make sure we at least allow the minimum of 2 burst images!
                if( MyDebug.LOG )
                    Log.d(TAG, "max_burst_images: " + max_burst_images);

                // filter number of burst images - don't allow more than max_burst_images
                List<String> burst_mode_values_l = new ArrayList<>();
                List<String> burst_mode_entries_l = new ArrayList<>();
                for(int i=0;i<all_burst_mode_values.length;i++) {
                    int n_images;
                    try {
                        n_images = Integer.parseInt(all_burst_mode_values[i]);
                    }
                    catch(NumberFormatException e) {
                        MyDebug.logStackTrace(TAG, "failed to parse " + i + "th preference_fast_burst_n_images_values value: " + all_burst_mode_values[i], e);
                        continue;
                    }
                    if( n_images > max_burst_images ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "n_images " + n_images + " is more than max_burst_images: " + max_burst_images);
                        continue;
                    }
                    if( MyDebug.LOG )
                        Log.d(TAG, "n_images " + n_images);
                    burst_mode_values_l.add( all_burst_mode_values[i] );
                    burst_mode_entries_l.add( all_burst_mode_entries[i] );
                }
                final String [] burst_mode_values = burst_mode_values_l.toArray(new String[0]);
                final String [] burst_mode_entries = burst_mode_entries_l.toArray(new String[0]);

                String burst_mode_value = sharedPreferences.getString(PreferenceKeys.FastBurstNImagesPreferenceKey, "5");
                burst_n_images_index = Arrays.asList(burst_mode_values).indexOf(burst_mode_value);
                if( burst_n_images_index == -1 ) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "can't find burst_mode_value " + burst_mode_value + " in burst_mode_values!");
                    burst_n_images_index = 0;
                }
                addArrayOptionsToPopup(Arrays.asList(burst_mode_entries), getResources().getString(R.string.preference_fast_burst_n_images), true, false, burst_n_images_index, false, "FAST_BURST_N_IMAGES", new ArrayOptionsPopupListener() {
                    private void update() {
                        if( burst_n_images_index == -1 )
                            return;
                        String new_burst_mode_value = burst_mode_values[burst_n_images_index];
                        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putString(PreferenceKeys.FastBurstNImagesPreferenceKey, new_burst_mode_value);
                        editor.apply();
                        if( preview.getCameraController() != null ) {
                            preview.getCameraController().setBurstNImages(main_activity.getApplicationInterface().getBurstNImages());
                        }
                    }
                    @Override
                    public int onClickPrev() {
                        if( burst_n_images_index != -1 && burst_n_images_index > 0 ) {
                            burst_n_images_index--;
                            update();
                            return burst_n_images_index;
                        }
                        return -1;
                    }
                    @Override
                    public int onClickNext() {
                        if( burst_n_images_index != -1 && burst_n_images_index < burst_mode_values.length-1 ) {
                            burst_n_images_index++;
                            update();
                            return burst_n_images_index;
                        }
                        return -1;
                    }
                });
            }
            else if( !preview.isVideo() && photo_mode == MyApplicationInterface.PhotoMode.FocusBracketing ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "add focus bracketing options");

                final String [] burst_mode_values = getResources().getStringArray(R.array.preference_focus_bracketing_n_images_values);
                String [] burst_mode_entries = getResources().getStringArray(R.array.preference_focus_bracketing_n_images_entries);

                if( burst_mode_values.length != burst_mode_entries.length ) {
                    Log.e(TAG, "preference_focus_bracketing_n_images_values and preference_focus_bracketing_n_images_entries are different lengths");
                    throw new RuntimeException();
                }

                String burst_mode_value = sharedPreferences.getString(PreferenceKeys.FocusBracketingNImagesPreferenceKey, "3");
                burst_n_images_index = Arrays.asList(burst_mode_values).indexOf(burst_mode_value);
                if( burst_n_images_index == -1 ) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "can't find burst_mode_value " + burst_mode_value + " in burst_mode_values!");
                    burst_n_images_index = 0;
                }
                addArrayOptionsToPopup(Arrays.asList(burst_mode_entries), getResources().getString(R.string.preference_focus_bracketing_n_images), true, false, burst_n_images_index, false, "FOCUS_BRACKETING_N_IMAGES", new ArrayOptionsPopupListener() {
                    private void update() {
                        if( burst_n_images_index == -1 )
                            return;
                        String new_burst_mode_value = burst_mode_values[burst_n_images_index];
                        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putString(PreferenceKeys.FocusBracketingNImagesPreferenceKey, new_burst_mode_value);
                        editor.apply();
                        if( preview.getCameraController() != null ) {
                            preview.getCameraController().setFocusBracketingNImages(main_activity.getApplicationInterface().getFocusBracketingNImagesPref());
                        }
                    }
                    @Override
                    public int onClickPrev() {
                        if( burst_n_images_index != -1 && burst_n_images_index > 0 ) {
                            burst_n_images_index--;
                            update();
                            return burst_n_images_index;
                        }
                        return -1;
                    }
                    @Override
                    public int onClickNext() {
                        if( burst_n_images_index != -1 && burst_n_images_index < burst_mode_values.length-1 ) {
                            burst_n_images_index++;
                            update();
                            return burst_n_images_index;
                        }
                        return -1;
                    }
                });

                addCheckBox(context, scale, getResources().getString(R.string.focus_bracketing_add_infinity), sharedPreferences.getBoolean(PreferenceKeys.FocusBracketingAddInfinityPreferenceKey, false), new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton buttonView,
                                                 boolean isChecked) {
                        final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putBoolean(PreferenceKeys.FocusBracketingAddInfinityPreferenceKey, isChecked);
                        editor.apply();
                        if( preview.getCameraController() != null ) {
                            preview.getCameraController().setFocusBracketingAddInfinity(main_activity.getApplicationInterface().getFocusBracketingAddInfinityPref());
                        }
                    }
                });

                if( main_activity.supportsFocusBracketingSourceAuto() ) {
                    addCheckBox(context, scale, getResources().getString(R.string.focus_bracketing_auto_source_distance), sharedPreferences.getBoolean(PreferenceKeys.FocusBracketingAutoSourceDistancePreferenceKey, false), new CompoundButton.OnCheckedChangeListener() {
                        public void onCheckedChanged(CompoundButton buttonView,
                                                     boolean isChecked) {
                            main_activity.getApplicationInterface().setFocusBracketingSourceAutoPref(isChecked);
                            if( !isChecked ) {
                                preview.setFocusDistance(main_activity.getPreview().getCameraController().captureResultFocusDistance(), false, false);
                            }
                        }
                    });
                }
            }

            if( false && preview.isVideo() ) {
                final List<Float> capture_rate_values = main_activity.getApplicationInterface().getSupportedVideoCaptureRates();
                if( capture_rate_values.size() > 1 ) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "add slow motion / timelapse video options");
                    float capture_rate_value = sharedPreferences.getFloat(PreferenceKeys.getVideoCaptureRatePreferenceKey(preview.getCameraId(), main_activity.getApplicationInterface().getCameraIdSPhysicalPref()), 1.0f);
                    final List<String> capture_rate_str = new ArrayList<>();
                    int capture_rate_std_index = -1;
                    for(int i=0;i<capture_rate_values.size();i++) {
                        float this_capture_rate = capture_rate_values.get(i);
                        if( Math.abs(1.0f - this_capture_rate) < 1.0e-5 ) {
                            capture_rate_str.add(getResources().getString(R.string.preference_video_capture_rate_normal));
                            capture_rate_std_index = i;
                        }
                        else {
                            capture_rate_str.add(this_capture_rate + "x");
                        }
                        if( Math.abs(capture_rate_value - this_capture_rate) < 1.0e-5 ) {
                            video_capture_rate_index = i;
                        }
                    }
                    if( video_capture_rate_index == -1 ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "can't find video_capture_rate_index");
                        // default to no slow motion or timelapse
                        video_capture_rate_index = capture_rate_std_index;
                        if( video_capture_rate_index == -1 ) {
                            Log.e(TAG, "can't find capture_rate_std_index");
                            video_capture_rate_index = 0;
                        }
                    }
                    addArrayOptionsToPopup(capture_rate_str, getResources().getString(R.string.preference_video_capture_rate), true, false, video_capture_rate_index, false, "VIDEOCAPTURERATE", new ArrayOptionsPopupListener() {
                        private int old_video_capture_rate_index = video_capture_rate_index;

                        final Handler handler = new Handler();
                        final Runnable update_runnable = new Runnable() {
                            @Override
                            public void run() {
                                if (MyDebug.LOG)
                                    Log.d(TAG, "update settings due to video capture rate change");
                                main_activity.updateForSettings(true, "", true, false); // keep the popupview open
                            }
                        };

                        private void update() {
                            if( video_capture_rate_index == -1 )
                                return;
                            float new_capture_rate_value = capture_rate_values.get(video_capture_rate_index);
                            SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                            SharedPreferences.Editor editor = sharedPreferences.edit();
                            editor.putFloat(PreferenceKeys.getVideoCaptureRatePreferenceKey(preview.getCameraId(), main_activity.getApplicationInterface().getCameraIdSPhysicalPref()), new_capture_rate_value);
                            editor.apply();

                            float old_capture_rate_value = capture_rate_values.get(old_video_capture_rate_index);
                            boolean old_slow_motion = (old_capture_rate_value < 1.0f-1.0e-5f);
                            boolean new_slow_motion = (new_capture_rate_value < 1.0f-1.0e-5f);
                            // if changing to/from a slow motion mode, this will in general switch on/off high fps frame
                            // rates, which changes the available video resolutions, so we need to re-open the popup
                            boolean keep_popup = (old_slow_motion==new_slow_motion);
                            // only display a toast if the popup is closing
                            //String toast_message = getResources().getString(R.string.preference_video_capture_rate) + ": " + capture_rate_str.get(video_capture_rate_index);
                            String toast_message = "";
                            if( !keep_popup ) {
                                if( new_slow_motion )
                                    toast_message = getResources().getString(R.string.slow_motion_enabled) + "\n" + getResources().getString(R.string.preference_video_capture_rate) + ": " + capture_rate_str.get(video_capture_rate_index);
                                else
                                    toast_message = getResources().getString(R.string.slow_motion_disabled);
                            }
                            if( MyDebug.LOG ) {
                                Log.d(TAG, "update settings due to capture rate change");
                                Log.d(TAG, "old_capture_rate_value: " + old_capture_rate_value);
                                Log.d(TAG, "new_capture_rate_value: " + new_capture_rate_value);
                                Log.d(TAG, "old_slow_motion: " + old_slow_motion);
                                Log.d(TAG, "new_slow_motion: " + new_slow_motion);
                                Log.d(TAG, "keep_popup: " + keep_popup);
                                Log.d(TAG, "toast_message: " + toast_message);
                            }
                            old_video_capture_rate_index = video_capture_rate_index;

                            if( keep_popup ) {
                                // make it easier to scroll through the list of capture rates without a pause each time
                                handler.removeCallbacks(update_runnable);
                                handler.postDelayed(update_runnable, 400);
                            }
                            else {
                                main_activity.updateForSettings(true, toast_message, keep_popup, false);
                            }
                        }
                        @Override
                        public int onClickPrev() {
                            if( video_capture_rate_index != -1 && video_capture_rate_index > 0 ) {
                                video_capture_rate_index--;
                                update();
                                return video_capture_rate_index;
                            }
                            return -1;
                        }
                        @Override
                        public int onClickNext() {
                            if( video_capture_rate_index != -1 && video_capture_rate_index < capture_rate_values.size()-1 ) {
                                video_capture_rate_index++;
                                update();
                                return video_capture_rate_index;
                            }
                            return -1;
                        }
                    });
                }
            }

            // Timer (already available on the top bar) and Repeat/Looping mode are intentionally omitted from this popup.

            if( preview.isVideo() ) {
                // Video options (moved here from Settings > Video settings). Resolution and FPS live
                // in the top-left "FHD · 60" pill.
                final List<String> dr_labels = Arrays.asList("SDR", "10-bit Log");
                final List<String> dr_values = Arrays.asList("off", "log");
                addIosValueSegmented(getResources().getString(R.string.popup_ios_dynamic_range), dr_labels, dr_values,
                        PreferenceKeys.VideoDynamicRangePreferenceKey, "off", 2, sharedPreferences, main_activity);

                final List<String> fmt_labels = Arrays.asList("Auto", "H.264", "HEVC");
                final List<String> fmt_values = Arrays.asList("preference_video_output_format_default",
                        "preference_video_output_format_mpeg4_h264", "preference_video_output_format_mpeg4_hevc");
                addIosValueSegmented(getResources().getString(R.string.popup_ios_video_format), fmt_labels, fmt_values,
                        PreferenceKeys.VideoFormatPreferenceKey, "preference_video_output_format_default", 3, sharedPreferences, main_activity);

                final List<String> audio_labels = Arrays.asList("Camcorder", "External mic", "Default", "Unprocessed");
                final List<String> audio_values = Arrays.asList("audio_src_camcorder", "audio_src_mic", "audio_src_default", "audio_src_unprocessed");
                addIosValueSegmented(getResources().getString(R.string.popup_ios_audio_source), audio_labels, audio_values,
                        PreferenceKeys.RecordAudioSourcePreferenceKey, "audio_src_camcorder", 2, sharedPreferences, main_activity);
            }

            // iOS-style grouped card with switches: stabilization (video), 16-bit DNG (Ultra Detail
            // photo) and Grid.
            addIosHeader(getResources().getString(R.string.popup_ios_capture_header));
            LinearLayout card = addIosCard();
            if( preview.isVideo() && preview.supportsVideoStabilization() ) {
                boolean stab = sharedPreferences.getBoolean(PreferenceKeys.VideoStabilizationPreferenceKey, false);
                addIosToggleRow(card, getResources().getString(R.string.popup_ios_stabilization),
                        getResources().getString(R.string.popup_ios_stabilization_summary), stab, new IosSwitchView.OnToggleListener() {
                    @Override
                    public void onToggle(boolean on) {
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putBoolean(PreferenceKeys.VideoStabilizationPreferenceKey, on);
                        editor.apply();
                        main_activity.updateForSettings(true, "", true, false); // keep the popup open
                    }
                });
            }
            if( !preview.isVideo() && photo_mode == MyApplicationInterface.PhotoMode.UltraDetail ) {
                boolean cur_dng = sharedPreferences.getBoolean(PreferenceKeys.UltraDetailSaveDngPreferenceKey, false);
                addIosToggleRow(card, getResources().getString(R.string.ultra_detail_dng_title),
                        getResources().getString(R.string.popup_ios_dng_summary), cur_dng, new IosSwitchView.OnToggleListener() {
                    @Override
                    public void onToggle(boolean enable) {
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putBoolean(PreferenceKeys.UltraDetailSaveDngPreferenceKey, enable);
                        editor.apply();
                        main_activity.getMainUI().showTopNotification("16-bit DNG: " + (enable ? "On" : "Off"), 1200);
                    }
                });
            }
            String grid_value = sharedPreferences.getString(PreferenceKeys.ShowGridPreferenceKey, "preference_grid_none");
            boolean gridOn = "preference_grid_3x3".equals(grid_value);
            addIosToggleRow(card, getResources().getString(R.string.grid),
                    getResources().getString(R.string.popup_ios_grid_summary), gridOn, new IosSwitchView.OnToggleListener() {
                @Override
                public void onToggle(boolean on) {
                    SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(main_activity);
                    SharedPreferences.Editor editor = sp.edit();
                    editor.putString(PreferenceKeys.ShowGridPreferenceKey, on ? "preference_grid_3x3" : "preference_grid_none");
                    editor.apply();
                    main_activity.getApplicationInterface().getDrawPreview().updateSettings();
                }
            });
            if( MyDebug.LOG )
                Log.d(TAG, "PopupView time 13: " + (System.nanoTime() - debug_time));

            // White Balance, Scene Mode, and Color Effect lists are intentionally removed from popup for a clean UI.

        }

        if( MyDebug.LOG )
            Log.d(TAG, "Overall PopupView time: " + (System.nanoTime() - debug_time));
    }

    // ------------------------------------------------------------ iOS-style building blocks

    private int outer_pad_h_px = 0;

    private int dpx(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** Usable content width (popup width minus horizontal padding). */
    private int innerWidth() {
        return Math.max(dpx(200), getTotalWidth() - 2 * outer_pad_h_px);
    }

    private static android.graphics.drawable.GradientDrawable roundRect(int color, float radiusPx) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    /** Grey sentence-case section header, as in iOS grouped lists. */
    private void addIosHeader(String title) {
        TextView tv = new TextView(getContext());
        tv.setText(title);
        tv.setTextColor(0xFF8E8E93);
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setPadding(dpx(6), dpx(14), dpx(6), dpx(7));
        this.addView(tv, new LinearLayout.LayoutParams(innerWidth(), LayoutParams.WRAP_CONTENT));
    }

    /**
     * iOS segmented control (wrapping into rows of perRow segments inside one rounded track).
     * Selection updates in place; the popup stays open.
     */
    private void addIosSegmented(final List<String> labels, String current, int perRow, final ButtonOptionsPopupListener listener) {
        final Context ctx = getContext();
        LinearLayout track = new LinearLayout(ctx);
        track.setOrientation(LinearLayout.VERTICAL);
        track.setBackground(roundRect(0xFF2C2C2E, dpx(10)));
        int pad = dpx(2);
        track.setPadding(pad, pad, pad, pad);
        final List<TextView> segs = new ArrayList<>();
        LinearLayout row = null;
        for (int i = 0; i < labels.size(); i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpx(32));
                if (i > 0) rlp.topMargin = dpx(2);
                track.addView(row, rlp);
            }
            final String label = labels.get(i);
            final TextView seg = new TextView(ctx);
            seg.setText(label);
            seg.setGravity(android.view.Gravity.CENTER);
            seg.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
            seg.setSingleLine(true);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
            if (i % perRow != 0) slp.leftMargin = dpx(2);
            row.addView(seg, slp);
            segs.add(seg);
            seg.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    for (TextView t : segs) {
                        styleSegment(t, t == seg);
                    }
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    listener.onClick(label);
                }
            });
            styleSegment(seg, label.equals(current));
        }
        // pad an incomplete last row so segments keep equal widths
        int rem = labels.size() % perRow;
        if (rem != 0 && row != null) {
            for (int k = rem; k < perRow; k++) {
                View filler = new View(ctx);
                LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
                flp.leftMargin = dpx(2);
                row.addView(filler, flp);
            }
        }
        this.addView(track, new LinearLayout.LayoutParams(innerWidth(), LayoutParams.WRAP_CONTENT));
    }

    /**
     * Header + segmented control bound to a String preference. Changing it saves the value and
     * re-applies camera settings, keeping the popup open.
     */
    private void addIosValueSegmented(String title, final List<String> labels, final List<String> values,
                                      final String prefKey, String defValue, int perRow,
                                      final SharedPreferences sp, final MainActivity main_activity) {
        String cur = sp.getString(prefKey, defValue);
        int idx = values.indexOf(cur);
        String curLabel = idx >= 0 ? labels.get(idx) : "";
        addIosHeader(title);
        addIosSegmented(labels, curLabel, perRow, new ButtonOptionsPopupListener() {
            @Override
            public void onClick(String option) {
                int i = labels.indexOf(option);
                if( i < 0 || values.get(i).equals(sp.getString(prefKey, ""))) return;
                SharedPreferences.Editor editor = sp.edit();
                editor.putString(prefKey, values.get(i));
                editor.apply();
                main_activity.updateForSettings(true, "", true, false); // keep the popup open
            }
        });
    }

    private void styleSegment(TextView t, boolean selected) {
        if (selected) {
            t.setBackground(roundRect(0xFF636366, dpx(8)));
            t.setTextColor(0xFFFFFFFF);
            t.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        } else {
            t.setBackground(null);
            t.setTextColor(0xD9EBEBF5);
            t.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        }
    }

    /** Rounded grouped "inset" card that holds list rows. */
    private LinearLayout addIosCard() {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(0xFF2C2C2E, dpx(12)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(innerWidth(), LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dpx(8);
        this.addView(card, lp);
        return card;
    }

    /** List row: title (+ grey subtitle) on the left, iOS switch on the right; hairline separators. */
    private void addIosToggleRow(LinearLayout card, String title, String subtitle, boolean checked, final IosSwitchView.OnToggleListener listener) {
        final Context ctx = getContext();
        if (card.getChildCount() > 0) {
            View sep = new View(ctx);
            sep.setBackgroundColor(0xFF3A3A3C);
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, Math.max(1, dpx(0.5f)));
            sl.leftMargin = dpx(16);
            card.addView(sep, sl);
        }
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dpx(52));
        row.setPadding(dpx(16), dpx(8), dpx(12), dpx(8));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        texts.addView(t);
        if (subtitle != null && subtitle.length() > 0) {
            TextView st = new TextView(ctx);
            st.setText(subtitle);
            st.setTextColor(0xFF8E8E93);
            st.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
            texts.addView(st);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        final IosSwitchView sw = new IosSwitchView(ctx);
        sw.setChecked(checked, false);
        sw.setOnToggleListener(listener);
        row.addView(sw);
        // tapping anywhere on the row toggles the switch
        row.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                sw.performClick();
            }
        });
        card.addView(row, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    int getTotalWidth() {
        final float scale = getResources().getDisplayMetrics().density;
        return (int) (total_width_dp * scale + 0.5f); // convert dps to pixels;
    }

    private void changePhotoMode(List<String> photo_modes, List<MyApplicationInterface.PhotoMode> photo_mode_values, String option) {
        if( MyDebug.LOG )
            Log.d(TAG, "changePhotoMode: " + option);

        final MainActivity main_activity = (MainActivity)this.getContext();
        int option_id = -1;
        for(int i=0;i<photo_modes.size() && option_id==-1;i++) {
            if( option.equals( photo_modes.get(i) ) )
                option_id = i;
        }
        if( MyDebug.LOG )
            Log.d(TAG, "mode id: " + option_id);
        if( option_id == -1 ) {
            if( MyDebug.LOG )
                Log.e(TAG, "unknown mode id: " + option_id);
        }
        else {
            MyApplicationInterface.PhotoMode new_photo_mode = photo_mode_values.get(option_id);
            String toast_message = option;
            switch (new_photo_mode) {
                case Standard:
                    toast_message = getResources().getString(R.string.photo_mode_standard_full);
                    break;
                case ExpoBracketing:
                    toast_message = getResources().getString(R.string.photo_mode_expo_bracketing_full);
                    break;
                case FocusBracketing:
                    toast_message = getResources().getString(R.string.photo_mode_focus_bracketing_full);
                    break;
                case FastBurst:
                    toast_message = getResources().getString(R.string.photo_mode_fast_burst_full);
                    break;
                case NoiseReduction:
                    toast_message = getResources().getString(R.string.photo_mode_noise_reduction_full);
                    break;
                case UltraDetail:
                    toast_message = getResources().getString(R.string.photo_mode_ultra_detail);
                    break;
                case Panorama:
                    toast_message = getResources().getString(R.string.photo_mode_panorama_full);
                    break;
                case X_Auto:
                    toast_message = getResources().getString(R.string.photo_mode_x_auto_full);
                    break;
                case X_HDR:
                    toast_message = getResources().getString(R.string.photo_mode_x_hdr_full);
                    break;
                case X_Night:
                    toast_message = getResources().getString(R.string.photo_mode_x_night_full);
                    break;
                case X_Bokeh:
                    toast_message = getResources().getString(R.string.photo_mode_x_bokeh_full);
                    break;
                case X_Beauty:
                    toast_message = getResources().getString(R.string.photo_mode_x_beauty_full);
                    break;
            }
            final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
            SharedPreferences.Editor editor = sharedPreferences.edit();
            switch (new_photo_mode) {
                case Standard:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_std");
                    break;
                case DRO:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_dro");
                    break;
                case HDR:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_hdr");
                    break;
                case ExpoBracketing:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_expo_bracketing");
                    break;
                case FocusBracketing:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_focus_bracketing");
                    break;
                case FastBurst:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_fast_burst");
                    break;
                case NoiseReduction:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_noise_reduction");
                    break;
                case UltraDetail:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_ultra_detail");
                    break;
                case Panorama:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_panorama");
                    break;
                case X_Auto:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_x_auto");
                    break;
                case X_HDR:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_x_hdr");
                    break;
                case X_Night:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_x_night");
                    break;
                case X_Bokeh:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_x_bokeh");
                    break;
                case X_Beauty:
                    editor.putString(PreferenceKeys.PhotoModePreferenceKey, "preference_photo_mode_x_beauty");
                    break;
                default:
                    if (MyDebug.LOG)
                        Log.e(TAG, "unknown new_photo_mode: " + new_photo_mode);
                    break;
            }
            editor.apply();

            boolean done_dialog = false;
            if( new_photo_mode == MyApplicationInterface.PhotoMode.HDR ) {
                boolean done_hdr_info = sharedPreferences.contains(PreferenceKeys.HDRInfoPreferenceKey);
                if( !done_hdr_info ) {
                    main_activity.getMainUI().showInfoDialog(R.string.photo_mode_hdr, R.string.hdr_info, PreferenceKeys.HDRInfoPreferenceKey);
                    done_dialog = true;
                }
            }
            else if( new_photo_mode == MyApplicationInterface.PhotoMode.Panorama ) {
                boolean done_panorama_info = sharedPreferences.contains(PreferenceKeys.PanoramaInfoPreferenceKey);
                if( !done_panorama_info ) {
                    main_activity.getMainUI().showInfoDialog(R.string.photo_mode_panorama_full, R.string.panorama_info, PreferenceKeys.PanoramaInfoPreferenceKey);
                    done_dialog = true;
                }
            }

            if( done_dialog ) {
                // no need to show toast
                toast_message = null;
            }

            main_activity.getApplicationInterface().getDrawPreview().updateSettings(); // because we cache the photomode
            main_activity.updateForSettings(true, toast_message, false, true); // need to setup the camera again, as options may change (e.g., required burst mode, or whether RAW is allowed in this mode)
            main_activity.getMainUI().destroyPopup(); // need to recreate popup for new selection
        }
    }

    public void switchToWhiteBalance(String selected_value) {
        if( MyDebug.LOG )
            Log.d(TAG, "switchToWhiteBalance: " + selected_value);
        final MainActivity main_activity = (MainActivity)this.getContext();
        final Preview preview = main_activity.getPreview();
        boolean close_popup = false;
        int temperature = -1;
        if( selected_value.equals("manual") ) {
            if( preview.getCameraController() != null ) {
                String current_white_balance = preview.getCameraController().getWhiteBalance();
                if( current_white_balance == null || !current_white_balance.equals("manual") ) {
                    // try to choose a default manual white balance temperature as close as possible to the current auto
                    if( MyDebug.LOG )
                        Log.d(TAG, "changed to manual white balance");
                    close_popup = true;
                    if( preview.getCameraController().captureResultHasWhiteBalanceTemperature() ) {
                        temperature = preview.getCameraController().captureResultWhiteBalanceTemperature();
                        if( MyDebug.LOG )
                            Log.d(TAG, "default to manual white balance temperature: " + temperature);
                        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putInt(PreferenceKeys.WhiteBalanceTemperaturePreferenceKey, temperature);
                        editor.apply();
                    }
                    // otherwise default to the saved value

                    if( !main_activity.getMainUI().isExposureUIOpen() ) {
                        // also open the exposure UI, to show the
                        main_activity.getMainUI().toggleExposureUI();
                    }
                }
            }
        }

        if( preview.getCameraController() != null ) {
            preview.getCameraController().setWhiteBalance(selected_value);
            if( temperature > 0 ) {
                preview.getCameraController().setWhiteBalanceTemperature(temperature);
                // also need to update the slider!
                main_activity.setManualWBSeekbar();
            }
        }
        // keep popup open, unless switching to manual
        if( close_popup ) {
            main_activity.closePopup();
        }
        //main_activity.updateForSettings(getResources().getString(R.string.white_balance) + ": " + selected_value);
        //main_activity.closePopup();
    }

    static abstract class ButtonOptionsPopupListener {
        public abstract void onClick(String option);
    }

    private void addCheckBox(Context context, float scale, CharSequence text, boolean checked, CompoundButton.OnCheckedChangeListener listener) {
        @SuppressLint("InflateParams")
        final View switch_view = LayoutInflater.from(context).inflate(R.layout.popupview_switch, null);
        final SwitchCompat checkBox = switch_view.findViewById(R.id.popupview_switch);
        checkBox.setText(text);
        {
            // align the checkbox a bit better
            checkBox.setGravity(Gravity.RIGHT);
            LayoutParams params = new LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.MATCH_PARENT
            );
            final int right_padding = (int) (20 * scale + 0.5f); // convert dps to pixels
            params.setMargins(0, 0, right_padding, 0);
            checkBox.setLayoutParams(params);
        }
        if( checked )
            checkBox.setChecked(checked);
        checkBox.setOnCheckedChangeListener(listener);
        this.addView(checkBox);
    }

    /** Creates UI for selecting an option for multiple possibilites, by placing buttons in one or
     *  more rows.
     * @param max_buttons_per_row If 0, then all buttons will be placed on the same row. Otherwise,
     *                            this is the number of buttons per row, multiple rows will be
     *                            created if necessary.
     */
    private void addButtonOptionsToPopup(List<String> supported_options, int icons_id, int values_id, String prefix_string, String current_value, int max_buttons_per_row, String test_key, final ButtonOptionsPopupListener listener) {
        if(MyDebug.LOG)
            Log.d(TAG, "addButtonOptionsToPopup");
        MainActivity main_activity = (MainActivity)this.getContext();
        createButtonOptions(this, this.getContext(), total_width_dp, main_activity.getMainUI().getTestUIButtonsMap(), supported_options, icons_id, values_id, prefix_string, true, current_value, max_buttons_per_row, test_key, listener);
    }

    public static String getButtonOptionString(boolean include_prefix, String prefix_string, String supported_option) {
        return (include_prefix ? prefix_string : "") + "\n" + supported_option;
    }

    static List<View> createButtonOptions(ViewGroup parent, Context context, int total_width_dp, Map<String, View> test_ui_buttons, List<String> supported_options, int icons_id, int values_id, String prefix_string, boolean include_prefix, String current_value, int max_buttons_per_row, String test_key, final ButtonOptionsPopupListener listener) {
        if( MyDebug.LOG )
            Log.d(TAG, "createButtonOptions");
        final List<View> buttons = new ArrayList<>();
        if( supported_options != null ) {
            final long debug_time = System.nanoTime();
            LinearLayout ll2 = new LinearLayout(context);
            ll2.setOrientation(LinearLayout.HORIZONTAL);
            if( MyDebug.LOG )
                Log.d(TAG, "addButtonOptionsToPopup time 1: " + (System.nanoTime() - debug_time));
            String [] icons = icons_id != -1 ? context.getResources().getStringArray(icons_id) : null;
            String [] values = values_id != -1 ? context.getResources().getStringArray(values_id) : null;
            if( MyDebug.LOG )
                Log.d(TAG, "addButtonOptionsToPopup time 2: " + (System.nanoTime() - debug_time));

            final float scale = context.getResources().getDisplayMetrics().density;
            final float scale_font = context.getResources().getDisplayMetrics().scaledDensity;
            if( MyDebug.LOG )
                Log.d(TAG, "addButtonOptionsToPopup time 2.04: " + (System.nanoTime() - debug_time));
            int actual_max_per_row = supported_options.size();
            if( max_buttons_per_row > 0 )
                actual_max_per_row = Math.min(actual_max_per_row, max_buttons_per_row);
            int button_width_dp = total_width_dp/actual_max_per_row;
            boolean use_scrollview = false;
            final int min_button_width_dp = 48; // needs to be at least 48dp to avoid Google Play pre-launch accessibility report warnings
            if( button_width_dp < min_button_width_dp && max_buttons_per_row == 0 ) {
                button_width_dp = min_button_width_dp;
                use_scrollview = true;
            }
            int button_width = (int)(button_width_dp * scale + 0.5f); // convert dps to pixels
            if( MyDebug.LOG ) {
                Log.d(TAG, "actual_max_per_row: " + actual_max_per_row);
                Log.d(TAG, "button_width_dp: " + button_width_dp);
                Log.d(TAG, "button_width: " + button_width);
                Log.d(TAG, "use_scrollview: " + use_scrollview);
            }

            View.OnClickListener on_click_listener = new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String supported_option = (String)v.getTag();
                    if( MyDebug.LOG )
                        Log.d(TAG, "clicked: " + supported_option);
                    listener.onClick(supported_option);
                }
            };
            View current_view = null;
            if( MyDebug.LOG )
                Log.d(TAG, "addButtonOptionsToPopup time 2.05: " + (System.nanoTime() - debug_time));

            for(int button_indx=0;button_indx<supported_options.size();button_indx++) {
                final String supported_option = supported_options.get(button_indx);
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.06: " + (System.nanoTime() - debug_time));
                if( MyDebug.LOG )
                    Log.d(TAG, "button_indx = " + button_indx);

                if( max_buttons_per_row > 0 && button_indx > 0 && button_indx % max_buttons_per_row == 0 ) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "start a new row");
                    // add the previous row
                    // no need to handle use_scrollview, as we don't support scrollviews with multiple rows
                    parent.addView(ll2);
                    ll2 = new LinearLayout(context);
                    ll2.setOrientation(LinearLayout.HORIZONTAL);

                    int n_remaining = supported_options.size() - button_indx;
                    if( MyDebug.LOG )
                        Log.d(TAG, "n_remaining: " + n_remaining);
                    if( n_remaining <= max_buttons_per_row ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "final row");
                        button_width_dp = total_width_dp/n_remaining;
                        button_width = (int)(button_width_dp * scale + 0.5f); // convert dps to pixels
                    }
                }

                if( MyDebug.LOG )
                    Log.d(TAG, "supported_option: " + supported_option);
                int resource = -1;
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.08: " + (System.nanoTime() - debug_time));
                if( icons != null && values != null ) {
                    int index = -1;
                    for(int i=0;i<values.length && index==-1;i++) {
                        if( values[i].equals(supported_option) )
                            index = i;
                    }
                    if( MyDebug.LOG )
                        Log.d(TAG, "index: " + index);
                    if( index != -1 ) {
                        resource = context.getResources().getIdentifier(icons[index], null, context.getApplicationContext().getPackageName());
                    }
                }
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.1: " + (System.nanoTime() - debug_time));

                String button_string;
                // hacks for ISO mode ISO_HJR (e.g., on Samsung S5)
                // also some devices report e.g. "ISO100" etc
                if( prefix_string.isEmpty() ) {
                    button_string = supported_option;
                }
                else if( prefix_string.equalsIgnoreCase("ISO") && supported_option.length() >= 4 && supported_option.substring(0, 4).equalsIgnoreCase("ISO_") ) {
                    button_string = getButtonOptionString(include_prefix, prefix_string, supported_option.substring(4));
                }
                else if( prefix_string.equalsIgnoreCase("ISO") && supported_option.length() >= 3 && supported_option.substring(0, 3).equalsIgnoreCase("ISO") ) {
                    button_string = getButtonOptionString(include_prefix, prefix_string, supported_option.substring(3));
                }
                else {
                    button_string = getButtonOptionString(include_prefix, prefix_string, supported_option);
                }
                if( MyDebug.LOG )
                    Log.d(TAG, "button_string: " + button_string);
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.105: " + (System.nanoTime() - debug_time));
                View view;
                if( resource != -1 ) {
                    ImageButton image_button = new ImageButton(context);
                    if( MyDebug.LOG )
                        Log.d(TAG, "addButtonOptionsToPopup time 2.11: " + (System.nanoTime() - debug_time));
                    view = image_button;
                    buttons.add(view);
                    ll2.addView(view);
                    if( MyDebug.LOG )
                        Log.d(TAG, "addButtonOptionsToPopup time 2.12: " + (System.nanoTime() - debug_time));

                    //image_button.setImageResource(resource);
                    final MainActivity main_activity = (MainActivity)context;
                    Bitmap bm = main_activity.getPreloadedBitmap(resource);
                    if( bm != null )
                        image_button.setImageBitmap(bm);
                    else {
                        if( MyDebug.LOG )
                            Log.d(TAG, "failed to find bitmap for resource " + resource + "!");
                    }
                    if( MyDebug.LOG )
                        Log.d(TAG, "addButtonOptionsToPopup time 2.13: " + (System.nanoTime() - debug_time));
                    image_button.setScaleType(ScaleType.FIT_CENTER);
                    image_button.setBackgroundColor(Color.TRANSPARENT);
                    final int padding = (int) (7 * scale + 0.5f); // convert dps to pixels
                    view.setPadding(padding, padding, padding, padding);
                }
                else {
                    @SuppressLint("InflateParams")
                    final View button_view = LayoutInflater.from(context).inflate(R.layout.popupview_button, null);
                    final Button button = button_view.findViewById(R.id.button);

                    button.setBackgroundColor(Color.TRANSPARENT); // workaround for Android 6 crash! Also looks nicer anyway...
                    view = button;
                    buttons.add(view);
                    ll2.addView(view);

                    button.setText(button_string);
                    button.setTextSize(TypedValue.COMPLEX_UNIT_SP, button_text_size_dip);
                    button.setTypeface(null, Typeface.NORMAL);
                    button.setTextColor(Color.WHITE);
                    // need 0 padding so we have enough room to display text for ISO buttons, when there are 6 ISO settings
                    final int padding = (int) (0 * scale + 0.5f); // convert dps to pixels
                    view.setPadding(padding, padding, padding, padding);
                }
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.2: " + (System.nanoTime() - debug_time));

                int btnGapH = (int) (2 * scale + 0.5f);
                int btnGapV = (int) (3 * scale + 0.5f);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        Math.max(1, button_width - 2 * btnGapH),
                        (int) (34 * ((resource != -1) ? scale : scale_font) + 0.5f));
                params.setMargins(btnGapH, btnGapV, btnGapH, btnGapV);
                view.setLayoutParams(params);

                view.setContentDescription(button_string);
                if( supported_option.equals(current_value) ) {
                    setButtonSelected(view, true);
                    current_view = view;
                }
                else {
                    setButtonSelected(view, false);
                }
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.3: " + (System.nanoTime() - debug_time));
                view.setTag(supported_option);
                view.setOnClickListener(on_click_listener);
                if( MyDebug.LOG )
                    Log.d(TAG, "addButtonOptionsToPopup time 2.35: " + (System.nanoTime() - debug_time));
                if( test_ui_buttons != null )
                    test_ui_buttons.put(test_key + "_" + supported_option, view);
                if( MyDebug.LOG ) {
                    Log.d(TAG, "addButtonOptionsToPopup time 2.4: " + (System.nanoTime() - debug_time));
                    Log.d(TAG, "added to popup_buttons: " + test_key + "_" + supported_option + " view: " + view);
                    if( test_ui_buttons != null )
                        Log.d(TAG, "test_ui_buttons is now: " + test_ui_buttons);
                }
            }
            if( MyDebug.LOG )
                Log.d(TAG, "addButtonOptionsToPopup time 3: " + (System.nanoTime() - debug_time));
            if( use_scrollview ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "using scrollview");
                final int total_width = (int) (total_width_dp * scale + 0.5f); // convert dps to pixels;
                final HorizontalScrollView scroll = new HorizontalScrollView(context);
                scroll.addView(ll2);
                {
                    ViewGroup.LayoutParams params = new LayoutParams(
                            total_width,
                            LayoutParams.WRAP_CONTENT);
                    scroll.setLayoutParams(params);
                }
                parent.addView(scroll);
                if( current_view != null ) {
                    // scroll to the selected button
                    final View final_current_view = current_view;
                    final int final_button_width = button_width;
                    parent.getViewTreeObserver().addOnGlobalLayoutListener(
                            new OnGlobalLayoutListener() {
                                @Override
                                public void onGlobalLayout() {
                                    // scroll so selected button is centred
                                    int jump_x = final_current_view.getLeft() - (total_width-final_button_width)/2;
                                    // scrollTo should automatically clamp to the bounds of the view, but just in case
                                    jump_x = Math.min(jump_x, total_width-1);
                                    if( jump_x > 0 ) {
                                        scroll.scrollTo(jump_x, 0);
                                    }
                                }
                            }
                    );
                }
            }
            else {
                if( MyDebug.LOG )
                    Log.d(TAG, "not using scrollview");
                parent.addView(ll2);
            }
            if( MyDebug.LOG )
                Log.d(TAG, "addButtonOptionsToPopup time 4: " + (System.nanoTime() - debug_time));
        }
        return buttons;
    }

    static void setButtonSelected(View view, boolean selected) {
        view.setAlpha(selected ? ALPHA_BUTTON_SELECTED : ALPHA_BUTTON);
        view.setBackgroundResource(selected ? R.drawable.oneui_popup_option_selected : R.drawable.oneui_popup_option_normal);
        if (view instanceof Button) {
            ((Button) view).setTextColor(selected ? 0xFFFFCB0C : 0xFFFCFCFC);
        }
    }

    private void addTitleToPopup(final String title) {
        final long debug_time = System.nanoTime();

        @SuppressLint("InflateParams")
        final View view = LayoutInflater.from(this.getContext()).inflate(R.layout.popupview_textview, null);
        final TextView text_view = view.findViewById(R.id.text_view);

        text_view.setText(title);
        this.addView(text_view);
        if( MyDebug.LOG )
            Log.d(TAG, "addTitleToPopup time: " + (System.nanoTime() - debug_time));
    }

    private abstract static class RadioOptionsListener {
        /** Called when a radio option is selected.
         * @param selected_value The entry in the supplied supported_options_values list (received
         *                       by addRadioOptionsToPopup) that corresponds to the selected radio
         *                       option.
         */
        protected abstract void onClick(String selected_value);
    }

    /** Adds a set of radio options to the popup menu.
     * @param sharedPreferences         The SharedPreferences.
     * @param supported_options_entries The strings to display on the radio options.
     * @param supported_options_values  A corresponding array of values. These aren't shown to the
     *                                  user, but are the values that will be set in the
     *                                  sharedPreferences, and passed to the listener.
     * @param title                     The text to display as a title for this radio group.
     * @param preference_key            The preference key to use for the values in the
     *                                  sharedPreferences. May be null, in which case it's up to
     *                                  the user to save the new preference via a listener.
     * @param default_value             The default value for the preference_key in the
     *                                  sharedPreferences. Only needed if preference_key is
     *                                  non-null.
     * @param current_option_value      If preference_key is null, this should be the currently
     *                                  selected value. Otherwise, this is ignored.
     * @param test_key                  Used for testing, a tag to identify the RadioGroup that's
     *                                  created.
     * @param listener                  If null, selecting an option will call
     *                                  MainActivity.updateForSettings() and close the popup. If
     *                                  not null, instead selecting an option will call the
     *                                  listener.
     */
    private void addRadioOptionsToPopup(final SharedPreferences sharedPreferences, final List<String> supported_options_entries, final List<String> supported_options_values, final String title, final String preference_key, final String default_value, final String current_option_value, final String test_key, final RadioOptionsListener listener) {
        if( MyDebug.LOG )
            Log.d(TAG, "addRadioOptionsToPopup: " + title);
        if( supported_options_entries != null ) {
            final MainActivity main_activity = (MainActivity)this.getContext();
            final long debug_time = System.nanoTime();

            @SuppressLint("InflateParams")
            final View button_view = LayoutInflater.from(this.getContext()).inflate(R.layout.popupview_button, null);
            final Button button = button_view.findViewById(R.id.button);

            final float radioScale = getResources().getDisplayMetrics().density;
            button.setBackgroundResource(R.drawable.oneui_popup_option_normal);
            button.setText(title + "...");
            button.setAllCaps(false);
            button.setTextSize(TypedValue.COMPLEX_UNIT_SP, standard_text_size_dip);
            button.setTypeface(null, Typeface.NORMAL);
            button.setTextColor(0xFFFCFCFC);
            LinearLayout.LayoutParams radioBtnLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (int) (32 * radioScale + 0.5f));
            int rGapH = (int) (2 * radioScale + 0.5f);
            int rGapV = (int) (3 * radioScale + 0.5f);
            radioBtnLp.setMargins(rGapH, rGapV, rGapH, rGapV);
            button.setLayoutParams(radioBtnLp);
            this.addView(button);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToPopup time 1: " + (System.nanoTime() - debug_time));

            final RadioGroup rg = new RadioGroup(this.getContext());
            rg.setOrientation(RadioGroup.VERTICAL);
            rg.setVisibility(View.GONE);
            main_activity.getMainUI().getTestUIButtonsMap().put(test_key, rg);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToPopup time 2: " + (System.nanoTime() - debug_time));

            button.setOnClickListener(new OnClickListener() {
                private boolean opened = false;
                private boolean created = false;

                @Override
                public void onClick(View view) {
                    if( MyDebug.LOG )
                        Log.d(TAG, "clicked to open radio buttons menu: " + title);
                    if( opened ) {
                        //rg.removeAllViews();
                        rg.setVisibility(View.GONE);
                        final ScrollView popup_container = main_activity.findViewById(R.id.popup_container);
                        // need to invalidate/requestLayout so that the scrollview's scroll positions update - otherwise scrollBy below doesn't work properly, when the user reopens the radio buttons
                        popup_container.invalidate();
                        popup_container.requestLayout();
                    }
                    else {
                        if( !created ) {
                            addRadioOptionsToGroup(rg, sharedPreferences, supported_options_entries, supported_options_values, title, preference_key, default_value, current_option_value, test_key, listener);
                            created = true;
                        }
                        rg.setVisibility(View.VISIBLE);
                        final ScrollView popup_container = main_activity.findViewById(R.id.popup_container);
                        popup_container.getViewTreeObserver().addOnGlobalLayoutListener(
                                new OnGlobalLayoutListener() {
                                    @Override
                                    public void onGlobalLayout() {
                                        if( MyDebug.LOG )
                                            Log.d(TAG, "onGlobalLayout()");
                                        // stop listening - only want to call this once!
                                        popup_container.getViewTreeObserver().removeOnGlobalLayoutListener(this);

                                        // so that the user sees the options appear, if the button is at the bottom of the current scrollview position
                                        if( rg.getChildCount() > 0 ) {
                                            int id = rg.getCheckedRadioButtonId();
                                            if( id >= 0 && id < rg.getChildCount() ) {
                                                popup_container.smoothScrollBy(0, rg.getChildAt(id).getBottom());
                                            }
                                        }
                                    }
                                }
                        );
                    }
                    opened = !opened;
                }
            });

            this.addView(rg);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToPopup time 5: " + (System.nanoTime() - debug_time));
        }
    }

    private void addRadioOptionsToGroup(final RadioGroup rg, SharedPreferences sharedPreferences, List<String> supported_options_entries, List<String> supported_options_values, final String title, final String preference_key, final String default_value, String current_option_value, final String test_key, final RadioOptionsListener listener) {
        if( MyDebug.LOG )
            Log.d(TAG, "addRadioOptionsToGroup: " + title);
        if( preference_key != null )
            current_option_value = sharedPreferences.getString(preference_key, default_value);
        final long debug_time = System.nanoTime();
        final MainActivity main_activity = (MainActivity)this.getContext();
        int count = 0;
        for(int i=0;i<supported_options_entries.size();i++) {
            final String supported_option_entry = supported_options_entries.get(i);
            final String supported_option_value = supported_options_values.get(i);
            if( MyDebug.LOG ) {
                Log.d(TAG, "supported_option_entry: " + supported_option_entry);
                Log.d(TAG, "supported_option_value: " + supported_option_value);
            }
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 1: " + (System.nanoTime() - debug_time));

            // Inflating from XML made opening the radio button sub-menus much slower on old devices (e.g., Galaxy Nexus),
            // however testing showed this is also just as slow if we programmatically create a new AppCompatRadioButton().
            // I.e., the slowdown is due to using AppCompatRadioButton (which AppCompat will automatically use if creating
            // a RadioButton from XML) rather than inflating from XML.
            // Whilst creating a new RadioButton() was faster, we can't do that anymore due to emoji policy!
            @SuppressLint("InflateParams")
            final View view = LayoutInflater.from(this.getContext()).inflate(R.layout.popupview_radiobutton, null);
            final RadioButton button = view.findViewById(R.id.popupview_radiobutton);

            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 2: " + (System.nanoTime() - debug_time));

            button.setId(count);

            button.setText(supported_option_entry);
            button.setTextSize(TypedValue.COMPLEX_UNIT_SP, standard_text_size_dip);
            button.setTextColor(Color.WHITE);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 3: " + (System.nanoTime() - debug_time));
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 4: " + (System.nanoTime() - debug_time));
            rg.addView(button);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 5: " + (System.nanoTime() - debug_time));

            if( supported_option_value.equals(current_option_value) ) {
                //button.setChecked(true);
                rg.check(count);
            }
            count++;

            button.setContentDescription(supported_option_entry);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 6: " + (System.nanoTime() - debug_time));
            button.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if( MyDebug.LOG ) {
                        Log.d(TAG, "clicked current_option entry: " + supported_option_entry);
                        Log.d(TAG, "clicked current_option entry: " + supported_option_value);
                    }
                    if( preference_key != null ) {
                        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(main_activity);
                        SharedPreferences.Editor editor = sharedPreferences.edit();
                        editor.putString(preference_key, supported_option_value);
                        editor.apply();
                    }

                    if( listener != null ) {
                        listener.onClick(supported_option_value);
                    }
                    else {
                        main_activity.updateForSettings(true, title + ": " + supported_option_entry);
                        main_activity.closePopup();
                    }
                }
            });
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 7: " + (System.nanoTime() - debug_time));
            main_activity.getMainUI().getTestUIButtonsMap().put(test_key + "_" + supported_option_value, button);
            if( MyDebug.LOG )
                Log.d(TAG, "addRadioOptionsToGroup time 8: " + (System.nanoTime() - debug_time));
        }
        if( MyDebug.LOG )
            Log.d(TAG, "addRadioOptionsToGroup time total: " + (System.nanoTime() - debug_time));
    }

    private abstract static class ArrayOptionsPopupListener {
        protected abstract int onClickPrev();
        protected abstract int onClickNext();
    }

    private void setArrayOptionsText(List<String> supported_options, String title, TextView textView, boolean title_in_options, boolean title_in_options_first_only, int current_index) {
        if( title_in_options && !( current_index != 0 && title_in_options_first_only ) )
            textView.setText(title + ": " + supported_options.get(current_index));
        else
            textView.setText(supported_options.get(current_index));
    }

    /** Adds a set of options to the popup menu, where there user can select one option out of an array of values, using previous or
     *  next buttons to switch between them.
     * @param supported_options The strings for the array of values to choose from.
     * @param title Title to display.
     * @param title_in_options Prepend the title to each of the values, rather than above the values.
     * @param title_in_options_first_only If title_in_options is true, only prepend to the first option.
     * @param current_index Index in the supported_options array of the currently selected option.
     * @param cyclic Whether the user can cycle beyond the start/end, to wrap around.
     * @param test_key Used to keep track of the UI elements created, for testing.
     * @param listener Listener called when previous/next buttons are clicked (and hence the option
     *                 changed).
     */
    private void addArrayOptionsToPopup(final List<String> supported_options, final String title, final boolean title_in_options, final boolean title_in_options_first_only, final int current_index, final boolean cyclic, final String test_key, final ArrayOptionsPopupListener listener) {
        if( supported_options != null && current_index != -1 ) {
            if( !title_in_options ) {
                addTitleToPopup(title);
            }

            final MainActivity main_activity = (MainActivity)this.getContext();

            final long debug_time = System.nanoTime();

            @SuppressLint("InflateParams")
            final View ll2 = LayoutInflater.from(this.getContext()).inflate(R.layout.popupview_arrayoptions, null);
            final TextView text_view = ll2.findViewById(R.id.text_view);
            final Button prev_button = ll2.findViewById(R.id.button_left);
            final Button next_button = ll2.findViewById(R.id.button_right);

            setArrayOptionsText(supported_options, title, text_view, title_in_options, title_in_options_first_only, current_index);
            //text_view.setBackgroundColor(Color.GRAY); // debug
            text_view.setTextSize(TypedValue.COMPLEX_UNIT_SP, standard_text_size_dip);
            text_view.setSingleLine(true); // if text too long for the button, we'd rather not have wordwrap, even if it means cutting some text off
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
            // Yuck! We want the arrow_button_w to be fairly large so that users can touch the arrow buttons easily, but if
            // the text is too much for the button size, we'd rather it extend into the arrow buttons (which the user won't see
            // anyway, since the button backgrounds are transparent).
            // Needed for OnePlus 3T and Nokia 8, for camera resolution
            params.setMargins(-arrow_button_w/2, 0, -arrow_button_w/2, 0);
            text_view.setLayoutParams(params);

            final float scale = getResources().getDisplayMetrics().density;
            final int padding = (int) (0 * scale + 0.5f); // convert dps to pixels
            prev_button.setBackgroundColor(Color.TRANSPARENT); // workaround for Android 6 crash!
            //ll2.addView(prev_button);
            prev_button.setText("‹");
            prev_button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.0f);
            prev_button.setTextColor(0xFFFCFCFC);
            prev_button.setTypeface(null, Typeface.NORMAL);
            prev_button.setPadding(padding, padding, padding, padding);
            ViewGroup.LayoutParams vg_params = prev_button.getLayoutParams();
            vg_params.width = arrow_button_w;
            vg_params.height = arrow_button_h;
            prev_button.setLayoutParams(vg_params);
            prev_button.setVisibility( (cyclic || current_index > 0) ? View.VISIBLE : View.INVISIBLE);
            prev_button.setContentDescription( getResources().getString(R.string.previous) + " " + title);
            main_activity.getMainUI().getTestUIButtonsMap().put(test_key + "_PREV", prev_button);

            //ll2.addView(text_view);
            main_activity.getMainUI().getTestUIButtonsMap().put(test_key, text_view);

            next_button.setBackgroundColor(Color.TRANSPARENT); // workaround for Android 6 crash!
            //ll2.addView(next_button);
            next_button.setText("›");
            next_button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.0f);
            next_button.setTextColor(0xFFFCFCFC);
            next_button.setTypeface(null, Typeface.NORMAL);
            next_button.setPadding(padding, padding, padding, padding);
            vg_params = next_button.getLayoutParams();
            vg_params.width = arrow_button_w;
            vg_params.height = arrow_button_h;
            next_button.setLayoutParams(vg_params);
            next_button.setVisibility( (cyclic || current_index < supported_options.size()-1) ? View.VISIBLE : View.INVISIBLE);
            next_button.setContentDescription( getResources().getString(R.string.next) + " " + title);
            main_activity.getMainUI().getTestUIButtonsMap().put(test_key + "_NEXT", next_button);

            // test:
			/*prev_button.setText(prev_button.getContentDescription());
			prev_button.setAllCaps(false);
			next_button.setText(next_button.getContentDescription());
			next_button.setAllCaps(false);*/

            prev_button.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int new_index = listener.onClickPrev();
                    if( new_index != -1 ) {
                        setArrayOptionsText(supported_options, title, text_view, title_in_options, title_in_options_first_only, new_index);
                        prev_button.setVisibility( (cyclic || new_index > 0) ? View.VISIBLE : View.INVISIBLE);
                        next_button.setVisibility( (cyclic || new_index < supported_options.size()-1) ? View.VISIBLE : View.INVISIBLE);
                    }
                }
            });
            next_button.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int new_index = listener.onClickNext();
                    if( new_index != -1 ) {
                        setArrayOptionsText(supported_options, title, text_view, title_in_options, title_in_options_first_only, new_index);
                        prev_button.setVisibility( (cyclic || new_index > 0) ? View.VISIBLE : View.INVISIBLE);
                        next_button.setVisibility( (cyclic || new_index < supported_options.size()-1) ? View.VISIBLE : View.INVISIBLE);
                    }
                }
            });

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            int aGapH = (int) (2 * scale + 0.5f);
            int aGapV = (int) (3 * scale + 0.5f);
            rowLp.setMargins(aGapH, aGapV, aGapH, aGapV);
            ll2.setLayoutParams(rowLp);
            this.addView(ll2);

            if( MyDebug.LOG )
                Log.d(TAG, "addArrayOptionsToPopup time: " + (System.nanoTime() - debug_time));
        }
    }
}
