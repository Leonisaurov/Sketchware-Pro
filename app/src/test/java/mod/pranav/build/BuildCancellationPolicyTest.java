package mod.pranav.build;

import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.CancellationException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class BuildCancellationPolicyTest {
    @Test
    public void cancellationCauseRemainsCancellationWhenWrappedByBuildLayers() {
        Throwable failure = new IOException("build failed",
                new IllegalStateException("worker stopped", new CancellationException()));

        assertTrue(BuildCancellationPolicy.isCancellationFailure(failure));
    }

    @Test
    public void compilerErrorsAreNotTreatedAsCancellation() {
        assertFalse(BuildCancellationPolicy.isCancellationFailure(
                new IOException("R8 rejected invalid configuration")));
    }
}