package mod.pranav.build;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Adler32;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public final class HotSpotRetryLifecycleIntegrationTest {
    private static final long CHILD_HEAP_LIMIT_BYTES = 32L * 1024L * 1024L;
    private static final long PROCESS_TIMEOUT_SECONDS = 10;

    @Test
    public void childHeapSpaceFailureRetriesOnceAndPublishesCompleteOutputs() throws Exception {
        File root = Files.createTempDirectory("hotspot-retry-success").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        writePublishedOutputs(outputDirectory, mappingFile);
        CompilationFileStaging staging = new CompilationFileStaging(request(
                outputDirectory, mappingFile, 4));
        boolean published = false;
        try {
            staging.prepare();
            List<Integer> workerCounts = new ArrayList<>();
            List<Integer> retryFromWorkerCounts = new ArrayList<>();
            List<FixtureResult> fixtureResults = new ArrayList<>();
            HotSpotRetryExecutor.Outcome outcome = HotSpotRetryExecutor.execute(
                    request(outputDirectory, mappingFile, 4), staging, () -> false,
                    currentRequest -> {
                        workerCounts.add(currentRequest.getWorkerCount());
                        if (workerCounts.size() == 2) {
                            assertEquals(0, staging.getStagedOutputDirectory().list().length);
                            assertFalse(staging.getStagedMappingFile().exists());
                            assertPublishedOutputsEqual(outputDirectory, mappingFile,
                                    "previous dex".getBytes(StandardCharsets.UTF_8),
                                    "previous mapping\n");
                        }
                        String mode = workerCounts.size() == 1 ? "heap-space" : "success";
                        HotSpotRetryExecutor.ChildResult result = runFixtureAttempt(staging,
                                currentRequest, mode);
                        fixtureResults.add(new FixtureResult(result.exitCode, result.output));
                        if (workerCounts.size() == 1) {
                            assertTrue(new File(staging.getStagedOutputDirectory(),
                                    "partial.dex").isFile());
                            assertTrue(staging.getStagedMappingFile().isFile());
                        }
                        return result;
                    }, retryFromWorkerCounts::add);

            assertEquals(Arrays.asList(4, 1), workerCounts);
            assertEquals(Arrays.asList(4), retryFromWorkerCounts);
            assertEquals(1, outcome.retryCount);
            assertEquals(4, outcome.retryFromWorkerCount);
            assertEquals(HotSpotRetryPolicy.RETRY_WORKER_COUNT,
                    outcome.request.getWorkerCount());
            assertNotNull(outcome.childResult);
            assertEquals(0, outcome.childResult.exitCode);
            FixtureResult firstAttempt = fixtureResults.get(0);
            assertEquals(1, firstAttempt.exitCode);
            assertTrue(firstAttempt.output.contains("FIXTURE_WORKERS=4"));
            assertTrue(firstAttempt.output.contains("FIXTURE_HEAP_MAX="));
            long reportedHeapBytes = reportedHeapBytes(firstAttempt.output);
            assertTrue("Child heap must be positive and no larger than -Xmx32m",
                    reportedHeapBytes > 0 && reportedHeapBytes <= CHILD_HEAP_LIMIT_BYTES);
            assertTrue(firstAttempt.output.contains(
                    "java.lang.OutOfMemoryError: Java heap space"));
            assertTrue(HotSpotRetryPolicy.isHeapPressureOutOfMemory(firstAttempt.exitCode,
                    firstAttempt.output));
            FixtureResult retry = fixtureResults.get(1);
            assertTrue(retry.output.contains("FIXTURE_WORKERS=1"));
            assertTrue(retry.output.contains("FIXTURE_OUTPUTS=2-dex-files-and-mapping"));
            assertCompleteFixtureOutputs(staging.getStagedOutputDirectory(),
                    staging.getStagedMappingFile());
            assertPublishedOutputsEqual(outputDirectory, mappingFile,
                    "previous dex".getBytes(StandardCharsets.UTF_8), "previous mapping\n");

            staging.publish();
            published = true;
            assertCompleteFixtureOutputs(outputDirectory, mappingFile);
        } finally {
            if (published) staging.cleanupStaging();
            else staging.cleanupFailedOutputs();
            deleteRecursively(root);
        }
    }

    @Test
    public void failedOneWorkerRetryStopsAndPreservesPublishedOutputs() throws Exception {
        File root = Files.createTempDirectory("hotspot-retry-failure").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        writePublishedOutputs(outputDirectory, mappingFile);
        CompilationFileStaging staging = new CompilationFileStaging(request(
                outputDirectory, mappingFile, 4));
        try {
            staging.prepare();
            List<Integer> workerCounts = new ArrayList<>();
            List<FixtureResult> fixtureResults = new ArrayList<>();
            HotSpotRetryExecutor.Outcome outcome = HotSpotRetryExecutor.execute(
                    request(outputDirectory, mappingFile, 4), staging, () -> false,
                    currentRequest -> {
                        workerCounts.add(currentRequest.getWorkerCount());
                        HotSpotRetryExecutor.ChildResult result = runFixtureAttempt(staging,
                                currentRequest, "heap-space");
                        fixtureResults.add(new FixtureResult(result.exitCode, result.output));
                        return result;
                    }, null);
            assertEquals(Arrays.asList(4, 1), workerCounts);
            assertEquals(1, outcome.retryCount);
            assertEquals(1, outcome.request.getWorkerCount());
            assertNotNull(outcome.childResult);
            assertTrue(HotSpotRetryPolicy.isHeapPressureOutOfMemory(
                    outcome.childResult.exitCode, outcome.childResult.output));
            assertTrue(fixtureResults.get(1).output.contains("FIXTURE_WORKERS=1"));
        } finally {
            staging.cleanupFailedOutputs();
            assertFalse(staging.getStagedOutputDirectory().exists());
            assertFalse(staging.getStagedMappingFile().exists());
            assertPublishedOutputsEqual(outputDirectory, mappingFile,
                    "previous dex".getBytes(StandardCharsets.UTF_8), "previous mapping\n");
            deleteRecursively(root);
        }
    }

    @Test
    public void unrelatedChildProcessErrorsNeverActivateHeapRetry() throws Exception {
        String[][] failures = {
                {"syntax-error", "Syntax error", "2"},
                {"missing-dependency", "NoClassDefFoundError", "3"},
                {"invalid-configuration", "Invalid configuration", "4"}
        };
        File root = Files.createTempDirectory("hotspot-retry-unrelated").toFile();
        CompilationFileStaging staging = new CompilationFileStaging(request(
                new File(root, "dex"), new File(root, "mapping.txt"), 4));
        for (String[] failure : failures) {
            int[] attempts = {0};
            HotSpotRetryExecutor.Outcome outcome = HotSpotRetryExecutor.execute(
                    request(new File(root, "dex"), new File(root, "mapping.txt"), 4),
                    staging, () -> false, currentRequest -> {
                        attempts[0]++;
                        FixtureResult fixtureResult = runFixture(failure[0]);
                        return new HotSpotRetryExecutor.ChildResult(fixtureResult.exitCode,
                                -1, false, fixtureResult.output);
                    }, null);
            assertEquals(1, attempts[0]);
            assertNotNull(outcome.childResult);
            assertEquals(Integer.parseInt(failure[2]), outcome.childResult.exitCode);
            FixtureResult result = new FixtureResult(outcome.childResult.exitCode,
                    outcome.childResult.output);
            assertTrue(result.output.contains(failure[1]));
            assertEquals(0, outcome.retryCount);
            assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(result.exitCode,
                    result.output));
        }
        deleteRecursively(root);
    }

    @Test
    public void cancellationTerminatesChildAndCleansStagingWithoutRetry() throws Exception {
        File root = Files.createTempDirectory("hotspot-retry-cancel").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        File childLog = new File(root, "child.log");
        writePublishedOutputs(outputDirectory, mappingFile);
        CompilationFileStaging staging = new CompilationFileStaging(request(
                outputDirectory, mappingFile, 4));
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        AtomicReference<Process> childReference = new AtomicReference<>();
        try {
            staging.prepare();
            HotSpotRetryExecutor.Outcome outcome = HotSpotRetryExecutor.execute(
                    request(outputDirectory, mappingFile, 4), staging,
                    cancellationRequested::get, currentRequest -> {
                        Process child = startFixture(childLog, "hang",
                                staging.getStagedOutputDirectory().getAbsolutePath(),
                                staging.getStagedMappingFile().getAbsolutePath(),
                                Integer.toString(currentRequest.getWorkerCount()));
                        childReference.set(child);
                        waitForReady(childLog, child);
                        assertTrue(child.isAlive());
                        assertTrue(new File(staging.getStagedOutputDirectory(),
                                "partial.dex").isFile());
                        cancellationRequested.set(true);
                        child.destroy();
                        if (!child.waitFor(5, TimeUnit.SECONDS)) {
                            child.destroyForcibly();
                            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                        }
                        String output = new String(Files.readAllBytes(childLog.toPath()),
                                StandardCharsets.UTF_8);
                        return new HotSpotRetryExecutor.ChildResult(child.exitValue(), -1,
                                false, output);
                    }, null);
            Process child = childReference.get();
            assertNotNull(child);
            assertFalse(child.isAlive());
            assertTrue(outcome.cancelled);
            assertEquals(0, outcome.retryCount);
            int exitCode = child.exitValue();
            String output = outcome.childResult.output;
            assertTrue(HotSpotRetryPolicy.isProcessTerminationExitCode(exitCode));
            assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(exitCode, output));
            assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(0,
                    exitCode, true, true, 4));
        } finally {
            Process child = childReference.get();
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
            staging.cleanupFailedOutputs();
            assertFalse(staging.getStagedOutputDirectory().exists());
            assertFalse(staging.getStagedMappingFile().exists());
            assertPublishedOutputsEqual(outputDirectory, mappingFile,
                    "previous dex".getBytes(StandardCharsets.UTF_8), "previous mapping\n");
            deleteRecursively(root);
        }
    }

    private static FixtureResult runFixture(String mode, String... arguments)
            throws IOException, InterruptedException {
        Process child = startFixture(null, mode, arguments);
        if (!child.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            child.waitFor(5, TimeUnit.SECONDS);
            throw new AssertionError("Child fixture timed out: " + mode);
        }
        String output = new String(child.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        return new FixtureResult(child.exitValue(), output);
    }

    private static HotSpotRetryExecutor.ChildResult runFixtureAttempt(
            CompilationFileStaging staging, CompilationRequest request, String mode)
            throws IOException, InterruptedException {
        FixtureResult result = runFixture(mode,
                staging.getStagedOutputDirectory().getAbsolutePath(),
                staging.getStagedMappingFile().getAbsolutePath(),
                Integer.toString(request.getWorkerCount()));
        return new HotSpotRetryExecutor.ChildResult(result.exitCode, -1, false, result.output);
    }

    private static Process startFixture(File outputFile, String mode, String... arguments)
            throws IOException {
        List<String> command = new ArrayList<>();
        command.add(new File(System.getProperty("java.home"), "bin/java").getAbsolutePath());
        command.add("-Xms8m");
        command.add("-Xmx32m");
        command.add("-XX:+UseSerialGC");
        command.add("-cp");
        command.add(fixtureClasspath());
        command.add(HotSpotChildProcessFixture.class.getName());
        command.add(mode);
        command.addAll(Arrays.asList(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (outputFile != null) builder.redirectOutput(outputFile);
        return builder.start();
    }

    private static String fixtureClasspath() throws IOException {
        try {
            String fixtureLocation = new File(HotSpotChildProcessFixture.class
                    .getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
            return System.getProperty("java.class.path") + File.pathSeparator + fixtureLocation;
        } catch (URISyntaxException error) {
            throw new IOException("Could not locate the child-process fixture", error);
        }
    }

    private static void waitForReady(File childLog, Process child)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline && child.isAlive()) {
            if (childLog.isFile()) {
                String output = new String(Files.readAllBytes(childLog.toPath()),
                        StandardCharsets.UTF_8);
                if (output.contains("READY")) return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Child fixture did not become ready");
    }

    private static long reportedHeapBytes(String output) {
        String prefix = "FIXTURE_HEAP_MAX=";
        int valueStart = output.indexOf(prefix) + prefix.length();
        int valueEnd = output.indexOf('\n', valueStart);
        if (valueEnd < 0) valueEnd = output.length();
        return Long.parseLong(output.substring(valueStart, valueEnd).trim());
    }

    private static CompilationRequest request(File outputDirectory, File mappingFile,
            int workerCount) {
        return new CompilationRequest("hotspot-retry-lifecycle-test",
                new String[0], new String[0], new String[0], new String[0], 26,
                workerCount, outputDirectory.getAbsolutePath(), mappingFile.getAbsolutePath());
    }

    private static void writePublishedOutputs(File outputDirectory, File mappingFile)
            throws IOException {
        Files.createDirectories(outputDirectory.toPath());
        Files.write(new File(outputDirectory, "classes.dex").toPath(),
                "previous dex".getBytes(StandardCharsets.UTF_8));
        Files.write(mappingFile.toPath(), "previous mapping\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void assertPublishedOutputsEqual(File outputDirectory, File mappingFile,
            byte[] expectedDex, String expectedMapping) throws IOException {
        assertArrayEquals(expectedDex, Files.readAllBytes(
                new File(outputDirectory, "classes.dex").toPath()));
        assertEquals(expectedMapping, new String(Files.readAllBytes(mappingFile.toPath()),
                StandardCharsets.UTF_8));
    }

    private static void assertCompleteFixtureOutputs(File outputDirectory, File mappingFile)
            throws Exception {
        assertNotNull(outputDirectory.list());
        assertEquals(2, outputDirectory.list().length);
        assertValidDex(new File(outputDirectory, "classes.dex"));
        assertValidDex(new File(outputDirectory, "classes2.dex"));
        assertEquals("# successful one-worker fixture\n",
                new String(Files.readAllBytes(mappingFile.toPath()), StandardCharsets.UTF_8));
    }

    private static void assertValidDex(File dexFile) throws Exception {
        byte[] bytes = Files.readAllBytes(dexFile.toPath());
        assertEquals(140, bytes.length);
        assertEquals("dex\n035\0", new String(bytes, 0, 8, StandardCharsets.US_ASCII));
        ByteBuffer dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(bytes.length, dex.getInt(32));
        assertEquals(112, dex.getInt(36));
        assertEquals(0x12345678, dex.getInt(40));
        assertEquals(112, dex.getInt(52));
        assertEquals(2, dex.getInt(112));
        assertEquals(0, dex.getShort(116));
        assertEquals(1, dex.getInt(120));
        assertEquals(0, dex.getInt(124));
        assertEquals(0x1000, dex.getShort(128));
        assertEquals(1, dex.getInt(132));
        assertEquals(112, dex.getInt(136));
        assertArrayEquals(MessageDigest.getInstance("SHA-1")
                        .digest(Arrays.copyOfRange(bytes, 32, bytes.length)),
                Arrays.copyOfRange(bytes, 12, 32));
        Adler32 checksum = new Adler32();
        checksum.update(bytes, 12, bytes.length - 12);
        assertEquals(checksum.getValue(), Integer.toUnsignedLong(dex.getInt(8)));
    }

    private static void deleteRecursively(File directory) throws IOException {
        if (!directory.exists()) return;
        try (Stream<Path> paths = Files.walk(directory.toPath())) {
            Path[] orderedPaths = paths.sorted((left, right) -> right.compareTo(left))
                    .toArray(Path[]::new);
            for (Path path : orderedPaths) Files.deleteIfExists(path);
        }
    }

    private static final class FixtureResult {
        final int exitCode;
        final String output;

        FixtureResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}