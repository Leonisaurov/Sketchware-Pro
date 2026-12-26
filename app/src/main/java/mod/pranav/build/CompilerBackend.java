package mod.pranav.build;

public interface CompilerBackend {
    CompilationResult compile(CompilationRequest request, ProgressListener listener);

    void cancel();

    interface ProgressListener {
        void onProgress(String message);

        default void onCompilerStarted(String compiler) {
        }

        default void onCompilerPhase(String phase, long durationNanos) {
        }

        default void onMemoryBudgetDecision(String stage,
                BuildMemoryBudgetPolicy.Budget budget) {
        }

        default void onCompilerInvocation(CompilerInvocationMetrics metrics) {
        }

        default void onCacheLookup(Boolean hit, long preparationNanos, long lookupNanos,
                long unreusedProcessingNanos, Boolean invalidated) {
        }
    }
}