package mod.pranav.build;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import androidx.annotation.Nullable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CompilerWorker extends Service {
    private final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    private final Messenger inboundMessenger = new Messenger(new WorkerHandler());
    private volatile CompilerBackend activeBackend;
    private volatile Messenger activeReply;
    private volatile String activeRequestId;
    private volatile boolean cancelRequested;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return inboundMessenger.getBinder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cancelActiveCompilation();
        return false;
    }

    @Override
    public void onDestroy() {
        cancelActiveCompilation();
        workerExecutor.shutdownNow();
        super.onDestroy();
    }

    private final class WorkerHandler extends Handler {
        WorkerHandler() {
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(Message message) {
            if (message.what == CompilerProtocol.MESSAGE_START) {
                startCompilation(message);
            } else if (message.what == CompilerProtocol.MESSAGE_CANCEL) {
                cancelCompilation(message.getData().getString(CompilerProtocol.KEY_REQUEST_ID));
            } else {
                super.handleMessage(message);
            }
        }
    }

    private void startCompilation(Message message) {
        Bundle messageData = message.getData();
        String requestId = messageData.getString(CompilerProtocol.KEY_REQUEST_ID, "");
        CompilationRequest request = CompilationRequest.fromBundle(
                messageData.getBundle(CompilerProtocol.KEY_REQUEST));
        if (request == null || message.replyTo == null) {
            sendResult(message.replyTo, requestId, CompilationResult.failure(
                    BuildDiagnostics.invalidRequest("Compilation request or reply channel is missing"),
                    null), false);
            return;
        }

        synchronized (this) {
            if (activeRequestId != null) {
                sendResult(message.replyTo, request.getRequestId(), CompilationResult.failure(
                        BuildDiagnostics.busy("Compiler worker is already compiling"), null), false);
                return;
            }
            activeRequestId = request.getRequestId();
            activeReply = message.replyTo;
            cancelRequested = false;
        }

        try {
            android.util.Log.i("CompilerWorker", BuildMemoryBudgetManager.describe(this));
        } catch (Throwable ignored) {
        }
        sendProgress(message.replyTo, request.getRequestId(), "R8 worker started");
        workerExecutor.execute(() -> {
            CompilerBackend backend = new R8Compiler(CompilerWorker.this);
            activeBackend = backend;
            if (cancelRequested) backend.cancel();
            CompilationResult result;
            try {
                result = backend.compile(request, progress -> sendProgress(message.replyTo,
                        request.getRequestId(), progress));
            } catch (Throwable error) {
                result = CompilationResult.failure(BuildDiagnostics.fromThrowable(error, false), error);
            } finally {
                activeBackend = null;
            }

            synchronized (CompilerWorker.this) {
                if (request.getRequestId().equals(activeRequestId)) {
                    sendResult(activeReply, activeRequestId, result, true);
                    activeRequestId = null;
                    activeReply = null;
                    cancelRequested = false;
                }
            }
            stopSelf();
        });
    }

    private void cancelCompilation(String requestId) {
        if (requestId == null || !requestId.equals(activeRequestId)) return;
        cancelActiveCompilation();
    }

    private void cancelActiveCompilation() {
        if (activeRequestId != null) cancelRequested = true;
        CompilerBackend backend = activeBackend;
        if (backend != null) backend.cancel();
    }

    private static void sendProgress(Messenger reply, String requestId, String progress) {
        if (reply == null) return;
        Message message = Message.obtain(null, CompilerProtocol.MESSAGE_PROGRESS);
        Bundle data = new Bundle();
        data.putString(CompilerProtocol.KEY_REQUEST_ID, requestId);
        data.putString(CompilerProtocol.KEY_MESSAGE,
                progress.length() > 4096 ? progress.substring(0, 4096) : progress);
        data.putInt(CompilerProtocol.KEY_WORKER_PID, android.os.Process.myPid());
        message.setData(data);
        try {
            reply.send(message);
        } catch (RemoteException ignored) {
        }
    }

    private static void sendResult(Messenger reply, String requestId, CompilationResult result,
            boolean workerOwned) {
        if (reply == null) return;
        Bundle resultData = result.toBundle();
        Bundle data = new Bundle();
        data.putString(CompilerProtocol.KEY_REQUEST_ID, requestId);
        data.putBundle(CompilerProtocol.KEY_RESULT, resultData);
        data.putBoolean(CompilerProtocol.KEY_WORKER_OWNED, workerOwned);
        if (!CompilerProtocol.isWithinIpcLimit(data)) {
            result = CompilationResult.failure(BuildDiagnostics.invalidRequest(
                    "Compiler result exceeds the IPC message limit"), null);
            data.putBundle(CompilerProtocol.KEY_RESULT, result.toBundle());
        }
        Message message = Message.obtain(null, CompilerProtocol.MESSAGE_RESULT);
        message.setData(data);
        try {
            reply.send(message);
        } catch (RemoteException ignored) {
        }
    }
}