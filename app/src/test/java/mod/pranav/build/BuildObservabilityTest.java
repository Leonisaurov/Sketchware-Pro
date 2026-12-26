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
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("r8", 19,
                2, null, 3, null, null, 4, 4, null, null, 0, null, null,
                "test-version", null));
        observability.recordMemoryBoundary("after_r8");
        observability.finish("cancelled", "cancelled");

        JsonObject record = readRecord(observability.getOutputFile());
        for (String required : Arrays.asList("schemaVersion", "buildIdentifier",
                "toolchainVersions", "backend", "projectClassification", "buildResult",
                "phaseTimings", "memory", "workers", "dependencyStatistics",
                "cacheStatistics", "dexInventory", "apkAabInventory",
                "publishedArtifactHashes", "transactionTimings", "retryInformation")) {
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
    public void recordsPackagedDexEntriesFromApkZipDirectoryWithoutReadingContents()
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
    }

    @Test
    public void cacheMissProcessingTimeSumsActualHotSpotChildInvocations() throws Exception {
        BuildObservability observability = new BuildObservability(
                temporaryFolder.newFolder("cache-processing-time"));
        observability.recordCacheLookup(false, 11, 17, -1, false);
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 37,
                2, null, 3, 1, 50L, 4, 4, null, false, 0, 0, 37L,
                "r8-test", false, "jdk-test", 128L * 1024L * 1024L, null));
        observability.recordCompilerInvocation(new CompilerInvocationMetrics("hotspot-r8", 23,
                2, null, 3, 1, 50L, 4, 1, null, false, 1, 0, 23L,
                "r8-test", false, "jdk-test", 128L * 1024L * 1024L, null));
        observability.finish("success", null);

        JsonObject record = readRecord(observability.getOutputFile());
        JsonObject cache = record.getAsJsonObject("cacheStatistics");
        assertEquals(1, cache.get("misses").getAsInt());
        assertEquals(11, cache.get("preparationNanos").getAsLong());
        assertEquals(17, cache.get("lookupNanos").getAsLong());
        assertEquals(60, cache.get("unreusedInputProcessingNanos").getAsLong());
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
}