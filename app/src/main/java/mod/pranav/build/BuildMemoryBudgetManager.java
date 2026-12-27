package mod.pranav.build;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;

import java.util.concurrent.Semaphore;

public final class BuildMemoryBudgetManager {
    private static final long HOTSPOT_NATIVE_RUNTIME_RESERVE_BYTES = 256L * 1024L * 1024L;
    private static final long DEFAULT_HOTSPOT_HEAP_LIMIT_BYTES = 384L * 1024L * 1024L;
    private static final Semaphore R8_COMPILATION_SLOT = new Semaphore(1, true);

    private BuildMemoryBudgetManager() {
    }

    public static final class CompilationLease implements AutoCloseable {
        private boolean released;

        private CompilationLease() {
        }

        @Override
        public synchronized void close() {
            if (released) return;
            released = true;
            R8_COMPILATION_SLOT.release();
        }
    }

    public static CompilationLease acquireR8Compilation() throws InterruptedException {
        R8_COMPILATION_SLOT.acquire();
        return new CompilationLease();
    }

    public static long effectiveHotSpotHeapLimit(long configuredHeapBytes) {
        return configuredHeapBytes > 0
                ? configuredHeapBytes : DEFAULT_HOTSPOT_HEAP_LIMIT_BYTES;
    }

    public static BuildMemoryBudgetPolicy.Budget estimate(Context context) {
        ActivityManager.MemoryInfo systemMemory = new ActivityManager.MemoryInfo();
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager != null) activityManager.getMemoryInfo(systemMemory);

        Runtime runtime = Runtime.getRuntime();
        long usedHeapBytes = runtime.totalMemory() - runtime.freeMemory();
        boolean is64Bit = Process.is64Bit();
        return BuildMemoryBudgetPolicy.calculate(new BuildMemoryBudgetPolicy.Input(
                systemMemory.totalMem,
                systemMemory.availMem,
                systemMemory.lowMemory,
                systemMemory.threshold,
                runtime.maxMemory(),
                usedHeapBytes,
                0,
                is64Bit,
                runtime.availableProcessors()));
    }

    public static BuildMemoryBudgetPolicy.Budget estimateHotSpot(Context context,
            long configuredHeapBytes, boolean hotspotIs64Bit) {
        ActivityManager.MemoryInfo systemMemory = new ActivityManager.MemoryInfo();
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager != null) activityManager.getMemoryInfo(systemMemory);

        Runtime runtime = Runtime.getRuntime();
        long boundedHeapBytes = effectiveHotSpotHeapLimit(configuredHeapBytes);
        return BuildMemoryBudgetPolicy.calculate(BuildMemoryBudgetPolicy.Input.forHotSpot(
                systemMemory.totalMem, systemMemory.availMem, systemMemory.lowMemory,
                systemMemory.threshold, boundedHeapBytes, HOTSPOT_NATIVE_RUNTIME_RESERVE_BYTES,
                hotspotIs64Bit, runtime.availableProcessors()));
    }

    public static String describe(Context context) {
        return describe(estimate(context));
    }

    public static String describe(BuildMemoryBudgetPolicy.Budget budget) {
        return "R8 budget: pressure=" + budget.pressure
                + " limit=" + budget.limitingFactor
                + " available=" + budget.availableMemoryBytes
                + " physicalHeapBudget=" + budget.physicalHeapBudgetBytes
                + " runtimeHeapLimit=" + budget.runtimeHeapLimitBytes
                + " currentHeapUsed=" + budget.currentHeapUsedBytes
                + " runtimeHeapHeadroom=" + budget.runtimeHeapHeadroomBytes
                + " outsideHeapEstimate=" + budget.outsideHeapEstimateBytes
                + " recommendedHeapCeiling=" + budget.recommendedHeapCeilingBytes
                + " recommendedWorkers=" + budget.recommendedWorkers
                + " mayStart=" + budget.mayStartCompilation
                + " (worker recommendation caps the configured count)";
    }
}