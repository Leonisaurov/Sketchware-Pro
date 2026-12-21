package mod.pranav.build;

import java.io.IOException;

public final class CompilerFailureException extends IOException {
    private final BuildDiagnostics diagnostics;

    public CompilerFailureException(BuildDiagnostics diagnostics, Throwable cause) {
        super(diagnostics.getCategory() + ": " + diagnostics.getMessage(), cause);
        this.diagnostics = diagnostics;
    }

    public BuildDiagnostics getDiagnostics() {
        return diagnostics;
    }
}