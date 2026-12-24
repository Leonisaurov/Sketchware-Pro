package mod.pranav.build

import android.content.Context
import android.os.Process
import com.android.tools.r8.CompilationMode
import com.android.tools.r8.OutputMode
import com.android.tools.r8.R8
import com.android.tools.r8.R8Command
import com.android.tools.r8.origin.Origin
import com.google.firebase.crashlytics.FirebaseCrashlytics
import java.io.File
import java.nio.file.Paths
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class R8Compiler(context: Context) : CompilerBackend {
    private val context = context.applicationContext
    private val cancelled = AtomicBoolean(false)
    @Volatile private var activeExecutor: ExecutorService? = null

    override fun compile(request: CompilationRequest,
            listener: CompilerBackend.ProgressListener?): CompilationResult {
        val staging = CompilationFileStaging(request)
        var executor: ExecutorService? = null
        var succeeded = false
        val requestedThreads = request.workerCount.coerceAtLeast(1)
        val budget = BuildMemoryBudgetManager.estimate(context)
        val threads = BuildMemoryBudgetPolicy.limitWorkers(requestedThreads,
                budget.recommendedWorkers)
        fun telemetry(stage: String) {
            try {
                val runtime = Runtime.getRuntime()
                val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
                val maxMb = runtime.maxMemory() / (1024L * 1024L)
                val active = Thread.activeCount()
                println("R8Compiler $stage: activeThreads=$active requestedWorkerThreads=$requestedThreads workerThreads=$threads pressure=${budget.pressure} heapUsed=${usedMb}MB/${maxMb}MB")
                FirebaseCrashlytics.getInstance().apply {
                    setCustomKey("telemetry_stage", stage)
                    setCustomKey("active_threads", active)
                    setCustomKey("requested_shrinker_worker_threads", requestedThreads)
                    setCustomKey("shrinker_worker_threads", threads)
                    setCustomKey("shrinker_worker_pressure", budget.pressure.name)
                    setCustomKey("heap_used_mb", usedMb)
                    setCustomKey("heap_max_mb", maxMb)
                    setCustomKey("compiler_process", android.os.Process.myPid())
                }
            } catch (_: Throwable) {
            }
        }

        try {
            staging.prepare()
            if (cancelled.get()) {
                return CompilationResult.failure(BuildDiagnostics.fromThrowable(
                        InterruptedException("Compilation cancelled"), true)
                        .withWorkerCounts(requestedThreads, threads), null)
            }
            val command = R8Command.builder()
                .addProgramFiles(request.inputFiles.map { Paths.get(it) })
                .addProguardConfiguration(request.rules.toList(), Origin.unknown())
                .addProguardConfigurationFiles(request.configFiles.map { Paths.get(it) })
                .setProguardMapOutputPath(staging.stagedMappingFile.toPath())
                .setMinApiLevel(request.minApi)
                .addLibraryFiles(request.libraryFiles.map { Paths.get(it) })
                .setOutput(staging.stagedOutputDirectory.toPath(), OutputMode.DexIndexed)
                .setMode(CompilationMode.RELEASE)
                .build()

            System.gc()
            telemetry("r8_run_start")
            notifyProgress(listener, "R8 is running with $threads worker(s)"
                    + " (requested=$requestedThreads, pressure=${budget.pressure})")
            executor = Executors.newFixedThreadPool(threads) { runnable ->
                Thread {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                    runnable.run()
                }
            }
            activeExecutor = executor
            R8.run(command, executor)
            if (cancelled.get()) {
                return CompilationResult.failure(
                    BuildDiagnostics.fromThrowable(InterruptedException("Compilation cancelled"), true)
                        .withWorkerCounts(requestedThreads, threads),
                    null)
            }
            val stagedDexNames = staging.stagedOutputDirectory.listFiles { file ->
                    file.isFile && file.name.endsWith(".dex")
                }
                ?.sortedBy { it.name }
                ?.map { it.name }
                ?: emptyList()
            if (stagedDexNames.isEmpty()) {
                throw IllegalStateException("R8 completed without producing DEX files")
            }
            staging.publish()
            succeeded = true
            val dexPaths = stagedDexNames.map {
                File(staging.outputDirectory, it).absolutePath
            }
            telemetry("r8_run_success")
            notifyProgress(listener, "R8 produced ${dexPaths.size} DEX file(s)")
            return CompilationResult.success(
                BuildDiagnostics.success("R8 produced ${dexPaths.size} DEX file(s)")
                    .withWorkerCounts(requestedThreads, threads), dexPaths)
        } catch (t: Throwable) {
            val diagnostics = BuildDiagnostics.fromThrowable(t, cancelled.get())
                .withWorkerCounts(requestedThreads, threads)
            telemetry("r8_run_failure")
            try {
                val crashlytics = FirebaseCrashlytics.getInstance()
                crashlytics.setCustomKey("compiler_phase", "R8.run")
                crashlytics.setCustomKey("r8_threads", threads)
                crashlytics.setCustomKey("r8_requested_threads", requestedThreads)
                crashlytics.setCustomKey("r8_worker_pressure", budget.pressure.name)
                crashlytics.setCustomKey("r8_min_api", request.minApi)
                crashlytics.setCustomKey("r8_inputs_count", request.inputFiles.size)
                crashlytics.setCustomKey("r8_libs_count", request.libraryFiles.size)
                crashlytics.log("R8.run failed with ${t.javaClass.simpleName}: ${t.message}")
                crashlytics.recordException(t)
            } catch (_: Throwable) {
            }
            notifyProgress(listener, "R8 failed: ${diagnostics.category}")
            return CompilationResult.failure(diagnostics, t)
        } finally {
            activeExecutor = null
            if (succeeded) executor?.shutdown() else executor?.shutdownNow()
            try {
                if (succeeded) staging.cleanupStaging() else staging.cleanupFailedOutputs()
            } catch (cleanupError: java.io.IOException) {
                println("R8Compiler cleanup failed: ${cleanupError.message}")
            }
        }
    }

    override fun cancel() {
        cancelled.set(true)
        activeExecutor?.shutdownNow()
    }

    private fun notifyProgress(listener: CompilerBackend.ProgressListener?, message: String) {
        try {
            listener?.onProgress(message)
        } catch (_: Throwable) {
        }
    }
}
