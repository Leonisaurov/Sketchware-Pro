package mod.pranav.build;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class HotSpotRetryPolicyTest {
    @Test
    public void retriesOnlyFirstHeapOutOfMemoryWithMultipleWorkers() {
        assertTrue(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 3, true, false, 4));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                1, 3, true, false, 4));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 3, true, false, 1));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 3, false, false, 4));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 0, true, false, 4));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, -1, true, false, 4));
    }

    @Test
    public void doesNotRetryProcessTerminationOrCancellation() {
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 137, true, false, 4));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 143, true, false, 4));
        assertFalse(HotSpotRetryPolicy.shouldRetryAfterHeapOutOfMemory(
                0, 3, true, true, 4));
    }

    @Test
    public void detectsOnlyHeapSpaceAndGcOverheadOutOfMemoryFailures() {
        assertTrue(HotSpotRetryPolicy.isHeapPressureOutOfMemory(1,
                "java.lang.OutOfMemoryError: Java heap space"));
        assertTrue(HotSpotRetryPolicy.isHeapPressureOutOfMemory(2,
                "java.lang.OutOfMemoryError: GC overhead limit exceeded"));
        assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(1,
                "java.lang.OutOfMemoryError: Metaspace"));
        assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(1,
                "Compilation failed: missing dependency"));
        assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(1,
                "Java heap space"));
        assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(137,
                "java.lang.OutOfMemoryError: Java heap space"));
        assertFalse(HotSpotRetryPolicy.isHeapPressureOutOfMemory(1, null));
        assertTrue(HotSpotRetryPolicy.isOutOfMemoryFailure(1,
                "java.lang.OutOfMemoryError: Metaspace"));
        assertFalse(HotSpotRetryPolicy.isOutOfMemoryFailure(137,
                "java.lang.OutOfMemoryError: Java heap space"));
    }
}