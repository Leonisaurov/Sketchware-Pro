package com.android.tools.r8.threading;

import com.android.tools.r8.utils.InternalOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class TaskCollectionSemanticsTest {
  public static void main(String[] args) throws Exception {
    removesCompletedFuturesAndPreservesPendingOrder();
    preservesCollectionWhenCompletedFutureFails();
    synchronizedCleanupUsesSubmissionMonitor();
    System.out.println("TASK_COLLECTION_SEMANTICS=PASSED");
  }

  private static void removesCompletedFuturesAndPreservesPendingOrder() throws Exception {
    ManualThreadingModule threadingModule = new ManualThreadingModule();
    ExecutorService executorService = Executors.newSingleThreadExecutor();
    try {
      TaskCollection<Integer> tasks = new TaskCollection<>(threadingModule, executorService);
      tasks.submit(() -> 0);
      tasks.submit(() -> 1);
      tasks.submit(() -> 2);
      threadingModule.run(0);
      threadingModule.run(2);

      tasks.removeCompletedFutures();
      threadingModule.run(1);
      List<Integer> results = new ArrayList<>();
      tasks.forEach(results::add);
      check(threadingModule.lastObservedSize == 1, "completed futures were not removed");
      check(results.equals(List.of(1)), "pending future order or value changed");
    } finally {
      executorService.shutdownNow();
    }
  }

  private static void preservesCollectionWhenCompletedFutureFails() throws Exception {
    ManualThreadingModule threadingModule = new ManualThreadingModule();
    ExecutorService executorService = Executors.newSingleThreadExecutor();
    try {
      TaskCollection<Integer> tasks = new TaskCollection<>(threadingModule, executorService);
      tasks.submit(() -> 0);
      tasks.submit(() -> {
        throw new IllegalStateException("expected test failure");
      });
      threadingModule.run(0);
      threadingModule.run(1);

      try {
        tasks.removeCompletedFutures();
        throw new AssertionError("Expected ExecutionException from completed failed future");
      } catch (ExecutionException expected) {
        check(expected.getCause() instanceof IllegalStateException,
            "Original completed-future exception was not preserved");
      }

      try {
        tasks.forEach(value -> {});
      } catch (ExecutionException expected) {
        check(expected.getCause() instanceof IllegalStateException,
            "Collection lost the failed future after removal threw");
      }
      check(threadingModule.lastObservedSize == 2,
          "Failed removal partially mutated the future collection");
    } finally {
      executorService.shutdownNow();
    }
  }

  private static void synchronizedCleanupUsesSubmissionMonitor() throws Exception {
    ExecutorService executorService = Executors.newSingleThreadExecutor();
    CountDownLatch monitorHeld = new CountDownLatch(1);
    CountDownLatch releaseMonitor = new CountDownLatch(1);
    try {
      SynchronizedTaskCollection<Integer> tasks =
          new SynchronizedTaskCollection<>(new InternalOptions(), executorService);
      Thread holder = new Thread(() -> {
        synchronized (tasks) {
          monitorHeld.countDown();
          try {
            releaseMonitor.await();
          } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
          }
        }
      });
      holder.start();
      check(monitorHeld.await(5, TimeUnit.SECONDS), "Could not acquire collection monitor");

      CountDownLatch cleanupStarted = new CountDownLatch(1);
      FutureTask<Void> cleanup = new FutureTask<>(() -> {
        cleanupStarted.countDown();
        tasks.removeCompletedFutures();
        return null;
      });
      Thread cleanupThread = new Thread(cleanup);
      cleanupThread.start();
      check(cleanupStarted.await(5, TimeUnit.SECONDS), "Cleanup thread did not reach the call");
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      boolean blockedOnMonitor = false;
      while (!cleanup.isDone() && System.nanoTime() < deadlineNanos) {
        if (cleanupThread.getState() == Thread.State.BLOCKED) {
          blockedOnMonitor = true;
          break;
        }
        Thread.yield();
      }
      check(blockedOnMonitor, "Synchronized cleanup did not block on the submit monitor");
      releaseMonitor.countDown();
      cleanup.get(5, TimeUnit.SECONDS);
      holder.join(5_000);
      check(!holder.isAlive(), "Collection monitor holder did not exit");
    } finally {
      releaseMonitor.countDown();
      executorService.shutdownNow();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private static final class ManualThreadingModule implements ThreadingModule {
    private final List<FutureTask<?>> submitted = new ArrayList<>();
    private int lastObservedSize = -1;

    @Override
    public ExecutorService createSingleThreadedExecutorService() {
      return Executors.newSingleThreadExecutor();
    }

    @Override
    public ExecutorService createThreadedExecutorService(int threadCount) {
      return Executors.newFixedThreadPool(threadCount);
    }

    @Override
    public boolean isSingleThreaded() {
      return false;
    }

    @Override
    public <T> Future<T> submit(Callable<T> task, ExecutorService executorService) {
      FutureTask<T> future = new FutureTask<>(task);
      submitted.add(future);
      return future;
    }

    @Override
    public <T> void awaitFutures(List<Future<T>> futures) throws ExecutionException {
      for (Future<T> future : futures) {
        try {
          future.get();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new ExecutionException(e);
        }
      }
    }

    @Override
    public <T> void forEach(List<Future<T>> futures, Consumer<T> consumer)
        throws ExecutionException {
      lastObservedSize = futures.size();
      for (Future<T> future : futures) {
        try {
          consumer.accept(future.get());
        } catch (InterruptedException exception) {
          Thread.currentThread().interrupt();
          throw new ExecutionException(exception);
        }
      }
    }

    private void run(int index) {
      submitted.get(index).run();
    }
  }
}