package a.a.a;

import static android.system.OsConstants.S_IRUSR;
import static android.system.OsConstants.S_IWUSR;
import static android.system.OsConstants.S_IXUSR;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Debug;
import android.os.StrictMode;
import android.system.Os;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.Log;
import android.widget.Toast;

import com.android.sdklib.build.ApkBuilder;
import com.android.sdklib.build.ApkCreationException;
import com.android.sdklib.build.DuplicateFileException;
import com.android.sdklib.build.SealedApkException;
import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import com.github.megatronking.stringfog.plugin.StringFogInjector;
import com.google.firebase.crashlytics.FirebaseCrashlytics;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.iyxan23.zipalignjava.InvalidZipException;
import com.iyxan23.zipalignjava.ZipAlign;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Set;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import mod.agus.jcoderz.editor.library.ExtLibSelected;
import mod.agus.jcoderz.editor.manage.library.locallibrary.ManageLocalLibrary;
import mod.hey.studios.build.BuildSettings;
import mod.hey.studios.compiler.kotlin.KotlinCompilerBridge;
import mod.hey.studios.project.ProjectSettings;
import mod.hey.studios.project.proguard.ProguardHandler;
import mod.hey.studios.project.stringfog.StringfogHandler;
import mod.hey.studios.util.SystemLogPrinter;
import mod.jbk.build.BuildProgressReceiver;
import mod.jbk.build.BuiltInLibraries;
import mod.jbk.build.compiler.dex.DexCompiler;
import mod.jbk.build.compiler.resource.ResourceCompiler;
import mod.jbk.util.LogUtil;
import mod.jbk.util.TestkeySignBridge;
import mod.pranav.build.BuildDiagnostics;
import mod.pranav.build.BuildArtifactTransaction;
import mod.pranav.build.BuildObservability;
import mod.pranav.build.BuildMemoryBudgetManager;
import mod.pranav.build.BuildMemoryBudgetPolicy;
import mod.pranav.build.ApkZipTimestampNormalizer;
import mod.pranav.build.CompilationFileStaging;
import mod.pranav.build.CompilationRequest;
import mod.pranav.build.CompilationResult;
import mod.pranav.build.CompilerBackend;
import mod.pranav.build.CompilerInvocationMetrics;
import mod.pranav.build.CompilerFailureException;
import mod.pranav.build.DexFileSet;
import mod.pranav.build.IsolatedProcessCompilerBackend;
import mod.pranav.build.JarBuilder;
import mod.pranav.build.R8BackendFactory;
import mod.pranav.build.R8Compiler;
import mod.pranav.build.StagedDexCompilation;
import mod.pranav.viewbinding.ViewBindingBuilder;
import pro.sketchware.SketchApplication;
import pro.sketchware.util.library.BuiltInLibraryManager;
import pro.sketchware.utility.FilePathUtil;
import pro.sketchware.utility.FileUtil;
import pro.sketchware.utility.SketchwareUtil;
import pro.sketchware.utility.StringFogRuntime;
import proguard.Configuration;
import proguard.ConfigurationParser;
import proguard.ParseException;
import proguard.ProGuard;
import pro.sketchware.R;
import mod.hey.studios.util.Helper;

public class ProjectBuilder {
    public static final String TAG = "AppBuilder";

    private final File aapt2Binary;
    private final Context context;
    private volatile CompilerBackend activeR8Backend;
    private volatile Thread r8AdmissionThread;
    private volatile BuildDiagnostics lastR8Diagnostics;
    public BuildSettings build_settings;
    public yq yq;
    public FilePathUtil fpu;
    public ManageLocalLibrary mll;
    public BuiltInLibraryManager builtInLibraryManager;
    public String androidJarPath;
    public ProguardHandler proguard;
    public ProjectSettings settings;
    private BuildProgressReceiver progressReceiver;
    private boolean buildAppBundle = false;
    private ArrayList<File> dexesToAddButNotMerge = new ArrayList<>();
    private BuildArtifactTransaction buildArtifactTransaction;
    private BuildObservability buildObservability;
    private boolean buildObservabilityFinished;
    private List<DexFileSet.ApkEntry> apkDexEntries = new ArrayList<>();

    /**
     * Timestamp keeping track of when compiling the project's resources started, needed for stats of how long compiling took.
     */
    private long timestampResourceCompilationStarted;
    /** Set when the shrinker could not run, so D8 and local-library DEX files take over. */
    public boolean shrinkerSkipped;

    public ProjectBuilder(Context context, yq yqVar) {
        /* Detect some bad behaviour of the app */
        StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .build()
        );

        proguard = new ProguardHandler(yqVar.sc_id);
        boolean debugMode = proguard.isDebugModeEnabled();
        LogUtil.setLoggingEnabled(debugMode);
        if (debugMode) {
            SystemLogPrinter.start();
        } else {
            SystemLogPrinter.stop();
        }

        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);

            LogUtil.d(TAG, "Running Sketchware Pro " + info.versionName + " (" + info.versionCode + ")");

            ApplicationInfo applicationInfo = context.getPackageManager().getApplicationInfo(context.getPackageName(), 0);

            long fileSizeInBytes = new File(applicationInfo.sourceDir).length();
            LogUtil.d(TAG, "base.apk's size is " + Formatter.formatFileSize(context, fileSizeInBytes) + " (" + fileSizeInBytes + " B)");
        } catch (PackageManager.NameNotFoundException e) {
            LogUtil.e(TAG, "Somehow failed to get package info about us!", e);
        }

        aapt2Binary = new File(context.getCacheDir(), "aapt2");
        build_settings = new BuildSettings(yqVar.sc_id);
        this.context = context;
        yq = yqVar;
        fpu = new FilePathUtil();
        mll = new ManageLocalLibrary(yqVar.sc_id);
        builtInLibraryManager = new BuiltInLibraryManager(yqVar.sc_id);
        File defaultAndroidJar = new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH, "android.jar");
        androidJarPath = build_settings.getValue(BuildSettings.SETTING_ANDROID_JAR_PATH, defaultAndroidJar.getAbsolutePath());
        settings = new ProjectSettings(yqVar.sc_id);
    }

    public ProjectBuilder(BuildProgressReceiver buildAsyncTask, Context context, yq yqVar) {
        this(context, yqVar);
        progressReceiver = buildAsyncTask;
    }

    public void beginBuildArtifactTransaction(BooleanSupplier cancellationRequested,
            File... additionalOutputs) throws IOException {
        if (buildArtifactTransaction != null) {
            throw new IllegalStateException("A build artifact transaction is already active");
        }
        List<File> outputs = getBuildArtifactOutputs(additionalOutputs);
        try {
            buildObservability = new BuildObservability(
                    new File(context.getFilesDir(), "compiler-observability"));
        } catch (Throwable ignored) {
            buildObservability = null;
        }
        buildObservabilityFinished = false;
        withBuildObservability(observability -> {
            observability.setToolchainVersion("app", pro.sketchware.BuildConfig.VERSION_NAME);
            observability.setToolchainVersion("androidApi", Integer.toString(Build.VERSION.SDK_INT));
            observability.setToolchainVersion("parentJavaRuntime",
                    System.getProperty("java.runtime.version"));
            observability.setToolchainVersion("parentVm", System.getProperty("java.vm.version"));
            observability.setToolchainVersion("r8", com.android.tools.r8.Version.LABEL);
            observability.recordMemoryBoundary("build_start");
            observability.flush();
        });
        BuildArtifactTransaction.MetricsListener metricsListener = buildObservability == null
                ? null : buildObservability::recordTransactionMetric;
        buildArtifactTransaction = BuildArtifactTransaction.begin(
                new File(yq.projectMyscPath), outputs, cancellationRequested, metricsListener);
        withBuildObservability(BuildObservability::startMemorySampling);
    }

    /** Holds the artifact lock while a temporary workspace is cleared and then restores outputs. */
    public void beginArtifactMaintenanceTransaction() throws IOException {
        if (buildArtifactTransaction != null) {
            throw new IllegalStateException("A build artifact transaction is already active");
        }
        buildObservability = null;
        buildObservabilityFinished = true;
        buildArtifactTransaction = BuildArtifactTransaction.begin(
                new File(yq.projectMyscPath), getBuildArtifactOutputs(), () -> false, null);
    }

    private List<File> getBuildArtifactOutputs(File... additionalOutputs) {
        File binDirectory = new File(yq.binDirectoryPath);
        List<File> outputs = new ArrayList<>();
        outputs.add(new File(binDirectory, "dex"));
        outputs.add(new File(binDirectory, "merged-dex"));
        outputs.add(new File(yq.proguardMappingPath));
        outputs.add(new File(yq.proguardClassesPath));
        outputs.add(new File(yq.proguardSeedsPath));
        outputs.add(new File(yq.proguardUsagePath));
        outputs.add(new File(binDirectory, "stringFogMapping.txt"));
        outputs.add(new File(yq.resourcesApkPath));
        outputs.add(new File(yq.classesDexPath));
        outputs.add(new File(yq.unsignedUnalignedApkPath));
        outputs.add(new File(yq.unsignedAlignedApkPath));
        outputs.add(new File(yq.finalToInstallApkPath));
        outputs.add(new File(binDirectory, "module-main.zip"));
        outputs.add(new File(binDirectory, yq.projectName + ".aab"));
        if (additionalOutputs != null) {
            for (File output : additionalOutputs) {
                if (output != null) outputs.add(output);
            }
        }
        return outputs;
    }

    public BuildObservability getBuildObservability() {
        return buildObservability;
    }

    public void setProjectClassification(String classification) {
        withBuildObservability(observability -> observability.setProjectClassification(classification));
    }

    public long startBuildPhase(String phase) {
        withBuildObservability(observability -> observability.recordMemoryBoundary(phase + "_start"));
        return System.nanoTime();
    }

    public void finishBuildPhase(String phase, long startedNanos) {
        withBuildObservability(observability -> {
            observability.recordPhase(phase, System.nanoTime() - startedNanos);
            observability.recordMemoryBoundary(phase + "_end");
            observability.flush();
        });
    }

    private void recordBuildPhaseDuration(String phase, long startedNanos) {
        withBuildObservability(observability ->
                observability.recordPhase(phase, System.nanoTime() - startedNanos));
    }

    public void recordCompilerStarted(String compiler) {
        withBuildObservability(observability -> {
            observability.recordMemoryBoundary(compiler + "_start");
            observability.flush();
        });
    }

    public void recordD8Invocation(String compiler, long durationNanos, int programInputCount,
            Integer programClassCount, Integer dependencyCount, File outputDirectory) {
        recordD8Invocation(compiler, durationNanos, programInputCount, programClassCount,
                dependencyCount, outputDirectory, null);
    }

    public void recordD8Invocation(String compiler, long durationNanos, int programInputCount,
            Integer programClassCount, Integer dependencyCount, File outputDirectory,
            String failureCategory) {
        Integer dexCount = null;
        Long dexBytes = null;
        try {
            File[] files = outputDirectory == null ? null : outputDirectory.listFiles();
            if (files != null) {
                int count = 0;
                long bytes = 0;
                for (File file : files) {
                    if (file.isFile()
                            && file.getName().matches("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")) {
                        count++;
                        bytes += file.length();
                    }
                }
                dexCount = count;
                dexBytes = bytes;
            }
        } catch (Throwable ignored) {
        }
        final Integer observedDexCount = dexCount;
        final Long observedDexBytes = dexBytes;
        withBuildObservability(observability -> {
            observability.recordCompilerInvocation(new CompilerInvocationMetrics(compiler,
                    durationNanos, programInputCount, programClassCount, dependencyCount,
                    observedDexCount, observedDexBytes, null, null, null, null, 0, null, null,
                    com.android.tools.r8.Version.LABEL, null, null, null, failureCategory));
            if (BuildObservability.shouldRecordD8Fallback(compiler, shrinkerSkipped)) {
                observability.setBackend("d8_fallback");
            }
            observability.recordMemoryBoundary(compiler + "_end");
            observability.flush();
        });
    }

    private CompilerBackend.ProgressListener createCompilerListener() {
        return new CompilerBackend.ProgressListener() {
            @Override
            public void onProgress(String message) {
                if (progressReceiver != null) progressReceiver.onProgress("R8: " + message, 15);
            }

            @Override
            public void onCompilerStarted(String compiler) {
                recordCompilerStarted(compiler);
            }

            @Override
            public void onCompilerPhase(String phase, long durationNanos) {
                withBuildObservability(observability ->
                        observability.recordPhase(phase, durationNanos));
            }

            @Override
            public void onMemoryBudgetDecision(String stage,
                    BuildMemoryBudgetPolicy.Budget budget) {
                withBuildObservability(observability -> {
                    observability.recordMemoryBudgetDecision(stage, budget);
                    observability.flush();
                });
            }

            @Override
            public void onCompilerProcessMemorySample(long processId,
                    long processStartTimeTicks, long elapsedNanos, long rssBytes, long pssKb,
                    String pssSource, long parentPssKb, long availableMemoryBytes,
                    long sampleCollectionNanos, String unavailableReason) {
                withBuildObservability(observability -> {
                    observability.recordChildCompilerMemorySample(processId,
                            processStartTimeTicks, elapsedNanos, rssBytes, pssKb, pssSource,
                            parentPssKb,
                            availableMemoryBytes, sampleCollectionNanos, unavailableReason);
                    observability.flush();
                });
            }

            @Override
            public void onCompilerProcessMemorySampleCallback(long callbackDurationNanos) {
                withBuildObservability(observability ->
                        observability.recordChildCompilerSamplingCallback(callbackDurationNanos));
            }

            @Override
            public void onCompilerProcessExited(long processId, long processStartTimeTicks,
                    int exitCode) {
                withBuildObservability(observability -> {
                    observability.recordChildCompilerProcessExit(processId,
                            processStartTimeTicks, exitCode);
                    observability.flush();
                });
            }

            @Override
            public void onCompilerInvocation(CompilerInvocationMetrics metrics) {
                withBuildObservability(observability -> {
                    observability.recordCompilerInvocation(metrics);
                    observability.recordMemoryBoundary(metrics.compiler + "_end");
                    observability.flush();
                });
            }

            @Override
            public void onCacheLookup(Boolean hit, long preparationNanos, long lookupNanos,
                    long unreusedProcessingNanos, Boolean invalidated) {
                withBuildObservability(observability -> {
                    observability.recordCacheLookup(hit, preparationNanos, lookupNanos,
                            unreusedProcessingNanos, invalidated);
                    observability.flush();
                });
            }
        };
    }

    private void withBuildObservability(Consumer<BuildObservability> operation) {
        BuildObservability observability = buildObservability;
        if (observability == null || operation == null) return;
        try {
            operation.accept(observability);
        } catch (Throwable ignored) {
        }
    }

    public File getStagedBuildArtifact(File output) throws IOException {
        return buildArtifactTransaction == null ? output
                : buildArtifactTransaction.getStagingFile(output);
    }

    public void publishBuildArtifact(File staged, File output) throws IOException {
        if (buildArtifactTransaction != null) {
            buildArtifactTransaction.publishStagedFile(staged, output);
        } else if (!staged.getCanonicalFile().equals(output.getCanonicalFile())) {
            Files.move(staged.toPath(), output.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void copyBuildArtifact(File source, File output) throws IOException {
        if (buildArtifactTransaction == null) {
            Files.copy(source.toPath(), output.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        File staged = getStagedBuildArtifact(output);
        Files.copy(source.toPath(), staged.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        publishBuildArtifact(staged, output);
    }

    public void validateApkOutput(File apk) throws IOException {
        if (apkDexEntries.isEmpty()) {
            throw new IOException("No compiled DEX inputs were recorded for APK validation");
        }
        DexFileSet.validateApkDexEntries(apk, apkDexEntries);
    }

    public void validateAppBundleOutput(File bundle) throws IOException {
        if (bundle == null || !bundle.isFile() || bundle.length() == 0) {
            throw new IOException("App bundle output is missing or empty: " + bundle);
        }
        try (ZipFile zip = new ZipFile(bundle)) {
            if (zip.getEntry("BundleConfig.pb") == null
                    || zip.getEntry("base/manifest/AndroidManifest.xml") == null) {
                throw new IOException("App bundle is missing required bundle entries: " + bundle);
            }
        }
    }

    public void commitBuildArtifactTransaction(File product) throws IOException {
        BuildArtifactTransaction transaction = buildArtifactTransaction;
        if (transaction == null) return;
        try {
            long validationStartedNanos = startBuildPhase("artifactValidation");
            try {
                if (product.getName().endsWith(".apk")) validateApkOutput(product);
                else if (product.getName().endsWith(".aab")) validateAppBundleOutput(product);
            } finally {
                finishBuildPhase("artifactValidation", validationStartedNanos);
            }
            long publicationStartedNanos = startBuildPhase("publication");
            try {
                transaction.commit(Arrays.asList(product));
            } finally {
                finishBuildPhase("publication", publicationStartedNanos);
            }
            if (transaction.isCommitted()) {
                long inventoryStartedNanos = startBuildPhase("artifactInventory");
                try {
                    File dexDirectory = new File(yq.binDirectoryPath, "dex");
                    File mapping = new File(yq.proguardMappingPath);
                    String dexDigest = committedSha256(transaction, dexDirectory);
                    String mappingDigest = committedSha256(transaction, mapping);
                    String productDigest = committedSha256(transaction, product);
                    withBuildObservability(observability -> {
                        observability.recordDexInventory(dexDirectory, dexDigest);
                        observability.recordMappingArtifact(mapping, mappingDigest);
                        String format = product.getName().toLowerCase(Locale.ROOT)
                                .endsWith(".aab") ? "aab" : "apk";
                        observability.recordFinalArtifact(product, format, productDigest);
                    });
                } catch (Throwable ignored) {
                } finally {
                    finishBuildPhase("artifactInventory", inventoryStartedNanos);
                }
                finishBuildOutcome("success", null);
            }
        } finally {
            if (transaction.isCommitted() || !transaction.isActive()) {
                buildArtifactTransaction = null;
            }
        }
    }

    public void abortBuildArtifactTransaction() throws IOException {
        abortBuildArtifactTransaction(false, null);
    }

    public void abortBuildArtifactTransaction(boolean cancelled, Throwable failure)
            throws IOException {
        BuildArtifactTransaction transaction = buildArtifactTransaction;
        buildArtifactTransaction = null;
        IOException abortFailure = null;
        if (transaction != null) {
            try {
                transaction.abort();
            } catch (IOException error) {
                abortFailure = error;
            }
        }
        if (failure == null) failure = abortFailure;
        finishBuildOutcome(cancelled ? "cancelled" : "failed",
                buildFailureCategory(failure, cancelled));
        if (abortFailure != null) throw abortFailure;
    }

    private void finishBuildOutcome(String status, String failureCategory) {
        if (buildObservabilityFinished) return;
        buildObservabilityFinished = true;
        withBuildObservability(observability -> observability.finish(status, failureCategory));
    }

    private static String buildFailureCategory(Throwable failure, boolean cancelled) {
        if (cancelled || failure instanceof InterruptedException) return BuildDiagnostics.CANCELLED;
        if (failure == null) return null;
        if (failure instanceof OutOfMemoryError) return BuildDiagnostics.OUT_OF_MEMORY;
        if (failure instanceof IOException) return "io_error";
        return "build_failure";
    }

    private static String committedSha256(BuildArtifactTransaction transaction, File output) {
        try {
            return transaction.getCommittedOutputSha256(output);
        } catch (IOException ignored) {
            return null;
        }
    }


    /**
     * Checks if a file on local storage differs from a file in assets, and if so,
     * replaces the file on local storage with the one in assets.
     * <p/>
     * The files' sizes are compared, not content.
     *
     * @param fileInAssets The file in assets relative to assets/ in the APK
     * @param targetFile   The file on local storage
     * @return If the file in assets has been extracted
     */
    public static boolean hasFileChanged(String fileInAssets, String targetFile) {
        long length;
        File compareToFile = new File(targetFile);
        oB fileUtil = new oB();
        long lengthOfFileInAssets = fileUtil.a(SketchApplication.getContext(), fileInAssets);
        if (compareToFile.exists()) {
            length = compareToFile.length();
        } else {
            length = 0;
        }
        if (lengthOfFileInAssets == length) {
            return false;
        }

        /* Delete the file */
        fileUtil.a(compareToFile);
        /* Copy the file from assets to local storage */
        fileUtil.a(SketchApplication.getContext(), fileInAssets, targetFile);
        return true;
    }

    /**
     * Compile resources and log time needed.
     *
     * @throws Exception Thrown when anything goes wrong while compiling resources
     */
    public void compileResources() throws Exception {
        long phaseStartedNanos = startBuildPhase("resourceCompilation");
        try {
        timestampResourceCompilationStarted = System.currentTimeMillis();
        ResourceCompiler compiler = new ResourceCompiler(
                this,
                aapt2Binary,
                buildAppBundle,
                progressReceiver);
        compiler.compile();
        LogUtil.d(TAG, "Compiling resources took " + (System.currentTimeMillis() - timestampResourceCompilationStarted) + " ms");
        } finally {
            finishBuildPhase("resourceCompilation", phaseStartedNanos);
        }
    }

    public void generateViewBinding() {
        if (settings.getValue(ProjectSettings.SETTING_ENABLE_VIEWBINDING, ProjectSettings.SETTING_GENERIC_VALUE_FALSE)
                .equals(ProjectSettings.SETTING_GENERIC_VALUE_FALSE)) {
            return;
        }
        long phaseStartedNanos = startBuildPhase("inputPreparation");
        try {
        File outputDirectory = new File(yq.javaFilesPath + File.separator + yq.packageName.replace(".", File.separator) + File.separator + "databinding");
        outputDirectory.mkdirs();

        List<File> layouts = FileUtil.listFiles(yq.layoutFilesPath, "xml").stream()
                .map(File::new)
                .collect(Collectors.toList());

        ViewBindingBuilder builder = new ViewBindingBuilder(layouts, outputDirectory, yq.packageName);

        builder.generateBindings();
        } finally {
            finishBuildPhase("inputPreparation", phaseStartedNanos);
        }
    }

    public boolean isD8Enabled() {
        return true;
    }

    public String getDxRunningText() {
        return Helper.getResString(R.string.build_progress_d8_running);
    }

    /**
     * Compile Java classes into DEX file(s)
     *
     * @throws Exception Thrown if the compiler had any problems compiling
     */
    public void createDexFilesFromClasses() throws Exception {
        if (!shrinkerSkipped && proguard.isShrinkingEnabled() && proguard.isR8Enabled()) return;

        long phaseStartedNanos = startBuildPhase("dexStaging");
        long savedTimeMillis = System.currentTimeMillis();
        File dexOutputDirectory = new File(yq.binDirectoryPath, "dex");
        CompilationRequest stagingRequest = new CompilationRequest(
                "d8-" + yq.sc_id + "-" + System.nanoTime(),
                new String[0], new String[0], new String[0], new String[0],
                settings.getMinSdkVersion(), 1, dexOutputDirectory.getAbsolutePath(),
                yq.proguardMappingPath);
        CompilationFileStaging staging = null;
        boolean published = false;
        try {
            staging = new CompilationFileStaging(stagingRequest);
            staging.prepare();
            DexCompiler.compileDexFiles(this, staging.getStagedOutputDirectory());
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("D8 compilation cancelled before publication");
            }
            Files.createFile(staging.getStagedMappingFile().toPath());
            staging.publishDexOutput();
            published = true;
            if (shrinkerSkipped) FileUtil.deleteFile(yq.proguardMappingPath);
            LogUtil.d(TAG, "D8 took " + (System.currentTimeMillis() - savedTimeMillis) + " ms");
        } catch (Exception e) {
            LogUtil.e(TAG, "D8 failed to process .class files", e);
            throw e;
        } finally {
            if (staging != null) {
                try {
                    if (published) staging.cleanupStaging();
                    else staging.cleanupFailedOutputs();
                } catch (IOException cleanupError) {
                    LogUtil.e(TAG, "Failed to clean D8 output staging", cleanupError);
                }
            }
            finishBuildPhase("dexStaging", phaseStartedNanos);
        }
    }

    public String getClasspath() {
        StringBuilder classpath = new StringBuilder();

        /*
         * Add yq#u (.sketchware/mysc/xxx/bin/classes) if it exists
         * since there might be compiled Kotlin files for ecj to use classpath as.
         */
        KotlinCompilerBridge.maybeAddKotlinFilesToClasspath(classpath, yq);

        /* Add android.jar */
        classpath.append(androidJarPath);

        /* Add HTTP legacy files if wanted */
        if (!build_settings.getValue(BuildSettings.SETTING_NO_HTTP_LEGACY,
                BuildSettings.SETTING_GENERIC_VALUE_FALSE).equals(BuildSettings.SETTING_GENERIC_VALUE_TRUE)) {
            classpath.append(":").append(BuiltInLibraries.getLibraryClassesJarPathString(BuiltInLibraries.HTTP_LEGACY_ANDROID));
        }

        /* Include MultiDex library if needed */
        if (settings.getMinSdkVersion() < 21) {
            classpath.append(":").append(BuiltInLibraries.getLibraryClassesJarPathString(BuiltInLibraries.ANDROIDX_MULTIDEX));
        }

        /*
         * Add lambda helper classes
         * Since all versions above java 7 supports lambdas, this should work
         */
        if (!build_settings.getValue(BuildSettings.SETTING_JAVA_VERSION,
                        BuildSettings.SETTING_JAVA_VERSION_1_7)
                .equals(BuildSettings.SETTING_JAVA_VERSION_1_7)) {
            classpath.append(":").append(new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH, "core-lambda-stubs.jar").getAbsolutePath());
        }

        /* Add used built-in libraries to the classpath */
        for (Jp library : builtInLibraryManager.getLibraries()) {
            classpath.append(":").append(BuiltInLibraries.getLibraryClassesJarPathString(library.getName()));
        }

        /* Add local libraries to the classpath */
        classpath.append(mll.getJarLocalLibrary());

        /* Append user's custom classpath */
        if (!build_settings.getValue(BuildSettings.SETTING_CLASSPATH, "").isEmpty()) {
            classpath.append(":").append(build_settings.getValue(BuildSettings.SETTING_CLASSPATH, ""));
        }

        /* Add JARs from project's classpath */
        String path = FileUtil.getExternalStorageDir() + "/.sketchware/data/" + yq.sc_id + "/files/classpath/";
        ArrayList<String> jars = FileUtil.listFiles(path, "jar");
        classpath.append(":").append(TextUtils.join(":", jars));

        return classpath.toString();
    }

    /**
     * @return Similar to {@link ProjectBuilder#getClasspath()}, but doesn't return some local libraries' JARs if ProGuard full mode is enabled
     */
    public String getProguardClasspath() {
        Collection<String> localLibraryJarsWithFullModeOn = new LinkedList<>();

        for (HashMap<String, Object> localLibrary : mll.list) {
            Object nameObject = localLibrary.get("name");
            Object jarPathObject = localLibrary.get("jarPath");

            if (nameObject instanceof String name && jarPathObject instanceof String jarPath) {

                if (localLibrary.containsKey("jarPath") && proguard.libIsProguardFMEnabled(name)) {
                    localLibraryJarsWithFullModeOn.add(jarPath);
                }
            }
        }

        String normalClasspath = getClasspath();
        StringBuilder classpath = new StringBuilder();
        normalClasspathLoop:
        for (String classpathPart : normalClasspath.split(":")) {
            for (String jarPathToExclude : localLibraryJarsWithFullModeOn) {
                if (classpathPart.equals(jarPathToExclude)) {
                    localLibraryJarsWithFullModeOn.remove(jarPathToExclude);
                    continue normalClasspathLoop;
                }
            }

            if (!classpathPart.equals(yq.compiledClassesPath)) {
                classpath.append(classpathPart).append(':');
            }
        }

        // remove trailing delimiter
        classpath.deleteCharAt(classpath.length() - 1);

        return classpath.toString();
    }


    /** Returns the R8 DEX outputs first, followed by library DEX inputs without copying them. */
    private ArrayList<File> getDexesWithoutMerging(List<File> dexes) throws IOException {
        /* R8's output goes first, in numeric order */
        List<File> r8Dexes = DexFileSet.listValidatedDexFiles(
                new File(yq.binDirectoryPath, "dex"));

        List<File> ordered = new ArrayList<>(r8Dexes);
        Collection<String> r8Paths = new LinkedList<>();
        for (File dex : r8Dexes) {
            r8Paths.add(dex.getAbsolutePath());
        }
        for (File dex : dexes) {
            if (!r8Paths.contains(dex.getAbsolutePath())) {
                ordered.add(dex);
            }
        }

        return new ArrayList<>(ordered);
    }

    /** Merges DEX files with D8 and transactionally publishes the indexed output set. */
    private List<File> dexLibraries(File outputDirectory, List<File> dexes) throws Exception {
        if (dexes == null || dexes.isEmpty()) {
            return new ArrayList<>();
        }

        int minApiLevel;
        try {
            minApiLevel = Integer.parseInt(settings.getValue(
                    ProjectSettings.SETTING_MINIMUM_SDK_VERSION, "21"));
        } catch (NumberFormatException e) {
            minApiLevel = 21;
        }
        final int mergeMinApiLevel = minApiLevel;

        Collection<Path> dexPaths = new LinkedList<>();
        for (File dexFile : dexes) {
            dexPaths.add(dexFile.toPath());
        }

        File mappingFile = new File(outputDirectory.getParentFile(),
                "." + outputDirectory.getName() + "-mapping");
        long phaseStartedNanos = startBuildPhase("dexMerging");
        try {
            return StagedDexCompilation.compile(outputDirectory, mappingFile,
                    stagedOutputDirectory -> {
                        D8Command command = D8Command.builder()
                                .setMode(CompilationMode.RELEASE)
                                .setMinApiLevel(mergeMinApiLevel)
                                .addProgramFiles(dexPaths)
                                .setOutput(stagedOutputDirectory.toPath(), OutputMode.DexIndexed)
                                .build();
                        recordCompilerStarted("d8_dex_merge");
                        long startedNanos = System.nanoTime();
                        try {
                            D8.run(command);
                        } finally {
                            recordD8Invocation("d8-dex-merge",
                                    System.nanoTime() - startedNanos, dexPaths.size(), null,
                                    null, stagedOutputDirectory);
                        }
                    });
        } finally {
            finishBuildPhase("dexMerging", phaseStartedNanos);
        }
    }

    /**
     * Get package names of in-use libraries which have resources, separated by <code>:</code>.
     */
    public String getLibraryPackageNames() {
        StringBuilder extraPackages = new StringBuilder();
        for (Jp library : builtInLibraryManager.getLibraries()) {
            if (library.hasResources()) {
                extraPackages.append(library.getPackageName()).append(":");
            }
        }
        return extraPackages + mll.getPackageNameLocalLibrary();
    }

    /**
     * Run Eclipse Compiler to compile Java files.
     */
    public void compileJavaCode() throws zy, IOException {
        long phaseStartedNanos = startBuildPhase("javaCompilation");
        try {
        long savedTimeMillis = System.currentTimeMillis();

        if (new StringfogHandler(yq.sc_id).isStringfogEnabled()) {
            try {
                StringFogRuntime.writeToJavaSourceDir(new File(yq.javaFilesPath));
            } catch (IOException e) {
                throw new IOException("Failed to generate the StringFog runtime", e);
            }
        }

        class EclipseOutOutputStream extends OutputStream {

            private final StringBuffer mBuffer = new StringBuffer();

            @Override
            public void write(int b) {
                mBuffer.append((char) b);
            }

            public String getOut() {
                return mBuffer.toString();
            }
        }

        class EclipseErrOutputStream extends OutputStream {

            private final StringBuffer mBuffer = new StringBuffer();

            @Override
            public void write(int b) {
                mBuffer.append((char) b);
            }

            public String getOut() {
                return mBuffer.toString();
            }
        }

        try (EclipseOutOutputStream outOutputStream = new EclipseOutOutputStream();
             PrintWriter outWriter = new PrintWriter(outOutputStream);
             EclipseErrOutputStream errOutputStream = new EclipseErrOutputStream();
             PrintWriter errWriter = new PrintWriter(errOutputStream)) {

            ArrayList<String> args = new ArrayList<>();
            args.add("-" + build_settings.getValue(BuildSettings.SETTING_JAVA_VERSION,
                    BuildSettings.SETTING_JAVA_VERSION_1_7));
            args.add("-nowarn");
            if (!build_settings.getValue(BuildSettings.SETTING_NO_WARNINGS,
                    BuildSettings.SETTING_GENERIC_VALUE_TRUE).equals(BuildSettings.SETTING_GENERIC_VALUE_TRUE)) {
                args.add("-deprecation");
            }
            args.add("-d");
            args.add(yq.compiledClassesPath);
            args.add("-cp");
            args.add(getClasspath());
            args.add("-proc:none");
            args.add(yq.javaFilesPath);
            args.add(yq.rJavaDirectoryPath);
            String pathJava = fpu.getPathJava(yq.sc_id);
            if (FileUtil.isExistFile(pathJava)) {
                args.add(pathJava);
            }
            String pathBroadcast = fpu.getPathBroadcast(yq.sc_id);
            if (FileUtil.isExistFile(pathBroadcast)) {
                args.add(pathBroadcast);
            }
            String pathService = fpu.getPathService(yq.sc_id);
            if (FileUtil.isExistFile(pathService)) {
                args.add(pathService);
            }

            /* Avoid "package ;" line in that file causing issues while compiling */
            File rJavaFileWithoutPackage = new File(yq.rJavaDirectoryPath, "R.java");
            if (rJavaFileWithoutPackage.exists() && !rJavaFileWithoutPackage.delete()) {
                LogUtil.w(TAG, "Failed to delete file " + rJavaFileWithoutPackage.getAbsolutePath());
            }

            /* Start compiling */
            org.eclipse.jdt.internal.compiler.batch.Main main = new org.eclipse.jdt.internal.compiler.batch.Main(outWriter, errWriter, false, null, null);
            LogUtil.d(TAG, "Running Eclipse compiler with these arguments: " + args);
            main.compile(args.toArray(new String[0]));

            LogUtil.d(TAG, "System.out of Eclipse compiler: " + outOutputStream.getOut());
            if (main.globalErrorsCount <= 0) {
                LogUtil.d(TAG, "System.err of Eclipse compiler: " + errOutputStream.getOut());
                LogUtil.d(TAG, "Compiling Java files took " + (System.currentTimeMillis() - savedTimeMillis) + " ms");
            } else {
                LogUtil.e(TAG, "Failed to compile Java files");
                throw new zy(errOutputStream.getOut());
            }
        }
        } finally {
            finishBuildPhase("javaCompilation", phaseStartedNanos);
        }
    }

    public void buildApk() throws By {
        long phaseStartedNanos = startBuildPhase("apkPackaging");
        boolean hasExplicitDexInputs = !dexesToAddButNotMerge.isEmpty();
        try {
            List<File> dexInputs = hasExplicitDexInputs
                    ? new ArrayList<>(dexesToAddButNotMerge)
                    : DexFileSet.listNamedDexFiles(new File(yq.binDirectoryPath));
            List<DexFileSet.ApkEntry> apkDexEntries = DexFileSet.apkEntries(dexInputs);
            if (apkDexEntries.isEmpty()) {
                apkDexEntries = DexFileSet.apkEntries(
                        Arrays.asList(new File(yq.classesDexPath)));
            }
            this.apkDexEntries = apkDexEntries;
            String firstDexPath = apkDexEntries.get(0).getFile().getAbsolutePath();
            File unsignedApk = new File(yq.unsignedUnalignedApkPath);
            File stagedApk = getStagedBuildArtifact(unsignedApk);
            ApkBuilder apkBuilder = new ApkBuilder(stagedApk, new File(yq.resourcesApkPath),
                    new File(firstDexPath), null, null, System.out);

            for (Jp library : builtInLibraryManager.getLibraries()) {
                apkBuilder.addResourcesFromJar(BuiltInLibraries.getLibraryClassesJarPath(library.getName()));
            }

            for (String jarPath : mll.getJarLocalLibrary().split(":")) {
                if (!jarPath.trim().isEmpty()) {
                    apkBuilder.addResourcesFromJar(new File(jarPath));
                }
            }

            /* Add project's native libraries */
            File nativeLibrariesDirectory = new File(fpu.getPathNativelibs(yq.sc_id));
            if (nativeLibrariesDirectory.exists()) {
                apkBuilder.addNativeLibraries(nativeLibrariesDirectory);
            }

            /* Add Local libraries' native libraries */
            for (String nativeLibraryDirectory : mll.getNativeLibs()) {
                apkBuilder.addNativeLibraries(new File(nativeLibraryDirectory));
            }

            for (int i = 1; i < apkDexEntries.size(); i++) {
                DexFileSet.ApkEntry dexEntry = apkDexEntries.get(i);
                apkBuilder.addFile(dexEntry.getFile(), dexEntry.getName());
            }

            apkBuilder.setDebugMode(false);
            apkBuilder.sealApk();
            int normalizedEntries = ApkZipTimestampNormalizer.normalize(stagedApk);
            LogUtil.d(TAG, "Normalized DOS timestamps in " + normalizedEntries
                    + " APK entries");
            validateApkOutput(stagedApk);
            publishBuildArtifact(stagedApk, unsignedApk);
        } catch (ApkCreationException | SealedApkException | IOException e) {
            throw new By(e.getMessage());
        } catch (DuplicateFileException e) {
            String message = "Duplicate files from two libraries detected \r\n";
            message += "File1: " + e.getFile1() + " \r\n";
            message += "File2: " + e.getFile2() + " \r\n";
            message += "Archive path: " + e.getArchivePath();
            throw new By(message);
        } finally {
            finishBuildPhase("apkPackaging", phaseStartedNanos);
        }
        LogUtil.d(TAG, "Time passed since starting to compile resources until building the unsigned APK: " +
                (System.currentTimeMillis() - timestampResourceCompilationStarted) + " ms");
    }

    /**
     * Either merges DEX files to as few as possible, or adds list of DEX files to add to the APK to
     * {@link #dexesToAddButNotMerge}.
     * <p>
     * Will merge DEX files if either the project's minSdkVersion is lower than 21, or if {@link jq#isDebugBuild}
     * of {@link yq#N} in {@link #yq} is false.
     *
     * @throws Exception Thrown if merging failed
     */
    public void getDexFilesReady() throws Exception {
        long savedTimeMillis = System.currentTimeMillis();
        ArrayList<File> dexes = new ArrayList<>();

        /* Add AndroidX MultiDex library if needed */
        if (settings.getMinSdkVersion() < 21) {
            dexes.add(BuiltInLibraries.getLibraryDexFile(BuiltInLibraries.ANDROIDX_MULTIDEX));
        }

        /* Add HTTP legacy files if wanted */
        if (!build_settings.getValue(BuildSettings.SETTING_NO_HTTP_LEGACY, ProjectSettings.SETTING_GENERIC_VALUE_FALSE)
                .equals(ProjectSettings.SETTING_GENERIC_VALUE_TRUE)) {
            dexes.add(BuiltInLibraries.getLibraryDexFile(BuiltInLibraries.HTTP_LEGACY_ANDROID));
        }

        /* Add used built-in libraries' DEX files */
        for (Jp builtInLibrary : builtInLibraryManager.getLibraries()) {
            File dexFile = BuiltInLibraries.getLibraryDexFile(builtInLibrary.getName());
            if (dexFile.exists()) {
                dexes.add(dexFile);
            }
        }

        /* Add local libraries' main DEX files */
        ArrayList<HashMap<String, Object>> list = mll.list;
        for (int i1 = 0, listSize = list.size(); i1 < listSize; i1++) {
            HashMap<String, Object> localLibrary = list.get(i1);
            Object localLibraryName = localLibrary.get("name");

            if (localLibraryName instanceof String) {
                Object localLibraryDexPath = localLibrary.get("dexPath");

                if (localLibraryDexPath instanceof String) {
                    if (proguard.libIsProguardFMEnabled((String) localLibraryName) && !shrinkerSkipped) {
                        LogUtil.d(TAG, "Full Mode: skipping prebuilt DEX of " + localLibraryName
                                + ", its classes must come from the shrinker output");
                    }
                    if (!proguard.libIsProguardFMEnabled((String) localLibraryName) || shrinkerSkipped) {
                        dexes.add(new File((String) localLibraryDexPath));
                        /* Add library's extra DEX files */
                        File localLibraryDirectory = new File((String) localLibraryDexPath).getParentFile();

                        if (localLibraryDirectory != null) {
                            File primaryDex = new File((String) localLibraryDexPath);
                            for (File localLibraryDex : DexFileSet.listNamedDexFiles(
                                    localLibraryDirectory)) {
                                if (!localLibraryDex.equals(primaryDex)) {
                                    dexes.add(localLibraryDex);
                                }
                            }
                        }
                    }
                } else {
                    SketchwareUtil.toastError(Helper.getResString(R.string.build_invalid_local_lib_dex_file_path, i1), Toast.LENGTH_LONG);
                }
            } else {
                SketchwareUtil.toastError(Helper.getResString(R.string.build_invalid_local_lib_name, i1), Toast.LENGTH_LONG);
            }
        }

        dexes.addAll(DexFileSet.listValidatedDexFiles(
                new File(yq.binDirectoryPath, "dex")));

        LogUtil.d(TAG, "Will merge these " + dexes.size() + " DEX files to classes.dex: " + dexes);

        if (settings.getMinSdkVersion() < 21 || !yq.N.isDebugBuild) {
            try {
                File mergedDexDirectory = new File(yq.binDirectoryPath, "merged-dex");
                dexesToAddButNotMerge = new ArrayList<>(dexLibraries(mergedDexDirectory, dexes));
            } catch (Exception | OutOfMemoryError | StackOverflowError e) {
                if (settings.getMinSdkVersion() < 21) {
                    throw e;
                }

                /* ART supports multiple DEX files natively, so keep the inputs separate. */
                LogUtil.e(TAG, "Merging DEX files failed, keeping source DEX files separate",
                        new RuntimeException(e));
                dexesToAddButNotMerge = getDexesWithoutMerging(dexes);
            }
            LogUtil.d(TAG, "Merging DEX files took " + (System.currentTimeMillis() - savedTimeMillis) + " ms");
        } else {
            dexesToAddButNotMerge = dexes;
            LogUtil.d(TAG, "Skipped merging DEX files due to debug build with minSdkVersion >= 21");
        }
    }

    /**
     * Extracts AAPT2 binaries (if they need to be extracted).
     *
     * @throws By If anything goes wrong while extracting
     */
    public void maybeExtractAapt2() throws By {
        var abi = Build.SUPPORTED_ABIS[0];
        try {
            if (hasFileChanged("aapt/aapt2-" + abi, aapt2Binary.getAbsolutePath())) {
                Os.chmod(aapt2Binary.getAbsolutePath(), S_IRUSR | S_IWUSR | S_IXUSR);
            }
        } catch (Exception e) {
            LogUtil.e(TAG, "Failed to extract AAPT2 binaries", e);
            // noinspection ConstantValue: the bytecode's lying
            throw new By(
                    e instanceof FileNotFoundException fileNotFoundException ?
                            "Looks like the device's architecture (" + abi + ") isn't supported.\n"
                                    + Log.getStackTraceString(fileNotFoundException)
                            : "Couldn't extract AAPT2 binaries! Message: " + e.getMessage()
            );
        }
    }

    /**
     * Checks if we need to extract any library/dependency from assets to filesDir,
     * and extracts them, if needed. Also initializes used built-in libraries.
     */
    public void buildBuiltInLibraryInformation() {
        if (yq.N.g) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.ANDROIDX_APPCOMPAT);
            builtInLibraryManager.addLibrary(BuiltInLibraries.ANDROIDX_COORDINATORLAYOUT);
            builtInLibraryManager.addLibrary(BuiltInLibraries.MATERIAL);
        }
        if (yq.N.isFirebaseEnabled) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.FIREBASE_COMMON);
        }
        if (yq.N.isFirebaseAuthUsed) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.FIREBASE_AUTH);
        }
        if (yq.N.isFirebaseDatabaseUsed) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.FIREBASE_DATABASE);
        }
        if (yq.N.isFirebaseStorageUsed) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.FIREBASE_STORAGE);
        }
        if (yq.N.isMapUsed) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.PLAY_SERVICES_MAPS);
        }
        if (yq.N.isAdMobEnabled) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.PLAY_SERVICES_ADS);
        }
        if (yq.N.isGsonUsed) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.GSON);
        }
        if (yq.N.isGlideUsed) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.GLIDE);
        }
        if (yq.N.isHttp3Used) {
            builtInLibraryManager.addLibrary(BuiltInLibraries.OKHTTP_ANDROID);
        }

        KotlinCompilerBridge.maybeAddKotlinBuiltInLibraryDependenciesIfPossible(this, builtInLibraryManager);

        ExtLibSelected.addUsedDependencies(yq.N.x, builtInLibraryManager);
    }

    public BuiltInLibraryManager getBuiltInLibraryManager() {
        return builtInLibraryManager;
    }

    /**
     * Sign the debug APK file with testkey.
     * <p>
     * This method uses apksigner, but kellinwood's zipsigner as fallback.
     */
    public void signDebugApk() throws GeneralSecurityException, IOException, ClassNotFoundException, IllegalAccessException, InstantiationException {
        long phaseStartedNanos = startBuildPhase("signing");
        try {
        File finalApk = new File(yq.finalToInstallApkPath);
        File stagedApk = getStagedBuildArtifact(finalApk);
        TestkeySignBridge.signWithTestkey(yq.unsignedUnalignedApkPath,
                stagedApk.getAbsolutePath());
        validateApkOutput(stagedApk);
        publishBuildArtifact(stagedApk, finalApk);
        } finally {
            finishBuildPhase("signing", phaseStartedNanos);
        }
    }


    /**
     * Adds all built-in libraries' ProGuard rules to {@code args}, if any.
     *
     * @param args List of arguments to add built-in libraries' ProGuard roles to.
     */
    private void proguardAddLibConfigs(List<String> args) {
        for (Jp library : builtInLibraryManager.getLibraries()) {
            File config = BuiltInLibraries.getLibraryProguardConfiguration(library.getName());
            if (config.exists()) {
                args.add("-include");
                args.add(config.getAbsolutePath());
            }
        }
    }

    /**
     * Generates default ProGuard R.java rules and adds them to {@code args}.
     *
     * @param args List of arguments to add R.java rules to.
     */
    private void proguardAddRjavaRules(List<String> args) {
        FileUtil.writeFile(yq.proguardAutoGeneratedExclusions, getRJavaRules());
        args.add("-include");
        args.add(yq.proguardAutoGeneratedExclusions);
    }

    private String getRJavaRules() {
        StringBuilder sb = new StringBuilder("# R.java rules");
        for (Jp jp : builtInLibraryManager.getLibraries()) {
            if (jp.hasResources() && !jp.getPackageName().isEmpty()) {
                sb.append("\n");
                sb.append("-keep class ");
                sb.append(jp.getPackageName());
                sb.append(".** { *; }");
            }
        }
        for (HashMap<String, Object> hashMap : mll.list) {
            String obj = hashMap.get("name").toString();
            if (hashMap.containsKey("packageName") && !proguard.libIsProguardFMEnabled(obj)) {
                sb.append("\n");
                sb.append("-keep class ");
                sb.append(hashMap.get("packageName").toString());
                sb.append(".** { *; }");
            }
        }

        return sb.toString();
    }

    /**
     * Writes safety rules that are added to every R8 run, so that projects whose own ProGuard rules
     * were created before these rules existed (imported projects) are protected as well.
     *
     * @return The absolute path of the rules file
     * @throws IOException Thrown if the file couldn't be written
     */
    /**
     * Keeps the names of service interfaces and their implementations declared in META-INF/services of the JARs R8 processes.
     * ServiceLoader finds implementations by name through those files, and R8 doesn't rewrite them, so renaming or removing
     * the classes would break the lookup.
     */
    private void appendServiceKeepRules(StringBuilder rules) {
        List<File> jars = new ArrayList<>();
        for (HashMap<String, Object> library : mll.list) {
            Object name = library.get("name");
            Object jarPath = library.get("jarPath");
            if (name != null && jarPath != null && proguard.libIsProguardFMEnabled(name.toString())) {
                jars.add(new File(jarPath.toString()));
            }
        }

        Pattern classNamePattern = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$.]*");
        LinkedHashSet<String> keepRules = new LinkedHashSet<>();
        String servicesPrefix = "META-INF/services/";

        for (File jar : jars) {
            if (!jar.isFile()) {
                continue;
            }

            try (ZipFile zip = new ZipFile(jar)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String entryName = entry.getName();
                    if (entry.isDirectory() || !entryName.startsWith(servicesPrefix)) {
                        continue;
                    }

                    String service = entryName.substring(servicesPrefix.length());
                    if (!classNamePattern.matcher(service).matches()) {
                        continue;
                    }

                    keepRules.add("-keepnames class " + service);

                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            int commentStart = line.indexOf('#');
                            if (commentStart >= 0) {
                                line = line.substring(0, commentStart);
                            }

                            line = line.trim();
                            if (classNamePattern.matcher(line).matches()) {
                                keepRules.add("-keep class " + line + " {\n    <init>();\n}");
                            }
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                LogUtil.e(TAG, "Couldn't read service files of " + jar, new RuntimeException(e));
            }
        }

        for (String rule : keepRules) {
            rules.append(rule).append('\n');
        }
    }

    /**
     * Full Mode libraries replacing an excluded built-in are the only copy of those classes, so
     * they are kept intact. Other Full Mode libraries remain free to shrink.
     */
    private void appendFullModeKeepRules(StringBuilder rules) {
        LinkedHashSet<String> excludedPackages = new LinkedHashSet<>();
        LinkedHashSet<String> excludedNames = new LinkedHashSet<>();
        String configPath = FileUtil.getExternalStorageDir() + "/.sketchware/data/"
                + yq.sc_id + "/excluded_library";
        if (FileUtil.isExistFile(configPath)) {
            try {
                JsonObject config = JsonParser.parseString(FileUtil.readFile(configPath)).getAsJsonObject();
                if (config.has("first") && config.get("first").getAsBoolean() && config.has("second")) {
                    for (JsonElement element : config.getAsJsonArray("second")) {
                        String name = element.getAsString();
                        excludedNames.add(libraryBaseName(name));
                        /* Some built-ins have no R package and cannot contribute a keep prefix. */
                        for (BuiltInLibraries.BuiltInLibrary library
                                : BuiltInLibraries.KNOWN_BUILT_IN_LIBRARIES) {
                            if (library.getName().equals(name)) {
                                library.getPackageName().ifPresent(pkg -> {
                                    if (!pkg.isEmpty()) excludedPackages.add(pkg);
                                });
                                break;
                            }
                        }
                    }
                }
            } catch (RuntimeException e) {
                LogUtil.e(TAG, "Could not read excluded built-in libraries", e);
            }
        }

        if (excludedPackages.isEmpty() && excludedNames.isEmpty()) return;

        LinkedHashSet<String> kept = new LinkedHashSet<>();
        for (HashMap<String, Object> library : mll.list) {
            Object name = library.get("name");
            if (name == null || !proguard.libIsProguardFMEnabled(name.toString())) continue;
            boolean replacesBuiltIn = excludedNames.contains(libraryBaseName(name.toString()));
            Object packageName = library.get("packageName");
            if (packageName instanceof String pkg && !pkg.isEmpty()) {
                if (replacesBuiltIn || excludedPackages.contains(pkg)) kept.add(pkg + ".**");
                continue;
            }
            /* No package metadata: keep its classes only if it replaces an excluded built-in. */
            Object jarPath = library.get("jarPath");
            if (!(jarPath instanceof String path)) continue;
            ArrayList<String> jarClasses = new ArrayList<>();
            boolean replacesExcluded = false;
            try (ZipFile jar = new ZipFile(path)) {
                Enumeration<? extends ZipEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String entry = entries.nextElement().getName();
                    if (entry.endsWith(".class")) {
                        String className = entry.substring(0, entry.length() - 6).replace('/', '.');
                        jarClasses.add(className);
                        if (!replacesExcluded && matchesExcludedPackage(className, excludedPackages)) {
                            replacesExcluded = true;
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                LogUtil.e(TAG, "Could not scan " + path + " for Full Mode classes", e);
            }
            if (replacesBuiltIn || replacesExcluded) {
                kept.addAll(jarClasses);
            }
        }

        LogUtil.d(TAG, "Full Mode: keeping " + kept.size() + " excluded built-in class(es)");
        for (String className : kept) {
            rules.append("-keep class ").append(className).append(" { *; }\n");
        }
    }

    private static final Pattern LIBRARY_VERSION_PATTERN = Pattern.compile("-(?:v)?\\d+\\..*$");

    /** Matches a local library to the built-in it replaces even when version names differ. */
    private static String libraryBaseName(String name) {
        Matcher matcher = LIBRARY_VERSION_PATTERN.matcher(name);
        return matcher.find() ? name.substring(0, matcher.start()) : name;
    }

    private static boolean matchesExcludedPackage(String className, Set<String> excludedPackages) {
        for (String pkg : excludedPackages) {
            if (className.startsWith(pkg + ".")) {
                return true;
            }
        }
        return false;
    }

    private boolean usesGoogleAds() {
        try {
            File manifest = new File(yq.androidManifestPath);
            if (manifest.exists()) {
                String text = new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8);
                if (text.contains("com.google.android.gms.ads")) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }

        for (HashMap<String, Object> library : mll.list) {
            Object name = library.get("name");
            if (name != null && name.toString().toLowerCase(Locale.ROOT).contains("play-services-ads")) {
                return true;
            }
        }

        return false;
    }

    private String writeInjectedRules() throws IOException {
        StringBuilder rules = new StringBuilder();
        rules.append("# Added automatically by Sketchware Pro on every build\n");
        rules.append("-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions,*Annotation*\n");
        rules.append("-keepattributes SourceFile,LineNumberTable\n");
        rules.append("-renamesourcefileattribute SourceFile\n");
        rules.append("-keepclassmembers class * {\n    @com.google.gson.annotations.SerializedName <fields>;\n}\n");
        /* Android instantiates nested SavedState classes reflectively when saving view state,
         * so the shrinker cannot see those references from XML or generated code. */
        rules.append("-keep class **$SavedState { *; }\n");

        if (new StringfogHandler(yq.sc_id).isStringfogEnabled()) {
            /* StringFog's runtime is called from rewritten bytecode, the shrinker must not merge or rename it */
            rules.append("-keep class com.github.megatronking.stringfog.** { *; }\n");
        }

        if (!proguard.isShrinkEnabled()) {
            /* Without shrinking, the shrinker keeps every class and member */
            rules.append("-dontshrink\n");
        }

        if (!proguard.isObfuscateEnabled()) {
            /* Names stay readable, so the mapping file is only a 1:1 reflection of the source */
            rules.append("-dontobfuscate\n");
        }

        if (!proguard.isOptimizeEnabled()) {
            /* Optimization is opt-in per project, see ProguardHandler#isOptimizeEnabled() */
            rules.append("-dontoptimize\n");
        }

        if (usesGoogleAds()) {
            /* Rules from Google's official AdMob sample apps */
            rules.append("-keep public class com.google.android.gms.ads.** {\n    public *;\n}\n");
            rules.append("-keep public class com.google.ads.** {\n    public *;\n}\n");
            rules.append("-keep class * extends java.util.ListResourceBundle {\n    protected java.lang.Object[][] getContents();\n}\n");
            rules.append("-keep public class com.google.android.gms.common.internal.safeparcel.SafeParcelable {\n    public static final *** NULL;\n}\n");
            rules.append("-keepnames @com.google.android.gms.common.annotation.KeepName class *\n");
            rules.append("-keepclassmembernames class * {\n    @com.google.android.gms.common.annotation.KeepName *;\n}\n");
        }

        appendServiceKeepRules(rules);
        appendFullModeKeepRules(rules);

        File rulesFile = new File(yq.binDirectoryPath, "sketchware_extra_rules.pro");
        Files.writeString(rulesFile.toPath(), rules.toString());
        return rulesFile.getAbsolutePath();
    }

    /** Records process and system memory around shrinker stages so device failures can be diagnosed. */
    public void logShrinkerTelemetry(String stage) {
        try {
            Runtime runtime = Runtime.getRuntime();
            long usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L);
            long maxMb = runtime.maxMemory() / (1024L * 1024L);
            int threads = Thread.activeCount();
            int requestedWorkers = proguard == null ? -1 : proguard.getR8Threads();
            long processPssKb = -1;
            long dalvikPssKb = -1;
            long nativePssKb = -1;
            long otherPssKb = -1;
            long nativeHeapAllocatedKb = -1;
            try {
                Debug.MemoryInfo processMemoryInfo = new Debug.MemoryInfo();
                Debug.getMemoryInfo(processMemoryInfo);
                processPssKb = processMemoryInfo.getTotalPss();
                dalvikPssKb = processMemoryInfo.dalvikPss;
                nativePssKb = processMemoryInfo.nativePss;
                otherPssKb = processMemoryInfo.otherPss;
                nativeHeapAllocatedKb = Debug.getNativeHeapAllocatedSize() / 1024L;
            } catch (Throwable ignored) {
            }

            long availableMemoryMb = -1;
            long totalMemoryMb = -1;
            long lowMemoryThresholdMb = -1;
            boolean lowMemory = false;
            try {
                ActivityManager activityManager =
                        (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (activityManager != null) {
                    ActivityManager.MemoryInfo systemMemoryInfo = new ActivityManager.MemoryInfo();
                    activityManager.getMemoryInfo(systemMemoryInfo);
                    availableMemoryMb = systemMemoryInfo.availMem / (1024L * 1024L);
                    totalMemoryMb = systemMemoryInfo.totalMem / (1024L * 1024L);
                    lowMemoryThresholdMb = systemMemoryInfo.threshold / (1024L * 1024L);
                    lowMemory = systemMemoryInfo.lowMemory;
                }
            } catch (Throwable ignored) {
            }
            LogUtil.d(TAG, stage + " telemetry: activeThreads=" + threads
                    + ", requestedWorkerThreads=" + requestedWorkers
                    + ", heapUsed=" + usedMb + "MB/" + maxMb + "MB"
                    + ", processPss=" + processPssKb + "KB (dalvik=" + dalvikPssKb
                    + "KB, native=" + nativePssKb + "KB, other=" + otherPssKb + "KB)"
                    + ", nativeHeapAllocated=" + nativeHeapAllocatedKb + "KB"
                    + ", systemMemory=" + availableMemoryMb + "MB available/" + totalMemoryMb
                    + "MB total, threshold=" + lowMemoryThresholdMb + "MB, low=" + lowMemory);

            FirebaseCrashlytics crashlytics = FirebaseCrashlytics.getInstance();
            crashlytics.setCustomKey("telemetry_stage", stage);
            crashlytics.setCustomKey("active_threads", threads);
            crashlytics.setCustomKey("shrinker_requested_worker_threads", requestedWorkers);
            crashlytics.setCustomKey("heap_used_mb", usedMb);
            crashlytics.setCustomKey("heap_max_mb", maxMb);
            crashlytics.setCustomKey("process_pss_kb", processPssKb);
            crashlytics.setCustomKey("process_dalvik_pss_kb", dalvikPssKb);
            crashlytics.setCustomKey("process_native_pss_kb", nativePssKb);
            crashlytics.setCustomKey("process_other_pss_kb", otherPssKb);
            crashlytics.setCustomKey("native_heap_allocated_kb", nativeHeapAllocatedKb);
            crashlytics.setCustomKey("system_available_memory_mb", availableMemoryMb);
            crashlytics.setCustomKey("system_total_memory_mb", totalMemoryMb);
            crashlytics.setCustomKey("system_low_memory_threshold_mb", lowMemoryThresholdMb);
            crashlytics.setCustomKey("system_low_memory", lowMemory);
        } catch (Throwable ignored) {
        }
    }

    public void runR8() throws IOException {
        Thread requestThread = Thread.currentThread();
        r8AdmissionThread = requestThread;
        try {
            try (BuildMemoryBudgetManager.CompilationLease ignored =
                         BuildMemoryBudgetManager.acquireR8Compilation()) {
                if (requestThread.isInterrupted()) {
                    throw new IOException("R8 compilation was cancelled while waiting for the build slot");
                }
                runR8WithCompilationLease();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("R8 compilation was cancelled while waiting for the build slot",
                        interrupted);
            }
        } finally {
            if (r8AdmissionThread == requestThread) r8AdmissionThread = null;
        }
    }

    private void runR8WithCompilationLease() throws IOException {
        long savedTimeMillis = System.currentTimeMillis();

        long requestPreparationStartedNanos = System.nanoTime();
        CompilationRequest request;
        try {
            ArrayList<String> config = new ArrayList<>();
            config.add(ProguardHandler.ANDROID_PROGUARD_RULES_PATH);
            config.add(yq.proguardAaptRules);
            config.add(proguard.getCustomProguardRules());
            config.add(writeInjectedRules());
            var rules = new ArrayList<>(Arrays.asList(getRJavaRules().split("\n")));
            for (Jp library : builtInLibraryManager.getLibraries()) {
                File f = BuiltInLibraries.getLibraryProguardConfiguration(library.getName());
                if (f.exists()) {
                    config.add(f.getAbsolutePath());
                }
            }
            config.addAll(mll.getPgRules());
            ArrayList<String> jars = new ArrayList<>();
            jars.add(yq.compiledClassesPath + ".jar");
            ArrayList<String> fullModeLibs = new ArrayList<>();

            for (HashMap<String, Object> hashMap : mll.list) {
                String obj = hashMap.get("name").toString();
                if (hashMap.containsKey("jarPath") && proguard.libIsProguardFMEnabled(obj)) {
                    jars.add(hashMap.get("jarPath").toString());
                    fullModeLibs.add(obj);
                }
            }
            logShrinkerTelemetry("r8_start");
            LogUtil.d(TAG, "Running R8: " + jars.size() + " program jars, " + config.size()
                    + " config files, requestedThreads=" + proguard.getR8Threads()
                    + ", shrink=" + proguard.isShrinkEnabled()
                    + ", obfuscate=" + proguard.isObfuscateEnabled()
                    + ", optimize=" + proguard.isOptimizeEnabled()
                    + ", fullModeLibs=" + fullModeLibs);
            long classpathPreparationStartedNanos = System.nanoTime();
            String[] libraryFiles;
            try {
                libraryFiles = getProguardClasspath().split(":");
            } finally {
                recordBuildPhaseDuration("r8ClasspathPreparation", classpathPreparationStartedNanos);
            }
            request = new CompilationRequest(yq.sc_id,
                    rules.toArray(new String[0]), config.toArray(new String[0]),
                    libraryFiles, jars.toArray(new String[0]),
                    settings.getMinSdkVersion(), proguard.getR8Threads(),
                    new File(yq.binDirectoryPath, "dex").getAbsolutePath(), yq.proguardMappingPath);
        } finally {
            recordBuildPhaseDuration("r8RequestPreparation", requestPreparationStartedNanos);
        }
        final String[] libraryFilesForStats = request.getLibraryFiles();
        withBuildObservability(observability -> observability.recordDependencyPathStatistics(
                libraryFilesForStats));
        String r8Backend = proguard.getR8Backend();
        boolean hotspotRuntimePackaged = pro.sketchware.BuildConfig.HOTSPOT_RUNTIME_PACKAGED;
        if (R8BackendFactory.EMBEDDED_HOTSPOT.equals(r8Backend)
                && !hotspotRuntimePackaged) {
            LogUtil.w(TAG, "HotSpot runtime is not packaged; using the original ART backend");
            r8Backend = R8BackendFactory.ORIGINAL_ART;
        }
        BuildMemoryBudgetPolicy.Budget artBudget = null;
        BuildMemoryBudgetPolicy.Budget hotspotBudget = null;
        BuildMemoryBudgetPolicy.Budget inputPreparationBudget;
        String budgetFailure = null;
        long memoryBudgetStartedNanos = System.nanoTime();
        try {
            if (!R8BackendFactory.EMBEDDED_HOTSPOT.equals(r8Backend)) {
                final BuildMemoryBudgetPolicy.Budget measuredArtBudget =
                        BuildMemoryBudgetManager.estimate(context);
                artBudget = measuredArtBudget;
                withBuildObservability(observability -> {
                    observability.recordMemoryBudgetDecision(
                            "project_builder_r8_pre_jar", measuredArtBudget);
                    observability.flush();
                });
            }
            boolean artRejected = artBudget != null
                    && !BuildMemoryBudgetPolicy.allowsCompilationToStart(artBudget);
            if (R8BackendFactory.EMBEDDED_HOTSPOT.equals(r8Backend)
                    || (R8BackendFactory.ORIGINAL_ART.equals(r8Backend) && artRejected
                    && hotspotRuntimePackaged)) {
                boolean hotspotIs64Bit = "arm64-v8a".equals(
                        pro.sketchware.BuildConfig.HOTSPOT_ABI)
                        || "x86_64".equals(pro.sketchware.BuildConfig.HOTSPOT_ABI);
                final BuildMemoryBudgetPolicy.Budget measuredHotspotBudget =
                        BuildMemoryBudgetManager.estimateHotSpot(context,
                                proguard.getHotSpotHeapLimitBytes(), hotspotIs64Bit);
                hotspotBudget = measuredHotspotBudget;
                withBuildObservability(observability -> {
                    observability.recordMemoryBudgetDecision(
                            "project_builder_hotspot_r8_pre_jar", measuredHotspotBudget);
                    observability.flush();
                });
            }
            r8Backend = R8BackendFactory.selectForMemoryBudget(r8Backend,
                    hotspotRuntimePackaged, artBudget, hotspotBudget);
            inputPreparationBudget = R8BackendFactory.EMBEDDED_HOTSPOT.equals(r8Backend)
                    ? hotspotBudget : artBudget;
        } catch (RuntimeException memoryError) {
            inputPreparationBudget = null;
            budgetFailure = "R8 admission measurements were unavailable: "
                    + memoryError.getClass().getSimpleName();
        } finally {
            recordBuildPhaseDuration("r8InputBudgetPreflight", memoryBudgetStartedNanos);
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("R8 compilation was cancelled during memory admission");
        }
        CompilerBackend backend = R8BackendFactory.create(context, r8Backend,
                proguard.getHotSpotHeapLimitBytes());
        final String selectedBackend = r8Backend;
        withBuildObservability(observability -> observability.setBackend(selectedBackend));
        LogUtil.d(TAG, "R8 backend=" + r8Backend);
        try {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("R8 compilation was cancelled before JAR generation");
            }
            if (inputPreparationBudget == null
                    || !BuildMemoryBudgetPolicy.allowsCompilationToStart(inputPreparationBudget)) {
                int requestedWorkers = request.getWorkerCount();
                int configuredWorkers = BuildMemoryBudgetPolicy.limitWorkers(requestedWorkers,
                        inputPreparationBudget == null
                                ? 1 : inputPreparationBudget.recommendedWorkers);
                String compilerName = R8BackendFactory.EMBEDDED_HOTSPOT.equals(r8Backend)
                        ? "HotSpot" : "ART";
                String message = budgetFailure != null ? budgetFailure
                        : compilerName + " R8 was not started: system memory pressure="
                        + inputPreparationBudget.pressure + ", available="
                        + inputPreparationBudget.availableMemoryBytes + " bytes, recommended heap "
                        + "ceiling=" + inputPreparationBudget.recommendedHeapCeilingBytes + " bytes";
                BuildDiagnostics diagnostics = BuildDiagnostics.memoryBudgetExceeded(message)
                        .withWorkerConfiguration(requestedWorkers, configuredWorkers);
                lastR8Diagnostics = diagnostics;
                throw new CompilerFailureException(diagnostics, null);
            }
            long inputStartedNanos = startBuildPhase("inputPreparation");
            try {
                int programClassCount = JarBuilder.INSTANCE.generateJar(
                        new File(yq.compiledClassesPath));
                try {
                    String projectClassesJarPath = new File(yq.compiledClassesPath + ".jar")
                            .getCanonicalPath();
                    for (String inputFile : request.getInputFiles()) {
                        File programJar = new File(inputFile);
                        if (!projectClassesJarPath.equals(programJar.getCanonicalPath())) {
                            programClassCount += JarBuilder.INSTANCE.countClassEntries(programJar);
                        }
                    }
                } catch (IOException | RuntimeException countError) {
                    programClassCount = -1;
                    LogUtil.w(TAG, "Could not count all R8 program classes: "
                            + countError.getClass().getSimpleName());
                }
                request = request.withProgramClassCount(programClassCount);
            } finally {
                finishBuildPhase("inputPreparation", inputStartedNanos);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("R8 compilation was cancelled after JAR generation");
            }
            activeR8Backend = backend;
            CompilationResult result = backend.compile(request, createCompilerListener());
            BuildDiagnostics diagnostics = result.getDiagnostics();
            lastR8Diagnostics = diagnostics;
            LogUtil.d(TAG, "R8 result: backend=" + r8Backend
                    + " phase=" + diagnostics.getPhase()
                    + " category=" + diagnostics.getCategory()
                    + " heapUsedBytes=" + diagnostics.getHeapUsedBytes()
                    + " heapMaxBytes=" + diagnostics.getHeapMaxBytes()
                    + " processPssKb=" + diagnostics.getProcessPssKb()
                    + " processPid=" + diagnostics.getProcessPid()
                    + " requestedWorkerThreads=" + diagnostics.getRequestedWorkerCount()
                    + " configuredWorkerThreads=" + diagnostics.getConfiguredWorkerCount());
            try {
                FirebaseCrashlytics crashlytics = FirebaseCrashlytics.getInstance();
                crashlytics.setCustomKey("r8_result_category", diagnostics.getCategory());
                crashlytics.setCustomKey("r8_result_heap_used_bytes", diagnostics.getHeapUsedBytes());
                crashlytics.setCustomKey("r8_result_heap_max_bytes", diagnostics.getHeapMaxBytes());
                crashlytics.setCustomKey("r8_result_process_pss_kb", diagnostics.getProcessPssKb());
                crashlytics.setCustomKey("r8_requested_worker_threads",
                        diagnostics.getRequestedWorkerCount());
                crashlytics.setCustomKey("r8_configured_worker_threads",
                        diagnostics.getConfiguredWorkerCount());
            } catch (Throwable ignored) {
            }
            if (!result.isSuccess()) {
                throw new CompilerFailureException(result.getDiagnostics(), result.getFailure());
            }
        } catch (Exception | OutOfMemoryError | StackOverflowError e) {
            logShrinkerTelemetry("r8_failure");
            try {
                FirebaseCrashlytics crashlytics = FirebaseCrashlytics.getInstance();
                crashlytics.setCustomKey("compiler_stage", "runR8");
                crashlytics.setCustomKey("r8_min_sdk", settings.getMinSdkVersion());
                crashlytics.setCustomKey("r8_requested_threads", proguard.getR8Threads());
                crashlytics.setCustomKey("r8_backend", r8Backend);
                crashlytics.setCustomKey("r8_optimize", proguard.isOptimizeEnabled());
                crashlytics.log("R8 build failure: " + e.getMessage());
                crashlytics.recordException(e);
            } catch (Throwable ignored) {
            }
            throw new IOException(e);
        } finally {
            activeR8Backend = null;
        }
        logShrinkerTelemetry("r8_success");
        LogUtil.d(TAG, "R8 took " + (System.currentTimeMillis() - savedTimeMillis)
                + " ms; produced " + DexFileSet.listValidatedDexFiles(
                new File(yq.binDirectoryPath, "dex")).size()
                + " dex files, mapping: " + yq.proguardMappingPath);
    }

    public void cancelR8Compilation() {
        CompilerBackend backend = activeR8Backend;
        if (backend != null) {
            backend.cancel();
            return;
        }
        Thread admissionThread = r8AdmissionThread;
        if (admissionThread != null) admissionThread.interrupt();
    }

    public BuildDiagnostics getLastR8Diagnostics() {
        return lastR8Diagnostics;
    }

    public void runProguard() throws IOException {
        long savedTimeMillis = System.currentTimeMillis();

        ArrayList<String> args = new ArrayList<>();

        /* Include global ProGuard rules */
        args.add("-include");
        args.add(ProguardHandler.ANDROID_PROGUARD_RULES_PATH);

        /* Include ProGuard rules generated by AAPT2 */
        args.add("-include");
        args.add(yq.proguardAaptRules);

        /* Include custom ProGuard rules */
        args.add("-include");
        args.add(proguard.getCustomProguardRules());

        /* Include generated rules: switch overrides, keep rules and local library services */
        args.add("-include");
        args.add(writeInjectedRules());

        proguardAddLibConfigs(args);
        proguardAddRjavaRules(args);

        /* Include local libraries' ProGuard rules */
        for (String rule : mll.getPgRules()) {
            args.add("-include");
            args.add(rule);
        }

        /* Include compiled Java classes (?) IT SAYS -in*jar*s, so why include .class es? */
        args.add("-injars");
        args.add(yq.compiledClassesPath);

        ArrayList<String> fullModeLibs = new ArrayList<>();
        for (HashMap<String, Object> hashMap : mll.list) {
            String obj = hashMap.get("name").toString();
            if (hashMap.containsKey("jarPath") && proguard.libIsProguardFMEnabled(obj)) {
                args.add("-injars");
                args.add(hashMap.get("jarPath").toString());
                fullModeLibs.add(obj);
            }
        }
        logShrinkerTelemetry("proguard_start");
        LogUtil.d(TAG, "Running ProGuard: fullModeLibs=" + fullModeLibs
                + ", shrink=" + proguard.isShrinkEnabled()
                + ", obfuscate=" + proguard.isObfuscateEnabled()
                + ", optimize=" + proguard.isOptimizeEnabled());
        args.add("-libraryjars");
        args.add(getProguardClasspath());
        args.add("-outjars");
        args.add(yq.proguardClassesPath);
        if (proguard.isDebugFilesEnabled()) {
            args.add("-printseeds");
            args.add(yq.proguardSeedsPath);
            args.add("-printusage");
            args.add(yq.proguardUsagePath);
            args.add("-printmapping");
            args.add(yq.proguardMappingPath);
        }
        LogUtil.d(TAG, "About to run ProGuard with these arguments: " + args);

        Configuration configuration = new Configuration();

        try {
            ConfigurationParser parser = new ConfigurationParser(args.toArray(new String[0]), System.getProperties());
            try {
                parser.parse(configuration);
            } finally {
                parser.close();
            }
        } catch (ParseException e) {
            throw new IOException(e);
        }

        /* ProGuard has no thread option and runs its passes sequentially on this thread. */
        try {
            new ProGuard(configuration).execute();
        } catch (Exception e) {
            throw new IOException(e);
        }

        logShrinkerTelemetry("proguard_success");
        LogUtil.d(TAG, "ProGuard took " + (System.currentTimeMillis() - savedTimeMillis) + " ms");
    }

    public void runStringfog() {
        try {
            File mappingFile = new File(yq.binDirectoryPath, "stringFogMapping.txt");
            File compiledClassesDir = new File(yq.compiledClassesPath);
            StringFogInjector.processDirectory(compiledClassesDir, mappingFile);
            /*
             * Do not extract stringfog.zip here: it contains a legacy runtime whose
             * decrypt(String, String) uses the key argument as a plain string, while
             * StringFog core 5.2.0 passes a Base64-encoded key. The matching runtime is
             * generated into the project's sources by StringFogRuntime before compiling.
             */
        } catch (Exception e) {
            LogUtil.e("StringFog", "Failed to run StringFog", e);
        }
    }

    public void runZipalign(String inPath, String outPath) throws By {
        long phaseStartedNanos = startBuildPhase("zipalign");
        try {
        LogUtil.d(TAG, "About to zipalign " + inPath + " to " + outPath);
        long savedTimeMillis = System.currentTimeMillis();

        File output = new File(outPath);
        File stagedOutput;
        try {
            stagedOutput = getStagedBuildArtifact(output);
        } catch (IOException e) {
            throw new By("Couldn't prepare zipalign output " + outPath + ": "
                    + Log.getStackTraceString(e));
        }
        try (RandomAccessFile in = new RandomAccessFile(inPath, "r");
             FileOutputStream out = new FileOutputStream(stagedOutput)) {
            ZipAlign.alignZip(in, out);
        } catch (IOException e) {
            throw new By("Couldn't run zipalign on " + inPath + " with output path " + outPath + ": " + Log.getStackTraceString(e));
        } catch (InvalidZipException e) {
            throw new By("Failed to zipalign due to the given zip being invalid: " + Log.getStackTraceString(e));
        }

        try {
            validateApkOutput(stagedOutput);
            publishBuildArtifact(stagedOutput, output);
        } catch (IOException e) {
            throw new By("Zipaligned APK failed validation: " + Log.getStackTraceString(e));
        }

        LogUtil.d(TAG, "zipalign took " + (System.currentTimeMillis() - savedTimeMillis) + " ms");
        } finally {
            finishBuildPhase("zipalign", phaseStartedNanos);
        }
    }

    public void setBuildAppBundle(boolean buildAppBundle) {
        this.buildAppBundle = buildAppBundle;
    }
}
