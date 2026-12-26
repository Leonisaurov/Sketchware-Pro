package mod.pranav.build;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

/** Host-only repeated measurement of the incremental observability write path. */
public final class BuildObservabilityOverheadTest {
    private static final int WARMUP_RUNS = 5;
    private static final int MEASURED_RUNS = 20;
    private static final byte[] WORKLOAD = workloadBytes();
    private static final byte[] TRANSACTION_OUTPUT = new byte[16 * 1024];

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

    private Sample runWork(File root, String condition, int run, boolean enabled)
            throws Exception {
        File outputDirectory = enabled ? outputDirectory(root, condition, run) : null;
        long startedNanos = System.nanoTime();
        BuildObservability observability = enabled ? new BuildObservability(outputDirectory) : null;
        if (observability != null) {
            observability.recordMemoryBoundary("build_start");
            observability.flush();
            observability.recordMemoryBoundary("javaCompilation_start");
        }
        long phaseStartedNanos = System.nanoTime();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(WORKLOAD);
        long phaseDurationNanos = System.nanoTime() - phaseStartedNanos;
        long elapsedNanos;
        if (observability != null) {
            observability.recordPhase("javaCompilation", phaseDurationNanos);
            observability.recordMemoryBoundary("javaCompilation_end");
            observability.flush();
            observability.recordCompilerInvocation(new CompilerInvocationMetrics("r8", 1,
                    1, null, 0, null, null, 2, null, 1, null, 0,
                    null, null, "overhead-fixture", null, null, null, null, 2));
            observability.recordMemoryBoundary("r8_end");
            observability.flush();
            observability.finish("success", null);
            elapsedNanos = System.nanoTime() - startedNanos;
            return new Sample(elapsedNanos, Files.size(observability.getOutputFile()),
                    phaseDurationNanos, digest);
        }
        elapsedNanos = System.nanoTime() - startedNanos;
        return new Sample(elapsedNanos, 0, phaseDurationNanos, digest);
    }

    private Sample runTransaction(File root, String condition, int run, boolean enabled)
            throws Exception {
        File workspace = new File(root, condition + "-workspace");
        File output = new File(workspace, "app.apk");
        File resultDirectory = enabled ? outputDirectory(root, condition, run) : null;
        long startedNanos = System.nanoTime();
        BuildObservability observability = enabled ? new BuildObservability(resultDirectory) : null;
        if (observability != null) {
            observability.recordMemoryBoundary("build_start");
            observability.flush();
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
            observability.flush();
            observability.finish("success", null);
            long elapsedNanos = System.nanoTime() - startedNanos;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output.toPath()));
            return new Sample(elapsedNanos, Files.size(observability.getOutputFile()), 0, digest);
        }
        long elapsedNanos = System.nanoTime() - startedNanos;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output.toPath()));
        return new Sample(elapsedNanos, 0, 0, digest);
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
        System.out.printf("overhead[%s]: warmups=%d samples=%d baselineP50Ms=%.3f "
                        + "instrumentedP50Ms=%.3f pairedDeltaP50Ms=%.3f "
                        + "pairedDeltaP90Ms=%.3f medianDeltaPercent=%.2f "
                        + "phaseP50Ms=%.3f/%.3f recordBytesP50=%d%n",
                label, WARMUP_RUNS, enabled.size(), baselineMedian / 1_000_000.0,
                instrumentedMedian / 1_000_000.0, overheadMedian / 1_000_000.0,
                percentile(pairedOverheadNanos, 0.90) / 1_000_000.0,
                relativeOverhead, percentile(baselinePhaseNanos, 0.50) / 1_000_000.0,
                percentile(instrumentedPhaseNanos, 0.50) / 1_000_000.0,
                percentile(recordBytes, 0.50));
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

        private Sample(long durationNanos, long recordBytes, long phaseDurationNanos,
                byte[] digest) {
            this.durationNanos = durationNanos;
            this.recordBytes = recordBytes;
            this.phaseDurationNanos = phaseDurationNanos;
            this.digest = digest;
        }
    }
}