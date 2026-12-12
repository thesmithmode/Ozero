package ru.ozero.enginegfvpn;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class GfVpnProcessControlTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private ServiceController<GfVpnProcessService> controller;
    private GfVpnProcessService service;
    private Messenger client;
    private HandlerThread worker;
    private final List<Bundle> replies = new ArrayList<>();
    private final List<String> challenges = new ArrayList<>();

    @Before public void setUp() throws Exception {
        controller = Robolectric.buildService(GfVpnProcessService.class).create();
        service = controller.get();
        worker = (HandlerThread) get("worker");
        client = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            if (message.what == GfVpnProcessService.CAPTCHA_EVENT) {
                challenges.add(message.getData().getString("url"));
            } else {
                replies.add(new Bundle(message.getData()));
            }
            return true;
        }));
    }

    @After public void tearDown() throws Exception {
        if (controller != null) controller.destroy();
        if (worker != null) worker.quitSafely();
        if (service != null) ((ScheduledExecutorService) get("watchdog")).shutdownNow();
    }

    @Test public void verificationEventsFollowOwnerAndStopAtAbort() throws Exception {
        event(null);
        assertTrue(challenges.isEmpty());
        own();
        event("");
        assertFalse(flag("manualVerificationSeen"));
        event("http://localhost:1234/");
        assertTrue(flag("manualVerificationSeen"));
        event(null);
        assertEquals(3, challenges.size());
        assertEquals("", challenges.get(0));
        assertEquals("http://localhost:1234/", challenges.get(1));
        assertNull(challenges.get(2));
        dispatch(message(GfVpnProcessService.ABORT, client));
        assertTrue(flag("closing"));
        event("http://localhost:1235/");
        assertEquals(3, challenges.size());
        assertFalse(service.onUnbind(new Intent()));
        assertTrue(replies.isEmpty());
    }

    @Test public void foreignUidAndMissingReplyTargetCannotAcquireOwnership() throws Exception {
        Message foreign = message(GfVpnProcessService.START, client);
        setUid(foreign, service.getApplicationInfo().uid + 1);
        dispatch(foreign);
        dispatch(message(GfVpnProcessService.START, null));
        assertNull(get("owner"));
        assertFalse(flag("closing"));
        assertTrue(replies.isEmpty());
    }

    @Test public void rejectedAttachmentsAreClosedBeforeOwnershipDuringPendingAndAfterShutdown() throws Exception {
        rejectAttachment(null);
        rejectAttachment(client);
        assertEquals("No runtime owner", replies.get(0).getString("error"));
        own();
        set("pending", true);
        rejectAttachment(client);
        assertEquals("Runtime request in progress", replies.get(1).getString("error"));
        assertFalse(service.onUnbind(new Intent()));
        rejectAttachment(client);
        assertEquals(2, replies.size());
    }

    @Test public void unavailableWorkerRejectsDescriptorAndTerminatesSession() throws Exception {
        own();
        worker.quit();
        worker.join(3000);
        assertFalse(worker.isAlive());
        rejectAttachment(client);
        assertEquals("Runtime worker unavailable", replies.get(0).getString("error"));
        assertEquals(false, get("pending"));
        assertTrue(flag("closing"));
    }

    @Test public void unattachedProbeAndNetworkRefreshReturnIndependentResults() throws Exception {
        own();
        execute(GfVpnProcessService.PROBE_TUN, 11, new Bundle());
        execute(GfVpnProcessService.PROBE, 12, new Bundle());
        execute(GfVpnProcessService.NETWORK_CHANGED, 13, new Bundle());
        assertEquals("probe-tun: IOException", replies.get(0).getString("error"));
        assertEquals("probe: IllegalStateException", replies.get(1).getString("error"));
        assertEquals(13, replies.get(2).getInt("requestId"));
        assertTrue(replies.get(2).getBoolean("ok"));
        assertFalse(flag("closing"));
    }

    @Test public void failedAttachmentWithoutSessionClosesTransferredDescriptor() throws Exception {
        own();
        try (ParcelFileDescriptor descriptor = descriptor()) {
            FileDescriptor fd = descriptor.getFileDescriptor();
            assertTrue(fd.valid());
            Bundle input = new Bundle();
            input.putParcelable("tun", descriptor);
            execute(GfVpnProcessService.ATTACH_TUN, 14, input);
            assertFalse(fd.valid());
            assertEquals("attach-tun: IOException", replies.get(0).getString("error"));
            assertTrue(flag("closing"));
        }
    }

    @Test public void verificationDismissalCanRunDuringStartupButCannotOverlapOrReviveDeadSdk() throws Exception {
        own();
        set("pending", true);
        GfVpnSdk sdk = (GfVpnSdk) get("sdk");
        Field api = GfVpnSdk.class.getDeclaredField("api");
        api.setAccessible(true);
        api.set(sdk, Dismissal.class);
        Dismissal.entered = new java.util.concurrent.CountDownLatch(1);
        Dismissal.release = new java.util.concurrent.CountDownLatch(1);
        Dismissal.calls.set(0);
        Dismissal.fail = false;
        try {
            dispatch(message(GfVpnProcessService.CAPTCHA_DISMISS, client));
            assertTrue(Dismissal.entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            dispatch(message(GfVpnProcessService.CAPTCHA_DISMISS, client));
            assertEquals(1, Dismissal.calls.get());
            assertTrue(flag("dismissingCaptcha"));
        } finally {
            Dismissal.release.countDown();
        }
        awaitDismissal();
        assertFalse(flag("closing"));
        assertTrue(replies.isEmpty());

        Dismissal.fail = true;
        dispatch(message(GfVpnProcessService.CAPTCHA_DISMISS, client));
        awaitDismissal();
        assertEquals(2, Dismissal.calls.get());
        assertTrue(flag("closing"));
        assertTrue(replies.isEmpty());
    }

    private void awaitDismissal() throws Exception {
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (flag("dismissingCaptcha") && System.nanoTime() < end) Thread.sleep(2);
        assertFalse(flag("dismissingCaptcha"));
    }

    public static final class Dismissal {
        static java.util.concurrent.CountDownLatch entered, release;
        static final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        static volatile boolean fail;

        public static void vktDismissPendingCaptcha() throws Exception {
            calls.incrementAndGet();
            entered.countDown();
            if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS) || fail) {
                throw new java.io.IOException("dismissal failed");
            }
        }
    }

    @Test public void ownerDyingBeforeDeathRegistrationCannotAcquireTheRuntime() throws Exception {
        android.os.IBinder dead = (android.os.IBinder) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{android.os.IBinder.class}, (proxy, method, args) -> {
                if (method.getName().equals("linkToDeath")) throw new android.os.DeadObjectException();
                if (method.getName().equals("queryLocalInterface")) return null;
                throw new AssertionError(method.getName());
            });
        dispatch(message(GfVpnProcessService.START, new Messenger(dead)));
        assertTrue(flag("closing"));
        assertNull(get("owner"));
        assertNull(get("ownerTarget"));
        assertTrue(replies.isEmpty());
    }

    private void own() throws Exception {
        client.getBinder().linkToDeath((android.os.IBinder.DeathRecipient) get("ownerDeath"), 0);
        set("owner", client.getBinder());
        set("ownerTarget", client);
    }

    private ParcelFileDescriptor descriptor() throws Exception {
        return ParcelFileDescriptor.open(folder.newFile(), ParcelFileDescriptor.MODE_READ_WRITE);
    }

    private void rejectAttachment(Messenger target) throws Exception {
        try (ParcelFileDescriptor descriptor = descriptor()) {
            FileDescriptor fd = descriptor.getFileDescriptor();
            assertTrue(fd.valid());
            Message request = message(GfVpnProcessService.ATTACH_TUN, target);
            request.getData().putParcelable("tun", descriptor);
            dispatch(request);
            assertFalse(fd.valid());
        }
    }

    private void event(String url) throws Exception {
        invoke("captchaEvent", new Class<?>[]{String.class}, url);
    }

    private Message message(int operation, Messenger target) throws Exception {
        Message message = Message.obtain(null, operation);
        message.replyTo = target;
        setUid(message, service.getApplicationInfo().uid);
        return message;
    }

    private void setUid(Message message, int uid) throws Exception {
        Message.class.getField("sendingUid").setInt(message, uid);
    }

    private void dispatch(Message message) throws Exception {
        invoke("dispatch", new Class<?>[]{Message.class}, message);
    }

    private void execute(int operation, int id, Bundle data) throws Exception {
        invoke("execute", new Class<?>[]{int.class, int.class, Bundle.class, Messenger.class},
            operation, id, data, client);
    }

    private void invoke(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = GfVpnProcessService.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        method.invoke(service, args);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private boolean flag(String name) throws Exception {
        return ((AtomicBoolean) get(name)).get();
    }

    private Object get(String name) throws Exception {
        return field(name).get(service);
    }

    private void set(String name, Object value) throws Exception {
        field(name).set(service, value);
    }

    private Field field(String name) throws Exception {
        Field field = GfVpnProcessService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
