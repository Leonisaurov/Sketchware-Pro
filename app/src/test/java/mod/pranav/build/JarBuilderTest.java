package mod.pranav.build;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

    private static void setLastModifiedRecursively(File file, long lastModified) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            assertTrue(children != null);
            for (File child : children) setLastModifiedRecursively(child, lastModified);
        }
        assertTrue("Could not set test timestamp for " + file, file.setLastModified(lastModified));
    }
}