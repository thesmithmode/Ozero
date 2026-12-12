package ru.ozero.enginegfvpn;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public final class GfVpnProcessServiceDispatchTest {
    private ServiceController<GfVpnProcessService> controller;
    private GfVpnProcessService service;

    @After public void tearDown() throws Exception {
        FakeSdkApi.allowStart.countDown();
        if (controller != null) controller.destroy();
        if (service != null) {
            Object thread = field(service, "worker");
            if (thread instanceof android.os.HandlerThread) {
                ((android.os.HandlerThread) thread).quitSafely();
            }
            Object watchdog = field(service, "watchdog");
            if (watchdog instanceof java.util.concurrent.ScheduledExecutorService) {
                ((java.util.concurrent.ScheduledExecutorService) watchdog).shutdownNow();
            }
        }
        FakeSdkApi.reset();
    }

    @Test public void ownerLifecycleHandlesPendingUnknownAndCleanupMessages() throws Exception {
        FakeSdkApi.blockStart = true;
        FakeSdkApi.startEntered = new CountDownLatch(1);
        FakeSdkApi.allowStart = new CountDownLatch(1);
        Messenger remote = openService();
        Map<Integer, CompletableFuture<Bundle>> replies = new ConcurrentHashMap<>();
        Messenger owner = client(replies);
        Messenger intruder = client(replies);

        Bundle noOwner = request(remote, owner, GfVpnProcessService.ATTACH_TUN, 1, replies);
        assertFalse(noOwner.getBoolean("ok"));
        assertEquals("No runtime owner", noOwner.getString("error"));

        CompletableFuture<Bundle> starting = queuedResponse(remote, owner, GfVpnProcessService.START, 2, replies);
        assertTrue("fake SDK start did not reach the worker", FakeSdkApi.startEntered.await(5, TimeUnit.SECONDS));

        Bundle pending = request(remote, owner, GfVpnProcessService.NETWORK_CHANGED, 3, replies);
        assertFalse(pending.getBoolean("ok"));
        assertEquals("Runtime request in progress", pending.getString("error"));
        Bundle otherOwner = request(remote, intruder, GfVpnProcessService.NETWORK_CHANGED, 4, replies);
        assertFalse(otherOwner.getBoolean("ok"));
        assertEquals("Runtime already owned", otherOwner.getString("error"));

        FakeSdkApi.allowStart.countDown();
        Bundle started = response(2, starting);
        assertTrue(started.getBoolean("ok"));
        assertEquals(1080, started.getInt("port"));
        assertEquals("user", started.getString("username"));
        assertEquals("secret", started.getString("password"));

        Bundle unknown = request(remote, owner, 99, 5, replies);
        assertFalse(unknown.getBoolean("ok"));
        assertEquals("unknown: IllegalArgumentException", unknown.getString("error"));
        assertTrue(request(remote, owner, GfVpnProcessService.NETWORK_CHANGED, 6, replies).getBoolean("ok"));
        assertEquals(1, FakeSdkApi.networkChangedCalls);

        Bundle stopped = request(remote, owner, GfVpnProcessService.STOP, 7, replies);
        assertTrue(stopped.getBoolean("ok"));
        assertEquals(1, FakeSdkApi.stopCalls);
        int lateId = 8;
        CompletableFuture<Bundle> lateFuture = new CompletableFuture<>();
        replies.put(lateId, lateFuture);
        send(remote, owner, GfVpnProcessService.NETWORK_CHANGED, lateId);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertFalse("closed service must not accept late requests", lateFuture.isDone());
    }

    @Test public void sdkStartupErrorIsRepliedWithoutProviderDetailsAndStopsService() throws Exception {
        FakeSdkApi.failStart = true;
        Messenger remote = openService();
        Map<Integer, CompletableFuture<Bundle>> replies = new ConcurrentHashMap<>();
        Messenger owner = client(replies);

        Bundle failed = request(remote, owner, GfVpnProcessService.START, 10, replies);

        assertFalse(failed.getBoolean("ok"));
        assertEquals("start: VALIDATE_SESSION: IOException", failed.getString("error"));
        assertFalse(failed.getString("error").contains("private provider response"));
        assertEquals(1, FakeSdkApi.stopCalls);
        assertTrue(((java.util.concurrent.atomic.AtomicBoolean) field(service, "closing")).get());
    }

    @Test public void missingTunDescriptorGetsErrorReplyAndTerminatesProcess() throws Exception {
        Messenger remote = openService();
        Map<Integer, CompletableFuture<Bundle>> replies = new ConcurrentHashMap<>();
        Messenger owner = client(replies);
        assertTrue(request(remote, owner, GfVpnProcessService.START, 20, replies).getBoolean("ok"));

        Bundle malformed = request(remote, owner, GfVpnProcessService.ATTACH_TUN, 21, replies);

        assertFalse(malformed.getBoolean("ok"));
        assertEquals("attach-tun: IOException", malformed.getString("error"));
        assertTrue(((java.util.concurrent.atomic.AtomicBoolean) field(service, "closing")).get());
    }

    @Test public void startupWatchdogTerminatesAStalledSdkWithoutReplyingFromTheDeadProcess() throws Exception {
        FakeSdkApi.blockStart = true;
        FakeSdkApi.startEntered = new CountDownLatch(1);
        FakeSdkApi.allowStart = new CountDownLatch(1);
        Messenger remote = openService();
        ((java.util.concurrent.ScheduledExecutorService) field(service, "watchdog")).shutdownNow();
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        setField(service, "watchdog", executor);
        Map<Integer, CompletableFuture<Bundle>> replies = new ConcurrentHashMap<>();
        Messenger owner = client(replies);
        CompletableFuture<Bundle> started = queuedResponse(remote, owner, GfVpnProcessService.START, 30, replies);
        assertTrue("fake SDK start did not reach the worker", FakeSdkApi.startEntered.await(5, TimeUnit.SECONDS));

        RunnableScheduledFuture<?> nearestDeadline = executor.getQueue().stream()
            .filter(RunnableScheduledFuture.class::isInstance)
            .map(task -> (RunnableScheduledFuture<?>) task)
            .min(java.util.Comparator.comparingLong(task -> task.getDelay(TimeUnit.NANOSECONDS)))
            .orElseThrow(() -> new AssertionError("startup watchdog was not scheduled"));
        nearestDeadline.run();

        assertTrue(((java.util.concurrent.atomic.AtomicBoolean) field(service, "closing")).get());
        assertFalse("watchdog termination must not reply from the dead service", started.isDone());
        FakeSdkApi.allowStart.countDown();
    }

    @Test public void manualChallengeDefersOnlyTheSoftStartupDeadline() throws Exception {
        FakeSdkApi.blockStart = true;
        FakeSdkApi.startEntered = new CountDownLatch(1);
        FakeSdkApi.allowStart = new CountDownLatch(1);
        Messenger remote = openService();
        ((java.util.concurrent.ScheduledExecutorService) field(service, "watchdog")).shutdownNow();
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        setField(service, "watchdog", executor);
        Map<Integer, CompletableFuture<Bundle>> replies = new ConcurrentHashMap<>();
        CompletableFuture<Bundle> started = queuedResponse(remote, client(replies),
            GfVpnProcessService.START, 41, replies);
        assertTrue(FakeSdkApi.startEntered.await(5, TimeUnit.SECONDS));
        ((java.util.concurrent.atomic.AtomicBoolean) field(service, "manualVerificationSeen")).set(true);
        RunnableScheduledFuture<?> soft = (RunnableScheduledFuture<?>) executor.getQueue().peek();
        assertEquals(2, executor.getQueue().size());
        soft.run();
        assertFalse(((java.util.concurrent.atomic.AtomicBoolean) field(service, "closing")).get());
        assertFalse(started.isDone());
        FakeSdkApi.allowStart.countDown();
        assertTrue(response(41, started).getBoolean("ok"));
        assertTrue(executor.getQueue().stream().allMatch(task ->
            ((RunnableScheduledFuture<?>) task).isDone()));
    }

    private Messenger openService() throws Exception {
        controller = Robolectric.buildService(GfVpnProcessService.class).create();
        service = controller.get();
        GfVpnSdk sdk = new GfVpnSdk(service, ignored -> { });
        setField(sdk, "api", FakeSdkApi.class);
        setField(sdk, "configType", FakeSdkConfig.class);
        setField(service, "sdk", sdk);
        IBinder binder = service.onBind(new Intent());
        return new Messenger(binder);
    }

    private Messenger client(Map<Integer, CompletableFuture<Bundle>> replies) {
        return new Messenger(new Handler(Looper.getMainLooper(), message -> {
            CompletableFuture<Bundle> future = replies.get(message.getData().getInt("requestId"));
            if (future != null) future.complete(new Bundle(message.getData()));
            return true;
        }));
    }

    private Bundle request(Messenger remote, Messenger owner, int operation, int id,
                           Map<Integer, CompletableFuture<Bundle>> replies) throws Exception {
        return response(id, queuedResponse(remote, owner, operation, id, replies));
    }

    private CompletableFuture<Bundle> queuedResponse(Messenger remote, Messenger owner, int operation, int id,
                                                      Map<Integer, CompletableFuture<Bundle>> replies) throws Exception {
        CompletableFuture<Bundle> future = new CompletableFuture<>();
        replies.put(id, future);
        send(remote, owner, operation, id);
        return future;
    }

    private void send(Messenger remote, Messenger owner, int operation, int id) throws Exception {
        Message message = Message.obtain(null, operation);
        message.arg1 = id;
        message.replyTo = owner;
        remote.send(message);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private Bundle response(int id, CompletableFuture<Bundle> future) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone() && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
        assertTrue("no service response for request " + id, future.isDone());
        return future.get(1, TimeUnit.SECONDS);
    }

    private static Object field(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                // Continue through the executor wrapper hierarchy.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    public static final class FakeSdkConfig {
        public void setWorkDir(String ignored) { }
        public void setSimultaneousConnections(long ignored) { }
        public void setLocaleCountryCode(String ignored) { }
        public void setForceConfigCountry(String ignored) { }
        public void setClientIdentifier(String ignored) { }
        public void setServerSelection(String ignored) { }
        public void setTransport(String ignored) { }
        public void setNodeRotationEnabled(String ignored) { }
        public void setMaxConcurrentAttempts(long ignored) { }
        public void setUseRemoteConfig(String ignored) { }
        public void setUseCachedNodes(String ignored) { }
        public void setSplitTunnelEnabled(String ignored) { }
        public void setSocksAuthEnabled(String ignored) { }
    }

    public static final class FakeSdkResult {
        private final Object error;
        FakeSdkResult(Object error) { this.error = error; }
        public Object getError() { return error; }
        public long getPort() { return 1080; }
        public String getSocksUsername() { return "user"; }
        public String getSocksPassword() { return "secret"; }
    }

    public static final class FakeSdkApi {
        static volatile boolean blockStart;
        static volatile boolean failStart;
        static volatile CountDownLatch startEntered = new CountDownLatch(1);
        static volatile CountDownLatch allowStart = new CountDownLatch(1);
        static volatile int networkChangedCalls;
        static volatile int stopCalls;

        public static FakeSdkResult start(FakeSdkConfig ignored) throws InterruptedException {
            if (blockStart) {
                startEntered.countDown();
                if (!allowStart.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test gate timed out");
            }
            return new FakeSdkResult(failStart ? "private provider response" : null);
        }

        public static void networkChanged() { networkChangedCalls++; }
        public static void stop() { stopCalls++; }

        static void reset() {
            blockStart = false;
            failStart = false;
            startEntered = new CountDownLatch(1);
            allowStart = new CountDownLatch(1);
            networkChangedCalls = 0;
            stopCalls = 0;
        }
    }
}
