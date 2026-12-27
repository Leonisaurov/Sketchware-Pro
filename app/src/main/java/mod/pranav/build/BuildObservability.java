package mod.pranav.build;

import android.os.Debug;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Best-effort, path-free JSON measurements for one Sketchware build. */
public final class BuildObservability {
    public static final int SCHEMA_VERSION = 1;
    private static final Gson GSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    private static final long UNAVAILABLE = -1;
    private static final long MEMORY_SAMPLE_INTERVAL_MILLIS = 1_000;
    private static final Object MEMORY_SAMPLER_LOCK = new Object();
    private static final Set<BuildObservability> ACTIVE_MEMORY_SAMPLERS =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static final ScheduledThreadPoolExecutor MEMORY_SAMPLER_EXECUTOR =
            new ScheduledThreadPoolExecutor(1, runnable -> {
                Thread thread = new Thread(runnable, "sketchware-memory-sampler");
                thread.setDaemon(true);
                return thread;
            });
    private static ScheduledFuture<?> memorySamplerTask;

    static {
        MEMORY_SAMPLER_EXECUTOR.setRemoveOnCancelPolicy(true);
        MEMORY_SAMPLER_EXECUTOR.setKeepAliveTime(5, TimeUnit.SECONDS);
        MEMORY_SAMPLER_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private final String buildId = UUID.randomUUID().toString();
    private final long startedNanos = System.nanoTime();
    private final File outputFile;
    private final File temporaryFile;
    private final JsonObject record = new JsonObject();
    private final JsonObject phases = new JsonObject();
    private final JsonObject memory = new JsonObject();
    private final JsonObject workerMetrics = new JsonObject();
    private final JsonObject dependencies = new JsonObject();
    private final JsonObject cache = new JsonObject();
    private final JsonObject transaction = new JsonObject();
    private final JsonObject dexInventory = new JsonObject();
    private final JsonObject apkInventory = new JsonObject();
    private final JsonArray compilerInvocations = new JsonArray();
    private final JsonArray memorySamples = new JsonArray();
    private final JsonArray childMemorySamples = new JsonArray();
    private final JsonArray childProcessIdentities = new JsonArray();
    private final JsonArray childProcessLifecycleEvents = new JsonArray();
    private final JsonArray memoryBudgetDecisions = new JsonArray();
    private final JsonArray dexFiles = new JsonArray();
    private final JsonArray packagedDexFiles = new JsonArray();
    private final Map<String, Long> gcStart = new HashMap<>();
    private String lastMemoryBoundary = "unknown";
    private boolean memorySamplingStarted;
    private boolean memorySamplingActive;
    private long maxObservedBoundaryRssBytes = UNAVAILABLE;
    private long maxObservedBoundaryHeapBytes = UNAVAILABLE;
    private long maxObservedBoundaryPssKb = UNAVAILABLE;
    private long maxSampledChildRssBytes = UNAVAILABLE;
    private long maxSampledChildPssKb = UNAVAILABLE;
    private long maxSampledProcessTreePssKb = UNAVAILABLE;
    private long minSampledAvailableMemoryBytes = UNAVAILABLE;
    private String lastChildProcessIdentity;
    private int cacheHits;
    private int cacheMisses;
    private int reusedResults;
    private int cacheInvalidations;
    private int unknownCacheOutcomes;
    private int unknownInvalidationOutcomes;
    private int outputWriteFailures;

    public BuildObservability(File outputDirectory) {
        outputFile = outputDirectory == null ? null : new File(outputDirectory, buildId + ".json");
        temporaryFile = outputFile == null ? null : new File(outputDirectory,
                buildId + ".json.tmp");
        record.addProperty("schemaVersion", SCHEMA_VERSION);
        record.addProperty("buildIdentifier", buildId);
        record.addProperty("projectClassification", "unclassified");
        record.addProperty("backend", "unknown");
        record.add("toolchainVersions", new JsonObject());
        JsonObject result = new JsonObject();
        result.addProperty("status", "running");
        result.add("failureCategory", JsonNull.INSTANCE);
        record.add("buildResult", result);

        phases.add("totalBuildDurationNanos", JsonNull.INSTANCE);
        for (String phase : new String[]{"buildPreparation", "dependencyResolution",
                "inputPreparation", "dexStaging", "artifactValidation", "publication",
                "resourceCompilation", "javaCompilation", "dexMerging", "apkPackaging",
                "aabPackaging", "aabModulePreparation", "kotlinCompilation", "zipalign",
                "signing", "artifactInventory"}) {
            phases.add(phase + "Nanos", JsonNull.INSTANCE);
        }
        phases.add("compilerInvocations", compilerInvocations);
        record.add("phaseTimings", phases);
        record.add("compilerInvocationCounts", new JsonObject());

        JsonObject parent = new JsonObject();
        parent.addProperty("role", "parent_application_process");
        parent.add("rssBytes", JsonNull.INSTANCE);
        parent.add("pssKb", JsonNull.INSTANCE);
        parent.add("heapUsedBytes", JsonNull.INSTANCE);
        parent.add("heapMaxBytes", JsonNull.INSTANCE);
        parent.add("maxObservedBoundaryRssBytes", JsonNull.INSTANCE);
        parent.add("maxObservedBoundaryHeapUsedBytes", JsonNull.INSTANCE);
        parent.add("maxObservedBoundaryPssKb", JsonNull.INSTANCE);
        parent.add("samples", memorySamples);
        memory.add("parentProcess", parent);
        JsonObject child = new JsonObject();
        child.addProperty("role", "child_compiler_process");
        child.add("rssBytes", JsonNull.INSTANCE);
        child.add("pssKb", JsonNull.INSTANCE);
        child.add("heapUsedBytes", JsonNull.INSTANCE);
        child.add("maxObservedBoundaryRssBytes", JsonNull.INSTANCE);
        child.add("maxObservedBoundaryHeapUsedBytes", JsonNull.INSTANCE);
        child.addProperty("samplingMode", "one_second_sampled_maximum");
        child.addProperty("samplingIntervalMillis", 1000);
        child.addProperty("pssAccounting", "parent plus child PSS; shared memory proportionally apportioned");
        child.addProperty("rssAccounting", "per process only; RSS values are not summed");
        child.addProperty("processIdentitySource", "/proc/<pid>/stat starttime");
        child.addProperty("sampleCount", 0);
        child.add("processIdentities", childProcessIdentities);
        child.add("processLifecycleEvents", childProcessLifecycleEvents);
        child.add("samples", childMemorySamples);
        child.add("maxSampledRssBytes", JsonNull.INSTANCE);
        child.add("maxSampledPssKb", JsonNull.INSTANCE);
        child.add("maxSampledProcessTreePssKb", JsonNull.INSTANCE);
        child.add("minSampledAvailableMemoryBytes", JsonNull.INSTANCE);
        JsonObject samplingOverhead = new JsonObject();
        samplingOverhead.addProperty("measurementMode",
                "observed_proc_collection_and_parent_callback_duration");
        samplingOverhead.addProperty("sampleCollectionCount", 0);
        samplingOverhead.addProperty("sampleCollectionNanosTotal", 0L);
        samplingOverhead.add("sampleCollectionNanosMax", JsonNull.INSTANCE);
        samplingOverhead.addProperty("callbackCount", 0);
        samplingOverhead.addProperty("callbackNanosTotal", 0L);
        samplingOverhead.add("callbackNanosMax", JsonNull.INSTANCE);
        child.add("samplingOverhead", samplingOverhead);
        child.add("nativeMemoryBytes", JsonNull.INSTANCE);
        child.addProperty("nativeMemoryAvailability", "not separately measurable by proc sampling");
        JsonObject hotspotGc = new JsonObject();
        hotspotGc.addProperty("samplingMode", "garbage_collection_events_not_continuous");
        hotspotGc.add("collectionCount", JsonNull.INSTANCE);
        hotspotGc.add("pauseTimeMillis", JsonNull.INSTANCE);
        hotspotGc.add("heapEventSampleCount", JsonNull.INSTANCE);
        hotspotGc.add("maxPreCollectionHeapBytes", JsonNull.INSTANCE);
        hotspotGc.addProperty("availability", "awaiting_child_GC_log");
        child.add("hotspotGc", hotspotGc);
        memory.add("childCompilerProcess", child);
        JsonObject gc = new JsonObject();
        gc.add("countDelta", JsonNull.INSTANCE);
        gc.add("timeMsDelta", JsonNull.INSTANCE);
        gc.addProperty("availability", "Android ART runtime statistics when exposed");
        memory.add("gc", gc);
        JsonObject periodicSampling = new JsonObject();
        periodicSampling.addProperty("mode", "sampled_maximum");
        periodicSampling.addProperty("intervalMillis", MEMORY_SAMPLE_INTERVAL_MILLIS);
        periodicSampling.addProperty("scope", "active_project_build");
        periodicSampling.addProperty("sampleCount", 0);
        periodicSampling.addProperty("samplingStarted", false);
        periodicSampling.addProperty("samplingComplete", false);
        periodicSampling.add("maxSampledRssBytes", JsonNull.INSTANCE);
        periodicSampling.add("maxSampledPssKb", JsonNull.INSTANCE);
        periodicSampling.add("maxSampledHeapUsedBytes", JsonNull.INSTANCE);
        periodicSampling.add("maxSampledNativeHeapAllocatedBytes", JsonNull.INSTANCE);
        periodicSampling.add("firstSampleElapsedNanos", JsonNull.INSTANCE);
        periodicSampling.add("lastSampleElapsedNanos", JsonNull.INSTANCE);
        periodicSampling.add("lastObservedBoundary", JsonNull.INSTANCE);
        memory.add("periodicSampling", periodicSampling);
        memory.add("budgetDecisions", memoryBudgetDecisions);
        record.add("memory", memory);

        workerMetrics.add("requested", JsonNull.INSTANCE);
        workerMetrics.add("effectiveConfiguration", JsonNull.INSTANCE);
        workerMetrics.add("configuredWorkers", JsonNull.INSTANCE);
        workerMetrics.add("configurationForCompiler", JsonNull.INSTANCE);
        workerMetrics.add("observedMaximumConcurrentWorkers", JsonNull.INSTANCE);
        workerMetrics.add("observedForCompiler", JsonNull.INSTANCE);
        record.add("workers", workerMetrics);

        dependencies.add("programInputCount", JsonNull.INSTANCE);
        dependencies.add("programClassCount", JsonNull.INSTANCE);
        dependencies.add("dependencyCount", JsonNull.INSTANCE);
        dependencies.add("uniqueDependencyPathCount", JsonNull.INSTANCE);
        dependencies.add("duplicateDependencyPathCount", JsonNull.INSTANCE);
        dependencies.add("dependencyPathInspectionNanos", JsonNull.INSTANCE);
        dependencies.add("measuredForCompiler", JsonNull.INSTANCE);
        dependencies.add("unreusedInputProcessingNanos", JsonNull.INSTANCE);
        record.add("dependencyStatistics", dependencies);

        cache.add("hits", JsonNull.INSTANCE);
        cache.add("misses", JsonNull.INSTANCE);
        cache.add("reuseCount", JsonNull.INSTANCE);
        cache.add("invalidationEvents", JsonNull.INSTANCE);
        cache.add("unknownLookupOutcomes", JsonNull.INSTANCE);
        cache.add("unknownInvalidationOutcomes", JsonNull.INSTANCE);
        cache.add("preparationNanos", JsonNull.INSTANCE);
        cache.add("lookupNanos", JsonNull.INSTANCE);
        cache.add("cacheMissCompilerInvocationNanos", JsonNull.INSTANCE);
        cache.add("unreusedInputProcessingNanos", JsonNull.INSTANCE);
        record.add("cacheStatistics", cache);

        for (String metric : new String[]{"lockAcquisitionNanos", "lockWaitNanos",
                "snapshotCreationNanos", "journalOperationNanos", "manifestPreparationNanos",
                "commitNanos", "recoveryNanos", "readerWaitNanos",
                "artifactPublicationNanos"}) {
            transaction.add(metric, JsonNull.INSTANCE);
        }
        record.add("transactionTimings", transaction);

        dexInventory.add("count", JsonNull.INSTANCE);
        dexInventory.add("totalBytes", JsonNull.INSTANCE);
        dexInventory.add("sha256", JsonNull.INSTANCE);
        dexInventory.add("files", dexFiles);
        record.add("dexInventory", dexInventory);
        record.add("publishedArtifactHashes", new JsonArray());
        apkInventory.add("format", JsonNull.INSTANCE);
        apkInventory.add("sizeBytes", JsonNull.INSTANCE);
        apkInventory.add("sha256", JsonNull.INSTANCE);
        apkInventory.add("dexCount", JsonNull.INSTANCE);
        apkInventory.add("dexBytes", JsonNull.INSTANCE);
        apkInventory.add("dexEntries", packagedDexFiles);
        record.add("apkAabInventory", apkInventory);
        record.add("retryInformation", new JsonObject());
        record.addProperty("instrumentationOutputWriteFailures", 0);
    }

    public String getBuildId() {
        return buildId;
    }

    public File getOutputFile() {
        return outputFile;
    }

    public synchronized boolean isSuccessful() {
        return "success".equals(record.getAsJsonObject("buildResult")
                .get("status").getAsString());
    }

    public synchronized void setBackend(String backend) {
        record.addProperty("backend", safeValue(backend));
    }

    public static boolean shouldRecordD8Fallback(String compiler, boolean shrinkerSkipped) {
        return "d8-class-compilation".equals(compiler) && shrinkerSkipped;
    }

    public synchronized void setProjectClassification(String classification) {
        record.addProperty("projectClassification", safeValue(classification));
    }

    public synchronized void setToolchainVersion(String tool, String version) {
        record.getAsJsonObject("toolchainVersions").addProperty(tool, safeValue(version));
    }

    public synchronized void recordPhase(String phase, long durationNanos) {
        String key = phase + "Nanos";
        JsonElement current = phases.get(key);
        long previous = current == null || current.isJsonNull() ? 0 : current.getAsLong();
        phases.addProperty(key, Math.max(0, previous + durationNanos));
    }

    public synchronized void recordDependencyStatistics(Integer programInputCount,
            Integer programClassCount, Integer dependencyCount) {
        putNullable(dependencies, "programInputCount", programInputCount);
        putNullable(dependencies, "programClassCount", programClassCount);
        putNullable(dependencies, "dependencyCount", dependencyCount);
    }

    public synchronized void recordDependencyPathStatistics(String[] paths) {
        long inspectionStartedNanos = System.nanoTime();
        Set<String> uniquePaths = new HashSet<>();
        int pathCount = 0;
        if (paths != null) {
            for (String path : paths) {
                if (path == null) continue;
                pathCount++;
                uniquePaths.add(new File(path).getAbsoluteFile().toPath().normalize().toString());
            }
        }
        dependencies.addProperty("uniqueDependencyPathCount", uniquePaths.size());
        dependencies.addProperty("duplicateDependencyPathCount",
                Math.max(0, pathCount - uniquePaths.size()));
        dependencies.addProperty("dependencyPathInspectionNanos",
                Math.max(0, System.nanoTime() - inspectionStartedNanos));
    }

    public synchronized void recordWorkerConfiguration(String compiler, Integer requested,
            Integer effective, Integer configured, Integer observedMaximumConcurrent) {
        if (requested != null || effective != null || configured != null) {
            String compilerName = safeValue(compiler);
            JsonElement currentCompiler = workerMetrics.get("configurationForCompiler");
            if (currentCompiler == null || currentCompiler.isJsonNull()
                    || !compilerName.equals(currentCompiler.getAsString())) {
                workerMetrics.add("requested", JsonNull.INSTANCE);
                workerMetrics.add("effectiveConfiguration", JsonNull.INSTANCE);
                workerMetrics.add("configuredWorkers", JsonNull.INSTANCE);
            }
            workerMetrics.addProperty("configurationForCompiler", compilerName);
        }
        if (requested != null) putNullable(workerMetrics, "requested", requested);
        if (effective != null) putNullable(workerMetrics, "effectiveConfiguration", effective);
        if (configured != null) putNullable(workerMetrics, "configuredWorkers", configured);
        if (observedMaximumConcurrent != null) {
            JsonElement current = workerMetrics.get("observedMaximumConcurrentWorkers");
            int previous = current == null || current.isJsonNull() ? 0 : current.getAsInt();
            if (current == null || current.isJsonNull()
                    || observedMaximumConcurrent > previous) {
                workerMetrics.addProperty("observedMaximumConcurrentWorkers",
                        observedMaximumConcurrent);
                workerMetrics.addProperty("observedForCompiler", safeValue(compiler));
            }
        }
    }

    public synchronized void recordCompilerInvocation(String compiler, long durationNanos,
            Integer programInputCount, Integer programClassCount, Integer dependencyCount,
            Integer outputDexCount, Long outputDexBytes, Integer requestedWorkers,
            Integer effectiveWorkers, Integer configuredWorkers,
            Integer observedMaximumConcurrentWorkers,
            Boolean cacheHit, Integer retryCount, Integer childExitCode,
            Long childElapsedMillis, String compilerVersion, Boolean compactHeadersConfigured,
            Long childHeapConfiguredBytes, String failureCategory) {
        JsonObject invocation = new JsonObject();
        invocation.addProperty("compiler", safeValue(compiler));
        invocation.addProperty("durationNanos", Math.max(0, durationNanos));
        putNullable(invocation, "programInputCount", programInputCount);
        putNullable(invocation, "programClassCount", programClassCount);
        putNullable(invocation, "dependencyCount", dependencyCount);
        putNullable(invocation, "outputDexCount", outputDexCount);
        putNullable(invocation, "outputDexBytes", outputDexBytes);
        putNullable(invocation, "requestedWorkers", requestedWorkers);
        putNullable(invocation, "effectiveWorkers", effectiveWorkers);
        putNullable(invocation, "configuredWorkers", configuredWorkers);
        putNullable(invocation, "observedMaximumConcurrentWorkers",
                observedMaximumConcurrentWorkers);
        putNullable(invocation, "cacheHit", cacheHit);
        putNullable(invocation, "retryCount", retryCount);
        putNullable(invocation, "childExitCode", childExitCode);
        putNullable(invocation, "childElapsedMillis", childElapsedMillis);
        putNullable(invocation, "compilerVersion", compilerVersion);
        putNullable(invocation, "compactHeadersConfigured", compactHeadersConfigured);
        putNullable(invocation, "childHeapConfiguredBytes", childHeapConfiguredBytes);
        putNullable(invocation, "failureCategory", failureCategory);
        compilerInvocations.add(invocation);
        if (failureCategory != null) {
            putNullable(record.getAsJsonObject("retryInformation"),
                    "lastCompilerFailureCategory", failureCategory);
        }
        String normalizedCompiler = safeValue(compiler).toLowerCase(java.util.Locale.ROOT);
        if (!normalizedCompiler.contains("dex-merge")) {
            recordDependencyStatistics(programInputCount, programClassCount, dependencyCount);
            dependencies.addProperty("measuredForCompiler", safeValue(compiler));
        }
        String countKey = normalizedCompiler.startsWith("d8") ? "d8"
                : normalizedCompiler.startsWith("hotspot") ? "hotspotR8"
                : normalizedCompiler.startsWith("r8") ? "r8" : normalizedCompiler;
        JsonObject invocationCounts = record.getAsJsonObject("compilerInvocationCounts");
        int invocationCount = invocationCounts.has(countKey)
                ? invocationCounts.get(countKey).getAsInt() : 0;
        invocationCounts.addProperty(countKey, invocationCount + 1);
        if ("unknown".equals(record.get("backend").getAsString())) {
            record.addProperty("backend", countKey.equals("hotspotR8") ? "hotspot"
                    : countKey.equals("r8") ? "r8" : countKey.equals("d8") ? "d8" : "unknown");
        }
        recordWorkerConfiguration(compiler, requestedWorkers, effectiveWorkers,
                configuredWorkers, observedMaximumConcurrentWorkers);
    }

    public synchronized void recordCompilerInvocation(CompilerInvocationMetrics metrics) {
        if (metrics == null) return;
        recordCompilerInvocation(metrics.compiler, metrics.durationNanos,
                metrics.programInputCount, metrics.programClassCount, metrics.dependencyCount,
                metrics.outputDexCount, metrics.outputDexBytes, metrics.requestedWorkers,
                metrics.effectiveWorkers, metrics.configuredWorkers,
                metrics.observedMaximumConcurrentWorkers,
                metrics.cacheHit, metrics.retryCount, metrics.childExitCode,
                metrics.childElapsedMillis, metrics.compilerVersion,
                metrics.compactHeadersConfigured, metrics.childHeapConfiguredBytes,
                metrics.failureCategory);
        if (metrics.garbageCollectorConfigured != null && compilerInvocations.size() > 0) {
            compilerInvocations.get(compilerInvocations.size() - 1).getAsJsonObject()
                    .addProperty("jvmGarbageCollectorConfigured",
                            metrics.garbageCollectorConfigured);
        }
        if (compilerInvocations.size() > 0) {
            JsonObject invocation = compilerInvocations.get(compilerInvocations.size() - 1)
                    .getAsJsonObject();
            putNullable(invocation, "childHeapPeakObservedBytes",
                    metrics.childHeapPeakObservedBytes);
            putNullable(invocation, "childGcCount", metrics.childGcCount);
            putNullable(invocation, "childGcPauseMillis", metrics.childGcPauseMillis);
            putNullable(invocation, "childHeapSampleCount", metrics.childHeapSampleCount);
        }
        if (metrics.compiler != null && metrics.compiler.startsWith("hotspot")) {
            JsonObject childGc = memory.getAsJsonObject("childCompilerProcess")
                    .getAsJsonObject("hotspotGc");
            if (metrics.childGcCount == null) {
                childGc.addProperty("availability", "GC_log_unavailable_or_no_events_observed");
            } else {
                childGc.addProperty("availability", "GC_event_samples_not_continuous");
                addToNullableLong(childGc, "collectionCount", metrics.childGcCount);
                addToNullableLong(childGc, "pauseTimeMillis", metrics.childGcPauseMillis);
                addToNullableLong(childGc, "heapEventSampleCount", metrics.childHeapSampleCount);
                updateSampledMaximum(childGc, "maxPreCollectionHeapBytes",
                        metrics.childHeapPeakObservedBytes == null
                                ? UNAVAILABLE : metrics.childHeapPeakObservedBytes);
            }
        }
        if (metrics.compilerVersion != null) {
            if (metrics.compiler != null && metrics.compiler.startsWith("d8")) {
                record.getAsJsonObject("toolchainVersions").addProperty(
                        "d8", metrics.compilerVersion);
            } else {
                record.getAsJsonObject("toolchainVersions").addProperty(
                        "r8", metrics.compilerVersion);
            }
        }
        if (metrics.compiler != null && metrics.compiler.startsWith("hotspot")) {
            JsonObject versions = record.getAsJsonObject("toolchainVersions");
            putNullable(versions, "hotspotJdk", metrics.runtimeVersion);
            JsonObject retry = record.getAsJsonObject("retryInformation");
            if (metrics.retryCount != null) {
                int currentRetries = retry.has("retryCount")
                        ? retry.get("retryCount").getAsInt() : 0;
                retry.addProperty("retryCount", Math.max(currentRetries, metrics.retryCount));
            }
            putNullable(retry, "lastChildExitCode", metrics.childExitCode);
            putNullable(retry, "runtimeVersion", metrics.runtimeVersion);
            putNullable(retry, "compactHeadersConfigured", metrics.compactHeadersConfigured);
            retry.add("compactHeadersActuallyActive", JsonNull.INSTANCE);
            if (Boolean.FALSE.equals(metrics.cacheHit)) {
                addDuration(cache, "cacheMissCompilerInvocationNanos", metrics.durationNanos);
            }
        }
    }

    public synchronized void recordCacheLookup(Boolean hit, long preparationNanos,
            long lookupNanos, long unreusedProcessingNanos, Boolean invalidated) {
        if (Boolean.TRUE.equals(hit)) {
            cacheHits++;
            reusedResults++;
        } else if (Boolean.FALSE.equals(hit)) {
            cacheMisses++;
        } else {
            unknownCacheOutcomes++;
        }
        if (Boolean.TRUE.equals(invalidated)) cacheInvalidations++;
        if (hit != null) {
            cache.addProperty("hits", cacheHits);
            cache.addProperty("misses", cacheMisses);
            cache.addProperty("reuseCount", reusedResults);
        } else {
            cache.addProperty("unknownLookupOutcomes", unknownCacheOutcomes);
        }
        if (invalidated != null) {
            cache.addProperty("invalidationEvents", cacheInvalidations);
        } else {
            unknownInvalidationOutcomes++;
            cache.addProperty("unknownInvalidationOutcomes", unknownInvalidationOutcomes);
        }
        addDuration(cache, "preparationNanos", preparationNanos);
        addDuration(cache, "lookupNanos", lookupNanos);
        if (unreusedProcessingNanos >= 0) {
            addDuration(cache, "unreusedInputProcessingNanos", unreusedProcessingNanos);
            addDuration(dependencies, "unreusedInputProcessingNanos",
                    unreusedProcessingNanos);
        }
    }

    public synchronized void recordTransactionMetric(String metric, long durationNanos) {
        if ("readerWaitNanos".equals(metric) && transaction.get(metric).isJsonNull()) {
            transaction.addProperty(metric, 0L);
        }
        addDuration(transaction, metric, durationNanos);
    }

    public synchronized void recordMemoryBudgetDecision(String stage,
            BuildMemoryBudgetPolicy.Budget budget) {
        if (budget == null) return;
        JsonObject decision = new JsonObject();
        decision.addProperty("stage", safeValue(stage));
        decision.addProperty("elapsedNanos", Math.max(0, System.nanoTime() - startedNanos));
        decision.addProperty("compilerRuntime", budget.compilerRuntime.name());
        decision.addProperty("pressure", budget.pressure.name());
        decision.addProperty("limitingFactor", budget.limitingFactor.name());
        decision.addProperty("totalMemoryBytes", budget.totalMemoryBytes);
        decision.addProperty("availableMemoryBytes", budget.availableMemoryBytes);
        decision.addProperty("lowMemory", budget.lowMemory);
        decision.addProperty("lowMemoryThresholdBytes", budget.lowMemoryThresholdBytes);
        decision.addProperty("systemReserveBytes", budget.systemReserveBytes);
        decision.addProperty("outsideHeapEstimateBytes", budget.outsideHeapEstimateBytes);
        decision.addProperty("is64Bit", budget.is64Bit);
        decision.addProperty("availableProcessors", budget.availableProcessors);
        decision.addProperty("physicalHeapBudgetBytes", budget.physicalHeapBudgetBytes);
        decision.addProperty("runtimeHeapLimitBytes", budget.runtimeHeapLimitBytes);
        if (budget.currentHeapUsedBytes < 0) {
            decision.add("currentHeapUsedBytes", JsonNull.INSTANCE);
        } else {
            decision.addProperty("currentHeapUsedBytes", budget.currentHeapUsedBytes);
        }
        if (budget.runtimeHeapHeadroomBytes < 0) {
            decision.add("runtimeHeapHeadroomBytes", JsonNull.INSTANCE);
        } else {
            decision.addProperty("runtimeHeapHeadroomBytes", budget.runtimeHeapHeadroomBytes);
        }
        decision.addProperty("configuredHotspotHeapBytes", budget.configuredHotspotHeapBytes);
        decision.addProperty("addressSpaceLimitBytes", budget.addressSpaceLimitBytes);
        decision.addProperty("effectiveHeapLimitBytes", budget.effectiveHeapLimitBytes);
        decision.addProperty("recommendedHeapCeilingBytes", budget.recommendedHeapCeilingBytes);
        decision.addProperty("recommendedWorkers", budget.recommendedWorkers);
        decision.addProperty("mayStartCompilation", budget.mayStartCompilation);
        memoryBudgetDecisions.add(decision);
    }

    public synchronized void startMemorySampling() {
        if (memorySamplingStarted) return;
        memorySamplingStarted = true;
        memorySamplingActive = true;
        memory.getAsJsonObject("periodicSampling").addProperty("samplingStarted", true);
        synchronized (MEMORY_SAMPLER_LOCK) {
            ACTIVE_MEMORY_SAMPLERS.add(this);
            if (memorySamplerTask == null || memorySamplerTask.isCancelled()) {
                memorySamplerTask = MEMORY_SAMPLER_EXECUTOR.scheduleWithFixedDelay(
                        BuildObservability::sampleActiveBuilds,
                        MEMORY_SAMPLE_INTERVAL_MILLIS, MEMORY_SAMPLE_INTERVAL_MILLIS,
                        TimeUnit.MILLISECONDS);
            }
        }
    }

    private static void sampleActiveBuilds() {
        List<BuildObservability> active;
        synchronized (MEMORY_SAMPLER_LOCK) {
            active = new ArrayList<>(ACTIVE_MEMORY_SAMPLERS);
        }
        for (BuildObservability observability : active) {
            try {
                observability.recordPeriodicMemorySample();
            } catch (Throwable ignored) {
            }
        }
    }

    private synchronized void recordPeriodicMemorySample() {
        if (!memorySamplingActive) return;
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        long rssBytes = readSelfRssBytes();
        long pssKb = UNAVAILABLE;
        long nativeHeapAllocatedBytes = UNAVAILABLE;
        try {
            pssKb = Math.max(0, Debug.getPss());
        } catch (Throwable ignored) {
        }
        try {
            nativeHeapAllocatedBytes = Math.max(0, Debug.getNativeHeapAllocatedSize());
        } catch (Throwable ignored) {
        }
        recordPeriodicMemorySample(rssBytes, pssKb, heapUsed, nativeHeapAllocatedBytes);
    }

    synchronized void recordPeriodicMemorySample(long rssBytes, long pssKb, long heapUsedBytes,
            long nativeHeapAllocatedBytes) {
        if (!memorySamplingActive) return;
        JsonObject sampling = memory.getAsJsonObject("periodicSampling");
        int sampleCount = sampling.get("sampleCount").getAsInt();
        long elapsedNanos = Math.max(0, System.nanoTime() - startedNanos);
        if (sampleCount == 0) sampling.addProperty("firstSampleElapsedNanos", elapsedNanos);
        sampling.addProperty("lastSampleElapsedNanos", elapsedNanos);
        sampling.addProperty("sampleCount", sampleCount + 1);
        sampling.addProperty("lastObservedBoundary", lastMemoryBoundary);
        updateSampledMaximum(sampling, "maxSampledRssBytes", rssBytes);
        updateSampledMaximum(sampling, "maxSampledPssKb", pssKb);
        updateSampledMaximum(sampling, "maxSampledHeapUsedBytes", heapUsedBytes);
        updateSampledMaximum(sampling, "maxSampledNativeHeapAllocatedBytes",
                nativeHeapAllocatedBytes);
    }

    public synchronized void recordChildCompilerMemorySample(long processId,
            long processStartTimeTicks, long elapsedNanos, long rssBytes, long pssKb,
            String pssSource, long parentPssKb, long availableMemoryBytes,
            long sampleCollectionNanos,
            String unavailableReason) {
        JsonObject child = memory.getAsJsonObject("childCompilerProcess");
        JsonObject sample = new JsonObject();
        sample.addProperty("processId", processId);
        putNullable(sample, "processStartTimeTicks", nullableLong(processStartTimeTicks));
        sample.addProperty("elapsedNanos", Math.max(0, elapsedNanos));
        putNullable(sample, "rssBytes", nullableLong(rssBytes));
        putNullable(sample, "pssKb", nullableLong(pssKb));
        putNullable(sample, "pssMeasurementSource", pssSource);
        putNullable(sample, "parentPssKb", nullableLong(parentPssKb));
        long processTreePssKb = pssKb >= 0 && parentPssKb >= 0
                ? pssKb + parentPssKb : UNAVAILABLE;
        putNullable(sample, "processTreePssKb", nullableLong(processTreePssKb));
        putNullable(sample, "availableMemoryBytes", nullableLong(availableMemoryBytes));
        sample.addProperty("sampleCollectionNanos", Math.max(0, sampleCollectionNanos));
        putNullable(sample, "unavailableReason", unavailableReason);
        childMemorySamples.add(sample);
        child.addProperty("sampleCount", childMemorySamples.size());
        JsonObject samplingOverhead = child.getAsJsonObject("samplingOverhead");
        addToNullableLong(samplingOverhead, "sampleCollectionCount", 1);
        addToNullableLong(samplingOverhead, "sampleCollectionNanosTotal",
                Math.max(0, sampleCollectionNanos));
        updateSampledMaximum(samplingOverhead, "sampleCollectionNanosMax",
                Math.max(0, sampleCollectionNanos));

        String identity = processId + ":" + processStartTimeTicks;
        if (processStartTimeTicks > 0 && !identity.equals(lastChildProcessIdentity)) {
            JsonObject processIdentity = new JsonObject();
            processIdentity.addProperty("processId", processId);
            processIdentity.addProperty("startTimeTicks", processStartTimeTicks);
            processIdentity.addProperty("identitySource", "/proc/<pid>/stat starttime");
            childProcessIdentities.add(processIdentity);
            lastChildProcessIdentity = identity;
        }
        if (processId > 0) child.addProperty("processId", processId);
        if (processStartTimeTicks > 0) {
            child.addProperty("processStartTimeTicks", processStartTimeTicks);
        }
        if (rssBytes >= 0) {
            child.addProperty("rssBytes", rssBytes);
            maxSampledChildRssBytes = Math.max(maxSampledChildRssBytes, rssBytes);
        }
        if (pssKb >= 0) {
            child.addProperty("pssKb", pssKb);
            maxSampledChildPssKb = Math.max(maxSampledChildPssKb, pssKb);
        }
        if (processTreePssKb >= 0) {
            maxSampledProcessTreePssKb = Math.max(maxSampledProcessTreePssKb,
                    processTreePssKb);
        }
        if (availableMemoryBytes >= 0) {
            child.addProperty("availableMemoryBytes", availableMemoryBytes);
            minSampledAvailableMemoryBytes = minSampledAvailableMemoryBytes < 0
                    ? availableMemoryBytes
                    : Math.min(minSampledAvailableMemoryBytes, availableMemoryBytes);
        }
        putNullable(child, "maxSampledRssBytes", nullableLong(maxSampledChildRssBytes));
        putNullable(child, "maxSampledPssKb", nullableLong(maxSampledChildPssKb));
        putNullable(child, "maxSampledProcessTreePssKb",
                nullableLong(maxSampledProcessTreePssKb));
        putNullable(child, "minSampledAvailableMemoryBytes",
                nullableLong(minSampledAvailableMemoryBytes));
    }

    public synchronized void recordChildCompilerSamplingCallback(long callbackDurationNanos) {
        if (callbackDurationNanos < 0) return;
        JsonObject samplingOverhead = memory.getAsJsonObject("childCompilerProcess")
                .getAsJsonObject("samplingOverhead");
        addToNullableLong(samplingOverhead, "callbackCount", 1);
        addToNullableLong(samplingOverhead, "callbackNanosTotal", callbackDurationNanos);
        updateSampledMaximum(samplingOverhead, "callbackNanosMax", callbackDurationNanos);
    }

    public synchronized void recordChildCompilerProcessExit(long processId,
            long processStartTimeTicks, int exitCode) {
        JsonObject event = new JsonObject();
        event.addProperty("event", "process_exit");
        event.addProperty("processId", processId);
        putNullable(event, "processStartTimeTicks", nullableLong(processStartTimeTicks));
        event.addProperty("exitCode", exitCode);
        childProcessLifecycleEvents.add(event);
        JsonObject child = memory.getAsJsonObject("childCompilerProcess");
        child.addProperty("terminationObserved", true);
        child.addProperty("exitCode", exitCode);
    }

    private static void updateSampledMaximum(JsonObject sampling, String key, long value) {
        if (value < 0) return;
        JsonElement previous = sampling.get(key);
        if (previous == null || previous.isJsonNull() || value > previous.getAsLong()) {
            sampling.addProperty(key, value);
        }
    }

    private static void addToNullableLong(JsonObject object, String key, Number increment) {
        if (increment == null || increment.longValue() < 0) return;
        JsonElement previous = object.get(key);
        long total = previous == null || previous.isJsonNull() ? 0 : previous.getAsLong();
        object.addProperty(key, total + increment.longValue());
    }

    private void stopMemorySampling() {
        if (!memorySamplingStarted) return;
        memorySamplingActive = false;
        memory.getAsJsonObject("periodicSampling").addProperty("samplingComplete", true);
        synchronized (MEMORY_SAMPLER_LOCK) {
            ACTIVE_MEMORY_SAMPLERS.remove(this);
            if (ACTIVE_MEMORY_SAMPLERS.isEmpty() && memorySamplerTask != null) {
                memorySamplerTask.cancel(false);
                memorySamplerTask = null;
            }
        }
    }

    public synchronized void recordMemoryBoundary(String label) {
        lastMemoryBoundary = safeValue(label);
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        long heapMax = runtime.maxMemory();
        long rssBytes = readSelfRssBytes();
        long pssKb = UNAVAILABLE;
        try {
            pssKb = Math.max(0, Debug.getPss());
        } catch (Throwable ignored) {
        }
        Map<String, Long> runtimeStats = readRuntimeStats();
        JsonObject sample = new JsonObject();
        sample.addProperty("boundary", safeValue(label));
        sample.addProperty("elapsedNanos", Math.max(0, System.nanoTime() - startedNanos));
        putNullable(sample, "rssBytes", nullableLong(rssBytes));
        putNullable(sample, "pssKb", nullableLong(pssKb));
        sample.addProperty("heapUsedBytes", heapUsed);
        sample.addProperty("heapMaxBytes", heapMax);
        putNullable(sample, "gcCount", runtimeStats.get("art.gc.gc-count"));
        putNullable(sample, "gcTimeMs", runtimeStats.get("art.gc.gc-time"));
        memorySamples.add(sample);

        JsonObject parent = memory.getAsJsonObject("parentProcess");
        putNullable(parent, "rssBytes", nullableLong(rssBytes));
        putNullable(parent, "pssKb", nullableLong(pssKb));
        parent.addProperty("heapUsedBytes", heapUsed);
        parent.addProperty("heapMaxBytes", heapMax);
        if (rssBytes >= 0) {
            maxObservedBoundaryRssBytes = Math.max(maxObservedBoundaryRssBytes, rssBytes);
        }
        maxObservedBoundaryHeapBytes = Math.max(maxObservedBoundaryHeapBytes, heapUsed);
        if (pssKb >= 0) maxObservedBoundaryPssKb = Math.max(maxObservedBoundaryPssKb, pssKb);
        putNullable(parent, "maxObservedBoundaryRssBytes",
                nullableLong(maxObservedBoundaryRssBytes));
        putNullable(parent, "maxObservedBoundaryHeapUsedBytes",
                nullableLong(maxObservedBoundaryHeapBytes));
        putNullable(parent, "maxObservedBoundaryPssKb", nullableLong(maxObservedBoundaryPssKb));

        if (gcStart.isEmpty()) {
            gcStart.putAll(runtimeStats);
        } else {
            JsonObject gc = memory.getAsJsonObject("gc");
            recordGcDelta(gc, "countDelta", "art.gc.gc-count", runtimeStats);
            recordGcDelta(gc, "timeMsDelta", "art.gc.gc-time", runtimeStats);
        }
    }

    public synchronized void recordDexInventory(File directory, String sha256) {
        try {
            List<File> files = listDexNames(directory);
            long totalBytes = 0;
            clearArray(dexFiles);
            for (File file : files) {
                totalBytes += file.length();
                JsonObject item = new JsonObject();
                item.addProperty("name", file.getName());
                item.addProperty("sizeBytes", file.length());
                item.addProperty("sha256", sha256(file));
                dexFiles.add(item);
            }
            dexInventory.addProperty("count", files.size());
            dexInventory.addProperty("totalBytes", totalBytes);
            putNullable(dexInventory, "sha256", sha256);
            recordPublishedArtifact("dex_set", totalBytes, sha256);
        } catch (Throwable ignored) {
            dexInventory.add("count", JsonNull.INSTANCE);
            dexInventory.add("totalBytes", JsonNull.INSTANCE);
            dexInventory.add("sha256", JsonNull.INSTANCE);
            clearArray(dexFiles);
        }
    }

    public synchronized void recordFinalArtifact(File artifact, String format, String sha256) {
        if (artifact == null || !artifact.isFile()) return;
        apkInventory.addProperty("format", safeValue(format));
        apkInventory.addProperty("sizeBytes", artifact.length());
        putNullable(apkInventory, "sha256", sha256);
        recordPackagedDexInventory(artifact);
        recordPublishedArtifact(format, artifact.length(), sha256);
    }

    public synchronized void recordMappingArtifact(File mapping, String sha256) {
        if (mapping == null || !mapping.isFile()) return;
        JsonObject mappingInventory = new JsonObject();
        mappingInventory.addProperty("sizeBytes", mapping.length());
        putNullable(mappingInventory, "sha256", sha256);
        record.add("mappingInventory", mappingInventory);
        recordPublishedArtifact("mapping", mapping.length(), sha256);
    }

    public synchronized void recordPublishedArtifact(String role, long sizeBytes, String sha256) {
        if (sizeBytes < 0 || sha256 == null || sha256.isEmpty()) return;
        JsonObject artifact = new JsonObject();
        artifact.addProperty("role", safeValue(role));
        artifact.addProperty("sizeBytes", sizeBytes);
        artifact.addProperty("sha256", sha256);
        record.getAsJsonArray("publishedArtifactHashes").add(artifact);
    }

    public synchronized void recordRetryInformation(Integer retries, Integer childExitCode,
            String failureCategory, String runtimeVersion, Boolean compactHeadersConfigured) {
        JsonObject retry = new JsonObject();
        putNullable(retry, "retryCount", retries);
        putNullable(retry, "lastChildExitCode", childExitCode);
        putNullable(retry, "failureCategory", failureCategory);
        putNullable(retry, "runtimeVersion", runtimeVersion);
        putNullable(retry, "compactHeadersConfigured", compactHeadersConfigured);
        retry.add("compactHeadersActuallyActive", JsonNull.INSTANCE);
        record.add("retryInformation", retry);
    }

    public synchronized void finish(String status, String failureCategory) {
        stopMemorySampling();
        JsonObject result = record.getAsJsonObject("buildResult");
        result.addProperty("status", safeValue(status));
        putNullable(result, "failureCategory", failureCategory);
        recordMemoryBoundary("build_end");
        phases.addProperty("totalBuildDurationNanos",
                Math.max(0, System.nanoTime() - startedNanos));
        flush();
    }

    public synchronized void flush() {
        if (outputFile == null || temporaryFile == null) return;
        try {
            File parent = outputFile.getParentFile();
            if (parent == null || !parent.isDirectory() && !parent.mkdirs()) {
                throw new java.io.IOException("Could not create instrumentation output directory");
            }
            record.addProperty("instrumentationOutputWriteFailures", outputWriteFailures);
            try (Writer writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(temporaryFile), StandardCharsets.UTF_8))) {
                GSON.toJson(record, writer);
            }
            try {
                Files.move(temporaryFile.toPath(), outputFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporaryFile.toPath(), outputFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable ignored) {
            outputWriteFailures++;
        }
    }

    private static void addDuration(JsonObject object, String key, long durationNanos) {
        if (durationNanos < 0) return;
        JsonElement current = object.get(key);
        long previous = current == null || current.isJsonNull() ? 0 : current.getAsLong();
        object.addProperty(key, previous + durationNanos);
    }

    private static void clearArray(JsonArray array) {
        while (array.size() > 0) array.remove(array.size() - 1);
    }

    private static List<File> listDexNames(File directory) {
        List<File> files = new java.util.ArrayList<>();
        File[] entries = directory == null ? null : directory.listFiles();
        if (entries == null) return files;
        for (File entry : entries) {
            String name = entry.getName();
            if (entry.isFile() && name.matches("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")) {
                files.add(entry);
            }
        }
        Collections.sort(files, (left, right) ->
                Integer.compare(dexIndex(left), dexIndex(right)));
        return files;
    }

    private static int dexIndex(File file) {
        String name = file.getName();
        if ("classes.dex".equals(name)) return 1;
        return Integer.parseInt(name.substring("classes".length(), name.length() - ".dex".length()));
    }

    private void recordPackagedDexInventory(File artifact) {
        try (ZipFile zip = new ZipFile(artifact)) {
            List<ZipEntry> dexEntries = new ArrayList<>();
            Map<String, List<String>> remainingTransactionDexes = new HashMap<>();
            for (JsonElement dex : dexFiles) {
                JsonObject item = dex.getAsJsonObject();
                JsonElement digest = item.get("sha256");
                if (digest != null && !digest.isJsonNull()) {
                    List<String> names = remainingTransactionDexes.computeIfAbsent(
                            digest.getAsString(), ignored -> new ArrayList<>());
                    names.add(item.get("name").getAsString());
                }
            }
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory()
                        && entry.getName().matches("(?:[^/]+/)*classes(?:[2-9]|[1-9][0-9]+)?\\.dex")) {
                    dexEntries.add(entry);
                }
            }
            Collections.sort(dexEntries, (left, right) -> {
                String leftParent = left.getName().substring(0,
                        left.getName().lastIndexOf('/') + 1);
                String rightParent = right.getName().substring(0,
                        right.getName().lastIndexOf('/') + 1);
                int parentOrder = leftParent.compareTo(rightParent);
                if (parentOrder != 0) return parentOrder;
                return Integer.compare(dexEntryIndex(left.getName()), dexEntryIndex(right.getName()));
            });
            long totalBytes = 0;
            clearArray(packagedDexFiles);
            for (ZipEntry entry : dexEntries) {
                long size = entry.getSize();
                if (size < 0) throw new java.io.IOException("DEX ZIP entry has unknown size");
                totalBytes += size;
                JsonObject item = new JsonObject();
                item.addProperty("name", entry.getName());
                item.addProperty("sizeBytes", size);
                String digest = sha256(zip, entry);
                item.addProperty("sha256", digest);
                List<String> matchingTransactionDexes = remainingTransactionDexes.get(digest);
                String transactionDexName = matchingTransactionDexes == null
                        || matchingTransactionDexes.isEmpty()
                        ? null : matchingTransactionDexes.remove(0);
                if (matchingTransactionDexes != null && matchingTransactionDexes.isEmpty()) {
                    remainingTransactionDexes.remove(digest);
                }
                item.addProperty("provenance", transactionDexName == null
                        ? "not_in_project_build_transaction" : "project_build_transaction");
                if (transactionDexName != null) {
                    item.addProperty("transactionDexName", transactionDexName);
                }
                packagedDexFiles.add(item);
            }
            apkInventory.addProperty("dexCount", dexEntries.size());
            apkInventory.addProperty("dexBytes", totalBytes);
        } catch (Throwable ignored) {
            apkInventory.add("dexCount", JsonNull.INSTANCE);
            apkInventory.add("dexBytes", JsonNull.INSTANCE);
            clearArray(packagedDexFiles);
        }
    }

    private static int dexEntryIndex(String name) {
        String baseName = name.substring(name.lastIndexOf('/') + 1);
        if ("classes.dex".equals(baseName)) return 1;
        return Integer.parseInt(baseName.substring("classes".length(),
                baseName.length() - ".dex".length()));
    }

    private static String sha256(File file) throws java.io.IOException {
        try (InputStream input = new FileInputStream(file)) {
            return sha256(input);
        }
    }

    private static String sha256(ZipFile zip, ZipEntry entry) throws java.io.IOException {
        try (InputStream input = zip.getInputStream(entry)) {
            return sha256(input);
        }
    }

    private static String sha256(InputStream input) throws java.io.IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int index = 0; index < bytes.length; index++) {
            int value = bytes[index] & 0xff;
            result[index * 2] = digits[value >>> 4];
            result[index * 2 + 1] = digits[value & 0x0f];
        }
        return new String(result);
    }

    private void recordGcDelta(JsonObject object, String field, String counter,
            Map<String, Long> runtimeStats) {
        Long current = runtimeStats.get(counter);
        Long start = gcStart.get(counter);
        if (current == null) {
            object.add(field, JsonNull.INSTANCE);
        } else if (start == null || current < start) {
            gcStart.put(counter, current);
            object.add(field, JsonNull.INSTANCE);
        } else {
            object.addProperty(field, current - start);
        }
    }

    private static void putNullable(JsonObject object, String key, Number value) {
        if (value == null || value.longValue() < 0) object.add(key, JsonNull.INSTANCE);
        else object.add(key, new JsonPrimitive(value));
    }

    private static void putNullable(JsonObject object, String key, Boolean value) {
        if (value == null) object.add(key, JsonNull.INSTANCE);
        else object.addProperty(key, value);
    }

    private static void putNullable(JsonObject object, String key, String value) {
        if (value == null || value.isEmpty()) object.add(key, JsonNull.INSTANCE);
        else object.addProperty(key, value);
    }

    private static Long nullableLong(long value) {
        return value < 0 ? null : value;
    }

    private static String safeValue(String value) {
        return value == null || value.trim().isEmpty() ? "unknown" : value;
    }

    private static long readSelfRssBytes() {
        File status = new File("/proc/self/status");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(status), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]) * 1024L;
                }
            }
        } catch (Throwable ignored) {
        }
        return UNAVAILABLE;
    }

    private static Map<String, Long> readRuntimeStats() {
        try {
            Map<String, String> values = Debug.getRuntimeStats();
            if (values == null) return Collections.emptyMap();
            Map<String, Long> stats = new HashMap<>();
            for (String name : new String[]{"art.gc.gc-count", "art.gc.gc-time"}) {
                String value = values.get(name);
                if (value != null) stats.put(name, Long.parseLong(value));
            }
            return stats;
        } catch (Throwable ignored) {
            return Collections.emptyMap();
        }
    }

}