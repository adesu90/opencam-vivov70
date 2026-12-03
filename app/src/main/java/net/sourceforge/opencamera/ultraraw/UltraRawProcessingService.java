package net.sourceforge.opencamera.ultraraw;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import net.sourceforge.opencamera.R;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight short-lived Foreground Service (foregroundServiceType="shortService")
 * that keeps Ultra Detail RAW processing in the high-priority CPU scheduling tier
 * and holds a brief PARTIAL_WAKE_LOCK so processing stays at full speed even when
 * the user minimizes the app or turns off the screen on Android 14-16 / OriginOS 6.
 */
public class UltraRawProcessingService extends Service {
    private static final String TAG = "UltraRawProcService";

    private static final String CHANNEL_ID = "ultra_raw_processing_channel";
    private static final int NOTIFICATION_ID = 6401;
    private static final long WAKE_LOCK_TIMEOUT_MS = 45_000L;

    private static final String ACTION_START = "net.sourceforge.opencamera.action.ULTRA_RAW_START";
    private static final String ACTION_STOP = "net.sourceforge.opencamera.action.ULTRA_RAW_STOP";

    private static final AtomicInteger activeJobs = new AtomicInteger(0);

    private PowerManager.WakeLock wakeLock;

    /**
     * Acquires a processing slot and promotes the process to a short foreground service.
     * Call right when enqueuing an Ultra Detail job (while the camera is still in foreground).
     */
    public static void acquire(Context context) {
        if (context == null) return;
        int count = activeJobs.incrementAndGet();
        if (count == 1) {
            Context appCtx = context.getApplicationContext();
            Intent intent = new Intent(appCtx, UltraRawProcessingService.class);
            intent.setAction(ACTION_START);
            try {
                ContextCompat.startForegroundService(appCtx, intent);
            } catch (Exception e) {
                Log.w(TAG, "Could not start foreground processing service: " + e.getMessage());
            }
        }
    }

    /**
     * Releases a processing slot and stops the foreground service once no jobs remain.
     */
    public static void release(Context context) {
        if (context == null) return;
        int remaining = activeJobs.decrementAndGet();
        if (remaining <= 0) {
            activeJobs.set(0);
            Context appCtx = context.getApplicationContext();
            try {
                appCtx.stopService(new Intent(appCtx, UltraRawProcessingService.class));
            } catch (Exception e) {
                Log.w(TAG, "Could not stop foreground processing service: " + e.getMessage());
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCamera:UltraRawProcessing");
            wakeLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null) ? intent.getAction() : null;
        if (ACTION_STOP.equals(action) || activeJobs.get() <= 0) {
            stopSelfCleanly();
            return START_NOT_STICKY;
        }

        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed: " + e.getMessage());
            stopSelfCleanly();
            return START_NOT_STICKY;
        }

        acquireWakeLock();
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "Short foreground service timeout reached; stopping cleanly");
        stopSelfCleanly();
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to acquire wake lock: " + e.getMessage());
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to release wake lock: " + e.getMessage());
        }
    }

    private void stopSelfCleanly() {
        releaseWakeLock();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "Photo Processing",
                        NotificationManager.IMPORTANCE_LOW);
                channel.setSound(null, null);
                channel.enableVibration(false);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_photo_camera_white_48dp)
                .setContentTitle("Processing photo")
                .setContentText("Finishing Ultra Detail in background")
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .build();
    }
}
