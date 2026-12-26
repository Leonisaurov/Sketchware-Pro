package mod.pranav.build;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class BuildArtifactTransactionTest {
    @Test
    public void successfulCommitRecordsOneGenerationAndReplacesStaleDexFiles()
            throws Exception {
        File root = Files.createTempDirectory("build-artifact-commit").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all())) {
                replaceWorkspaceWithNewOutputs(workspace, outputs);
                File stagedApk = transaction.getStagingFile(outputs.apk);
                write(stagedApk, "new-apk-generation");
                transaction.publishStagedFile(stagedApk, outputs.apk);
                transaction.commit(outputs.all());
            }

            assertEquals("new-dex-primary", read(new File(outputs.dex, "classes.dex")));
            assertFalse(new File(outputs.dex, "classes2.dex").exists());
            assertFalse(new File(outputs.dex, "classes3.dex").exists());
            assertEquals("new-mapping", read(outputs.mapping));
            assertEquals("new-apk-generation", read(outputs.apk));

            Properties manifest = readProperties(
                    BuildArtifactTransaction.getCommitManifestPath(workspace));
            assertNotNull(manifest.getProperty("generation"));
            assertEquals("3", manifest.getProperty("artifact.count"));
            assertManifestContains(manifest, outputs.dex);
            assertManifestContains(manifest, outputs.mapping);
            assertManifestContains(manifest, outputs.apk);
            File snapshot = new File(root, "installer-cache/last-built.apk");
            BuildArtifactTransaction.snapshotCommittedFile(workspace, outputs.apk, snapshot);
            assertEquals("new-apk-generation", read(snapshot));
            assertNoPendingFiles(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void packagingFailureRestoresPriorDexMappingAndApk() throws Exception {
        File root = Files.createTempDirectory("build-artifact-package-failure").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            assertThrows(IOException.class, () -> {
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, outputs.all())) {
                    replaceWorkspaceWithNewOutputs(workspace, outputs);
                    throw new IOException("injected APK packaging failure");
                }
            });

            assertEquals("old-dex-primary", read(new File(outputs.dex, "classes.dex")));
            assertEquals("old-dex-secondary", read(new File(outputs.dex, "classes2.dex")));
            assertEquals("old-dex-stale", read(new File(outputs.dex, "classes3.dex")));
            assertEquals("old-mapping", read(outputs.mapping));
            assertEquals("old-apk", read(outputs.apk));
            assertFalse(BuildArtifactTransaction.getCommitManifestPath(workspace).exists());
            assertNoPendingFiles(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void cancellationBeforeCommitRollsBackPreparedGeneration() throws Exception {
        File root = Files.createTempDirectory("build-artifact-cancel").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            assertThrows(IOException.class, () -> {
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, outputs.all(), cancelled::get)) {
                    replaceWorkspaceWithNewOutputs(workspace, outputs);
                    File stagedApk = transaction.getStagingFile(outputs.apk);
                    write(stagedApk, "new-apk");
                    transaction.publishStagedFile(stagedApk, outputs.apk);
                    cancelled.set(true);
                    transaction.commit(outputs.all());
                }
            });

            assertEquals("old-dex-primary", read(new File(outputs.dex, "classes.dex")));
            assertEquals("old-mapping", read(outputs.mapping));
            assertEquals("old-apk", read(outputs.apk));
            assertFalse(BuildArtifactTransaction.getCommitManifestPath(workspace).exists());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void cancellationDuringPublicationPreparationRemovesThePendingFile() throws Exception {
        File root = Files.createTempDirectory("build-artifact-publication-cancel").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            assertThrows(IOException.class, () -> {
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, outputs.all(), cancelled::get)) {
                    File stagedApk = transaction.getStagingFile(outputs.apk);
                    write(stagedApk, "incomplete-new-apk");
                    cancelled.set(true);
                    transaction.publishStagedFile(stagedApk, outputs.apk);
                }
            });

            assertEquals("old-apk", read(outputs.apk));
            assertNoPendingFiles(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void cancellationAfterCommitMarkerCannotUndoTheCommittedGeneration()
            throws Exception {
        File root = Files.createTempDirectory("build-artifact-commit-cancel").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all(), cancelled::get)) {
                replaceWorkspaceWithNewOutputs(workspace, outputs);
                File stagedApk = transaction.getStagingFile(outputs.apk);
                write(stagedApk, "new-committed-apk");
                transaction.publishStagedFile(stagedApk, outputs.apk);
                transaction.commit(outputs.all(), () -> cancelled.set(true));
                assertTrue(transaction.isCommitted());
            }

            assertTrue(cancelled.get());
            assertEquals("new-dex-primary", read(new File(outputs.dex, "classes.dex")));
            assertEquals("new-mapping", read(outputs.mapping));
            assertEquals("new-committed-apk", read(outputs.apk));
            assertTrue(BuildArtifactTransaction.withCommittedOutputs(workspace,
                    () -> true));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void processInterruptionRestoresPreviousGenerationAndRecoveryIsIdempotent()
            throws Exception {
        File root = Files.createTempDirectory("build-artifact-recovery").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all());
            replaceWorkspaceWithNewOutputs(workspace, outputs);
            transaction.abandonForProcessInterruption();

            assertEquals("old-dex-primary", BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> read(new File(outputs.dex, "classes.dex"))));
            assertEquals("old-mapping", BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> read(outputs.mapping)));
            assertEquals("old-apk", read(outputs.apk));
            assertFalse(BuildArtifactTransaction.getCommitManifestPath(workspace).exists());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void corruptTransactionMarkerFailsClosedWithoutReadingMixedOutputs() throws Exception {
        File root = Files.createTempDirectory("build-artifact-corrupt-marker").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all());
            replaceWorkspaceWithNewOutputs(workspace, outputs);
            transaction.abandonForProcessInterruption();
            File marker = new File(BuildArtifactTransaction.getCommitManifestPath(workspace)
                    .getParentFile(), "active-transaction");
            Files.writeString(marker.toPath(), "not-a-generation\n", StandardCharsets.UTF_8);

            AtomicBoolean readerCalled = new AtomicBoolean();
            assertThrows(IOException.class, () -> BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> {
                        readerCalled.set(true);
                        return null;
                    }));
            assertFalse(readerCalled.get());
            assertEquals("new-dex-primary", read(new File(outputs.dex, "classes.dex")));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void corruptTransactionJournalFailsClosed() throws Exception {
        File root = Files.createTempDirectory("build-artifact-corrupt-journal").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all());
            replaceWorkspaceWithNewOutputs(workspace, outputs);
            transaction.abandonForProcessInterruption();
            File controlDirectory = BuildArtifactTransaction.getCommitManifestPath(workspace)
                    .getParentFile();
            String[] activePointer = read(new File(controlDirectory, "active-transaction"))
                    .trim().split("\\n");
            File journal = new File(new File(controlDirectory,
                    "transaction-" + activePointer[0]), "journal-" + activePointer[1]
                    + ".properties");
            Files.writeString(journal.toPath(), "# altered but syntactically valid\n",
                    StandardCharsets.UTF_8, StandardOpenOption.APPEND);

            AtomicBoolean readerCalled = new AtomicBoolean();
            assertThrows(IOException.class, () -> BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> {
                        readerCalled.set(true);
                        return null;
                    }));
            assertFalse(readerCalled.get());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void readerWaitsForCommitAndThenReadsDexMappingAndApkTogether() throws Exception {
        File root = Files.createTempDirectory("build-artifact-reader").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch readerWaitingForLock = new CountDownLatch(1);
        CountDownLatch commitMarkerPublished = new CountDownLatch(1);
        CountDownLatch finishCommit = new CountDownLatch(1);
        Map<String, Long> readerTimings = new ConcurrentHashMap<>();
        try {
            try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all())) {
                replaceWorkspaceWithNewOutputs(workspace, outputs);
                Future<List<String>> reader = executor.submit(() ->
                        BuildArtifactTransaction.withCommittedOutputs(workspace, () -> List.of(
                                read(new File(outputs.dex, "classes.dex")), read(outputs.mapping),
                                read(outputs.apk)), readerWaitingForLock::countDown,
                                (metric, durationNanos) -> readerTimings.merge(metric,
                                        durationNanos, Long::sum)));
                assertTrue(readerWaitingForLock.await(5, TimeUnit.SECONDS));

                File stagedApk = transaction.getStagingFile(outputs.apk);
                write(stagedApk, "new-apk-generation");
                transaction.publishStagedFile(stagedApk, outputs.apk);
                Future<?> commitRelease = executor.submit(() -> {
                    try {
                        assertTrue(commitMarkerPublished.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(error);
                    }
                    finishCommit.countDown();
                });
                transaction.commit(outputs.all(), () -> {
                    commitMarkerPublished.countDown();
                    try {
                        if (!finishCommit.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to finish commit");
                        }
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(error);
                    }
                });
                commitRelease.get(5, TimeUnit.SECONDS);

                assertEquals(List.of("new-dex-primary", "new-mapping", "new-apk-generation"),
                        reader.get(5, TimeUnit.SECONDS));
                assertTrue("Reader lock wait was not measured",
                        readerTimings.getOrDefault("readerWaitNanos", 0L) > 0);
            }
        } finally {
            executor.shutdownNow();
            deleteRecursively(root);
        }
    }

    @Test
    public void transactionTimingsAndCommittedArtifactHashAreObservedWithoutChangingOutput()
            throws Exception {
        File root = Files.createTempDirectory("build-artifact-metrics").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        Map<String, Long> timings = new ConcurrentHashMap<>();
        try {
            try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all(), () -> false,
                    (metric, durationNanos) -> timings.merge(metric, durationNanos, Long::sum))) {
                replaceWorkspaceWithNewOutputs(workspace, outputs);
                File stagedApk = transaction.getStagingFile(outputs.apk);
                write(stagedApk, "instrumented-apk");
                transaction.publishStagedFile(stagedApk, outputs.apk);
                transaction.commit(outputs.all());

                assertEquals(sha256("instrumented-apk"),
                        transaction.getCommittedOutputSha256(outputs.apk));
            }

            assertEquals("instrumented-apk", read(outputs.apk));
            assertTrue(timings.getOrDefault("lockAcquisitionNanos", 0L) >= 0);
            assertEquals(0L, timings.get("lockWaitNanos").longValue());
            assertTrue(timings.getOrDefault("snapshotCreationNanos", 0L) > 0);
            assertTrue(timings.getOrDefault("journalOperationNanos", 0L) > 0);
            assertTrue(timings.getOrDefault("manifestPreparationNanos", 0L) > 0);
            assertTrue(timings.getOrDefault("artifactPublicationNanos", 0L) > 0);
            assertTrue(timings.getOrDefault("commitNanos", 0L) > 0);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void workspaceMaintenanceRollbackRestoresCommittedArtifactsAndManifest()
            throws Exception {
        File root = Files.createTempDirectory("build-artifact-maintenance").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, outputs.all())) {
                deleteRecursively(workspace);
                assertTrue(workspace.mkdirs());
                write(new File(workspace, "source-export-temp.txt"), "source workspace");
                transaction.abort();
            }

            assertEquals("old-dex-primary", BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> read(new File(outputs.dex, "classes.dex"))));
            assertEquals("old-mapping", BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> read(outputs.mapping)));
            assertEquals("old-apk", BuildArtifactTransaction.withCommittedOutputs(
                    workspace, () -> read(outputs.apk)));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void waitingWriterStartsAfterFailedWriterRollsBack() throws Exception {
        File root = Files.createTempDirectory("build-artifact-writer-queue").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch secondWriterWaiting = new CountDownLatch(1);
        try {
            BuildArtifactTransaction first = BuildArtifactTransaction.begin(
                    workspace, outputs.all());
            Future<?> second = executor.submit(() -> {
                AtomicInteger lockPolls = new AtomicInteger();
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, outputs.all(), () -> {
                            if (lockPolls.incrementAndGet() >= 2) secondWriterWaiting.countDown();
                            return false;
                        })) {
                    replaceWorkspaceWithNewOutputs(workspace, outputs);
                    File stagedApk = transaction.getStagingFile(outputs.apk);
                    write(stagedApk, "second-writer-apk");
                    transaction.publishStagedFile(stagedApk, outputs.apk);
                    transaction.commit(outputs.all());
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            assertTrue(secondWriterWaiting.await(5, TimeUnit.SECONDS));
            first.abort();
            second.get(5, TimeUnit.SECONDS);

            assertEquals("new-dex-primary", read(new File(outputs.dex, "classes.dex")));
            assertEquals("new-mapping", read(outputs.mapping));
            assertEquals("second-writer-apk", read(outputs.apk));
        } finally {
            executor.shutdownNow();
            deleteRecursively(root);
        }
    }

    @Test
    public void cancelledWriterWaitingForPublicationLockDoesNotLeakTheLock() throws Exception {
        File root = Files.createTempDirectory("build-artifact-writer-cancel").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch waiterReachedLock = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            BuildArtifactTransaction first = BuildArtifactTransaction.begin(
                    workspace, outputs.all());
            Future<Boolean> waiting = executor.submit(() -> {
                AtomicInteger lockPolls = new AtomicInteger();
                try (BuildArtifactTransaction ignored = BuildArtifactTransaction.begin(
                        workspace, outputs.all(), () -> {
                            if (lockPolls.incrementAndGet() >= 2) waiterReachedLock.countDown();
                            return cancelled.get();
                        })) {
                    return false;
                } catch (IOException expected) {
                    return true;
                }
            });
            assertTrue(waiterReachedLock.await(5, TimeUnit.SECONDS));
            cancelled.set(true);
            assertTrue(waiting.get(5, TimeUnit.SECONDS));
            first.abort();

            try (BuildArtifactTransaction recovered = BuildArtifactTransaction.begin(
                    workspace, outputs.all())) {
                recovered.commit(List.of(outputs.apk));
            }
        } finally {
            executor.shutdownNow();
            deleteRecursively(root);
        }
    }

    @Test
    public void separateBuildProcessesSerializeOnTheWorkspaceLock() throws Exception {
        File root = Files.createTempDirectory("build-artifact-process-lock").toFile();
        File workspace = new File(root, "project");
        Outputs outputs = createOldOutputs(workspace);
        try {
            try (BuildArtifactTransaction first = BuildArtifactTransaction.begin(
                    workspace, outputs.all())) {
                Process process = startProcessHelper(workspace, outputs, root);
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8.name()))) {
                    assertEquals("WAITING", reader.readLine());
                    replaceWorkspaceWithNewOutputs(workspace, outputs);
                    File stagedApk = first.getStagingFile(outputs.apk);
                    write(stagedApk, "parent-apk");
                    first.publishStagedFile(stagedApk, outputs.apk);
                    first.commit(outputs.all());

                    assertEquals("ACQUIRED", reader.readLine());
                    assertEquals("DONE", reader.readLine());
                }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue());
            }
            assertEquals("child-dex-primary", read(new File(outputs.dex, "classes.dex")));
            assertEquals("child-mapping", read(outputs.mapping));
            assertEquals("child-apk", read(outputs.apk));
        } finally {
            deleteRecursively(root);
        }
    }

    private static Process startProcessHelper(File workspace, Outputs outputs, File root)
            throws Exception {
        String java = new File(new File(System.getProperty("java.home"), "bin"), "java")
                .getAbsolutePath();
        List<String> classpath = new ArrayList<>();
        classpath.add(System.getProperty("java.class.path"));
        classpath.add(codeLocation(BuildArtifactTransaction.class));
        classpath.add(codeLocation(BuildArtifactTransactionProcessHelper.class));
        String classpathValue = String.join(File.pathSeparator, classpath);
        return new ProcessBuilder(java, "-cp", classpathValue,
                BuildArtifactTransactionProcessHelper.class.getName(), workspace.getAbsolutePath(),
                outputs.dex.getAbsolutePath(), outputs.mapping.getAbsolutePath(),
                outputs.apk.getAbsolutePath()).directory(root).redirectErrorStream(true).start();
    }

    private static String codeLocation(Class<?> type) throws Exception {
        URL location = type.getProtectionDomain().getCodeSource().getLocation();
        return new File(location.toURI()).getAbsolutePath();
    }

    private static Outputs createOldOutputs(File workspace) throws IOException {
        File bin = new File(workspace, "bin");
        File dex = new File(bin, "dex");
        File mapping = new File(bin, "mapping.txt");
        File apk = new File(bin, "project.apk");
        write(new File(dex, "classes.dex"), "old-dex-primary");
        write(new File(dex, "classes2.dex"), "old-dex-secondary");
        write(new File(dex, "classes3.dex"), "old-dex-stale");
        write(mapping, "old-mapping");
        write(apk, "old-apk");
        return new Outputs(dex, mapping, apk);
    }

    private static void replaceWorkspaceWithNewOutputs(File workspace, Outputs outputs)
            throws IOException {
        deleteRecursively(workspace);
        write(new File(outputs.dex, "classes.dex"), "new-dex-primary");
        write(outputs.mapping, "new-mapping");
    }

    private static void assertManifestContains(Properties manifest, File expected)
            throws IOException {
        String expectedPath = expected.getCanonicalPath();
        int count = Integer.parseInt(manifest.getProperty("artifact.count"));
        for (int i = 0; i < count; i++) {
            String prefix = "artifact." + i + ".";
            String encodedPath = manifest.getProperty(prefix + "path");
            String path = new String(Base64.getDecoder().decode(encodedPath),
                    StandardCharsets.UTF_8);
            assertTrue(manifest.getProperty(prefix + "sha256").matches("[0-9a-f]{64}"));
            if (expectedPath.equals(path)) return;
        }
        throw new AssertionError("Missing manifest output " + expectedPath);
    }

    private static Properties readProperties(File file) throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(file.toPath())) {
            properties.load(input);
        }
        return properties;
    }

    private static void assertNoPendingFiles(File root) {
        File[] children = root.listFiles();
        if (children == null) return;
        for (File child : children) {
            assertFalse(child.getName().endsWith(".pending"));
            if (child.isDirectory()) assertNoPendingFiles(child);
        }
    }

    private static void write(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create test output directory: " + parent);
        }
        Files.writeString(file.toPath(), text, StandardCharsets.UTF_8);
    }

    private static String read(File file) throws IOException {
        return Files.readString(file.toPath(), StandardCharsets.UTF_8);
    }

    private static String sha256(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                value.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder(64);
        for (byte item : digest) result.append(String.format("%02x", item & 0xff));
        return result.toString();
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        Files.deleteIfExists(file.toPath());
    }

    private static final class Outputs {
        private final File dex;
        private final File mapping;
        private final File apk;

        private Outputs(File dex, File mapping, File apk) {
            this.dex = dex;
            this.mapping = mapping;
            this.apk = apk;
        }

        private List<File> all() {
            return List.of(dex, mapping, apk);
        }
    }
}