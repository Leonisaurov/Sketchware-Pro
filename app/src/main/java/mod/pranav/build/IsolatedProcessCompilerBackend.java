package mod.pranav.build;

import android.app.ActivityManager;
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

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class IsolatedProcessCompilerBackend implements CompilerBackend {
    private static final long SERVICE_CONNECT_TIMEOUT_SECONDS = 20;
    private static final long COMPILATION_TIMEOUT_SECONDS = 30 * 60;
    private static final long POLL_INTERVAL_MILLIS = 100;
    private static final Semaphore WORKER_PROCESS_LOCK = new Semaphore(1, true);

    private final Context context;
    private volatile CompileSession activeSession;

    static final class CompileSession {
        final String requestId;
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch workerSignal = new CountDownLatch(1);
        final CountDownLatch resultSignal = new CountDownLatch(1);
        final AtomicReference<CompilationResult> result = new AtomicReference<>();
        final ProgressListener progressListener;
        volatile Messenger serviceMessenger;
        volatile ServiceConnection connection;
        volatile int workerPid = -1;
        volatile boolean ownsWorkerProcess;
        volatile boolean workerBusy;
        volatile boolean bound;
        volatile boolean requestSent;
        volatile boolean cancellationRequested;

        CompileSession(String requestId, ProgressListener progressListener) {
            this.requestId = requestId;
            this.progressListener = progressListener;
        }

        void complete(CompilationResult value) {
            complete(requestId, value);
        }

        synchronized void complete(String responseRequestId, CompilationResult value) {
            if (!requestId.equals(responseRequestId)) return;
            if (cancellationRequested || result.get() != null) return;
            if (result.compareAndSet(null, value)) resultSignal.countDown();
        }

        synchronized void requestCancellation() {
            if (result.get() == null) cancellationRequested = true;
        }

        synchronized void forceCancellation() {
            cancellationRequested = true;
        }
    }

    public IsolatedProcessCompilerBackend(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public synchronized CompilationResult compile(CompilationRequest request,
            ProgressListener listener) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return failure(BuildDiagnostics.invalidRequest(
                    "Isolated R8 must be called from a background thread"));
        }
        if (request == null) {
            return failure(BuildDiagnostics.invalidRequest("Compilation request is missing"));
        }

        Bundle requestData = new Bundle();
        requestData.putString(CompilerProtocol.KEY_REQUEST_ID, request.getRequestId());
        requestData.putBundle(CompilerProtocol.KEY_REQUEST, request.toBundle());
        if (!CompilerProtocol.isWithinIpcLimit(requestData)) {
            return failure(BuildDiagnostics.invalidRequest(
                    "Compilation request exceeds the IPC message limit"));
        }

        CompileSession session = new CompileSession(request.getRequestId(), listener);
        activeSession = session;
        Messenger replyMessenger = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message message) {
                Bundle data = message.getData();
                if (!session.requestId.equals(
                        data.getString(CompilerProtocol.KEY_REQUEST_ID))) return;
                if (message.what == CompilerProtocol.MESSAGE_PROGRESS) {
                    int workerPid = data.getInt(CompilerProtocol.KEY_WORKER_PID, -1);
                    if (workerPid > 0) {
                        session.workerPid = workerPid;
                        session.ownsWorkerProcess = true;
                        session.workerSignal.countDown();
                    }
                    if (session.cancellationRequested) {
                        terminateCompilerWorker(session);
                        new Thread(() -> cleanupFailedOutputs(request),
                                "r8-cancel-cleanup").start();
                        return;
                    }
                    if (session.result.get() != null) {
                        terminateCompilerWorker(session);
                        return;
                    }
                    if (session.progressListener != null) {
                        try {
                            session.progressListener.onProgress(
                                    data.getString(CompilerProtocol.KEY_MESSAGE, ""));
                        } catch (Throwable ignored) {
                        }
                    }
                } else if (message.what == CompilerProtocol.MESSAGE_RESULT) {
                    CompilationResult response = CompilationResult.fromBundle(
                            data.getBundle(CompilerProtocol.KEY_RESULT));
                    BuildDiagnostics diagnostics = response.getDiagnostics();
                    session.workerBusy = diagnostics != null
                            && BuildDiagnostics.BUSY.equals(diagnostics.getCategory());
                    if (data.getBoolean(CompilerProtocol.KEY_WORKER_OWNED, false)
                            && diagnostics != null && diagnostics.getProcessPid() > 0) {
                        session.workerPid = diagnostics.getProcessPid();
                        session.ownsWorkerProcess = true;
                    }
                    session.workerSignal.countDown();
                    if (session.cancellationRequested) {
                        terminateCompilerWorker(session);
                        new Thread(() -> cleanupFailedOutputs(request),
                                "r8-cancel-cleanup").start();
                        return;
                    }
                    session.complete(data.getString(CompilerProtocol.KEY_REQUEST_ID), response);
                }
            }
        });

        session.connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                session.serviceMessenger = new Messenger(binder);
                session.connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                onWorkerDisconnected(session);
            }

            @Override
            public void onBindingDied(ComponentName name) {
                onWorkerDisconnected(session);
            }

            @Override
            public void onNullBinding(ComponentName name) {
                session.complete(CompilationResult.failure(BuildDiagnostics.serviceUnavailable(
                        "Android returned an empty compiler service binding"), null));
                session.connected.countDown();
            }
        };

        if (!acquireWorkerProcessLock(session)) {
            clearState(session);
            return cancelledResult();
        }
        if (session.cancellationRequested) {
            clearState(session);
            WORKER_PROCESS_LOCK.release();
            return cancelledResult();
        }

        try {
            session.bound = context.bindService(new Intent(context, CompilerWorker.class),
                    session.connection, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException error) {
            clearState(session);
            WORKER_PROCESS_LOCK.release();
            if (session.cancellationRequested) return cancelledResult();
            return CompilationResult.failure(BuildDiagnostics.serviceUnavailable(
                    String.valueOf(error.getMessage())), error);
        }
        if (!session.bound) {
            clearState(session);
            WORKER_PROCESS_LOCK.release();
            if (session.cancellationRequested) return cancelledResult();
            return failure(BuildDiagnostics.serviceUnavailable(
                    "Android refused to bind the compiler worker"));
        }

        CompilationResult compilationResult = null;
        boolean compilationSucceeded = false;
        try {
            long connectDeadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(SERVICE_CONNECT_TIMEOUT_SECONDS);
            while (session.connected.getCount() != 0) {
                if (session.cancellationRequested) return cancelledResult();
                long remaining = connectDeadline - System.nanoTime();
                if (remaining <= 0) {
                    return failure(BuildDiagnostics.serviceUnavailable(
                            "Compiler worker did not connect before timeout"));
                }
                session.connected.await(Math.min(POLL_INTERVAL_MILLIS,
                        Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))),
                        TimeUnit.MILLISECONDS);
            }
            if (session.cancellationRequested) return cancelledResult();
            CompilationResult connectionFailure = session.result.get();
            if (connectionFailure != null) return connectionFailure;

            Messenger service = session.serviceMessenger;
            if (service == null) {
                return failure(BuildDiagnostics.serviceUnavailable(
                        "Compiler worker connected without a Messenger endpoint"));
            }
            Message start = Message.obtain(null, CompilerProtocol.MESSAGE_START);
            start.replyTo = replyMessenger;
            start.setData(requestData);
            session.requestSent = true;
            service.send(start);

            long compilationDeadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(COMPILATION_TIMEOUT_SECONDS);
            while (true) {
                if (session.cancellationRequested) {
                    sendCancellation(session);
                    terminateCompilerWorker(session);
                    return cancelledResult();
                }
                if (Thread.currentThread().isInterrupted()) {
                    session.requestCancellation();
                    sendCancellation(session);
                    terminateCompilerWorker(session);
                    Thread.currentThread().interrupt();
                    return cancelledResult();
                }
                long remaining = compilationDeadline - System.nanoTime();
                if (remaining <= 0) {
                    sendCancellation(session);
                    terminateCompilerWorker(session);
                    return failure(BuildDiagnostics.serviceDied(
                            "Compiler worker exceeded the compilation timeout"));
                }
                if (session.resultSignal.await(Math.min(POLL_INTERVAL_MILLIS,
                        Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))),
                        TimeUnit.MILLISECONDS)) break;
            }

            if (session.cancellationRequested) return cancelledResult();
            compilationResult = session.result.get();
            if (compilationResult == null) {
                return failure(BuildDiagnostics.serviceDied(
                        "Compiler worker exited without a result"));
            }
            compilationSucceeded = compilationResult.isSuccess();
            return compilationResult;
        } catch (InterruptedException error) {
            session.forceCancellation();
            sendCancellation(session);
            terminateCompilerWorker(session);
            Thread.currentThread().interrupt();
            return CompilationResult.failure(BuildDiagnostics.fromThrowable(error, true), error);
        } catch (RemoteException error) {
            if (session.cancellationRequested) return cancelledResult();
            return CompilationResult.failure(BuildDiagnostics.serviceDied(
                    "Compiler worker IPC failed: " + error.getMessage()), error);
        } catch (RuntimeException error) {
            if (session.cancellationRequested) return cancelledResult();
            return CompilationResult.failure(BuildDiagnostics.serviceDied(
                    "Compiler worker interaction failed: " + error.getMessage()), error);
        } finally {
            try {
                try {
                    terminateCompilerWorker(session);
                } catch (RuntimeException error) {
                    if (session.ownsWorkerProcess && session.workerPid > 0
                            && session.workerPid != android.os.Process.myPid()) {
                        try {
                            android.os.Process.killProcess(session.workerPid);
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
                if (session.bound) {
                    try {
                        context.unbindService(session.connection);
                    } catch (RuntimeException ignored) {
                    }
                }
                if (session.requestSent && !compilationSucceeded) {
                    cleanupFailedOutputs(request);
                }
            } finally {
                clearState(session);
                WORKER_PROCESS_LOCK.release();
            }
        }
    }

    @Override
    public void cancel() {
        CompileSession session = activeSession;
        if (session == null) return;
        session.requestCancellation();
        sendCancellation(session);
    }

    private static void sendCancellation(CompileSession session) {
        Messenger service = session.serviceMessenger;
        if (service == null || session.requestId == null) return;
        Message cancel = Message.obtain(null, CompilerProtocol.MESSAGE_CANCEL);
        Bundle data = new Bundle();
        data.putString(CompilerProtocol.KEY_REQUEST_ID, session.requestId);
        cancel.setData(data);
        try {
            service.send(cancel);
        } catch (RemoteException ignored) {
        }
    }

    private void onWorkerDisconnected(CompileSession session) {
        session.serviceMessenger = null;
        session.connected.countDown();
        session.complete(session.cancellationRequested
                ? cancelledResult()
                : failure(BuildDiagnostics.serviceDied(
                        "Compiler worker process stopped before returning a result")));
    }

    private void terminateCompilerWorker(CompileSession session) {
        if (!session.ownsWorkerProcess && session.requestSent
                && session.cancellationRequested && session.resultSignal.getCount() != 0) {
            try {
                session.workerSignal.await(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
        if (session.workerBusy || (!session.ownsWorkerProcess && !session.bound)) return;
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager == null) return;
        List<ActivityManager.RunningAppProcessInfo> processes =
                activityManager.getRunningAppProcesses();
        if (processes == null) return;
        String workerProcessName = context.getPackageName() + ":r8_compiler";
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            if (workerProcessName.equals(process.processName)
                    && process.pid != android.os.Process.myPid()
                    && (!session.ownsWorkerProcess || session.workerPid <= 0
                    || process.pid == session.workerPid)) {
                android.os.Process.killProcess(process.pid);
            }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000);
            while (System.nanoTime() < deadline && isWorkerProcessRunning(session)) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean acquireWorkerProcessLock(CompileSession session) {
        try {
            while (!session.cancellationRequested) {
                if (WORKER_PROCESS_LOCK.tryAcquire(POLL_INTERVAL_MILLIS,
                        TimeUnit.MILLISECONDS)) return true;
                if (Thread.currentThread().isInterrupted()) return false;
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private boolean isWorkerProcessRunning(CompileSession session) {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager == null) return false;
        List<ActivityManager.RunningAppProcessInfo> processes =
                activityManager.getRunningAppProcesses();
        if (processes == null) return false;
        String workerProcessName = context.getPackageName() + ":r8_compiler";
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            if (workerProcessName.equals(process.processName)
                    && (!session.ownsWorkerProcess || session.workerPid <= 0
                    || process.pid == session.workerPid)) return true;
        }
        return false;
    }

    private static CompilationResult cancelledResult() {
        return CompilationResult.failure(BuildDiagnostics.fromThrowable(
                new InterruptedException("Compilation cancelled"), true), null);
    }

    private static CompilationResult failure(BuildDiagnostics diagnostics) {
        return CompilationResult.failure(diagnostics, null);
    }

    private static void cleanupFailedOutputs(CompilationRequest request) {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                new CompilationFileStaging(request).cleanupFailedOutputs();
                return;
            } catch (Exception error) {
                if (attempt == 4) return;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void clearState(CompileSession session) {
        if (activeSession == session) activeSession = null;
    }
}