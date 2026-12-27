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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
        val memoryBudgetStartedNanos = System.nanoTime()
        val budget = BuildMemoryBudgetManager.estimate(context)
        recordCompilerPhase(listener, "r8MemoryBudgetPreparation", memoryBudgetStartedNanos)
        listener?.onMemoryBudgetDecision("r8_compiler_backend", budget)
        val threads = BuildMemoryBudgetPolicy.limitWorkers(requestedThreads,
                budget.recommendedWorkers)
        val activeTasks = AtomicInteger()
        val maximumConcurrentTasks = AtomicInteger()
        var invocationStartedNanos = 0L
        fun telemetry(stage: String) {
            try {
                val runtime = Runtime.getRuntime()
                val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
                val maxMb = runtime.maxMemory() / (1024L * 1024L)
                val active = Thread.activeCount()
                println("R8Compiler $stage: threadGroupActiveThreadEstimate=$active "
                        + "requestedWorkerThreads=$requestedThreads configuredWorkerThreads=$threads "
                        + "pressure=${budget.pressure} limit=${budget.limitingFactor} "
                        + "availableMemoryBytes=${budget.availableMemoryBytes} "
                        + "physicalHeapBudgetBytes=${budget.physicalHeapBudgetBytes} "
                        + "runtimeHeapLimitBytes=${budget.runtimeHeapLimitBytes} "
                        + "outsideHeapEstimateBytes=${budget.outsideHeapEstimateBytes} "
                        + "systemReserveBytes=${budget.systemReserveBytes} "
                        + "recommendedHeapCeilingBytes=${budget.recommendedHeapCeilingBytes} "
                        + "recommendedWorkers=${budget.recommendedWorkers} "
                        + "availableProcessors=${runtime.availableProcessors()} "
                        + "heapUsed=${usedMb}MB/${maxMb}MB")
                FirebaseCrashlytics.getInstance().apply {
                    setCustomKey("telemetry_stage", stage)
                    setCustomKey("thread_group_active_thread_estimate", active)
                    setCustomKey("requested_shrinker_worker_threads", requestedThreads)
                    setCustomKey("configured_shrinker_worker_threads", threads)
                    setCustomKey("shrinker_worker_pressure", budget.pressure.name)
                    setCustomKey("heap_used_mb", usedMb)
                    setCustomKey("heap_max_mb", maxMb)
                    setCustomKey("compiler_process", android.os.Process.myPid())
                }
            } catch (_: Throwable) {
            }
        }

        if (cancelled.get()) {
            return CompilationResult.failure(BuildDiagnostics.fromThrowable(
                    InterruptedException("Compilation cancelled"), true)
                    .withWorkerConfiguration(requestedThreads, threads), null)
        }
        if (!BuildMemoryBudgetPolicy.allowsCompilationToStart(budget)) {
            val message = "ART R8 was not started: system memory pressure=${budget.pressure}, " +
                    "available=${budget.availableMemoryBytes} bytes, recommended heap ceiling=" +
                    "${budget.recommendedHeapCeilingBytes} bytes"
            telemetry("r8_memory_budget_rejected")
            notifyProgress(listener, message)
            return CompilationResult.failure(BuildDiagnostics.memoryBudgetExceeded(message)
                    .withWorkerConfiguration(requestedThreads, threads), null)
        }

        try {
            val stagingStartedNanos = System.nanoTime()
            try {
                staging.prepare()
            } finally {
                recordCompilerPhase(listener, "r8StagingPreparation", stagingStartedNanos)
            }
            if (cancelled.get()) {
                return CompilationResult.failure(BuildDiagnostics.fromThrowable(
                        InterruptedException("Compilation cancelled"), true)
                        .withWorkerConfiguration(requestedThreads, threads), null)
            }
            val commandStartedNanos = System.nanoTime()
            val command = try {
                R8Command.builder()
                    .addProgramFiles(request.inputFiles.map { Paths.get(it) })
                    .addProguardConfiguration(request.rules.toList(), Origin.unknown())
                    .addProguardConfigurationFiles(request.configFiles.map { Paths.get(it) })
                    .setProguardMapOutputPath(staging.stagedMappingFile.toPath())
                    .setMinApiLevel(request.minApi)
                    .addLibraryFiles(request.libraryFiles.map { Paths.get(it) })
                    .setOutput(staging.stagedOutputDirectory.toPath(), OutputMode.DexIndexed)
                    .setMode(CompilationMode.RELEASE)
                    .build()
            } finally {
                recordCompilerPhase(listener, "r8CommandConstruction", commandStartedNanos)
            }

            System.gc()
            telemetry("r8_run_start")
            notifyProgress(listener, "R8 is configured with $threads worker(s)"
                    + " (requested=$requestedThreads, pressure=${budget.pressure})")
            executor = object : ThreadPoolExecutor(threads, threads, 0L,
                    TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>(), ThreadFactory { runnable ->
                Thread {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                    runnable.run()
                }
            }) {
                override fun beforeExecute(thread: Thread, runnable: Runnable) {
                    super.beforeExecute(thread, runnable)
                    val active = activeTasks.incrementAndGet()
                    var previous = maximumConcurrentTasks.get()
                    while (active > previous) {
                        if (maximumConcurrentTasks.compareAndSet(previous, active)) break
                        previous = maximumConcurrentTasks.get()
                    }
                }

                override fun afterExecute(runnable: Runnable, error: Throwable?) {
                    try {
                        super.afterExecute(runnable, error)
                    } finally {
                        activeTasks.decrementAndGet()
                    }
                }
            }
            activeExecutor = executor
            try {
                listener?.onCompilerStarted("r8")
            } catch (_: Throwable) {
            }
            invocationStartedNanos = System.nanoTime()
            var invocationFailureCategory: String? = null
            try {
                R8.run(command, executor)
            } catch (error: Throwable) {
                invocationFailureCategory = when {
                    cancelled.get() -> BuildDiagnostics.CANCELLED
                    error is OutOfMemoryError -> BuildDiagnostics.OUT_OF_MEMORY
                    else -> "r8_compilation_failed"
                }
                throw error
            } finally {
                val durationNanos = System.nanoTime() - invocationStartedNanos
                val dexFiles = try {
                    DexFileSet.listNamedDexFilesForMetrics(staging.stagedOutputDirectory)
                } catch (_: Throwable) {
                    null
                }
                val outputDexBytes = dexFiles?.fold(0L) { total, file -> total + file.length() }
                try {
                    listener?.onCompilerInvocation(CompilerInvocationMetrics(
                        "r8", durationNanos, request.inputFiles.size,
                        request.programClassCount.takeIf { it >= 0 },
                        request.libraryFiles.size, dexFiles?.size, outputDexBytes,
                        requestedThreads, null, maximumConcurrentTasks.get(),
                        null, 0, null, null, com.android.tools.r8.Version.LABEL, null,
                        null, null, invocationFailureCategory, threads))
                } catch (_: Throwable) {
                }
            }
            if (cancelled.get()) {
                return CompilationResult.failure(
                    BuildDiagnostics.fromThrowable(InterruptedException("Compilation cancelled"), true)
                        .withWorkerConfiguration(requestedThreads, threads),
                    null)
            }
            val dexPublicationStartedNanos = System.nanoTime()
            val publishedDexFiles = try {
                staging.publishDexOutput()
            } finally {
                recordCompilerPhase(listener, "r8DexPublication", dexPublicationStartedNanos)
            }
            succeeded = true
            val dexPaths = publishedDexFiles.map { it.absolutePath }
            telemetry("r8_run_success")
            notifyProgress(listener, "R8 produced ${dexPaths.size} DEX file(s)")
            return CompilationResult.success(
                BuildDiagnostics.success("R8 produced ${dexPaths.size} DEX file(s)")
                    .withWorkerConfiguration(requestedThreads, threads), dexPaths)
        } catch (t: Throwable) {
            val diagnostics = BuildDiagnostics.fromThrowable(t, cancelled.get())
                .withWorkerConfiguration(requestedThreads, threads)
            telemetry("r8_run_failure")
            try {
                val crashlytics = FirebaseCrashlytics.getInstance()
                crashlytics.setCustomKey("compiler_phase", "R8.run")
                crashlytics.setCustomKey("r8_configured_threads", threads)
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

    private fun recordCompilerPhase(listener: CompilerBackend.ProgressListener?, phase: String,
            startedNanos: Long) {
        try {
            listener?.onCompilerPhase(phase, System.nanoTime() - startedNanos)
        } catch (_: Throwable) {
        }
    }
}
