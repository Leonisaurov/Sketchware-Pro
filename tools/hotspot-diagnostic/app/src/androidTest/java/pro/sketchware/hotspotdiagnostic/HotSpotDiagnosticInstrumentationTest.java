package pro.sketchware.hotspotdiagnostic;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;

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
    @Test
    public void activityStartsOpenJdkRunsR8AndProducesValidDexOffline() throws Exception {
        HotSpotRunResult result = runFromActivity(1024, 10000);

        assertTrue(result.summary() + "\n" + result.output, result.isSuccess());
        assertTrue("HotSpot did not report its configured heap: " + result.output,
                result.maximumHeapBytes >= 1024L * 1024L * 1024L);
        assertTrue("No process memory sample was recorded: " + result.summary(),
                result.peakPssKb > 0 || result.peakRssKb > 0);
        assertTrue("HotSpot child process did not exit", result.childExited);
        assertNotEquals("R8 ran in the Activity process", Process.myPid(), (int) result.processId);
        assertTrue("R8 generated no DEX files", result.dexFileCount > 0);
        assertNotNull("R8 output DEX is missing", result.dexFile);
        assertTrue("R8 output DEX is empty", result.dexFile.isFile() && result.dexFile.length() > 0);
        assertDexContainsFixtureClass(result.dexFile);
    }

    @Test
    public void fourHundredThousandClassesFailAt512MiBAndSucceedAtOneGiB() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        assertNotNull("ActivityManager is unavailable", activityManager);
        ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memoryInfo);
        assumeTrue("Skipping the 1-GiB comparison because emulator has less than 2 GiB free",
                memoryInfo.availMem >= 2048L * 1024L * 1024L);

        HotSpotRunResult limited = runFromActivity(512, 400000);
        assertEquals(limited.summary() + "\n" + limited.output, "OUT_OF_MEMORY", limited.status);
        assertEquals(512L * 1024L * 1024L, limited.maximumHeapBytes);
        assertTrue("OOM process did not terminate", limited.childExited);

        HotSpotRunResult expanded = runFromActivity(1024, 400000);
        assertTrue(expanded.summary() + "\n" + expanded.output, expanded.isSuccess());
        assertEquals(1024L * 1024L * 1024L, expanded.maximumHeapBytes);
        assertTrue("R8 generated no DEX files", expanded.dexFileCount > 0);
        assertTrue("Expanded-heap process did not terminate", expanded.childExited);
        assertDexContainsFixtureClass(expanded.dexFile);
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