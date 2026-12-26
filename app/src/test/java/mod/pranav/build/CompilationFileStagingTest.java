package mod.pranav.build;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class CompilationFileStagingTest {
    @Test
    public void simultaneousRequestsCannotPublishToTheSameOutputPaths() throws Exception {
        File root = Files.createTempDirectory("r8-staging-lock").toFile();
        try {
            for (int attempt = 0; attempt < 10; attempt++) {
                CompilationFileStaging first = new CompilationFileStaging(request(
                        "staging-lock-test-" + attempt, new File(root, "dex"),
                        new File(root, "mapping.txt")));
                CompilationFileStaging second = new CompilationFileStaging(request(
                        "staging-lock-contender-" + attempt, new File(root, "dex"),
                        new File(root, "mapping.txt")));
                assertOnlyOneConcurrentPrepare(first, second);
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void simultaneousRequestsCannotShareDexOutputWithDifferentMappings() throws Exception {
        File root = Files.createTempDirectory("r8-staging-shared-dex").toFile();
        CompilationFileStaging first = new CompilationFileStaging(request("shared-dex-first",
                new File(root, "dex"), new File(root, "first-mapping.txt")));
        CompilationFileStaging second = new CompilationFileStaging(request("shared-dex-second",
                new File(root, "dex"), new File(root, "second-mapping.txt")));
        try {
            assertOnlyOneConcurrentPrepare(first, second);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void simultaneousRequestsCannotShareMappingWithDifferentDexOutputs() throws Exception {
        File root = Files.createTempDirectory("r8-staging-shared-mapping").toFile();
        CompilationFileStaging first = new CompilationFileStaging(request("shared-mapping-first",
                new File(root, "first-dex"), new File(root, "mapping.txt")));
        CompilationFileStaging second = new CompilationFileStaging(request("shared-mapping-second",
                new File(root, "second-dex"), new File(root, "mapping.txt")));
        try {
            assertOnlyOneConcurrentPrepare(first, second);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void equivalentOutputPathsShareTheSameLock() throws Exception {
        File root = Files.createTempDirectory("r8-staging-path-alias").toFile();
        File nested = new File(root, "nested");
        assertTrue(nested.mkdirs());
        CompilationFileStaging first = new CompilationFileStaging(request("path-alias-first",
                new File(root, "dex"), new File(root, "mapping.txt")));
        CompilationFileStaging second = new CompilationFileStaging(request("path-alias-second",
                new File(nested, "../dex"), new File(nested, "../mapping.txt")));
        try {
            first.prepare();

            assertThrows(IOException.class, second::prepare);
        } finally {
            first.cleanupFailedOutputs();
            second.cleanupFailedOutputs();
            deleteRecursively(root);
        }
    }

    @Test
    public void partialLockAcquisitionFailureReleasesEarlierLocks() throws Exception {
        File root = Files.createTempDirectory("r8-staging-partial-lock").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        File outputLock = lockFileFor(outputDirectory);
        File mappingLock = lockFileFor(mappingFile);
        File earlierOutput = outputLock.getAbsolutePath().compareTo(
                mappingLock.getAbsolutePath()) < 0 ? outputDirectory : mappingFile;
        File laterLock = outputLock.getAbsolutePath().compareTo(
                mappingLock.getAbsolutePath()) < 0 ? mappingLock : outputLock;
        CompilationFileStaging contender = new CompilationFileStaging(request(
                "partial-lock-contender", outputDirectory, mappingFile));
        try {
            assertTrue(laterLock.mkdir());
            assertThrows(IOException.class, contender::prepare);
            assertTrue(laterLock.isDirectory());

            CompilationFileStaging probe = new CompilationFileStaging(request(
                    "partial-lock-probe", earlierOutput, new File(root, "probe-mapping.txt")));
            probe.prepare();
            probe.cleanupFailedOutputs();
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void independentOutputPairsCanBeStagedConcurrently() throws Exception {
        File root = Files.createTempDirectory("r8-staging-independent").toFile();
        CompilationFileStaging first = new CompilationFileStaging(request("independent-first",
                new File(root, "first-dex"), new File(root, "first-mapping.txt")));
        CompilationFileStaging second = new CompilationFileStaging(request("independent-second",
                new File(root, "second-dex"), new File(root, "second-mapping.txt")));
        try {
            boolean[] prepared = prepareConcurrently(first, second);
            assertTrue(prepared[0]);
            assertTrue(prepared[1]);
            assertTrue(first.getStagedOutputDirectory().isDirectory());
            assertTrue(second.getStagedOutputDirectory().isDirectory());
        } finally {
            first.cleanupFailedOutputs();
            second.cleanupFailedOutputs();
            deleteRecursively(root);
        }
    }

    @Test
    public void dexAndMappingArePublishedAsAConsistentPair() throws Exception {
        File root = Files.createTempDirectory("r8-staging-publish").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        CompilationRequest request = new CompilationRequest("staging-publish-test",
                new String[0], new String[0], new String[0], new String[0], 26, 1,
                outputDirectory.getAbsolutePath(), mappingFile.getAbsolutePath());
        CompilationFileStaging staging = new CompilationFileStaging(request);
        try {
            assertTrue(outputDirectory.mkdirs());
            Files.writeString(new File(outputDirectory, "classes.dex").toPath(), "old dex");
            Files.writeString(mappingFile.toPath(), "old mapping");
            staging.prepare();
            Files.writeString(new File(staging.getStagedOutputDirectory(), "classes.dex").toPath(),
                    "new dex");
            Files.writeString(staging.getStagedMappingFile().toPath(), "new mapping");

            staging.publish();
            staging.cleanupStaging();

            assertEquals("new dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("new mapping", Files.readString(mappingFile.toPath()));
            File[] files = root.listFiles();
            assertNotNull(files);
            for (File file : files) {
                assertFalse(file.getName().endsWith(".tmp")
                        || file.getName().endsWith(".backup")
                        || file.getName().endsWith(".publish"));
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void failedCompilationPreservesPreviouslyPublishedOutputs() throws Exception {
        File root = Files.createTempDirectory("r8-staging-failure").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        CompilationFileStaging staging = new CompilationFileStaging(request(
                "staging-failure-test", outputDirectory, mappingFile));
        try {
            assertTrue(outputDirectory.mkdirs());
            File previousDex = new File(outputDirectory, "classes.dex");
            Files.writeString(previousDex.toPath(), "previous dex");
            Files.writeString(mappingFile.toPath(), "previous mapping");
            staging.prepare();
            Files.writeString(new File(staging.getStagedOutputDirectory(), "partial.dex").toPath(),
                    "partial dex");
            Files.writeString(staging.getStagedMappingFile().toPath(), "partial mapping");

            staging.cleanupFailedOutputs();

            assertEquals("previous dex", Files.readString(previousDex.toPath()));
            assertEquals("previous mapping", Files.readString(mappingFile.toPath()));
            assertFalse(new File(staging.getStagedOutputDirectory(), "partial.dex").exists());
            assertFalse(staging.getStagedMappingFile().exists());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void failedDirectorySwapRestoresPreviouslyPublishedOutputs() throws Exception {
        File root = Files.createTempDirectory("r8-staging-swap-failure").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        CompilationFileStaging staging = new CompilationFileStaging(request(
                "staging-swap-failure-test", outputDirectory, mappingFile));
        try {
            assertTrue(outputDirectory.mkdirs());
            Files.writeString(new File(outputDirectory, "classes.dex").toPath(), "old dex");
            Files.writeString(mappingFile.toPath(), "old mapping");
            staging.prepare();
            Files.writeString(new File(staging.getStagedOutputDirectory(), "classes.dex").toPath(),
                    "new dex");
            Files.writeString(staging.getStagedMappingFile().toPath(), "new mapping");
            deleteRecursively(staging.getStagedOutputDirectory());

            assertThrows(IOException.class, staging::publish);
            assertEquals("old dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("old mapping", Files.readString(mappingFile.toPath()));
        } finally {
            staging.cleanupFailedOutputs();
            deleteRecursively(root);
        }
    }

    @Test
    public void mappingPublicationFailureRollsBackTheAlreadyPublishedDexDirectory() throws Exception {
        File root = Files.createTempDirectory("r8-staging-map-failure").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        AtomicInteger moveCount = new AtomicInteger();
        CompilationFileStaging staging = new CompilationFileStaging(request(
                "staging-map-failure-test", outputDirectory, mappingFile), (source, target) -> {
            if (moveCount.incrementAndGet() == 5) {
                throw new IOException("controlled mapping publication failure");
            }
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        });
        try {
            assertTrue(outputDirectory.mkdirs());
            Files.writeString(new File(outputDirectory, "classes.dex").toPath(), "old dex");
            Files.writeString(new File(outputDirectory, "classes2.dex").toPath(), "old secondary");
            Files.writeString(mappingFile.toPath(), "old mapping");
            staging.prepare();
            Files.writeString(new File(staging.getStagedOutputDirectory(), "classes.dex").toPath(),
                    "new dex");
            Files.writeString(new File(staging.getStagedOutputDirectory(), "classes2.dex").toPath(),
                    "new secondary");
            Files.writeString(staging.getStagedMappingFile().toPath(), "new mapping");

            assertThrows(IOException.class, staging::publish);
            assertEquals(7, moveCount.get());
            assertEquals("old dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("old secondary", Files.readString(
                    new File(outputDirectory, "classes2.dex").toPath()));
            assertEquals("old mapping", Files.readString(mappingFile.toPath()));
        } finally {
            staging.cleanupFailedOutputs();
            deleteRecursively(root);
        }
    }

    @Test
    public void invalidTransactionMarkerDoesNotDiscardPublishedOutputs() throws Exception {
        File root = Files.createTempDirectory("r8-staging-invalid-marker").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        CompilationFileStaging staging = new CompilationFileStaging(request(
                "staging-invalid-marker-test", outputDirectory, mappingFile));
        try {
            assertTrue(outputDirectory.mkdirs());
            Files.writeString(new File(outputDirectory, "classes.dex").toPath(), "old dex");
            Files.writeString(mappingFile.toPath(), "old mapping");
            staging.prepare();

            String outputKey = outputDirectory.getCanonicalPath() + "\n"
                    + mappingFile.getCanonicalPath();
            String pathId = UUID.nameUUIDFromBytes(outputKey.getBytes(StandardCharsets.UTF_8))
                    .toString();
            Files.write(new File(root, ".r8-" + pathId + ".publish").toPath(), new byte[0]);

            assertThrows(IOException.class, staging::cleanupFailedOutputs);
            assertEquals("old dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("old mapping", Files.readString(mappingFile.toPath()));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void retryResetKeepsPublishedOutputsUntilRetriedCompilationPublishes() throws Exception {
        File root = Files.createTempDirectory("r8-staging-retry").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        CompilationFileStaging staging = new CompilationFileStaging(request(
                "staging-retry-test", outputDirectory, mappingFile));
        try {
            assertTrue(outputDirectory.mkdirs());
            File previousDex = new File(outputDirectory, "classes.dex");
            Files.writeString(previousDex.toPath(), "previous dex");
            Files.writeString(mappingFile.toPath(), "previous mapping");
            staging.prepare();
            Files.writeString(new File(staging.getStagedOutputDirectory(), "partial.dex").toPath(),
                    "partial dex");
            Files.writeString(staging.getStagedMappingFile().toPath(), "partial mapping");

            staging.resetStagedOutputsForRetry();

            File[] stagedFiles = staging.getStagedOutputDirectory().listFiles();
            assertNotNull(stagedFiles);
            assertEquals(0, stagedFiles.length);
            assertFalse(staging.getStagedMappingFile().exists());
            assertEquals("previous dex", Files.readString(previousDex.toPath()));
            assertEquals("previous mapping", Files.readString(mappingFile.toPath()));

            Files.writeString(new File(staging.getStagedOutputDirectory(), "classes.dex").toPath(),
                    "retried dex");
            Files.writeString(staging.getStagedMappingFile().toPath(), "retried mapping");
            staging.publish();
            staging.cleanupStaging();

            assertEquals("retried dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("retried mapping", Files.readString(mappingFile.toPath()));
        } finally {
            staging.cleanupFailedOutputs();
            deleteRecursively(root);
        }
    }

    @Test
    public void interruptedPublishRestoresOutputsNotYetBackedUp() throws Exception {
        File root = Files.createTempDirectory("r8-staging-recovery").toFile();
        File outputDirectory = new File(root, "dex");
        File mappingFile = new File(root, "mapping.txt");
        CompilationRequest request = new CompilationRequest("staging-recovery-test",
                new String[0], new String[0], new String[0], new String[0], 26, 1,
                outputDirectory.getAbsolutePath(), mappingFile.getAbsolutePath());
        CompilationFileStaging staging = new CompilationFileStaging(request);
        try {
            assertTrue(outputDirectory.mkdirs());
            Files.writeString(new File(outputDirectory, "classes.dex").toPath(), "old dex");
            Files.writeString(mappingFile.toPath(), "old mapping");
            staging.prepare();

            String outputKey = outputDirectory.getAbsolutePath() + "\n"
                    + mappingFile.getAbsolutePath();
            String pathId = UUID.nameUUIDFromBytes(outputKey.getBytes(StandardCharsets.UTF_8))
                    .toString();
            File backupOutput = new File(root, ".r8-" + pathId + ".dex.backup");
            File transactionMarker = new File(root, ".r8-" + pathId + ".publish");
            Files.move(outputDirectory.toPath(), backupOutput.toPath(),
                    StandardCopyOption.ATOMIC_MOVE);
            Files.write(transactionMarker.toPath(), new byte[]{3});

            staging.cleanupFailedOutputs();

            assertEquals("old dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("old mapping", Files.readString(mappingFile.toPath()));
        } finally {
            deleteRecursively(root);
        }
    }

    private static void deleteRecursively(File file) throws IOException {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (file.exists() && !file.delete()) throw new IOException("Could not delete " + file);
    }

    private static CompilationRequest request(String projectId, File outputDirectory,
            File mappingFile) {
        return new CompilationRequest(projectId, new String[0], new String[0], new String[0],
                new String[0], 26, 1, outputDirectory.getAbsolutePath(),
                mappingFile.getAbsolutePath());
    }

    private static void assertOnlyOneConcurrentPrepare(CompilationFileStaging first,
            CompilationFileStaging second) throws Exception {
        try {
            boolean[] prepared = prepareConcurrently(first, second);
            assertTrue(prepared[0] != prepared[1]);
            CompilationFileStaging winner = prepared[0] ? first : second;
            CompilationFileStaging contender = prepared[0] ? second : first;
            assertTrue(winner.getStagedOutputDirectory().isDirectory());
            contender.cleanupFailedOutputs();
            winner.cleanupFailedOutputs();
            contender.prepare();
        } finally {
            first.cleanupFailedOutputs();
            second.cleanupFailedOutputs();
        }
    }

    private static boolean[] prepareConcurrently(CompilationFileStaging first,
            CompilationFileStaging second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> firstResult = executor.submit(() -> prepareAfterStart(first, ready, start));
            Future<Boolean> secondResult = executor.submit(() -> prepareAfterStart(second, ready, start));
            assertTrue("Staging threads did not become ready", ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            return new boolean[]{firstResult.get(10, TimeUnit.SECONDS),
                    secondResult.get(10, TimeUnit.SECONDS)};
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue("Staging threads did not terminate",
                    executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static boolean prepareAfterStart(CompilationFileStaging staging,
            CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IOException("Timed out waiting to start R8 staging");
        }
        try {
            staging.prepare();
            return true;
        } catch (IOException error) {
            if ("A compiler is already compiling to this output path".equals(error.getMessage())) {
                return false;
            }
            throw error;
        }
    }

    private static File lockFileFor(File output) throws IOException {
        File canonicalOutput = output.getCanonicalFile();
        String pathId = UUID.nameUUIDFromBytes(canonicalOutput.getAbsolutePath()
                .getBytes(StandardCharsets.UTF_8)).toString();
        return new File(canonicalOutput.getParentFile(), ".r8-output-" + pathId + ".lock");
    }
}