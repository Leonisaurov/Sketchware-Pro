package mod.pranav.build;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

public final class HotSpotResultCacheProcessWorker {
    private static final long CACHE_LIMIT_BYTES = 16L * 1024L * 1024L;

    private HotSpotResultCacheProcessWorker() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 11) throw new IllegalArgumentException("Expected 11 arguments");
        if ("writer".equals(args[0])) {
            write(args);
        } else if ("reader".equals(args[0])) {
            read(args);
        } else {
            throw new IllegalArgumentException("Unknown cache worker mode: " + args[0]);
        }
    }

    private static void write(String[] args) throws Exception {
        File cacheDirectory = new File(args[1]);
        File dexDirectory = new File(args[2]);
        File mapping = new File(args[3]);
        String key = args[6];
        File gate = new File(args[7]);
        File ready = new File(args[8]);
        File active = new File(args[9]);
        Files.writeString(ready.toPath(), "ready");
        awaitFile(gate);
        Files.writeString(active.toPath(), "active");
        try {
            HotSpotResultCache cache = new HotSpotResultCache(cacheDirectory, CACHE_LIMIT_BYTES);
            boolean stored = cache.store(key, dexDirectory, mapping, () -> {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                return false;
            });
            if (!stored) throw new IOException("Cache writer did not publish its entry");
        } finally {
            Files.deleteIfExists(active.toPath());
        }
    }

    private static void read(String[] args) throws Exception {
        HotSpotResultCache cache = new HotSpotResultCache(new File(args[1]), CACHE_LIMIT_BYTES);
        File sourceDex = new File(args[2]);
        File sourceMapping = new File(args[3]);
        File stagedDex = new File(args[4]);
        File stagedMapping = new File(args[5]);
        String key = args[6];
        File gate = new File(args[7]);
        File ready = new File(args[8]);
        File active = new File(args[9]);
        File done = new File(args[10]);
        Files.writeString(ready.toPath(), "ready");
        awaitFile(gate);

        int overlappingAttempts = 0;
        int completeHits = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!done.isFile()) {
            if (active.isFile()) overlappingAttempts++;
            if (cache.restore(key, stagedDex, stagedMapping)) {
                verify(sourceDex, sourceMapping, stagedDex, stagedMapping);
                completeHits++;
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("Cache reader timed out while writer was active");
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        if (!cache.restore(key, stagedDex, stagedMapping)) {
            throw new IOException("Cache entry was not restorable after publication");
        }
        verify(sourceDex, sourceMapping, stagedDex, stagedMapping);
        completeHits++;
        if (overlappingAttempts == 0) {
            throw new IOException("Reader did not overlap the cache write");
        }
        System.out.println("OVERLAP_ATTEMPTS=" + overlappingAttempts
                + " COMPLETE_HITS=" + completeHits);
    }

    private static void verify(File sourceDex, File sourceMapping, File stagedDex,
            File stagedMapping) throws IOException {
        File sourceDexFile = new File(sourceDex, "classes.dex");
        File stagedDexFile = new File(stagedDex, "classes.dex");
        if (!stagedDexFile.isFile() || !sameContents(sourceDexFile, stagedDexFile)) {
            throw new IOException("Reader observed an incomplete DEX entry");
        }
        if (!stagedMapping.isFile()
                || !sameContents(sourceMapping, stagedMapping)) {
            throw new IOException("Reader observed an incomplete mapping entry");
        }
    }

    private static boolean sameContents(File first, File second) throws IOException {
        try (InputStream left = new BufferedInputStream(new FileInputStream(first));
                InputStream right = new BufferedInputStream(new FileInputStream(second))) {
            byte[] leftBuffer = new byte[8192];
            byte[] rightBuffer = new byte[8192];
            while (true) {
                int leftBytes = readBlock(left, leftBuffer);
                int rightBytes = readBlock(right, rightBuffer);
                if (leftBytes != rightBytes) return false;
                if (leftBytes < 0) return true;
                for (int index = 0; index < leftBytes; index++) {
                    if (leftBuffer[index] != rightBuffer[index]) return false;
                }
            }
        }
    }

    private static int readBlock(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int count = input.read(buffer, offset, buffer.length - offset);
            if (count < 0) return offset == 0 ? -1 : offset;
            offset += count;
        }
        return offset;
    }

    private static void awaitFile(File file) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!file.isFile() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        if (!file.isFile()) throw new IOException("Timed out waiting for " + file.getName());
    }
}