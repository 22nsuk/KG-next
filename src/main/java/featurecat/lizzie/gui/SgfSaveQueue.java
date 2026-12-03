package featurecat.lizzie.gui;

import java.io.IOException;
import java.nio.file.Path;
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
  private static final int MAX_OUTSTANDING = 17;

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
  private long acceptedRevision;

  private record Request<T>(
      Path target,
      CompletableFuture<?> prerequisite,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure,
      CompletableFuture<T> completion) {

    // Before its result arrives a contribution identifies the common prefix of its possible paths.
    boolean overlapsPendingTarget(Path other) {
      if (other == null || !target.getParent().equals(other.getParent())) return false;
      String prefix = target.getFileName().toString();
      String name = other.getFileName().toString();
      return prefix.regionMatches(true, 0, name, 0, Math.min(prefix.length(), name.length()));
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
    return submit(
        path.toAbsolutePath().normalize(), null, () -> {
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
    return submit(null, null, operation, stillCurrent, success, failure);
  }

  <T> CompletableFuture<T> submit(
      Path target, CompletableFuture<?> prerequisite, IOOperation<T> operation,
      BooleanSupplier stillCurrent, Consumer<T> success, Consumer<Throwable> failure) {
    return admit(target, prerequisite, () -> operation, stillCurrent, success, failure);
  }

  /** Owner-thread submissions for replaceable work; disk saves continue to use submit. */
  synchronized <T> CompletableFuture<T> submitLatest(
      IOOperation<T> operation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    Request<?> replaced;
    while ((replaced = waiting.poll()) != null) {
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
      Path target,
      CompletableFuture<?> prerequisite,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    Request<T> request =
        new Request<>(target, prerequisite, preparation, stillCurrent, success, failure,
            new CompletableFuture<>());
    inFlight.add(request.completion());
    int outstanding = waiting.size() + (active == null ? 0 : 1);
    if (outstanding < MAX_OUTSTANDING) {
      acceptedRevision++;
      waiting.add(request);
      if (prerequisite != null && !prerequisite.isDone()) {
        prerequisite.whenComplete((value, error) -> startNext());
      }
      startNext();
    } else {
      owner.execute(
          () -> finish(request, null,
              new java.util.concurrent.RejectedExecutionException("SGF save queue is full")));
    }
    return request.completion();
  }

  private synchronized void startNext() {
    if (active != null) return;
    for (var it = waiting.iterator(); it.hasNext(); ) {
      Request<?> candidate = it.next();
      if (candidate.prerequisite() != null && !candidate.prerequisite().isDone()) continue;
      // Retain submission order for possibly overlapping files and for subsequent publications.
      for (Request<?> earlier : waiting) {
        if (earlier == candidate) break;
        if (earlier.overlapsPendingTarget(candidate.target())) return;
      }
      it.remove();
      active = candidate;
      owner.execute(() -> prepare(candidate));
      return;
    }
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
      if (active == request) active = null;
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
