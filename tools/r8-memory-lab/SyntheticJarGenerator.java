import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** Generates deterministic program jars with a configurable reachable class prefix. */
public final class SyntheticJarGenerator {
    private static final String PACKAGE = "bench/";
    private static final String CLASS_FORMAT = "C%06d";
    private static final String UNUSED_PACKAGE = "bench/unused/";
    private static final String UNUSED_CLASS_FORMAT = "U%06d";
    private static final int[] MIXED_FANOUTS = {1, 8, 2, 16, 4, 1, 32, 2};

    private SyntheticJarGenerator() {}

    public static void main(String[] args) throws IOException {
        if (args.length == 2 && args[0].equals("--library")) {
            writeMinimalLibrary(Path.of(args[1]));
            return;
        }
        if (args.length < 2 || args.length > 4) {
            throw new IllegalArgumentException(
                    "usage: SyntheticJarGenerator <class-count> <output.jar> "
                            + "[binary|wide|deep|mixed] [reachable-count] "
                            + "| --library <output.jar>");
        }

        int classCount = Integer.parseInt(args[0]);
        if (classCount < 1 || classCount > 1_000_000) {
            throw new IllegalArgumentException("class-count must be between 1 and 1000000");
        }
        String shape = args.length >= 3 ? args[2] : "binary";
        if (args.length == 4 && !shape.equals("binary")) {
            throw new IllegalArgumentException("reachable-count is supported only for binary graphs");
        }
        if (!shape.equals("binary") && !shape.equals("wide")
                && !shape.equals("deep") && !shape.equals("mixed")) {
            throw new IllegalArgumentException("shape must be binary, wide, deep, or mixed");
        }
        int reachableCount = args.length == 4 ? Integer.parseInt(args[3]) : classCount;
        if (reachableCount < 1 || reachableCount > classCount) {
            throw new IllegalArgumentException("reachable-count must be between 1 and class-count");
        }

        Path output = Path.of(args[1]);
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(output))) {
            DataOutputStream data = new DataOutputStream(jar);
            int nextChildIndex = 1;
            for (int i = 0; i < classCount; i++) {
                String name = className(i, reachableCount);
                String[] children;
                if (shape.equals("binary")) {
                    if (i >= reachableCount) {
                        children = new String[0];
                    } else {
                        String firstChild = classNameIfPresent(i, 1, reachableCount);
                        String secondChild = classNameIfPresent(i, 2, reachableCount);
                        children = firstChild == null ? new String[0]
                                : secondChild == null ? new String[]{firstChild}
                                : new String[]{firstChild, secondChild};
                    }
                } else {
                    int fanout = fanout(shape, i);
                    int childCount = Math.min(fanout, classCount - nextChildIndex);
                    children = new String[childCount];
                    for (int child = 0; child < childCount; child++) {
                        children[child] = className(nextChildIndex++);
                    }
                }
                JarEntry entry = new JarEntry(name + ".class");
                entry.setTime(0L);
                jar.putNextEntry(entry);
                writeClass(data, name, children);
                data.flush();
                jar.closeEntry();
            }
        }
    }

    private static void writeMinimalLibrary(Path output) throws IOException {
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(output))) {
            DataOutputStream data = new DataOutputStream(jar);
            writeLibraryEntry(jar, data, "java/lang/Object", SyntheticJarGenerator::writeObjectClass);
            writeLibraryEntry(jar, data, "java/lang/String", SyntheticJarGenerator::writeStringClass);
            writeLibraryEntry(jar, data, "android/util/Log", SyntheticJarGenerator::writeLogClass);
        }
    }

    private static void writeLibraryEntry(
            JarOutputStream jar, DataOutputStream out, String name, ClassWriter writer) throws IOException {
        JarEntry entry = new JarEntry(name + ".class");
        entry.setTime(0L);
        jar.putNextEntry(entry);
        writer.write(out);
        out.flush();
        jar.closeEntry();
    }

    private static void writeObjectClass(DataOutputStream out) throws IOException {
        writeClassHeader(out, 3);
        writeUtf8(out, "java/lang/Object");
        out.writeByte(7); out.writeShort(1);
        out.writeShort(0x0021);                // public, ACC_SUPER
        out.writeShort(2);
        out.writeShort(0);                     // java.lang.Object has no superclass
        writeEmptyClassBody(out);
    }

    private static void writeStringClass(DataOutputStream out) throws IOException {
        writeClassHeader(out, 5);
        writeUtf8(out, "java/lang/String");
        out.writeByte(7); out.writeShort(1);
        writeUtf8(out, "java/lang/Object");
        out.writeByte(7); out.writeShort(3);
        out.writeShort(0x0031);                // public, final, ACC_SUPER
        out.writeShort(2);
        out.writeShort(4);
        writeEmptyClassBody(out);
    }

    private static void writeLogClass(DataOutputStream out) throws IOException {
        writeClassHeader(out, 7);
        writeUtf8(out, "android/util/Log");
        out.writeByte(7); out.writeShort(1);
        writeUtf8(out, "java/lang/Object");
        out.writeByte(7); out.writeShort(3);
        writeUtf8(out, "d");
        writeUtf8(out, "(Ljava/lang/String;Ljava/lang/String;)I");
        out.writeShort(0x0021);                // public, ACC_SUPER
        out.writeShort(2);
        out.writeShort(4);
        out.writeShort(0);                     // interfaces
        out.writeShort(0);                     // fields
        out.writeShort(1);                     // methods
        out.writeShort(0x0109);                // public static native
        out.writeShort(5);
        out.writeShort(6);
        out.writeShort(0);                     // method attributes
        out.writeShort(0);                     // class attributes
    }

    private static void writeClassHeader(DataOutputStream out, int constantPoolCount) throws IOException {
        out.writeInt(0xCAFEBABE);
        out.writeShort(0);
        out.writeShort(52);
        out.writeShort(constantPoolCount);
    }

    private static void writeEmptyClassBody(DataOutputStream out) throws IOException {
        out.writeShort(0);                     // interfaces
        out.writeShort(0);                     // fields
        out.writeShort(0);                     // methods
        out.writeShort(0);                     // class attributes
    }

    private static String className(int index) {
        return PACKAGE + CLASS_FORMAT.formatted(index);
    }

    private static String className(int index, int reachableCount) {
        return index < reachableCount ? className(index)
                : UNUSED_PACKAGE + UNUSED_CLASS_FORMAT.formatted(index - reachableCount);
    }

    private static String classNameIfPresent(int index, int childOffset, int classCount) {
        long childIndex = 2L * index + childOffset;
        return childIndex < classCount ? className((int) childIndex) : null;
    }

    private static int fanout(String shape, int classIndex) {
        if (shape.equals("wide")) return 32;
        if (shape.equals("deep")) return 1;
        return MIXED_FANOUTS[classIndex % MIXED_FANOUTS.length];
    }

    private static void writeClass(DataOutputStream out, String name, String[] children)
            throws IOException {
        int childCount = children.length;
        out.writeInt(0xCAFEBABE);
        out.writeShort(0);
        out.writeShort(52);
        int nextPoolIndex = 8;
        int[] childMethodRefs = new int[childCount];
        for (int i = 0; i < childCount; i++) {
            childMethodRefs[i] = nextPoolIndex + 3;
            nextPoolIndex += 4;
        }

        int logClassUtf8 = nextPoolIndex;
        int logClass = logClassUtf8 + 1;
        int logMethodNameUtf8 = logClass + 1;
        int logMethodDescriptorUtf8 = logMethodNameUtf8 + 1;
        int logNameAndType = logMethodDescriptorUtf8 + 1;
        int logMethodRef = logNameAndType + 1;
        int tagUtf8 = logMethodRef + 1;
        int tagString = tagUtf8 + 1;
        int messageUtf8 = tagString + 1;
        int messageString = messageUtf8 + 1;
        out.writeShort(messageString + 1);

        writeUtf8(out, name);                 // #1
        out.writeByte(7); out.writeShort(1);   // #2 Class
        writeUtf8(out, "java/lang/Object");   // #3
        out.writeByte(7); out.writeShort(3);   // #4 Class
        writeUtf8(out, "run");                // #5
        writeUtf8(out, "()V");                // #6
        writeUtf8(out, "Code");               // #7

        int childPoolIndex = 8;
        for (String child : children) {
            writeMethodReference(out, child, childPoolIndex);
            childPoolIndex += 4;
        }

        writeUtf8(out, "android/util/Log");
        out.writeByte(7); out.writeShort(logClassUtf8);
        writeUtf8(out, "d");
        writeUtf8(out, "(Ljava/lang/String;Ljava/lang/String;)I");
        out.writeByte(12); out.writeShort(logMethodNameUtf8); out.writeShort(logMethodDescriptorUtf8);
        out.writeByte(10); out.writeShort(logClass); out.writeShort(logNameAndType);
        writeUtf8(out, "SketchwareR8Bench");
        out.writeByte(8); out.writeShort(tagUtf8);
        writeUtf8(out, name.substring(PACKAGE.length()));
        out.writeByte(8); out.writeShort(messageUtf8);

        out.writeShort(0x0021);                // public, ACC_SUPER
        out.writeShort(2);
        out.writeShort(4);
        out.writeShort(0);                     // interfaces
        out.writeShort(0);                     // fields
        out.writeShort(1);                     // methods
        out.writeShort(0x0009);                // public static run()V
        out.writeShort(5);
        out.writeShort(6);
        out.writeShort(1);
        out.writeShort(7);                     // Code attribute
        int codeLength = 9 + 3 * childCount;
        out.writeInt(12 + codeLength);
        out.writeShort(2);                     // max_stack
        out.writeShort(0);                     // max_locals
        out.writeInt(codeLength);
        out.writeByte(0x12); out.writeByte(tagString); // ldc tag
        out.writeByte(0x12); out.writeByte(messageString); // ldc unique message
        out.writeByte(0xB8); out.writeShort(logMethodRef); // invokestatic Log.d
        out.writeByte(0x57);                    // pop the log priority
        for (int childMethodRef : childMethodRefs) {
            out.writeByte(0xB8); out.writeShort(childMethodRef); // invokestatic child.run()
        }
        out.writeByte(0xB1);                    // return
        out.writeShort(0);                     // exception table
        out.writeShort(0);                     // nested attributes
        out.writeShort(0);                     // class attributes
    }

    private static void writeMethodReference(DataOutputStream out, String className, int index)
            throws IOException {
        writeUtf8(out, className);
        out.writeByte(7); out.writeShort(index); // Class
        out.writeByte(12);                      // NameAndType
        out.writeShort(5);
        out.writeShort(6);
        out.writeByte(10);                      // Methodref
        out.writeShort(index + 1);
        out.writeShort(index + 2);
    }

    private static void writeUtf8(DataOutputStream out, String value) throws IOException {
        out.writeByte(1);
        out.writeUTF(value);
    }

    @FunctionalInterface
    private interface ClassWriter {
        void write(DataOutputStream out) throws IOException;
    }
}