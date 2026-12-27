package mod.pranav.build;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Debug;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import a.a.a.jC;
import a.a.a.lC;
import a.a.a.yq;
import com.besome.sketch.beans.ProjectFileBean;
import com.besome.sketch.design.DesignActivity;
import mod.hey.studios.project.backup.BackupRestoreManager;
import mod.hey.studios.project.ProjectTracker;
import mod.hey.studios.project.proguard.ProguardHandler;
import mod.hilal.saif.activities.tools.ConfigActivity;
import mod.jbk.diagnostic.CompileErrorSaver;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import pro.sketchware.activities.main.activities.MainActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

@RunWith(AndroidJUnit4.class)
public final class BillingProjectBuilderInstrumentationTest {
    private static final String TAG = "BillingProjectBuilderTest";
    private static final String ARCHIVE_NAME = "GooglePlayBilling-v1.0.swb";
    private static final String ARCHIVE_SHA256 =
            "8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e";
    private static final String BILLING_JAR_SHA256 =
            "3be24f22afdafe9abb2b0eb864b02b64c16e51619d756d3727a14c557c75c10d";
    private static final String BILLING_DEX_SHA256 =
            "641390819eb78f77e4ccbb0d1b771b9657519f3126c15dd21910e7a6c7e779e8";
    private static final String MAIN_SOURCE_SHA256 =
            "002a90d5bdb5aae9c8e9d2619b73f1dbb5a318103895338eb4c28af2f1fc6ca6";
    private static final String VIEW_PAYLOAD_SHA256 =
            "072b708443f989f005f33872ce3f582d211de9ddf50b54e0d372bed4c7202f64";
    private static final String LOGIC_PAYLOAD_SHA256 =
            "e34417adc19bdc6038f648b89fef41dfd83bef08a7d7696436dc3ea13a344104";
    private static final long RESTORE_TIMEOUT_MS = 60_000;
    private static final long BUILD_TIMEOUT_MS = 15 * 60_000;
    private static volatile byte[][] constrainedMemoryPressure;

    @Test
    public void restoresBillingSnapshotAndBuildsThroughDesignActivity() throws Exception {
        boolean r8InternalTimings = Boolean.parseBoolean(
                InstrumentationRegistry.getArguments().getString("r8_internal_timings", "false"));
        if (r8InternalTimings) {
            System.setProperty("com.android.tools.r8.printtimes", "true");
            Log.i(TAG, "BILLING_R8_INTERNAL_TIMINGS=ENABLED version=" +
                    com.android.tools.r8.Version.LABEL);
        }
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File externalFiles = context.getExternalFilesDir(null);
        assertNotNull("App-specific external files directory is unavailable", externalFiles);
        String requestedBackend = InstrumentationRegistry.getArguments().getString("r8_backend",
                R8BackendFactory.ORIGINAL_ART);
        boolean expectD8Fallback = Boolean.parseBoolean(InstrumentationRegistry.getArguments()
                .getString("expect_d8_fallback", "false"));
        boolean expectHotSpotR8 = Boolean.parseBoolean(InstrumentationRegistry.getArguments()
                .getString("expect_hotspot_r8", "false"));
        boolean applyMemoryPressure = expectD8Fallback || expectHotSpotR8;
        assertTrue("Unsupported Billing backend: " + requestedBackend,
                R8BackendFactory.ORIGINAL_ART.equals(requestedBackend)
                        || R8BackendFactory.EMBEDDED_HOTSPOT.equals(requestedBackend));
        assertFalse("Memory-constrained fallback validation requires the ART backend",
                expectD8Fallback && !R8BackendFactory.ORIGINAL_ART.equals(requestedBackend));
        assertFalse("Memory-constrained HotSpot validation requires automatic ART selection",
                expectHotSpotR8 && !R8BackendFactory.ORIGINAL_ART.equals(requestedBackend));
        assertFalse("A single run cannot expect both D8 fallback and HotSpot R8",
                expectD8Fallback && expectHotSpotR8);
        Assume.assumeTrue("HotSpot integration requires the runtime-enabled CI variant",
                !expectHotSpotR8 && !R8BackendFactory.EMBEDDED_HOTSPOT.equals(requestedBackend)
                        || pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED);
        File archiveFile = new File(externalFiles, ARCHIVE_NAME);

        // Other instrumentation workflows do not stage the external-only snapshot.
        Assume.assumeTrue("Pinned Billing snapshot was not staged for this run",
                archiveFile.isFile());

        String archiveDigest = sha256(archiveFile);
        assertEquals("Pinned Billing archive SHA-256 mismatch", ARCHIVE_SHA256,
                archiveDigest);

        Intent mainIntent = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        MainActivity mainActivity = (MainActivity) InstrumentationRegistry.getInstrumentation()
                .startActivitySync(mainIntent);
        assertNotNull("Sketchware main activity did not start", mainActivity);
        String projectId = lC.b();

        // Exercise the same restore option selected by the local_libs confirmation dialog.
        long restoreStartedMillis = SystemClock.elapsedRealtime();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                new BackupRestoreManager(mainActivity, null)
                        .doRestore(archiveFile.getAbsolutePath(), true));

        File storage = Environment.getExternalStorageDirectory();
        File projectFile = new File(storage,
                ".sketchware/mysc/list/" + projectId + "/project");
        File dataDirectory = new File(storage, ".sketchware/data/" + projectId);
        File localLibrary = new File(storage,
                ".sketchware/libs/local_libs/billing-v9.1.0");
        await("Sketchware restore did not publish project metadata and Billing library",
                RESTORE_TIMEOUT_MS, () -> projectFile.isFile()
                        && lC.b(projectId) != null
                        && new File(localLibrary, "classes.jar").isFile()
                        && new File(localLibrary, "classes.dex").isFile());
        long restoreDurationMillis = SystemClock.elapsedRealtime() - restoreStartedMillis;
        long preparationStartedMillis = SystemClock.elapsedRealtime();

        assertEquals("Restored project metadata did not use the allocated project id",
                projectId, String.valueOf(lC.b(projectId).get("sc_id")));
        assertEquals("Restored Billing JAR differs from the snapshot", BILLING_JAR_SHA256,
                sha256(new File(localLibrary, "classes.jar")));
        assertEquals("Restored Billing DEX differs from the snapshot", BILLING_DEX_SHA256,
                sha256(new File(localLibrary, "classes.dex")));

        File sourceJava = new File(dataDirectory, "files/java/MainActivity.java");
        File viewPayload = new File(dataDirectory, "view");
        File logicPayload = new File(dataDirectory, "logic");
        File libraryPayload = new File(dataDirectory, "library");
        File localLibraryMetadata = new File(dataDirectory, "local_library");
        assertTrue("Restored Java source is missing", sourceJava.isFile());
        assertTrue("Encrypted view payload is missing", viewPayload.isFile());
        assertTrue("Encrypted logic payload is missing", logicPayload.isFile());
        assertTrue("Opaque built-in dependency payload is missing", libraryPayload.isFile());
        assertTrue("Local-library dependency metadata is missing", localLibraryMetadata.isFile());
        assertEquals("Unexpected restored Java source count", 1, countFiles(dataDirectory,
                "files/java", ".java"));
        assertEquals("Unexpected restored drawable XML count", 5, countFiles(dataDirectory,
                "files/resource/drawable", ".xml"));
        assertEquals("Encrypted view payload bytes changed during restore",
                47_072L, viewPayload.length());
        assertEquals("Encrypted logic payload bytes changed during restore",
                480L, logicPayload.length());
        assertEquals("Restored Java source differs from the snapshot", MAIN_SOURCE_SHA256,
                sha256(sourceJava));
        assertEquals("Encrypted view payload changed during restore", VIEW_PAYLOAD_SHA256,
                sha256(viewPayload));
        assertEquals("Encrypted logic payload changed during restore", LOGIC_PAYLOAD_SHA256,
                sha256(logicPayload));
        verifyRestoredArchiveEntries(archiveFile, dataDirectory, storage, projectId);

        JSONArray localLibraries = new JSONArray(new String(
                Files.readAllBytes(localLibraryMetadata.toPath()), StandardCharsets.UTF_8));
        assertEquals("Expected exactly one local library record", 1, localLibraries.length());
        assertEquals("Unexpected restored local library name",
                "billing-v9.1.0", localLibraries.getJSONObject(0).getString("name"));
        assertEquals("Unexpected restored local library package",
                "com.android.billingclient",
                localLibraries.getJSONObject(0).getString("packageName"));
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();

        File snapshot = new File(new File(context.getFilesDir(), "compiler-validation"),
                "billing-" + projectId);
        copyFile(projectFile, new File(snapshot, "project/project"));
        copyTree(dataDirectory, new File(snapshot, "data"));
        for (String folder : new String[]{"fonts", "icons", "images", "sounds"}) {
            copyTree(new File(storage, ".sketchware/resources/" + folder + "/" + projectId),
                    new File(snapshot, "resources/" + folder));
        }
        copyTree(localLibrary, new File(snapshot, "local_libs/billing-v9.1.0"));
        JSONObject sourceInventory = inventory(snapshot);
        String immutableInventoryDigest = sourceInventory.getString("sha256");
        ProguardHandler projectProguard = new ProguardHandler(projectId);
        projectProguard.setProguardEnabled(true);
        projectProguard.setR8Enabled(true);
        projectProguard.setShrinkEnabled(true);
        projectProguard.setObfuscateEnabled(true);
        projectProguard.setOptimizeEnabled(true);
        assertTrue("Billing fixture did not enable R8 shrinking, obfuscation, and optimization",
                projectProguard.isShrinkingEnabled() && projectProguard.isR8Enabled()
                        && projectProguard.isShrinkEnabled()
                        && projectProguard.isObfuscateEnabled()
                        && projectProguard.isOptimizeEnabled());
        projectProguard.setR8Backend(requestedBackend);
        assertEquals("Billing project did not retain the selected R8 backend",
                requestedBackend, projectProguard.getR8Backend());
        Log.i(TAG, "BILLING_IMPORT_RESTORED=SUCCESS projectId=" + projectId
                + " sourceFiles=" + sourceInventory.getInt("fileCount"));
        Log.i(TAG, "BILLING_R8_BACKEND=" + requestedBackend);

        jC.a();
        ProjectTracker.setScId(projectId);
        Intent designIntent = new Intent(context, DesignActivity.class)
                .putExtra("sc_id", projectId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        DesignActivity designActivity = (DesignActivity) InstrumentationRegistry
                .getInstrumentation().startActivitySync(designIntent);
        assertNotNull("DesignActivity did not open the restored project", designActivity);
        Log.i(TAG, "BILLING_DESIGN_PROJECT_ID_STATE=" + designProjectState(designActivity));
        await("DesignActivity did not load restored project " + projectId + ": "
                        + designProjectState(designActivity), RESTORE_TIMEOUT_MS,
                () -> !designActivity.isFinishing()
                        && designProjectMatches(projectId, designActivity));
        Log.i(TAG, "BILLING_DESIGN_PROJECT_LOADED=" + designProjectState(designActivity));
        JSONArray projectActivities = new JSONArray();
        for (ProjectFileBean activity : jC.b.b()) {
            projectActivities.put(activity.getJavaName());
        }
        Log.i(TAG, "BILLING_PROJECT_ACTIVITIES=" + projectActivities);

        File observabilityDirectory = new File(context.getFilesDir(), "compiler-observability");
        Set<String> previousObservabilityFiles = listNames(observabilityDirectory);
        int runButtonId = context.getResources().getIdentifier("btn_run", "id",
                context.getPackageName());
        assertTrue("Normal Sketchware build button was not found", runButtonId != 0);
        View runButton = designActivity.findViewById(runButtonId);
        assertNotNull("Normal Sketchware build button was not initialized", runButton);
        assertFalse("Billing validation must not auto-install the generated APK",
                ConfigActivity.isSettingEnabled(ConfigActivity.SETTING_ROOT_AUTO_INSTALL_PROJECTS));
        CompileErrorSaver compileErrorSaver = new CompileErrorSaver(projectId);
        compileErrorSaver.deleteSavedLogs();
        assertFalse("Stale compile log was not cleared before the real build",
                compileErrorSaver.logFileExists());
        JSONObject memoryPressureEvidence = applyMemoryPressure
                ? applyMeasuredMemoryPressure(context, 320) : null;
        if (memoryPressureEvidence != null) {
            Log.i(TAG, "BILLING_MEMORY_PRESSURE=" + memoryPressureEvidence);
        }
        long preparationDurationMillis;
        File observabilityFile;
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(runButton::performClick);
            preparationDurationMillis = SystemClock.elapsedRealtime() - preparationStartedMillis;
            observabilityFile = awaitTerminalObservability(observabilityDirectory,
                    previousObservabilityFiles, BUILD_TIMEOUT_MS);
        } finally {
            releaseMeasuredMemoryPressure();
        }
        JSONObject observability = new JSONObject(new String(
                Files.readAllBytes(observabilityFile.toPath()), StandardCharsets.UTF_8));
        String buildStatus = observability.getJSONObject("buildResult").getString("status");
        String expectedBackend = expectD8Fallback ? "d8_fallback"
                : expectHotSpotR8 ? R8BackendFactory.EMBEDDED_HOTSPOT : requestedBackend;
        JSONObject result = new JSONObject();
        result.put("schemaVersion", 1);
        result.put("projectClassification", "small");
        result.put("r8InternalTimingsEnabled", r8InternalTimings);
        result.put("expectedD8Fallback", expectD8Fallback);
        result.put("expectedHotSpotR8", expectHotSpotR8);
        result.put("expectedBackend", expectedBackend);
        result.put("projectId", projectId);
        result.put("shrinkerConfiguration", new JSONObject()
                .put("enabled", projectProguard.isShrinkingEnabled())
                .put("r8Enabled", projectProguard.isR8Enabled())
                .put("shrink", projectProguard.isShrinkEnabled())
                .put("obfuscate", projectProguard.isObfuscateEnabled())
                .put("optimize", projectProguard.isOptimizeEnabled()));
        if (memoryPressureEvidence != null) result.put("memoryPressure", memoryPressureEvidence);
        result.put("inputArchive", new JSONObject()
                .put("name", ARCHIVE_NAME)
                .put("sha256", archiveDigest)
                .put("sizeBytes", archiveFile.length()));
        result.put("restore", new JSONObject()
                .put("status", "success")
                .put("durationMillis", restoreDurationMillis)
                .put("copyLocalLibraries", true)
                .put("projectMetadataDecodedByApplication", true)
                .put("viewAndLogicPayloadsRemainEncrypted", true)
                .put("builtInLibraryPayloadInventory", JSONObject.NULL));
        result.put("preparation", new JSONObject()
                .put("fromRestoreCompletionToRunClickMillis", preparationDurationMillis)
                .put("includes", "archive verification, project snapshot preparation, and DesignActivity setup"));
        result.put("sourceInventory", sourceInventory);
        result.put("observabilityRecord", observability);
        result.put("observabilityRecordSha256", sha256(observabilityFile));
        result.put("buildStatus", buildStatus);
        String compileLog = new CompileErrorSaver(projectId).getLogsFromFile();
        result.put("compileLog", compileLog == null ? JSONObject.NULL : compileLog);

        File resultFile = new File(context.getFilesDir(), "billing-project-build-result.json");
        yq project = new yq(context, projectId);
        File apk = new File(project.finalToInstallApkPath);
        JSONArray generatedJavaSources = new JSONArray();
        File generatedJavaDirectory = new File(project.javaFilesPath);
        collectJavaSourceNames(generatedJavaDirectory, generatedJavaDirectory,
                generatedJavaSources);
        String customJavaSha256AfterBuild = sha256(sourceJava);
        Log.i(TAG, "BILLING_GENERATED_JAVA_SOURCES=" + generatedJavaSources);
        Log.i(TAG, "BILLING_CUSTOM_JAVA_SHA256_AFTER_BUILD=" + customJavaSha256AfterBuild);
        result.put("projectActivityJavaNames", projectActivities);
        result.put("generatedJavaSources", generatedJavaSources);
        result.put("customJavaSha256AfterBuild", customJavaSha256AfterBuild);
        result.put("projectWorkspace", new JSONObject()
                .put("path", ".sketchware/mysc/" + projectId)
                .put("created", new File(project.projectMyscPath).isDirectory())
                .put("generatedManifest", new File(project.androidManifestPath).isFile()));
        String generatedRPackagePath = project.packageName.replace(".", File.separator);
        File generatedPackageRJava = new File(project.rJavaDirectoryPath,
                generatedRPackagePath + File.separator + "R.java");
        File generatedRootRJava = new File(project.rJavaDirectoryPath, "R.java");
        String generatedManifestText = new String(Files.readAllBytes(
                new File(project.androidManifestPath).toPath()), StandardCharsets.UTF_8);
        Matcher manifestPackageMatcher = Pattern.compile("\\bpackage\\s*=\\s*\"([^\"]*)\"")
                .matcher(generatedManifestText);
        String generatedManifestPackage = manifestPackageMatcher.find()
                ? manifestPackageMatcher.group(1) : null;
        JSONArray generatedRJavaSources = new JSONArray();
        collectJavaSourceNames(new File(project.rJavaDirectoryPath),
                new File(project.rJavaDirectoryPath), generatedRJavaSources);
        result.put("generatedResourceJava", new JSONObject()
                .put("directoryExists", new File(project.rJavaDirectoryPath).isDirectory())
                .put("manifestPackage", generatedManifestPackage)
                .put("packageRJavaExists", generatedPackageRJava.isFile())
                .put("rootRJavaExists", generatedRootRJava.isFile())
                .put("rJavaSourceFiles", generatedRJavaSources));

        assertEquals("Sketchware modified the immutable restored-project snapshot",
                immutableInventoryDigest, inventory(snapshot).getString("sha256"));
        assertEquals("Sketchware modified the original .swb input", ARCHIVE_SHA256,
                sha256(archiveFile));

        try {
            String compileLogDetails = compileLog == null
                    ? "No compile log was saved." : compileLog;
            if (compileLogDetails.length() > 8_000) {
                compileLogDetails = compileLogDetails.substring(compileLogDetails.length() - 8_000);
            }
            assertEquals("The normal Sketchware ProjectBuilder build did not succeed: "
                            + compileLogDetails,
                    "success", buildStatus);
            assertEquals("ProjectBuilder used an unexpected compiler path",
                    expectedBackend, observability.getString("backend"));
            assertNotNull("ProjectBuilder succeeded without an APK path", apk);
            assertTrue("ProjectBuilder APK was not published", apk.isFile());
            assertTrue("ProjectBuilder workspace was not generated",
                    new File(project.projectMyscPath).isDirectory());
            assertTrue("ProjectBuilder did not generate the project manifest",
                    new File(project.androidManifestPath).isFile());
            JSONObject compilerInvocationCounts =
                    observability.getJSONObject("compilerInvocationCounts");
            if (applyMemoryPressure) {
                assertTrue("Instrumentation memory allocation did not measurably raise process PSS",
                        memoryPressureEvidence.getLong("processPssIncreaseBytes")
                                >= 288L * 1024 * 1024);
                assertTrue("Instrumentation memory allocation did not reduce available RAM",
                        memoryPressureEvidence.getLong("availableMemoryDropBytes")
                                >= 96L * 1024 * 1024);
                Log.i(TAG, "BILLING_MEMORY_PRESSURE=VERIFIED pssIncreaseBytes="
                        + memoryPressureEvidence.getLong("processPssIncreaseBytes")
                        + " availableMemoryDropBytes="
                        + memoryPressureEvidence.getLong("availableMemoryDropBytes"));
                JSONArray budgetDecisions = observability.getJSONObject("memory")
                        .getJSONArray("budgetDecisions");
                JSONObject artDecision = null;
                JSONObject hotspotDecision = null;
                for (int i = 0; i < budgetDecisions.length(); i++) {
                    JSONObject decision = budgetDecisions.getJSONObject(i);
                    if ("project_builder_r8_pre_jar".equals(decision.getString("stage"))) {
                        artDecision = decision;
                    } else if ("project_builder_hotspot_r8_pre_jar".equals(
                            decision.getString("stage"))) {
                        hotspotDecision = decision;
                    }
                }
                JSONObject sampling = observability.getJSONObject("memory")
                        .getJSONObject("periodicSampling");
                assertTrue("ProjectBuilder did not periodically sample process memory",
                        sampling.getInt("sampleCount") > 0);
                assertTrue("ProjectBuilder memory sampler did not stop at finalization",
                        sampling.getBoolean("samplingComplete"));
                assertNotNull("ProjectBuilder's ART pre-JAR admission decision was not recorded",
                        artDecision);
                assertEquals("ART", artDecision.getString("compilerRuntime"));
                assertFalse("ART was admitted despite the measured pressure scenario",
                        artDecision.getBoolean("mayStartCompilation"));
                if (expectD8Fallback) {
                    assertTrue("Memory rejection did not run D8",
                            compilerInvocationCounts.optInt("d8") > 0);
                    assertEquals("R8 ran despite memory admission rejection", 0,
                            compilerInvocationCounts.optInt("r8"));
                    assertEquals("HotSpot R8 must not run in the D8 baseline", 0,
                            compilerInvocationCounts.optInt("hotspotR8"));
                    File shrinkerFailureLog = new File(storage,
                            ".sketchware/data/" + projectId + "/shrinker_error.log");
                    assertTrue("Memory admission failure diagnostics were not saved",
                            shrinkerFailureLog.isFile());
                    String failureDetails = new String(Files.readAllBytes(
                            shrinkerFailureLog.toPath()), StandardCharsets.UTF_8);
                    assertTrue("Failure diagnostics do not identify R8 admission rejection",
                            failureDetails.contains("ART R8 was not started"));
                    File r8InputJar = new File(project.compiledClassesPath + ".jar");
                    assertFalse("R8 input JAR was generated after admission rejection",
                            r8InputJar.exists());
                    result.put("memoryFallbackDiagnostics", new JSONObject()
                            .put("admissionRejectionRecorded", true)
                            .put("inputJarGenerated", false));
                } else {
                    assertNotNull("HotSpot's independent pre-JAR budget was not recorded",
                            hotspotDecision);
                    assertTrue("HotSpot was not admitted under the validated pressure scenario",
                            hotspotDecision.getBoolean("mayStartCompilation"));
                    assertTrue("The isolated R8 compiler did not run",
                            compilerInvocationCounts.optInt("hotspotR8") > 0);
                    assertEquals("The main ART R8 compiler ran instead of isolated R8", 0,
                            compilerInvocationCounts.optInt("r8"));
                    assertEquals("D8 ran instead of successful isolated R8", 0,
                            compilerInvocationCounts.optInt("d8"));
                    JSONObject childMemory = observability.getJSONObject("memory")
                            .getJSONObject("childCompilerProcess");
                    assertTrue("Child JVM memory was not sampled repeatedly during R8",
                            childMemory.getInt("sampleCount") > 1);
                    assertTrue("Child JVM process identity was not verified",
                            childMemory.getJSONArray("processIdentities").length() > 0);
                    JSONArray childLifecycle = childMemory.getJSONArray("processLifecycleEvents");
                    assertTrue("Child JVM termination was not observed",
                            childLifecycle.length() > 0);
                    assertEquals("HotSpot child did not exit successfully",
                            0, childLifecycle.getJSONObject(childLifecycle.length() - 1)
                                    .getInt("exitCode"));
                    assertTrue("Child process PSS was unavailable throughout R8",
                            childMemory.getLong("maxSampledPssKb") > 0);
                    boolean pssSourceObserved = false;
                    JSONArray childSamples = childMemory.getJSONArray("samples");
                    for (int i = 0; i < childSamples.length(); i++) {
                        JSONObject sample = childSamples.getJSONObject(i);
                        if (sample.optLong("pssKb") > 0
                                && !"unavailable".equals(
                                sample.optString("pssMeasurementSource"))) {
                            pssSourceObserved = true;
                            break;
                        }
                    }
                    assertTrue("No verifiable child PSS measurement source was recorded",
                            pssSourceObserved);
                    assertTrue("Aggregate process PSS was not measured",
                            childMemory.getLong("maxSampledProcessTreePssKb")
                                    > childMemory.getLong("maxSampledPssKb"));
                    assertTrue("System available-memory samples were not recorded",
                            childMemory.getLong("minSampledAvailableMemoryBytes") > 0);
                    JSONObject samplerOverhead = childMemory.getJSONObject("samplingOverhead");
                    assertEquals("Every child memory sample must account for its observer callback",
                            childMemory.getInt("sampleCount"),
                            samplerOverhead.getInt("callbackCount"));
                    assertTrue("Child memory collection overhead was not measured",
                            samplerOverhead.getLong("sampleCollectionNanosTotal") > 0);
                    assertTrue("Observer callback and flush overhead was not measured",
                            samplerOverhead.getLong("callbackNanosTotal") > 0);
                    JSONArray compilerInvocations = observability.getJSONObject("phaseTimings")
                            .getJSONArray("compilerInvocations");
                    JSONObject hotspotInvocation = null;
                    for (int i = 0; i < compilerInvocations.length(); i++) {
                        JSONObject invocation = compilerInvocations.getJSONObject(i);
                        if ("hotspot-r8".equals(invocation.getString("compiler"))) {
                            hotspotInvocation = invocation;
                        }
                    }
                    assertNotNull("Isolated R8 compiler invocation metrics were not captured",
                            hotspotInvocation);
                    assertTrue("Child JVM heap limit was not recorded",
                            hotspotInvocation.getLong("childHeapConfiguredBytes") > 0);
                    assertTrue("Program class count was not captured during R8 execution",
                            hotspotInvocation.optInt("programClassCount") > 0);
                    long childHeapLimit = hotspotInvocation.getLong("childHeapConfiguredBytes");
                    assertTrue("The isolated heap exceeded its measured 384 MiB default",
                            childHeapLimit <= 384L * 1024 * 1024);
                    assertTrue("The isolated heap was below the minimum runnable bound",
                            childHeapLimit >= 256L * 1024 * 1024);
                    String configuredCollector = childHeapLimit == 384L * 1024 * 1024
                            ? "Serial" : "G1";
                    assertEquals("The selected GC did not match the measured heap policy",
                            configuredCollector,
                            hotspotInvocation.getString("jvmGarbageCollectorConfigured"));
                    JSONObject hotspotGc = childMemory.getJSONObject("hotspotGc");
                    assertTrue("GC event-sampling mode was not distinguished from continuous sampling",
                            hotspotGc.getString("samplingMode")
                                    .equals("garbage_collection_events_not_continuous"));
                    assertTrue("HotSpot GC log did not provide heap occupancy samples",
                            hotspotGc.optInt("heapEventSampleCount") > 0
                                    && hotspotGc.optLong("maxPreCollectionHeapBytes") > 0);
                    assertTrue("HotSpot R8 mapping output was not published",
                            new File(project.proguardMappingPath).isFile()
                                    && new File(project.proguardMappingPath).length() > 0);
                    result.put("isolatedR8Memory", childMemory);
                }
            } else {
                assertTrue("ProjectBuilder R8 invocation was not observed",
                        compilerInvocationCounts.optInt("r8") > 0
                                || compilerInvocationCounts.optInt("hotspotR8") > 0);
                JSONArray compilerInvocations = observability.getJSONObject("phaseTimings")
                        .getJSONArray("compilerInvocations");
                JSONObject r8Invocation = null;
                for (int i = 0; i < compilerInvocations.length(); i++) {
                    JSONObject invocation = compilerInvocations.getJSONObject(i);
                    if (invocation.getString("compiler").equals("r8")
                            || invocation.getString("compiler").equals("hotspot-r8")) {
                        r8Invocation = invocation;
                    }
                }
                assertNotNull("R8 invocation metrics were not captured", r8Invocation);
                assertTrue("ART R8 program class count was not recorded",
                        r8Invocation.optInt("programClassCount") > 0);
            }
            String committedApkSha256 = publishedArtifactSha256(observability, "apk");
            assertEquals("APK inventory does not match its committed digest",
                    committedApkSha256,
                    observability.getJSONObject("apkAabInventory").getString("sha256"));
            String committedDexSetSha256 = publishedArtifactSha256(observability, "dex_set");
            JSONObject apkInventory = inspectApk(apk, committedApkSha256, observability);
            JSONArray packagedDexFiles = apkInventory.getJSONArray("dexFiles");
            int committedDexCount = observability.getJSONObject("dexInventory")
                    .getInt("count");
            assertTrue("Project transaction DEX count exceeds the APK DEX count",
                    committedDexCount <= packagedDexFiles.length());
            int transactionDexCount = 0;
            int libraryDexCount = 0;
            for (int index = 0; index < packagedDexFiles.length(); index++) {
                JSONObject dex = packagedDexFiles.getJSONObject(index);
                boolean transactionDex = "current_project_build_transaction"
                        .equals(dex.getString("origin"));
                boolean expectedTransactionDex = index
                        >= packagedDexFiles.length() - committedDexCount;
                assertEquals("Project transaction DEXes are not the trailing APK DEX entries",
                        expectedTransactionDex, transactionDex);
                if (transactionDex) {
                    transactionDexCount++;
                } else {
                    libraryDexCount++;
                }
            }
            assertEquals("Not every committed project DEX was packaged byte-for-byte",
                    committedDexCount, transactionDexCount);
            result.put("apk", apkInventory);
            result.put("dexProvenance", new JSONObject()
                    .put("matching", "SHA-256 of uncompressed DEX contents")
                    .put("currentProjectBuildTransactionDexCount", transactionDexCount)
                    .put("dependencyLibraryPackagingDexCount", libraryDexCount));
            result.put("transactionDexSetSha256", committedDexSetSha256);
            result.put("apkPathRelativeToProject", "bin/" + apk.getName());
            Log.i(TAG, "BILLING_PROJECT_BUILDER_BUILD=SUCCESS projectId=" + projectId
                    + " apkSha256=" + committedApkSha256);
            if (expectD8Fallback) Log.i(TAG, "BILLING_D8_FALLBACK=VERIFIED");
            if (expectHotSpotR8) Log.i(TAG, "BILLING_HOTSPOT_R8=VERIFIED");
        } catch (Exception | AssertionError failure) {
            result.put("verificationFailure", failure.getMessage());
            Files.write(resultFile.toPath(), result.toString(2).getBytes(StandardCharsets.UTF_8));
            logBillingResult(result);
            Log.e(TAG, "BILLING_PROJECT_BUILDER_BUILD=" + buildStatus, failure);
            throw failure;
        }

        Files.write(resultFile.toPath(), result.toString(2).getBytes(StandardCharsets.UTF_8));
        logBillingResult(result);
        Log.i(TAG, "BILLING_PROJECT_RESULT_FILE=" + resultFile.getAbsolutePath());
    }

    private static void logBillingResult(JSONObject result) {
        String json = result.toString();
        int chunkSize = 1_500;
        int chunkCount = (json.length() + chunkSize - 1) / chunkSize;
        for (int index = 0; index < chunkCount; index++) {
            int start = index * chunkSize;
            int end = Math.min(start + chunkSize, json.length());
            Log.i(TAG, "BILLING_PROJECT_RESULT_JSON=" + (index + 1) + "/" + chunkCount
                    + ":" + json.substring(start, end));
        }
    }

    private static JSONObject inspectApk(File apk, String committedSha256,
            JSONObject observability) throws Exception {
        JSONObject result = new JSONObject();
        result.put("sizeBytes", apk.length());
        result.put("sha256", committedSha256);
        JSONArray contents = new JSONArray();
        JSONArray dexFiles = new JSONArray();
        Map<String, List<String>> transactionDexes = new HashMap<>();
        JSONArray transactionFiles = observability.getJSONObject("dexInventory")
                .getJSONArray("files");
        for (int index = 0; index < transactionFiles.length(); index++) {
            JSONObject transactionDex = transactionFiles.getJSONObject(index);
            String digest = transactionDex.getString("sha256");
            List<String> names = transactionDexes.computeIfAbsent(digest,
                    ignored -> new ArrayList<>());
            names.add(transactionDex.getString("name"));
        }
        List<ZipEntry> dexEntries = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            List<String> names = new ArrayList<>();
            zip.stream().forEach(entry -> {
                names.add(entry.getName());
                if (entry.getName().matches("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")) {
                    dexEntries.add(entry);
                }
            });
            names.sort(String::compareTo);
            for (String name : names) contents.put(name);
            dexEntries.sort(Comparator.comparingInt(entry -> dexIndex(entry.getName())));
            assertTrue("APK is missing AndroidManifest.xml", names.contains("AndroidManifest.xml"));
            assertFalse("APK contains no DEX files", dexEntries.isEmpty());
            for (int index = 0; index < dexEntries.size(); index++) {
                ZipEntry entry = dexEntries.get(index);
                String expectedName = index == 0 ? "classes.dex"
                        : "classes" + (index + 1) + ".dex";
                assertEquals("APK DEX ordering has a gap or unexpected name", expectedName,
                        entry.getName());
                try (InputStream input = zip.getInputStream(entry)) {
                    byte[] header = new byte[8];
                    int read = input.read(header);
                    assertEquals("DEX header is truncated", header.length, read);
                    assertEquals("Invalid DEX magic", 'd', header[0]);
                    assertEquals("Invalid DEX magic", 'e', header[1]);
                    assertEquals("Invalid DEX magic", 'x', header[2]);
                    assertEquals("Invalid DEX magic", '\n', header[3]);
                    assertEquals("Invalid DEX terminator", 0, header[7]);
                }
                String digest = sha256(zip, entry);
                List<String> matches = transactionDexes.get(digest);
                String transactionDexName = matches == null || matches.isEmpty()
                        ? null : matches.remove(0);
                if (matches != null && matches.isEmpty()) transactionDexes.remove(digest);
                JSONObject dex = new JSONObject()
                        .put("name", entry.getName())
                        .put("sizeBytes", entry.getSize())
                        .put("sha256", digest);
                if (transactionDexName == null) {
                    dex.put("origin", "dependency_library_packaging");
                } else {
                    dex.put("origin", "current_project_build_transaction")
                            .put("transactionDexName", transactionDexName);
                }
                dexFiles.put(dex);
            }
        }
        assertTrue("APK omitted one or more R8 transaction DEX files",
                transactionDexes.isEmpty());
        result.put("contents", contents);
        result.put("dexFiles", dexFiles);
        return result;
    }

    private static String publishedArtifactSha256(JSONObject record, String role)
            throws JSONException {
        JSONArray artifacts = record.getJSONArray("publishedArtifactHashes");
        for (int index = 0; index < artifacts.length(); index++) {
            JSONObject artifact = artifacts.getJSONObject(index);
            if (role.equals(artifact.optString("role"))) {
                String digest = artifact.optString("sha256");
                assertTrue("Published artifact digest is empty: " + role, !digest.isEmpty());
                return digest;
            }
        }
        throw new AssertionError("Build transaction did not record published artifact: " + role);
    }

    private static void verifyRestoredArchiveEntries(File archiveFile, File dataDirectory,
            File storage, String projectId) throws Exception {
        try (ZipFile archive = new ZipFile(archiveFile)) {
            for (ZipEntry entry : java.util.Collections.list(archive.entries())) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                File restored = null;
                if (name.startsWith("data/")) {
                    restored = new File(dataDirectory, name.substring("data/".length()));
                } else if (name.startsWith("resources/")) {
                    String[] parts = name.split("/", 3);
                    if (parts.length == 3 && Arrays.asList("fonts", "icons", "images", "sounds")
                            .contains(parts[1])) {
                        restored = new File(storage, ".sketchware/resources/" + parts[1] + "/"
                                + projectId + "/" + parts[2]);
                    }
                } else if (name.startsWith("local_libs/")) {
                    restored = new File(storage, ".sketchware/libs/local_libs/"
                            + name.substring("local_libs/".length()));
                }
                if (restored != null) {
                    assertTrue("Restored archive entry is missing: " + name, restored.isFile());
                    assertEquals("Restored archive entry hash differs: " + name,
                            sha256(archive, entry), sha256(restored));
                }
            }
        }
    }

    private static JSONObject applyMeasuredMemoryPressure(Context context, int mebibytes)
            throws JSONException {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager == null) throw new IllegalStateException("ActivityManager unavailable");
        ActivityManager.MemoryInfo before = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(before);
        long processPssBeforeKb = Math.max(0, Debug.getPss());

        int chunkBytes = 16 * 1024 * 1024;
        int chunkCount = Math.max(1, mebibytes / 16);
        byte[][] allocations = new byte[chunkCount][];
        long allocatedBytes = 0;
        for (int i = 0; i < allocations.length; i++) {
            byte[] chunk = new byte[chunkBytes];
            for (int offset = 0; offset < chunk.length; offset += 4096) {
                chunk[offset] = 1;
            }
            allocations[i] = chunk;
            allocatedBytes += chunk.length;
        }
        constrainedMemoryPressure = allocations;

        ActivityManager.MemoryInfo after = new ActivityManager.MemoryInfo();
        long processPssAfterKb = processPssBeforeKb;
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        do {
            activityManager.getMemoryInfo(after);
            processPssAfterKb = Math.max(0, Debug.getPss());
            long pssIncreaseBytes = Math.max(0, processPssAfterKb - processPssBeforeKb) * 1024;
            long availableDropBytes = Math.max(0, before.availMem - after.availMem);
            if (pssIncreaseBytes >= 192L * 1024 * 1024
                    && availableDropBytes >= 96L * 1024 * 1024) break;
            SystemClock.sleep(250);
        } while (SystemClock.elapsedRealtime() < deadline);

        long processPssIncreaseBytes = Math.max(0, processPssAfterKb - processPssBeforeKb) * 1024;
        long availableDropBytes = Math.max(0, before.availMem - after.availMem);
        return new JSONObject()
                .put("method", "touched_instrumentation_process_byte_arrays")
                .put("requestedBytes", (long) mebibytes * 1024 * 1024)
                .put("allocatedBytes", allocatedBytes)
                .put("processPssBeforeBytes", processPssBeforeKb * 1024)
                .put("processPssAfterBytes", processPssAfterKb * 1024)
                .put("processPssIncreaseBytes", processPssIncreaseBytes)
                .put("availableMemoryBeforeBytes", before.availMem)
                .put("availableMemoryAfterBytes", after.availMem)
                .put("availableMemoryDropBytes", availableDropBytes)
                .put("totalMemoryBytes", before.totalMem)
                .put("instrumentationHeapLimitBytes", Runtime.getRuntime().maxMemory());
    }

    private static void releaseMeasuredMemoryPressure() {
        constrainedMemoryPressure = null;
        System.gc();
    }

    private static File awaitTerminalObservability(File directory, Set<String> previous,
            long timeoutMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            File[] files = directory.listFiles((parent, name) -> name.endsWith(".json")
                    && !previous.contains(name));
            if (files != null) {
                Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
                for (File file : files) {
                    try {
                        JSONObject record = new JSONObject(new String(Files.readAllBytes(
                                file.toPath()), StandardCharsets.UTF_8));
                        String status = record.optJSONObject("buildResult")
                                .optString("status", "running");
                        if (!"running".equals(status)) return file;
                    } catch (JSONException | IOException ignored) {
                    }
                }
            }
            SystemClock.sleep(500);
        }
        throw new AssertionError("ProjectBuilder did not write a terminal observability record");
    }

    private static void await(String message, long timeoutMs, Condition condition)
            throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.isSatisfied()) return;
            SystemClock.sleep(250);
        }
        throw new AssertionError(message);
    }

    private static Set<String> listNames(File directory) {
        Set<String> names = new HashSet<>();
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) names.add(file.getName());
        }
        return names;
    }

    private static void collectJavaSourceNames(File root, File directory, JSONArray names) {
        File[] children = directory.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File child : children) {
            if (child.isDirectory()) {
                collectJavaSourceNames(root, child, names);
            } else if (child.isFile() && child.getName().endsWith(".java")) {
                names.put(root.toPath().relativize(child.toPath()).toString());
            }
        }
    }

    private static boolean designProjectMatches(String projectId, DesignActivity activity) {
        return projectId.equals(DesignActivity.sc_id)
                && projectId.equals(readStringField(readField(activity, "q"), "sc_id"))
                && projectId.equals(readStringField(jC.a, "a"))
                && projectId.equals(readStringField(jC.b, "e"))
                && projectId.equals(readStringField(jC.c, "i"))
                && projectId.equals(readStringField(jC.d, "a"));
    }

    private static String designProjectState(DesignActivity activity) {
        return "activity=" + DesignActivity.sc_id
                + ",builder=" + readStringField(readField(activity, "q"), "sc_id")
                + ",data=" + readStringField(jC.a, "a")
                + ",files=" + readStringField(jC.b, "e")
                + ",resources=" + readStringField(jC.c, "i")
                + ",libraries=" + readStringField(jC.d, "a");
    }

    private static String readStringField(Object receiver, String fieldName) {
        Object value = readField(receiver, fieldName);
        return value instanceof String ? (String) value : null;
    }

    private static Object readField(Object receiver, String fieldName) {
        if (receiver == null) return null;
        try {
            Field field = receiver.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(receiver);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static int countFiles(File root, String relativeDirectory, String suffix) {
        File directory = new File(root, relativeDirectory);
        File[] files = directory.listFiles((parent, name) -> name.endsWith(suffix));
        return files == null ? 0 : files.length;
    }

    private static int dexIndex(String name) {
        return "classes.dex".equals(name) ? 1
                : Integer.parseInt(name.substring("classes".length(), name.length() - 4));
    }

    private static JSONObject inventory(File root) throws IOException, JSONException {
        List<File> files = new ArrayList<>();
        collectFiles(root, files);
        files.sort(Comparator.comparing(file -> root.toPath().relativize(file.toPath())
                .toString().replace(File.separatorChar, '/')));
        JSONArray entries = new JSONArray();
        MessageDigest inventoryDigest = sha256Digest();
        long totalBytes = 0;
        for (File file : files) {
            String relativePath = root.toPath().relativize(file.toPath()).toString()
                    .replace(File.separatorChar, '/');
            String fileDigest = sha256(file);
            totalBytes += file.length();
            entries.put(new JSONObject()
                    .put("path", relativePath)
                    .put("sizeBytes", file.length())
                    .put("sha256", fileDigest));
            inventoryDigest.update((relativePath + "\0" + file.length() + "\0"
                    + fileDigest + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return new JSONObject()
                .put("fileCount", files.size())
                .put("totalBytes", totalBytes)
                .put("sha256", hex(inventoryDigest.digest()))
                .put("files", entries);
    }

    private static void collectFiles(File directory, List<File> files) throws IOException {
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("Could not list snapshot directory: " + directory);
        for (File child : children) {
            if (child.isDirectory()) collectFiles(child, files);
            else if (child.isFile()) files.add(child);
            else throw new IOException("Unexpected snapshot entry: " + child);
        }
    }

    private static void copyTree(File source, File destination) throws IOException {
        if (!source.exists()) {
            Files.createDirectories(destination.toPath());
            return;
        }
        if (source.isDirectory()) {
            Files.createDirectories(destination.toPath());
            File[] children = source.listFiles();
            if (children == null) throw new IOException("Could not list import directory: " + source);
            for (File child : children) copyTree(child, new File(destination, child.getName()));
        } else {
            copyFile(source, destination);
        }
    }

    private static void copyFile(File source, File destination) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null) Files.createDirectories(parent.toPath());
        Files.copy(source.toPath(), destination.toPath());
    }

    private static String sha256(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            return sha256(input);
        }
    }

    private static String sha256(InputStream input) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        return hex(digest.digest());
    }

    private static String sha256(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream input = zip.getInputStream(entry)) {
            return sha256(input);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }

    private interface Condition {
        boolean isSatisfied() throws Exception;
    }
}