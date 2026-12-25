package mod.pranav.build;

import org.junit.Test;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class StagedDexCompilationTest {
    @Test
    public void compilationFailurePreservesPreviouslyPublishedDexSet() throws Exception {
        File root = Files.createTempDirectory("staged-dex-failure").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        try {
            assertTrue(outputDirectory.mkdirs());
            write(outputDirectory, "classes.dex", "previous-primary");
            write(outputDirectory, "classes2.dex", "previous-secondary");

            assertThrows(IOException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory -> {
                        assertEquals("previous-primary", read(outputDirectory, "classes.dex"));
                        assertEquals("previous-secondary", read(outputDirectory, "classes2.dex"));
                        write(stagedDirectory, "classes.dex", "partial-new-primary");
                        throw new IOException("controlled D8 failure");
                    }));

            assertEquals("previous-primary", read(outputDirectory, "classes.dex"));
            assertEquals("previous-secondary", read(outputDirectory, "classes2.dex"));
            assertFalse(mappingFile.exists());
            assertNoStagingArtifacts(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void successfulCompilationReplacesDexSetAndReturnsNumericOrder() throws Exception {
        File root = Files.createTempDirectory("staged-dex-success").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        try {
            assertTrue(outputDirectory.mkdirs());
            write(outputDirectory, "classes.dex", "old-primary");
            write(outputDirectory, "classes2.dex", "old-secondary");
            write(outputDirectory, "classes3.dex", "old-stale");

            List<File> outputs = StagedDexCompilation.compile(outputDirectory, mappingFile,
                    stagedDirectory -> {
                        write(stagedDirectory, "classes10.dex", "new-ten");
                        write(stagedDirectory, "classes2.dex", "new-two");
                        write(stagedDirectory, "classes.dex", "new-primary");
                    });

            assertEquals(Arrays.asList("classes.dex", "classes2.dex", "classes10.dex"),
                    outputs.stream().map(File::getName).collect(Collectors.toList()));
            assertEquals("new-primary", read(outputDirectory, "classes.dex"));
            assertEquals("new-two", read(outputDirectory, "classes2.dex"));
            assertEquals("new-ten", read(outputDirectory, "classes10.dex"));
            assertFalse(new File(outputDirectory, "classes3.dex").exists());
            assertFalse(mappingFile.exists());
            assertNoStagingArtifacts(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void emptyCompilationDoesNotReplacePreviouslyPublishedDexSet() throws Exception {
        File root = Files.createTempDirectory("staged-dex-empty").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        try {
            assertTrue(outputDirectory.mkdirs());
            write(outputDirectory, "classes.dex", "previous-primary");

            assertThrows(IOException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory -> { }));

            assertEquals("previous-primary", read(outputDirectory, "classes.dex"));
            assertFalse(mappingFile.exists());
            assertNoStagingArtifacts(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void actualD8OutputPublishesAndMalformedInputPreservesIt() throws Exception {
        File root = Files.createTempDirectory("staged-dex-actual-d8").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        File testClassesDirectory = new File(StagedDexFixture.class.getProtectionDomain()
                .getCodeSource()
                .getLocation().toURI());
        File fixtureClass = new File(testClassesDirectory,
                "mod/pranav/build/StagedDexFixture.class");
        File malformedDex = new File(root, "malformed.dex");
        try {
            assertTrue("D8 fixture class is missing: " + fixtureClass, fixtureClass.isFile());
            List<File> outputs = StagedDexCompilation.compile(outputDirectory, mappingFile,
                    stagedDirectory -> runD8(stagedDirectory, fixtureClass.toPath()));
            assertEquals(Arrays.asList("classes.dex"), outputs.stream().map(File::getName)
                    .collect(Collectors.toList()));
            byte[] previousDex = Files.readAllBytes(outputs.get(0).toPath());
            assertTrue(previousDex.length > 8);
            assertArrayEquals(new byte[]{'d', 'e', 'x', '\n'},
                    Arrays.copyOf(previousDex, 4));

            Files.write(malformedDex.toPath(), "not a DEX file".getBytes(StandardCharsets.UTF_8));
            assertThrows(CompilationFailedException.class, () ->
                    StagedDexCompilation.compile(outputDirectory, mappingFile,
                            stagedDirectory -> runD8(stagedDirectory, malformedDex.toPath())));

            assertArrayEquals(previousDex,
                    Files.readAllBytes(new File(outputDirectory, "classes.dex").toPath()));
            assertFalse(mappingFile.exists());
            assertNoStagingArtifacts(root);
        } finally {
            deleteRecursively(root);
        }
    }

    private static void runD8(File outputDirectory, Path programInput) throws Exception {
        D8.run(D8Command.builder()
                .setMode(CompilationMode.RELEASE)
                .setMinApiLevel(26)
                .addProgramFiles(programInput)
                .setOutput(outputDirectory.toPath(), OutputMode.DexIndexed)
                .build());
    }

    private static void write(File directory, String name, String content) throws IOException {
        Files.write(new File(directory, name).toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File directory, String name) throws IOException {
        return new String(Files.readAllBytes(new File(directory, name).toPath()),
                StandardCharsets.UTF_8);
    }

    private static void assertNoStagingArtifacts(File root) {
        File[] staging = root.listFiles((directory, name) -> name.endsWith(".dex.tmp")
                || name.endsWith(".mapping.tmp") || name.endsWith(".dex.backup")
                || name.endsWith(".mapping.backup") || name.endsWith(".publish"));
        assertTrue("DEX staging artifacts remain", staging != null && staging.length == 0);
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        Files.deleteIfExists(file.toPath());
    }
}

final class StagedDexFixture {
    static int value() {
        return 42;
    }
}