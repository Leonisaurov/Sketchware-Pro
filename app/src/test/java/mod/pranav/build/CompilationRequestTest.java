package mod.pranav.build;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class CompilationRequestTest {
    @Test
    public void classCountSurvivesWorkerCountChanges() {
        CompilationRequest request = new CompilationRequest("class-count-test",
                new String[0], new String[0], new String[0], new String[0],
                26, 4, "/tmp/out", "/tmp/mapping").withProgramClassCount(42);

        CompilationRequest reducedWorkerRequest = request.withWorkerCount(1);

        assertEquals(42, reducedWorkerRequest.getProgramClassCount());
        assertEquals(request.getRequestId(), reducedWorkerRequest.getRequestId());
        assertEquals(1, reducedWorkerRequest.getWorkerCount());
    }
}