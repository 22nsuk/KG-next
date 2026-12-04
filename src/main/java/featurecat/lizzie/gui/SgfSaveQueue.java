package featurecat.lizzie.gui;

import featurecat.lizzie.util.OsPlatform;
import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Serial saves, including owner preparation/publication before the next disk operation. */
final class SgfSaveQueue {
  private static final int MAX_SLOTS = 17;

  @FunctionalInterface
  interface Writer {
    void write(Path path, String snapshot) throws IOException;
  }

  @FunctionalInterface
  interface IOOperation<T> {
    T run() throws IOException;
  }

  @FunctionalInterface
  interface Preparation<T> {
    IOOperation<T> prepare() throws IOException;
  }

  @FunctionalInterface
  interface FileOperation<T> {
    T run(Path destination) throws IOException;
  }

  /** Use the same directory entry for the queue reservation, atomic replacement and publication. */
  private static final class Destination {
    Path path;
    String nameKey;
    boolean needsLookup;

    Destination(Path path, String name) {
      this.path = path;
      nameKey = Normalizer.normalize(name, Normalizer.Form.NFD);
      // A DOS 8.3 alternate name has at most twelve characters, including the dot.
      needsLookup = path != null && path.getFileName() != null && OsPlatform.isWindows()
          && name.length() <= 12;
    }

    Path resolve() throws IOException {
      if (needsLookup) {
        try {
          // Expand the leaf only: replacement addresses the entry, including a symlink itself.
          Path leaf = path.toRealPath(LinkOption.NOFOLLOW_LINKS).getFileName();
          path = path.resolveSibling(leaf);
          nameKey = Normalizer.normalize(leaf.toString(), Normalizer.Form.NFD);
        } catch (NoSuchFileException missing) {
          // For a new file the requested spelling creates the directory entry.
        }
        needsLookup = false;
      }
      return path;
    }
  }

  private final Executor worker;
  private final Executor owner;
  private final Writer writer;
  private final Set<CompletableFuture<?>> inFlight = new HashSet<>();
  private final ArrayDeque<Request<?>> waiting = new ArrayDeque<>();
  private Request<?> active;
  private boolean resolvingName;
  private int contributionCount;
  private boolean lastWasContribution;
  private long acceptedRevision;

  private record Request<T>(
      Destination target,
      CompletableFuture<?> contributionReady,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure,
      CompletableFuture<T> completion) {

    boolean isContribution() {
      return contributionReady != null;
    }

    boolean overlaps(Request<?> other) {
      // Directory paths may alias each other. Comparing names keeps filesystem I/O off the EDT.
      return target != null && other.target != null
          && (reserves(other.target.nameKey) || other.reserves(target.nameKey));
    }

    private boolean reserves(String name) {
      // A contribution reserves a filename prefix until the result supplies its suffix.
      return isContribution()
          ? name.regionMatches(true, 0, target.nameKey, 0, target.nameKey.length())
          : name.equalsIgnoreCase(target.nameKey);
    }
  }

  SgfSaveQueue(Executor worker, Executor owner, Writer writer) {
    this.worker = worker;
    this.owner = owner;
    this.writer = writer;
  }

  CompletableFuture<Void> submit(
      Path path,
      String snapshot,
      BooleanSupplier stillCurrent,
      Runnable success,
      Consumer<Throwable> failure) {
    return submitFile(path, destination -> {
      writer.write(destination, snapshot);
      return null;
    }, stillCurrent, ignored -> success.run(), failure);
  }

  CompletableFuture<Path> submit(
      Path path, IOOperation<String> snapshot, BooleanSupplier stillCurrent,
      Consumer<Path> success, Consumer<Throwable> failure) {
    return submitFile(path, destination -> {
      writer.write(destination, snapshot.run());
      return destination;
    }, stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submit(
      IOOperation<T> operation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    return submitPrepared(() -> operation, stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submitFile(
      Path target, FileOperation<T> operation, BooleanSupplier stillCurrent,
      Consumer<T> success, Consumer<Throwable> failure) {
    Destination file = new Destination(target, Objects.toString(target.getFileName(), ""));
    return admit(file, null, () -> () -> operation.run(file.resolve()),
        stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submitContribution(
      String namePrefix, CompletableFuture<?> ready, Preparation<T> preparation,
      BooleanSupplier stillCurrent, Consumer<T> success, Consumer<Throwable> failure) {
    return admit(new Destination(null, namePrefix), ready, preparation,
        stillCurrent, success, failure);
  }

  /** Owner-thread submissions for replaceable work; disk saves continue to use submit. */
  synchronized <T> CompletableFuture<T> submitLatest(
      IOOperation<T> operation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    Request<?> replaced;
    while ((replaced = waiting.poll()) != null) {
      if (replaced.isContribution()) contributionCount--;
      inFlight.remove(replaced.completion());
      // Settle cancellation so the caller can release its snapshot/clipboard watch immediately.
      replaced.completion().cancel(false);
    }
    return submit(operation, stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submitPrepared(
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    return admit(null, null, preparation, stillCurrent, success, failure);
  }

  private synchronized <T> CompletableFuture<T> admit(
      Destination target,
      CompletableFuture<?> contributionReady,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    Request<T> request =
        new Request<>(target, contributionReady, preparation, stillCurrent, success, failure,
            new CompletableFuture<>());
    inFlight.add(request.completion());
    // Contribution reservations can exceed the queue capacity. They share one scheduling slot,
    // but each reserves its own target and belongs to the shutdown barrier immediately.
    int ordinaryCount = waiting.size() + (active == null ? 0 : 1) - contributionCount;
    boolean contributionSlotInUse = contributionCount > 0;
    int slots = ordinaryCount + (contributionSlotInUse ? 1 : 0);
    if (slots < MAX_SLOTS || (request.isContribution() && contributionSlotInUse)) {
      acceptedRevision++;
      if (request.isContribution()) contributionCount++;
      waiting.add(request);
      if (contributionReady != null && !contributionReady.isDone()) {
        contributionReady.whenComplete((value, error) -> startNext());
      } else {
        startNext();
      }
    } else {
      owner.execute(
          () -> finish(request, null,
              new java.util.concurrent.RejectedExecutionException("SGF save queue is full")));
    }
    return request.completion();
  }

  /** A newer logical save is now using this still-unfrozen contribution reservation. */
  synchronized void renewContribution(CompletableFuture<?> completion) {
    if (waiting.isEmpty() || waiting.getLast().completion() == completion) return;
    for (var iterator = waiting.iterator(); iterator.hasNext(); ) {
      Request<?> request = iterator.next();
      if (request.completion() == completion) {
        iterator.remove();
        waiting.addLast(request);
        acceptedRevision++;
        startNext();
        return;
      }
    }
  }

  private synchronized void startNext() {
    if (active != null || resolvingName) return;
    if (contributionCount > 0 && waiting.size() > contributionCount) {
      for (Request<?> request : waiting) {
        if (request.target != null && request.target.needsLookup) {
          resolveBeforeScheduling(request);
          return;
        }
      }
    }
    // A ready batch must also yield the worker to independent interactive saves.
    Request<?> ordinary = lastWasContribution && waiting.size() > contributionCount
        ? firstRunnable(true) : null;
    Request<?> next = ordinary != null ? ordinary : firstRunnable(false);
    if (next == null) return;
    waiting.remove(next);
    active = next;
    lastWasContribution = next.isContribution();
    owner.execute(() -> prepare(next));
  }

  // Reordering is safe only after the disk worker identifies any possible alternate names.
  // Leave the request in place so submissions and renewed reservations keep their order.
  private void resolveBeforeScheduling(Request<?> request) {
    resolvingName = true;
    try {
      worker.execute(() -> {
        try {
          request.target.resolve();
        } catch (IOException | RuntimeException failure) {
          finishLookup(request, failure);
          return;
        }
        finishLookup(request, null);
      });
    } catch (RuntimeException failure) {
      finishLookup(request, failure);
    }
  }

  private synchronized void finishLookup(Request<?> request, Throwable failure) {
    resolvingName = false;
    if (failure != null) {
      waiting.remove(request);
      active = request;
      owner.execute(() -> finish(request, null, failure));
    } else {
      startNext();
    }
  }

  private Request<?> firstRunnable(boolean ordinaryOnly) {
    candidates:
    for (Request<?> candidate : waiting) {
      if (candidate.isContribution() && (ordinaryOnly || !candidate.contributionReady().isDone())) {
        continue;
      }
      for (Request<?> earlier : waiting) {
        if (earlier == candidate) return candidate;
        if (earlier.overlaps(candidate)) continue candidates;
      }
    }
    return null;
  }

  private <T> void prepare(Request<T> request) {
    try {
      IOOperation<T> operation = Objects.requireNonNull(request.preparation().prepare());
      worker.execute(() -> write(request, operation));
    } catch (IOException | RuntimeException failure) {
      finish(request, null, failure);
    }
  }

  private <T> void write(Request<T> request, IOOperation<T> operation) {
    T value = null;
    Throwable error = null;
    try {
      value = operation.run();
    } catch (IOException | RuntimeException caught) {
      error = caught;
    }
    T result = value;
    Throwable failure = error;
    owner.execute(() -> finish(request, result, failure));
  }

  private <T> void finish(Request<T> request, T value, Throwable error) {
    try {
      if (error != null) {
        request.failure().accept(error);
      } else if (request.stillCurrent().getAsBoolean()) {
        request.success().accept(value);
      }
    } catch (RuntimeException callbackFailure) {
      error = callbackFailure;
    }
    synchronized (this) {
      inFlight.remove(request.completion());
      if (active == request) {
        if (request.isContribution()) contributionCount--;
        active = null;
      }
    }
    if (error != null) request.completion().completeExceptionally(error);
    else request.completion().complete(value);
    startNext();
  }

  synchronized CompletableFuture<Void> pending() {
    // Each shutdown request owns a snapshot of the writes it actually waits for. A failure
    // rejects that barrier, but already reported failures do not poison future requests.
    return CompletableFuture.allOf(inFlight.toArray(new CompletableFuture<?>[0]));
  }

  synchronized long acceptedRevision() {
    return acceptedRevision;
  }
}
