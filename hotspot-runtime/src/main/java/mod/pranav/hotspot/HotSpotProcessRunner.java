package mod.pranav.hotspot;

import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class HotSpotProcessRunner {
    private static final long PID_REPORT_TIMEOUT_MILLIS = 10_000;
    private static final int MAX_LOG_BYTES = 1024 * 1024;

    public interface Listener {
        void onProgress(String message);

        void onChildStarted(long pid);

        default void onChildMemorySample(MemorySample sample) {
        }

        default void onChildMemorySampleCompleted(MemorySample sample,
                long callbackDurationNanos) {
        }

        default void onChildExited(long pid, long startTimeTicks, int exitCode) {
        }
    }

    public static final class MemorySample {
        public final long processId;
        public final long startTimeTicks;
        public final long elapsedNanos;
        public final long rssBytes;
        public final long pssKb;
        public final long availableMemoryBytes;
        public final long sampleCollectionNanos;
        public final String unavailableReason;

        private MemorySample(long processId, long startTimeTicks, long elapsedNanos,
                long rssBytes, long pssKb, long availableMemoryBytes,
                long sampleCollectionNanos, String unavailableReason) {
            this.processId = processId;
            this.startTimeTicks = startTimeTicks;
            this.elapsedNanos = elapsedNanos;
            this.rssBytes = rssBytes;
            this.pssKb = pssKb;
            this.availableMemoryBytes = availableMemoryBytes;
            this.sampleCollectionNanos = sampleCollectionNanos;
            this.unavailableReason = unavailableReason;
        }
    }

    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final AtomicReference<java.lang.Process> activeProcess = new AtomicReference<>();
    private final AtomicLong activeChildPid = new AtomicLong(-1);
    private final AtomicLong activeChildStartTimeTicks = new AtomicLong(-1);

    public Result run(HotSpotRuntimeInstaller.RuntimeFiles runtime, List<String> javaArguments,
            File workingDirectory, long timeoutMinutes, Listener listener)
            throws IOException, InterruptedException {
        if (cancellationRequested.get()) {
            return new Result(-1, -1, 0, true, true, "Cancelled before HotSpot launch", null);
        }
        if (!workingDirectory.isDirectory() && !workingDirectory.mkdirs()) {
            throw new IOException("Could not create HotSpot working directory");
        }
        File pidFile = new File(workingDirectory, "hotspot-child.pid");
        File outputFile = new File(workingDirectory, "hotspot-process.log");
        File launcherLog = new File(workingDirectory, "hotspot-launcher.log");
        Files.deleteIfExists(pidFile.toPath());
        Files.deleteIfExists(outputFile.toPath());
        Files.deleteIfExists(launcherLog.toPath());

        List<String> command = new ArrayList<>();
        command.add("/system/bin/sh");
        command.add("-c");
        command.add("pid_file=\"$1\"; output_file=\"$2\"; shift 2; child=; "
                + "trap 'if [ -n \"$child\" ]; then kill \"$child\" 2>/dev/null; fi' EXIT TERM INT; "
                + "\"$@\" >\"$output_file\" 2>&1 & child=$!; "
                + "printf '%s\\n' \"$child\" >\"$pid_file\"; "
                + "wait \"$child\"; status=$?; child=; exit \"$status\"");
        command.add("hotspot-runtime");
        command.add(pidFile.getAbsolutePath());
        command.add(outputFile.getAbsolutePath());
        command.add(runtime.javaBinary.getAbsolutePath());
        command.addAll(javaArguments);

        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.directory(workingDirectory);
        processBuilder.redirectOutput(launcherLog);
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
        long startNanos = System.nanoTime();
        java.lang.Process process = processBuilder.start();
        activeProcess.set(process);
        try {
            long pidDeadline = startMillis + PID_REPORT_TIMEOUT_MILLIS;
            while (readPid(pidFile) <= 0 && process.isAlive()
                    && System.currentTimeMillis() < pidDeadline
                    && !cancellationRequested.get()) {
                Thread.sleep(25);
            }
            long childPid = readPid(pidFile);
            if (childPid > 0) {
                activeChildPid.set(childPid);
                long childStartTimeTicks = readProcessStartTimeTicks(childPid);
                activeChildStartTimeTicks.set(childStartTimeTicks);
                notifyProgress(listener, "Started OpenJDK child pid=" + childPid);
                notifyChildStarted(listener, childPid);
                notifyChildMemorySample(listener, sampleChildMemory(childPid,
                        childStartTimeTicks, startNanos, System.nanoTime()));
            } else if (process.isAlive() && !cancellationRequested.get()) {
                stopProcess(process, -1, -1);
                activeProcess.compareAndSet(process, null);
                throw new IOException("HotSpot child process did not report its PID");
            }

            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(timeoutMinutes);
            long nextMemorySampleNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            boolean finished = false;
            while (!finished && System.nanoTime() < deadline) {
                if (cancellationRequested.get()) {
                    stopProcess(process, childPid, activeChildStartTimeTicks.get());
                    finished = true;
                    break;
                }
                finished = process.waitFor(100, TimeUnit.MILLISECONDS);
                long nowNanos = System.nanoTime();
                if (!finished && nowNanos >= nextMemorySampleNanos) {
                    notifyChildMemorySample(listener, sampleChildMemory(childPid,
                            activeChildStartTimeTicks.get(), startNanos, nowNanos));
                    nextMemorySampleNanos = nowNanos + TimeUnit.SECONDS.toNanos(1);
                }
            }
            if (!finished) {
                stopProcess(process, childPid, activeChildStartTimeTicks.get());
                activeProcess.compareAndSet(process, null);
                activeChildPid.compareAndSet(childPid, -1);
                activeChildStartTimeTicks.set(-1);
                throw new IOException("HotSpot process exceeded the " + timeoutMinutes
                        + " minute timeout");
            }
            if (process.isAlive()) {
                stopProcess(process, childPid, activeChildStartTimeTicks.get());
            }
            int exitCode = process.exitValue();
            if (childPid > 0) {
                notifyChildExited(listener, childPid, activeChildStartTimeTicks.get(), exitCode);
            }
            String output = readTail(outputFile);
            if (output.isEmpty() && launcherLog.isFile()) output = readTail(launcherLog);
            long elapsedMillis = System.currentTimeMillis() - startMillis;
            activeProcess.compareAndSet(process, null);
            activeChildPid.compareAndSet(childPid, -1);
            activeChildStartTimeTicks.set(-1);
            notifyProgress(listener, "OpenJDK child exited with code " + exitCode);
            return new Result(exitCode, childPid, elapsedMillis, true,
                    cancellationRequested.get(), output, outputFile);
        } catch (InterruptedException error) {
            stopProcess(process, readPid(pidFile), activeChildStartTimeTicks.get());
            activeProcess.compareAndSet(process, null);
            activeChildPid.set(-1);
            activeChildStartTimeTicks.set(-1);
            Thread.currentThread().interrupt();
            throw error;
        }
    }

    public void cancel() {
        cancellationRequested.set(true);
        stopProcess(activeProcess.get(), activeChildPid.get(),
                activeChildStartTimeTicks.get());
    }

    private static long readPid(File pidFile) {
        if (!pidFile.isFile()) return -1;
        try {
            return Long.parseLong(new String(Files.readAllBytes(pidFile.toPath()),
                    StandardCharsets.UTF_8).trim());
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static long readProcessStartTimeTicks(long pid) {
        try {
            String stat = Files.readString(new File("/proc/" + pid + "/stat").toPath(),
                    StandardCharsets.UTF_8);
            int commandEnd = stat.lastIndexOf(')');
            if (commandEnd < 0 || commandEnd + 1 >= stat.length()) return -1;
            String[] fields = stat.substring(commandEnd + 1).trim().split("\\s+");
            if (fields.length <= 19) return -1;
            return Long.parseLong(fields[19]);
        } catch (Exception ignored) {
            return -1;
        }
    }

    public static boolean isProcessIdentityCurrent(long pid, long expectedStartTimeTicks) {
        return pid > 0 && expectedStartTimeTicks > 0
                && readProcessStartTimeTicks(pid) == expectedStartTimeTicks;
    }

    private static MemorySample sampleChildMemory(long pid, long expectedStartTimeTicks,
            long startedAtNanos, long nowNanos) {
        long sampleStartedNanos = System.nanoTime();
        long elapsedNanos = Math.max(0, nowNanos - startedAtNanos);
        long availableMemoryBytes = readAvailableMemoryBytes();
        if (expectedStartTimeTicks <= 0) {
            return createMemorySample(pid, -1, elapsedNanos, -1, -1,
                    availableMemoryBytes, sampleStartedNanos,
                    "process_identity_unavailable");
        }
        long observedStartTimeTicks = readProcessStartTimeTicks(pid);
        if (observedStartTimeTicks != expectedStartTimeTicks) {
            return createMemorySample(pid, -1, elapsedNanos, -1, -1,
                    availableMemoryBytes, sampleStartedNanos, observedStartTimeTicks > 0
                            ? "pid_reused" : "process_terminated_or_unavailable");
        }

        long rssBytes = readRssBytes(pid);
        long pssKb = readPssKb(pid);
        if (readProcessStartTimeTicks(pid) != expectedStartTimeTicks) {
            return createMemorySample(pid, -1, elapsedNanos, -1, -1,
                    availableMemoryBytes, sampleStartedNanos,
                    "pid_reused_during_sample");
        }
        String unavailableReason = pssKb < 0 ? "pss_unavailable" : null;
        if (rssBytes < 0 && pssKb < 0) unavailableReason = "process_memory_unavailable";
        return createMemorySample(pid, expectedStartTimeTicks, elapsedNanos, rssBytes,
                pssKb, availableMemoryBytes, sampleStartedNanos, unavailableReason);
    }

    private static MemorySample createMemorySample(long pid, long startTimeTicks,
            long elapsedNanos, long rssBytes, long pssKb, long availableMemoryBytes,
            long sampleStartedNanos, String unavailableReason) {
        if (availableMemoryBytes < 0) {
            unavailableReason = unavailableReason == null
                    ? "system_available_memory_unavailable"
                    : unavailableReason + ";system_available_memory_unavailable";
        }
        return new MemorySample(pid, startTimeTicks, elapsedNanos, rssBytes, pssKb,
                availableMemoryBytes, Math.max(0, System.nanoTime() - sampleStartedNanos),
                unavailableReason);
    }

    private static long readRssBytes(long pid) {
        try {
            for (String line : Files.readAllLines(new File("/proc/" + pid + "/status").toPath(),
                    StandardCharsets.UTF_8)) {
                if (!line.startsWith("VmRSS:")) continue;
                String[] fields = line.trim().split("\\s+");
                return Long.parseLong(fields[1]) * 1024L;
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private static long readPssKb(long pid) {
        try {
            for (String line : Files.readAllLines(
                    new File("/proc/" + pid + "/smaps_rollup").toPath(),
                    StandardCharsets.UTF_8)) {
                if (!line.startsWith("Pss:")) continue;
                String[] fields = line.trim().split("\\s+");
                return Long.parseLong(fields[1]);
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private static long readAvailableMemoryBytes() {
        try {
            for (String line : Files.readAllLines(new File("/proc/meminfo").toPath(),
                    StandardCharsets.UTF_8)) {
                if (!line.startsWith("MemAvailable:")) continue;
                String[] fields = line.trim().split("\\s+");
                return Long.parseLong(fields[1]) * 1024L;
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private static void notifyChildMemorySample(Listener listener, MemorySample sample) {
        if (listener == null || sample == null) return;
        long callbackStartedNanos = System.nanoTime();
        try {
            listener.onChildMemorySample(sample);
        } catch (Throwable ignored) {
        } finally {
            try {
                listener.onChildMemorySampleCompleted(sample,
                        Math.max(0, System.nanoTime() - callbackStartedNanos));
            } catch (Throwable ignored) {
            }
        }
    }

    private static String readTail(File file) throws IOException {
        if (!file.isFile()) return "";
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long length = input.length();
            long start = Math.max(0, length - MAX_LOG_BYTES);
            input.seek(start);
            byte[] bytes = new byte[(int) (length - start)];
            input.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static void stopProcess(java.lang.Process process, long childPid,
            long expectedStartTimeTicks) {
        if (childPid > 0 && childPid <= Integer.MAX_VALUE && expectedStartTimeTicks > 0
                && readProcessStartTimeTicks(childPid) == expectedStartTimeTicks) {
            try {
                Process.killProcess((int) childPid);
            } catch (RuntimeException ignored) {
            }
        }
        if (process == null || !process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException error) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static void notifyProgress(Listener listener, String message) {
        if (listener == null) return;
        try {
            listener.onProgress(message);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyChildStarted(Listener listener, long pid) {
        if (listener == null) return;
        try {
            listener.onChildStarted(pid);
        } catch (Throwable ignored) {
        }
    }

    private static void notifyChildExited(Listener listener, long pid, long startTimeTicks,
            int exitCode) {
        if (listener == null) return;
        try {
            listener.onChildExited(pid, startTimeTicks, exitCode);
        } catch (Throwable ignored) {
        }
    }

    public static final class Result {
        public final int exitCode;
        public final long processId;
        public final long elapsedMillis;
        public final boolean childExited;
        public final boolean cancelled;
        public final String output;
        public final File outputFile;

        Result(int exitCode, long processId, long elapsedMillis, boolean childExited,
                boolean cancelled, String output, File outputFile) {
            this.exitCode = exitCode;
            this.processId = processId;
            this.elapsedMillis = elapsedMillis;
            this.childExited = childExited;
            this.cancelled = cancelled;
            this.output = output;
            this.outputFile = outputFile;
        }
    }
}