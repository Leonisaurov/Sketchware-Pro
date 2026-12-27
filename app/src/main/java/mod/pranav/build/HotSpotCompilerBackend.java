package mod.pranav.build;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Looper;
import android.os.Debug;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mod.pranav.hotspot.HotSpotProcessRunner;
import mod.pranav.hotspot.HotSpotRuntimeInstaller;

public final class HotSpotCompilerBackend implements CompilerBackend {
    private static final long PROCESS_TIMEOUT_MINUTES = 30;
    private static final long MIB = 1024L * 1024L;
    private static final long SERIAL_GC_MEASURED_HEAP_BYTES = 384L * MIB;
    private static final long RESULT_CACHE_MAX_BYTES = 128L * MIB;
    private static final Pattern GC_PAUSE_PATTERN = Pattern.compile(
            ".*?\\s([0-9]+(?:\\.[0-9]+)?[BKMG])->"
                    + "([0-9]+(?:\\.[0-9]+)?[BKMG])\\(([0-9]+(?:\\.[0-9]+)?[BKMG])\\)"
                    + "\\s+([0-9]+(?:\\.[0-9]+)?)(ms|s).*");

    private final Context context;
    private final long configuredHeapBytes;
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private volatile HotSpotProcessRunner activeRunner;

    public HotSpotCompilerBackend(Context context, long configuredHeapBytes) {
        this.context = context.getApplicationContext();
        this.configuredHeapBytes = Math.max(0, configuredHeapBytes);
    }

    @Override
    public CompilationResult compile(CompilationRequest request, ProgressListener listener) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return failure(BuildDiagnostics.invalidRequest(
                    "HotSpot R8 must be called from a background thread"), null);
        }
        if (request == null) {
            return failure(BuildDiagnostics.invalidRequest("Compilation request is missing"), null);
        }

        CompilationFileStaging staging;
        try {
            staging = new CompilationFileStaging(request);
        } catch (IOException error) {
            return failure(BuildDiagnostics.fromThrowable(error, false), error);
        }
        File runDirectory = null;
        HotSpotRuntimeInstaller.RuntimeFiles runtime = null;
        boolean published = false;
        long cachePreparationNanos = 0;
        long cacheLookupNanos = 0;
        boolean cacheLookupAttempted = false;
        Boolean cacheHitMetric = null;
        Boolean cacheInvalidated = null;
        long heapBytes = -1;
        int childPid = -1;
        int requestedWorkerCount = Math.max(1, request.getWorkerCount());
        int configuredWorkerCount = -1;
        HotSpotResultCache resultCache = null;
        String cacheKey = null;
        CompilationRequest effectiveRequest = request;
        BuildMemoryBudgetPolicy.Budget budget = null;
        try {
            notifyProgress(listener, "Preparing the pinned HotSpot runtime");
            if (!pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED) {
                throw new IOException("This Sketchware build does not bundle the experimental "
                        + "HotSpot runtime; use the CI-only hotspotRuntimeEnabled build variant.");
            }
            runtime = new HotSpotRuntimeInstaller(context).prepare();
            if (!pro.sketchware.BuildConfig.HOTSPOT_ABI.equals(runtime.abi)) {
                throw new IOException("Bundled HotSpot ABI " + runtime.abi
                        + " does not match the selected build ABI "
                        + pro.sketchware.BuildConfig.HOTSPOT_ABI);
            }
            if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                    requestedWorkerCount, configuredWorkerCount);

            budget = BuildMemoryBudgetManager.estimateHotSpot(
                    context, configuredHeapBytes, "arm64-v8a".equals(runtime.abi)
                            || "x86_64".equals(runtime.abi));
            heapBytes = budget.recommendedHeapCeilingBytes / MIB * MIB;
            configuredWorkerCount = BuildMemoryBudgetPolicy.limitWorkers(
                    requestedWorkerCount, budget.recommendedWorkers);
            effectiveRequest = request.withWorkerCount(configuredWorkerCount);
            notifyProgress(listener, "HotSpot memory budget: Xmx=" + heapBytes / MIB
                    + " MiB, configuredWorkers=" + configuredWorkerCount + ", requestedWorkers="
                    + requestedWorkerCount
                    + " requested, available=" + budget.availableMemoryBytes
                    + " bytes, pressure=" + budget.pressure);

            staging.prepare();
            boolean cacheHit = false;
            if (pro.sketchware.BuildConfig.HOTSPOT_RESULT_CACHE_ENABLED) {
                cacheLookupAttempted = true;
                long cachePreparationStart = System.nanoTime();
                resultCache = new HotSpotResultCache(
                        new File(context.getCacheDir(), "hotspot-r8-results-v1"),
                        RESULT_CACHE_MAX_BYTES);
                cachePreparationNanos = System.nanoTime() - cachePreparationStart;
                try {
                    long cacheLookupStart = System.nanoTime();
                    cacheKey = HotSpotResultCache.keyFor(effectiveRequest,
                            runtime.r8Version, runtime.r8Jar,
                            runtime.runtimeRelease, runtime.runtimeSha256, runtime.abi);
                    HotSpotResultCache.LookupResult lookupResult = resultCache.restoreWithStatus(
                            cacheKey, staging.getStagedOutputDirectory(),
                            staging.getStagedMappingFile());
                    cacheLookupNanos = System.nanoTime() - cacheLookupStart;
                    cacheHit = lookupResult == HotSpotResultCache.LookupResult.HIT;
                    cacheHitMetric = cacheHit;
                    cacheInvalidated = lookupResult == HotSpotResultCache.LookupResult.INVALIDATED;
                } catch (IOException | RuntimeException cacheError) {
                    if (cacheLookupNanos == 0) {
                        cacheLookupNanos = System.nanoTime() - cachePreparationStart
                                - cachePreparationNanos;
                    }
                    cacheKey = null;
                    notifyProgress(listener, "HotSpot R8 result cache unavailable; compiling normally");
                }
                if (cacheLookupAttempted) {
                    notifyCacheLookup(listener, cacheHitMetric, cachePreparationNanos,
                            cacheLookupNanos, -1, cacheInvalidated);
                }
            }
            if (cacheHit) {
                if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                        requestedWorkerCount, configuredWorkerCount);
                List<File> publishedDexFiles = staging.publishDexOutput();
                published = true;
                List<String> dexPaths = dexPaths(publishedDexFiles);
                notifyProgress(listener, "HotSpot R8 cache hit: published " + dexPaths.size()
                        + " DEX file(s)");
                BuildDiagnostics diagnostics = BuildDiagnostics.externalCompiler(
                        BuildDiagnostics.SUCCESS, "hotspot-r8-cache", "Reused a complete cached R8 result",
                        "", -1, -1).withWorkerConfiguration(requestedWorkerCount,
                        configuredWorkerCount);
                return CompilationResult.success(diagnostics, dexPaths);
            }

            if (!budget.mayStartCompilation || heapBytes < 256L * MIB) {
                String message = "HotSpot compilation was not started: system memory pressure is "
                        + budget.pressure + ", available=" + budget.availableMemoryBytes
                        + " bytes, HotSpot heap budget=" + budget.recommendedHeapCeilingBytes
                        + " bytes, runtime native reserve=" + budget.outsideHeapEstimateBytes
                        + " bytes. Close other apps and retry.";
                return externalFailure(BuildDiagnostics.WORKER_REJECTED, message,
                        "", heapBytes, childPid, null, requestedWorkerCount,
                        configuredWorkerCount);
            }
            int heapMiB = (int) Math.min(Integer.MAX_VALUE, heapBytes / MIB);

            runDirectory = new File(new File(runtime.workspace, "runs"), UUID.randomUUID().toString());
            if (!runDirectory.mkdirs()) throw new IOException("Could not create HotSpot R8 work directory");
            File inlineRules = new File(runDirectory, "sketchware-inline-rules.pro");
            Files.write(inlineRules.toPath(), String.join("\n", request.getRules())
                    .getBytes(StandardCharsets.UTF_8));

            HotSpotRuntimeInstaller.RuntimeFiles compilationRuntime = runtime;
            File compilationRunDirectory = runDirectory;
            Boolean compilationCacheHitMetric = cacheHitMetric;
            int[] attemptsStarted = {0};
            HotSpotRetryExecutor.Outcome retryOutcome = HotSpotRetryExecutor.execute(
                    effectiveRequest, staging, cancellationRequested::get, currentRequest -> {
                            boolean useSerialGc = shouldUseSerialGc((long) heapMiB * MIB);
                            File gcLogFile = new File(compilationRunDirectory,
                                    "hotspot-gc-attempt-" + attemptsStarted[0] + ".log");
                            List<String> arguments = buildArguments(currentRequest,
                                    compilationRuntime, staging, inlineRules, heapMiB,
                                    useSerialGc, gcLogFile);
                            notifyProgress(listener, "Running R8 " + compilationRuntime.r8Version
                                    + (attemptsStarted[0] > 0
                                    ? " with the one-worker heap-pressure retry" : "")
                                    + " in the HotSpot child process; heap=" + heapMiB + " MiB, gc="
                                    + (useSerialGc ? "Serial" : "G1"));
                            HotSpotProcessRunner runner = new HotSpotProcessRunner();
                            activeRunner = runner;
                            if (cancellationRequested.get()) runner.cancel();
                            notifyCompilerStarted(listener, "hotspot-r8");
                            long childStartedNanos = System.nanoTime();
                            HotSpotProcessRunner.Result processResult;
                            try {
                                processResult = runner.run(compilationRuntime, arguments,
                                        compilationRunDirectory, PROCESS_TIMEOUT_MINUTES,
                                        new HotSpotProcessRunner.Listener() {
                                            @Override
                                            public void onProgress(String message) {
                                                notifyProgress(listener, message);
                                            }

                                            @Override
                                            public void onChildStarted(long pid) {
                                                notifyProgress(listener, "R8 HotSpot PID=" + pid);
                                            }

                                            @Override
                                            public void onChildMemorySample(
                                                    HotSpotProcessRunner.MemorySample sample) {
                                                long childPssKb = sample.pssKb;
                                                String pssSource = childPssKb >= 0
                                                        ? "proc_smaps_rollup" : "unavailable";
                                                if (childPssKb < 0 && sample.processId > 0
                                                        && sample.processId <= Integer.MAX_VALUE
                                                        && HotSpotProcessRunner
                                                        .isProcessIdentityCurrent(
                                                                sample.processId,
                                                                sample.startTimeTicks)) {
                                                    try {
                                                        ActivityManager activityManager =
                                                                (ActivityManager) context
                                                                        .getSystemService(
                                                                                Context.ACTIVITY_SERVICE);
                                                        if (activityManager != null) {
                                                            Debug.MemoryInfo[] processMemory =
                                                                    activityManager
                                                                            .getProcessMemoryInfo(
                                                                                    new int[]{
                                                                                            (int) sample.processId
                                                                                    });
                                                            if (processMemory.length > 0) {
                                                                childPssKb = Math.max(0,
                                                                        processMemory[0]
                                                                                .getTotalPss());
                                                                pssSource =
                                                                        "activity_manager_process_memory_info";
                                                            }
                                                        }
                                                    } catch (Throwable ignored) {
                                                    }
                                                    if (childPssKb >= 0
                                                            && !HotSpotProcessRunner
                                                            .isProcessIdentityCurrent(
                                                                    sample.processId,
                                                                    sample.startTimeTicks)) {
                                                        childPssKb = -1;
                                                        pssSource = "unavailable";
                                                    }
                                                }
                                                long parentPssKb = -1;
                                                try {
                                                    parentPssKb = Math.max(0, Debug.getPss());
                                                } catch (Throwable ignored) {
                                                }
                                                notifyProcessMemorySample(listener, sample,
                                                        childPssKb, pssSource, parentPssKb,
                                                        sample.sampleCollectionNanos);
                                            }

                                            @Override
                                            public void onChildMemorySampleCompleted(
                                                    HotSpotProcessRunner.MemorySample sample,
                                                    long callbackDurationNanos) {
                                                notifyProcessMemorySampleCallback(listener,
                                                        callbackDurationNanos);
                                            }

                                            @Override
                                            public void onChildExited(long pid,
                                                    long startTimeTicks, int exitCode) {
                                                notifyProcessExited(listener, pid,
                                                        startTimeTicks, exitCode);
                                            }
                                        });
                            } catch (IOException | InterruptedException error) {
                                notifyCompilerInvocation(listener,
                                        createHotSpotMetrics(currentRequest, compilationRuntime,
                                                staging, requestedWorkerCount,
                                                compilationCacheHitMetric,
                                                attemptsStarted[0],
                                                System.nanoTime() - childStartedNanos, null,
                                                (long) heapMiB * MIB,
                                                error instanceof InterruptedException
                                                        ? BuildDiagnostics.CANCELLED
                                                        : "child_process_error",
                                                readGcSummary(gcLogFile)));
                                throw error;
                            }
                            long childElapsedNanos = System.nanoTime() - childStartedNanos;
                            String invocationFailureCategory = processResult.cancelled
                                    ? BuildDiagnostics.CANCELLED
                                    : processResult.exitCode == 0 ? null
                                    : HotSpotRetryPolicy.isOutOfMemoryFailure(
                                            processResult.exitCode, processResult.output)
                                    ? BuildDiagnostics.OUT_OF_MEMORY : "child_exit_nonzero";
                            notifyCompilerInvocation(listener, createHotSpotMetrics(currentRequest,
                                    compilationRuntime, staging, requestedWorkerCount,
                                    compilationCacheHitMetric,
                                    attemptsStarted[0], childElapsedNanos, processResult.exitCode,
                                    (long) heapMiB * MIB, invocationFailureCategory,
                                    readGcSummary(gcLogFile)));
                            attemptsStarted[0]++;
                            return new HotSpotRetryExecutor.ChildResult(processResult.exitCode,
                                    processResult.processId, processResult.cancelled,
                                    processResult.output);
                    }, retryFromWorkerCount -> notifyProgress(listener,
                            "Retrying R8 once with one worker after Java heap exhaustion at "
                                    + retryFromWorkerCount + " workers"));
            effectiveRequest = retryOutcome.request;
            configuredWorkerCount = effectiveRequest.getWorkerCount();
            if (retryOutcome.childResult != null) {
                childPid = retryOutcome.childResult.processId > Integer.MAX_VALUE
                        ? -1 : (int) retryOutcome.childResult.processId;
            }
            if (retryOutcome.cancelled || cancellationRequested.get()) {
                return cancelled(heapBytes, childPid, requestedWorkerCount,
                        configuredWorkerCount);
            }
            HotSpotRetryExecutor.ChildResult processResult = retryOutcome.childResult;
            if (processResult == null) {
                throw new IOException("HotSpot retry execution returned no child result");
            }
            if (retryOutcome.retryCount > 0 && resultCache != null && cacheKey != null) {
                cacheKey = HotSpotResultCache.keyFor(effectiveRequest,
                        runtime.r8Version, runtime.r8Jar, runtime.runtimeRelease,
                        runtime.runtimeSha256, runtime.abi);
            }
            if (processResult.exitCode != 0) {
                String output = processResult.output == null ? "" : processResult.output;
                boolean processTerminated = HotSpotRetryPolicy.isProcessTerminationExitCode(
                        processResult.exitCode);
                boolean outOfMemory = HotSpotRetryPolicy.isOutOfMemoryFailure(
                        processResult.exitCode, output);
                String category = outOfMemory ? BuildDiagnostics.OUT_OF_MEMORY
                        : processTerminated ? BuildDiagnostics.SERVICE_DIED
                        : BuildDiagnostics.COMPILER_ERROR;
                String message = "HotSpot R8 exited with code " + processResult.exitCode
                        + (processTerminated
                        ? " (possible external process termination; not classified as Java OOM)" : "")
                        + (output.isEmpty() ? "" : ":\n" + output);
                if (retryOutcome.retryCount > 0) {
                    message = "The one-worker retry after heap exhaustion at "
                            + retryOutcome.retryFromWorkerCount + " workers also failed.\n"
                            + message;
                }
                return externalFailure(category, message,
                        outOfMemory ? "java.lang.OutOfMemoryError" : "", heapBytes,
                        childPid, null, requestedWorkerCount, configuredWorkerCount);
            }

            if (!staging.getStagedMappingFile().isFile()) {
                throw new IOException("HotSpot R8 did not produce the staged mapping file");
            }
            if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                    requestedWorkerCount, configuredWorkerCount);
            List<File> publishedDexFiles = staging.publishDexOutput();
            published = true;
            List<String> dexPaths = dexPaths(publishedDexFiles);
            if (resultCache != null && cacheKey != null && !cancellationRequested.get()) {
                try {
                    String completedKey = HotSpotResultCache.keyFor(effectiveRequest,
                            runtime.r8Version,
                            runtime.r8Jar, runtime.runtimeRelease, runtime.runtimeSha256, runtime.abi);
                    if (cacheKey.equals(completedKey) && !cancellationRequested.get()) {
                        boolean cached = resultCache.store(cacheKey, staging.getOutputDirectory(),
                                new File(request.getMappingOutput()), cancellationRequested::get);
                        if (cached) notifyProgress(listener, "Stored complete R8 result in the experimental cache");
                    }
                } catch (IOException | RuntimeException cacheError) {
                    notifyProgress(listener, "Could not store the R8 result in the experimental cache");
                }
            }
            notifyProgress(listener, "HotSpot R8 published " + dexPaths.size() + " DEX file(s)");
            String successMessage = "R8 produced " + dexPaths.size()
                    + " DEX file(s) with HotSpot " + runtime.runtimeRelease;
            if (retryOutcome.retryCount > 0) {
                successMessage += " after a one-worker heap-pressure retry from "
                        + retryOutcome.retryFromWorkerCount + " workers";
            }
            BuildDiagnostics diagnostics = BuildDiagnostics.externalCompiler(
                    BuildDiagnostics.SUCCESS, "hotspot-r8", successMessage,
                    "", heapBytes, childPid).withWorkerConfiguration(requestedWorkerCount,
                    configuredWorkerCount);
            return CompilationResult.success(diagnostics, dexPaths);
        } catch (Throwable error) {
            BuildDiagnostics details = BuildDiagnostics.fromThrowable(error,
                    cancellationRequested.get());
            if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                    requestedWorkerCount, configuredWorkerCount);
            notifyProgress(listener, "HotSpot R8 failed: " + details.getCategory());
            return externalFailure(details.getCategory(), details.getMessage(),
                    details.getExceptionClass(), heapBytes, childPid, error,
                    requestedWorkerCount, configuredWorkerCount);
        } finally {
            activeRunner = null;
            try {
                if (published) staging.cleanupStaging();
                else staging.cleanupFailedOutputs();
            } catch (IOException ignored) {
            }
            if (runDirectory != null) deleteRecursively(runDirectory);
        }
    }

    private static List<String> buildArguments(CompilationRequest request,
            HotSpotRuntimeInstaller.RuntimeFiles runtime, CompilationFileStaging staging,
            File inlineRules, int heapMiB, boolean useSerialGc, File gcLogFile) {
        List<String> arguments = new ArrayList<>();
        arguments.add("-Xmx" + heapMiB + "m");
        if (useSerialGc) arguments.add("-XX:+UseSerialGC");
        arguments.add("-Xlog:gc=info,gc+heap=info:file=" + gcLogFile.getAbsolutePath()
                + ":uptime,level,tags");
        if (shouldEnableCompactObjectHeaders(runtime.runtimeRelease)) {
            arguments.add("-XX:+UseCompactObjectHeaders");
        }
        arguments.add("-cp");
        arguments.add(runtime.r8Jar.getAbsolutePath());
        arguments.add("com.android.tools.r8.R8");
        arguments.add("--release");
        arguments.add("--min-api");
        arguments.add(Integer.toString(request.getMinApi()));
        arguments.add("--thread-count");
        arguments.add(Integer.toString(Math.max(1, request.getWorkerCount())));
        arguments.add("--pg-conf");
        arguments.add(inlineRules.getAbsolutePath());
        for (String library : request.getLibraryFiles()) {
            arguments.add("--lib");
            arguments.add(library);
        }
        for (String configuration : request.getConfigFiles()) {
            arguments.add("--pg-conf");
            arguments.add(configuration);
        }
        arguments.add("--pg-map-output");
        arguments.add(staging.getStagedMappingFile().getAbsolutePath());
        arguments.add("--output");
        arguments.add(staging.getStagedOutputDirectory().getAbsolutePath());
        for (String input : request.getInputFiles()) arguments.add(input);
        return arguments;
    }

    static boolean shouldEnableCompactObjectHeaders(String runtimeRelease) {
        return runtimeRelease != null && runtimeRelease.startsWith("jdk-25.");
    }

    static boolean shouldUseSerialGc(long heapBytes) {
        return heapBytes == SERIAL_GC_MEASURED_HEAP_BYTES;
    }

    private static List<String> dexPaths(List<File> files) {
        List<String> paths = new ArrayList<>(files.size());
        for (File file : files) paths.add(file.getAbsolutePath());
        return paths;
    }

    private static CompilerInvocationMetrics createHotSpotMetrics(CompilationRequest request,
            HotSpotRuntimeInstaller.RuntimeFiles runtime, CompilationFileStaging staging,
            int requestedWorkers, Boolean cacheHit, int retryCount, long durationNanos,
            Integer childExitCode,
            long childHeapConfiguredBytes, String failureCategory, GcSummary gcSummary) {
        Integer outputDexCount = null;
        Long outputDexBytes = null;
        try {
            List<File> dexFiles = DexFileSet.listNamedDexFilesForMetrics(
                    staging.getStagedOutputDirectory());
            long totalBytes = 0;
            for (File dexFile : dexFiles) totalBytes += dexFile.length();
            outputDexCount = dexFiles.size();
            outputDexBytes = totalBytes;
        } catch (Throwable ignored) {
        }
        return new CompilerInvocationMetrics("hotspot-r8", durationNanos,
                request.getInputFiles().length,
                request.getProgramClassCount() >= 0 ? request.getProgramClassCount() : null,
                request.getLibraryFiles().length,
                outputDexCount, outputDexBytes, requestedWorkers, null, null, cacheHit, retryCount,
                childExitCode, durationNanos / 1_000_000L, runtime.r8Version,
                shouldEnableCompactObjectHeaders(runtime.runtimeRelease),
                runtime.runtimeRelease, childHeapConfiguredBytes, failureCategory,
                Math.max(1, request.getWorkerCount()),
                shouldUseSerialGc(childHeapConfiguredBytes) ? "Serial" : "G1",
                gcSummary == null || gcSummary.sampleCount == 0 ? null
                        : gcSummary.peakBeforeCollectionBytes,
                gcSummary == null || gcSummary.sampleCount == 0 ? null : gcSummary.sampleCount,
                gcSummary == null || gcSummary.sampleCount == 0 ? null : gcSummary.pauseMillis,
                gcSummary == null || gcSummary.sampleCount == 0 ? null : gcSummary.sampleCount);
    }

    static GcSummary readGcSummary(File gcLogFile) {
        if (gcLogFile == null || !gcLogFile.isFile()) return GcSummary.unavailable();
        int sampleCount = 0;
        long peakBeforeCollectionBytes = 0;
        long pauseMillis = 0;
        try {
            for (String line : Files.readAllLines(gcLogFile.toPath(), StandardCharsets.UTF_8)) {
                if (!line.contains("Pause")) continue;
                Matcher matcher = GC_PAUSE_PATTERN.matcher(line);
                if (!matcher.matches()) continue;
                long beforeBytes = parseJvmMemoryBytes(matcher.group(1));
                double pause = Double.parseDouble(matcher.group(4));
                if ("s".equals(matcher.group(5))) pause *= 1000d;
                sampleCount++;
                peakBeforeCollectionBytes = Math.max(peakBeforeCollectionBytes, beforeBytes);
                pauseMillis += Math.max(0, Math.round(pause));
            }
        } catch (IOException | NumberFormatException ignored) {
            return GcSummary.unavailable();
        }
        return new GcSummary(sampleCount, peakBeforeCollectionBytes, pauseMillis);
    }

    private static long parseJvmMemoryBytes(String value) {
        if (value == null || value.length() < 2) return 0;
        char unit = value.charAt(value.length() - 1);
        double amount = Double.parseDouble(value.substring(0, value.length() - 1));
        switch (unit) {
            case 'G': return (long) (amount * 1024d * 1024d * 1024d);
            case 'M': return (long) (amount * MIB);
            case 'K': return (long) (amount * 1024d);
            case 'B': return (long) amount;
            default: return 0;
        }
    }

    static final class GcSummary {
        final int sampleCount;
        final long peakBeforeCollectionBytes;
        final long pauseMillis;

        GcSummary(int sampleCount, long peakBeforeCollectionBytes, long pauseMillis) {
            this.sampleCount = sampleCount;
            this.peakBeforeCollectionBytes = peakBeforeCollectionBytes;
            this.pauseMillis = pauseMillis;
        }

        static GcSummary unavailable() {
            return new GcSummary(0, 0, 0);
        }
    }

    private static void notifyCompilerStarted(ProgressListener listener, String compiler) {
        if (listener == null) return;
        try {
            listener.onCompilerStarted(compiler);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyCompilerInvocation(ProgressListener listener,
            CompilerInvocationMetrics metrics) {
        if (listener == null) return;
        try {
            listener.onCompilerInvocation(metrics);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyProcessMemorySample(ProgressListener listener,
            HotSpotProcessRunner.MemorySample sample, long pssKb, String pssSource,
            long parentPssKb,
            long sampleCollectionNanos) {
        if (listener == null || sample == null) return;
        try {
            listener.onCompilerProcessMemorySample(sample.processId, sample.startTimeTicks,
                    sample.elapsedNanos, sample.rssBytes, pssKb, pssSource, parentPssKb,
                    sample.availableMemoryBytes, sampleCollectionNanos,
                    sample.unavailableReason);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyProcessMemorySampleCallback(ProgressListener listener,
            long callbackDurationNanos) {
        if (listener == null) return;
        try {
            listener.onCompilerProcessMemorySampleCallback(callbackDurationNanos);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyProcessExited(ProgressListener listener, long processId,
            long processStartTimeTicks, int exitCode) {
        if (listener == null) return;
        try {
            listener.onCompilerProcessExited(processId, processStartTimeTicks, exitCode);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyCacheLookup(ProgressListener listener, Boolean hit,
            long preparationNanos, long lookupNanos, long unreusedProcessingNanos,
            Boolean invalidated) {
        if (listener == null) return;
        try {
            listener.onCacheLookup(hit, preparationNanos, lookupNanos,
                    unreusedProcessingNanos, invalidated);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void cancel() {
        cancellationRequested.set(true);
        HotSpotProcessRunner runner = activeRunner;
        if (runner != null) runner.cancel();
    }

    private static CompilationResult cancelled(long heapBytes, int childPid,
            int requestedWorkerCount, int configuredWorkerCount) {
        return CompilationResult.failure(BuildDiagnostics.externalCompiler(
                BuildDiagnostics.CANCELLED, "hotspot-r8", "HotSpot R8 compilation cancelled",
                "java.util.concurrent.CancellationException", heapBytes, childPid)
                .withWorkerConfiguration(requestedWorkerCount, configuredWorkerCount), null);
    }

    private static CompilationResult externalFailure(String category, String message,
            String exceptionClass, long heapBytes, int childPid, Throwable failure,
            int requestedWorkerCount, int configuredWorkerCount) {
        return CompilationResult.failure(BuildDiagnostics.externalCompiler(category, "hotspot-r8",
                message, exceptionClass, heapBytes, childPid)
                .withWorkerConfiguration(requestedWorkerCount, configuredWorkerCount), failure);
    }

    private static CompilationResult failure(BuildDiagnostics diagnostics, Throwable failure) {
        return CompilationResult.failure(diagnostics, failure);
    }

    private static void notifyProgress(ProgressListener listener, String message) {
        if (listener == null) return;
        try {
            listener.onProgress(message);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
        }
    }
}