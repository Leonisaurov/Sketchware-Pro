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
    }

    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final AtomicReference<java.lang.Process> activeProcess = new AtomicReference<>();
    private final AtomicLong activeChildPid = new AtomicLong(-1);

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
                notifyProgress(listener, "Started OpenJDK child pid=" + childPid);
                notifyChildStarted(listener, childPid);
            } else if (process.isAlive() && !cancellationRequested.get()) {
                stopProcess(process, -1);
                activeProcess.compareAndSet(process, null);
                throw new IOException("HotSpot child process did not report its PID");
            }

            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(timeoutMinutes);
            boolean finished = false;
            while (!finished && System.nanoTime() < deadline) {
                if (cancellationRequested.get()) {
                    stopProcess(process, childPid);
                    finished = true;
                    break;
                }
                finished = process.waitFor(100, TimeUnit.MILLISECONDS);
            }
            if (!finished) {
                stopProcess(process, childPid);
                activeProcess.compareAndSet(process, null);
                activeChildPid.compareAndSet(childPid, -1);
                throw new IOException("HotSpot process exceeded the " + timeoutMinutes
                        + " minute timeout");
            }
            if (process.isAlive()) stopProcess(process, childPid);
            int exitCode = process.exitValue();
            String output = readTail(outputFile);
            if (output.isEmpty() && launcherLog.isFile()) output = readTail(launcherLog);
            long elapsedMillis = System.currentTimeMillis() - startMillis;
            activeProcess.compareAndSet(process, null);
            activeChildPid.compareAndSet(childPid, -1);
            notifyProgress(listener, "OpenJDK child exited with code " + exitCode);
            return new Result(exitCode, childPid, elapsedMillis, true,
                    cancellationRequested.get(), output, outputFile);
        } catch (InterruptedException error) {
            stopProcess(process, readPid(pidFile));
            activeProcess.compareAndSet(process, null);
            activeChildPid.set(-1);
            Thread.currentThread().interrupt();
            throw error;
        }
    }

    public void cancel() {
        cancellationRequested.set(true);
        stopProcess(activeProcess.get(), activeChildPid.getAndSet(-1));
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

    private static void stopProcess(java.lang.Process process, long childPid) {
        if (childPid > 0 && childPid <= Integer.MAX_VALUE) {
            try {
                Process.killProcess((int) childPid);
            } catch (RuntimeException ignored) {
            }
        }
        if (process == null || !process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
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