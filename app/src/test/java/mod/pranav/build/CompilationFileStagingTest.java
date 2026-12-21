package mod.pranav.build;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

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
        CompilationFileStaging first = new CompilationFileStaging(request);
        CompilationFileStaging second = new CompilationFileStaging(request);

        try {
            first.prepare();
            assertThrows(IOException.class, second::prepare);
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

    private static void deleteRecursively(File file) throws IOException {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (file.exists() && !file.delete()) throw new IOException("Could not delete " + file);
    }
}