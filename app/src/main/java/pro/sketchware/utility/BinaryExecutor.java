package pro.sketchware.utility;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Scanner;

public class BinaryExecutor {

    private final ProcessBuilder mProcess = new ProcessBuilder();
    private final StringWriter mWriter = new StringWriter();
    private int mExitCode = -1;

    public void setCommands(ArrayList<String> arrayList) {
        mProcess.command(arrayList);
    }

    public String execute() {
        Process process = null;
        try {
            process = mProcess.start();
            InputStream stdout = process.getInputStream();
            Thread stdoutDrainer = new Thread(() -> {
                try (InputStream in = stdout) {
                    byte[] buffer = new byte[4096];
                    while (in.read(buffer) != -1) {
                        // Drain stdout so the child process cannot block on a full pipe
                    }
                } catch (IOException ignored) {
                }
            });
            stdoutDrainer.start();

            try (Scanner scanner = new Scanner(process.getErrorStream())) {
                while (scanner.hasNextLine()) {
                    mWriter.append(scanner.nextLine());
                    mWriter.append(System.lineSeparator());
                }
            }

            stdoutDrainer.join();
            mExitCode = process.waitFor();
            if (mExitCode != 0) {
                mWriter.append("Process exited with code ").append(String.valueOf(mExitCode))
                        .append(System.lineSeparator());
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            e.printStackTrace(new PrintWriter(mWriter));
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
        return mWriter.toString();
    }

    public int getExitCode() {
        return mExitCode;
    }

    public String getLog() {
        return mWriter.toString();
    }
}