package mod.pranav.build;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class HotSpotCompilerBackendTest {
    private static final long MIB = 1024L * 1024L;

    @Test
    public void compactObjectHeadersAreEnabledOnlyForJdk25RuntimeMetadata() {
        assertTrue(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-25.0.5.1-3"));
        assertTrue(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-25.1"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-24.0.2"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("jdk-26.0.1"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders("unknown"));
        assertFalse(HotSpotCompilerBackend.shouldEnableCompactObjectHeaders(null));
    }

    @Test
    public void serialGcIsSelectedOnlyAtTheMeasured384MibHeap() {
        assertTrue(HotSpotCompilerBackend.shouldUseSerialGc(384 * MIB));
        assertFalse(HotSpotCompilerBackend.shouldUseSerialGc(320 * MIB));
        assertFalse(HotSpotCompilerBackend.shouldUseSerialGc(512 * MIB));
    }

    @Test
    public void gcLogReportsEventSampledHeapOccupancyAndPauseTime() throws Exception {
        Path log = Files.createTempFile("hotspot-gc-test", ".log");
        try {
            Files.write(log, Arrays.asList(
                    "[1.234s][info][gc] GC(0) Pause Young (Normal) 200M->50M(384M) 10.500ms",
                    "[2.234s][info][gc] GC(1) Pause Full (G1 Compaction Pause) "
                            + "250M->30M(384M) 1.250s"), StandardCharsets.UTF_8);

            HotSpotCompilerBackend.GcSummary summary =
                    HotSpotCompilerBackend.readGcSummary(log.toFile());

            assertEquals(2, summary.sampleCount);
            assertEquals(250 * MIB, summary.peakBeforeCollectionBytes);
            assertEquals(1261, summary.pauseMillis);
        } finally {
            Files.deleteIfExists(log);
        }
    }
}