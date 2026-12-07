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

/**
 * Serial saves, including owner preparation/publication before the next disk operation.
 *
 * <p>Requests run in submission order, except that a reservation waits until it is ready and a
 * later request may run first when its {@link SgfSaveDestination destination} is known and cannot
 * conflict with that of any request before it. A request without a destination may write any
 * file, so it never runs before an earlier request and no later request runs before it.
 */
final class SgfSaveQueue {
  /** The running request and sixteen waiting ones; all reservations together use one slot. */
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

  private final Executor worker;
  private final Executor owner;
  private final Writer writer;
  private final Set<CompletableFuture<?>> inFlight = new HashSet<>();
  private final ArrayDeque<Request<?>> waiting = new ArrayDeque<>();
  private Request<?> active;
  private boolean resolvingName;
  private int reservationCount;
  private boolean lastWasReservation;
  private long acceptedRevision;

  private record Request<T>(
      SgfSaveDestination target,
      CompletableFuture<?> ready,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure,
      CompletableFuture<T> completion) {

    boolean isReservation() {
      return ready != null;
    }

    boolean overlaps(Request<?> other) {
      return target == null || other.target == null || target.conflictsWith(other.target);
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
    SgfSaveDestination file = SgfSaveDestination.file(target);
    return admit(file, null, () -> () -> operation.run(file.resolve()),
        stillCurrent, success, failure);
  }

  /**
   * Hold this place in the write order for a file whose full name is not known yet. The request
   * runs once {@code ready} completes; until then saves to other known files may pass it.
   */
  <T> CompletableFuture<T> submitReservation(
      String namePrefix, CompletableFuture<?> ready, Preparation<T> preparation,
      BooleanSupplier stillCurrent, Consumer<T> success, Consumer<Throwable> failure) {
    return admit(SgfSaveDestination.reservation(namePrefix), Objects.requireNonNull(ready),
        preparation, stillCurrent, success, failure);
  }

  /** Owner-thread submissions for replaceable work; disk saves continue to use submit. */
  synchronized <T> CompletableFuture<T> submitLatest(
      IOOperation<T> operation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    Request<?> replaced;
    while ((replaced = waiting.poll()) != null) {
      if (replaced.isReservation()) reservationCount--;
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
      SgfSaveDestination target,
      CompletableFuture<?> ready,
      Preparation<T> preparation,
      BooleanSupplier stillCurrent,
      Consumer<T> success,
      Consumer<Throwable> failure) {
    Request<T> request =
        new Request<>(target, ready, preparation, stillCurrent, success, failure,
            new CompletableFuture<>());
    inFlight.add(request.completion());
    // Reservations can exceed the queue capacity. They share one scheduling slot, but each
    // reserves its own target and belongs to the shutdown barrier immediately.
    int ordinaryCount = waiting.size() + (active == null ? 0 : 1) - reservationCount;
    boolean reservationSlotInUse = reservationCount > 0;
    int slots = ordinaryCount + (reservationSlotInUse ? 1 : 0);
    if (slots < MAX_SLOTS || (request.isReservation() && reservationSlotInUse)) {
      acceptedRevision++;
      if (request.isReservation()) reservationCount++;
      waiting.add(request);
      if (ready != null && !ready.isDone()) {
        ready.whenComplete((value, error) -> startNext());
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

  /** A newer logical save is now using this reservation, which has not started yet. */
  synchronized void renewReservation(CompletableFuture<?> completion) {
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
    if (reservationCount > 0 && waiting.size() > reservationCount) {
      for (Request<?> request : waiting) {
        if (request.target != null && request.target.needsLookup()) {
          resolveBeforeScheduling(request);
          return;
        }
      }
    }
    // A ready batch of reservations must also yield the worker to independent interactive saves.
    Request<?> ordinary = lastWasReservation && waiting.size() > reservationCount
        ? firstRunnable(true) : null;
    Request<?> next = ordinary != null ? ordinary : firstRunnable(false);
    if (next == null) return;
    waiting.remove(next);
    active = next;
    lastWasReservation = next.isReservation();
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
      if (candidate.isReservation() && (ordinaryOnly || !candidate.ready().isDone())) {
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
        if (request.isReservation()) reservationCount--;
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
