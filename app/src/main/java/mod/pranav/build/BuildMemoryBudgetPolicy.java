package mod.pranav.build;

public final class BuildMemoryBudgetPolicy {
    private static final long MIB = 1024L * 1024L;
    private static final long MIN_SYSTEM_RESERVE = 384L * MIB;
    private static final long HIGH_PRESSURE_RESERVE = 512L * MIB;
    private static final long MIN_OUTSIDE_HEAP_ESTIMATE = 64L * MIB;
    private static final long MIN_RUNNABLE_HEAP = 256L * MIB;
    private static final long SINGLE_WORKER_HEAP = 384L * MIB;
    private static final long TWO_WORKER_HEAP = 768L * MIB;
    private static final long MAX_32_BIT_HEAP = 512L * MIB;

    public enum Pressure {
        NORMAL,
        MODERATE,
        HIGH
    }

    public enum LimitingFactor {
        PHYSICAL_MEMORY,
        RUNTIME_HEAP,
        ADDRESS_SPACE,
        BOTH
    }

    public static final class Input {
        public final long totalMemoryBytes;
        public final long availableMemoryBytes;
        public final boolean lowMemory;
        public final long lowMemoryThresholdBytes;
        public final long runtimeHeapLimitBytes;
        public final long outsideHeapEstimateBytes;
        public final boolean is64Bit;
        public final int availableProcessors;

        public Input(long totalMemoryBytes, long availableMemoryBytes, boolean lowMemory,
                long lowMemoryThresholdBytes, long runtimeHeapLimitBytes,
                long outsideHeapEstimateBytes, boolean is64Bit, int availableProcessors) {
            this.totalMemoryBytes = Math.max(0, totalMemoryBytes);
            this.availableMemoryBytes = Math.max(0, availableMemoryBytes);
            this.lowMemory = lowMemory;
            this.lowMemoryThresholdBytes = Math.max(0, lowMemoryThresholdBytes);
            this.runtimeHeapLimitBytes = Math.max(0, runtimeHeapLimitBytes);
            this.outsideHeapEstimateBytes = Math.max(0, outsideHeapEstimateBytes);
            this.is64Bit = is64Bit;
            this.availableProcessors = Math.max(1, availableProcessors);
        }
    }

    public static final class Budget {
        public final Pressure pressure;
        public final LimitingFactor limitingFactor;
        public final long totalMemoryBytes;
        public final long availableMemoryBytes;
        public final long systemReserveBytes;
        public final long outsideHeapEstimateBytes;
        public final long physicalHeapBudgetBytes;
        public final long runtimeHeapLimitBytes;
        public final long addressSpaceLimitBytes;
        public final long recommendedHeapCeilingBytes;
        public final int recommendedWorkers;
        public final boolean mayStartCompilation;

        private Budget(Pressure pressure, LimitingFactor limitingFactor, Input input,
                long systemReserveBytes, long outsideHeapEstimateBytes,
                long physicalHeapBudgetBytes, long addressSpaceLimitBytes,
                long recommendedHeapCeilingBytes, int recommendedWorkers,
                boolean mayStartCompilation) {
            this.pressure = pressure;
            this.limitingFactor = limitingFactor;
            this.totalMemoryBytes = input.totalMemoryBytes;
            this.availableMemoryBytes = input.availableMemoryBytes;
            this.systemReserveBytes = systemReserveBytes;
            this.outsideHeapEstimateBytes = outsideHeapEstimateBytes;
            this.physicalHeapBudgetBytes = physicalHeapBudgetBytes;
            this.runtimeHeapLimitBytes = input.runtimeHeapLimitBytes;
            this.addressSpaceLimitBytes = addressSpaceLimitBytes;
            this.recommendedHeapCeilingBytes = recommendedHeapCeilingBytes;
            this.recommendedWorkers = recommendedWorkers;
            this.mayStartCompilation = mayStartCompilation;
        }
    }

    private BuildMemoryBudgetPolicy() {
    }

    public static Budget calculate(Input input) {
        long tenPercentOfTotal = input.totalMemoryBytes / 10;
        long highPressureThreshold = Math.max(512L * MIB, tenPercentOfTotal);
        boolean highPressure = input.lowMemory
                || (input.lowMemoryThresholdBytes > 0
                && input.availableMemoryBytes <= input.lowMemoryThresholdBytes)
                || input.availableMemoryBytes <= highPressureThreshold;
        boolean moderatePressure = !highPressure
                && input.availableMemoryBytes < input.totalMemoryBytes / 5;
        Pressure pressure = highPressure ? Pressure.HIGH
                : moderatePressure ? Pressure.MODERATE : Pressure.NORMAL;

        long reserveFraction = input.totalMemoryBytes * (highPressure ? 15 : 12) / 100;
        long systemReserve = Math.max(highPressure ? HIGH_PRESSURE_RESERVE : MIN_SYSTEM_RESERVE,
                reserveFraction);
        long outsideHeapEstimate = input.outsideHeapEstimateBytes > 0
                ? input.outsideHeapEstimateBytes
                : Math.max(MIN_OUTSIDE_HEAP_ESTIMATE, input.totalMemoryBytes * 8 / 100);
        long availableAfterReserve = Math.max(0,
                input.availableMemoryBytes - Math.min(input.availableMemoryBytes, systemReserve));
        long physicalHeapBudget = Math.max(0,
                availableAfterReserve - Math.min(availableAfterReserve, outsideHeapEstimate));
        long addressSpaceLimit = input.is64Bit ? Long.MAX_VALUE : MAX_32_BIT_HEAP;
        long runtimeAndAddressLimit = Math.min(input.runtimeHeapLimitBytes, addressSpaceLimit);
        long recommendedHeap = Math.min(physicalHeapBudget, runtimeAndAddressLimit);

        LimitingFactor limitingFactor;
        if (physicalHeapBudget == runtimeAndAddressLimit) {
            limitingFactor = LimitingFactor.BOTH;
        } else if (physicalHeapBudget < runtimeAndAddressLimit) {
            limitingFactor = LimitingFactor.PHYSICAL_MEMORY;
        } else if (!input.is64Bit && addressSpaceLimit <= input.runtimeHeapLimitBytes) {
            limitingFactor = LimitingFactor.ADDRESS_SPACE;
        } else {
            limitingFactor = LimitingFactor.RUNTIME_HEAP;
        }

        int recommendedWorkers;
        if (pressure != Pressure.NORMAL || recommendedHeap < SINGLE_WORKER_HEAP) {
            recommendedWorkers = 1;
        } else if (recommendedHeap < TWO_WORKER_HEAP) {
            recommendedWorkers = Math.min(2, input.availableProcessors);
        } else {
            recommendedWorkers = Math.min(4, input.availableProcessors);
        }
        boolean mayStartCompilation = pressure != Pressure.HIGH
                && recommendedHeap >= MIN_RUNNABLE_HEAP;
        return new Budget(pressure, limitingFactor, input, systemReserve, outsideHeapEstimate,
                physicalHeapBudget, addressSpaceLimit, recommendedHeap, recommendedWorkers,
                mayStartCompilation);
    }
}