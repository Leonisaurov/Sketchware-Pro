package mod.pranav.build;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class HotSpotResultCacheTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void cacheMissThenHitRestoresEveryDexFileAndMapping() throws Exception {
        File root = temporaryFolder.newFolder("cache-hit");
        File cacheDirectory = new File(root, "cache");
        HotSpotResultCache cache = new HotSpotResultCache(cacheDirectory, 1024 * 1024);
        File outputDirectory = new File(root, "compiled-dex");
        assertTrue(outputDirectory.mkdirs());
        Files.writeString(new File(outputDirectory, "classes.dex").toPath(), "dex-one");
        Files.writeString(new File(outputDirectory, "classes2.dex").toPath(), "dex-two");
        File mapping = new File(root, "mapping.txt");
        Files.writeString(mapping.toPath(), "sample.Type -> a:\n");
        String key = key(1);
        File stagedDirectory = new File(root, "staged-dex");
        File stagedMapping = new File(root, "staged-mapping.txt");
        assertTrue(stagedDirectory.mkdirs());

        assertFalse(cache.restore(key, stagedDirectory, stagedMapping));
        assertTrue(cache.store(key, outputDirectory, mapping));
        assertTrue(cache.restore(key, stagedDirectory, stagedMapping));

        assertEquals("dex-one", Files.readString(
                new File(stagedDirectory, "classes.dex").toPath()));
        assertEquals("dex-two", Files.readString(
                new File(stagedDirectory, "classes2.dex").toPath()));
        assertEquals("sample.Type -> a:\n", Files.readString(stagedMapping.toPath()));
        try (ZipFile zip = new ZipFile(new File(cacheDirectory, key + ".zip"))) {
            assertNotNull(zip.getEntry("manifest.txt"));
        }
    }

    @Test
    public void keyChangesWhenInputsRulesLibrariesConfigurationOrVersionsChange()
            throws Exception {
        File root = temporaryFolder.newFolder("cache-key");
        File source = write(root, "source.jar", "source-v1");
        File library = write(root, "library.jar", "library-v1");
        File config = write(root, "config.pro", "-keep class sample.** { *; }");
        File r8Jar = write(root, "r8.jar", "r8-9.4.26");
        CompilationRequest request = request(root, source, library, config,
                new String[]{"-dontshrink"}, 26, 4);
        String original = keyFor(request, r8Jar, "9.4.26", "25.0.5.1", "runtime-sha", "x86_64");

        Files.writeString(source.toPath(), "source-v2");
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
        Files.writeString(source.toPath(), "source-v1");

        Files.writeString(library.toPath(), "library-v2");
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
        Files.writeString(library.toPath(), "library-v1");

        Files.writeString(config.toPath(), "-keep class sample.Other { *; }");
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
        Files.writeString(config.toPath(), "-keep class sample.** { *; }");

        CompilationRequest changedRules = request(root, source, library, config,
                new String[]{"-dontoptimize"}, 26, 4);
        assertNotEquals(original, keyFor(changedRules, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.27", "25.0.5.1",
                "runtime-sha", "x86_64"));
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "changed-runtime-sha", "x86_64"));
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.6",
                "runtime-sha", "x86_64"));
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "arm64-v8a"));

        Files.writeString(r8Jar.toPath(), "r8-9.4.27");
        assertNotEquals(original, keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
        Files.writeString(r8Jar.toPath(), "r8-9.4.26");
        assertNotEquals(original, keyFor(request(root, source, library, config,
                        new String[]{"-dontshrink"}, 28, 4), r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
        CompilationRequest reducedWorkers = request.withWorkerCount(2);
        assertEquals(request.getRequestId(), reducedWorkers.getRequestId());
        assertEquals(2, reducedWorkers.getWorkerCount());
        assertNotEquals(original, keyFor(reducedWorkers, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
    }

    @Test
    public void inputAndLibraryIdentityAndOrderContributeToTheKey() throws Exception {
        File root = temporaryFolder.newFolder("cache-input-order");
        File firstSource = write(root, "first-source.jar", "first-source");
        File secondSource = write(root, "second-source.jar", "second-source");
        File firstLibrary = write(root, "first-library.jar", "first-library");
        File secondLibrary = write(root, "second-library.jar", "second-library");
        File config = write(root, "config.pro", "-keep class sample.** { *; }");
        File r8Jar = write(root, "r8.jar", "r8-9.4.26");
        String[] configFiles = {config.getAbsolutePath()};
        String[] rules = {"-dontshrink"};
        String[] libraries = {firstLibrary.getAbsolutePath(), secondLibrary.getAbsolutePath()};
        String[] inputs = {firstSource.getAbsolutePath(), secondSource.getAbsolutePath()};
        CompilationRequest originalRequest = new CompilationRequest("cache-order", rules,
                configFiles, libraries, inputs, 26, 4,
                new File(root, "out.dex").getAbsolutePath(),
                new File(root, "mapping.txt").getAbsolutePath());
        String original = keyFor(originalRequest, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64");

        CompilationRequest reversedInputs = new CompilationRequest("cache-order", rules,
                configFiles, libraries,
                new String[]{secondSource.getAbsolutePath(), firstSource.getAbsolutePath()},
                26, 4, new File(root, "out.dex").getAbsolutePath(),
                new File(root, "mapping.txt").getAbsolutePath());
        assertNotEquals(original, keyFor(reversedInputs, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));

        CompilationRequest reversedLibraries = new CompilationRequest("cache-order", rules,
                configFiles,
                new String[]{secondLibrary.getAbsolutePath(), firstLibrary.getAbsolutePath()},
                inputs, 26, 4, new File(root, "out.dex").getAbsolutePath(),
                new File(root, "mapping.txt").getAbsolutePath());
        assertNotEquals(original, keyFor(reversedLibraries, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));

        Files.writeString(secondLibrary.toPath(), "transitive-library-revised");
        assertNotEquals(original, keyFor(originalRequest, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
    }

    @Test
    public void fileValuedProguardRulesBypassTheCacheUntilTheirInputsAreTracked()
            throws Exception {
        File root = temporaryFolder.newFolder("cache-file-rules");
        File source = write(root, "source.jar", "source");
        File library = write(root, "library.jar", "library");
        File config = write(root, "config.pro", "-applymapping mapping.txt");
        File r8Jar = write(root, "r8.jar", "r8");
        CompilationRequest request = request(root, source, library, config,
                new String[]{"-dontshrink"}, 26, 4);

        assertThrows(IOException.class, () -> keyFor(request, r8Jar, "9.4.26", "25.0.5.1",
                "runtime-sha", "x86_64"));
    }

    @Test
    public void corruptedEntryIsDiscardedWithoutLeavingPartialOutputs() throws Exception {
        File root = temporaryFolder.newFolder("cache-corruption");
        File cacheDirectory = new File(root, "cache");
        HotSpotResultCache cache = new HotSpotResultCache(cacheDirectory, 1024 * 1024);
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        Files.writeString(new File(dexDirectory, "classes.dex").toPath(), "valid dex");
        File mapping = write(root, "mapping.txt", "valid mapping");
        String key = key(2);
        assertTrue(cache.store(key, dexDirectory, mapping));

        File cachedEntry = new File(cacheDirectory, key + ".zip");
        Files.writeString(cachedEntry.toPath(), "corrupt archive");
        File stagedDirectory = new File(root, "staged-dex");
        assertTrue(stagedDirectory.mkdirs());
        File stagedMapping = new File(root, "staged-mapping.txt");
        Files.writeString(new File(stagedDirectory, "stale.dex").toPath(), "stale");
        Files.writeString(stagedMapping.toPath(), "stale mapping");

        assertEquals(HotSpotResultCache.LookupResult.INVALIDATED,
                cache.restoreWithStatus(key, stagedDirectory, stagedMapping));
        assertFalse(cachedEntry.exists());
        assertNotNull(stagedDirectory.list());
        assertEquals(0, stagedDirectory.list().length);
        assertFalse(stagedMapping.exists());
    }

    @Test
    public void publicationIsAtomicAndCancelledOrIncompleteResultsAreNotStored()
            throws Exception {
        File root = temporaryFolder.newFolder("cache-publication");
        File cacheDirectory = new File(root, "cache");
        HotSpotResultCache cache = new HotSpotResultCache(cacheDirectory, 1024 * 1024);
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        Files.writeString(new File(dexDirectory, "classes.dex").toPath(), "dex");
        File missingMapping = new File(root, "missing-mapping.txt");
        assertFalse(cache.store(key(3), dexDirectory, missingMapping));

        File mapping = write(root, "mapping.txt", "mapping");
        Files.write(mapping.toPath(), new byte[128 * 1024]);
        AtomicInteger cancellationChecks = new AtomicInteger();
        assertFalse(cache.store(key(4), dexDirectory, mapping,
                () -> cancellationChecks.incrementAndGet() >= 4));
        assertTrue("Cache store did not reach mid-stream cancellation",
                cancellationChecks.get() >= 4);
        File[] afterCancelledStore = cacheDirectory.listFiles();
        assertTrue(afterCancelledStore == null || afterCancelledStore.length == 0);

        String key = key(5);
        assertTrue(cache.store(key, dexDirectory, mapping));
        File[] files = cacheDirectory.listFiles();
        assertTrue(files != null);
        assertEquals(1, files.length);
        assertEquals(key + ".zip", files[0].getName());
        try (ZipFile zip = new ZipFile(files[0])) {
            assertNotNull(zip.getEntry("mapping.txt"));
            assertNotNull(zip.getEntry("classes.dex"));
        }
    }

    @Test
    public void concurrentStoresPublishACompleteRestorableEntry() throws Exception {
        File root = temporaryFolder.newFolder("cache-concurrent-store");
        HotSpotResultCache cache = new HotSpotResultCache(new File(root, "cache"),
                1024 * 1024);
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        Files.writeString(new File(dexDirectory, "classes.dex").toPath(), "dex-one");
        Files.writeString(new File(dexDirectory, "classes2.dex").toPath(), "dex-two");
        File mapping = write(root, "mapping.txt", "sample.Type -> a:\n");
        String key = key(9);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> firstStore = executor.submit(() -> {
                start.await();
                return cache.store(key, dexDirectory, mapping);
            });
            Future<Boolean> secondStore = executor.submit(() -> {
                start.await();
                return cache.store(key, dexDirectory, mapping);
            });
            start.countDown();
            assertTrue(firstStore.get(10, TimeUnit.SECONDS));
            assertTrue(secondStore.get(10, TimeUnit.SECONDS));

            File stagedDirectory = new File(root, "staged-dex");
            File stagedMapping = new File(root, "staged-mapping.txt");
            assertTrue(cache.restore(key, stagedDirectory, stagedMapping));
            assertEquals("dex-one", Files.readString(
                    new File(stagedDirectory, "classes.dex").toPath()));
            assertEquals("dex-two", Files.readString(
                    new File(stagedDirectory, "classes2.dex").toPath()));
            assertEquals("sample.Type -> a:\n", Files.readString(stagedMapping.toPath()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void separateProcessesShareOnlyCompleteCacheEntries() throws Exception {
        File root = temporaryFolder.newFolder("cache-cross-process");
        File cacheDirectory = new File(root, "cache");
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        byte[] dex = new byte[8 * 1024 * 1024];
        new Random(11).nextBytes(dex);
        Files.write(new File(dexDirectory, "classes.dex").toPath(), dex);
        File mapping = write(root, "mapping.txt", "sample.Type -> a:\n");
        File stagedDirectory = new File(root, "staged-dex");
        File stagedMapping = new File(root, "staged-mapping.txt");
        File gate = new File(root, "start");
        File readerReady = new File(root, "reader-ready");
        File writerReady = new File(root, "writer-ready");
        File writerActive = new File(root, "writer-active");
        File writerDone = new File(root, "writer-done");
        String key = key(10);
        Process reader = null;
        Process writer = null;
        try {
            reader = startCacheProcess("reader", cacheDirectory, dexDirectory, mapping,
                    stagedDirectory, stagedMapping, key, gate, readerReady, writerActive,
                    writerDone);
            assertTrue("Reader process did not become ready",
                    waitForFile(readerReady, reader, 10, TimeUnit.SECONDS));
            writer = startCacheProcess("writer", cacheDirectory, dexDirectory, mapping,
                    stagedDirectory, stagedMapping, key, gate, writerReady, writerActive,
                    writerDone);
            assertTrue("Writer process did not become ready",
                    waitForFile(writerReady, writer, 10, TimeUnit.SECONDS));
            Files.writeString(gate.toPath(), "start");

            assertTrue("Writer process timed out", writer.waitFor(20, TimeUnit.SECONDS));
            Files.writeString(writerDone.toPath(), "done");
            assertTrue("Reader process timed out", reader.waitFor(20, TimeUnit.SECONDS));

            String writerOutput = new String(writer.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            String readerOutput = new String(reader.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            assertEquals(writerOutput, 0, writer.exitValue());
            assertEquals(readerOutput, 0, reader.exitValue());
            assertTrue(readerOutput, readerOutput.contains("OVERLAP_ATTEMPTS="));
            assertTrue(readerOutput, readerOutput.contains("COMPLETE_HITS="));
        } finally {
            if (writer != null && writer.isAlive()) writer.destroyForcibly();
            if (reader != null && reader.isAlive()) reader.destroyForcibly();
        }
    }

    @Test
    public void oldestEntryIsEvictedWhenStorageLimitIsReached() throws Exception {
        File root = temporaryFolder.newFolder("cache-limit");
        File sizingCacheDirectory = new File(root, "sizing-cache");
        HotSpotResultCache sizingCache = new HotSpotResultCache(sizingCacheDirectory,
                1024 * 1024);
        File dexDirectory = new File(root, "dex");
        assertTrue(dexDirectory.mkdirs());
        byte[] dex = new byte[1024];
        new Random(7).nextBytes(dex);
        Files.write(new File(dexDirectory, "classes.dex").toPath(), dex);
        File mapping = new File(root, "mapping.txt");
        Files.write(mapping.toPath(), new byte[128]);
        String firstKey = key(6);
        assertTrue(sizingCache.store(firstKey, dexDirectory, mapping));
        long oneEntryBytes = new File(sizingCacheDirectory, firstKey + ".zip").length();

        File cacheDirectory = new File(root, "limited-cache");
        long storageLimit = oneEntryBytes * 2 - 128;
        HotSpotResultCache limitedCache = new HotSpotResultCache(cacheDirectory, storageLimit);
        String secondKey = key(7);
        assertTrue(limitedCache.store(firstKey, dexDirectory, mapping));
        File firstEntry = new File(cacheDirectory, firstKey + ".zip");
        assertTrue(firstEntry.setLastModified(System.currentTimeMillis() - 10_000));
        assertTrue(limitedCache.store(secondKey, dexDirectory, mapping));

        assertFalse(firstEntry.exists());
        assertTrue(new File(cacheDirectory, secondKey + ".zip").isFile());
        long totalBytes = 0;
        for (File file : cacheDirectory.listFiles()) totalBytes += file.length();
        assertTrue(totalBytes <= storageLimit);
    }

    @Test
    public void staleTemporaryArchivesAreCleanedOnCacheAccess() throws Exception {
        File root = temporaryFolder.newFolder("cache-temp-cleanup");
        File cacheDirectory = new File(root, "cache");
        assertTrue(cacheDirectory.mkdirs());
        File staleTemporary = new File(cacheDirectory, ".r8-result-abandoned.tmp");
        Files.writeString(staleTemporary.toPath(), "partial archive");
        assertTrue(staleTemporary.setLastModified(
                System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000));

        HotSpotResultCache cache = new HotSpotResultCache(cacheDirectory, 1024);
        assertFalse(cache.restore(key(8), new File(root, "staged-dex"),
                new File(root, "staged-mapping.txt")));

        assertFalse(staleTemporary.exists());
    }

    private static File write(File directory, String name, String contents) throws Exception {
        File file = new File(directory, name);
        Files.writeString(file.toPath(), contents, StandardCharsets.UTF_8);
        return file;
    }

    private static Process startCacheProcess(String mode, File cacheDirectory, File dexDirectory,
            File mapping, File stagedDirectory, File stagedMapping, String key, File gate,
            File ready, File writerActive, File writerDone) throws Exception {
        String separator = File.pathSeparator;
        String classpath = System.getProperty("java.class.path", "")
                + separator + codeSource(HotSpotResultCacheProcessWorker.class)
                + separator + codeSource(HotSpotResultCache.class);
        String sdkRoot = System.getenv("ANDROID_HOME");
        if (sdkRoot == null || sdkRoot.isEmpty()) sdkRoot = System.getenv("ANDROID_SDK_ROOT");
        if (sdkRoot != null && !sdkRoot.isEmpty()) {
            File androidJar = new File(sdkRoot, "platforms/android-37/android.jar");
            if (androidJar.isFile()) classpath += separator + androidJar.getAbsolutePath();
        }
        File java = new File(System.getProperty("java.home"), "bin/java");
        return new ProcessBuilder(java.getAbsolutePath(), "-Xmx128m", "-cp", classpath,
                HotSpotResultCacheProcessWorker.class.getName(), mode,
                cacheDirectory.getAbsolutePath(), dexDirectory.getAbsolutePath(),
                mapping.getAbsolutePath(), stagedDirectory.getAbsolutePath(),
                stagedMapping.getAbsolutePath(), key, gate.getAbsolutePath(),
                ready.getAbsolutePath(), writerActive.getAbsolutePath(),
                writerDone.getAbsolutePath())
                .redirectErrorStream(true)
                .start();
    }

    private static String codeSource(Class<?> type) throws Exception {
        URI location = type.getProtectionDomain().getCodeSource().getLocation().toURI();
        return new File(location).getAbsolutePath();
    }

    private static boolean waitForFile(File file, Process process, long timeout,
            TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (!file.isFile() && process.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        return file.isFile();
    }

    private static CompilationRequest request(File root, File source, File library, File config,
            String[] rules, int minApi, int workerCount) {
        return new CompilationRequest("cache-test", rules,
                new String[]{config.getAbsolutePath()}, new String[]{library.getAbsolutePath()},
                new String[]{source.getAbsolutePath()}, minApi, workerCount,
                new File(root, "out.dex").getAbsolutePath(),
                new File(root, "out-mapping.txt").getAbsolutePath());
    }

    private static String keyFor(CompilationRequest request, File r8Jar, String version,
            String runtimeRelease, String runtimeSha256, String abi) throws Exception {
        return HotSpotResultCache.keyFor(request, version, r8Jar, runtimeRelease,
                runtimeSha256, abi);
    }

    private static String key(int value) {
        return String.format("%064x", value);
    }
}