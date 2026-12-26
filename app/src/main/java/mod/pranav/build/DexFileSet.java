package mod.pranav.build;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Utilities for validating and ordering indexed DEX output sets. */
public final class DexFileSet {
    private static final int DEX_HEADER_SIZE = 0x70;
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final Set<String> DEX_VERSIONS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("035", "037", "038", "039", "040", "041")));

    private DexFileSet() {
    }

    /** Lists a complete, validated indexed DEX set in numeric order. */
    public static List<File> listValidatedDexFiles(File directory) throws IOException {
        return listDexFiles(directory, true, true);
    }

    /** Lists indexed DEX files in a mixed build directory, ignoring non-DEX entries. */
    public static List<File> listNamedDexFiles(File directory) throws IOException {
        return listDexFiles(directory, false, true);
    }

    /** Lists indexed DEX filenames and sizes without parsing contents for telemetry. */
    public static List<File> listNamedDexFilesForMetrics(File directory) throws IOException {
        return listDexFiles(directory, false, false);
    }

    private static List<File> listDexFiles(File directory, boolean rejectUnexpectedEntries,
            boolean validateContents)
            throws IOException {
        if (!directory.exists()) return new ArrayList<>();
        if (!directory.isDirectory()) {
            throw new IOException("DEX output is not a directory: " + directory);
        }
        File[] entries = directory.listFiles();
        if (entries == null) throw new IOException("Could not list DEX output: " + directory);

        List<IndexedDex> dexFiles = new ArrayList<>();
        for (File entry : entries) {
            if (!entry.isFile()) {
                if (rejectUnexpectedEntries || entry.getName().endsWith(".dex")) {
                    throw new IOException("Unexpected entry in DEX output: " + entry);
                }
                continue;
            }
            int dexNumber = dexNumber(entry.getName());
            if (dexNumber < 1) {
                if (rejectUnexpectedEntries || entry.getName().endsWith(".dex")) {
                    throw new IOException("Unexpected file in DEX output: " + entry);
                }
                continue;
            }
            if (validateContents) validateDexFile(entry);
            dexFiles.add(new IndexedDex(entry, dexNumber));
        }
        dexFiles.sort(Comparator.comparingInt(indexedDex -> indexedDex.number));

        List<File> ordered = new ArrayList<>(dexFiles.size());
        for (int i = 0; i < dexFiles.size(); i++) {
            IndexedDex dex = dexFiles.get(i);
            if (dex.number != i + 1) {
                throw new IOException("DEX output is missing classes" + (i + 1) + ".dex");
            }
            ordered.add(dex.file);
        }
        return ordered;
    }

    /** Maps input DEXes to the consecutive entry names expected by an APK. */
    public static List<ApkEntry> apkEntries(List<File> dexFiles) throws IOException {
        if (dexFiles == null) throw new IllegalArgumentException("DEX files are required");
        List<ApkEntry> entries = new ArrayList<>(dexFiles.size());
        Set<String> paths = new HashSet<>();
        for (int i = 0; i < dexFiles.size(); i++) {
            File dexFile = dexFiles.get(i);
            if (dexFile == null || !dexFile.isFile()) {
                throw new IOException("APK DEX input is missing: " + dexFile);
            }
            String path = dexFile.getCanonicalPath();
            if (!paths.add(path)) {
                throw new IOException("Duplicate APK DEX input: " + dexFile);
            }
            validateDexFile(dexFile);
            String name = i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex";
            entries.add(new ApkEntry(dexFile, name));
        }
        return entries;
    }

    /** Verifies that an APK contains exactly the expected indexed DEX entries and bytes. */
    public static void validateApkDexEntries(File apk, List<ApkEntry> expectedEntries)
            throws IOException {
        if (apk == null || !apk.isFile()) throw new IOException("APK file is missing: " + apk);
        if (expectedEntries == null) {
            throw new IllegalArgumentException("Expected APK DEX entries are required");
        }

        List<String> actualNames = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.indexOf('/') < 0 && name.endsWith(".dex")) {
                    if (!isIndexedDexFileName(name)) {
                        throw new IOException("Unexpected APK DEX entry: " + name);
                    }
                    actualNames.add(name);
                }
            }

            List<String> expectedNames = new ArrayList<>(expectedEntries.size());
            for (ApkEntry expected : expectedEntries) expectedNames.add(expected.getName());
            if (!expectedNames.equals(actualNames)) {
                throw new IOException("APK DEX entries do not match the compiled generation: "
                        + "expected " + expectedNames + ", found " + actualNames);
            }

            for (ApkEntry expected : expectedEntries) {
                String expectedDigest = validateDexFileAndGetSha256(expected.getFile());
                ZipEntry actual = zip.getEntry(expected.getName());
                if (actual == null || actual.isDirectory()
                        || actual.getSize() != expected.getFile().length()) {
                    throw new IOException("Missing or invalid APK DEX entry: "
                            + expected.getName());
                }
                if (!expectedDigest.equals(digestStream(zip.getInputStream(actual)))) {
                    throw new IOException("APK DEX contents differ from the compiled input: "
                            + expected.getName());
                }
            }
        }
    }

    /** Validates the DEX header, bounds, signature, and checksum. */
    public static void validateDexFile(File dexFile) throws IOException {
        validateDexFileAndGetSha256(dexFile);
    }

    private static String validateDexFileAndGetSha256(File dexFile) throws IOException {
        long length = dexFile.length();
        if (!dexFile.isFile() || length < DEX_HEADER_SIZE || length > 0xffffffffL) {
            throw new IOException("Invalid DEX file length: " + dexFile);
        }

        byte[] header = new byte[DEX_HEADER_SIZE];
        try (RandomAccessFile input = new RandomAccessFile(dexFile, "r")) {
            input.readFully(header);
        }
        String version = new String(header, 4, 3, java.nio.charset.StandardCharsets.US_ASCII);
        if (header[0] != 'd' || header[1] != 'e' || header[2] != 'x' || header[3] != '\n'
                || header[7] != 0 || !DEX_VERSIONS.contains(version)) {
            throw new IOException("Invalid DEX magic: " + dexFile);
        }

        ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        long endianTag = unsignedInt(fields, 40);
        if (endianTag == 0x78563412L) {
            fields.order(ByteOrder.BIG_ENDIAN);
        } else if (endianTag != 0x12345678L) {
            throw new IOException("Invalid DEX endian tag: " + dexFile);
        }
        long declaredLength = unsignedInt(fields, 32);
        long headerSize = unsignedInt(fields, 36);
        if (declaredLength != length || headerSize != DEX_HEADER_SIZE) {
            throw new IOException("Invalid DEX header fields: " + dexFile);
        }
        long linkSize = unsignedInt(fields, 44);
        long linkOffset = unsignedInt(fields, 48);
        if ((linkSize == 0 && linkOffset != 0)
                || (linkSize > 0 && (linkOffset < DEX_HEADER_SIZE
                || linkOffset + linkSize > length))) {
            throw new IOException("Invalid DEX link bounds: " + dexFile);
        }
        validateSection(fields, 56, 60, 4, length, dexFile);
        validateSection(fields, 64, 68, 4, length, dexFile);
        validateSection(fields, 72, 76, 4, length, dexFile);
        validateSection(fields, 80, 84, 4, length, dexFile);
        validateSection(fields, 88, 92, 4, length, dexFile);
        validateSection(fields, 96, 100, 4, length, dexFile);
        long mapOffset = unsignedInt(fields, 52);
        if (mapOffset != 0 && (mapOffset < DEX_HEADER_SIZE || mapOffset >= length
                || mapOffset % 4 != 0)) {
            throw new IOException("Invalid DEX map offset: " + dexFile);
        }
        long dataSize = unsignedInt(fields, 104);
        long dataOffset = unsignedInt(fields, 108);
        if ((dataSize == 0 && dataOffset != 0)
                || (dataSize > 0 && (dataOffset < DEX_HEADER_SIZE
                || dataOffset % 4 != 0 || dataOffset + dataSize > length))) {
            throw new IOException("Invalid DEX data bounds: " + dexFile);
        }

        byte[] expectedSignature = Arrays.copyOfRange(header, 12, 32);
        long expectedChecksum = unsignedInt(fields, 8);
        MessageDigest signature = sha1();
        MessageDigest contentDigest = sha256();
        contentDigest.update(header, 0, 12);
        Adler32 checksum = new Adler32();
        byte[] buffer = new byte[64 * 1024];
        long offset = 12;
        try (java.io.InputStream input = Files.newInputStream(dexFile.toPath())) {
            long skipped = 0;
            while (skipped < 12) {
                long count = input.skip(12 - skipped);
                if (count <= 0) throw new IOException("Could not read DEX header: " + dexFile);
                skipped += count;
            }
            int read;
            while ((read = input.read(buffer)) != -1) {
                checksum.update(buffer, 0, read);
                contentDigest.update(buffer, 0, read);
                int signatureStart = (int) Math.max(0, 32 - offset);
                if (signatureStart < read) {
                    signature.update(buffer, signatureStart, read - signatureStart);
                }
                offset += read;
            }
        }
        if (checksum.getValue() != expectedChecksum
                || !Arrays.equals(signature.digest(), expectedSignature)) {
            throw new IOException("DEX signature or checksum mismatch: " + dexFile);
        }
        return toHex(contentDigest.digest());
    }

    private static int dexNumber(String name) {
        if ("classes.dex".equals(name)) return 1;
        if (!name.matches("classes(?:[2-9]|[1-9][0-9]+)\\.dex")) return -1;
        try {
            return Integer.parseInt(name.substring("classes".length(),
                    name.length() - ".dex".length()));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    public static boolean isIndexedDexFileName(String name) {
        return name != null && dexNumber(name) > 0;
    }

    private static void validateSection(ByteBuffer fields, int sizeOffset, int offsetOffset,
            int alignment, long fileLength, File dexFile) throws IOException {
        long count = unsignedInt(fields, sizeOffset);
        long offset = unsignedInt(fields, offsetOffset);
        long itemSize = sizeOffset == 72 ? 12 : sizeOffset == 80 ? 8
                : sizeOffset == 88 ? 8 : sizeOffset == 96 ? 32 : 4;
        if ((count == 0 && offset != 0)
                || (count > 0 && (offset < DEX_HEADER_SIZE || offset % alignment != 0
                || count > (fileLength - offset) / itemSize))) {
            throw new IOException("Invalid DEX section bounds: " + dexFile);
        }
    }

    private static long unsignedInt(ByteBuffer buffer, int offset) {
        return buffer.getInt(offset) & 0xffffffffL;
    }

    private static MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String digestStream(InputStream input) throws IOException {
        try (InputStream source = input) {
            MessageDigest digest = sha256();
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = source.read(buffer)) != -1) digest.update(buffer, 0, read);
            return toHex(digest.digest());
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String toHex(byte[] hash) {
        char[] result = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            int value = hash[i] & 0xff;
            result[i * 2] = HEX_DIGITS[value >>> 4];
            result[i * 2 + 1] = HEX_DIGITS[value & 0x0f];
        }
        return new String(result);
    }

    private static final class IndexedDex {
        private final File file;
        private final int number;

        private IndexedDex(File file, int number) {
            this.file = file;
            this.number = number;
        }
    }

    public static final class ApkEntry {
        private final File file;
        private final String name;

        private ApkEntry(File file, String name) {
            this.file = file;
            this.name = name;
        }

        public File getFile() {
            return file;
        }

        public String getName() {
            return name;
        }
    }
}