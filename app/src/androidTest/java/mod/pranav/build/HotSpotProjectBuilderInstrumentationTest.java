package mod.pranav.build;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.Assume;
import org.junit.runner.RunWith;

import dalvik.system.DexFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import a.a.a.ProjectBuilder;
import a.a.a.yq;
import mod.hey.studios.build.BuildSettings;
import mod.hey.studios.project.proguard.ProguardHandler;
import mod.jbk.build.BuiltInLibraries;
import mod.jbk.util.LogUtil;
import mod.hey.studios.project.ProjectSettings;
import mod.pranav.hotspot.HotSpotProcessRunner;
import pro.sketchware.utility.FileUtil;

@RunWith(AndroidJUnit4.class)
public final class HotSpotProjectBuilderInstrumentationTest {
    private static final String TAG = "HotSpotProjectBuilderTest";

    @Test
    public void cancellationStopsHotSpotChildAndSerializesCompetingRequest() throws Exception {
        Assume.assumeTrue("HotSpot integration runs only in the runtime-enabled CI variant",
                pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String projectId = "hotspot_cancel_" + UUID.randomUUID().toString().replace("-", "");
        File testDirectory = new File(context.getFilesDir(), "hotspot-cancel-tests/" + projectId);
        assertTrue("Could not create cancellation test directory", testDirectory.mkdirs());
        File inputJar = new File(testDirectory, "program.jar");
        File outputDirectory = new File(testDirectory, "published-dex");
        File mappingFile = new File(testDirectory, "published-mapping.txt");
        File primaryDex = new File(outputDirectory, "classes.dex");
        File secondaryDex = new File(outputDirectory, "classes2.dex");
        String backendProjectId = projectId;
        HotSpotCompilerBackend backend = null;
        HotSpotCompilerBackend queuedBackend = null;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<CompilationResult> compilationFuture = null;
        Future<CompilationResult> queuedCompilationFuture = null;
        BuildMemoryBudgetManager.CompilationLease activeLease = null;
        try {
            copyCancellationFixture(InstrumentationRegistry.getInstrumentation().getContext(),
                    inputJar);
            BuiltInLibraries.extractCompileAssets();
            File androidJar = new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH,
                    "android.jar");
            assertTrue("Sketchware did not extract android.jar for the cancellation fixture",
                    androidJar.isFile() && androidJar.length() > 0);

            assertTrue("Could not create published DEX directory", outputDirectory.mkdirs());
            writeText(primaryDex, "previous-primary-dex");
            writeText(secondaryDex, "previous-secondary-dex");
            writeText(mappingFile, "previous-mapping");
            String primaryDigest = sha256(primaryDex);
            String secondaryDigest = sha256(secondaryDex);
            String mappingDigest = sha256(mappingFile);

            CompilationRequest request = new CompilationRequest(backendProjectId,
                    new String[]{"-keep class bench.C* { *; }",
                            "-dontnote cancellation." + projectId + ".**"},
                    new String[0], new String[]{androidJar.getAbsolutePath()},
                    new String[]{inputJar.getAbsolutePath()}, 26, 4,
                    outputDirectory.getAbsolutePath(), mappingFile.getAbsolutePath());
            CompilationFileStaging staging = new CompilationFileStaging(request);
            File queuedRoot = new File(testDirectory, "queued-request");
            assertTrue("Could not create queued request directory", queuedRoot.mkdirs());
            File queuedOutputDirectory = new File(queuedRoot, "published-dex");
            File queuedMappingFile = new File(queuedRoot, "published-mapping.txt");
            String queuedProjectId = projectId + "_queued";
            CompilationRequest queuedRequest = new CompilationRequest(queuedProjectId,
                    new String[]{"-keep class bench.C* { *; }",
                            "-dontnote cancellation." + queuedProjectId + ".**"},
                    new String[0], new String[]{androidJar.getAbsolutePath()},
                    new String[]{inputJar.getAbsolutePath()}, 26, 4,
                    queuedOutputDirectory.getAbsolutePath(), queuedMappingFile.getAbsolutePath());
            backend = new HotSpotCompilerBackend(context, 384L * 1024L * 1024L);
            queuedBackend = new HotSpotCompilerBackend(context, 384L * 1024L * 1024L);
            HotSpotCompilerBackend activeBackend = backend;
            HotSpotCompilerBackend activeQueuedBackend = queuedBackend;
            CountDownLatch waitingRequestStarted = new CountDownLatch(1);
            CountDownLatch queuedCompileStarted = new CountDownLatch(1);
            CountDownLatch queuedChildExited = new CountDownLatch(1);
            CountDownLatch cancellationIssued = new CountDownLatch(1);
            CountDownLatch childExited = new CountDownLatch(1);
            AtomicInteger childSamples = new AtomicInteger();
            AtomicBoolean cancelOnce = new AtomicBoolean();
            AtomicLong childPid = new AtomicLong(-1);
            AtomicLong childStartTimeTicks = new AtomicLong(-1);
            AtomicLong exitedPid = new AtomicLong(-1);
            AtomicLong exitedStartTimeTicks = new AtomicLong(-1);
            AtomicInteger childExitCode = new AtomicInteger(Integer.MIN_VALUE);
            AtomicLong queuedChildPid = new AtomicLong(-1);
            AtomicLong queuedChildStartTimeTicks = new AtomicLong(-1);
            AtomicInteger queuedChildExitCode = new AtomicInteger(Integer.MIN_VALUE);
            CompilerBackend.ProgressListener listener = new CompilerBackend.ProgressListener() {
                @Override
                public void onProgress(String message) {
                    Log.i(TAG, "CANCELLATION_TEST_PROGRESS=" + message);
                }

                @Override
                public void onCompilerProcessMemorySample(long processId,
                        long processStartTimeTicks, long elapsedNanos, long rssBytes, long pssKb,
                        String pssSource, long parentPssKb, long availableMemoryBytes,
                        long sampleCollectionNanos, String unavailableReason) {
                    if (processId <= 0 || processStartTimeTicks <= 0) return;
                    childPid.set(processId);
                    childStartTimeTicks.set(processStartTimeTicks);
                    if (childSamples.incrementAndGet() >= 2
                            && cancelOnce.compareAndSet(false, true)) {
                        activeBackend.cancel();
                        cancellationIssued.countDown();
                    }
                }

                @Override
                public void onCompilerProcessExited(long processId, long processStartTimeTicks,
                        int exitCode) {
                    exitedPid.set(processId);
                    exitedStartTimeTicks.set(processStartTimeTicks);
                    childExitCode.set(exitCode);
                    childExited.countDown();
                }
            };
            CompilerBackend.ProgressListener queuedListener =
                    new CompilerBackend.ProgressListener() {
                @Override
                public void onProgress(String message) {
                    Log.i(TAG, "QUEUED_CANCELLATION_TEST_PROGRESS=" + message);
                }

                @Override
                public void onCompilerProcessMemorySample(long processId,
                        long processStartTimeTicks, long elapsedNanos, long rssBytes, long pssKb,
                        String pssSource, long parentPssKb, long availableMemoryBytes,
                        long sampleCollectionNanos, String unavailableReason) {
                    if (processId <= 0 || processStartTimeTicks <= 0) return;
                    queuedChildPid.set(processId);
                    queuedChildStartTimeTicks.set(processStartTimeTicks);
                }

                @Override
                public void onCompilerProcessExited(long processId, long processStartTimeTicks,
                        int exitCode) {
                    queuedChildPid.set(processId);
                    queuedChildStartTimeTicks.set(processStartTimeTicks);
                    queuedChildExitCode.set(exitCode);
                    queuedChildExited.countDown();
                }
            };

            activeLease = BuildMemoryBudgetManager.acquireR8Compilation();
            compilationFuture = executor.submit(() -> activeBackend.compile(request, listener));
            queuedCompilationFuture = executor.submit(() -> {
                waitingRequestStarted.countDown();
                BuildMemoryBudgetManager.CompilationLease queuedLease =
                        BuildMemoryBudgetManager.acquireR8Compilation();
                try {
                    queuedCompileStarted.countDown();
                    return activeQueuedBackend.compile(queuedRequest, queuedListener);
                } finally {
                    queuedLease.close();
                }
            });
            assertTrue("Competing compilation did not reach admission",
                    waitingRequestStarted.await(5, TimeUnit.SECONDS));
            assertFalse("Competing compilation bypassed the active R8 lease",
                    queuedCompilationFuture.isDone());
            assertTrue("HotSpot child did not reach the second memory sample before timeout",
                    cancellationIssued.await(45, TimeUnit.SECONDS));

            CompilationResult result = compilationFuture.get(20, TimeUnit.SECONDS);
            assertFalse("Cancelled HotSpot R8 was reported as successful", result.isSuccess());
            assertEquals("HotSpot cancellation was not classified correctly",
                    BuildDiagnostics.CANCELLED, result.getDiagnostics().getCategory());
            assertTrue("The cancelled child did not report its PID and start time",
                    childPid.get() > 0 && childStartTimeTicks.get() > 0);
            assertTrue("The child process identity survived cancellation",
                    !HotSpotProcessRunner.isProcessIdentityCurrent(
                            childPid.get(), childStartTimeTicks.get()));
            assertTrue("The child exit callback was not delivered",
                    childExited.await(5, TimeUnit.SECONDS));
            assertEquals(childPid.get(), exitedPid.get());
            assertEquals(childStartTimeTicks.get(), exitedStartTimeTicks.get());
            assertTrue("Cancelled R8 child unexpectedly exited successfully",
                    childExitCode.get() != 0);
            assertEquals("Cancellation changed the published primary DEX", primaryDigest,
                    sha256(primaryDex));
            assertEquals("Cancellation changed the published secondary DEX", secondaryDigest,
                    sha256(secondaryDex));
            assertEquals("Cancellation changed the published mapping", mappingDigest,
                    sha256(mappingFile));
            assertFalse("Cancellation left staged DEX files",
                    staging.getStagedOutputDirectory().exists());
            assertFalse("Cancellation left a staged mapping", staging.getStagedMappingFile().exists());

            activeLease.close();
            activeLease = null;
            assertTrue("Queued request did not reach admission after lease release",
                    queuedCompileStarted.await(5, TimeUnit.SECONDS));
            CompilationResult queuedResult = queuedCompilationFuture.get(90, TimeUnit.SECONDS);
            assertNotNull("Queued R8 returned no diagnostics", queuedResult.getDiagnostics());
            assertTrue("Queued R8 compilation failed: " + queuedResult.getDiagnostics().getMessage(),
                    queuedResult.isSuccess());
            Set<String> queuedClasses = readDexClasses(queuedOutputDirectory);
            int queuedFixtureClassCount = 0;
            for (String className : queuedClasses) {
                if (className.startsWith("bench.C")) queuedFixtureClassCount++;
            }
            assertEquals("Queued R8 output did not preserve all program classes", 20_000,
                    queuedFixtureClassCount);
            assertTrue("Queued R8 output is missing the first fixture class",
                    queuedClasses.contains("bench.C000000"));
            assertTrue("Queued R8 output is missing the last fixture class",
                    queuedClasses.contains("bench.C019999"));
            assertTrue("Queued R8 did not publish its mapping file", queuedMappingFile.isFile());
            assertTrue("Queued R8 child exit callback was not delivered",
                    queuedChildExited.await(5, TimeUnit.SECONDS));
            assertTrue("Queued R8 child identity was not recorded",
                    queuedChildPid.get() > 0 && queuedChildStartTimeTicks.get() > 0);
            assertTrue("Queued R8 reused the cancelled child's PID/start-time identity",
                    queuedChildPid.get() != childPid.get()
                            || queuedChildStartTimeTicks.get() != childStartTimeTicks.get());
            assertEquals("Queued R8 child did not exit successfully", 0,
                    queuedChildExitCode.get());
            assertFalse("Queued R8 child remained alive after publication",
                    HotSpotProcessRunner.isProcessIdentityCurrent(
                            queuedChildPid.get(), queuedChildStartTimeTicks.get()));
            Log.i(TAG, "HOTSPOT_CHILD_CANCELLATION=PASSED pid=" + childPid.get()
                    + " samples=" + childSamples.get()
                    + " exitCode=" + childExitCode.get()
                    + " outputsPreserved=true queuedCompile=PASSED"
                    + " queuedPid=" + queuedChildPid.get());
        } finally {
            if (backend != null) backend.cancel();
            if (queuedBackend != null) queuedBackend.cancel();
            if (compilationFuture != null && !compilationFuture.isDone()) {
                try {
                    compilationFuture.get(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    compilationFuture.cancel(true);
                }
            }
            if (activeLease != null) activeLease.close();
            if (queuedCompilationFuture != null && !queuedCompilationFuture.isDone()) {
                try {
                    queuedCompilationFuture.get(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    queuedCompilationFuture.cancel(true);
                }
            }
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
            deleteRecursively(testDirectory);
        }
    }

    @Test
    public void projectBuilderCompilesSameProjectWithArtAndHotSpot() throws Exception {
        Assume.assumeTrue("HotSpot integration runs only in the runtime-enabled CI variant",
                pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String projectId = "hotspot_ci_" + UUID.randomUUID().toString().replace("-", "");
        File projectDirectory = new File(context.getFilesDir(), "hotspot-projects/" + projectId);
        File classesDirectory = new File(projectDirectory, "bin/classes");
        File dexDirectory = new File(projectDirectory, "bin/dex");
        File mappingFile = new File(projectDirectory, "bin/mapping.txt");
        String appPackage = "pro.sketchware.test.hotspot" + projectId.substring("hotspot_ci_".length());
        String dexValidation = "not_checked";
        boolean cacheEnabled = pro.sketchware.BuildConfig.HOTSPOT_RESULT_CACHE_ENABLED;
        String cacheValidation = cacheEnabled ? "pending" : "opt_out";
        ProjectBuilder builder = null;
        File artApk = null;
        File hotspotApk = null;
        File mainActivitySourceFile = null;
        File cacheDependencyJar = null;
        String mainActivitySource = null;
        String projectProguardRules = null;
        long artColdMs = -1;
        long hotspotColdMs = -1;
        long cacheHitMs = -1;
        long dependencyMissMs = -1;
        long ruleMissMs = -1;
        long configurationMissMs = -1;
        long sourceMissMs = -1;
        long cacheStorageBytes = -1;
        String cacheOutputDexFingerprint = null;
        String cacheOutputMappingFingerprint = null;
        try {
            HashMap<String, Object> metadata = createMetadata(projectId, appPackage);
            yq project = new yq(context, projectDirectory.getAbsolutePath(), metadata);
            project.c(context);
            project.e();
            project.projectSettings.setValue(ProjectSettings.SETTING_MINIMUM_SDK_VERSION, "26");
            project.projectSettings.setValue(ProjectSettings.SETTING_TARGET_SDK_VERSION, "35");
            project.N.isDebugBuild = true;
            ProguardHandler projectProguard = new ProguardHandler(projectId);
            projectProguardRules = "-keep class " + appPackage + ".MainActivity { *; }\n"
                    + "-keep class bench.C000000 { *; }\n";
            writeText(new File(projectProguard.getCustomProguardRules()), projectProguardRules);
            writeText(new File(project.androidManifestPath), manifest(appPackage));
            writeText(new File(project.resDirectoryPath + "/values/strings.xml"),
                    "<resources><string name=\"integration_label\">HotSpot integration"
                            + "</string></resources>\n");
            mainActivitySourceFile = new File(project.javaFilesPath + "/"
                    + appPackage.replace('.', '/') + "/MainActivity.java");
            mainActivitySource = mainActivity(appPackage);
            writeText(mainActivitySourceFile, mainActivitySource);
            File resourceOutputDirectory = new File(project.resourcesApkPath).getParentFile();
            assertTrue("ProjectBuilder resource output directory is not writable: "
                    + resourceOutputDirectory, resourceOutputDirectory.isDirectory()
                    && resourceOutputDirectory.canWrite());
            Log.i(TAG, "ProjectBuilder test root=" + projectDirectory
                    + " resourceOutput=" + project.resourcesApkPath
                    + " writable=" + resourceOutputDirectory.canWrite());

            BuiltInLibraries.extractCompileAssets();
            File androidJar = new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH,
                    "android.jar");
            assertTrue("Sketchware did not extract its compile platform android.jar: " + androidJar,
                    androidJar.isFile() && androidJar.length() > 0);
            builder = new ProjectBuilder(context, project);
            LogUtil.setLogToLogcatToo(true);
            builder.buildBuiltInLibraryInformation();
            builder.maybeExtractAapt2();
            builder.compileResources();
            builder.compileJavaCode();
            extractProgramClasses(InstrumentationRegistry.getInstrumentation().getContext(),
                    classesDirectory);
            assertD8MergeFailurePreservesPublishedOutputs(projectDirectory);
            ProguardHandler settings = builder.proguard;
            settings.setProguardEnabled(true);
            settings.setR8Enabled(true);
            settings.setShrinkEnabled(true);
            settings.setObfuscateEnabled(true);
            settings.setOptimizeEnabled(false);

            if (cacheEnabled) {
                cacheDependencyJar = new File(projectDirectory,
                        "cache-fixtures/dependency.jar");
                writeCacheDependencyJar(cacheDependencyJar, "dependency-v1");
                builder.build_settings.setValue(BuildSettings.SETTING_CLASSPATH,
                        cacheDependencyJar.getAbsolutePath());
            }

            settings.setR8Backend(R8BackendFactory.ORIGINAL_ART);
            long artColdStarted = SystemClock.elapsedRealtime();
            builder.runR8();
            artColdMs = SystemClock.elapsedRealtime() - artColdStarted;
            BuildDiagnostics artDiagnostics = builder.getLastR8Diagnostics();
            assertNotNull("ProjectBuilder did not retain ART diagnostics", artDiagnostics);
            assertEquals(artDiagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                    artDiagnostics.getCategory());
            assertConfiguredWorkers(artDiagnostics);
            Set<String> artDexClasses = readDexClasses(dexDirectory);
            assertTrue("ART produced no DEX classes", !artDexClasses.isEmpty());
            assertTrue("ART mapping is empty or missing",
                    mappingFile.isFile() && mappingFile.length() > 0);
            assertD8MergeSuccess(projectDirectory, dexDirectory, artDexClasses);
            builder.getDexFilesReady();
            builder.buildApk();
            builder.signDebugApk();
            File downloadsDirectory = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            assertTrue("Emulator Downloads directory is not writable",
                    downloadsDirectory.isDirectory() || downloadsDirectory.mkdirs());
            artApk = new File(downloadsDirectory, projectId + "-art.apk");
            hotspotApk = new File(downloadsDirectory, projectId + "-hotspot.apk");
            stageGeneratedApk(new File(project.finalToInstallApkPath), artApk);

            settings.setR8Backend(R8BackendFactory.EMBEDDED_HOTSPOT);
            long hotspotColdStarted = SystemClock.elapsedRealtime();
            builder.runR8();
            hotspotColdMs = SystemClock.elapsedRealtime() - hotspotColdStarted;
            BuildDiagnostics hotspotDiagnostics = builder.getLastR8Diagnostics();
            assertNotNull("ProjectBuilder did not retain HotSpot diagnostics", hotspotDiagnostics);
            assertEquals(hotspotDiagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                    hotspotDiagnostics.getCategory());
            assertConfiguredWorkers(hotspotDiagnostics);
            assertEquals("ART and HotSpot used different requested worker counts",
                    artDiagnostics.getRequestedWorkerCount(),
                    hotspotDiagnostics.getRequestedWorkerCount());
            assertEquals("ProjectBuilder did not report the HotSpot compiler phase",
                    "hotspot-r8", hotspotDiagnostics.getPhase());
            assertTrue("HotSpot R8 was not launched in a child process",
                    hotspotDiagnostics.getProcessPid() > 0
                            && hotspotDiagnostics.getProcessPid() != android.os.Process.myPid());
            Set<String> hotspotDexClasses = readDexClasses(dexDirectory);
            assertTrue("HotSpot produced no DEX classes", !hotspotDexClasses.isEmpty());
            assertTrue("HotSpot mapping is empty or missing",
                    mappingFile.isFile() && mappingFile.length() > 0);
            assertEquals("ART and HotSpot produced different DEX class sets",
                    artDexClasses, hotspotDexClasses);
            assertTrue("Expected kept entry point is absent from HotSpot DEX",
                    hotspotDexClasses.contains("bench.C000000"));
            assertTrue("Generated Activity is absent from HotSpot DEX",
                    hotspotDexClasses.contains(appPackage + ".MainActivity"));
            String hotspotDexFingerprint = dexFingerprint(dexDirectory);
            String hotspotMappingFingerprint = sha256(mappingFile);

            File malformedClassFile = new File(classesDirectory, "Malformed.class");
            writeText(malformedClassFile, "not a class file");
            builder.shrinkerSkipped = true;
            Exception d8Failure = null;
            try {
                builder.createDexFilesFromClasses();
            } catch (Exception error) {
                d8Failure = error;
            } finally {
                builder.shrinkerSkipped = false;
                malformedClassFile.delete();
            }
            assertTrue("D8 did not reject the malformed class fixture",
                    d8Failure instanceof CompilationFailedException);
            assertTrue("Malformed class fixture was not removed", !malformedClassFile.exists());
            assertEquals("Failed D8 fallback replaced the last successful DEX output",
                    hotspotDexFingerprint, dexFingerprint(dexDirectory));
            assertEquals("Failed D8 fallback replaced the last successful mapping",
                    hotspotMappingFingerprint, sha256(mappingFile));

            if (cacheEnabled) {
                cacheOutputDexFingerprint = hotspotDexFingerprint;
                cacheOutputMappingFingerprint = hotspotMappingFingerprint;
                File[] originalDexFiles = dexDirectory.listFiles(file -> file.isFile()
                        && file.getName().matches("classes[0-9]*\\.dex"));
                assertNotNull("Could not enumerate DEX files before cache-hit verification",
                        originalDexFiles);
                for (File dexFile : originalDexFiles) {
                    assertTrue("Could not remove DEX file before cache-hit verification",
                            dexFile.delete());
                }
                assertTrue("Could not remove mapping before cache-hit verification",
                        mappingFile.delete());

                long cacheHitStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                cacheHitMs = SystemClock.elapsedRealtime() - cacheHitStarted;
                BuildDiagnostics cacheHitDiagnostics = builder.getLastR8Diagnostics();
                assertNotNull("ProjectBuilder did not retain cache-hit diagnostics",
                        cacheHitDiagnostics);
                assertEquals(cacheHitDiagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                        cacheHitDiagnostics.getCategory());
                assertEquals("ProjectBuilder did not report the R8 cache hit",
                        "hotspot-r8-cache", cacheHitDiagnostics.getPhase());
                assertEquals("Cache hit changed the DEX files", cacheOutputDexFingerprint,
                        dexFingerprint(dexDirectory));
                assertEquals("Cache hit changed the mapping", cacheOutputMappingFingerprint,
                        sha256(mappingFile));

                writeCacheDependencyJar(cacheDependencyJar, "dependency-v2");
                long dependencyMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                dependencyMissMs = SystemClock.elapsedRealtime() - dependencyMissStarted;
                assertHotSpotCacheMiss(builder, "dependency change");

                writeText(new File(projectProguard.getCustomProguardRules()),
                        projectProguardRules + "-dontnote bench.**\n");
                long ruleMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                ruleMissMs = SystemClock.elapsedRealtime() - ruleMissStarted;
                assertHotSpotCacheMiss(builder, "rule change");

                builder.settings.setValue(
                        ProjectSettings.SETTING_MINIMUM_SDK_VERSION, "27");
                long configurationMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                configurationMissMs = SystemClock.elapsedRealtime() - configurationMissStarted;
                assertHotSpotCacheMiss(builder, "compiler configuration change");

                String revisedSource = mainActivitySource.replace(
                        "public final class MainActivity extends Activity {",
                        "public final class MainActivity extends Activity {\n"
                                + "  public static final String CACHE_SOURCE_REVISION = \"source-v2\";");
                assertNotEquals("Source fixture did not change", mainActivitySource,
                        revisedSource);
                writeText(mainActivitySourceFile, revisedSource);
                builder.compileJavaCode();
                extractProgramClasses(InstrumentationRegistry.getInstrumentation().getContext(),
                        classesDirectory);
                long sourceMissStarted = SystemClock.elapsedRealtime();
                builder.runR8();
                sourceMissMs = SystemClock.elapsedRealtime() - sourceMissStarted;
                assertHotSpotCacheMiss(builder, "source change");
                assertNotEquals("Source change reused stale DEX files", cacheOutputDexFingerprint,
                        dexFingerprint(dexDirectory));

                cacheStorageBytes = directoryBytes(
                        new File(context.getCacheDir(), "hotspot-r8-results-v1"));
                cacheValidation = "passed";
                Log.i(TAG, "HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED hotspotColdR8Ms="
                        + hotspotColdMs + " artColdR8Ms=" + artColdMs
                        + " cacheHitR8Ms=" + cacheHitMs
                        + " dependencyMissR8Ms=" + dependencyMissMs
                        + " ruleMissR8Ms=" + ruleMissMs
                        + " configurationMissR8Ms=" + configurationMissMs
                        + " sourceMissR8Ms=" + sourceMissMs
                        + " cacheStorageBytes=" + cacheStorageBytes
                        + " dexFingerprint=" + dexFingerprint(dexDirectory)
                        + " mappingSha256=" + sha256(mappingFile)
                        + " d8FailurePreservedOutputs=true");
            }

            builder.getDexFilesReady();
            builder.buildApk();
            builder.signDebugApk();
            stageGeneratedApk(new File(project.finalToInstallApkPath), hotspotApk);

            builder.shrinkerSkipped = true;
            try {
                builder.createDexFilesFromClasses();
            } finally {
                builder.shrinkerSkipped = false;
            }
            Set<String> d8FallbackClasses = readDexClasses(dexDirectory);
            assertTrue("D8 fallback omitted the generated Activity",
                    d8FallbackClasses.contains(appPackage + ".MainActivity"));
            assertTrue("D8 fallback did not remove the stale R8 mapping", !mappingFile.exists());
            Log.i(TAG, "HOTSPOT_D8_FALLBACK=PASSED classes=" + d8FallbackClasses.size()
                    + " mappingRemoved=true");
            if (cacheEnabled) {
                logCacheResults(Build.VERSION.SDK_INT, Build.MODEL, Build.SUPPORTED_ABIS[0],
                        hotspotDexClasses.size(), artDiagnostics, hotspotDiagnostics,
                        artColdMs, hotspotColdMs, cacheHitMs, dependencyMissMs, ruleMissMs,
                        configurationMissMs, sourceMissMs, cacheStorageBytes,
                        cacheOutputDexFingerprint, cacheOutputMappingFingerprint, true, true);
            }

            dexValidation = "passed";
            Log.i(TAG, "HOTSPOT_PROJECT_BUILDER_APKS package=" + appPackage
                    + " art=" + artApk.getAbsolutePath()
                    + " hotspot=" + hotspotApk.getAbsolutePath());
            Log.i(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=PASSED backend=embedded_hotspot"
                    + " artApkPackaged=true hotspotApkPackaged=true"
                    + " artClasses=" + artDexClasses.size()
                    + " hotspotClasses=" + hotspotDexClasses.size()
                    + " childPid=" + hotspotDiagnostics.getProcessPid()
                    + " hotspotHeapBytes=" + hotspotDiagnostics.getHeapMaxBytes()
                    + " mappingBytes=" + mappingFile.length()
                    + " dexValidation=" + dexValidation
                    + " cacheValidation=" + cacheValidation);
        } finally {
            if (builder != null) builder.cancelR8Compilation();
            if (!"passed".equals(dexValidation)) {
                if (artApk != null) artApk.delete();
                if (hotspotApk != null) hotspotApk.delete();
            }
            deleteRecursively(projectDirectory);
            deleteRecursively(new File(FileUtil.getExternalStorageDir(),
                    ".sketchware/data/" + projectId));
            if (!"passed".equals(dexValidation)) {
                Log.e(TAG, "HOTSPOT_PROJECT_BUILDER_INTEGRATION=FAILED dexValidation="
                        + dexValidation + " cacheValidation=" + cacheValidation);
            }
        }
    }

    private static HashMap<String, Object> createMetadata(String projectId, String packageName) {
        HashMap<String, Object> metadata = new HashMap<>();
        metadata.put("sc_id", projectId);
        metadata.put("my_sc_pkg_name", packageName);
        metadata.put("my_ws_name", "HotSpot CI integration");
        metadata.put("my_app_name", "HotSpot CI integration");
        metadata.put("sc_ver_code", "1");
        metadata.put("sc_ver_name", "1.0");
        return metadata;
    }

    private static String manifest(String packageName) {
        return "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" "
                + "package=\"" + packageName + "\">"
                + "<application android:label=\"HotSpot CI\" android:debuggable=\"true\">"
                + "<activity android:name=\".MainActivity\" android:exported=\"true\">"
                + "<intent-filter><action android:name=\"android.intent.action.MAIN\"/>"
                + "<category android:name=\"android.intent.category.LAUNCHER\"/>"
                + "</intent-filter></activity></application></manifest>";
    }

    private static String mainActivity(String packageName) {
        return "package " + packageName + ";\n"
                + "import android.app.Activity;\n"
                + "import android.os.Bundle;\n"
                + "import android.util.Log;\n"
                + "import android.widget.TextView;\n"
                + "public final class MainActivity extends Activity {\n"
                + "  @Override public void onCreate(Bundle state) {\n"
                + "    super.onCreate(state);\n"
                + "    Log.i(\"SketchwareProjectBuilderSample\", \"HOTSPOT_PROJECT_APK_OK\");\n"
                + "    TextView marker = new TextView(this);\n"
                + "    marker.setText(\"HOTSPOT_PROJECT_APK_OK\");\n"
                + "    setContentView(marker);\n"
                + "  }\n"
                + "}\n";
    }

    private static void extractProgramClasses(Context context, File destination)
            throws Exception {
        try (InputStream asset = context.getAssets().open("hotspot-test-fixtures/program.jar");
                ZipInputStream jar = new ZipInputStream(asset)) {
            ZipEntry entry;
            while ((entry = jar.getNextEntry()) != null) {
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                File output = new File(destination, entry.getName());
                if (!output.getCanonicalPath().startsWith(destination.getCanonicalPath()
                        + File.separator)) {
                    throw new IllegalStateException("Fixture entry escaped the test project");
                }
                output.getParentFile().mkdirs();
                try (FileOutputStream file = new FileOutputStream(output)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = jar.read(buffer)) != -1) file.write(buffer, 0, read);
                }
            }
        }
    }

    private static Set<String> readDexClasses(File directory) throws Exception {
        File[] dexFiles = directory.listFiles(file -> file.isFile()
                && file.getName().matches("classes[0-9]*\\.dex"));
        assertNotNull("R8 DEX output directory is missing", dexFiles);
        Set<String> classes = new TreeSet<>();
        for (File dexFile : dexFiles) {
            DexFile dex = new DexFile(dexFile);
            try {
                Enumeration<String> entries = dex.entries();
                while (entries.hasMoreElements()) classes.add(entries.nextElement());
            } finally {
                dex.close();
            }
        }
        return classes;
    }

    private static void assertD8MergeFailurePreservesPublishedOutputs(File projectDirectory)
            throws Exception {
        File outputDirectory = new File(projectDirectory, "bin/merged-dex");
        assertTrue("Could not create D8 merge output directory", outputDirectory.mkdirs());
        File previousPrimary = new File(outputDirectory, "classes.dex");
        File previousSecondary = new File(outputDirectory, "classes2.dex");
        writeText(previousPrimary, "previous-primary-dex");
        writeText(previousSecondary, "previous-secondary-dex");
        String primarySha256 = sha256(previousPrimary);
        String secondarySha256 = sha256(previousSecondary);
        File malformedDex = new File(projectDirectory, "malformed-merge-input.dex");
        writeText(malformedDex, "not a DEX file");
        File mappingPlaceholder = new File(projectDirectory, "bin/.merged-dex-mapping");

        Exception mergeFailure = null;
        try {
            StagedDexCompilation.compile(outputDirectory, mappingPlaceholder, stagedOutput ->
                    D8.run(D8Command.builder()
                            .setMode(CompilationMode.RELEASE)
                            .setMinApiLevel(26)
                            .addProgramFiles(malformedDex.toPath())
                            .setOutput(stagedOutput.toPath(), OutputMode.DexIndexed)
                            .build()));
        } catch (Exception error) {
            mergeFailure = error;
        }

        assertTrue("D8 unexpectedly accepted malformed DEX input",
                mergeFailure instanceof CompilationFailedException);
        assertEquals("D8 merge failure replaced the previously published primary DEX",
                primarySha256, sha256(previousPrimary));
        assertEquals("D8 merge failure replaced the previously published secondary DEX",
                secondarySha256, sha256(previousSecondary));
        assertTrue("D8 merge mapping placeholder was not cleaned up", !mappingPlaceholder.exists());
        Log.i(TAG, "HOTSPOT_D8_MERGE_FAILURE_PRESERVATION=PASSED");
    }

    private static void assertD8MergeSuccess(File projectDirectory, File inputDexDirectory,
            Set<String> expectedDexClasses) throws Exception {
        File[] inputDexFiles = inputDexDirectory.listFiles((directory, name) ->
                name.matches("classes[0-9]*\\.dex"));
        assertNotNull("Could not enumerate ART DEX inputs for D8 merge", inputDexFiles);
        assertTrue("ART produced no DEX inputs for D8 merge", inputDexFiles.length > 0);
        Arrays.sort(inputDexFiles, Comparator.comparing(File::getName));
        List<Path> inputDexPaths = new ArrayList<>();
        for (File inputDex : inputDexFiles) inputDexPaths.add(inputDex.toPath());

        File outputDirectory = new File(projectDirectory, "bin/merged-dex");
        File mappingPlaceholder = new File(projectDirectory, "bin/.merged-dex-mapping");
        List<File> outputs = StagedDexCompilation.compile(outputDirectory, mappingPlaceholder,
                stagedOutput -> D8.run(D8Command.builder()
                        .setMode(CompilationMode.RELEASE)
                        .setMinApiLevel(26)
                        .addProgramFiles(inputDexPaths)
                        .setOutput(stagedOutput.toPath(), OutputMode.DexIndexed)
                        .build()));

        assertTrue("D8 produced no staged merged outputs", !outputs.isEmpty());
        assertEquals("D8 merge changed the ART DEX class set", expectedDexClasses,
                readDexClasses(outputDirectory));
        assertTrue("D8 merge mapping placeholder was not cleaned up", !mappingPlaceholder.exists());
        Log.i(TAG, "HOTSPOT_D8_MERGE_SUCCESS=PASSED outputDexes=" + outputs.size());
    }

    private static void assertHotSpotCacheMiss(ProjectBuilder builder, String changedInput) {
        BuildDiagnostics diagnostics = builder.getLastR8Diagnostics();
        assertNotNull("ProjectBuilder did not retain diagnostics after " + changedInput,
                diagnostics);
        assertEquals(diagnostics.getMessage(), BuildDiagnostics.SUCCESS,
                diagnostics.getCategory());
        assertEquals("Cache reused a result after " + changedInput,
                "hotspot-r8", diagnostics.getPhase());
        assertTrue("HotSpot R8 was not relaunched after " + changedInput,
                diagnostics.getProcessPid() > 0);
    }

    private static void writeCacheDependencyJar(File file, String revision) throws Exception {
        file.getParentFile().mkdirs();
        try (FileOutputStream stream = new FileOutputStream(file);
                ZipOutputStream jar = new ZipOutputStream(stream)) {
            ZipEntry entry = new ZipEntry("META-INF/cache-fixture.txt");
            entry.setTime(0);
            jar.putNextEntry(entry);
            jar.write(revision.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }

    private static String dexFingerprint(File directory) throws Exception {
        File[] dexFiles = directory.listFiles(file -> file.isFile()
                && file.getName().matches("classes[0-9]*\\.dex"));
        assertNotNull("R8 DEX output directory is missing", dexFiles);
        assertTrue("R8 produced no DEX files", dexFiles.length > 0);
        java.util.Arrays.sort(dexFiles,
                (left, right) -> left.getName().compareTo(right.getName()));
        StringBuilder fingerprint = new StringBuilder();
        for (File dexFile : dexFiles) {
            fingerprint.append(dexFile.getName()).append(':').append(sha256(dexFile)).append(';');
        }
        return fingerprint.toString();
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) {
            int unsigned = value & 0xff;
            hex.append(Character.forDigit(unsigned >>> 4, 16));
            hex.append(Character.forDigit(unsigned & 0xf, 16));
        }
        return hex.toString();
    }

    private static void writeText(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void copyCancellationFixture(Context context, File destination)
            throws Exception {
        if (!destination.getParentFile().isDirectory()
                && !destination.getParentFile().mkdirs()) {
            throw new IllegalStateException("Could not create cancellation fixture directory");
        }
        try (InputStream input = context.getAssets().open(
                "hotspot-test-fixtures/cancellation-program.jar");
                FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
    }

    private static long directoryBytes(File file) {
        if (file.isFile()) return file.length();
        File[] children = file.listFiles();
        if (children == null) return 0;
        long total = 0;
        for (File child : children) total += directoryBytes(child);
        return total;
    }

    private static void logCacheResults(int apiLevel, String model, String abi, int classCount,
            BuildDiagnostics artDiagnostics, BuildDiagnostics hotspotDiagnostics,
            long artColdMs, long hotspotColdMs, long cacheHitMs, long dependencyMissMs,
            long ruleMissMs, long configurationMissMs, long sourceMissMs, long cacheStorageBytes,
            String dexFingerprint, String mappingFingerprint, boolean d8FailurePreservedOutputs,
            boolean d8SuccessVerified) throws Exception {
        JSONObject results = new JSONObject();
        results.put("schemaVersion", 1);
        results.put("workload", new JSONObject()
                .put("kind", "generated_projectbuilder_fixture")
                .put("realUserProject", false)
                .put("classCount", classCount)
                .put("artAndHotspotInputsMatched", true));
        results.put("device", new JSONObject()
                .put("apiLevel", apiLevel)
                .put("model", model)
                .put("abi", abi));
        results.put("timingScope",
                "ProjectBuilder.runR8 only; Java/resources/APK assembly/signing excluded");
        results.put("workers", new JSONObject()
                .put("artRequested", artDiagnostics.getRequestedWorkerCount())
                .put("artConfigured", artDiagnostics.getConfiguredWorkerCount())
                .put("hotspotRequested", hotspotDiagnostics.getRequestedWorkerCount())
                .put("hotspotConfigured", hotspotDiagnostics.getConfiguredWorkerCount()));
        results.put("timingsMs", new JSONObject()
                .put("artColdR8", artColdMs)
                .put("hotspotColdR8", hotspotColdMs)
                .put("identicalHotspotR8CacheHit", cacheHitMs)
                .put("dependencyChangeR8", dependencyMissMs)
                .put("ruleChangeR8", ruleMissMs)
                .put("compilerConfigurationChangeR8", configurationMissMs)
                .put("sourceChangeR8", sourceMissMs));
        results.put("memory", new JSONObject()
                .put("artHeapUsedAtCompletionBytes", jsonValue(artDiagnostics.getHeapUsedBytes()))
                .put("artPssAtCompletionKb", jsonValue(artDiagnostics.getProcessPssKb()))
                .put("hotspotHeapLimitBytes", jsonValue(hotspotDiagnostics.getHeapMaxBytes()))
                .put("hotspotPssAtCompletionKb", jsonValue(
                        hotspotDiagnostics.getProcessPssKb()))
                .put("maxObservedBoundaryParentHeapUsedBytes", JSONObject.NULL)
                .put("maxObservedBoundaryParentPssKb", JSONObject.NULL)
                .put("childRssBytes", JSONObject.NULL)
                .put("childPssKb", JSONObject.NULL)
                .put("childHeapUsedBytes", JSONObject.NULL));
        results.put("gcOverheadMs", JSONObject.NULL);
        results.put("cache", new JSONObject()
                .put("storageBytesAfterWorkflow", cacheStorageBytes)
                .put("hitDexFingerprint", dexFingerprint)
                .put("hitMappingSha256", mappingFingerprint)
                .put("hitOutputCorrectness", true)
                .put("missesAfterDependencyRuleConfigurationAndSourceChanges", true));
        results.put("outputRecovery", new JSONObject()
                .put("d8FallbackFailurePreservedOutputs", d8FailurePreservedOutputs)
                .put("d8FallbackSuccessVerified", d8SuccessVerified));
        Log.i(TAG, "HOTSPOT_RESULT_CACHE_JSON=" + results);
    }

    private static Object jsonValue(long value) {
        return value < 0 ? JSONObject.NULL : value;
    }

    private static void assertConfiguredWorkers(BuildDiagnostics diagnostics) {
        assertTrue("Compiler did not report its requested worker count",
                diagnostics.getRequestedWorkerCount() > 0);
        assertTrue("Compiler did not report its configured worker count",
                diagnostics.getConfiguredWorkerCount() > 0);
        assertTrue("Memory policy raised the requested worker count",
                diagnostics.getConfiguredWorkerCount() <= diagnostics.getRequestedWorkerCount());
        BuildDiagnostics restored = BuildDiagnostics.fromBundle(diagnostics.toBundle());
        assertEquals("Worker count was lost from compiler diagnostics IPC",
                diagnostics.getRequestedWorkerCount(), restored.getRequestedWorkerCount());
        assertEquals("Configured worker count was lost from compiler diagnostics IPC",
                diagnostics.getConfiguredWorkerCount(), restored.getConfiguredWorkerCount());
    }

    private static void stageGeneratedApk(File generatedApk, File stagedApk) throws Exception {
        assertTrue("ProjectBuilder produced an empty or missing APK: " + generatedApk,
                generatedApk.isFile() && generatedApk.length() > 0);
        try (FileInputStream input = new FileInputStream(generatedApk);
                FileOutputStream output = new FileOutputStream(stagedApk)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
        assertTrue("Could not stage generated APK for package installation",
                stagedApk.isFile() && stagedApk.length() > 0);
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not delete test-owned file " + file);
        }
    }
}