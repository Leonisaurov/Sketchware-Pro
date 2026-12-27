package mod.pranav.build;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;

@RunWith(AndroidJUnit4.class)
public final class CompilationRequestInstrumentationTest {
    @Test
    public void bundledRequestRetainsProgramClassCount() {
        CompilationRequest request = new CompilationRequest("ipc-class-count-test",
                new String[0], new String[0], new String[0], new String[]{"classes.jar"},
                26, 4, "/data/local/tmp/dex", "/data/local/tmp/mapping")
                .withProgramClassCount(67_660);

        CompilationRequest restored = CompilationRequest.fromBundle(request.toBundle());

        assertEquals(67_660, restored.getProgramClassCount());
        assertEquals(request.getRequestId(), restored.getRequestId());
    }
}