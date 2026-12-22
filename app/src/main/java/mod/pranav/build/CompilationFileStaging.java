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
import java.util.UUID;

final class CompilationFileStaging {
    private final File outputDirectory;
    private final File mappingFile;
    private final File stagedOutputDirectory;
    private final File stagedMappingFile;
    private final File backupOutputDirectory;
    private final File backupMappingFile;
    private final File transactionMarker;
    private final File lockFile;
    private final String requestId;
    private FileChannel lockChannel;
    private FileLock fileLock;

    CompilationFileStaging(CompilationRequest request) {
        requestId = request.getRequestId();
        outputDirectory = new File(request.getOutputDirectory()).getAbsoluteFile();
        mappingFile = new File(request.getMappingOutput()).getAbsoluteFile();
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
        lockFile = new File(outputParent, prefix + ".lock");
    }

    File getStagedOutputDirectory() {
        return stagedOutputDirectory;
    }

    File getStagedMappingFile() {
        return stagedMappingFile;
    }

    File getOutputDirectory() {
        return outputDirectory;
    }

    void prepare() throws IOException {
        File outputParent = outputDirectory.getParentFile();
        if (outputParent != null && !outputParent.isDirectory() && !outputParent.mkdirs()) {
            throw new IOException("Could not create R8 output parent: " + outputParent);
        }
        try {
            acquireLock();
            recoverInterruptedPublish();
            deleteRecursively(stagedOutputDirectory);
            deleteFile(stagedMappingFile);
            File mappingParent = mappingFile.getParentFile();
            if (mappingParent != null && !mappingParent.isDirectory() && !mappingParent.mkdirs()) {
                throw new IOException("Could not create R8 mapping parent: " + mappingParent);
            }
            if (!stagedOutputDirectory.mkdirs() && !stagedOutputDirectory.isDirectory()) {
                throw new IOException("Could not create staged R8 output: " + stagedOutputDirectory);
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

    void publish() throws IOException {
        if (fileLock == null || !fileLock.isValid()) {
            throw new IOException("R8 output is not locked for publication");
        }
        if (!stagedMappingFile.exists() && !stagedMappingFile.createNewFile()) {
            throw new IOException("R8 did not create its staged mapping file");
        }
        int originalOutputs = (outputDirectory.exists() ? 1 : 0)
                | (mappingFile.exists() ? 2 : 0);
        try (FileOutputStream marker = new FileOutputStream(transactionMarker)) {
            marker.write(originalOutputs);
            marker.getFD().sync();
        }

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
                throw new IOException("Could not finish R8 output publication");
            }
            try {
                deleteRecursively(backupOutputDirectory);
                deleteFile(backupMappingFile);
            } catch (IOException ignored) {
            }
        } catch (IOException error) {
            try {
                rollbackPublication(oldOutputBackedUp, oldMappingBackedUp,
                        publishedOutput, publishedMapping);
            } catch (IOException rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw new IOException("Could not atomically publish R8 outputs", error);
        }
    }

    void cleanupStaging() throws IOException {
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

    void cleanupFailedOutputs() throws IOException {
        if (!lockOwnerMatches()) return;
        acquireLock(false);
        try {
            if (!lockOwnerMatches()) return;
            recoverInterruptedPublish();
            deleteRecursively(outputDirectory);
            deleteFile(mappingFile);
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
        if (fileLock != null && fileLock.isValid()) return;
        lockChannel = new RandomAccessFile(lockFile, "rw").getChannel();
        try {
            fileLock = lockChannel.tryLock();
        } catch (OverlappingFileLockException error) {
            lockChannel.close();
            lockChannel = null;
            throw new IOException("R8 is already compiling to this output path", error);
        }
        if (fileLock == null) {
            lockChannel.close();
            lockChannel = null;
            throw new IOException("R8 is already compiling to this output path");
        }
        if (recordOwner) {
            byte[] owner = (requestId + "\n").getBytes(StandardCharsets.UTF_8);
            lockChannel.truncate(0);
            lockChannel.position(0);
            ByteBuffer buffer = ByteBuffer.wrap(owner);
            while (buffer.hasRemaining()) lockChannel.write(buffer);
            lockChannel.force(true);
        }
    }

    private boolean lockOwnerMatches() throws IOException {
        if (!lockFile.isFile()) return false;
        try (RandomAccessFile owner = new RandomAccessFile(lockFile, "r")) {
            return requestId.equals(owner.readLine());
        }
    }

    private void releaseLock() throws IOException {
        IOException failure = null;
        if (fileLock != null) {
            try {
                fileLock.release();
            } catch (IOException error) {
                failure = error;
            }
            fileLock = null;
        }
        if (lockChannel != null) {
            try {
                lockChannel.close();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
            lockChannel = null;
        }
        if (failure != null) throw failure;
    }

    private void recoverInterruptedPublish() throws IOException {
        if (transactionMarker.exists()) {
            int originalOutputs;
            try (FileInputStream marker = new FileInputStream(transactionMarker)) {
                originalOutputs = marker.read();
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
                throw new IOException("Could not clear interrupted R8 publication marker");
            }
            return;
        }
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
            throw new IOException("Could not clear interrupted R8 publication marker");
        }
    }

    private static void moveAtomically(File source, File target) throws IOException {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    private static void deleteFile(File file) throws IOException {
        if (file.exists() && !file.delete()) {
            throw new IOException("Could not delete temporary R8 file: " + file);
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