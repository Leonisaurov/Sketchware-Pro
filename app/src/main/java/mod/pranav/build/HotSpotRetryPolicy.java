package mod.pranav.build;

final class HotSpotRetryPolicy {
    static final int RETRY_WORKER_COUNT = 1;

    private HotSpotRetryPolicy() {}

    static boolean isProcessTerminationExitCode(int exitCode) {
        return exitCode > 128 && exitCode <= 192;
    }

    static boolean shouldRetryAfterHeapOutOfMemory(int attempt, int exitCode,
            boolean heapPressureOutOfMemory, boolean cancelled, int workerCount) {
        return attempt == 0 && exitCode > 0 && !isProcessTerminationExitCode(exitCode)
                && heapPressureOutOfMemory && !cancelled
                && workerCount > RETRY_WORKER_COUNT;
    }
}