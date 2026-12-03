package ru.knigotor;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/** The foreground lifecycle owns the queue's permission to run network/SQLite workers. */
public final class IndexingService extends Service {
    private static final String CHANNEL = "booktor-indexing-v1";
    private static final String PAUSE = "ru.knigotor.action.PAUSE_INDEXING";
    private static final int NOTIFICATION = 7301;
    private static final int NOTIFICATION_PERMISSION = 7302;
    private static final long REFRESH_MILLIS = 2000;
    private static final long WAKE_LOCK_MILLIS = 60_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::refresh;
    private final Runnable queueChanged = this::scheduleRefresh;
    private AutomaticIndex index;
    private NotificationManager notifications;
    private PowerManager.WakeLock activeWorkLock;
    private int startId;
    private boolean running;
    private boolean refreshPosted;
    private String lastDetail = "";
    private String lastTitle = "";

    static boolean requestStart(Context context) {
        try {
            context.startForegroundService(new Intent(context, IndexingService.class));
            return true;
        } catch (IllegalStateException | SecurityException unavailable) {
            // Visibility can change between a worker's check and this binder call.
            // A later visible Activity can start the saved queue again.
            Log.w("BooktorIndex", "Foreground indexing start denied", unavailable);
            return false;
        }
    }

    static void requestNotifications(Activity activity) {
        if (Build.VERSION.SDK_INT < 33
                || activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED) return;
        SharedPreferences options = activity.getSharedPreferences("index-notifications-v1", MODE_PRIVATE);
        if (options.getBoolean("prompted", false)) return;
        options.edit().putBoolean("prompted", true).apply();
        activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                NOTIFICATION_PERMISSION);
    }

    @Override public void onCreate() {
        super.onCreate();
        index = AutomaticIndex.get(this);
        notifications = getSystemService(NotificationManager.class);
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null) {
            activeWorkLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Booktor:catalog-indexing");
            activeWorkLock.setReferenceCounted(false);
        }
        updateChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        this.startId = startId;
        if (intent != null && PAUSE.equals(intent.getAction())) {
            stopQueue();
            return START_NOT_STICKY;
        }
        if (!running) {
            try {
                String title = UiLanguage.text(R.string.index_service_title);
                String detail = UiLanguage.text(R.string.index_service_preparing);
                Notification initial = notification(title, detail);
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(NOTIFICATION, initial);
                }
                lastTitle = title;
                lastDetail = detail;
            } catch (IllegalStateException | SecurityException denied) {
                Log.w("BooktorIndex", "Foreground indexing unavailable", denied);
                index.serviceStartFailed();
                stopSelfResult(startId);
                return START_NOT_STICKY;
            }
            running = index.serviceStarted(this);
            if (!running) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelfResult(startId);
                return START_NOT_STICKY;
            }
            index.addListener(queueChanged);
        }
        updateWakeLock();
        scheduleRefresh();
        // System-initiated recreation can pick up saved work, without starting a job
        // from boot or from an app that the user has force-stopped.
        return START_STICKY;
    }

    private void scheduleRefresh() {
        if (!running || refreshPosted) return;
        refreshPosted = true;
        main.postDelayed(tick, REFRESH_MILLIS);
    }

    private void refresh() {
        refreshPosted = false;
        if (!running) return;
        if (index.serviceIdle(this)) {
            // With a newer start pending, keep the same service instance ready
            // to attach to the new session on its next onStartCommand.
            disconnect();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelfResult(startId);
            return;
        }
        updateWakeLock();
        String title = UiLanguage.text(R.string.index_service_title);
        String detail = index.foregroundStatus();
        if (!title.equals(lastTitle) || !detail.equals(lastDetail)) {
            if (!title.equals(lastTitle)) updateChannel();
            lastTitle = title;
            lastDetail = detail;
            try {
                notifications.notify(NOTIFICATION, notification(title, detail));
            } catch (SecurityException denied) {
                // Revoking notification permissions hides the notification drawer entry
                // but does not revoke the running foreground service.
                Log.w("BooktorIndex", "Progress notification unavailable", denied);
            }
        }
        scheduleRefresh();
    }

    private void updateWakeLock() {
        if (activeWorkLock == null) return;
        if (index.keepCpuAwake(this)) {
            // Acquire for a short bounded window; the service poll renews it only
            // while actual work or an import reservation is active.
            if (!activeWorkLock.isHeld()) activeWorkLock.acquire(WAKE_LOCK_MILLIS);
        } else {
            releaseWakeLock();
        }
    }

    private void releaseWakeLock() {
        if (activeWorkLock != null && activeWorkLock.isHeld()) activeWorkLock.release();
    }

    private void updateChannel() {
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                UiLanguage.text(R.string.index_service_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(UiLanguage.text(R.string.index_service_channel_description));
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
    }

    private Notification notification(String title, String detail) {
        PendingIntent open = PendingIntent.getActivity(this, NOTIFICATION,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, NOTIFICATION,
                new Intent(this, IndexingService.class).setAction(PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_book)
                .setContentTitle(title)
                .setContentText(detail)
                .setStyle(new Notification.BigTextStyle().bigText(detail))
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null,
                        UiLanguage.text(R.string.index_service_pause), pause).build())
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(0, 0, true)
                .build();
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) {
        // Android 15 gives only a short grace period. Ask the system to stop before
        // waiting for any queue lock that might be held by a durable checkpoint.
        disconnect();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        index.pauseService(this);
    }

    private void stopQueue() {
        index.pauseService(this);
        disconnect();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void disconnect() {
        releaseWakeLock();
        running = false;
        main.removeCallbacks(tick);
        refreshPosted = false;
        index.removeListener(queueChanged);
    }

    @Override public void onDestroy() {
        index.serviceStopped(this);
        disconnect();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
