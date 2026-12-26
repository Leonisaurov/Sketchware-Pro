package mod.pranav.build;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
            assertTrue("Worker did not report its requested R8 worker count",
                    result.getDiagnostics().getRequestedWorkerCount() > 0);
            assertTrue("Worker did not report its configured R8 worker count",
                    result.getDiagnostics().getConfiguredWorkerCount() > 0);
            assertTrue("Worker count exceeded the request",
                    result.getDiagnostics().getConfiguredWorkerCount()
                            <= result.getDiagnostics().getRequestedWorkerCount());
            assertTrue("R8 returned no DEX files", !result.getDexPaths().isEmpty());
            assertTrue("Worker progress was not delivered", progress.stream()
                    .anyMatch(message -> message.equals("R8 worker started")));
            assertTrue("Worker did not report its heap limit",
                    result.getDiagnostics().getHeapMaxBytes() > 0);
            assertTrue("Worker process PSS was not reported",
                    result.getDiagnostics().getProcessPssKb() > 0);
            int workerPid = result.getDiagnostics().getProcessPid();
            assertTrue("Worker PID was not returned", workerPid > 0);
            assertTrue("R8 ran in the editor process", workerPid != Process.myPid());
            assertTrue("Compiler process retained memory after completion",
                    awaitWorkerExit(context, workerPid));
            assertTrue("R8 mapping was not published", mappingOutput.isFile());
            assertNoStagingArtifacts(testDirectory);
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

            IsolatedProcessCompilerBackend backend = new IsolatedProcessCompilerBackend(context);
            CompilationResult result = backend.compile(request, null);

            assertFalse(result.isSuccess());
            assertNotNull(result.getDiagnostics());
            assertFalse(BuildDiagnostics.SERVICE_DIED.equals(result.getDiagnostics().getCategory()));
            assertFalse("Failed compilation left a DEX directory",
                    new File(testDirectory, "dex").exists());
            assertFalse("Failed compilation left a mapping file",
                    new File(testDirectory, "mapping.txt").exists());
            assertTrue("Failed worker PID was not recorded",
                    result.getDiagnostics().getProcessPid() > 0);
            assertTrue("Failed worker process PSS was not reported",
                    result.getDiagnostics().getProcessPssKb() > 0);
            assertTrue("Failed compiler process retained memory",
                    awaitWorkerExit(context, result.getDiagnostics().getProcessPid()));

            File programJar = new File(testDirectory, "program.jar");
            createProgramJar(programJar);
            CompilationRequest retryRequest = new CompilationRequest("instrumentation-r8-retry",
                    new String[]{"-keep class sample.Main { public static void main(java.lang.String[]); }"},
                    new String[0], new String[]{libraryJar.getAbsolutePath()},
                    new String[]{programJar.getAbsolutePath()}, 26, 1,
                    new File(testDirectory, "retry-dex").getAbsolutePath(),
                    new File(testDirectory, "retry-mapping.txt").getAbsolutePath());
            CompilationResult retryResult = backend.compile(retryRequest, null);
            assertTrue(retryResult.getDiagnostics().getCategory() + ": "
                    + retryResult.getDiagnostics().getMessage(), retryResult.isSuccess());
            assertEquals("pro.sketchware", context.getPackageName());
        } finally {
            deleteRecursively(testDirectory);
        }
    }

    @Test
    public void oversizedRequestIsRejectedBeforeBinderTransaction() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        char[] oversizedRule = new char[CompilerProtocol.MAX_IPC_MESSAGE_BYTES + 1024];
        java.util.Arrays.fill(oversizedRule, 'x');
        CompilationRequest request = new CompilationRequest("oversized-request",
                new String[]{new String(oversizedRule)}, new String[0], new String[0],
                new String[0], 26, 1, new File(context.getCacheDir(), "unused-dex").getPath(),
                new File(context.getCacheDir(), "unused-mapping.txt").getPath());

        CompilationResult result = new IsolatedProcessCompilerBackend(context)
                .compile(request, null);

        assertFalse(result.isSuccess());
        assertEquals(BuildDiagnostics.INVALID_REQUEST, result.getDiagnostics().getCategory());
    }

    @Test
    public void cancellationAfterWorkerConnectDoesNotPublishDexOrFallBack() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File testDirectory = new File(context.getCacheDir(), "r8-worker-cancel-" + UUID.randomUUID());
        assertTrue("Could not create fixture directory", testDirectory.mkdirs());
        try {
            File programJar = new File(testDirectory, "program.jar");
            File libraryJar = new File(testDirectory, "library.jar");
            createProgramJar(programJar);
            createLibraryJar(libraryJar);
            File outputDirectory = new File(testDirectory, "dex");
            File mappingOutput = new File(testDirectory, "mapping.txt");
            CompilationRequest request = new CompilationRequest("instrumentation-r8-cancel",
                    new String[]{"-keep class sample.Main { public static void main(java.lang.String[]); }"},
                    new String[0], new String[]{libraryJar.getAbsolutePath()},
                    new String[]{programJar.getAbsolutePath()}, 26, 1,
                    outputDirectory.getAbsolutePath(), mappingOutput.getAbsolutePath());
            IsolatedProcessCompilerBackend backend = new IsolatedProcessCompilerBackend(context);
            AtomicBoolean cancelled = new AtomicBoolean();

            CompilationResult result = backend.compile(request, message -> {
                if ("R8 worker started".equals(message) && cancelled.compareAndSet(false, true)) {
                    backend.cancel();
                }
            });

            assertTrue("Worker connection was not observed", cancelled.get());
            assertFalse(result.isSuccess());
            assertEquals(BuildDiagnostics.CANCELLED, result.getDiagnostics().getCategory());
            assertFalse("Cancelled compile published DEX", outputDirectory.exists());
            assertFalse("Cancelled compile published mapping", mappingOutput.exists());
            assertTrue("Compiler process retained memory after cancellation",
                    awaitCompilerProcessExit(context));
        } finally {
            deleteRecursively(testDirectory);
        }
    }

    @Test
    public void concurrentRequestsAreSerializedWithoutLosingEitherCompilation() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File testDirectory = new File(context.getCacheDir(), "r8-worker-busy-" + UUID.randomUUID());
        assertTrue("Could not create fixture directory", testDirectory.mkdirs());
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            File programJar = new File(testDirectory, "program.jar");
            File libraryJar = new File(testDirectory, "library.jar");
            createProgramJar(programJar, 5000);
            createLibraryJar(libraryJar);
            CountDownLatch firstWorkerStarted = new CountDownLatch(1);
            CountDownLatch secondWorkerStarted = new CountDownLatch(1);
            CompilationRequest firstRequest = new CompilationRequest("instrumentation-r8-first",
                    new String[]{"-keep class sample.Main { public static void main(java.lang.String[]); }"},
                    new String[0], new String[]{libraryJar.getAbsolutePath()},
                    new String[]{programJar.getAbsolutePath()}, 26, 1,
                    new File(testDirectory, "first-dex").getAbsolutePath(),
                    new File(testDirectory, "first-mapping.txt").getAbsolutePath());
            CompilationRequest secondRequest = new CompilationRequest("instrumentation-r8-second",
                    new String[]{"-keep class sample.Main { public static void main(java.lang.String[]); }"},
                    new String[0], new String[]{libraryJar.getAbsolutePath()},
                    new String[]{programJar.getAbsolutePath()}, 26, 1,
                    new File(testDirectory, "second-dex").getAbsolutePath(),
                    new File(testDirectory, "second-mapping.txt").getAbsolutePath());

            Future<CompilationResult> first = callers.submit(() ->
                    new IsolatedProcessCompilerBackend(context).compile(firstRequest, message -> {
                        if ("R8 worker started".equals(message)) firstWorkerStarted.countDown();
                    }));
            assertTrue("First compiler worker did not start",
                    firstWorkerStarted.await(10, TimeUnit.SECONDS));
            Future<CompilationResult> second = callers.submit(() ->
                    new IsolatedProcessCompilerBackend(context).compile(secondRequest, message -> {
                        if ("R8 worker started".equals(message)) secondWorkerStarted.countDown();
                    }));
            CompilationResult firstResult = first.get(60, TimeUnit.SECONDS);
            assertTrue(firstResult.getDiagnostics().getCategory() + ": "
                    + firstResult.getDiagnostics().getMessage(), firstResult.isSuccess());
            assertTrue("Queued compiler worker did not start",
                    secondWorkerStarted.await(10, TimeUnit.SECONDS));
            CompilationResult secondResult = second.get(60, TimeUnit.SECONDS);
            assertTrue(secondResult.getDiagnostics().getCategory() + ": "
                    + secondResult.getDiagnostics().getMessage(), secondResult.isSuccess());
            assertTrue(new File(testDirectory, "first-dex/classes.dex").isFile());
            assertTrue(new File(testDirectory, "second-dex/classes.dex").isFile());
        } finally {
            callers.shutdownNow();
            deleteRecursively(testDirectory);
        }
    }

    @Test
    public void lateResponseCannotCompleteANewerRequestSession() {
        IsolatedProcessCompilerBackend.CompileSession cancelled =
                new IsolatedProcessCompilerBackend.CompileSession("cancelled-request", null);
        IsolatedProcessCompilerBackend.CompileSession current =
                new IsolatedProcessCompilerBackend.CompileSession("current-request", null);
        CompilationResult lateResult = CompilationResult.failure(
                BuildDiagnostics.invalidRequest("late response"), null);

        current.complete(cancelled.requestId, lateResult);

        assertNull(current.result.get());
        assertEquals(1, current.resultSignal.getCount());
    }

    private static void createProgramJar(File output) throws Exception {
        createProgramJar(output, 0);
    }

    private static void createProgramJar(File output, int generatedClassCount) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(output))) {
            addClass(jar, "sample/Main.class", createClass("sample/Main", "java/lang/Object", true));
            addClass(jar, "sample/Unused.class", createClass("sample/Unused", "java/lang/Object", false));
            for (int i = 0; i < generatedClassCount; i++) {
                String className = "sample/Generated" + i;
                addClass(jar, className + ".class",
                        createClass(className, "java/lang/Object", false));
            }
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

    private static boolean awaitWorkerExit(Context context, int pid) throws InterruptedException {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            List<ActivityManager.RunningAppProcessInfo> processes =
                    activityManager.getRunningAppProcesses();
            boolean stillRunning = processes != null && processes.stream().anyMatch(process ->
                    process.pid == pid && process.processName.endsWith(":r8_compiler"));
            if (!stillRunning) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private static boolean awaitCompilerProcessExit(Context context) throws InterruptedException {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(
                Context.ACTIVITY_SERVICE);
        String workerProcessName = context.getPackageName() + ":r8_compiler";
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            List<ActivityManager.RunningAppProcessInfo> processes =
                    activityManager.getRunningAppProcesses();
            boolean running = processes != null && processes.stream().anyMatch(process ->
                    workerProcessName.equals(process.processName));
            if (!running) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private static void assertNoStagingArtifacts(File directory) {
        File[] files = directory.listFiles();
        assertNotNull("Could not inspect R8 output directory", files);
        for (File file : files) {
            assertFalse("Leftover R8 staging artifact: " + file.getName(),
                    file.getName().endsWith(".tmp") || file.getName().endsWith(".backup")
                            || file.getName().endsWith(".publish"));
        }
    }
}