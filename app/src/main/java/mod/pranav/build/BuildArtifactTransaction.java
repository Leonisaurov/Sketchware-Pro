package mod.pranav.build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Serializes readers and writers of a project's published build artifacts. */
public final class BuildArtifactTransaction implements AutoCloseable {
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_ARTIFACTS = 256;
    private static final String MANIFEST_NAME = "committed-build.properties";
    private static final String ACTIVE_NAME = "active-transaction";

    @FunctionalInterface
    public interface OutputReader<T> {
        T read() throws IOException;
    }

    @FunctionalInterface
    public interface MetricsListener {
        void onTiming(String metric, long durationNanos);
    }

    private final File workspace;
    private final File controlDirectory;
    private final File manifestFile;
    private final File activeFile;
    private final File transactionDirectory;
    private final String transactionId;
    private final BooleanSupplier cancellationRequested;
    private final BuildArtifactLock.Lease lock;
    private final MetricsListener metricsListener;
    private final List<TrackedArtifact> artifacts = new ArrayList<>();
    private int journalVersion = -1;
    private boolean committed;
    private boolean closed;

    private BuildArtifactTransaction(File workspace, File controlDirectory,
            BooleanSupplier cancellationRequested, BuildArtifactLock.Lease lock,
            MetricsListener metricsListener) {
        this.workspace = workspace;
        this.controlDirectory = controlDirectory;
        this.manifestFile = new File(controlDirectory, MANIFEST_NAME);
        this.activeFile = new File(controlDirectory, ACTIVE_NAME);
        this.cancellationRequested = cancellationRequested;
        this.lock = lock;
        this.metricsListener = metricsListener;
        transactionId = UUID.randomUUID().toString();
        transactionDirectory = new File(controlDirectory, "transaction-" + transactionId);
    }

    public static BuildArtifactTransaction begin(File workspace, List<File> outputPaths)
            throws IOException {
        return begin(workspace, outputPaths, () -> false);
    }

    public static BuildArtifactTransaction begin(File workspace, List<File> outputPaths,
            BooleanSupplier cancellationRequested) throws IOException {
        return begin(workspace, outputPaths, cancellationRequested, null);
    }

    public static BuildArtifactTransaction begin(File workspace, List<File> outputPaths,
            BooleanSupplier cancellationRequested, MetricsListener metricsListener)
            throws IOException {
        if (workspace == null || outputPaths == null || cancellationRequested == null) {
            throw new IllegalArgumentException("Workspace, outputs, and cancellation check are required");
        }
        File canonicalWorkspace = workspace.getCanonicalFile();
        File parent = canonicalWorkspace.getParentFile();
        if (parent == null) throw new IOException("Build workspace has no parent: " + workspace);
        if (!parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create build workspace parent: " + parent);
        }
        File controlDirectory = controlDirectoryFor(canonicalWorkspace);
        if (!controlDirectory.isDirectory() && !controlDirectory.mkdirs()) {
            throw new IOException("Could not create build transaction directory: "
                    + controlDirectory);
        }

        long lockStartNanos = System.nanoTime();
        BuildArtifactLock.Lease lock;
        try {
            lock = BuildArtifactLock.acquire(new File(controlDirectory, "publication.lock"),
                    cancellationRequested, () -> { },
                    waitedNanos -> recordTiming(metricsListener, "lockWaitNanos", waitedNanos));
        } catch (IOException error) {
            recordTiming(metricsListener, "lockAcquisitionNanos",
                    System.nanoTime() - lockStartNanos);
            throw error;
        }
        recordTiming(metricsListener, "lockAcquisitionNanos", System.nanoTime() - lockStartNanos);
        if (lock.isNested()) {
            lock.close();
            throw new IOException("Nested build artifact transactions are not supported");
        }
        BuildArtifactTransaction transaction = new BuildArtifactTransaction(canonicalWorkspace,
                controlDirectory, cancellationRequested, lock, metricsListener);
        try {
            long recoveryStartNanos = System.nanoTime();
            try {
                recoverLocked(canonicalWorkspace, controlDirectory);
            } finally {
                transaction.recordTiming("recoveryNanos",
                        System.nanoTime() - recoveryStartNanos);
            }
            if (!transaction.transactionDirectory.mkdirs()) {
                throw new IOException("Could not create build transaction directory: "
                        + transaction.transactionDirectory);
            }
            long snapshotStartNanos = System.nanoTime();
            transaction.snapshotPreviousManifest();
            for (File outputPath : outputPaths) transaction.addTrackedArtifact(outputPath);
            transaction.recordTiming("snapshotCreationNanos",
                    System.nanoTime() - snapshotStartNanos);
            transaction.writeJournal();
            writeActivePointer(transaction.activeFile, transaction.transactionId,
                    transaction.journalVersion, transaction.currentJournalFile());
            return transaction;
        } catch (IOException | RuntimeException | Error error) {
            try {
                deleteRecursively(transaction.transactionDirectory);
            } catch (IOException cleanupError) {
                error.addSuppressed(cleanupError);
            }
            try {
                lock.close();
            } catch (IOException closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    /** Runs a published-output read under the same interprocess lock used by builds. */
    public static <T> T withCommittedOutputs(File workspace, OutputReader<T> reader)
            throws IOException {
        return withCommittedOutputs(workspace, reader, () -> { }, null);
    }

    static <T> T withCommittedOutputs(File workspace, OutputReader<T> reader,
            Runnable waitingForLock) throws IOException {
        return withCommittedOutputs(workspace, reader, waitingForLock, null);
    }

    public static <T> T withCommittedOutputs(File workspace, OutputReader<T> reader,
            MetricsListener metricsListener) throws IOException {
        return withCommittedOutputs(workspace, reader, () -> { }, metricsListener);
    }

    static <T> T withCommittedOutputs(File workspace, OutputReader<T> reader,
            Runnable waitingForLock, MetricsListener metricsListener) throws IOException {
        if (workspace == null || reader == null) {
            throw new IllegalArgumentException("Workspace and output reader are required");
        }
        if (waitingForLock == null) throw new IllegalArgumentException("Lock callback is required");
        File canonicalWorkspace = workspace.getCanonicalFile();
        File parent = canonicalWorkspace.getParentFile();
        if (parent == null) throw new IOException("Build workspace has no parent: " + workspace);
        if (!parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create build workspace parent: " + parent);
        }
        File controlDirectory = controlDirectoryFor(canonicalWorkspace);
        if (!controlDirectory.isDirectory() && !controlDirectory.mkdirs()) {
            throw new IOException("Could not create build transaction directory: "
                    + controlDirectory);
        }
        BuildArtifactLock.Lease lock = BuildArtifactLock.acquire(
                new File(controlDirectory, "publication.lock"), () -> false, waitingForLock,
                waitedNanos -> recordTiming(metricsListener, "readerWaitNanos", waitedNanos));
        if (lock.isNested()) {
            lock.close();
            throw new IOException("Committed outputs cannot be read inside a build transaction");
        }
        try {
            long recoveryStartNanos = System.nanoTime();
            try {
                recoverLocked(canonicalWorkspace, controlDirectory);
            } finally {
                recordTiming(metricsListener, "recoveryNanos",
                        System.nanoTime() - recoveryStartNanos);
            }
            return reader.read();
        } finally {
            lock.close();
        }
    }

    /** Copies a committed file to an immutable consumer-owned path while holding the read lock. */
    public static File snapshotCommittedFile(File workspace, File source, File destination)
            throws IOException {
        return snapshotCommittedFile(workspace, source, destination, null);
    }

    public static File snapshotCommittedFile(File workspace, File source, File destination,
            MetricsListener metricsListener) throws IOException {
        return withCommittedOutputs(workspace, () -> {
            long snapshotStartNanos = System.nanoTime();
            File committedSource = source.getCanonicalFile();
            File snapshot = destination.getCanonicalFile();
            if (!committedSource.isFile()) {
                throw new IOException("Committed build output is missing: " + committedSource);
            }
            File parent = snapshot.getParentFile();
            if (parent == null || !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Could not create APK snapshot directory: " + parent);
            }
            File staged = new File(parent, "." + snapshot.getName() + ".snapshot-"
                    + UUID.randomUUID());
            try {
                copyRecursively(committedSource, staged);
                moveAtomically(staged, snapshot);
            } finally {
                deleteRecursively(staged);
                recordTiming(metricsListener, "snapshotCreationNanos",
                        System.nanoTime() - snapshotStartNanos);
            }
            return snapshot;
        }, metricsListener);
    }

    /** Returns the immutable transaction-specific path used to prepare a file artifact. */
    public File getStagingFile(File outputPath) throws IOException {
        ensureOpen();
        File output = outputPath.getCanonicalFile();
        TrackedArtifact artifact = addTrackedArtifact(output);
        if (artifact.stagingFile == null) {
            File parent = output.getParentFile();
            if (parent == null) throw new IOException("Output file has no parent: " + output);
            artifact.stagingFile = new File(parent,
                    "." + output.getName() + "." + transactionId + ".pending");
            deleteRecursively(artifact.stagingFile);
            writeJournal();
        }
        return artifact.stagingFile;
    }

    /** Atomically publishes a prepared file without exposing a partial write. */
    public void publishStagedFile(File stagedFile, File outputPath) throws IOException {
        ensureOpen();
        checkCancellation();
        File staged = stagedFile.getCanonicalFile();
        File output = outputPath.getCanonicalFile();
        TrackedArtifact artifact = findArtifact(output);
        if (artifact == null || artifact.stagingFile == null
                || !artifact.stagingFile.equals(staged)) {
            throw new IOException("File was not staged by this build transaction: " + staged);
        }
        if (!staged.isFile()) throw new IOException("Prepared build artifact is missing: " + staged);
        long publicationStartNanos = System.nanoTime();
        try {
            moveAtomically(staged, output);
        } finally {
            recordTiming(metricsListener, "artifactPublicationNanos",
                    System.nanoTime() - publicationStartNanos);
        }
    }

    /** Commits the generation after all required public artifacts have been validated. */
    public void commit(List<File> requiredOutputs) throws IOException {
        commit(requiredOutputs, () -> { });
    }

    void commit(List<File> requiredOutputs, Runnable afterCommitMarkerPublished)
            throws IOException {
        if (closed || !lock.isHeldByCurrentThread()) {
            throw new IOException("Build artifact transaction is no longer active");
        }
        long commitStartNanos = System.nanoTime();
        try {
            checkCancellation();
            if (requiredOutputs == null || requiredOutputs.isEmpty()) {
                throw new IOException("A build transaction must publish a required output");
            }
            for (File required : requiredOutputs) {
                File output = required.getCanonicalFile();
                TrackedArtifact artifact = findArtifact(output);
                if (artifact == null) {
                    throw new IOException("Required build output was not staged by this transaction: "
                            + output);
                }
                if (!artifact.output.exists()) {
                    throw new IOException("Required build output is missing: " + output);
                }
            }
            writeManifest();
            checkCancellation();
            moveAtomically(new File(controlDirectory, MANIFEST_NAME + ".tmp-" + transactionId),
                    manifestFile);
            committed = true;
            closed = true;
            afterCommitMarkerPublished.run();
            try {
                Files.deleteIfExists(activeFile.toPath());
                deleteRecursively(transactionDirectory);
            } catch (IOException ignored) {
                /* The manifest is the commit point; recovery will finish cleanup idempotently. */
            }
        } catch (IOException | RuntimeException error) {
            if (!committed) {
                try {
                    rollbackLocked(workspace, controlDirectory, transactionId);
                } catch (IOException rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                closed = true;
            }
            throw error;
        } finally {
            recordTiming(metricsListener, "commitNanos", System.nanoTime() - commitStartNanos);
            if (closed) lock.close();
        }
    }

    public void abort() throws IOException {
        if (closed) return;
        IOException failure = null;
        try {
            rollbackLocked(workspace, controlDirectory, transactionId);
        } catch (IOException error) {
            failure = error;
        } finally {
            closed = true;
            try {
                lock.close();
            } catch (IOException closeError) {
                if (failure == null) failure = closeError;
                else failure.addSuppressed(closeError);
            }
        }
        if (failure != null) throw failure;
    }

    @Override
    public void close() throws IOException {
        if (!closed) abort();
    }

    public boolean isCommitted() {
        return committed;
    }

    public boolean isActive() {
        return !closed && lock.isHeldByCurrentThread();
    }

    public String getCommittedOutputSha256(File outputPath) throws IOException {
        if (!committed || outputPath == null) return null;
        TrackedArtifact artifact = findArtifact(outputPath.getCanonicalFile());
        return artifact == null ? null : artifact.rawSha256;
    }

    public static File getCommitManifestPath(File workspace) throws IOException {
        if (workspace == null) throw new IllegalArgumentException("Workspace is required");
        return new File(controlDirectoryFor(workspace.getCanonicalFile()), MANIFEST_NAME);
    }

    void abandonForProcessInterruption() throws IOException {
        if (closed) return;
        closed = true;
        lock.close();
    }

    private void snapshotPreviousManifest() throws IOException {
        Properties previous = readManifestIfPresent(manifestFile);
        File previousCopy = new File(transactionDirectory, "previous-manifest.properties");
        if (manifestFile.isFile()) copyFile(manifestFile, previousCopy);
        if (previous != null) validateManifest(previous, manifestFile);
    }

    private TrackedArtifact addTrackedArtifact(File outputPath) throws IOException {
        File output = outputPath.getCanonicalFile();
        TrackedArtifact existing = findArtifact(output);
        if (existing != null) return existing;
        if (artifacts.size() >= MAX_ARTIFACTS) {
            throw new IOException("Too many build artifacts in transaction");
        }
        TrackedArtifact artifact = new TrackedArtifact(output, artifacts.size());
        if (output.exists()) {
            artifact.present = true;
            artifact.digest = digestArtifact(output);
            File backup = artifact.backupFile(transactionDirectory);
            copyRecursively(output, backup);
            if (!artifact.digest.equals(digestArtifact(backup))) {
                throw new IOException("Build artifact backup did not verify: " + output);
            }
        }
        artifacts.add(artifact);
        if (activeFile.exists()) writeJournal();
        return artifact;
    }

    private TrackedArtifact findArtifact(File output) {
        for (TrackedArtifact artifact : artifacts) {
            if (artifact.output.equals(output)) return artifact;
        }
        return null;
    }

    private void writeJournal() throws IOException {
        long startedNanos = System.nanoTime();
        try {
            Properties journal = new Properties();
            journal.setProperty("format", Integer.toString(FORMAT_VERSION));
            journal.setProperty("generation", transactionId);
            journal.setProperty("artifact.count", Integer.toString(artifacts.size()));
            Properties previousManifest = readManifestIfPresent(manifestFile);
            journal.setProperty("previous.generation", previousManifest == null ? ""
                    : previousManifest.getProperty("generation", ""));
            File previousManifestFile = new File(transactionDirectory,
                    "previous-manifest.properties");
            journal.setProperty("previous.manifest.present",
                    Boolean.toString(previousManifestFile.isFile()));
            journal.setProperty("previous.manifest.sha256", previousManifestFile.isFile()
                    ? digestFile(previousManifestFile) : "");
            for (TrackedArtifact artifact : artifacts) {
                String prefix = "artifact." + artifact.index + ".";
                journal.setProperty(prefix + "path", encode(artifact.output.getAbsolutePath()));
                journal.setProperty(prefix + "present", Boolean.toString(artifact.present));
                journal.setProperty(prefix + "sha256",
                        artifact.digest == null ? "" : artifact.digest);
                journal.setProperty(prefix + "pending", artifact.stagingFile == null ? ""
                        : encode(artifact.stagingFile.getAbsolutePath()));
            }
            int nextVersion = journalVersion + 1;
            File versionedJournal = journalFile(transactionDirectory, nextVersion);
            writePropertiesAtomically(journal, versionedJournal);
            journalVersion = nextVersion;
            if (activeFile.exists()) {
                writeActivePointer(activeFile, transactionId, journalVersion, versionedJournal);
            }
        } finally {
            recordTiming(metricsListener, "journalOperationNanos", System.nanoTime() - startedNanos);
        }
    }

    private File currentJournalFile() {
        return journalFile(transactionDirectory, journalVersion);
    }

    private void writeManifest() throws IOException {
        long startedNanos = System.nanoTime();
        try {
            Properties manifest = new Properties();
            manifest.setProperty("format", Integer.toString(FORMAT_VERSION));
            manifest.setProperty("generation", transactionId);
            List<TrackedArtifact> existing = new ArrayList<>();
            for (TrackedArtifact artifact : artifacts) {
                if (artifact.output.exists()) existing.add(artifact);
            }
            manifest.setProperty("artifact.count", Integer.toString(existing.size()));
            for (int i = 0; i < existing.size(); i++) {
                TrackedArtifact artifact = existing.get(i);
                String prefix = "artifact." + i + ".";
                manifest.setProperty(prefix + "path", encode(artifact.output.getAbsolutePath()));
                manifest.setProperty(prefix + "kind",
                        artifact.output.isDirectory() ? "directory" : "file");
                artifact.digest = digestArtifact(artifact.output, artifact);
                manifest.setProperty(prefix + "sha256", artifact.digest);
            }
            validateManifest(manifest, manifestFile);
            writePropertiesAtomically(manifest,
                    new File(controlDirectory, MANIFEST_NAME + ".tmp-" + transactionId));
        } finally {
            recordTiming(metricsListener, "manifestPreparationNanos",
                    System.nanoTime() - startedNanos);
        }
    }

    private void checkCancellation() throws IOException {
        if (cancellationRequested.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new IOException("Build artifact transaction cancelled");
        }
    }

    private void ensureOpen() throws IOException {
        if (closed || !lock.isHeldByCurrentThread()) {
            throw new IOException("Build artifact transaction is no longer active");
        }
        checkCancellation();
    }

    private static void recoverLocked(File workspace, File controlDirectory) throws IOException {
        File active = new File(controlDirectory, ACTIVE_NAME);
        if (!active.exists()) {
            cleanupOrphanTransactions(controlDirectory);
            Properties manifest = readManifestIfPresent(new File(controlDirectory, MANIFEST_NAME));
            validateManifest(manifest, new File(controlDirectory, MANIFEST_NAME));
            if (manifest != null && !manifestOutputsMatch(manifest)) {
                throw new IOException("Committed build artifacts do not match their manifest");
            }
            return;
        }
        ActivePointer pointer = readActivePointer(active);
        String generation = pointer.generation;
        File transactionDirectory = new File(controlDirectory, "transaction-" + generation);
        Properties journal = readJournal(transactionDirectory, pointer);
        validateJournal(journal, generation, transactionDirectory, controlDirectory);
        Properties currentManifest = readManifestIfPresent(
                new File(controlDirectory, MANIFEST_NAME));
        if (currentManifest != null) {
            validateManifest(currentManifest, new File(controlDirectory, MANIFEST_NAME));
            if (generation.equals(currentManifest.getProperty("generation"))
                    && manifestOutputsMatch(currentManifest)) {
                Files.deleteIfExists(active.toPath());
                deleteRecursively(transactionDirectory);
                return;
            }
        }
        String currentGeneration = currentManifest == null ? ""
                : currentManifest.getProperty("generation", "");
        String previousGeneration = journal.getProperty("previous.generation", "");
        if (!generation.equals(currentGeneration) && !previousGeneration.equals(currentGeneration)) {
            throw new IOException("Unexpected committed generation during build recovery");
        }
        rollbackLocked(workspace, controlDirectory, generation);
    }

    private static void rollbackLocked(File workspace, File controlDirectory, String generation)
            throws IOException {
        File active = new File(controlDirectory, ACTIVE_NAME);
        if (!active.isFile()) {
            if (!active.exists()) return;
            throw new IOException("Invalid build transaction marker: " + active);
        }
        ActivePointer pointer = readActivePointer(active);
        if (!generation.equals(pointer.generation)) {
            throw new IOException("Build transaction marker changed while locked: " + active);
        }
        File transactionDirectory = new File(controlDirectory, "transaction-" + generation);
        Properties journal = readJournal(transactionDirectory, pointer);
        validateJournal(journal, generation, transactionDirectory, controlDirectory);
        validateSnapshot(journal, transactionDirectory);

        File manifest = new File(controlDirectory, MANIFEST_NAME);
        Properties currentManifest = readManifestIfPresent(manifest);
        validateManifest(currentManifest, manifest);
        String currentGeneration = currentManifest == null ? ""
                : currentManifest.getProperty("generation", "");
        String previousGeneration = journal.getProperty("previous.generation", "");
        if (!generation.equals(currentGeneration) && !previousGeneration.equals(currentGeneration)) {
            throw new IOException("Unexpected committed generation during rollback");
        }

        int count = parseCount(journal, "artifact.count");
        for (int i = 0; i < count; i++) {
            String prefix = "artifact." + i + ".";
            File output = decodeFile(journal.getProperty(prefix + "path"));
            String pending = journal.getProperty(prefix + "pending", "");
            if (!pending.isEmpty()) deleteRecursively(decodeFile(pending));
            boolean present = Boolean.parseBoolean(journal.getProperty(prefix + "present"));
            File backup = new TrackedArtifact(output, i).backupFile(transactionDirectory);
            if (present) restoreArtifact(backup, output);
            else deleteRecursively(output);
        }

        Files.deleteIfExists(new File(controlDirectory, MANIFEST_NAME + ".tmp-"
                + generation).toPath());
        File previousManifest = new File(transactionDirectory, "previous-manifest.properties");
        if (Boolean.parseBoolean(journal.getProperty("previous.manifest.present"))) {
            restoreArtifact(previousManifest, manifest);
        } else {
            deleteRecursively(manifest);
        }
        Files.deleteIfExists(active.toPath());
        deleteRecursively(transactionDirectory);
    }

    private static void validateSnapshot(Properties journal, File transactionDirectory)
            throws IOException {
        int count = parseCount(journal, "artifact.count");
        for (int i = 0; i < count; i++) {
            String prefix = "artifact." + i + ".";
            boolean present = parseBoolean(journal, prefix + "present");
            File output = decodeFile(journal.getProperty(prefix + "path"));
            String expectedDigest = journal.getProperty(prefix + "sha256", "");
            if (present) {
                if (!expectedDigest.matches("[0-9a-f]{64}")) {
                    throw new IOException("Invalid build artifact backup digest in journal");
                }
                File backup = new TrackedArtifact(output, i).backupFile(transactionDirectory);
                if (!backup.exists() || !expectedDigest.equals(digestArtifact(backup))) {
                    throw new IOException("Build artifact backup is incomplete: " + output);
                }
            } else if (!expectedDigest.isEmpty()) {
                throw new IOException("Unexpected digest for absent build artifact: " + output);
            }
        }
        boolean previousManifestPresent = parseBoolean(journal,
                "previous.manifest.present");
        File previousManifest = new File(transactionDirectory, "previous-manifest.properties");
        String previousDigest = journal.getProperty("previous.manifest.sha256", "");
        if (previousManifestPresent) {
            if (!previousManifest.isFile() || !previousDigest.matches("[0-9a-f]{64}")
                    || !previousDigest.equals(digestFile(previousManifest))) {
                throw new IOException("Previous build manifest backup is incomplete");
            }
        } else if (!previousDigest.isEmpty() || previousManifest.exists()) {
            throw new IOException("Unexpected previous build manifest backup");
        }
    }

    private static void validateJournal(Properties journal, String generation,
            File transactionDirectory, File controlDirectory) throws IOException {
        if (!Integer.toString(FORMAT_VERSION).equals(journal.getProperty("format"))
                || !generation.equals(journal.getProperty("generation"))
                || !generation.matches("[0-9a-fA-F-]{36}")
                || !transactionDirectory.getParentFile().equals(controlDirectory)) {
            throw new IOException("Invalid build transaction journal: " + transactionDirectory);
        }
        int count = parseCount(journal, "artifact.count");
        Set<String> outputs = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String prefix = "artifact." + i + ".";
            File output = decodeFile(journal.getProperty(prefix + "path"));
            if (!outputs.add(output.getAbsolutePath())) {
                throw new IOException("Duplicate build output in transaction journal: " + output);
            }
            parseBoolean(journal, prefix + "present");
            String pending = journal.getProperty(prefix + "pending", "");
            if (!pending.isEmpty()) decodeFile(pending);
        }
        parseBoolean(journal, "previous.manifest.present");
        String previousGeneration = journal.getProperty("previous.generation", "");
        if (!previousGeneration.isEmpty() && !previousGeneration.matches("[0-9a-fA-F-]{36}")) {
            throw new IOException("Invalid previous build generation in transaction journal");
        }
    }

    private static boolean manifestOutputsMatch(Properties manifest) throws IOException {
        int count = parseCount(manifest, "artifact.count");
        for (int i = 0; i < count; i++) {
            String prefix = "artifact." + i + ".";
            File output = decodeFile(manifest.getProperty(prefix + "path"));
            String kind = manifest.getProperty(prefix + "kind");
            if (!output.exists() || !("file".equals(kind) && output.isFile()
                    || "directory".equals(kind) && output.isDirectory())
                    || !manifest.getProperty(prefix + "sha256", "").equals(
                    digestArtifact(output))) return false;
        }
        return true;
    }

    private static Properties readManifestIfPresent(File manifest) throws IOException {
        return manifest.exists() ? readProperties(manifest) : null;
    }

    private static void validateManifest(Properties manifest, File source) throws IOException {
        if (manifest == null) return;
        String generation = manifest.getProperty("generation", "");
        if (!Integer.toString(FORMAT_VERSION).equals(manifest.getProperty("format"))
                || !generation.matches("[0-9a-fA-F-]{36}")) {
            throw new IOException("Invalid committed build manifest: " + source);
        }
        int count = parseCount(manifest, "artifact.count");
        Set<String> paths = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String prefix = "artifact." + i + ".";
            File path = decodeFile(manifest.getProperty(prefix + "path"));
            if (!paths.add(path.getAbsolutePath())) {
                throw new IOException("Duplicate artifact in committed build manifest: " + path);
            }
            String kind = manifest.getProperty(prefix + "kind");
            if (!("file".equals(kind) || "directory".equals(kind))
                    || !manifest.getProperty(prefix + "sha256", "").matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid artifact record in committed build manifest: "
                        + source);
            }
        }
    }

    private static int parseCount(Properties properties, String key) throws IOException {
        try {
            int count = Integer.parseInt(properties.getProperty(key, ""));
            if (count < 0 || count > MAX_ARTIFACTS) throw new NumberFormatException();
            return count;
        } catch (NumberFormatException error) {
            throw new IOException("Invalid " + key + " in build transaction metadata", error);
        }
    }

    private static boolean parseBoolean(Properties properties, String key) throws IOException {
        String value = properties.getProperty(key);
        if (!"true".equals(value) && !"false".equals(value)) {
            throw new IOException("Invalid " + key + " in build transaction metadata");
        }
        return Boolean.parseBoolean(value);
    }

    private static ActivePointer readActivePointer(File active) throws IOException {
        byte[] bytes;
        try (FileInputStream input = new FileInputStream(active)) {
            if (active.length() > 128) {
                throw new IOException("Corrupt build transaction marker: " + active);
            }
            bytes = new byte[(int) active.length()];
            int offset = 0;
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read < 0) throw new IOException("Could not read build transaction marker: "
                        + active);
                offset += read;
            }
        }
        String value = new String(bytes, StandardCharsets.UTF_8);
        String[] fields = value.split("\\n", -1);
        if (fields.length != 4 || !fields[0].matches("[0-9a-fA-F-]{36}")
                || !fields[1].matches("0|[1-9][0-9]{0,6}")
                || !fields[2].matches("[0-9a-f]{64}") || !fields[3].isEmpty()) {
            throw new IOException("Corrupt build transaction marker: " + active);
        }
        try {
            return new ActivePointer(fields[0], Integer.parseInt(fields[1]), fields[2]);
        } catch (NumberFormatException error) {
            throw new IOException("Corrupt build transaction marker: " + active, error);
        }
    }

    private static Properties readJournal(File transactionDirectory, ActivePointer pointer)
            throws IOException {
        File journal = journalFile(transactionDirectory, pointer.journalVersion);
        if (!pointer.journalDigest.equals(digestFile(journal))) {
            throw new IOException("Build transaction journal checksum mismatch: " + journal);
        }
        return readProperties(journal);
    }

    private static File journalFile(File transactionDirectory, int version) {
        return new File(transactionDirectory, "journal-" + version + ".properties");
    }

    private static void writeActivePointer(File active, String generation, int journalVersion,
            File journal) throws IOException {
        writeTextAtomically(active, generation + "\n" + journalVersion + "\n"
                + digestFile(journal) + "\n");
    }

    private static final class ActivePointer {
        private final String generation;
        private final int journalVersion;
        private final String journalDigest;

        private ActivePointer(String generation, int journalVersion, String journalDigest) {
            this.generation = generation;
            this.journalVersion = journalVersion;
            this.journalDigest = journalDigest;
        }
    }

    private static Properties readProperties(File file) throws IOException {
        if (!file.isFile() || file.length() > 1024 * 1024) {
            throw new IOException("Missing or oversized build transaction metadata: " + file);
        }
        Properties properties = new Properties();
        try (FileInputStream input = new FileInputStream(file)) {
            properties.load(input);
        }
        return properties;
    }

    private static void restoreArtifact(File backup, File output) throws IOException {
        File parent = output.getParentFile();
        if (parent == null) throw new IOException("Build output has no parent: " + output);
        if (!parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not recreate build output directory: " + parent);
        }
        File restore = new File(parent, "." + output.getName() + ".restore-" + UUID.randomUUID());
        try {
            copyRecursively(backup, restore);
            if (!digestArtifact(backup).equals(digestArtifact(restore))) {
                throw new IOException("Restored build artifact failed verification: " + output);
            }
            deleteRecursively(output);
            moveAtomically(restore, output);
        } finally {
            deleteRecursively(restore);
        }
    }

    private static void cleanupOrphanTransactions(File controlDirectory) throws IOException {
        File[] children = controlDirectory.listFiles();
        if (children == null) throw new IOException("Could not list build transaction directory: "
                + controlDirectory);
        for (File child : children) {
            if (child.isDirectory() && child.getName().startsWith("transaction-")) {
                deleteRecursively(child);
            }
        }
    }

    private static File controlDirectoryFor(File workspace) throws IOException {
        String path = workspace.getCanonicalPath();
        String id = digestBytes(path.getBytes(StandardCharsets.UTF_8)).substring(0, 24);
        return new File(workspace.getParentFile(), ".sketchware-build-" + id);
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static File decodeFile(String value) throws IOException {
        if (value == null || value.isEmpty()) throw new IOException("Missing path in build metadata");
        try {
            String path = new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
            File file = new File(path).getCanonicalFile();
            if (!file.isAbsolute() || !file.getPath().equals(path)) {
                throw new IOException("Non-canonical path in build transaction metadata");
            }
            return file;
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid path encoding in build transaction metadata", error);
        }
    }

    private static void writeTextAtomically(File output, String text) throws IOException {
        File temp = new File(output.getParentFile(), output.getName() + ".tmp-" + UUID.randomUUID());
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
        }
        moveAtomically(temp, output);
    }

    private static void writePropertiesAtomically(Properties properties, File output)
            throws IOException {
        File temp = new File(output.getParentFile(), output.getName() + ".write-"
                + UUID.randomUUID());
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            properties.store(stream, "Sketchware committed build metadata");
            stream.getFD().sync();
        }
        try {
            moveAtomically(temp, output);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private static void copyRecursively(File source, File destination) throws IOException {
        if (Files.isSymbolicLink(source.toPath())) {
            throw new IOException("Symbolic links are not supported in build artifacts: " + source);
        }
        if (source.isDirectory()) {
            if (!destination.mkdirs() && !destination.isDirectory()) {
                throw new IOException("Could not create build artifact directory: " + destination);
            }
            File[] children = source.listFiles();
            if (children == null) throw new IOException("Could not list build artifact: " + source);
            for (File child : children) {
                copyRecursively(child, new File(destination, child.getName()));
            }
            return;
        }
        if (!source.isFile()) throw new IOException("Build artifact is not a file: " + source);
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create build artifact parent: " + parent);
        }
        try (FileInputStream input = new FileInputStream(source);
             FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            output.getFD().sync();
        }
    }

    private static void copyFile(File source, File destination) throws IOException {
        copyRecursively(source, destination);
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists()) return;
        if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children == null) throw new IOException("Could not list build artifact: " + file);
            for (File child : children) deleteRecursively(child);
        }
        Files.deleteIfExists(file.toPath());
    }

    private static String digestArtifact(File artifact) throws IOException {
        return digestArtifact(artifact, null);
    }

    private static String digestArtifact(File artifact, TrackedArtifact tracked)
            throws IOException {
        MessageDigest digest = sha256();
        if (artifact.isDirectory()) {
            List<File> files = new ArrayList<>();
            collectFiles(artifact, artifact, files);
            files.sort(Comparator.comparing(file -> relativePath(artifact, file)));
            for (File file : files) {
                byte[] path = relativePath(artifact, file).getBytes(StandardCharsets.UTF_8);
                updateLength(digest, path.length);
                digest.update(path);
                updateFileDigest(digest, file);
            }
        } else if (artifact.isFile()) {
            MessageDigest contentDigest = sha256();
            updateLength(digest, artifact.length());
            try (FileInputStream input = new FileInputStream(artifact)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                    contentDigest.update(buffer, 0, read);
                }
            }
            if (tracked != null) tracked.rawSha256 = toHex(contentDigest.digest());
        } else {
            throw new IOException("Build artifact does not exist: " + artifact);
        }
        String artifactDigest = toHex(digest.digest());
        if (artifact.isDirectory() && tracked != null) tracked.rawSha256 = artifactDigest;
        return artifactDigest;
    }

    private static String digestFile(File file) throws IOException {
        MessageDigest digest = sha256();
        updateFileDigest(digest, file);
        return toHex(digest.digest());
    }

    private static void collectFiles(File root, File directory, List<File> output)
            throws IOException {
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("Could not list build artifact: " + directory);
        for (File child : children) {
            if (Files.isSymbolicLink(child.toPath())) {
                throw new IOException("Symbolic links are not supported in build artifacts: "
                        + child);
            }
            if (child.isDirectory()) collectFiles(root, child, output);
            else if (child.isFile()) output.add(child);
            else throw new IOException("Unexpected build artifact entry: " + child);
        }
    }

    private static String relativePath(File root, File file) {
        return root.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/');
    }

    private static void updateFileDigest(MessageDigest digest, File file) throws IOException {
        updateLength(digest, file.length());
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
    }

    private static void updateLength(MessageDigest digest, long length) {
        for (int i = 7; i >= 0; i--) digest.update((byte) (length >>> (i * 8)));
    }

    private static String digestBytes(byte[] bytes) {
        return toHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }

    private static void moveAtomically(File source, File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create build artifact parent: " + parent);
        }
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    private static void recordTiming(MetricsListener listener, String metric,
            long durationNanos) {
        if (listener == null) return;
        try {
            listener.onTiming(metric, Math.max(0, durationNanos));
        } catch (Throwable ignored) {
        }
    }

    private void recordTiming(String metric, long durationNanos) {
        recordTiming(metricsListener, metric, durationNanos);
    }

    private static final class TrackedArtifact {
        private final File output;
        private final int index;
        private boolean present;
        private String digest;
        private String rawSha256;
        private File stagingFile;

        private TrackedArtifact(File output, int index) {
            this.output = output;
            this.index = index;
        }

        private File backupFile(File transactionDirectory) {
            return new File(new File(transactionDirectory, "snapshots"),
                    Integer.toString(index));
        }
    }

    private static final class BuildArtifactLock {
        private static final ConcurrentHashMap<String, ReentrantLock> PROCESS_LOCKS =
                new ConcurrentHashMap<>();

        private static Lease acquire(File lockFile, BooleanSupplier cancellationRequested)
                throws IOException {
            return acquire(lockFile, cancellationRequested, () -> { }, ignored -> { });
        }

        private static Lease acquire(File lockFile, BooleanSupplier cancellationRequested,
                Runnable waitingForLock, LongConsumer recordWaitNanos) throws IOException {
            String key;
            try {
                key = lockFile.getCanonicalPath();
            } catch (IOException error) {
                throw new IOException("Could not resolve build publication lock", error);
            }
            ReentrantLock processLock = PROCESS_LOCKS.computeIfAbsent(key,
                    ignored -> new ReentrantLock(true));
            long processWaitStartNanos = -1;
            boolean waitRecorded = false;
            try {
                while (true) {
                    long attemptStartNanos = System.nanoTime();
                    if (processLock.tryLock(50, TimeUnit.MILLISECONDS)) {
                        if (processWaitStartNanos >= 0) {
                            recordWaitNanos.accept(System.nanoTime() - processWaitStartNanos);
                            waitRecorded = true;
                        }
                        break;
                    }
                    if (processWaitStartNanos < 0) processWaitStartNanos = attemptStartNanos;
                    waitingForLock.run();
                    try {
                        checkWaitCancellation(cancellationRequested);
                    } catch (IOException cancelled) {
                        recordWaitNanos.accept(System.nanoTime() - processWaitStartNanos);
                        throw cancelled;
                    }
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for build publication lock", error);
            }
            if (processLock.getHoldCount() > 1) {
                if (!waitRecorded) recordWaitNanos.accept(0L);
                return new Lease(processLock, null, null, true);
            }

            File parent = lockFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                processLock.unlock();
                throw new IOException("Could not create publication lock directory: " + parent);
            }
            RandomAccessFile file = null;
            try {
                file = new RandomAccessFile(lockFile, "rw");
                FileChannel channel = file.getChannel();
                long fileWaitStartNanos = -1;
                while (true) {
                    long attemptStartNanos = System.nanoTime();
                    try {
                        checkWaitCancellation(cancellationRequested);
                    } catch (IOException cancelled) {
                        if (fileWaitStartNanos >= 0) {
                            recordWaitNanos.accept(System.nanoTime() - fileWaitStartNanos);
                        }
                        throw cancelled;
                    }
                    FileLock lock = null;
                    try {
                        lock = channel.tryLock();
                    } catch (OverlappingFileLockException ignored) {
                    }
                    if (lock != null) {
                        if (fileWaitStartNanos >= 0) {
                            recordWaitNanos.accept(System.nanoTime() - fileWaitStartNanos);
                            waitRecorded = true;
                        }
                        if (!waitRecorded) recordWaitNanos.accept(0L);
                        return new Lease(processLock, file, lock, false);
                    }
                    if (fileWaitStartNanos < 0) fileWaitStartNanos = attemptStartNanos;
                    waitingForLock.run();
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while waiting for build publication lock",
                                error);
                    }
                }
            } catch (IOException | RuntimeException | Error error) {
                if (file != null) {
                    try {
                        file.close();
                    } catch (IOException closeError) {
                        error.addSuppressed(closeError);
                    }
                }
                processLock.unlock();
                throw error;
            }
        }

        private static void checkWaitCancellation(BooleanSupplier cancellationRequested)
                throws IOException {
            if (cancellationRequested.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new IOException("Cancelled while waiting for build publication lock");
            }
        }

        private static final class Lease implements AutoCloseable {
            private final ReentrantLock processLock;
            private final RandomAccessFile file;
            private final FileLock fileLock;
            private final boolean nested;
            private boolean released;

            private Lease(ReentrantLock processLock, RandomAccessFile file, FileLock fileLock,
                    boolean nested) {
                this.processLock = processLock;
                this.file = file;
                this.fileLock = fileLock;
                this.nested = nested;
            }

            private boolean isNested() {
                return nested;
            }

            private boolean isHeldByCurrentThread() {
                return !released && processLock.isHeldByCurrentThread();
            }

            @Override
            public void close() throws IOException {
                if (released) return;
                if (!processLock.isHeldByCurrentThread()) {
                    throw new IOException("Build publication lock must be released by its owner");
                }
                IOException failure = null;
                if (!nested) {
                    try {
                        fileLock.release();
                    } catch (IOException error) {
                        failure = error;
                    }
                    try {
                        file.close();
                    } catch (IOException error) {
                        if (failure == null) failure = error;
                        else failure.addSuppressed(error);
                    }
                }
                released = true;
                processLock.unlock();
                if (failure != null) throw failure;
            }
        }
    }
}