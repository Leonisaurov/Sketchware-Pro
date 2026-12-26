package mod.pranav.build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

final class HotSpotResultCache {
    private static final String CACHE_FORMAT = "R8_RESULT_CACHE_V1";
    private static final String MANIFEST_NAME = "manifest.txt";
    private static final String MAPPING_NAME = "mapping.txt";
    private static final long DEFAULT_MAX_BYTES = 128L * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final long MAX_MANIFEST_BYTES = 64 * 1024;
    private static final long STALE_TEMP_MAX_AGE_MS = 24L * 60 * 60 * 1000;
    private static final Object CACHE_LOCK = new Object();
    private static final Pattern EXTERNAL_FILE_DIRECTIVE = Pattern.compile(
            "^\\s*-(?:include|applymapping|obfuscationdictionary|classobfuscationdictionary|"
                    + "packageobfuscationdictionary|printmapping|printusage|printseeds|"
                    + "printconfiguration|printresourceusage|dump|injars|outjars|libraryjars|"
                    + "classpath)(?:\\s|$)", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

    private final File directory;
    private final long maxBytes;

    enum LookupResult {
        HIT,
        MISS,
        INVALIDATED
    }

    HotSpotResultCache(File directory) {
        this(directory, DEFAULT_MAX_BYTES);
    }

    HotSpotResultCache(File directory, long maxBytes) {
        this.directory = directory;
        this.maxBytes = Math.max(0, maxBytes);
    }

    static String keyFor(CompilationRequest request, String r8Version, File r8Jar,
            String runtimeRelease, String runtimeSha256, String abi) throws IOException {
        if (request == null) throw new IOException("Compilation request is missing");
        rejectUntrackedFileDirectives(request);
        MessageDigest digest = newDigest();
        updateString(digest, CACHE_FORMAT);
        updateString(digest, "r8-version");
        updateString(digest, r8Version);
        updateString(digest, "r8-runtime-sha256");
        updateString(digest, runtimeSha256);
        updateString(digest, "runtime-release");
        updateString(digest, runtimeRelease);
        updateString(digest, "runtime-abi");
        updateString(digest, abi);
        updateString(digest, "r8-jar");
        updateFile(digest, r8Jar);
        updateString(digest, "compiler-mode");
        updateString(digest, "release-dex");
        updateString(digest, "min-api");
        updateInt(digest, request.getMinApi());
        updateString(digest, "worker-count");
        updateInt(digest, Math.max(1, request.getWorkerCount()));
        updateStrings(digest, "rules", request.getRules());
        updateFiles(digest, "configuration", request.getConfigFiles());
        updateFiles(digest, "library", request.getLibraryFiles());
        updateFiles(digest, "input", request.getInputFiles());
        return hex(digest.digest());
    }

    boolean restore(String key, File stagedDexDirectory, File stagedMappingFile) {
        return restoreWithStatus(key, stagedDexDirectory, stagedMappingFile) == LookupResult.HIT;
    }

    LookupResult restoreWithStatus(String key, File stagedDexDirectory,
            File stagedMappingFile) {
        synchronized (CACHE_LOCK) {
            return restoreLocked(key, stagedDexDirectory, stagedMappingFile);
        }
    }

    private LookupResult restoreLocked(String key, File stagedDexDirectory,
            File stagedMappingFile) {
        if (!isValidKey(key)) return LookupResult.MISS;
        prune();
        File entryFile = entryFile(key);
        if (!entryFile.isFile() || entryFile.length() > maxBytes) return LookupResult.MISS;
        try {
            restoreEntry(key, entryFile, stagedDexDirectory, stagedMappingFile);
            entryFile.setLastModified(System.currentTimeMillis());
            prune();
            return LookupResult.HIT;
        } catch (IOException | RuntimeException error) {
            try {
                clearDirectory(stagedDexDirectory);
                Files.deleteIfExists(stagedMappingFile.toPath());
                Files.deleteIfExists(entryFile.toPath());
            } catch (IOException ignored) {
            }
            return LookupResult.INVALIDATED;
        }
    }

    boolean store(String key, File dexDirectory, File mappingFile) {
        return store(key, dexDirectory, mappingFile, () -> false);
    }

    boolean store(String key, File dexDirectory, File mappingFile,
            BooleanSupplier cancellationRequested) {
        synchronized (CACHE_LOCK) {
            return storeLocked(key, dexDirectory, mappingFile, cancellationRequested);
        }
    }

    private boolean storeLocked(String key, File dexDirectory, File mappingFile,
            BooleanSupplier cancellationRequested) {
        if (!isValidKey(key) || maxBytes == 0 || !mappingFile.isFile()) return false;
        File[] dexFiles = dexDirectory.listFiles(file -> file.isFile()
                && file.getName().endsWith(".dex"));
        if (dexFiles == null || dexFiles.length == 0) return false;
        List<EntryFile> entries = new ArrayList<>();
        try {
            EntryFile mappingEntry = entry(MAPPING_NAME, mappingFile);
            entries.add(mappingEntry);
            List<File> sortedDexFiles = new ArrayList<>();
            Collections.addAll(sortedDexFiles, dexFiles);
            sortedDexFiles.sort(Comparator.comparing(File::getName));
            Set<String> names = new HashSet<>();
            names.add(MAPPING_NAME);
            long uncompressedBytes = mappingEntry.length;
            for (File dexFile : sortedDexFiles) {
                if (!isSafeDexName(dexFile.getName()) || !names.add(dexFile.getName())) return false;
                EntryFile dexEntry = entry(dexFile.getName(), dexFile);
                uncompressedBytes = addSaturated(uncompressedBytes, dexEntry.length);
                entries.add(dexEntry);
            }
            if (uncompressedBytes > maxBytes || isCancelled(cancellationRequested)) return false;
            String manifest = manifest(key, entries);
            if (!directory.isDirectory() && !directory.mkdirs()) return false;
            if (!prune()) return false;
            File temporary = File.createTempFile(".r8-result-", ".tmp", directory);
            try {
                try (FileOutputStream output = new FileOutputStream(temporary);
                        ZipOutputStream zip = new ZipOutputStream(output)) {
                    writeEntry(zip, MANIFEST_NAME, manifest.getBytes(StandardCharsets.UTF_8));
                    for (EntryFile entry : entries) {
                        if (isCancelled(cancellationRequested)) return false;
                        writeFileEntry(zip, entry, cancellationRequested);
                    }
                    zip.finish();
                    zip.flush();
                    output.getFD().sync();
                }
                if (isCancelled(cancellationRequested) || temporary.length() > maxBytes) {
                    return false;
                }
                Files.move(temporary.toPath(), entryFile(key).toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                if (!prune()) {
                    Files.deleteIfExists(entryFile(key).toPath());
                    return false;
                }
                return true;
            } finally {
                Files.deleteIfExists(temporary.toPath());
            }
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    private void restoreEntry(String key, File entryFile, File stagedDexDirectory,
            File stagedMappingFile) throws IOException {
        clearDirectory(stagedDexDirectory);
        Files.deleteIfExists(stagedMappingFile.toPath());
        if (!stagedDexDirectory.isDirectory() && !stagedDexDirectory.mkdirs()) {
            throw new IOException("Could not create staged DEX directory");
        }
        try (ZipFile zip = new ZipFile(entryFile)) {
            ZipEntry manifestEntry = zip.getEntry(MANIFEST_NAME);
            if (manifestEntry == null || manifestEntry.getSize() < 0
                    || manifestEntry.getSize() > MAX_MANIFEST_BYTES) {
                throw new IOException("Result cache manifest is missing or oversized");
            }
            List<EntryFile> entries = readManifest(zip, manifestEntry, key, maxBytes);
            Set<String> expected = new HashSet<>();
            expected.add(MANIFEST_NAME);
            for (EntryFile entry : entries) expected.add(entry.name);
            Set<String> actual = new HashSet<>();
            Enumeration<? extends ZipEntry> zipEntries = zip.entries();
            while (zipEntries.hasMoreElements()) {
                ZipEntry zipEntry = zipEntries.nextElement();
                if (zipEntry.isDirectory() || !actual.add(zipEntry.getName())
                        || !expected.contains(zipEntry.getName())) {
                    throw new IOException("Result cache contains an unexpected entry");
                }
            }
            if (!actual.equals(expected)) throw new IOException("Result cache is incomplete");

            for (EntryFile entry : entries) {
                ZipEntry zipEntry = zip.getEntry(entry.name);
                File target = MAPPING_NAME.equals(entry.name) ? stagedMappingFile
                        : new File(stagedDexDirectory, entry.name);
                copyAndVerify(zip.getInputStream(zipEntry), target, entry);
            }
        }
    }

    private static List<EntryFile> readManifest(ZipFile zip, ZipEntry manifestEntry, String key,
            long maxBytes)
            throws IOException {
        List<EntryFile> entries = new ArrayList<>();
        boolean headerRead = false;
        boolean keyRead = false;
        boolean mappingRead = false;
        long totalBytes = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                zip.getInputStream(manifestEntry), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!headerRead) {
                    if (!CACHE_FORMAT.equals(line)) throw new IOException("Unknown result cache format");
                    headerRead = true;
                    continue;
                }
                String[] fields = line.split("\\t", -1);
                if (fields.length == 2 && "key".equals(fields[0])) {
                    if (keyRead || !key.equals(fields[1])) throw new IOException("Result cache key mismatch");
                    keyRead = true;
                    continue;
                }
                if (fields.length != 4 || !("mapping".equals(fields[0]) || "dex".equals(fields[0]))) {
                    throw new IOException("Invalid result cache manifest entry");
                }
                String name = fields[1];
                if (("mapping".equals(fields[0]) && (!MAPPING_NAME.equals(name) || mappingRead))
                        || ("dex".equals(fields[0]) && !isSafeDexName(name))) {
                    throw new IOException("Invalid result cache file name");
                }
                long length;
                try {
                    length = Long.parseLong(fields[2]);
                } catch (NumberFormatException error) {
                    throw new IOException("Invalid result cache file length", error);
                }
                if (length < 0 || !isValidDigest(fields[3])) {
                    throw new IOException("Invalid result cache file metadata");
                }
                totalBytes = addSaturated(totalBytes, length);
                if (totalBytes > maxBytes) throw new IOException("Result cache entry exceeds limit");
                entries.add(new EntryFile(name, null, length, fields[3]));
                if ("mapping".equals(fields[0])) mappingRead = true;
            }
        }
        Set<String> names = new HashSet<>();
        for (EntryFile entry : entries) {
            if (!names.add(entry.name)) throw new IOException("Duplicate result cache file");
        }
        boolean hasDex = false;
        for (EntryFile entry : entries) hasDex |= isSafeDexName(entry.name);
        if (!headerRead || !keyRead || !mappingRead || !hasDex) {
            throw new IOException("Result cache manifest is incomplete");
        }
        return entries;
    }

    private static void rejectUntrackedFileDirectives(CompilationRequest request)
            throws IOException {
        for (String rule : request.getRules()) {
            if (EXTERNAL_FILE_DIRECTIVE.matcher(rule).find()) {
                throw new IOException("File-valued ProGuard rules bypass the result cache");
            }
        }
        for (String path : request.getConfigFiles()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(path), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (EXTERNAL_FILE_DIRECTIVE.matcher(line).find()) {
                        throw new IOException("File-valued ProGuard configuration bypasses the result cache");
                    }
                }
            }
        }
    }

    private boolean prune() {
        cleanupStaleTemporaryFiles();
        if (!directory.isDirectory()) return true;
        File[] entries = directory.listFiles(file -> file.isFile() && file.getName().endsWith(".zip"));
        if (entries == null) return false;
        List<File> sorted = new ArrayList<>();
        Collections.addAll(sorted, entries);
        sorted.sort(Comparator.comparingLong(File::lastModified));
        long total = 0;
        for (File entry : sorted) total = addSaturated(total, entry.length());
        for (File entry : sorted) {
            if (total <= maxBytes) break;
            long length = entry.length();
            if (entry.delete()) total = Math.max(0, total - length);
        }
        return total <= maxBytes;
    }

    private void cleanupStaleTemporaryFiles() {
        File[] temporaryFiles = directory.listFiles(file -> file.isFile()
                && file.getName().startsWith(".r8-result-") && file.getName().endsWith(".tmp"));
        if (temporaryFiles == null) return;
        long cutoff = System.currentTimeMillis() - STALE_TEMP_MAX_AGE_MS;
        for (File temporary : temporaryFiles) {
            if (temporary.lastModified() < cutoff) temporary.delete();
        }
    }

    private File entryFile(String key) {
        return new File(directory, key + ".zip");
    }

    private static EntryFile entry(String name, File file) throws IOException {
        if (!isSafeName(name)) throw new IOException("Unsafe result cache file name");
        long beforeLength = file.length();
        long beforeModified = file.lastModified();
        String digest = digestFile(file);
        if (file.length() != beforeLength || file.lastModified() != beforeModified) {
            throw new IOException("Compilation output changed while caching");
        }
        return new EntryFile(name, file, beforeLength, digest);
    }

    private static String manifest(String key, List<EntryFile> entries) {
        StringBuilder text = new StringBuilder(CACHE_FORMAT).append('\n')
                .append("key\t").append(key).append('\n');
        for (EntryFile entry : entries) {
            text.append(MAPPING_NAME.equals(entry.name) ? "mapping" : "dex").append('\t')
                    .append(entry.name).append('\t').append(entry.length).append('\t')
                    .append(entry.sha256).append('\n');
        }
        return text.toString();
    }

    private static void writeEntry(ZipOutputStream zip, String name, byte[] bytes)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0);
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void writeFileEntry(ZipOutputStream zip, EntryFile entry,
            BooleanSupplier cancellationRequested) throws IOException {
        ZipEntry zipEntry = new ZipEntry(entry.name);
        zipEntry.setTime(0);
        zip.putNextEntry(zipEntry);
        MessageDigest digest = newDigest();
        long length = 0;
        try (InputStream input = new FileInputStream(entry.file)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (isCancelled(cancellationRequested)) throw new IOException("Cache store cancelled");
                zip.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                length = addSaturated(length, read);
            }
        }
        zip.closeEntry();
        if (length != entry.length || !entry.sha256.equals(hex(digest.digest()))) {
            throw new IOException("Compilation output changed while caching");
        }
    }

    private static void copyAndVerify(InputStream input, File target, EntryFile entry)
            throws IOException {
        MessageDigest digest = newDigest();
        long length = 0;
        try (InputStream source = input; FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = source.read(buffer)) != -1) {
                length = addSaturated(length, read);
                if (length > entry.length) throw new IOException("Result cache file is oversized");
                output.write(buffer, 0, read);
                digest.update(buffer, 0, read);
            }
            output.getFD().sync();
        }
        if (length != entry.length || !entry.sha256.equals(hex(digest.digest()))) {
            throw new IOException("Result cache checksum mismatch");
        }
    }

    private static void updateFiles(MessageDigest digest, String role, String[] paths)
            throws IOException {
        updateString(digest, role);
        updateInt(digest, paths.length);
        for (int i = 0; i < paths.length; i++) {
            updateInt(digest, i);
            updateFile(digest, new File(paths[i]));
        }
    }

    private static void updateStrings(MessageDigest digest, String role, String[] values) {
        updateString(digest, role);
        updateInt(digest, values.length);
        for (int i = 0; i < values.length; i++) {
            updateInt(digest, i);
            updateString(digest, values[i]);
        }
    }

    private static void updateFile(MessageDigest digest, File input) throws IOException {
        File file = input.getCanonicalFile();
        if (!file.isFile() || !file.canRead()) {
            throw new IOException("Compiler input is not a readable file: " + file.getName());
        }
        long beforeLength = file.length();
        long beforeModified = file.lastModified();
        updateString(digest, file.getName());
        updateString(digest, file.getCanonicalPath());
        updateString(digest, digestFile(file));
        updateLong(digest, beforeLength);
        if (file.length() != beforeLength || file.lastModified() != beforeModified) {
            throw new IOException("Compiler input changed while hashing: " + file.getName());
        }
    }

    private static String digestFile(File file) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static MessageDigest newDigest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception error) {
            throw new IOException("SHA-256 is unavailable", error);
        }
    }

    private static void updateString(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        updateInt(digest, bytes.length);
        digest.update(bytes);
    }

    private static void updateInt(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void updateLong(MessageDigest digest, long value) {
        for (int shift = 56; shift >= 0; shift -= 8) digest.update((byte) (value >>> shift));
    }

    private static long addSaturated(long first, long second) {
        if (second > Long.MAX_VALUE - first) return Long.MAX_VALUE;
        return first + second;
    }

    private static boolean isCancelled(BooleanSupplier cancellationRequested) {
        try {
            return cancellationRequested != null && cancellationRequested.getAsBoolean();
        } catch (RuntimeException error) {
            return true;
        }
    }

    private static boolean isValidKey(String key) {
        return key != null && key.matches("[a-f0-9]{64}");
    }

    private static boolean isValidDigest(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    private static boolean isSafeName(String name) {
        return name != null && name.matches("[A-Za-z0-9_.-]+")
                && name.equals(new File(name).getName());
    }

    private static boolean isSafeDexName(String name) {
        return isSafeName(name) && name.endsWith(".dex");
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format("%02x", item & 0xff));
        return value.toString();
    }

    private static void clearDirectory(File directory) throws IOException {
        if (!Files.exists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("Could not list staged DEX directory");
        for (File child : children) deleteRecursively(child);
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) throw new IOException("Could not list result cache path");
            for (File child : children) deleteRecursively(child);
        }
        Files.delete(file.toPath());
    }

    private static final class EntryFile {
        final String name;
        final File file;
        final long length;
        final String sha256;

        EntryFile(String name, File file, long length, String sha256) {
            this.name = name;
            this.file = file;
            this.length = length;
            this.sha256 = sha256;
        }
    }
}