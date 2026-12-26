package mod.pranav.build;

import org.junit.Test;

import com.android.sdklib.build.ApkBuilder;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class StagedDexCompilationTest {
    @Test
    public void indexedDexFilenamesIncludeMultidexAndRejectNoncanonicalIndexes() {
        assertTrue(DexFileSet.isIndexedDexFileName("classes.dex"));
        assertTrue(DexFileSet.isIndexedDexFileName("classes2.dex"));
        assertTrue(DexFileSet.isIndexedDexFileName("classes10.dex"));
        assertFalse(DexFileSet.isIndexedDexFileName("classes1.dex"));
        assertFalse(DexFileSet.isIndexedDexFileName("library.dex"));
    }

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

            File primaryDex = compileFixtureDex(root, StagedDexFixture.class);
            File secondaryDex = compileFixtureDex(root, StagedDexFixture2.class);

            List<File> outputs = StagedDexCompilation.compile(outputDirectory, mappingFile,
                    stagedDirectory -> {
                        Files.copy(primaryDex.toPath(), new File(stagedDirectory,
                                "classes.dex").toPath());
                        Files.copy(secondaryDex.toPath(), new File(stagedDirectory,
                                "classes2.dex").toPath());
                    });

            assertEquals(Arrays.asList("classes.dex", "classes2.dex"),
                    outputs.stream().map(File::getName).collect(Collectors.toList()));
            assertArrayEquals(Files.readAllBytes(primaryDex.toPath()),
                    Files.readAllBytes(new File(outputDirectory, "classes.dex").toPath()));
            assertArrayEquals(Files.readAllBytes(secondaryDex.toPath()),
                    Files.readAllBytes(new File(outputDirectory, "classes2.dex").toPath()));
            assertFalse(new File(outputDirectory, "classes3.dex").exists());
            assertFalse(mappingFile.exists());
            assertNoStagingArtifacts(root);
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void actualD8MultidexApkPreservesNumericEntriesAboveNine() throws Exception {
        File root = Files.createTempDirectory("staged-dex-multidex-apk").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        File resourceApk = new File(root, "resources.apk");
        File apk = new File(root, "fixture.apk");
        File workspace = new File(root, "project-workspace");
        List<Class<?>> fixtures = Arrays.asList(StagedDexFixture.class, StagedDexFixture2.class,
                StagedDexFixture3.class, StagedDexFixture4.class, StagedDexFixture5.class,
                StagedDexFixture6.class, StagedDexFixture7.class, StagedDexFixture8.class,
                StagedDexFixture9.class, StagedDexFixture10.class, StagedDexFixture11.class);
        try {
            assertTrue(outputDirectory.mkdirs());
            write(outputDirectory, "classes.dex", "stale-primary");
            write(outputDirectory, "classes2.dex", "stale-secondary");
            write(outputDirectory, "classes12.dex", "stale-extra");
            try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                    workspace, Arrays.asList(outputDirectory, mappingFile, apk))) {
                List<File> fixtureDexes = fixtures.stream().map(fixture -> {
                    try {
                        return compileFixtureDex(root, fixture);
                    } catch (Exception error) {
                        throw new RuntimeException(error);
                    }
                }).collect(Collectors.toList());

                List<File> outputs = StagedDexCompilation.compile(outputDirectory, mappingFile,
                        stagedDirectory -> {
                            for (int i = 0; i < fixtureDexes.size(); i++) {
                                String name = i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex";
                                Files.copy(fixtureDexes.get(i).toPath(),
                                        new File(stagedDirectory, name).toPath());
                            }
                        });
                assertEquals(fixtures.size(), outputs.size());
                assertFalse(new File(outputDirectory, "classes12.dex").exists());

                List<DexFileSet.ApkEntry> apkEntries = DexFileSet.apkEntries(outputs);
                assertEquals(fixtures.size(), apkEntries.size());
                assertEquals("classes.dex", apkEntries.get(0).getName());
                assertEquals("classes2.dex", apkEntries.get(1).getName());
                assertEquals("classes10.dex", apkEntries.get(9).getName());
                assertEquals("classes11.dex", apkEntries.get(10).getName());

                try (ZipOutputStream resources = new ZipOutputStream(
                        Files.newOutputStream(resourceApk.toPath()))) {
                    resources.finish();
                }
                File stagedApk = transaction.getStagingFile(apk);
                ApkBuilder apkBuilder = new ApkBuilder(stagedApk, resourceApk,
                        apkEntries.get(0).getFile(), null, null, System.out);
                for (int i = 1; i < apkEntries.size(); i++) {
                    DexFileSet.ApkEntry entry = apkEntries.get(i);
                    apkBuilder.addFile(entry.getFile(), entry.getName());
                }
                apkBuilder.setDebugMode(false);
                apkBuilder.sealApk();
                DexFileSet.validateApkDexEntries(stagedApk, apkEntries);
                transaction.publishStagedFile(stagedApk, apk);
                transaction.commit(Arrays.asList(outputDirectory, apk));

                File extracted = new File(root, "apk-dex");
                assertTrue(extracted.mkdirs());
                List<Path> extractedDexes = new java.util.ArrayList<>();
                try (ZipFile zip = new ZipFile(apk)) {
                    List<String> apkDexNames = zip.stream().map(ZipEntry::getName)
                            .filter(name -> name.endsWith(".dex"))
                            .sorted()
                            .collect(Collectors.toList());
                    List<String> expectedDexNames = apkEntries.stream()
                            .map(DexFileSet.ApkEntry::getName)
                            .sorted()
                            .collect(Collectors.toList());
                    assertEquals(expectedDexNames, apkDexNames);
                    for (int i = 0; i < apkEntries.size(); i++) {
                        DexFileSet.ApkEntry expected = apkEntries.get(i);
                        ZipEntry zipEntry = zip.getEntry(expected.getName());
                        assertTrue("Missing APK DEX entry " + expected.getName(), zipEntry != null);
                        File extractedDex = new File(extracted, expected.getName());
                        try (java.io.InputStream input = zip.getInputStream(zipEntry)) {
                            Files.copy(input, extractedDex.toPath());
                        }
                        DexFileSet.validateDexFile(extractedDex);
                        assertArrayEquals(Files.readAllBytes(expected.getFile().toPath()),
                                Files.readAllBytes(extractedDex.toPath()));
                        extractedDexes.add(extractedDex.toPath());
                    }
                }

                File reparsedOutput = new File(root, "reparsed-dex");
                assertTrue(reparsedOutput.mkdirs());
                D8.run(D8Command.builder()
                        .setMode(CompilationMode.RELEASE)
                        .setMinApiLevel(26)
                        .addProgramFiles(extractedDexes)
                        .setOutput(reparsedOutput.toPath(), OutputMode.DexIndexed)
                        .build());
                assertEquals(1, DexFileSet.listValidatedDexFiles(reparsedOutput).size());
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void apkDexValidationRejectsChangedSourceAndPackagedDexBytes() throws Exception {
        File root = Files.createTempDirectory("staged-dex-apk-integrity").toFile();
        File apk = new File(root, "fixture.apk");
        File changedApk = new File(root, "changed-fixture.apk");
        try {
            File dex = compileFixtureDex(root, StagedDexFixture.class);
            List<DexFileSet.ApkEntry> entries = DexFileSet.apkEntries(Arrays.asList(dex));
            byte[] dexBytes = Files.readAllBytes(dex.toPath());
            writeDexArchive(apk, dexBytes);
            DexFileSet.validateApkDexEntries(apk, entries);

            byte[] changedDexBytes = dexBytes.clone();
            changedDexBytes[changedDexBytes.length - 1] ^= 0x1;
            writeDexArchive(changedApk, changedDexBytes);
            assertThrows(IOException.class,
                    () -> DexFileSet.validateApkDexEntries(changedApk, entries));

            Files.write(dex.toPath(), changedDexBytes);
            assertThrows(IOException.class, () -> DexFileSet.validateApkDexEntries(apk, entries));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void apkPackagingFailureAfterD8PublicationRestoresPreviousGeneration()
            throws Exception {
        File root = Files.createTempDirectory("staged-dex-apk-failure").toFile();
        File workspace = new File(root, "project-workspace");
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, "mapping.txt");
        File apk = new File(root, "release.apk");
        try {
            assertTrue(outputDirectory.mkdirs());
            File oldPrimary = compileFixtureDex(root, StagedDexFixture.class);
            Files.copy(oldPrimary.toPath(), new File(outputDirectory, "classes.dex").toPath());
            writeText(mappingFile, "previous mapping");
            writeText(apk, "previous APK");
            byte[] previousDex = Files.readAllBytes(new File(outputDirectory, "classes.dex").toPath());

            assertThrows(IOException.class, () -> {
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, Arrays.asList(outputDirectory, mappingFile, apk))) {
                    File newPrimary = compileFixtureDex(root, StagedDexFixture2.class);
                    StagedDexCompilation.compile(outputDirectory, mappingFile, stagedDirectory ->
                            Files.copy(newPrimary.toPath(), new File(stagedDirectory,
                                    "classes.dex").toPath()));
                    assertFalse(java.util.Arrays.equals(previousDex,
                            Files.readAllBytes(new File(outputDirectory, "classes.dex").toPath())));
                    throw new IOException("injected APK packaging failure after D8 publication");
                }
            });

            assertArrayEquals(previousDex,
                    Files.readAllBytes(new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("previous mapping", Files.readString(mappingFile.toPath(),
                    StandardCharsets.UTF_8));
            assertEquals("previous APK", Files.readString(apk.toPath(), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void cancellationDuringDexPreparationPreservesPreviousGeneration() throws Exception {
        File root = Files.createTempDirectory("staged-dex-cancel-preparation").toFile();
        File workspace = new File(root, "project-workspace");
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, "mapping.txt");
        File apk = new File(root, "release.apk");
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            assertTrue(outputDirectory.mkdirs());
            write(outputDirectory, "classes.dex", "previous-primary");
            writeText(mappingFile, "previous mapping");
            writeText(apk, "previous APK");

            assertThrows(IOException.class, () -> {
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, Arrays.asList(outputDirectory, mappingFile, apk),
                        cancelled::get)) {
                    StagedDexCompilation.compile(outputDirectory, mappingFile, stagedDirectory -> {
                        write(stagedDirectory, "classes.dex", "partial-new-primary");
                        cancelled.set(true);
                        throw new IOException("cancelled while preparing DEX output");
                    });
                }
            });

            assertEquals("previous-primary", read(outputDirectory, "classes.dex"));
            assertEquals("previous mapping", Files.readString(mappingFile.toPath(),
                    StandardCharsets.UTF_8));
            assertEquals("previous APK", Files.readString(apk.toPath(), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void cancellationAfterDexValidationBeforeApkPublicationRollsBack() throws Exception {
        File root = Files.createTempDirectory("staged-dex-cancel-after-validation").toFile();
        File workspace = new File(root, "project-workspace");
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, "mapping.txt");
        File apk = new File(root, "release.apk");
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            assertTrue(outputDirectory.mkdirs());
            File previousDex = compileFixtureDex(root, StagedDexFixture.class);
            Files.copy(previousDex.toPath(), new File(outputDirectory, "classes.dex").toPath());
            writeText(mappingFile, "previous mapping");
            writeText(apk, "previous APK");
            byte[] previousBytes = Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath());
            File nextDex = compileFixtureDex(root, StagedDexFixture2.class);

            assertThrows(IOException.class, () -> {
                try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(
                        workspace, Arrays.asList(outputDirectory, mappingFile, apk),
                        cancelled::get)) {
                    StagedDexCompilation.compile(outputDirectory, mappingFile, stagedDirectory ->
                            Files.copy(nextDex.toPath(), new File(stagedDirectory,
                                    "classes.dex").toPath()));
                    cancelled.set(true);
                    transaction.getStagingFile(apk);
                }
            });

            assertArrayEquals(previousBytes,
                    Files.readAllBytes(new File(outputDirectory, "classes.dex").toPath()));
            assertEquals("previous mapping", Files.readString(mappingFile.toPath(),
                    StandardCharsets.UTF_8));
            assertEquals("previous APK", Files.readString(apk.toPath(), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void malformedDexAndIncompleteOrUnexpectedSetsDoNotPublish() throws Exception {
        File root = Files.createTempDirectory("staged-dex-invalid-set").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        try {
            assertTrue(outputDirectory.mkdirs());
            File previousDex = compileFixtureDex(root, StagedDexFixture.class);
            Files.copy(previousDex.toPath(), new File(outputDirectory, "classes.dex").toPath());
            byte[] previousBytes = Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath());
            byte[] damagedDex = Files.readAllBytes(previousDex.toPath());
            damagedDex[damagedDex.length - 1] ^= 0x1;

            assertThrows(IOException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory ->
                            Files.write(new File(stagedDirectory, "classes.dex").toPath(),
                                    damagedDex)));
            assertArrayEquals(previousBytes, Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath()));

            assertThrows(IOException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory -> Files.copy(
                            previousDex.toPath(), new File(stagedDirectory, "classes2.dex").toPath())));
            assertArrayEquals(previousBytes, Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath()));

            assertThrows(IOException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory -> {
                        Files.copy(previousDex.toPath(),
                                new File(stagedDirectory, "classes.dex").toPath());
                        Files.copy(previousDex.toPath(),
                                new File(stagedDirectory, "classes1.dex").toPath());
                    }));
            assertThrows(IOException.class, () -> DexFileSet.apkEntries(
                    Arrays.asList(previousDex, previousDex)));

            assertThrows(IOException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory -> {
                        Files.copy(previousDex.toPath(),
                                new File(stagedDirectory, "classes.dex").toPath());
                        write(stagedDirectory, "unexpected.tmp", "not dex");
                    }));
            assertArrayEquals(previousBytes, Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath()));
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

    @Test
    public void cancellationAfterD8CompletionPreservesPreviouslyPublishedDexSet() throws Exception {
        File root = Files.createTempDirectory("staged-dex-cancelled").toFile();
        File outputDirectory = new File(root, "merged-dex");
        File mappingFile = new File(root, ".merged-dex-mapping");
        try {
            assertTrue(outputDirectory.mkdirs());
            File previousDex = compileFixtureDex(root, StagedDexFixture.class);
            Files.copy(previousDex.toPath(), new File(outputDirectory, "classes.dex").toPath());
            byte[] previousBytes = Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath());
            AtomicBoolean cancelled = new AtomicBoolean();

            assertThrows(InterruptedException.class, () -> StagedDexCompilation.compile(
                    outputDirectory, mappingFile, stagedDirectory -> {
                        Files.copy(previousDex.toPath(),
                                new File(stagedDirectory, "classes.dex").toPath());
                        cancelled.set(true);
                    }, cancelled::get));
            assertArrayEquals(previousBytes, Files.readAllBytes(
                    new File(outputDirectory, "classes.dex").toPath()));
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

    private static void writeDexArchive(File archive, byte[] dexBytes) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive.toPath()))) {
            zip.putNextEntry(new ZipEntry("classes.dex"));
            zip.write(dexBytes);
            zip.closeEntry();
        }
    }

    private static File compileFixtureDex(File root, Class<?> fixtureClass) throws Exception {
        File testClassesDirectory = new File(fixtureClass.getProtectionDomain().getCodeSource()
                .getLocation().toURI());
        File fixtureClassFile = new File(testClassesDirectory,
                fixtureClass.getName().replace('.', File.separatorChar) + ".class");
        assertTrue("D8 fixture class is missing: " + fixtureClassFile, fixtureClassFile.isFile());
        File outputDirectory = new File(root, "d8-" + fixtureClass.getSimpleName());
        assertTrue("Could not create fixture D8 output", outputDirectory.mkdirs());
        runD8(outputDirectory, fixtureClassFile.toPath());
        File dexFile = new File(outputDirectory, "classes.dex");
        DexFileSet.validateDexFile(dexFile);
        return dexFile;
    }


    private static void write(File directory, String name, String content) throws IOException {
        Files.write(new File(directory, name).toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeText(File file, String content) throws IOException {
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
    }

    private static String read(File directory, String name) throws IOException {
        return new String(Files.readAllBytes(new File(directory, name).toPath()),
                StandardCharsets.UTF_8);
    }

    private static void assertNoStagingArtifacts(File root) {
        File[] staging = root.listFiles((directory, name) -> name.endsWith(".dex.tmp")
                || name.endsWith(".mapping.tmp") || name.endsWith(".dex.backup")
                || name.endsWith(".mapping.backup") || name.endsWith(".publish")
                || name.endsWith(".publish.tmp"));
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

final class StagedDexFixture2 { static int value() { return 2; } }
final class StagedDexFixture3 { static int value() { return 3; } }
final class StagedDexFixture4 { static int value() { return 4; } }
final class StagedDexFixture5 { static int value() { return 5; } }
final class StagedDexFixture6 { static int value() { return 6; } }
final class StagedDexFixture7 { static int value() { return 7; } }
final class StagedDexFixture8 { static int value() { return 8; } }
final class StagedDexFixture9 { static int value() { return 9; } }
final class StagedDexFixture10 { static int value() { return 10; } }
final class StagedDexFixture11 { static int value() { return 11; } }