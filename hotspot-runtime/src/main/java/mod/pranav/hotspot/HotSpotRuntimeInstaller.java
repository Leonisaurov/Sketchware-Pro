package mod.pranav.hotspot;

import android.content.Context;
import android.os.Build;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public final class HotSpotRuntimeInstaller {
    private static final String ASSET_ROOT = "hotspot/";
    private final Context context;

    public HotSpotRuntimeInstaller(Context context) {
        this.context = context.getApplicationContext();
    }

    public RuntimeFiles prepare() throws IOException {
        Properties metadata = loadMetadata();
        String abi = metadata.getProperty("runtime_abi", "");
        if (!isAbiSupported(abi)) {
            throw new IOException("HotSpot runtime ABI " + abi
                    + " does not match this device: " + java.util.Arrays.toString(Build.SUPPORTED_ABIS));
        }

        String runtimeSha = required(metadata, "runtime_sha256");
        String r8Version = required(metadata, "r8_version");
        String r8Sha = required(metadata, "r8_sha256");
        File workspace = new File(context.getFilesDir(), "hotspot-runtime");
        if (!workspace.isDirectory() && !workspace.mkdirs()) {
            throw new IOException("Could not create HotSpot runtime directory");
        }
        File runtime = new File(workspace, "runtime");
        File prefix = new File(runtime, "lib/jvm/java-25-openjdk");
        File javaBinary = new File(prefix, "bin/java");
        File marker = new File(runtime, ".runtime-sha256");
        if (!javaBinary.isFile() || !marker.isFile()
                || !runtimeSha.equals(readText(marker).trim())) {
            installRuntime(runtime, runtimeSha);
        }

        File r8Jar = copyAssetIfMissing("r8-" + r8Version + ".jar",
                new File(workspace, "r8-" + r8Version + ".jar"), r8Sha);
        File notices = copyAssetIfMissing("THIRD_PARTY_NOTICES.txt",
                new File(workspace, "THIRD_PARTY_NOTICES.txt"), null);
        return new RuntimeFiles(workspace, runtime, runtime, prefix, javaBinary, r8Jar, notices,
                abi, metadata.getProperty("runtime_release", "unknown"), r8Version,
                runtimeSha, r8Sha);
    }

    private Properties loadMetadata() throws IOException {
        Properties metadata = new Properties();
        try (InputStream input = context.getAssets().open(ASSET_ROOT + "runtime-metadata.properties")) {
            metadata.load(input);
        }
        return metadata;
    }

    private static String required(Properties metadata, String key) throws IOException {
        String value = metadata.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            throw new IOException("HotSpot runtime metadata is missing " + key);
        }
        return value.trim();
    }

    private static boolean isAbiSupported(String abi) {
        for (String supported : Build.SUPPORTED_ABIS) {
            if (supported.equals(abi)) return true;
        }
        return false;
    }

    private void installRuntime(File runtime, String expectedSha) throws IOException {
        File staging = new File(runtime.getParentFile(), "runtime.extracting");
        deleteRecursively(staging);
        if (!staging.mkdirs()) throw new IOException("Could not stage OpenJDK runtime");
        verifyAssetSha256(ASSET_ROOT + "openjdk-runtime.tar.xz", expectedSha);
        List<HardLink> hardLinks = new ArrayList<>();
        Path stagingPath = staging.getCanonicalFile().toPath();
        Path runtimePrefix = stagingPath.resolve("lib/jvm/java-25-openjdk");
        Files.createDirectories(runtimePrefix);
        try (InputStream input = context.getAssets().open(ASSET_ROOT + "openjdk-runtime.tar.xz");
                XZCompressorInputStream xz = new XZCompressorInputStream(input);
                TarArchiveInputStream tar = new TarArchiveInputStream(xz)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                String name = entry.getName();
                if (!name.startsWith("openjdk-25/")) continue;
                String relative = name.substring("openjdk-25/".length());
                if (!shouldExtract(relative)) continue;
                Path target = safeResolve(runtimePrefix, relative);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else if (entry.isSymbolicLink()) {
                    createSymbolicLink(runtimePrefix, target, entry.getLinkName());
                } else if (entry.isLink()) {
                    hardLinks.add(new HardLink(target, entry.getLinkName()));
                } else if (entry.isFile()) {
                    Files.createDirectories(target.getParent());
                    try (FileOutputStream output = new FileOutputStream(target.toFile())) {
                        copy(tar, output);
                    }
                    target.toFile().setReadable(true, false);
                    target.toFile().setExecutable((entry.getMode() & 0111) != 0, false);
                }
            }
        }
        for (HardLink link : hardLinks) {
            String targetName = link.linkName.startsWith("openjdk-25/")
                    ? link.linkName.substring("openjdk-25/".length()) : link.linkName;
            Path source = safeResolve(runtimePrefix, targetName);
            if (!Files.isRegularFile(source)) {
                throw new IOException("OpenJDK runtime contains an unresolved hard link");
            }
            Files.createDirectories(link.path.getParent());
            Files.createLink(link.path, source);
        }
        File javaBinary = runtimePrefix.resolve("bin/java").toFile();
        if (!javaBinary.isFile() || !javaBinary.setExecutable(true, false)) {
            throw new IOException("OpenJDK Java launcher is missing or not executable");
        }
        try (FileOutputStream marker = new FileOutputStream(new File(staging, ".runtime-sha256"))) {
            marker.write(expectedSha.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            marker.getFD().sync();
        }
        deleteRecursively(runtime);
        if (!staging.renameTo(runtime)) {
            throw new IOException("Could not publish extracted OpenJDK runtime");
        }
    }

    private File copyAssetIfMissing(String assetName, File destination, String expectedSha)
            throws IOException {
        if (!destination.isFile() || (expectedSha != null
                && !expectedSha.equals(sha256(destination)))) {
            File partial = new File(destination.getParentFile(), destination.getName() + ".part");
            try (InputStream input = context.getAssets().open(ASSET_ROOT + assetName);
                    FileOutputStream output = new FileOutputStream(partial)) {
                copy(input, output);
                output.getFD().sync();
            }
            if (expectedSha != null && !expectedSha.equals(sha256(partial))) {
                partial.delete();
                throw new IOException("SHA-256 mismatch for bundled " + assetName);
            }
            if (destination.exists() && !destination.delete()) {
                partial.delete();
                throw new IOException("Could not replace bundled file " + destination);
            }
            if (!partial.renameTo(destination)) {
                partial.delete();
                throw new IOException("Could not publish bundled file " + destination);
            }
        }
        return destination;
    }

    private void verifyAssetSha256(String asset, String expected) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream input = context.getAssets().open(asset)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        if (!expected.equals(hex(digest.digest()))) {
            throw new IOException("SHA-256 mismatch for bundled OpenJDK runtime");
        }
    }

    private static String sha256(File file) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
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

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format("%02x", item & 0xff));
        return value.toString();
    }

    private static boolean shouldExtract(String path) {
        if (path.equals("release") || path.equals("bin/java")) return true;
        if (path.startsWith("conf/")) return true;
        if (path.equals("LICENSE") || path.equals("NOTICE") || path.startsWith("legal/")) return true;
        if (!path.startsWith("lib/")) return false;
        return !path.endsWith(".jmod") && !path.endsWith(".jsa")
                && !path.endsWith(".zip") && !path.endsWith("ct.sym");
    }

    private static Path safeResolve(Path root, String relative) throws IOException {
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root)) throw new IOException("Unsafe path in runtime archive");
        return resolved;
    }

    private static void createSymbolicLink(Path root, Path link, String target)
            throws IOException {
        Path targetPath = Paths.get(target);
        if (targetPath.isAbsolute()
                || !link.getParent().resolve(targetPath).normalize().startsWith(root)) {
            throw new IOException("Unsafe symbolic link in runtime archive");
        }
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, targetPath);
    }

    private static String readText(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) file.length()];
            int offset = 0;
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read < 0) break;
                offset += read;
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static void deleteRecursively(File file) throws IOException {
        Path path = file.toPath();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isSymbolicLink(path) && file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        Files.delete(path);
    }

    private static void copy(InputStream input, FileOutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
    }

    public static final class RuntimeFiles {
        public final File workspace;
        public final File runtime;
        public final File prefix;
        public final File jdkHome;
        public final File javaBinary;
        public final File r8Jar;
        public final File notices;
        public final String abi;
        public final String runtimeRelease;
        public final String r8Version;
        public final String runtimeSha256;
        public final String r8Sha256;

        RuntimeFiles(File workspace, File runtime, File prefix, File jdkHome, File javaBinary,
                File r8Jar, File notices, String abi, String runtimeRelease, String r8Version,
                String runtimeSha256, String r8Sha256) {
            this.workspace = workspace;
            this.runtime = runtime;
            this.prefix = prefix;
            this.jdkHome = jdkHome;
            this.javaBinary = javaBinary;
            this.r8Jar = r8Jar;
            this.notices = notices;
            this.abi = abi;
            this.runtimeRelease = runtimeRelease;
            this.r8Version = r8Version;
            this.runtimeSha256 = runtimeSha256;
            this.r8Sha256 = r8Sha256;
        }
    }

    private static final class HardLink {
        final Path path;
        final String linkName;

        HardLink(Path path, String linkName) {
            this.path = path;
            this.linkName = linkName;
        }
    }
}