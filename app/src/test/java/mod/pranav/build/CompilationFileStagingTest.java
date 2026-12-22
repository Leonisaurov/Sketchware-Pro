package mod.pranav.build;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class CompilationFileStagingTest {
    @Test
    public void simultaneousRequestsCannotPublishToTheSameOutputPaths() throws Exception {
        File root = Files.createTempDirectory("r8-staging-lock").toFile();
        CompilationRequest request = new CompilationRequest("staging-lock-test",
                new String[0], new String[0], new String[0], new String[0], 26, 1,
                new File(root, "dex").getAbsolutePath(),
                new File(root, "mapping.txt").getAbsolutePath());
        CompilationRequest contenderRequest = new CompilationRequest("staging-lock-contender",
                new String[0], new String[0], new String[0], new String[0], 26, 1,
                new File(root, "dex").getAbsolutePath(),
                new File(root, "mapping.txt").getAbsolutePath());
        CompilationFileStaging first = new CompilationFileStaging(request);
        CompilationFileStaging second = new CompilationFileStaging(contenderRequest);

        try {
            first.prepare();
            assertThrows(IOException.class, second::prepare);
            second.cleanupFailedOutputs();
            assertTrue(first.getStagedOutputDirectory().isDirectory());
            first.cleanupFailedOutputs();

            second.prepare();
            second.cleanupFailedOutputs();
        } finally {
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

            staging.cleanupStaging();

            assertEquals("old dex", Files.readString(
                    new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("old mapping", Files.readString(mappingFile.toPath()));
            staging.cleanupFailedOutputs();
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
}