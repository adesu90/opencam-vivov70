package net.sourceforge.opencamera;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * Foreground service keeping OMT camera streaming alive and compliant with
 * Android 14-16 / OriginOS 6 background execution restrictions.
 *
 * Uses foregroundServiceType="camera" (declared in AndroidManifest.xml) so
 * OriginOS 6 does not freeze network sockets or kill the process during active
 * OMT live streaming, and gives the user a persistent notification with a Stop
 * action.
 */
public class OMTStreamingService extends Service {
    private static final String TAG = "OMTStreamingService";

    private static final String CHANNEL_ID = "omt_streaming_channel";
    private static final int NOTIFICATION_ID = 6400;

    public static final String ACTION_START = "net.sourceforge.opencamera.action.OMT_START_FOREGROUND";
    public static final String ACTION_STOP = "net.sourceforge.opencamera.action.OMT_STOP_FOREGROUND";
    public static final String ACTION_USER_STOP = "net.sourceforge.opencamera.action.OMT_USER_STOP";

    private static final String EXTRA_STREAM_NAME = "stream_name";
    private static final String EXTRA_WIDTH = "width";
    private static final String EXTRA_HEIGHT = "height";
    private static final String EXTRA_FPS = "fps";

    public interface StopRequestListener {
        void onStopRequestedFromNotification();
    }

    private static volatile StopRequestListener stopRequestListener;

    public static void setStopRequestListener(@Nullable StopRequestListener listener) {
        stopRequestListener = listener;
    }

    /**
     * Start the foreground service when OMT streaming begins. Must be invoked while
     * the app is in the foreground and holds CAMERA permission.
     */
    public static void start(Context context, String streamName, int width, int height, int fps) {
        if (context == null) {
            return;
        }
        Context appContext = context.getApplicationContext();
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Skipping OMT foreground service start: CAMERA permission not granted");
            return;
        }

        Intent intent = new Intent(appContext, OMTStreamingService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_STREAM_NAME, streamName);
        intent.putExtra(EXTRA_WIDTH, width);
        intent.putExtra(EXTRA_HEIGHT, height);
        intent.putExtra(EXTRA_FPS, fps);

        try {
            ContextCompat.startForegroundService(appContext, intent);
        } catch (Exception e) {
            // Includes ForegroundServiceStartNotAllowedException on Android 12+ if
            // invoked during an unexpected background transition. Streaming continues
            // best-effort rather than crashing the camera.
            Log.e(TAG, "Unable to start OMT foreground service: " + e.getMessage(), e);
        }
    }

    /**
     * Stop the foreground service when OMT streaming ends or the activity is destroyed.
     */
    public static void stop(Context context) {
        if (context == null) {
            return;
        }
        Context appContext = context.getApplicationContext();
        try {
            appContext.stopService(new Intent(appContext, OMTStreamingService.class));
        } catch (Exception e) {
            Log.e(TAG, "Unable to stop OMT foreground service: " + e.getMessage(), e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopSelfForeground();
            return START_NOT_STICKY;
        }
        if (ACTION_USER_STOP.equals(action)) {
            StopRequestListener listener = stopRequestListener;
            if (listener != null) {
                listener.onStopRequestedFromNotification();
            }
            stopSelfForeground();
            return START_NOT_STICKY;
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Stopping OMT foreground service: CAMERA permission missing");
            stopSelf();
            return START_NOT_STICKY;
        }

        String streamName = intent != null ? intent.getStringExtra(EXTRA_STREAM_NAME) : null;
        if (streamName == null || streamName.isEmpty()) {
            streamName = Build.MODEL + " (Camera)";
        }
        int width = intent != null ? intent.getIntExtra(EXTRA_WIDTH, 1920) : 1920;
        int height = intent != null ? intent.getIntExtra(EXTRA_HEIGHT, 1080) : 1080;
        int fps = intent != null ? intent.getIntExtra(EXTRA_FPS, 30) : 30;

        Notification notification = buildNotification(streamName, width, height, fps);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (SecurityException | IllegalStateException e) {
            Log.e(TAG, "startForeground failed for OMT streaming service", e);
            stopSelf();
            return START_NOT_STICKY;
        }

        return START_NOT_STICKY;
    }

    private void stopSelfForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to stopForeground", e);
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to stopForeground in onDestroy", e);
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.omt_notification_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                );
                channel.setDescription(getString(R.string.omt_notification_channel_desc));
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String streamName, int width, int height, int fps) {
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPendingIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags);

        Intent stopIntent = new Intent(this, OMTStreamingService.class);
        stopIntent.setAction(ACTION_USER_STOP);
        PendingIntent stopPendingIntent = PendingIntent.getService(this, 1, stopIntent, pendingFlags);

        String contentText = getString(R.string.omt_notification_text, streamName, width, height, fps);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_videocam_white_48dp)
                .setContentTitle(getString(R.string.omt_notification_title))
                .setContentText(contentText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(contentPendingIntent)
                .addAction(R.drawable.baseline_close_white_48, getString(R.string.omt_notification_stop), stopPendingIntent)
                .build();
    }
}
