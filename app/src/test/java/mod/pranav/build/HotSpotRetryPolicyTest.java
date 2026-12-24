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
}