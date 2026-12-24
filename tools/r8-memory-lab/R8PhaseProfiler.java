package com.android.tools.r8;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** Optional source-build-only phase metrics for investigating R8 heap behavior. */
public final class R8PhaseProfiler {
    private static final boolean ENABLED = Boolean.getBoolean("r8.phase.profile");
    private static final Path PROC_STATUS = Paths.get("/proc/self/status");
    private static final List<GarbageCollectorMXBean> GC_BEANS = ENABLED
            ? new ArrayList<>(ManagementFactory.getGarbageCollectorMXBeans())
            : Collections.emptyList();
    private static final List<PhaseState> ACTIVE_PHASES = ENABLED
            ? new ArrayList<>()
            : Collections.emptyList();
    private static final Path PROFILE_DIR = ENABLED
            ? Paths.get(requiredProperty("r8.phase.profile.dir"))
            : null;
    private static final Path CSV = ENABLED ? PROFILE_DIR.resolve("phase-metrics.csv") : null;
    private static volatile boolean samplerStarted;

    static {
        if (ENABLED) {
            try {
                Files.createDirectories(PROFILE_DIR);
                if (Files.exists(CSV)) {
                    throw new IllegalStateException("Refusing to overwrite " + CSV);
                }
                Files.writeString(
                        CSV,
                        "phase,duration_ns,used_heap_start_bytes,used_heap_end_bytes,"
                                + "peak_observed_heap_bytes,rss_start_bytes,rss_end_bytes,"
                                + "peak_observed_rss_bytes,gc_count_delta,gc_time_ms_delta,"
                                + "program_classes,heap_dump\n",
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW);
            } catch (IOException e) {
                throw new IllegalStateException("Could not initialize R8 phase profile", e);
            }
        }
    }

    private R8PhaseProfiler() {
    }

    public static void begin(String phase) {
        if (!ENABLED) {
            return;
        }
        ensureSampler();
        Snapshot start = snapshot();
        PhaseEvent event = new PhaseEvent();
        event.phase = phase;
        event.usedHeapStartBytes = start.usedHeapBytes;
        event.rssStartBytes = start.rssBytes;
        event.begin();
        synchronized (ACTIVE_PHASES) {
            ACTIVE_PHASES.add(new PhaseState(phase, start, event, System.nanoTime()));
        }
    }

    public static void end(String phase, long programClasses) {
        if (!ENABLED) {
            return;
        }
        PhaseState state = null;
        synchronized (ACTIVE_PHASES) {
            for (int i = ACTIVE_PHASES.size() - 1; i >= 0; i--) {
                if (ACTIVE_PHASES.get(i).phase.equals(phase)) {
                    state = ACTIVE_PHASES.remove(i);
                    break;
                }
            }
        }
        if (state == null) {
            throw new IllegalStateException("No matching R8 phase start: " + phase);
        }

        long phaseEndNanos = System.nanoTime();
        Snapshot end = snapshot();
        state.observe(end);
        long durationNanos = phaseEndNanos - state.startNanos;
        PhaseEvent event = state.event;
        event.durationNanos = durationNanos;
        event.usedHeapEndBytes = end.usedHeapBytes;
        event.peakObservedHeapBytes = state.peakHeapBytes;
        event.rssEndBytes = end.rssBytes;
        event.peakObservedRssBytes = state.peakRssBytes;
        event.gcCountDelta = delta(state.start.gcCount, end.gcCount);
        event.gcTimeDeltaMillis = delta(state.start.gcTimeMillis, end.gcTimeMillis);
        event.programClasses = programClasses;
        event.end();
        String heapDump = dumpIfRequested(phase);
        event.heapDump = heapDump;
        event.commit();

        String row = String.join(",",
                phase,
                Long.toString(durationNanos),
                Long.toString(state.start.usedHeapBytes),
                Long.toString(end.usedHeapBytes),
                Long.toString(state.peakHeapBytes),
                Long.toString(state.start.rssBytes),
                Long.toString(end.rssBytes),
                Long.toString(state.peakRssBytes),
                Long.toString(delta(state.start.gcCount, end.gcCount)),
                Long.toString(delta(state.start.gcTimeMillis, end.gcTimeMillis)),
                Long.toString(programClasses),
                heapDump) + "\n";
        try {
            Files.writeString(CSV, row, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("Could not write R8 phase profile", e);
        }
    }

    private static void ensureSampler() {
        synchronized (R8PhaseProfiler.class) {
            if (samplerStarted) {
                return;
            }
            samplerStarted = true;
            Thread sampler = new Thread(() -> {
                while (true) {
                    Snapshot sample = snapshot();
                    synchronized (ACTIVE_PHASES) {
                        for (PhaseState phase : ACTIVE_PHASES) {
                            phase.observe(sample);
                        }
                    }
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }, "r8-phase-memory-sampler");
            sampler.setDaemon(true);
            sampler.start();
        }
    }

    private static Snapshot snapshot() {
        Runtime runtime = Runtime.getRuntime();
        long usedHeap = runtime.totalMemory() - runtime.freeMemory();
        long gcCount = 0;
        long gcTimeMillis = 0;
        for (GarbageCollectorMXBean bean : GC_BEANS) {
            long count = bean.getCollectionCount();
            long time = bean.getCollectionTime();
            if (count >= 0) {
                gcCount += count;
            }
            if (time >= 0) {
                gcTimeMillis += time;
            }
        }
        return new Snapshot(usedHeap, readRssBytes(), gcCount, gcTimeMillis);
    }

    private static long readRssBytes() {
        try {
            String status = Files.readString(PROC_STATUS, StandardCharsets.US_ASCII);
            int start = status.indexOf("VmRSS:");
            if (start < 0) {
                return -1;
            }
            start += "VmRSS:".length();
            int end = status.indexOf("kB", start);
            if (end < 0) {
                return -1;
            }
            return Long.parseLong(status.substring(start, end).trim()) * 1024L;
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    private static String dumpIfRequested(String phase) {
        String requestedPhase = System.getProperty("r8.phase.dump.phase", "");
        if (!phase.equals(requestedPhase)) {
            return "";
        }
        String configuredPath = System.getProperty("r8.phase.dump.path", "");
        try {
            if (configuredPath.isEmpty()) {
                throw new IllegalStateException("Missing system property: r8.phase.dump.path");
            }
            Path dumpPath = Paths.get(configuredPath).toAbsolutePath();
            if (Files.exists(dumpPath)) {
                throw new IllegalStateException("Refusing to overwrite heap dump " + dumpPath);
            }
            Path parent = dumpPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            HotSpotDiagnosticMXBean bean = ManagementFactory.getPlatformMXBean(
                    HotSpotDiagnosticMXBean.class);
            if (bean == null) {
                throw new IllegalStateException("HotSpotDiagnosticMXBean is unavailable");
            }
            bean.dumpHeap(dumpPath.toString(), true);
            System.out.println("R8_PHASE_HPROF=" + phase + ",live=true,path=" + dumpPath);
            return dumpPath.toString();
        } catch (IOException | RuntimeException e) {
            System.err.println("R8_PHASE_HPROF_FAILED=" + phase + ",path=" + configuredPath
                    + ",cause=" + e);
            return "FAILED";
        }
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("Missing system property: " + name);
        }
        return value;
    }

    private static long delta(long start, long end) {
        return start < 0 || end < 0 ? -1 : Math.max(0, end - start);
    }

    private static final class Snapshot {
        private final long usedHeapBytes;
        private final long rssBytes;
        private final long gcCount;
        private final long gcTimeMillis;

        private Snapshot(long usedHeapBytes, long rssBytes,
                long gcCount, long gcTimeMillis) {
            this.usedHeapBytes = usedHeapBytes;
            this.rssBytes = rssBytes;
            this.gcCount = gcCount;
            this.gcTimeMillis = gcTimeMillis;
        }
    }

    private static final class PhaseState {
        private final String phase;
        private final Snapshot start;
        private final PhaseEvent event;
        private final long startNanos;
        private long peakHeapBytes;
        private long peakRssBytes;

        private PhaseState(String phase, Snapshot start, PhaseEvent event, long startNanos) {
            this.phase = phase;
            this.start = start;
            this.event = event;
            this.startNanos = startNanos;
            peakHeapBytes = start.usedHeapBytes;
            peakRssBytes = start.rssBytes;
        }

        private void observe(Snapshot sample) {
            peakHeapBytes = Math.max(peakHeapBytes, sample.usedHeapBytes);
            if (sample.rssBytes >= 0) {
                peakRssBytes = Math.max(peakRssBytes, sample.rssBytes);
            }
        }
    }

    @Name("com.android.tools.r8.CompilationPhase")
    @Label("R8 compilation phase")
    @Category({"R8", "Memory"})
    @StackTrace(false)
    public static final class PhaseEvent extends Event {
        @Label("Phase")
        public String phase;
        @Label("Duration in nanoseconds")
        public long durationNanos;
        @Label("Heap used at phase start")
        public long usedHeapStartBytes;
        @Label("Heap used at phase end")
        public long usedHeapEndBytes;
        @Label("Peak observed heap used")
        public long peakObservedHeapBytes;
        @Label("RSS at phase start")
        public long rssStartBytes;
        @Label("RSS at phase end")
        public long rssEndBytes;
        @Label("Peak observed RSS")
        public long peakObservedRssBytes;
        @Label("GC collection count delta")
        public long gcCountDelta;
        @Label("GC collection time delta in milliseconds")
        public long gcTimeDeltaMillis;
        @Label("Program classes at phase end")
        public long programClasses;
        @Label("Heap dump path")
        public String heapDump;
    }
}