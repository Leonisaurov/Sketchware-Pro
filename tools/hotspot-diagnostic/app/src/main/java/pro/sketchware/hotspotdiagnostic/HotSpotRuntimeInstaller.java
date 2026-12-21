package pro.sketchware.hotspotdiagnostic;

import android.content.Context;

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

final class HotSpotRuntimeInstaller {
    private static final String ASSET_ROOT = "hotspot/";
    private static final String RUNTIME_PREFIX = "openjdk-25/";
    private final Context context;
    private Properties metadata;

    HotSpotRuntimeInstaller(Context context) {
        this.context = context.getApplicationContext();
    }

    RuntimeFiles prepare() throws IOException {
        Properties runtimeMetadata = loadMetadata();
        if (!BuildConfig.HOTSPOT_ABI.equals(runtimeMetadata.getProperty("runtime_abi"))) {
            throw new IOException("Bundled runtime ABI does not match this APK");
        }

        File workspace = new File(context.getFilesDir(), "hotspot-diagnostic");
        if (!workspace.isDirectory() && !workspace.mkdirs()) {
            throw new IOException("Could not create runtime directory");
        }
        File runtime = new File(workspace, "runtime");
        File jdkHome = new File(runtime, "lib/jvm/java-25-openjdk");
        File runtimeJava = new File(jdkHome, "bin/java");
        File marker = new File(runtime, ".runtime-sha256");
        String expectedRuntimeSha = runtimeMetadata.getProperty("runtime_sha256");
        if (!runtimeJava.isFile() || !marker.isFile()
                || !expectedRuntimeSha.equals(readText(marker).trim())) {
            installRuntime(workspace, runtime, expectedRuntimeSha);
        }

        File r8Jar = new File(workspace, "r8-9.4.26.jar");
        copyAssetIfMissing(ASSET_ROOT + "r8-9.4.26.jar", r8Jar,
                runtimeMetadata.getProperty("r8_sha256"));
        File libraryJar = copyFixture(workspace, "library.jar");
        File notices = copyAssetIfMissing(ASSET_ROOT + "THIRD_PARTY_NOTICES.txt",
                new File(workspace, "THIRD_PARTY_NOTICES.txt"), null);
        return new RuntimeFiles(workspace, runtime, jdkHome,
                new File(jdkHome, "bin/java"), r8Jar, libraryJar, notices);
    }

    File copyProgramFixture(RuntimeFiles runtime, int classCount) throws IOException {
        File source = new File(runtime.workspace, "fixtures/program-" + classCount + ".jar");
        if (source.isFile()) return source;
        String assetPath = ASSET_ROOT + "fixtures/program-" + classCount + ".jar";
        return copyAssetIfMissing(assetPath, source, null);
    }

    private void installRuntime(File workspace, File runtime, String expectedSha) throws IOException {
        File staging = new File(workspace, "runtime.extracting");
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
                if (!name.startsWith(RUNTIME_PREFIX)) continue;
                String relative = name.substring(RUNTIME_PREFIX.length());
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
            String targetName = link.linkName.startsWith(RUNTIME_PREFIX)
                    ? link.linkName.substring(RUNTIME_PREFIX.length()) : link.linkName;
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
        }
        deleteRecursively(runtime);
        if (!staging.renameTo(runtime)) {
            throw new IOException("Could not publish extracted OpenJDK runtime");
        }
    }

    private Properties loadMetadata() throws IOException {
        if (metadata != null) return metadata;
        metadata = new Properties();
        try (InputStream input = context.getAssets().open(ASSET_ROOT + "runtime-metadata.properties")) {
            metadata.load(input);
        }
        return metadata;
    }

    private File copyFixture(File workspace, String name) throws IOException {
        File fixtureDirectory = new File(workspace, "fixtures");
        if (!fixtureDirectory.isDirectory() && !fixtureDirectory.mkdirs()) {
            throw new IOException("Could not create fixture directory");
        }
        return copyAssetIfMissing(ASSET_ROOT + "fixtures/" + name,
                new File(fixtureDirectory, name), null);
    }

    private File copyAssetIfMissing(String asset, File destination, String expectedSha)
            throws IOException {
        if (!destination.isFile() || (expectedSha != null && !expectedSha.equals(sha256(destination)))) {
            File partial = new File(destination.getParentFile(), destination.getName() + ".part");
            try (InputStream input = context.getAssets().open(asset);
                    FileOutputStream output = new FileOutputStream(partial)) {
                copy(input, output);
            }
            if (expectedSha != null && !expectedSha.equals(sha256(partial))) {
                partial.delete();
                throw new IOException("SHA-256 mismatch for bundled " + asset);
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
        if (targetPath.isAbsolute() || !link.getParent().resolve(targetPath).normalize().startsWith(root)) {
            throw new IOException("Unsafe symbolic link in runtime archive");
        }
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, targetPath);
    }

    private static String readText(File file) throws IOException {
        byte[] bytes = new byte[(int) file.length()];
        try (InputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read < 0) break;
                offset += read;
            }
        }
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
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

    static final class RuntimeFiles {
        final File workspace;
        final File prefix;
        final File jdkHome;
        final File javaBinary;
        final File r8Jar;
        final File libraryJar;
        final File notices;

        RuntimeFiles(File workspace, File prefix, File jdkHome, File javaBinary, File r8Jar,
                File libraryJar, File notices) {
            this.workspace = workspace;
            this.prefix = prefix;
            this.jdkHome = jdkHome;
            this.javaBinary = javaBinary;
            this.r8Jar = r8Jar;
            this.libraryJar = libraryJar;
            this.notices = notices;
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