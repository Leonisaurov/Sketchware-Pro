package mod.pranav.build;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public final class BuildObservabilityTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void emitsVersionedPartialFailureRecordWithUnavailableMetricsAndProcessRoles()
            throws Exception {
        File outputDirectory = temporaryFolder.newFolder("observability");
        BuildObservability observability = new BuildObservability(outputDirectory);
        observability.setBackend("r8");
        observability.setProjectClassification("small_synthetic");
        observability.setToolchainVersion("r8", "test-version");
        observability.recordPhase("resourceCompilation", 73);
        observability.recordPhase("r8RequestPreparation", 23);
        observability.recordPhase("r8ClasspathPreparation", 11);
        observability.recordPhase("r8CommandConstruction", 7);
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("r8", 19,
                2, null, 3, null, null, 4, null, null, null, 0, null, null,
                "test-version", null, null, null, null, 4));
        observability.recordMemoryBoundary("after_r8");
        observability.finish("cancelled", "cancelled");

        JsonObject record = readRecord(observability.getOutputFile());
        for (String required : Arrays.asList("schemaVersion", "buildIdentifier",
                "toolchainVersions", "backend", "projectClassification", "buildResult",
                "phaseTimings", "memory", "workers", "dependencyStatistics",
                "cacheStatistics", "dexInventory", "apkAabInventory",
                "compilerInvocationCounts", "publishedArtifactHashes", "transactionTimings",
                "retryInformation", "instrumentationOutputWriteFailures")) {
            assertTrue("Missing schema field: " + required, record.has(required));
        }
        assertEquals(BuildObservability.SCHEMA_VERSION,
                record.get("schemaVersion").getAsInt());
        assertEquals("cancelled", record.getAsJsonObject("buildResult")
                .get("status").getAsString());
        assertEquals("cancelled", record.getAsJsonObject("buildResult")
                .get("failureCategory").getAsString());
        assertEquals(73, record.getAsJsonObject("phaseTimings")
                .get("resourceCompilationNanos").getAsLong());
        assertEquals(23, record.getAsJsonObject("phaseTimings")
                .get("r8RequestPreparationNanos").getAsLong());
        assertEquals(11, record.getAsJsonObject("phaseTimings")
                .get("r8ClasspathPreparationNanos").getAsLong());
        assertEquals(7, record.getAsJsonObject("phaseTimings")
                .get("r8CommandConstructionNanos").getAsLong());
        assertTrue(record.getAsJsonObject("phaseTimings")
                .get("totalBuildDurationNanos").getAsLong() > 0);
        assertTrue(record.getAsJsonObject("dependencyStatistics")
                .get("programClassCount").isJsonNull());
        assertTrue(record.getAsJsonObject("cacheStatistics").get("hits").isJsonNull());

        JsonObject memory = record.getAsJsonObject("memory");
        assertEquals("parent_application_process", memory.getAsJsonObject("parentProcess")
                .get("role").getAsString());
        assertEquals("child_compiler_process", memory.getAsJsonObject("childCompilerProcess")
                .get("role").getAsString());
        assertTrue(memory.getAsJsonObject("childCompilerProcess")
                .get("rssBytes").isJsonNull());
        assertNotNull(memory.getAsJsonObject("parentProcess").get("heapUsedBytes"));
        assertFalse(Files.readString(observability.getOutputFile().toPath())
                .contains(temporaryFolder.getRoot().getAbsolutePath()));
    }

    @Test
    public void emitsFailedBuildRecordWithFailureCategory() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("failed-build"));
        observability.finish("failed", "io_error");

        JsonObject result = readRecord(observability.getOutputFile())
                .getAsJsonObject("buildResult");
        assertEquals("failed", result.get("status").getAsString());
        assertEquals("io_error", result.get("failureCategory").getAsString());
    }

    @Test
    public void d8FallbackClassificationDoesNotRequireAnR8Invocation() {
        assertTrue(BuildObservability.shouldRecordD8Fallback("d8-class-compilation", true));
        assertFalse(BuildObservability.shouldRecordD8Fallback("d8-class-compilation", false));
        assertFalse(BuildObservability.shouldRecordD8Fallback("r8", true));
    }

    @Test
    public void recordsDexOrderingAndCommittedArtifactHashesWithoutPaths() throws Exception {
        File root = temporaryFolder.newFolder("artifact-record");
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        write(new File(dexDirectory, "classes.dex"), "first");
        write(new File(dexDirectory, "classes2.dex"), "second");
        write(new File(dexDirectory, "classes10.dex"), "tenth");
        write(new File(dexDirectory, "not-a-dex.txt"), "ignored");
        File mapping = write(new File(root, "mapping.txt"), "mapping");
        File apk = write(new File(root, "package.apk"), "apk");

        BuildObservability observability = new BuildObservability(new File(root, "result"));
        observability.recordDexInventory(dexDirectory, "dex-set-sha256");
        observability.recordMappingArtifact(mapping, "mapping-sha256");
        observability.recordFinalArtifact(apk, "apk", "apk-sha256");
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        JsonObject dex = record.getAsJsonObject("dexInventory");
        assertEquals(3, dex.get("count").getAsInt());
        assertEquals("dex-set-sha256", dex.get("sha256").getAsString());
        JsonArray files = dex.getAsJsonArray("files");
        List<String> names = Arrays.asList(files.get(0).getAsJsonObject().get("name").getAsString(),
                files.get(1).getAsJsonObject().get("name").getAsString(),
                files.get(2).getAsJsonObject().get("name").getAsString());
        assertEquals(Arrays.asList("classes.dex", "classes2.dex", "classes10.dex"), names);
        assertEquals("apk-sha256", record.getAsJsonObject("apkAabInventory")
                .get("sha256").getAsString());
        assertEquals("mapping-sha256", record.getAsJsonObject("mappingInventory")
                .get("sha256").getAsString());
        assertEquals(3, record.getAsJsonArray("publishedArtifactHashes").size());
        assertFalse(Files.readString(observability.getOutputFile().toPath())
                .contains(root.getAbsolutePath()));
    }

    @Test
    public void instrumentationOutputFailureDoesNotEscapeIntoBuildCaller() throws Exception {
        File outputBlocker = temporaryFolder.newFile("not-a-directory");
        BuildObservability observability = new BuildObservability(outputBlocker);

        observability.recordPhase("dependencyResolution", 7);
        observability.finish("failed", "io_error");
    }

    @Test
    public void recordsPackagedDexEntriesAndMarksUnmatchedTransactionOutputs()
            throws Exception {
        File root = temporaryFolder.newFolder("packaged-dex");
        File apk = new File(root, "package.apk");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            for (String name : Arrays.asList("classes.dex", "classes2.dex", "classes10.dex")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(name.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }

        BuildObservability observability = new BuildObservability(new File(root, "result"));
        observability.recordFinalArtifact(apk, "apk", "apk-sha256");
        observability.finish("success", null);

        JsonObject inventory = readRecord(observability.getOutputFile())
                .getAsJsonObject("apkAabInventory");
        assertEquals(3, inventory.get("dexCount").getAsInt());
        JsonArray entries = inventory.getAsJsonArray("dexEntries");
        assertEquals("classes.dex", entries.get(0).getAsJsonObject()
                .get("name").getAsString());
        assertEquals("classes2.dex", entries.get(1).getAsJsonObject()
                .get("name").getAsString());
        assertEquals("classes10.dex", entries.get(2).getAsJsonObject()
                .get("name").getAsString());
        assertEquals("not_in_project_build_transaction", entries.get(0).getAsJsonObject()
                .get("provenance").getAsString());
        assertEquals(sha256("classes.dex"), entries.get(0).getAsJsonObject()
                .get("sha256").getAsString());
    }

    @Test
    public void recordsDexHashesAndMatchesPackagedOutputsToProjectBuildTransaction()
            throws Exception {
        File root = temporaryFolder.newFolder("dex-provenance");
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        String r8Dex = "r8-transaction-output";
        write(new File(dexDirectory, "classes.dex"), r8Dex);

        File apk = new File(root, "package.apk");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry("classes.dex"));
            zip.write(r8Dex.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("classes2.dex"));
            zip.write("dependency-library-input".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        BuildObservability observability = new BuildObservability(new File(root, "result"));
        observability.recordDexInventory(dexDirectory, "dex-set-sha256");
        observability.recordDependencyPathStatistics(new String[]{
                root.getAbsolutePath() + "/a/../library.jar",
                root.getAbsolutePath() + "/library.jar",
                root.getAbsolutePath() + "/other.jar"});
        observability.recordFinalArtifact(apk, "apk", "apk-sha256");
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        JsonArray transactionDexes = record.getAsJsonObject("dexInventory")
                .getAsJsonArray("files");
        assertEquals(sha256(r8Dex), transactionDexes.get(0).getAsJsonObject()
                .get("sha256").getAsString());
        JsonArray packagedDexes = record.getAsJsonObject("apkAabInventory")
                .getAsJsonArray("dexEntries");
        assertEquals("project_build_transaction", packagedDexes.get(0).getAsJsonObject()
                .get("provenance").getAsString());
        assertEquals("classes.dex", packagedDexes.get(0).getAsJsonObject()
                .get("transactionDexName").getAsString());
        assertEquals("not_in_project_build_transaction", packagedDexes.get(1).getAsJsonObject()
                .get("provenance").getAsString());
        assertEquals(2, record.getAsJsonObject("dependencyStatistics")
                .get("uniqueDependencyPathCount").getAsInt());
        assertEquals(1, record.getAsJsonObject("dependencyStatistics")
                .get("duplicateDependencyPathCount").getAsInt());
        assertTrue(record.getAsJsonObject("dependencyStatistics")
                .get("dependencyPathInspectionNanos").getAsLong() >= 0);
    }

    @Test
    public void cacheMissRecordsInvocationTimeWithoutCallingItInputProcessing() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("cache-processing-time"));
        observability.recordCacheLookup(false, 11, 17, -1, false);
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 37,
                2, null, 3, 1, 50L, 4, null, null, false, 0, 0, 37L,
                "r8-test", false, "jdk-test", 128L * 1024L * 1024L, null, 4));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 23,
                2, null, 3, 1, 50L, 4, null, null, false, 1, 0, 23L,
                "r8-test", false, "jdk-test", 128L * 1024L * 1024L, null, 1));
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        JsonObject cache = record.getAsJsonObject("cacheStatistics");
        assertEquals(1, cache.get("misses").getAsInt());
        assertEquals(11, cache.get("preparationNanos").getAsLong());
        assertEquals(17, cache.get("lookupNanos").getAsLong());
        assertEquals(60, cache.get("cacheMissCompilerInvocationNanos").getAsLong());
        assertTrue(cache.get("unreusedInputProcessingNanos").isJsonNull());
        assertTrue(record.getAsJsonObject("dependencyStatistics")
                .get("unreusedInputProcessingNanos").isJsonNull());
        JsonArray invocations = record.getAsJsonObject("phaseTimings")
                .getAsJsonArray("compilerInvocations");
        assertEquals(0, invocations.get(0).getAsJsonObject().get("retryCount").getAsInt());
        assertEquals(1, invocations.get(1).getAsJsonObject().get("retryCount").getAsInt());
        JsonObject retry = record.getAsJsonObject("retryInformation");
        assertEquals(1, retry.get("retryCount").getAsInt());
        assertEquals(0, retry.get("lastChildExitCode").getAsInt());
    }

    @Test
    public void childProcessSamplesTrackIdentityLifecycleAndMeasurementOverhead()
            throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("child-process-measurements"));
        observability.recordChildCompilerMemorySample(1234, 9988, 2_000_000L,
                300L * 1024L * 1024L, 280_000, "proc_smaps_rollup", 180_000,
                900L * 1024L * 1024L, 250_000L, null);
        observability.recordChildCompilerSamplingCallback(400_000L);
        observability.recordChildCompilerProcessExit(1234, 9988, 0);
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 10,
                2, null, 3, 1, 50L, 4, null, null, false, 0, 0, 10L,
                "r8-test", false, "jdk-test", 512L * 1024L * 1024L, null, 4,
                "Serial", 400L * 1024L * 1024L, 2, 12L, 2));
        observability.finish("success", null);

        JsonObject child = readRecord(observability.getOutputFile()).getAsJsonObject("memory")
                .getAsJsonObject("childCompilerProcess");
        JsonObject sample = child.getAsJsonArray("samples").get(0).getAsJsonObject();
        assertEquals(1234, sample.get("processId").getAsLong());
        assertEquals(9988, sample.get("processStartTimeTicks").getAsLong());
        assertEquals(460_000, sample.get("processTreePssKb").getAsLong());
        assertEquals(250_000L, sample.get("sampleCollectionNanos").getAsLong());
        assertEquals(400_000L, child.getAsJsonObject("samplingOverhead")
                .get("callbackNanosTotal").getAsLong());
        assertEquals(0, child.getAsJsonArray("processLifecycleEvents").get(0)
                .getAsJsonObject().get("exitCode").getAsInt());
        JsonObject hotspotGc = child.getAsJsonObject("hotspotGc");
        assertEquals(2, hotspotGc.get("collectionCount").getAsInt());
        assertEquals(12, hotspotGc.get("pauseTimeMillis").getAsLong());
        assertEquals(400L * 1024L * 1024L,
                hotspotGc.get("maxPreCollectionHeapBytes").getAsLong());
        JsonObject invocation = readRecord(observability.getOutputFile())
                .getAsJsonObject("phaseTimings").getAsJsonArray("compilerInvocations")
                .get(0).getAsJsonObject();
        assertEquals(400L * 1024L * 1024L,
                invocation.get("childHeapPeakObservedBytes").getAsLong());
        assertEquals(2, invocation.get("childGcCount").getAsInt());
        assertEquals(12, invocation.get("childGcPauseMillis").getAsLong());
        assertEquals(2, invocation.get("childHeapSampleCount").getAsInt());
    }

    @Test
    public void unknownCacheStateDoesNotBecomeAReportedMiss() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("unknown-cache-state"));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 37,
                2, null, 3, 1, 50L, 4, null, null, null, 0, 0, 37L,
                "r8-test", false, "jdk-test", 128L * 1024L * 1024L, null, 4));
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        JsonObject cache = record.getAsJsonObject("cacheStatistics");
        assertTrue(cache.get("misses").isJsonNull());
        assertTrue(cache.get("cacheMissCompilerInvocationNanos").isJsonNull());
        assertTrue(cache.get("unknownLookupOutcomes").isJsonNull());
        assertTrue(record.getAsJsonObject("phaseTimings").getAsJsonArray("compilerInvocations")
                .get(0).getAsJsonObject().get("cacheHit").isJsonNull());
    }

    @Test
    public void unknownCacheLookupOutcomesRemainNullAndAreCountedExplicitly() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("unknown-cache-outcomes"));
        observability.recordCacheLookup(null, 11, 17, -1, null);
        observability.finish("success", null);

        JsonObject cache = readRecord(observability.getOutputFile())
                .getAsJsonObject("cacheStatistics");
        assertTrue(cache.get("hits").isJsonNull());
        assertTrue(cache.get("misses").isJsonNull());
        assertTrue(cache.get("reuseCount").isJsonNull());
        assertTrue(cache.get("invalidationEvents").isJsonNull());
        assertEquals(1, cache.get("unknownLookupOutcomes").getAsInt());
        assertEquals(1, cache.get("unknownInvalidationOutcomes").getAsInt());
        assertEquals(11, cache.get("preparationNanos").getAsLong());
        assertEquals(17, cache.get("lookupNanos").getAsLong());
    }

    @Test
    public void dependencyStatisticsIdentifyTheLastNonMergeCompilerInvocation() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("dependency-statistics-scope"));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics(
                "d8-class-compilation", 10, 3, 5, 2, 1, 100L,
                null, null, null, null, 0, null, null, "d8-test", null));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics(
                "d8-dex-merge", 5, 1, null, null, 1, 50L,
                null, null, null, null, 0, null, null, "d8-test", null));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics(
                "r8", 20, 4, 7, 6, 2, 200L,
                3, null, 1, null, 0, null, null, "r8-test", null,
                null, null, null, 2));
        observability.finish("success", null);

        JsonObject dependencies = readRecord(observability.getOutputFile())
                .getAsJsonObject("dependencyStatistics");
        assertEquals("r8", dependencies.get("measuredForCompiler").getAsString());
        assertEquals(4, dependencies.get("programInputCount").getAsInt());
        assertEquals(7, dependencies.get("programClassCount").getAsInt());
        assertEquals(6, dependencies.get("dependencyCount").getAsInt());
    }

    @Test
    public void workerConfigurationIsAttributedAndObservedConcurrencyIsAHighWaterMark()
            throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("worker-statistics"));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("r8", 10,
                1, null, 0, 1, 100L, 4, null, 2, null, 0, null, null,
                "r8-test", null, null, null, null, 3));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("r8", 10,
                1, null, 0, 1, 100L, 2, null, 1, null, 0, null, null,
                "r8-test", null, null, null, null, 1));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("d8-dex-merge", 5,
                1, null, null, 1, 50L, null, null, null, null, 0, null, null,
                "d8-test", null));
        observability.finish("success", null);

        JsonObject workers = readRecord(observability.getOutputFile())
                .getAsJsonObject("workers");
        JsonArray invocations = readRecord(observability.getOutputFile())
                .getAsJsonObject("phaseTimings").getAsJsonArray("compilerInvocations");
        assertEquals(2, workers.get("requested").getAsInt());
        assertTrue(workers.get("effectiveConfiguration").isJsonNull());
        assertEquals(1, workers.get("configuredWorkers").getAsInt());
        assertEquals("r8", workers.get("configurationForCompiler").getAsString());
        assertEquals(2, workers.get("observedMaximumConcurrentWorkers").getAsInt());
        assertEquals("r8", workers.get("observedForCompiler").getAsString());
        assertTrue(invocations.get(0).getAsJsonObject().get("effectiveWorkers").isJsonNull());
        assertEquals(3, invocations.get(0).getAsJsonObject()
                .get("configuredWorkers").getAsInt());
        assertEquals(2, invocations.get(0).getAsJsonObject()
                .get("observedMaximumConcurrentWorkers").getAsInt());
    }

    @Test
    public void hotspotThreadArgumentIsConfiguredNotEffectiveOrObservedConcurrency()
            throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("hotspot-worker-configuration"));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 10,
                1, null, 0, 1, 16L, 4, null, null, false, 0, 0, 10L,
                "r8-test", true, "jdk-test", 128L * 1024L * 1024L, null, 2));
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        JsonObject invocation = record.getAsJsonObject("phaseTimings")
                .getAsJsonArray("compilerInvocations").get(0).getAsJsonObject();
        JsonObject workers = record.getAsJsonObject("workers");
        assertTrue(invocation.get("effectiveWorkers").isJsonNull());
        assertTrue(invocation.get("observedMaximumConcurrentWorkers").isJsonNull());
        assertEquals(2, invocation.get("configuredWorkers").getAsInt());
        assertTrue(workers.get("effectiveConfiguration").isJsonNull());
        assertEquals(2, workers.get("configuredWorkers").getAsInt());
        assertTrue(workers.get("observedMaximumConcurrentWorkers").isJsonNull());
        assertTrue(workers.get("observedForCompiler").isJsonNull());
    }

    @Test
    public void totalBuildDurationIncludesTheFinalBoundarySample() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("final-memory-boundary"));
        observability.recordMemoryBoundary("build_start");
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        long totalDuration = record.getAsJsonObject("phaseTimings")
                .get("totalBuildDurationNanos").getAsLong();
        JsonArray samples = record.getAsJsonObject("memory").getAsJsonObject("parentProcess")
                .getAsJsonArray("samples");
        long finalSampleElapsed = samples.get(samples.size() - 1).getAsJsonObject()
                .get("elapsedNanos").getAsLong();
        assertTrue(totalDuration >= finalSampleElapsed);
    }

    @Test
    public void periodicMemorySamplingRecordsSampledMaximaAndStopsWithTheBuild()
            throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("periodic-memory-samples"));
        observability.recordMemoryBoundary("build_start");
        observability.startMemorySampling();
        observability.recordPeriodicMemorySample(100, 50, 300, 75);
        observability.recordPeriodicMemorySample(90, 60, 200, 40);
        observability.finish("success", null);

        JsonObject sampling = readRecord(observability.getOutputFile())
                .getAsJsonObject("memory").getAsJsonObject("periodicSampling");
        assertEquals("sampled_maximum", sampling.get("mode").getAsString());
        assertEquals(1_000, sampling.get("intervalMillis").getAsLong());
        assertEquals(2, sampling.get("sampleCount").getAsInt());
        assertTrue(sampling.get("samplingComplete").getAsBoolean());
        assertEquals(100, sampling.get("maxSampledRssBytes").getAsLong());
        assertEquals(60, sampling.get("maxSampledPssKb").getAsLong());
        assertEquals(300, sampling.get("maxSampledHeapUsedBytes").getAsLong());
        assertEquals(75, sampling.get("maxSampledNativeHeapAllocatedBytes").getAsLong());
    }

    @Test
    public void activeBuildSamplerCollectsPeriodicSamples() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("active-memory-sampler"));
        observability.recordMemoryBoundary("build_start");
        observability.startMemorySampling();
        Thread.sleep(2_000);
        observability.finish("success", null);

        JsonObject sampling = readRecord(observability.getOutputFile())
                .getAsJsonObject("memory").getAsJsonObject("periodicSampling");
        assertTrue("No periodic process-memory sample was collected",
                sampling.get("sampleCount").getAsInt() > 0);
        assertTrue(sampling.get("samplingComplete").getAsBoolean());
        assertTrue(sampling.get("maxSampledHeapUsedBytes").getAsLong() > 0);
    }

    @Test
    public void recordsTheBudgetInputsAndDecisionForEachAdmissionStage() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("memory-budget-decisions"));
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(2L * 1024 * 1024 * 1024,
                        700L * 1024 * 1024, false, 0, 1024L * 1024 * 1024,
                        128L * 1024 * 1024, 500L * 1024 * 1024, true, 4));
        observability.recordMemoryBudgetDecision("project_builder_r8_pre_jar", budget);
        observability.finish("failed", "resource_exhaustion");

        JsonArray decisions = readRecord(observability.getOutputFile())
                .getAsJsonObject("memory").getAsJsonArray("budgetDecisions");
        assertEquals(1, decisions.size());
        JsonObject decision = decisions.get(0).getAsJsonObject();
        assertEquals("project_builder_r8_pre_jar", decision.get("stage").getAsString());
        assertEquals("ART", decision.get("compilerRuntime").getAsString());
        assertEquals(700L * 1024 * 1024, decision.get("availableMemoryBytes").getAsLong());
        assertFalse(decision.get("lowMemory").getAsBoolean());
        assertEquals(0, decision.get("lowMemoryThresholdBytes").getAsLong());
        assertTrue(decision.get("is64Bit").getAsBoolean());
        assertEquals(4, decision.get("availableProcessors").getAsInt());
        assertEquals(128L * 1024 * 1024,
                decision.get("currentHeapUsedBytes").getAsLong());
        assertEquals(896L * 1024 * 1024,
                decision.get("runtimeHeapHeadroomBytes").getAsLong());
        assertFalse(decision.get("mayStartCompilation").getAsBoolean());
        assertTrue(decision.get("recommendedWorkers").getAsInt() > 0);
    }

    @Test
    public void reportedParentRssMatchesIndependentLinuxProcSelfSample() throws Exception {
        File procStatus = new File("/proc/self/status");
        if (!procStatus.isFile()) return;
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("independent-rss"));
        observability.recordMemoryBoundary("independent_rss_check");
        observability.finish("success", null);

        JsonArray samples = readRecord(observability.getOutputFile())
                .getAsJsonObject("memory").getAsJsonObject("parentProcess")
                .getAsJsonArray("samples");
        long reportedRssBytes = samples.get(0).getAsJsonObject().get("rssBytes").getAsLong();
        long independentRssBytes = readLinuxRssBytes(procStatus);
        long differenceBytes = Math.abs(reportedRssBytes - independentRssBytes);
        assertTrue("reported RSS should describe the application process, not its child",
                differenceBytes < 64L * 1024L * 1024L);
    }

    private static File write(File file, String text) throws Exception {
        File parent = file.getParentFile();
        if (!parent.isDirectory()) assertTrue(parent.mkdirs());
        Files.writeString(file.toPath(), text, StandardCharsets.UTF_8);
        return file;
    }

    private static JsonObject readRecord(File file) throws Exception {
        return JsonParser.parseString(Files.readString(file.toPath(), StandardCharsets.UTF_8))
                .getAsJsonObject();
    }

    private static String sha256(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte item : digest) result.append(String.format("%02x", item & 0xff));
        return result.toString();
    }

    private static long readLinuxRssBytes(File status) throws Exception {
        for (String line : Files.readAllLines(status.toPath(), StandardCharsets.US_ASCII)) {
            if (line.startsWith("VmRSS:")) {
                String[] parts = line.trim().split("\\s+");
                assertEquals("kB", parts[2]);
                return Long.parseLong(parts[1]) * 1024L;
            }
        }
        throw new AssertionError("VmRSS is unavailable in /proc/self/status");
    }
}