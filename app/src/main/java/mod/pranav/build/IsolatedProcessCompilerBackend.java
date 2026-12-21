package mod.pranav.build;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class IsolatedProcessCompilerBackend implements CompilerBackend {
    private static final long SERVICE_CONNECT_TIMEOUT_SECONDS = 20;

    private final Context context;
    private volatile Messenger serviceMessenger;
    private volatile Messenger replyMessenger;
    private volatile String activeRequestId;
    private volatile CountDownLatch resultSignal;
    private volatile CompilationResult result;
    private volatile ProgressListener progressListener;
    private volatile boolean cancellationRequested;

    public IsolatedProcessCompilerBackend(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public synchronized CompilationResult compile(CompilationRequest request,
            ProgressListener listener) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return CompilationResult.failure(BuildDiagnostics.invalidRequest(
                    "Isolated R8 must be called from a background thread"), null);
        }

        CountDownLatch connected = new CountDownLatch(1);
        resultSignal = new CountDownLatch(1);
        result = null;
        if (request == null) {
            clearState();
            return CompilationResult.failure(BuildDiagnostics.invalidRequest(
                    "Compilation request is missing"), null);
        }
        activeRequestId = request.getRequestId();
        progressListener = listener;
        cancellationRequested = false;
        replyMessenger = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message message) {
                Bundle data = message.getData();
                if (!request.getRequestId().equals(
                        data.getString(CompilerProtocol.KEY_REQUEST_ID))) return;
                if (message.what == CompilerProtocol.MESSAGE_PROGRESS) {
                    ProgressListener currentListener = progressListener;
                    if (currentListener != null) {
                        try {
                            currentListener.onProgress(data.getString(CompilerProtocol.KEY_MESSAGE, ""));
                        } catch (Throwable ignored) {
                        }
                    }
                } else if (message.what == CompilerProtocol.MESSAGE_RESULT) {
                    result = CompilationResult.fromBundle(
                            data.getBundle(CompilerProtocol.KEY_RESULT));
                    resultSignal.countDown();
                }
            }
        });

        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                serviceMessenger = new Messenger(binder);
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                onWorkerDisconnected();
            }

            @Override
            public void onBindingDied(ComponentName name) {
                onWorkerDisconnected();
            }

            @Override
            public void onNullBinding(ComponentName name) {
                result = CompilationResult.failure(BuildDiagnostics.serviceUnavailable(
                        "Android returned an empty compiler service binding"), null);
                connected.countDown();
                resultSignal.countDown();
            }
        };

        Intent intent = new Intent(context, CompilerWorker.class);
        boolean bound;
        try {
            bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException error) {
            clearState();
            return CompilationResult.failure(BuildDiagnostics.serviceUnavailable(
                    String.valueOf(error.getMessage())), error);
        }
        if (!bound) {
            clearState();
            return CompilationResult.failure(BuildDiagnostics.serviceUnavailable(
                    "Android refused to bind the compiler worker"), null);
        }

        try {
            if (!connected.await(SERVICE_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return CompilationResult.failure(BuildDiagnostics.serviceUnavailable(
                        "Compiler worker did not connect before timeout"), null);
            }
            if (result != null) return result;
            if (cancellationRequested) {
                return CompilationResult.failure(BuildDiagnostics.fromThrowable(
                        new InterruptedException("Compilation cancelled"), true), null);
            }

            Message start = Message.obtain(null, CompilerProtocol.MESSAGE_START);
            start.replyTo = replyMessenger;
            Bundle data = new Bundle();
            data.putString(CompilerProtocol.KEY_REQUEST_ID, request.getRequestId());
            data.putBundle(CompilerProtocol.KEY_REQUEST, request.toBundle());
            start.setData(data);
            serviceMessenger.send(start);
            if (cancellationRequested) cancel();

            while (!resultSignal.await(500, TimeUnit.MILLISECONDS)) {
                if (Thread.currentThread().isInterrupted()) {
                    cancel();
                    return CompilationResult.failure(BuildDiagnostics.fromThrowable(
                            new InterruptedException("Compilation cancelled"), true), null);
                }
            }
            return result == null
                    ? CompilationResult.failure(BuildDiagnostics.serviceDied(
                            "Compiler worker exited without a result"), null)
                    : result;
        } catch (InterruptedException error) {
            cancel();
            Thread.currentThread().interrupt();
            return CompilationResult.failure(BuildDiagnostics.fromThrowable(error, true), error);
        } catch (RemoteException error) {
            return CompilationResult.failure(BuildDiagnostics.serviceDied(
                    "Compiler worker IPC failed: " + error.getMessage()), error);
        } catch (RuntimeException error) {
            return CompilationResult.failure(BuildDiagnostics.serviceDied(
                    "Compiler worker interaction failed: " + error.getMessage()), error);
        } finally {
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException ignored) {
            }
            clearState();
        }
    }

    @Override
    public void cancel() {
        cancellationRequested = true;
        Messenger service = serviceMessenger;
        String requestId = activeRequestId;
        if (service == null || requestId == null) return;
        Message cancel = Message.obtain(null, CompilerProtocol.MESSAGE_CANCEL);
        Bundle data = new Bundle();
        data.putString(CompilerProtocol.KEY_REQUEST_ID, requestId);
        cancel.setData(data);
        try {
            service.send(cancel);
        } catch (RemoteException ignored) {
        }
    }

    private void onWorkerDisconnected() {
        serviceMessenger = null;
        CountDownLatch signal = resultSignal;
        if (signal == null || signal.getCount() == 0) return;
        result = CompilationResult.failure(BuildDiagnostics.serviceDied(
                "Compiler worker process stopped before returning a result"), null);
        signal.countDown();
    }

    private void clearState() {
        serviceMessenger = null;
        replyMessenger = null;
        activeRequestId = null;
        resultSignal = null;
        progressListener = null;
        cancellationRequested = false;
    }
}