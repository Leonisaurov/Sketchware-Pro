package mod.pranav.build;

public interface CompilerBackend {
    CompilationResult compile(CompilationRequest request, ProgressListener listener);

    void cancel();

    interface ProgressListener {
        void onProgress(String message);
    }
}