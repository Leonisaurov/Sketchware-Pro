package mod.pranav.build;

/** Observed details for one D8/R8 invocation or HotSpot child attempt; unavailable values are null. */
public final class CompilerInvocationMetrics {
    public final String compiler;
    public final long durationNanos;
    public final Integer programInputCount;
    public final Integer programClassCount;
    public final Integer dependencyCount;
    public final Integer outputDexCount;
    public final Long outputDexBytes;
    public final Integer requestedWorkers;
    public final Integer effectiveWorkers;
    public final Integer observedMaximumConcurrentWorkers;
    public final Boolean cacheHit;
    public final Integer retryCount;
    public final Integer childExitCode;
    public final Long childElapsedMillis;
    public final String compilerVersion;
    public final Boolean compactHeadersConfigured;
    public final String runtimeVersion;
    public final Long childHeapConfiguredBytes;
    public final String failureCategory;
    public final Integer configuredWorkers;
    public final String garbageCollectorConfigured;
    public final Long childHeapPeakObservedBytes;
    public final Integer childGcCount;
    public final Long childGcPauseMillis;
    public final Integer childHeapSampleCount;

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured) {
        this(compiler, durationNanos, programInputCount, programClassCount, dependencyCount,
                outputDexCount, outputDexBytes, requestedWorkers, effectiveWorkers,
                observedMaximumConcurrentWorkers, cacheHit, retryCount, childExitCode,
                childElapsedMillis, compilerVersion, compactHeadersConfigured, null);
    }

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            String runtimeVersion) {
        this(compiler, durationNanos, programInputCount, programClassCount, dependencyCount,
                outputDexCount, outputDexBytes, requestedWorkers, effectiveWorkers,
                observedMaximumConcurrentWorkers, cacheHit, retryCount, childExitCode,
                childElapsedMillis, compilerVersion, compactHeadersConfigured, runtimeVersion,
                null, null);
    }

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            String runtimeVersion, Long childHeapConfiguredBytes) {
        this(compiler, durationNanos, programInputCount, programClassCount, dependencyCount,
                outputDexCount, outputDexBytes, requestedWorkers, effectiveWorkers,
                observedMaximumConcurrentWorkers, cacheHit, retryCount, childExitCode,
                childElapsedMillis, compilerVersion, compactHeadersConfigured, runtimeVersion,
                childHeapConfiguredBytes, null);
    }

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            String runtimeVersion, Long childHeapConfiguredBytes, String failureCategory) {
        this(compiler, durationNanos, programInputCount, programClassCount, dependencyCount,
                outputDexCount, outputDexBytes, requestedWorkers, effectiveWorkers,
                observedMaximumConcurrentWorkers, cacheHit, retryCount, childExitCode,
                childElapsedMillis, compilerVersion, compactHeadersConfigured, runtimeVersion,
                childHeapConfiguredBytes, failureCategory, null);
    }

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            String runtimeVersion, Long childHeapConfiguredBytes, String failureCategory,
            Integer configuredWorkers) {
        this(compiler, durationNanos, programInputCount, programClassCount, dependencyCount,
                outputDexCount, outputDexBytes, requestedWorkers, effectiveWorkers,
                observedMaximumConcurrentWorkers, cacheHit, retryCount, childExitCode,
                childElapsedMillis, compilerVersion, compactHeadersConfigured, runtimeVersion,
                childHeapConfiguredBytes, failureCategory, configuredWorkers, null);
    }

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            String runtimeVersion, Long childHeapConfiguredBytes, String failureCategory,
            Integer configuredWorkers, String garbageCollectorConfigured) {
        this(compiler, durationNanos, programInputCount, programClassCount, dependencyCount,
                outputDexCount, outputDexBytes, requestedWorkers, effectiveWorkers,
                observedMaximumConcurrentWorkers, cacheHit, retryCount, childExitCode,
                childElapsedMillis, compilerVersion, compactHeadersConfigured, runtimeVersion,
                childHeapConfiguredBytes, failureCategory, configuredWorkers,
                garbageCollectorConfigured,
                null, null, null, null);
    }

    public CompilerInvocationMetrics(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            String runtimeVersion, Long childHeapConfiguredBytes, String failureCategory,
            Integer configuredWorkers, String garbageCollectorConfigured,
            Long childHeapPeakObservedBytes,
            Integer childGcCount, Long childGcPauseMillis, Integer childHeapSampleCount) {
        this.compiler = compiler;
        this.durationNanos = Math.max(0, durationNanos);
        this.programInputCount = programInputCount;
        this.programClassCount = programClassCount;
        this.dependencyCount = dependencyCount;
        this.outputDexCount = outputDexCount;
        this.outputDexBytes = outputDexBytes;
        this.requestedWorkers = requestedWorkers;
        this.effectiveWorkers = effectiveWorkers;
        this.observedMaximumConcurrentWorkers = observedMaximumConcurrentWorkers;
        this.cacheHit = cacheHit;
        this.retryCount = retryCount;
        this.childExitCode = childExitCode;
        this.childElapsedMillis = childElapsedMillis;
        this.compilerVersion = compilerVersion;
        this.compactHeadersConfigured = compactHeadersConfigured;
        this.runtimeVersion = runtimeVersion;
        this.childHeapConfiguredBytes = childHeapConfiguredBytes;
        this.failureCategory = failureCategory;
        this.configuredWorkers = configuredWorkers;
        this.garbageCollectorConfigured = garbageCollectorConfigured;
        this.childHeapPeakObservedBytes = childHeapPeakObservedBytes;
        this.childGcCount = childGcCount;
        this.childGcPauseMillis = childGcPauseMillis;
        this.childHeapSampleCount = childHeapSampleCount;
    }
}