package mod.pranav.build;

import java.io.IOException;
import java.util.function.BooleanSupplier;

final class HotSpotRetryExecutor {
    interface AttemptRunner {
        ChildResult run(CompilationRequest request) throws IOException, InterruptedException;
    }

    interface RetryListener {
        void onRetry(int previousWorkerCount);
    }

    static final class ChildResult {
        final int exitCode;
        final long processId;
        final boolean cancelled;
        final String output;

        ChildResult(int exitCode, long processId, boolean cancelled, String output) {
            this.exitCode = exitCode;
            this.processId = processId;
            this.cancelled = cancelled;
            this.output = output;
        }
    }

    static final class Outcome {
        final CompilationRequest request;
        final ChildResult childResult;
        final int retryCount;
        final int retryFromWorkerCount;
        final boolean cancelled;

        private Outcome(CompilationRequest request, ChildResult childResult, int retryCount,
                int retryFromWorkerCount, boolean cancelled) {
            this.request = request;
            this.childResult = childResult;
            this.retryCount = retryCount;
            this.retryFromWorkerCount = retryFromWorkerCount;
            this.cancelled = cancelled;
        }
    }

    private HotSpotRetryExecutor() {}

    static Outcome execute(CompilationRequest request, CompilationFileStaging staging,
            BooleanSupplier cancellationRequested, AttemptRunner runner, RetryListener listener)
            throws IOException, InterruptedException {
        CompilationRequest effectiveRequest = request;
        ChildResult childResult = null;
        int retryCount = 0;
        int retryFromWorkerCount = -1;
        while (true) {
            if (cancellationRequested.getAsBoolean()) {
                return new Outcome(effectiveRequest, childResult, retryCount,
                        retryFromWorkerCount, true);
            }
            childResult = runner.run(effectiveRequest);
            if (childResult.cancelled || cancellationRequested.getAsBoolean()) {
                return new Outcome(effectiveRequest, childResult, retryCount,
                        retryFromWorkerCount, true);
            }
            if (childResult.exitCode == 0) {
                return new Outcome(effectiveRequest, childResult, retryCount,
                        retryFromWorkerCount, false);
            }

            boolean heapPressureOutOfMemory = HotSpotRetryPolicy.isHeapPressureOutOfMemory(
                    childResult.exitCode, childResult.output);
            if (!HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(retryCount,
                    childResult.exitCode, heapPressureOutOfMemory,
                    cancellationRequested.getAsBoolean(), effectiveRequest.getWorkerCount())) {
                return new Outcome(effectiveRequest, childResult, retryCount,
                        retryFromWorkerCount, false);
            }

            if (cancellationRequested.getAsBoolean()) {
                return new Outcome(effectiveRequest, childResult, retryCount,
                        retryFromWorkerCount, true);
            }
            retryFromWorkerCount = effectiveRequest.getWorkerCount();
            staging.resetStagedOutputsForRetry();
            effectiveRequest = request.withWorkerCount(HotSpotRetryPolicy.RETRY_WORKER_COUNT);
            retryCount++;
            if (listener != null) listener.onRetry(retryFromWorkerCount);
        }
    }
}