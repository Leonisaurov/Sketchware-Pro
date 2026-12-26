package mod.pranav.build;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ApkZipTimestampNormalizer {
    private static final long END_OF_CENTRAL_DIRECTORY_SIGNATURE = 0x06054b50L;
    private static final long CENTRAL_DIRECTORY_SIGNATURE = 0x02014b50L;
    private static final long LOCAL_FILE_HEADER_SIGNATURE = 0x04034b50L;
    private static final long ZIP32_SENTINEL = 0xffffffffL;
    private static final int END_OF_CENTRAL_DIRECTORY_SIZE = 22;
    private static final int MAX_END_OF_CENTRAL_DIRECTORY_SEARCH =
            END_OF_CENTRAL_DIRECTORY_SIZE + 0xffff;
    private static final int FIXED_DOS_TIME = 0;
    private static final int FIXED_DOS_DATE = 0x0021;

    private ApkZipTimestampNormalizer() {
    }

    public static int normalize(File apk) throws IOException {
        try (RandomAccessFile archive = new RandomAccessFile(apk, "rw")) {
            long endRecordOffset = findEndOfCentralDirectory(archive);
            byte[] endRecord = readAt(archive, endRecordOffset, END_OF_CENTRAL_DIRECTORY_SIZE);
            int diskNumber = unsignedShort(endRecord, 4);
            int centralDirectoryDisk = unsignedShort(endRecord, 6);
            int entriesOnDisk = unsignedShort(endRecord, 8);
            int entryCount = unsignedShort(endRecord, 10);
            long centralDirectorySize = unsignedInt(endRecord, 12);
            long centralDirectoryOffset = unsignedInt(endRecord, 16);

            if (diskNumber != 0 || centralDirectoryDisk != 0 || entriesOnDisk != entryCount) {
                throw new IOException("Multi-disk APK ZIP archives are not supported");
            }
            if (entryCount == 0xffff || centralDirectorySize == ZIP32_SENTINEL
                    || centralDirectoryOffset == ZIP32_SENTINEL) {
                throw new IOException("ZIP64 APK archives are not supported");
            }
            if (centralDirectoryOffset > endRecordOffset
                    || centralDirectorySize != endRecordOffset - centralDirectoryOffset) {
                throw new IOException("Invalid APK ZIP central-directory bounds");
            }

            long centralDirectoryEnd = centralDirectoryOffset + centralDirectorySize;
            long centralPosition = centralDirectoryOffset;
            Set<Long> localHeaderOffsets = new HashSet<>();
            List<EntryTimestamps> entries = new ArrayList<>(entryCount);
            int changedEntries = 0;

            for (int index = 0; index < entryCount; index++) {
                byte[] centralHeader = readAt(archive, centralPosition, 46);
                if (unsignedInt(centralHeader, 0) != CENTRAL_DIRECTORY_SIGNATURE) {
                    throw new IOException("Invalid APK ZIP central-directory entry");
                }

                int flags = unsignedShort(centralHeader, 8);
                int compressionMethod = unsignedShort(centralHeader, 10);
                int centralTime = unsignedShort(centralHeader, 12);
                int centralDate = unsignedShort(centralHeader, 14);
                long compressedSize = unsignedInt(centralHeader, 20);
                long uncompressedSize = unsignedInt(centralHeader, 24);
                int nameLength = unsignedShort(centralHeader, 28);
                int extraLength = unsignedShort(centralHeader, 30);
                int commentLength = unsignedShort(centralHeader, 32);
                int diskStart = unsignedShort(centralHeader, 34);
                long localHeaderOffset = unsignedInt(centralHeader, 42);
                long recordLength = 46L + nameLength + extraLength + commentLength;
                if (recordLength > centralDirectoryEnd - centralPosition) {
                    throw new IOException("APK ZIP central-directory entry exceeds its bounds");
                }
                if (diskStart != 0) {
                    throw new IOException("Multi-disk APK ZIP entries are not supported");
                }
                if (compressedSize == ZIP32_SENTINEL || uncompressedSize == ZIP32_SENTINEL
                        || localHeaderOffset == ZIP32_SENTINEL) {
                    throw new IOException("ZIP64 APK ZIP entries are not supported");
                }
                if (localHeaderOffset >= centralDirectoryOffset
                        || !localHeaderOffsets.add(localHeaderOffset)) {
                    throw new IOException("Invalid or duplicate APK ZIP local-header offset");
                }

                byte[] centralName = readAt(archive, centralPosition + 46, nameLength);
                byte[] localHeader = readAt(archive, localHeaderOffset, 30);
                if (unsignedInt(localHeader, 0) != LOCAL_FILE_HEADER_SIGNATURE) {
                    throw new IOException("Invalid APK ZIP local-file header");
                }
                int localFlags = unsignedShort(localHeader, 6);
                int localCompressionMethod = unsignedShort(localHeader, 8);
                int localTime = unsignedShort(localHeader, 10);
                int localDate = unsignedShort(localHeader, 12);
                int localNameLength = unsignedShort(localHeader, 26);
                int localExtraLength = unsignedShort(localHeader, 28);
                long localDataOffset = localHeaderOffset + 30L + localNameLength + localExtraLength;
                if (localDataOffset > centralDirectoryOffset
                        || compressedSize > centralDirectoryOffset - localDataOffset) {
                    throw new IOException("APK ZIP local-file data exceeds its bounds");
                }
                if (localFlags != flags || localCompressionMethod != compressionMethod
                        || localNameLength != nameLength
                        || !equalBytes(centralName,
                        readAt(archive, localHeaderOffset + 30, localNameLength))) {
                    throw new IOException("APK ZIP local and central entry headers disagree");
                }

                if (localTime != FIXED_DOS_TIME || localDate != FIXED_DOS_DATE
                        || centralTime != FIXED_DOS_TIME || centralDate != FIXED_DOS_DATE) {
                    changedEntries++;
                }
                entries.add(new EntryTimestamps(localHeaderOffset + 10,
                        centralPosition + 12));
                centralPosition += recordLength;
            }

            if (centralPosition != centralDirectoryEnd) {
                throw new IOException("Unexpected data in APK ZIP central directory");
            }

            for (EntryTimestamps entry : entries) {
                writeUnsignedShort(archive, entry.localHeaderOffset, FIXED_DOS_TIME);
                writeUnsignedShort(archive, entry.localHeaderOffset + 2, FIXED_DOS_DATE);
                writeUnsignedShort(archive, entry.centralHeaderOffset, FIXED_DOS_TIME);
                writeUnsignedShort(archive, entry.centralHeaderOffset + 2, FIXED_DOS_DATE);
            }
            return changedEntries;
        }
    }

    private static long findEndOfCentralDirectory(RandomAccessFile archive) throws IOException {
        long length = archive.length();
        if (length < END_OF_CENTRAL_DIRECTORY_SIZE) {
            throw new IOException("APK is too small to contain a ZIP end record");
        }
        int searchLength = (int) Math.min(length, MAX_END_OF_CENTRAL_DIRECTORY_SEARCH);
        long searchOffset = length - searchLength;
        byte[] tail = readAt(archive, searchOffset, searchLength);
        for (int index = tail.length - END_OF_CENTRAL_DIRECTORY_SIZE; index >= 0; index--) {
            if (unsignedInt(tail, index) != END_OF_CENTRAL_DIRECTORY_SIGNATURE) {
                continue;
            }
            int commentLength = unsignedShort(tail, index + 20);
            if (index + END_OF_CENTRAL_DIRECTORY_SIZE + commentLength == tail.length) {
                return searchOffset + index;
            }
        }
        throw new IOException("APK ZIP end-of-central-directory record was not found");
    }

    private static byte[] readAt(RandomAccessFile archive, long offset, int length)
            throws IOException {
        if (offset < 0 || length < 0 || offset > archive.length() - length) {
            throw new IOException("APK ZIP record exceeds file bounds");
        }
        byte[] data = new byte[length];
        archive.seek(offset);
        archive.readFully(data);
        return data;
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

    private static void writeUnsignedShort(RandomAccessFile archive, long offset, int value)
            throws IOException {
        archive.seek(offset);
        archive.write(value & 0xff);
        archive.write((value >>> 8) & 0xff);
    }

    private static boolean equalBytes(byte[] left, byte[] right) {
        if (left.length != right.length) {
            return false;
        }
        for (int index = 0; index < left.length; index++) {
            if (left[index] != right[index]) {
                return false;
            }
        }
        return true;
    }

    private static final class EntryTimestamps {
        private final long localHeaderOffset;
        private final long centralHeaderOffset;

        private EntryTimestamps(long localHeaderOffset, long centralHeaderOffset) {
            this.localHeaderOffset = localHeaderOffset;
            this.centralHeaderOffset = centralHeaderOffset;
        }
    }
}