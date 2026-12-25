package mod.pranav.build;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class StagedDexCompilation {
    public interface Compiler {
        void compile(File stagedOutputDirectory) throws Exception;
    }

    private StagedDexCompilation() {
    }

    public static List<File> compile(File outputDirectory, File mappingFile, Compiler compiler)
            throws Exception {
        if (outputDirectory == null || mappingFile == null || compiler == null) {
            throw new IllegalArgumentException("DEX output paths and compiler are required");
        }
        CompilationRequest request = new CompilationRequest("d8-merge-" + UUID.randomUUID(),
                new String[0], new String[0], new String[0], new String[0], 1, 1,
                outputDirectory.getAbsolutePath(), mappingFile.getAbsolutePath());
        CompilationFileStaging staging = new CompilationFileStaging(request);
        boolean published = false;
        Throwable failure = null;
        try {
            staging.prepare();
            compiler.compile(staging.getStagedOutputDirectory());
            List<File> stagedDexFiles = listDexFiles(staging.getStagedOutputDirectory());
            if (stagedDexFiles.isEmpty()) {
                throw new IOException("DEX compiler produced no indexed DEX files");
            }
            if (!staging.getStagedMappingFile().exists()
                    && !staging.getStagedMappingFile().createNewFile()) {
                throw new IOException("Could not create staged DEX mapping placeholder");
            }
            staging.publish();
            published = true;
            return listDexFiles(staging.getOutputDirectory());
        } catch (Exception | Error error) {
            failure = error;
            throw error;
        } finally {
            try {
                if (published) staging.cleanupStaging();
                else staging.cleanupFailedOutputs();
            } catch (IOException cleanupError) {
                if (failure != null) failure.addSuppressed(cleanupError);
                else throw cleanupError;
            }
            try {
                Files.deleteIfExists(mappingFile.toPath());
            } catch (IOException cleanupError) {
                if (failure != null) failure.addSuppressed(cleanupError);
                else throw cleanupError;
            }
        }
    }

    private static List<File> listDexFiles(File directory) throws IOException {
        File[] files = directory.listFiles((parent, name) -> name.matches("classes[0-9]*\\.dex"));
        if (files == null) {
            throw new IOException("Could not list DEX compiler output: " + directory);
        }
        Arrays.sort(files, Comparator.comparingInt(StagedDexCompilation::dexNumber)
                .thenComparing(File::getName));
        return new ArrayList<>(Arrays.asList(files));
    }

    private static int dexNumber(File file) {
        String name = file.getName();
        String number = name.substring("classes".length(), name.length() - ".dex".length());
        if (number.isEmpty()) return 1;
        try {
            return Integer.parseInt(number);
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE;
        }
    }
}