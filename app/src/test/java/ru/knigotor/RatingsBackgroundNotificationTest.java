package ru.knigotor;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.net.NetworkCapabilities;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public final class RatingsBackgroundNotificationTest {
    @Test public void manualJobSurvivesTurningOffAutomaticWifiChecksAndCoalescesTaps() {
        Context context = RuntimeEnvironment.getApplication();
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        RatingsPackJobService.schedule(context);
        assertNotNull(jobs.getPendingJob(RatingsPackJobService.PERIODIC));
        assertTrue(RatingsPackJobService.requestNow(context));
        assertTrue(RatingsPackJobService.requestNow(context));
        RatingsPackJobService.setEnabled(context, false);
        assertNull(jobs.getPendingJob(RatingsPackJobService.PERIODIC));
        assertNull(jobs.getPendingJob(RatingsPackJobService.FIRST));
        JobInfo manual = jobs.getPendingJob(RatingsPackJobService.MANUAL);
        assertNotNull(manual);
        assertTrue(manual.isPersisted());
        assertFalse(manual.getRequiredNetwork().hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
        assertFalse(manual.getRequiredNetwork().hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
        assertEquals(1, jobs.getAllPendingJobs().size());
        assertEquals(R.string.ol_manual_queued, RatingsPackJobService.manualStatus(context));
    }

    @Test public void progressUpdatesOncePerPhaseAndIsRemovedWhenTheJobStops() {
        Context context = RuntimeEnvironment.getApplication();
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        int id = RatingsPackJobService.MANUAL;
        RatingsUpdateNotification notice = new RatingsUpdateNotification(context, id);
        assertNull(shadowOf(manager).getNotification(id));
        notice.downloading(1048576L);
        Notification first = shadowOf(manager).getNotification(id);
        assertNotNull(first);
        assertTrue((first.flags & Notification.FLAG_ONGOING_EVENT) != 0);
        assertEquals(NotificationManager.IMPORTANCE_LOW,
                manager.getNotificationChannel(RatingsUpdateNotification.CHANNEL).getImportance());
        notice.downloading(2097152L);
        assertEquals(first.extras.getCharSequence(Notification.EXTRA_TEXT),
                shadowOf(manager).getNotification(id).extras.getCharSequence(Notification.EXTRA_TEXT));
        notice.matching(321);
        assertEquals(UiLanguage.text(R.string.ol_matching, "321"),
                shadowOf(manager).getNotification(id).extras.getCharSequence(Notification.EXTRA_TEXT));
        notice.close();
        assertNull(shadowOf(manager).getNotification(id));
        notice.importing(900);
        assertNull(shadowOf(manager).getNotification(id));
    }
}
