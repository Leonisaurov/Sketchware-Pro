package mod.pranav.build;

import java.util.concurrent.CancellationException;

public final class BuildCancellationPolicy {
    private BuildCancellationPolicy() {
    }

    public static boolean isCancellationFailure(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 16; depth++, current = current.getCause()) {
            if (current instanceof InterruptedException || current instanceof CancellationException) {
                return true;
            }
            if (current instanceof CompilerFailureException
                    && BuildDiagnostics.CANCELLED.equals(
                    ((CompilerFailureException) current).getDiagnostics().getCategory())) {
                return true;
            }
        }
        return false;
    }
}