package ru.knigotor;

import android.app.Application;
import android.content.Intent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class IndexingServiceTest {
    @Test public void userIntakeStartsForegroundFromVisibleAppAndSurvivesLeavingIt() {
        Application application = RuntimeEnvironment.getApplication();
        AutomaticIndex index = AutomaticIndex.get(application);
        index.beginIntake();
        try {
            // Queuing while hidden must never try to start a foreground service.
            assertNull(shadowOf(application).getNextStartedService());
            index.activityStarted(application);
            Intent request = shadowOf(application).getNextStartedService();
            assertNotNull(request);
            assertEquals(IndexingService.class.getName(), request.getComponent().getClassName());

            ServiceController<IndexingService> controller =
                    Robolectric.buildService(IndexingService.class, request).create();
            IndexingService service = controller.get();
            try {
                assertEquals(IndexingService.START_STICKY, service.onStartCommand(request, 0, 1));
                assertNotNull(shadowOf(service).getLastForegroundNotification());
                index.activityStopped(application);
                assertNotNull(shadowOf(service).getLastForegroundNotification());
            } finally {
                controller.destroy();
            }
        } finally {
            index.activityStopped(application);
            index.endIntake();
        }
    }
}
