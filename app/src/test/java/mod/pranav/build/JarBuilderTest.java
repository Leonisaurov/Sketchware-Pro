package mod.pranav.build;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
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