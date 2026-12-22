package pro.sketchware.hotspotdiagnostic;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Debug;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mod.pranav.hotspot.HotSpotProcessRunner;

final class HotSpotDiagnosticRunner {
    private static final long PROCESS_TIMEOUT_MINUTES = 20;
    private static final Pattern MAX_HEAP_PATTERN = Pattern.compile("MaxHeapSize=(\\d+)");

    interface Listener {
        void onProgress(String message);

        void onCompleted(HotSpotRunResult result);
    }

    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicReference<HotSpotProcessRunner> activeRunner = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();

    HotSpotDiagnosticRunner(Context context) {
        this.context = context.getApplicationContext();
    }

    void run(int heapMiB, int classCount, Listener listener) {
        if (closed.get()) throw new IllegalStateException("Diagnostic runner is closed");
        cancellationRequested.set(false);
        executor.execute(() -> {
            HotSpotRunResult result;
            try {
                result = compile(heapMiB, classCount, listener);
            } catch (Throwable error) {
                result = cancellationRequested.get()
                        ? new HotSpotRunResult("CANCELLED", -1, -1, true, -1, -1, -1, 0, 0,
                                null, error.toString())
                        : new HotSpotRunResult("APP_FAILURE", -1, -1, false, -1, -1, -1, 0, 0,
                                null, error.toString());
            }
            listener.onCompleted(result);
        });
    }

    void cancel() {
        cancellationRequested.set(true);
        HotSpotProcessRunner runner = activeRunner.get();
        if (runner != null) runner.cancel();
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        cancel();
        executor.shutdownNow();
    }

    private HotSpotRunResult compile(int heapMiB, int classCount, Listener listener)
            throws IOException, InterruptedException {
        pro.sketchware.hotspotdiagnostic.HotSpotRuntimeInstaller installer =
                new pro.sketchware.hotspotdiagnostic.HotSpotRuntimeInstaller(context);
        listener.onProgress("Checking pinned runtime and unpacking if needed");
        mod.pranav.hotspot.HotSpotRuntimeInstaller.RuntimeFiles runtime = installer.prepare();
        if (cancellationRequested.get()) {
            return new HotSpotRunResult("CANCELLED", -1, -1, true, -1, -1, -1, 0, 0,
                    null, "Cancelled before starting HotSpot");
        }
        File programJar = installer.copyProgramFixture(runtime, classCount);
        File runDirectory = new File(runtime.workspace, "runs/" + UUID.randomUUID());
        if (!runDirectory.mkdirs()) throw new IOException("Could not create compiler output directory");
        File keepRules = new File(runDirectory, "keep.pro");
        try (FileOutputStream output = new FileOutputStream(keepRules)) {
            output.write("-keep class bench.C000000 { public static void run(); }\n"
                    .getBytes(StandardCharsets.UTF_8));
        }
        File dexDirectory = new File(runDirectory, "dex");
        if (!dexDirectory.mkdirs()) throw new IOException("Could not create DEX output directory");

        AtomicLong peakPssKb = new AtomicLong(-1);
        AtomicLong peakRssKb = new AtomicLong(-1);
        AtomicBoolean sample = new AtomicBoolean(true);
        AtomicReference<Thread> sampler = new AtomicReference<>();
        List<String> javaArguments = new ArrayList<>();
        javaArguments.add("-Xmx" + heapMiB + "m");
        javaArguments.add("-XX:+PrintCommandLineFlags");
        javaArguments.add("-Xlog:gc");
        javaArguments.add("-cp");
        javaArguments.add(runtime.r8Jar.getAbsolutePath());
        javaArguments.add("com.android.tools.r8.R8");
        javaArguments.add("--release");
        javaArguments.add("--min-api");
        javaArguments.add("26");
        javaArguments.add("--thread-count");
        javaArguments.add("4");
        javaArguments.add("--lib");
        javaArguments.add(installer.copyLibraryFixture(runtime).getAbsolutePath());
        javaArguments.add("--pg-conf");
        javaArguments.add(keepRules.getAbsolutePath());
        javaArguments.add("--output");
        javaArguments.add(dexDirectory.getAbsolutePath());
        javaArguments.add(programJar.getAbsolutePath());

        HotSpotProcessRunner runner = new HotSpotProcessRunner();
        activeRunner.set(runner);
        if (cancellationRequested.get()) runner.cancel();
        HotSpotProcessRunner.Result processResult;
        try {
            processResult = runner.run(runtime, javaArguments, runDirectory,
                    PROCESS_TIMEOUT_MINUTES, new HotSpotProcessRunner.Listener() {
                        @Override
                        public void onProgress(String message) {
                            listener.onProgress(message);
                        }

                        @Override
                        public void onChildStarted(long pid) {
                            listener.onProgress("Started OpenJDK child pid=" + pid
                                    + " heap=" + heapMiB + " MiB");
                            Thread memorySampler = new Thread(() -> sampleProcess(pid, peakPssKb,
                                    peakRssKb, sample, listener), "hotspot-memory-sampler");
                            sampler.set(memorySampler);
                            memorySampler.start();
                        }
                    });
        } finally {
            activeRunner.compareAndSet(runner, null);
            sample.set(false);
            Thread memorySampler = sampler.get();
            if (memorySampler != null) {
                memorySampler.interrupt();
                memorySampler.join(2000);
            }
        }

        String combinedOutput = processResult.output;
        long maximumHeapBytes = -1;
        Matcher matcher = MAX_HEAP_PATTERN.matcher(combinedOutput);
        if (matcher.find()) maximumHeapBytes = Long.parseLong(matcher.group(1));
        for (String line : combinedOutput.split("\\R")) {
            if (line.contains("OutOfMemoryError") || line.contains("Exception")
                    || line.contains("MaxHeapSize")) listener.onProgress(line);
        }
        File[] dexFiles = dexDirectory.listFiles(file ->
                file.isFile() && file.getName().matches("classes[0-9]*\\.dex"));
        int dexFileCount = dexFiles == null ? 0 : dexFiles.length;
        File dexFile = new File(dexDirectory, "classes.dex");
        if (!dexFile.isFile() && dexFileCount > 0) dexFile = dexFiles[0];
        String status = cancellationRequested.get() ? "CANCELLED"
                : processResult.cancelled ? "CANCELLED"
                : processResult.exitCode == 0 && dexFileCount > 0 ? "SUCCESS"
                : combinedOutput.contains("OutOfMemoryError") ? "OUT_OF_MEMORY"
                : processResult.exitCode == 137 ? "PROCESS_KILLED" : "R8_FAILURE";
        long peak = peakPssKb.get();
        long peakRss = peakRssKb.get();
        listener.onProgress("Finished child pid=" + processResult.processId + " status=" + status
                + " peakPssKb=" + peak + " peakRssKb=" + peakRss
                + " dexFiles=" + dexFileCount);
        return new HotSpotRunResult(status, processResult.exitCode, processResult.processId,
                processResult.childExited, maximumHeapBytes, peak,
                peakRss, processResult.elapsedMillis, dexFileCount, dexFile,
                combinedOutput);
    }

    private void sampleProcess(long pid, AtomicLong peakPssKb, AtomicLong peakRssKb,
            AtomicBoolean sample, Listener listener) {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        int processId = (int) pid;
        long nextProgressTime = 0;
        while (sample.get()) {
            try {
                long pss = readPssKb(activityManager, processId);
                if (pss >= 0) peakPssKb.accumulateAndGet(pss, Math::max);
                long rss = readRssKb(processId);
                if (rss >= 0) peakRssKb.accumulateAndGet(rss, Math::max);
                long now = System.currentTimeMillis();
                if (now >= nextProgressTime && (pss > 0 || rss > 0)) {
                    listener.onProgress("HotSpot child pid=" + processId + " PSS=" + pss
                            + " KiB RSS=" + rss + " KiB");
                    nextProgressTime = now + 1000;
                }
                Thread.sleep(100);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static long readPssKb(ActivityManager activityManager, int processId) {
        if (activityManager == null) return -1;
        try {
            Debug.MemoryInfo[] memory = activityManager.getProcessMemoryInfo(
                    new int[]{processId});
            return memory == null || memory.length == 0 ? -1 : memory[0].getTotalPss();
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    private static long readRssKb(int processId) {
        try (BufferedReader status = new BufferedReader(
                new FileReader("/proc/" + processId + "/status"))) {
            String line;
            while ((line = status.readLine()) != null) {
                if (!line.startsWith("VmRSS:")) continue;
                String[] fields = line.trim().split("\\s+");
                return Long.parseLong(fields[1]);
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return -1;
    }

    private static void appendOutput(StringBuilder output, String line) {
        if (output.length() > 64 * 1024) output.delete(0, output.length() - 32 * 1024);
        output.append(line).append('\n');
    }
}