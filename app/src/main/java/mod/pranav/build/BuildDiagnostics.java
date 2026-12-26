package mod.pranav.build;

import android.os.Bundle;
import android.os.Debug;

import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;

public final class BuildDiagnostics {
    public static final String SUCCESS = "SUCCESS";
    public static final String OUT_OF_MEMORY = "OUT_OF_MEMORY";
    public static final String STACK_OVERFLOW = "STACK_OVERFLOW";
    public static final String CANCELLED = "CANCELLED";
    public static final String WORKER_REJECTED = "WORKER_REJECTED";
    public static final String RESOURCE_BUDGET_EXCEEDED = "RESOURCE_BUDGET_EXCEEDED";
    public static final String SERVICE_DIED = "SERVICE_DIED";
    public static final String SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE";
    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String IO_ERROR = "IO_ERROR";
    public static final String COMPILER_ERROR = "COMPILER_ERROR";
    public static final String BUSY = "BUSY";

    private static final String KEY_CATEGORY = "category";
    private static final String KEY_PHASE = "phase";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_EXCEPTION = "exception";
    private static final String KEY_HEAP_USED = "heap_used_bytes";
    private static final String KEY_HEAP_MAX = "heap_max_bytes";
    private static final String KEY_PSS = "process_pss_kb";
    private static final String KEY_PROCESS_PID = "process_pid";
    private static final String KEY_REQUESTED_WORKERS = "requested_worker_count";
    private static final String KEY_CONFIGURED_WORKERS = "configured_worker_count";

    private final String category;
    private final String phase;
    private final String message;
    private final String exceptionClass;
    private final long heapUsedBytes;
    private final long heapMaxBytes;
    private final long processPssKb;
    private final int processPid;
    private final int requestedWorkerCount;
    private final int configuredWorkerCount;

    private BuildDiagnostics(String category, String phase, String message,
            String exceptionClass, long heapUsedBytes, long heapMaxBytes, long processPssKb,
            int processPid, int requestedWorkerCount, int configuredWorkerCount) {
        this.category = category;
        this.phase = phase;
        this.message = message;
        this.exceptionClass = exceptionClass;
        this.heapUsedBytes = heapUsedBytes;
        this.heapMaxBytes = heapMaxBytes;
        this.processPssKb = processPssKb;
        this.processPid = processPid;
        this.requestedWorkerCount = requestedWorkerCount;
        this.configuredWorkerCount = configuredWorkerCount;
    }

    public static BuildDiagnostics success(String message) {
        return snapshot(SUCCESS, "r8", message, "");
    }

    public static BuildDiagnostics externalCompiler(String category, String phase,
            String message, String exceptionClass, long heapMaxBytes, int processPid) {
        return new BuildDiagnostics(category, phase, message, exceptionClass,
                -1, heapMaxBytes, -1, processPid, -1, -1);
    }

    public static BuildDiagnostics fromThrowable(Throwable error, boolean cancelled) {
        String category = cancelled ? CANCELLED : classify(error);
        Throwable details = error;
        for (int i = 0; details != null && details.getCause() != null && i < 8; i++) {
            details = details.getCause();
        }
        String message = details == null || details.getMessage() == null
                ? String.valueOf(error) : details.getMessage();
        String exceptionClass = details == null ? "" : details.getClass().getName();
        return snapshot(category, "r8", message, exceptionClass);
    }

    public static BuildDiagnostics serviceDied(String message) {
        return snapshot(SERVICE_DIED, "worker", message, "");
    }

    public static BuildDiagnostics serviceUnavailable(String message) {
        return snapshot(SERVICE_UNAVAILABLE, "worker", message, "");
    }

    public static BuildDiagnostics invalidRequest(String message) {
        return snapshot(INVALID_REQUEST, "request", message, "");
    }

    public static BuildDiagnostics busy(String message) {
        return snapshot(BUSY, "worker", message, "");
    }

    public static BuildDiagnostics memoryBudgetExceeded(String message) {
        return new BuildDiagnostics(RESOURCE_BUDGET_EXCEEDED, "r8", message, "",
                -1, -1, -1, -1, -1, -1);
    }

    private static BuildDiagnostics snapshot(String category, String phase, String message,
            String exceptionClass) {
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        long processPssKb = -1;
        try {
            processPssKb = Debug.getPss();
        } catch (Throwable ignored) {
        }
        return new BuildDiagnostics(category, phase, message, exceptionClass,
                heapUsed, runtime.maxMemory(), processPssKb, android.os.Process.myPid(), -1, -1);
    }

    private static String classify(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof OutOfMemoryError) return OUT_OF_MEMORY;
            if (current instanceof StackOverflowError) return STACK_OVERFLOW;
            if (current instanceof InterruptedException || current instanceof CancellationException) {
                return CANCELLED;
            }
            if (current instanceof RejectedExecutionException) return WORKER_REJECTED;
            if (current instanceof IllegalArgumentException) return INVALID_REQUEST;
            if (current instanceof java.io.IOException) return IO_ERROR;
        }
        return COMPILER_ERROR;
    }

    public String getCategory() {
        return category;
    }

    public String getPhase() {
        return phase;
    }

    public String getMessage() {
        return message;
    }

    public String getExceptionClass() {
        return exceptionClass;
    }

    public long getHeapUsedBytes() {
        return heapUsedBytes;
    }

    public long getHeapMaxBytes() {
        return heapMaxBytes;
    }

    public long getProcessPssKb() {
        return processPssKb;
    }

    public int getProcessPid() {
        return processPid;
    }

    public BuildDiagnostics withWorkerConfiguration(int requested, int configured) {
        return new BuildDiagnostics(category, phase, message, exceptionClass, heapUsedBytes,
                heapMaxBytes, processPssKb, processPid, requested, configured);
    }

    public int getRequestedWorkerCount() {
        return requestedWorkerCount;
    }

    public int getConfiguredWorkerCount() {
        return configuredWorkerCount;
    }

    public boolean isDeviceResourceFailure() {
        return OUT_OF_MEMORY.equals(category) || STACK_OVERFLOW.equals(category)
                || WORKER_REJECTED.equals(category)
                || RESOURCE_BUDGET_EXCEEDED.equals(category);
    }

    public Bundle toBundle() {
        Bundle bundle = new Bundle();
        bundle.putString(KEY_CATEGORY, category);
        bundle.putString(KEY_PHASE, phase);
        bundle.putString(KEY_MESSAGE, message);
        bundle.putString(KEY_EXCEPTION, exceptionClass);
        bundle.putLong(KEY_HEAP_USED, heapUsedBytes);
        bundle.putLong(KEY_HEAP_MAX, heapMaxBytes);
        bundle.putLong(KEY_PSS, processPssKb);
        bundle.putInt(KEY_PROCESS_PID, processPid);
        bundle.putInt(KEY_REQUESTED_WORKERS, requestedWorkerCount);
        bundle.putInt(KEY_CONFIGURED_WORKERS, configuredWorkerCount);
        return bundle;
    }

    public static BuildDiagnostics fromBundle(Bundle bundle) {
        if (bundle == null) return serviceUnavailable("Worker returned no diagnostics");
        return new BuildDiagnostics(
                bundle.getString(KEY_CATEGORY, COMPILER_ERROR),
                bundle.getString(KEY_PHASE, "r8"),
                bundle.getString(KEY_MESSAGE, ""),
                bundle.getString(KEY_EXCEPTION, ""),
                bundle.getLong(KEY_HEAP_USED, -1),
                bundle.getLong(KEY_HEAP_MAX, -1),
                bundle.getLong(KEY_PSS, -1),
                bundle.getInt(KEY_PROCESS_PID, -1),
                bundle.getInt(KEY_REQUESTED_WORKERS, -1),
                bundle.getInt(KEY_CONFIGURED_WORKERS, -1));
    }
}