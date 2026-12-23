package com.makeroom.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/** Keeps a user-started, in-process video job active while the screen is off. */
public final class ProcessingService extends Service {
    private static final String CHANNEL = "video_processing";
    private static final int NOTIFICATION = 104;
    static final int READY = 105;
    private static final long LEASE_MS = 10 * 60 * 1000L;

    // Only accessed on the main thread. Keep the cancellation token, never the activity.
    private static AtomicBoolean owner;
    private static ProcessingService running;
    private static String title;
    private static int percent;
    private PowerManager.WakeLock lock;
    private long acquiredAt;
    private long notifiedAt;

    static void begin(MainActivity activity, String stage) {
        activity.runOnUiThread(() -> {
            if (activity.isDestroyed() || activity.isFinishing()) return;
            owner = activity.cancel;
            title = stage;
            percent = -1;
            if (running != null) {
                running.refresh();
                return;
            }
            try {
                activity.startForegroundService(new Intent(activity, ProcessingService.class));
            } catch (RuntimeException denied) {
                // A late start can be rejected when the user has already switched apps.
                owner = null;
                Log.w("MakeRoom", "Background processing unavailable", denied);
            }
        });
    }

    static void progress(MainActivity activity, String stage, int value) {
        activity.runOnUiThread(() -> {
            if (owner != activity.cancel) return;
            title = stage;
            percent = Math.max(0, Math.min(100, value));
            if (running != null) running.refresh();
        });
    }

    static void end(MainActivity activity) {
        activity.runOnUiThread(() -> {
            if (owner != activity.cancel) return;
            owner = null;
            if (running != null) running.finishJob();
        });
    }

    static void completed(MainActivity activity) {
        activity.runOnUiThread(() -> {
            if (activity.visible || activity.isDestroyed() || owner != activity.cancel
                || owner.get() || running == null) return;
            NotificationManager manager = activity.getSystemService(NotificationManager.class);
            if (!manager.areNotificationsEnabled()) return;
            try {
                manager.notify(READY, running.openAppNotification()
                    .setContentText("Finished. Tap to review your results.")
                    .setAutoCancel(true).setTimeoutAfter(3600000L).build());
            } catch (SecurityException ignored) {
                // Notification access can be withdrawn during processing.
            }
        });
    }

    private Notification.Builder openAppNotification() {
        Intent open = new Intent(this, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Make Room")
            .setContentIntent(tap);
    }

    private Notification notification() {
        return openAppNotification()
            .setContentText(title == null ? "Processing videos" : title)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setProgress(100, Math.max(0, percent), percent < 0)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Video processing", NotificationManager.IMPORTANCE_LOW));
            int type = Build.VERSION.SDK_INT >= 35
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            startForeground(NOTIFICATION, notification(), type);
        } catch (RuntimeException denied) {
            owner = null;
            Log.w("MakeRoom", "Could not enter foreground mode", denied);
            finishJob();
            return START_NOT_STICKY;
        }
        // A short operation may have ended before its start request reached us.
        if (owner == null) {
            finishJob();
            return START_NOT_STICKY;
        }
        running = this;
        notifiedAt = SystemClock.elapsedRealtime();
        renewLock(notifiedAt);
        return START_NOT_STICKY;
    }

    private void renewLock(long now) {
        if (lock != null && now - acquiredAt < LEASE_MS / 2) return;
        try {
            if (lock == null) {
                lock = getSystemService(PowerManager.class).newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "MakeRoom:VideoProcessing");
                lock.setReferenceCounted(false);
            }
            // Renew only while the encoder reports progress. Stalled work expires.
            lock.acquire(LEASE_MS);
            acquiredAt = now;
        } catch (RuntimeException denied) {
            Log.w("MakeRoom", "Could not hold a CPU wake lock", denied);
        }
    }

    private void refresh() {
        long now = SystemClock.elapsedRealtime();
        if (now - notifiedAt < 1000) return;
        notifiedAt = now;
        renewLock(now);
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION, notification());
        } catch (SecurityException ignored) {
            // On Android 13+ the service may only be visible through Task Manager.
        }
    }

    private void releaseLock() {
        if (lock != null && lock.isHeld()) lock.release();
        lock = null;
    }

    private void finishJob() {
        if (running == this) running = null;
        releaseLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onTimeout(int startId, int type) {
        if (running == this && owner != null) {
            owner.set(true);
            owner = null;
        }
        finishJob();
    }

    @Override public void onDestroy() {
        if (running == this) {
            running = null;
            owner = null;
        }
        releaseLock();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
