package mod.pranav.build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class CompilationFileStaging {
    interface AtomicFileMover {
        void move(File source, File target) throws IOException;
    }

    private final File outputDirectory;
    private final File mappingFile;
    private final File stagedOutputDirectory;
    private final File stagedMappingFile;
    private final File backupOutputDirectory;
    private final File backupMappingFile;
    private final File transactionMarker;
    private final File temporaryTransactionMarker;
    private final AtomicFileMover atomicFileMover;
    private final List<File> lockFiles;
    private final List<FileChannel> lockChannels = new ArrayList<>();
    private final List<FileLock> fileLocks = new ArrayList<>();
    private final String requestId;

    public CompilationFileStaging(CompilationRequest request) throws IOException {
        this(request, CompilationFileStaging::moveAtomicallyOnFilesystem);
    }

    CompilationFileStaging(CompilationRequest request, AtomicFileMover atomicFileMover)
            throws IOException {
        if (atomicFileMover == null) {
            throw new IllegalArgumentException("Atomic output mover is required");
        }
        this.atomicFileMover = atomicFileMover;
        requestId = request.getRequestId();
        outputDirectory = new File(request.getOutputDirectory()).getCanonicalFile();
        mappingFile = new File(request.getMappingOutput()).getCanonicalFile();
        File outputParent = outputDirectory.getParentFile();
        File mappingParent = mappingFile.getParentFile();
        String pathKey = outputDirectory.getAbsolutePath() + "\n" + mappingFile.getAbsolutePath();
        String pathId = UUID.nameUUIDFromBytes(pathKey.getBytes(StandardCharsets.UTF_8)).toString();
        String prefix = ".r8-" + pathId;
        stagedOutputDirectory = new File(outputParent, prefix + ".dex.tmp");
        stagedMappingFile = new File(mappingParent, prefix + ".mapping.tmp");
        backupOutputDirectory = new File(outputParent, prefix + ".dex.backup");
        backupMappingFile = new File(mappingParent, prefix + ".mapping.backup");
        transactionMarker = new File(outputParent, prefix + ".publish");
        temporaryTransactionMarker = new File(outputParent, prefix + ".publish.tmp");
        lockFiles = new ArrayList<>();
        lockFiles.add(lockFileFor(outputDirectory));
        File mappingLock = lockFileFor(mappingFile);
        if (!lockFiles.get(0).equals(mappingLock)) lockFiles.add(mappingLock);
        lockFiles.sort(Comparator.comparing(File::getAbsolutePath));
    }

    public File getStagedOutputDirectory() {
        return stagedOutputDirectory;
    }

    public File getStagedMappingFile() {
        return stagedMappingFile;
    }

    File getOutputDirectory() {
        return outputDirectory;
    }

    public void prepare() throws IOException {
        File outputParent = outputDirectory.getParentFile();
        if (outputParent != null && !outputParent.isDirectory() && !outputParent.mkdirs()) {
            throw new IOException("Could not create compiler output parent: " + outputParent);
        }
        File mappingParent = mappingFile.getParentFile();
        if (mappingParent != null && !mappingParent.isDirectory() && !mappingParent.mkdirs()) {
            throw new IOException("Could not create compiler mapping parent: " + mappingParent);
        }
        try {
            acquireLock();
            recoverInterruptedPublish();
            deleteRecursively(stagedOutputDirectory);
            deleteFile(stagedMappingFile);
            if (!stagedOutputDirectory.mkdirs() && !stagedOutputDirectory.isDirectory()) {
                throw new IOException("Could not create staged compiler output: "
                        + stagedOutputDirectory);
            }
        } catch (IOException | RuntimeException error) {
            try {
                releaseLock();
            } catch (IOException releaseError) {
                error.addSuppressed(releaseError);
            }
            throw error;
        }
    }

    void resetStagedOutputsForRetry() throws IOException {
        if (fileLocks.size() != lockFiles.size()
                || fileLocks.stream().anyMatch(lock -> !lock.isValid())) {
            throw new IOException("Compiler output is not locked for retry");
        }
        deleteRecursively(stagedOutputDirectory);
        deleteFile(stagedMappingFile);
        if (!stagedOutputDirectory.mkdirs() && !stagedOutputDirectory.isDirectory()) {
            throw new IOException("Could not reset staged compiler output for retry: "
                    + stagedOutputDirectory);
        }
    }

    public void publish() throws IOException {
        if (fileLocks.size() != lockFiles.size()
                || fileLocks.stream().anyMatch(lock -> !lock.isValid())) {
            throw new IOException("Compiler output is not locked for publication");
        }
        if (!stagedMappingFile.exists() && !stagedMappingFile.createNewFile()) {
            throw new IOException("Compiler did not create its staged mapping file");
        }
        int originalOutputs = (outputDirectory.exists() ? 1 : 0)
                | (mappingFile.exists() ? 2 : 0);
        try (FileOutputStream marker = new FileOutputStream(temporaryTransactionMarker)) {
            marker.write(originalOutputs);
            marker.getFD().sync();
        }
        moveAtomically(temporaryTransactionMarker, transactionMarker);

        boolean oldOutputBackedUp = false;
        boolean oldMappingBackedUp = false;
        boolean publishedOutput = false;
        boolean publishedMapping = false;
        try {
            if (outputDirectory.exists()) {
                moveAtomically(outputDirectory, backupOutputDirectory);
                oldOutputBackedUp = true;
            }
            if (mappingFile.exists()) {
                moveAtomically(mappingFile, backupMappingFile);
                oldMappingBackedUp = true;
            }
            moveAtomically(stagedOutputDirectory, outputDirectory);
            publishedOutput = true;
            moveAtomically(stagedMappingFile, mappingFile);
            publishedMapping = true;
            if (!transactionMarker.delete()) {
                throw new IOException("Could not finish compiler output publication");
            }
            try {
                deleteRecursively(backupOutputDirectory);
                deleteFile(backupMappingFile);
            } catch (IOException ignored) {
            }
        } catch (IOException | RuntimeException error) {
            try {
                rollbackPublication(oldOutputBackedUp, oldMappingBackedUp,
                        publishedOutput, publishedMapping);
            } catch (IOException | RuntimeException rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw new IOException("Could not atomically publish compiler outputs", error);
        }
    }

    public List<File> publishDexOutput() throws IOException {
        List<File> stagedDexFiles = DexFileSet.listValidatedDexFiles(stagedOutputDirectory);
        if (stagedDexFiles.isEmpty()) {
            throw new IOException("Compiler completed without producing DEX files");
        }
        publish();
        List<File> publishedDexFiles = new ArrayList<>(stagedDexFiles.size());
        for (File stagedDexFile : stagedDexFiles) {
            publishedDexFiles.add(new File(outputDirectory, stagedDexFile.getName()));
        }
        return publishedDexFiles;
    }

    public void cleanupStaging() throws IOException {
        if (!lockOwnerMatches()) return;
        acquireLock(false);
        try {
            if (!lockOwnerMatches()) return;
            recoverInterruptedPublish();
            deleteRecursively(stagedOutputDirectory);
            deleteFile(stagedMappingFile);
        } finally {
            releaseLock();
        }
    }

    public void cleanupFailedOutputs() throws IOException {
        if (!lockOwnerMatches()) return;
        acquireLock(false);
        try {
            if (!lockOwnerMatches()) return;
            recoverInterruptedPublish();
            deleteRecursively(stagedOutputDirectory);
            deleteFile(stagedMappingFile);
        } finally {
            releaseLock();
        }
    }

    private void acquireLock() throws IOException {
        acquireLock(true);
    }

    private void acquireLock(boolean recordOwner) throws IOException {
        if (fileLocks.size() == lockFiles.size()
                && fileLocks.stream().allMatch(FileLock::isValid)) return;
        try {
            for (File lockFile : lockFiles) {
                FileChannel channel = new RandomAccessFile(lockFile, "rw").getChannel();
                FileLock lock = null;
                try {
                    lock = channel.tryLock();
                } catch (OverlappingFileLockException error) {
                    IOException failure = new IOException(
                            "A compiler is already compiling to this output path", error);
                    closeChannel(channel, failure);
                    throw failure;
                } catch (IOException | RuntimeException error) {
                    closeChannel(channel, error);
                    throw error;
                }
                if (lock == null) {
                    IOException failure = new IOException(
                            "A compiler is already compiling to this output path");
                    closeChannel(channel, failure);
                    throw failure;
                }
                lockChannels.add(channel);
                fileLocks.add(lock);
                if (recordOwner) {
                    byte[] owner = (requestId + "\n").getBytes(StandardCharsets.UTF_8);
                    channel.truncate(0);
                    channel.position(0);
                    ByteBuffer buffer = ByteBuffer.wrap(owner);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
            }
        } catch (IOException | RuntimeException error) {
            try {
                releaseLock();
            } catch (IOException releaseError) {
                error.addSuppressed(releaseError);
            }
            throw error;
        }
    }

    private boolean lockOwnerMatches() throws IOException {
        for (File lockFile : lockFiles) {
            if (!lockFile.isFile()) return false;
            try (RandomAccessFile owner = new RandomAccessFile(lockFile, "r")) {
                if (!requestId.equals(owner.readLine())) return false;
            }
        }
        return true;
    }

    private void releaseLock() throws IOException {
        IOException failure = null;
        for (int i = fileLocks.size() - 1; i >= 0; i--) {
            try {
                fileLocks.get(i).release();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        for (int i = lockChannels.size() - 1; i >= 0; i--) {
            try {
                lockChannels.get(i).close();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        fileLocks.clear();
        lockChannels.clear();
        if (failure != null) throw failure;
    }

    private static void closeChannel(FileChannel channel, Throwable failure) {
        try {
            channel.close();
        } catch (IOException closeError) {
            failure.addSuppressed(closeError);
        }
    }

    private static File lockFileFor(File output) {
        File parent = output.getParentFile();
        String path = output.getAbsolutePath();
        String pathId = UUID.nameUUIDFromBytes(path.getBytes(StandardCharsets.UTF_8)).toString();
        return new File(parent, ".r8-output-" + pathId + ".lock");
    }

    private void recoverInterruptedPublish() throws IOException {
        if (transactionMarker.exists()) {
            int originalOutputs;
            try (FileInputStream marker = new FileInputStream(transactionMarker)) {
                originalOutputs = marker.read();
            }
            if (originalOutputs < 0 || originalOutputs > 3) {
                throw new IOException("Invalid compiler publication transaction marker: "
                        + transactionMarker);
            }
            boolean hadOutput = (originalOutputs & 1) != 0;
            boolean hadMapping = (originalOutputs & 2) != 0;
            boolean outputWasMoved = backupOutputDirectory.exists();
            boolean mappingWasMoved = backupMappingFile.exists();
            if (!hadOutput || outputWasMoved) deleteRecursively(outputDirectory);
            if (!hadMapping || mappingWasMoved) deleteFile(mappingFile);
            if (outputWasMoved) moveAtomically(backupOutputDirectory, outputDirectory);
            if (mappingWasMoved) moveAtomically(backupMappingFile, mappingFile);
            if (!transactionMarker.delete()) {
                throw new IOException("Could not clear interrupted compiler publication marker");
            }
            deleteFile(temporaryTransactionMarker);
            return;
        }
        deleteFile(temporaryTransactionMarker);
        deleteRecursively(backupOutputDirectory);
        deleteFile(backupMappingFile);
    }

    private void rollbackPublication(boolean hadOutput, boolean hadMapping,
            boolean publishedOutput, boolean publishedMapping) throws IOException {
        if (publishedOutput) deleteRecursively(outputDirectory);
        if (publishedMapping) deleteFile(mappingFile);
        if (hadOutput) moveAtomically(backupOutputDirectory, outputDirectory);
        if (hadMapping) moveAtomically(backupMappingFile, mappingFile);
        if (transactionMarker.exists() && !transactionMarker.delete()) {
            throw new IOException("Could not clear interrupted compiler publication marker");
        }
    }

    private void moveAtomically(File source, File target) throws IOException {
        atomicFileMover.move(source, target);
    }

    private static void moveAtomicallyOnFilesystem(File source, File target) throws IOException {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    private static void deleteFile(File file) throws IOException {
        if (file.exists() && !file.delete()) {
            throw new IOException("Could not delete temporary compiler file: " + file);
        }
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        deleteFile(file);
    }
}