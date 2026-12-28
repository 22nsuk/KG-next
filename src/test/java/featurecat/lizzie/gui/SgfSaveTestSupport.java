package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import featurecat.lizzie.util.AutomaticRecord;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Controls the real shared save worker while callers retain their production save paths. */
public final class SgfSaveTestSupport {
  /** A save reaches the disk before it ends, and the disk of a CI runner can take seconds. */
  static final int DISK_SECONDS = 30;

  private SgfSaveTestSupport() {}

  public static LoggingRuntime startLogging(Path directory) {
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    return LoggingRuntime.initialize(new WorkDirectoryResolution(directory, List.of()));
  }

  public static void assertPrivateSaveDiagnostics(
      LoggingRuntime runtime, String... privateNames) throws Exception {
    SharedDiagnosticLogs.assertAppAndBundle(runtime, "sgf operation=save outcome=ok", privateNames);
  }

  public static long acceptedSaveRevision() {
    return SgfSaveCoordinator.acceptedSaveRevision();
  }

  public static BlockedWriter blockWorker() throws Exception {
    return new BlockedWriter();
  }

  /** Hold one real disk completion before EDT publication, without occupying the EDT. */
  public static HeldPublication holdNextPublication() throws Exception {
    awaitPending();
    return new HeldPublication(() -> true);
  }

  /** The same for the save that changes this file, whatever the worker has to do before it. */
  public static HeldPublication holdPublicationOf(Path file) throws Exception {
    awaitPending();
    String before = AutomaticRecord.read(file).content();
    return new HeldPublication(() -> !Objects.equals(before, AutomaticRecord.read(file).content()));
  }

  public static final class HeldPublication implements AutoCloseable {
    private final SgfSaveQueue queue;
    private final Field ownerField;
    private final Executor owner;
    private final CompletableFuture<Runnable> publication = new CompletableFuture<>();
    private final AtomicBoolean claimed = new AtomicBoolean();
    private boolean released;

    private HeldPublication(BooleanSupplier wanted) throws Exception {
      Field saves = SgfSaveCoordinator.class.getDeclaredField("SAVES");
      saves.setAccessible(true);
      queue = (SgfSaveQueue) saves.get(null);
      ownerField = SgfSaveQueue.class.getDeclaredField("owner");
      ownerField.setAccessible(true);
      owner = (Executor) ownerField.get(queue);
      ownerField.set(queue, (Executor) task -> {
        // Preparation is dispatched from the EDT. Only disk completion comes from the worker.
        if (!SwingUtilities.isEventDispatchThread()
            && wanted.getAsBoolean() && claimed.compareAndSet(false, true)) {
          publication.complete(task);
        } else {
          owner.execute(task);
        }
      });
    }

    public void awaitWritten() throws Exception {
      publication.get(DISK_SECONDS, TimeUnit.SECONDS);
    }

    public void release() throws Exception {
      if (released) return;
      released = true;
      ownerField.set(queue, owner);
      publication.thenAccept(owner::execute);
    }

    @Override
    public void close() throws Exception {
      release();
      awaitPending();
    }
  }

  /** Drains success/failure publication; callers assert their individual operation's outcome. */
  public static void awaitPending() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DISK_SECONDS);
    do {
      long remaining = deadline - System.nanoTime();
      assertTrue(remaining > 0, "accepted saves did not settle");
      SgfSaveCoordinator.pendingSaves().handle((ignored, failure) -> null)
          .get(remaining, TimeUnit.NANOSECONDS);
      SwingUtilities.invokeAndWait(() -> {});
    } while (!SgfSaveCoordinator.pendingSaves().isDone());
  }

  public static final class BlockedWriter implements AutoCloseable {
    private final CountDownLatch release = new CountDownLatch(1);
    private final CompletableFuture<Void> completion;

    private BlockedWriter() throws Exception {
      CountDownLatch started = new CountDownLatch(1);
      completion = SgfSaveCoordinator.submitSave(
          () -> {
            assertFalse(SwingUtilities.isEventDispatchThread());
            started.countDown();
            try {
              if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IOException("Controlled save worker was not released");
              }
            } catch (InterruptedException failure) {
              Thread.currentThread().interrupt();
              throw new IOException(failure);
            }
            return null;
          }, () -> true, ignored -> {}, failure -> {});
      assertTrue(started.await(DISK_SECONDS, TimeUnit.SECONDS), "shared save worker did not start");
    }

    public void release() {
      release.countDown();
    }

    @Override
    public void close() throws Exception {
      release();
      completion.get(DISK_SECONDS, TimeUnit.SECONDS);
      awaitPending();
    }
  }
}
