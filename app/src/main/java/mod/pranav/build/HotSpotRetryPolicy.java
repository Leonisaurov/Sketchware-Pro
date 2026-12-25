package mod.pranav.build;

final class HotSpotRetryPolicy {
    static final int RETRY_WORKER_COUNT = 1;

    private HotSpotRetryPolicy() {}

    static boolean isProcessTerminationExitCode(int exitCode) {
        return exitCode > 128 && exitCode <= 192;
    }

    static boolean isHeapPressureOutOfMemory(int exitCode, String output) {
        if (exitCode <= 0 || isProcessTerminationExitCode(exitCode) || output == null) {
            return false;
        }
        String lowerOutput = output.toLowerCase(java.util.Locale.ROOT);
        return lowerOutput.contains("outofmemoryerror")
                && (lowerOutput.contains("java heap space")
                || lowerOutput.contains("gc overhead limit exceeded"));
    }

    static boolean isOutOfMemoryFailure(int exitCode, String output) {
        return exitCode > 0 && !isProcessTerminationExitCode(exitCode) && output != null
                && output.toLowerCase(java.util.Locale.ROOT).contains("outofmemoryerror");
    }

    static boolean shouldRetryAfterHeapOutOfMemory(int attempt, int exitCode,
            boolean heapPressureOutOfMemory, boolean cancelled, int workerCount) {
        return attempt == 0 && exitCode > 0 && !isProcessTerminationExitCode(exitCode)
                && heapPressureOutOfMemory && !cancelled
                && workerCount > RETRY_WORKER_COUNT;
    }
}