package mod.pranav.build;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

public final class ApkZipTimestampNormalizerTest {
    @Test
    public void normalizingDifferentEntryTimesProducesIdenticalArchivesAndPreservesContent()
            throws Exception {
        File root = Files.createTempDirectory("apk-zip-timestamps").toFile();
        try {
            File first = createArchive(root, "first.apk", 1_700_000_000_000L);
            File second = createArchive(root, "second.apk", 1_700_000_120_000L);
            assertFalse(Arrays.equals(Files.readAllBytes(first.toPath()),
                    Files.readAllBytes(second.toPath())));

            assertEquals(2, ApkZipTimestampNormalizer.normalize(first));
            assertEquals(2, ApkZipTimestampNormalizer.normalize(second));
            assertArrayEquals(Files.readAllBytes(first.toPath()),
                    Files.readAllBytes(second.toPath()));
            assertEquals(0, ApkZipTimestampNormalizer.normalize(first));

            try (ZipFile zip = new ZipFile(first)) {
                assertArrayEquals("manifest payload".getBytes(StandardCharsets.UTF_8),
                        readEntry(zip, "AndroidManifest.xml"));
                assertArrayEquals("dex payload".getBytes(StandardCharsets.UTF_8),
                        readEntry(zip, "classes.dex"));
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void malformedLaterEntryDoesNotPartiallyRewriteEarlierTimestamps() throws Exception {
        File root = Files.createTempDirectory("apk-zip-timestamps-malformed").toFile();
        try {
            File apk = createArchive(root, "malformed.apk", 1_700_000_000_000L);
            byte[] archive = Files.readAllBytes(apk.toPath());
            int endRecordOffset = findEndOfCentralDirectory(archive);
            long centralDirectoryOffset = unsignedInt(archive, endRecordOffset + 16);
            int firstEntryNameLength = unsignedShort(archive, (int) centralDirectoryOffset + 28);
            int firstEntryExtraLength = unsignedShort(archive, (int) centralDirectoryOffset + 30);
            int firstEntryCommentLength = unsignedShort(archive, (int) centralDirectoryOffset + 32);
            int secondEntryOffset = (int) centralDirectoryOffset + 46 + firstEntryNameLength
                    + firstEntryExtraLength + firstEntryCommentLength;
            Arrays.fill(archive, secondEntryOffset, secondEntryOffset + 4, (byte) 0);
            Files.write(apk.toPath(), archive);

            byte[] before = Files.readAllBytes(apk.toPath());
            assertThrows(IOException.class, () -> ApkZipTimestampNormalizer.normalize(apk));
            assertArrayEquals(before, Files.readAllBytes(apk.toPath()));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void rejectsZip64WithoutChangingTheArchive() throws Exception {
        File root = Files.createTempDirectory("apk-zip-timestamps-zip64").toFile();
        try {
            File apk = createArchive(root, "zip64.apk", 1_700_000_000_000L);
            byte[] archive = Files.readAllBytes(apk.toPath());
            int endRecordOffset = findEndOfCentralDirectory(archive);
            ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(endRecordOffset + 10, (short) 0xffff);
            Files.write(apk.toPath(), archive);

            byte[] before = Files.readAllBytes(apk.toPath());
            assertThrows(IOException.class, () -> ApkZipTimestampNormalizer.normalize(apk));
            assertArrayEquals(before, Files.readAllBytes(apk.toPath()));
        } finally {
            deleteRecursively(root);
        }
    }

    private static File createArchive(File root, String name, long timestamp) throws IOException {
        File archive = new File(root, name);
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(archive))) {
            output.setComment("APK timestamp test comment");
            addEntry(output, "AndroidManifest.xml", "manifest payload", timestamp);
            addEntry(output, "classes.dex", "dex payload", timestamp + 2_000);
        }
        return archive;
    }

    private static void addEntry(ZipOutputStream output, String name, String content,
            long timestamp) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(timestamp);
        output.putNextEntry(entry);
        output.write(content.getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }

    private static byte[] readEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IOException("Missing test ZIP entry " + name);
        }
        try (InputStream input = zip.getInputStream(entry)) {
            return input.readAllBytes();
        }
    }

    private static int findEndOfCentralDirectory(byte[] archive) {
        for (int index = archive.length - 22; index >= 0; index--) {
            if (unsignedInt(archive, index) == 0x06054b50L
                    && index + 22 + unsignedShort(archive, index + 20) == archive.length) {
                return index;
            }
        }
        throw new AssertionError("ZIP end-of-central-directory record was not found");
    }

    private static int unsignedShort(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    private static long unsignedInt(byte[] data, int offset) {
        return (data[offset] & 0xffL)
                | ((data[offset + 1] & 0xffL) << 8)
                | ((data[offset + 2] & 0xffL) << 16)
                | ((data[offset + 3] & 0xffL) << 24);
    }

    private static void deleteRecursively(File file) throws IOException {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        Files.deleteIfExists(file.toPath());
    }
}