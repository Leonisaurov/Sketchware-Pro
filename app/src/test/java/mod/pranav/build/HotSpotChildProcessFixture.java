package mod.pranav.build;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.zip.Adler32;

public final class HotSpotChildProcessFixture {
    private static final int FIXTURE_DEX_SIZE = 140;
    private static final int DEX_HEADER_SIZE = 112;

    private HotSpotChildProcessFixture() {}

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        switch (mode) {
            case "heap-space":
                reportRuntime(args[3]);
                writePartialOutputs(new File(args[1]), new File(args[2]));
                byte[] oversized = new byte[64 * 1024 * 1024];
                System.out.println(oversized.length);
                break;
            case "success":
                reportRuntime(args[3]);
                writeSuccessfulOutputs(new File(args[1]), new File(args[2]));
                break;
            case "hang":
                reportRuntime(args[3]);
                writePartialOutputs(new File(args[1]), new File(args[2]));
                System.out.println("READY");
                System.out.flush();
                Thread.sleep(120_000);
                break;
            case "syntax-error":
                fail(2, "Syntax error: unexpected token");
                break;
            case "missing-dependency":
                fail(3, "NoClassDefFoundError: example/MissingType");
                break;
            case "invalid-configuration":
                fail(4, "Invalid configuration: unsupported option");
                break;
            default:
                fail(5, "Unknown fixture mode: " + mode);
        }
    }

    private static void reportRuntime(String workerCount) {
        System.out.println("FIXTURE_WORKERS=" + workerCount);
        System.out.println("FIXTURE_HEAP_MAX=" + Runtime.getRuntime().maxMemory());
        System.out.flush();
    }

    private static void writePartialOutputs(File outputDirectory, File mappingFile)
            throws Exception {
        Files.createDirectories(outputDirectory.toPath());
        Files.write(new File(outputDirectory, "partial.dex").toPath(),
                new byte[]{1, 2, 3});
        Files.write(mappingFile.toPath(), "partial mapping\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void writeSuccessfulOutputs(File outputDirectory, File mappingFile)
            throws Exception {
        Files.createDirectories(outputDirectory.toPath());
        byte[] dex = minimalDex();
        Files.write(new File(outputDirectory, "classes.dex").toPath(), dex);
        Files.write(new File(outputDirectory, "classes2.dex").toPath(), dex);
        Files.write(mappingFile.toPath(), "# successful one-worker fixture\n"
                .getBytes(StandardCharsets.UTF_8));
        System.out.println("FIXTURE_OUTPUTS=2-dex-files-and-mapping");
    }

    private static byte[] minimalDex() throws Exception {
        ByteBuffer dex = ByteBuffer.allocate(FIXTURE_DEX_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        dex.put(new byte[]{'d', 'e', 'x', '\n', '0', '3', '5', 0});
        dex.position(32);
        dex.putInt(FIXTURE_DEX_SIZE);
        dex.putInt(DEX_HEADER_SIZE);
        dex.putInt(0x12345678);
        dex.putInt(0);
        dex.putInt(0);
        dex.putInt(DEX_HEADER_SIZE);
        for (int section = 0; section < 6; section++) {
            dex.putInt(0);
            dex.putInt(0);
        }
        dex.putInt(FIXTURE_DEX_SIZE - DEX_HEADER_SIZE);
        dex.putInt(DEX_HEADER_SIZE);
        dex.position(DEX_HEADER_SIZE);
        dex.putInt(2);
        dex.putShort((short) 0);
        dex.putShort((short) 0);
        dex.putInt(1);
        dex.putInt(0);
        dex.putShort((short) 0x1000);
        dex.putShort((short) 0);
        dex.putInt(1);
        dex.putInt(DEX_HEADER_SIZE);

        byte[] bytes = dex.array();
        byte[] signature = MessageDigest.getInstance("SHA-1")
                .digest(Arrays.copyOfRange(bytes, 32, bytes.length));
        System.arraycopy(signature, 0, bytes, 12, signature.length);
        Adler32 checksum = new Adler32();
        checksum.update(bytes, 12, bytes.length - 12);
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(8, (int) checksum.getValue());
        return bytes;
    }

    private static void fail(int exitCode, String message) {
        System.err.println(message);
        System.exit(exitCode);
    }
}