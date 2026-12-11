package ru.ozero.enginegfvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Looper;
import android.os.Message;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public final class GfVpnRuntimeAdmissionTest {
    private final AtomicInteger binds = new AtomicInteger();
    private final AtomicInteger unbinds = new AtomicInteger();
    private final Context app = new ContextWrapper(RuntimeEnvironment.getApplication()) {
        @Override public Context getApplicationContext() { return this; }
        @Override public boolean bindService(Intent intent, ServiceConnection conn, int flags) {
            binds.incrementAndGet();
            return true;
        }
        @Override public void unbindService(ServiceConnection conn) { unbinds.incrementAndGet(); }
    };

    @Test public void rawCancellationBeforeMainDispatchNeverStartsBinding() throws Exception {
        GfVpnRuntime runtime = new GfVpnRuntime(app);
        // The public API returns a dependent future. Exercise the request queue's
        // own cancellation handler before the queued main-thread task can run.
        Method request = GfVpnRuntime.class.getDeclaredMethod("request", int.class, Bundle.class, long.class);
        request.setAccessible(true);
        CompletableFuture<?> raw = (CompletableFuture<?>) request.invoke(
            runtime, GfVpnProcessService.START, new Bundle(), 1000L);
        assertTrue(raw.cancel(false));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(raw.isCancelled());
        assertEquals(0, binds.get());
        assertEquals(0, unbinds.get());
        CompletableFuture<?> retry = runtime.start("RU", "client");
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(retry.isCompletedExceptionally());
        assertEquals(0, binds.get());
    }

    @Test public void foreignReplyAndDispatchWithoutBinderCannotCompletePendingStartup() throws Exception {
        GfVpnRuntime runtime = new GfVpnRuntime(app);
        CompletableFuture<?> pending = runtime.start("RU", "client");
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, binds.get());
        try {
            Method send = GfVpnRuntime.class.getDeclaredMethod("sendPending");
            send.setAccessible(true);
            send.invoke(runtime);
            Message reply = Message.obtain(null, GfVpnProcessService.RESULT);
            Message.class.getField("sendingUid").setInt(reply, app.getApplicationInfo().uid + 1);
            reply.getData().putInt("requestId", 1);
            reply.getData().putBoolean("ok", false);
            Method receive = GfVpnRuntime.class.getDeclaredMethod("receive", Message.class);
            receive.setAccessible(true);
            assertEquals(true, receive.invoke(runtime, reply));
            assertFalse(pending.isDone());
            assertEquals(0, unbinds.get());
        } finally {
            runtime.close();
            shadowOf(Looper.getMainLooper()).idle();
        }
        assertTrue(pending.isCompletedExceptionally());
        assertEquals(1, unbinds.get());
    }

    @Test public void invalidChallengeWithNoUrlLeavesCurrentOwnerUntouched() {
        Object owner = new Object();
        try {
            assertTrue(GfVpnCaptchaState.publish(owner, "http://localhost:1234/", () -> {}));
            GfVpnCaptchaState.Challenge current = GfVpnCaptchaState.INSTANCE.getChallenge().getValue();
            assertFalse(GfVpnCaptchaState.publish(owner, "", () -> {}));
            assertSame(current, GfVpnCaptchaState.INSTANCE.getChallenge().getValue());
        } finally {
            GfVpnCaptchaState.clear(owner);
        }
    }
}
