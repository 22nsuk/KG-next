package featurecat.lizzie.gui;

import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotEngineRestore;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.rules.Board;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.SwingUtilities;

/** Serializes post-load engine restores and only completes the newest kifu request. */
final class KifuEngineSyncCoordinator {
  enum AttemptResult {
    COMPLETE,
    RETRY,
    PERMANENT_FAILURE
  }

  interface Request {
    // Terminal and context-change callbacks run on the EDT after the generation fence.
    boolean isCurrent();

    AttemptResult synchronize();

    /**
     * What the last attempt has sent, as the user may go to another position in between. Null if no
     * game waits for it: then the engine is asked until it takes the position.
     */
    default Board.FrozenPrimaryPosition awaitedPosition() {
      return null;
    }

    default void onRetry(RuntimeException failure, int retryCount) {}

    void onSynchronized();

    default void onFailed() {}

    default void onFailed(RuntimeException failure) {
      onFailed();
    }

    default void onContextChanged() {}

    default void onLocalPrimaryRestart(
        Leelaz primary, long previousGeneration, EngineManager manager, long switchToken) {}
  }

  private static final long INITIAL_RETRY_DELAY_MILLIS = 250L;
  private static final long MAX_RETRY_DELAY_MILLIS = 5_000L;
  /** A game does not wait for an engine that refuses the same position that often in a row. */
  private static final int MAX_REFUSALS = 5;

  private record Refusals(Board.FrozenPrimaryPosition position, int inARow) {
    private static final Refusals NONE = new Refusals(null, 0);

    private Refusals andOf(Board.FrozenPrimaryPosition refused) {
      boolean isTheSame = refused != null && refused.isSameAs(position);
      return new Refusals(refused, isTheSame ? inARow + 1 : 1);
    }

    private boolean areTooMany() {
      return inARow >= MAX_REFUSALS;
    }
  }

  private final ScheduledExecutorService executor;
  private final AtomicLong generation = new AtomicLong();
  private volatile Request currentRequest;

  KifuEngineSyncCoordinator() {
    this(
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "lizzie-kifu-engine-sync");
              thread.setDaemon(true);
              return thread;
            }));
  }

  KifuEngineSyncCoordinator(ScheduledExecutorService executor) {
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  synchronized void submit(Request request) {
    Objects.requireNonNull(request, "request");
    long requestGeneration = generation.incrementAndGet();
    currentRequest = request;
    executor.execute(() -> run(requestGeneration, request, 0, Refusals.NONE));
  }

  synchronized void onLocalPrimaryRestart(
      Leelaz primary, long previousGeneration, EngineManager manager, long switchToken) {
    long requestGeneration = generation.get();
    Request request = currentRequest;
    if (request == null) return;
    SwingUtilities.invokeLater(
        () -> {
          if (requestGeneration == generation.get() && request == currentRequest) {
            request.onLocalPrimaryRestart(primary, previousGeneration, manager, switchToken);
          }
        });
  }

  synchronized void cancel() {
    generation.incrementAndGet();
    currentRequest = null;
  }

  synchronized void close() {
    cancel();
    executor.shutdownNow();
  }

  private void run(long requestGeneration, Request request, int retryCount, Refusals before) {
    if (!isCurrent(requestGeneration, request)) {
      return;
    }
    AttemptResult result;
    RuntimeException terminalFailure = null;
    Refusals refusals = Refusals.NONE;
    try {
      try (var phase = new featurecat.lizzie.logging.SgfPhase("engine-sync-attempt")) {
        result = request.synchronize();
      }
    } catch (RuntimeException failure) {
      if (ExactSnapshotEngineRestore.isRefusalOfTheEngine(failure)) {
        refusals = before.andOf(request.awaitedPosition());
      }
      if (refusals.areTooMany()
          || ExactSnapshotEngineRestore.isPermanentPositionRestoreFailure(failure)) {
        terminalFailure = failure;
        result = AttemptResult.PERMANENT_FAILURE;
      } else {
        request.onRetry(failure, retryCount);
        result = AttemptResult.RETRY;
      }
    }
    if (!isCurrent(requestGeneration, request)) {
      return;
    }
    if (result == AttemptResult.COMPLETE) {
      SwingUtilities.invokeLater(
          () -> {
            if (isCurrent(requestGeneration, request)) request.onSynchronized();
          });
      return;
    }
    if (result == AttemptResult.PERMANENT_FAILURE) {
      RuntimeException reportedFailure = terminalFailure;
      Board.FrozenPrimaryPosition refused = refusals.areTooMany() ? refusals.position() : null;
      SwingUtilities.invokeLater(
          () -> {
            if (!isCurrent(requestGeneration, request)) return;
            // The user has gone to another position meanwhile, which the engine may take, or no game
            // waits for this one any more.
            if (refused != null && (!refused.isShown() || request.awaitedPosition() == null)) {
              retry(requestGeneration, request, 0, Refusals.NONE);
            } else {
              request.onFailed(reportedFailure);
            }
          });
      return;
    }
    retry(requestGeneration, request, retryCount, refusals);
  }

  private synchronized void retry(
      long requestGeneration, Request request, int retryCount, Refusals refusals) {
    if (executor.isShutdown()) return;
    executor.schedule(
        () -> run(requestGeneration, request, retryCount + 1, refusals),
        retryDelayMillis(retryCount),
        TimeUnit.MILLISECONDS);
  }

  private boolean isCurrent(long requestGeneration, Request request) {
    if (requestGeneration != generation.get()) {
      return false;
    }
    if (!request.isCurrent()) {
      Runnable contextChanged =
          () -> {
            if (requestGeneration == generation.get() && !request.isCurrent()) {
              request.onContextChanged();
            }
          };
      if (SwingUtilities.isEventDispatchThread()) contextChanged.run();
      else SwingUtilities.invokeLater(contextChanged);
      return false;
    }
    return true;
  }

  private static long retryDelayMillis(int retryCount) {
    int shift = Math.min(5, Math.max(0, retryCount));
    return Math.min(MAX_RETRY_DELAY_MILLIS, INITIAL_RETRY_DELAY_MILLIS << shift);
  }
}
