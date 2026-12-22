package pro.sketchware.hotspotdiagnostic;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import dalvik.system.DexFile;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Enumeration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class HotSpotDiagnosticInstrumentationTest {
    private static final String TAG = "HotSpotDiagnosticTest";

    @Test
    public void activityStartsOpenJdkRunsR8AndProducesValidDexOffline() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        long availableMemoryBefore = availableMemoryBytes(context);
        HotSpotRunResult result = runFromActivity(1024, 10000);
        String dexValidation = "not_checked";
        try {
            assertTrue(result.summary() + "\n" + result.output, result.isSuccess());
            assertTrue("HotSpot did not report its configured heap: " + result.output,
                    result.maximumHeapBytes >= 1024L * 1024L * 1024L);
            assertTrue("No process memory sample was recorded: " + result.summary(),
                    result.peakPssKb > 0 || result.peakRssKb > 0);
            assertTrue("HotSpot child process did not exit", result.childExited);
            assertNotEquals("R8 ran in the Activity process", Process.myPid(),
                    (int) result.processId);
            assertTrue("R8 generated no DEX files", result.dexFileCount > 0);
            assertNotNull("R8 output DEX is missing", result.dexFile);
            assertTrue("R8 output DEX is empty",
                    result.dexFile.isFile() && result.dexFile.length() > 0);
            assertDexContainsFixtureClass(result.dexFile);
            dexValidation = "passed";
        } finally {
            logRun(1024, 10000, result, availableMemoryBefore, dexValidation);
        }
    }

    @Test
    public void fourHundredThousandClassesFailAt512MiBAndSucceedAtOneGiB() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        assertNotNull("ActivityManager is unavailable", activityManager);
        ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memoryInfo);
        long minimumAvailableMemory = 2048L * 1024L * 1024L;
        if (memoryInfo.availMem < minimumAvailableMemory) {
            Log.i(TAG, "HOTSPOT_MEMORY_COMPARISON=SKIPPED availableMemoryBytes="
                    + memoryInfo.availMem + " requiredMemoryBytes=" + minimumAvailableMemory);
        }
        assumeTrue("Skipping the 1-GiB comparison because emulator has less than 2 GiB free",
                memoryInfo.availMem >= minimumAvailableMemory);

        long limitedAvailableMemory = availableMemoryBytes(context);
        HotSpotRunResult limited = runFromActivity(512, 400000);
        try {
            assertEquals(limited.summary() + "\n" + limited.output,
                    "OUT_OF_MEMORY", limited.status);
            assertEquals(512L * 1024L * 1024L, limited.maximumHeapBytes);
            assertTrue("OOM process did not terminate", limited.childExited);
        } finally {
            logRun(512, 400000, limited, limitedAvailableMemory, "not_applicable_after_oom");
        }

        long expandedAvailableMemory = availableMemoryBytes(context);
        HotSpotRunResult expanded = runFromActivity(1024, 400000);
        String dexValidation = "not_checked";
        try {
            assertTrue(expanded.summary() + "\n" + expanded.output, expanded.isSuccess());
            assertEquals(1024L * 1024L * 1024L, expanded.maximumHeapBytes);
            assertTrue("R8 generated no DEX files", expanded.dexFileCount > 0);
            assertTrue("Expanded-heap process did not terminate", expanded.childExited);
            assertDexContainsFixtureClass(expanded.dexFile);
            dexValidation = "passed";
        } finally {
            logRun(1024, 400000, expanded, expandedAvailableMemory, dexValidation);
        }
        Log.i(TAG, "HOTSPOT_MEMORY_COMPARISON=PASSED availableMemoryBeforeBytes="
                + memoryInfo.availMem + " limited={" + limited.summary() + "} expanded={"
                + expanded.summary() + "} dexValidation=passed");
    }

    @Test
    public void cancellationTerminatesTheHotSpotChildProcess() throws Exception {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        long availableMemoryBefore = availableMemoryBytes(context);
        Intent intent = new Intent(context, DiagnosticActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        DiagnosticActivity activity = (DiagnosticActivity)
                InstrumentationRegistry.getInstrumentation().startActivitySync(intent);
        CountDownLatch childStarted = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<HotSpotRunResult> result = new AtomicReference<>();
        HotSpotRunResult runResult = null;
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                    activity.runDiagnosticForTest(1024, 10000, message -> {
                        if (message.startsWith("Started OpenJDK child pid=")) {
                            childStarted.countDown();
                            activity.cancelDiagnosticForTest();
                        }
                    }, completedResult -> {
                        result.set(completedResult);
                        completed.countDown();
                    }));
            assertTrue("HotSpot child did not start before cancellation",
                    childStarted.await(30, TimeUnit.SECONDS));
            assertTrue("Cancelled HotSpot run did not finish",
                    completed.await(30, TimeUnit.SECONDS));
            runResult = result.get();
            assertNotNull("HotSpot runner returned no cancellation result", runResult);
            assertEquals(runResult.summary() + "\n" + runResult.output,
                    "CANCELLED", runResult.status);
            assertTrue("Cancelled child process did not exit", runResult.childExited);
            assertTrue("Cancellation result did not preserve the child PID", runResult.processId > 0);
        } finally {
            if (runResult != null) {
                logRun(1024, 10000, runResult, availableMemoryBefore,
                        "not_applicable_cancelled");
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        }
    }

    private static long availableMemoryBytes(Context context) {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager == null) return -1;
        ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memoryInfo);
        return memoryInfo.availMem;
    }

    private static void logRun(int heapMiB, int classCount, HotSpotRunResult result,
            long availableMemoryBytes, String dexValidation) {
        Log.i(TAG, "HOTSPOT_RUN architecture=" + BuildConfig.HOTSPOT_ABI
                + " android=" + Build.VERSION.RELEASE + "(API " + Build.VERSION.SDK_INT + ")"
                + " openjdkRelease=" + BuildConfig.HOTSPOT_RUNTIME_RELEASE
                + " runtimeArchiveSha256=" + BuildConfig.HOTSPOT_RUNTIME_SHA256
                + " r8Version=" + BuildConfig.R8_VERSION
                + " r8Sha256=" + BuildConfig.R8_SHA256
                + " classes=" + classCount + " heapConfiguredMiB=" + heapMiB
                + " availableMemoryBeforeBytes=" + availableMemoryBytes
                + " dexValidation=" + dexValidation + " " + result.summary());
    }

    private static HotSpotRunResult runFromActivity(int heapMiB, int classCount)
            throws InterruptedException {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent intent = new Intent(context, DiagnosticActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        DiagnosticActivity activity = (DiagnosticActivity)
                InstrumentationRegistry.getInstrumentation().startActivitySync(intent);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<HotSpotRunResult> result = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                activity.runDiagnosticForTest(heapMiB, classCount, completedResult -> {
                    result.set(completedResult);
                    completed.countDown();
                }));
        assertTrue("Diagnostic Activity did not complete the run",
                completed.await(20, TimeUnit.MINUTES));
        InstrumentationRegistry.getInstrumentation().runOnMainSync(activity::finish);
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        return result.get();
    }

    private static void assertDexContainsFixtureClass(File dexFile) throws Exception {
        File[] dexFiles = dexFile.getParentFile().listFiles(file ->
                file.isFile() && file.getName().endsWith(".dex"));
        assertNotNull("Could not inspect R8 DEX outputs", dexFiles);
        assertTrue("R8 generated no DEX files", dexFiles.length > 0);
        boolean found = false;
        for (File output : dexFiles) {
            DexFile dex = new DexFile(output);
            try {
                Enumeration<String> classes = dex.entries();
                while (classes.hasMoreElements()) {
                    if ("bench.C000000".equals(classes.nextElement())) found = true;
                }
            } finally {
                dex.close();
            }
        }
        assertTrue("DEX did not contain the kept fixture class", found);
    }
}