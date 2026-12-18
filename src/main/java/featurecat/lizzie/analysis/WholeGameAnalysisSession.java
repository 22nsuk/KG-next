package featurecat.lizzie.analysis;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryNode;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/** Coordinates the quick-overview and deep-analysis stages without blocking board navigation. */
public final class WholeGameAnalysisSession {
  public enum State {
    IDLE,
    PREPARING,
    BASELINE,
    DEEP,
    PAUSING,
    PAUSED,
    COMPLETE,
    CANCELLED,
    FAILED
  }

  @FunctionalInterface
  interface EngineFactory {
    AnalysisEngine create() throws IOException;
  }

  @FunctionalInterface
  public interface Listener {
    void onSnapshot(Snapshot snapshot);
  }

  public static final class Snapshot {
    public final State state;
    public final int overallPercent;
    public final int completedPositions;
    public final int totalPositions;
    public final int targetVisits;
    public final long estimatedRemainingMillis;
    public final boolean remoteBackend;
    public final String analysisModeKey;
    public final String detailKey;

    private Snapshot(
        State state,
        int overallPercent,
        int completedPositions,
        int totalPositions,
        int targetVisits,
        long estimatedRemainingMillis,
        boolean remoteBackend,
        String analysisModeKey,
        String detailKey) {
      this.state = state;
      this.overallPercent = overallPercent;
      this.completedPositions = completedPositions;
      this.totalPositions = totalPositions;
      this.targetVisits = targetVisits;
      this.estimatedRemainingMillis = estimatedRemainingMillis;
      this.remoteBackend = remoteBackend;
      this.analysisModeKey = analysisModeKey;
      this.detailKey = detailKey;
    }
  }

  private static final int BASELINE_PERCENT_WEIGHT = 20;
  private static final int DEEP_PERCENT_WEIGHT = 80;
  static final int MAX_STAGE_ATTEMPTS = 3;

  private final LizzieFrame frame;
  private final WholeGameAnalysisPlan plan;
  private final Listener listener;
  private final int boardWidth;
  private final int boardHeight;
  private final double gameKomi;
  private final String analysisRulesSignature;
  private final EngineFactory engineFactory;
  private final CurrentEngineAnalysisContext currentEngineContext;
  private volatile State state = State.IDLE;
  private volatile boolean terminal;
  private volatile boolean finishPending;
  private AnalysisEngine engine;
  private AnalysisEngine closingEngine;
  private Consumer<ForegroundRestoreResult> engineCloseCompletion;
  private boolean remoteBackend;
  private String analysisModeKey = "WholeGameAnalysis.mode.local";
  private boolean resumeForegroundAnalysis;
  private int baselineCompleted;
  private int deepCompleted;
  private int stageInitialCompleted;
  private int stageCompletedByEngine;
  private int lastTargetVisits;
  private int baselineAttemptCount;
  private int deepAttemptCount;
  private boolean deepOwnershipRequested;
  private State resumeStage = State.BASELINE;
  private int engineStartGeneration;
  private int nextDispatchGeneration;
  private volatile int activeDispatchGeneration;
  private long stageStartedAtMillis;
  private Timer gameGuardTimer;

  public WholeGameAnalysisSession(
      LizzieFrame frame, WholeGameAnalysisPlan plan, Listener listener) {
    this(frame, plan, listener, null);
  }

  WholeGameAnalysisSession(
      LizzieFrame frame,
      WholeGameAnalysisPlan plan,
      Listener listener,
      EngineFactory engineFactory) {
    this.frame = frame;
    this.plan = plan;
    this.listener = listener;
    currentEngineContext =
        plan.reevaluateCurrentEngine() ? new CurrentEngineAnalysisContext(Lizzie.leelaz) : null;
    this.engineFactory =
        engineFactory != null
            ? engineFactory
            : () ->
                plan.reevaluateCurrentEngine()
                    ? AnalysisEngine.createCurrentEngineWholeGame(
                        plan.deepVisits(), currentEngineContext.engine)
                    : new AnalysisEngine(
                        true, AnalysisEngine.Workload.WHOLE_GAME, plan.deepVisits());
    boardWidth = Board.boardWidth;
    boardHeight = Board.boardHeight;
    gameKomi =
        Lizzie.board == null
                || Lizzie.board.getHistory() == null
                || Lizzie.board.getHistory().getGameInfo() == null
            ? Double.NaN
            : Lizzie.board.getHistory().getGameInfo().getKomi();
    analysisRulesSignature =
        currentEngineContext == null ? AnalysisEngine.currentAnalysisRulesSignature() : null;
    baselineCompleted = plan.completedAtLeast(plan.baselineVisits());
    deepCompleted = plan.completedAtLeast(plan.deepVisits());
  }

  public void start() {
    synchronized (this) {
      if (state != State.IDLE || terminal || finishPending) {
        return;
      }
      state = State.PREPARING;
      resumeStage = State.BASELINE;
    }
    if (currentEngineContext != null && currentEngineContext.engine == null) {
      fail("WholeGameAnalysis.error.engine");
      return;
    }
    startGameGuard();
    publish("WholeGameAnalysis.preparing", 0, 0, -1L);
    prepareAnalysisAsync(State.BASELINE);
  }

  public void publishReady() {
    if (state() != State.IDLE) {
      return;
    }
    publish(
        "WholeGameAnalysis.ready",
        plan.completedAtLeast(plan.deepVisits()),
        plan.deepVisits(),
        -1L);
  }

  private void prepareAnalysisAsync(State stageToResume) {
    final int generation;
    synchronized (this) {
      if (terminal || finishPending || state != State.PREPARING) {
        return;
      }
      generation = ++engineStartGeneration;
    }
    // Keep the dialog's start action asynchronous, even when no engine is needed.
    SwingUtilities.invokeLater(() -> prepareAnalysis(generation, stageToResume));
  }

  private void prepareAnalysis(int generation, State stageToResume) {
    if (!isEngineStartCurrent(generation)) return;
    // Until the backend is known, require any requested ownership rather than assuming
    // the selected engine cannot provide it.
    if (plan.canCompleteFromSavedAnalysis(ownershipEnabled())) {
      finish(State.COMPLETE, "WholeGameAnalysis.complete", false, generation);
      return;
    }
    Thread starter =
        new Thread(
            () -> {
              try {
                if (!awaitForegroundLeaseHandoff(generation)) {
                  return;
                }
                AnalysisEngine created = engineFactory.create();
                SwingUtilities.invokeLater(() -> acceptEngine(created, generation, stageToResume));
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                if (isEngineStartCurrent(generation)) {
                  fail("WholeGameAnalysis.error.engine");
                }
              } catch (IOException | RuntimeException ex) {
                ex.printStackTrace();
                if (isEngineStartCurrent(generation)) {
                  fail("WholeGameAnalysis.error.engine");
                }
              }
            },
            "whole-game-analysis-engine-starter");
    starter.setDaemon(true);
    starter.start();
  }

  private boolean awaitForegroundLeaseHandoff(int generation) throws InterruptedException {
    while (isEngineStartCurrent(generation)) {
      if (currentEngineContext != null && !currentEngineContext.matchesCurrentEngine()) {
        fail("WholeGameAnalysis.error.gameChanged");
        return false;
      }
      Config config = Lizzie.config;
      Leelaz foreground =
          currentEngineContext == null ? Lizzie.leelaz : currentEngineContext.engine;
      if (config == null
          || (!config.analysisReuseCurrentEngine && currentEngineContext == null)
          || foreground == null) {
        break;
      }
      boolean exclusiveWork = foreground.hasExclusiveGtpWorkInProgress();
      Leelaz.ExclusiveGtpLeaseAvailability availability =
          exclusiveWork ? foreground.previewForegroundAnalysisLeaseAvailability() : null;
      if (foreground != Lizzie.leelaz) {
        continue;
      }
      if (!exclusiveWork || availability == Leelaz.ExclusiveGtpLeaseAvailability.AVAILABLE) {
        break;
      }
      Thread.sleep(50L);
    }
    return isEngineStartCurrent(generation);
  }

  public synchronized State state() {
    return state;
  }

  public synchronized boolean isRunning() {
    return !terminal
        && (state == State.PREPARING
            || state == State.BASELINE
            || state == State.DEEP
            || state == State.PAUSING);
  }

  public synchronized boolean isActive() {
    return finishPending || isRunning() || state == State.PAUSED;
  }

  public synchronized boolean isPaused() {
    return !terminal && state == State.PAUSED;
  }

  public synchronized boolean isTerminal() {
    return terminal;
  }

  public boolean matchesCurrentGame() {
    return currentGameMatches();
  }

  public void cancel() {
    finish(State.CANCELLED, "WholeGameAnalysis.cancelled");
  }

  public void pause() {
    AnalysisEngine engineToClose;
    synchronized (this) {
      if (terminal
          || finishPending
          || (state != State.PREPARING && state != State.BASELINE && state != State.DEEP)) {
        return;
      }
      if (state == State.DEEP) {
        resumeStage = State.DEEP;
      } else {
        resumeStage = State.BASELINE;
      }
      state = State.PAUSING;
      engineStartGeneration++;
      activeDispatchGeneration = 0;
      engineToClose = engine;
    }
    refreshCompletedCounts();
    publish("WholeGameAnalysis.pausing", completedForCurrentStage(), currentTargetVisits(), -1L);
    if (engineToClose == null) {
      markPaused();
      return;
    }
    engineToClose.requestShutdown();
    engineToClose.clearRequestCallbacks();
    closeActiveEngine(
        engineToClose,
        false,
        restore -> {
          if (restore == ForegroundRestoreResult.FAILED) {
            fail("WholeGameAnalysis.error.request");
          } else {
            markPaused();
          }
        });
  }

  public void resume() {
    State stageToResume;
    synchronized (this) {
      if (terminal || finishPending || state != State.PAUSED) {
        return;
      }
      if (!currentGameMatches()) {
        fail("WholeGameAnalysis.error.gameChanged");
        return;
      }
      stageToResume = resumeStage;
      state = State.PREPARING;
    }
    publish("WholeGameAnalysis.preparing", completedForCurrentStage(), currentTargetVisits(), -1L);
    prepareAnalysisAsync(stageToResume);
  }

  private void markPaused() {
    synchronized (this) {
      if (terminal || finishPending || state != State.PAUSING) {
        return;
      }
      state = State.PAUSED;
    }
    // Capture a final payload that may have completed while the engine was shutting down.
    refreshCompletedCounts();
    publish("WholeGameAnalysis.paused", completedForCurrentStage(), currentTargetVisits(), -1L);
  }

  private void acceptEngine(AnalysisEngine created, int generation, State stageToResume) {
    if (!isEngineStartCurrent(generation)) {
      closeEngine(created);
      return;
    }
    if (!currentGameMatches()) {
      closeEngine(created);
      fail("WholeGameAnalysis.error.gameChanged");
      return;
    }
    if (!created.isLoaded()) {
      closeEngine(created, true, null);
      fail("WholeGameAnalysis.error.engine");
      return;
    }
    synchronized (this) {
      if (!isEngineStartCurrent(generation)) {
        closeEngine(created);
        return;
      }
      engine = created;
    }
    remoteBackend = created.usesRemoteBackend();
    analysisModeKey = analysisModeKey(created);
    frame.attachWholeGameAnalysisEngine(this, created);
    if (!created.usesSharedForegroundEngine() && Lizzie.leelaz != null) {
      // Snapshot handback may temporarily idle the foreground engine; only a user pause
      // means that ordinary analysis should stay paused after this independent task.
      resumeForegroundAnalysis |= !frame.isUserAnalysisPaused();
      if (Lizzie.leelaz.isPondering()) {
        Lizzie.leelaz.notPondering();
        Lizzie.leelaz.nameCmd();
      }
    }
    if (stageToResume == State.DEEP) {
      beginDeepStage();
    } else {
      beginBaselineStage();
    }
  }

  private void beginBaselineStage() {
    state = State.BASELINE;
    baselineAttemptCount = 0;
    continueBaselineStage();
  }

  private void continueBaselineStage() {
    if (isTerminal() || finishPending) {
      return;
    }
    if (!currentGameMatches()) {
      fail("WholeGameAnalysis.error.gameChanged");
      return;
    }
    lastTargetVisits = plan.baselineVisits();
    List<BoardHistoryNode> pending = plan.positionsMissingAnalysis(plan.baselineVisits(), false);
    baselineCompleted = plan.positionCount() - pending.size();
    if (pending.isEmpty()) {
      baselineCompleted = plan.positionCount();
      beginDeepStage();
      return;
    }
    if (baselineAttemptCount >= MAX_STAGE_ATTEMPTS) {
      fail("WholeGameAnalysis.error.request");
      return;
    }
    baselineAttemptCount++;
    dispatchStage(
        pending,
        plan.baselineVisits(),
        false,
        AnalysisEngine.SharedGtpOrder.OVERVIEW_FIRST,
        this::continueBaselineStage);
  }

  private static boolean ownershipEnabled() {
    return Lizzie.config != null && Lizzie.config.showKataGoEstimate;
  }

  private void beginDeepStage() {
    state = State.DEEP;
    deepAttemptCount = 0;
    deepOwnershipRequested =
        ownershipEnabled() && engine != null && engine.supportsWholeGameOwnershipRequests();
    continueDeepStage();
  }

  private void continueDeepStage() {
    if (isTerminal() || finishPending) {
      return;
    }
    if (!currentGameMatches()) {
      fail("WholeGameAnalysis.error.gameChanged");
      return;
    }
    lastTargetVisits = plan.deepVisits();
    List<BoardHistoryNode> pending =
        plan.positionsMissingAnalysis(plan.deepVisits(), deepOwnershipRequested);
    deepCompleted = plan.positionCount() - pending.size();
    if (pending.isEmpty()) {
      deepCompleted = plan.positionCount();
      finish(State.COMPLETE, "WholeGameAnalysis.complete");
      return;
    }
    if (deepAttemptCount >= MAX_STAGE_ATTEMPTS) {
      fail("WholeGameAnalysis.error.request");
      return;
    }
    deepAttemptCount++;
    // The baseline already covers the game. Avoid replaying it twice on a borrowed GTP engine.
    dispatchStage(
        pending,
        plan.deepVisits(),
        deepOwnershipRequested,
        AnalysisEngine.SharedGtpOrder.MAINLINE,
        this::continueDeepStage);
  }

  private void dispatchStage(
      List<BoardHistoryNode> pending,
      int targetVisits,
      boolean includeOwnership,
      AnalysisEngine.SharedGtpOrder sharedGtpOrder,
      Runnable successfulCompletion) {
    AnalysisEngine activeEngine = engine;
    if (activeEngine == null) {
      fail("WholeGameAnalysis.error.engine");
      return;
    }
    stageInitialCompleted = plan.positionCount() - pending.size();
    stageCompletedByEngine = 0;
    lastTargetVisits = targetVisits;
    stageStartedAtMillis = System.currentTimeMillis();
    publish(stageDetailKey(), stageInitialCompleted, targetVisits, -1L);
    int dispatchGeneration = ++nextDispatchGeneration;
    activeDispatchGeneration = dispatchGeneration;
    // The session owns engine shutdown so completion callbacks cannot race process teardown.
    activeEngine.setKeepAliveAfterCurrentRequest(true);
    activeEngine.setProgressListener(
        (completed, total) -> onEngineProgress(dispatchGeneration, completed, total));
    activeEngine.setFailureCallback(restore -> onEngineFailure(dispatchGeneration));
    activeEngine.setCompletionCallback(
        restore -> onEngineCompletion(dispatchGeneration, successfulCompletion));

    Thread dispatcher =
        new Thread(
            () -> {
              if (isTerminal() || dispatchGeneration != activeDispatchGeneration) {
                return;
              }
              int count =
                  activeEngine.startWholeGameRequest(
                      pending, targetVisits, includeOwnership, plan.runToken(), sharedGtpOrder);
              if (isTerminal() || dispatchGeneration != activeDispatchGeneration) {
                return;
              }
              if (count < 0) {
                SwingUtilities.invokeLater(() -> onEngineFailure(dispatchGeneration));
              } else if (count == 0) {
                activeEngine.clearRequestCallbacks();
                SwingUtilities.invokeLater(
                    () -> onEngineCompletion(dispatchGeneration, successfulCompletion));
              }
            },
            "whole-game-analysis-request-dispatcher");
    dispatcher.setDaemon(true);
    dispatcher.start();
  }

  private void onEngineProgress(int dispatchGeneration, int completed, int total) {
    if (isTerminal() || dispatchGeneration != activeDispatchGeneration) {
      return;
    }
    stageCompletedByEngine = Math.max(stageCompletedByEngine, completed);
    int completedPositions =
        Math.min(plan.positionCount(), stageInitialCompleted + stageCompletedByEngine);
    if (state == State.BASELINE) {
      baselineCompleted = completedPositions;
    } else if (state == State.DEEP) {
      deepCompleted = completedPositions;
    }
    long elapsed = Math.max(1L, System.currentTimeMillis() - stageStartedAtMillis);
    long remaining = -1L;
    if (stageCompletedByEngine > 0) {
      int remainingRequests = Math.max(0, total - stageCompletedByEngine);
      remaining = elapsed * remainingRequests / stageCompletedByEngine;
    }
    publish(stageDetailKey(), completedPositions, currentTargetVisits(), remaining);
  }

  private void onEngineCompletion(int dispatchGeneration, Runnable continuation) {
    if (!acceptDispatchCallback(dispatchGeneration)) {
      return;
    }
    continuation.run();
  }

  private void onEngineFailure(int dispatchGeneration) {
    if (!acceptDispatchCallback(dispatchGeneration)) {
      return;
    }
    if (!currentGameMatches()) {
      fail("WholeGameAnalysis.error.gameChanged");
    } else {
      finish(State.FAILED, "WholeGameAnalysis.error.request", true);
    }
  }

  private synchronized boolean acceptDispatchCallback(int dispatchGeneration) {
    if (terminal
        || finishPending
        || dispatchGeneration <= 0
        || dispatchGeneration != activeDispatchGeneration) {
      return false;
    }
    activeDispatchGeneration = 0;
    return true;
  }

  private void fail(String detailKey) {
    finish(State.FAILED, detailKey);
  }

  private void finish(State terminalState, String detailKey) {
    finish(terminalState, detailKey, false);
  }

  private void finish(State terminalState, String detailKey, boolean afterEngineFailure) {
    finish(terminalState, detailKey, afterEngineFailure, null);
  }

  private void finish(
      State terminalState, String detailKey, boolean afterEngineFailure, Integer savedGeneration) {
    AnalysisEngine engineToClose;
    boolean shouldResume;
    State previousState;
    synchronized (this) {
      if (terminal || finishPending) {
        return;
      }
      if (savedGeneration != null) {
        if (!isEngineStartCurrent(savedGeneration)) return;
        lastTargetVisits = plan.deepVisits();
        analysisModeKey = "WholeGameAnalysis.reuse.saved";
        remoteBackend = false;
      }
      finishPending = true;
      engineStartGeneration++;
      activeDispatchGeneration = 0;
      previousState = state;
      engineToClose = engine;
      shouldResume = resumeForegroundAnalysis;
    }
    stopGameGuard();
    Consumer<ForegroundRestoreResult> completion =
        restore ->
            finishAfterEngineClose(
                terminalState, detailKey, previousState, engineToClose, shouldResume, restore);
    if (engineToClose != null) {
      engineToClose.requestShutdown();
      engineToClose.clearRequestCallbacks();
      closeActiveEngine(engineToClose, afterEngineFailure, completion);
    }
    if (engineToClose == null || !engineToClose.usesSharedForegroundEngine()) {
      completion.accept(ForegroundRestoreResult.NOT_REQUIRED);
    }
  }

  private void finishAfterEngineClose(
      State terminalState,
      String detailKey,
      State previousState,
      AnalysisEngine closedEngine,
      boolean shouldResume,
      ForegroundRestoreResult restore) {
    synchronized (this) {
      if (terminal || !finishPending) {
        return;
      }
      if (restore == ForegroundRestoreResult.FAILED) {
        terminalState = State.FAILED;
        detailKey = "WholeGameAnalysis.error.request";
        shouldResume = false;
      } else if (terminalState == State.COMPLETE && !currentGameMatches()) {
        terminalState = State.FAILED;
        detailKey = "WholeGameAnalysis.error.gameChanged";
      }
      terminal = true;
      finishPending = false;
      state = terminalState;
    }
    int completedForSnapshot;
    if (terminalState == State.COMPLETE) {
      baselineCompleted = plan.positionCount();
      deepCompleted = plan.positionCount();
      completedForSnapshot = plan.positionCount();
    } else if (previousState == State.BASELINE
        || ((previousState == State.PAUSING || previousState == State.PAUSED)
            && resumeStage == State.BASELINE)) {
      completedForSnapshot = baselineCompleted;
    } else {
      completedForSnapshot = deepCompleted;
    }
    publish(detailKey, completedForSnapshot, lastTargetVisits, 0L);
    boolean resume = shouldResume;
    SwingUtilities.invokeLater(
        () -> frame.onWholeGameAnalysisFinished(this, closedEngine, resume));
  }

  private void closeActiveEngine(
      AnalysisEngine engineToClose,
      boolean afterFailure,
      Consumer<ForegroundRestoreResult> completion) {
    synchronized (this) {
      engineCloseCompletion = completion;
      if (closingEngine == engineToClose) {
        return;
      }
      closingEngine = engineToClose;
    }
    closeEngine(
        engineToClose,
        afterFailure,
        restore -> {
          Consumer<ForegroundRestoreResult> finished;
          synchronized (this) {
            if (closingEngine != engineToClose) {
              return;
            }
            closingEngine = null;
            if (engine == engineToClose) engine = null;
            finished = engineCloseCompletion;
            engineCloseCompletion = null;
          }
          if (finished != null) finished.accept(restore);
        });
  }

  private void closeEngine(AnalysisEngine engineToClose) {
    closeEngine(engineToClose, false, null);
  }

  private void closeEngine(
      AnalysisEngine engineToClose,
      boolean afterFailure,
      Consumer<ForegroundRestoreResult> completion) {
    if (engineToClose == null) {
      if (completion != null) {
        completion.accept(ForegroundRestoreResult.NOT_REQUIRED);
      }
      return;
    }
    Thread closer =
        new Thread(
            () -> {
              try {
                Consumer<ForegroundRestoreResult> finished =
                    restore -> {
                      if (completion != null) {
                        SwingUtilities.invokeLater(() -> completion.accept(restore));
                      }
                    };
                if (afterFailure) engineToClose.closeAfterFailure(finished);
                else engineToClose.normalQuitWithRestoreResult(finished);
              } catch (RuntimeException ex) {
                ex.printStackTrace();
                if (completion != null) {
                  SwingUtilities.invokeLater(
                      () -> completion.accept(ForegroundRestoreResult.FAILED));
                }
              }
            },
            "whole-game-analysis-engine-closer");
    closer.setDaemon(true);
    closer.start();
  }

  private void startGameGuard() {
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(this::startGameGuard);
      return;
    }
    if (terminal || finishPending) return;
    gameGuardTimer =
        new Timer(
            500,
            event -> {
              if (!currentGameMatches()) {
                fail("WholeGameAnalysis.error.gameChanged");
              }
            });
    gameGuardTimer.start();
  }

  private void stopGameGuard() {
    Timer timer = gameGuardTimer;
    gameGuardTimer = null;
    if (timer == null) {
      return;
    }
    if (SwingUtilities.isEventDispatchThread()) {
      timer.stop();
    } else {
      SwingUtilities.invokeLater(timer::stop);
    }
  }

  private boolean currentGameMatches() {
    return Lizzie.board != null
        && Lizzie.board.getHistory() != null
        && plan.stillMatches(Lizzie.board.getHistory().getStart())
        && Board.boardWidth == boardWidth
        && Board.boardHeight == boardHeight
        && (Double.isNaN(gameKomi)
            || (Lizzie.board.getHistory().getGameInfo() != null
                && Double.compare(Lizzie.board.getHistory().getGameInfo().getKomi(), gameKomi)
                    == 0))
        && (currentEngineContext == null
            ? analysisRulesSignature.equals(AnalysisEngine.currentAnalysisRulesSignature())
            : currentEngineContext.matchesCurrentEngine());
  }

  private int currentTargetVisits() {
    if (state == State.BASELINE) {
      return plan.baselineVisits();
    }
    if ((state == State.PREPARING || state == State.PAUSING || state == State.PAUSED)
        && resumeStage == State.BASELINE) {
      return plan.baselineVisits();
    }
    return plan.deepVisits();
  }

  private int completedForCurrentStage() {
    return resumeStage == State.BASELINE ? baselineCompleted : deepCompleted;
  }

  private void refreshCompletedCounts() {
    baselineCompleted = plan.completedAtLeast(plan.baselineVisits());
    deepCompleted = plan.completedAtLeast(plan.deepVisits(), deepOwnershipRequested);
  }

  private synchronized boolean isEngineStartCurrent(int generation) {
    return !terminal
        && !finishPending
        && state == State.PREPARING
        && generation == engineStartGeneration;
  }

  private String stageDetailKey() {
    return state == State.BASELINE ? "WholeGameAnalysis.baseline" : "WholeGameAnalysis.deep";
  }

  static String analysisModeKey(AnalysisEngine engine) {
    if (engine.usesRemoteBackend()) {
      return "WholeGameAnalysis.mode.remote";
    }
    return engine.usesSharedForegroundEngine()
        ? "WholeGameAnalysis.mode.localShared"
        : "WholeGameAnalysis.mode.local";
  }

  private void publish(
      String detailKey, int completedPositions, int targetVisits, long remainingMillis) {
    int percent = overallPercent(plan.positionCount(), baselineCompleted, deepCompleted, state);
    Snapshot snapshot =
        new Snapshot(
            state,
            percent,
            Math.max(0, Math.min(plan.positionCount(), completedPositions)),
            plan.positionCount(),
            targetVisits,
            remainingMillis,
            remoteBackend,
            analysisModeKey,
            detailKey);
    if (SwingUtilities.isEventDispatchThread()) {
      listener.onSnapshot(snapshot);
    } else {
      SwingUtilities.invokeLater(() -> listener.onSnapshot(snapshot));
    }
    frame.requestAnalysisSidebarRefresh();
  }

  static int overallPercent(
      int totalPositions, int baselineCompleted, int deepCompleted, State state) {
    if (state == State.COMPLETE) {
      return 100;
    }
    if (totalPositions <= 0 || state == State.IDLE || state == State.PREPARING) {
      return 0;
    }
    double baselineRatio =
        Math.max(0.0, Math.min(1.0, baselineCompleted / (double) totalPositions));
    double deepRatio = Math.max(0.0, Math.min(1.0, deepCompleted / (double) totalPositions));
    return Math.min(
        99,
        (int)
            Math.floor(baselineRatio * BASELINE_PERCENT_WEIGHT + deepRatio * DEEP_PERCENT_WEIGHT));
  }
}
