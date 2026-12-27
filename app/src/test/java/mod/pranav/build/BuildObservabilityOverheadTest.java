package mod.pranav.build;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Host-only repeated measurement of the incremental observability write path. */
public final class BuildObservabilityOverheadTest {
    private static final int WARMUP_RUNS = 5;
    private static final int MEASURED_RUNS = 20;
    private static final long UNAVAILABLE_DELTA = Long.MIN_VALUE;
    private static final byte[] WORKLOAD = workloadBytes();
    private static final byte[] TRANSACTION_OUTPUT = new byte[16 * 1024];
    private static final AllocationMeter ALLOCATION_METER = AllocationMeter.create();

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void reportsPairedHostOverheadForDeterministicWorkAndTransaction() throws Exception {
        File root = temporaryFolder.newFolder("observability-overhead");
        List<Sample> workDisabled = new ArrayList<>();
        List<Sample> workEnabled = new ArrayList<>();
        List<Sample> transactionDisabled = new ArrayList<>();
        List<Sample> transactionEnabled = new ArrayList<>();
        byte[] expectedDigest = null;
        byte[] expectedTransactionDigest = null;

        for (int run = -WARMUP_RUNS; run < MEASURED_RUNS; run++) {
            boolean enabledFirst = (run & 1) == 0;
            Sample first = runWork(root,
                    enabledFirst ? "work-enabled" : "work-disabled", run, enabledFirst);
            Sample second = runWork(root,
                    enabledFirst ? "work-disabled" : "work-enabled", run, !enabledFirst);
            if (run >= 0) {
                Sample enabled = enabledFirst ? first : second;
                Sample disabled = enabledFirst ? second : first;
                if (expectedDigest == null) expectedDigest = disabled.digest;
                assertArrayEquals(expectedDigest, disabled.digest);
                assertArrayEquals(expectedDigest, enabled.digest);
                workEnabled.add(enabled);
                workDisabled.add(disabled);
            }

            Sample transactionFirst = runTransaction(root,
                    enabledFirst ? "transaction-enabled" : "transaction-disabled", run,
                    enabledFirst);
            Sample transactionSecond = runTransaction(root,
                    enabledFirst ? "transaction-disabled" : "transaction-enabled", run,
                    !enabledFirst);
            if (run >= 0) {
                transactionEnabled.add(enabledFirst ? transactionFirst : transactionSecond);
                transactionDisabled.add(enabledFirst ? transactionSecond : transactionFirst);
                Sample enabled = enabledFirst ? transactionFirst : transactionSecond;
                Sample disabled = enabledFirst ? transactionSecond : transactionFirst;
                if (expectedTransactionDigest == null) {
                    expectedTransactionDigest = disabled.digest;
                }
                assertArrayEquals(expectedTransactionDigest, disabled.digest);
                assertArrayEquals(expectedTransactionDigest, enabled.digest);
            }
        }

        report("deterministic-sha256-workload", workDisabled, workEnabled);
        report("artifact-transaction", transactionDisabled, transactionEnabled);
        assertTrue("both measurements should include repeated paired runs",
                workEnabled.size() == MEASURED_RUNS
                        && transactionEnabled.size() == MEASURED_RUNS);
    }

    @Test
    public void childSampleFlushStreamsGrowingReportWithoutFullStringCopies() throws Exception {
        assertNotNull("Host allocation counters are required for this measurement",
                ALLOCATION_METER);
        File outputDirectory = temporaryFolder.newFolder("child-sample-streaming");
        BuildObservability observability = new BuildObservability(outputDirectory);
        observability.flush();
        int sampleCount = 1_024;
        for (int index = 0; index < sampleCount; index++) {
            observability.recordChildCompilerMemorySample(1234, 9988,
                    index * 1_000_000L, 300L * 1024L * 1024L, 280_000,
                    "proc_smaps_rollup", 180_000, 900L * 1024L * 1024L,
                    250_000L, null);
        }
        observability.flush();

        long threadId = Thread.currentThread().getId();
        int repetitions = 3;
        long[] streamedAllocations = new long[repetitions];
        long[] streamedDurations = new long[repetitions];
        long[] legacyAllocations = new long[repetitions];
        for (int repetition = 0; repetition < repetitions; repetition++) {
            long streamedStart = threadAllocatedBytes(threadId);
            long flushStartedNanos = System.nanoTime();
            observability.flush();
            streamedDurations[repetition] = System.nanoTime() - flushStartedNanos;
            streamedAllocations[repetition] = allocationDelta(threadId, streamedStart);
            legacyAllocations[repetition] =
                    measureLegacyStringSerialization(observability, threadId);
        }
        Arrays.sort(streamedAllocations);
        Arrays.sort(streamedDurations);
        Arrays.sort(legacyAllocations);
        long streamedAllocatedBytes = streamedAllocations[repetitions / 2];
        long streamedNanos = streamedDurations[repetitions / 2];
        long legacyAllocatedBytes = legacyAllocations[repetitions / 2];
        long recordBytes = Files.size(observability.getOutputFile().toPath());
        JsonObject record = JsonParser.parseString(new String(
                Files.readAllBytes(observability.getOutputFile().toPath()),
                StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject child = record.getAsJsonObject("memory")
                .getAsJsonObject("childCompilerProcess");

        System.out.printf(Locale.ROOT,
                "child-sample serialization: repetitions=%d samples=%d recordBytes=%d "
                        + "legacyStringAndBytes=%d streamedFlushAllocated=%d "
                        + "savedBytes=%d streamedFlushMs=%.3f%n",
                repetitions, sampleCount, recordBytes, legacyAllocatedBytes, streamedAllocatedBytes,
                legacyAllocatedBytes - streamedAllocatedBytes, streamedNanos / 1_000_000.0);
        assertTrue("Streamed flush should avoid at least one full report-sized copy",
                legacyAllocatedBytes - streamedAllocatedBytes >= recordBytes);
        assertTrue("Child sample count changed during streaming serialization",
                child.get("sampleCount").getAsInt() == sampleCount);
        assertTrue("Child samples were truncated during streaming serialization",
                child.getAsJsonArray("samples").size() == sampleCount);
        observability.finish("success", null);
    }

    private static long measureLegacyStringSerialization(BuildObservability observability,
            long threadId) throws Exception {
        Field recordField = BuildObservability.class.getDeclaredField("record");
        recordField.setAccessible(true);
        JsonObject record = (JsonObject) recordField.get(observability);
        Field gsonField = BuildObservability.class.getDeclaredField("GSON");
        gsonField.setAccessible(true);
        Gson gson = (Gson) gsonField.get(null);
        long allocatedBytesStart = threadAllocatedBytes(threadId);
        String json = gson.toJson(record);
        byte[] encoded = json.getBytes(StandardCharsets.UTF_8);
        long allocatedBytes = allocationDelta(threadId, allocatedBytesStart);
        assertTrue(json.length() > 0 && encoded.length > 0);
        return allocatedBytes;
    }

    private Sample runWork(File root, String condition, int run, boolean enabled)
            throws Exception {
        File outputDirectory = enabled ? outputDirectory(root, condition, run) : null;
        long threadId = Thread.currentThread().getId();
        long allocatedBytesStart = threadAllocatedBytes(threadId);
        long startedNanos = System.nanoTime();
        long serializationAndFlushNanos = 0;
        BuildObservability observability = enabled ? new BuildObservability(outputDirectory) : null;
        if (observability != null) {
            observability.recordMemoryBoundary("build_start");
            long flushStartedNanos = System.nanoTime();
            observability.flush();
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
            observability.recordMemoryBoundary("javaCompilation_start");
        }
        long phaseStartedNanos = System.nanoTime();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(WORKLOAD);
        long phaseDurationNanos = System.nanoTime() - phaseStartedNanos;
        long elapsedNanos;
        if (observability != null) {
            observability.recordPhase("javaCompilation", phaseDurationNanos);
            observability.recordMemoryBoundary("javaCompilation_end");
            long flushStartedNanos = System.nanoTime();
            observability.flush();
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
            observability.recordCompilerInvocation(new CompilerInvocationMetrics("r8", 1,
                    1, null, 0, null, null, 2, null, 1, null, 0,
                    null, null, "overhead-fixture", null, null, null, null, 2));
            observability.recordMemoryBoundary("r8_end");
            flushStartedNanos = System.nanoTime();
            observability.flush();
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
            flushStartedNanos = System.nanoTime();
            observability.finish("success", null);
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
            elapsedNanos = System.nanoTime() - startedNanos;
            long allocatedBytes = allocationDelta(threadId, allocatedBytesStart);
            long rssBytes = readProcessRssBytes();
            return new Sample(elapsedNanos,
                    Files.size(observability.getOutputFile().toPath()), phaseDurationNanos,
                    digest, serializationAndFlushNanos, allocatedBytes, rssBytes);
        }
        elapsedNanos = System.nanoTime() - startedNanos;
        long allocatedBytes = allocationDelta(threadId, allocatedBytesStart);
        long rssBytes = readProcessRssBytes();
        return new Sample(elapsedNanos, 0, phaseDurationNanos, digest, 0,
                allocatedBytes, rssBytes);
    }

    private Sample runTransaction(File root, String condition, int run, boolean enabled)
            throws Exception {
        File workspace = new File(root, condition + "-workspace");
        File output = new File(workspace, "app.apk");
        File resultDirectory = enabled ? outputDirectory(root, condition, run) : null;
        Files.createDirectories(workspace.toPath());
        long threadId = Thread.currentThread().getId();
        long allocatedBytesStart = threadAllocatedBytes(threadId);
        long startedNanos = System.nanoTime();
        long serializationAndFlushNanos = 0;
        BuildObservability observability = enabled ? new BuildObservability(resultDirectory) : null;
        if (observability != null) {
            observability.recordMemoryBoundary("build_start");
            long flushStartedNanos = System.nanoTime();
            observability.flush();
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
        }
        BuildArtifactTransaction.MetricsListener listener = observability == null ? null
                : observability::recordTransactionMetric;
        long publicationStartedNanos = System.nanoTime();
        try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(workspace,
                Collections.singletonList(output), () -> false, listener)) {
            File staged = transaction.getStagingFile(output);
            Files.write(staged.toPath(), TRANSACTION_OUTPUT);
            transaction.publishStagedFile(staged, output);
            transaction.commit(Collections.singletonList(output));
        }
        long publicationDurationNanos = System.nanoTime() - publicationStartedNanos;
        if (observability != null) {
            observability.recordPhase("publication", publicationDurationNanos);
            observability.recordMemoryBoundary("publication_end");
            long flushStartedNanos = System.nanoTime();
            observability.flush();
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
            flushStartedNanos = System.nanoTime();
            observability.finish("success", null);
            serializationAndFlushNanos += System.nanoTime() - flushStartedNanos;
            long elapsedNanos = System.nanoTime() - startedNanos;
            long allocatedBytes = allocationDelta(threadId, allocatedBytesStart);
            long rssBytes = readProcessRssBytes();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output.toPath()));
            return new Sample(elapsedNanos, Files.size(observability.getOutputFile().toPath()),
                    0, digest, serializationAndFlushNanos, allocatedBytes, rssBytes);
        }
        long elapsedNanos = System.nanoTime() - startedNanos;
        long allocatedBytes = allocationDelta(threadId, allocatedBytesStart);
        long rssBytes = readProcessRssBytes();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output.toPath()));
        return new Sample(elapsedNanos, 0, 0, digest, 0, allocatedBytes, rssBytes);
    }

    private File outputDirectory(File root, String condition, int run) throws Exception {
        File output = new File(new File(root, condition), "run-" + run);
        Files.createDirectories(output.toPath());
        return output;
    }

    private static byte[] workloadBytes() {
        byte[] bytes = new byte[4 * 1024 * 1024];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) (index * 31 + 17);
        }
        return bytes;
    }

    private static long threadAllocatedBytes(long threadId) {
        return ALLOCATION_METER == null ? -1
                : ALLOCATION_METER.getThreadAllocatedBytes(threadId);
    }

    private static long allocationDelta(long threadId, long startBytes) {
        long endBytes = threadAllocatedBytes(threadId);
        return startBytes < 0 || endBytes < 0 ? -1 : endBytes - startBytes;
    }

    private static long readProcessRssBytes() throws Exception {
        File procStatus = new File("/proc/self/status");
        if (!procStatus.isFile()) return -1;
        for (String line : Files.readAllLines(procStatus.toPath(), StandardCharsets.US_ASCII)) {
            if (line.startsWith("VmRSS:")) {
                String[] parts = line.trim().split("\\s+");
                return Long.parseLong(parts[1]) * 1024;
            }
        }
        return -1;
    }

    private static void report(String label, List<Sample> disabled, List<Sample> enabled) {
        long[] baselineNanos = durations(disabled);
        long[] instrumentedNanos = durations(enabled);
        long[] pairedOverheadNanos = new long[enabled.size()];
        long[] recordBytes = new long[enabled.size()];
        for (int index = 0; index < enabled.size(); index++) {
            pairedOverheadNanos[index] = enabled.get(index).durationNanos
                    - disabled.get(index).durationNanos;
            recordBytes[index] = enabled.get(index).recordBytes;
        }
        long baselineMedian = percentile(baselineNanos, 0.50);
        long instrumentedMedian = percentile(instrumentedNanos, 0.50);
        long[] baselinePhaseNanos = phaseDurations(disabled);
        long[] instrumentedPhaseNanos = phaseDurations(enabled);
        long overheadMedian = percentile(pairedOverheadNanos, 0.50);
        double relativeOverhead = baselineMedian == 0 ? Double.NaN
                : overheadMedian * 100.0 / baselineMedian;
        long[] baselineAllocations = allocatedBytes(disabled);
        long[] instrumentedAllocations = allocatedBytes(enabled);
        long[] baselineRss = rssBytes(disabled);
        long[] instrumentedRss = rssBytes(enabled);
        long[] allocationDeltas = pairedDeltas(baselineAllocations, instrumentedAllocations);
        long[] rssDeltas = pairedDeltas(baselineRss, instrumentedRss);
        long[] serializationAndFlushNanos = serializationAndFlushNanos(enabled);
        System.out.printf(Locale.ROOT,
                "overhead[%s]: warmups=%d samples=%d baselineP50Ms=%.3f "
                        + "baselineP90MinusP10Ms=%.3f instrumentedP50Ms=%.3f "
                        + "instrumentedP90MinusP10Ms=%.3f pairedDeltaP50Ms=%.3f "
                        + "pairedDeltaP90Ms=%.3f medianDeltaPercent=%.2f "
                        + "phaseP50Ms=%.3f/%.3f flushP50Ms=%s recordBytesP50=%d "
                        + "allocationP50KiB=%s/%s pairedAllocationDeltaP50KiB=%s "
                        + "rssP50KiB=%s/%s pairedRssDeltaP50KiB=%s%n",
                label, WARMUP_RUNS, enabled.size(), baselineMedian / 1_000_000.0,
                (percentile(baselineNanos, 0.90) - percentile(baselineNanos, 0.10))
                        / 1_000_000.0,
                instrumentedMedian / 1_000_000.0,
                (percentile(instrumentedNanos, 0.90) - percentile(instrumentedNanos, 0.10))
                        / 1_000_000.0,
                overheadMedian / 1_000_000.0,
                percentile(pairedOverheadNanos, 0.90) / 1_000_000.0,
                relativeOverhead, percentile(baselinePhaseNanos, 0.50) / 1_000_000.0,
                percentile(instrumentedPhaseNanos, 0.50) / 1_000_000.0,
                milliseconds(percentile(serializationAndFlushNanos, 0.50)),
                percentile(recordBytes, 0.50),
                kibibytes(percentileOrUnavailable(baselineAllocations, 0.50)),
                kibibytes(percentileOrUnavailable(instrumentedAllocations, 0.50)),
                signedKibibytes(percentileDeltaOrUnavailable(allocationDeltas, 0.50)),
                kibibytes(percentileOrUnavailable(baselineRss, 0.50)),
                kibibytes(percentileOrUnavailable(instrumentedRss, 0.50)),
                signedKibibytes(percentileDeltaOrUnavailable(rssDeltas, 0.50)));
    }

    private static long[] durations(List<Sample> samples) {
        long[] values = new long[samples.size()];
        for (int index = 0; index < samples.size(); index++) {
            values[index] = samples.get(index).durationNanos;
        }
        return values;
    }

    private static long[] phaseDurations(List<Sample> samples) {
        long[] values = new long[samples.size()];
        for (int index = 0; index < samples.size(); index++) {
            values[index] = samples.get(index).phaseDurationNanos;
        }
        return values;
    }

    private static long[] allocatedBytes(List<Sample> samples) {
        long[] values = new long[samples.size()];
        for (int index = 0; index < samples.size(); index++) {
            values[index] = samples.get(index).allocatedBytes;
        }
        return values;
    }

    private static long[] rssBytes(List<Sample> samples) {
        long[] values = new long[samples.size()];
        for (int index = 0; index < samples.size(); index++) {
            values[index] = samples.get(index).rssBytes;
        }
        return values;
    }

    private static long[] serializationAndFlushNanos(List<Sample> samples) {
        long[] values = new long[samples.size()];
        for (int index = 0; index < samples.size(); index++) {
            values[index] = samples.get(index).serializationAndFlushNanos;
        }
        return values;
    }

    private static long[] pairedDeltas(long[] baseline, long[] instrumented) {
        long[] values = new long[baseline.length];
        for (int index = 0; index < baseline.length; index++) {
            values[index] = baseline[index] < 0 || instrumented[index] < 0
                    ? UNAVAILABLE_DELTA
                    : instrumented[index] - baseline[index];
        }
        return values;
    }

    private static long percentileOrUnavailable(long[] values, double percentile) {
        for (long value : values) {
            if (value < 0) return -1;
        }
        return percentile(values, percentile);
    }

    private static long percentileDeltaOrUnavailable(long[] values, double percentile) {
        for (long value : values) {
            if (value == UNAVAILABLE_DELTA) return UNAVAILABLE_DELTA;
        }
        return percentile(values, percentile);
    }

    private static String milliseconds(long nanos) {
        return nanos < 0 ? "n/a" : String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0);
    }

    private static String kibibytes(long bytes) {
        return bytes < 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", bytes / 1024.0);
    }

    private static String signedKibibytes(long bytes) {
        return bytes == UNAVAILABLE_DELTA ? "n/a"
                : String.format(Locale.ROOT, "%.2f", bytes / 1024.0);
    }

    private static final class AllocationMeter {
        private final Object bean;
        private final Method getThreadAllocatedBytes;

        private AllocationMeter(Object bean, Method getThreadAllocatedBytes) {
            this.bean = bean;
            this.getThreadAllocatedBytes = getThreadAllocatedBytes;
        }

        private static AllocationMeter create() {
            try {
                Class<?> managementFactory = Class.forName("java.lang.management.ManagementFactory");
                Object bean = managementFactory.getMethod("getThreadMXBean").invoke(null);
                Class<?> allocationBean = Class.forName("com.sun.management.ThreadMXBean");
                if (!allocationBean.isInstance(bean)) return null;
                if (!Boolean.TRUE.equals(allocationBean.getMethod(
                        "isThreadAllocatedMemorySupported").invoke(bean))) return null;
                if (!Boolean.TRUE.equals(allocationBean.getMethod(
                        "isThreadAllocatedMemoryEnabled").invoke(bean))) {
                    allocationBean.getMethod("setThreadAllocatedMemoryEnabled", boolean.class)
                            .invoke(bean, true);
                }
                return new AllocationMeter(bean,
                        allocationBean.getMethod("getThreadAllocatedBytes", long.class));
            } catch (ReflectiveOperationException | SecurityException error) {
                return null;
            }
        }

        private long getThreadAllocatedBytes(long threadId) {
            try {
                Object value = getThreadAllocatedBytes.invoke(bean, threadId);
                return value instanceof Long ? (Long) value : -1;
            } catch (ReflectiveOperationException | SecurityException error) {
                return -1;
            }
        }
    }

    private static long percentile(long[] values, double percentile) {
        long[] sorted = Arrays.copyOf(values, values.length);
        Arrays.sort(sorted);
        int index = Math.max(0, (int) Math.ceil(percentile * sorted.length) - 1);
        return sorted[index];
    }

    private static final class Sample {
        private final long durationNanos;
        private final long recordBytes;
        private final long phaseDurationNanos;
        private final byte[] digest;
        private final long serializationAndFlushNanos;
        private final long allocatedBytes;
        private final long rssBytes;

        private Sample(long durationNanos, long recordBytes, long phaseDurationNanos,
                byte[] digest, long serializationAndFlushNanos, long allocatedBytes,
                long rssBytes) {
            this.durationNanos = durationNanos;
            this.recordBytes = recordBytes;
            this.phaseDurationNanos = phaseDurationNanos;
            this.digest = digest;
            this.serializationAndFlushNanos = serializationAndFlushNanos;
            this.allocatedBytes = allocatedBytes;
            this.rssBytes = rssBytes;
        }
    }
}