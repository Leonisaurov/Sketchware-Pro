import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.OutputMode;
import com.android.tools.r8.R8;
import com.android.tools.r8.R8Command;
import com.sun.management.HotSpotDiagnosticMXBean;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** Runs pinned R8 and dumps the post-GC host heap for offline dominator analysis. */
public final class R8HeapDumpHarness {
    private R8HeapDumpHarness() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 8) {
            throw new IllegalArgumentException("expected: <min-api> <workers> <library.jar> "
                    + "<rules.pro> <dex-output> <mapping.txt> <heap.hprof> <program.jar>...");
        }

        int minApi = Integer.parseInt(args[0]);
        int workers = Integer.parseInt(args[1]);
        Path library = Paths.get(args[2]);
        Path rules = Paths.get(args[3]);
        Path output = Paths.get(args[4]);
        Path mapping = Paths.get(args[5]);
        Path heapDump = Paths.get(args[6]);
        List<Path> programFiles = new ArrayList<>();
        for (int i = 7; i < args.length; i++) {
            programFiles.add(Paths.get(args[i]));
        }

        Files.createDirectories(output);
        if (Files.exists(heapDump)) {
            throw new IllegalArgumentException("refusing to overwrite heap dump: " + heapDump);
        }

        long startMillis = System.currentTimeMillis();
        long liveDumpDelayMillis = Long.getLong("r8.heapdump.delay.ms", 0L);
        if (liveDumpDelayMillis > 0) {
            runR8WithLiveDump(minApi, workers, library, rules, output, mapping, programFiles,
                    heapDump, liveDumpDelayMillis);
        } else {
            runR8(minApi, workers, library, rules, output, mapping, programFiles);
            System.gc();
            System.gc();
            dumpHeap(heapDump);
        }
        Runtime runtime = Runtime.getRuntime();
        long usedHeapBytes = runtime.totalMemory() - runtime.freeMemory();
        long dexCount;
        try (Stream<Path> files = Files.list(output)) {
            dexCount = files.filter(path -> path.getFileName().toString().endsWith(".dex")).count();
        }
        System.out.println("R8 completed; workers=" + workers + " dexFiles=" + dexCount
                + " elapsedMs=" + (System.currentTimeMillis() - startMillis)
                + " postGcHeapUsedBytes=" + usedHeapBytes
                + " heapMaxBytes=" + runtime.maxMemory()
                + " heapDump=" + heapDump.toAbsolutePath());
    }

    private static void runR8WithLiveDump(int minApi, int workers, Path library, Path rules,
            Path output, Path mapping, List<Path> programFiles, Path heapDump,
            long delayMillis) throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread compilerThread = new Thread(() -> {
            try {
                runR8(minApi, workers, library, rules, output, mapping, programFiles);
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                completed.countDown();
            }
        }, "r8-compilation");
        compilerThread.start();
        if (completed.await(delayMillis, TimeUnit.MILLISECONDS)) {
            rethrow(failure.get());
            throw new IllegalStateException("R8 completed before the live dump delay elapsed");
        }
        if (!compilerThread.isAlive()) {
            compilerThread.join();
            rethrow(failure.get());
            throw new IllegalStateException("R8 completed before the live heap could be captured");
        }
        dumpHeap(heapDump);
        compilerThread.join();
        rethrow(failure.get());
    }

    private static void rethrow(Throwable failure) throws Exception {
        if (failure == null) return;
        if (failure instanceof Exception) throw (Exception) failure;
        if (failure instanceof Error) throw (Error) failure;
        throw new RuntimeException(failure);
    }

    private static void dumpHeap(Path heapDump) throws Exception {
        HotSpotDiagnosticMXBean diagnosticBean = ManagementFactory.getPlatformMXBean(
                HotSpotDiagnosticMXBean.class);
        if (diagnosticBean == null) {
            throw new IllegalStateException("HotSpotDiagnosticMXBean is unavailable");
        }
        diagnosticBean.dumpHeap(heapDump.toAbsolutePath().toString(), true);
    }

    private static void runR8(int minApi, int workers, Path library, Path rules,
            Path output, Path mapping, List<Path> programFiles) throws Exception {
        R8Command command = R8Command.builder()
                .addProgramFiles(programFiles)
                .addProguardConfigurationFiles(List.of(rules))
                .setProguardMapOutputPath(mapping)
                .setMinApiLevel(minApi)
                .addLibraryFiles(List.of(library))
                .setOutput(output, OutputMode.DexIndexed)
                .setMode(CompilationMode.RELEASE)
                .build();

        ExecutorService executor = Executors.newFixedThreadPool(workers);
        try {
            R8.run(command, executor);
            executor.shutdown();
            if (!executor.awaitTermination(10, TimeUnit.MINUTES)) {
                throw new IllegalStateException("R8 worker executor did not terminate");
            }
        } finally {
            executor.shutdownNow();
        }
    }
}