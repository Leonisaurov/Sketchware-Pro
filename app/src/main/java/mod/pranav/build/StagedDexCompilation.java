package mod.pranav.build;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

public final class StagedDexCompilation {
    public interface Compiler {
        void compile(File stagedOutputDirectory) throws Exception;
    }

    private StagedDexCompilation() {
    }

    public static List<File> compile(File outputDirectory, File mappingFile, Compiler compiler)
            throws Exception {
        return compile(outputDirectory, mappingFile, compiler,
                () -> Thread.currentThread().isInterrupted());
    }

    static List<File> compile(File outputDirectory, File mappingFile, Compiler compiler,
            BooleanSupplier cancellationRequested) throws Exception {
        if (outputDirectory == null || mappingFile == null || compiler == null) {
            throw new IllegalArgumentException("DEX output paths and compiler are required");
        }
        if (cancellationRequested == null) {
            throw new IllegalArgumentException("DEX compilation cancellation check is required");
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
            if (cancellationRequested.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("DEX compilation cancelled before publication");
            }
            if (!staging.getStagedMappingFile().exists()
                    && !staging.getStagedMappingFile().createNewFile()) {
                throw new IOException("Could not create staged DEX mapping placeholder");
            }
            List<File> publishedDexFiles = staging.publishDexOutput();
            published = true;
            return publishedDexFiles;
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
            if (published) {
                try {
                    Files.deleteIfExists(mappingFile.toPath());
                } catch (IOException cleanupError) {
                    if (failure != null) failure.addSuppressed(cleanupError);
                    else throw cleanupError;
                }
            }
        }
    }

}