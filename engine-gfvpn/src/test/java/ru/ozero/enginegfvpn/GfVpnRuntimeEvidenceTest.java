package ru.ozero.enginegfvpn;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class GfVpnRuntimeEvidenceTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private ServiceConnection connection;
    private GfVpnRuntime runtime;
    private Messenger remote;
    private Messenger replies;
    private Context context;
    private int sequence;
    private int unbinds;
    private int aborts;

    @Before public void setUp() {
        context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public boolean bindService(Intent intent, ServiceConnection conn, int flags) {
                connection = conn;
                return true;
            }
            @Override public void unbindService(ServiceConnection conn) { unbinds++; }
        };
        remote = new Messenger(new Handler(Looper.getMainLooper(), request -> {
            if (request.what == GfVpnProcessService.ABORT) aborts++;
            else {
                replies = request.replyTo;
                sequence = request.arg1;
            }
            return true;
        }));
    }

    @After public void close() {
        if (runtime != null) runtime.close();
        idle();
    }

    @Test public void invalidSessionEvidenceAbortsEvenWhenWorkerClaimsSuccess() throws Exception {
        Bundle[] malformed = {
            session(0, "u", "p"), session(65536, "u", "p"),
            session(1, "", "p"), session(1, "u", "")
        };
        for (Bundle data : malformed) {
            CompletableFuture<GfVpnRuntime.Session> pending = start();
            result(data, true);
            assertEquals("Invalid SDK session", failure(pending));
        }
        assertEquals(malformed.length, aborts);
        assertEquals(malformed.length, unbinds);
    }

    @Test public void probeRequiresThreeNonnegativeMeasurementsAndAcceptsZero() throws Exception {
        ready();
        for (String key : new String[]{"latencyMs", "bytesIn", "bytesOut"}) {
            CompletableFuture<GfVpnRuntime.Probe> pending = runtime.probeWithStats();
            idle();
            Bundle data = measurements();
            data.remove(key);
            result(data, true);
            assertEquals("Missing or invalid TUN probe evidence", failure(pending));
        }
        CompletableFuture<GfVpnRuntime.Probe> pending = runtime.probeWithStats();
        idle();
        result(measurements(), true);
        GfVpnRuntime.Probe probe = pending.get(1, TimeUnit.SECONDS);
        assertEquals(0, probe.latencyMs);
        assertEquals(0, probe.bytesIn);
        assertEquals(0, probe.bytesOut);
        assertEquals(0, aborts);
    }

    @Test public void unsolicitedAndDuplicateResponsesCannotAcknowledgeARefresh() throws Exception {
        ready();
        result(new Bundle(), false);
        CompletableFuture<Void> refresh = runtime.networkChanged();
        idle();
        replies.send(Message.obtain(null, 999));
        idle();
        assertFalse(refresh.isDone());
        result(new Bundle(), false);
        assertEquals("gfVPN: operation failed", failure(refresh));
        assertEquals(0, unbinds);
        CompletableFuture<Void> retry = runtime.networkChanged();
        idle();
        result(new Bundle(), true);
        retry.get(1, TimeUnit.SECONDS);
        assertEquals(0, aborts);
    }

    @Test public void attachmentFailureAbortsSessionButSuccessKeepsItOpen() throws Exception {
        ready();
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(folder.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            CompletableFuture<Void> attach = runtime.attachTun(descriptor);
            idle();
            result(new Bundle(), true);
            attach.get(1, TimeUnit.SECONDS);
            assertEquals(0, unbinds);
        }
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(folder.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)) {
            CompletableFuture<Void> rejected = runtime.attachTun(descriptor);
            idle();
            result(new Bundle(), false);
            assertEquals("gfVPN: operation failed", failure(rejected));
            assertEquals(1, aborts);
            assertEquals(1, unbinds);
        }
    }

    @Test public void descriptorDuplicationFailureKeepsSessionUsable() throws Exception {
        ready();
        int previousSequence = sequence;
        IOException expected = new IOException("descriptor duplication failed");
        try (ParcelFileDescriptor original = ParcelFileDescriptor.open(folder.newFile(), ParcelFileDescriptor.MODE_READ_WRITE);
             ParcelFileDescriptor descriptor = new ParcelFileDescriptor(original) {
                 @Override public ParcelFileDescriptor dup() throws IOException { throw expected; }
             }) {
            CompletableFuture<Void> attach = runtime.attachTun(descriptor);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> attach.get(1, TimeUnit.SECONDS));
            assertSame(expected, failure.getCause());
        }
        idle();
        assertEquals(previousSequence, sequence);
        assertEquals(0, aborts);
        assertEquals(0, unbinds);

        CompletableFuture<Void> refresh = runtime.networkChanged();
        idle();
        result(new Bundle(), true);
        refresh.get(1, TimeUnit.SECONDS);
    }

    private CompletableFuture<GfVpnRuntime.Session> start() {
        runtime = new GfVpnRuntime(context);
        CompletableFuture<GfVpnRuntime.Session> pending = runtime.start("RU", "client");
        idle();
        connection.onServiceConnected(new ComponentName(context, GfVpnProcessService.class), remote.getBinder());
        idle();
        return pending;
    }

    private void ready() throws Exception {
        CompletableFuture<GfVpnRuntime.Session> pending = start();
        result(session(65535, "user", "pass"), true);
        assertEquals(65535, pending.get(1, TimeUnit.SECONDS).port);
    }

    private void result(Bundle data, boolean ok) throws Exception {
        data.putBoolean("ok", ok);
        data.putInt("requestId", sequence);
        Message message = Message.obtain(null, GfVpnProcessService.RESULT);
        message.setData(data);
        replies.send(message);
        idle();
    }

    private Bundle session(int port, String username, String password) {
        Bundle data = new Bundle();
        data.putInt("port", port);
        data.putString("username", username);
        data.putString("password", password);
        return data;
    }

    private Bundle measurements() {
        Bundle data = new Bundle();
        data.putLong("latencyMs", 0);
        data.putLong("bytesIn", 0);
        data.putLong("bytesOut", 0);
        return data;
    }

    private String failure(CompletableFuture<?> request) {
        return assertThrows(ExecutionException.class, () -> request.get(1, TimeUnit.SECONDS)).getCause().getMessage();
    }

    private void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
