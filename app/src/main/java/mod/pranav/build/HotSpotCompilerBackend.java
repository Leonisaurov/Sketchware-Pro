package mod.pranav.build;

import android.content.Context;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import mod.pranav.hotspot.HotSpotProcessRunner;
import mod.pranav.hotspot.HotSpotRuntimeInstaller;

public final class HotSpotCompilerBackend implements CompilerBackend {
    private static final long PROCESS_TIMEOUT_MINUTES = 30;
    private static final long MIB = 1024L * 1024L;
    private static final long RESULT_CACHE_MAX_BYTES = 128L * MIB;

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
        long heapBytes = -1;
        int childPid = -1;
        int requestedWorkerCount = Math.max(1, request.getWorkerCount());
        int effectiveWorkerCount = -1;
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
                    requestedWorkerCount, effectiveWorkerCount);

            budget = BuildMemoryBudgetManager.estimateHotSpot(
                    context, configuredHeapBytes, "arm64-v8a".equals(runtime.abi)
                            || "x86_64".equals(runtime.abi));
            heapBytes = budget.recommendedHeapCeilingBytes / MIB * MIB;
            effectiveWorkerCount = BuildMemoryBudgetPolicy.limitWorkers(
                    requestedWorkerCount, budget.recommendedWorkers);
            effectiveRequest = request.withWorkerCount(effectiveWorkerCount);
            notifyProgress(listener, "HotSpot memory budget: Xmx=" + heapBytes / MIB
                    + " MiB, workers=" + effectiveWorkerCount + "/" + requestedWorkerCount
                    + " requested, available=" + budget.availableMemoryBytes
                    + " bytes, pressure=" + budget.pressure);

            staging.prepare();
            boolean cacheHit = false;
            if (pro.sketchware.BuildConfig.HOTSPOT_RESULT_CACHE_ENABLED) {
                resultCache = new HotSpotResultCache(
                        new File(context.getCacheDir(), "hotspot-r8-results-v1"),
                        RESULT_CACHE_MAX_BYTES);
                try {
                    cacheKey = HotSpotResultCache.keyFor(effectiveRequest,
                            runtime.r8Version, runtime.r8Jar,
                            runtime.runtimeRelease, runtime.runtimeSha256, runtime.abi);
                    cacheHit = resultCache.restore(cacheKey, staging.getStagedOutputDirectory(),
                            staging.getStagedMappingFile());
                } catch (IOException | RuntimeException cacheError) {
                    cacheKey = null;
                    notifyProgress(listener, "HotSpot R8 result cache unavailable; compiling normally");
                }
            }
            if (cacheHit) {
                if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                        requestedWorkerCount, effectiveWorkerCount);
                staging.publish();
                published = true;
                List<String> dexPaths = dexPaths(staging.getOutputDirectory());
                if (dexPaths.isEmpty()) {
                    throw new IOException("HotSpot R8 cache published no DEX files");
                }
                notifyProgress(listener, "HotSpot R8 cache hit: published " + dexPaths.size()
                        + " DEX file(s)");
                BuildDiagnostics diagnostics = BuildDiagnostics.externalCompiler(
                        BuildDiagnostics.SUCCESS, "hotspot-r8-cache", "Reused a complete cached R8 result",
                        "", -1, -1).withWorkerCounts(requestedWorkerCount,
                        effectiveWorkerCount);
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
                        effectiveWorkerCount);
            }
            int heapMiB = (int) Math.min(Integer.MAX_VALUE, heapBytes / MIB);

            runDirectory = new File(new File(runtime.workspace, "runs"), UUID.randomUUID().toString());
            if (!runDirectory.mkdirs()) throw new IOException("Could not create HotSpot R8 work directory");
            File inlineRules = new File(runDirectory, "sketchware-inline-rules.pro");
            Files.write(inlineRules.toPath(), String.join("\n", request.getRules())
                    .getBytes(StandardCharsets.UTF_8));

            HotSpotRuntimeInstaller.RuntimeFiles compilationRuntime = runtime;
            File compilationRunDirectory = runDirectory;
            int[] attemptsStarted = {0};
            HotSpotRetryExecutor.Outcome retryOutcome = HotSpotRetryExecutor.execute(
                    effectiveRequest, staging, cancellationRequested::get, currentRequest -> {
                        List<String> arguments = buildArguments(currentRequest, compilationRuntime,
                                staging, inlineRules, heapMiB);
                        notifyProgress(listener, "Running R8 " + compilationRuntime.r8Version
                                + (attemptsStarted[0] > 0
                                ? " with the one-worker heap-pressure retry" : "")
                                + " in the HotSpot child process");
                        HotSpotProcessRunner runner = new HotSpotProcessRunner();
                        activeRunner = runner;
                        if (cancellationRequested.get()) runner.cancel();
                        HotSpotProcessRunner.Result processResult = runner.run(
                                compilationRuntime, arguments, compilationRunDirectory,
                                PROCESS_TIMEOUT_MINUTES,
                                new HotSpotProcessRunner.Listener() {
                                    @Override
                                    public void onProgress(String message) {
                                        notifyProgress(listener, message);
                                    }

                                    @Override
                                    public void onChildStarted(long pid) {
                                        notifyProgress(listener, "R8 HotSpot PID=" + pid);
                                    }
                                });
                        attemptsStarted[0]++;
                        return new HotSpotRetryExecutor.ChildResult(processResult.exitCode,
                                processResult.processId, processResult.cancelled,
                                processResult.output);
                    }, retryFromWorkerCount -> notifyProgress(listener,
                            "Retrying R8 once with one worker after Java heap exhaustion at "
                                    + retryFromWorkerCount + " workers"));
            effectiveRequest = retryOutcome.request;
            effectiveWorkerCount = effectiveRequest.getWorkerCount();
            if (retryOutcome.childResult != null) {
                childPid = retryOutcome.childResult.processId > Integer.MAX_VALUE
                        ? -1 : (int) retryOutcome.childResult.processId;
            }
            if (retryOutcome.cancelled || cancellationRequested.get()) {
                return cancelled(heapBytes, childPid, requestedWorkerCount,
                        effectiveWorkerCount);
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
                        childPid, null, requestedWorkerCount, effectiveWorkerCount);
            }

            List<String> stagedDexPaths = dexPaths(staging.getStagedOutputDirectory());
            if (stagedDexPaths.isEmpty()) {
                throw new IOException("HotSpot R8 exited successfully without producing DEX files");
            }
            if (!staging.getStagedMappingFile().isFile()) {
                throw new IOException("HotSpot R8 did not produce the staged mapping file");
            }
            if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                    requestedWorkerCount, effectiveWorkerCount);
            List<String> dexPaths = new ArrayList<>(stagedDexPaths.size());
            for (String stagedDexPath : stagedDexPaths) {
                dexPaths.add(new File(staging.getOutputDirectory(),
                        new File(stagedDexPath).getName()).getAbsolutePath());
            }
            staging.publish();
            published = true;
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
                    "", heapBytes, childPid).withWorkerCounts(requestedWorkerCount,
                    effectiveWorkerCount);
            return CompilationResult.success(diagnostics, dexPaths);
        } catch (Throwable error) {
            BuildDiagnostics details = BuildDiagnostics.fromThrowable(error,
                    cancellationRequested.get());
            if (cancellationRequested.get()) return cancelled(heapBytes, childPid,
                    requestedWorkerCount, effectiveWorkerCount);
            notifyProgress(listener, "HotSpot R8 failed: " + details.getCategory());
            return externalFailure(details.getCategory(), details.getMessage(),
                    details.getExceptionClass(), heapBytes, childPid, error,
                    requestedWorkerCount, effectiveWorkerCount);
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
            File inlineRules, int heapMiB) {
        List<String> arguments = new ArrayList<>();
        arguments.add("-Xmx" + heapMiB + "m");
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

    private static List<String> dexPaths(File directory) {
        File[] files = directory.listFiles(file -> file.isFile() && file.getName().endsWith(".dex"));
        if (files == null) return new ArrayList<>();
        java.util.Arrays.sort(files, java.util.Comparator.comparing(File::getName));
        List<String> paths = new ArrayList<>(files.length);
        for (File file : files) paths.add(file.getAbsolutePath());
        return paths;
    }

    @Override
    public void cancel() {
        cancellationRequested.set(true);
        HotSpotProcessRunner runner = activeRunner;
        if (runner != null) runner.cancel();
    }

    private static CompilationResult cancelled(long heapBytes, int childPid,
            int requestedWorkerCount, int effectiveWorkerCount) {
        return CompilationResult.failure(BuildDiagnostics.externalCompiler(
                BuildDiagnostics.CANCELLED, "hotspot-r8", "HotSpot R8 compilation cancelled",
                "java.util.concurrent.CancellationException", heapBytes, childPid)
                .withWorkerCounts(requestedWorkerCount, effectiveWorkerCount), null);
    }

    private static CompilationResult externalFailure(String category, String message,
            String exceptionClass, long heapBytes, int childPid, Throwable failure,
            int requestedWorkerCount, int effectiveWorkerCount) {
        return CompilationResult.failure(BuildDiagnostics.externalCompiler(category, "hotspot-r8",
                message, exceptionClass, heapBytes, childPid)
                .withWorkerCounts(requestedWorkerCount, effectiveWorkerCount), failure);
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