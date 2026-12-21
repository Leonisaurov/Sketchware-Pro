package mod.pranav.build;

import android.os.Bundle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class CompilationResult {
    private static final String KEY_SUCCESS = "success";
    private static final String KEY_DIAGNOSTICS = "diagnostics";
    private static final String KEY_DEX_PATHS = "dex_paths";

    private final boolean success;
    private final BuildDiagnostics diagnostics;
    private final List<String> dexPaths;
    private final Throwable failure;

    private CompilationResult(boolean success, BuildDiagnostics diagnostics,
            List<String> dexPaths, Throwable failure) {
        this.success = success;
        this.diagnostics = diagnostics;
        this.dexPaths = Collections.unmodifiableList(new ArrayList<>(dexPaths));
        this.failure = failure;
    }

    public static CompilationResult success(BuildDiagnostics diagnostics, List<String> dexPaths) {
        return new CompilationResult(true, diagnostics, dexPaths, null);
    }

    public static CompilationResult failure(BuildDiagnostics diagnostics, Throwable failure) {
        return new CompilationResult(false, diagnostics, Collections.emptyList(), failure);
    }

    public boolean isSuccess() {
        return success;
    }

    public BuildDiagnostics getDiagnostics() {
        return diagnostics;
    }

    public List<String> getDexPaths() {
        return dexPaths;
    }

    public Throwable getFailure() {
        return failure;
    }

    public Bundle toBundle() {
        Bundle bundle = new Bundle();
        bundle.putBoolean(KEY_SUCCESS, success);
        bundle.putBundle(KEY_DIAGNOSTICS, diagnostics.toBundle());
        bundle.putStringArrayList(KEY_DEX_PATHS, new ArrayList<>(dexPaths));
        return bundle;
    }

    public static CompilationResult fromBundle(Bundle bundle) {
        if (bundle == null) {
            return failure(BuildDiagnostics.serviceUnavailable("Worker returned no result"), null);
        }
        BuildDiagnostics diagnostics = BuildDiagnostics.fromBundle(
                bundle.getBundle(KEY_DIAGNOSTICS));
        ArrayList<String> dexPaths = bundle.getStringArrayList(KEY_DEX_PATHS);
        if (bundle.getBoolean(KEY_SUCCESS)) {
            return success(diagnostics, dexPaths == null ? Collections.emptyList() : dexPaths);
        }
        return failure(diagnostics, null);
    }
}