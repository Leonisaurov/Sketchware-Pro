package mod.pranav.build;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class HotSpotCompilerBackendTest {
    @Test
    public void compactObjectHeadersAreEnabledOnlyForJdk25RuntimeMetadata() {
        assertTrue(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-25.0.5.1-3"));
        assertTrue(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-25.1"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-24.0.2"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-26.0.1"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("unknown"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders(null));
    }
}