package mod.pranav.build;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Debug;
import android.os.Process;

public final class BuildMemoryBudgetManager {
    private static final long HOTSPOT_NATIVE_RUNTIME_RESERVE_BYTES = 256L * 1024L * 1024L;
    private BuildMemoryBudgetManager() {
    }

    public static BuildMemoryBudgetPolicy.Budget estimate(Context context) {
        ActivityManager.MemoryInfo systemMemory = new ActivityManager.MemoryInfo();
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        if (activityManager != null) activityManager.getMemoryInfo(systemMemory);

        Runtime runtime = Runtime.getRuntime();
        long usedHeapBytes = runtime.totalMemory() - runtime.freeMemory();
        long processPssBytes = 0;
        try {
            Debug.MemoryInfo processMemory = new Debug.MemoryInfo();
            Debug.getMemoryInfo(processMemory);
            processPssBytes = Math.max(0, processMemory.getTotalPss()) * 1024L;
        } catch (Throwable ignored) {
        }
        long outsideHeapEstimate = Math.max(0, processPssBytes - usedHeapBytes);
        boolean is64Bit = Process.is64Bit();
        return BuildMemoryBudgetPolicy.calculate(new BuildMemoryBudgetPolicy.Input(
                systemMemory.totalMem,
                systemMemory.availMem,
                systemMemory.lowMemory,
                systemMemory.threshold,
                runtime.maxMemory(),
                usedHeapBytes,
                outsideHeapEstimate,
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
        long usedHeapBytes = runtime.totalMemory() - runtime.freeMemory();
        long processPssBytes = 0;
        try {
            Debug.MemoryInfo processMemory = new Debug.MemoryInfo();
            Debug.getMemoryInfo(processMemory);
            processPssBytes = Math.max(0, processMemory.getTotalPss()) * 1024L;
        } catch (Throwable ignored) {
        }
        long editorOutsideHeapBytes = Math.max(0, processPssBytes - usedHeapBytes);
        long outsideHeapEstimate = editorOutsideHeapBytes + HOTSPOT_NATIVE_RUNTIME_RESERVE_BYTES;
        return BuildMemoryBudgetPolicy.calculate(BuildMemoryBudgetPolicy.Input.forHotSpot(
                systemMemory.totalMem, systemMemory.availMem, systemMemory.lowMemory,
                systemMemory.threshold, configuredHeapBytes, outsideHeapEstimate,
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