package mod.pranav.build;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public final class IsolatedProcessCompilerBackendTest {
    @Test
    public void workerRunsPinnedR8AndReturnsValidDex() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File testDirectory = new File(context.getCacheDir(), "r8-worker-" + UUID.randomUUID());
        assertTrue("Could not create fixture directory", testDirectory.mkdirs());
        try {
            File programJar = new File(testDirectory, "program.jar");
            File libraryJar = new File(testDirectory, "library.jar");
            createProgramJar(programJar);
            createLibraryJar(libraryJar);
            File outputDirectory = new File(testDirectory, "dex");
            File mappingOutput = new File(testDirectory, "mapping.txt");
            List<String> progress = Collections.synchronizedList(new ArrayList<>());
            CompilationRequest request = new CompilationRequest("instrumentation-r8-smoke",
                    new String[]{"-keep class sample.Main { public static void main(java.lang.String[]); }"},
                    new String[0], new String[]{libraryJar.getAbsolutePath()},
                    new String[]{programJar.getAbsolutePath()}, 26, 1,
                    outputDirectory.getAbsolutePath(), mappingOutput.getAbsolutePath());

            CompilationResult result = new IsolatedProcessCompilerBackend(context)
                    .compile(request, progress::add);

            assertTrue(result.getDiagnostics().getCategory() + ": "
                    + result.getDiagnostics().getMessage(), result.isSuccess());
            assertEquals(BuildDiagnostics.SUCCESS, result.getDiagnostics().getCategory());
            assertTrue("R8 returned no DEX files", !result.getDexPaths().isEmpty());
            assertTrue("Worker progress was not delivered", progress.stream()
                    .anyMatch(message -> message.contains("R8 is running")));
            assertTrue("Worker did not report its heap limit",
                    result.getDiagnostics().getHeapMaxBytes() > 0);
            List<String> dexClassDescriptors = new ArrayList<>();
            for (String dexPath : result.getDexPaths()) {
                try (FileInputStream input = new FileInputStream(dexPath)) {
                    byte[] magic = new byte[4];
                    assertEquals(4, input.read(magic));
                    assertArrayEquals(new byte[]{'d', 'e', 'x', '\n'}, magic);
                }
                dexClassDescriptors.addAll(readClassDescriptors(new File(dexPath)));
            }
            assertTrue("Kept class is absent from DEX", dexClassDescriptors.contains("Lsample/Main;"));
            assertFalse("Unused class was not removed", dexClassDescriptors.contains("Lsample/Unused;"));
        } finally {
            deleteRecursively(testDirectory);
        }
    }

    @Test
    public void compilerFailureReturnsDiagnosticsWithoutKillingEditorProcess() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File testDirectory = new File(context.getCacheDir(), "r8-worker-failure-" + UUID.randomUUID());
        assertTrue("Could not create fixture directory", testDirectory.mkdirs());
        try {
            File libraryJar = new File(testDirectory, "library.jar");
            createLibraryJar(libraryJar);
            CompilationRequest request = new CompilationRequest("instrumentation-r8-failure",
                    new String[0], new String[0], new String[]{libraryJar.getAbsolutePath()},
                    new String[]{new File(testDirectory, "missing-program.jar").getAbsolutePath()},
                    26, 1, new File(testDirectory, "dex").getAbsolutePath(),
                    new File(testDirectory, "mapping.txt").getAbsolutePath());

            CompilationResult result = new IsolatedProcessCompilerBackend(context)
                    .compile(request, null);

            assertFalse(result.isSuccess());
            assertNotNull(result.getDiagnostics());
            assertFalse(BuildDiagnostics.SERVICE_DIED.equals(result.getDiagnostics().getCategory()));
            assertEquals("pro.sketchware", context.getPackageName());
        } finally {
            deleteRecursively(testDirectory);
        }
    }

    private static void createProgramJar(File output) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(output))) {
            addClass(jar, "sample/Main.class", createClass("sample/Main", "java/lang/Object", true));
            addClass(jar, "sample/Unused.class", createClass("sample/Unused", "java/lang/Object", false));
        }
    }

    private static void createLibraryJar(File output) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(output))) {
            addClass(jar, "java/lang/Object.class", createClass("java/lang/Object", null, false));
            addClass(jar, "java/lang/String.class", createClass("java/lang/String", "java/lang/Object", false));
        }
    }

    private static byte[] createClass(String name, String superName, boolean includeMain) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                name, null, superName, null);
        if (includeMain) {
            MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    "main", "([Ljava/lang/String;)V", null, null);
            method.visitCode();
            method.visitInsn(Opcodes.RETURN);
            method.visitMaxs(0, 1);
            method.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void addClass(JarOutputStream jar, String name, byte[] contents)
            throws Exception {
        jar.putNextEntry(new JarEntry(name));
        jar.write(contents);
        jar.closeEntry();
    }

    private static List<String> readClassDescriptors(File dexFile) throws IOException {
        List<String> descriptors = new ArrayList<>();
        try (RandomAccessFile dex = new RandomAccessFile(dexFile, "r")) {
            int stringIdsSize = readInt(dex, 56);
            int stringIdsOffset = readInt(dex, 60);
            int typeIdsSize = readInt(dex, 64);
            int typeIdsOffset = readInt(dex, 68);
            int classDefsSize = readInt(dex, 96);
            int classDefsOffset = readInt(dex, 100);
            for (int i = 0; i < classDefsSize; i++) {
                dex.seek(classDefsOffset + i * 32L);
                int classIndex = readInt(dex);
                if (classIndex < 0 || classIndex >= typeIdsSize) {
                    throw new IOException("DEX class_idx is outside the type_ids table");
                }
                dex.seek(typeIdsOffset + classIndex * 4L);
                int descriptorIndex = readInt(dex);
                if (descriptorIndex < 0 || descriptorIndex >= stringIdsSize) {
                    throw new IOException("DEX descriptor_idx is outside the string_ids table");
                }
                dex.seek(stringIdsOffset + descriptorIndex * 4L);
                int stringDataOffset = readInt(dex);
                dex.seek(stringDataOffset);
                readUleb128(dex);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                int value;
                while ((value = dex.read()) > 0) {
                    bytes.write(value);
                }
                descriptors.add(bytes.toString(StandardCharsets.UTF_8.name()));
            }
        }
        return descriptors;
    }

    private static int readInt(RandomAccessFile input, long offset) throws IOException {
        input.seek(offset);
        return readInt(input);
    }

    private static int readInt(RandomAccessFile input) throws IOException {
        return input.readUnsignedByte()
                | input.readUnsignedByte() << 8
                | input.readUnsignedByte() << 16
                | input.readUnsignedByte() << 24;
    }

    private static int readUleb128(RandomAccessFile input) throws IOException {
        int value = 0;
        int shift = 0;
        int current;
        do {
            current = input.readUnsignedByte();
            value |= (current & 0x7f) << shift;
            shift += 7;
        } while ((current & 0x80) != 0 && shift < 35);
        return value;
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }
}