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

final class HotSpotDiagnosticRunner {
    private static final long PROCESS_TIMEOUT_MINUTES = 20;
    private static final Pattern MAX_HEAP_PATTERN = Pattern.compile("MaxHeapSize=(\\d+)");

    interface Listener {
        void onProgress(String message);

        void onCompleted(HotSpotRunResult result);
    }

    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicReference<Process> activeProcess = new AtomicReference<>();
    private final AtomicLong activeChildPid = new AtomicLong(-1);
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
        long childPid = activeChildPid.getAndSet(-1);
        if (childPid > 0) android.os.Process.killProcess((int) childPid);
        Process process = activeProcess.get();
        if (process != null && process.isAlive()) process.destroy();
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        cancel();
        executor.shutdownNow();
    }

    private HotSpotRunResult compile(int heapMiB, int classCount, Listener listener)
            throws IOException, InterruptedException {
        HotSpotRuntimeInstaller installer = new HotSpotRuntimeInstaller(context);
        listener.onProgress("Checking pinned runtime and unpacking if needed");
        HotSpotRuntimeInstaller.RuntimeFiles runtime = installer.prepare();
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

        List<String> javaCommand = new ArrayList<>();
        javaCommand.add(runtime.javaBinary.getAbsolutePath());
        javaCommand.add("-Xmx" + heapMiB + "m");
        javaCommand.add("-XX:+PrintCommandLineFlags");
        javaCommand.add("-Xlog:gc");
        javaCommand.add("-cp");
        javaCommand.add(runtime.r8Jar.getAbsolutePath());
        javaCommand.add("com.android.tools.r8.R8");
        javaCommand.add("--release");
        javaCommand.add("--min-api");
        javaCommand.add("26");
        javaCommand.add("--thread-count");
        javaCommand.add("4");
        javaCommand.add("--lib");
        javaCommand.add(runtime.libraryJar.getAbsolutePath());
        javaCommand.add("--pg-conf");
        javaCommand.add(keepRules.getAbsolutePath());
        javaCommand.add("--output");
        javaCommand.add(dexDirectory.getAbsolutePath());
        javaCommand.add(programJar.getAbsolutePath());

        File processLog = new File(runDirectory, "r8-process.log");
        File pidFile = new File(runDirectory, "r8-process.pid");
        String shellScript = "pid_file=\"$1\"; output_file=\"$2\"; shift 2; child=; "
                + "trap 'if [ -n \"$child\" ]; then kill \"$child\" 2>/dev/null; fi' EXIT TERM INT; "
                + "\"$@\" >\"$output_file\" 2>&1 & child=$!; "
                + "printf '%s\\n' \"$child\" >\"$pid_file\"; "
                + "wait \"$child\"; status=$?; child=; exit \"$status\"";
        List<String> launcherCommand = new ArrayList<>();
        launcherCommand.add("/system/bin/sh");
        launcherCommand.add("-c");
        launcherCommand.add(shellScript);
        launcherCommand.add("hotspot-diagnostic");
        launcherCommand.add(pidFile.getAbsolutePath());
        launcherCommand.add(processLog.getAbsolutePath());
        launcherCommand.addAll(javaCommand);

        ProcessBuilder processBuilder = new ProcessBuilder(launcherCommand);
        processBuilder.directory(runDirectory);
        processBuilder.redirectOutput(new File(runDirectory, "launcher.log"));
        String oldLibraryPath = processBuilder.environment().get("LD_LIBRARY_PATH");
        String libraryPath = runtime.jdkHome.getAbsolutePath() + "/lib:"
                + runtime.jdkHome.getAbsolutePath() + "/lib/server:"
                + runtime.jdkHome.getAbsolutePath() + "/lib/jli";
        if (oldLibraryPath != null && !oldLibraryPath.isEmpty()) {
            libraryPath += ":" + oldLibraryPath;
        }
        processBuilder.environment().put("LD_LIBRARY_PATH", libraryPath);
        processBuilder.environment().put("JAVA_HOME", runtime.jdkHome.getAbsolutePath());
        processBuilder.environment().put("PREFIX", runtime.prefix.getAbsolutePath());
        processBuilder.environment().put("TERMUX_PREFIX", runtime.prefix.getAbsolutePath());

        long startMillis = System.currentTimeMillis();
        Process process = processBuilder.start();
        activeProcess.set(process);
        long pidDeadline = System.currentTimeMillis() + 10000;
        while (!pidFile.isFile() && process.isAlive()
                && System.currentTimeMillis() < pidDeadline
                && !cancellationRequested.get()) Thread.sleep(25);
        if (!pidFile.isFile()) {
            process.destroy();
            process.waitFor(2, TimeUnit.SECONDS);
            if (process.isAlive()) process.destroyForcibly();
            activeProcess.compareAndSet(process, null);
            if (cancellationRequested.get()) {
                return new HotSpotRunResult("CANCELLED", -1, -1, true, -1, -1, -1,
                        System.currentTimeMillis() - startMillis, 0, null,
                        "Cancelled before HotSpot reported its PID");
            }
            throw new IOException("HotSpot child process did not report its PID");
        }
        long pid = Long.parseLong(new String(java.nio.file.Files.readAllBytes(pidFile.toPath()),
                StandardCharsets.UTF_8).trim());
        activeChildPid.set(pid);
        if (cancellationRequested.get()) cancel();
        listener.onProgress("Started OpenJDK child pid=" + pid + " heap=" + heapMiB + " MiB");
        AtomicLong peakPssKb = new AtomicLong(-1);
        AtomicLong peakRssKb = new AtomicLong(-1);
        AtomicBoolean sample = new AtomicBoolean(true);
        Thread sampler = new Thread(() -> sampleProcess(pid, peakPssKb, peakRssKb, sample, listener),
                "hotspot-memory-sampler");
        sampler.start();

        int exitCode;
        boolean finished;
        boolean childExited;
        try {
            finished = process.waitFor(PROCESS_TIMEOUT_MINUTES, TimeUnit.MINUTES);
            if (!finished) {
                long childPid = activeChildPid.getAndSet(-1);
                if (childPid > 0) android.os.Process.killProcess((int) childPid);
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor();
                }
            }
            exitCode = process.exitValue();
            childExited = !process.isAlive();
        } catch (InterruptedException error) {
            long childPid = activeChildPid.getAndSet(-1);
            if (childPid > 0) android.os.Process.killProcess((int) childPid);
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException ignored) {
                process.destroyForcibly();
            }
            Thread.currentThread().interrupt();
            throw error;
        } finally {
            sample.set(false);
            sampler.interrupt();
            sampler.join(2000);
            activeChildPid.set(-1);
            activeProcess.compareAndSet(process, null);
        }

        StringBuilder output = new StringBuilder();
        long maximumHeapBytes = -1;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(processLog), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                appendOutput(output, line);
                Matcher matcher = MAX_HEAP_PATTERN.matcher(line);
                if (matcher.find()) maximumHeapBytes = Long.parseLong(matcher.group(1));
                if (line.contains("OutOfMemoryError") || line.contains("Exception")
                        || line.contains("MaxHeapSize")) listener.onProgress(line);
            }
        }
        File[] dexFiles = dexDirectory.listFiles(file ->
                file.isFile() && file.getName().matches("classes[0-9]*\\.dex"));
        int dexFileCount = dexFiles == null ? 0 : dexFiles.length;
        File dexFile = new File(dexDirectory, "classes.dex");
        if (!dexFile.isFile() && dexFileCount > 0) dexFile = dexFiles[0];
        String combinedOutput = output.toString();
        String status = cancellationRequested.get() ? "CANCELLED"
                : !finished ? "TIMEOUT"
                : exitCode == 0 && dexFileCount > 0 ? "SUCCESS"
                : combinedOutput.contains("OutOfMemoryError") ? "OUT_OF_MEMORY"
                : exitCode == 137 ? "PROCESS_KILLED" : "R8_FAILURE";
        long peak = peakPssKb.get();
        long peakRss = peakRssKb.get();
        listener.onProgress("Finished child pid=" + pid + " status=" + status
                + " peakPssKb=" + peak + " peakRssKb=" + peakRss
                + " dexFiles=" + dexFileCount);
        return new HotSpotRunResult(status, exitCode, pid, childExited, maximumHeapBytes, peak,
                peakRss, System.currentTimeMillis() - startMillis, dexFileCount, dexFile,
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