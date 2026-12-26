package mod.pranav.build;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Child JVM used to verify that publication locks work across processes. */
public final class BuildArtifactTransactionProcessHelper {
    private BuildArtifactTransactionProcessHelper() {
    }

    public static void main(String[] args) throws Exception {
        File workspace = new File(args[0]);
        File dex = new File(args[1]);
        File mapping = new File(args[2]);
        File apk = new File(args[3]);
        AtomicInteger polls = new AtomicInteger();
        try (BuildArtifactTransaction transaction = BuildArtifactTransaction.begin(workspace,
                List.of(dex, mapping, apk), () -> {
                    if (polls.incrementAndGet() == 2) {
                        System.out.println("WAITING");
                        System.out.flush();
                    }
                    return false;
                })) {
            System.out.println("ACQUIRED");
            System.out.flush();
            write(new File(dex, "classes.dex"), "child-dex-primary");
            write(mapping, "child-mapping");
            File stagedApk = transaction.getStagingFile(apk);
            write(stagedApk, "child-apk");
            transaction.publishStagedFile(stagedApk, apk);
            transaction.commit(List.of(dex, mapping, apk));
            System.out.println("DONE");
            System.out.flush();
        }
    }

    private static void write(File file, String text) throws Exception {
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("Could not create output directory: " + parent);
        }
        Files.writeString(file.toPath(), text, StandardCharsets.UTF_8);
    }
}