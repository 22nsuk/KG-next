package featurecat.lizzie.gui;

import java.io.IOException;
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

  private final Executor worker;
  private final Executor owner;
  private final Writer writer;
  private final Set<CompletableFuture<?>> inFlight = new HashSet<>();
  private final ArrayDeque<Request<?>> waiting = new ArrayDeque<>();
  private Request<?> active;
  private int contributionCount;
  private boolean lastWasContribution;
  private long acceptedRevision;

  private record Request<T>(
      String targetName,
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
      return targetName != null && other.targetName != null
          && (reserves(other.targetName) || other.reserves(targetName));
    }

    private boolean reserves(String name) {
      // A contribution reserves a filename prefix until the result supplies its suffix.
      return isContribution()
          ? name.regionMatches(true, 0, targetName, 0, targetName.length())
          : name.equalsIgnoreCase(targetName);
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
    return submit(path, () -> snapshot, stillCurrent, success, failure);
  }

  CompletableFuture<Void> submit(
      Path path,
      IOOperation<String> snapshot,
      BooleanSupplier stillCurrent,
      Runnable success,
      Consumer<Throwable> failure) {
    return submitFile(
        path.toAbsolutePath().normalize(), () -> {
          writer.write(path, snapshot.run());
          return null;
        },
        stillCurrent,
        ignored -> success.run(),
        failure);
  }

  <T> CompletableFuture<T> submit(
      IOOperation<T> operation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    return submitPrepared(() -> operation, stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submitFile(
      Path target, IOOperation<T> operation, BooleanSupplier stillCurrent,
      Consumer<T> success, Consumer<Throwable> failure) {
    return admit(Objects.toString(target.getFileName(), null), null, () -> operation,
        stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submitContribution(
      String namePrefix, CompletableFuture<?> ready, IOOperation<T> operation,
      BooleanSupplier stillCurrent, Consumer<T> success, Consumer<Throwable> failure) {
    return admit(namePrefix, ready, () -> operation, stillCurrent, success, failure);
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
      String targetName,
      CompletableFuture<?> contributionReady,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    String nameKey = targetName == null ? null : Normalizer.normalize(targetName, Normalizer.Form.NFD);
    Request<T> request =
        new Request<>(nameKey, contributionReady, preparation, stillCurrent, success, failure,
            new CompletableFuture<>());
    inFlight.add(request.completion());
    // A contribution batch can exceed the queue capacity. Its frozen records share one slot,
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
    if (active != null) return;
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
