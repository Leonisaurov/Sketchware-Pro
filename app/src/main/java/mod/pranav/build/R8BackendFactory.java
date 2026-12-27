package mod.pranav.build;

import android.content.Context;

public final class R8BackendFactory {
    public static final String ORIGINAL_ART = "in_process";
    public static final String ISOLATED_ART = "isolated_art";
    public static final String EMBEDDED_HOTSPOT = "embedded_hotspot";

    private R8BackendFactory() {
    }

    public static CompilerBackend create(Context context, String selection,
            long configuredHotspotHeapBytes) {
        if (ISOLATED_ART.equals(selection)) return new IsolatedProcessCompilerBackend(context);
        if (EMBEDDED_HOTSPOT.equals(selection)) {
            return new HotSpotCompilerBackend(context, configuredHotspotHeapBytes);
        }
        return new R8Compiler(context);
    }

    public static String selectForMemoryBudget(String requestedBackend,
            boolean hotspotRuntimePackaged, BuildMemoryBudgetPolicy.Budget artBudget,
            BuildMemoryBudgetPolicy.Budget hotspotBudget) {
        if (!ORIGINAL_ART.equals(requestedBackend) || !hotspotRuntimePackaged
                || BuildMemoryBudgetPolicy.allowsCompilationToStart(artBudget)
                || !BuildMemoryBudgetPolicy.allowsCompilationToStart(hotspotBudget)) {
            return requestedBackend;
        }
        return EMBEDDED_HOTSPOT;
    }
}