package pro.sketchware.hotspotdiagnostic;

import java.io.File;

final class HotSpotRunResult {
    final String status;
    final int exitCode;
    final long processId;
    final boolean childExited;
    final long maximumHeapBytes;
    final long peakPssKb;
    final long peakRssKb;
    final long elapsedMillis;
    final int dexFileCount;
    final File dexFile;
    final String output;

    HotSpotRunResult(String status, int exitCode, long processId, boolean childExited,
            long maximumHeapBytes,
            long peakPssKb, long peakRssKb, long elapsedMillis, int dexFileCount,
            File dexFile, String output) {
        this.status = status;
        this.exitCode = exitCode;
        this.processId = processId;
        this.childExited = childExited;
        this.maximumHeapBytes = maximumHeapBytes;
        this.peakPssKb = peakPssKb;
        this.peakRssKb = peakRssKb;
        this.elapsedMillis = elapsedMillis;
        this.dexFileCount = dexFileCount;
        this.dexFile = dexFile;
        this.output = output;
    }

    boolean isSuccess() {
        return "SUCCESS".equals(status);
    }

    String summary() {
        return "status=" + status
                + " exit=" + exitCode
                + " pid=" + processId
                + " childExited=" + childExited
                + " maxHeapBytes=" + metric(maximumHeapBytes)
                + " peakPssKb=" + metric(peakPssKb)
                + " peakRssKb=" + metric(peakRssKb)
                + " elapsedMs=" + elapsedMillis
                + " dexFiles=" + dexFileCount
                + " dex=" + (dexFile != null && dexFile.isFile() ? dexFile.length() : 0);
    }

    private static String metric(long value) {
        return value < 0 ? "unavailable" : Long.toString(value);
    }
}