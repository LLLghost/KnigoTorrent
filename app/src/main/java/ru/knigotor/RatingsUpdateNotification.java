package ru.knigotor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import java.text.NumberFormat;

/** Optional presentation of a scheduler-owned task; denying notifications never stops sync. */
final class RatingsUpdateNotification {
    static final String CHANNEL = "booktor-ratings-progress";
    private static final long THROTTLE_MS = 1500;
    private static final long TIMEOUT_MS = 15 * 60_000;
    private final Context context;
    private final int id;
    private final NotificationManager manager;
    private boolean closed;
    private boolean shown;
    private int lastPhase;
    private long lastTime;

    RatingsUpdateNotification(Context context, int id) {
        this.context = context;
        this.id = id;
        manager = context.getSystemService(NotificationManager.class);
    }

    void checking() { show(R.string.ol_checking_update, null); }
    void waiting() { show(R.string.ol_update_in_progress, null); }
    void downloading(long bytes) {
        show(R.string.ol_downloading_pack, NumberFormat.getNumberInstance(UiLanguage.locale())
                .format(bytes / 1048576.0));
    }
    void importing(long count) { show(R.string.ol_import_progress, formatCount(count)); }
    void matching(long count) { show(R.string.ol_matching, formatCount(count)); }

    private static String formatCount(long count) {
        return NumberFormat.getIntegerInstance(UiLanguage.locale()).format(count);
    }

    private synchronized void show(int phase, String progress) {
        if (closed || manager == null) return;
        long now = SystemClock.elapsedRealtime();
        if (shown && phase == lastPhase && now - lastTime < THROTTLE_MS) return;
        try {
            if (!manager.areNotificationsEnabled()) return;
            if (!shown) {
                NotificationChannel channel = new NotificationChannel(CHANNEL,
                        UiLanguage.text(R.string.ol_notification_channel), NotificationManager.IMPORTANCE_LOW);
                channel.setDescription(UiLanguage.text(R.string.ol_notification_description));
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
            String detail = progress == null ? UiLanguage.text(phase) : UiLanguage.text(phase, progress);
            PendingIntent open = PendingIntent.getActivity(context, id, new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            manager.notify(id, new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_book)
                    .setContentTitle(UiLanguage.text(R.string.ol_notification_title))
                    .setContentText(detail)
                    .setContentIntent(open)
                    .setCategory(Notification.CATEGORY_PROGRESS)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setOnlyAlertOnce(true)
                    .setOngoing(true)
                    .setTimeoutAfter(TIMEOUT_MS)
                    .setProgress(0, 0, true)
                    .build());
            shown = true;
            lastPhase = phase;
            lastTime = now;
        } catch (SecurityException unavailable) {
            // POST_NOTIFICATIONS can be revoked between the permission check and notify().
            Log.d("BooktorRatings", "Progress notifications not allowed");
        }
    }

    synchronized void close() {
        closed = true;
        if (shown && manager != null) {
            manager.cancel(id);
            shown = false;
        }
    }
}
