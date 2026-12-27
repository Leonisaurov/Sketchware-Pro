package mod.pranav.build;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class JarBuilderTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void generatedJarIsStableAcrossFileOrderAndTimestamps() throws Exception {
        File firstRoot = temporaryFolder.newFolder("first");
        File secondRoot = temporaryFolder.newFolder("second");
        File firstClasses = createClassTree(firstRoot, false, 1_600_000_000_000L);
        File secondClasses = createClassTree(secondRoot, true, 1_800_000_000_000L);

        JarBuilder.INSTANCE.generateJar(firstClasses);
        JarBuilder.INSTANCE.generateJar(secondClasses);

        assertArrayEquals(Files.readAllBytes(new File(firstRoot, "classes.jar").toPath()),
                Files.readAllBytes(new File(secondRoot, "classes.jar").toPath()));
    }

    @Test
    public void countsProgramClassesDuringTheExistingJarTraversal() throws Exception {
        File classes = temporaryFolder.newFolder("compiled-classes");
        File packageDirectory = new File(classes, "com/example");
        assertTrue(packageDirectory.mkdirs());
        Files.write(new File(packageDirectory, "Main.class").toPath(),
                new byte[]{1, 2, 3});
        Files.write(new File(packageDirectory, "Helper.class").toPath(),
                new byte[]{4, 5, 6});
        Files.write(new File(packageDirectory, "metadata.txt").toPath(),
                "not a class".getBytes(StandardCharsets.UTF_8));

        int classCount = JarBuilder.INSTANCE.generateJar(classes);

        assertEquals(2, classCount);
        int jarClassCount = 0;
        try (ZipFile jar = new ZipFile(new File(classes.getParentFile(), "classes.jar"))) {
            Enumeration<? extends ZipEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                if (entries.nextElement().getName().endsWith(".class")) jarClassCount++;
            }
        }
        assertEquals(classCount, jarClassCount);
    }

    @Test
    public void copiesLargeEntriesWithoutReusingStaleBufferBytes() throws Exception {
        File classes = temporaryFolder.newFolder("large-class-tree");
        File packageDirectory = new File(classes, "com/example");
        assertTrue(packageDirectory.mkdirs());
        byte[] largeClass = new byte[150_000];
        byte[] smallClass = new byte[777];
        for (int index = 0; index < largeClass.length; index++) {
            largeClass[index] = (byte) (index % 251);
        }
        for (int index = 0; index < smallClass.length; index++) {
            smallClass[index] = (byte) (255 - index % 251);
        }
        Files.write(new File(packageDirectory, "Large.class").toPath(), largeClass);
        Files.write(new File(packageDirectory, "Small.class").toPath(), smallClass);

        assertEquals(2, JarBuilder.INSTANCE.generateJar(classes));
        try (ZipFile jar = new ZipFile(new File(classes.getParentFile(), "classes.jar"))) {
            assertArrayEquals(largeClass, readEntry(jar, "com/example/Large.class"));
            assertArrayEquals(smallClass, readEntry(jar, "com/example/Small.class"));
        }
    }

    @Test
    public void reusesCopyBufferAndReducesAllocationPerEntry() throws Exception {
        int classCount = 1_000;
        int repetitions = 3;
        File root = temporaryFolder.newFolder("allocation-comparison");
        File classes = new File(root, "classes");
        assertTrue(classes.mkdir());
        byte[] classBytes = new byte[64];
        for (int index = 0; index < classCount; index++) {
            Files.write(new File(classes, String.format(java.util.Locale.ROOT,
                    "C%05d.class", index)).toPath(), classBytes);
        }

        ThreadAllocationMeter allocationMeter = new ThreadAllocationMeter();
        writeLegacyCopyJar(classes);
        JarBuilder.INSTANCE.generateJar(classes);

        long[] legacyAllocations = new long[repetitions];
        long[] optimizedAllocations = new long[repetitions];
        for (int repetition = 0; repetition < repetitions; repetition++) {
            long legacyStart = allocationMeter.allocatedBytes();
            assertEquals(classCount, writeLegacyCopyJar(classes));
            legacyAllocations[repetition] = allocationMeter.allocatedBytes() - legacyStart;
            long optimizedStart = allocationMeter.allocatedBytes();
            assertEquals(classCount, JarBuilder.INSTANCE.generateJar(classes));
            optimizedAllocations[repetition] = allocationMeter.allocatedBytes() - optimizedStart;
        }
        Arrays.sort(legacyAllocations);
        Arrays.sort(optimizedAllocations);
        long legacyAllocatedBytes = legacyAllocations[repetitions / 2];
        long optimizedAllocatedBytes = optimizedAllocations[repetitions / 2];
        long savedBytes = legacyAllocatedBytes - optimizedAllocatedBytes;
        System.out.println("JarBuilder allocation comparison: repetitions=" + repetitions
                + " classes=" + classCount
                + " legacyBytes=" + legacyAllocatedBytes
                + " optimizedBytes=" + optimizedAllocatedBytes
                + " savedBytes=" + savedBytes);

        assertTrue("Expected shared buffering to save at least 8,000 bytes per class file",
                savedBytes >= classCount * 8_000L);
        assertEquals(classCount, JarBuilder.INSTANCE.countClassEntries(
                new File(root, "classes.jar")));
        assertEquals(classCount, JarBuilder.INSTANCE.countClassEntries(
                new File(root, "legacy.jar")));
    }

    @Test
    public void countsClassEntriesFromAdditionalProgramJars() throws Exception {
        File programJar = new File(temporaryFolder.newFolder("program-jars"), "feature.jar");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(
                programJar.toPath()))) {
            output.putNextEntry(new ZipEntry("com/example/Feature.class"));
            output.closeEntry();
            output.putNextEntry(new ZipEntry("META-INF/feature.txt"));
            output.closeEntry();
        }

        assertEquals(1, JarBuilder.INSTANCE.countClassEntries(programJar));
    }

    private File createClassTree(File root, boolean reverseOrder, long lastModified)
            throws IOException {
        File classes = new File(root, "classes");
        assertTrue(classes.mkdirs());
        if (reverseOrder) {
            writeClass(classes, "z/Second.class", "second-class");
            writeClass(classes, "a/First.class", "first-class");
        } else {
            writeClass(classes, "a/First.class", "first-class");
            writeClass(classes, "z/Second.class", "second-class");
        }
        setLastModifiedRecursively(classes, lastModified);
        return classes;
    }

    private static void writeClass(File root, String relativePath, String content)
            throws IOException {
        File file = new File(root, relativePath);
        assertTrue(file.getParentFile().mkdirs() || file.getParentFile().isDirectory());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readEntry(ZipFile jar, String name) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = jar.getInputStream(jar.getEntry(name))) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static int writeLegacyCopyJar(File classes) throws IOException {
        File jarFile = new File(classes.getParentFile(), "legacy.jar");
        File[] classFiles = classes.listFiles();
        assertTrue(classFiles != null);
        Arrays.sort(classFiles);
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(jarFile))) {
            for (File classFile : classFiles) {
                ZipEntry entry = new ZipEntry(classFile.getName());
                entry.setTime(0L);
                output.putNextEntry(entry);
                try (BufferedInputStream input = new BufferedInputStream(
                        new FileInputStream(classFile))) {
                    byte[] copyBuffer = new byte[1024];
                    int read;
                    while ((read = input.read(copyBuffer)) != -1) {
                        output.write(copyBuffer, 0, read);
                    }
                }
                output.closeEntry();
            }
        }
        return classFiles.length;
    }

    private static final class ThreadAllocationMeter {
        private final Object bean;
        private final Method getThreadAllocatedBytes;
        private final long threadId = Thread.currentThread().getId();

        private ThreadAllocationMeter() throws Exception {
            Class<?> beanType = Class.forName("com.sun.management.ThreadMXBean");
            Class<?> managementFactory = Class.forName("java.lang.management.ManagementFactory");
            bean = managementFactory.getMethod("getThreadMXBean").invoke(null);
            assertTrue(beanType.isInstance(bean));
            assertTrue((Boolean) beanType.getMethod("isThreadAllocatedMemorySupported")
                    .invoke(bean));
            beanType.getMethod("setThreadAllocatedMemoryEnabled", boolean.class)
                    .invoke(bean, true);
            getThreadAllocatedBytes = beanType.getMethod("getThreadAllocatedBytes", long.class);
        }

        private long allocatedBytes() throws Exception {
            return (Long) getThreadAllocatedBytes.invoke(bean, threadId);
        }
    }

    private static void setLastModifiedRecursively(File file, long lastModified) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            assertTrue(children != null);
            for (File child : children) setLastModifiedRecursively(child, lastModified);
        }
        assertTrue("Could not set test timestamp for " + file, file.setLastModified(lastModified));
    }
}