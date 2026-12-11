package ru.ozero.enginegfvpn;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNotificationManager;
import org.robolectric.shadows.ShadowPackageManager;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class GfVpnCaptchaNotifierTest {
    private Application app;
    private GfVpnCaptchaNotifier notifier;
    private ShadowNotificationManager notifications;
    private boolean granted;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        notifications = shadowOf(app.getSystemService(NotificationManager.class));
        notifications.setNotificationsEnabled(true);
        notifier = new GfVpnCaptchaNotifier(new ContextWrapper(app) {
            @Override public int checkSelfPermission(String permission) {
                return granted ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
            }
        });
    }

    @Test public void verificationNotificationIsPrivateHasNoUrlAndCanBeCancelled() {
        installLauncher();
        granted = true;
        notifier.show();
        Notification notification = notifications.getNotification(0x4746);
        assertNotNull(notification);
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility);
        assertEquals(Notification.CATEGORY_STATUS, notification.category);
        assertEquals("gfvpn_manual_verification", notification.getChannelId());
        assertTrue((notification.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        Intent launch = shadowOf(notification.contentIntent).getSavedIntent();
        assertNull(launch.getData());
        assertFalse(launch.hasExtra("url"));
        notifier.cancel();
        assertNull(notifications.getNotification(0x4746));
    }

    @Test public void permissionAndSystemNotificationSwitchBothGateDelivery() {
        installLauncher();
        notifier.show();
        assertNull(notifications.getNotification(0x4746));
        granted = true;
        notifications.setNotificationsEnabled(false);
        notifier.show();
        assertNull(notifications.getNotification(0x4746));
    }

    @Test public void missingLauncherOrNotificationServiceLeavesNoNotification() {
        granted = true;
        notifier.show();
        for (boolean restricted : new boolean[]{true, false}) {
            GfVpnCaptchaNotifier unavailable = new GfVpnCaptchaNotifier(new ContextWrapper(app) {
                @Override public Object getSystemService(String name) {
                    if (restricted) throw new SecurityException();
                    return null;
                }
            });
            unavailable.show();
            unavailable.cancel();
        }
        assertNull(notifications.getNotification(0x4746));
    }

    @Test @Config(sdk = 24)
    public void preChannelDevicesUseHighPriorityWithoutRequestingNotificationPermission() {
        installLauncher();
        notifier.show();
        Notification notification = notifications.getNotification(0x4746);
        assertNotNull(notification);
        assertEquals(Notification.PRIORITY_HIGH, notification.priority);
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility);
        notifier.cancel();
        assertNull(notifications.getNotification(0x4746));
    }

    private void installLauncher() {
        ShadowPackageManager packages = shadowOf(app.getPackageManager());
        ComponentName component = new ComponentName(app.getPackageName(), app.getPackageName() + ".Launcher");
        packages.addActivityIfNotPresent(component);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        packages.addIntentFilterForActivity(component, filter);
    }
}
