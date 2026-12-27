package mod.pranav.build;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BuildMemoryBudgetPolicyTest {
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final long MIB = 1024L * 1024L;

    @Test
    public void physicalBudgetScalesAcrossDeviceSizesWithoutExceedingRuntimeHeap() {
        long previousPhysicalBudget = 0;
        for (int ramGiB : new int[]{3, 4, 6, 8, 12}) {
            long total = ramGiB * GIB;
            BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                    new BuildMemoryBudgetPolicy.Input(total, total * 55 / 100, false,
                            total / 20, 512 * MIB, total * 8 / 100, true, 8));

            assertTrue(budget.physicalHeapBudgetBytes > previousPhysicalBudget);
            assertTrue(budget.recommendedHeapCeilingBytes <= budget.runtimeHeapLimitBytes);
            assertTrue(budget.recommendedHeapCeilingBytes <= budget.physicalHeapBudgetBytes);
            assertTrue(budget.recommendedWorkers >= 1 && budget.recommendedWorkers <= 4);
            previousPhysicalBudget = budget.physicalHeapBudgetBytes;
        }
    }

    @Test
    public void elevatedMemoryPressureRecommendsOneWorkerAndAvoidsStarting() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(3 * GIB, 256 * MIB, true,
                        512 * MIB, 512 * MIB, 128 * MIB, true, 8));

        assertEquals(BuildMemoryBudgetPolicy.Pressure.HIGH, budget.pressure);
        assertEquals(1, budget.recommendedWorkers);
        assertFalse(budget.mayStartCompilation);
        assertFalse(BuildMemoryBudgetPolicy.allowsCompilationToStart(budget));

        BuildDiagnostics rejection = BuildDiagnostics.memoryBudgetExceeded(
                "R8 was not started because the available memory budget is insufficient");
        assertEquals(BuildDiagnostics.RESOURCE_BUDGET_EXCEEDED, rejection.getCategory());
        assertTrue(rejection.isDeviceResourceFailure());
    }

    @Test
    public void runtimeHeapLimitIsReportedSeparatelyFromPhysicalMemory() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(12 * GIB, 8 * GIB, false,
                        512 * MIB, 512 * MIB, 256 * MIB, true, 8));

        assertEquals(BuildMemoryBudgetPolicy.LimitingFactor.RUNTIME_HEAP,
                budget.limitingFactor);
        assertTrue(budget.physicalHeapBudgetBytes > budget.runtimeHeapLimitBytes);
        assertEquals(512 * MIB, budget.recommendedHeapCeilingBytes);
    }

    @Test
    public void occupiedArtHeapHeadroomCanRejectBeforePhysicalMemoryIsExhausted() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(8 * GIB, 6 * GIB, false,
                        512 * MIB, 604 * MIB, 360 * MIB, 256 * MIB, true, 8));

        assertEquals(604 * MIB, budget.runtimeHeapLimitBytes);
        assertEquals(360 * MIB, budget.currentHeapUsedBytes);
        assertEquals(244 * MIB, budget.runtimeHeapHeadroomBytes);
        assertEquals(BuildMemoryBudgetPolicy.LimitingFactor.RUNTIME_HEAP,
                budget.limitingFactor);
        assertTrue(budget.physicalHeapBudgetBytes > 256 * MIB);
        assertEquals(244 * MIB, budget.recommendedHeapCeilingBytes);
        assertEquals(1, budget.recommendedWorkers);
        assertFalse(budget.mayStartCompilation);
    }

    @Test
    public void physicalAvailabilityCanBeTheLimitingFactor() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(12 * GIB, 3 * GIB, false,
                        512 * MIB, 2 * GIB, 256 * MIB, true, 8));

        assertEquals(BuildMemoryBudgetPolicy.LimitingFactor.PHYSICAL_MEMORY,
                budget.limitingFactor);
        assertTrue(budget.recommendedHeapCeilingBytes < budget.runtimeHeapLimitBytes);
    }

    @Test
    public void thirtyTwoBitAddressSpaceCapsRecommendationEvenWithLargePhysicalMemory() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(12 * GIB, 8 * GIB, false,
                        512 * MIB, 2 * GIB, 256 * MIB, false, 8));

        assertEquals(BuildMemoryBudgetPolicy.LimitingFactor.ADDRESS_SPACE,
                budget.limitingFactor);
        assertEquals(512 * MIB, budget.recommendedHeapCeilingBytes);
    }

    @Test
    public void hotspotUsesItsConfiguredHeapInsteadOfTheArtHeapLimit() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                BuildMemoryBudgetPolicy.Input.forHotSpot(12 * GIB, 8 * GIB, false,
                        512 * MIB, 2 * GIB, 256 * MIB, true, 8));

        assertEquals(BuildMemoryBudgetPolicy.CompilerRuntime.HOTSPOT, budget.compilerRuntime);
        assertEquals(BuildMemoryBudgetPolicy.LimitingFactor.CONFIGURED_HOTSPOT_HEAP,
                budget.limitingFactor);
        assertEquals(0, budget.runtimeHeapLimitBytes);
        assertEquals(2 * GIB, budget.configuredHotspotHeapBytes);
        assertEquals(2 * GIB, budget.effectiveHeapLimitBytes);
        assertEquals(2 * GIB, budget.recommendedHeapCeilingBytes);
    }

    @Test
    public void hotspotWithoutConfiguredCapUsesBoundedDefaultHeap() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                BuildMemoryBudgetPolicy.Input.forHotSpot(12 * GIB, 8 * GIB, false,
                        512 * MIB, BuildMemoryBudgetManager.effectiveHotSpotHeapLimit(0),
                        256 * MIB, true, 8));

        assertEquals(BuildMemoryBudgetPolicy.LimitingFactor.CONFIGURED_HOTSPOT_HEAP,
                budget.limitingFactor);
        assertEquals(384 * MIB, budget.recommendedHeapCeilingBytes);
        assertEquals(384 * MIB, budget.effectiveHeapLimitBytes);
    }

    @Test
    public void workerLimitReducesConfiguredParallelismWithoutIncreasingIt() {
        assertEquals(1, BuildMemoryBudgetPolicy.limitWorkers(4, 1));
        assertEquals(2, BuildMemoryBudgetPolicy.limitWorkers(4, 2));
        assertEquals(1, BuildMemoryBudgetPolicy.limitWorkers(1, 4));
        assertEquals(1, BuildMemoryBudgetPolicy.limitWorkers(0, 0));
    }

    @Test
    public void normalBudgetAllowsCompilationToStart() {
        BuildMemoryBudgetPolicy.Budget budget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(8 * GIB, 4 * GIB, false,
                        512 * MIB, 2 * GIB, 256 * MIB, true, 8));

        assertTrue(BuildMemoryBudgetPolicy.allowsCompilationToStart(budget));
        assertFalse(BuildMemoryBudgetPolicy.allowsCompilationToStart(null));
    }

    @Test
    public void hotspotCanReplaceArtOnlyWhenItsIndependentBudgetIsSafe() {
        BuildMemoryBudgetPolicy.Budget artBudget = BuildMemoryBudgetPolicy.calculate(
                new BuildMemoryBudgetPolicy.Input(8 * GIB, 6 * GIB, false,
                        512 * MIB, 604 * MIB, 360 * MIB, 256 * MIB, true, 8));
        BuildMemoryBudgetPolicy.Budget hotspotBudget = BuildMemoryBudgetPolicy.calculate(
                BuildMemoryBudgetPolicy.Input.forHotSpot(8 * GIB, 6 * GIB, false,
                        512 * MIB, 512 * MIB, 256 * MIB, true, 8));

        assertFalse(artBudget.mayStartCompilation);
        assertTrue(hotspotBudget.mayStartCompilation);
        assertEquals(R8BackendFactory.EMBEDDED_HOTSPOT,
                R8BackendFactory.selectForMemoryBudget(R8BackendFactory.ORIGINAL_ART,
                        true, artBudget, hotspotBudget));
        assertEquals(R8BackendFactory.ORIGINAL_ART,
                R8BackendFactory.selectForMemoryBudget(R8BackendFactory.ORIGINAL_ART,
                        false, artBudget, hotspotBudget));
        assertEquals(R8BackendFactory.ISOLATED_ART,
                R8BackendFactory.selectForMemoryBudget(R8BackendFactory.ISOLATED_ART,
                        true, artBudget, hotspotBudget));

        BuildMemoryBudgetPolicy.Budget rejectedHotspotBudget = BuildMemoryBudgetPolicy.calculate(
                BuildMemoryBudgetPolicy.Input.forHotSpot(8 * GIB, 256 * MIB, true,
                        512 * MIB, 512 * MIB, 256 * MIB, true, 8));
        assertEquals(R8BackendFactory.ORIGINAL_ART,
                R8BackendFactory.selectForMemoryBudget(R8BackendFactory.ORIGINAL_ART,
                        true, artBudget, rejectedHotspotBudget));
    }

    @Test
    public void concurrentR8RequestsShareOneAdmissionLease() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch secondRequestStarted = new CountDownLatch(1);
        CountDownLatch secondRequestAcquired = new CountDownLatch(1);
        Future<Boolean> secondRequest;
        try (BuildMemoryBudgetManager.CompilationLease firstRequest =
                     BuildMemoryBudgetManager.acquireR8Compilation()) {
            secondRequest = executor.submit(() -> {
                secondRequestStarted.countDown();
                try (BuildMemoryBudgetManager.CompilationLease ignored =
                             BuildMemoryBudgetManager.acquireR8Compilation()) {
                    secondRequestAcquired.countDown();
                    return true;
                }
            });
            assertTrue(secondRequestStarted.await(5, TimeUnit.SECONDS));
            assertFalse(secondRequestAcquired.await(250, TimeUnit.MILLISECONDS));
        } finally {
            executor.shutdown();
        }
        try {
            assertTrue(secondRequest.get(5, TimeUnit.SECONDS));
            assertEquals(0, secondRequestAcquired.getCount());
        } finally {
            executor.shutdownNow();
        }
    }
}