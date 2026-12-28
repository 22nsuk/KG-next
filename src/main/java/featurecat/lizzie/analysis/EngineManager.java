package featurecat.lizzie.analysis;

import featurecat.lizzie.Config;
import featurecat.lizzie.EngineStartupStatus;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.enginegame.BatchSummary;
import featurecat.lizzie.enginegame.EngineGameKomiState;
import featurecat.lizzie.enginegame.EngineGameModule;
import featurecat.lizzie.enginegame.EngineGamePlan;
import featurecat.lizzie.enginegame.EngineGamePlayMode;
import featurecat.lizzie.enginegame.EngineGameSide;
import featurecat.lizzie.enginegame.EngineGameSideLimits;
import featurecat.lizzie.enginegame.EngineGameSnapshot;
import featurecat.lizzie.enginegame.EngineGameTransaction;
import featurecat.lizzie.enginegame.EngineGameTimeModes;
import featurecat.lizzie.enginegame.EngineParticipantIdentity;
import featurecat.lizzie.enginegame.LifecycleBinding;
import featurecat.lizzie.enginegame.MatchRulesAdmission;
import featurecat.lizzie.enginegame.MatchRulesPrepareException;
import featurecat.lizzie.enginegame.MatchRulesSnapshot;
import featurecat.lizzie.enginegame.OpeningStanding;
import featurecat.lizzie.enginegame.ParticipantBinding;
import featurecat.lizzie.gui.DesktopTimeControl;
import featurecat.lizzie.gui.EngineData;
import featurecat.lizzie.gui.EnginePkIdentity;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.SgfWinLossList;
import featurecat.lizzie.logging.LogCategories;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.EngineCountDown;
import featurecat.lizzie.rules.Movelist;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import featurecat.lizzie.util.EngineThreadPolicy;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.Utils;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EngineManager {
  private static final Logger ENGINE_LOG = LoggerFactory.getLogger(LogCategories.ENGINE);
  private static final long ENGINE_GAME_NAME_RECOGNITION_TIMEOUT_MILLIS =
      TimeUnit.SECONDS.toMillis(180L);
  private static final long ENGINE_GAME_PHYSICAL_REQUEST_FORCE_GRACE_MILLIS = 5_000L;
  private static final ScheduledThreadPoolExecutor ENGINE_GAME_PHYSICAL_REQUEST_WATCHDOG =
      createEngineGamePhysicalRequestWatchdogExecutor();
  private static final Set<Leelaz> REMOTE_ENGINES_RESTARTING = ConcurrentHashMap.newKeySet();

  /** Serializes the provisional owner pointer and its committed index/empty-state publication. */
  private static final Object ENGINE_SELECTION_STATE_LOCK = new Object();

  /** Whether this thread keeps the selected engines, and with them PRIMARY, from changing. */
  public static boolean holdsEngineSelection() {
    return Thread.holdsLock(ENGINE_SELECTION_STATE_LOCK);
  }

  /**
   * Runs one step that may change PRIMARY, owning both the selection and PRIMARY. The owner of
   * PRIMARY may need the selection to write a command, so on contention this releases the selection
   * before it waits, and then starts over: {@code change} checks everything it relies on itself.
   */
  public static <T> T changePrimarySelection(Supplier<T> change) {
    return changePrimarySelection(null, change);
  }

  /** The same for a step under an outer fence, which the owner of PRIMARY may need as well. */
  private static <T> T changePrimarySelection(ReentrantLock fence, Supplier<T> change) {
    assert Lizzie.mayWaitForPrimaryEngine() : "PRIMARY change nested in a plain selection block";
    AtomicReference<T> result = new AtomicReference<>();
    while (true) {
      if (fence != null) fence.lock();
      try {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          if (Lizzie.tryChangePrimaryEngine(() -> result.set(change.get()))) return result.get();
        }
      } finally {
        if (fence != null) fence.unlock();
      }
      Lizzie.awaitPrimaryEngine();
    }
  }

  /**
   * Runs one step that changes the authority under the selection. A presentation keeps the
   * authority and may need the selection, so on contention this releases the selection before it
   * waits, and then starts over: {@code change} checks everything it relies on itself.
   */
  private static <T> T changeEngineAuthority(Supplier<T> change) {
    assert !holdsEngineSelection() || Lizzie.ownsEngineAuthority()
        : "authority change nested in a plain selection block";
    AtomicReference<T> result = new AtomicReference<>();
    while (true) {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (Lizzie.tryChangeEngineAuthority(() -> result.set(change.get()))) return result.get();
      }
      Lizzie.awaitEngineAuthority();
    }
  }

  /**
   * A lock whose holder may play a move on the board, and wait for the board and for PRIMARY. The
   * owner of either therefore must not wait for it: a command that needs it is left to the
   * dispatcher.
   */
  static final class BeforePrimaryLock extends ReentrantLock {
    @Override
    public void lock() {
      assert isHeldByCurrentThread() || !ownsBoardOrPrimary()
          : "the owner of the board or of PRIMARY waits for a lock that comes before it";
      super.lock();
    }
  }

  static boolean ownsBoardOrPrimary() {
    Board board = Lizzie.board;
    return Lizzie.ownsPrimaryEngine() || (board != null && Thread.holdsLock(board));
  }

  /** Enters the analysis fence unless another thread is in it. */
  static boolean tryEnterAnalysisOutput() {
    return ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.tryLock();
  }

  static void enterAnalysisOutput() {
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
  }

  static void leaveAnalysisOutput() {
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
  }

  /** A step for one of the two engines: only the first engine is PRIMARY. */
  private static <T> T changeSelection(boolean main, Supplier<T> change) {
    if (main) return changePrimarySelection(change);
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return change.get();
    }
  }

  /** Runs analysis admission while the captured primary/comparison selection remains current. */
  static Boolean callIfCurrentAnalysisSelection(
      Leelaz expectedPrimary,
      Leelaz expectedActiveMirror,
      Leelaz mirroredCommandEndpoint,
      Supplier<Boolean> action) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.leelaz != expectedPrimary
          || !expectedPrimary.isStillBeside(expectedActiveMirror)
          || (mirroredCommandEndpoint != null && mirroredCommandEndpoint != expectedActiveMirror)) {
        return false;
      }
      return action.get();
    }
  }

  /** Publishes comparison-mode membership without holding selection across UI callbacks. */
  public static ExtraMode publishExtraMode(Config config, ExtraMode mode) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      ExtraMode previous = config.extraMode;
      config.extraMode = mode;
      return previous;
    }
  }

  /** Serializes token-checked engine-game UI terminal/preparing presentations. */
  private static final ReentrantLock ENGINE_GAME_UI_MUTATION_LOCK = new BeforePrimaryLock();

  /**
   * Orders legacy ordinary-analysis side effects before or after engine-game admission without
   * holding the selection monitor across board, UI, or engine work.
   */
  private static final ReentrantLock ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK =
      new BeforePrimaryLock();
  private static boolean ordinaryAnalysisOutputMutationInProgress;

  /** Exact failed incarnations remain unavailable for selection until their blocking stop ends. */
  private static final Map<Leelaz, FailedEngineQuarantine> FAILED_ENGINE_QUARANTINES =
      new IdentityHashMap<>();
  private static volatile FailedEngineStopThreadFactory failedEngineStopThreadFactory =
      Thread::new;
  private static final InitialEnginePreloadScheduler DEFAULT_INITIAL_ENGINE_PRELOAD_SCHEDULER =
      new InitialEnginePreloadScheduler() {
        @Override
        public Thread create(Runnable work, String name) {
          return new Thread(work, name);
        }

        @Override
        public void configure(Thread worker) {
          worker.setDaemon(true);
        }

        @Override
        public void start(Thread worker) {
          worker.start();
        }
      };
  private static volatile InitialEnginePreloadScheduler initialEnginePreloadScheduler =
      DEFAULT_INITIAL_ENGINE_PRELOAD_SCHEDULER;
  private static final InitialEngineStartupScheduler DEFAULT_INITIAL_ENGINE_STARTUP_SCHEDULER =
      new InitialEngineStartupScheduler() {
        @Override
        public Thread create(Runnable work, String name) {
          return new Thread(work, name);
        }

        @Override
        public void configure(Thread worker) {
          worker.setDaemon(true);
        }

        @Override
        public void start(Thread worker) {
          worker.start();
        }

        @Override
        public void dispatch(Runnable work) {
          SwingUtilities.invokeLater(work);
        }
      };
  private static volatile InitialEngineStartupScheduler initialEngineStartupScheduler =
      DEFAULT_INITIAL_ENGINE_STARTUP_SCHEDULER;
  private static volatile InitialEngineStartFailureSettlementHook
      initialEngineStartFailureSettlementHook;
  private static final Object INITIAL_MANAGER_STARTUP_LOCK = new Object();
  private static final AtomicLong INITIAL_MANAGER_STARTUP_SEQUENCE = new AtomicLong();
  private static volatile InitialManagerStartupAuthority activeInitialManagerStartup;
  private static long engineGameTransactionSequence;
  // Written with the lock. engineGameNotWoundUp reads this one, the next one and the recovery batch
  // without it, so a game that ends is put in the next one before it leaves the one before.
  private static volatile EngineGameOwnerTransaction activeEngineGameTransaction;
  private static volatile EngineGameOwnerTransaction retiringEngineGameTransaction;
  private volatile PendingEngineGameSave pendingEngineGameSave;

  /** The terminal owner's files and continuation survive IO failure, but never own engine leases. */
  private static final class PendingEngineGameSave {
    final EngineGameStopClaim stopClaim;
    final EngineGameModule module;
    final Board board;
    final BoardHistoryList history;
    final long boardRevision;
    final Path directory;
    final String batchName;
    final String batchTimestamp;
    final String timestamp = new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
    final boolean required;
    final boolean saveImage;
    final String sgfName;
    final String summaryName;
    final String summaryText;
    final String completionMessage;
    final EngineCommandVisibility diagnosticVisibility;
    CompletableFuture<Boolean> attempt;
    final AtomicBoolean continuationScheduled = new AtomicBoolean();
    SGFParser.SaveSnapshot sgf;
    BufferedImage image;
    boolean imageCaptured;
    Path sgfPath;
    Path summaryPath;
    Path lastTarget;
    volatile boolean saved;

    PendingEngineGameSave(
        EngineManager manager, EngineGameStopClaim stopClaim, int resignIndex, BatchSummary summary) {
      this.stopClaim = stopClaim;
      module = Lizzie.engineGame;
      EngineGameOwnerTransaction owner = stopClaim.transaction;
      EngineGameTransaction.CompletedPosition completed =
          owner.product == null ? null : owner.product.completedPosition();
      board = completed == null ? Lizzie.board : completed.board();
      history = completed == null ? board.getHistory() : completed.history();
      boardRevision = completed == null ? board.getContextRevision() : completed.revision();
      EngineGamePlan plan = stopClaim.plan;
      directory = manager.engineGameOutputDirectory();
      lastTarget = directory;
      batchName = owner.batchGameName == null ? "" : owner.batchGameName;
      batchTimestamp = owner.timestamp == null ? "" : owner.timestamp;
      required = plan.batch() || plan.output().autosave();
      saveImage = plan.output().saveWinrateImage();
      sgfName = required ? manager.engineGameSgfName(this, resignIndex) : null;
      summaryName = manager.resourceBundle.getString("Leelaz.result") + batchTimestamp + ".txt";
      summaryText = plan.batch() ? manager.captureEngineGameSummary(owner, summary) : null;
      completionMessage = manager.engineGameCompletionMessage(plan, resignIndex, summary);
      // The files are named after both engines, so one protected participant protects the save.
      diagnosticVisibility = sharedSaveVisibility(owner.blackEngine, owner.whiteEngine);
    }

    private static EngineCommandVisibility sharedSaveVisibility(Leelaz... participants) {
      for (Leelaz participant : participants) {
        if (participant == null || participant.connectedDiagnosticVisibility().isHidden()) {
          return EngineCommandVisibility.HIDDEN;
        }
      }
      return EngineCommandVisibility.VISIBLE;
    }

    boolean ownsCurrentHistory() {
      return Lizzie.board == board
          && board.getHistory() == history
          && board.getContextRevision() == boardRevision;
    }

    boolean ownsCurrentProduct() {
      return Lizzie.engineGame == module
          && module != null
          && module.transaction() == stopClaim.transaction.product;
    }
  }

  /**
   * A failed participant is recovered only after its game transaction has fully retired. While this
   * gate is installed no successor game may be admitted: the recovery worker owns the exact failed
   * slot/incarnation until it either publishes a replacement incarnation or gives up.
   */
  private static volatile EngineGameRecoveryBatch activeEngineGameRecoveryBatch;
  private final ResourceBundle resourceBundle = Lizzie.resourceBundle;
  public static volatile boolean isUpdating = false;
  public volatile List<Leelaz> engineList;
  public static volatile int currentEngineNo;
  private int engineNo = 1;
  public static volatile int currentEngineNo2 = -1;
  public static volatile boolean isEmpty = false;
  String name = "";
  public EngineCountDown playingAgainstHumanEngineCountDown;
  public EngineCountDown firstEngineCountDown;
  public EngineCountDown secondEngineCountDown;
  private ScheduledThreadPoolExecutor timeScheduled;
  private int timeScheduledTimes;
  Timer timer;
  private final EngineSwitchUiTracker engineSwitchUiTracker = new EngineSwitchUiTracker();
  private final AtomicReference<EngineSwitchTransaction> engineSwitchTransaction =
      new AtomicReference<>();
  private final AtomicReference<FailedRollbackRecovery> failedRollbackRecovery =
      new AtomicReference<>();
  private InitialManagerStartupAuthority initialManagerStartup;
  private volatile EngineGameParameterSession engineGameParameterSession;

  enum EngineGamePhase {
    PREPARING,
    DISPATCHED,
    ACTIVE,
    FAILED,
    CANCELLED
  }

  enum EngineGameRecoveryCause {
    PROCESS_EXIT,
    REMOTE_DISCONNECT,
    OPENCL_NATIVE_EXIT,
    UNSUPPORTED_ENGINE
  }

  enum EngineGameRecoveryDisposition {
    NOT_ENGINE_GAME_PARTICIPANT,
    HANDLED
  }

  static final class EngineGameOwnerTransaction {
    final EngineManager manager;
    final EngineGamePlan plan;
    private final long epoch;
    private final int blackIndex;
    private final int whiteIndex;
    final Leelaz blackEngine;
    final Leelaz whiteEngine;
    private final boolean noCapture;
    private final boolean canSuicidal;
    private final boolean newMoveNumberInBranch;
    private final Leelaz previousPrimary;
    private final long previousPrimaryGeneration;
    private final Object retainedForegroundLifecycleOwner;
    private final AtomicLong deadlineNanos;
    final AtomicInteger operationsInFlight = new AtomicInteger();
    private final Set<EngineGamePhysicalRequestLease> physicalRequests =
        ConcurrentHashMap.newKeySet();
    private final AtomicBoolean physicalRequestWatchdogScheduled = new AtomicBoolean();
    private final AtomicBoolean physicalRequestWatchdogRun = new AtomicBoolean();
    final ReentrantLock mutationLock = new BeforePrimaryLock();
    private final Set<Thread> workers = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean rollbackStarted = new AtomicBoolean();
    private final AtomicBoolean rollbackFinished = new AtomicBoolean();
    private final AtomicBoolean retirementCompletionClaimed = new AtomicBoolean();
    private final AtomicBoolean retirementFinished = new AtomicBoolean();
    final CompletableFuture<Void> retirementCompleted = new CompletableFuture<>();
    private Runnable foregroundHandback;
    private volatile InitialEngineStartupSynchronization foregroundSynchronization;
    private final AtomicReference<EngineGameRetirementContinuation> retirementContinuation =
        new AtomicReference<>();
    /** Guarded by {@link #ENGINE_SELECTION_STATE_LOCK}. */
    private final List<EngineGameDeferredRecovery> deferredRecoveries = new ArrayList<>();
    private volatile EngineGamePhase phase = EngineGamePhase.PREPARING;
    /** Exact bindings published while each participant is still PREPARING/DISPATCHED. */
    private volatile Object blackStartupIncarnation;
    private volatile Object whiteStartupIncarnation;
    volatile Object blackIncarnation;
    volatile Object whiteIncarnation;
    private volatile MatchRulesPrepareState matchRules;
    private final java.util.concurrent.atomic.AtomicBoolean matchRulesRestoreStarted =
        new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean matchRulesRestoreFinished =
        new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean matchRulesRestoreFailed;
    private volatile EngineCountDown blackCountDown;
    private volatile EngineCountDown whiteCountDown;
    private volatile boolean gameWasActiveBeforeTerminal;
    private volatile boolean gameWasStartingBeforeTerminal;
    private volatile boolean gameHadUnfinishedWork;
    private volatile Throwable terminalFailure;
    private volatile boolean externalTerminalOwner;
    private volatile long inactiveEpoch = -1L;
    volatile featurecat.lizzie.enginegame.EngineGameTransaction product;
    private volatile ParticipantBinding blackBinding;
    private volatile ParticipantBinding whiteBinding;
    volatile boolean paused;
    private volatile boolean genmovePauseSettled;
    private volatile EngineGameSide pendingGenmoveSide;
    private volatile EngineGameKomiState komiState;

    /** Advanced by komi and parameter updates; older move contexts may not commit. */
    volatile long searchRevision;

    private volatile boolean komiUnconfirmed;
    volatile EngineGameParameterSession parameters;
    final EngineGameSearchUpdates searchUpdates = new EngineGameSearchUpdates(this);
    private String batchGameName = "";
    private String timestamp = "";
    private String settingFirst = "";
    private String settingSecond = "";
    private String settingAll = "";
    private String resultFirst = "";
    private String resultSecond = "";
    private String resultOther = "";
    private ArrayList<SgfWinLossList> engineGameSgfWinLoss;

    private EngineGameOwnerTransaction(
        EngineManager manager,
        EngineGamePlan plan,
        long epoch,
        int blackIndex,
        Leelaz blackEngine,
        int whiteIndex,
        Leelaz whiteEngine,
        Leelaz previousPrimary,
        long previousPrimaryGeneration,
        Object retainedForegroundLifecycleOwner,
        long deadlineNanos) {
      this.manager = manager;
      this.plan = plan;
      this.epoch = epoch;
      this.blackIndex = blackIndex;
      this.blackEngine = blackEngine;
      this.whiteIndex = whiteIndex;
      this.whiteEngine = whiteEngine;
      this.noCapture = Lizzie.config != null && Lizzie.config.noCapture;
      // A match has one ruleset. If either participant cannot represent suicide, reject suicide
      // for both sides instead of changing legality when PRIMARY changes after each move.
      this.canSuicidal = blackEngine.canSuicidal && whiteEngine.canSuicidal;
      this.newMoveNumberInBranch =
          Lizzie.config != null && Lizzie.config.newMoveNumberInBranch;
      this.previousPrimary = previousPrimary;
      this.previousPrimaryGeneration = previousPrimaryGeneration;
      this.retainedForegroundLifecycleOwner = retainedForegroundLifecycleOwner;
      this.deadlineNanos = new AtomicLong(deadlineNanos);
    }

    EngineGamePhase phase() {
      return phase;
    }

    long epoch() {
      return epoch;
    }

    Throwable terminalFailure() {
      return terminalFailure;
    }

    boolean isGenmove() {
      ParticipantBinding binding = blackBinding;
      if (binding != null) {
        return binding.playMode() == EngineGamePlayMode.GENMOVE;
      }
      return plan != null && plan.genmove();
    }

    ParticipantBinding bindingFor(Leelaz participant) {
      if (participant == blackEngine) {
        return blackBinding;
      }
      if (participant == whiteEngine) {
        return whiteBinding;
      }
      return null;
    }

    ParticipantBinding bindingForSide(boolean black) {
      return black ? blackBinding : whiteBinding;
    }

    Leelaz blackEngine() {
      return blackEngine;
    }

    Leelaz whiteEngine() {
      return whiteEngine;
    }

    boolean paused() {
      return paused || (product != null && product.paused())
          || (komiState != null && komiState.pending())
          || EngineGameParameterSession.blocksSearch(this);
    }

    boolean genmovePauseSettled() {
      return genmovePauseSettled
          || (product != null && product.genmovePauseSettled());
    }

    void recordPendingGenmoveSide(EngineGameSide side) {
      pendingGenmoveSide = side;
      genmovePauseSettled = true;
      if (product != null) {
        product.recordPendingGenmoveSide(side);
      }
    }

    int operationsInFlightForTest() {
      return operationsInFlight.get();
    }

    boolean pausedForTest() {
      return paused();
    }

    EngineGameSide pendingGenmoveSideForTest() {
      return pendingGenmoveSide;
    }

    boolean retirementFinishedForTest() {
      return retirementFinished.get();
    }

    int openPhysicalRequestsForTest() {
      int open = 0;
      for (EngineGamePhysicalRequestLease request : physicalRequests) {
        if (request.isOpen()) {
          open++;
        }
      }
      return open;
    }
  }

  static final class MatchRulesPrepareState {
    private final KataGoRules target;
    private Side black;
    private Side white;

    private MatchRulesPrepareState(KataGoRules target) {
      this.target = target;
    }

    static final class Side {
      private EngineParticipantIdentity identity;
      private Leelaz engine;
      private Object incarnation;
      private KataGoRules original;
      private KataGoRules observed;
      private boolean canSet;
      private boolean canQuery;
      private EngineRulesResult.Status status = EngineRulesResult.Status.IDLE;
      private EngineRulesResult.Reason reason = EngineRulesResult.Reason.NONE;
      private boolean modifiedOrUncertain;

      private MatchRulesAdmission.SideResult toSideResult() {
        return new MatchRulesAdmission.SideResult(
            identity,
            canSet,
            canQuery,
            original,
            observed,
            status,
            reason,
            modifiedOrUncertain);
      }
    }
  }

  /**
   * One exact failed participant generation captured before terminal cleanup mutates the runtime.
   */
  static final class EngineGameDeferredRecovery {
    private final EngineGameOwnerTransaction transaction;
    private final long transactionEpoch;
    private final int engineIndex;
    private final Leelaz engine;
    private final Object failedIncarnation;
    private final AtomicBoolean completed = new AtomicBoolean();
    private volatile boolean remoteDisconnect;
    private volatile boolean openClNativeExit;
    private volatile Object replacementIncarnation;
    private volatile Thread worker;
    private volatile InitialEngineStartupSynchronization synchronization;
    private volatile Leelaz.UpdateEngineStartAttempt startAttempt;
    private volatile boolean startAttemptCommitted;
    private volatile boolean recoveredSuccessfully;

    private EngineGameDeferredRecovery(
        EngineGameOwnerTransaction transaction,
        int engineIndex,
        Leelaz engine,
        Object failedIncarnation,
        EngineGameRecoveryCause cause) {
      this.transaction = transaction;
      this.transactionEpoch = transaction.epoch;
      this.engineIndex = engineIndex;
      this.engine = engine;
      this.failedIncarnation = failedIncarnation;
      mergeCause(cause);
    }

    private void mergeCause(EngineGameRecoveryCause cause) {
      if (cause == EngineGameRecoveryCause.REMOTE_DISCONNECT) {
        remoteDisconnect = true;
      } else if (cause == EngineGameRecoveryCause.OPENCL_NATIVE_EXIT) {
        openClNativeExit = true;
      }
    }

    int engineIndexForTest() {
      return engineIndex;
    }

    Object failedIncarnationForTest() {
      return failedIncarnation;
    }
  }

  private static final class EngineGameRecoveryBatch {
    private final EngineGameOwnerTransaction transaction;
    private final List<EngineGameDeferredRecovery> recoveries;
    private int nextIndex;
    private EngineGameDeferredRecovery current;

    private EngineGameRecoveryBatch(
        EngineGameOwnerTransaction transaction, List<EngineGameDeferredRecovery> recoveries) {
      this.transaction = transaction;
      this.recoveries = recoveries;
    }
  }

  private static final class EngineGameParticipantProbe {
    private final Leelaz engine;
    private final Object incarnation;

    private EngineGameParticipantProbe(Leelaz engine, Object incarnation) {
      this.engine = engine;
      this.incarnation = incarnation;
    }
  }

  /**
   * A short admission token for work that may block after it leaves the selection lock.
   *
   * <p>Cancellation never waits for a lease. The retiring transaction remains installed until all
   * already-admitted work returns, so a replacement game cannot observe side effects from an old
   * worker. Callers must recheck {@link #isCurrent()} after every blocking or fallible step before
   * issuing another command or publishing global state.
   */
  static final class EngineGameOperationLease implements AutoCloseable {
    private final EngineGameOwnerTransaction transaction;
    private final AtomicBoolean closed = new AtomicBoolean();

    private EngineGameOperationLease(EngineGameOwnerTransaction transaction) {
      this.transaction = transaction;
    }

    boolean isCurrent() {
      return isCurrentEngineGameTransaction(transaction);
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      transaction.operationsInFlight.decrementAndGet();
      finishAutomaticEngineGameRetirementIfQuiescent(transaction);
    }
  }

  private static final class EngineGameWorkerDispatch {
    private final AtomicInteger owner = new AtomicInteger();
  }

  private static final class EngineGameRetirementContinuation {
    private final Runnable action;
    private final Runnable schedulingFailure;

    private EngineGameRetirementContinuation(Runnable action, Runnable schedulingFailure) {
      this.action = action;
      this.schedulingFailure = schedulingFailure;
    }
  }

  private static final class EngineGameInactiveUiToken {
    private final EngineManager manager;
    private final EngineGamePlan plan;
    private final long inactiveEpoch;
    private final EngineGameOwnerTransaction expectedRetiring;

    private EngineGameInactiveUiToken(
        EngineManager manager,
        EngineGamePlan plan,
        long inactiveEpoch,
        EngineGameOwnerTransaction expectedRetiring) {
      this.manager = manager;
      this.plan = plan;
      this.inactiveEpoch = inactiveEpoch;
      this.expectedRetiring = expectedRetiring;
    }
  }

  private static final class EngineGameStopClaim {
    private final EngineGameOwnerTransaction transaction;
    private final EngineGamePlan plan;
    private final boolean wasActive;
    private final boolean wasStarting;
    private final long invalidationEpoch;

    private EngineGameStopClaim(
        EngineGameOwnerTransaction transaction,
        EngineGamePlan plan,
        boolean wasActive,
        boolean wasStarting,
        long invalidationEpoch) {
      this.transaction = transaction;
      this.plan = plan;
      this.wasActive = wasActive;
      this.wasStarting = wasStarting;
      this.invalidationEpoch = invalidationEpoch;
    }
  }

  public EngineManager(Config config, int index, boolean loadDefault)
      throws JSONException, IOException {
    this(config, index, loadDefault, initialCatalog(config), Leelaz::new);
  }

  private record InitialCatalog(ArrayList<EngineData> entries, long generation) {}

  private static InitialCatalog initialCatalog(Config config) {
    synchronized (Utils.class) {
      return new InitialCatalog(Utils.normalizeEngineSettings(), config.engineCatalogGeneration());
    }
  }

  @FunctionalInterface
  interface InitialEngineFactory {
    Leelaz create(String command) throws JSONException, IOException;
  }

  interface InitialEnginePreloadScheduler {
    Thread create(Runnable work, String name);

    void configure(Thread worker);

    void start(Thread worker);
  }

  interface InitialEngineStartupScheduler extends InitialEnginePreloadScheduler {
    void dispatch(Runnable work);
  }

  @FunctionalInterface
  interface InitialEngineStartFailureSettlementHook {
    void afterTargetCleanupClaimed(Leelaz engine);
  }

  static void setInitialEnginePreloadSchedulerForTest(InitialEnginePreloadScheduler scheduler) {
    initialEnginePreloadScheduler =
        scheduler == null ? DEFAULT_INITIAL_ENGINE_PRELOAD_SCHEDULER : scheduler;
  }

  static void setInitialEngineStartupSchedulerForTest(InitialEngineStartupScheduler scheduler) {
    initialEngineStartupScheduler =
        scheduler == null ? DEFAULT_INITIAL_ENGINE_STARTUP_SCHEDULER : scheduler;
  }

  static void setInitialEngineStartFailureSettlementHookForTest(
      InitialEngineStartFailureSettlementHook hook) {
    initialEngineStartFailureSettlementHook = hook;
  }

  EngineManager(
      Config config,
      int index,
      boolean loadDefault,
      ArrayList<EngineData> engineData,
      InitialEngineFactory engineFactory)
      throws JSONException, IOException {
    this(
        config, index, loadDefault, new InitialCatalog(engineData, savedCatalogGeneration()),
        engineFactory);
  }

  private EngineManager(
      Config config, int index, boolean loadDefault, InitialCatalog catalog,
      InitialEngineFactory engineFactory) throws IOException {
    ArrayList<EngineData> engineData = catalog.entries();
    installedCatalogGeneration = catalog.generation();
    initialManagerStartup = claimInitialManagerStartup(Lizzie.board);
    if (engineData == null) {
      engineData = new ArrayList<>();
    }
    if (engineFactory == null) {
      throw new IllegalArgumentException("engineFactory");
    }
    if (index > engineData.size() - 1) {
      index = 0;
    }
    int selectedPosition = index;
    int selectedEngineIndex = index;
    if (loadDefault) {
      for (int candidatePosition = 0; candidatePosition < engineData.size(); candidatePosition++) {
        EngineData candidate = engineData.get(candidatePosition);
        if (candidate != null && candidate.isDefault) {
          selectedPosition = candidatePosition;
          selectedEngineIndex = candidatePosition;
          break;
        }
      }
    }
    engineList = new ArrayList<Leelaz>();
    InitialEngineStartupCandidate initialStartupCandidate = null;
    // engineList.add(lz);
    for (int i = 0; i < engineData.size(); i++) {
      EngineData engineDt = engineData.get(i);
      Leelaz e;
      e = engineFactory.create(engineDt.commands);
      e.savedEntryId = engineDt.id;
      e.preload = engineDt.preload;
      e.width = engineDt.width;
      e.height = engineDt.height;
      e.oriWidth = engineDt.width;
      e.oriHeight = engineDt.height;
      e.komi = engineDt.komi;
      e.orikomi = engineDt.komi;
      e.useJavaSSH = engineDt.useJavaSSH;
      e.ip = engineDt.ip;
      e.port = engineDt.port;
      e.useKeyGen = engineDt.useKeyGen;
      e.keyGenPath = engineDt.keyGenPath;
      e.userName = engineDt.userName;
      e.password = engineDt.password;
      e.initialCommand = engineDt.initialCommand;
      e.gtpConfigurationProtocol = engineDt.gtpConfigurationProtocol;
      e.gtpConfigurationProfile = copyProfile(engineDt.gtpConfigurationProfile);
      if (i == selectedPosition) {
        int startupIndex = i;
        Board restoreBoard = Lizzie.board;
        boolean boardShapeChanges = e.oriWidth != 19 || e.oriHeight != 19;
        e.preload = true;
        e.firstLoad = true;
        initialStartupCandidate =
            new InitialEngineStartupCandidate(startupIndex, e, restoreBoard, boardShapeChanges);
      } else {
        if (e.preload && !e.isBenchmark()) {
          dispatchInitialEnginePreload(e, i);
        }
      }
      engineList.add(e);
    }
    engineNo = selectedEngineIndex;
    if (!activateInitialManagerStartup(initialManagerStartup)) {
      return;
    }
    Leelaz emptyPlaceholder =
        Lizzie.leelaz != null && !Lizzie.leelaz.isStarted() ? Lizzie.leelaz : null;
    publishPrimarySelectionState(emptyPlaceholder, -1, true);
    if (initialStartupCandidate != null) {
      if (initialStartupCandidate.engine.isBenchmark()) {
        submitEngineSwitchIfAvailable(initialStartupCandidate.index, true, true, null);
      } else {
        submitInitialEngineStartup(initialStartupCandidate);
      }
    }
    // A list saved since this one was read is installed once the default engine has started.
    installWaitingCatalog();
    if (selectedPosition == -1) {
      if (Lizzie.leelaz != null) {
        Lizzie.leelaz.isKatago = true;
        Lizzie.leelaz.isLoaded = true;
      }
      if (Menu.engineMenu != null) {
        Menu.engineMenu.setText(resourceBundle.getString("Menu.noEngine"));
      }
      if (Lizzie.config.isDoubleEngineMode())
        if (Menu.engineMenu2 != null) {
          Menu.engineMenu2.setText(resourceBundle.getString("Menu.noEngine"));
        }
      isEmpty = true;
      if (LizzieFrame.menu != null) LizzieFrame.menu.updateMenuStatusForEngine();
      if (Lizzie.frame != null) {
        Lizzie.frame.reSetLoc();
        Lizzie.frame.addInput(false);
      }

      SwingUtilities.invokeLater(
          new Runnable() {
            public void run() {
              if (Lizzie.config.uiConfig.optBoolean("show-badmoves-frame", false)) {
                Lizzie.frame.toggleBadMoves();
                Lizzie.frame.setVisible(true);
              }
              if (Lizzie.config.uiConfig.optBoolean("show-suggestions-frame", false)) {
                Lizzie.frame.toggleBestMoves();
                Lizzie.frame.setVisible(true);
              }
            }
          });
    }
    if (initialStartupCandidate == null || !initialStartupCandidate.engine.isBenchmark()) {
      if (Lizzie.gtpConsole != null && Lizzie.gtpConsole.console != null) {
        Lizzie.gtpConsole.console.setText("");
      }
    }
    autoCheckEngineAlive(Lizzie.config != null && Lizzie.config.autoCheckEngineAlive);
    if (Lizzie.config != null
        && Lizzie.config.uiConfig != null
        && Lizzie.config.uiConfig.optBoolean("autoload-empty", false)
        && Lizzie.config.showStatus) Lizzie.frame.refresh();
  }

  private void dispatchInitialEnginePreload(Leelaz engine, int engineIndex) {
    InitialEnginePreloadDispatch dispatch =
        new InitialEnginePreloadDispatch(engine, engineIndex);
    InitialEnginePreloadScheduler scheduler = initialEnginePreloadScheduler;
    try {
      Thread worker =
          scheduler.create(
              dispatch,
              "lizzie-initial-engine-preload-" + engineIndex);
      if (worker == null) {
        throw new IllegalStateException("Initial engine preload scheduler returned no worker");
      }
      scheduler.configure(worker);
      scheduler.start(worker);
      dispatch.schedulingSucceeded();
    } catch (RuntimeException | Error schedulingFailure) {
      dispatch.schedulingFailed(schedulingFailure);
      throw schedulingFailure;
    }
  }

  private final class InitialEnginePreloadDispatch implements Runnable {
    private final List<Leelaz> catalog = engineList;
    private final Leelaz engine;
    private final int engineIndex;
    private final CountDownLatch schedulingSettled = new CountDownLatch(1);
    private final AtomicReference<Throwable> schedulingFailure = new AtomicReference<>();

    private InitialEnginePreloadDispatch(Leelaz engine, int engineIndex) {
      this.engine = engine;
      this.engineIndex = engineIndex;
    }

    @Override
    public void run() {
      Leelaz.UpdateEngineStartAttempt startAttempt = null;
      Throwable startupFailure = null;
      try {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          // A list without this engine is installed either before this start or during it.
          if (schedulingFailure.get() != null || !canUseCatalog(catalog)) {
            return;
          }
          startAttempt = engine.beginUpdateEngineStartAttempt();
        }
        startAttempt.startEngine(engineIndex);
        startupFailure = awaitSchedulingOutcome();
        if (startupFailure == null) {
          startAttempt.complete();
          startAttempt = null;
        }
      } catch (IOException | RuntimeException | Error failure) {
        startupFailure = failure;
      } finally {
        if (startAttempt != null && startupFailure != null) {
          try {
            startAttempt.failClose(startupFailure);
          } catch (RuntimeException | Error cleanupFailure) {
            suppressEngineStartCleanupFailure(startupFailure, cleanupFailure);
          }
        }
        if (startupFailure != null && startupFailure != schedulingFailure.get()) {
          startupFailure.printStackTrace();
        }
        stopRemovedEngines();
      }
    }

    private Throwable awaitSchedulingOutcome() {
      boolean interrupted = false;
      while (true) {
        try {
          schedulingSettled.await();
          break;
        } catch (InterruptedException interruption) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      return schedulingFailure.get();
    }

    private void schedulingSucceeded() {
      schedulingSettled.countDown();
    }

    private void schedulingFailed(Throwable failure) {
      schedulingFailure.compareAndSet(null, failure);
      schedulingSettled.countDown();
    }
  }

  private static InitialManagerStartupAuthority claimInitialManagerStartup(Board board) {
    InitialManagerStartupAuthority authority =
        new InitialManagerStartupAuthority(
            INITIAL_MANAGER_STARTUP_SEQUENCE.incrementAndGet(), board);
    synchronized (INITIAL_MANAGER_STARTUP_LOCK) {
      activeInitialManagerStartup = authority;
    }
    return authority;
  }

  private boolean activateInitialManagerStartup(InitialManagerStartupAuthority authority) {
    synchronized (INITIAL_MANAGER_STARTUP_LOCK) {
      if (authority == null
          || activeInitialManagerStartup != authority
          || authority.board != Lizzie.board) {
        return false;
      }
      authority.manager = this;
      Lizzie.setEngineManager(this);
      return true;
    }
  }

  private boolean isCurrentInitialManagerStartup(
      InitialManagerStartupAuthority authority, Board board) {
    synchronized (INITIAL_MANAGER_STARTUP_LOCK) {
      return authority != null
          && activeInitialManagerStartup == authority
          && authority.manager == this
          && Lizzie.engineManager == this
          && authority.board == board
          && Lizzie.board == board;
    }
  }

  private void submitInitialEngineStartup(InitialEngineStartupCandidate candidate) {
    EngineSwitchTransaction transaction =
        tryBeginEngineSwitchTransaction(true, candidate.index, null, -1, candidate.engine);
    if (transaction == null) {
      throw new IllegalStateException("Initial engine startup transaction was unavailable");
    }
    EngineSwitchUiSnapshot submitted;
    try {
      submitted = beginEngineSwitchUiSnapshot(candidate.index, true, -1, null, candidate.engine);
    } catch (RuntimeException | Error presentationFailure) {
      finishEngineSwitchTransaction(transaction);
      throw presentationFailure;
    }
    transaction.uiToken = submitted.token;
    launchInitialEngineStartup(
        candidate.index,
        candidate.engine,
        candidate.board,
        candidate.boardShapeChanges,
        transaction,
        submitted.token,
        initialManagerStartup);
  }

  private void launchInitialEngineStartup(
      int index,
      Leelaz engine,
      Board restoreBoard,
      boolean boardShapeChanges,
      EngineSwitchTransaction transaction,
      long uiToken,
      InitialManagerStartupAuthority startupAuthority) {
    Runnable startup =
        () -> {
          boolean finalFenceOwnsCleanup = false;
          InitialEngineStartupSynchronization synchronization = null;
          Leelaz.UpdateEngineStartAttempt startAttempt = null;
          try {
            if (!isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
              throw new IllegalStateException("Initial engine manager was superseded");
            }
            if (restoreBoard != null) {
              synchronization =
                  InitialEngineStartupSynchronization.capture(
                      engine, restoreBoard, boardShapeChanges);
              synchronization.beginLifecycleCompletionClaim();
            }
            if (!canExecuteSwitch(transaction)
                || !engineSwitchUiTracker.isSwitching(uiToken, true)
                || !isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
              throw new IllegalStateException("Initial engine startup was superseded");
            }
            startAttempt = engine.beginUpdateEngineStartAttempt();
            transaction.targetEngineIncarnation = engine.captureEngineIncarnationFence();
            transaction.targetEngineIncarnationCaptured = true;
            synchronized (INITIAL_MANAGER_STARTUP_LOCK) {
              if (!isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
                throw new IllegalStateException("Initial engine manager was superseded");
              }
              // Board.initialize() still consults the primary engine for engine-owned defaults.
              // Publish only this authority's quarantined startup target before the local clear;
              // the committed index/ACTIVE state remain fenced below.
              if (!installInitialPrimaryEngine(engine, transaction)) {
                throw new IllegalStateException("Initial engine startup lost PRIMARY authority");
              }
              transaction.targetInstalled = true;
              if (boardShapeChanges) {
                if (restoreBoard == null) {
                  Board.boardWidth = engine.oriWidth;
                  Board.boardHeight = engine.oriHeight;
                  Zobrist.init();
                } else {
                  // The game of the last session or a file may be open already.
                  int[] boardSize =
                      restoreBoard.reopenOnlyBoardIfEmpty(engine.oriWidth, engine.oriHeight);
                  engine.width = boardSize[0];
                  engine.height = boardSize[1];
                }
              }
            }
            try {
              startAttempt.startEngine(index);
            } finally {
              transaction.targetEngineIncarnation = startAttempt.publishedIncarnation();
              transaction.targetEngineIncarnationCaptured = true;
            }
            startAttempt.complete();
            startAttempt = null;
            if (!waitForEngineSynchronizationReadiness(engine)) {
              failInitialEngineStartup(
                  engine,
                  synchronization,
                  transaction,
                  uiToken,
                  engineFailedText(),
                  startupAuthority,
                  restoreBoard,
                  null);
              return;
            }
            if (!isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
              throw new IllegalStateException("Initial engine manager was superseded");
            }
            if (restoreBoard == null || synchronization == null) {
              if (!canExecuteSwitch(transaction)
                  || !engineSwitchUiTracker.isSwitching(uiToken, true)
                  || !isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
                failInitialEngineStartup(
                    engine,
                    synchronization,
                    transaction,
                    uiToken,
                    "Initial engine startup was superseded",
                    startupAuthority,
                    restoreBoard,
                    null);
                return;
              }
              synchronized (INITIAL_MANAGER_STARTUP_LOCK) {
                if (!isCurrentInitialManagerStartup(startupAuthority, restoreBoard)
                    || !commitPrimaryEngineSelection(engine, index)) {
                  throw new IllegalStateException("Initial engine changed before startup commit");
                }
                completeEngineSwitchUi(uiToken, index, true, engine);
              }
              finishEngineSwitchTransaction(transaction);
              return;
            }
            synchronization.runUntilStable();
            final InitialEngineStartupSynchronization completedSynchronization = synchronization;
            completedSynchronization.confirmFinalBoardSynchronization(
                () -> {
                  Runnable staleRuntimeStop = null;
                  try {
                    if (!canExecuteSwitch(transaction)
                        || !engineSwitchUiTracker.isSwitching(uiToken, true)
                        || Lizzie.leelaz != engine
                        || !isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
                      throw new IllegalStateException(
                          "Initial engine changed before final startup commit");
                    }
                    synchronized (INITIAL_MANAGER_STARTUP_LOCK) {
                      if (!isCurrentInitialManagerStartup(startupAuthority, restoreBoard)
                          || !commitPrimaryEngineSelection(engine, index)) {
                        throw new IllegalStateException(
                            "Initial engine changed before final startup commit");
                      }
                      completedSynchronization.initializeAfterRestore();
                      completeEngineSwitchUi(uiToken, index, true, engine);
                    }
                  } catch (RuntimeException | Error failure) {
                    if (isCurrentInitialManagerStartup(startupAuthority, restoreBoard)) {
                      failEngineSwitchUi(uiToken, true, engineSwitchFailureDetail(failure));
                      showEngineSynchronizationFailure(engine, failure);
                    } else {
                      staleRuntimeStop =
                          quarantineStaleInitialEngineIncarnation(
                              engine, transaction.targetEngineIncarnation, uiToken);
                    }
                  } finally {
                    try {
                      completedSynchronization.close();
                    } finally {
                      try {
                        finishEngineSwitchTransaction(transaction);
                      } finally {
                        dispatchFailedEngineStop(staleRuntimeStop, uiToken);
                      }
                    }
                  }
                },
                detail ->
                    failInitialEngineStartup(
                        engine,
                        completedSynchronization,
                        transaction,
                        uiToken,
                        detail,
                        startupAuthority,
                        restoreBoard,
                        null));
            finalFenceOwnsCleanup = true;
          } catch (IOException | RuntimeException | Error failure) {
            failure.printStackTrace();
            if (startAttempt == null) {
              failInitialEngineStartup(
                  engine,
                  synchronization,
                  transaction,
                  uiToken,
                  engineSwitchFailureDetail(failure),
                  startupAuthority,
                  restoreBoard,
                  failure);
            } else {
              settleInitialEngineStartFailure(
                  engine,
                  startAttempt,
                  synchronization,
                  transaction,
                  uiToken,
                  startupAuthority,
                  restoreBoard,
                  failure);
            }
          } finally {
            if (!finalFenceOwnsCleanup && isCurrentEngineSwitchTransaction(transaction)) {
              if (synchronization != null) {
                synchronization.close();
              }
              finishEngineSwitchTransaction(transaction);
            }
          }
        };
    InitialEngineStartupScheduler scheduler = initialEngineStartupScheduler;
    InitialEngineStartupDispatch dispatch =
        new InitialEngineStartupDispatch(
            startup,
            schedulingFailure ->
                settleInitialEngineStartupSchedulingFailure(
                    engine,
                    transaction,
                    uiToken,
                    startupAuthority,
                    restoreBoard,
                    schedulingFailure));
    Thread worker;
    try {
      worker =
          scheduler.create(
              dispatch,
              "lizzie-initial-engine-startup-" + uiToken);
      if (worker == null) {
        throw new IllegalStateException("Initial engine startup scheduler returned no worker");
      }
      scheduler.configure(worker);
    } catch (RuntimeException | Error schedulingFailure) {
      dispatch.schedulingFailed(schedulingFailure);
      return;
    }
    Runnable startWorker =
        () -> {
          try {
            scheduler.start(worker);
            dispatch.schedulingSucceeded();
          } catch (RuntimeException | Error schedulingFailure) {
            dispatch.schedulingFailed(schedulingFailure);
          }
        };
    if (!SwingUtilities.isEventDispatchThread()) {
      startWorker.run();
      return;
    }
    try {
      scheduler.dispatch(
          () -> {
            try {
              scheduler.dispatch(startWorker);
            } catch (RuntimeException | Error schedulingFailure) {
              dispatch.schedulingFailed(schedulingFailure);
            }
          });
    } catch (RuntimeException | Error schedulingFailure) {
      dispatch.schedulingFailed(schedulingFailure);
    }
  }

  private static final class InitialEngineStartupDispatch implements Runnable {
    private static final Object SCHEDULING_SUCCEEDED = new Object();
    private final Runnable startup;
    private final java.util.function.Consumer<Throwable> failureSettlement;
    private final AtomicReference<Object> schedulingOutcome = new AtomicReference<>();
    private final CountDownLatch schedulingSettled = new CountDownLatch(1);

    private InitialEngineStartupDispatch(
        Runnable startup, java.util.function.Consumer<Throwable> failureSettlement) {
      this.startup = startup;
      this.failureSettlement = failureSettlement;
    }

    @Override
    public void run() {
      Object outcome = awaitSchedulingOutcome();
      if (outcome == SCHEDULING_SUCCEEDED) {
        startup.run();
      }
    }

    private Object awaitSchedulingOutcome() {
      boolean interrupted = false;
      while (true) {
        try {
          schedulingSettled.await();
          break;
        } catch (InterruptedException waitInterrupted) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      return schedulingOutcome.get();
    }

    private void schedulingSucceeded() {
      schedulingOutcome.compareAndSet(null, SCHEDULING_SUCCEEDED);
      schedulingSettled.countDown();
    }

    private void schedulingFailed(Throwable failure) {
      if (!schedulingOutcome.compareAndSet(null, failure)) {
        failure.printStackTrace();
        return;
      }
      schedulingSettled.countDown();
      failureSettlement.accept(failure);
    }
  }

  private void settleInitialEngineStartupSchedulingFailure(
      Leelaz engine,
      EngineSwitchTransaction transaction,
      long uiToken,
      InitialManagerStartupAuthority startupAuthority,
      Board restoreBoard,
      Throwable schedulingFailure) {
    try {
      failInitialEngineStartup(
          engine,
          null,
          transaction,
          uiToken,
          engineSwitchFailureDetail(schedulingFailure),
          startupAuthority,
          restoreBoard,
          schedulingFailure);
    } catch (RuntimeException | Error cleanupFailure) {
      suppressEngineStartCleanupFailure(schedulingFailure, cleanupFailure);
    }
    schedulingFailure.printStackTrace();
  }

  private void settleInitialEngineStartFailure(
      Leelaz engine,
      Leelaz.UpdateEngineStartAttempt startAttempt,
      InitialEngineStartupSynchronization synchronization,
      EngineSwitchTransaction transaction,
      long uiToken,
      InitialManagerStartupAuthority startupAuthority,
      Board restoreBoard,
      Throwable primaryFailure) {
    UpdateEngineStartFailureCleanups failureCleanups =
        claimUpdateEngineStartFailureCleanups(startAttempt, null, primaryFailure);
    Runnable failurePresentation = null;
    if (failureCleanups.claimedTarget()) {
      transaction.targetStartFailureCleanupClaimed = true;
      InitialEngineStartFailureSettlementHook settlementHook =
          initialEngineStartFailureSettlementHook;
      if (settlementHook != null) {
        settlementHook.afterTargetCleanupClaimed(engine);
      }
      failurePresentation =
          reportEngineSynchronizationFailureIfCurrent(
              engine, startAttempt, null, null, primaryFailure);
    }
    try {
      failInitialEngineStartup(
          engine,
          synchronization,
          transaction,
          uiToken,
          engineSwitchFailureDetail(primaryFailure),
          startupAuthority,
          restoreBoard,
          primaryFailure);
    } catch (RuntimeException | Error cleanupFailure) {
      suppressEngineStartCleanupFailure(primaryFailure, cleanupFailure);
    } finally {
      if (failurePresentation != null) {
        try {
          failurePresentation.run();
        } catch (RuntimeException | Error presentationFailure) {
          suppressEngineStartCleanupFailure(primaryFailure, presentationFailure);
        }
      }
      dispatchUpdateEngineStartFailureCleanupAfterRelease(failureCleanups, null);
    }
  }

  private void failInitialEngineStartup(
      Leelaz engine,
      InitialEngineStartupSynchronization synchronization,
      EngineSwitchTransaction transaction,
      long uiToken,
      String detail,
      InitialManagerStartupAuthority startupAuthority,
      Board restoreBoard,
      Throwable failure) {
    boolean currentStartup = isCurrentInitialManagerStartup(startupAuthority, restoreBoard);
    boolean failureSuperseded =
        transaction != null && transaction.synchronizationFailureSuperseded;
    AtomicReference<Runnable> staleRuntimeStop = new AtomicReference<>();
    Throwable cleanupFailure = null;
    if (currentStartup && !failureSuperseded) {
      cleanupFailure =
          runLifecycleCleanupStep(
              cleanupFailure, () -> failEngineSwitchUi(uiToken, true, detail));
    } else if (!currentStartup
        && (transaction == null || !transaction.targetStartFailureCleanupClaimed)) {
      cleanupFailure =
          runLifecycleCleanupStep(
              cleanupFailure,
              () ->
                  staleRuntimeStop.set(
                      quarantineStaleInitialEngineIncarnation(
                          engine,
                          transaction == null ? null : transaction.targetEngineIncarnation,
                          uiToken)));
    }
    if (synchronization != null) {
      cleanupFailure =
          runLifecycleCleanupStep(cleanupFailure, synchronization::close);
    }
    cleanupFailure =
        runLifecycleCleanupStep(
            cleanupFailure, () -> finishEngineSwitchTransaction(transaction));
    cleanupFailure =
        runLifecycleCleanupStep(
            cleanupFailure,
            () -> dispatchFailedEngineStop(staleRuntimeStop.get(), uiToken));
    if (currentStartup
        && !failureSuperseded
        && (transaction == null || !transaction.targetStartFailureCleanupClaimed)) {
      cleanupFailure =
          runLifecycleCleanupStep(
              cleanupFailure,
              () -> {
                if (failure == null) {
                  showEngineSynchronizationFailure(engine, detail);
                } else {
                  showEngineSynchronizationFailure(engine, failure);
                }
              });
    }
    rethrowLifecycleCleanupFailure(cleanupFailure);
  }

  public EngineManager(List<Leelaz> engines) {
    engineList = engines;
    installedCatalogGeneration = savedCatalogGeneration();
  }


  public void autoCheckEngineAlive(boolean enable) {
    if (enable) {
      if (timer == null) {
        timer =
            new Timer(
                5000,
                new ActionListener() {
                  public void actionPerformed(ActionEvent evt) {
                    checkEngineAlive();
                    try {
                    } catch (Exception e) {
                    }
                  }
                });
        timer.start();
      } else timer.start();
    } else {
      if (timer != null) timer.stop();
    }
  }

  public int resolveEngineGameParticipant(EngineParticipantIdentity identity) {
    if (identity == null || engineList == null || engineList.isEmpty()) {
      return -1;
    }
    int commandMatch = -1;
    for (int i = 0; i < engineList.size(); i++) {
      Leelaz engine = engineList.get(i);
      if (engine == null) {
        continue;
      }
      String command = engine.oriEngineCommand == null ? "" : engine.oriEngineCommand;
      if (!identity.commands().equals(command)) {
        continue;
      }
      if (commandMatch < 0) {
        commandMatch = i;
      }
      String name = engine.oriEnginename == null ? "" : engine.oriEnginename;
      if (identity.name().equals(name)) {
        return i;
      }
    }
    return commandMatch;
  }

  public boolean startEngineGame(EngineGamePlan plan) {
    return startEngineGame(plan, true);
  }

  public boolean startEngineGame(EngineGamePlan plan, boolean firstGame) {
    if (plan == null || Lizzie.engineGame == null) {
      return false;
    }
    int engineBlack = plan.blackIndex();
    int engineWhite = plan.whiteIndex();
    if (isBenchmarkParticipant(engineBlack) || isBenchmarkParticipant(engineWhite)) {
      showBenchmarkGtpUnavailable();
      return false;
    }
    if (plan.genmove()
        && DesktopTimeControl.rejectsEngineGame(
            engineList,
            engineBlack,
            engineWhite,
            EngineGameTimeModes.sideMode(plan.blackLimits().timeMode()),
            EngineGameTimeModes.sideMode(plan.whiteLimits().timeMode()))) {
      if (Lizzie.frame != null) {
        Lizzie.frame.showUnsupportedWebSocketAdvancedClock();
      }
      return false;
    }
    if (engineBlack == engineWhite) {
      return false;
    }
    if (firstGame) {
      engineGameParameterSession =
          EngineGameParameterSession.forBatch(plan, Lizzie.board, engineGameParameterSession);
    }
    EngineGameOwnerTransaction gameTransaction =
        startNewEngineGame(firstGame, plan, null, Lizzie.engineGame);
    // A non-null result is the dispatch receipt, not a promise that asynchronous preparation
    // is still running. A fast failure already belongs to the product's failure callback.
    return gameTransaction != null;
  }

  private void captureEngineGameOutputIdentity(EngineGameOwnerTransaction transaction) {
    if (transaction == null) {
      return;
    }
    if (Lizzie.engineGame != null) {
      transaction.batchGameName = Lizzie.engineGame.outputBatchName();
      transaction.timestamp = Lizzie.engineGame.outputTimestamp();
    }
    if (Lizzie.frame != null && Lizzie.frame.enginePkSgfWinLoss != null) {
      transaction.engineGameSgfWinLoss = Lizzie.frame.enginePkSgfWinLoss;
    }
  }

  private void fillEngineGameSettingStrings(EngineGameOwnerTransaction transaction) {
    if (transaction == null
        || transaction.plan == null
        || resourceBundle == null
        || engineList == null) {
      return;
    }
    EngineGamePlan plan = transaction.plan;
    EngineGameSideLimits firstLimits =
        plan.firstIsBlack() ? plan.blackLimits() : plan.whiteLimits();
    EngineGameSideLimits secondLimits =
        plan.firstIsBlack() ? plan.whiteLimits() : plan.blackLimits();
    if (plan.genmove()) {
      transaction.settingFirst = resourceBundle.getString("EngineGameInfo.settingFirst");
      transaction.settingSecond = resourceBundle.getString("EngineGameInfo.settingSecond");
      if (EngineGameTimeModes.sideMode(plan.blackLimits().timeMode())
          == DesktopTimeControl.SideMode.RAW_ADVANCED) {
        transaction.settingFirst +=
            resourceBundle.getString("EngineGameInfo.time")
                + plan.blackLimits().advancedTimeCommand();
      } else if (firstLimits.timeSeconds() > 0) {
        transaction.settingFirst +=
            resourceBundle.getString("EngineGameInfo.time")
                + firstLimits.timeSeconds()
                + resourceBundle.getString("SGFParse.seconds");
      }
      transaction.settingFirst +=
          "\r\n"
              + resourceBundle.getString("EngineGameInfo.command")
              + engineList.get(plan.firstIndex()).getEngineCommand();
      if (EngineGameTimeModes.sideMode(plan.whiteLimits().timeMode())
          == DesktopTimeControl.SideMode.RAW_ADVANCED) {
        transaction.settingSecond +=
            resourceBundle.getString("EngineGameInfo.time")
                + plan.whiteLimits().advancedTimeCommand();
      } else if (secondLimits.timeSeconds() > 0) {
        transaction.settingSecond +=
            resourceBundle.getString("EngineGameInfo.time")
                + secondLimits.timeSeconds()
                + resourceBundle.getString("SGFParse.seconds");
      }
      transaction.settingSecond +=
          "\r\n"
              + resourceBundle.getString("EngineGameInfo.command")
              + engineList.get(plan.secondIndex()).getEngineCommand();
      return;
    }
    transaction.settingFirst = resourceBundle.getString("EngineGameInfo.settingFirst");
    if (firstLimits.timeSeconds() > 0) {
      transaction.settingFirst +=
          resourceBundle.getString("EngineGameInfo.time")
              + firstLimits.timeSeconds()
              + resourceBundle.getString("SGFParse.seconds");
    }
    if (firstLimits.visits() > 0) {
      transaction.settingFirst +=
          resourceBundle.getString("EngineGameInfo.totalVisits") + firstLimits.visits();
    }
    if (firstLimits.firstMoveVisits() > 0) {
      transaction.settingFirst +=
          resourceBundle.getString("EngineGameInfo.firstVisits") + firstLimits.firstMoveVisits();
    }
    transaction.settingFirst +=
        "\r\n"
            + resourceBundle.getString("EngineGameInfo.resignThreshold")
            + plan.blackLimits().resign().minMove()
            + resourceBundle.getString("EngineGameInfo.resignThreshold2")
            + plan.blackLimits().resign().consecutiveMoves()
            + resourceBundle.getString("EngineGameInfo.resignThreshold3")
            + plan.blackLimits().resign().winrate();
    transaction.settingFirst +=
        "\r\n"
            + resourceBundle.getString("EngineGameInfo.command")
            + engineList.get(plan.firstIndex()).getEngineCommand();
    transaction.settingSecond = resourceBundle.getString("EngineGameInfo.settingSecond");
    if (secondLimits.timeSeconds() > 0) {
      transaction.settingSecond +=
          resourceBundle.getString("EngineGameInfo.time")
              + secondLimits.timeSeconds()
              + resourceBundle.getString("SGFParse.seconds");
    }
    if (secondLimits.visits() > 0) {
      transaction.settingSecond +=
          resourceBundle.getString("EngineGameInfo.totalVisits") + secondLimits.visits();
    }
    if (secondLimits.firstMoveVisits() > 0) {
      transaction.settingSecond +=
          resourceBundle.getString("EngineGameInfo.firstVisits") + secondLimits.firstMoveVisits();
    }
    transaction.settingSecond +=
        "\r\n"
            + resourceBundle.getString("EngineGameInfo.resignThreshold")
            + plan.whiteLimits().resign().minMove()
            + resourceBundle.getString("EngineGameInfo.resignThreshold2")
            + plan.whiteLimits().resign().consecutiveMoves()
            + resourceBundle.getString("EngineGameInfo.resignThreshold3")
            + plan.whiteLimits().resign().winrate();
    transaction.settingSecond +=
        "\r\n"
            + resourceBundle.getString("EngineGameInfo.command")
            + engineList.get(plan.secondIndex()).getEngineCommand();
  }

  private String formatEngineGameSettingAll(EngineGamePlan plan) {
    if (plan == null || resourceBundle == null) {
      return "";
    }
    String settingAll =
        resourceBundle.getString("EngineGameInfo.otherSettings")
            + resourceBundle.getString(
                plan.genmove() ? "EngineGameInfo.genmoveMode" : "EngineGameInfo.analyzeMode");
    settingAll +=
        resourceBundle.getString("EngineGameInfo.komi")
            + Lizzie.board.getHistory().getGameInfo().getKomi();
    if (plan.batch()) {
      settingAll += resourceBundle.getString("EngineGameInfo.totalGames") + plan.batchLimit();
    }
    settingAll +=
        resourceBundle.getString("EngineGameInfo.continueGame")
            + resourceBundle.getString(
                plan.continueGame() ? "EngineGameInfo.yes" : "EngineGameInfo.no");
    settingAll +=
        resourceBundle.getString("EngineGameInfo.exchange")
            + resourceBundle.getString(
                plan.exchangeColors() ? "EngineGameInfo.yes" : "EngineGameInfo.no");
    settingAll += resourceBundle.getString("EngineGameInfo.maxMoves") + plan.resolvedMaxMoves();
    if (!plan.genmove() && LizzieFrame.toolbar != null && LizzieFrame.toolbar.isRandomMove) {
      settingAll +=
          resourceBundle.getString("EngineGameInfo.randomPlay1")
              + LizzieFrame.toolbar.randomMove
              + resourceBundle.getString("EngineGameInfo.randomPlay2")
              + LizzieFrame.toolbar.randomDiffWinrate
              + "%";
      if (Lizzie.config != null && Lizzie.config.checkRandomVisits) {
        settingAll +=
            resourceBundle.getString("EngineGameInfo.randomPlay3")
                + String.format(Locale.ENGLISH, "%.1f", Lizzie.config.percentsRandomVisits)
                + "%";
      }
    }
    return settingAll;
  }

  public ArrayList<Movelist> getStartListForEnginePk() {
    EngineGameOwnerTransaction transaction;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      transaction = activeEngineGameTransaction;
    }
    return getStartListForEnginePk(transaction == null ? null : transaction.plan);
  }

  private ArrayList<Movelist> getStartListForEnginePk(EngineGamePlan plan) {
    return plan == null ? null : plan.openingMovelist();
  }

  private static void applyPlanTime(EngineGamePlan plan, Leelaz engine, int index) {
    if (plan == null || engine == null) {
      return;
    }
    EngineGameSideLimits limits;
    if (index == plan.blackIndex()) {
      limits = plan.blackLimits();
    } else if (index == plan.whiteIndex()) {
      limits = plan.whiteLimits();
    } else {
      return;
    }
    DesktopTimeControl.applyEngineGameTime(
        engine,
        EngineGameTimeModes.sideMode(limits.timeMode()),
        limits.timeSeconds(),
        limits.advancedTimeCommand());
  }


  private ArrayList<Movelist> prepareEngineGameBoard(
      boolean firstTime, boolean analysisMode, EngineGamePlan engineGame) {
    Lizzie.board.clear(true);
    ArrayList<Movelist> startList = getStartListForEnginePk(engineGame);
    if (startList != null) {
      if (analysisMode) {
        Lizzie.board.setMoveList(startList, true);
      } else {
        Lizzie.board.setlist(startList);
      }
    } else if (firstTime) {
      int width = engineList.get(engineGame.blackIndex()).width;
      int height = engineList.get(engineGame.blackIndex()).height;
      if (width != Board.boardWidth || height != Board.boardHeight) {
        // An online room is only left once the game has started.
        Lizzie.board.reopenForOnline(width, height, false);
      }
    }

    GameInfo boardGameInfo = Lizzie.board.getHistory().getGameInfo();
    boardGameInfo.setKomiNoMenu(engineGame.komi());
    boardGameInfo.setHandicap(0);
    if (startList == null && engineGame.handicap() >= 2) {
      Lizzie.board.setupFixedHandicap(engineGame.handicap());
    }
    return startList;
  }

  private String formateSaveString(String filename) {
    filename = filename.replaceAll("[/\\\\:*?|]", ".");
    filename = filename.replaceAll("[\"<>]", "'");
    return filename;
  }

  Path engineGameOutputDirectory() {
    return Path.of("EngineGames").toAbsolutePath().normalize();
  }

  public boolean hasPendingEngineGameSave() {
    return pendingEngineGameSave != null;
  }

  /**
   * Retries captured files, sharing an in-flight attempt. The future includes save-state publication
   * on the EDT, but not engine retirement; only the successor must wait for both.
   * Callers observe this future; Stop cancels the successor, never the accepted file write.
   */
  public CompletableFuture<Boolean> retryEngineGameSave() {
    PendingEngineGameSave save = pendingEngineGameSave;
    if (save == null) return CompletableFuture.completedFuture(true);
    CompletableFuture<Boolean> attempt;
    synchronized (save) {
      if (save.attempt != null && (!save.attempt.isDone() || save.saved)) return save.attempt;
      attempt = new CompletableFuture<>();
      save.attempt = attempt;
    }
    try {
      // Freeze before the terminal caller retires its owner and permits later board mutations.
      // Only a failed capture may retry from this exact completed history; rendering and writes
      // reuse the detached snapshot, with successful SGF text retained across disk failures.
      if (save.required && save.sgf == null) {
        save.sgf = SGFParser.captureSaveSnapshot(save.board, save.history, false);
      }
    } catch (IOException | RuntimeException failure) {
      finishEngineGameSaveOnEdt(save, attempt,
          new CompletedEngineGameFiles.Result(save.sgfPath, save.summaryPath, save.lastTarget, failure));
      return attempt;
    }
    Runnable submit = () -> submitEngineGameSave(save, attempt);
    if (SwingUtilities.isEventDispatchThread()) submit.run();
    else SwingUtilities.invokeLater(submit);
    return attempt;
  }

  private void submitEngineGameSave(PendingEngineGameSave save, CompletableFuture<Boolean> attempt) {
    if (save.required && save.saveImage && !save.imageCaptured) {
      save.imageCaptured = true;
      try {
        if (save.ownsCurrentHistory() && Lizzie.frame != null) {
          save.image = Lizzie.frame.captureEngineGameGraphImage();
        }
      } catch (RuntimeException failure) {
        ENGINE_LOG.warn("Engine-game graph image could not be captured", failure);
      }
    }
    CompletedEngineGameFiles.Request request =
        new CompletedEngineGameFiles.Request(
            save.directory, save.stopClaim.plan.batch() ? save.batchName : "",
            save.stopClaim.plan.batch() ? save.batchTimestamp : "", save.sgfName, save.sgf,
            save.summaryName, save.summaryText, save.sgfPath, save.summaryPath, save.image,
            save.diagnosticVisibility);
    if (!request.hasWrites()) {
      finishEngineGameSaveOnEdt(save, attempt,
          new CompletedEngineGameFiles.Result(save.sgfPath, save.summaryPath, save.lastTarget, null));
      return;
    }
    try {
      CompletedEngineGameFiles.Writer writer = engineGameSaveWriter();
      CompletableFuture.supplyAsync(
              () -> CompletedEngineGameFiles.write(request, writer), engineGameSaveExecutor())
          .whenComplete((result, failure) -> finishEngineGameSaveOnEdt(save, attempt,
              failure == null ? result : new CompletedEngineGameFiles.Result(
                  request.savedSgf(), request.savedSummary(), request.directory(),
                  new IOException("Engine-game save worker failed", failure))));
    } catch (RuntimeException rejected) {
      finishEngineGameSaveOnEdt(save, attempt,
          new CompletedEngineGameFiles.Result(save.sgfPath, save.summaryPath, save.lastTarget, rejected));
    }
  }

  Executor engineGameSaveExecutor() {
    return CompletedEngineGameFiles.WORKER;
  }

  CompletedEngineGameFiles.Writer engineGameSaveWriter() {
    return CompletedEngineGameFiles.ATOMIC_WRITER;
  }

  private void finishEngineGameSaveOnEdt(
      PendingEngineGameSave save, CompletableFuture<Boolean> attempt,
      CompletedEngineGameFiles.Result result) {
    Runnable finish = () -> {
      try {
        save.sgfPath = result.sgf();
        save.summaryPath = result.summary();
        save.lastTarget = result.lastTarget();
        if (save.sgfPath != null) save.image = null;
        if (result.failure() != null) {
          if (save.ownsCurrentProduct()) save.module.onSaveFailed(save.stopClaim.transaction);
          presentEngineGameSaveFailure(save, result.failure());
          attempt.complete(false);
        } else {
          save.saved = true;
          if (save.ownsCurrentProduct()) save.module.onSaveSucceeded(save.stopClaim.transaction);
          completeEngineGameSaveAfterRetirement(save);
          attempt.complete(true);
        }
      } catch (RuntimeException failure) {
        attempt.completeExceptionally(failure);
      }
    };
    if (SwingUtilities.isEventDispatchThread()) finish.run();
    else SwingUtilities.invokeLater(finish);
  }

  private void presentEngineGameSaveFailure(PendingEngineGameSave save, Exception failure) {
    Runnable present =
        () -> {
          if (pendingEngineGameSave != save || save.saved) return;
          if (save.ownsCurrentHistory() && Lizzie.frame != null) {
            Lizzie.frame.addInput(true);
            Leelaz mover = Lizzie.leelaz;
            changeEngIcoForEndPk();
            // The other engine was not told the move that ended the game.
            if (Lizzie.leelaz != mover) save.board.engineLacksTheBoard(save.history);
          }
          save.board.sendEndedEngineGame(save.history);
          save.diagnosticVisibility.logFailure(
              ENGINE_LOG, "Completed engine game could not be saved", save.lastTarget, failure);
          showEngineGameSaveFailure(save.lastTarget, failure);
        };
    if (SwingUtilities.isEventDispatchThread()) present.run();
    else SwingUtilities.invokeLater(present);
  }

  void showEngineGameSaveFailure(Path target, Exception failure) {
    Utils.showMsgNoModal(
        resourceBundle.getString("EngineGameInfo.saveFailedDetail")
            + "\n" + target + "\n" + failure.getLocalizedMessage());
  }

  void showEngineGameSaveSuccess(String message) {
    Utils.showMsgNoModal(message);
  }

  private void completeEngineGameSaveAfterRetirement(PendingEngineGameSave save) {
    if (!save.continuationScheduled.compareAndSet(false, true)) return;
    // Saving must not compete with catalog refresh for the owner's single cleanup continuation.
    save.stopClaim.transaction.retirementCompleted.thenRun(
        () -> SwingUtilities.invokeLater(() -> finishSavedEngineGame(save)));
  }

  private void finishSavedEngineGame(PendingEngineGameSave save) {
    EngineGameInactiveUiToken finishedGameUi = inactiveUiToken(save.stopClaim);
    ENGINE_GAME_UI_MUTATION_LOCK.lock();
    try {
      if (pendingEngineGameSave != save || !save.saved) return;
      pendingEngineGameSave = null;
      if (Lizzie.engineManager != this || !save.ownsCurrentProduct()) return;
      if (!save.ownsCurrentHistory()) save.module.stop();
    } finally {
      ENGINE_GAME_UI_MUTATION_LOCK.unlock();
    }

    // Owner admission acquires the analysis-output lock before the UI lock. Do not invert that
    // order by retaining the UI lock while starting a successor.
    boolean continued;
    try {
      continued = save.module.onOwnerRetired(save.stopClaim.transaction);
    } finally {
      EngineGameParameterSession.restoreIfBatchEnded(save.stopClaim.transaction, true);
    }
    if (!continued) {
      restoreUiAfterEngineGameStartAbort(finishedGameUi, null);
      save.board.sendEndedEngineGame(save.history);
      return;
    }

    ENGINE_GAME_UI_MUTATION_LOCK.lock();
    try {
      if (Lizzie.engineManager != this
          || Lizzie.engineGame != save.module
          || !(save.module.current() instanceof EngineGameSnapshot.Idle)) return;
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameInactiveUiTokenLocked(finishedGameUi)) return;
      }
      if (save.ownsCurrentHistory()) {
        LizzieFrame.toolbar.enableDisabelForEngineGame(true);
        Lizzie.board.clearBestMovesAfter(Lizzie.board.getHistory().getStart());
        Lizzie.frame.addInput(true);
        changeEngIcoForEndPk();
      }
      // The next game of a match would have brought its own board.
      save.board.sendEndedEngineGame(save.history);
      String message = save.completionMessage;
      if (save.sgfPath != null) {
        message += "," + resourceBundle.getString("EngineGameInfo.engineGameEndHintKifuPos")
            + save.sgfPath;
      }
      if (save.summaryPath != null) message += "\n" + save.summaryPath;
      showEngineGameSaveSuccess(message);
    } finally {
      ENGINE_GAME_UI_MUTATION_LOCK.unlock();
    }
  }

  private String engineGameCompletionMessage(
      EngineGamePlan plan, int resignIndex, BatchSummary summary) {
    if (plan.batch()) {
      String other = "";
      if (summary.doublePassGames() > 0) {
        other = resourceBundle.getString("EngineGameInfo.doublePassGame") + summary.doublePassGames();
      }
      if (summary.maxMoveGames() > 0) {
        other += (other.isEmpty() ? "" : " ")
            + resourceBundle.getString("EngineGameInfo.outOfMoveGame") + summary.maxMoveGames();
      }
      return resourceBundle.getString("EngineGameInfo.batchGameEndAndScore")
          + engineList.get(plan.firstIndex()).oriEnginename + "   "
          + summary.firstWins() + ":" + summary.secondWins() + "   "
          + engineList.get(plan.secondIndex()).oriEnginename
          + (other.isEmpty() ? "" : " ") + other;
    }
    String message = resourceBundle.getString("EngineGameInfo.gameFinished");
    Leelaz resigning = exactCatalogEngine(resignIndex);
    if (resigning != null && resigning.outOfMoveNum) {
      return message + resourceBundle.getString("EngineGameInfo.finishedByMoves");
    }
    if (resigning != null && resigning.doublePass) {
      return message + resourceBundle.getString("EngineGameInfo.finishedByDoublePass");
    }
    boolean blackResigned = resignIndex == plan.blackIndex();
    return message + resourceBundle.getString(blackResigned ? "GameInfoDialog.white" : "GameInfoDialog.black")
        + "(" + engineList.get(blackResigned ? plan.whiteIndex() : plan.blackIndex()).oriEnginename
        + ")" + resourceBundle.getString("EngineGameInfo.finishedWin");
  }

  private String engineGameSgfName(PendingEngineGameSave save, int resignIndex) {
    EngineGamePlan plan = save.stopClaim.plan;
    String sf = save.timestamp;

    String df = "";
    if (plan.batch()) {
      df =
          plan.gameOrdinal()
              + (Lizzie.config.chkPkStartNum ? (Lizzie.config.pkStartNum - 1) : 0)
              + "_"
              + (Lizzie.config.chkEngineSgfStart
                  ? resourceBundle.getString("EngineGameInfo.openingSGFindex")
                      + LizzieFrame.toolbar.currentEnginePkSgfNum
                      + "_"
                  : "");
    }
    df =
        df
            + resourceBundle.getString("Leelaz.black")
            + "("
            + Lizzie.engineManager.engineList.get(plan.blackIndex()).currentEnginename
            + ")"
            + "_vs_"
            + resourceBundle.getString("Leelaz.white")
            + "("
            + engineList.get(plan.whiteIndex()).currentEnginename
            + ")";
    // 添加结果
    if (engineList.get(resignIndex).doublePass) {
      df += resourceBundle.getString("EngineManager.doublePassFileName"); // "_双pass对局";
    } else if (save.history.getMoveNumber() > plan.resolvedMaxMoves()) {
      df += resourceBundle.getString("EngineManager.outOfMoveFileName"); // "_超手数对局";
    } else {
      if (resignIndex == plan.whiteIndex()) {
        GameInfo gameInfo = save.history.getGameInfo();
        String result = resourceBundle.getString("Leelaz.blackWin");
        if (save.ownsCurrentHistory()) gameInfo.setResult(result);
        else gameInfo.setResultNoUI(result);
        df =
            df
                + "_"
                + resourceBundle.getString("Leelaz.black")
                + "("
                + engineList.get(plan.blackIndex()).currentEnginename
                + ")"
                + resourceBundle.getString("Leelaz.win");
      } else {
        GameInfo gameInfo = save.history.getGameInfo();
        String result = resourceBundle.getString("Leelaz.whiteWin");
        if (save.ownsCurrentHistory()) gameInfo.setResult(result);
        else gameInfo.setResultNoUI(result);
        df =
            df
                + "_"
                + resourceBundle.getString("Leelaz.white")
                + "("
                + engineList.get(plan.whiteIndex()).currentEnginename
                + ")"
                + resourceBundle.getString("Leelaz.win");
      }
    }
    df = df + "_" + sf;
    // 增加如果已命名,则保存在命名的文件夹下
    return formateSaveString(df) + ".sgf";

  }

  private String captureEngineGameSummary(
      EngineGameOwnerTransaction saveTxn, BatchSummary summary) {
    EngineGamePlan plan = saveTxn.plan;
    String settingAll = saveTxn.settingAll;
    String settingB = saveTxn.settingFirst;
    String settingW = saveTxn.settingSecond;
    String resultB = saveTxn.resultFirst;
    String resultW = saveTxn.resultSecond;
    String resultOther = saveTxn.resultOther;
    double games = summary == null ? 0.0 : summary.gameOrdinal();
    int firstWins = summary == null ? 0 : summary.firstWins();
    int secondWins = summary == null ? 0 : summary.secondWins();
    StringBuilder writer = new StringBuilder();
    double wr =
        (firstWins + secondWins) == 0
            ? 0.0
            : (double) firstWins / (double) (firstWins + secondWins);

    double elo = Math.log10(1.0 / wr - 1.0) * 400;
    double zxwr = (wr + 1.0 / (2.0 * games)) / (1.0 + 1.0 / games);
    double zxwrc =
        1.0
            * Math.sqrt(wr * (1.0 - wr) / games + 1.0 / ((2.0 * games) * (2.0 * games)))
            / (1.0 + 1.0 / games);
    double zxwr2 = (wr + 4.0 / (2.0 * games)) / (1.0 + 4.0 / games);
    double zxwrc2 =
        2.0
            * Math.sqrt(wr * (1.0 - wr) / games + 4.0 / ((2.0 * games) * (2.0 * games)))
            / (1.0 + 4.0 / games);
    double zxwr3 = (wr + 9.0 / (2.0 * games)) / (1.0 + 9.0 / games);
    double zxwrc3 =
        3.0
            * Math.sqrt(wr * (1.0 - wr) / games + 9.0 / ((2.0 * games) * (2.0 * games)))
            / (1.0 + 9.0 / games);
    double elo2 = Math.log10(1.0 / ((zxwr2 > 0.5 ? zxwr2 + zxwrc2 : zxwr2 - zxwrc2)) - 1.0) * 400;

    writer.append(
        settingAll
            + resourceBundle.getString("EngineGameInfo.backgroundPonder")
            + (Lizzie.config.enginePkPonder
                ? resourceBundle.getString("EngineGameInfo.yes")
                : resourceBundle.getString("EngineGameInfo.no")));
    writer.append("\r\n");
    writer.append("\r\n");
    writer.append(settingB);
    writer.append("\r\n");
    writer.append("\r\n");
    writer.append(settingW);
    writer.append("\r\n");
    writer.append("\r\n");
    writer.append(
        resourceBundle.getString("EngineGameInfo.totalGameResults")
            + (int) games
            + resourceBundle.getString("EngineGameInfo.gameScore")
            + firstWins
            + ":"
            + secondWins
            + resourceBundle.getString("EngineGameInfo.gameWinrate")
            + String.format(Locale.ENGLISH, "%.2f", wr * 100)
            + "%");
    writer.append("\r\n");
    writer.append("\r\n");
    writer.append(resultB);
    writer.append("\r\n");
    writer.append(resultW);
    writer.append("\r\n");
    writer.append("\r\n");
    writer.append(resourceBundle.getString("EngineGameInfo.timeVisitsTips"));
    writer.append("\r\n");
    writer.append("\r\n");
    writer.append(resultOther);
    writer.append("\r\n");
    writer.append("\r\n");
    if (firstWins == 0)
      writer.append(
          resourceBundle.getString("EngineGameInfo.secondEngineElo")
              + resourceBundle.getString("EngineGameInfo.elo100Wr"));
    else {
      writer.append(
          resourceBundle.getString("EngineGameInfo.secondEngineElo")
              + (elo > 0 ? "+" : "")
              + String.format(Locale.ENGLISH, "%.2f", elo)
              + " ± "
              + (zxwr2 + zxwrc2 < 1 && zxwr2 + zxwrc2 > 0
                  ? String.format(Locale.ENGLISH, "%.2f", Math.abs(elo2 - elo))
                  : ""));
      if (games < 50)
        writer.append("?(" + resourceBundle.getString("EngineGameInfo.notEnoughGames") + ")");
    }
    writer.append("\r\n");
    writer.append(
        resourceBundle.getString("EngineGameInfo.oneStdev")
            + String.format(Locale.ENGLISH, "%.2f", zxwr * 100)
            + "% ± "
            + String.format(Locale.ENGLISH, "%.2f", zxwrc * 100)
            + "%");
    writer.append("\r\n");
    writer.append(
        resourceBundle.getString("EngineGameInfo.twoStdev")
            + String.format(Locale.ENGLISH, "%.2f", zxwr2 * 100)
            + "% ± "
            + String.format(Locale.ENGLISH, "%.2f", zxwrc2 * 100)
            + "%");
    writer.append("\r\n");
    writer.append(
        resourceBundle.getString("EngineGameInfo.threeStdev")
            + String.format(Locale.ENGLISH, "%.2f", zxwr3 * 100)
            + "% ± "
            + String.format(Locale.ENGLISH, "%.2f", zxwrc3 * 100)
            + "%");
    writer.append("\r\n");

    Lizzie.frame.hasEnginePkTitile = true;
    Lizzie.frame.enginePkTitile =
        firstWins
            + ":"
            + secondWins
            + " "
            + engineList.get(plan == null ? 0 : plan.firstIndex()).oriEnginename
            + " VS "
            + engineList.get(plan == null ? 1 : plan.secondIndex()).oriEnginename
            + resourceBundle.getString("EngineGameInfo.titleWinRate")
            + String.format(Locale.ENGLISH, "%.1f", wr * 100)
            + "%"
            + " 2σ "
            + String.format(Locale.ENGLISH, "%.2f", zxwr2 * 100)
            + "%±"
            + String.format(Locale.ENGLISH, "%.2f", zxwrc2 * 100)
            + "%";

    if (Lizzie.config.chkEngineSgfStart) {
      writer.append("\r\n");
      writer.append(
          resourceBundle.getString("EngineGameInfo.sgfStartNumber")
              + Lizzie.frame.enginePKSgfString.size());
      writer.append("\r\n");
      for (SgfWinLossList wl : Lizzie.frame.enginePkSgfWinLoss) {
        writer.append(
            resourceBundle.getString("EngineGameInfo.sgfStartOpen")
                + (Lizzie.config.isChinese ? "" : " ")
                + wl.SgfNumber
                + ":\n"
                + resourceBundle.getString("EngineGameInfo.engine1")
                + ": "
                + resourceBundle.getString("EngineGameInfo.allWins")
                + wl.engineOneWins
                + resourceBundle.getString("EngineGameInfo.sgfStartBlackWin")
                + wl.engineOneWinsAsBlack
                + resourceBundle.getString("EngineGameInfo.sgfStartWhiteWin")
                + wl.engineOneWinsAsWhite
                + "   "
                + resourceBundle.getString("EngineGameInfo.engine2")
                + ": "
                + resourceBundle.getString("EngineGameInfo.allWins")
                + wl.engineTwoWins
                + resourceBundle.getString("EngineGameInfo.sgfStartBlackWin")
                + wl.engineTwoWinsAsBlack
                + resourceBundle.getString("EngineGameInfo.sgfStartWhiteWin")
                + wl.engineTwoWinsAsWhite);
        writer.append("\r\n");
      }
    }
    return writer.toString();
  }

  public void stopEngineGame(int resgnEngineIndex, boolean mannul) {
    finishClaimedEngineGameStop(invalidateEngineGameTransaction(), resgnEngineIndex, mannul);
  }

  /**
   * Stops exactly the supplied game transaction. A delayed parser callback must never fall back to
   * the public "stop whichever game is current" operation after a successor has been admitted.
   */
  public static boolean stopEngineGameIfCurrent(
      Object ownerToken, int resignEngineIndex, boolean manual) {
    if (!(ownerToken instanceof EngineGameOwnerTransaction transaction)) {
      return false;
    }
    return stopEngineGameIfCurrent(transaction, resignEngineIndex, manual);
  }

  static boolean stopEngineGameIfCurrent(
      EngineGameOwnerTransaction transaction, int resignEngineIndex, boolean manual) {
    if (transaction == null || transaction.manager == null) {
      return false;
    }
    if (!claimTerminalEngineGameTransaction(
        transaction, EngineGamePhase.CANCELLED, null, true)) {
      return false;
    }
    EngineGameStopClaim stopClaim;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      stopClaim =
          new EngineGameStopClaim(
              transaction,
              transaction.plan,
              transaction.gameWasActiveBeforeTerminal,
              transaction.gameWasStartingBeforeTerminal,
              transaction.inactiveEpoch);
    }
    transaction.manager.finishClaimedEngineGameStop(
        stopClaim, resignEngineIndex, manual);
    return true;
  }

  private void finishClaimedEngineGameStop(
      EngineGameStopClaim stopClaim, int resgnEngineIndex, boolean mannul) {
    EngineGamePlan plan = stopClaim.plan;
    EngineGameOwnerTransaction stoppedTransaction = stopClaim.transaction;
    BatchSummary summary =
        Lizzie.engineGame == null ? null : Lizzie.engineGame.lastSummary();
    int firstWins = summary == null ? 0 : summary.firstWins();
    int secondWins = summary == null ? 0 : summary.secondWins();
    int firstWinAsBlack = summary == null ? 0 : summary.firstWinAsBlack();
    int firstWinAsWhite = summary == null ? 0 : summary.firstWinAsWhite();
    int secondWinAsBlack = summary == null ? 0 : summary.secondWinAsBlack();
    int secondWinAsWhite = summary == null ? 0 : summary.secondWinAsWhite();
    int doublePassGames = summary == null ? 0 : summary.doublePassGames();
    int maxMoveGames = summary == null ? 0 : summary.maxMoveGames();
    long firstTotalTimeMs = summary == null ? 0L : summary.firstTotalTimeMs();
    long secondTotalTimeMs = summary == null ? 0L : summary.secondTotalTimeMs();
    long firstTotalVisits = summary == null ? 0L : summary.firstTotalVisits();
    long secondTotalVisits = summary == null ? 0L : summary.secondTotalVisits();
    boolean restoreOnFailure = false;
    try {
      if (stoppedTransaction == null && !stopClaim.wasActive && !stopClaim.wasStarting) {
        return;
      }
      // Retirement has already cleared the legacy game booleans. Pass the terminal owner's exact
      // captured state to the parser instead of temporarily republishing a global saving flag.
      EngineGameTransaction.CompletedPosition completed =
          stoppedTransaction == null || stoppedTransaction.product == null
              ? null : stoppedTransaction.product.completedPosition();
      if (completed == null
          || (Lizzie.board == completed.board()
              && completed.board().getHistory() == completed.history()
              && completed.board().getContextRevision() == completed.revision())) {
        appendEngineGameStopComment(stopClaim.wasActive);
      }
      if (!stopClaim.wasActive) {
        if (stoppedTransaction != null) {
          if (!mannul
              && Lizzie.engineGame != null
              && stoppedTransaction.product != null
              && stoppedTransaction.product.alreadyCompleted()) {
            scheduleProductSuccessorAfterRetirement(stoppedTransaction, stopClaim);
          } else {
            finishEngineGameTransactionRetirement(stoppedTransaction, true);
          }
        } else {
          restoreUiAfterEngineGameStartAbort(inactiveUiToken(stopClaim), null);
        }
        return;
      }

      stopCountDown();
      LizzieFrame.menu.toggleDoubleMenuGameStatus();
      Lizzie.frame.hasEnginePkTitile = true;
      Lizzie.frame.enginePkTitile = "";
      if (mannul) {
        markEngineGameParticipantsStopped(stoppedTransaction, plan);
        changeEngIcoForEndPk();
        LizzieFrame.toolbar.enableDisabelForEngineGame(true);
        Lizzie.frame.addInput(true);
        if (plan != null && plan.batch() && plan.gameOrdinal() > 1) {
          File file = new File("");
          String courseFile = "";
          try {
            courseFile = file.getCanonicalPath();
          } catch (IOException e) {
            e.printStackTrace();
          }
          String passandMove = "";
          if (doublePassGames > 0)
            passandMove =
                resourceBundle.getString("EngineGameInfo.doublePassGame") + doublePassGames;
          if (maxMoveGames > 0)
            passandMove +=
                (passandMove.equals("") ? "" : " ")
                    + resourceBundle.getString("EngineGameInfo.outOfMoveGame")
                    + maxMoveGames;
          Utils.showMsgNoModal(
              (resourceBundle.getString("EngineGameInfo.batchGameEndAndScore")
                  + engineList.get(plan.firstIndex()).oriEnginename
                  + "   "
                  + firstWins
                  + ":"
                  + secondWins
                  + "   "
                  + engineList.get(plan.secondIndex()).oriEnginename
                  + (passandMove.equals("") ? "" : " ")
                  + passandMove
                  + ","
                  + resourceBundle.getString("EngineGameInfo.engineGameEndHintKifuPos")
                  + courseFile
                  + File.separator
                  + "EngineGames"));
        }
        return;
      }
      SGFParser.appendGameTimeAndPlayouts(
          completed == null ? Lizzie.board.getHistory() : completed.history());
      if (plan != null && plan.batch() && stoppedTransaction != null) {
        stoppedTransaction.resultFirst =
            resourceBundle.getString("EngineGameInfo.engine1")
                + "("
                + engineList.get(plan.firstIndex()).oriEnginename
                + "):\n"
                + resourceBundle.getString("EngineGameInfo.allWins")
                + ": "
                + firstWins;
        stoppedTransaction.resultFirst +=
            " "
                + resourceBundle.getString("EngineGameInfo.sgfStartBlackWin")
                + ": "
                + firstWinAsBlack
                + " "
                + resourceBundle.getString("EngineGameInfo.sgfStartWhiteWin")
                + ": "
                + firstWinAsWhite;
        stoppedTransaction.resultFirst +=
            resourceBundle.getString("EngineGameInfo.totalTime")
                + firstTotalTimeMs / (float) 1000
                + resourceBundle.getString("SGFParse.seconds");
        stoppedTransaction.resultFirst +=
            resourceBundle.getString("EngineGameInfo.result.totalVisits") + firstTotalVisits;

        stoppedTransaction.resultSecond =
            resourceBundle.getString("EngineGameInfo.engine2")
                + "("
                + engineList.get(plan.secondIndex()).oriEnginename
                + "):\n"
                + resourceBundle.getString("EngineGameInfo.allWins")
                + ": "
                + secondWins;
        stoppedTransaction.resultSecond +=
            " "
                + resourceBundle.getString("EngineGameInfo.sgfStartBlackWin")
                + ": "
                + secondWinAsBlack
                + " "
                + resourceBundle.getString("EngineGameInfo.sgfStartWhiteWin")
                + ": "
                + secondWinAsWhite;
        stoppedTransaction.resultSecond +=
            resourceBundle.getString("EngineGameInfo.totalTime")
                + secondTotalTimeMs / (float) 1000
                + resourceBundle.getString("SGFParse.seconds");
        stoppedTransaction.resultSecond +=
            resourceBundle.getString("EngineGameInfo.result.totalVisits") + secondTotalVisits;

        stoppedTransaction.resultOther =
            resourceBundle.getString("EngineGameInfo.doublePassGame") + doublePassGames;
        stoppedTransaction.resultOther +=
            " " + resourceBundle.getString("EngineGameInfo.outOfMoveGame") + maxMoveGames;
        stoppedTransaction.settingAll = formatEngineGameSettingAll(plan);
      }

      if (stoppedTransaction == null || plan == null) return;
      PendingEngineGameSave save =
          new PendingEngineGameSave(this, stopClaim, resgnEngineIndex, summary);
      pendingEngineGameSave = save;
      markEngineGameParticipantsStopped(stoppedTransaction, plan);
      retryEngineGameSave();
    } catch (RuntimeException | Error stopFailure) {
      restoreOnFailure = true;
      if (stoppedTransaction != null) {
        stoppedTransaction.terminalFailure = stopFailure;
      }
      throw stopFailure;
    } finally {
      if (stoppedTransaction != null) {
        if (mannul && stopClaim.wasActive && plan != null && plan.genmove()
            && stoppedTransaction.gameHadUnfinishedWork) {
          Leelaz target = Lizzie.leelaz;
          Board board = Lizzie.board;
          Object incarnation =
              target == stoppedTransaction.blackEngine
                  ? stoppedTransaction.blackIncarnation
                  : target == stoppedTransaction.whiteEngine
                      ? stoppedTransaction.whiteIncarnation
                      : null;
          if (target != null && incarnation != null) {
            stoppedTransaction.foregroundHandback =
                () -> restoreStoppedEngineGameForeground(stoppedTransaction, target, incarnation, board);
          }
        }
        finishEngineGameTransactionRetirement(stoppedTransaction, restoreOnFailure);
      }
    }
  }

  /** Test seam for verifying that PK comment routing is frozen before transaction retirement. */
  protected void appendEngineGameStopComment(boolean forceEngineGame) {
    SGFParser.appendComment(forceEngineGame);
  }

  private void markEngineGameParticipantsStopped(
      EngineGameOwnerTransaction transaction, EngineGamePlan plan) {
    Leelaz blackEngine =
        transaction != null
            ? transaction.blackEngine
            : exactCatalogEngine(plan == null ? -1 : plan.blackIndex());
    Leelaz whiteEngine =
        transaction != null
            ? transaction.whiteEngine
            : exactCatalogEngine(plan == null ? -1 : plan.whiteIndex());
    if (blackEngine != null) {
      blackEngine.played = false;
    }
    if (whiteEngine != null) {
      whiteEngine.played = false;
    }
  }

  private Leelaz exactCatalogEngine(int index) {
    List<Leelaz> catalog = engineList;
    return catalog != null && index >= 0 && index < catalog.size() ? catalog.get(index) : null;
  }

  public void startNewEngineGame(boolean firstTime) {
    EngineGamePlan plan;
    long expectedInactiveEpoch;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      plan = activeEngineGameTransaction != null ? activeEngineGameTransaction.plan : null;
      expectedInactiveEpoch = engineGameTransactionSequence;
    }
    if (plan == null && Lizzie.engineGame != null) {
      plan = Lizzie.engineGame.firstPlan();
    }
    startNewEngineGame(firstTime, plan, expectedInactiveEpoch, null);
  }

  private EngineGameOwnerTransaction startNewEngineGame(
      boolean firstTime,
      EngineGamePlan gameAtStart,
      Long expectedInactiveEpoch,
      EngineGameModule productModule) {
    if (rejectForegroundEngineStartDuringSetup(true)) return null;
    EngineGameOwnerTransaction gameTransaction;
    Leelaz currentForegroundEngine = Lizzie.leelaz;
    long currentForegroundGeneration =
        Lizzie.capturePrimaryEngineGeneration(currentForegroundEngine);
    if (currentForegroundGeneration < 0L) {
      return null;
    }
    if (currentForegroundEngine != null) {
      // Drop delayed exclusive-task dialogs from the previous game's retirement/restore before any
      // start work that might flush the EDT. A later occupancy failure still shows a fresh prompt.
      currentForegroundEngine.bumpExclusiveOccupancyPromptGeneration();
      // Preserve the legacy, user-visible stop-ponder intent even when the lifecycle admission is
      // rejected. This happens before transaction publication, so a throwing override cannot
      // strand PREPARING state or a lifecycle lease.
      currentForegroundEngine.notPondering();
      if (!currentForegroundEngine.beginExclusiveGtpLifecycleTransition()) {
        refuseWhileEngineInUse();
        return null;
      }
      Object retainedForegroundLifecycleOwner = Thread.currentThread();
      gameTransaction =
          beginEngineGameTransactionUnderForegroundLease(
              currentForegroundEngine,
              currentForegroundGeneration,
              retainedForegroundLifecycleOwner,
              gameAtStart,
              expectedInactiveEpoch,
              productModule);
    } else {
      gameTransaction =
          beginEngineGameTransaction(
              this,
              gameAtStart,
              expectedInactiveEpoch,
              productModule,
              currentForegroundEngine,
              currentForegroundGeneration,
              null);
    }
    if (gameTransaction == null) {
      return null;
    }
    EngineGameOperationLease startupLease = claimEngineGameOperation(gameTransaction);
    if (startupLease == null) {
      return null;
    }
    Thread startupThread = Thread.currentThread();
    gameTransaction.workers.add(startupThread);
    try {
      startEngineGameDeadlineWatcher(gameTransaction);
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameTransactionLocked(gameTransaction)
            || gameTransaction.phase != EngineGamePhase.PREPARING) {
          return null;
      }
      }
      if (currentForegroundEngine != null) {
        currentForegroundEngine.notPondering();
        if (!startupLease.isCurrent()) {
          return null;
        }
      }

      if (firstTime) {
        prepareAcceptedEngineGameStart(gameTransaction);
        if (!startupLease.isCurrent()) {
          return null;
        }
      } else if (gameAtStart != null && gameAtStart.genmove()) {
        // Batch games receive fresh private clock state. A late memory-only tick from the retiring
        // game can therefore never debit its successor's clock object.
        prepareEngineGameCountDowns(gameTransaction);
        if (!startupLease.isCurrent()) {
          return null;
        }
      }


    Lizzie.frame.setResult("");
    if (!startupLease.isCurrent()) {
      return null;
    }
    if (firstTime) {
        if (!killOtherEnginesForTransaction(gameTransaction)) {
          return null;
        }
        if (currentForegroundEngine != null) {
          currentForegroundEngine.notPondering();
          if (!startupLease.isCurrent()) {
            return null;
          }
        }
        if (gameAtStart != null
            && (currentEngineNo == gameAtStart.blackIndex()
                || currentEngineNo == gameAtStart.whiteIndex())) {
          if (currentForegroundEngine != null) {
            currentForegroundEngine.nameCmd();
            if (!startupLease.isCurrent()) {
              return null;
            }
            currentForegroundEngine.clearBestMoves();
          }
      } else {
          if (!isEmpty && currentForegroundEngine != null) {
          try {
              currentForegroundEngine.normalQuit();
              if (!startupLease.isCurrent()) {
                return null;
              }
          } catch (Exception ex) {
          }
        }
      }
    }
      EngineGameParameterSession parameters = engineGameParameterSession;
      if (gameAtStart != null && !gameAtStart.genmove()) {
      // 分析模式对战
        ArrayList<Movelist> startList = prepareEngineGameBoard(firstTime, true, gameAtStart);
      if (!startupLease.isCurrent()) {
        return null;
      }
      if (!firstTime) {
          if (!runEngineGameIoStep(gameTransaction, gameTransaction.blackEngine::notPondering)) {
            return null;
          }
          if (!runEngineGameIoStep(gameTransaction, gameTransaction.blackEngine::clear)) {
            return null;
          }
          if (!runEngineGameIoStep(gameTransaction, gameTransaction.whiteEngine::notPondering)) {
            return null;
          }
          if (!runEngineGameIoStep(gameTransaction, gameTransaction.whiteEngine::clear)) {
            return null;
          }
      }
      PkEngineSynchronization blackSynchronization =
            startEngineForPkSynchronization(
                gameTransaction, gameTransaction.blackIndex, gameTransaction.blackEngine);
      if (!startupLease.isCurrent()) return null;
      PkEngineSynchronization whiteSynchronization =
            startEngineForPkSynchronization(
                gameTransaction, gameTransaction.whiteIndex, gameTransaction.whiteEngine);
      if (!startupLease.isCurrent()) return null;
      if (abortStartIfPkOccupancyRejected(
          gameTransaction, blackSynchronization, whiteSynchronization)) {
        return null;
      }
      Runnable runnable =
          new Runnable() {
            public void run() {
              if (!finishPkEngineSynchronizations(
                    gameTransaction, blackSynchronization, whiteSynchronization)) {
                return;
              }
              if (!awaitParametersOfEarlierGames(gameTransaction, parameters)) return;
              if (startList != null) {
                try {
                  Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failEngineGameTransaction(
                        gameTransaction,
                        new IllegalStateException(
                            "Engine-game analysis startup was interrupted", e));
                    return;
                }
              }
                Leelaz blackEngine = gameTransaction.blackEngine;
                Leelaz whiteEngine = gameTransaction.whiteEngine;
                if (Lizzie.config.autoLoadLzsaiEngineVisits) {
                  if (!runEngineGameIoStep(
                      gameTransaction,
                      () -> blackEngine.sendCommand("lz-setoption name Visits value 1000000000"))) {
                    return;
                  }
                  if (!runEngineGameIoStep(
                      gameTransaction,
                      () -> whiteEngine.sendCommand("lz-setoption name Visits value 1000000000"))) {
                    return;
                  }
                }
                if (!runEngineGameIoStep(
                    gameTransaction, blackEngine::clearCacheIfSupported)) {
                  return;
                }
                if (!runEngineGameIoStep(
                    gameTransaction, whiteEngine::clearCacheIfSupported)) {
                  return;
                }
                if (!runEngineGameIoStep(
                    gameTransaction, () -> prepareMatchRulesForEngineGame(gameTransaction))) {
                  return;
                }
                if (!isCurrentEngineGameTransaction(gameTransaction)) {
                  return;
                }
                Leelaz selectedEngine =
                    Lizzie.board.getHistory().isBlacksTurn() ? blackEngine : whiteEngine;
                int selectedIndex =
                    selectedEngine == blackEngine
                        ? gameTransaction.blackIndex
                        : gameTransaction.whiteIndex;
                int cmdNumberTemp = selectedEngine.commandNumberSnapshot();
                startEngineGameAnalysisCompletionWorkers(
                    gameTransaction,
                    selectedEngine,
                    selectedIndex,
                    cmdNumberTemp,
                    BoardFrame.capture(Lizzie.board),
                    firstTime);
                  }
            };
        if (!dispatchPreparedEngineGameStart(
            gameTransaction, "engine-game-analysis-start", runnable)) return null;
              } else {
        // genmove对战
        if (gameTransaction.blackEngine != null) {
          if (!runEngineGameIoStep(gameTransaction, gameTransaction.blackEngine::clearBestMoves)) {
            return null;
          }
        }
        if (gameTransaction.whiteEngine != null) {
          if (!runEngineGameIoStep(gameTransaction, gameTransaction.whiteEngine::clearBestMoves)) {
            return null;
          }
              }
        ArrayList<Movelist> startList = prepareEngineGameBoard(firstTime, false, gameAtStart);
        if (!startupLease.isCurrent()) return null;
        PkEngineSynchronization blackSynchronization =
            startEngineForPkSynchronization(
                gameTransaction, gameTransaction.blackIndex, gameTransaction.blackEngine);
        if (!startupLease.isCurrent()) return null;
        PkEngineSynchronization whiteSynchronization =
            startEngineForPkSynchronization(
                gameTransaction, gameTransaction.whiteIndex, gameTransaction.whiteEngine);
        if (!startupLease.isCurrent()) return null;
        if (abortStartIfPkOccupancyRejected(
            gameTransaction, blackSynchronization, whiteSynchronization)) {
          return null;
        }
        Runnable runnable =
                  new Runnable() {
                    public void run() {
                if (!finishPkEngineSynchronizations(
                    gameTransaction, blackSynchronization, whiteSynchronization)) {
                  return;
                }
                if (!awaitParametersOfEarlierGames(gameTransaction, parameters)) return;
                if (startList != null) {
                        try {
                    Thread.sleep(1000);
                        } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failEngineGameTransaction(
                        gameTransaction,
                        new IllegalStateException(
                            "Engine-game genmove startup was interrupted", e));
                    return;
                        }
                }
                AtomicBoolean activated = new AtomicBoolean();
                Leelaz blackEngine = gameTransaction.blackEngine;
                Leelaz whiteEngine = gameTransaction.whiteEngine;
                if (!runEngineGameIoStep(gameTransaction, blackEngine::nameCmd)) return;
                if (!runEngineGameIoStep(gameTransaction, blackEngine::notPondering)) return;
                if (!runEngineGameIoStep(gameTransaction, whiteEngine::nameCmd)) return;
                if (!runEngineGameIoStep(gameTransaction, whiteEngine::notPondering)) return;
                if (!runEngineGameIoStep(
                    gameTransaction,
                    () -> applyPlanTime(gameAtStart, blackEngine, gameTransaction.blackIndex))) {
                  return;
                }
                if (!runEngineGameIoStep(
                    gameTransaction,
                    () -> applyPlanTime(gameAtStart, whiteEngine, gameTransaction.whiteIndex))) {
                  return;
                }
                if (firstEngineCountDown != null || secondEngineCountDown != null) {
                  if (!runEngineGameIoStep(
                      gameTransaction,
                      () -> {
                        initializeEngineGameCountDowns(gameTransaction);
                        StartCountDown(gameTransaction);
                      })) {
                    return;
                  }
                }
                if (!runEngineGameIoStep(
                    gameTransaction, blackEngine::clearCacheIfSupported)) return;
                if (!runEngineGameIoStep(
                    gameTransaction, whiteEngine::clearCacheIfSupported)) return;
                if (!isCurrentEngineGameTransaction(gameTransaction)) return;
                Leelaz moverEngine;
                String moverColor;
                Leelaz selectedEngine;
                int selectedIndex;
                if (Lizzie.board.getHistory().isBlacksTurn()) {
                  moverEngine = blackEngine;
                  moverColor = "b";
                  selectedEngine = whiteEngine;
                  selectedIndex = gameTransaction.whiteIndex;
                } else {
                  moverEngine = whiteEngine;
                  moverColor = "w";
                  selectedEngine = blackEngine;
                  selectedIndex = gameTransaction.blackIndex;
                }
                if (!runEngineGameIoStep(
                    gameTransaction, () -> prepareMatchRulesForEngineGame(gameTransaction))) return;
                if (!activateEngineGameTransaction(
                    gameTransaction,
                    selectedEngine,
                    selectedIndex,
                    gameTransaction.blackIncarnation,
                    gameTransaction.whiteIncarnation)) {
                  throw new IllegalStateException(
                      "Engine-game ownership changed before genmove activation");
                }
                AtomicBoolean genmoveAccepted = new AtomicBoolean();
                if (!runEngineGameIoStep(
                    gameTransaction,
                    () ->
                        genmoveAccepted.set(
                            moverEngine.genmoveForPk(moverColor, gameTransaction)))) {
                  return;
                }
                if (!genmoveAccepted.get()) {
                  throw new IllegalStateException(
                      "Engine-game genmove request lost exact transaction ownership");
                }
                activated.set(true);
                if (activated.get()) {
                  publishEngineGameStartedUi(gameTransaction, true, firstTime);
                    }
            }
          };
        if (!dispatchPreparedEngineGameStart(
            gameTransaction, "engine-game-genmove-start", runnable)) return null;
      }
      return gameTransaction;
    } catch (RuntimeException | Error startupFailure) {
      failEngineGameTransaction(gameTransaction, startupFailure);
      throw startupFailure;
    } finally {
      gameTransaction.workers.remove(startupThread);
      startupLease.close();
    }
  }

  /**
   * Waits until the engines have their own parameters back from an earlier batch. That goes on as
   * soon as the engines have the board of this game, and they refuse all other commands meanwhile.
   */
  private boolean awaitParametersOfEarlierGames(
      EngineGameOwnerTransaction transaction, EngineGameParameterSession parameters) {
    try {
      if (parameters != null) {
        parameters.awaitEarlierGames(transaction.isGenmove(), engineGameStartupTimeoutMillis());
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      failEngineGameTransaction(
          transaction,
          new IllegalStateException("Engine-game startup was interrupted", interrupted));
      return false;
    }
    return isCurrentEngineGameTransaction(transaction);
  }

  private boolean dispatchPreparedEngineGameStart(
      EngineGameOwnerTransaction transaction, String workerName, Runnable task) {
    if (System.nanoTime() >= engineGameDeadlineNanos(transaction)) {
      throw new IllegalStateException("Engine-game setup timed out before dispatch");
    }
    if (!transitionEngineGameToDispatched(transaction)) return false;
    captureEngineGameOutputIdentity(transaction);
    fillEngineGameSettingStrings(transaction);
    publishEngineGamePreparingUi(transaction);
    // All synchronous setup is complete. From here the worker owns cancellation; retaining the
    // dispatch caller in workers lets a fast failure interrupt code outside engine-game startup.
    transaction.workers.remove(Thread.currentThread());
    return dispatchEngineGameWorker(transaction, workerName, task);
  }

  private void scheduleProductSuccessorAfterRetirement(
      EngineGameOwnerTransaction stoppedTransaction, EngineGameStopClaim stopClaim) {
    EngineGameInactiveUiToken failedNextGameUi =
        new EngineGameInactiveUiToken(
            this, stopClaim.plan, stopClaim.invalidationEpoch, null);
    runAfterEngineGameTransactionRetirement(
        stoppedTransaction,
        () -> {
          if (Lizzie.engineGame == null || !Lizzie.engineGame.onOwnerRetired(stoppedTransaction)) {
            restoreUiAfterEngineGameStartAbort(failedNextGameUi, null);
          }
          EngineGameParameterSession.restoreIfBatchEnded(stoppedTransaction, true);
        },
        () -> restoreUiAfterEngineGameStartAbort(failedNextGameUi, null));
    finishEngineGameTransactionRetirement(stoppedTransaction, false);
  }

  public static void syncProductBatchSummaryReaders() {
    if (Lizzie.engineGame == null) {
      return;
    }
    projectOpeningStandings(Lizzie.engineGame.lastSummary());
  }

  private static void projectOpeningStandings(BatchSummary summary) {
    if (summary == null) {
      return;
    }
    ArrayList<SgfWinLossList> rows =
        Lizzie.frame != null ? Lizzie.frame.enginePkSgfWinLoss : null;
    if (rows == null) {
      rows = new ArrayList<>();
    }
    for (OpeningStanding standing : summary.openingStandings()) {
      SgfWinLossList row = null;
      for (SgfWinLossList existing : rows) {
        if (existing.SgfNumber == standing.openingIndex()) {
          row = existing;
          break;
        }
      }
      if (row == null) {
        row = new SgfWinLossList();
        row.SgfNumber = standing.openingIndex();
        rows.add(row);
      }
      row.engineOneWins = standing.firstWins();
      row.engineOneWinsAsBlack = standing.firstWinsAsBlack();
      row.engineOneWinsAsWhite = standing.firstWinsAsWhite();
      row.engineTwoWins = standing.secondWins();
      row.engineTwoWinsAsBlack = standing.secondWinsAsBlack();
      row.engineTwoWinsAsWhite = standing.secondWinsAsWhite();
    }
    if (Lizzie.frame != null) {
      Lizzie.frame.enginePkSgfWinLoss = rows;
    }
  }

  private EngineGameOwnerTransaction beginEngineGameTransactionUnderForegroundLease(
      Leelaz foregroundEngine,
      long foregroundGeneration,
      Object retainedForegroundLifecycleOwner,
      EngineGamePlan plan,
      Long expectedInactiveEpoch,
      EngineGameModule productModule) {
    EngineGameOwnerTransaction transaction = null;
    Throwable primaryFailure = null;
    try {
      transaction =
          beginEngineGameTransaction(
              this,
              plan,
              expectedInactiveEpoch,
              productModule,
              foregroundEngine,
              foregroundGeneration,
              retainedForegroundLifecycleOwner);
      return transaction;
    } catch (RuntimeException | Error admissionFailure) {
      primaryFailure = admissionFailure;
      if (transaction != null) {
        failEngineGameTransaction(transaction, admissionFailure);
              }
      throw admissionFailure;
    } finally {
                try {
        foregroundEngine.endExclusiveGtpLifecycleTransition();
      } catch (RuntimeException | Error releaseFailure) {
        if (transaction != null) {
          failEngineGameTransaction(transaction, releaseFailure);
        }
        if (primaryFailure != null) {
          if (releaseFailure != primaryFailure) {
            try {
              primaryFailure.addSuppressed(releaseFailure);
            } catch (Throwable ignored) {
                }
              }
              } else {
          throw releaseFailure;
              }
      }
    }
  }

  private void prepareAcceptedEngineGameStart(EngineGameOwnerTransaction transaction) {
    EngineGamePlan plan = transaction.plan;
    if (Lizzie.frame.isTrying) {
      Lizzie.frame.tryPlay(false);
    }
    if (Lizzie.frame.isShowingHeatmap && Lizzie.leelaz != null) {
      Lizzie.leelaz.toggleHeatmap(true);
    }
    if (!isEmpty && Lizzie.leelaz != null) {
      Lizzie.leelaz.clearBestMoves();
    }
    Lizzie.frame.hasEnginePkTitile = false;
    Lizzie.frame.enginePkTitile = "";
    Lizzie.frame.removeInput(true);
    LizzieFrame.winrateGraph.resetMaxScoreLead();
    Lizzie.frame.isPlayingAgainstLeelaz = false;
    Lizzie.frame.endGameByAnalysis();
    Leelaz.isGamePaused = false;
    Lizzie.config.isAutoAna = false;
    Lizzie.board.isPkBoard = true;
    if (plan != null && plan.genmove()) {
      prepareEngineGameCountDowns(transaction);
    }
  }

  private void prepareEngineGameCountDowns(EngineGameOwnerTransaction transaction) {
    EngineGamePlan plan = transaction.plan;
    clearFirstSecondEngineCountDown();
    if (plan == null) {
      return;
    }
    boolean firstPlaysBlack = plan.firstIsBlack();
    EngineGameSideLimits firstLimits = firstPlaysBlack ? plan.blackLimits() : plan.whiteLimits();
    EngineGameSideLimits secondLimits = firstPlaysBlack ? plan.whiteLimits() : plan.blackLimits();
    DesktopTimeControl.SideMode firstMode = EngineGameTimeModes.sideMode(firstLimits.timeMode());
    String firstTimeCommand = firstLimits.advancedTimeCommand();
    if (firstMode == DesktopTimeControl.SideMode.RAW_ADVANCED) {
      firstEngineCountDown = new EngineCountDown();
      Leelaz firstEngine = exactEngineGameParticipant(transaction, plan.firstIndex());
      boolean parsed =
          firstEngine != null
              && firstEngineCountDown.setEngineCountDown(firstTimeCommand, firstEngine);
      if (!parsed) {
        firstEngineCountDown = null;
        Utils.showMsgNoModal(
            resourceBundle.getString("EngineManager.parseAdvcanceTimeSettingsFailed"));
      }
    }
    DesktopTimeControl.SideMode secondMode = EngineGameTimeModes.sideMode(secondLimits.timeMode());
    String secondTimeCommand = secondLimits.advancedTimeCommand();
    if (secondMode == DesktopTimeControl.SideMode.RAW_ADVANCED) {
      secondEngineCountDown = new EngineCountDown();
      Leelaz secondEngine = exactEngineGameParticipant(transaction, plan.secondIndex());
      boolean parsed =
          secondEngine != null
              && secondEngineCountDown.setEngineCountDown(secondTimeCommand, secondEngine);
      if (!parsed) {
        secondEngineCountDown = null;
        Utils.showMsgNoModal(
            resourceBundle.getString("EngineManager.parseAdvcanceTimeSettingsFailed"));
      }
    }
  }

  private void initializeEngineGameCountDowns(EngineGameOwnerTransaction transaction) {
    EngineGamePlan plan = transaction.plan;
    boolean firstPlaysBlack = plan != null && plan.firstIsBlack();
    EngineCountDown first = firstEngineCountDown;
    EngineCountDown second = secondEngineCountDown;
    if (first != null) {
      first.initialize(firstPlaysBlack);
    }
    if (second != null) {
      second.initialize(!firstPlaysBlack);
    }
    EngineCountDown blackClock = firstPlaysBlack ? first : second;
    EngineCountDown whiteClock = firstPlaysBlack ? second : first;
    if (!installEngineGameCountDowns(transaction, blackClock, whiteClock)) {
      throw new IllegalStateException(
          "Engine-game clocks changed before exact participant initialization");
    }
  }

  private static boolean installEngineGameCountDowns(
      EngineGameOwnerTransaction transaction,
      EngineCountDown blackClock,
      EngineCountDown whiteClock) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || (blackClock != null && !blackClock.belongsTo(transaction.blackEngine, true))
          || (whiteClock != null && !whiteClock.belongsTo(transaction.whiteEngine, false))) {
        return false;
      }
      transaction.blackCountDown = blackClock;
      transaction.whiteCountDown = whiteClock;
      return true;
    }
  }

  static boolean installEngineGameCountDownsForTest(
      EngineGameOwnerTransaction transaction,
      EngineCountDown blackClock,
      EngineCountDown whiteClock) {
    return installEngineGameCountDowns(transaction, blackClock, whiteClock);
  }

  private void prepareMatchRulesForEngineGame(EngineGameOwnerTransaction transaction) {
    EngineGamePlan plan = transaction.plan;
    if (plan == null || plan.matchRules() == null) {
      return;
    }
    KataGoRules target = plan.matchRules();
    if (Lizzie.engineGame != null) {
      Lizzie.engineGame.publishMatchRulesSnapshot(
          MatchRulesSnapshot.preparing(target, plan.black(), plan.white()));
    }
    MatchRulesPrepareState state = new MatchRulesPrepareState(target);
    transaction.matchRules = state;
    state.black =
        captureMatchRulesOriginal(
            transaction,
            transaction.blackEngine(),
            plan.black(),
            transaction.blackIncarnation);
    if (!isCurrentEngineGameTransaction(transaction)) {
      return;
    }
    state.white =
        captureMatchRulesOriginal(
            transaction,
            transaction.whiteEngine(),
            plan.white(),
            transaction.whiteIncarnation);
    if (!isCurrentEngineGameTransaction(transaction)) {
      return;
    }
    boolean originalCaptureFailed =
        MatchRulesAdmission.isHardFailure(state.black.toSideResult())
            || MatchRulesAdmission.isHardFailure(state.white.toSideResult());
    if (!originalCaptureFailed) {
      overlayMatchRulesTarget(transaction, state.black, target);
      if (!isCurrentEngineGameTransaction(transaction)) {
        return;
      }
      overlayMatchRulesTarget(transaction, state.white, target);
      if (!isCurrentEngineGameTransaction(transaction)) {
        return;
      }
    }
    EngineParticipantIdentity batchFirst = plan.firstIsBlack() ? plan.black() : plan.white();
    EngineParticipantIdentity batchSecond = plan.firstIsBlack() ? plan.white() : plan.black();
    MatchRulesAdmission.ConsentKey existing =
        Lizzie.engineGame == null ? null : Lizzie.engineGame.grantedMatchRulesConsent();
    MatchRulesAdmission.Decision decision =
        MatchRulesAdmission.decide(
            target,
            batchFirst,
            batchSecond,
            state.black.toSideResult(),
            state.white.toSideResult(),
            existing);
    if (!decision.admitted()) {
      publishFailedMatchRules(target, state, decision);
      if (isCurrentEngineGameTransaction(transaction)) {
        restoreMatchRulesBeforeRelease(transaction);
        throw new MatchRulesPrepareException(
            decision.rejectReason() == null || decision.rejectReason().isEmpty()
                ? "mismatch"
                : decision.rejectReason());
      }
      return;
    }
    if (decision.outcome() == MatchRulesAdmission.Outcome.ADMIT_UNVERIFIED) {
      if (existing == null || !existing.sameConsent(decision.consentKey())) {
        boolean accepted =
            Lizzie.engineGame != null
                && Lizzie.engineGame.requestUnverifiedConsent(decision);
        if (!accepted) {
          publishFailedMatchRules(target, state, decision);
          if (isCurrentEngineGameTransaction(transaction)) {
            restoreMatchRulesBeforeRelease(transaction);
            throw new MatchRulesPrepareException("unverified-consent-refused");
          }
          return;
        }
        Lizzie.engineGame.grantMatchRulesConsent(decision.consentKey());
      }
    }
    if (Lizzie.engineGame != null) {
      Lizzie.engineGame.publishMatchRulesSnapshot(
          MatchRulesSnapshot.of(
              MatchRulesSnapshot.Phase.PLAYING,
              target,
              state.black.toSideResult(),
              state.white.toSideResult(),
              decision.outcome()));
    }
    appendEngineGameRules(transaction);
  }

  private static void publishFailedMatchRules(
      KataGoRules target,
      MatchRulesPrepareState state,
      MatchRulesAdmission.Decision decision) {
    if (Lizzie.engineGame == null || state.black == null || state.white == null) {
      return;
    }
    Lizzie.engineGame.publishMatchRulesSnapshot(
        MatchRulesSnapshot.of(
            MatchRulesSnapshot.Phase.FAILED,
            target,
            state.black.toSideResult(),
            state.white.toSideResult(),
            decision.outcome()));
  }

  private MatchRulesPrepareState.Side captureMatchRulesOriginal(
      EngineGameOwnerTransaction transaction,
      Leelaz engine,
      EngineParticipantIdentity identity,
      Object incarnation) {
    MatchRulesPrepareState.Side side = new MatchRulesPrepareState.Side();
    side.identity = identity;
    side.engine = engine;
    side.incarnation = incarnation;
    if (engine == null) {
      side.status = EngineRulesResult.Status.CAPABILITY_FAILED;
      side.reason = EngineRulesResult.Reason.LIST_COMMANDS_FAILED;
      return side;
    }
    if (incarnation != null && !engine.isCurrentEngineIncarnation(incarnation)) {
      side.status = EngineRulesResult.Status.CAPABILITY_FAILED;
      side.reason = EngineRulesResult.Reason.LIST_COMMANDS_FAILED;
      return side;
    }
    Leelaz.EngineRulesOperation operation = engine.queryEngineRulesForMatchOwnerOperation();
    if (!waitForMatchRulesSettlement(transaction, operation)) {
      copyEngineRulesResult(side, operation.snapshot());
      if (side.reason == EngineRulesResult.Reason.SET_TIMEOUT
          || side.status == EngineRulesResult.Status.SET_FAILED) {
        side.modifiedOrUncertain = true;
      }
      return side;
    }
    EngineRulesResult queried = operation.result();
    if (queried == null) {
      queried = operation.snapshot();
    }
    copyEngineRulesResult(side, queried);
    if (queried.isFailed()) {
      return side;
    }
    if (side.canQuery) {
      if (!queried.isConfirmed() || queried.observed() == null) {
        if (!queried.isUnconfirmed()) {
          side.status = EngineRulesResult.Status.QUERY_FAILED;
        }
        return side;
      }
      side.original = queried.observed();
      side.observed = queried.observed();
      return side;
    }
    side.status = EngineRulesResult.Status.UNCONFIRMED;
    side.reason = EngineRulesResult.Reason.QUERY_UNSUPPORTED;
    return side;
  }

  private void overlayMatchRulesTarget(
      EngineGameOwnerTransaction transaction,
      MatchRulesPrepareState.Side side,
      KataGoRules target) {
    if (side == null || side.engine == null || !side.canSet || !side.canQuery) {
      return;
    }
    side.modifiedOrUncertain = true;
    Leelaz.EngineRulesOperation operation = side.engine.applyEngineRulesForMatchOwnerOperation(target);
    if (!waitForMatchRulesSettlement(transaction, operation)) {
      copyEngineRulesResult(side, operation.snapshot());
      return;
    }
    EngineRulesResult result = operation.result();
    copyEngineRulesResult(side, result == null ? operation.snapshot() : result);
  }

  private static void copyEngineRulesResult(
      MatchRulesPrepareState.Side side, EngineRulesResult result) {
    if (result == null) {
      return;
    }
    side.canSet = result.canSet();
    side.canQuery = result.canQuery();
    side.status = result.status();
    side.reason = result.reason();
    if (result.observed() != null) {
      side.observed = result.observed();
    }
  }

  private boolean waitForMatchRulesSettlement(
      EngineGameOwnerTransaction transaction, Leelaz.EngineRulesOperation operation) {
    if (operation == null) {
      return false;
    }
    if (operation.isDone()) {
      return true;
    }
    return waitForEngineGameCondition(
        transaction, operation::isDone, "Match-rules command timed out");
  }

  private static void restoreMatchRulesBeforeRelease(EngineGameOwnerTransaction transaction) {
    if (transaction == null) {
      return;
    }
    MatchRulesPrepareState state = transaction.matchRules;
    if (state == null) {
      return;
    }
    boolean restored = true;
    restored &= restoreMatchRulesSide(transaction, state.black);
    restored &= restoreMatchRulesSide(transaction, state.white);
    transaction.matchRulesRestoreFailed = !restored;
    if (!restored && Lizzie.engineGame != null) {
      Lizzie.engineGame.cancelSuccessorAfterRestoreFailure();
      if (state.black != null && state.black.modifiedOrUncertain) {
        recoverMatchRulesRestoreFailure(transaction, state.black);
      }
      if (state.white != null && state.white.modifiedOrUncertain) {
        recoverMatchRulesRestoreFailure(transaction, state.white);
      }
    }
  }

  private static boolean restoreMatchRulesSide(
      EngineGameOwnerTransaction transaction, MatchRulesPrepareState.Side side) {
    if (side == null || !side.modifiedOrUncertain || side.original == null || side.engine == null) {
      return true;
    }
    if (side.incarnation != null && !side.engine.isCurrentEngineIncarnation(side.incarnation)) {
      return false;
    }
    Leelaz.EngineRulesOperation operation = side.engine.applyEngineRulesForMatchOwnerOperation(side.original);
    EngineRulesResult result;
    try {
      result = operation.await(TimeUnit.SECONDS.toMillis(30));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
    if (result == null) {
      return false;
    }
    return result.isConfirmed()
        && result.observed() != null
        && result.observed().semanticallyEquals(side.original);
  }

  private static void recoverMatchRulesRestoreFailure(
      EngineGameOwnerTransaction transaction, MatchRulesPrepareState.Side side) {
    if (side == null || side.engine == null) {
      return;
    }
    Object incarnation =
        side.incarnation != null ? side.incarnation : side.engine.captureEngineIncarnationFence();
    if (incarnation == null) {
      return;
    }
    requestEngineGameParticipantRecovery(
        transaction.manager,
        side.engine,
        incarnation,
        EngineGameRecoveryCause.PROCESS_EXIT);
  }

  private void appendEngineGameRules(EngineGameOwnerTransaction transaction) {
    EngineGamePlan plan = transaction.plan;
    if (Lizzie.engineGame != null && Lizzie.engineGame.matchRulesSnapshot() != null) {
      MatchRulesSnapshot snapshot = Lizzie.engineGame.matchRulesSnapshot();
      transaction.settingFirst +=
          "\r\n"
              + resourceBundle.getString("EngineGameInfo.rules")
              + ": "
              + MatchRulesSnapshot.ruleName(snapshot.target(), resourceBundle);
      transaction.settingSecond +=
          "\r\n"
              + resourceBundle.getString("EngineGameInfo.rules")
              + ": "
              + MatchRulesSnapshot.ruleName(snapshot.target(), resourceBundle);
      return;
    }
    Leelaz firstEngine = exactEngineGameParticipant(transaction, plan.firstIndex());
    if (firstEngine == null) {
      throw new IllegalStateException("Engine-game first participant left its frozen catalog slot");
    }
    if (firstEngine.isKatago
        && !firstEngine.recentRulesLine.isEmpty()
        && firstEngine.recentRulesLine.length() > 2) {
      transaction.settingFirst +=
          "\r\n"
              + resourceBundle.getString("EngineGameInfo.rules")
              + ": "
              + firstEngine.recentRulesLine.substring(2);
    }
    Leelaz secondEngine = exactEngineGameParticipant(transaction, plan.secondIndex());
    if (secondEngine == null) {
      throw new IllegalStateException(
          "Engine-game second participant left its frozen catalog slot");
    }
    if (secondEngine.isKatago
        && !secondEngine.recentRulesLine.isEmpty()
        && secondEngine.recentRulesLine.length() > 2) {
      transaction.settingSecond +=
          "\r\n"
              + resourceBundle.getString("EngineGameInfo.rules")
              + ": "
              + secondEngine.recentRulesLine.substring(2);
    }
  }

  private void startEngineGameAnalysisCompletionWorkers(
      EngineGameOwnerTransaction transaction,
      Leelaz selectedEngine,
      int selectedIndex,
      int commandNumber,
      BoardFrame activationFrame,
      boolean firstTime) {
    Runnable activationTask =
        () -> {
          if (!waitForEngineGameCondition(
              transaction,
              selectedEngine::isResponseUpToDate,
              "Engine-game analysis startup timed out waiting for command responses")) {
            return;
          }
          EngineGameParameterSession parameters = engineGameParameterSession;
          try {
            if (parameters != null) parameters.applyOpening(transaction);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failEngineGameTransaction(
                transaction, new IllegalStateException("Engine-game startup was interrupted"));
            return;
          }
          if (!runEngineGameIoStep(transaction, selectedEngine::ponder)) return;
          if (!runEngineGameIoStep(transaction, selectedEngine::clearBestMoves)) return;
          if (!waitForEngineGameCondition(
              transaction,
              () -> selectedEngine.commandNumberSnapshot() != commandNumber,
              "Engine-game analysis startup timed out waiting for analysis dispatch")) {
            return;
                }
          AtomicBoolean activated = new AtomicBoolean();
          if (!isCurrentEngineGameTransaction(transaction)) return;
          BoardFrame currentFrame = BoardFrame.capture(Lizzie.board);
          if (activationFrame == null || !activationFrame.matches(currentFrame)) {
            throw new IllegalStateException("Engine-game board changed before analysis activation");
          }
          if (!isCurrentEngineGameTransaction(transaction)) return;
          selectedEngine.played = false;
          if (!activateEngineGameTransaction(
              transaction,
              selectedEngine,
              selectedIndex,
              transaction.blackIncarnation,
              transaction.whiteIncarnation)) {
            throw new IllegalStateException(
                "Engine-game ownership changed before analysis activation");
          }
          activated.set(true);
          if (activated.get()) {
            publishEngineGameStartedUi(transaction, false, firstTime);
            }
          };
    dispatchEngineGameWorker(transaction, "engine-game-analysis-activation", activationTask);
    }

  private boolean waitForEngineGameCondition(
      EngineGameOwnerTransaction transaction, BooleanSupplier condition, String timeoutDetail) {
    while (isCurrentEngineGameTransaction(transaction)) {
      if (condition.getAsBoolean()) {
        return true;
      }
      if (System.nanoTime() >= engineGameDeadlineNanos(transaction)) {
        failEngineGameTransaction(transaction, new IllegalStateException(timeoutDetail));
        return false;
      }
      try {
        Thread.sleep(25L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        failEngineGameTransaction(
            transaction,
            new IllegalStateException("Engine-game startup was interrupted", interrupted));
        return false;
      }
    }
    return false;
  }

  private void startEngineGameDeadlineWatcher(EngineGameOwnerTransaction transaction) {
    dispatchEngineGameWorker(
        transaction,
        "engine-game-deadline-" + transaction.epoch,
        () -> {
          while (isCurrentEngineGameTransaction(transaction)
              && transaction.phase != EngineGamePhase.ACTIVE) {
            long remaining = engineGameDeadlineNanos(transaction) - System.nanoTime();
            if (remaining <= 0L) {
              failEngineGameTransaction(
                  transaction,
                  new IllegalStateException("Engine-game startup deadline expired"));
              return;
            }
            try {
              TimeUnit.NANOSECONDS.sleep(
                  Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250L)));
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              if (isCurrentEngineGameTransaction(transaction)) {
                failEngineGameTransaction(
                    transaction,
                    new IllegalStateException(
                        "Engine-game startup deadline watcher was interrupted", interrupted));
              }
              return;
            }
          }
        });
  }

  protected Thread createEngineGameWorker(Runnable task, String name) {
    return new Thread(task, name);
  }

  boolean dispatchEngineGameWorker(EngineGameOwnerTransaction transaction, String name, Runnable task) {
    return dispatchEngineGameWorker(transaction, name, task, false);
  }

  private boolean dispatchEngineGameWorker(
      EngineGameOwnerTransaction transaction, String name, Runnable task, boolean runWhenRetired) {
    EngineGameOperationLease workerLease = claimEngineGameOperation(transaction);
    if (workerLease == null) {
      return false;
    }
    EngineGameWorkerDispatch dispatch = new EngineGameWorkerDispatch();
    Runnable guardedTask =
        () -> {
          if (!dispatch.owner.compareAndSet(0, 1)) {
            return;
          }
          Thread worker = Thread.currentThread();
          transaction.workers.add(worker);
          try {
            if (!runWhenRetired && !workerLease.isCurrent()) {
              return;
            }
            task.run();
          } catch (RuntimeException | Error workerFailure) {
            failEngineGameTransaction(transaction, workerFailure);
            throw workerFailure;
          } finally {
            transaction.workers.remove(worker);
            workerLease.close();
          }
        };
    try {
      Thread worker = createEngineGameWorker(guardedTask, name);
      worker.setDaemon(true);
      worker.start();
      return true;
    } catch (RuntimeException | Error schedulingFailure) {
      if (dispatch.owner.compareAndSet(0, 2)) {
        workerLease.close();
        failEngineGameTransaction(transaction, schedulingFailure);
        throw schedulingFailure;
      }
      // A custom scheduler may start the worker and then throw. The worker already owns the
      // transaction; failing it here would create a second terminal owner.
      schedulingFailure.printStackTrace();
      return true;
    }
  }

  static boolean dispatchEngineGameStartupWorker(
      EngineGameOwnerTransaction transaction, String name, Runnable task) {
    if (transaction == null || transaction.manager == null || task == null) {
      return false;
    }
    return transaction.manager.dispatchEngineGameWorker(transaction, name, task);
  }

  private void publishEngineGameStartedUi(
      EngineGameOwnerTransaction transaction,
      boolean genmove,
      boolean firstTime) {
    Runnable presentation =
        () ->
            runIfCurrentEngineGameTransaction(
                transaction,
                () -> {
                  Throwable failure = null;
                  failure = runEngineGameCleanupStep(failure, Lizzie.frame::reSetLoc);
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () ->
                              Lizzie.frame.setPlayers(
                                  transaction.whiteEngine.oriEnginename,
                                  transaction.blackEngine.oriEnginename));
                  GameInfo boardGameInfo = Lizzie.board.getHistory().getGameInfo();
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () ->
                              boardGameInfo.setPlayerWhite(
                                  transaction.whiteEngine.oriEnginename));
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () ->
                              boardGameInfo.setPlayerBlack(
                                  transaction.blackEngine.oriEnginename));
                  failure = runEngineGameCleanupStep(failure, Lizzie.frame::updateTitle);
                  failure =
                      runEngineGameCleanupStep(
                          failure, () -> LizzieFrame.menu.toggleDoubleMenuGameStatus());
                  if (firstTime) {
                    failure =
                        runEngineGameCleanupStep(
                            failure, Lizzie.frame::resetMovelistFrameandAnalysisFrame);
                    failure =
                        runEngineGameCleanupStep(
                            failure, () -> LizzieFrame.menu.updateMenuStatusForEngine());
                  }
                  if (failure != null) {
                    failure.printStackTrace();
                  }
                  notifyEngineGameStartSucceeded();
                });
    if (SwingUtilities.isEventDispatchThread()) {
      presentation.run();
      return;
    }
    try {
      dispatchEngineGameUi(presentation);
    } catch (RuntimeException | Error dispatchFailure) {
      presentation.run();
      dispatchFailure.printStackTrace();
    }
  }

  private void publishEngineGamePreparingUi(EngineGameOwnerTransaction transaction) {
    Runnable presentation =
        () ->
            runIfCurrentEngineGameTransaction(
                transaction,
                () -> {
                  Throwable failure = null;
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () -> {
                            if (LizzieFrame.toolbar != null
                                && LizzieFrame.toolbar.lblenginePkResult != null) {
                              LizzieFrame.toolbar.lblenginePkResult.setText("0:0");
                            }
                          });
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () -> {
                            if (Menu.engineMenu != null) {
                              Menu.engineMenu.setText(
                                  resourceBundle.getString(
                                      "EngineManager.engineGamePlaying"));
                            }
                          });
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () -> {
                            if (LizzieFrame.menu != null) {
                              LizzieFrame.menu.toggleEngineMenuStatus(true, false);
                            }
                          });
                  failure =
                      runEngineGameCleanupStep(
                          failure,
                          () -> {
                            if (LizzieFrame.toolbar != null) {
                              LizzieFrame.toolbar.enableDisabelForEngineGame(false);
                            }
                          });
                  if (failure != null) {
                    failure.printStackTrace();
                  }
                });
    if (SwingUtilities.isEventDispatchThread()) {
      presentation.run();
      return;
    }
    try {
      dispatchEngineGameUi(presentation);
    } catch (RuntimeException | Error dispatchFailure) {
      presentation.run();
      dispatchFailure.printStackTrace();
    }
  }

  private void setInfoAfterEngineGame(EngineGamePlan plan) {
    Lizzie.frame.setPlayers(
        engineList.get(plan.whiteIndex()).oriEnginename,
        engineList.get(plan.blackIndex()).oriEnginename);
    GameInfo boardGameInfo = Lizzie.board.getHistory().getGameInfo();
    boardGameInfo.setPlayerWhite(engineList.get(plan.whiteIndex()).oriEnginename);
    boardGameInfo.setPlayerBlack(engineList.get(plan.blackIndex()).oriEnginename);
    Lizzie.frame.updateTitle();
    LizzieFrame.menu.toggleDoubleMenuGameStatus();
  }

  //  private void checkEngineNotHang() {
  //    if (isEngineGame
  //        && !Lizzie.frame.toolbar.isGenmoveToolbar
  //        && !Lizzie.frame.toolbar.isPkStop
  //        && System.currentTimeMillis() - startInfoTime > 1000 * 240) {
  //      Lizzie.leelaz.process.destroy();
  //      Lizzie.gtpConsole.addLine("EnginePkHangs");
  //      startInfoTime = System.currentTimeMillis();
  //    }
  //    //    try {
  //    //      timer3.stop();
  //    //      // timer3 = null;
  //    //    } catch (Exception ex) {
  //    //
  //    //    }
  //  }

  private void checkEngineAlive() {
    if (isEmpty || isSetupModeActive()) return;
    if (!hasPlayingEngineGameTransaction() && Lizzie.leelaz != null
        && Lizzie.leelaz.hasGtpCapability()) {
      // Nothing starts during a benchmark, and the attempt would leave the engine as not ready.
      if (!KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()
          && Lizzie.leelaz.endedByItselfAfterWorking()) {
        if (Lizzie.leelaz.useRemoteCompute) {
          restartRemoteEngineInBackground(Lizzie.leelaz);
        } else {
          try {
            restartEngineAutomatically(Lizzie.leelaz);
          } catch (IOException e) {
            e.printStackTrace();
          }
        }
      }
    }
    //   if (isEngineGame) {
    //    {
    // checkEngineNotHang();
    checkEnginePK();
    // if (Lizzie.leelaz.resigned) Lizzie.leelaz.pkResign();
    //        if (Lizzie.leelaz.isPondering() && (timer3 == null || !timer3.isRunning())) {
    //          timer3 =
    //              new Timer(
    //                  5000,
    //                  new ActionListener() {
    //                    public void actionPerformed(ActionEvent evt) {
    //
    //
    //                      try {
    //                      } catch (Exception e) {
    //                      }
    //                    }
    //                  });
    //          timer3.start();
    //        }
    //      }
    //      if ((timer2 == null || !timer2.isRunning())) {
    //        timer2 =
    //            new Timer(
    //                20000,
    //                new ActionListener() {
    //                  public void actionPerformed(ActionEvent evt) {
    //                    checkEnginePK();
    //                    try {
    //                    } catch (Exception e) {
    //                    }
    //                  }
    //                });
    //        timer2.start();
    //    }
    //   }
  }

  private void checkEnginePK() {
    EngineGameParticipantProbe[] probes;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      EngineGameOwnerTransaction transaction = activeEngineGameTransaction;
      if (!hasPlayingEngineGameTransaction()
          || transaction == null
          || transaction.manager != this
          || transaction.phase != EngineGamePhase.ACTIVE) {
        return;
      }
      probes =
          new EngineGameParticipantProbe[] {
            new EngineGameParticipantProbe(
                transaction.blackEngine, transaction.blackIncarnation),
            new EngineGameParticipantProbe(
                transaction.whiteEngine, transaction.whiteIncarnation)
          };
    }
    for (EngineGameParticipantProbe probe : probes) {
      Leelaz engine = probe.engine;
      if (engine == null
          || probe.incarnation == null
          || !engine.canCheckAlive
          || (!engine.isProcessDead() && !(engine.useJavaSSH && engine.javaSSHClosed))) {
        continue;
      }
      try {
        requestEngineGameParticipantRecovery(
            this,
            engine,
            probe.incarnation,
            engine.classifyEngineGameRecoveryCause(probe.incarnation));
      } catch (RuntimeException | Error failure) {
        failure.printStackTrace();
      }
    }
    //    try {
    //      timer2.stop();
    //      // timer2 = null;
    //    } catch (Exception ex) {
    //
    //    }
  }

  private enum CatalogUpdate {
    REFRESH,
    REBUILD
  }

  /**
   * Runs one catalog update at a time, so that what was saved last is also installed last. Another
   * thread waits for its turn and returns with its list installed, unless an engine start keeps the
   * list; the update then follows the start. The event thread must not wait, because the update
   * that has the turn may show a dialog; its refresh follows that update.
   */
  private void runCatalogUpdate(CatalogUpdate update) throws JSONException, IOException {
    if (catalogUpdateTurn.isHeldByCurrentThread()) {
      // A modal dialog may pump another save on the same thread. Never nest installations.
      catalogRefreshOwed.set(true);
      return;
    }
    if (SwingUtilities.isEventDispatchThread()) {
      // Before the attempt: whoever makes it fail looks at this after giving up the turn.
      catalogRefreshOwed.set(true);
      if (!catalogUpdateTurn.tryLock()) return;
      catalogRefreshOwed.set(false);
    } else {
      catalogUpdateTurn.lock();
    }
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        // Generation zero is the initial, unversioned catalog. After a settings publication
        // the same refresh can arrive from the writer, the EDT and a waiting worker. Replacing
        // even an identical list would invalidate a switch started by the first installation.
        if (update == CatalogUpdate.REFRESH
            && installedCatalogGeneration > 0
            && !awaitsSavedCatalog()) return;
        catalogUpdatePending = true;
        // Pending from here on, so no other start can begin, and the end of this one refreshes.
        if (engineStartKeepsCatalog()) return;
      }
      if (update == CatalogUpdate.REBUILD) updateEnginesInTurn();
      else refreshEngineCatalogInTurn();
    } catch (IOException | RuntimeException | Error failure) {
      catalogUpdatePending = false;
      throw failure;
    } finally {
      catalogUpdateTurn.unlock();
      if (catalogRefreshOwed.getAndSet(false)) refreshEngineCatalogLater();
    }
  }

  public void updateEngines() throws JSONException, IOException {
    runCatalogUpdate(CatalogUpdate.REBUILD);
  }

  private void updateEnginesInTurn() throws JSONException, IOException {
    // The turn registered the pending update before checking setup mode.
    if (rejectForegroundEngineStartDuringSetup(true)) return;
    Leelaz primary = Lizzie.leelaz;
    boolean waits = false;
    isUpdating = true;
    try {
      waits = !rebuildEngines() && primary != null;
    } finally {
      isUpdating = false;
      catalogUpdatePending = waits || owedReplacement != null;
    }
    // The saved catalog still has to be applied, whoever held the primary's lifecycle.
    if (waits) {
      primary.runWhenLifecycleIsFree(this::refreshEngineCatalogLater);
    }
  }

  /** Replaces every engine, or returns false when the primary's lifecycle is taken. */
  protected boolean rebuildEngines() throws JSONException, IOException {
    Leelaz previousForegroundEngine = Lizzie.leelaz;
    Leelaz previousSecondaryEngine = Lizzie.leelaz2;
    boolean secondaryInUse = isSecondaryInUse();
    StoppedEngines owed = owedReplacement;
    final StoppedEngines stoppedEngines =
        owed != null
            ? owed
            : new StoppedEngines(
                currentEngineNo,
                previousForegroundEngine == null ? "" : previousForegroundEngine.savedEntryId,
                previousForegroundEngine == null ? "" : previousForegroundEngine.oriEnginename,
                secondaryInUse ? previousSecondaryEngine.savedEntryId : "",
                secondaryInUse ? previousSecondaryEngine.oriEnginename : "",
                previousForegroundEngine != null && previousForegroundEngine.isPondering());
    int preIndex = stoppedEngines.slot();
    long generation = savedCatalogGeneration();
    ArrayList<EngineData> engineData = Utils.getEngineData();
    if (!canInstallCatalog(generation)) return true;
    boolean pair = Lizzie.config.isDoubleEngineMode();
    // Whatever is started here comes from these. The board is changed before a start can fail.
    List<EngineData> startable =
        engineData.stream().filter(EngineManager::canStartEngine).toList();
    EngineData selectedEngineData = stoppedEngines.findPrimary(startable, pair);
    EngineData selectedSecondaryData = stoppedEngines.findSecondary(startable, selectedEngineData);
    EngineData successor =
        selectedEngineData == null && preIndex >= 0
            ? successorOfPrimary(startable, preIndex, pair ? selectedSecondaryData : null)
            : null;
    // Beside a secondary, the entry that takes over is started together with it. A single engine is
    // replaced by a switch once the list is installed.
    if (pair && successor != null) {
      selectedEngineData = successor;
      if (selectedEngineData == selectedSecondaryData) selectedSecondaryData = null;
    }
    Board restoreBoard = Lizzie.board;
    Leelaz preparedTarget = null;
    Leelaz preparedMirror = null;
    InitialEngineStartupSynchronization lifecycleSynchronization = null;
    if (selectedEngineData != null) {
      preparedTarget = createUnstartedEngine(selectedEngineData);
      if (selectedSecondaryData != null) {
        preparedMirror = createUnstartedEngine(selectedSecondaryData);
      }
      try {
        lifecycleSynchronization =
            InitialEngineStartupSynchronization.capture(
                previousForegroundEngine,
                preparedTarget,
                preparedMirror,
                restoreBoard,
                true,
                stoppedEngines.resumePonder());
        lifecycleSynchronization.beginLifecycleCompletionClaim();
      } catch (InitialStartupReservationException leaseInUse) {
        boolean cleanupFailed =
            closeUpdateLifecycleSynchronization(lifecycleSynchronization, leaseInUse);
        if (cleanupFailed) {
          throw leaseInUse;
        }
        refuseWhileEngineInUse();
        return false;
      } catch (RuntimeException | Error startupFailure) {
        boolean cleanupFailed =
            closeUpdateLifecycleSynchronization(lifecycleSynchronization, startupFailure);
        if (startupFailure instanceof Error || cleanupFailed) {
          rethrowLifecycleCleanupFailure(startupFailure);
        }
        startupFailure.printStackTrace();
        preparedTarget.isLoaded = false;
        if (preparedMirror != null) {
          preparedMirror.isLoaded = false;
        }
        showEngineSynchronizationFailure(preparedTarget, startupFailure);
        return true;
      }
    }
    boolean updateSyncDelegated = false;
    final InitialEngineStartupSynchronization frozenLifecycleSynchronization =
        lifecycleSynchronization;
    Throwable updateFailure = null;
    try {
      // Build in private. A failed or superseded read must not expose a half-built list or
      // stop the current engine merely because constructing another entry took time.
      List<Leelaz> replacements = new ArrayList<>(engineData.size());
      for (EngineData entry : engineData) {
        if (entry == selectedEngineData) replacements.add(preparedTarget);
        else if (entry == selectedSecondaryData && preparedMirror != null) {
          replacements.add(preparedMirror);
        } else replacements.add(createUnstartedEngine(entry));
      }
      if (!canInstallCatalog(generation)) return true;
      boolean stopped =
          lifecycleSynchronization == null
              ? killAllEngines(generation, stoppedEngines)
              : killAllEnginesUnderReservation(engineList, generation, stoppedEngines);
      if (!canInstallCatalog(generation)) return true;
      if (!stopped) return false;
      final Leelaz frozenPreparedMirror = preparedMirror;
      Thread replacementStart = null;
      for (int i = 0; i < engineData.size(); i++) {
        EngineData engineDt = engineData.get(i);
        Leelaz e = replacements.get(i);
        if (e.isBenchmark()) continue;
        if (engineDt == selectedEngineData) {
          // A game may have been loaded while the engines stopped, so the board decides now.
          int[] boardSize = Lizzie.board.reopenOnlyBoardIfEmpty(e.oriWidth, e.oriHeight);
          e.width = boardSize[0];
          e.height = boardSize[1];
          if (preparedMirror != null) {
            preparedMirror.width = boardSize[0];
            preparedMirror.height = boardSize[1];
          }
          e.preload = true;
          e.firstLoad = true;
          final int frozenReplacementIndex = i;
          final EngineData frozenSelectedSecondaryData = selectedSecondaryData;
          replacementStart =
              new Thread() {
                public void run() {
                  boolean synchronizationScheduled = false;
                  Throwable startupFailure = null;
                  Leelaz.UpdateEngineStartAttempt targetAttempt = null;
                  Leelaz.UpdateEngineStartAttempt mirrorAttempt = null;
                  Object acquisitionIncarnation = e.captureEngineIncarnationFence();
                  long acquisitionPrimaryGeneration = Lizzie.capturePrimaryEngineGeneration(e);
                  try {
                    try {
                      targetAttempt = e.beginUpdateEngineStartAttempt();
                      targetAttempt.bindPrimaryEngineGeneration(acquisitionPrimaryGeneration);
                    } catch (RuntimeException | Error acquisitionFailure) {
                      startupFailure = acquisitionFailure;
                      acquisitionFailure.printStackTrace();
                      return;
                    }
                    try {
                      mirrorAttempt =
                          frozenPreparedMirror == null
                              ? null
                              : frozenPreparedMirror.beginUpdateEngineStartAttempt();
                    } catch (RuntimeException | Error acquisitionFailure) {
                      startupFailure = acquisitionFailure;
                      acquisitionFailure.printStackTrace();
                      return;
                    }
                    try {
                      targetAttempt.startEngine(engineDt.index);
                      if (frozenPreparedMirror != null) {
                        mirrorAttempt.startEngine(
                            frozenSelectedSecondaryData == null
                                ? -1
                                : frozenSelectedSecondaryData.index);
                      }
                      publishReplacementEngineMenuStateIfCurrent(
                          frozenReplacementIndex,
                          e,
                          targetAttempt.publishedIncarnation(),
                          "[" + (e.currentEngineN() + 1) + "]: " + e.oriEnginename,
                          3);
                    } catch (IOException | RuntimeException | Error e2) {
                      startupFailure = e2;
                      e2.printStackTrace();
                      return;
                    }
                    final Leelaz.UpdateEngineStartAttempt frozenTargetAttempt = targetAttempt;
                    final Leelaz.UpdateEngineStartAttempt frozenMirrorAttempt = mirrorAttempt;
                    Runnable syncBoard =
                        () -> {
                          frozenLifecycleSynchronization.runUntilStable();
                          frozenLifecycleSynchronization.confirmFinalBoardSynchronization(
                              () -> {
                                completeUpdateEngineReplacementStart(
                                    frozenReplacementIndex,
                                    e,
                                    frozenPreparedMirror,
                                    frozenTargetAttempt,
                                    frozenMirrorAttempt,
                                    frozenLifecycleSynchronization);
                              },
                              detail -> {
                                IllegalStateException synchronizationFailure =
                                    new IllegalStateException(detail);
                                failUpdateEngineStartAfterLifecycleRelease(
                                    frozenReplacementIndex,
                                    e,
                                    frozenPreparedMirror,
                                    frozenTargetAttempt,
                                    frozenMirrorAttempt,
                                    synchronizationFailure,
                                    frozenLifecycleSynchronization);
                              });
                        };
                    // The synchronization helper owns failure settlement even when allocating or
                    // starting its worker throws. Mark delegation before entering it so this
                    // outer finally cannot re-close the once-outcome lifecycle and replace the
                    // original scheduling failure.
                    synchronizationScheduled = true;
                    synchronizeUpdateEnginesWhenReady(
                        frozenReplacementIndex,
                        e,
                        frozenPreparedMirror,
                        frozenTargetAttempt,
                        frozenMirrorAttempt,
                        syncBoard,
                        () ->
                            closeUpdateEngineLifecycleSynchronization(
                                frozenLifecycleSynchronization),
                        frozenLifecycleSynchronization::runAfterCompletionRelease);
                  } finally {
                    if (!synchronizationScheduled) {
                      if (startupFailure != null && targetAttempt != null) {
                        failUpdateEngineStartAfterLifecycleRelease(
                            frozenReplacementIndex,
                            e,
                            frozenPreparedMirror,
                            targetAttempt,
                            mirrorAttempt,
                            startupFailure,
                            frozenLifecycleSynchronization);
                      } else {
                        if (startupFailure != null) {
                          reportUpdateEngineStartAcquisitionFailure(
                              frozenReplacementIndex,
                              e,
                              acquisitionIncarnation,
                              acquisitionPrimaryGeneration,
                              startupFailure);
                        }
                        closeUpdateEngineLifecycleSynchronization(frozenLifecycleSynchronization);
                      }
                    }
                  }
                }
              };
        } else if (engineDt == selectedSecondaryData) {
          // Only the first start of a primary engine sets the komi of the board and of new games.
          e.preload = true;
        }
      }
      if (engineList != null) {
        for (Leelaz replaced : engineList) replaced.setRemovedFromCatalog(true);
      }
      final Leelaz installedPrimary = preparedTarget;
      final int installedPrimaryIndex = preparedTarget == null ? -1 : selectedEngineData.index;
      final int installedMirrorIndex = preparedMirror == null ? -1 : selectedSecondaryData.index;
      final boolean startsReplacement = replacementStart != null;
      boolean installed = changePrimarySelection(() -> {
        if (!canInstallCatalog(generation)) return false;
        if (engineList != null) removedEngines.addAll(engineList);
        Lizzie.runWithEngineAuthorityMutation(
            () -> {
              engineList = replacements;
              return null;
            });
        if (installedPrimary != null) {
          engineNo = installedPrimaryIndex;
          publishPrimarySelectionState(installedPrimary, engineNo, false);
        }
        // Without one, it was stopped with the others. No later switch may count on it.
        Lizzie.leelaz2 = frozenPreparedMirror;
        currentEngineNo2 = installedMirrorIndex;
        if (startsReplacement) {
          // The start tells of READY after the release, for the number in this list.
          frozenLifecycleSynchronization.completionClaim.runAfterSettlement(keepCatalogDuringStart());
          owedReplacement = null;
        }
        catalogInstalled(generation);
        return true;
      });
      if (!installed) return true;
      stopRemovedEngines();
      for (int i = 0; i < replacements.size(); i++) {
        Leelaz engine = replacements.get(i);
        // The switch to the successor starts it, and is refused while a preload does.
        boolean succeeds = successor != null && i == successor.index;
        if (engine != preparedTarget && engine != preparedMirror && !succeeds && engine.preload
            && !engine.isBenchmark()) {
          dispatchInitialEnginePreload(engine, i);
        }
      }
      if (replacementStart != null) {
        updateSyncDelegated = true;
        try {
          startUpdateEngineReplacement(replacementStart);
        } catch (RuntimeException | Error failure) {
          updateSyncDelegated = false;
          throw failure;
        }
      }
      if (!pair && successor != null && canUseCatalog(replacements)) {
        switchEngine(successor.index, true);
      }
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        // A save may have refused the request. An accepted one has already settled what was owed.
        if (canInstallCatalog(generation)) owedReplacement = null;
      }

      drawEngineCatalog(engineList, engineData);
      return true;
    } catch (IOException | RuntimeException | Error failure) {
      updateFailure = failure;
      throw failure;
    } finally {
      if (!updateSyncDelegated && frozenLifecycleSynchronization != null) {
        closeUpdateLifecycleSynchronization(frozenLifecycleSynchronization, updateFailure);
      }
    }
  }

  /** The user may have turned the secondary off. It is still in the field then, but stays off. */
  private static boolean isSecondaryInUse() {
    Leelaz secondary = Lizzie.leelaz2;
    return secondary != null && (currentEngineNo2 >= 0 || secondary.isStarted());
  }

  /** A new entry has no command yet, and without one no engine starts, not even over SSH. */
  private static boolean canStartEngine(EngineData entry) {
    return !entry.commands.isBlank() && !isToolEntry(entry);
  }

  /** Entries may share a name, so it counts only when one of the two has no id. */
  private static boolean isEntryOf(EngineData entry, String id, String name) {
    if (!id.isBlank() && !entry.id.isBlank()) return id.equals(entry.id);
    return !name.isEmpty() && name.equals(entry.name);
  }

  private static boolean isToolEntry(EngineData entry) {
    return !entry.useJavaSSH
        && featurecat.lizzie.util.CommandLaunchHelper.classifyCommand(
                Utils.splitCommand(entry.commands))
            == featurecat.lizzie.util.CommandLaunchHelper.EngineCommandPurpose.BENCHMARK;
  }

  /**
   * The entry that is now in the removed primary's place, or the nearest one after or before it.
   * The secondary's own entry takes over only when no other engine is left.
   */
  private static EngineData successorOfPrimary(
      List<EngineData> entries, int place, EngineData secondary) {
    EngineData before = null;
    for (EngineData entry : entries) {
      if (entry == secondary) continue;
      if (entry.index >= place) return entry;
      before = entry;
    }
    return before == null ? secondary : before;
  }

  private static boolean closeUpdateLifecycleSynchronization(
      InitialEngineStartupSynchronization synchronization, Throwable primaryFailure) {
    if (synchronization == null) {
      return false;
    }
    try {
      synchronization.close();
      return false;
    } catch (RuntimeException | Error cleanupFailure) {
      if (primaryFailure != null) {
        if (primaryFailure != cleanupFailure) {
          primaryFailure.addSuppressed(cleanupFailure);
        }
        return true;
      }
      throw cleanupFailure;
    }
  }

  /** Test seam for deterministic replacement-worker scheduling failures. */
  protected void startUpdateEngineReplacement(Thread replacementStart) {
    replacementStart.start();
  }

  private static Throwable runLifecycleCleanupStep(Throwable primaryFailure, Runnable cleanup) {
    try {
      cleanup.run();
    } catch (RuntimeException | Error cleanupFailure) {
      if (primaryFailure == null) {
        return cleanupFailure;
      }
      if (primaryFailure != cleanupFailure) {
        primaryFailure.addSuppressed(cleanupFailure);
      }
    }
    return primaryFailure;
  }

  private static Runnable onceEngineSwitchCleanup(Runnable cleanup) {
    AtomicBoolean claimed = new AtomicBoolean(false);
    AtomicReference<Thread> owner = new AtomicReference<>();
    AtomicReference<Throwable> outcome = new AtomicReference<>();
    CountDownLatch settled = new CountDownLatch(1);
    return () -> {
      if (claimed.compareAndSet(false, true)) {
        owner.set(Thread.currentThread());
        try {
          cleanup.run();
        } catch (RuntimeException | Error failure) {
          outcome.set(failure);
          throw failure;
        } finally {
          owner.set(null);
          settled.countDown();
        }
        return;
      }
      if (owner.get() == Thread.currentThread()) {
        return;
      }
      boolean interrupted = false;
      while (true) {
        try {
          settled.await();
          break;
        } catch (InterruptedException interruption) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      rethrowLifecycleCleanupFailure(outcome.get());
    };
  }

  private static void rethrowLifecycleCleanupFailure(Throwable failure) {
    if (failure == null) {
      return;
    }
    if (failure instanceof Error) {
      throw (Error) failure;
    }
    throw (RuntimeException) failure;
  }

  private void restartRemoteEngineInBackground(Leelaz engine) {
    if (engine == null || isSetupModeActive() || awaitsSavedCatalog()) {
      return;
    }
    Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
    if (attempt == null) {
      return;
    }
    if (!REMOTE_ENGINES_RESTARTING.add(engine)) {
      attempt.close();
      return;
    }
    engine.canCheckAlive = false;
    Thread restartThread =
        new Thread(
            () -> {
              boolean restartStarted = false;
              try {
                if (Lizzie.leelaz != engine
                    || isEmpty
                    || isSetupModeActive()
                    || !engine.isProcessDead()
                    || !attempt.isPending() || awaitsSavedCatalog()) {
                  engine.canCheckAlive = true;
                  return;
                }
                attempt.restartClosedEngine();
                restartStarted = true;
              } catch (IOException | RuntimeException failure) {
                failure.printStackTrace();
              } finally {
                if (!restartStarted) {
                  attempt.close();
                }
                REMOTE_ENGINES_RESTARTING.remove(engine);
              }
            },
            "lizzie-remote-engine-restart");
    restartThread.setDaemon(true);
    try {
      restartThread.start();
    } catch (RuntimeException failure) {
      attempt.close();
      REMOTE_ENGINES_RESTARTING.remove(engine);
      engine.canCheckAlive = true;
      throw failure;
    }
  }

  void restartUnresponsiveRemoteEngine(Leelaz engine) {
    Object failedIncarnation = engine == null ? null : engine.captureEngineIncarnationFence();
    if (failedIncarnation != null
        && requestEngineGameParticipantRecovery(
                this,
                engine,
                failedIncarnation,
                EngineGameRecoveryCause.REMOTE_DISCONNECT)
            == EngineGameRecoveryDisposition.HANDLED) {
      return;
    }
    if (engine == null
        || isSetupModeActive()
        || engine != Lizzie.leelaz
        || isEmpty
        || !engine.isProcessDead()) {
      return;
    }
    restartRemoteEngineInBackground(engine);
  }

  private void restartEngineAutomatically(Leelaz engine) throws IOException {
    if (isSetupModeActive() || awaitsSavedCatalog()) return;
    if (!engine.hasGtpCapability()) return;
    Leelaz.AutomaticRestartAttempt attempt = engine.beginAutomaticEngineRestartAttempt();
    if (attempt == null) {
      return;
    }
    try {
      if (awaitsSavedCatalog()) {
        attempt.close();
        return;
      }
      attempt.restartClosedEngine();
    } catch (IOException | RuntimeException failure) {
      attempt.close();
      throw failure;
    }
  }

  public void refreshEngineCatalog() throws JSONException, IOException {
    runCatalogUpdate(CatalogUpdate.REFRESH);
  }

  private void refreshEngineCatalogInTurn() throws JSONException, IOException {
    EngineGameOwnerTransaction catalogGame;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      catalogGame =
          activeEngineGameTransaction != null && activeEngineGameTransaction.manager == this
              ? activeEngineGameTransaction
              : null;
    }
    if (catalogGame != null) {
      // Catalog slots are transaction identity. Retire the game before exposing a replacement
      // list; stale workers retain frozen participants and fail their next exact recheck.
      try {
        clearEngineGame();
        runAfterEngineGameTransactionRetirement(
            catalogGame,
            () -> {
              try {
                refreshEngineCatalog();
              } catch (JSONException | IOException refreshFailure) {
                catalogUpdatePending = false;
                refreshFailure.printStackTrace();
              }
            },
            () -> {
              catalogUpdatePending = false;
              new IllegalStateException(
                      "Engine catalog refresh could not be scheduled after game retirement")
                  .printStackTrace();
            });
      } catch (RuntimeException | Error retirementFailure) {
        catalogUpdatePending = false;
        throw retirementFailure;
      }
      return;
    }
    if (engineList == null || owedReplacement != null) {
      updateEnginesInTurn();
      return;
    }
    long generation = savedCatalogGeneration();
    ArrayList<EngineData> engineData = loadEngineCatalogSnapshot();
    if (!canInstallCatalog(generation)) return;
    List<Leelaz> previousEngines = new ArrayList<Leelaz>(engineList);
    boolean[] matched = new boolean[previousEngines.size()];
    List<Leelaz> refreshedEngines = new ArrayList<Leelaz>();

    for (int i = 0; i < engineData.size(); i++) {
      EngineData engineDt = engineData.get(i);
      int matchIndex = findMatchingEngine(previousEngines, matched, engineDt, i);
      Leelaz engine =
          matchIndex >= 0 ? previousEngines.get(matchIndex) : createUnstartedEngine(engineDt);
      refreshedEngines.add(engine);
    }
    if (!canInstallCatalog(generation)) return;
    for (int i = 0; i < refreshedEngines.size(); i++) {
      applySavedEngineMetadata(refreshedEngines.get(i), engineData.get(i));
    }
    for (int i = 0; i < previousEngines.size(); i++) {
      previousEngines.get(i).setRemovedFromCatalog(!matched[i]);
    }

    AtomicReference<Leelaz> removedPrimary = new AtomicReference<>();
    AtomicReference<EngineSwitchUiSnapshot> cancelledSelection = new AtomicReference<>();
    boolean installable = changeEngineAuthority(() -> {
      if (!canInstallCatalog(generation)) return false;
      Leelaz primary = Lizzie.leelaz;
      int primarySlot = slotIn(refreshedEngines, primary);
      removedPrimary.set(!isEmpty && primarySlot < 0 ? primary : null);
      if (removedPrimary.get() == null) {
        engineList = refreshedEngines;
        // One that was turned off is still in its field, but only an engine in use has a number.
        if (primarySlot >= 0 && !isEmpty) {
          currentEngineNo = primarySlot;
          engineNo = primarySlot;
        }
        currentEngineNo2 = isSecondaryInUse() ? slotIn(refreshedEngines, Lizzie.leelaz2) : -1;
        catalogInstalled(generation);
        for (int i = 0; i < previousEngines.size(); i++) {
          if (!matched[i]) removedEngines.add(previousEngines.get(i));
        }
      }
      // Under the lock of the selection's commit, so a removed target can never be committed.
      EngineSwitchTransaction pending = engineSwitchTransaction.get();
      if (pending != null
          && pending.targetEngine.isBenchmark()
          && slotIn(refreshedEngines, pending.targetEngine) < 0) {
        cancelledSelection.set(cancelPendingBenchmarkSelection(pending));
      }
      return true;
    });
    if (!installable) return;
    publishEngineSwitchUiState(cancelledSelection.get());
    for (int i = 0; i < previousEngines.size(); i++) {
      if (!matched[i]) previousEngines.get(i).cancelBenchmark();
    }
    // Only after the work of removed entries is cancelled: the rebuild may wait for the primary.
    if (removedPrimary.get() != null) {
      updateEnginesInTurn();
      return;
    }
    stopRemovedEngines();
    drawEngineCatalog(refreshedEngines, engineData);
  }

  /** Draws on the event thread only, where no later list can be drawn between check and end. */
  private void drawEngineCatalog(List<Leelaz> installed, ArrayList<EngineData> engineData) {
    runEngineSwitchUiUpdate(
        () -> {
          // A later update has drawn its own list, or is about to.
          if (engineList != installed) return;
          refreshEnginePkCombos(engineData);
          if (LizzieFrame.menu != null) {
            LizzieFrame.menu.updateEngineMenu();
          }
          // The menu already shows a tool with its status, which this label would drop.
          if (Menu.engineMenu != null
              && !isEmpty
              && currentEngineNo >= 0
              && currentEngineNo < installed.size()
              && !installed.get(currentEngineNo).isBenchmark()) {
            Menu.engineMenu.setText(
                "[" + (currentEngineNo + 1) + "]: " + installed.get(currentEngineNo).oriEnginename);
          }
        });
  }

  /** A rebuild that setup mode refused still has to apply the saved catalog. */
  public static void setupModeEnded() {
    EngineManager manager = Lizzie.engineManager;
    if (manager != null && manager.catalogUpdatePending) manager.refreshEngineCatalogLater();
  }

  private void refreshEngineCatalogLater() {
    SwingUtilities.invokeLater(
        () -> {
          if (Lizzie.engineManager != this || !awaitsSavedCatalog()) return;
          try {
            refreshEngineCatalog();
          } catch (JSONException | IOException refreshFailure) {
            refreshFailure.printStackTrace();
          }
        });
  }

  /** Catalog I/O seam; callers may run this off the Swing event thread. */
  protected ArrayList<EngineData> loadEngineCatalogSnapshot() {
    return Utils.getEngineData();
  }

  private int findMatchingEngine(
      List<Leelaz> previousEngines, boolean[] matched, EngineData engineDt, int preferredIndex) {
    if (preferredIndex >= 0
        && preferredIndex < previousEngines.size()
        && !matched[preferredIndex]
        && isSameEngineProcess(previousEngines.get(preferredIndex), engineDt)) {
      matched[preferredIndex] = true;
      return preferredIndex;
    }
    for (int i = 0; i < previousEngines.size(); i++) {
      if (!matched[i] && isSameEngineProcess(previousEngines.get(i), engineDt)) {
        matched[i] = true;
        return i;
      }
    }
    return -1;
  }

  private boolean isSameEngineProcess(Leelaz engine, EngineData engineDt) {
    return engine != null
        && engineDt != null
        && !engineDt.id.isBlank()
        && engineDt.id.equals(engine.savedEntryId)
        && safeEquals(engine.oriEngineCommand, engineDt.commands)
        && engine.oriWidth == engineDt.width
        && engine.oriHeight == engineDt.height
        && engine.useJavaSSH == engineDt.useJavaSSH
        && safeEquals(engine.ip, engineDt.ip)
        && safeEquals(engine.port, engineDt.port)
        && safeEquals(engine.userName, engineDt.userName);
  }

  private boolean safeEquals(String first, String second) {
    if (first == null) return second == null;
    return first.equals(second);
  }

  protected Leelaz createUnstartedEngine(EngineData engineDt) throws JSONException, IOException {
    Leelaz engine = new Leelaz(engineDt.commands);
    applySavedEngineMetadata(engine, engineDt);
    engine.width = engineDt.width;
    engine.height = engineDt.height;
    engine.komi = engineDt.komi;
    return engine;
  }

  /** Leaves the size and the komi that the engine was told, which are those of the game. */
  private void applySavedEngineMetadata(Leelaz engine, EngineData engineDt) {
    if (engine.savedEntryId.isBlank()) engine.savedEntryId = engineDt.id;
    engine.preload = engineDt.preload;
    engine.oriWidth = engineDt.width;
    engine.oriHeight = engineDt.height;
    engine.orikomi = engineDt.komi;
    engine.useJavaSSH = engineDt.useJavaSSH;
    engine.ip = engineDt.ip;
    engine.port = engineDt.port;
    engine.useKeyGen = engineDt.useKeyGen;
    engine.keyGenPath = engineDt.keyGenPath;
    engine.userName = engineDt.userName;
    engine.password = engineDt.password;
    engine.initialCommand = engineDt.initialCommand;
    engine.gtpConfigurationProtocol = engineDt.gtpConfigurationProtocol;
    engine.gtpConfigurationProfile = copyProfile(engineDt.gtpConfigurationProfile);
    engine.applyEngineName(engineDt);
  }

  private static JSONObject copyProfile(JSONObject profile) {
    return profile == null ? null : new JSONObject(profile.toString());
  }

  private void refreshEnginePkCombos(ArrayList<EngineData> engineData) {
    if (LizzieFrame.toolbar == null
        || LizzieFrame.toolbar.enginePkBlack == null
        || LizzieFrame.toolbar.enginePkWhite == null) {
      return;
    }
    if (engineData == null) {
      engineData = new ArrayList<EngineData>();
    }
    int j = LizzieFrame.toolbar.enginePkBlack.getItemCount();
    LizzieFrame.toolbar.removeEngineLis();
    for (int i = 0; i < j; i++) {
      LizzieFrame.toolbar.enginePkBlack.removeItemAt(0);
      LizzieFrame.toolbar.enginePkWhite.removeItemAt(0);
    }
    for (int i = 0; i < engineData.size(); i++) {
      EngineData engineDt = engineData.get(i);
      LizzieFrame.toolbar.enginePkBlack.addItem("[" + (i + 1) + "]" + engineDt.name);
      LizzieFrame.toolbar.enginePkWhite.addItem("[" + (i + 1) + "]" + engineDt.name);
    }
    EnginePkIdentity.restoreToolbarSelection(engineData, Lizzie.config, LizzieFrame.toolbar);
    LizzieFrame.toolbar.addEngineLis();
  }

  public boolean killAllEngines() {
    return killAllEngines(installedCatalogGeneration, null);
  }

  private boolean killAllEngines(long generation, StoppedEngines toReplace) {
    List<Leelaz> catalog = engineList;
    Leelaz currentForegroundEngine = Lizzie.leelaz;
    Leelaz.ExclusiveGtpLifecycleReservation reservation =
        currentForegroundEngine == null
            ? null
            : currentForegroundEngine.beginExclusiveGtpLifecycleReservation();
    if (currentForegroundEngine != null && reservation == null) {
      refuseWhileEngineInUse();
      return false;
    }
    try {
      return killAllEnginesUnderReservation(catalog, generation, toReplace);
    } finally {
      if (reservation != null) reservation.close();
    }
  }

  private boolean killAllEnginesUnderReservation(
      List<Leelaz> catalog, long generation, StoppedEngines toReplace) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (catalog != engineList || !isSavedGeneration(generation)) return false;
      owedReplacement = toReplace;
    }
    cancelBenchmarks();
    for (Leelaz engine : withRemovedEngines(catalog)) {
      if (!engine.isStartedOrClosing() && !engine.isBenchmark()) continue;
      if (catalog != engineList || !isSavedGeneration(generation)) return false;
      try {
        engine.forceQuit();
      } catch (Exception ignored) {
      }
    }
    Leelaz primaryEngine;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (catalog != engineList || !isSavedGeneration(generation)) return false;
      currentEngineNo2 = -1;
      currentEngineNo = -1;
      isEmpty = true;
      primaryEngine = Lizzie.leelaz;
    }
    if (primaryEngine != null) {
      primaryEngine.notPondering();
      primaryEngine.isLoaded = primaryEngine.hasGtpCapability();
    }
    if (Menu.engineMenu != null) {
      Menu.engineMenu.setText(resourceBundle.getString("Menu.noEngine"));
    }
    if (Lizzie.frame != null) {
      Lizzie.frame.invalidateTrackingAnalysis();
      Lizzie.frame.refresh();
    }
    return true;
  }

  /** Application shutdown must also reap engines whose saved entry has just been deleted. */
  public void forceKillAllEngines() {
    List<Leelaz> catalog = engineList;
    cancelBenchmarks();
    for (Leelaz engine : withRemovedEngines(catalog)) {
      // A stop that is under way clears the flag before it ends the process.
      if (engine.isStartedOrClosing() || engine.isBenchmark() || removedEngines.contains(engine)) {
        try {
          engine.forceQuit();
        } catch (Exception ignored) {
        }
      }
    }
    Leelaz primaryEngine = Lizzie.leelaz;
    if (primaryEngine != null) primaryEngine.notPondering();
  }

  /** The engines of a list and those that may still run although no list has them any more. */
  private Set<Leelaz> withRemovedEngines(List<Leelaz> catalog) {
    Set<Leelaz> engines = new java.util.LinkedHashSet<>(catalog);
    engines.addAll(removedEngines);
    Leelaz secondary = Lizzie.leelaz2;
    if (secondary != null) engines.add(secondary);
    return engines;
  }

  /**
   * Stops the engines that a saved list dropped while they ran, because no menu reaches them any
   * more. A selected engine runs until another one is selected. An engine that is being started or
   * that a task holds is not taken away from its owner, but stopped once it has been let go. None is
   * touched during any engine's start, which may still use the previous engines without holding
   * them. Whatever ends one of these states calls this again. May be called under engine locks and
   * on the event thread, so it only starts the work.
   */
  public void stopRemovedEngines() {
    if (removedEngines.isEmpty()) return;
    Thread worker = new Thread(this::stopRemovedEnginesNow, "lizzie-removed-engine-stop");
    worker.setDaemon(true);
    worker.start();
  }

  private void stopRemovedEnginesNow() {
    for (Leelaz engine : removedEngines) {
      if (!canStopRemovedEngine(engine)) continue;
      Leelaz.ExclusiveGtpLifecycleReservation reservation =
          engine.beginExclusiveGtpLifecycleReservation();
      if (reservation == null) {
        engine.runWhenLifecycleIsFree(this::stopRemovedEngines);
        continue;
      }
      try {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          // From here on nothing can select or start it: that takes the reservation or an entry.
          if (!canStopRemovedEngine(engine)) continue;
          if (Lizzie.leelaz2 == engine) {
            // Left over from two-engine mode, which would select it again.
            Lizzie.leelaz2 = null;
            currentEngineNo2 = -1;
          }
        }
        if (engine.isStartedOrClosing()) engine.forceQuit();
        // Not earlier: closing the application meanwhile must still find it.
        removedEngines.remove(engine);
      } catch (RuntimeException | Error failure) {
        failure.printStackTrace();
      } finally {
        reservation.close();
      }
    }
  }

  /** Until its end the secondary stays, because two-engine mode may come back with it. */
  public void beginModePreview(Object preview) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      modePreviews.add(preview);
    }
  }

  /** Called once the mode is the one that stays. */
  public void endModePreview(Object preview) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      modePreviews.remove(preview);
    }
    stopRemovedEngines();
  }

  /** The secondary counts as selected only in two-engine mode, or while that may come back. */
  private boolean canStopRemovedEngine(Leelaz engine) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return !engineStartKeepsCatalog()
          && engine != Lizzie.leelaz
          && (engine != Lizzie.leelaz2
              || !Lizzie.config.isDoubleEngineMode() && modePreviews.isEmpty())
          && !engine.isBeingStarted();
    }
  }

  private boolean cancelPendingBenchmarkSelection(boolean main) {
    EngineSwitchUiSnapshot cancelled;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      EngineSwitchTransaction pending = engineSwitchTransaction.get();
      if (pending == null || pending.main != main || !pending.targetEngine.isBenchmark()) {
        return false;
      }
      cancelled = cancelPendingBenchmarkSelection(pending);
    }
    publishEngineSwitchUiState(cancelled);
    return true;
  }

  /** Called under the selection lock; the caller publishes the result after releasing it. */
  private EngineSwitchUiSnapshot cancelPendingBenchmarkSelection(EngineSwitchTransaction pending) {
    pending.targetEngine.cancelBenchmark();
    EngineSwitchUiSnapshot cancelled = engineSwitchUiTracker.tool(
        pending.uiToken, pending.main, pending.targetIndex,
        engineDisplayNameWithoutCatalogLookup(pending.targetEngine, pending.targetIndex),
        pending.targetEngine, resourceBundle.getString("Benchmark.cancelled")).orElse(null);
    finishEngineSwitchTransaction(pending);
    return cancelled;
  }

  /** Captures the exact tool lifetimes that must finish before application exit. */
  public java.util.concurrent.CompletableFuture<Void> cancelBenchmarks() {
    List<java.util.concurrent.CompletableFuture<?>> completions = new ArrayList<>();
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      EngineSwitchTransaction pending = engineSwitchTransaction.get();
      if (pending != null && pending.targetEngine.isBenchmark()) {
        engineSwitchUiTracker.abandonPending(pending.uiToken, pending.main);
        finishEngineSwitchTransaction(pending);
      }
      java.util.Set<Leelaz> tools = new java.util.LinkedHashSet<>(engineList);
      tools.add(Lizzie.leelaz);
      tools.add(Lizzie.leelaz2);
      for (Leelaz engine : tools) {
        BenchmarkExecution execution = engine == null ? null : engine.benchmarkExecution();
        if (execution != null) {
          execution.cancel();
          completions.add(execution.completion());
        }
      }
    }
    return java.util.concurrent.CompletableFuture.allOf(
        completions.toArray(new java.util.concurrent.CompletableFuture<?>[0]));
  }

  public void reStartEngine() {
    restartFromCatalog(engineList, currentEngineNo, true);
  }

  public void reStartEngine(int index) {
    restartFromCatalog(engineList, index, true);
  }

  public void reStartEngine2() {
    restartFromCatalog(engineList, currentEngineNo2, false);
  }

  private void restartFromCatalog(List<Leelaz> catalog, int index, boolean main) {
    if (main && rejectForegroundEngineStartDuringSetup(true)) return;
    Leelaz foreground = Lizzie.leelaz;
    Leelaz previous = main ? foreground : Lizzie.leelaz2;
    if (previous == null
        || (main && isEmpty)
        || rejectWhileCatalogWaits(true)
        || !canUseCatalog(catalog)
        || index < 0
        || index >= catalog.size()) return;
    Leelaz target = catalog.get(index);
    if (target.isBenchmark()) {
      submitEngineSwitchIfAvailable(catalog, index, main, true, null);
      return;
    }
    if (rejectSameEngineSelection(index, main)) return;
    boolean resumePonder = foreground != null && foreground.isPondering();
    PreparedEngineSwitch prepared;
    try {
      prepared = prepareEngineSwitch(index, main, true, false, null, target, previous);
    } catch (Leelaz.ExactSnapshotRestoreAdmissionException
        | InitialStartupReservationException conflict) {
      refuseWhileEngineInUse();
      return;
    } catch (RuntimeException failure) {
      target.isLoaded = false;
      showEngineSynchronizationFailure(target, failure);
      return;
    }
    EngineLifecycleReservations reservations =
        reservePreparedEngineSwitch(foreground, target, prepared);
    if (reservations == null) {
      if (prepared != null) prepared.initialStartupSynchronization.close();
      refuseWhileEngineInUse();
      return;
    }
    Runnable release = reservations::close;
    if (prepared != null) {
      prepared.lifecycleRestore.switchCatalog = catalog;
      prepared.initialStartupSynchronization.installReservations(reservations);
      release = prepared.initialStartupSynchronization::close;
    }
    boolean accepted;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      accepted = canUseCatalog(catalog);
      if (accepted && prepared != null) {
        prepared.initialStartupSynchronization.afterClose = keepCatalogDuringStart();
        restarts.put(main, prepared.initialStartupSynchronization.admission);
      }
    }
    if (!accepted) {
      release.run();
      return;
    }
    shutdownEngineForRestart(target);
    switchEngineInternal(
        index, main, prepared,
        releaseEngineLifecycleAfterBoardSync(
            foreground, target, main, true, resumePonder, release,
            prepared == null ? null : prepared.lifecycleRestore));
  }

  private void shutdownEngineForRestart(Leelaz engine) {
    try {
      engine.isNormalEnd = true;
      engine.shutdown();
      Thread.sleep(200);
      engine.started = false;
      engine.isLoaded = false;
    } catch (Exception ignored) {
    }
  }

  /** Returns false when it refuses, before it stops any engine. */
  public boolean killOtherEngines() {
    List<Leelaz> catalog = engineList;
    if (rejectWhileCatalogWaits(true) || !canUseCatalog(catalog)) return false;
    for (Leelaz engine : withRemovedEngines(catalog)) {
      if (!canUseCatalog(catalog)) return true;
      if (engine.isStartedOrClosing() || engine.isBenchmark()) {
        if (engine != Lizzie.leelaz)
          try {
            engine.forceQuit();
          } catch (Exception e) {
          }
      }
    }
    currentEngineNo2 = -1;
    return true;
  }

  public void killOtherEngines(int engineBlack, int engineWhite) {
    List<Leelaz> catalog = engineList;
    if (!canUseCatalog(catalog)) return;
    for (int i = 0; i < catalog.size(); i++) {
      if (!canUseCatalog(catalog)) return;
      if (catalog.get(i).isStarted() || catalog.get(i).isBenchmark()) {
        if (i != engineBlack && i != engineWhite) catalog.get(i).normalQuit();
      }
    }
  }

  private boolean killOtherEnginesForTransaction(EngineGameOwnerTransaction transaction) {
    List<Leelaz> catalog = new ArrayList<>(transaction.manager.engineList);
    for (Leelaz engine : catalog) {
      if (engine == null
          || engine == transaction.blackEngine
          || engine == transaction.whiteEngine
          || !engine.isStarted()) {
        continue;
      }
      if (!isCurrentEngineGameTransaction(transaction)) return false;
      engine.normalQuit();
      if (!isCurrentEngineGameTransaction(transaction)) {
        return false;
      }
    }
    return true;
  }

  public void killThisEngines() {
    if (cancelPendingBenchmarkSelection(true) || rejectWhileCatalogWaits(true)) return;
    Leelaz currentForegroundEngine = Lizzie.leelaz;
    Leelaz.ExclusiveGtpLifecycleReservation reservation =
        currentForegroundEngine == null
            ? null
            : currentForegroundEngine.beginExclusiveGtpLifecycleReservation();
    if (currentForegroundEngine != null && reservation == null) {
      refuseWhileEngineInUse();
      return;
    }
    try {
      if (currentForegroundEngine != null && currentForegroundEngine.isBenchmark()) {
        currentForegroundEngine.cancelBenchmark();
        return;
      }
      if (currentForegroundEngine == null || currentForegroundEngine != Lizzie.leelaz
          || awaitsSavedCatalog()) return;
      if (currentForegroundEngine.isStartedOrClosing()) currentForegroundEngine.forceQuit();
      currentEngineNo = -1;
      isEmpty = true;
      Lizzie.leelaz.isLoaded = true;
      Lizzie.leelaz.notPondering();
      Lizzie.leelaz.clearBestMoves();
      Lizzie.frame.invalidateTrackingAnalysis();
    } finally {
      if (reservation != null) {
        reservation.close();
      }
    }
  }

  public void killThisEngines2() {
    Leelaz secondary = Lizzie.leelaz2;
    if (cancelPendingBenchmarkSelection(false)
        || rejectWhileCatalogWaits(true)
        || secondary == null) return;
    if (secondary.isBenchmark()) {
      secondary.cancelBenchmark();
      return;
    }
    turnOffSecondary(secondary);
  }

  private static void turnOffSecondary(Leelaz secondary) {
    secondary.normalQuit();
    forgetSecondary(secondary);
  }

  private static void forgetSecondary(Leelaz secondary) {
    if (Lizzie.leelaz2 == secondary) currentEngineNo2 = -1;
    secondary.notPondering();
    secondary.clearBestMoves();
  }

  /**
   * Turns off a secondary that did not take the board, as it would go on from another one. If it
   * was replaced or started again meanwhile, that brings the board. To be called on the event
   * thread.
   */
  static void turnOffSecondaryWithoutBoard(Leelaz secondary, Object incarnation) {
    if (secondaryInUse() != secondary
        || !secondary.isCurrentLiveEngineIncarnation(incarnation)
        || !secondary.normalQuitIfCurrentIncarnation(incarnation)) {
      return;
    }
    forgetSecondary(secondary);
    if (Menu.engineMenu2 != null) {
      Menu.engineMenu2.setText(Lizzie.resourceBundle.getString("Menu.noEngine"));
    }
  }

  private void refuseWhileEngineInUse() {
    giveUpChangeAwaitingMove();
    showForegroundEngineLeaseInUse();
  }

  /**
   * A change of the engines waits for the move that an engine thinks about, however long that is.
   * If it is in the way of what the user wants then, it is given up, and the user can try again.
   */
  private static void giveUpChangeAwaitingMove() {
    for (Leelaz engine : new Leelaz[] {Lizzie.leelaz, Lizzie.leelaz2}) {
      if (engine != null) engine.giveUpChangeAwaitingMove();
    }
  }

  protected void showForegroundEngineLeaseInUse() {
    Leelaz engine = Lizzie.leelaz;
    long generation = engine == null ? -1L : engine.exclusiveOccupancyPromptGeneration();
    String message =
        Lizzie.resourceBundle.getString("AnalysisSettings.reuseStatus.existing_lease");
    SwingUtilities.invokeLater(
        () -> {
          if (engine != null && generation != engine.exclusiveOccupancyPromptGeneration()) {
            return;
          }
          Utils.showMsg(message);
        });
  }

  boolean abortStartIfPkOccupancyRejected(
      EngineGameOwnerTransaction transaction,
      PkEngineSynchronization blackSynchronization,
      PkEngineSynchronization whiteSynchronization) {
    if (!blackSynchronization.hasFailed() && !whiteSynchronization.hasFailed()) {
      return false;
    }
    failEngineGameTransaction(
        transaction, new IllegalStateException("Engine-game occupancy was rejected"));
    return true;
  }

  /**
   * Switch the Engine by index number
   *
   * @param index engine index
   */
  public void startEngineForPk(int index) {
    startEngineForPkSynchronization(index);
  }

  PkEngineSynchronization startEngineForPkSynchronization(int index) {
    PkEngineSynchronization completion = new PkEngineSynchronization();
    List<Leelaz> catalog = engineList;
    if (!canUseCatalog(catalog) || index < 0 || index >= catalog.size()) {
      completion.fail();
      return completion;
    }
    return startEngineForPkSynchronization(null, index, catalog.get(index), completion, catalog);
  }

  private PkEngineSynchronization startEngineForPkSynchronization(
      EngineGameOwnerTransaction transaction, int index, Leelaz expectedEngine) {
    PkEngineSynchronization completion = new PkEngineSynchronization();
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || transaction.manager != this
          || !isExactCatalogSlot(this, index, expectedEngine)) {
        completion.fail();
        return completion;
      }
    }
    return startEngineForPkSynchronization(transaction, index, expectedEngine, completion, engineList);
  }

  private PkEngineSynchronization startEngineForPkSynchronization(
      EngineGameOwnerTransaction transaction,
      int index,
      Leelaz newEng,
      PkEngineSynchronization completion,
      List<Leelaz> catalog) {
    if (newEng == null || !canUseCatalog(catalog)) {
      completion.fail();
      return completion;
    }
    if (!newEng.hasGtpCapability()) {
      showBenchmarkGtpUnavailable();
      completion.fail();
      return completion;
    }
    newEng.outOfMoveNum = false;
    newEng.blackResignMoveCounts = 0;
    newEng.whiteResignMoveCounts = 0;
    newEng.doublePass = false;
    newEng.resigned = false;
    newEng.isResigning = false;
    newEng.width = Board.boardWidth;
    newEng.height = Board.boardHeight;
    newEng.pkMoveTimeGame = 0;
    Board restoreBoard = Lizzie.board;
    Leelaz proposedRestoreMirror = newEng.resolveLoadSgfMirrorEngine();
    Object retainedLifecycleOwner =
        transaction != null && newEng == transaction.previousPrimary
            ? transaction.retainedForegroundLifecycleOwner
            : null;
    InitialEngineStartupSynchronization lifecycleSynchronization = null;
    try {
      lifecycleSynchronization =
          InitialEngineStartupSynchronization.capturePrepared(
              null,
              newEng,
              proposedRestoreMirror,
              restoreBoard,
              false,
              false,
              retainedLifecycleOwner);
      lifecycleSynchronization.bindEngineGameTransaction(transaction);
      lifecycleSynchronization.acquireReservation();
      lifecycleSynchronization.beginLifecycleCompletionClaim();
      lifecycleSynchronization.completePkSynchronizationAfterClaimRelease(completion);
    } catch (InitialStartupReservationException
        | Leelaz.ExactSnapshotRestoreAdmissionException conflict) {
      if (lifecycleSynchronization != null) {
        lifecycleSynchronization.close();
      }
      refuseWhileEngineInUse();
      completion.fail();
      return completion;
    }
    final InitialEngineStartupSynchronization frozenLifecycleSynchronization =
        lifecycleSynchronization;
    try {
      if (!canUseCatalog(catalog)
          || !runEngineGameStartupCommandStep(transaction, newEng::notPondering)
          || !runEngineGameStartupCommandStep(transaction, newEng::clearBestMoves)) {
        lifecycleSynchronization.close();
        completion.fail();
        return completion;
      }
      newEng.komi = lifecycleSynchronization.pendingRoute.rootKomi.floatValue();
      final boolean alreadyStarted = newEng.isStarted();
      final boolean nameAlreadyRecognized =
          alreadyStarted && newEng.isLoaded() && !newEng.isCheckingName;
      if (!alreadyStarted) {
        try {
          if (!canUseCatalog(catalog)) {
            lifecycleSynchronization.close();
            completion.fail();
            return completion;
          }
          startEngineForPkWithTransactionContext(transaction, newEng, index);
        } catch (IOException failure) {
          failPkEngineSynchronization(
              newEng, transaction, newEng.captureEngineIncarnationFence());
          failure.printStackTrace();
          lifecycleSynchronization.close();
          completion.fail();
          return completion;
        }
      } else if (nameAlreadyRecognized) {
        newEng.canRestoreDymPda = false;
        if (!runEngineGameStartupCommandStep(
                transaction,
                () ->
                    newEng.boardSizeForEngineGame(
                        transaction, newEng.width, newEng.height))
            || !runEngineGameStartupCommandStep(
                transaction, () -> newEng.sendCommand("komi " + newEng.komi))) {
          lifecycleSynchronization.close();
          completion.fail();
          return completion;
        }
        newEng.pkMoveStartTime = System.currentTimeMillis();
      }
      newEng.isResigning = false;
      Object synchronizationIncarnation = newEng.currentEngineIncarnation();
      if (transaction != null
          && !bindEngineGameStartupIncarnation(
              transaction, newEng, synchronizationIncarnation)) {
        lifecycleSynchronization.close();
        completion.fail();
        return completion;
      }
      Runnable syncBoard =
          () -> {
            if (!nameAlreadyRecognized) {
              if (alreadyStarted) {
                newEng.canRestoreDymPda = false;
                if (!runEngineGameStartupCommandStep(
                        transaction,
                        () ->
                            newEng.boardSizeForEngineGame(
                                transaction, newEng.width, newEng.height))
                    || !runEngineGameStartupCommandStep(
                        transaction, () -> newEng.sendCommand("komi " + newEng.komi))) {
                  frozenLifecycleSynchronization.close();
                  completion.fail();
                  return;
                }
                newEng.pkMoveStartTime = System.currentTimeMillis();
              }
            }
            // Frozen exact/root restore owns board reset. Do not send startup stop/clear.
            if (!frozenLifecycleSynchronization.runUntilStableForBoundEngineGame()) {
              frozenLifecycleSynchronization.close();
              completion.fail();
              return;
            }
            frozenLifecycleSynchronization.confirmFinalBoardSynchronization(
                () -> {
                  try {
                    if (newEng.isKataGoPda) {
                      if (!runEngineGameStartupCommandStep(
                          transaction,
                          () -> newEng.sendCommand("dympdacap " + newEng.pdaCap))) {
                        completion.fail();
                        return;
                      }
                    }
                    if (transaction != null
                        && (!isCurrentEngineGameTransaction(transaction)
                            || !newEng.isCurrentLiveEngineIncarnation(
                                synchronizationIncarnation))) {
                      completion.fail();
                      return;
                    }
                    completion.markSuccessful(synchronizationIncarnation);
                  } finally {
                    frozenLifecycleSynchronization.close();
                  }
                },
                detail -> {
                  try {
                    failPkEngineSynchronization(
                        newEng, transaction, synchronizationIncarnation);
                  } finally {
                    frozenLifecycleSynchronization.close();
                  }
                });
          };
      if (transaction == null) {
        Lizzie.frame.clearKataEstimate();
      }
      synchronizePkEngineWhenReady(
          transaction,
          newEng,
          synchronizationIncarnation,
          syncBoard,
          frozenLifecycleSynchronization,
          completion);
    } catch (RuntimeException | Error failure) {
      failPkEngineSynchronization(
          newEng, transaction, newEng.captureEngineIncarnationFence());
      lifecycleSynchronization.close();
      completion.fail();
      return completion;
    }
    return completion;
  }

  private static boolean runEngineGameStartupCommandStep(
      EngineGameOwnerTransaction transaction, Runnable command) {
    if (transaction == null) {
      command.run();
      return true;
    }
    return runEngineGameIoStep(transaction, command);
  }

  private static void startEngineForPkWithTransactionContext(
      EngineGameOwnerTransaction transaction, Leelaz engine, int index) throws IOException {
    if (transaction == null) {
      engine.startEngine(index);
      return;
    }
    AtomicReference<IOException> startFailure = new AtomicReference<>();
    Leelaz.runWithEngineGameStartupCommandContext(
        transaction,
        () -> {
          try {
            engine.startEngine(index);
          } catch (IOException failure) {
            startFailure.set(failure);
          }
        });
    IOException failure = startFailure.get();
    if (failure != null) {
      throw failure;
    }
    recordEngineGameStartupIncarnation(
        transaction, engine, engine.captureEngineIncarnationFence());
  }

  /**
   * Binds the reader generation published by a participant start to its exact pending match.
   * Callers capture the endpoint identity before entering this selection-locked helper, preserving
   * the canonical selection -> endpoint lock order used by activation.
   */
  static boolean recordEngineGameStartupIncarnation(
      EngineGameOwnerTransaction transaction, Leelaz engine, Object startupIncarnation) {
    if (transaction == null || engine == null || startupIncarnation == null) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || (transaction.phase != EngineGamePhase.PREPARING
              && transaction.phase != EngineGamePhase.DISPATCHED)) {
        return false;
      }
      if (engine == transaction.blackEngine
          && isExactCatalogSlot(transaction.manager, transaction.blackIndex, engine)) {
        if (transaction.blackStartupIncarnation != null
            && transaction.blackStartupIncarnation != startupIncarnation) {
          return false;
        }
        transaction.blackStartupIncarnation = startupIncarnation;
        return true;
      }
      if (engine == transaction.whiteEngine
          && isExactCatalogSlot(transaction.manager, transaction.whiteIndex, engine)) {
        if (transaction.whiteStartupIncarnation != null
            && transaction.whiteStartupIncarnation != startupIncarnation) {
          return false;
        }
        transaction.whiteStartupIncarnation = startupIncarnation;
        return true;
      }
      return false;
    }
  }

  boolean finishPkEngineSynchronizations(
      PkEngineSynchronization blackSynchronization, PkEngineSynchronization whiteSynchronization) {
    boolean blackReady = blackSynchronization.await();
    boolean whiteReady = whiteSynchronization.await();
    if (blackReady && whiteReady) {
      return true;
    }
    clearEngineGame();
    return false;
  }

  boolean finishPkEngineSynchronizations(
      EngineGameOwnerTransaction transaction,
      PkEngineSynchronization blackSynchronization,
      PkEngineSynchronization whiteSynchronization) {
    boolean blackReady =
        blackSynchronization.awaitUntil(
            () -> engineGameDeadlineNanos(transaction),
            () -> isCurrentEngineGameTransaction(transaction));
    if (!blackReady) {
      if (isCurrentEngineGameTransaction(transaction)) {
        failEngineGameTransaction(
            transaction,
            new IllegalStateException("Black engine synchronization failed or timed out"));
      }
      return false;
    }
    boolean whiteReady =
        whiteSynchronization.awaitUntil(
            () -> engineGameDeadlineNanos(transaction),
            () -> isCurrentEngineGameTransaction(transaction));
    if (blackReady && whiteReady) {
      Leelaz blackEngine = transaction.blackEngine;
      Leelaz whiteEngine = transaction.whiteEngine;
      Object blackIncarnation = blackSynchronization.successfulIncarnation();
      Object whiteIncarnation = whiteSynchronization.successfulIncarnation();
      boolean exactParticipantsReady = false;
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameTransactionLocked(transaction)) {
          return false;
        }
        if (transaction.phase == EngineGamePhase.DISPATCHED
            && isExactCatalogSlot(
                transaction.manager, transaction.blackIndex, blackEngine)
            && isExactCatalogSlot(
                transaction.manager, transaction.whiteIndex, whiteEngine)
            && (transaction.blackStartupIncarnation == null
                || transaction.blackStartupIncarnation == blackIncarnation)
            && (transaction.whiteStartupIncarnation == null
                || transaction.whiteStartupIncarnation == whiteIncarnation)) {
          AtomicBoolean bothLive = new AtomicBoolean();
          Leelaz.runIfCurrentLiveEngineIncarnations(
              blackEngine,
              blackIncarnation,
              whiteEngine,
              whiteIncarnation,
              () -> bothLive.set(true));
          if (bothLive.get()) {
            transaction.blackIncarnation = blackIncarnation;
            transaction.whiteIncarnation = whiteIncarnation;
            exactParticipantsReady = true;
          }
        }
      }
      if (exactParticipantsReady) {
        return true;
      }
      failEngineGameTransaction(
          transaction,
          new IllegalStateException(
              "Engine-game participants changed before synchronization settled"));
      return false;
    }
    if (isCurrentEngineGameTransaction(transaction)) {
      failEngineGameTransaction(
          transaction,
          new IllegalStateException("White engine synchronization failed or timed out"));
    }
    return false;
  }

  public void clearEngineGame() {
    EngineGameStopClaim stopClaim = invalidateEngineGameTransaction();
    if (stopClaim.transaction != null) {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (retiringEngineGameTransaction == stopClaim.transaction) {
          stopClaim.transaction.externalTerminalOwner = false;
        }
      }
      finishAutomaticEngineGameRetirementIfQuiescent(stopClaim.transaction);
      }
    if (!stopClaim.wasActive && !stopClaim.wasStarting) {
      return;
    }
    if (stopClaim.transaction == null) {
      restoreUiAfterEngineGameStartAbort(inactiveUiToken(stopClaim), null);
    }
  }

  private EngineGameInactiveUiToken inactiveUiToken(EngineGameStopClaim stopClaim) {
    return stopClaim == null
        ? null
        : new EngineGameInactiveUiToken(
            this, stopClaim.plan, stopClaim.invalidationEpoch, null);
  }

  private void restoreUiAfterEngineGameStartAbort() {
    restoreUiAfterEngineGameStartAbort(null, null);
  }

  private void restoreUiAfterEngineGameStartAbort(Runnable afterRestore) {
    restoreUiAfterEngineGameStartAbort(null, afterRestore);
  }

  private void restoreUiAfterEngineGameStartAbort(
      EngineGameInactiveUiToken token, Runnable afterRestore) {
    AtomicBoolean restoreClaimed = new AtomicBoolean();
    Runnable restore =
        () -> {
          if (!restoreClaimed.compareAndSet(false, true)) {
            return;
          }
          ENGINE_GAME_UI_MUTATION_LOCK.lock();
          try {
            if (token != null) {
              synchronized (ENGINE_SELECTION_STATE_LOCK) {
                if (!isCurrentEngineGameInactiveUiTokenLocked(token)) {
                  return;
                }
              }
            }
            Throwable failure = null;
            failure =
                runEngineGameCleanupStep(
                    failure,
                    () -> {
                      if (Lizzie.board != null) {
                        Lizzie.board.isPkBoard = false;
                      }
                    });
            failure =
                runEngineGameCleanupStep(
                    failure,
                    () -> {
                      if (Lizzie.frame != null && Lizzie.frame.isInputRoutingInitialized()) {
                        Lizzie.frame.addInput(true);
                      }
                    });
            failure =
                runEngineGameCleanupStep(
                    failure,
                    () -> {
                      if (LizzieFrame.toolbar != null) {
                        LizzieFrame.toolbar.enableDisabelForEngineGame(true);
                      }
                    });
            failure =
                runEngineGameCleanupStep(
                    failure,
                    () -> {
                      if (Menu.engineMenu != null) {
                        Menu.engineMenu.setEnabled(true);
                      }
                    });
            if (failure != null) {
              failure.printStackTrace();
            }
            notifyEngineGameStartFailed(
                resourceText(
                    "EngineManager.engineGameStartFailed", "Engine game failed to start"));
          } finally {
            try {
              if (afterRestore != null) {
                afterRestore.run();
              }
            } finally {
              ENGINE_GAME_UI_MUTATION_LOCK.unlock();
            }
          }
        };
    if (SwingUtilities.isEventDispatchThread()) {
      restore.run();
    } else {
      try {
        dispatchEngineGameUi(restore);
      } catch (RuntimeException | Error dispatchFailure) {
        // The logical transaction is already terminal. A broken dispatcher must not prevent the
        // remaining UI/input restoration from being attempted.
        restore.run();
        dispatchFailure.printStackTrace();
      }
    }
  }

  private static boolean isCurrentEngineGameInactiveUiTokenLocked(
      EngineGameInactiveUiToken token) {
    return token != null
        && token.manager != null
        && Lizzie.engineManager == token.manager
        && engineGameTransactionSequence == token.inactiveEpoch
        && activeEngineGameTransaction == null
        && retiringEngineGameTransaction == token.expectedRetiring;
  }

  protected void dispatchEngineGameUi(Runnable update) {
    SwingUtilities.invokeLater(update);
  }

  private static Throwable runEngineGameCleanupStep(Throwable firstFailure, Runnable cleanup) {
    try {
      cleanup.run();
    } catch (RuntimeException | Error cleanupFailure) {
      if (firstFailure == null) {
        return cleanupFailure;
      }
      if (firstFailure != cleanupFailure) {
        try {
          firstFailure.addSuppressed(cleanupFailure);
        } catch (RuntimeException | Error ignored) {
        }
      }
    }
    return firstFailure;
  }

  /**
   * Captures one exact failed engine-game endpoint before any reader/OpenCL/remote worker can
   * restart it. Registration is selection-atomic; command-state retirement and transaction failure
   * deliberately happen after releasing the selection lock.
   */
  static EngineGameRecoveryDisposition requestEngineGameParticipantRecovery(
      EngineManager manager,
      Leelaz engine,
      Object failedIncarnation,
      EngineGameRecoveryCause cause) {
    if (manager == null || engine == null || failedIncarnation == null) {
      return EngineGameRecoveryDisposition.NOT_ENGINE_GAME_PARTICIPANT;
    }
    String unsupportedReason = engine.unsupportedEngineReason(failedIncarnation);
    boolean unsupported = unsupportedReason != null;
    EngineGameOwnerTransaction transaction;
    EngineGameDeferredRecovery recovery;
    EngineGameOperationLease preparationLease;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.engineManager != manager) {
        return EngineGameRecoveryDisposition.NOT_ENGINE_GAME_PARTICIPANT;
      }
      EngineGameRecoveryBatch recoveryBatch = activeEngineGameRecoveryBatch;
      transaction = participantTransaction(activeEngineGameTransaction, manager, engine);
      if (transaction == null) {
        transaction = participantTransaction(retiringEngineGameTransaction, manager, engine);
      }
      if (transaction == null && recoveryBatch != null) {
        transaction = participantTransaction(recoveryBatch.transaction, manager, engine);
      }
      if (transaction == null) {
        return EngineGameRecoveryDisposition.NOT_ENGINE_GAME_PARTICIPANT;
      }
      int engineIndex =
          transaction.blackEngine == engine ? transaction.blackIndex : transaction.whiteIndex;
      Object expectedIncarnation =
          transaction.blackEngine == engine
              ? (transaction.blackIncarnation != null
                  ? transaction.blackIncarnation
                  : transaction.blackStartupIncarnation)
              : (transaction.whiteIncarnation != null
                  ? transaction.whiteIncarnation
                  : transaction.whiteStartupIncarnation);
      // A reader from a predecessor generation is handled (suppressed) but may neither fail nor
      // recover the transaction that owns a newer incarnation of the same Leelaz object.
      if (expectedIncarnation == null) {
        // PREPARING owns this participant even before its start publishes a reader binding. A
        // callback from a pre-start/predecessor carrier must not fall through to the ordinary
        // auto-restart path and mutate that pending transaction; its startup/readiness owner will
        // publish or fail the exact generation.
        return EngineGameRecoveryDisposition.HANDLED;
      }
      if (expectedIncarnation != failedIncarnation
          || !isExactCatalogSlot(manager, engineIndex, engine)) {
        return EngineGameRecoveryDisposition.HANDLED;
      }
      recovery = null;
      for (EngineGameDeferredRecovery candidate : transaction.deferredRecoveries) {
        if (candidate.engine == engine && candidate.failedIncarnation == failedIncarnation) {
          recovery = candidate;
          break;
        }
      }
      if (unsupported) {
        // Still fail and retire the exact participant below, but never restart a rejected engine.
        if (recovery != null) {
          transaction.deferredRecoveries.remove(recovery);
          if (recoveryBatch != null) recoveryBatch.recoveries.remove(recovery);
        }
      } else if (recovery == null) {
        recovery =
            new EngineGameDeferredRecovery(
                transaction,
                engineIndex,
                engine,
                failedIncarnation,
                cause == null ? EngineGameRecoveryCause.PROCESS_EXIT : cause);
        transaction.deferredRecoveries.add(recovery);
        if (recoveryBatch != null
            && recoveryBatch.transaction == transaction
            && !recoveryBatch.recoveries.contains(recovery)) {
          recoveryBatch.recoveries.add(recovery);
        }
      } else {
        recovery.mergeCause(cause);
      }
      // Keep a retiring transaction installed until terminal claim plus the exact, non-blocking
      // endpoint reset attempt have both completed. This closes the late-reader race where the
      // physical operation lease reaches zero immediately after recovery registration.
      transaction.operationsInFlight.incrementAndGet();
      preparationLease = new EngineGameOperationLease(transaction);
    }

    String detail =
        unsupported ? unsupportedReason
            : recovery.openClNativeExit
            ? "engine-game OpenCL participant exited"
            : recovery.remoteDisconnect
                ? "engine-game remote participant disconnected"
                : "engine-game participant terminated";
    // Claim terminal ownership before touching the endpoint. This makes failure immediately
    // visible even when a physical writer still owns the command stream. The exact endpoint reset
    // is deliberately non-blocking; a writer/reader/watchdog that still owns the failed carrier
    // performs the later physical settlement through its normal retirement path.
    IllegalStateException terminalFailure = new IllegalStateException(detail);
    try {
      claimTerminalEngineGameTransaction(
          transaction, EngineGamePhase.FAILED, terminalFailure, false);
      try {
        engine.retireEngineGameCommandStateForFailedIncarnation(failedIncarnation, detail);
      } catch (RuntimeException | Error resetFailure) {
        terminalFailure.addSuppressed(resetFailure);
        resetFailure.printStackTrace();
      }
    } finally {
      preparationLease.close();
    }
    return EngineGameRecoveryDisposition.HANDLED;
  }

  private static EngineGameOwnerTransaction participantTransaction(
      EngineGameOwnerTransaction transaction, EngineManager manager, Leelaz engine) {
    return transaction != null
            && transaction.manager == manager
            && (transaction.blackEngine == engine || transaction.whiteEngine == engine)
        ? transaction
        : null;
  }

  public void restartEngineForPk(int index) {
    List<Leelaz> catalog = engineList;
    if (!canUseCatalog(catalog) || index < 0 || index >= catalog.size()) return;
    Leelaz targetEngine = catalog.get(index);
    if (!targetEngine.hasGtpCapability()) {
      showBenchmarkGtpUnavailable();
      return;
    }
    Object failedIncarnation = targetEngine.captureEngineIncarnationFence();
    if (failedIncarnation != null
        && requestEngineGameParticipantRecovery(
                this,
                targetEngine,
                failedIncarnation,
                targetEngine.classifyEngineGameRecoveryCause(failedIncarnation))
            == EngineGameRecoveryDisposition.HANDLED) {
      return;
    }
    // Participant failure belongs to the exact engine-game transaction even when the board is in
    // setup mode. Only the legacy, foreground restart fallback is subject to the setup-mode gate.
    if (targetEngine.classifyEngineGameRecoveryCause(failedIncarnation)
        == EngineGameRecoveryCause.UNSUPPORTED_ENGINE) return;
    if (rejectForegroundEngineStartDuringSetup(true)) return;
    Board restoreBoard = Lizzie.board;
    Leelaz proposedRestoreMirror = targetEngine.resolveLoadSgfMirrorEngine();
    InitialEngineStartupSynchronization lifecycleSynchronization = null;
    try {
      lifecycleSynchronization =
          InitialEngineStartupSynchronization.capturePrepared(
              null, targetEngine, proposedRestoreMirror, restoreBoard, false, false);
      lifecycleSynchronization.acquireReservation();
      lifecycleSynchronization.beginLifecycleCompletionClaim();
    } catch (InitialStartupReservationException
        | Leelaz.ExactSnapshotRestoreAdmissionException conflict) {
      if (lifecycleSynchronization != null) {
        lifecycleSynchronization.close();
      }
      refuseWhileEngineInUse();
      return;
    }
    try {
      restartEngineForPkInternal(catalog, index, targetEngine, lifecycleSynchronization);
    } catch (RuntimeException failure) {
      targetEngine.isLoaded = false;
      lifecycleSynchronization.close();
      throw failure;
    }
  }

  private void restartEngineForPkInternal(
      List<Leelaz> catalog, int index, Leelaz newEng,
      InitialEngineStartupSynchronization lifecycleSynchronization) {
    if (!canUseCatalog(catalog)) {
      lifecycleSynchronization.close();
      return;
    }
    newEng.isLoaded = false;
    newEng.played = false;
    newEng.width = Board.boardWidth;
    newEng.height = Board.boardHeight;
    newEng.komi = lifecycleSynchronization.pendingRoute.rootKomi.floatValue();
    try {
      newEng.startEngine(index);
    } catch (IOException failure) {
      newEng.isLoaded = false;
      failure.printStackTrace();
      lifecycleSynchronization.close();
      return;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (canUseCatalog(catalog)) currentEngineNo = index;
    }
    if (!canUseCatalog(catalog)) {
      lifecycleSynchronization.close();
      return;
    }
    Runnable syncBoard =
        () -> {
          lifecycleSynchronization.runUntilStable(false);
          lifecycleSynchronization.confirmFinalBoardSynchronization(
              () -> {
                try {
                  if (!canUseCatalog(catalog)) return;
                  newEng.nameCmd();
                  newEng.setResponseUpToDate();
                  EngineGamePlan livePlan =
                      activeEngineGameTransaction == null
                          ? null
                          : activeEngineGameTransaction.plan;
                  if (livePlan != null && livePlan.genmove()) {
                    applyPlanTime(livePlan, newEng, index);
                    if (!canUseCatalog(catalog)) return;
                    if (Lizzie.board.getHistory().isBlacksTurn()) {
                      Lizzie.setPrimaryEngine(catalog.get(livePlan.blackIndex()));
                      Lizzie.leelaz.genmoveForPk("b");
                    } else {
                      Lizzie.setPrimaryEngine(catalog.get(livePlan.whiteIndex()));
                      Lizzie.leelaz.genmoveForPk("w");
                    }
                  } else if (livePlan != null && Lizzie.board.getHistory().isBlacksTurn()) {
                    catalog.get(livePlan.blackIndex()).ponder();
                  } else if (livePlan != null) {
                    catalog.get(livePlan.whiteIndex()).ponder();
                  } else {
                    newEng.ponder();
                  }
                } finally {
                  lifecycleSynchronization.close();
                }
              },
              detail -> {
                try {
                  failPkEngineSynchronization(newEng);
                } finally {
                  lifecycleSynchronization.close();
                }
              });
        };
    synchronizePkEngineWhenReady(newEng, syncBoard, lifecycleSynchronization);
  }

  public enum EngineSwitchUiPhase {
    IDLE,
    SWITCHING,
    ACTIVE,
    TOOL,
    FAILED
  }

  /**
   * Immutable presentation state for one primary or secondary engine switch.
   *
   * <p>The committed engine index remains separate from the requested target. A slow startup may
   * therefore show the target immediately without claiming that it is already active. The accessors
   * answer with the slots the engines hold when asked, so a snapshot survives a catalog refresh.
   */
  public static final class EngineSwitchUiSnapshot {
    private final long token;
    private final boolean main;
    private final EngineSwitchUiPhase phase;
    private final int activeIndex;
    private final String activeName;
    private final int targetIndex;
    private final String targetName;
    private final String failureDetail;
    private final int rollbackIndex;
    private final String rollbackName;
    private final Leelaz activeEngineIdentity;
    private final Leelaz targetEngineIdentity;
    private final Leelaz rollbackEngineIdentity;

    private EngineSwitchUiSnapshot(
        long token,
        boolean main,
        EngineSwitchUiPhase phase,
        int activeIndex,
        String activeName,
        int targetIndex,
        String targetName,
        String failureDetail,
        int rollbackIndex,
        String rollbackName,
        Leelaz activeEngineIdentity,
        Leelaz targetEngineIdentity,
        Leelaz rollbackEngineIdentity) {
      this.token = token;
      this.main = main;
      this.phase = phase;
      this.activeIndex = activeIndex;
      this.activeName = activeName == null ? "" : activeName;
      this.targetIndex = targetIndex;
      this.targetName = targetName == null ? "" : targetName;
      this.failureDetail = failureDetail == null ? "" : failureDetail;
      this.rollbackIndex = rollbackIndex;
      this.rollbackName = rollbackName == null ? "" : rollbackName;
      this.activeEngineIdentity = activeEngineIdentity;
      this.targetEngineIdentity = targetEngineIdentity;
      this.rollbackEngineIdentity = rollbackEngineIdentity;
    }

    private static EngineSwitchUiSnapshot idle(boolean main) {
      return new EngineSwitchUiSnapshot(
          0L, main, EngineSwitchUiPhase.IDLE, -1, "", -1, "", "", -1, "", null, null, null);
    }

    public long token() {
      return token;
    }

    public boolean isMain() {
      return main;
    }

    public EngineSwitchUiPhase phase() {
      return phase;
    }

    public int activeIndex() {
      return currentSlot(activeEngineIdentity, activeIndex);
    }

    public String activeName() {
      return activeName;
    }

    public int targetIndex() {
      return currentSlot(targetEngineIdentity, targetIndex);
    }

    public String targetName() {
      return targetName;
    }

    public String failureDetail() {
      return failureDetail;
    }

    public int previousActiveIndex() {
      return currentSlot(rollbackEngineIdentity, rollbackIndex);
    }

    public String previousActiveName() {
      return rollbackName;
    }

    /**
     * Whether a failure is told of the engine that is back in use. One that had no number has no
     * name to show, and then it is told of the engine that did not start. That does not change when
     * an entry is removed later.
     */
    public boolean namesRecoveredEngine() {
      return phase == EngineSwitchUiPhase.FAILED && activeIndex >= 0;
    }

    private Leelaz namedEngine() {
      return namesRecoveredEngine() ? activeEngineIdentity : targetEngineIdentity;
    }
  }

  /** The engine must confirm the board before it is used again, unless its process ends. */
  private record OwedBoard(Leelaz engine, Object incarnation) {}

  /** By the place of the engine, true for the primary. */
  private static final Map<Boolean, OwedBoard> OWED_BOARDS = new ConcurrentHashMap<>();

  private static boolean owesBoard(boolean main, Leelaz engine) {
    OwedBoard owed = OWED_BOARDS.get(main);
    return owed != null && owed.engine == engine;
  }

  /** Whoever takes it brings the engine the board, or puts it back. */
  private static OwedBoard takeOwedBoard(boolean main, Leelaz engine) {
    OwedBoard owed = OWED_BOARDS.get(main);
    return owesBoard(main, engine) && OWED_BOARDS.remove(main, owed) ? owed : null;
  }

  static final class EngineSwitchUiTracker {
    private long sequence;
    private EngineSwitchUiSnapshot primary = EngineSwitchUiSnapshot.idle(true);
    private EngineSwitchUiSnapshot secondary = EngineSwitchUiSnapshot.idle(false);
    private long primaryOwner;
    private long secondaryOwner;

    /** The change has its engines now, sends them the board and asks them whether they have it. */
    synchronized void takeOver(boolean main, long token) {
      if (main) primaryOwner = token;
      else secondaryOwner = token;
    }

    /**
     * Whether a later change of the place has taken the engines over, and still has them. One that
     * was refused, has failed, or does not have its engines yet leaves them to the earlier change.
     */
    synchronized boolean hasTakenOver(boolean main, long earlierToken) {
      EngineSwitchUiSnapshot latest = current(main);
      return latest.token > earlierToken
          && latest.token == (main ? primaryOwner : secondaryOwner)
          && (latest.phase == EngineSwitchUiPhase.SWITCHING
              || latest.phase == EngineSwitchUiPhase.ACTIVE);
    }

    /** The earlier change ends quietly then. The later one can still fail and leave the engine. */
    synchronized boolean hasTakenOver(PreparedLifecycleRestore earlier) {
      boolean main = earlier.engineSwitchUiMain;
      if (!hasTakenOver(main, earlier.engineSwitchUiToken)) return false;
      OWED_BOARDS.put(main, new OwedBoard(earlier.targetEngine, earlier.awaitedTarget));
      return true;
    }

    synchronized EngineSwitchUiSnapshot begin(
        boolean main, int activeIndex, String activeName, int targetIndex, String targetName) {
      return begin(main, activeIndex, activeName, null, targetIndex, targetName, null);
    }

    synchronized EngineSwitchUiSnapshot begin(
        boolean main,
        int activeIndex,
        String activeName,
        Leelaz activeEngine,
        int targetIndex,
        String targetName,
        Leelaz targetEngine) {
      EngineSwitchUiSnapshot next =
          new EngineSwitchUiSnapshot(
              ++sequence,
              main,
              EngineSwitchUiPhase.SWITCHING,
              activeIndex,
              activeName,
              targetIndex,
              targetName,
              "",
              activeIndex,
              activeName,
              activeEngine,
              targetEngine,
              activeEngine);
      set(main, next);
      return next;
    }

    synchronized Optional<EngineSwitchUiSnapshot> succeed(
        long token, boolean main, int targetIndex, String targetName) {
      return succeed(token, main, targetIndex, targetName, null);
    }

    synchronized Optional<EngineSwitchUiSnapshot> succeed(
        long token,
        boolean main,
        int targetIndex,
        String targetName,
        Leelaz targetEngine) {
      return succeed(token, main, targetIndex, targetName, targetEngine, () -> {});
    }

    synchronized Optional<EngineSwitchUiSnapshot> succeed(
        long token,
        boolean main,
        int targetIndex,
        String targetName,
        Leelaz targetEngine,
        Runnable terminalStateCommit) {
      EngineSwitchUiSnapshot current = current(main);
      if (current.token != token || current.phase != EngineSwitchUiPhase.SWITCHING) {
        return Optional.empty();
      }
      terminalStateCommit.run();
      EngineSwitchUiSnapshot next =
          new EngineSwitchUiSnapshot(
              token,
              main,
              EngineSwitchUiPhase.ACTIVE,
              targetIndex,
              targetName,
              targetIndex,
              targetName,
              "",
              current.rollbackIndex,
              current.rollbackName,
              targetEngine,
              targetEngine == null ? current.targetEngineIdentity : targetEngine,
              current.rollbackEngineIdentity);
      set(main, next);
      return Optional.of(next);
    }

    synchronized Optional<EngineSwitchUiSnapshot> tool(
        long token, boolean main, int index, String name, Leelaz engine, String status) {
      EngineSwitchUiSnapshot current = current(main);
      if (current.token != token
          || (current.phase != EngineSwitchUiPhase.SWITCHING
              && current.phase != EngineSwitchUiPhase.TOOL)) {
        return Optional.empty();
      }
      EngineSwitchUiSnapshot next = new EngineSwitchUiSnapshot(
          token, main, EngineSwitchUiPhase.TOOL, index, name, index, name, status,
          current.rollbackIndex, current.rollbackName, engine, engine,
          current.rollbackEngineIdentity);
      set(main, next);
      return Optional.of(next);
    }

    synchronized Optional<EngineSwitchUiSnapshot> fail(
        long token, boolean main, String failureDetail) {
      EngineSwitchUiSnapshot current = current(main);
      if (current.token != token
          || (current.phase != EngineSwitchUiPhase.SWITCHING
              && current.phase != EngineSwitchUiPhase.ACTIVE)) {
        return Optional.empty();
      }
      EngineSwitchUiSnapshot next =
          new EngineSwitchUiSnapshot(
              token,
              main,
              EngineSwitchUiPhase.FAILED,
              current.rollbackIndex,
              current.rollbackName,
              current.targetIndex,
              current.targetName,
              failureDetail,
              current.rollbackIndex,
              current.rollbackName,
              current.rollbackEngineIdentity,
              current.targetEngineIdentity,
              current.rollbackEngineIdentity);
      set(main, next);
      return Optional.of(next);
    }

    synchronized Optional<EngineSwitchUiSnapshot> failPending(
        long token, boolean main, String failureDetail) {
      EngineSwitchUiSnapshot current = current(main);
      if (current.token != token || current.phase != EngineSwitchUiPhase.SWITCHING) {
        return Optional.empty();
      }
      return fail(token, main, failureDetail);
    }

    synchronized Optional<EngineSwitchUiSnapshot> abandonPending(long token, boolean main) {
      EngineSwitchUiSnapshot current = current(main);
      if (current.token != token || current.phase != EngineSwitchUiPhase.SWITCHING) {
        return Optional.empty();
      }
      EngineSwitchUiSnapshot abandoned = EngineSwitchUiSnapshot.idle(main);
      set(main, abandoned);
      return Optional.of(abandoned);
    }

    synchronized EngineSwitchUiSnapshot current(boolean main) {
      return main ? primary : secondary;
    }

    synchronized boolean isCurrent(EngineSwitchUiSnapshot snapshot) {
      return snapshot != null && current(snapshot.main) == snapshot;
    }

    synchronized boolean isSwitching(long token, boolean main) {
      EngineSwitchUiSnapshot current = current(main);
      return current.token == token && current.phase == EngineSwitchUiPhase.SWITCHING;
    }

    private void set(boolean main, EngineSwitchUiSnapshot snapshot) {
      if (main) {
        primary = snapshot;
      } else {
        secondary = snapshot;
      }
    }
  }

  private static final class EngineSwitchTransaction {
    private final boolean main;
    private final int targetIndex;
    private final Leelaz previousEngine;
    private final int previousIndex;
    private final Leelaz targetEngine;
    private final Board decisionBoard;
    private final List<Leelaz> decisionEngineCatalog;
    private volatile Object targetEngineIncarnation;
    private volatile boolean targetEngineIncarnationCaptured;
    private volatile Leelaz decisionPrimaryEngine;
    private volatile long decisionPrimaryGeneration = -1L;
    private volatile long uiToken;
    private volatile Board rollbackBoard;
    private volatile Object rollbackLifecycleOwner;
    private volatile boolean rollbackResumePonder;
    private volatile Leelaz rollbackMirrorEngine;
    private volatile Object rollbackMirrorEngineIncarnation;
    private volatile boolean rollbackMirrorEngineIncarnationCaptured;
    private volatile long rollbackMirrorUiToken = -1L;
    private volatile boolean targetInstalled;
    private volatile boolean targetStartFailureCleanupClaimed;
    private volatile boolean synchronizationFailureSuperseded;

    /**
     * Primary authority published by the exact failed-target rollback. Failure presentation must be
     * fenced to this post-settlement owner rather than the provisional target generation that was
     * required to claim the failure: a successful rollback deliberately advances PRIMARY.
     */
    private volatile Leelaz failurePresentationPrimaryEngine;
    private volatile long failurePresentationPrimaryGeneration = -1L;
    private volatile long failurePresentationUiToken = -1L;
    private final Object completionLock = new Object();
    private boolean completionPublished;
    private Runnable afterCompletion;

    /** Such a change sends the board, but does not ask the engine whether it has it. */
    private boolean selectsSameEngine() {
      return previousEngine != null && previousEngine == targetEngine && previousIndex >= 0;
    }

    private EngineSwitchTransaction(
        boolean main,
        int targetIndex,
        Leelaz previousEngine,
        int previousIndex,
        Leelaz targetEngine,
        Board decisionBoard,
        List<Leelaz> decisionEngineCatalog) {
      this.main = main;
      this.targetIndex = targetIndex;
      this.previousEngine = previousEngine;
      this.previousIndex = previousIndex;
      this.targetEngine = targetEngine;
      this.decisionBoard = decisionBoard;
      this.decisionEngineCatalog = decisionEngineCatalog;
    }

    private void prepareRollback(
        InitialEngineStartupSynchronization synchronization,
        EngineSwitchUiSnapshot mirrorSnapshot) {
      if (synchronization == null) {
        return;
      }
      rollbackBoard = synchronization.board;
      rollbackLifecycleOwner = synchronization.lifecycleOwner;
      rollbackResumePonder = synchronization.resumePonder;
      rollbackMirrorEngine = synchronization.mirrorEngine;
      if (rollbackMirrorEngine != null) {
        rollbackMirrorEngineIncarnation = rollbackMirrorEngine.captureEngineIncarnationFence();
        rollbackMirrorEngineIncarnationCaptured = true;
      }
      rollbackMirrorUiToken =
          mirrorSnapshot != null
                  && mirrorSnapshot.phase == EngineSwitchUiPhase.ACTIVE
                  && mirrorSnapshot.activeEngineIdentity == rollbackMirrorEngine
              ? mirrorSnapshot.token
              : -1L;
    }

    private void runAfterCompletion(Runnable action) {
      if (action == null) {
        return;
      }
      boolean runNow;
      synchronized (completionLock) {
        runNow = completionPublished;
        if (!runNow) {
          if (afterCompletion != null) {
            throw new IllegalStateException("Engine switch completion action is already installed");
          }
          afterCompletion = action;
        }
      }
      if (runNow) {
        action.run();
      }
    }

    private void publishCompletion() {
      Runnable action;
      synchronized (completionLock) {
        if (completionPublished) {
          return;
        }
        completionPublished = true;
        action = afterCompletion;
        afterCompletion = null;
      }
      if (action != null) {
        action.run();
      }
    }
  }

  private static final class InitialManagerStartupAuthority {
    private final long generation;
    private final Board board;
    private volatile EngineManager manager;

    private InitialManagerStartupAuthority(long generation, Board board) {
      this.generation = generation;
      this.board = board;
    }
  }

  /** Immutable authority captured before a synchronization failure mutates engine/UI state. */
  private static final class EngineSynchronizationFailureFence {
    private final Board board;
    private final List<Leelaz> engineCatalog;
    private final EngineSwitchTransaction transaction;
    private final EngineSwitchUiSnapshot switchingSnapshot;
    private final Leelaz engine;
    private final Object engineIncarnation;
    private final Leelaz primaryEngine;
    private final long primaryGeneration;

    private EngineSynchronizationFailureFence(
        Board board,
        List<Leelaz> engineCatalog,
        EngineSwitchTransaction transaction,
        EngineSwitchUiSnapshot switchingSnapshot,
        Leelaz engine,
        Object engineIncarnation,
        Leelaz primaryEngine,
        long primaryGeneration) {
      this.board = board;
      this.engineCatalog = engineCatalog;
      this.transaction = transaction;
      this.switchingSnapshot = switchingSnapshot;
      this.engine = engine;
      this.engineIncarnation = engineIncarnation;
      this.primaryEngine = primaryEngine;
      this.primaryGeneration = primaryGeneration;
    }
  }

  /**
   * Exact authority for owner-scoped readiness work that is not backed by an engine-switch
   * transaction (for example, startup parser post-actions on the already selected primary).
   */
  private static final class TransactionlessEngineSynchronizationFailureFence {
    private final Board board;
    private final List<Leelaz> engineCatalog;
    private final Leelaz engine;
    private final Object engineIncarnation;
    private final boolean main;
    private final int engineIndex;
    private final Leelaz primaryEngine;
    private final long primaryGeneration;
    private final EngineStartupStatus.Snapshot startupStatus;

    private TransactionlessEngineSynchronizationFailureFence(
        Board board,
        List<Leelaz> engineCatalog,
        Leelaz engine,
        Object engineIncarnation,
        boolean main,
        int engineIndex,
        Leelaz primaryEngine,
        long primaryGeneration,
        EngineStartupStatus.Snapshot startupStatus) {
      this.board = board;
      this.engineCatalog = engineCatalog;
      this.engine = engine;
      this.engineIncarnation = engineIncarnation;
      this.main = main;
      this.engineIndex = engineIndex;
      this.primaryEngine = primaryEngine;
      this.primaryGeneration = primaryGeneration;
      this.startupStatus = startupStatus;
    }
  }

  private static final class EngineSynchronizationFailurePresentationLease
      implements AutoCloseable {
    private final Lizzie.EngineAuthorityPresentationLease authorityLease;
    private final Leelaz.EngineIncarnationLease incarnationLease;

    private EngineSynchronizationFailurePresentationLease(
        Lizzie.EngineAuthorityPresentationLease authorityLease,
        Leelaz.EngineIncarnationLease incarnationLease) {
      this.authorityLease = authorityLease;
      this.incarnationLease = incarnationLease;
    }

    @Override
    public void close() {
      Throwable failure = null;
      failure = runLifecycleCleanupStep(failure, incarnationLease::close);
      failure = runLifecycleCleanupStep(failure, authorityLease::close);
      rethrowLifecycleCleanupFailure(failure);
    }
  }

  /** Post-settlement PRIMARY authority for one exact failed switch UI token. */
  private static final class EngineSynchronizationFailurePresentationAuthority {
    private final EngineSwitchTransaction transaction;

    private EngineSynchronizationFailurePresentationAuthority(EngineSwitchTransaction transaction) {
      this.transaction = transaction;
    }
  }

  private static final class InitialEngineStartupCandidate {
    private final int index;
    private final Leelaz engine;
    private final Board board;
    private final boolean boardShapeChanges;

    private InitialEngineStartupCandidate(
        int index, Leelaz engine, Board board, boolean boardShapeChanges) {
      this.index = index;
      this.engine = engine;
      this.board = board;
      this.boardShapeChanges = boardShapeChanges;
    }
  }

  private static final class FailedRollbackRecovery {
    private final EngineSwitchUiSnapshot failedSnapshot;
    private final Leelaz engine;
    private final int engineIndex;
    private final Board board;
    private final Object lifecycleOwner;
    private final boolean resumePonder;
    private final EngineSwitchTransaction failedTransaction;
    private final AtomicReference<Object> analysisOutputBinding = new AtomicReference<>();

    private FailedRollbackRecovery(
        EngineSwitchUiSnapshot failedSnapshot,
        Leelaz engine,
        int engineIndex,
        Board board,
        Object lifecycleOwner,
        boolean resumePonder,
        EngineSwitchTransaction failedTransaction) {
      this.failedSnapshot = failedSnapshot;
      this.engine = engine;
      this.engineIndex = engineIndex;
      this.board = board;
      this.lifecycleOwner = lifecycleOwner;
      this.resumePonder = resumePonder;
      this.failedTransaction = failedTransaction;
    }

    private boolean claimAnalysisOutputBinding(Object binding) {
      if (binding == null) {
        return false;
      }
      Object current = analysisOutputBinding.get();
      return current == binding
          || (current == null
              && analysisOutputBinding.compareAndSet(null, binding));
    }
  }

  private static final class FailedEngineQuarantine {
    private final Leelaz engine;
    private final Object incarnation;
    private final long switchToken;

    private FailedEngineQuarantine(Leelaz engine, Object incarnation, long switchToken) {
      this.engine = engine;
      this.incarnation = incarnation;
      this.switchToken = switchToken;
    }
  }

  @FunctionalInterface
  interface FailedEngineStopThreadFactory {
    Thread create(Runnable stop, String name);
  }

  static void setFailedEngineStopThreadFactoryForTest(FailedEngineStopThreadFactory factory) {
    failedEngineStopThreadFactory = factory == null ? Thread::new : factory;
  }

  /** One lock-consistent view used by every failed-switch status/UI correction. */
  private static final class EngineSelectionAvailability {
    private final Leelaz primary;
    private final Leelaz secondary;
    private final int primaryIndex;
    private final boolean primaryAvailable;
    private final boolean secondaryAvailable;
    private final boolean empty;
    private final boolean engineGame;

    private EngineSelectionAvailability(
        Leelaz primary,
        Leelaz secondary,
        int primaryIndex,
        boolean primaryAvailable,
        boolean secondaryAvailable,
        boolean empty,
        boolean engineGame) {
      this.primary = primary;
      this.secondary = secondary;
      this.primaryIndex = primaryIndex;
      this.primaryAvailable = primaryAvailable;
      this.secondaryAvailable = secondaryAvailable;
      this.empty = empty;
      this.engineGame = engineGame;
    }
  }

  /**
   * A turn is preparing a list or waiting for game retirement, an engine start, a lifecycle or setup
   * mode.
   */
  private volatile boolean catalogUpdatePending;

  private final ReentrantLock catalogUpdateTurn = new ReentrantLock();

  /** Scheduling only. A duplicate EDT request does not invalidate an installed generation. */
  private final AtomicBoolean catalogRefreshOwed = new AtomicBoolean();

  private volatile long installedCatalogGeneration;

  /** The engines that a rebuild stopped, as the list installed next has to replace them. */
  private record StoppedEngines(
      int slot, String primaryId, String primaryName, String secondaryId, String secondaryName,
      boolean resumePonder) {
    /**
     * A single engine goes on with any entry that has its name, its own first. In a pair such an
     * entry is another engine, which may be the secondary.
     */
    private EngineData findPrimary(List<EngineData> entries, boolean pair) {
      EngineData named = null;
      for (EngineData entry : entries) {
        if (pair) {
          boolean secondary = !secondaryId.isBlank() && secondaryId.equals(entry.id);
          if (!secondary && isPrimary(entry)) return entry;
        } else if (entry.name.equals(primaryName)) {
          if (!primaryId.isBlank() && primaryId.equals(entry.id)) return entry;
          if (named == null) named = entry;
        }
      }
      return named;
    }

    private boolean isPrimary(EngineData entry) {
      return isEntryOf(entry, primaryId, primaryName);
    }

    private EngineData findSecondary(List<EngineData> entries, EngineData primary) {
      for (EngineData entry : entries) {
        if (entry != primary && isEntryOf(entry, secondaryId, secondaryName)) return entry;
      }
      return null;
    }
  }

  /**
   * Set from the first engine a rebuild stops until the start of its replacement is accepted. A save
   * in between keeps that rebuild from installing its list; the one that follows still knows what
   * was running. Guarded by the selection lock.
   */
  private volatile StoppedEngines owedReplacement;

  /** Engines that may still run without an entry in the list. */
  private final Set<Leelaz> removedEngines = ConcurrentHashMap.newKeySet();

  /** Dialogs that show a mode which they may still take back. Guarded by the selection lock. */
  private final Set<Object> modePreviews = new java.util.HashSet<>();

  /** Starts without a switch transaction that keep the list. Guarded by the selection lock. */
  private int startsKeepingCatalog;

  /** The last restart of the primary (true) and the secondary. Guarded by the selection lock. */
  private final Map<Boolean, InitialEngineSyncAdmission> restarts = new java.util.HashMap<>();

  /**
   * An engine start has stopped its previous engine, or never had one, so ending it because of a
   * save would leave no engine at all. It keeps the list and the numbers it was accepted with until
   * it has ended, and the list saved meanwhile is installed then. A tool holds its exact entry and
   * finds its number at launch. Under the selection lock.
   */
  private boolean engineStartKeepsCatalog() {
    EngineSwitchTransaction transaction = engineSwitchTransaction.get();
    return startsKeepingCatalog > 0
        || failedRollbackRecovery.get() != null
        || (transaction != null && !transaction.targetEngine.isBenchmark());
  }

  /** Under the selection lock. What it returns must run once, when the start has ended. */
  private Runnable keepCatalogDuringStart() {
    startsKeepingCatalog++;
    return () -> {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        startsKeepingCatalog--;
      }
      installWaitingCatalog();
    };
  }

  /**
   * Runs after a start has given up the list: a list saved meanwhile may be waiting for that, and so
   * may the stop of engines that no list has any more.
   */
  private void installWaitingCatalog() {
    if (awaitsSavedCatalog()) refreshEngineCatalogLater();
    stopRemovedEngines();
  }

  /** Refuses a request made for the list in use, and says why when the saved one has to wait. */
  private boolean rejectWhileCatalogWaits(boolean showConflict) {
    if (!awaitsSavedCatalog()) return false;
    if (showConflict && catalogUpdatePending) refuseWhileEngineInUse();
    else giveUpChangeAwaitingMove();
    return true;
  }

  private static long savedCatalogGeneration() {
    Config config = Lizzie.config;
    return config == null ? 0 : config.engineCatalogGeneration();
  }

  /** A writer may have no explicit refresh, or lose it to a UI exception. Never wait on the writer. */
  public void engineCatalogSaved(long generation) {
    SwingUtilities.invokeLater(
        () -> {
          if (Lizzie.engineManager != this || generation != savedCatalogGeneration()
              || generation == installedCatalogGeneration || catalogUpdatePending) return;
          try {
            refreshEngineCatalog();
          } catch (JSONException | IOException failure) {
            failure.printStackTrace();
          }
        });
  }

  private static boolean isSavedGeneration(long generation) {
    return generation >= 0 && generation == savedCatalogGeneration();
  }

  private boolean canInstallCatalog(long generation) {
    if (isSavedGeneration(generation)) return true;
    catalogRefreshOwed.set(true);
    return false;
  }

  /** Under the selection lock, after publishing the list and both slots, before any UI callback. */
  private void catalogInstalled(long generation) {
    installedCatalogGeneration = generation;
    catalogUpdatePending = false;
    // A newer writer's queued callback may already have seen this turn in progress.
    if (generation != savedCatalogGeneration()) catalogRefreshOwed.set(true);
  }

  private boolean awaitsSavedCatalog() {
    return catalogUpdatePending || !isSavedGeneration(installedCatalogGeneration);
  }

  private boolean canUseCatalog(List<Leelaz> catalog) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return catalog != null && catalog == engineList && !awaitsSavedCatalog();
    }
  }

  private EngineSwitchTransaction tryBeginEngineSwitchTransaction(
      boolean main,
      int targetIndex,
      Leelaz previousEngine,
      int previousIndex,
      Leelaz targetEngine) {
    return changeEngineAuthority(
        () -> {
          if (failedRollbackRecovery.get() != null
              || (targetEngine != null
                  && (targetEngine.isRemovedFromCatalog()
                      || FAILED_ENGINE_QUARANTINES.containsKey(targetEngine)))) {
            return null;
          }
          EngineSwitchTransaction transaction =
              new EngineSwitchTransaction(
                  main,
                  targetIndex,
                  previousEngine,
                  previousIndex,
                  targetEngine,
                  Lizzie.board,
                  engineList);
          if (!engineSwitchTransaction.compareAndSet(null, transaction)) return null;
          owedReplacement = null;
          return transaction;
        });
  }

  private EngineSwitchTransaction tryBeginEngineSwitchTransaction(
      boolean main, int targetIndex, Leelaz targetEngine) {
    return changeEngineAuthority(() -> {
      // A restart has no transaction. While it holds its engine, a selection would be refused only
      // after it has replaced the restart in the tracker, and the restart could not end any more.
      InitialEngineSyncAdmission restart = restarts.get(main);
      if (awaitsSavedCatalog() || (restart != null && restart.isActive())) return null;
      return tryBeginEngineSwitchTransaction(
          main,
          targetIndex,
          main ? Lizzie.leelaz : Lizzie.leelaz2,
          main ? currentEngineNo : currentEngineNo2,
          targetEngine);
    });
  }

  private boolean isCurrentEngineSwitchTransaction(EngineSwitchTransaction transaction) {
    return transaction != null && engineSwitchTransaction.get() == transaction;
  }

  private boolean canExecuteSwitch(EngineSwitchTransaction transaction) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineSwitchTransaction(transaction)) return false;
      if (!transaction.targetEngine.isBenchmark()) {
        return transaction.decisionEngineCatalog == engineList;
      }
      // A tool owns the exact entry and resolves its slot at launch, whatever is saved meanwhile.
      return slotIn(engineList, transaction.targetEngine) >= 0;
    }
  }

  private boolean canExecuteSwitch(PreparedLifecycleRestore restore) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return restore.engineSwitchTransaction == null
          ? restore.switchCatalog == engineList
          : canExecuteSwitch(restore.engineSwitchTransaction);
    }
  }

  /** A newer list is worth more than an accepted switch only while an engine still runs. */
  private boolean canLeavePreviousEngine(List<Leelaz> catalog, Leelaz previous) {
    return previous == null
        || !(previous.isStarted() || previous.isBenchmark())
        || canUseCatalog(catalog);
  }

  private void finishEngineSwitchTransaction(EngineSwitchTransaction transaction) {
    if (transaction != null) {
      engineSwitchTransaction.compareAndSet(transaction, null);
      transaction.publishCompletion();
      installWaitingCatalog();
      failEnginesWithoutTheirBoard();
    }
  }

  /** Once no change is under way, an engine that is back in use without its board cannot stay. */
  private void failEnginesWithoutTheirBoard() {
    if (OWED_BOARDS.isEmpty()) return;
    for (boolean main : new boolean[] {true, false}) {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        EngineSwitchUiPhase phase = engineSwitchUiTracker.current(main).phase;
        if (engineSwitchTransaction.get() != null
            || failedRollbackRecovery.get() != null
            || phase == EngineSwitchUiPhase.SWITCHING) continue;
        // A change that went well has confirmed the engine that is in use now.
        if (phase == EngineSwitchUiPhase.ACTIVE) OWED_BOARDS.remove(main);
        Leelaz engine = main ? Lizzie.leelaz : Lizzie.leelaz2;
        OwedBoard owed = takeOwedBoard(main, engine);
        boolean tells = owed != null && engine.isLoaded();
        if (owed == null || !engine.markUnavailableUnlessReplaced(owed.incarnation)) continue;
        if (!main) rollbackSecondaryEngineSelection(engine, null, -1);
        SwingUtilities.invokeLater(
            () -> {
              publishEngineSwitchUiState(engineSwitchUiTracker.current(main));
              // Whoever has turned it off meanwhile, or ends the app, need not hear of it.
              if (!tells || !engine.isStarted()) return;
              failOtherEngineBoardSynchronization(engine, engineFailedText());
              showEngineSynchronizationFailure(engine, engineFailedText());
            });
      }
    }
  }

  public EngineSwitchUiSnapshot engineSwitchUiSnapshot(boolean main) {
    return engineSwitchUiTracker.current(main);
  }

  /**
   * Whether the other of the two engines is being changed since a later time than the one that is
   * being changed now. It may have been given this one as the other of its pair.
   */
  BooleanSupplier isOtherEngineChangedLater() {
    EngineSwitchUiSnapshot primary = engineSwitchUiSnapshot(true);
    EngineSwitchUiSnapshot secondary = engineSwitchUiSnapshot(false);
    boolean changesPrimary =
        primary.phase == EngineSwitchUiPhase.SWITCHING
            && (secondary.phase != EngineSwitchUiPhase.SWITCHING
                || primary.token > secondary.token);
    long begun = Math.max(primary.token, secondary.token);
    return () -> {
      EngineSwitchUiSnapshot other = engineSwitchUiSnapshot(!changesPrimary);
      return other.phase == EngineSwitchUiPhase.SWITCHING && other.token > begun;
    };
  }

  /** Read-only progress for the exact pending selection; it never decides switch success. */
  public EngineStartupProgress.Snapshot engineSwitchStartupProgress(EngineSwitchUiSnapshot snapshot) {
    EngineSwitchTransaction transaction = engineSwitchTransaction.get();
    if (snapshot == null || snapshot.phase != EngineSwitchUiPhase.SWITCHING
        || !engineSwitchUiTracker.isCurrent(snapshot) || transaction == null
        || transaction.uiToken != snapshot.token || transaction.main != snapshot.main
        || !transaction.targetEngineIncarnationCaptured) {
      return null;
    }
    EngineStartupProgress.Snapshot progress =
        transaction.targetEngine.startupProgressSnapshot(transaction.targetEngineIncarnation);
    return engineSwitchTransaction.get() == transaction && engineSwitchUiTracker.isCurrent(snapshot)
        ? progress : null;
  }

  public boolean isSnapshotActiveEngineAvailable(EngineSwitchUiSnapshot snapshot) {
    if (snapshot == null || snapshot.activeIndex() < 0) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      Leelaz engine = snapshot.activeEngineIdentity;
      Leelaz selected = snapshot.main ? Lizzie.leelaz : Lizzie.leelaz2;
      return engine != null
          && engine == selected
          && engine.started
          && engine.isLoaded
          && snapshot.activeIndex() == (snapshot.main ? currentEngineNo : currentEngineNo2);
    }
  }

  /**
   * Whether what the finished switch of {@code snapshot} says of the engine that it names is out of
   * date. The snapshot stays for those who asked for the switch. A successful one says that the
   * engine has the role, until it is turned off, replaced, or given the other one. The message of a
   * failed one, after which the role may be empty, stays until the engine is gone or has the other.
   */
  public boolean hasSwitchedEngineLostItsRole(EngineSwitchUiSnapshot snapshot) {
    if (snapshot.phase != EngineSwitchUiPhase.ACTIVE
        && snapshot.phase != EngineSwitchUiPhase.FAILED) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      Leelaz engine = snapshot.namedEngine();
      if (engine == null) return false;
      boolean selected = engine == (snapshot.main ? Lizzie.leelaz : Lizzie.leelaz2);
      if (snapshot.phase == EngineSwitchUiPhase.ACTIVE) {
        return !selected || (snapshot.main ? isEmpty || currentEngineNo < 0 : currentEngineNo2 < 0);
      }
      return engine == (snapshot.main ? Lizzie.leelaz2 : Lizzie.leelaz)
          || slotIn(engineList, engine) < 0;
    }
  }

  public boolean isEngineSwitchActive(int index, boolean main) {
    EngineSwitchUiSnapshot snapshot = engineSwitchUiTracker.current(main);
    return snapshot.phase == EngineSwitchUiPhase.ACTIVE
        && snapshot.activeIndex() == index
        && isSnapshotActiveEngineAvailable(snapshot);
  }

  public boolean isEntrySwitchActive(EngineData requested, boolean main) {
    return isEntrySwitchActive(requested, engineSwitchUiTracker.current(main));
  }

  /**
   * Whether the switch of {@code snapshot} ended with the engine that was asked for in use, and it
   * still is. {@code requested} is the entry as it was saved with the request: an edit keeps the id
   * but can start another model or program. A finished switch keeps its phase when its engine ends
   * or its entry is removed. The entry is looked up where it is saved: the installed list and the
   * removal marks of its engines follow a save only after the updates and the engine work before
   * it.
   */
  public boolean isEntrySwitchActive(EngineData requested, EngineSwitchUiSnapshot snapshot) {
    Leelaz engine = snapshot.activeEngineIdentity;
    return snapshot.phase == EngineSwitchUiPhase.ACTIVE
        && isSnapshotActiveEngineAvailable(snapshot)
        && isSameEngineProcess(engine, requested)
        && isSameEngineProcess(engine, EngineThreadPolicy.findSavedEntry(requested.id));
  }

  private long beginEngineSwitchUi(int index, boolean isMain, Leelaz targetEngine) {
    return beginEngineSwitchUiSnapshot(index, isMain, targetEngine).token;
  }

  /** A restart has its engines before it is shown as a change. */
  private long beginRestartUi(int index, boolean isMain, Leelaz engine) {
    long token = beginEngineSwitchUi(index, isMain, engine);
    engineSwitchUiTracker.takeOver(isMain, token);
    return token;
  }

  private EngineSwitchUiSnapshot beginEngineSwitchUiSnapshot(
      int index, boolean isMain, Leelaz targetEngine) {
    return beginEngineSwitchUiSnapshot(
        index, isMain, isMain ? Lizzie.leelaz : Lizzie.leelaz2, targetEngine);
  }

  private EngineSwitchUiSnapshot beginEngineSwitchUiSnapshot(
      int index, boolean isMain, Leelaz activeEngine, Leelaz targetEngine) {
    int activeIndex;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      activeIndex = isMain ? currentEngineNo : currentEngineNo2;
    }
    return beginEngineSwitchUiSnapshot(index, isMain, activeIndex, activeEngine, targetEngine);
  }

  private EngineSwitchUiSnapshot beginEngineSwitchUiSnapshot(
      int index, boolean isMain, int activeIndex, Leelaz activeEngine, Leelaz targetEngine) {
    EngineSwitchUiSnapshot snapshot =
        engineSwitchUiTracker.begin(
            isMain,
            activeIndex,
            engineDisplayNameWithoutCatalogLookup(activeEngine, activeIndex),
            activeEngine,
            index,
            engineDisplayNameWithoutCatalogLookup(targetEngine, index),
            targetEngine);
    publishEngineSwitchUiState(snapshot);
    return snapshot;
  }

  private void completeEngineSwitchUi(long token, int index, boolean isMain, Leelaz targetEngine) {
    if (!isCommittedEngineSelection(isMain, targetEngine, index)) {
      failEngineSwitchUi(
          token, isMain, "Engine selection was not committed at the final synchronization fence");
      return;
    }
    engineSwitchUiTracker
        .succeed(token, isMain, index, engineDisplayName(targetEngine, index), targetEngine)
        .ifPresent(this::publishEngineSwitchUiState);
  }

  private static boolean isCommittedEngineSelection(
      boolean main, Leelaz expectedEngine, int expectedIndex) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (main) {
        return expectedEngine != null
            && Lizzie.leelaz == expectedEngine
            && currentEngineNo == expectedIndex
            && !isEmpty;
      }
      return expectedEngine != null
          && Lizzie.leelaz2 == expectedEngine
          && currentEngineNo2 == expectedIndex;
    }
  }

  private void completeEngineSwitchUi(PreparedLifecycleRestore lifecycleRestore) {
    if (lifecycleRestore == null || lifecycleRestore.engineSwitchUiToken <= 0L) {
      return;
    }
    completeEngineSwitchUi(
        lifecycleRestore.engineSwitchUiToken,
        lifecycleRestore.engineSwitchUiIndex,
        lifecycleRestore.engineSwitchUiMain,
        lifecycleRestore.targetEngine);
  }

  private void failEngineSwitchUi(long token, boolean isMain) {
    failEngineSwitchUi(token, isMain, engineFailedText());
  }

  private void failEngineSwitchUi(long token, boolean isMain, String detail) {
    engineSwitchUiTracker.fail(token, isMain, detail).ifPresent(this::settleFailedEngineSwitchUi);
  }

  private void failPendingEngineSwitchUi(long token, boolean isMain) {
    engineSwitchUiTracker
        .failPending(token, isMain, engineFailedText())
        .ifPresent(this::settleFailedEngineSwitchUi);
  }

  private void settleFailedEngineSwitchUi(EngineSwitchUiSnapshot failed) {
    EngineSwitchTransaction failedTransaction = installedTransactionFor(failed);
    AtomicReference<FailedTargetSettlement> targetSettlement = new AtomicReference<>();
    runFailedSwitchCleanup(
        () ->
            targetSettlement.set(
                claimAndRollbackFailedTarget(failed, failedTransaction)));
    FailedTargetSettlement settledTarget = targetSettlement.get();
    boolean failedTargetWasSelected = settledTarget != null;
    FailedRollbackRecovery rollbackRecovery =
        failed.main && failedTargetWasSelected
            ? beginFailedRollbackRecovery(failed, failedTransaction)
            : null;
    EngineSelectionAvailability availability = captureEngineSelectionAvailability();
    runFailedSwitchCleanup(
        () -> correctEngineStartupStatusAfterFailedSwitch(failed.failureDetail, availability));
    runFailedSwitchCleanup(() -> correctPdaAfterFailedSwitch(availability));
    publishEngineSwitchUiState(failed);
    dispatchFailedRollbackRecovery(rollbackRecovery);
    dispatchFailedEngineStop(
        settledTarget == null ? null : settledTarget.runtimeStop, failed.token);
    failEnginesWithoutTheirBoard();
  }

  private EngineSwitchTransaction installedTransactionFor(EngineSwitchUiSnapshot failed) {
    EngineSwitchTransaction transaction = engineSwitchTransaction.get();
    if (failed == null || transaction == null || !transaction.targetInstalled) {
      return null;
    }
    boolean directTarget =
        transaction.uiToken == failed.token
            && transaction.main == failed.main
            && transaction.targetEngine == failed.targetEngineIdentity;
    boolean primaryMirror =
        !transaction.main
            && failed.main
            && transaction.rollbackMirrorEngine == failed.targetEngineIdentity
            && transaction.rollbackMirrorUiToken == failed.token;
    return directTarget || primaryMirror ? transaction : null;
  }

  private FailedTargetSettlement claimAndRollbackFailedTarget(
      EngineSwitchUiSnapshot failed, EngineSwitchTransaction transaction) {
    if (failed == null || failed.targetEngineIdentity == null || transaction == null) {
      return null;
    }
    boolean directTarget =
        transaction.targetEngine == failed.targetEngineIdentity
            && transaction.main == failed.main;
    Object expectedIncarnation =
        directTarget
            ? transaction.targetEngineIncarnation
            : transaction.rollbackMirrorEngineIncarnation;
    boolean incarnationCaptured =
        directTarget
            ? transaction.targetEngineIncarnationCaptured
            : transaction.rollbackMirrorEngineIncarnationCaptured;
    int expectedIndex = directTarget ? transaction.targetIndex : failed.targetIndex;
    if (!incarnationCaptured) {
      return null;
    }
    return changeSelection(failed.main, () -> {
      if (Lizzie.engineManager != this
          || failed.targetEngineIdentity != (failed.main ? Lizzie.leelaz : Lizzie.leelaz2)
          || !isExactCatalogSlot(this, expectedIndex, failed.targetEngineIdentity)) {
        return null;
      }
      Leelaz target = failed.targetEngineIdentity;
      AtomicReference<FailedTargetSettlement> settlement = new AtomicReference<>();
      Runnable exactRollback =
          () -> {
            Runnable runtimeStop;
            if (directTarget && transaction.targetStartFailureCleanupClaimed) {
              // A start-attempt failure capability already owns every resource published by this
              // exact invocation.  Roll back the provisional selection here, but do not create a
              // second process/reader shutdown owner for the same incarnation.
              runtimeStop = null;
            } else if (expectedIncarnation == null) {
              target.isLoaded = false;
              runtimeStop = null;
            } else {
              runtimeStop =
                  quarantineUnavailableEngineLocked(
                      target, expectedIncarnation, failed.token);
            }
            rollbackEngineSelectionAfterFailedSwitch(failed);
            captureFailurePresentationPrimaryAuthorityLocked(
                transaction, failed.token);
            settlement.set(new FailedTargetSettlement(runtimeStop));
          };
      if (failed.main) {
        if (expectedIncarnation == null) {
          if (!target.runIfEngineIncarnationFenceUnchanged(null, exactRollback)) {
            return null;
          }
        } else {
          long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(target);
          if (primaryGeneration < 0L
              || !Lizzie.runIfPrimaryEngine(
                  target,
                  primaryGeneration,
                  () ->
                      target.runIfEngineIncarnationFenceUnchanged(
                          expectedIncarnation, exactRollback))) {
            return null;
          }
        }
      } else {
        target.runIfEngineIncarnationFenceUnchanged(
            expectedIncarnation, exactRollback);
      }
      return settlement.get();
    });
  }

  /**
   * Caller holds selection state after publishing the PRIMARY owner represented by this failure.
   */
  private static void captureFailurePresentationPrimaryAuthorityLocked(
      EngineSwitchTransaction transaction, long uiToken) {
    if (transaction == null || transaction.uiToken != uiToken) {
      return;
    }
    Leelaz presentationPrimary = Lizzie.leelaz;
    long presentationPrimaryGeneration =
        Lizzie.capturePrimaryEngineGeneration(presentationPrimary);
    if (presentationPrimaryGeneration < 0L) {
      return;
    }
    transaction.failurePresentationPrimaryEngine = presentationPrimary;
    transaction.failurePresentationPrimaryGeneration = presentationPrimaryGeneration;
    transaction.failurePresentationUiToken = uiToken;
  }

  private static final class FailedTargetSettlement {
    private final Runnable runtimeStop;

    private FailedTargetSettlement(Runnable runtimeStop) {
      this.runtimeStop = runtimeStop;
    }
  }

  private static void runFailedSwitchCleanup(Runnable cleanup) {
    if (cleanup == null) {
      return;
    }
    try {
      cleanup.run();
    } catch (RuntimeException | Error cleanupFailure) {
      cleanupFailure.printStackTrace();
    }
  }

  /**
   * Caller holds {@link #ENGINE_SELECTION_STATE_LOCK}; returned shutdown remains incarnation-safe.
   */
  private static Runnable quarantineUnavailableEngineLocked(Leelaz target, long token) {
    if (target == null) {
      return null;
    }
    return quarantineUnavailableEngineLocked(target, target.currentEngineIncarnation(), token);
  }

  /** Caller holds {@link #ENGINE_SELECTION_STATE_LOCK}; rejects a stale runtime capability. */
  private static Runnable quarantineUnavailableEngineLocked(
      Leelaz target, Object expectedIncarnation, long token) {
    if (target == null
        || expectedIncarnation == null
        || FAILED_ENGINE_QUARANTINES.containsKey(target)) {
      return null;
    }
    // Caller holds selection state; acquire the engine arbitration lock second so a rebind cannot
    // slip between the incarnation check and the unavailable publication.
    if (!target.markUnavailableIfCurrentIncarnation(expectedIncarnation)) {
      return null;
    }
    FailedEngineQuarantine quarantine =
        new FailedEngineQuarantine(target, expectedIncarnation, token);
    FAILED_ENGINE_QUARANTINES.put(target, quarantine);
    return new FailedEngineStopCapability(quarantine);
  }

  private static final class FailedEngineStopCapability implements Runnable {
    private final FailedEngineQuarantine quarantine;
    private final AtomicBoolean settled = new AtomicBoolean();

    private FailedEngineStopCapability(FailedEngineQuarantine quarantine) {
      this.quarantine = quarantine;
    }

    @Override
    public void run() {
      if (!settled.compareAndSet(false, true)) {
        return;
      }
      Leelaz target = quarantine.engine;
      try {
        Leelaz.ExactNormalQuitClaim shutdownClaim;
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          if (FAILED_ENGINE_QUARANTINES.get(target) != quarantine
              || target == Lizzie.leelaz
              || target == Lizzie.leelaz2
              || target.isLoaded) {
            return;
          }
          // Selection publication and exact-incarnation shutdown claim share one short critical
          // section. Cleanup happens below after releasing the global selection lock.
          shutdownClaim = target.claimFailedRuntimeQuitIfCurrentIncarnation(quarantine.incarnation);
        }
        if (shutdownClaim != null) {
          try {
            shutdownClaim.finish();
          } catch (RuntimeException | Error cleanupFailure) {
            cleanupFailure.printStackTrace();
          }
        }
      } finally {
        releaseQuarantine();
      }
    }

    private void schedulingFailed(Throwable failure) {
      if (!settled.compareAndSet(false, true)) {
        return;
      }
      Leelaz.ExactNormalQuitClaim shutdownClaim = null;
      try {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          Leelaz target = quarantine.engine;
          if (FAILED_ENGINE_QUARANTINES.get(target) == quarantine
              && target != Lizzie.leelaz
              && target != Lizzie.leelaz2
              && !target.isLoaded) {
            shutdownClaim =
                target.claimFailedRuntimeQuitIfCurrentIncarnation(quarantine.incarnation);
          }
        }
        if (shutdownClaim != null) {
          shutdownClaim.finish();
        }
      } catch (RuntimeException | Error cleanupFailure) {
        if (cleanupFailure != failure) {
          try {
            failure.addSuppressed(cleanupFailure);
          } catch (RuntimeException | Error ignored) {
            // Retain the scheduling failure if suppression itself is unavailable.
          }
        }
      } finally {
        releaseQuarantine();
      }
    }

    private void releaseQuarantine() {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (FAILED_ENGINE_QUARANTINES.get(quarantine.engine) == quarantine) {
          FAILED_ENGINE_QUARANTINES.remove(quarantine.engine);
        }
      }
    }
  }

  static void publishStoppedEngineIconIfCurrent(Leelaz engine, Object expectedIncarnation) {
    if (engine == null || expectedIncarnation == null) {
      return;
    }
    EngineManager expectedManager;
    boolean main;
    int expectedIndex;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      expectedManager = Lizzie.engineManager;
      if (expectedManager == null) {
        return;
      }
      if (engine == Lizzie.leelaz) {
        main = true;
        expectedIndex = currentEngineNo;
      } else if (engine == Lizzie.leelaz2) {
        main = false;
        expectedIndex = currentEngineNo2;
      } else {
        return;
      }
      if (!isExactCatalogSlot(expectedManager, expectedIndex, engine)) {
        return;
      }
    }

    Runnable iconMutation =
        () -> {
          synchronized (ENGINE_SELECTION_STATE_LOCK) {
            if (Lizzie.engineManager != expectedManager
                || engine != (main ? Lizzie.leelaz : Lizzie.leelaz2)
                || expectedIndex != (main ? currentEngineNo : currentEngineNo2)
                || !isExactCatalogSlot(expectedManager, expectedIndex, engine)) {
              return;
            }
            Menu currentMenu = LizzieFrame.menu;
            if (currentMenu != null) {
              if (main) {
                currentMenu.changeEngineIcon(expectedIndex, 0);
              } else {
                currentMenu.changeEngineIcon2(expectedIndex, 0);
              }
            }
          }
        };
    Runnable update =
        () -> {
          Leelaz.EngineRuntimeUiLease lease =
              engine.claimEngineRuntimeUiLeaseIfCurrent(expectedIncarnation);
          if (lease == null) {
            return;
          }
          try {
            iconMutation.run();
          } finally {
            lease.close();
          }
        };
    dispatchEnginePresentationUpdate(update);
  }

  static void publishStartedEngineIconIfCurrent(Leelaz engine, Object expectedIncarnation) {
    publishRunningEngineIconIfCurrent(engine, expectedIncarnation, 1);
  }

  static void publishReadyEngineIconIfCurrent(Leelaz engine, Object expectedIncarnation) {
    publishRunningEngineIconIfCurrent(engine, expectedIncarnation, 2);
  }

  private static void publishRunningEngineIconIfCurrent(
      Leelaz engine, Object expectedIncarnation, int iconMode) {
    if (engine == null
        || expectedIncarnation == null
        || !engine.allowsGlobalEnginePresentation(expectedIncarnation)) {
      return;
    }
    EngineManager expectedManager;
    boolean main;
    int expectedIndex;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      expectedManager = Lizzie.engineManager;
      if (expectedManager == null) {
        return;
      }
      if (engine == Lizzie.leelaz) {
        main = true;
        expectedIndex = currentEngineNo;
      } else if (engine == Lizzie.leelaz2) {
        main = false;
        expectedIndex = currentEngineNo2;
      } else {
        return;
      }
      if (!isExactCatalogSlot(expectedManager, expectedIndex, engine)) {
        return;
      }
    }
    Runnable iconMutation =
        () -> {
          synchronized (ENGINE_SELECTION_STATE_LOCK) {
            if (Lizzie.engineManager != expectedManager
                || engine != (main ? Lizzie.leelaz : Lizzie.leelaz2)
                || expectedIndex != (main ? currentEngineNo : currentEngineNo2)
                || !isExactCatalogSlot(expectedManager, expectedIndex, engine)) {
              return;
            }
            Menu currentMenu = LizzieFrame.menu;
            if (currentMenu != null) {
              if (main) {
                currentMenu.changeEngineIcon(expectedIndex, iconMode);
              } else {
                currentMenu.changeEngineIcon2(expectedIndex, iconMode);
              }
            }
          }
        };
    Runnable update =
        () -> {
          Leelaz.EngineRuntimeUiLease lease =
              engine.claimEnginePresentationLeaseIfCurrent(expectedIncarnation, iconMode == 2);
          if (lease == null) {
            return;
          }
          try {
            iconMutation.run();
          } finally {
            lease.close();
          }
        };
    dispatchEnginePresentationUpdate(update);
  }

  private static void dispatchEnginePresentationUpdate(Runnable update) {
    // Presentation callbacks claim a non-blocking incarnation lease before inspecting selection
    // state, but never retain the endpoint monitor while doing so. Deferring an EDT caller that
    // already owns selection state prevents either monitor from being nested in the other order.
    if (SwingUtilities.isEventDispatchThread()
        && !Thread.holdsLock(ENGINE_SELECTION_STATE_LOCK)) {
      update.run();
    } else {
      SwingUtilities.invokeLater(update);
    }
  }

  private static boolean isExactCatalogSlot(
      EngineManager manager, int index, Leelaz expectedEngine) {
    return manager != null
        && manager.engineList != null
        && index >= 0
        && index < manager.engineList.size()
        && manager.engineList.get(index) == expectedEngine;
  }

  /**
   * The number {@code engine} has in the installed catalog now, or -1 when its entry was removed. A
   * catalog refresh moves entries but keeps their engine objects, so hold the engine and ask here
   * whenever its number is needed. {@code recorded} answers for an engine that had no number (-1)
   * and for one that no catalog has listed yet.
   */
  static int currentSlot(Leelaz engine, int recorded) {
    EngineManager manager = Lizzie.engineManager;
    List<Leelaz> catalog = manager == null ? null : manager.engineList;
    if (engine == null || recorded < 0 || catalog == null) return recorded;
    int slot = slotIn(catalog, engine);
    return slot < 0 && engine.savedEntryId.isBlank() ? recorded : slot;
  }

  private static int slotIn(List<Leelaz> catalog, Leelaz engine) {
    for (int i = 0; engine != null && i < catalog.size(); i++) {
      if (catalog.get(i) == engine) return i;
    }
    return -1;
  }

  static EngineRuntimeUiFence captureEngineRuntimeUiFence(
      Leelaz engine, Object expectedIncarnation) {
    if (engine == null || expectedIncarnation == null) {
      return null;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      EngineManager manager = Lizzie.engineManager;
      if (manager == null) {
        return null;
      }
      boolean main;
      int index;
      long primaryGeneration = -1L;
      if (engine == Lizzie.leelaz) {
        main = true;
        index = currentEngineNo;
        primaryGeneration = Lizzie.capturePrimaryEngineGeneration(engine);
        if (primaryGeneration < 0L) {
          return null;
        }
      } else if (engine == Lizzie.leelaz2) {
        main = false;
        index = currentEngineNo2;
      } else {
        return null;
      }
      if (!isExactCatalogSlot(manager, index, engine)) {
        return null;
      }
      return new EngineRuntimeUiFence(
          manager, engine, expectedIncarnation, main, index, primaryGeneration);
    }
  }

  static final class EngineRuntimeUiFence {
    private final EngineManager manager;
    private final Leelaz engine;
    private final Object expectedIncarnation;
    private final boolean main;
    private final int index;
    private final long primaryGeneration;

    private EngineRuntimeUiFence(
        EngineManager manager,
        Leelaz engine,
        Object expectedIncarnation,
        boolean main,
        int index,
        long primaryGeneration) {
      this.manager = manager;
      this.engine = engine;
      this.expectedIncarnation = expectedIncarnation;
      this.main = main;
      this.index = index;
      this.primaryGeneration = primaryGeneration;
    }

    boolean publishTerminalDiagnosticIfCurrent(String diagnostic) {
      if (diagnostic == null) {
        return false;
      }
      AtomicReference<Leelaz.EngineRuntimeUiLease> presentationLease = new AtomicReference<>();
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (Lizzie.engineManager != manager
            || engine != (main ? Lizzie.leelaz : Lizzie.leelaz2)
            || index != (main ? currentEngineNo : currentEngineNo2)
            || !isExactCatalogSlot(manager, index, engine)) {
          return false;
        }
        if (main) {
          Lizzie.runIfPrimaryEngine(
              engine,
              primaryGeneration,
              () ->
                  presentationLease.set(
                      engine.claimEngineRuntimeUiLeaseIfCurrent(expectedIncarnation)));
        } else {
          presentationLease.set(engine.claimEngineRuntimeUiLeaseIfCurrent(expectedIncarnation));
        }
      }
      Leelaz.EngineRuntimeUiLease lease = presentationLease.get();
      if (lease == null) {
        return false;
      }
      try {
        engine.tryToDignosticForTerminalReader(
            diagnostic, main, primaryGeneration, expectedIncarnation);
        return true;
      } finally {
        lease.close();
      }
    }
  }

  private static Runnable quarantineStaleInitialEngineIncarnation(
      Leelaz engine, Object expectedIncarnation, long token) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (engine == null || engine == Lizzie.leelaz || engine == Lizzie.leelaz2) {
        return null;
      }
      return quarantineUnavailableEngineLocked(engine, expectedIncarnation, token);
    }
  }

  private static void dispatchFailedEngineStop(Runnable stop, long token) {
    if (stop == null) {
      return;
    }
    // A reader/fence callback is just as latency-sensitive as Swing's EDT: transaction completion
    // and rollback recovery may be waiting for this callback to return. Always isolate process
    // shutdown because normalQuit can block on reader/process teardown for an unbounded interval.
    try {
      Thread cleanup =
          failedEngineStopThreadFactory.create(stop, "lizzie-failed-engine-stop-" + token);
      cleanup.setDaemon(true);
      cleanup.start();
    } catch (RuntimeException | Error schedulingFailure) {
      if (stop instanceof FailedEngineStopCapability) {
        ((FailedEngineStopCapability) stop).schedulingFailed(schedulingFailure);
      }
      schedulingFailure.printStackTrace();
    }
  }

  private static EngineSelectionAvailability captureEngineSelectionAvailability() {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      Leelaz primary = Lizzie.leelaz;
      Leelaz secondary = Lizzie.leelaz2;
      return new EngineSelectionAvailability(
          primary,
          secondary,
          currentEngineNo,
          primary != null && primary.started && primary.isLoaded,
          secondary != null && secondary.started && secondary.isLoaded,
          isEmpty,
          occupiesEngineGameAdmission());
    }
  }

  private void correctEngineStartupStatusAfterFailedSwitch(String detail) {
    correctEngineStartupStatusAfterFailedSwitch(detail, captureEngineSelectionAvailability());
  }

  private void correctEngineStartupStatusAfterFailedSwitch(
      String detail, EngineSelectionAvailability availability) {
    if (availability != null
        && !availability.empty
        && availability.primaryIndex >= 0
        && availability.primaryAvailable) {
      Lizzie.engineStartupStatus.ready();
      return;
    }
    Lizzie.engineStartupStatus.failed(
        "EngineStartup.failed",
        "AI failed to start - click to repair",
        detail == null ? engineFailedText() : detail);
  }

  private void correctPdaAfterFailedSwitch() {
    correctPdaAfterFailedSwitch(captureEngineSelectionAvailability());
  }

  private void correctPdaAfterFailedSwitch(EngineSelectionAvailability availability) {
    if (availability == null) {
      return;
    }
    Leelaz active;
    boolean show;
    if (availability.engineGame) {
      active =
          availability.primaryAvailable
              ? availability.primary
              : availability.secondaryAvailable ? availability.secondary : null;
      show =
          (availability.primaryAvailable && availability.primary.isKataGoPda)
              || (availability.secondaryAvailable && availability.secondary.isKataGoPda);
    } else {
      active = availability.primaryAvailable ? availability.primary : null;
      show = availability.primaryAvailable && availability.primary.isKataGoPda;
    }
    if (LizzieFrame.menu != null) {
      LizzieFrame.menu.showPdaForEngine(active, show);
    }
  }

  void rollbackEngineSelectionAfterFailedSwitch(EngineSwitchUiSnapshot failed) {
    if (failed == null || failed.phase != EngineSwitchUiPhase.FAILED) {
      return;
    }
    Leelaz rollbackEngine = failed.rollbackEngineIdentity;
    if (failed.main) {
      // A stopped/stale previous owner is not routable until it has been restored to the current
      // Board and acknowledged the final synchronization fence.
      rollbackPrimaryEngineSelection(failed.targetEngineIdentity, null, -1);
    } else {
      boolean rollbackAvailable =
          rollbackEngine != null && rollbackEngine.started && rollbackEngine.isLoaded
              && isExactCatalogSlot(this, failed.previousActiveIndex(), rollbackEngine);
      rollbackSecondaryEngineSelection(
          failed.targetEngineIdentity,
          rollbackAvailable ? rollbackEngine : null,
          rollbackAvailable ? failed.previousActiveIndex() : -1);
    }
  }

  private FailedRollbackRecovery beginFailedRollbackRecovery(
      EngineSwitchUiSnapshot failed, EngineSwitchTransaction transaction) {
    Leelaz rollbackEngine = failed == null ? null : failed.rollbackEngineIdentity;
    if (rollbackEngine == null || failed.previousActiveIndex() < 0) {
      return null;
    }
    Board rollbackBoard = transaction != null ? transaction.rollbackBoard : Lizzie.board;
    Object lifecycleOwner = transaction != null ? transaction.rollbackLifecycleOwner : null;
    boolean resumePonder = transaction != null && transaction.rollbackResumePonder;
    if (rollbackBoard == null || rollbackBoard != Lizzie.board || Lizzie.engineManager != this) {
      return null;
    }
    FailedRollbackRecovery recovery =
        new FailedRollbackRecovery(
            failed,
            rollbackEngine,
            failed.previousActiveIndex(),
            rollbackBoard,
            lifecycleOwner,
            resumePonder,
            transaction);
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!failedRollbackRecovery.compareAndSet(null, recovery)) {
          return null;
        }
        rollbackEngine.suppressGlobalEnginePresentationUntilPhysicalAnalysisOwnership();
      }
    } finally {
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
    return recovery;
  }

  private void clearFailedRollbackRecovery(FailedRollbackRecovery recovery) {
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (failedRollbackRecovery.get() != recovery) {
          return;
        }
        recovery.engine.abandonAnalysisOutputRecovery(
            recovery.analysisOutputBinding.get(), recovery);
        failedRollbackRecovery.compareAndSet(recovery, null);
      }
    } finally {
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
    installWaitingCatalog();
    failEnginesWithoutTheirBoard();
  }

  /**
   * Promotes the exact recovery stream and removes its global gate as one canonical
   * analysis-mutation -> selection -> binding commit. No ordinary writer or game admission can
   * observe a cleared recovery barrier while its fresh physical owner is still a tombstone.
   */
  private boolean completeFailedRollbackRecovery(
      FailedRollbackRecovery recovery, boolean requireFreshOwner) {
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        Object recoveryBinding =
            recovery == null ? null : recovery.analysisOutputBinding.get();
        if (!isCurrentFailedRollbackRecoveryLocked(recovery)
            || Lizzie.leelaz != recovery.engine
            || currentEngineNo != recovery.engineIndex) {
          return false;
        }
        long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(recovery.engine);
        if (primaryGeneration < 0L) {
          return false;
        }
        AtomicBoolean completed = new AtomicBoolean();
        boolean primaryCurrent =
            Lizzie.runIfPrimaryEngine(
                recovery.engine,
                primaryGeneration,
                () ->
                    completed.set(
                        recovery.engine.completeAnalysisOutputRecovery(
                            recoveryBinding,
                            recovery,
                            requireFreshOwner,
                            () ->
                                isCurrentFailedRollbackRecoveryLocked(recovery)
                                    && Lizzie.leelaz == recovery.engine
                                    && currentEngineNo == recovery.engineIndex
                                    && !isEmpty
                                    && recovery.analysisOutputBinding.get() == recoveryBinding
                                    && failedRollbackRecovery.compareAndSet(recovery, null))));
        boolean ended = primaryCurrent && completed.get();
        if (ended) installWaitingCatalog();
        return ended;
      }
    } finally {
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
  }

  private void dispatchFailedRollbackRecovery(FailedRollbackRecovery recovery) {
    if (recovery == null) {
      return;
    }
    AtomicBoolean dispatchClaimed = new AtomicBoolean(false);
    java.util.function.Consumer<Throwable> settleSchedulingFailure =
        schedulingFailure -> {
          if (!dispatchClaimed.compareAndSet(false, true)) {
            return;
          }
          schedulingFailure.printStackTrace();
          finishFailedRollbackRecovery(
              recovery,
              null,
              Leelaz.safeFailureDetail(
                  schedulingFailure, "rollback recovery scheduling failed"));
        };
    Runnable work =
        () -> {
          if (!dispatchClaimed.compareAndSet(false, true)) {
            return;
          }
          if (!isCurrentFailedRollbackRecovery(recovery)) {
            clearFailedRollbackRecovery(recovery);
            return;
          }
          runFailedSwitchCleanup(() -> runFailedRollbackRecovery(recovery));
        };
    Runnable dispatch =
        () -> {
          if (!SwingUtilities.isEventDispatchThread()) {
            work.run();
            return;
          }
          try {
            Thread worker =
                createFailedRollbackRecoveryWorker(
                    work,
                    "lizzie-failed-engine-rollback-" + recovery.failedSnapshot.token);
            configureFailedRollbackRecoveryWorker(worker);
            startFailedRollbackRecoveryWorker(worker);
          } catch (RuntimeException | Error schedulingFailure) {
            settleSchedulingFailure.accept(schedulingFailure);
          }
        };
    try {
      if (recovery.failedTransaction == null) {
        dispatch.run();
      } else {
        recovery.failedTransaction.runAfterCompletion(dispatch);
      }
    } catch (RuntimeException | Error schedulingFailure) {
      settleSchedulingFailure.accept(schedulingFailure);
    }
  }

  protected Thread createFailedRollbackRecoveryWorker(Runnable work, String name) {
    return new Thread(work, name);
  }

  protected void configureFailedRollbackRecoveryWorker(Thread worker) {
    worker.setDaemon(true);
  }

  protected void startFailedRollbackRecoveryWorker(Thread worker) {
    worker.start();
  }

  private void runFailedRollbackRecovery(FailedRollbackRecovery recovery) {
    InitialEngineStartupSynchronization synchronization = null;
    try {
      if (!isCurrentFailedRollbackRecovery(recovery)) {
        clearFailedRollbackRecovery(recovery);
        return;
      }
      // An empty board may still have the komi of the engine that failed.
      recovery.board.takeEngineKomi(recovery.engine.orikomi);
      synchronization =
          InitialEngineStartupSynchronization.captureRollback(
              recovery.engine, recovery.board, recovery.resumePonder, recovery.lifecycleOwner);
      synchronization.beginLifecycleCompletionClaim();
      if (!isCurrentFailedRollbackRecovery(recovery)) {
        finishFailedRollbackRecovery(recovery, synchronization, "Engine catalog changed");
        return;
      }
      if (!recovery.engine.isStarted()) {
        recovery.engine.isLoaded = false;
        recovery.engine.startEngineForAnalysisOutputRecovery(recovery, recovery.engineIndex);
      }
      Object recoveryBinding =
          recovery.engine.authorizeAnalysisOutputRecoveryForCurrentBinding(recovery);
      if (!recovery.claimAnalysisOutputBinding(recoveryBinding)) {
        throw new IllegalStateException(
            "Previous engine changed reader binding during rollback restore");
      }
      if (!waitForEngineSynchronizationReadiness(recovery.engine)) {
        throw new IllegalStateException("Previous engine was unavailable during rollback restore");
      }
      synchronization.runUntilStable();
      InitialEngineStartupSynchronization completed = synchronization;
      completed.confirmFinalBoardSynchronization(
          () -> finishFailedRollbackRecovery(recovery, completed, null),
          detail -> finishFailedRollbackRecovery(recovery, completed, detail));
    } catch (IOException | RuntimeException | Error failure) {
      finishFailedRollbackRecovery(recovery, synchronization, engineSwitchFailureDetail(failure));
    }
  }

  private boolean isCurrentFailedRollbackRecovery(FailedRollbackRecovery recovery) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return isCurrentFailedRollbackRecoveryLocked(recovery);
    }
  }

  private boolean isCurrentFailedRollbackRecoveryLocked(FailedRollbackRecovery recovery) {
    return recovery != null
        && failedRollbackRecovery.get() == recovery
        && recovery.board == Lizzie.board
        && Lizzie.engineManager == this
        && isExactCatalogSlot(this, recovery.engineIndex, recovery.engine)
        && (Lizzie.leelaz == null || Lizzie.leelaz == recovery.engine);
  }

  private boolean publishFailedRollbackPrimary(
      FailedRollbackRecovery recovery, Object recoveryBinding) {
    return changePrimarySelection(ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK, () -> {
        if (!isCurrentFailedRollbackRecoveryLocked(recovery)
            || Lizzie.leelaz != null
            || currentEngineNo != -1
            || !isEmpty) {
          return false;
        }
        long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(null);
        if (primaryGeneration < 0L) {
          return false;
        }
        AtomicBoolean published = new AtomicBoolean();
        boolean primaryCurrent =
            Lizzie.runIfPrimaryEngineWithMutation(
                null,
                primaryGeneration,
                primaryMutation ->
                    recovery.engine.tryRunIfCurrentLiveRecoveryBinding(
                        recoveryBinding,
                        recovery,
                        () -> {
                          if (!isCurrentFailedRollbackRecoveryLocked(recovery)
                              || Lizzie.leelaz != null
                              || currentEngineNo != -1
                              || !isEmpty
                              || recovery.analysisOutputBinding.get() != recoveryBinding) {
                            return;
                          }
                          primaryMutation.replaceWith(recovery.engine);
                          currentEngineNo = recovery.engineIndex;
                          isEmpty = false;
                          captureFailurePresentationPrimaryAuthorityLocked(
                              recovery.failedTransaction, recovery.failedSnapshot.token);
                          published.set(true);
                        }));
        return primaryCurrent && published.get();
    });
  }

  private void finishFailedRollbackRecovery(
      FailedRollbackRecovery recovery,
      InitialEngineStartupSynchronization synchronization,
      String failureDetail) {
    Runnable rollbackRuntimeStop = null;
    boolean recoveryCompleted = false;
    // Begins before the primary is back, so it asks the secondary for no move in between.
    recovery.engine.beginMissedMoveRestore();
    try {
      if (!isCurrentFailedRollbackRecovery(recovery)) {
        return;
      }
      Object recoveryBinding = recovery.analysisOutputBinding.get();
      if (failureDetail == null
          && (recovery.engine.isCheckingName
              || !recovery.engine.isCurrentLiveEngineIncarnation(recoveryBinding))) {
        failureDetail = "Previous engine died before rollback recovery was committed";
      }
      if (failureDetail == null
          && !publishFailedRollbackPrimary(recovery, recoveryBinding)) {
        failureDetail = "Primary owner changed during rollback recovery";
      }
      if (failureDetail == null) {
        try {
          boolean requireFreshOwner =
              recovery.resumePonder
                  && Lizzie.frame != null
                  && !Lizzie.frame.isPlayingAgainstLeelaz
                  && !Lizzie.config.notStartPondering;
          Lizzie.initializeAfterVersionCheck(false, recovery.engine, recovery.resumePonder);
          // A deferred capability probe cannot write until this completion claim releases its
          // endpoints, and the dispatcher may not have written yet what it was left. Keep output
          // quarantined until that later physical analysis write.
          if (!completeFailedRollbackRecovery(
              recovery, requireFreshOwner && !recovery.engine.isInitializationAnalysisDeferred())) {
            throw new IllegalStateException(
                "Rollback engine changed before analysis ownership commit");
          }
          recoveryCompleted = true;
          takeOwedBoard(true, recovery.engine);
        } catch (RuntimeException | Error finalInitializationFailure) {
          failRecoveredPrimaryFinalInitialization(recovery, finalInitializationFailure);
          return;
        }
        publishEngineSwitchUiState(recovery.failedSnapshot);
      } else {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          recovery.engine.isLoaded = false;
          rollbackRuntimeStop =
              quarantineUnavailableEngineLocked(recovery.engine, recovery.failedSnapshot.token);
        }
        correctEngineStartupStatusAfterFailedSwitch(failureDetail);
        correctPdaAfterFailedSwitch();
        publishEngineSwitchUiState(recovery.failedSnapshot);
      }
    } finally {
      try {
        if (synchronization != null) {
          synchronization.close();
        }
      } finally {
        try {
          if (!recoveryCompleted) {
            clearFailedRollbackRecovery(recovery);
          }
        } finally {
          if (rollbackRuntimeStop != null) {
            dispatchFailedEngineStop(rollbackRuntimeStop, recovery.failedSnapshot.token);
          }
          boolean restoreSecondary = recoveryCompleted;
          Runnable restore =
              () ->
                  runFailedSwitchCleanup(
                      () -> restoreSecondaryAfterFailedPrimary(recovery, restoreSecondary));
          // The secondary comes first. If it is done before this recovery has let go of the
          // primary, the primary refuses its own restore, and neither engine goes on from there.
          if (recoveryCompleted) synchronization.runAfterCompletionRelease(restore);
          else restore.run();
        }
      }
    }
  }

  /**
   * The secondary got no moves since the switch of the primary began. The previous primary has been
   * restored without it, so that it comes back even if the secondary refuses the position.
   */
  private static void restoreSecondaryAfterFailedPrimary(
      FailedRollbackRecovery recovery, boolean recovered) {
    Leelaz primary = recovery.engine;
    boolean handedOver = false;
    try {
      synchronized (recovery.board) {
        Leelaz secondary = secondaryInUse();
        if (!recovered
            || secondary == null
            || secondary == primary
            || Lizzie.board != recovery.board
            || Lizzie.leelaz != primary) {
          return;
        }
        handedOver = true;
        recovery.board.resendMoveToEachEngine(
            primary,
            secondary,
            confirmed -> AwaitedEngineMove.missedMoveRestoreEnded(primary, confirmed));
      }
    } finally {
      if (!handedOver) primary.endMissedMoveRestore(recovered);
    }
  }

  /** The secondary that follows the board, or null. */
  static Leelaz secondaryInUse() {
    Leelaz secondary =
        Lizzie.config != null && Lizzie.config.isDoubleEngineMode() ? Lizzie.leelaz2 : null;
    return secondary != null
            && secondary.hasGtpCapability()
            && secondary.isStarted()
            && secondary.isLoaded()
        ? secondary
        : null;
  }

  private void failRecoveredPrimaryFinalInitialization(
      FailedRollbackRecovery recovery, Throwable failure) {
    if (recovery == null || recovery.engine == null) {
      return;
    }
    Leelaz engine = recovery.engine;
    Runnable runtimeStop = changePrimarySelection(() -> {
      engine.isLoaded = false;
      if (Lizzie.engineManager == this && Lizzie.leelaz == engine) {
        Lizzie.setPrimaryEngine(null);
        currentEngineNo = -1;
        isEmpty = true;
        captureFailurePresentationPrimaryAuthorityLocked(
            recovery.failedTransaction, recovery.failedSnapshot.token);
      }
      return quarantineUnavailableEngineLocked(engine, recovery.failedSnapshot.token);
    });
    String detail = engineSwitchFailureDetail(failure);
    runFailedSwitchCleanup(
        () ->
            engine.markLifecycleBoardSynchronizationFailed(
                detail, engine.hasUnrestoredReadBoardGmaState()));
    runFailedSwitchCleanup(() -> correctEngineStartupStatusAfterFailedSwitch(detail));
    runFailedSwitchCleanup(this::correctPdaAfterFailedSwitch);
    publishEngineSwitchUiState(recovery.failedSnapshot);
    runFailedSwitchCleanup(() -> showEngineSynchronizationFailure(engine, failure));
    dispatchFailedEngineStop(runtimeStop, recovery.failedSnapshot.token);
  }

  private static void publishPrimarySelectionState(Leelaz engine, int index, boolean empty) {
    changePrimarySelection(() -> {
      Lizzie.setPrimaryEngine(engine);
      currentEngineNo = index;
      isEmpty = empty;
      return null;
    });
  }

  static void runEngineGameStateMutation(Runnable mutation) {
    if (mutation == null) {
      return;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      mutation.run();
    }
  }

  static void resetEngineGameTransactionStateForTest() {
    EngineGameRecoveryBatch recoveryBatch;
    Set<EngineManager> managersWithInstanceRecovery =
        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.engineManager != null) {
        managersWithInstanceRecovery.add(Lizzie.engineManager);
      }
      if (activeEngineGameTransaction != null && activeEngineGameTransaction.manager != null) {
        managersWithInstanceRecovery.add(activeEngineGameTransaction.manager);
      }
      if (retiringEngineGameTransaction != null && retiringEngineGameTransaction.manager != null) {
        managersWithInstanceRecovery.add(retiringEngineGameTransaction.manager);
      }
      recoveryBatch = activeEngineGameRecoveryBatch;
      if (recoveryBatch != null
          && recoveryBatch.transaction != null
          && recoveryBatch.transaction.manager != null) {
        managersWithInstanceRecovery.add(recoveryBatch.transaction.manager);
      }
      activeEngineGameTransaction = null;
      retiringEngineGameTransaction = null;
      activeEngineGameRecoveryBatch = null;
      engineGameTransactionSequence++;
    }
    for (EngineManager manager : managersWithInstanceRecovery) {
      manager.failedRollbackRecovery.set(null);
      manager.pendingEngineGameSave = null;
    }
    if (recoveryBatch != null && recoveryBatch.current != null) {
      Thread worker = recoveryBatch.current.worker;
      if (worker != null) {
        worker.interrupt();
      }
      closeDeferredEngineGameRecoverySynchronization(recoveryBatch.current);
    }
    Lizzie.engineGame.resetForTest();

  }
  static EngineGameOwnerTransaction activeEngineGameTransactionForTest() {
    return activeEngineGameTransaction;
  }


  static EngineGameOwnerTransaction beginEngineGameTransaction(
      EngineManager manager,
      EngineGamePlan plan,
      Long expectedInactiveEpoch,
      boolean publishGameInfo) {
    Leelaz expectedPrimary = Lizzie.leelaz;
    long expectedPrimaryGeneration = Lizzie.capturePrimaryEngineGeneration(expectedPrimary);
    return beginEngineGameTransaction(
        manager,
        plan,
        expectedInactiveEpoch,
        null,
        expectedPrimary,
        expectedPrimaryGeneration,
        null);
  }

  private static EngineGameOwnerTransaction beginEngineGameTransaction(
      EngineManager manager,
      EngineGamePlan plan,
      Long expectedInactiveEpoch,
      EngineGameModule productModule,
      Leelaz expectedPrimary,
      long expectedPrimaryGeneration,
      Object retainedForegroundLifecycleOwner) {
    if (manager == null || plan == null) {
      return null;
    }
    long timeoutMillis = Math.max(1L, manager.engineGameStartupTimeoutMillis(plan));
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    long now = System.nanoTime();
    long deadlineNanos = now > Long.MAX_VALUE - timeoutNanos ? Long.MAX_VALUE : now + timeoutNanos;
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    try {
      if (ordinaryAnalysisOutputMutationInProgress) {
        return null;
      }
      ENGINE_GAME_UI_MUTATION_LOCK.lock();
      try {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          if (Lizzie.engineManager != manager
              || activeEngineGameTransaction != null
              || retiringEngineGameTransaction != null
              || activeEngineGameRecoveryBatch != null
              || manager.pendingEngineGameSave != null
              || manager.failedRollbackRecovery.get() != null
              || manager.awaitsSavedCatalog()) {
            return null;
          }
          if (expectedInactiveEpoch != null
              && engineGameTransactionSequence != expectedInactiveEpoch.longValue()) {
            return null;
          }
          long currentPrimaryGeneration = Lizzie.capturePrimaryEngineGeneration(expectedPrimary);
          if (expectedPrimaryGeneration < 0L
              || currentPrimaryGeneration != expectedPrimaryGeneration) {
            return null;
          }
          int blackIndex = plan.blackIndex();
          int whiteIndex = plan.whiteIndex();
          List<Leelaz> catalog = manager.engineList;
          if (catalog == null
              || blackIndex < 0
              || whiteIndex < 0
              || blackIndex >= catalog.size()
              || whiteIndex >= catalog.size()) {
            return null;
          }
          Leelaz blackEngine = catalog.get(blackIndex);
          Leelaz whiteEngine = catalog.get(whiteIndex);
          if (blackEngine == null || whiteEngine == null || blackEngine == whiteEngine
              || !blackEngine.hasGtpCapability() || !whiteEngine.hasGtpCapability()) {
            return null;
          }
          EngineGameOwnerTransaction transaction =
              new EngineGameOwnerTransaction(
                  manager,
                  plan,
                  engineGameTransactionSequence + 1,
                  blackIndex,
                  blackEngine,
                  whiteIndex,
                  whiteEngine,
                  expectedPrimary,
                  expectedPrimaryGeneration,
                  retainedForegroundLifecycleOwner,
                  deadlineNanos);
          // From here on, as the game may end before it has set any of them.
          if (!plan.genmove()) transaction.parameters = manager.engineGameParameterSession;
          if (!manager.canUseCatalog(catalog)) return null;
          if (productModule != null) {
            if (Lizzie.engineGame != productModule
                || !productModule.publishOwnerIfStarting(
                    plan, product -> publishEngineGameOwner(transaction, product))) return null;
          } else {
            EngineGameTransaction product =
                Lizzie.engineGame == null ? null : Lizzie.engineGame.transaction();
            if (product != null && product.plan() != plan) product = null;
            publishEngineGameOwner(transaction, product);
          }
          return transaction;
        }
      } finally {
        ENGINE_GAME_UI_MUTATION_LOCK.unlock();
      }
    } finally {
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
  }

  private static void publishEngineGameOwner(
      EngineGameOwnerTransaction owner, EngineGameTransaction product) {
    attachEngineGameBindings(owner, product);
    engineGameTransactionSequence = owner.epoch;
    activeEngineGameTransaction = owner;
    owner.retirementCompleted.thenRun(
        () -> {
          Board shown = Lizzie.board;
          if (shown != null) shown.goOnWithAnalysisAfterEngineGame();
        });
    isEmpty = false;
  }

  private static void attachEngineGameBindings(
      EngineGameOwnerTransaction owner, EngineGameTransaction product) {
    EngineGamePlan plan = owner.plan;
    EngineGamePlayMode playMode = plan.playMode();
    EngineGameSideLimits blackLimits = plan.blackLimits();
    EngineGameSideLimits whiteLimits = plan.whiteLimits();
    int maxMoves = plan.maxMoveLimitEnabled() ? plan.maxMoves() : 0;
    ParticipantBinding black =
        ParticipantBinding.of(
            product,
            EngineGameSide.BLACK,
            owner.blackIndex,
            blackLimits,
            playMode,
            maxMoves);
    ParticipantBinding white =
        ParticipantBinding.of(
            product,
            EngineGameSide.WHITE,
            owner.whiteIndex,
            whiteLimits,
            playMode,
            maxMoves);
    owner.blackBinding = black;
    owner.whiteBinding = white;
    owner.product = product;
    if (product != null) {
      product.attach(LifecycleBinding.ofOwner(owner), black, white);
    }
  }

  private static double resignWinrate(Double value) {
    return value == null ? 10.0 : value;
  }

  public static EngineGameKomiState engineGameKomiState(Object ownerToken) {
    return ownerToken instanceof EngineGameOwnerTransaction owner ? owner.komiState : null;
  }

  /** A stopped batch restores its engines after retirement, independently of an unfinished save. */
  public static void restoreStoppedEngineGameParameters(Object ownerToken) {
    if (!(ownerToken instanceof EngineGameOwnerTransaction owner)) return;
    EngineGameParameterSession parameters = owner.parameters;
    if (parameters != null) {
      owner.retirementCompleted.thenRun(parameters::restoreAsync);
    }
  }

  /** Accepts one current-game intent; only the worker below performs protocol I/O. */
  public static boolean reviseEngineGameKomi(
      Object ownerToken, double target, Runnable onChange) {
    if (!(ownerToken instanceof EngineGameOwnerTransaction owner) || !Double.isFinite(target)) {
      return false;
    }
    Board board;
    BoardHistoryList history;
    boolean start;
    owner.mutationLock.lock();
    try {
      if (!isCurrentEngineGameTransaction(owner) || owner.phase != EngineGamePhase.ACTIVE
          || Lizzie.board == null) {
        return false;
      }
      board = Lizzie.board;
      history = board.getHistory();
      EngineGameKomiState old = owner.komiState;
      if (old != null && old.failure() != null) return false;
      start = old == null || !old.pending();
      double applied = history.getGameInfo().getKomi();
      if (start && target == applied) return true;
      owner.komiState = new EngineGameKomiState(applied, target, true, null);
    } finally {
      owner.mutationLock.unlock();
    }
    onChange.run();
    if (start) {
      boolean dispatched = owner.searchUpdates.submit(
          "engine-game-komi-" + owner.epoch,
          () -> runEngineGameKomiUpdate(owner, board, history, onChange));
      if (!dispatched && owner.phase == EngineGamePhase.FAILED) {
        failEngineGameKomiUpdate(owner, "Could not schedule engine-game komi update", onChange);
      }
      return dispatched;
    }
    return true;
  }

  private static void runEngineGameKomiUpdate(
      EngineGameOwnerTransaction owner, Board board, BoardHistoryList history, Runnable onChange) {
    try {
      // The current genmove may complete. Its successor records the pending side instead of
      // starting another request because paused() includes the komi update barrier.
      while (isCurrentEngineGameTransaction(owner) && owner.isGenmove()
          && !owner.genmovePauseSettled()) {
        Thread.sleep(10L);
      }
      if (!isCurrentEngineGameTransaction(owner)) return;
      confirmEngineGameKomiParticipants(owner, null);
      long deadline = System.nanoTime()
          + TimeUnit.MILLISECONDS.toNanos(owner.manager.engineGameStartupTimeoutMillis());
      // Drain admitted move continuations and their responses. This worker owns one lease.
      while (isCurrentEngineGameTransaction(owner) && owner.operationsInFlight.get() > 1) {
        if (System.nanoTime() >= deadline) {
          throw new IllegalStateException("Timed out waiting for the current engine-game turn");
        }
        Thread.sleep(10L);
      }
      if (!isCurrentEngineGameTransaction(owner)) return;
      BoardHistoryNode node = history.getCurrentHistoryNode();
      long boardRevision = board.getContextRevision();
      owner.mutationLock.lock();
      try {
        owner.searchRevision++;
      } finally {
        owner.mutationLock.unlock();
      }
      while (isCurrentEngineGameTransaction(owner)) {
        double target;
        owner.mutationLock.lock();
        try {
          if (!isCurrentEngineGameTransaction(owner)) return;
          target = owner.komiState.target();
          owner.komiUnconfirmed = target != owner.komiState.applied();
        } finally {
          owner.mutationLock.unlock();
        }
        if (target != owner.komiState.applied()) {
          confirmEngineGameKomiParticipants(owner, target);
        }
        boolean resume;
        boolean again;
        owner.mutationLock.lock();
        try {
          if (!isCurrentEngineGameTransaction(owner)) return;
          synchronized (board) {
            if (Lizzie.board != board || board.getHistory() != history
                || history.getCurrentHistoryNode() != node
                || board.getContextRevision() != boardRevision) {
              throw new IllegalStateException("Engine-game position changed during komi update");
            }
            if (!owner.blackEngine.isCurrentLiveEngineIncarnation(owner.blackIncarnation)
                || !owner.whiteEngine.isCurrentLiveEngineIncarnation(owner.whiteIncarnation)) {
              throw new IllegalStateException("Engine-game participant changed during komi update");
            }
            history.getGameInfo().setKomiNoMenu(target);
            history.getGameInfo().changeKomi();
            owner.blackEngine.komi = (float) target;
            owner.whiteEngine.komi = (float) target;
            board.clearBestMovesAfter(history.getStart());
            EngineGameKomiState requested = owner.komiState;
            again = requested.target() != target;
            owner.komiState = new EngineGameKomiState(target, requested.target(), again, null);
            owner.komiUnconfirmed = false;
            resume = !again && !owner.paused && (owner.product == null || !owner.product.paused());
          }
        } finally {
          owner.mutationLock.unlock();
        }
        onChange.run();
        if (!again) {
          if (resume && isCurrentEngineGameTransaction(owner)) continueEngineGame(owner);
          return;
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      if (isCurrentEngineGameTransaction(owner)) {
        failEngineGameKomiUpdate(owner, "Komi update interrupted", onChange);
      }
    } catch (RuntimeException failure) {
      if (isCurrentEngineGameTransaction(owner) || owner.phase == EngineGamePhase.FAILED) {
        failEngineGameKomiUpdate(owner, failure.getMessage(), onChange);
      }
    } finally {
      if (owner.komiState != null && owner.komiState.pending()
          && owner.phase == EngineGamePhase.FAILED) {
        Throwable cause = owner.terminalFailure;
        failEngineGameKomiUpdate(owner,
            cause == null ? "Engine-game komi update failed" : cause.getMessage(), onChange);
      }
      if (owner.komiUnconfirmed && !isCurrentEngineGameTransaction(owner)) {
        // This worker's operation lease keeps retirement closed while physical cleanup runs off
        // EDT.
        boolean interrupted = Thread.interrupted();
        try {
          Throwable cleanupFailure = runEngineGameCleanupStep(null,
              () -> owner.blackEngine.forceQuitIfCurrentIncarnation(owner.blackIncarnation));
          cleanupFailure = runEngineGameCleanupStep(cleanupFailure,
              () -> owner.whiteEngine.forceQuitIfCurrentIncarnation(owner.whiteIncarnation));
          if (cleanupFailure != null) appendEngineGameTerminalFailure(owner, cleanupFailure);
        } finally {
          if (interrupted) Thread.currentThread().interrupt();
        }
      }
    }
  }

  private static void confirmEngineGameKomiParticipants(
      EngineGameOwnerTransaction owner, Double target) throws InterruptedException {
    String command = target == null ? null : "komi " + (target == 0.0 ? "0" : target);
    EngineGameParticipantCommands.confirmAll(
        owner,
        List.of(
            new EngineGameParticipantCommands.Leg(
                "Black", owner.blackEngine, owner.blackIncarnation, command, null),
            new EngineGameParticipantCommands.Leg(
                "White", owner.whiteEngine, owner.whiteIncarnation, command, null)));
  }

  private static void failEngineGameKomiUpdate(
      EngineGameOwnerTransaction owner, String detail, Runnable onChange) {
    detail = detail == null ? "Engine-game komi update failed" : detail;
    owner.mutationLock.lock();
    try {
      EngineGameKomiState old = owner.komiState;
      if (old == null || old.failure() != null) return;
      owner.komiState = new EngineGameKomiState(old.applied(), old.applied(), false, detail);
      owner.paused = true;
    } finally {
      owner.mutationLock.unlock();
    }
    // A participant may already have applied the uncommitted value. Retire only the captured
    // incarnations before releasing admission; a replacement must remain untouched.
    Leelaz.ExactForceQuitClaim blackClose =
        owner.blackEngine.claimForceQuitIfCurrentIncarnation(owner.blackIncarnation);
    Leelaz.ExactForceQuitClaim whiteClose = null;
    try {
      whiteClose = owner.whiteEngine.claimForceQuitIfCurrentIncarnation(owner.whiteIncarnation);
      onChange.run();
      failEngineGameTransaction(owner, new IllegalStateException(detail));
    } finally {
      try {
        if (blackClose != null) blackClose.finish();
      } finally {
        if (whiteClose != null) whiteClose.finish();
      }
    }
  }

  public static void pauseEngineGame(Object ownerToken) {
    if (ownerToken instanceof EngineGameOwnerTransaction owner) {
      pauseEngineGame(owner);
    }
  }

  public static void pauseEngineGame(EngineGameOwnerTransaction owner) {
    if (owner == null) {
      return;
    }
    // Order pause and both stop enqueues with search continuation and clock publication.
    // Leelaz dispatches commands off this mutation fence; transport must not block cancellation.
    owner.mutationLock.lock();
    try {
      owner.paused = true;
      if (owner.product != null) {
        owner.product.setPaused(true);
      }
      if (owner.phase != EngineGamePhase.ACTIVE) {
        return;
      }
      if (owner.isGenmove()) {
        owner.genmovePauseSettled = owner.pendingGenmoveSide != null;
        return;
      }
      // A parameter failure may already have observed a replacement. Pause only the captured
      // participants; a newer process never inherits commands from the old game's failure path.
      owner.blackEngine.runIfCurrentLiveEngineIncarnation(owner.blackIncarnation,
          () -> runEngineGameIoStep(owner, owner.blackEngine::nameCmd));
      owner.whiteEngine.runIfCurrentLiveEngineIncarnation(owner.whiteIncarnation,
          () -> runEngineGameIoStep(owner, owner.whiteEngine::nameCmd));
    } finally {
      owner.mutationLock.unlock();
    }
  }

  public static void resumeEngineGame(Object ownerToken) {
    if (ownerToken instanceof EngineGameOwnerTransaction owner) {
      resumeEngineGame(owner);
    }
  }

  public static void resumeEngineGame(EngineGameOwnerTransaction owner) {
    if (owner == null) {
      return;
    }
    owner.mutationLock.lock();
    try {
      owner.paused = false;
      if (owner.product != null) owner.product.setPaused(false);
    } finally {
      owner.mutationLock.unlock();
    }
    continueEngineGame(owner);
  }

  static void continueEngineGame(EngineGameOwnerTransaction owner) {
    EngineGameMoveResponseContext genmove;
    owner.mutationLock.lock();
    try {
      if (!isCurrentEngineGameTransaction(owner) || owner.phase != EngineGamePhase.ACTIVE
          || owner.paused()) return;
      if (!owner.isGenmove()) {
        // Enqueue analysis in order with Pause. The parameter worker also holds this short
        // fence until it has restored the clock; queued output dispatch never inherits it.
        if (Lizzie.config != null && Lizzie.config.enginePkPonder) {
          if (!runEngineGameIoStep(owner, owner.blackEngine::ponder)) return;
          runEngineGameIoStep(owner, owner.whiteEngine::ponder);
        } else if (Lizzie.board != null && Lizzie.board.getData().blackToPlay) {
          runEngineGameIoStep(owner, owner.blackEngine::ponder);
        } else if (Lizzie.board != null) {
          runEngineGameIoStep(owner, owner.whiteEngine::ponder);
        }
        return;
      }
      EngineGameSide pending = owner.product != null
          ? owner.product.takePendingGenmoveSide() : owner.pendingGenmoveSide;
      owner.pendingGenmoveSide = null;
      owner.genmovePauseSettled = false;
      if (pending == null) return;
      boolean black = pending == EngineGameSide.BLACK;
      // Admit the pending move atomically with Pause. A later pause lets this current move
      // finish; it must not strand the consumed pending side by deferring it a second time.
      genmove = captureEngineGameMoveResponseContext(
          owner, black ? owner.blackEngine : owner.whiteEngine,
          black ? owner.blackIncarnation : owner.whiteIncarnation, black ? "B" : "W");
    } finally {
      owner.mutationLock.unlock();
    }
    if (genmove == null) return;
    // GENMOVE output has an exact request lease. Never hold the terminal mutation fence over
    // its transport: cancellation must reach that lease and its watchdog even if flush blocks.
    Leelaz mover = genmove.participant;
    if (!runEngineGameIoStep(owner, mover::nameCmd)) return;
    if (Lizzie.config != null && Lizzie.config.enginePkPonder) {
      Leelaz opponent = genmove.blackToPlay ? owner.whiteEngine : owner.blackEngine;
      // Ponder first: a fast genmove reply can start the opponent's next turn immediately.
      // Pondering afterward could interrupt that newer request.
      if (!runEngineGameIoStep(owner, opponent::ponder)) return;
    }
    runEngineGameIoStep(owner,
        () -> mover.sendEngineGameGenmove(genmove.blackToPlay ? "B" : "W", genmove));
  }

  public void playEngineGameManualMove(
      boolean blacksTurn, Stone color, String move, boolean ponderAsWhite) {
    EngineGameOwnerTransaction txn;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      txn = activeEngineGameTransaction;
      if (txn == null
          || !isCurrentEngineGameTransactionLocked(txn)
          || txn.phase != EngineGamePhase.ACTIVE) {
        return;
      }
    }
    boolean previousPause = txn.paused();
    txn.paused = true;
    if (txn.product != null) {
      txn.product.setPaused(true);
    }
    try {
      if (blacksTurn) {
        Lizzie.setPrimaryEngine(txn.whiteEngine);
        txn.blackEngine.playMoveNoPonder(color, move);
        if (Lizzie.config != null && Lizzie.config.enginePkPonder) {
          txn.blackEngine.ponder(true, ponderAsWhite);
        }
      } else {
        Lizzie.setPrimaryEngine(txn.blackEngine);
        txn.whiteEngine.playMoveNoPonder(color, move);
        if (Lizzie.config != null && Lizzie.config.enginePkPonder) {
          txn.whiteEngine.ponder(true, ponderAsWhite);
        }
      }
      if (Lizzie.leelaz != null) {
        Lizzie.leelaz.playMovePonder(color.isBlack() ? "B" : "W", move);
      }
    } finally {
      if (!previousPause) {
        txn.paused = false;
        if (txn.product != null) {
          txn.product.setPaused(false);
        }
      }
    }
  }


  static boolean runIfNoActiveEngineGameAnalysisOutput(Runnable action) {
    return runIfNoActiveEngineGameAnalysisOutput(action, true);
  }

  static boolean tryRunIfNoActiveEngineGameAnalysisOutput(Runnable action) {
    return runIfNoActiveEngineGameAnalysisOutput(action, false);
  }

  private static boolean runIfNoActiveEngineGameAnalysisOutput(
      Runnable action, boolean waitForOutput) {
    if (action == null) {
      return false;
    }
    if (waitForOutput) ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    else if (!ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.tryLock()) return false;
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (hasEngineGameAnalysisOutputBarrierLocked()) {
          return false;
        }
        ordinaryAnalysisOutputMutationInProgress = true;
      }
      try {
        action.run();
      } finally {
        ordinaryAnalysisOutputMutationInProgress = false;
      }
      return true;
    } finally {
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
  }

  enum TransactionlessAnalysisWriteKind {
    ORDINARY,
    RECOVERY_TOMBSTONE
  }

  /**
   * Holds the analysis-admission lock from the physical-write classification through flush. The
   * selection monitor is used only for the short classification and is never held across endpoint
   * or transport work.
   */
  static final class TransactionlessAnalysisWriteLease implements AutoCloseable {
    final TransactionlessAnalysisWriteKind kind;
    final Object recoveryToken;
    private boolean closed;

    private TransactionlessAnalysisWriteLease(
        TransactionlessAnalysisWriteKind kind, Object recoveryToken) {
      this.kind = kind;
      this.recoveryToken = recoveryToken;
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
  }

  /**
   * Fences exact analysis classification and owner publication against parser mutations. The
   * writer releases this lease before transport I/O; its physical request owns retirement, and
   * the command queue rejects premature info until the physical writer finishes.
   */
  static final class EngineGameAnalysisWriteLease implements AutoCloseable {
    final EngineGamePrimaryContext context;
    private final EngineGameOwnerTransaction transaction;
    private boolean closed;

    private EngineGameAnalysisWriteLease(
        EngineGameOwnerTransaction transaction, EngineGamePrimaryContext context) {
      this.transaction = transaction;
      this.context = context;
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      transaction.mutationLock.unlock();
    }
  }

  /** Fences exact position-state invalidation before physical output. */
  static final class EngineGameStateWriteLease implements AutoCloseable {
    private final EngineGameOwnerTransaction transaction;
    private boolean closed;

    private EngineGameStateWriteLease(EngineGameOwnerTransaction transaction) {
      this.transaction = transaction;
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      transaction.mutationLock.unlock();
    }
  }

  static EngineGameAnalysisWriteLease claimEngineGameAnalysisWrite(
      EngineGameOwnerTransaction transaction, Leelaz participant, Object participantIncarnation) {
    if (transaction == null || participant == null || participantIncarnation == null) {
      return null;
    }
    transaction.mutationLock.lock();
    boolean claimed = false;
    try {
      EngineGamePrimaryContext context =
          captureEngineGameAnalysisOutputContext(
              transaction, participant, participantIncarnation);
      if (context == null) {
        return null;
      }
      claimed = true;
      return new EngineGameAnalysisWriteLease(transaction, context);
    } finally {
      if (!claimed) {
        transaction.mutationLock.unlock();
      }
    }
  }

  static EngineGameStateWriteLease claimEngineGameStateWrite(
      EngineGameOwnerTransaction transaction, Leelaz participant, Object participantIncarnation) {
    if (transaction == null || participant == null || participantIncarnation == null) {
      return null;
    }
    transaction.mutationLock.lock();
    boolean claimed = false;
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameTransactionLocked(transaction)) {
          return null;
        }
        boolean currentBlack =
            participant == transaction.blackEngine
                && (transaction.blackIncarnation == null
                    || transaction.blackIncarnation == participantIncarnation);
        boolean currentWhite =
            participant == transaction.whiteEngine
                && (transaction.whiteIncarnation == null
                    || transaction.whiteIncarnation == participantIncarnation);
        if (!currentBlack && !currentWhite) {
          return null;
        }
      }
      claimed = true;
      return new EngineGameStateWriteLease(transaction);
    } finally {
      if (!claimed) {
        transaction.mutationLock.unlock();
      }
    }
  }

  /**
   * Classifies a transaction-less physical analysis write at one canonical analysis-mutation ->
   * selection boundary. A game/recovery barrier may never be inferred merely from an endpoint
   * suppression flag: only the exact recovery token captured by this binding can authorize a
   * quarantine write.
   */
  static TransactionlessAnalysisWriteLease claimTransactionlessAnalysisWrite(
      Leelaz engine, Object expectedIncarnation, Object recoveryToken, Object restoreOwner) {
    if (engine == null || expectedIncarnation == null) {
      return null;
    }
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    boolean claimed = false;
    try {
      TransactionlessAnalysisWriteKind kind;
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        EngineManager manager = Lizzie.engineManager;
        boolean hasBarrier = hasEngineGameAnalysisOutputBarrierLocked();
        Object bindingRecoveryToken =
            engine.analysisOutputRecoveryToken(expectedIncarnation);
        if (bindingRecoveryToken != null) {
          if (manager == null
              || recoveryToken != bindingRecoveryToken
              || (!manager.isExactFailedRollbackAnalysisRecoveryLocked(
                      engine, expectedIncarnation, bindingRecoveryToken)
                  && !manager.isExactDeferredEngineGameAnalysisRecoveryLocked(
                      engine, expectedIncarnation, bindingRecoveryToken))) {
            return null;
          }
          kind = TransactionlessAnalysisWriteKind.RECOVERY_TOMBSTONE;
        } else if (hasBarrier) {
          EngineGameOwnerTransaction retiring = retiringEngineGameTransaction;
          InitialEngineStartupSynchronization handback =
              retiring == null ? null : retiring.foregroundSynchronization;
          if (handback == null || restoreOwner != handback.lifecycleOwner
              || handback.targetEngine != engine || Lizzie.board != handback.board
              || Lizzie.leelaz != engine
              || (engine == retiring.blackEngine ? retiring.blackIncarnation : retiring.whiteIncarnation)
                  != expectedIncarnation) {
            return null;
          }
          kind = TransactionlessAnalysisWriteKind.ORDINARY;
        } else {
          kind = TransactionlessAnalysisWriteKind.ORDINARY;
        }
      }
      claimed = true;
      return new TransactionlessAnalysisWriteLease(
          kind,
          kind == TransactionlessAnalysisWriteKind.RECOVERY_TOMBSTONE
              ? recoveryToken
              : null);
    } finally {
      if (!claimed) {
        ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
      }
    }
  }

  private boolean isExactFailedRollbackAnalysisRecoveryLocked(
      Leelaz engine, Object expectedIncarnation, Object recoveryToken) {
    FailedRollbackRecovery recovery = failedRollbackRecovery.get();
    return recovery != null
        && recoveryToken == recovery
        && recovery.engine == engine
        && isExactCatalogSlot(this, recovery.engineIndex, engine)
        && recovery.board == Lizzie.board
        && Lizzie.engineManager == this
        && engine.analysisOutputRecoveryToken(expectedIncarnation) == recoveryToken
        && recovery.claimAnalysisOutputBinding(expectedIncarnation);
  }

  /** Requires {@link #ENGINE_SELECTION_STATE_LOCK}. */
  private boolean isExactDeferredEngineGameAnalysisRecoveryLocked(
      Leelaz engine, Object expectedIncarnation, Object recoveryToken) {
    EngineGameRecoveryBatch recoveryBatch = activeEngineGameRecoveryBatch;
    EngineGameDeferredRecovery recovery =
        recoveryBatch == null ? null : recoveryBatch.current;
    InitialEngineStartupSynchronization synchronization =
        recovery == null ? null : recovery.synchronization;
    Object replacementIncarnation =
        recovery == null ? null : recovery.replacementIncarnation;
    return recovery != null
        && recoveryToken == recovery
        && recoveryBatch.transaction == recovery.transaction
        && !recovery.completed.get()
        && recovery.engine == engine
        && recovery.startAttempt != null
        && (replacementIncarnation == null || replacementIncarnation == expectedIncarnation)
        && synchronization != null
        && synchronization.lifecycleOwner != null
        && synchronization.board == Lizzie.board
        && recovery.transaction.manager == this
        && Lizzie.engineManager == this
        && engineGameTransactionSequence == recovery.transaction.inactiveEpoch
        && activeEngineGameTransaction == null
        && retiringEngineGameTransaction == null
        && recovery.transactionEpoch == recovery.transaction.epoch
        && isExactCatalogSlot(this, recovery.engineIndex, engine)
        && engine.analysisOutputRecoveryToken(expectedIncarnation) == recoveryToken;
  }

  private static boolean isCurrentEngineGameTransactionLocked(EngineGameOwnerTransaction transaction) {
    return ownsEngineGameLocked(transaction) && !transaction.manager.awaitsSavedCatalog();
  }

  // Retirement must still be able to cancel the old owner while a newer catalog is pending.
  private static boolean ownsEngineGameLocked(EngineGameOwnerTransaction transaction) {
    return transaction != null
        && activeEngineGameTransaction == transaction
        && engineGameTransactionSequence == transaction.epoch
        && transaction.manager != null
        && Lizzie.engineManager == transaction.manager
        && transaction.plan != null
        && transaction.plan.blackIndex() == transaction.blackIndex
        && transaction.plan.whiteIndex() == transaction.whiteIndex
        && isExactCatalogSlot(transaction.manager, transaction.blackIndex, transaction.blackEngine)
        && isExactCatalogSlot(transaction.manager, transaction.whiteIndex, transaction.whiteEngine)
        && transaction.phase != EngineGamePhase.FAILED
        && transaction.phase != EngineGamePhase.CANCELLED;
  }

  static boolean isCurrentEngineGameTransaction(EngineGameOwnerTransaction transaction) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return isCurrentEngineGameTransactionLocked(transaction);
    }
  }

  static boolean runIfNoEngineGameAnalysisOutputBarrier(Runnable action) {
    if (action == null) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (hasEngineGameAnalysisOutputBarrierLocked()) {
        return false;
      }
      action.run();
      return true;
    }
  }

  static boolean runIfEngineGameAnalysisOutputBarrier(Runnable action) {
    if (action == null) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!hasEngineGameAnalysisOutputBarrierLocked()) {
        return false;
      }
      action.run();
      return true;
    }
  }

  static boolean hasEngineGameAnalysisOutputBarrier() {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return hasEngineGameAnalysisOutputBarrierLocked();
    }
  }

  private static boolean hasEngineGameAnalysisOutputBarrierLocked() {
    EngineManager manager = Lizzie.engineManager;
    return activeEngineGameTransaction != null
        || retiringEngineGameTransaction != null
        || activeEngineGameRecoveryBatch != null
        || (manager != null && manager.failedRollbackRecovery.get() != null);
  }
  static boolean isEngineGameOutputAdmissionOpen(EngineGameOwnerTransaction transaction) {
    if (transaction == null) {
      return false;
    }
    EngineGamePhase phase = transaction.phase;
    return phase == EngineGamePhase.PREPARING
        || phase == EngineGamePhase.DISPATCHED
        || phase == EngineGamePhase.ACTIVE;
  }

  private static EngineGameOperationLease claimEngineGameOperation(
      EngineGameOwnerTransaction transaction) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)) {
        return null;
      }
      transaction.operationsInFlight.incrementAndGet();
      return new EngineGameOperationLease(transaction);
    }
  }

  private static boolean runEngineGameIoStep(
      EngineGameOwnerTransaction transaction, Runnable operation) {
    EngineGameOperationLease lease = claimEngineGameOperation(transaction);
    if (lease == null) {
      return false;
    }
    try {
      if (!lease.isCurrent()) {
        return false;
      }
      Leelaz.runWithEngineGameStartupCommandContext(transaction, operation);
      return lease.isCurrent();
    } catch (MatchRulesPrepareException expected) {
      logEngineGameStartRefused("match-rules-prepare-rejected");
      failEngineGameTransaction(transaction, expected);
      return false;
    } catch (RuntimeException | Error failure) {
      logEngineGameStartRefused("startup-command-rejected");
      failEngineGameTransaction(transaction, failure);
      throw failure;
    } finally {
      lease.close();
    }
  }

  static boolean runEngineGameIoStepForTest(
      EngineGameOwnerTransaction transaction, Runnable operation) {
    return runEngineGameIoStep(transaction, operation);
  }

  static boolean transitionEngineGameToDispatched(EngineGameOwnerTransaction transaction) {
    if (transaction == null) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || transaction.phase != EngineGamePhase.PREPARING) {
        return false;
      }
      transaction.phase = EngineGamePhase.DISPATCHED;
      return true;
    }
  }

  static boolean runIfCurrentEngineGameTransaction(
      EngineGameOwnerTransaction transaction, Runnable action) {
    if (action == null) {
      return false;
    }
    Throwable failure = null;
    boolean executed = false;
    transaction.mutationLock.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameTransactionLocked(transaction)) {
          return false;
        }
      }
      executed = true;
      try {
        action.run();
      } catch (RuntimeException | Error operationFailure) {
        failure = operationFailure;
        failEngineGameTransaction(transaction, operationFailure);
      }
    } finally {
      transaction.mutationLock.unlock();
    }
    if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    }
    if (failure instanceof Error) {
      throw (Error) failure;
    }
    return executed;
  }

  /** Runs one short, non-blocking mutation only for the exact participant/turn parser frame. */
  static boolean runIfCurrentEngineGameMoveResponse(
      EngineGameMoveResponseContext context, Runnable action) {
    if (context == null || context.transaction == null || action == null) {
      return false;
    }
    EngineGameOwnerTransaction transaction = context.transaction;
    Throwable failure = null;
    boolean executed = false;
    transaction.mutationLock.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameMoveResponseLocked(context)) {
          return false;
        }
      }
      executed = true;
      try {
        action.run();
      } catch (RuntimeException | Error mutationFailure) {
        failure = mutationFailure;
      }
    } finally {
      transaction.mutationLock.unlock();
    }
    if (failure != null) {
      failEngineGameTransaction(transaction, failure);
    }
    if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    }
    if (failure instanceof Error) {
      throw (Error) failure;
    }
    return executed;
  }

  /** Runs one short, non-blocking mutation after an exact engine-game board commit. */
  static boolean runIfCurrentEngineGamePostMoveToken(
      EngineGamePostMoveToken token, Runnable action) {
    if (token == null || token.transaction == null || action == null) {
      return false;
    }
    EngineGameOwnerTransaction transaction = token.transaction;
    Throwable failure = null;
    boolean executed = false;
    transaction.mutationLock.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGamePostMoveTokenLocked(token)) {
          return false;
        }
      }
      executed = true;
      try {
        action.run();
      } catch (RuntimeException | Error mutationFailure) {
        failure = mutationFailure;
      }
    } finally {
      transaction.mutationLock.unlock();
    }
    if (failure != null) {
      failEngineGameTransaction(transaction, failure);
    }
    if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    }
    if (failure instanceof Error) {
      throw (Error) failure;
    }
    return executed;
  }

  /** Runs potentially blocking work without making cancellation wait for it. */
  static boolean runIfCurrentEngineGameOperation(
      EngineGameOwnerTransaction transaction, Runnable action) {
    if (transaction == null || action == null) {
      return false;
    }
    Throwable failure = null;
    boolean executed = false;
    EngineGameOperationLease lease = claimEngineGameOperation(transaction);
    if (lease == null) {
      return false;
    }
    try {
      if (!lease.isCurrent()) {
        return false;
      }
      executed = true;
      try {
        action.run();
      } catch (RuntimeException | Error operationFailure) {
        failure = operationFailure;
        failEngineGameTransaction(transaction, operationFailure);
      }
    } finally {
      lease.close();
    }
    if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    }
    if (failure instanceof Error) {
      throw (Error) failure;
    }
    return executed;
  }

  static void failEngineGameTransaction(EngineGameOwnerTransaction transaction, Throwable failure) {
    claimTerminalEngineGameTransaction(transaction, EngineGamePhase.FAILED, failure, false);
    finishAutomaticEngineGameRetirementIfQuiescent(transaction);
  }

  private static boolean claimTerminalEngineGameTransaction(
      EngineGameOwnerTransaction transaction,
      EngineGamePhase terminalPhase,
      Throwable failure,
      boolean externalTerminalOwner) {
    if (transaction == null) {
      return false;
    }
    boolean claimed = false;
    transaction.mutationLock.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (ownsEngineGameLocked(transaction)) {
          transaction.gameWasActiveBeforeTerminal =
              transaction.phase == EngineGamePhase.ACTIVE;
          transaction.gameWasStartingBeforeTerminal =
              transaction.phase == EngineGamePhase.PREPARING
                  || transaction.phase == EngineGamePhase.DISPATCHED;
          transaction.gameHadUnfinishedWork = transaction.operationsInFlight.get() != 0;
          transaction.phase = terminalPhase;
          transaction.terminalFailure = failure;
          transaction.externalTerminalOwner = externalTerminalOwner;
          retiringEngineGameTransaction = transaction;
          activeEngineGameTransaction = null;
          transaction.inactiveEpoch = ++engineGameTransactionSequence;
          claimed = true;
        }
      }
    } finally {
      transaction.mutationLock.unlock();
    }
    if (claimed) {
      interruptEngineGameWorkers(transaction);
      Throwable cancellationFailure = null;
      try {
        transaction.blackEngine.cancelEngineGameRequests(transaction);
      } catch (RuntimeException | Error endpointFailure) {
        cancellationFailure = appendEngineGameFailure(cancellationFailure, endpointFailure);
      }
      try {
        transaction.whiteEngine.cancelEngineGameRequests(transaction);
      } catch (RuntimeException | Error endpointFailure) {
        cancellationFailure = appendEngineGameFailure(cancellationFailure, endpointFailure);
      }
      if (transaction.komiUnconfirmed) {
        cancellationFailure = runEngineGameCleanupStep(cancellationFailure,
            () -> transaction.blackEngine.markToBeStoppedIfCurrentIncarnation(transaction.blackIncarnation));
        cancellationFailure = runEngineGameCleanupStep(cancellationFailure,
            () -> transaction.whiteEngine.markToBeStoppedIfCurrentIncarnation(transaction.whiteIncarnation));
      }
      if (cancellationFailure != null) {
        appendEngineGameTerminalFailure(transaction, cancellationFailure);
      }
      scheduleEngineGamePhysicalRequestWatchdog(transaction);
    }
    return claimed;
  }

  /**
   * Schedules one bounded escalation only for commands which already owned their physical stream.
   * Generic transaction work and RESERVED queued commands never enter {@code physicalRequests}, so
   * neither can cause an engine process to be force-closed.
   */
  private static void scheduleEngineGamePhysicalRequestWatchdog(
      EngineGameOwnerTransaction transaction) {
    if (transaction == null
        || !hasOpenEngineGamePhysicalRequest(transaction)
        || !transaction.physicalRequestWatchdogScheduled.compareAndSet(false, true)) {
      return;
    }
    long graceMillis = ENGINE_GAME_PHYSICAL_REQUEST_FORCE_GRACE_MILLIS;
    try {
      graceMillis =
          Math.max(0L, transaction.manager.engineGamePhysicalRequestForceGraceMillis());
    } catch (RuntimeException | Error graceFailure) {
      appendEngineGameTerminalFailure(transaction, graceFailure);
    }
    Runnable guarded =
        () -> {
          if (transaction.physicalRequestWatchdogRun.compareAndSet(false, true)) {
            forceOpenEngineGamePhysicalRequests(transaction);
          }
        };
    try {
      transaction.manager.scheduleEngineGamePhysicalRequestWatchdog(
          guarded,
          graceMillis,
          "engine-game-physical-watchdog-" + transaction.epoch);
    } catch (RuntimeException | Error schedulingFailure) {
      appendEngineGameTerminalFailure(transaction, schedulingFailure);
      scheduleEngineGamePhysicalRequestWatchdogFallback(
          transaction, guarded, graceMillis, schedulingFailure);
    }
  }

  private static boolean hasOpenEngineGamePhysicalRequest(
      EngineGameOwnerTransaction transaction) {
    for (EngineGamePhysicalRequestLease request : transaction.physicalRequests) {
      if (request.isOpen()) {
        return true;
      }
    }
    return false;
  }

  /** Claims every lease for one exact stream before issuing its single physical abort. */
  private static void forceOpenEngineGamePhysicalRequests(
      EngineGameOwnerTransaction transaction) {
    List<EngineGamePhysicalRequestLease> snapshot =
        new ArrayList<>(transaction.physicalRequests);
    boolean[] grouped = new boolean[snapshot.size()];
    for (int index = 0; index < snapshot.size(); index++) {
      if (grouped[index]) {
        continue;
      }
      EngineGamePhysicalRequestLease seed = snapshot.get(index);
      List<EngineGamePhysicalRequestLease> claimed = new ArrayList<>();
      for (int candidateIndex = index; candidateIndex < snapshot.size(); candidateIndex++) {
        EngineGamePhysicalRequestLease candidate = snapshot.get(candidateIndex);
        if (!seed.samePhysicalStream(candidate)) {
          continue;
        }
        grouped[candidateIndex] = true;
        if (candidate.claimForce()) {
          claimed.add(candidate);
        }
      }
      if (claimed.isEmpty()) {
        continue;
      }
      Throwable forceFailure = null;
      try {
        // No selection, mutation, or endpoint lock is held here. The exact binding makes a rebind
        // that already won harmless: the endpoint simply returns false and the old leases close.
        seed.endpoint.forceQuitIfCurrentIncarnation(seed.endpointIncarnation);
      } catch (RuntimeException | Error endpointFailure) {
        forceFailure = endpointFailure;
      } finally {
        Throwable cleanupFailure = forceFailure;
        for (EngineGamePhysicalRequestLease request : claimed) {
          try {
            request.finishForce();
          } catch (RuntimeException | Error requestFailure) {
            cleanupFailure = appendEngineGameFailure(cleanupFailure, requestFailure);
          }
        }
        if (cleanupFailure != null) {
          appendEngineGameTerminalFailure(transaction, cleanupFailure);
        }
      }
    }
  }

  private static void scheduleEngineGamePhysicalRequestWatchdogFallback(
      EngineGameOwnerTransaction transaction,
      Runnable task,
      long graceMillis,
      Throwable schedulingFailure) {
    try {
      Thread fallback =
          new Thread(
              () -> runDelayedEngineGamePhysicalRequestWatchdog(task, graceMillis),
              "engine-game-physical-watchdog-fallback-" + transaction.epoch);
      fallback.setDaemon(true);
      fallback.start();
    } catch (RuntimeException | Error fallbackFailure) {
      appendEngineGameTerminalFailure(transaction, fallbackFailure);
      appendEngineGameFailure(schedulingFailure, fallbackFailure);
      try {
        ForkJoinPool.commonPool()
            .execute(() -> runDelayedEngineGamePhysicalRequestWatchdog(task, graceMillis));
      } catch (RuntimeException | Error commonPoolFailure) {
        appendEngineGameTerminalFailure(transaction, commonPoolFailure);
        appendEngineGameFailure(schedulingFailure, commonPoolFailure);
        // Calling an endpoint synchronously here could violate an outer caller's lock order. If
        // every asynchronous mechanism is unavailable, release the quarantined leases without an
        // endpoint call so successor admission is still bounded and deadlock-free.
        if (transaction.physicalRequestWatchdogRun.compareAndSet(false, true)) {
          releaseOpenEngineGamePhysicalRequestsWithoutForce(transaction);
        }
      }
    }
  }

  private static void releaseOpenEngineGamePhysicalRequestsWithoutForce(
      EngineGameOwnerTransaction transaction) {
    Throwable releaseFailure = null;
    for (EngineGamePhysicalRequestLease request :
        new ArrayList<>(transaction.physicalRequests)) {
      if (!request.claimForce()) {
        continue;
      }
      try {
        request.finishForce();
      } catch (RuntimeException | Error requestFailure) {
        releaseFailure = appendEngineGameFailure(releaseFailure, requestFailure);
      }
    }
    if (releaseFailure != null) {
      appendEngineGameTerminalFailure(transaction, releaseFailure);
    }
  }

  private static void runDelayedEngineGamePhysicalRequestWatchdog(
      Runnable task, long graceMillis) {
    boolean interrupted = false;
    try {
      if (graceMillis > 0L) {
        TimeUnit.MILLISECONDS.sleep(graceMillis);
      }
    } catch (InterruptedException interruption) {
      interrupted = true;
    } finally {
      task.run();
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  protected long engineGamePhysicalRequestForceGraceMillis() {
    return ENGINE_GAME_PHYSICAL_REQUEST_FORCE_GRACE_MILLIS;
  }

  /**
   * Test seam and manager-owned scheduler. Implementations must dispatch asynchronously because a
   * terminal caller may still own an outer transaction lock; the task is deliberately not a
   * transaction worker and therefore is not interrupted by terminal cancellation.
   */
  protected void scheduleEngineGamePhysicalRequestWatchdog(
      Runnable task, long graceMillis, String name) {
    ENGINE_GAME_PHYSICAL_REQUEST_WATCHDOG.schedule(
        task, graceMillis, TimeUnit.MILLISECONDS);
  }

  private static ScheduledThreadPoolExecutor createEngineGamePhysicalRequestWatchdogExecutor() {
    ScheduledThreadPoolExecutor executor =
        new ScheduledThreadPoolExecutor(
            1,
            task -> {
              Thread worker = new Thread(task, "engine-game-physical-watchdog");
              worker.setDaemon(true);
              return worker;
            });
    executor.setRemoveOnCancelPolicy(true);
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    return executor;
  }

  private static void appendEngineGameTerminalFailure(
      EngineGameOwnerTransaction transaction, Throwable failure) {
    if (transaction == null || failure == null) {
      return;
    }
    synchronized (transaction) {
      transaction.terminalFailure =
          appendEngineGameFailure(transaction.terminalFailure, failure);
    }
  }

  private static void finishAutomaticEngineGameRetirementIfQuiescent(
      EngineGameOwnerTransaction transaction) {
    if (transaction == null || transaction.retirementFinished.get()) {
      return;
    }
    boolean shouldRestore;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (retiringEngineGameTransaction != transaction
          || (transaction.phase != EngineGamePhase.FAILED
              && transaction.phase != EngineGamePhase.CANCELLED)) {
        return;
      }
      if (transaction.rollbackFinished.get()) {
        completeEngineGameTransactionRetirementIfQuiescent(transaction);
        return;
      }
      shouldRestore = !transaction.externalTerminalOwner;
    }
    if (!shouldRestore) {
      return;
    }
    beginEngineGameRollback(transaction);
  }

  private static void finishEngineGameTransactionRetirement(
      EngineGameOwnerTransaction transaction, boolean restoreUi) {
    if (transaction == null) {
      return;
    }
    if (transaction.matchRulesRestoreStarted.compareAndSet(false, true)) {
      EngineManager manager = transaction.manager;
      Runnable restoreThenFinish =
          () -> {
            try {
              restoreMatchRulesBeforeRelease(transaction);
              EngineGameParameterSession.restoreIfBatchEnded(transaction, false);
            } finally {
              transaction.matchRulesRestoreFinished.set(true);
              if (restoreUi) {
                beginEngineGameRollback(transaction);
              } else {
                transaction.rollbackFinished.set(true);
                completeEngineGameTransactionRetirementIfQuiescent(transaction);
              }
            }
          };
      if (manager == null) {
        restoreThenFinish.run();
        return;
      }
      Thread worker =
          manager.createEngineGameWorker(restoreThenFinish, "engine-game-match-rules-restore");
      worker.setDaemon(true);
      worker.start();
      return;
    }
    if (!transaction.matchRulesRestoreFinished.get()) {
      return;
    }
    if (restoreUi) {
      beginEngineGameRollback(transaction);
    } else {
      transaction.rollbackFinished.set(true);
      completeEngineGameTransactionRetirementIfQuiescent(transaction);
    }
  }

  private static void beginEngineGameRollback(EngineGameOwnerTransaction transaction) {
    if (transaction == null || !transaction.rollbackStarted.compareAndSet(false, true)) {
      completeEngineGameTransactionRetirementIfQuiescent(transaction);
      return;
    }
    restoreFailedEngineGameTransaction(
        transaction,
        transaction.terminalFailure,
        () -> {
          transaction.rollbackFinished.set(true);
          completeEngineGameTransactionRetirementIfQuiescent(transaction);
        });
  }

  private static void completeEngineGameTransactionRetirementIfQuiescent(
      EngineGameOwnerTransaction transaction) {
    if (transaction == null
        || !transaction.rollbackFinished.get()
        || transaction.operationsInFlight.get() != 0
        || !transaction.retirementCompletionClaimed.compareAndSet(false, true)) {
      return;
    }
    if (transaction.foregroundHandback != null) {
      try {
        Thread worker =
            transaction.manager.createEngineGameRetirementContinuationWorker(
                transaction.foregroundHandback, "engine-game-handback-" + transaction.epoch);
        worker.setDaemon(true);
        worker.start();
      } catch (RuntimeException | Error failure) {
        transaction.terminalFailure = appendEngineGameFailure(transaction.terminalFailure, failure);
        transaction.blackEngine.runIfCurrentEngineIncarnation(
            transaction.blackIncarnation, () -> transaction.blackEngine.isLoaded = false);
        transaction.whiteEngine.runIfCurrentEngineIncarnation(
            transaction.whiteIncarnation, () -> transaction.whiteEngine.isLoaded = false);
        completeEngineGameTransactionRetirement(transaction);
      }
    } else {
      completeEngineGameTransactionRetirement(transaction);
    }
  }

  private static void restoreStoppedEngineGameForeground(
      EngineGameOwnerTransaction transaction, Leelaz target, Object incarnation, Board board) {
    InitialEngineStartupSynchronization synchronization = null;
    try {
      if (!target.isCurrentLiveEngineIncarnation(incarnation)) {
        completeEngineGameTransactionRetirement(transaction);
        return;
      }
      synchronization =
          InitialEngineStartupSynchronization.capturePrepared(null, target, null, board, false, false);
      InitialEngineStartupSynchronization handback = synchronization;
      transaction.foregroundSynchronization = handback;
      handback.beforeRestore =
          () -> {
            if (Lizzie.board != board
                || Lizzie.leelaz != target
                || !target.isCurrentLiveEngineIncarnation(incarnation)) {
              throw new IllegalStateException(
                  "Stopped game foreground context changed before restore");
            }
          };
      handback.acquireReservation();
      handback.beginLifecycleCompletionClaim();
      handback.runAfterCompletionRelease(() -> completeEngineGameTransactionRetirement(transaction));
      handback.runUntilStable();
      handback.confirmFinalBoardSynchronization(
          handback::close,
          detail -> {
            try {
              target.runIfCurrentEngineIncarnation(incarnation, () -> target.isLoaded = false);
              transaction.terminalFailure =
                  appendEngineGameFailure(transaction.terminalFailure, new IllegalStateException(detail));
            } finally {
              handback.close();
            }
          });
    } catch (RuntimeException | Error failure) {
      transaction.terminalFailure = appendEngineGameFailure(transaction.terminalFailure, failure);
      target.runIfCurrentEngineIncarnation(incarnation, () -> target.isLoaded = false);
      try {
        if (synchronization != null) synchronization.close();
      } finally {
        completeEngineGameTransactionRetirement(transaction);
      }
    }
  }

  private static void completeEngineGameTransactionRetirement(EngineGameOwnerTransaction transaction) {
    EngineGameRecoveryBatch recoveryBatch = null;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (retiringEngineGameTransaction == transaction) {
        if (!transaction.deferredRecoveries.isEmpty()) {
          recoveryBatch =
              new EngineGameRecoveryBatch(
                  transaction, new ArrayList<>(transaction.deferredRecoveries));
          activeEngineGameRecoveryBatch = recoveryBatch;
        }
        retiringEngineGameTransaction = null;
      } else if (activeEngineGameRecoveryBatch != null
          && activeEngineGameRecoveryBatch.transaction == transaction) {
        // It is completed already, but for the engines that start again.
        return;
      }
    }
    EngineGameParameterSession.restoreIfBatchEnded(transaction, true);
    if (recoveryBatch != null) {
      dispatchNextDeferredEngineGameRecovery(recoveryBatch);
    } else {
      // Publish completion only after endpoint cleanup and the retiring barrier are gone. A
      // continuation may use this bit as its release/acquire handoff and must not cross either
      // operation.
      transaction.retirementFinished.set(true);
      dispatchEngineGameRetirementContinuation(transaction);
      transaction.retirementCompleted.complete(null);
    }
  }

  enum DeferredEngineGameRecoveryStage {
    START,
    READINESS,
    CONFIRMATION
  }

  private static void dispatchNextDeferredEngineGameRecovery(
      EngineGameRecoveryBatch recoveryBatch) {
    EngineGameDeferredRecovery recovery = null;
    boolean finished = false;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (activeEngineGameRecoveryBatch != recoveryBatch) {
        return;
      }
      if (recoveryBatch.nextIndex >= recoveryBatch.recoveries.size()) {
        recoveryBatch.current = null;
        activeEngineGameRecoveryBatch = null;
        // Keep the selection lock across batch-gate release and exact unquarantine. Analysis
        // output admission also takes this lock, so no ordinary output can observe the gate open
        // while a successfully recovered binding is still presentation-suppressed. Failed or
        // superseded replacements remain quarantined and are closed by their start attempt.
        for (EngineGameDeferredRecovery completedRecovery : recoveryBatch.recoveries) {
          if (completedRecovery.recoveredSuccessfully
              && completedRecovery.replacementIncarnation != null) {
            completedRecovery.engine
                .unquarantineDeferredEngineGameRecoveryIncarnation(
                    completedRecovery.replacementIncarnation);
          }
        }
        // Deferred endpoint recovery is part of retirement: do not publish the handoff until its
        // barrier is removed and every successful replacement has been unquarantined.
        recoveryBatch.transaction.retirementFinished.set(true);
        finished = true;
      } else {
        recovery = recoveryBatch.recoveries.get(recoveryBatch.nextIndex++);
        recoveryBatch.current = recovery;
      }
    }
    if (finished) {
      dispatchEngineGameRetirementContinuation(recoveryBatch.transaction);
      recoveryBatch.transaction.retirementCompleted.complete(null);
      return;
    }

    EngineGameDeferredRecovery frozenRecovery = recovery;
    AtomicInteger owner = new AtomicInteger();
    Runnable task =
        () -> {
          if (owner.compareAndSet(0, 1)) {
            runDeferredEngineGameRecovery(recoveryBatch, frozenRecovery);
          }
        };
    try {
      Thread worker =
          recoveryBatch.transaction.manager.createDeferredEngineGameRecoveryWorker(
              task,
              "engine-game-recovery-"
                  + recoveryBatch.transaction.epoch
                  + "-"
                  + recovery.engineIndex);
      recovery.worker = worker;
      worker.setDaemon(true);
      worker.start();
    } catch (RuntimeException | Error schedulingFailure) {
      if (owner.compareAndSet(0, 2)) {
        completeDeferredEngineGameRecovery(
            recoveryBatch,
            recovery,
            "deferred engine-game recovery could not be scheduled",
            schedulingFailure);
      } else {
        schedulingFailure.printStackTrace();
      }
    }
  }

  private static void runDeferredEngineGameRecovery(
      EngineGameRecoveryBatch recoveryBatch, EngineGameDeferredRecovery recovery) {
    EngineManager manager = recovery.transaction.manager;
    Leelaz engine = recovery.engine;
    InitialEngineStartupSynchronization synchronization = null;
    try {
      if (engine.classifyEngineGameRecoveryCause(recovery.failedIncarnation)
          == EngineGameRecoveryCause.UNSUPPORTED_ENGINE) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery,
            "Engine support has ended; automatic restart is disabled", null);
        return;
      }
      if (!isDeferredEngineGameRecoveryCurrent(recoveryBatch, recovery, recovery.failedIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      Board restoreBoard = Lizzie.board;
      if (restoreBoard == null) {
        completeDeferredEngineGameRecovery(
            recoveryBatch, recovery, "engine-game recovery board is unavailable", null);
        return;
      }
      synchronization =
          InitialEngineStartupSynchronization.capturePrepared(
              null,
              engine,
              null,
              restoreBoard,
              false,
              false);
      recovery.synchronization = synchronization;
      synchronization.acquireReservation();
      synchronization.beginLifecycleCompletionClaim();
      final InitialEngineStartupSynchronization recoverySynchronization = synchronization;
      Leelaz.UpdateEngineStartAttempt startAttempt = engine.beginUpdateEngineStartAttempt();
      recovery.startAttempt = startAttempt;
      if (!isDeferredEngineGameRecoveryCurrent(recoveryBatch, recovery, recovery.failedIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }

      manager.beforeDeferredEngineGameRecoveryStage(
          recovery, DeferredEngineGameRecoveryStage.START);
      if (!isDeferredEngineGameRecoveryCurrent(recoveryBatch, recovery, recovery.failedIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      if (!engine.forceQuitIfCurrentIncarnation(recovery.failedIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      if (recovery.openClNativeExit
          && !engine.prepareBundledOpenClRecoveryForFailedIncarnation(
              recovery.failedIncarnation)) {
        completeDeferredEngineGameRecovery(
            recoveryBatch,
            recovery,
            "OpenCL compatibility recovery no longer owns the force-retired incarnation",
            null);
        return;
      }
      if (!runIfCurrentDeferredEngineGameRecoveryIncarnation(
          recoveryBatch,
          recovery,
          recovery.failedIncarnation,
          () -> {
            engine.isLoaded = false;
            engine.played = false;
            engine.width = Board.boardWidth;
            engine.height = Board.boardHeight;
            engine.komi = recoverySynchronization.pendingRoute.rootKomi.floatValue();
          })) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      engine.startDeferredEngineGameRecovery(startAttempt, recovery, recovery.engineIndex);
      Object replacementIncarnation = startAttempt.publishedIncarnation();
      if (replacementIncarnation == null || replacementIncarnation == recovery.failedIncarnation) {
        completeDeferredEngineGameRecovery(
            recoveryBatch,
            recovery,
            "engine-game recovery did not publish a replacement incarnation",
            null);
        return;
      }
      Object authorizedIncarnation =
          engine.authorizeAnalysisOutputRecoveryForExactBinding(
              replacementIncarnation, recovery);
      if (authorizedIncarnation != replacementIncarnation) {
        completeDeferredEngineGameRecovery(
            recoveryBatch,
            recovery,
            "engine-game recovery lost its exact analysis-output binding",
            null);
        return;
      }
      recovery.replacementIncarnation = authorizedIncarnation;
      manager.beforeDeferredEngineGameRecoveryStage(
          recovery, DeferredEngineGameRecoveryStage.READINESS);
      if (!isDeferredEngineGameRecoveryCurrent(
          recoveryBatch, recovery, replacementIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      if (!manager.waitForEngineSynchronizationReadiness(engine)) {
        completeDeferredEngineGameRecovery(
            recoveryBatch, recovery, "replacement engine did not become ready", null);
        return;
      }
      if (!isDeferredEngineGameRecoveryCurrent(
          recoveryBatch, recovery, replacementIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }

      recoverySynchronization.runUntilStable(false);
      if (!isDeferredEngineGameRecoveryCurrent(
          recoveryBatch, recovery, replacementIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      manager.beforeDeferredEngineGameRecoveryStage(
          recovery, DeferredEngineGameRecoveryStage.CONFIRMATION);
      if (!isDeferredEngineGameRecoveryCurrent(
          recoveryBatch, recovery, replacementIncarnation)) {
        completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
        return;
      }
      recoverySynchronization.confirmFinalBoardSynchronization(
          () -> {
            try {
              if (!runIfCurrentDeferredEngineGameRecoveryIncarnation(
                  recoveryBatch,
                  recovery,
                  replacementIncarnation,
                  () -> {
                    engine.nameCmd();
                    engine.setResponseUpToDate();
                    engine.isDownWithError = false;
                  })) {
                completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
                return;
              }
              if (!completeDeferredEngineGameAnalysisOutputRecovery(
                  recoveryBatch, recovery, replacementIncarnation)) {
                completeDeferredEngineGameRecovery(
                    recoveryBatch,
                    recovery,
                    "replacement engine lost analysis-output recovery ownership",
                    null);
                return;
              }
              startAttempt.complete();
              recovery.startAttemptCommitted = true;
              recovery.recoveredSuccessfully = true;
              completeDeferredEngineGameRecovery(recoveryBatch, recovery, null, null);
            } catch (RuntimeException | Error completionFailure) {
              completeDeferredEngineGameRecovery(
                  recoveryBatch,
                  recovery,
                  "replacement engine finalization failed",
                  completionFailure);
            }
          },
          detail ->
              completeDeferredEngineGameRecovery(recoveryBatch, recovery, detail, null));
    } catch (IOException | RuntimeException | Error recoveryFailure) {
      completeDeferredEngineGameRecovery(
          recoveryBatch,
          recovery,
          Leelaz.safeFailureDetail(recoveryFailure, "deferred engine-game recovery failed"),
          recoveryFailure);
    }
  }

  private static boolean isDeferredEngineGameRecoveryCurrent(
      EngineGameRecoveryBatch recoveryBatch,
      EngineGameDeferredRecovery recovery,
      Object expectedIncarnation) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return recoveryBatch != null
          && recovery != null
          && expectedIncarnation != null
          && activeEngineGameRecoveryBatch == recoveryBatch
          && recoveryBatch.transaction == recovery.transaction
          && recoveryBatch.current == recovery
          && !recovery.completed.get()
          && recovery.transaction.manager != null
          && Lizzie.engineManager == recovery.transaction.manager
          && engineGameTransactionSequence == recovery.transaction.inactiveEpoch
          && activeEngineGameTransaction == null
          && retiringEngineGameTransaction == null
          && recovery.transactionEpoch == recovery.transaction.epoch
          && isExactCatalogSlot(
              recovery.transaction.manager, recovery.engineIndex, recovery.engine)
          && recovery.engine.isCurrentEngineIncarnation(expectedIncarnation);
    }
  }

  private static boolean runIfCurrentDeferredEngineGameRecoveryIncarnation(
      EngineGameRecoveryBatch recoveryBatch,
      EngineGameDeferredRecovery recovery,
      Object expectedIncarnation,
      Runnable action) {
    if (!isDeferredEngineGameRecoveryCurrent(recoveryBatch, recovery, expectedIncarnation)) {
      return false;
    }
    if (!recovery.engine.runIfCurrentEngineIncarnation(expectedIncarnation, action)) {
      return false;
    }
    return isDeferredEngineGameRecoveryCurrent(recoveryBatch, recovery, expectedIncarnation);
  }

  /**
   * Clears the exact recovery capability and promotes any physically published tombstone while the
   * batch barrier is still active. The later batch commit only removes presentation quarantine and
   * the global barrier; ordinary output can never observe an unowned gap.
   */
  private static boolean completeDeferredEngineGameAnalysisOutputRecovery(
      EngineGameRecoveryBatch recoveryBatch,
      EngineGameDeferredRecovery recovery,
      Object expectedIncarnation) {
    if (recoveryBatch == null || recovery == null || expectedIncarnation == null) {
      return false;
    }
    ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        EngineManager manager = recovery.transaction.manager;
        if (manager == null
            || activeEngineGameRecoveryBatch != recoveryBatch
            || recoveryBatch.current != recovery
            || recovery.replacementIncarnation != expectedIncarnation
            || !manager.isExactDeferredEngineGameAnalysisRecoveryLocked(
                recovery.engine, expectedIncarnation, recovery)) {
          return false;
        }
        return recovery.engine.completeAnalysisOutputRecovery(
            expectedIncarnation,
            recovery,
            false,
            () ->
                activeEngineGameRecoveryBatch == recoveryBatch
                    && recoveryBatch.current == recovery
                    && recovery.replacementIncarnation == expectedIncarnation
                    && manager.isExactDeferredEngineGameAnalysisRecoveryLocked(
                        recovery.engine, expectedIncarnation, recovery));
      }
    } finally {
      ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK.unlock();
    }
  }

  private static void completeDeferredEngineGameRecovery(
      EngineGameRecoveryBatch recoveryBatch,
      EngineGameDeferredRecovery recovery,
      String failureDetail,
      Throwable failure) {
    if (recovery == null || !recovery.completed.compareAndSet(false, true)) {
      return;
    }
    InitialEngineStartupSynchronization synchronization =
        takeDeferredEngineGameRecoverySynchronization(recovery);
    AtomicBoolean settled = new AtomicBoolean();
    Runnable settlement =
        () -> {
          if (settled.compareAndSet(false, true)) {
            finishDeferredEngineGameRecovery(
                recoveryBatch, recovery, failureDetail, failure);
          }
        };
    if (synchronization == null) {
      settlement.run();
      return;
    }
    boolean callbackRegistered = false;
    try {
      // Start-attempt cleanup must run only after the lifecycle claim releases its endpoint gates.
      // Both success and failure fence callbacks execute before that release.
      synchronization.runAfterCompletionRelease(settlement);
      callbackRegistered = true;
    } catch (RuntimeException | Error registrationFailure) {
      registrationFailure.printStackTrace();
    }
    try {
      synchronization.close();
    } catch (RuntimeException | Error closeFailure) {
      closeFailure.printStackTrace();
    }
    if (!callbackRegistered) {
      settlement.run();
    }
  }

  private static void finishDeferredEngineGameRecovery(
      EngineGameRecoveryBatch recoveryBatch,
      EngineGameDeferredRecovery recovery,
      String failureDetail,
      Throwable failure) {
    Leelaz.UpdateEngineStartAttempt startAttempt = recovery.startAttempt;
    if (startAttempt != null && !recovery.startAttemptCommitted) {
      Throwable cleanupCause =
          failure != null
              ? failure
              : new IllegalStateException(
                  failureDetail == null
                      ? "deferred engine-game recovery was superseded"
                      : failureDetail);
      try {
        startAttempt.failClose(cleanupCause);
      } catch (RuntimeException | Error cleanupFailure) {
        if (cleanupCause != cleanupFailure) {
          try {
            cleanupCause.addSuppressed(cleanupFailure);
          } catch (RuntimeException | Error ignored) {
          }
        }
        cleanupFailure.printStackTrace();
      }
    }
    if (failureDetail != null) {
      Object replacementIncarnation = recovery.replacementIncarnation;
      if (replacementIncarnation != null) {
        recovery.engine.runIfCurrentEngineIncarnation(
            replacementIncarnation,
            () -> {
              recovery.engine.isLoaded = false;
              recovery.engine.isDownWithError = true;
            });
      }
      if (failure != null) {
        failure.printStackTrace();
      }
    }
    boolean dispatchNext = false;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (activeEngineGameRecoveryBatch == recoveryBatch
          && recoveryBatch.current == recovery) {
        recoveryBatch.current = null;
        dispatchNext = true;
      }
    }
    if (dispatchNext) {
      dispatchNextDeferredEngineGameRecovery(recoveryBatch);
    }
    try {
      recovery.transaction.manager.afterDeferredEngineGameRecovery(recovery, failureDetail);
    } catch (RuntimeException | Error observerFailure) {
      observerFailure.printStackTrace();
    }
  }

  private static void closeDeferredEngineGameRecoverySynchronization(
      EngineGameDeferredRecovery recovery) {
    InitialEngineStartupSynchronization synchronization =
        takeDeferredEngineGameRecoverySynchronization(recovery);
    if (synchronization == null) {
      return;
    }
    try {
      synchronization.close();
    } catch (RuntimeException | Error closeFailure) {
      closeFailure.printStackTrace();
    }
  }

  private static InitialEngineStartupSynchronization
      takeDeferredEngineGameRecoverySynchronization(EngineGameDeferredRecovery recovery) {
    synchronized (recovery) {
      InitialEngineStartupSynchronization synchronization = recovery.synchronization;
      recovery.synchronization = null;
      return synchronization;
    }
  }

  protected Thread createDeferredEngineGameRecoveryWorker(Runnable task, String name) {
    return new Thread(task, name);
  }

  /** Deterministic test seam; production never blocks or mutates a recovery at a stage gate. */
  protected void beforeDeferredEngineGameRecoveryStage(
      EngineGameDeferredRecovery recovery, DeferredEngineGameRecoveryStage stage) {}

  /** Deterministic completion observer for recovery state-machine tests. */
  protected void afterDeferredEngineGameRecovery(
      EngineGameDeferredRecovery recovery, String failureDetail) {}

  static boolean hasDeferredEngineGameRecoveryGateForTest() {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return activeEngineGameRecoveryBatch != null;
    }
  }

  private static void runAfterEngineGameTransactionRetirement(
      EngineGameOwnerTransaction transaction,
      Runnable continuation,
      Runnable schedulingFailure) {
    if (transaction == null || continuation == null) {
      return;
    }
    if (!transaction.retirementContinuation.compareAndSet(
        null, new EngineGameRetirementContinuation(continuation, schedulingFailure))) {
      throw new IllegalStateException("Engine-game retirement continuation already installed");
    }
    if (transaction.retirementFinished.get()) {
      dispatchEngineGameRetirementContinuation(transaction);
    }
  }



  private static void dispatchEngineGameRetirementContinuation(
      EngineGameOwnerTransaction transaction) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (activeEngineGameRecoveryBatch != null
          && activeEngineGameRecoveryBatch.transaction == transaction) {
        return;
      }
    }
    EngineGameRetirementContinuation continuation =
        transaction.retirementContinuation.getAndSet(null);
    if (continuation == null) {
      return;
    }
    EngineManager manager = transaction.manager;
    AtomicInteger owner = new AtomicInteger();
    Runnable guarded =
        () -> {
          if (!owner.compareAndSet(0, 1)) {
            return;
          }
          continuation.action.run();
        };
    try {
      Thread worker =
          manager.createEngineGameRetirementContinuationWorker(
              guarded, "engine-game-retirement-" + transaction.epoch);
      worker.setDaemon(true);
      worker.start();
    } catch (RuntimeException | Error schedulingFailure) {
      if (!owner.compareAndSet(0, 2)) {
        return;
      }
      try {
        ForkJoinPool.commonPool().execute(continuation.action);
      } catch (RuntimeException | Error fallbackFailure) {
        appendEngineGameFailure(schedulingFailure, fallbackFailure);
        if (continuation.schedulingFailure != null) {
          try {
            continuation.schedulingFailure.run();
          } catch (RuntimeException | Error restoreFailure) {
            appendEngineGameFailure(schedulingFailure, restoreFailure);
          }
        }
        schedulingFailure.printStackTrace();
      }
    }
  }

  protected Thread createEngineGameRetirementContinuationWorker(Runnable task, String name) {
    return new Thread(task, name);
  }

  private static Throwable appendEngineGameFailure(Throwable primary, Throwable cleanup) {
    if (cleanup == null) {
      return primary;
    }
    if (primary == null) {
      return cleanup;
    }
    if (primary != cleanup) {
      try {
        primary.addSuppressed(cleanup);
      } catch (RuntimeException | Error ignored) {
      }
    }
    return primary;
  }

  private static void interruptEngineGameWorkers(EngineGameOwnerTransaction transaction) {
    Thread current = Thread.currentThread();
    for (Thread worker : transaction.workers) {
      if (worker != null && worker != current) {
        worker.interrupt();
      }
    }
  }

  private static void restoreFailedEngineGameTransaction(
      EngineGameOwnerTransaction transaction, Throwable failure, Runnable afterRestore) {
    if (transaction.manager != null) {
      try {
        transaction.manager.restoreUiAfterEngineGameStartAbort(
            new EngineGameInactiveUiToken(
                transaction.manager,
                transaction.plan,
                transaction.inactiveEpoch,
                transaction),
            afterRestore);
        return;
      } catch (Throwable cleanupFailure) {
        if (failure != null && cleanupFailure != failure) {
          try {
            failure.addSuppressed(cleanupFailure);
          } catch (Throwable ignored) {
          }
        }
      }
    }
    if (afterRestore != null) {
      afterRestore.run();
    }
  }

  static boolean activateEngineGameTransaction(
      EngineGameOwnerTransaction transaction,
      Leelaz selectedEngine,
      int selectedIndex,
      Object blackIncarnation,
      Object whiteIncarnation) {
    if (transaction == null
        || selectedEngine == null
        || blackIncarnation == null
        || whiteIncarnation == null) {
      return false;
    }
    return changePrimarySelection(() -> {
        if (!isCurrentEngineGameTransactionLocked(transaction)
            || transaction.phase != EngineGamePhase.DISPATCHED
            || System.nanoTime() >= engineGameDeadlineNanos(transaction)
            || (selectedIndex == transaction.blackIndex
                ? selectedEngine != transaction.blackEngine
                : selectedIndex == transaction.whiteIndex
                    ? selectedEngine != transaction.whiteEngine
                    : true)
            || !isExactCatalogSlot(transaction.manager, selectedIndex, selectedEngine)
            || (transaction.blackStartupIncarnation != null
                && transaction.blackStartupIncarnation != blackIncarnation)
            || (transaction.whiteStartupIncarnation != null
                && transaction.whiteStartupIncarnation != whiteIncarnation)) {
          return false;
        }
        AtomicBoolean activated = new AtomicBoolean();
        boolean primaryCurrent =
            Lizzie.runIfPrimaryEngineWithMutation(
                transaction.previousPrimary,
                transaction.previousPrimaryGeneration,
                primaryMutation ->
                    Leelaz.runIfCurrentLiveEngineIncarnations(
                        transaction.blackEngine,
                        blackIncarnation,
                        transaction.whiteEngine,
                        whiteIncarnation,
                        () -> {
                          if (isCurrentEngineGameTransactionLocked(transaction)
                              && transaction.phase == EngineGamePhase.DISPATCHED) {
                            primaryMutation.replaceWith(selectedEngine);
                            currentEngineNo = selectedIndex;
                            isEmpty = false;
                            transaction.blackIncarnation = blackIncarnation;
                            transaction.whiteIncarnation = whiteIncarnation;
                            transaction.phase = EngineGamePhase.ACTIVE;
                            activated.set(true);
                          }
                        }));
        return primaryCurrent && activated.get();
    });
  }

  private static EngineGameStopClaim invalidateEngineGameTransaction() {
    while (true) {
      EngineGameOwnerTransaction transaction;
      EngineGamePlan stoppedGame;
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        transaction = activeEngineGameTransaction;
        stoppedGame = transaction == null ? null : transaction.plan;
        if (transaction == null) {
          return new EngineGameStopClaim(
              null, stoppedGame, false, false, engineGameTransactionSequence);
        }
      }
      if (claimTerminalEngineGameTransaction(transaction, EngineGamePhase.CANCELLED, null, true)) {
        synchronized (ENGINE_SELECTION_STATE_LOCK) {
          return new EngineGameStopClaim(
              transaction,
              transaction.plan,
              transaction.gameWasActiveBeforeTerminal,
              transaction.gameWasStartingBeforeTerminal,
              engineGameTransactionSequence);
        }
      }
    }
  }

  private static void invalidateEngineGameTransactionIfCurrent(EngineGameOwnerTransaction transaction) {
    claimTerminalEngineGameTransaction(transaction, EngineGamePhase.FAILED, null, false);
    finishAutomaticEngineGameRetirementIfQuiescent(transaction);
  }

  protected long engineGameStartupTimeoutMillis() {
    return TimeUnit.SECONDS.toMillis(30L);
  }

  protected long engineGameNameRecognitionTimeoutMillis() {
    return ENGINE_GAME_NAME_RECOGNITION_TIMEOUT_MILLIS;
  }

  static void logEngineGameStartRefused(String reason) {
    ENGINE_LOG.info("engine-game event=start-refused reason={}", reason);
  }

  private void notifyEngineGameStartSucceeded() {
    Lizzie.engineGame.onOwnerPlaying();
  }

  private void notifyEngineGameStartFailed(String message) {
    Throwable cause = null;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (retiringEngineGameTransaction != null) {
        cause = retiringEngineGameTransaction.terminalFailure();
      }
    }
    Lizzie.engineGame.onOwnerStartFailed(cause);
  }


  /**
   * Returns the first-stage budget for this exact pair of participants.
   *
   * <p>PK startup delegates each endpoint to the normal startup synchronizer, whose supported
   * budgets are 60 seconds for remote engines, 90/180 seconds for bundled runtimes, and longer
   * while OpenCL tuning is observed. A shorter transaction-wide constant must not cancel that
   * legitimate endpoint work first.
   */
  protected long engineGameStartupTimeoutMillis(EngineGamePlan plan) {
    long timeoutMillis = Math.max(1L, engineGameStartupTimeoutMillis());
    if (plan == null || engineList == null) {
      return timeoutMillis;
    }
    int[] participantIndexes = {plan.blackIndex(), plan.whiteIndex()};
    for (int participantIndex : participantIndexes) {
      if (participantIndex < 0 || participantIndex >= engineList.size()) {
        continue;
      }
      Leelaz participant = engineList.get(participantIndex);
      if (participant != null) {
        timeoutMillis =
            Math.max(timeoutMillis, Math.max(1L, engineSynchronizationTimeoutMillis(participant)));
      }
    }
    return timeoutMillis;
  }

  static long engineGameDeadlineNanos(EngineGameOwnerTransaction transaction) {
    if (transaction == null) {
      return Long.MIN_VALUE;
    }
    int[] participantIndexes = {
      transaction.blackIndex, transaction.whiteIndex
    };
    for (int participant = 0; participant < participantIndexes.length; participant++) {
      Leelaz engine = exactEngineGameParticipant(transaction, participantIndexes[participant]);
      Object incarnation = participant == 0
          ? transaction.blackStartupIncarnation : transaction.whiteStartupIncarnation;
      if (engine != null && incarnation != null) {
        extendEngineGameDeadline(transaction.deadlineNanos,
            engine.startupDeadlineNanos(incarnation, Long.MIN_VALUE));
      }
    }
    return transaction.deadlineNanos.get();
  }

  private static void extendEngineGameDeadline(AtomicLong deadline, long candidate) {
    while (true) {
      long current = deadline.get();
      if (candidate <= current || deadline.compareAndSet(current, candidate)) {
        return;
      }
    }
  }

  private static Leelaz exactEngineGameParticipant(
      EngineGameOwnerTransaction transaction, int participantIndex) {
    if (transaction == null) {
      return null;
    }
    Leelaz participant =
        participantIndex == transaction.blackIndex
            ? transaction.blackEngine
            : participantIndex == transaction.whiteIndex ? transaction.whiteEngine : null;
    return participant != null
            && isExactCatalogSlot(transaction.manager, participantIndex, participant)
        ? participant
        : null;
  }

  public static boolean setEngineGamePonderEnabled(boolean enabled) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.config == null) {
        return false;
      }
      // Changing routing mode in the middle of a game can leave PRIMARY pointing at the
      // non-moving participant until the next engine response. Apply it to future games only.
      if (activeEngineGameTransaction != null) {
        return Lizzie.config.enginePkPonder;
      }
      Lizzie.config.enginePkPonder = enabled;
      return enabled;
    }
  }

  static final class DeferredEngineGamePrimaryPublication {
    private final EngineManager expectedManager;
    private final EngineGamePlan expectedPlan;
    private final EngineGameOwnerTransaction expectedTransaction;
    private final long expectedEpoch;
    private final int expectedIndex;
    private final Leelaz engine;
    private final Leelaz expectedPreviousPrimary;
    private final long expectedPrimaryGeneration;
    private final Object expectedEngineIncarnation;
    private final int expectedBlackIndex;
    private final int expectedWhiteIndex;
    private final boolean expectedPonderRouting;
    private final Board expectedBoard;
    private final BoardHistoryList expectedBoardHistory;
    private final long expectedBoardRevision;
    private final boolean expectedBlackToPlay;

    private DeferredEngineGamePrimaryPublication(
        EngineManager expectedManager,
        EngineGamePlan expectedPlan,
        EngineGameOwnerTransaction expectedTransaction,
        int expectedIndex,
        Leelaz engine,
        Leelaz expectedPreviousPrimary,
        long expectedPrimaryGeneration,
        Object expectedEngineIncarnation,
        boolean expectedPonderRouting,
        Board expectedBoard,
        long expectedBoardRevision,
        boolean expectedBlackToPlay) {
      this.expectedManager = expectedManager;
      this.expectedPlan = expectedPlan;
      this.expectedTransaction = expectedTransaction;
      this.expectedEpoch = expectedTransaction == null ? -1L : expectedTransaction.epoch;
      this.expectedIndex = expectedIndex;
      this.engine = engine;
      this.expectedPreviousPrimary = expectedPreviousPrimary;
      this.expectedPrimaryGeneration = expectedPrimaryGeneration;
      this.expectedEngineIncarnation = expectedEngineIncarnation;
      this.expectedBlackIndex = expectedPlan == null ? -1 : expectedPlan.blackIndex();
      this.expectedWhiteIndex = expectedPlan == null ? -1 : expectedPlan.whiteIndex();
      this.expectedPonderRouting = expectedPonderRouting;
      this.expectedBoard = expectedBoard;
      this.expectedBoardHistory = expectedBoard == null ? null : expectedBoard.getHistory();
      this.expectedBoardRevision = expectedBoardRevision;
      this.expectedBlackToPlay = expectedBlackToPlay;
    }

    boolean publish() {
      return publishEngineGamePrimaryIfCurrent(this);
    }
  }

  /**
   * Selection-locked engine-game identity captured when a reader line enters parsing.
   *
   * <p>Batch games reuse catalog slots and engine objects. This context freezes the monotonic epoch
   * and routing mode before the parser can block.
   */
  static final class EngineGamePrimaryContext {
    final EngineManager manager;
    final EngineGamePlan plan;
    final EngineGameOwnerTransaction transaction;
    final long epoch;
    final int blackIndex;
    final int whiteIndex;
    final boolean ponderRouting;
    final Leelaz participant;
    final int participantIndex;
    final Object participantIncarnation;
    final Leelaz blackEngine;
    final Leelaz whiteEngine;
    final Board board;
    final BoardHistoryList boardHistory;
    final BoardHistoryNode boardNode;
    final int moveNumber;
    final long boardRevision;
    final boolean blackToPlay;

    private EngineGamePrimaryContext(
        EngineManager manager,
        EngineGamePlan plan,
        EngineGameOwnerTransaction transaction,
        boolean ponderRouting,
        Leelaz participant,
        int participantIndex,
        Object participantIncarnation,
        Board board) {
      this.manager = manager;
      this.plan = plan;
      this.transaction = transaction;
      this.epoch = transaction.epoch;
      this.blackIndex = plan.blackIndex();
      this.whiteIndex = plan.whiteIndex();
      this.ponderRouting = ponderRouting;
      this.participant = participant;
      this.participantIndex = participantIndex;
      this.participantIncarnation = participantIncarnation;
      this.blackEngine = transaction.blackEngine;
      this.whiteEngine = transaction.whiteEngine;
      this.board = board;
      this.boardHistory = board == null ? null : board.getHistory();
      this.boardNode = boardHistory == null ? null : boardHistory.getCurrentHistoryNode();
      this.moveNumber = boardHistory == null ? -1 : boardHistory.getMoveNumber();
      this.boardRevision = board == null ? -1L : board.getContextRevision();
      this.blackToPlay = boardHistory != null && boardHistory.isBlacksTurn();
    }
  }

  /**
   * Exact ownership frozen when a genmove request is admitted.
   *
   * <p>The same engine objects and reader bindings may be reused by consecutive batch games. A
   * response therefore belongs to the transaction/board frame that issued the command, not to the
   * global game that happens to be active when the line eventually arrives.
   */
  static final class EngineGameMoveResponseContext {
    final EngineManager manager;
    final EngineGamePlan plan;
    final EngineGameOwnerTransaction transaction;
    final long epoch;
    final Leelaz participant;
    final int participantIndex;
    final Object participantIncarnation;
    final Leelaz blackEngine;
    final Leelaz whiteEngine;
    final Board board;
    final BoardHistoryList boardHistory;
    final BoardHistoryNode boardNode;
    final long searchRevision;
    final int moveNumber;
    final long boardRevision;
    final boolean blackToPlay;
    final boolean genmoveMode;

    private EngineGameMoveResponseContext(
        EngineManager manager,
        EngineGamePlan plan,
        EngineGameOwnerTransaction transaction,
        Leelaz participant,
        int participantIndex,
        Object participantIncarnation,
        Board board,
        long boardRevision,
        boolean blackToPlay) {
      this.manager = manager;
      this.plan = plan;
      this.transaction = transaction;
      this.epoch = transaction.epoch;
      this.searchRevision = transaction.searchRevision;
      this.participant = participant;
      this.participantIndex = participantIndex;
      this.participantIncarnation = participantIncarnation;
      this.blackEngine = transaction.blackEngine;
      this.whiteEngine = transaction.whiteEngine;
      this.board = board;
      this.boardHistory = board.getHistory();
      this.boardNode = this.boardHistory.getCurrentHistoryNode();
      this.moveNumber = this.boardHistory.getMoveNumber();
      this.boardRevision = boardRevision;
      this.blackToPlay = blackToPlay;
      this.genmoveMode = transaction.isGenmove();
    }
  }

  /** Exact board/turn ownership produced by committing one engine-game move. */
  static final class EngineGamePostMoveToken {
    final EngineGameOwnerTransaction transaction;
    final long epoch;
    final long searchRevision;
    final Board board;
    final BoardHistoryList boardHistory;
    final BoardHistoryNode boardNode;
    final int moveNumber;
    final long boardRevision;
    final boolean blackToPlay;
    private final AtomicBoolean clockSyncClaimed = new AtomicBoolean();

    private EngineGamePostMoveToken(
        EngineGameOwnerTransaction transaction,
        Board board,
        BoardHistoryNode boardNode,
        long boardRevision,
        boolean blackToPlay) {
      this.transaction = transaction;
      this.epoch = transaction.epoch;
      this.searchRevision = transaction.searchRevision;
      this.board = board;
      this.boardHistory = board.getHistory();
      this.boardNode = boardNode;
      this.moveNumber = boardNode == null ? -1 : boardNode.getData().moveNumber;
      this.boardRevision = boardRevision;
      this.blackToPlay = blackToPlay;
    }
  }

  /** One exact, once-only clock synchronization admitted for a committed engine-game turn. */
  static final class EngineGameClockSync {
    final EngineGamePostMoveToken turn;
    final Leelaz endpoint;
    final Object endpointIncarnation;
    final String command;
    final String invalidReason;

    private EngineGameClockSync(
        EngineGamePostMoveToken turn,
        Leelaz endpoint,
        Object endpointIncarnation,
        String command,
        String invalidReason) {
      this.turn = turn;
      this.endpoint = endpoint;
      this.endpointIncarnation = endpointIncarnation;
      this.command = command;
      this.invalidReason = invalidReason;
    }

    boolean requiresCommand() {
      return endpoint != null && endpointIncarnation != null && command != null;
    }

    boolean isValid() {
      return invalidReason == null;
    }
  }

  /** Pins an admitted response to its retiring transaction without holding a lock across I/O. */
  static final class EngineGameMoveResponseLease implements AutoCloseable {
    private final EngineGameOperationLease operation;

    private EngineGameMoveResponseLease(EngineGameOperationLease operation) {
      this.operation = operation;
    }

    boolean isCurrent() {
      return operation.isCurrent();
    }

    @Override
    public void close() {
      operation.close();
    }
  }

  /**
   * Keeps a physically emitted engine-game command attached to its retiring transaction.
   *
   * <p>Terminal cancellation never waits for this lease. Retirement (and therefore admission of a
   * same-stream successor) waits for both response settlement and physical writer completion, or
   * an exact binding abort. An early response cannot hide a still-blocked flush from the watchdog.
   */
  static final class EngineGamePhysicalRequestLease implements AutoCloseable {
    private static final int OPEN = 0;
    private static final int RESPONSE_SETTLED = 1;
    private static final int OUTPUT_FINISHED = 2;
    private static final int FORCE_CLAIMED = 4;
    private static final int CLOSED = 8;

    private final EngineGameOwnerTransaction transaction;
    private final Leelaz endpoint;
    private final Object endpointIncarnation;
    private final EngineGameOperationLease operation;
    private final AtomicInteger state = new AtomicInteger(OPEN);

    private EngineGamePhysicalRequestLease(
        EngineGameOwnerTransaction transaction,
        Leelaz endpoint,
        Object endpointIncarnation,
        EngineGameOperationLease operation) {
      this.transaction = transaction;
      this.endpoint = endpoint;
      this.endpointIncarnation = endpointIncarnation;
      this.operation = operation;
      transaction.physicalRequests.add(this);
    }

    private boolean isOpen() {
      return state.get() < FORCE_CLAIMED;
    }

    private boolean samePhysicalStream(EngineGamePhysicalRequestLease other) {
      return other != null
          && endpoint == other.endpoint
          && endpointIncarnation == other.endpointIncarnation;
    }

    private boolean claimForce() {
      int current;
      do {
        current = state.get();
        if (current >= FORCE_CLAIMED) return false;
      } while (!state.compareAndSet(current, FORCE_CLAIMED));
      return true;
    }

    private void finishForce() {
      if (state.compareAndSet(FORCE_CLAIMED, CLOSED)) {
        finishClose();
      }
    }

    private void finishClose() {
      transaction.physicalRequests.remove(this);
      operation.close();
    }

    @Override
    public void close() {
      complete(RESPONSE_SETTLED);
    }

    void outputFinished() {
      complete(OUTPUT_FINISHED);
    }

    private void complete(int completion) {
      while (true) {
        int current = state.get();
        if (current >= FORCE_CLAIMED) return;
        int next = current | completion;
        if (next == (RESPONSE_SETTLED | OUTPUT_FINISHED)) next = CLOSED;
        if (state.compareAndSet(current, next)) {
          if (next == CLOSED) finishClose();
          return;
        }
      }
    }
  }

  static EngineGameMoveResponseContext captureEngineGameMoveResponseContext(
      EngineGameOwnerTransaction transaction,
      Leelaz participant,
      Object participantIncarnation,
      String color) {
    if (transaction == null
        || participant == null
        || participantIncarnation == null
        || color == null) {
      return null;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || transaction.phase != EngineGamePhase.ACTIVE
          || !transaction.isGenmove()
          || Lizzie.board == null) {
        return null;
      }
      boolean blackToPlay = Lizzie.board.getHistory().isBlacksTurn();
      boolean requestsBlack = color.equalsIgnoreCase("b");
      int participantIndex = requestsBlack ? transaction.blackIndex : transaction.whiteIndex;
      Object expectedIncarnation =
          requestsBlack ? transaction.blackIncarnation : transaction.whiteIncarnation;
      if (requestsBlack != blackToPlay
          || expectedIncarnation != participantIncarnation
          || !isExactCatalogSlot(transaction.manager, participantIndex, participant)) {
        return null;
      }
      AtomicBoolean live = new AtomicBoolean();
      participant.runIfCurrentLiveEngineIncarnation(
          participantIncarnation, () -> live.set(true));
      if (!live.get()) {
        return null;
      }
      return new EngineGameMoveResponseContext(
          transaction.manager,
          transaction.plan,
          transaction,
          participant,
          participantIndex,
          participantIncarnation,
          Lizzie.board,
          Lizzie.board.getContextRevision(),
          blackToPlay);
    }
  }

  static EngineGameMoveResponseContext captureEngineGameMoveResponseContext(
      EngineGamePostMoveToken turn,
      Leelaz participant,
      Object participantIncarnation,
      String color) {
    if (turn == null
        || participant == null
        || participantIncarnation == null
        || color == null) {
      return null;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGamePostMoveTokenLocked(turn)) {
        return null;
      }
      EngineGameOwnerTransaction transaction = turn.transaction;
      boolean requestsBlack = color.equalsIgnoreCase("b");
      int participantIndex = requestsBlack ? transaction.blackIndex : transaction.whiteIndex;
      Leelaz expectedParticipant =
          requestsBlack ? transaction.blackEngine : transaction.whiteEngine;
      Object expectedIncarnation =
          requestsBlack ? transaction.blackIncarnation : transaction.whiteIncarnation;
      if (requestsBlack != turn.blackToPlay
          || participant != expectedParticipant
          || participantIncarnation != expectedIncarnation
          || !isExactCatalogSlot(transaction.manager, participantIndex, participant)
          || !participant.isCurrentLiveEngineIncarnation(participantIncarnation)) {
        return null;
      }
      return new EngineGameMoveResponseContext(
          transaction.manager,
          transaction.plan,
          transaction,
          participant,
          participantIndex,
          participantIncarnation,
          turn.board,
          turn.boardRevision,
          turn.blackToPlay);
    }
  }

  static EngineGamePhysicalRequestLease claimEngineGameMoveOutput(
      EngineGameMoveResponseContext context, Runnable carrierInstallation) {
    if (context == null || carrierInstallation == null) {
      return null;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameMoveResponseLocked(context)
          || !context.participant.isCurrentLiveEngineIncarnation(
              context.participantIncarnation)) {
        return null;
      }
      context.transaction.operationsInFlight.incrementAndGet();
      EngineGameOperationLease operation = new EngineGameOperationLease(context.transaction);
      try {
        carrierInstallation.run();
        return new EngineGamePhysicalRequestLease(
            context.transaction,
            context.participant,
            context.participantIncarnation,
            operation);
      } catch (RuntimeException | Error installationFailure) {
        operation.close();
        throw installationFailure;
      }
    }
  }

  static EngineGamePhysicalRequestLease claimEngineGamePostMoveOutput(
      EngineGamePostMoveToken token, Leelaz endpoint, Object endpointIncarnation) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGamePostMoveTokenLocked(token)
          || endpoint == null
          || endpointIncarnation == null) {
        return null;
      }
      EngineGameOwnerTransaction transaction = token.transaction;
      Object expectedIncarnation =
          endpoint == transaction.blackEngine
              ? transaction.blackIncarnation
              : endpoint == transaction.whiteEngine ? transaction.whiteIncarnation : null;
      if (expectedIncarnation != endpointIncarnation
          || !endpoint.isCurrentLiveEngineIncarnation(endpointIncarnation)) {
        return null;
      }
      transaction.operationsInFlight.incrementAndGet();
      return new EngineGamePhysicalRequestLease(
          transaction,
          endpoint,
          endpointIncarnation,
          new EngineGameOperationLease(transaction));
    }
  }

  static EngineGamePhysicalRequestLease claimEngineGameStartupOutput(
      EngineGameOwnerTransaction transaction, Leelaz endpoint, Object endpointIncarnation) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || endpoint == null
          || endpointIncarnation == null) {
        return null;
      }
      Object frozenIncarnation;
      int endpointIndex;
      if (endpoint == transaction.blackEngine) {
        frozenIncarnation =
            transaction.blackIncarnation != null
                ? transaction.blackIncarnation
                : transaction.blackStartupIncarnation;
        endpointIndex = transaction.blackIndex;
      } else if (endpoint == transaction.whiteEngine) {
        frozenIncarnation =
            transaction.whiteIncarnation != null
                ? transaction.whiteIncarnation
                : transaction.whiteStartupIncarnation;
        endpointIndex = transaction.whiteIndex;
      } else {
        return null;
      }
      if (!isExactCatalogSlot(transaction.manager, endpointIndex, endpoint)
          || (frozenIncarnation != null && frozenIncarnation != endpointIncarnation)
          || !endpoint.isCurrentStartupEngineIncarnation(endpointIncarnation)) {
        return null;
      }
      if (endpoint == transaction.blackEngine && transaction.blackStartupIncarnation == null) {
        transaction.blackStartupIncarnation = endpointIncarnation;
      } else if (endpoint == transaction.whiteEngine
          && transaction.whiteStartupIncarnation == null) {
        transaction.whiteStartupIncarnation = endpointIncarnation;
      }
      transaction.operationsInFlight.incrementAndGet();
      return new EngineGamePhysicalRequestLease(
          transaction,
          endpoint,
          endpointIncarnation,
          new EngineGameOperationLease(transaction));
    }
  }

  static boolean bindEngineGameStartupIncarnation(
      EngineGameOwnerTransaction transaction, Leelaz endpoint, Object endpointIncarnation) {
    if (transaction == null || endpoint == null || endpointIncarnation == null) {
      return false;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || !endpoint.isCurrentStartupEngineIncarnation(endpointIncarnation)) {
        return false;
      }
      if (endpoint == transaction.blackEngine) {
        if (!isExactCatalogSlot(transaction.manager, transaction.blackIndex, endpoint)
            || (transaction.blackStartupIncarnation != null
                && transaction.blackStartupIncarnation != endpointIncarnation)) {
          return false;
        }
        transaction.blackStartupIncarnation = endpointIncarnation;
        return true;
      }
      if (endpoint == transaction.whiteEngine) {
        if (!isExactCatalogSlot(transaction.manager, transaction.whiteIndex, endpoint)
            || (transaction.whiteStartupIncarnation != null
                && transaction.whiteStartupIncarnation != endpointIncarnation)) {
          return false;
        }
        transaction.whiteStartupIncarnation = endpointIncarnation;
        return true;
      }
      return false;
    }
  }

  static EngineGameMoveResponseLease claimEngineGameMoveResponse(
      EngineGameMoveResponseContext context) {
    if (context == null || context.transaction == null) {
      return null;
    }
    EngineGameOwnerTransaction transaction = context.transaction;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameMoveResponseLocked(context)) {
        return null;
      }
      AtomicBoolean bothLive = new AtomicBoolean();
      Leelaz.runIfCurrentLiveEngineIncarnations(
          transaction.blackEngine,
          transaction.blackIncarnation,
          transaction.whiteEngine,
          transaction.whiteIncarnation,
          () -> bothLive.set(true));
      if (!bothLive.get()) {
        return null;
      }
      transaction.operationsInFlight.incrementAndGet();
      return new EngineGameMoveResponseLease(new EngineGameOperationLease(transaction));
    }
  }

  private static boolean isCurrentEngineGameMoveResponseLocked(
      EngineGameMoveResponseContext context) {
    EngineGameOwnerTransaction transaction = context.transaction;
    Object expectedParticipantIncarnation =
        context.participantIndex == context.plan.blackIndex()
            ? transaction.blackIncarnation
            : transaction.whiteIncarnation;
    return isCurrentEngineGameTransactionLocked(transaction)
        && transaction.phase == EngineGamePhase.ACTIVE
        && transaction.manager == context.manager
        && transaction.plan == context.plan
        && transaction.epoch == context.epoch
        && transaction.searchRevision == context.searchRevision
        && engineGameTransactionSequence == context.epoch
        && context.plan.genmove() == context.genmoveMode
        && expectedParticipantIncarnation == context.participantIncarnation
        && isExactCatalogSlot(context.manager, context.participantIndex, context.participant)
        && Lizzie.board == context.board
        && context.board.getHistory() == context.boardHistory
        && context.boardHistory.getCurrentHistoryNode() == context.boardNode
        && context.boardHistory.getMoveNumber() == context.moveNumber
        && context.board.getContextRevision() == context.boardRevision
        && context.boardHistory.isBlacksTurn() == context.blackToPlay;
  }

  static boolean isCurrentEngineGameMoveResponse(EngineGameMoveResponseContext context) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return isCurrentEngineGameMoveResponseLocked(context);
    }
  }

  /** Returns whether the exact captured no-capture game has exhausted every board point. */
  static boolean isExactEngineGameBoardFull(EngineGameMoveResponseContext context) {
    AtomicBoolean full = new AtomicBoolean();
    if (!runIfCurrentEngineGameMoveResponse(
        context,
        () -> {
          if (!context.transaction.noCapture) {
            return;
          }
          full.set(true);
          for (Stone stone : context.boardHistory.getData().stones) {
            if (stone == Stone.EMPTY) {
              full.set(false);
              return;
            }
          }
        })) {
      return false;
    }
    return full.get();
  }

  /** Returns whether the exact post-move no-capture game has filled the board. */
  static boolean isExactEngineGameBoardFull(EngineGamePostMoveToken token) {
    AtomicBoolean full = new AtomicBoolean();
    if (!runIfCurrentEngineGamePostMoveToken(
        token,
        () -> {
          if (!token.transaction.noCapture) {
            return;
          }
          full.set(true);
          for (Stone stone : token.boardHistory.getData().stones) {
            if (stone == Stone.EMPTY) {
              full.set(false);
              return;
            }
          }
        })) {
      return false;
    }
    return full.get();
  }

  /**
   * Commits the board mutation and the selected-model publication as one short transaction
   * mutation. The board core is pure history mutation; all engine I/O and UI work follows the
   * returned exact post-move token.
   */
  static EngineGamePostMoveToken commitEngineGameMove(
      EngineGameMoveResponseContext response,
      Integer moveX,
      Integer moveY,
      Leelaz selectedEngine,
      int selectedIndex) {
    if (response == null || selectedEngine == null || (moveX == null) != (moveY == null)) {
      return null;
    }
    EngineGameOwnerTransaction transaction = response.transaction;
    EngineGamePostMoveToken[] committed = new EngineGamePostMoveToken[1];
    Throwable[] failure = new Throwable[1];
    Board.EngineGameMoveCommit[] boardCommit = new Board.EngineGameMoveCommit[1];
    transaction.mutationLock.lock();
    try {
      Object selectedIncarnation;
      Leelaz expectedPrimary;
      long expectedPrimaryGeneration;
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameMoveResponseLocked(response)) {
          return null;
        }
        if (!response.genmoveMode
            && ((transaction.komiState != null && transaction.komiState.pending())
                || EngineGameParameterSession.blocksSearch(transaction))) {
          return null;
        }
        selectedIncarnation =
            selectedIndex == transaction.blackIndex
                ? transaction.blackIncarnation
                : selectedIndex == transaction.whiteIndex
                    ? transaction.whiteIncarnation
                    : null;
        Leelaz frozenSelected =
            selectedIndex == transaction.blackIndex
                ? transaction.blackEngine
                : selectedIndex == transaction.whiteIndex ? transaction.whiteEngine : null;
        if (selectedIncarnation == null
            || selectedEngine != frozenSelected
            || !isExactCatalogSlot(transaction.manager, selectedIndex, selectedEngine)) {
          return null;
        }
        expectedPrimary = Lizzie.leelaz;
        expectedPrimaryGeneration = Lizzie.capturePrimaryEngineGeneration(expectedPrimary);
        if (expectedPrimaryGeneration < 0L) {
          return null;
        }
      }
      try {
        boardCommit[0] =
            moveX == null
                ? response.board.commitEngineGamePass(
                    response.boardHistory,
                    response.boardNode,
                    response.blackToPlay,
                    response.blackToPlay ? Stone.BLACK : Stone.WHITE,
                    transaction.newMoveNumberInBranch)
                : response.board.commitEngineGamePlace(
                    response.boardHistory,
                    response.boardNode,
                    response.blackToPlay,
                    moveX,
                    moveY,
                    response.blackToPlay ? Stone.BLACK : Stone.WHITE,
                    transaction.noCapture,
                    transaction.canSuicidal,
                    transaction.newMoveNumberInBranch);
        if (boardCommit[0] == null) {
          throw new IllegalStateException("Engine-game board rejected the exact move commit");
        }
        BoardHistoryNode nextNode = boardCommit[0].node();
        changePrimarySelection(() -> {
          if (!isCurrentEngineGameTransactionLocked(transaction)
              || Lizzie.board != response.board
              || response.board.getHistory() != response.boardHistory
              || response.boardHistory.getCurrentHistoryNode() != nextNode) {
            throw new IllegalStateException(
                "Engine-game ownership changed during board move commit");
          }
          long nextRevision = response.board.getContextRevision();
          boolean nextBlackToPlay = response.boardHistory.isBlacksTurn();
          if (response.boardHistory.getMoveNumber() != response.moveNumber + 1
              || nextBlackToPlay == response.blackToPlay) {
            throw new IllegalStateException(
                "Engine-game board mutation did not advance the captured turn");
          }
          AtomicBoolean published = new AtomicBoolean();
          boolean primaryCurrent =
              Lizzie.runIfPrimaryEngineWithMutation(
                  expectedPrimary,
                  expectedPrimaryGeneration,
                  primaryMutation ->
                      selectedEngine.runIfCurrentLiveEngineIncarnation(
                          selectedIncarnation,
                          () -> {
                            if (isCurrentEngineGameTransactionLocked(transaction)
                                && transaction.phase == EngineGamePhase.ACTIVE
                                && response.boardHistory.getCurrentHistoryNode() == nextNode
                                && response.board.getContextRevision() == nextRevision
                                && response.boardHistory.isBlacksTurn() == nextBlackToPlay) {
                              primaryMutation.replaceWith(selectedEngine);
                              currentEngineNo = selectedIndex;
                              isEmpty = false;
                              committed[0] =
                                  new EngineGamePostMoveToken(
                                      transaction,
                                      response.board,
                                      nextNode,
                                      nextRevision,
                                      nextBlackToPlay);
                              published.set(true);
                            }
                          }));
          if (!primaryCurrent || !published.get()) {
            throw new IllegalStateException(
                "Engine-game primary changed during board move commit");
          }
          return null;
        });
      } catch (RuntimeException | Error commitFailure) {
        failure[0] = commitFailure;
        if (boardCommit[0] != null
            && !response.board.rollbackEngineGameMove(
                response.boardHistory, response.boardNode, boardCommit[0])) {
          failure[0] =
              appendEngineGameFailure(
                  failure[0],
                  new IllegalStateException(
                      "Engine-game board move could not be rolled back after publication failure"));
        }
      }
    } finally {
      transaction.mutationLock.unlock();
    }
    if (failure[0] != null) {
      failEngineGameTransaction(transaction, failure[0]);
      if (failure[0] instanceof RuntimeException) {
        throw (RuntimeException) failure[0];
      }
      throw (Error) failure[0];
    }
    EngineGamePostMoveToken token = committed[0];
    if (token != null) {
      playEngineGameMoveSound(token.boardNode);
    }
    return token;
  }

  /** Engine-game moves follow the global stone-sound preference; audio never fails the move. */
  private static void playEngineGameMoveSound(BoardHistoryNode committedNode) {
    if (Lizzie.config == null || !Lizzie.config.playSound) {
      return;
    }
    try {
      Utils.playVoiceFile(committedNode);
    } catch (RuntimeException soundFailure) {
      ENGINE_LOG.warn(
          "Engine-game move sound failed ({}); the committed move is unaffected",
          soundFailure.getClass().getSimpleName());
    }
  }

  static boolean isCurrentEngineGamePostMoveToken(EngineGamePostMoveToken token) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return isCurrentEngineGamePostMoveTokenLocked(token);
    }
  }

  static EngineGameClockSync claimEngineGamePostMoveClockSync(
      EngineGamePostMoveToken token) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGamePostMoveTokenLocked(token)
          || !token.transaction.isGenmove()
          || !token.clockSyncClaimed.compareAndSet(false, true)) {
        return null;
      }
      EngineGameOwnerTransaction transaction = token.transaction;
      EngineCountDown clock =
          token.blackToPlay ? transaction.blackCountDown : transaction.whiteCountDown;
      if (clock == null) {
        return new EngineGameClockSync(token, null, null, null, null);
      }
      Leelaz endpoint = token.blackToPlay ? transaction.blackEngine : transaction.whiteEngine;
      Object endpointIncarnation =
          token.blackToPlay ? transaction.blackIncarnation : transaction.whiteIncarnation;
      if (!clock.belongsTo(endpoint, token.blackToPlay)
          || endpointIncarnation == null
          || !endpoint.isCurrentLiveEngineIncarnation(endpointIncarnation)) {
        // The once-only claim has already been consumed. Return an explicit invalid result so the
        // caller fails this transaction instead of silently abandoning the committed move with no
        // play/genmove successor. A plain null remains reserved for stale or duplicate callers.
        return new EngineGameClockSync(
            token,
            null,
            null,
            null,
            "Engine-game clock lost exact participant ownership");
      }
      String command = clock.claimTimeLeftCommand();
      return command == null
          ? new EngineGameClockSync(token, null, null, null, null)
          : new EngineGameClockSync(token, endpoint, endpointIncarnation, command, null);
    }
  }

  static boolean isCurrentEngineGamePostMoveCommand(
      EngineGamePostMoveToken token, Leelaz endpoint, Object endpointIncarnation) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGamePostMoveTokenLocked(token)
          || endpoint == null
          || endpointIncarnation == null) {
        return false;
      }
      EngineGameOwnerTransaction transaction = token.transaction;
      Object expectedIncarnation =
          endpoint == transaction.blackEngine
              ? transaction.blackIncarnation
              : endpoint == transaction.whiteEngine ? transaction.whiteIncarnation : null;
      return expectedIncarnation == endpointIncarnation
          && endpoint.isCurrentLiveEngineIncarnation(endpointIncarnation);
    }
  }

  private static boolean isCurrentEngineGamePostMoveTokenLocked(
      EngineGamePostMoveToken token) {
    return token != null
        && token.transaction != null
        && token.epoch == token.transaction.epoch
        && token.searchRevision == token.transaction.searchRevision
        && isCurrentEngineGameTransactionLocked(token.transaction)
        && token.transaction.phase == EngineGamePhase.ACTIVE
        && Lizzie.board == token.board
        && token.board.getHistory() == token.boardHistory
        && token.boardHistory.getCurrentHistoryNode() == token.boardNode
        && token.boardHistory.getMoveNumber() == token.moveNumber
        && token.board.getContextRevision() == token.boardRevision
        && token.boardHistory.isBlacksTurn() == token.blackToPlay;
  }

  static boolean publishEngineGameMovePrimaryIfCurrent(
      EngineGameMoveResponseContext response,
      Leelaz selectedEngine,
      int selectedIndex) {
    if (response == null || selectedEngine == null) {
      return false;
    }
    Leelaz expectedPrimary = Lizzie.leelaz;
    long expectedPrimaryGeneration = Lizzie.capturePrimaryEngineGeneration(expectedPrimary);
    return changePrimarySelection(() -> {
      EngineGameOwnerTransaction transaction = response.transaction;
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || transaction.phase != EngineGamePhase.ACTIVE
          || transaction.manager != response.manager
          || transaction.plan != response.plan
          || transaction.epoch != response.epoch
          || engineGameTransactionSequence != response.epoch
          || !isExactCatalogSlot(response.manager, selectedIndex, selectedEngine)) {
        return false;
      }
      Object selectedIncarnation =
          selectedIndex == response.plan.blackIndex()
              ? transaction.blackIncarnation
              : selectedIndex == response.plan.whiteIndex()
                  ? transaction.whiteIncarnation
                  : null;
      if (selectedIncarnation == null) {
        return false;
      }
      AtomicBoolean published = new AtomicBoolean();
      boolean primaryCurrent =
          Lizzie.runIfPrimaryEngineWithMutation(
              expectedPrimary,
              expectedPrimaryGeneration,
              primaryMutation ->
                  selectedEngine.runIfCurrentLiveEngineIncarnation(
                      selectedIncarnation,
                      () -> {
                        if (isCurrentEngineGameTransactionLocked(transaction)
                            && transaction.phase == EngineGamePhase.ACTIVE) {
                          primaryMutation.replaceWith(selectedEngine);
                          currentEngineNo = selectedIndex;
                          isEmpty = false;
                          published.set(true);
                        }
                      }));
      return primaryCurrent && published.get();
    });
  }

  static EngineGamePrimaryContext captureEngineGamePrimaryContext() {
    return captureEngineGamePrimaryContext(null, null);
  }

  /**
   * Freezes ownership of an unnumbered analysis stream at the physical command write.
   *
   * <p>The first analysis command can be written while the game is still {@link
   * EngineGamePhase#DISPATCHED}. Capturing the transaction and board frame here prevents an early
   * info line from falling through to ordinary autoplay before activation, and lets the same owner
   * become actionable once activation reaches the identical frame.
   */
  static EngineGamePrimaryContext captureEngineGameAnalysisOutputContext(
      EngineGameOwnerTransaction transaction, Leelaz participant, Object participantIncarnation) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || transaction.isGenmove()
          || participant == null
          || participantIncarnation == null
          || Lizzie.board == null) {
        return null;
      }
      int participantIndex =
          participant == transaction.blackEngine
              ? transaction.blackIndex
              : participant == transaction.whiteEngine ? transaction.whiteIndex : -1;
      Object expectedIncarnation =
          participantIndex == transaction.blackIndex
              ? (transaction.blackIncarnation != null
                  ? transaction.blackIncarnation
                  : transaction.blackStartupIncarnation)
              : participantIndex == transaction.whiteIndex
                  ? (transaction.whiteIncarnation != null
                      ? transaction.whiteIncarnation
                      : transaction.whiteStartupIncarnation)
                  : null;
      if (participantIndex < 0
          || expectedIncarnation != participantIncarnation
          || !isExactCatalogSlot(transaction.manager, participantIndex, participant)
          || !participant.isCurrentLiveEngineIncarnation(participantIncarnation)) {
        return null;
      }
      return new EngineGamePrimaryContext(
          transaction.manager,
          transaction.plan,
          transaction,
          Lizzie.config != null && Lizzie.config.enginePkPonder,
          participant,
          participantIndex,
          participantIncarnation,
          Lizzie.board);
    }
  }

  static boolean isCurrentEngineGameAnalysisOutputContext(EngineGamePrimaryContext context) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return isCurrentEngineGameAnalysisOutputContextLocked(context);
    }
  }

  static boolean runIfCurrentEngineGameAnalysisOutputContext(
      EngineGamePrimaryContext context, Runnable action) {
    if (context == null || context.transaction == null || action == null) {
      return false;
    }
    EngineGameOwnerTransaction transaction = context.transaction;
    Throwable failure = null;
    boolean executed = false;
    transaction.mutationLock.lock();
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentEngineGameAnalysisOutputContextLocked(context)) {
          return false;
        }
      }
      executed = true;
      try {
        action.run();
      } catch (RuntimeException | Error mutationFailure) {
        failure = mutationFailure;
      }
    } finally {
      transaction.mutationLock.unlock();
    }
    if (failure != null) {
      failEngineGameTransaction(transaction, failure);
    }
    if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    }
    if (failure instanceof Error) {
      throw (Error) failure;
    }
    return executed;
  }

  static EngineGamePrimaryContext activeEngineGameAnalysisOutputContext(
      EngineGamePrimaryContext context) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return isCurrentEngineGameAnalysisOutputContextLocked(context)
              && context.transaction.phase == EngineGamePhase.ACTIVE
          ? context
          : null;
    }
  }

  private static boolean isCurrentEngineGameAnalysisOutputContextLocked(
      EngineGamePrimaryContext context) {
    if (context == null
        || context.plan.genmove()
        || !isCurrentEngineGameTransactionLocked(context.transaction)
        || context.manager != context.transaction.manager
        || context.plan != context.transaction.plan
        || context.epoch != context.transaction.epoch
        || context.participant == null
        || context.participantIncarnation == null
        || context.board == null
        || Lizzie.board != context.board
        || context.board.getHistory() != context.boardHistory
        || context.boardHistory.getCurrentHistoryNode() != context.boardNode
        || context.boardHistory.getMoveNumber() != context.moveNumber
        || context.board.getContextRevision() != context.boardRevision
        || context.boardHistory.isBlacksTurn() != context.blackToPlay
        || (Lizzie.config != null && Lizzie.config.enginePkPonder) != context.ponderRouting) {
      return false;
    }
    int participantIndex =
        context.participant == context.transaction.blackEngine
            ? context.transaction.blackIndex
            : context.participant == context.transaction.whiteEngine
                ? context.transaction.whiteIndex
                : -1;
    Object expectedIncarnation =
        participantIndex == context.transaction.blackIndex
            ? (context.transaction.blackIncarnation != null
                ? context.transaction.blackIncarnation
                : context.transaction.blackStartupIncarnation)
            : participantIndex == context.transaction.whiteIndex
                ? (context.transaction.whiteIncarnation != null
                    ? context.transaction.whiteIncarnation
                    : context.transaction.whiteStartupIncarnation)
                : null;
    return participantIndex == context.participantIndex
        && participantIndex >= 0
        && expectedIncarnation == context.participantIncarnation
        && isExactCatalogSlot(context.manager, participantIndex, context.participant)
        && context.participant.isCurrentLiveEngineIncarnation(context.participantIncarnation);
  }

  static EngineGamePrimaryContext captureEngineGamePrimaryContext(
      Leelaz participant, Object participantIncarnation) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      EngineGameOwnerTransaction transaction = activeEngineGameTransaction;
      EngineManager manager = Lizzie.engineManager;
      EngineGamePlan plan = transaction == null ? null : transaction.plan;
      if (!hasPlayingEngineGameTransaction()
          || transaction == null
          || transaction.phase != EngineGamePhase.ACTIVE
          || transaction.manager != manager
          || plan == null
          || engineGameTransactionSequence != transaction.epoch
          || Lizzie.board == null) {
        return null;
      }
      int participantIndex = -1;
      if (participant != null) {
        participantIndex =
            participant == transaction.blackEngine
                ? transaction.blackIndex
                : participant == transaction.whiteEngine ? transaction.whiteIndex : -1;
        Object expectedIncarnation =
            participantIndex == transaction.blackIndex
                ? transaction.blackIncarnation
                : participantIndex == transaction.whiteIndex
                    ? transaction.whiteIncarnation
                    : null;
        if (participantIndex < 0
            || participantIncarnation == null
            || participantIncarnation != expectedIncarnation
            || !isExactCatalogSlot(manager, participantIndex, participant)
            || !participant.isCurrentLiveEngineIncarnation(participantIncarnation)) {
          return null;
        }
      }
      return new EngineGamePrimaryContext(
          manager,
          plan,
          transaction,
          Lizzie.config != null && Lizzie.config.enginePkPonder,
          participant,
          participantIndex,
          participantIncarnation,
          Lizzie.board);
    }
  }

  static EngineGameMoveResponseContext captureEngineGameAnalysisMoveContext(
      EngineGamePrimaryContext context) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGamePrimaryContextLocked(context)
          || context.plan.genmove()
          || context.participant == null
          || context.participantIncarnation == null
          || context.board == null
          || context.board.getHistory() != context.boardHistory
          || context.boardHistory.getCurrentHistoryNode() != context.boardNode
          || context.boardHistory.getMoveNumber() != context.moveNumber
          || context.board.getContextRevision() != context.boardRevision
          || context.boardHistory.isBlacksTurn() != context.blackToPlay) {
        return null;
      }
      boolean participantIsBlack = context.participantIndex == context.blackIndex;
      if (participantIsBlack != context.blackToPlay) {
        return null;
      }
      return new EngineGameMoveResponseContext(
          context.manager,
          context.plan,
          context.transaction,
          context.participant,
          context.participantIndex,
          context.participantIncarnation,
          context.board,
          context.boardRevision,
          context.blackToPlay);
    }
  }

  static DeferredEngineGamePrimaryPublication prepareEngineGamePrimaryPublication(
      EngineGamePrimaryContext context,
      int expectedIndex,
      Leelaz engine,
      Leelaz expectedPreviousPrimary,
      long expectedPrimaryGeneration,
      Object expectedEngineIncarnation,
      Board expectedBoard,
      long expectedBoardRevision,
      boolean expectedBlackToPlay) {
    if (context == null) {
      return null;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGamePrimaryContextLocked(context)
          || expectedEngineIncarnation == null
          || expectedBoard == null) {
        return null;
      }
      return new DeferredEngineGamePrimaryPublication(
          context.manager,
          context.plan,
          context.transaction,
          expectedIndex,
          engine,
          expectedPreviousPrimary,
          expectedPrimaryGeneration,
          expectedEngineIncarnation,
          context.ponderRouting,
          expectedBoard,
          expectedBoardRevision,
          expectedBlackToPlay);
    }
  }

  private static boolean isCurrentEngineGamePrimaryContextLocked(EngineGamePrimaryContext context) {
    return context != null
        && hasPlayingEngineGameTransaction()
        && Lizzie.engineManager == context.manager
        && context.plan != null
        && activeEngineGameTransaction == context.transaction
        && context.transaction != null
        && context.transaction.phase == EngineGamePhase.ACTIVE
        && context.transaction.epoch == context.epoch
        && engineGameTransactionSequence == context.epoch
        && context.plan.blackIndex() == context.blackIndex
        && context.plan.whiteIndex() == context.whiteIndex
        && context.board != null
        && Lizzie.board == context.board
        && context.board.getHistory() == context.boardHistory
        && context.boardHistory.getCurrentHistoryNode() == context.boardNode
        && context.boardHistory.getMoveNumber() == context.moveNumber
        && context.board.getContextRevision() == context.boardRevision
        && context.boardHistory.isBlacksTurn() == context.blackToPlay
        && (Lizzie.config != null && Lizzie.config.enginePkPonder) == context.ponderRouting;
  }

  static DeferredEngineGamePrimaryPublication prepareEngineGamePrimaryPublication(
      EngineManager expectedManager,
      EngineGamePlan expectedPlan,
      int expectedIndex,
      Leelaz engine,
      Leelaz expectedPreviousPrimary,
      long expectedPrimaryGeneration,
      Object expectedEngineIncarnation,
      boolean expectedPonderRouting,
      Board expectedBoard,
      long expectedBoardRevision,
      boolean expectedBlackToPlay) {
    EngineGamePrimaryContext context = captureEngineGamePrimaryContext();
    if (context == null
        || context.manager != expectedManager
        || context.plan != expectedPlan
        || context.ponderRouting != expectedPonderRouting) {
      return null;
    }
    return prepareEngineGamePrimaryPublication(
        context,
        expectedIndex,
        engine,
        expectedPreviousPrimary,
        expectedPrimaryGeneration,
        expectedEngineIncarnation,
        expectedBoard,
        expectedBoardRevision,
        expectedBlackToPlay);
  }

  /**
   * Publishes a deferred engine-game primary only while its manager, game and catalog slot match.
   */
  private static boolean publishEngineGamePrimaryIfCurrent(
      DeferredEngineGamePrimaryPublication publication) {
    return changePrimarySelection(() -> {
      if (!isCurrentEngineGamePrimaryPublication(publication)) {
        return false;
      }
      AtomicBoolean published = new AtomicBoolean();
      boolean primaryCurrent =
          Lizzie.runIfPrimaryEngineWithMutation(
              publication.expectedPreviousPrimary,
              publication.expectedPrimaryGeneration,
              primaryMutation ->
                  publication.engine.runIfCurrentLiveEngineIncarnation(
                      publication.expectedEngineIncarnation,
                      () -> {
                        if (isCurrentEngineGamePrimaryPublication(publication)) {
                          primaryMutation.replaceWith(publication.engine);
                          currentEngineNo = publication.expectedIndex;
                          isEmpty = false;
                          published.set(true);
                        }
                      }));
      return primaryCurrent && published.get();
    });
  }

  /** Called only while the selection lock is held; final callers also hold PRIMARY + endpoint. */
  private static boolean isCurrentEngineGamePrimaryPublication(
      DeferredEngineGamePrimaryPublication publication) {
      if (!hasPlayingEngineGameTransaction()
          || Lizzie.engineManager != publication.expectedManager
          || publication.expectedManager.awaitsSavedCatalog()
          || publication.expectedPlan == null
        || activeEngineGameTransaction != publication.expectedTransaction
        || publication.expectedTransaction == null
        || publication.expectedTransaction.epoch != publication.expectedEpoch
        || engineGameTransactionSequence != publication.expectedEpoch
        || publication.expectedTransaction.phase != EngineGamePhase.ACTIVE
        || publication.expectedTransaction.plan != publication.expectedPlan
        || publication.expectedPlan.blackIndex() != publication.expectedBlackIndex
        || publication.expectedPlan.whiteIndex() != publication.expectedWhiteIndex
        || (publication.expectedIndex != publication.expectedBlackIndex
            && publication.expectedIndex != publication.expectedWhiteIndex)
        || (Lizzie.config != null && Lizzie.config.enginePkPonder)
            != publication.expectedPonderRouting
          || !isExactCatalogSlot(
              publication.expectedManager, publication.expectedIndex, publication.engine)) {
        return false;
      }
    Object participantIncarnation =
        publication.expectedIndex == publication.expectedBlackIndex
            ? publication.expectedTransaction.blackIncarnation
            : publication.expectedTransaction.whiteIncarnation;
    if (participantIncarnation != publication.expectedEngineIncarnation
        || Lizzie.board != publication.expectedBoard
        || publication.expectedBoard.getHistory() != publication.expectedBoardHistory
        || publication.expectedBoard.getContextRevision() != publication.expectedBoardRevision
        || publication.expectedBoard.getHistory().isBlacksTurn()
            != publication.expectedBlackToPlay) {
      return false;
    }
    return !publication.expectedPonderRouting
        || (publication.expectedBlackToPlay
            ? publication.expectedIndex == publication.expectedBlackIndex
            : publication.expectedIndex == publication.expectedWhiteIndex);
  }

  private boolean installInitialPrimaryEngine(
      Leelaz engine, EngineSwitchTransaction transaction) {
    return changePrimarySelection(() -> {
      if (transaction != null && !canExecuteSwitch(transaction)) return false;
      Lizzie.setPrimaryEngine(engine);
      currentEngineNo = -1;
      isEmpty = true;
      if (transaction != null) {
        long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(engine);
        if (primaryGeneration < 0L) {
          Lizzie.setPrimaryEngine(null);
          return false;
        }
        transaction.decisionPrimaryEngine = engine;
        transaction.decisionPrimaryGeneration = primaryGeneration;
      }
      return true;
    });
  }

  /** The engine becomes the primary. Caller holds selection state. */
  private static void endSecondaryRole(Leelaz engine) {
    if (engine == null || Lizzie.leelaz2 != engine) return;
    Lizzie.leelaz2 = null;
    currentEngineNo2 = -1;
  }

  /** The other way round. As at a start without an engine, the field is not left without one. */
  private static void endPrimaryRole(Leelaz engine) {
    if (engine == null || Lizzie.leelaz != engine) return;
    Leelaz none;
    try {
      none = new Leelaz("");
    } catch (IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    }
    none.isKatago = true;
    none.isLoaded = true;
    publishPrimarySelectionState(none, -1, true);
  }

  private boolean installProvisionalEngineSelection(
      List<Leelaz> catalog,
      boolean main,
      Leelaz expectedPrevious,
      Leelaz target,
      EngineSwitchTransaction transaction) {
    return changePrimarySelection(() -> {
      if (!(transaction == null ? catalog == engineList : canExecuteSwitch(transaction))
          || (target != null && FAILED_ENGINE_QUARANTINES.containsKey(target))) {
        return false;
      }
      Leelaz selected = main ? Lizzie.leelaz : Lizzie.leelaz2;
      if (selected != expectedPrevious) {
        return false;
      }
      if (main) {
        endSecondaryRole(target);
        Lizzie.setPrimaryEngine(target);
      } else {
        endPrimaryRole(target);
        Lizzie.leelaz2 = target;
      }
      if (transaction != null) {
        Leelaz decisionPrimary = Lizzie.leelaz;
        long decisionGeneration = Lizzie.capturePrimaryEngineGeneration(decisionPrimary);
        if (decisionGeneration < 0L) {
          if (main) {
            Lizzie.setPrimaryEngine(expectedPrevious);
          } else {
            Lizzie.leelaz2 = expectedPrevious;
          }
          return false;
        }
        transaction.decisionPrimaryEngine = decisionPrimary;
        transaction.decisionPrimaryGeneration = decisionGeneration;
      }
      return true;
    });
  }

  private boolean commitPrimaryEngineSelection(Leelaz expectedTarget, int index) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.leelaz != expectedTarget) {
        return false;
      }
      currentEngineNo = index;
      isEmpty = false;
      return true;
    }
  }

  private boolean commitSecondaryEngineSelection(Leelaz expectedTarget, int index) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.leelaz2 != expectedTarget) {
        return false;
      }
      currentEngineNo2 = index;
      return true;
    }
  }

  private static void clearPrimaryEngineSelectionIfCurrent(Leelaz expectedTarget) {
    rollbackPrimaryEngineSelection(expectedTarget, null, -1);
  }

  private static void rollbackPrimaryEngineSelection(
      Leelaz expectedTarget, Leelaz rollbackEngine, int rollbackIndex) {
    changePrimarySelection(() -> {
      if (Lizzie.leelaz != expectedTarget) {
        return null;
      }
      Lizzie.setPrimaryEngine(rollbackEngine);
      currentEngineNo = rollbackEngine == null ? -1 : rollbackIndex;
      isEmpty = rollbackEngine == null;
      return null;
    });
  }

  private static void rollbackSecondaryEngineSelection(
      Leelaz expectedTarget, Leelaz rollbackEngine, int rollbackIndex) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.leelaz2 != expectedTarget) {
        return;
      }
      Lizzie.leelaz2 = rollbackEngine;
      currentEngineNo2 = rollbackEngine == null ? -1 : rollbackIndex;
    }
  }

  private void failEngineSwitchUi(long token, String detail) {
    if (token <= 0L) {
      return;
    }
    for (boolean main : new boolean[] {true, false}) {
      EngineSwitchUiSnapshot current = engineSwitchUiTracker.current(main);
      if (current.token == token) {
        failEngineSwitchUi(current.token, main, detail);
      }
    }
  }

  private String engineDisplayName(Leelaz engine, int index) {
    if (engine != null) {
      if (engine.oriEnginename != null && !engine.oriEnginename.trim().isEmpty()) {
        return engine.oriEnginename;
      }
      if (engine.currentEnginename != null && !engine.currentEnginename.trim().isEmpty()) {
        return engine.currentEnginename;
      }
      if (index >= 0) {
        try {
          String configuredName = engine.getEngineName(index);
          if (configuredName != null && !configuredName.trim().isEmpty()) {
            return configuredName;
          }
        } catch (RuntimeException | Error ignored) {
          // Presentation lookup must never prevent an otherwise valid engine switch.
        }
      }
    }
    return resourceText("EngineManager.engine", "Engine ") + Math.max(1, index + 1);
  }

  /**
   * Resolves the label used by the admission-time SWITCHING snapshot without consulting or
   * migrating the on-disk engine catalog. Admission can run on Swing's EDT and must stay bounded.
   */
  private String engineDisplayNameWithoutCatalogLookup(Leelaz engine, int index) {
    if (engine != null) {
      if (engine.oriEnginename != null && !engine.oriEnginename.trim().isEmpty()) {
        return engine.oriEnginename;
      }
      if (engine.currentEnginename != null && !engine.currentEnginename.trim().isEmpty()) {
        return engine.currentEnginename;
      }
    }
    return resourceText("EngineManager.engine", "Engine ") + Math.max(1, index + 1);
  }

  private Runnable trackEngineSwitchUiCompletion(
      int index,
      boolean isMain,
      Leelaz targetEngine,
      PreparedEngineSwitch preparedSwitch,
      Runnable afterSync) {
    return trackEngineSwitchUiCompletion(
        index, isMain, targetEngine, preparedSwitch, afterSync, 0L);
  }

  private Runnable trackEngineSwitchUiCompletion(
      int index,
      boolean isMain,
      Leelaz targetEngine,
      PreparedEngineSwitch preparedSwitch,
      Runnable afterSync,
      long submittedToken) {
    long token =
        submittedToken > 0L
            ? submittedToken
            : preparedSwitch != null && preparedSwitch.engineSwitchUiToken > 0L
            ? preparedSwitch.engineSwitchUiToken
            : beginRestartUi(index, isMain, targetEngine);
    if (preparedSwitch != null) {
      preparedSwitch.engineSwitchUiToken = token;
      preparedSwitch.lifecycleRestore.engineSwitchUiToken = token;
      preparedSwitch.lifecycleRestore.engineSwitchUiIndex = index;
      preparedSwitch.lifecycleRestore.engineSwitchUiMain = isMain;
      if (isMain
          && preparedSwitch.explicitRestart
          && preparedSwitch.previousEngine == targetEngine
          && !targetEngine.useRemoteCompute
          && Lizzie.frame != null) {
        Lizzie.frame.continueKifuSyncAfterLocalRestart(
            targetEngine, Lizzie.capturePrimaryEngineGeneration(targetEngine), this, token);
      }
    }
    return () -> {
      boolean callbackSucceeded = false;
      try {
        boolean failureSuperseded =
            preparedSwitch != null
                && preparedSwitch.engineSwitchTransaction != null
                && preparedSwitch.engineSwitchTransaction.synchronizationFailureSuperseded;
        if ((preparedSwitch == null
                || !preparedSwitch.lifecycleRestore.engineSynchronizationReady)
            && !failureSuperseded) {
          failPendingEngineSwitchUi(token, isMain);
        }
        if (afterSync != null) {
          afterSync.run();
        }
        callbackSucceeded = true;
      } catch (RuntimeException | Error failure) {
        failEngineSwitchUi(token, isMain, engineSwitchFailureDetail(failure));
        throw failure;
      } finally {
        if (preparedSwitch != null
            && !preparedSwitch.lifecycleRestore.engineSwitchUiCompletionAtLifecycleFence) {
          try {
            if (callbackSucceeded
                && preparedSwitch.lifecycleRestore.engineSynchronizationReady) {
              completeEngineSwitchUi(preparedSwitch.lifecycleRestore);
            }
          } finally {
            finishEngineSwitchTransaction(preparedSwitch.engineSwitchTransaction);
          }
        }
      }
    };
  }

  protected void publishEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {
    if (snapshot == null) {
      return;
    }
    Runnable update =
        () -> {
          if (engineSwitchUiTracker.isCurrent(snapshot)) {
            try {
              renderEngineSwitchUiState(snapshot);
            } catch (RuntimeException | Error presentationFailure) {
              // Presentation must never strand an engine lifecycle reservation or transaction.
              presentationFailure.printStackTrace();
            }
          }
        };
    try {
      runEngineSwitchUiUpdate(update);
    } catch (RuntimeException | Error dispatchFailure) {
      dispatchFailure.printStackTrace();
    }
  }

  static void runEngineSwitchUiUpdate(Runnable update) {
    if (update == null) {
      return;
    }
    if (SwingUtilities.isEventDispatchThread()) {
      update.run();
    } else {
      SwingUtilities.invokeLater(update);
    }
  }

  protected void renderEngineSwitchUiState(EngineSwitchUiSnapshot snapshot) {
    if (snapshot.isMain() && Lizzie.frame != null) {
      Lizzie.frame.refreshEngineStartupStatus();
    }
    if (LizzieFrame.menu != null) {
      LizzieFrame.menu.applyEngineSwitchUiState(snapshot);
    }
    Menu.requestBreadthAdmissionRefresh();
  }

  public void switchEngine(int index, boolean isMain) {
    switchEngineIfAvailable(index, isMain, true);
  }

  /**
   * Retries the primary engine selected immediately before startup failed.
   *
   * <p>The main analysis toggle remains available while startup diagnostics or a directed repair
   * are open. Once the failed binary has been repaired there is no live {@link Leelaz} to toggle,
   * so recover the exact failed catalog target instead of requiring an application restart.
   */
  public boolean retryUnavailablePrimaryEngine() {
    List<Leelaz> catalog = engineList;
    if (Lizzie.leelaz != null || !isEmpty || !canUseCatalog(catalog) || catalog.isEmpty()) {
      return false;
    }
    EngineSwitchUiSnapshot lastAttempt = engineSwitchUiTracker.current(true);
    int retryIndex =
        lastAttempt.phase() == EngineSwitchUiPhase.FAILED ? lastAttempt.targetIndex() : engineNo;
    if (retryIndex < 0 || retryIndex >= catalog.size()) {
      retryIndex = engineNo;
    }
    if ((retryIndex < 0 || retryIndex >= catalog.size())
        && Lizzie.config != null
        && Lizzie.config.uiConfig != null) {
      retryIndex = Lizzie.config.uiConfig.optInt("default-engine", -1);
    }
    if (retryIndex < 0 || retryIndex >= catalog.size()) {
      return false;
    }
    if (lastAttempt.phase() == EngineSwitchUiPhase.FAILED
        && lastAttempt.targetEngineIdentity != null) {
      retryIndex = slotIn(catalog, lastAttempt.targetEngineIdentity);
    }
    return submitEngineSwitchIfAvailable(catalog, retryIndex, true, false, null).isPresent();
  }

  /**
   * Attempts an engine switch without showing the generic exclusive-task popup.
   *
   * <p>Configuration workflows use this after coordinating any interruptible quick analysis so they
   * can report failure in their own status area instead of claiming that a switch succeeded.
   */
  public boolean switchEngineIfAvailable(int index, boolean isMain) {
    return submitEngineSwitchIfAvailable(index, isMain, false, null).isPresent();
  }

  /**
   * Submits a switch and returns the immutable SWITCHING snapshot that identifies this request.
   * Callers that present completion state must wait for this exact token to become ACTIVE.
   */
  public Optional<EngineSwitchUiSnapshot> switchEngineTrackedIfAvailable(
      int index, boolean isMain) {
    return submitEngineSwitchIfAvailable(index, isMain, false, null);
  }

  /**
   * Submits a switch to a saved entry, whose number may have changed since it was saved. Empty also
   * when the saved list or the installed one no longer has the entry, or has it with another engine
   * to start: the installed list follows a save only later.
   */
  public Optional<EngineSwitchUiSnapshot> switchEntryTrackedIfAvailable(
      EngineData requested, boolean isMain) {
    if (rejectForegroundEngineStartDuringSetup(false)
        || rejectWhileCatalogWaits(false)) return Optional.empty();
    // Outside the lock: a save holds its own monitor while it writes, and does not take this lock.
    EngineData saved = EngineThreadPolicy.findSavedEntry(requested.id);
    AtomicBoolean selectedOnOtherSide = new AtomicBoolean();
    EngineSwitchTransaction transaction = changeEngineAuthority(() -> {
      int slot = 0;
      int count = engineList == null ? 0 : engineList.size();
      while (slot < count && !isSameEngineProcess(engineList.get(slot), requested)) slot++;
      if (slot == count || !isSameEngineProcess(engineList.get(slot), saved)) return null;
      selectedOnOtherSide.set(isSameEngineSelection(slot, isMain));
      return selectedOnOtherSide.get()
          ? null
          : tryBeginEngineSwitchTransaction(isMain, slot, engineList.get(slot));
    });
    if (transaction != null) return startSubmittedEngineSwitch(transaction, false, null);
    giveUpChangeAwaitingMove();
    if (selectedOnOtherSide.get()) showSameEngineSelection();
    return Optional.empty();
  }

  /**
   * Switches an engine as part of a UI flow that already owns the foreground engine mode.
   *
   * <p>The retained reservation is accepted only for the current foreground engine. It allows the
   * same new-game flow to deepen its lifecycle reservation without weakening exclusion against any
   * unrelated task. The game must wait for the switch of the returned snapshot.
   */
  public Optional<EngineSwitchUiSnapshot> switchEngineTrackedIfAvailable(
      int index, boolean isMain, Leelaz.EngineModeReservation retainedForegroundReservation) {
    return submitEngineSwitchIfAvailable(index, isMain, true, retainedForegroundReservation);
  }

  private boolean switchEngineIfAvailable(int index, boolean isMain, boolean showConflict) {
    return submitEngineSwitchIfAvailable(index, isMain, showConflict, null).isPresent();
  }

  private Optional<EngineSwitchUiSnapshot> submitEngineSwitchIfAvailable(
      int index,
      boolean isMain,
      boolean showConflict,
      Leelaz.EngineModeReservation retainedForegroundReservation) {
    return submitEngineSwitchIfAvailable(
        engineList, index, isMain, showConflict, retainedForegroundReservation);
  }

  private Optional<EngineSwitchUiSnapshot> submitEngineSwitchIfAvailable(
      List<Leelaz> catalog,
      int index,
      boolean isMain,
      boolean showConflict,
      Leelaz.EngineModeReservation retainedForegroundReservation) {
    if (rejectForegroundEngineStartDuringSetup(showConflict)
        || rejectWhileCatalogWaits(showConflict)) return Optional.empty();
    if (!canUseCatalog(catalog) || index < 0 || index >= catalog.size()) {
      return Optional.empty();
    }
    if (rejectSameEngineSelection(index, isMain)) {
      return Optional.empty();
    }
    Leelaz currentForegroundEngine = Lizzie.leelaz;
    Object retainedLifecycleOwner = null;
    if (retainedForegroundReservation != null) {
      retainedLifecycleOwner =
          retainedForegroundReservation.lifecycleOwnerFor(currentForegroundEngine);
      if (!isMain || currentForegroundEngine == null || retainedLifecycleOwner == null) {
        if (showConflict) {
          refuseWhileEngineInUse();
        }
        return Optional.empty();
      }
    }
    AtomicBoolean requested = new AtomicBoolean();
    // A refresh installs its list under this lock, so the number still names the target here.
    EngineSwitchTransaction transaction = changeEngineAuthority(() -> {
      if (!canUseCatalog(catalog) || isSameEngineSelection(index, isMain)) return null;
      Leelaz submittedTarget = catalog.get(index);
      if (submittedTarget == null) return null;
      requested.set(true);
      return tryBeginEngineSwitchTransaction(isMain, index, submittedTarget);
    });
    if (!requested.get()) return Optional.empty();
    if (transaction == null) {
      if (showConflict) {
        refuseWhileEngineInUse();
      } else {
        giveUpChangeAwaitingMove();
      }
      return Optional.empty();
    }
    return startSubmittedEngineSwitch(transaction, showConflict, retainedLifecycleOwner);
  }

  private Optional<EngineSwitchUiSnapshot> startSubmittedEngineSwitch(
      EngineSwitchTransaction transaction, boolean showConflict, Object retainedLifecycleOwner) {
    int index = transaction.targetIndex;
    boolean isMain = transaction.main;
    EngineSwitchUiSnapshot submitted;
    try {
      submitted =
          beginEngineSwitchUiSnapshot(
              index,
              isMain,
              transaction.previousIndex,
              transaction.previousEngine,
              transaction.targetEngine);
    } catch (RuntimeException | Error presentationFailure) {
      finishEngineSwitchTransaction(transaction);
      presentationFailure.printStackTrace();
      return Optional.empty();
    }
    transaction.uiToken = submitted.token;
    boolean foregroundActivation = isMain && isEmpty && currentEngineNo < 0;
    boolean asynchronousSubmission = SwingUtilities.isEventDispatchThread();
    AtomicBoolean preparationAccepted = new AtomicBoolean(true);
    dispatchEngineSwitchWork(
        transaction,
        () ->
            prepareAndExecuteSubmittedEngineSwitch(
                index,
                isMain,
                showConflict,
                foregroundActivation,
                retainedLifecycleOwner,
                preparationAccepted,
                transaction,
                submitted),
        () -> {
          failPendingEngineSwitchUi(submitted.token, isMain);
          finishEngineSwitchTransaction(transaction);
        });
    return !asynchronousSubmission && !preparationAccepted.get()
        ? Optional.empty()
        : Optional.of(submitted);
  }

  /** Performs every potentially blocking or history-sized preparation step after UI admission. */
  private void prepareAndExecuteSubmittedEngineSwitch(
      int index,
      boolean isMain,
      boolean showConflict,
      boolean foregroundActivation,
      Object retainedLifecycleOwner,
      AtomicBoolean preparationAccepted,
      EngineSwitchTransaction transaction,
      EngineSwitchUiSnapshot submitted) {
    java.util.concurrent.atomic.AtomicReference<Runnable> failureCleanup =
        new java.util.concurrent.atomic.AtomicReference<>(
            () -> finishEngineSwitchTransaction(transaction));
    try {
      if (transaction.targetEngine.isBenchmark()) {
        executeBenchmarkSelection(transaction, retainedLifecycleOwner);
        return;
      }
      PreparedEngineSwitch preparedSwitch =
          prepareEngineSwitch(
              index,
              isMain,
              false,
              foregroundActivation,
              retainedLifecycleOwner,
              transaction.targetEngine,
              transaction.previousEngine);
      Leelaz targetEngine =
          preparedSwitch == null ? transaction.targetEngine : preparedSwitch.targetEngine;
      if (targetEngine != transaction.targetEngine) {
        if (preparedSwitch != null && preparedSwitch.initialStartupSynchronization != null) {
          preparedSwitch.initialStartupSynchronization.close();
        }
        throw new IllegalStateException("Engine catalog changed before switch preparation");
      }
      Leelaz currentEngine =
          preparedSwitch == null
              ? transaction.previousEngine
              : preparedSwitch.lifecycleRestore.previousEngine;
      if (preparedSwitch == null) {
        EngineLifecycleReservations reservations =
            reservePreparedEngineSwitch(currentEngine, targetEngine, null);
        if (reservations == null) {
          throw new InitialStartupReservationException("Engine lifecycle reservation was rejected");
        }
        Runnable releaseTransaction =
            () -> {
              try {
                reservations.close();
              } finally {
                finishEngineSwitchTransaction(transaction);
              }
            };
        failureCleanup.set(releaseTransaction);
        Runnable afterSync =
            targetEngine == currentEngine && !foregroundActivation
                ? releaseTransaction
                : releaseEngineLifecycleAfterBoardSync(
                    currentEngine,
                    targetEngine,
                    isMain,
                    false,
                    false,
                    releaseTransaction,
                    null);
        Runnable uiAwareAfterSync =
            trackEngineSwitchUiCompletion(
                index, isMain, targetEngine, null, afterSync, submitted.token);
        switchEngineInternal(index, isMain, null, uiAwareAfterSync);
        return;
      }

      InitialEngineStartupSynchronization lifecycleSynchronization =
          preparedSwitch.initialStartupSynchronization;
      preparedSwitch.engineSwitchTransaction = transaction;
      preparedSwitch.lifecycleRestore.engineSwitchTransaction = transaction;
      preparedSwitch.lifecycleRestore.switchCatalog = transaction.decisionEngineCatalog;
      transaction.prepareRollback(
          lifecycleSynchronization,
          transaction.main ? null : engineSwitchUiTracker.current(true));
      Runnable releaseLifecycle =
          onceEngineSwitchCleanup(lifecycleSynchronization::close);
      Runnable releaseTransaction =
          onceEngineSwitchCleanup(
              () -> {
                Throwable failure = null;
                failure = runLifecycleCleanupStep(failure, releaseLifecycle);
                failure =
                    runLifecycleCleanupStep(
                        failure, () -> finishEngineSwitchTransaction(transaction));
                rethrowLifecycleCleanupFailure(failure);
              });
      failureCleanup.set(releaseTransaction);
      if (!foregroundActivation) {
        EngineLifecycleReservations reservations =
            reservePreparedEngineSwitch(currentEngine, targetEngine, preparedSwitch);
        if (reservations == null) {
          throw new InitialStartupReservationException("Engine lifecycle reservation was rejected");
        }
        lifecycleSynchronization.installReservations(reservations);
      }
      if (!transaction.selectsSameEngine()) engineSwitchUiTracker.takeOver(isMain, submitted.token);
      preparedSwitch.engineSwitchUiToken = submitted.token;
      preparedSwitch.lifecycleRestore.engineSwitchUiToken = submitted.token;
      preparedSwitch.lifecycleRestore.engineSwitchUiIndex = index;
      preparedSwitch.lifecycleRestore.engineSwitchUiMain = isMain;
      Runnable afterSync =
          releaseEngineLifecycleAfterBoardSync(
              currentEngine,
              targetEngine,
              isMain,
              false,
              false,
              releaseLifecycle,
              preparedSwitch.lifecycleRestore);
      Runnable uiAwareAfterSync =
          trackEngineSwitchUiCompletion(
              index, isMain, targetEngine, preparedSwitch, afterSync, submitted.token);
      switchEngineInternal(index, isMain, preparedSwitch, uiAwareAfterSync);
    } catch (Leelaz.ExactSnapshotRestoreAdmissionException
        | InitialStartupReservationException conflict) {
      preparationAccepted.set(false);
      failPendingEngineSwitchUi(submitted.token, isMain);
      failureCleanup.get().run();
      if (showConflict) {
        runEngineSwitchUiUpdate(this::refuseWhileEngineInUse);
      }
    } catch (RuntimeException | Error failure) {
      preparationAccepted.set(false);
      failure.printStackTrace();
      failEngineSwitchUi(submitted.token, isMain, engineSwitchFailureDetail(failure));
      failureCleanup.get().run();
      showEngineSynchronizationFailure(transaction.targetEngine, failure);
    }
  }

  private boolean isBenchmarkParticipant(int index) {
    return engineList != null && index >= 0 && index < engineList.size()
        && engineList.get(index) != null && engineList.get(index).isBenchmark();
  }

  protected void showBenchmarkGtpUnavailable() {
    runEngineSwitchUiUpdate(
        () -> Utils.showMsg(resourceBundle.getString("Benchmark.gtpUnavailable")));
  }

  /** Tool selection owns a slot, not a GTP-ready board synchronization. */
  private void executeBenchmarkSelection(
      EngineSwitchTransaction transaction, Object retainedLifecycleOwner) {
    if (occupiesEngineGameAdmission()
        || (Lizzie.frame != null && Lizzie.frame.isContributing)
        || isSetupModeActive()) {
      throw new InitialStartupReservationException("Engine mode is reserved");
    }
    Leelaz target = transaction.targetEngine;
    Leelaz previous = transaction.previousEngine;
    EngineLifecycleReservations reservations =
        reserveEngineLifecycle(previous, target, retainedLifecycleOwner);
    if (reservations == null) {
      throw new InitialStartupReservationException("Engine lifecycle reservation was rejected");
    }
    try {
      if (!canExecuteSwitch(transaction)
          || !engineSwitchUiTracker.isSwitching(transaction.uiToken, transaction.main)
          || !detachPreviousEngine(engineList, previous)) {
        failPendingEngineSwitchUi(transaction.uiToken, transaction.main);
        return;
      }
      BenchmarkExecution selectedExecution = changePrimarySelection(() -> {
        if (!engineSwitchUiTracker.isSwitching(transaction.uiToken, transaction.main)
            || !installProvisionalEngineSelection(
                engineList, transaction.main, previous, target, transaction)) {
          throw new InitialStartupReservationException("Benchmark selection was superseded");
        }
        transaction.targetInstalled = true;
        int slot = currentSlot(target, transaction.targetIndex);
        BenchmarkExecution execution = target.startBenchmark(slot, transaction.main);
        if (!canExecuteSwitch(transaction)
            || !(transaction.main
                ? commitPrimaryEngineSelection(target, slot)
                : commitSecondaryEngineSelection(target, slot))) {
          execution.cancel();
          throw new IllegalStateException("Benchmark selection was superseded");
        }
        engineNo = slot;
        return execution;
      });
      publishBenchmarkState(transaction, selectedExecution);
      selectedExecution.completion().thenRun(
          () -> publishBenchmarkState(transaction, selectedExecution));
    } finally {
      try {
        reservations.close();
      } finally {
        finishEngineSwitchTransaction(transaction);
      }
    }
  }

  /** Both GTP and tool switches reach this point after potentially blocking lifecycle acquisition. */
  private boolean detachPreviousEngine(List<Leelaz> catalog, Leelaz previous) {
    if (!canLeavePreviousEngine(catalog, previous)) return false;
    if (previous == null) return true;
    if (previous.isBenchmark()) cancelAndReapBenchmark(previous);
    else if (!Lizzie.config.fastChange) previous.normalQuit();
    else previous.nameCmdfornoponder();
    return true;
  }

  /** Whether a switch stopped this engine for another one, which gets the board in its place. */
  static boolean isStoppedForSwitch(Leelaz engine) {
    EngineManager manager = Lizzie.engineManager;
    EngineSwitchTransaction transaction =
        manager == null ? null : manager.engineSwitchTransaction.get();
    return transaction != null && transaction.previousEngine == engine && !engine.isStarted();
  }

  private static void cancelAndReapBenchmark(Leelaz engine) {
    BenchmarkExecution execution = engine.benchmarkExecution();
    if (execution != null) {
      execution.cancel();
      execution.completion().join();
    }
  }

  private void publishBenchmarkState(
      EngineSwitchTransaction transaction, BenchmarkExecution execution) {
    String status = benchmarkStatusText(execution.snapshot());
    if (Lizzie.gtpConsole != null) {
      Lizzie.gtpConsole.addLine(execution.consolePrefix() + status + "\n");
    }
    EngineSwitchUiSnapshot presentation;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      Leelaz tool = transaction.targetEngine;
      int slot = currentSlot(tool, transaction.targetIndex);
      // A removed secondary has no slot to be committed at, but its side still shows its result.
      boolean selected =
          slot < 0
              ? tool == (transaction.main ? Lizzie.leelaz : Lizzie.leelaz2)
              : isCommittedEngineSelection(transaction.main, tool, slot);
      if (Lizzie.engineManager != this || tool.benchmarkExecution() != execution || !selected) {
        return;
      }
      presentation = engineSwitchUiTracker.tool(
          transaction.uiToken, transaction.main, transaction.targetIndex,
          engineDisplayNameWithoutCatalogLookup(tool, transaction.targetIndex),
          tool, status).orElse(null);
    }
    if (presentation != null) {
      publishEngineSwitchUiState(presentation);
    }
  }

  private String benchmarkStatusText(BenchmarkExecution.Snapshot state) {
    return switch (state.state()) {
      case STARTING, RUNNING -> resourceBundle.getString("Benchmark.running");
      case SUCCEEDED -> resourceBundle.getString("Benchmark.succeeded");
      case CANCELLED -> resourceBundle.getString("Benchmark.cancelled");
      case FAILED -> java.text.MessageFormat.format(
          resourceBundle.getString("Benchmark.failed"), state.detail());
    };
  }

  private void dispatchEngineSwitchWork(
      EngineSwitchTransaction transaction, Runnable work, Runnable rejectedOrFailed) {
    Runnable guardedWork =
        () -> {
          if (!canExecuteSwitch(transaction)
              || !engineSwitchUiTracker.isSwitching(transaction.uiToken, transaction.main)) {
            rejectedOrFailed.run();
            return;
          }
          try {
            work.run();
          } catch (RuntimeException | Error failure) {
            failEngineSwitchUi(
                transaction.uiToken, transaction.main, engineSwitchFailureDetail(failure));
            rejectedOrFailed.run();
          }
        };
    if (!SwingUtilities.isEventDispatchThread()) {
      guardedWork.run();
      return;
    }
    Thread worker =
        new Thread(
            guardedWork,
            "lizzie-engine-switch-"
                + (transaction.main ? "primary-" : "secondary-")
                + transaction.uiToken);
    worker.setDaemon(true);
    Runnable startWorker =
        () -> {
          try {
            worker.start();
          } catch (RuntimeException | Error schedulingFailure) {
            failEngineSwitchUi(
                transaction.uiToken,
                transaction.main,
                engineSwitchFailureDetail(schedulingFailure));
            rejectedOrFailed.run();
          }
        };
    // Reserve one complete EDT turn for the SWITCHING presentation before a very fast engine can
    // publish completion. This makes the first post-action pump deterministic and paintable.
    SwingUtilities.invokeLater(() -> SwingUtilities.invokeLater(startWorker));
  }

  private boolean rejectSameEngineSelection(int index, boolean isMain) {
    if (!isSameEngineSelection(index, isMain)) return false;
    // While the primary changes, the one that is to be replaced still counts as selected.
    giveUpChangeAwaitingMove();
    showSameEngineSelection();
    return true;
  }

  private static boolean isSameEngineSelection(int index, boolean isMain) {
    return Lizzie.config != null
        && Lizzie.config.isDoubleEngineMode()
        && index == (isMain ? currentEngineNo2 : currentEngineNo);
  }

  protected void showSameEngineSelection() {
    if (Lizzie.frame == null || !Lizzie.frame.isShowing()) {
      return;
    }
    Utils.showMsg(resourceBundle.getString("EngineManager.sameEngineHint"));
  }

  private boolean isSetupModeActive() {
    return Lizzie.board != null && Lizzie.board.isSetupMode();
  }

  private boolean rejectForegroundEngineStartDuringSetup(boolean showMessage) {
    if (!isSetupModeActive()) return false;
    if (showMessage) showSetupModeEngineUnavailable();
    return true;
  }

  protected void showSetupModeEngineUnavailable() {
    Utils.showMsg(resourceBundle.getString("EngineManager.setupModeActive"));
  }

  private Runnable releaseEngineLifecycleAfterBoardSync(
      Leelaz current,
      Leelaz target,
      boolean isMain,
      boolean explicitRestart,
      boolean restartPonderIntent,
      EngineLifecycleReservations reservations,
      PreparedLifecycleRestore lifecycleRestore) {
    return releaseEngineLifecycleAfterBoardSync(
        current,
        target,
        isMain,
        explicitRestart,
        restartPonderIntent,
        reservations::close,
        lifecycleRestore);
  }

  private Runnable releaseEngineLifecycleAfterBoardSync(
      Leelaz current,
      Leelaz target,
      boolean isMain,
      boolean explicitRestart,
      boolean restartPonderIntent,
      Runnable releaseLifecycle,
      PreparedLifecycleRestore lifecycleRestore) {
    // Re-selecting the exact foreground runtime is not an explicit restart or recovery.  It may
    // converge a frozen Board route, but must not manufacture a ReadBoard recovery ACK for the
    // same quarantined incarnation.  Leave terminal UI publication to the ordinary after-sync
    // wrapper once this lifecycle owner has been released.
    if (!explicitRestart
        && lifecycleRestore != null
        && lifecycleRestore.engineSwitchTransaction != null
        && lifecycleRestore.engineSwitchTransaction.selectsSameEngine()) {
      return releaseLifecycle;
    }
    if (lifecycleRestore != null) {
      lifecycleRestore.engineSwitchUiCompletionAtLifecycleFence = true;
    }
    boolean targetWasUnrestored = target != null && target.hasUnrestoredReadBoardGmaState();
    boolean readBoardRecovery =
        (explicitRestart
                && (targetWasUnrestored
                    || (current != null && current.hasUnrestoredReadBoardGmaState())))
            || (!explicitRestart && current != null && current.hasUnrestoredReadBoardGmaState());
    if (!explicitRestart && lifecycleRestore != null) {
      Runnable finishTransaction =
          onceEngineSwitchCleanup(
              () -> finishEngineSwitchTransaction(lifecycleRestore.engineSwitchTransaction));
      Runnable releaseFailedLifecycle =
          onceEngineSwitchCleanup(
              () -> {
                Throwable failure = null;
                failure = runLifecycleCleanupStep(failure, releaseLifecycle);
                failure = runLifecycleCleanupStep(failure, finishTransaction);
                rethrowLifecycleCleanupFailure(failure);
              });
      return () -> {
        EngineSwitchTransaction switchTransaction = lifecycleRestore.engineSwitchTransaction;
        if (switchTransaction != null && switchTransaction.synchronizationFailureSuperseded) {
          releaseFailedLifecycle.run();
          return;
        }
        if (!engineSwitchUiTracker.isSwitching(
            lifecycleRestore.engineSwitchUiToken, lifecycleRestore.engineSwitchUiMain)) {
          releaseFailedLifecycle.run();
          return;
        }
        // Claim settlement before running callbacks so cleanup failures cannot be mistaken for
        // confirmation setup failures and settle the lifecycle a second time.
        AtomicBoolean confirmationSettled = new AtomicBoolean(false);
        try {
          confirmLifecycleBoardSynchronization(
              lifecycleRestore,
              target,
              () -> {
                if (!confirmationSettled.compareAndSet(false, true)) {
                  return;
                }
                boolean lifecycleReleased = false;
                Throwable settlementFailure = null;
                try {
                  requireNotSuperseded(lifecycleRestore);
                  if (!engineSwitchUiTracker.isSwitching(
                      lifecycleRestore.engineSwitchUiToken, lifecycleRestore.engineSwitchUiMain)) {
                    throw new IllegalStateException(
                        "Engine switch was superseded before final initialization");
                  }
                  Lizzie.PreparedEngineReadyPublication readyPublication =
                      isMain ? lifecycleRestore.prepareAfterRestore(false, true) : null;
                  if (isMain && readyPublication == null) {
                    throw new IllegalStateException(
                        "Primary engine changed before READY preparation");
                  }
                  if (lifecycleRestore.initialStartupSynchronization != null) {
                    lifecycleRestore.initialStartupSynchronization
                        .completeConfirmedEngineAlignment();
                  }
                  lifecycleRestore.resumePonderAfterSuccessfulSynchronization(isMain);
                  // Final selection/ACTIVE publication is terminal. Release every fallible
                  // lifecycle owner first so a detach/reservation failure cannot leave a failed
                  // target published as active.
                  releaseLifecycle.run();
                  lifecycleReleased = true;
                  Runnable terminalPublication =
                      completeOrdinaryEngineSwitchAtFinalFence(
                          lifecycleRestore,
                          lifecycleRestore.awaitedTarget,
                          lifecycleRestore.awaitedMirror,
                          readyPublication);
                  terminalPublication.run();
                } catch (SupersededChange superseded) {
                  // The caller can be the reader of an engine, which an exception would end.
                } catch (RuntimeException | Error failure) {
                  settlementFailure = failure;
                  settlementFailure =
                      runLifecycleCleanupStep(
                          settlementFailure,
                          () ->
                              failLifecycleFinalInitialization(
                                  target, isMain, lifecycleRestore, targetWasUnrestored, failure));
                } finally {
                  if (!lifecycleReleased) {
                    settlementFailure =
                        runLifecycleCleanupStep(settlementFailure, releaseLifecycle);
                  }
                  settlementFailure = runLifecycleCleanupStep(settlementFailure, finishTransaction);
                  // If the last step failed, the previous secondary is back only now.
                  InitialEngineStartupSynchronization start =
                      lifecycleRestore.initialStartupSynchronization;
                  if (start != null) runFailedSwitchCleanup(start::restorePreviousSecondary);
                }
                rethrowLifecycleCleanupFailure(settlementFailure);
              },
              (failedEngine, detail) -> {
                if (!confirmationSettled.compareAndSet(false, true)) {
                  return;
                }
                failLifecycleBoardSynchronization(
                    target,
                    failedEngine,
                    detail,
                    targetWasUnrestored,
                    releaseFailedLifecycle,
                    lifecycleRestore);
              });
        } catch (RuntimeException | Error confirmationFailure) {
          if (!confirmationSettled.compareAndSet(false, true)) {
            throw confirmationFailure;
          }
          failLifecycleBoardSynchronization(
              target,
              target,
              engineSwitchFailureDetail(confirmationFailure),
              targetWasUnrestored,
              releaseFailedLifecycle,
              lifecycleRestore);
        }
      };
    }
    if (explicitRestart && !isMain && target != null) {
      return () -> {
        if (Lizzie.leelaz2 != target || !canBeAskedForItsBoard(lifecycleRestore, target)) {
          failLifecycleBoardSynchronization(
              target,
              target,
              "restart engine was unavailable before board synchronization",
              targetWasUnrestored,
              releaseLifecycle,
              lifecycleRestore);
          return;
        }
        confirmRestartedBoardSynchronization(
            lifecycleRestore,
            target,
            () -> {
              try {
                requireNotSuperseded(lifecycleRestore);
                target.completeSecondaryExplicitRestartBoardSynchronization();
                if (current != null) {
                  current.ponderAfterComparisonRestartIfAnalysisControlAllows(target);
                }
                target.setResponseUpToDate();
                commitEngineSelectionAtFinalFence(lifecycleRestore);
                completeEngineSwitchUi(lifecycleRestore);
              } catch (RuntimeException | Error failure) {
                failLifecycleFinalInitialization(
                    target, isMain, lifecycleRestore, targetWasUnrestored, failure);
              } finally {
                releaseLifecycle.run();
              }
            },
            (failedEngine, detail) ->
                failLifecycleBoardSynchronization(
                    target,
                    failedEngine,
                    detail,
                    targetWasUnrestored,
                    releaseLifecycle,
                    lifecycleRestore));
      };
    }
    if (!isMain
        || current == null
        || target == null
        || (!explicitRestart && !readBoardRecovery)) {
      return () -> {
        try {
          if (lifecycleRestore != null) {
            lifecycleRestore.resumePonderAfterSuccessfulSynchronization(isMain);
            commitEngineSelectionAtFinalFence(lifecycleRestore);
          }
          completeEngineSwitchUi(lifecycleRestore);
        } catch (RuntimeException | Error failure) {
          failLifecycleFinalInitialization(
              target, isMain, lifecycleRestore, targetWasUnrestored, failure);
        } finally {
          releaseLifecycle.run();
        }
      };
    }
    return () -> {
      if (Lizzie.leelaz != target || !canBeAskedForItsBoard(lifecycleRestore, target)) {
        if (explicitRestart) {
          failLifecycleBoardSynchronization(
              target,
              target,
              "restart engine was unavailable before board synchronization",
              targetWasUnrestored,
              releaseLifecycle,
              lifecycleRestore);
          return;
        }
        failEngineSwitchUi(
            engineSwitchUiToken(lifecycleRestore),
            "engine was unavailable before board synchronization");
        releaseLifecycle.run();
        return;
      }
      confirmRestartedBoardSynchronization(
          lifecycleRestore,
          target,
          () -> {
            try {
              requireNotSuperseded(lifecycleRestore);
              if (explicitRestart && target.hasUnrestoredReadBoardGmaState()) {
                target.completeReadBoardGmaRecoveryAfterBoardSync();
              }
              // Before the analysis goes on, which the mark of an unconfirmed board holds back.
              if (lifecycleRestore != null
                  && lifecycleRestore.initialStartupSynchronization != null) {
                lifecycleRestore.initialStartupSynchronization.completeRestartedEngineAlignment();
              }
              if (explicitRestart) {
                if (lifecycleRestore != null) {
                  lifecycleRestore.initializeAfterExplicitRestart(restartPonderIntent);
                } else {
                  target.initializeAfterExplicitRestartBoardSynchronization(restartPonderIntent);
                }
              } else if (lifecycleRestore != null) {
                lifecycleRestore.resumePonderAfterSuccessfulSynchronization(isMain);
              }
              commitEngineSelectionAtFinalFence(lifecycleRestore);
              completeEngineSwitchUi(lifecycleRestore);
            } catch (RuntimeException | Error failure) {
              failLifecycleFinalInitialization(
                  target, isMain, lifecycleRestore, targetWasUnrestored, failure);
            } finally {
              releaseLifecycle.run();
            }
          },
          (failedEngine, detail) ->
              failLifecycleBoardSynchronization(
                  target,
                  failedEngine,
                  detail,
                  targetWasUnrestored,
                  releaseLifecycle,
                  lifecycleRestore));
    };
  }

  /** With a change to go by, the confirmation itself waits for an automatic restart of it. */
  private static boolean canBeAskedForItsBoard(PreparedLifecycleRestore change, Leelaz engine) {
    return change != null || (engine.isStarted() && engine.isLoaded());
  }

  /** The restarted engine confirms the board first, so it stays when only the other one fails. */
  private void confirmRestartedBoardSynchronization(
      PreparedLifecycleRestore lifecycleRestore,
      Leelaz target,
      Runnable onSuccess,
      java.util.function.BiConsumer<Leelaz, String> onFailure) {
    confirmLifecycleBoardSynchronization(
        lifecycleRestore,
        target,
        onSuccess,
        (failedEngine, detail) -> {
          boolean goesOnAlone =
              failedEngine == null || (failedEngine != target && failedEngine.hasEndedWithin(0L));
          if (goesOnAlone && isRestartedAndConfirmed(lifecycleRestore, target)) {
            // The other one has ended, was turned off, or the user does not want to wait for it.
            onSuccess.run();
            return;
          }
          if (failedEngine == null || failedEngine == target) {
            onFailure.accept(failedEngine, detail);
            return;
          }
          if (!failsWith(lifecycleRestore, failedEngine)) {
            onSuccess.run();
            return;
          }
          try {
            failOtherEngineBoardSynchronization(failedEngine, detail);
          } finally {
            try {
              onSuccess.run();
            } finally {
              showEngineSynchronizationFailure(failedEngine, detail);
            }
          }
        });
  }

  /** Not if the engine belongs to a later change by now, such as another restart of it. */
  private boolean isRestartedAndConfirmed(PreparedLifecycleRestore restore, Leelaz target) {
    return restore != null
        && restore.latest().targetConfirmed
        && target.isStarted()
        && target.isLoaded()
        && (engineSwitchUiTracker.isSwitching(restore.engineSwitchUiToken, true)
            || engineSwitchUiTracker.isSwitching(restore.engineSwitchUiToken, false));
  }

  /** The other engine goes on with the board; this one is already out of use. */
  void engineLostItsBoard(Leelaz engine, String detail) {
    invalidateUnavailableEngineUiState(engine, detail);
    showEngineSynchronizationFailure(engine, detail);
  }

  private void failOtherEngineBoardSynchronization(Leelaz failedEngine, String detail) {
    invalidateUnavailableEngineUiState(failedEngine, detail);
    try {
      failedEngine.markLifecycleBoardSynchronizationFailed(
          detail, failedEngine.hasUnrestoredReadBoardGmaState());
    } catch (RuntimeException | Error cleanupFailure) {
      cleanupFailure.printStackTrace();
    }
  }

  private void confirmLifecycleBoardSynchronization(
      PreparedLifecycleRestore lifecycleRestore,
      Leelaz target,
      Runnable onSuccess,
      java.util.function.BiConsumer<Leelaz, String> onFailure) {
    if (lifecycleRestore != null) {
      Runnable confirmation =
          () ->
              lifecycleRestore.confirmBoardSynchronization(
                  () -> settleAfterRestart(lifecycleRestore, onSuccess, onSuccess, onFailure),
                  (failedEngine, detail) ->
                      settleAfterRestart(
                          lifecycleRestore,
                          () -> {
                            boolean isStale = lifecycleRestore.hasAnotherProcess();
                            onFailure.accept(
                                isStale ? null : failedEngine,
                                isStale ? Leelaz.BOARD_NO_LONGER_AWAITED : detail);
                          },
                          onSuccess,
                          onFailure));
      // The one that got the board may have ended already.
      settleAfterRestart(lifecycleRestore, confirmation, onSuccess, onFailure);
    } else {
      target.withCurrentRestartBootstrapReceipt(
          () ->
              target.confirmBoardSynchronization(
                  onSuccess,
                  detail ->
                      onFailure.accept(
                          Leelaz.BOARD_NO_LONGER_AWAITED.equals(detail) ? null : target, detail)))
          .run();
    }
  }

  /**
   * The outcome of a process that has ended says nothing about the one that an automatic restart has
   * started in its place. That one gets the board from the restart, and confirms it after that. Only
   * another process is asked again, so this ends with the restarts.
   */
  private void settleAfterRestart(
      PreparedLifecycleRestore change,
      Runnable outcome,
      Runnable onSuccess,
      java.util.function.BiConsumer<Leelaz, String> onFailure) {
    Leelaz restarting = change.engineInAutomaticRestart();
    if (!isLatestChange(change) || (restarting == null && !change.hasAnotherProcess())) {
      outcome.run();
      return;
    }
    Runnable goOn =
        () -> {
          if (isLatestChange(change) && change.hasAnotherProcess()) {
            change.awaitCurrentProcesses();
            confirmLifecycleBoardSynchronization(change, change.targetEngine, onSuccess, onFailure);
          } else {
            outcome.run();
          }
        };
    // Whoever lets go of the engine may hold its locks.
    Runnable later = () -> ForkJoinPool.commonPool().execute(goOn);
    if (restarting == null) later.run();
    else restarting.runWhenLifecycleIsFree(later);
  }

  /** Not once the user has changed the other engine, which leaves nothing to go on with. */
  private boolean isLatestChange(PreparedLifecycleRestore change) {
    boolean main = change.engineSwitchUiMain;
    return engineSwitchUiTracker.isSwitching(change.engineSwitchUiToken, main)
        && engineSwitchUiTracker.current(!main).token < change.engineSwitchUiToken;
  }

  /** The engines belong to a later change of the same place. This one has not failed. */
  private static final class SupersededChange extends IllegalStateException {
    private SupersededChange() {
      super("Engine switch was superseded");
    }
  }

  /** A change that could not send its board has failed itself, whatever came after it. */
  private void requireNotSuperseded(PreparedLifecycleRestore change) {
    if (change != null
        && change.engineSwitchUiToken > 0L
        && change.engineSynchronizationReady
        && engineSwitchUiTracker.hasTakenOver(change)) {
      throw new SupersededChange();
    }
  }

  private static boolean failsWith(PreparedLifecycleRestore change, Leelaz engine) {
    return engine.markUnavailableUnlessReplaced(
        change == null
            ? null
            : engine == change.targetEngine ? change.awaitedTarget : change.awaitedMirror);
  }

  private void failLifecycleFinalInitialization(
      Leelaz target,
      boolean isMain,
      PreparedLifecycleRestore lifecycleRestore,
      boolean targetWasUnrestored,
      Throwable failure) {
    if (failure instanceof SupersededChange) return;
    String detail = engineSwitchFailureDetail(failure);
    boolean targetFails = target != null && failsWith(lifecycleRestore, target);
    failEngineSwitchUi(engineSwitchUiToken(lifecycleRestore, target, isMain), isMain, detail);
    if (targetFails) {
      try {
        target.markLifecycleBoardSynchronizationFailed(detail, targetWasUnrestored);
      } catch (RuntimeException | Error cleanupFailure) {
        cleanupFailure.printStackTrace();
      }
      showEngineSynchronizationFailure(target, failure);
    }
  }

  private void failLifecycleBoardSynchronization(
      Leelaz target,
      Leelaz failedEngine,
      String detail,
      boolean targetWasUnrestored,
      Runnable releaseLifecycle,
      PreparedLifecycleRestore lifecycleRestore) {
    long engineSwitchUiToken = engineSwitchUiToken(lifecycleRestore);
    try {
      if (Leelaz.BOARD_NO_LONGER_AWAITED.equals(detail)
          && engineSwitchUiToken > 0L
          && !engineSwitchUiTracker.isSwitching(engineSwitchUiToken, true)
          && !engineSwitchUiTracker.isSwitching(engineSwitchUiToken, false)) {
        // The engine belongs to a later change, such as another restart of it.
        return;
      }
      boolean targetFails = failsWith(lifecycleRestore, target);
      boolean otherFails =
          failedEngine != null
              && failedEngine != target
              && failsWith(lifecycleRestore, failedEngine);
      failEngineSwitchUi(engineSwitchUiToken, detail);
      if (otherFails) {
        invalidateUnavailableEngineUiState(failedEngine, detail);
      }
      try {
        if (targetFails) {
          target.markLifecycleBoardSynchronizationFailed(detail, targetWasUnrestored);
        }
      } catch (RuntimeException | Error cleanupFailure) {
        cleanupFailure.printStackTrace();
      }
      if (otherFails) {
        try {
          failedEngine.markLifecycleBoardSynchronizationFailed(
              detail, failedEngine.hasUnrestoredReadBoardGmaState());
        } catch (RuntimeException | Error cleanupFailure) {
          cleanupFailure.printStackTrace();
        }
      }
      if ((targetFails || otherFails) && !Leelaz.BOARD_NO_LONGER_AWAITED.equals(detail)) {
        showEngineSynchronizationFailure(targetFails ? target : failedEngine, detail);
      }
    } finally {
      releaseLifecycle.run();
    }
  }

  private void invalidateUnavailableEngineUiState(Leelaz unavailableEngine, String detail) {
    if (unavailableEngine == null) {
      return;
    }
    for (boolean main : new boolean[] {true, false}) {
      EngineSwitchUiSnapshot snapshot = engineSwitchUiTracker.current(main);
      if (snapshot.phase == EngineSwitchUiPhase.ACTIVE
          && snapshot.activeEngineIdentity == unavailableEngine
          && !isSnapshotActiveEngineAvailable(snapshot)) {
        failEngineSwitchUi(snapshot.token, main, detail);
      }
    }
  }

  private long engineSwitchUiToken(PreparedLifecycleRestore lifecycleRestore) {
    return lifecycleRestore == null ? 0L : lifecycleRestore.engineSwitchUiToken;
  }

  private long engineSwitchUiToken(
      PreparedLifecycleRestore lifecycleRestore, Leelaz target, boolean isMain) {
    long preparedToken = engineSwitchUiToken(lifecycleRestore);
    if (preparedToken > 0L) {
      return preparedToken;
    }
    EngineSwitchUiSnapshot snapshot = engineSwitchUiTracker.current(isMain);
    return snapshot.phase == EngineSwitchUiPhase.SWITCHING
            && snapshot.targetEngineIdentity == target
        ? snapshot.token
        : 0L;
  }

  private void commitEngineSelectionAtFinalFence(PreparedLifecycleRestore lifecycleRestore) {
    if (lifecycleRestore == null || lifecycleRestore.engineSwitchUiToken <= 0L) {
      return;
    }
    requireNotSuperseded(lifecycleRestore);
    if (!canExecuteSwitch(lifecycleRestore)
        || !engineSwitchUiTracker.isSwitching(
            lifecycleRestore.engineSwitchUiToken, lifecycleRestore.engineSwitchUiMain)) {
      throw new IllegalStateException("Engine switch was superseded before final commit");
    }
    if (lifecycleRestore.engineSwitchUiMain) {
      if (!commitPrimaryEngineSelection(
          lifecycleRestore.targetEngine, lifecycleRestore.engineSwitchUiIndex)) {
        throw new IllegalStateException("Primary engine changed before final switch commit");
      }
    } else {
      if (!commitSecondaryEngineSelection(
          lifecycleRestore.targetEngine, lifecycleRestore.engineSwitchUiIndex)) {
        throw new IllegalStateException("Secondary engine changed before final switch commit");
      }
    }
  }

  private Runnable completeOrdinaryEngineSwitchAtFinalFence(
      PreparedLifecycleRestore lifecycleRestore,
      Object targetIncarnation,
      Object mirrorIncarnation,
      Lizzie.PreparedEngineReadyPublication readyPublication) {
    if (lifecycleRestore == null || lifecycleRestore.engineSwitchUiToken <= 0L) {
      throw new IllegalStateException("Engine switch final authority is unavailable");
    }
    String targetName =
        engineDisplayName(lifecycleRestore.targetEngine, lifecycleRestore.engineSwitchUiIndex);
    AtomicReference<EngineSwitchUiSnapshot> activeSnapshot = new AtomicReference<>();
    AtomicReference<EngineStartupStatus.PreparedNotification> readyNotification =
        new AtomicReference<>();
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      requireNotSuperseded(lifecycleRestore);
      boolean main = lifecycleRestore.engineSwitchUiMain;
      Leelaz targetEngine = lifecycleRestore.targetEngine;
      EngineSwitchTransaction transaction = lifecycleRestore.engineSwitchTransaction;
      if (Lizzie.engineManager != this
          || !canExecuteSwitch(transaction)
          || transaction.targetIndex != lifecycleRestore.engineSwitchUiIndex
          || transaction.targetEngine != targetEngine
          || transaction.main != main
          || targetEngine != (main ? Lizzie.leelaz : Lizzie.leelaz2)
          || !engineSwitchUiTracker.isSwitching(
              lifecycleRestore.engineSwitchUiToken, main)) {
        throw new IllegalStateException("Engine switch was superseded before final commit");
      }
      Runnable exactTerminalCommit =
          () -> {
            if (!targetEngine.isStarted() || !targetEngine.isLoaded()
                || !canExecuteSwitch(transaction)) {
              throw new IllegalStateException(
                  "Engine became unavailable before final switch commit");
            }
            EngineSwitchUiSnapshot committed =
                engineSwitchUiTracker
                    .succeed(
                        lifecycleRestore.engineSwitchUiToken,
                        main,
                        lifecycleRestore.engineSwitchUiIndex,
                        targetName,
                        targetEngine,
                        () -> {
                          if (main) {
                            currentEngineNo = lifecycleRestore.engineSwitchUiIndex;
                            isEmpty = false;
                            readyNotification.set(readyPublication.prepareReadyStatus());
                          } else {
                            currentEngineNo2 = lifecycleRestore.engineSwitchUiIndex;
                          }
                        })
                    .orElseThrow(
                        () -> {
                          requireNotSuperseded(lifecycleRestore);
                          return new IllegalStateException(
                              "Engine switch UI authority changed before final commit");
                        });
            activeSnapshot.set(committed);
          };
      AtomicBoolean exactIncarnations = new AtomicBoolean(false);
      Runnable commitUnderEndpointFences =
          () ->
              exactIncarnations.set(
                  Leelaz.runIfEngineIncarnationFencesUnchanged(
                      targetEngine,
                      targetIncarnation,
                      lifecycleRestore.mirrorEngine,
                      mirrorIncarnation,
                      exactTerminalCommit));
      boolean primaryCurrent =
          !main
              || Lizzie.runIfPrimaryEngine(
                  targetEngine,
                  readyPublication.primaryGeneration(),
                  commitUnderEndpointFences);
      if (!main) {
        commitUnderEndpointFences.run();
      }
      if (!primaryCurrent || !exactIncarnations.get() || activeSnapshot.get() == null) {
        throw new IllegalStateException(
            "Engine incarnation changed before final switch commit");
      }
    }
    return () -> {
      publishEngineSwitchUiState(activeSnapshot.get());
      if (readyPublication != null) {
        readyPublication.publishForPrimary(readyNotification.get());
      }
    };
  }

  private String engineSwitchFailureDetail(Throwable failure) {
    return Leelaz.safeFailureDetail(failure, engineFailedText());
  }

  private String engineFailedText() {
    return resourceText("Leelaz.engineFailed", "Engine startup failed");
  }

  private String resourceText(String key, String fallback) {
    if (resourceBundle == null || key == null) {
      return fallback;
    }
    try {
      String value = resourceBundle.getString(key);
      return value == null || value.trim().isEmpty() ? fallback : value;
    } catch (RuntimeException missingOrUnavailable) {
      return fallback;
    }
  }

  protected void switchEngineInternal(int index, boolean isMain, Runnable afterSync) {
    if (rejectSameEngineSelection(index, isMain)) {
      if (afterSync != null) afterSync.run();
      return;
    }
    List<Leelaz> catalog = engineList;
    if (!canUseCatalog(catalog) || index < 0 || index >= catalog.size()) {
      if (afterSync != null) afterSync.run();
      return;
    }
    Leelaz targetEngine = catalog.get(index);
    PreparedEngineSwitch preparedSwitch =
        prepareEngineSwitch(index, isMain, false, false, null, targetEngine,
            isMain ? Lizzie.leelaz : Lizzie.leelaz2);
    if (preparedSwitch != null) preparedSwitch.lifecycleRestore.switchCatalog = catalog;
    Runnable uiAwareAfterSync =
        trackEngineSwitchUiCompletion(index, isMain, targetEngine, preparedSwitch, afterSync);
    switchEngineInternal(index, isMain, preparedSwitch, uiAwareAfterSync);
  }

  protected void showContributingEngineSwitchUnavailable() {
    runEngineSwitchUiUpdate(
        () ->
            Utils.showMsg(
                resourceBundle.getString("Contribute.tips.contributingAndStartAnotherLizzieYzy")));
  }

  protected void switchEngineInternal(
      int index, boolean isMain, PreparedEngineSwitch preparedSwitch, Runnable afterSync) {
    boolean syncScheduled = false;
    Runnable uiAwareAfterSync = afterSync;
    Runnable delegatedAfterSync = null;
    Leelaz.UpdateEngineStartAttempt targetStartAttempt = null;
    try {
      if (preparedSwitch == null) return;
      List<Leelaz> catalog = preparedSwitch.lifecycleRestore.switchCatalog;
      if (!canExecuteSwitch(preparedSwitch.lifecycleRestore)
          || !canLeavePreviousEngine(catalog, preparedSwitch.previousEngine)) return;
      if (Lizzie.frame.isContributing) {
        showContributingEngineSwitchUnavailable();
        return;
      }

      engineNo = index;
      if (rejectSameEngineSelection(index, isMain)) {
        return;
      }
      Leelaz newEng = preparedSwitch.targetEngine;
      if (newEng == null) return;
      if (preparedSwitch.engineSwitchUiToken <= 0L) {
        uiAwareAfterSync =
            trackEngineSwitchUiCompletion(index, isMain, newEng, preparedSwitch, uiAwareAfterSync);
      }
      InitialEngineStartupSynchronization lifecycleSynchronization =
          preparedSwitch.initialStartupSynchronization;
    // newEng.isReadyForGenmoveGame = false;
    // Lizzie.frame.menu.showPda(false);
      // A game may have been loaded since the switch was prepared, so the board decides only now.
      int[] boardSize;
      if (isMain) {
        boardSize = Lizzie.board.reopenOnlyBoardIfEmpty(newEng.oriWidth, newEng.oriHeight);
      } else {
        synchronized (Lizzie.board) {
          boardSize = new int[] {Board.boardWidth, Board.boardHeight};
        }
      }
      try {
        if (!detachPreviousEngine(catalog, preparedSwitch.previousEngine)) return;
      } catch (Exception e) {
        e.printStackTrace();
      }
      if (preparedSwitch.previousEngine != null) preparedSwitch.previousEngine.notPondering();
      boolean targetAlreadyStarted = newEng.isStarted();
      if (!targetAlreadyStarted && !preparedSwitch.explicitRestart) {
        // Acquire exact start ownership before publishing the provisional selection.  If
        // acquisition itself fails, no global pointer has moved and there is no unowned target
        // runtime for the failure path to guess at.
        targetStartAttempt = newEng.beginUpdateEngineStartAttempt();
      }
      EngineSwitchTransaction installedTransaction = preparedSwitch.engineSwitchTransaction;
      if (!installProvisionalEngineSelection(
          catalog, isMain, preparedSwitch.previousEngine, newEng, installedTransaction)) {
        throw new IllegalStateException("Engine selection changed before switch execution");
      }
      if (preparedSwitch.explicitRestart && isMain) {
        // Re-installing the same object deliberately advances the primary generation; bind the
        // restarted incarnation after that publication so its final READY/PDA callback is valid.
        newEng.bindCurrentPrimaryEngineGeneration();
      }
      if (installedTransaction != null
          && isCurrentEngineSwitchTransaction(installedTransaction)
          && installedTransaction.targetEngine == newEng
          && installedTransaction.main == isMain) {
        installedTransaction.targetInstalled = true;
      }
      // Re-render the same token after provisional ownership changes so a stopped previous
      // process is never left with a stale playing icon while the target is still switching.
      publishEngineSwitchUiState(engineSwitchUiTracker.current(isMain));
      if (isMain && Lizzie.frame != null) {
        LizzieFrame frame = Lizzie.frame;
        runEngineSwitchUiUpdate(frame::invalidateTrackingAnalysis);
      }
      // The board decides on the komi only now as well. An engine that still has to start gives an
      // empty board its own komi once it runs, so that a failed start leaves the board as it is.
      synchronized (Lizzie.board) {
        double gameKomi = Lizzie.board.getHistory().getGameInfo().getKomi();
        if (isMain && targetAlreadyStarted) {
          gameKomi = Lizzie.board.takeEngineKomi(newEng.orikomi);
        } else if (isMain && Lizzie.board.takesEngineKomi()) {
          gameKomi = newEng.orikomi;
        }
        newEng.komi = (float) gameKomi;
      }
      if (targetAlreadyStarted
          && installedTransaction != null
          && isCurrentEngineSwitchTransaction(installedTransaction)
          && installedTransaction.targetEngine == newEng) {
        installedTransaction.targetEngineIncarnation = newEng.captureEngineIncarnationFence();
        installedTransaction.targetEngineIncarnationCaptured = true;
      }
      if (!targetAlreadyStarted) {
        newEng.isLoaded = false;
        newEng.width = boardSize[0];
        newEng.height = boardSize[1];
        if (!preparedSwitch.explicitRestart) {
          try {
            targetStartAttempt.startEngine(index);
          } finally {
            if (installedTransaction != null
                && installedTransaction.targetEngine == newEng) {
              installedTransaction.targetEngineIncarnation =
                  targetStartAttempt.publishedIncarnation();
              installedTransaction.targetEngineIncarnationCaptured = true;
            }
          }
          targetStartAttempt.complete();
          targetStartAttempt = null;
        } else {
          newEng.startEngine(index);
        }
      } else {
        // newEng.getEngineName(index);
        newEng.canRestoreDymPda = false;
        newEng.width = boardSize[0];
        newEng.height = boardSize[1];
        newEng.boardSizeForEngine(newEng.width, newEng.height);
        newEng.sendCommand("komi " + newEng.komi);
        newEng.isCheckingName = true;
        newEng.sendCommand("name");

        Lizzie.config.leelaversion = newEng.version;
        var toolbar = LizzieFrame.toolbar;
        var frame = Lizzie.frame;
        SwingUtilities.invokeLater(
            () -> {
              if (toolbar != null) {
                toolbar.reSetButtonLocation();
              }
              if (frame != null && frame.resetMovelistFrameandAnalysisFrame()) {
                frame.setVisible(true);
              }
            });
      }
      newEng.anaGameResignCount = 0;
      if (installedTransaction != null
          && isCurrentEngineSwitchTransaction(installedTransaction)
          && installedTransaction.targetEngine == newEng
          && !installedTransaction.targetEngineIncarnationCaptured) {
        installedTransaction.targetEngineIncarnation = newEng.captureEngineIncarnationFence();
        installedTransaction.targetEngineIncarnationCaptured = true;
      }
      if (isMain) {
        Runnable syncBoard =
            new Runnable() {
              public void run() {
                newEng.notPondering();
                preparedSwitch.lifecycleRestore.awaitCurrentProcesses();
                lifecycleSynchronization.runUntilStable();
                if (newEng == Lizzie.leelaz) {
                  synchronized (Lizzie.board) {
                    Lizzie.board.clearBestMovesAfterForFirstEngine(
                        Lizzie.board.getHistory().getStart());
                  }
                  runEngineSwitchUiUpdate(
                      () -> {
                        if (LizzieFrame.toolbar != null) {
                          LizzieFrame.toolbar.reSetButtonLocation();
                        }
                        if (LizzieFrame.boardRenderer != null) {
                          LizzieFrame.boardRenderer.removeKataEstimateImage();
                        }
                        if (Lizzie.frame != null && Lizzie.frame.floatBoard != null) {
                          Lizzie.frame.floatBoard.boardRenderer.removeKataEstimateImage();
                        }
                        if (Lizzie.config.showSubBoard && LizzieFrame.subBoardRenderer != null) {
                          LizzieFrame.subBoardRenderer.removeKataEstimateImage();
                        }
                      });
                  if (!preparedSwitch.explicitRestart && !preparedSwitch.foregroundActivation) {
                    newEng.setResponseUpToDate();
                  }
                  preparedSwitch.lifecycleRestore.engineSynchronizationReady = true;
                }
              }
            };
        syncScheduled = true;
        delegatedAfterSync = onceEngineSwitchCleanup(uiAwareAfterSync);
        synchronizeEngineWhenReady(newEng, syncBoard, delegatedAfterSync);
      } else if (Lizzie.leelaz2 != null) {
        Runnable syncBoard =
            new Runnable() {
              public void run() {
                synchronized (Lizzie.board) {
                  Lizzie.board.clearBestMovesAfterForSecondEngine(
                      Lizzie.board.getHistory().getStart());
                }
                preparedSwitch.lifecycleRestore.awaitCurrentProcesses();
                lifecycleSynchronization.runUntilStable();
                runEngineSwitchUiUpdate(
                    () -> {
                      if (LizzieFrame.boardRenderer2 != null) {
                        LizzieFrame.boardRenderer2.removeKataEstimateImage();
                      }
                    });
                if (!preparedSwitch.explicitRestart) {
                  newEng.setResponseUpToDate();
                }
                preparedSwitch.lifecycleRestore.engineSynchronizationReady = true;
              }
            };
        syncScheduled = true;
        delegatedAfterSync = onceEngineSwitchCleanup(uiAwareAfterSync);
        synchronizeEngineWhenReady(newEng, syncBoard, delegatedAfterSync);
      }
    } catch (IOException | RuntimeException | Error failure) {
      if (syncScheduled) {
        Runnable completion = delegatedAfterSync;
        if (completion != null) {
          try {
            completion.run();
          } catch (RuntimeException | Error cleanupFailure) {
            suppressEngineStartCleanupFailure(failure, cleanupFailure);
          }
        }
        failure.printStackTrace();
        return;
      }
      if (targetStartAttempt != null) {
        syncScheduled = true;
        settleEngineStartFailureBeforeSynchronization(
            newEngForFailure(preparedSwitch),
            targetStartAttempt,
            onceEngineSwitchCleanup(uiAwareAfterSync),
            failure);
        failure.printStackTrace();
        return;
      }
      if (failure instanceof IOException) {
        failure.printStackTrace();
        return;
      }
      if (failure instanceof RuntimeException) {
        throw (RuntimeException) failure;
      }
      throw (Error) failure;
    } finally {
      if (!syncScheduled && uiAwareAfterSync != null) {
        if (preparedSwitch != null && preparedSwitch.initialStartupSynchronization != null) {
          failEngineSwitchUi(preparedSwitch.engineSwitchUiToken, isMain);
          preparedSwitch.initialStartupSynchronization.close();
          finishEngineSwitchTransaction(preparedSwitch.engineSwitchTransaction);
        } else {
          uiAwareAfterSync.run();
        }
      }
    }
  }

  private static Leelaz newEngForFailure(PreparedEngineSwitch preparedSwitch) {
    return preparedSwitch == null ? null : preparedSwitch.targetEngine;
  }

  private void settleEngineStartFailureBeforeSynchronization(
      Leelaz engine,
      Leelaz.UpdateEngineStartAttempt startAttempt,
      Runnable afterSync,
      Throwable primaryFailure) {
    UpdateEngineStartFailureCleanups failureCleanups =
        claimUpdateEngineStartFailureCleanups(startAttempt, null, primaryFailure);
    Runnable failurePresentation = null;
    // A pre-reader failure has no incarnation lease to claim. Keep the switch transaction current
    // so failPendingEngineSwitchUi owns selection rollback and previous-engine recovery.
    if (failureCleanups.claimedTarget() && startAttempt.publishedIncarnation() != null) {
      failurePresentation =
          reportEngineSynchronizationFailureIfCurrent(
              engine, startAttempt, null, null, primaryFailure);
    }
    try {
      if (afterSync != null) {
        afterSync.run();
      }
    } catch (RuntimeException | Error cleanupFailure) {
      suppressEngineStartCleanupFailure(primaryFailure, cleanupFailure);
    } finally {
      if (failurePresentation != null) {
        try {
          failurePresentation.run();
        } catch (RuntimeException | Error presentationFailure) {
          suppressEngineStartCleanupFailure(primaryFailure, presentationFailure);
        }
      }
      dispatchUpdateEngineStartFailureCleanupAfterRelease(
          failureCleanups, Runnable::run);
    }
  }

  private PreparedEngineSwitch prepareEngineSwitch(
      int index,
      boolean isMain,
      boolean explicitRestart,
      boolean foregroundActivation,
      Object retainedLifecycleOwner,
      Leelaz targetEngine,
      Leelaz previousEngine) {
    Board restoreBoard = Lizzie.board;
    if (restoreBoard == null) {
      return null;
    }
    return prepareEngineSwitch(
        isMain,
        explicitRestart,
        foregroundActivation,
        retainedLifecycleOwner,
        restoreBoard,
        targetEngine,
        previousEngine);
  }

  private PreparedEngineSwitch prepareEngineSwitch(
      boolean isMain,
      boolean explicitRestart,
      boolean foregroundActivation,
      Object retainedLifecycleOwner,
      Board restoreBoard,
      Leelaz targetEngine,
      Leelaz previousEngine) {
    if (explicitRestart && isMain && targetEngine != null) {
      targetEngine.bindCurrentPrimaryEngineGeneration();
    }
    boolean resumePonder =
        foregroundActivation
            || (previousEngine != null
                && previousEngine.isPondering())
            || (!isMain
                && Lizzie.config.isDoubleEngineMode()
                && Lizzie.leelaz != null
                && Lizzie.leelaz.isPondering());
    Leelaz proposedRestoreMirror =
        Lizzie.config.isDoubleEngineMode() ? (isMain ? Lizzie.leelaz2 : Lizzie.leelaz) : null;
    // An engine that is off stays selected but cannot follow the board. One that is being started
    // is not off: its owner has to be waited for, so it still refuses this switch.
    if (proposedRestoreMirror != null
        && (!proposedRestoreMirror.hasGtpCapability()
            || (!proposedRestoreMirror.isStarted()
                && !proposedRestoreMirror.hasExclusiveGtpWorkInProgress()))) {
      proposedRestoreMirror = null;
    }
    InitialEngineStartupSynchronization lifecycleSynchronization =
        foregroundActivation
            ? InitialEngineStartupSynchronization.capture(
            previousEngine,
            targetEngine,
            proposedRestoreMirror,
                restoreBoard,
                false,
                resumePonder)
            : InitialEngineStartupSynchronization.capturePrepared(
                previousEngine,
                targetEngine,
                proposedRestoreMirror,
                restoreBoard,
                false,
                resumePonder,
                retainedLifecycleOwner);
    lifecycleSynchronization.goesOnWithoutEndedMirror = explicitRestart;
    PreparedLifecycleRestore lifecycleRestore = lifecycleSynchronization.pendingRoute;
    return new PreparedEngineSwitch(
        targetEngine,
        previousEngine,
        lifecycleRestore,
        lifecycleSynchronization,
        explicitRestart,
        foregroundActivation);
  }

  void synchronizeUpdateEnginesWhenReady(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Runnable synchronization,
      Runnable afterSync) {
    synchronizeUpdateEnginesWhenReady(
        expectedTargetIndex,
        target,
        mirror,
        targetAttempt,
        mirrorAttempt,
        synchronization,
        afterSync,
        Runnable::run);
  }

  private void synchronizeUpdateEnginesWhenReady(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Runnable synchronization,
      Runnable afterSync,
      java.util.function.Consumer<Runnable> afterLifecycleRelease) {
    Runnable synchronizationWork =
        () -> {
          Throwable synchronizationFailure = null;
          UpdateEngineStartFailureCleanups failureCleanups = null;
          try {
            if (!waitForEngineSynchronizationReadiness(target)
                || (mirror != null && !waitForEngineSynchronizationReadiness(mirror))) {
              synchronizationFailure =
                  new IllegalStateException("update engine did not become ready");
              failureCleanups =
                  claimUpdateEngineStartFailureCleanups(
                      targetAttempt, mirrorAttempt, synchronizationFailure);
              if (failureCleanups.claimedTarget()) {
                reportUpdateEngineStartFailure(
                    expectedTargetIndex,
                    target,
                    targetAttempt,
                    mirror,
                    mirrorAttempt,
                    synchronizationFailure);
              }
              return;
            }
            synchronization.run();
          } catch (RuntimeException | Error failure) {
            synchronizationFailure = failure;
            failureCleanups =
                claimUpdateEngineStartFailureCleanups(targetAttempt, mirrorAttempt, failure);
            if (failureCleanups.claimedTarget()) {
              reportUpdateEngineStartFailure(
                  expectedTargetIndex, target, targetAttempt, mirror, mirrorAttempt, failure);
            }
            failure.printStackTrace();
          } finally {
            if (afterSync != null) {
              try {
                afterSync.run();
              } catch (RuntimeException | Error cleanupFailure) {
                if (synchronizationFailure == null) {
                  synchronizationFailure = cleanupFailure;
                  failureCleanups =
                      claimUpdateEngineStartFailureCleanups(
                          targetAttempt, mirrorAttempt, cleanupFailure);
                  if (failureCleanups.claimedTarget()) {
                    reportUpdateEngineStartFailure(
                        expectedTargetIndex,
                        target,
                        targetAttempt,
                        mirror,
                        mirrorAttempt,
                        cleanupFailure);
                  }
                } else {
                  suppressEngineStartCleanupFailure(synchronizationFailure, cleanupFailure);
                }
                cleanupFailure.printStackTrace();
              }
            }
            if (failureCleanups != null) {
              dispatchUpdateEngineStartFailureCleanupAfterRelease(
                  failureCleanups, afterLifecycleRelease);
            }
          }
        };
    try {
      Thread synchronizationThread = createUpdateEngineSynchronizationThread(synchronizationWork);
      synchronizationThread.start();
    } catch (RuntimeException | Error schedulingFailure) {
      UpdateEngineStartFailureCleanups failureCleanups =
          claimUpdateEngineStartFailureCleanups(targetAttempt, mirrorAttempt, schedulingFailure);
      if (failureCleanups.claimedTarget()) {
        reportUpdateEngineStartFailure(
            expectedTargetIndex, target, targetAttempt, mirror, mirrorAttempt, schedulingFailure);
      }
      try {
        if (afterSync != null) {
          afterSync.run();
        }
      } catch (RuntimeException | Error cleanupFailure) {
        suppressEngineStartCleanupFailure(schedulingFailure, cleanupFailure);
      } finally {
        dispatchUpdateEngineStartFailureCleanupAfterRelease(failureCleanups, afterLifecycleRelease);
      }
      throw schedulingFailure;
    }
  }

  void completeUpdateEngineReplacementStart(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      InitialEngineStartupSynchronization lifecycleSynchronization) {
    Leelaz.UpdateEngineStartCompletion completion =
        Leelaz.claimUpdateEngineStartCompletion(targetAttempt, mirrorAttempt);
    try {
      Lizzie.PreparedEngineReadyPublication readyPublication =
          lifecycleSynchronization.prepareUpdateRestore();
      lifecycleSynchronization.close();
      AtomicReference<EngineStartupStatus.PreparedNotification> preparedReady =
          new AtomicReference<>();
      // Commit before the release. After it these engines can be chosen again, and a start that
      // has yet to commit would take that choice for a failure and stop the chosen engine.
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentUpdateEngineReplacementSelection(expectedTargetIndex, target, mirror)
            || readyPublication.engine() != target) {
          throw new IllegalStateException(
              "Update engine selection changed before terminal READY publication");
        }
        if (!Lizzie.runIfPrimaryEngine(
            target,
            readyPublication.primaryGeneration(),
            () ->
                preparedReady.set(completion.complete(readyPublication::prepareReadyStatus)))) {
          throw new IllegalStateException(
              "Update engine primary generation changed before terminal READY publication");
        }
      }
      EngineStartupStatus.PreparedNotification readyNotification = preparedReady.get();
      if (readyNotification != null) {
        lifecycleSynchronization.runAfterCompletionRelease(
            () ->
                publishUpdateEngineReadyIfCurrent(
                    expectedTargetIndex,
                    target,
                    mirror,
                    targetAttempt,
                    mirrorAttempt,
                    readyPublication,
                    readyNotification));
      }
    } finally {
      completion.close();
    }
  }

  private boolean isCurrentUpdateEngineReplacementSelection(
      int expectedTargetIndex, Leelaz target, Leelaz mirror) {
    if (Lizzie.engineManager != this
        || Lizzie.leelaz != target
        || currentEngineNo != expectedTargetIndex
        || isEmpty
        || !isExactCatalogSlot(this, expectedTargetIndex, target)) {
      return false;
    }
    return mirror == null
        || (Lizzie.leelaz2 == mirror
            && currentEngineNo2 >= 0
            && isExactCatalogSlot(this, currentEngineNo2, mirror));
  }

  private void publishUpdateEngineReadyIfCurrent(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Lizzie.PreparedEngineReadyPublication readyPublication,
      EngineStartupStatus.PreparedNotification readyNotification) {
    try {
      dispatchEngineStartupStatusNotification(readyNotification);
    } catch (RuntimeException | Error notificationFailure) {
      notificationFailure.printStackTrace();
    }
    Runnable presentation =
        () -> {
          if (!readyNotification.isCurrent()) {
            return;
          }
          AtomicBoolean exactRuntime = new AtomicBoolean();
          synchronized (ENGINE_SELECTION_STATE_LOCK) {
            if (!isCurrentUpdateEngineReplacementSelection(expectedTargetIndex, target, mirror)) {
              return;
            }
            Lizzie.runIfPrimaryEngine(
                target,
                readyPublication.primaryGeneration(),
                () ->
                    Leelaz.runIfCurrentUpdateEngineStartRuntimes(
                        targetAttempt, mirrorAttempt, () -> exactRuntime.set(true)));
          }
          if (exactRuntime.get() && readyNotification.isCurrent()) {
            readyPublication.runPresentation();
          }
        };
    try {
      if (SwingUtilities.isEventDispatchThread()) {
        presentation.run();
      } else {
        SwingUtilities.invokeLater(presentation);
      }
    } catch (RuntimeException | Error presentationFailure) {
      presentationFailure.printStackTrace();
    }
  }

  protected Thread createUpdateEngineSynchronizationThread(Runnable synchronization) {
    return new Thread(synchronization, "lizzie-update-engine-synchronization");
  }

  /** Test seam around the once-outcome update lifecycle release. */
  protected void closeUpdateEngineLifecycleSynchronization(
      InitialEngineStartupSynchronization synchronization) {
    synchronization.close();
  }

  private static void failCloseUpdateEngineStartAttempts(
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Throwable primaryFailure) {
    claimUpdateEngineStartFailureCleanups(targetAttempt, mirrorAttempt, primaryFailure).finish();
  }

  private void failUpdateEngineStartAfterLifecycleRelease(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Throwable primaryFailure,
      InitialEngineStartupSynchronization lifecycleSynchronization) {
    UpdateEngineStartFailureCleanups failureCleanups =
        claimUpdateEngineStartFailureCleanups(targetAttempt, mirrorAttempt, primaryFailure);
    if (failureCleanups.claimedTarget()) {
      reportUpdateEngineStartFailure(
          expectedTargetIndex, target, targetAttempt, mirror, mirrorAttempt, primaryFailure);
    }
    try {
      closeUpdateEngineLifecycleSynchronization(lifecycleSynchronization);
    } catch (RuntimeException | Error lifecycleFailure) {
      suppressEngineStartCleanupFailure(primaryFailure, lifecycleFailure);
    } finally {
      dispatchUpdateEngineStartFailureCleanupAfterRelease(
          failureCleanups, lifecycleSynchronization::runAfterCompletionRelease);
    }
  }

  private void dispatchUpdateEngineStartFailureCleanupAfterRelease(
      UpdateEngineStartFailureCleanups cleanups,
      java.util.function.Consumer<Runnable> afterLifecycleRelease) {
    if (cleanups == null || cleanups.isEmpty()) {
      return;
    }
    Runnable dispatch = () -> dispatchUpdateEngineStartFailureCleanup(cleanups);
    if (afterLifecycleRelease == null) {
      dispatch.run();
    } else {
      afterLifecycleRelease.accept(dispatch);
    }
  }

  private void dispatchUpdateEngineStartFailureCleanup(UpdateEngineStartFailureCleanups cleanups) {
    if (cleanups.isEmpty()) {
      return;
    }
    Runnable cleanup = cleanups::finish;
    try {
      Thread cleanupThread = createUpdateEngineStartCleanupThread(cleanup);
      cleanupThread.setDaemon(true);
      cleanupThread.start();
      return;
    } catch (RuntimeException | Error schedulingFailure) {
      suppressEngineStartCleanupFailure(cleanups.primaryFailure, schedulingFailure);
    }
    try {
      executeUpdateEngineStartCleanupFallback(cleanup);
    } catch (RuntimeException | Error fallbackFailure) {
      suppressEngineStartCleanupFailure(cleanups.primaryFailure, fallbackFailure);
      cleanup.run();
    }
  }

  protected Thread createUpdateEngineStartCleanupThread(Runnable cleanup) {
    return new Thread(cleanup, "lizzie-update-engine-failed-start-cleanup");
  }

  protected void executeUpdateEngineStartCleanupFallback(Runnable cleanup) {
    java.util.concurrent.ForkJoinPool.commonPool().execute(cleanup);
  }

  private static UpdateEngineStartFailureCleanups claimUpdateEngineStartFailureCleanups(
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Throwable primaryFailure) {
    Leelaz.UpdateEngineStartFailureCleanup mirrorCleanup = null;
    if (mirrorAttempt != null) {
      try {
        mirrorCleanup = mirrorAttempt.claimFailClose(primaryFailure);
      } catch (RuntimeException | Error cleanupFailure) {
        suppressEngineStartCleanupFailure(primaryFailure, cleanupFailure);
      }
    }
    Leelaz.UpdateEngineStartFailureCleanup targetCleanup = null;
    if (targetAttempt != null) {
      try {
        targetCleanup = targetAttempt.claimFailClose(primaryFailure);
      } catch (RuntimeException | Error cleanupFailure) {
        suppressEngineStartCleanupFailure(primaryFailure, cleanupFailure);
      }
    }
    return new UpdateEngineStartFailureCleanups(targetCleanup, mirrorCleanup, primaryFailure);
  }

  private static final class UpdateEngineStartFailureCleanups {
    private final Leelaz.UpdateEngineStartFailureCleanup targetCleanup;
    private final Leelaz.UpdateEngineStartFailureCleanup mirrorCleanup;
    private final Throwable primaryFailure;

    private UpdateEngineStartFailureCleanups(
        Leelaz.UpdateEngineStartFailureCleanup targetCleanup,
        Leelaz.UpdateEngineStartFailureCleanup mirrorCleanup,
        Throwable primaryFailure) {
      this.targetCleanup = targetCleanup;
      this.mirrorCleanup = mirrorCleanup;
      this.primaryFailure = primaryFailure;
    }

    private boolean isEmpty() {
      return targetCleanup == null && mirrorCleanup == null;
    }

    private boolean claimedTarget() {
      return targetCleanup != null;
    }

    private void finish() {
      finish(mirrorCleanup);
      finish(targetCleanup);
    }

    private void finish(Leelaz.UpdateEngineStartFailureCleanup cleanup) {
      if (cleanup == null) {
        return;
      }
      try {
        cleanup.finish();
      } catch (RuntimeException | Error cleanupFailure) {
        suppressEngineStartCleanupFailure(primaryFailure, cleanupFailure);
      }
    }
  }

  static Leelaz.UpdateEngineStartAttempt beginMirrorUpdateEngineStartAttempt(
      Leelaz.UpdateEngineStartAttempt targetAttempt, Leelaz mirror) {
    if (mirror == null) {
      return null;
    }
    try {
      return mirror.beginUpdateEngineStartAttempt();
    } catch (RuntimeException | Error acquisitionFailure) {
      failCloseUpdateEngineStartAttempts(targetAttempt, null, acquisitionFailure);
      throw acquisitionFailure;
    }
  }

  private static void suppressEngineStartCleanupFailure(
      Throwable primaryFailure, Throwable cleanupFailure) {
    if (primaryFailure == null || cleanupFailure == null || primaryFailure == cleanupFailure) {
      return;
    }
    try {
      primaryFailure.addSuppressed(cleanupFailure);
    } catch (RuntimeException | Error ignored) {
      // Preserve the original startup failure if suppression itself is unavailable.
    }
  }

  void reportUpdateEngineStartFailure(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      Throwable failure) {
    try {
      if (targetAttempt == null || !targetAttempt.claimFailureReport()) {
        return;
      }
      String detail =
          Leelaz.safeFailureDetail(failure, "update engine board synchronization failed");
      runFailedSwitchCleanup(
          () ->
              publishUpdateEngineStartFailureIfCurrent(
                  expectedTargetIndex,
                  target,
                  targetAttempt,
                  mirror,
                  mirrorAttempt,
                  detail,
                  failure));
    } catch (RuntimeException | Error reportingFailure) {
      suppressEngineStartCleanupFailure(failure, reportingFailure);
    }
  }

  void reportUpdateEngineStartAcquisitionFailure(
      int expectedTargetIndex,
      Leelaz target,
      Object expectedIncarnation,
      long expectedPrimaryGeneration,
      Throwable failure) {
    try {
      String detail =
          Leelaz.safeFailureDetail(failure, "update engine start ownership could not be acquired");
      AtomicReference<EngineStartupStatus.PreparedNotification> statusNotification =
          new AtomicReference<>();
      featurecat.lizzie.EngineStartupStatus.Snapshot expectedStatus =
          Lizzie.engineStartupStatus.snapshot();
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (Lizzie.engineManager != this
            || currentEngineNo != expectedTargetIndex
            || isEmpty
            || !isExactCatalogSlot(this, expectedTargetIndex, target)) {
          return;
        }
        Lizzie.runIfPrimaryEngine(
            target,
            expectedPrimaryGeneration,
            () ->
                target.runIfEngineIncarnationFenceUnchanged(
                    expectedIncarnation,
                    () -> {
                      EngineStartupStatus.PreparedNotification notification =
                          Lizzie.engineStartupStatus.prepareFailedIfCurrent(
                              expectedStatus,
                              "EngineStartup.failed",
                              "AI failed to start - click to repair",
                              detail);
                      statusNotification.set(notification);
                    }));
      }
      if (statusNotification.get() != null) {
        runFailedSwitchCleanup(
            () -> dispatchEngineStartupStatusNotification(statusNotification.get()));
      }
      if (statusNotification.get() != null) {
        dispatchUpdateEngineAcquisitionFailurePresentationIfCurrent(
            expectedTargetIndex,
            target,
            expectedIncarnation,
            expectedPrimaryGeneration,
            statusNotification.get(),
            failure);
      }
    } catch (RuntimeException | Error reportingFailure) {
      suppressEngineStartCleanupFailure(failure, reportingFailure);
    }
  }

  private void publishUpdateEngineStartFailureIfCurrent(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      Leelaz mirror,
      Leelaz.UpdateEngineStartAttempt mirrorAttempt,
      String detail,
      Throwable synchronizationFailure) {
    AtomicReference<EngineStartupStatus.PreparedNotification> statusNotification =
        new AtomicReference<>();
    AtomicReference<Throwable> lifecycleMarkFailure = new AtomicReference<>();
    long expectedPrimaryGeneration = targetAttempt.primaryEngineGeneration();
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.engineManager != this
          || currentEngineNo != expectedTargetIndex
          || isEmpty
          || !isExactCatalogSlot(this, expectedTargetIndex, target)) {
        return;
      }
      Lizzie.runIfPrimaryEngine(
          target,
          expectedPrimaryGeneration,
          () ->
              Leelaz.runIfCurrentUpdateEngineStartTargetRuntime(
                  targetAttempt,
                  mirrorAttempt,
                  () -> {
                    try {
                      target.markLifecycleBoardSynchronizationFailed(detail, false);
                    } catch (RuntimeException | Error failure) {
                      lifecycleMarkFailure.set(failure);
                    }
                    EngineStartupStatus.PreparedNotification notification =
                        Lizzie.engineStartupStatus.prepareFailed(
                            "EngineStartup.failed", "AI failed to start - click to repair", detail);
                    statusNotification.set(notification);
                  },
                  mirror == null
                      ? null
                      : () -> {
                        try {
                          mirror.markLifecycleBoardSynchronizationFailed(detail, false);
                        } catch (RuntimeException | Error failure) {
                          Throwable first = lifecycleMarkFailure.get();
                          if (first == null) {
                            lifecycleMarkFailure.set(failure);
                          } else {
                            suppressEngineStartCleanupFailure(first, failure);
                          }
                        }
                      }));
    }
    if (statusNotification.get() != null) {
      runFailedSwitchCleanup(
          () -> dispatchEngineStartupStatusNotification(statusNotification.get()));
    }
    if (statusNotification.get() != null) {
      dispatchUpdateEngineFailurePresentationIfCurrent(
          expectedTargetIndex,
          target,
          targetAttempt,
          expectedPrimaryGeneration,
          statusNotification.get(),
          synchronizationFailure);
    }
    if (lifecycleMarkFailure.get() != null) {
      lifecycleMarkFailure.get().printStackTrace();
    }
  }

  private void dispatchUpdateEngineFailurePresentationIfCurrent(
      int expectedTargetIndex,
      Leelaz target,
      Leelaz.UpdateEngineStartAttempt targetAttempt,
      long expectedPrimaryGeneration,
      EngineStartupStatus.PreparedNotification failureNotification,
      Throwable failure) {
    dispatchUpdateEngineFailurePresentation(
        () -> {
          if (!isCurrentStartFailure(failureNotification)) {
            return;
          }
          AtomicBoolean exactRuntime = new AtomicBoolean();
          synchronized (ENGINE_SELECTION_STATE_LOCK) {
            if (!isCurrentUpdateEngineReplacementSelection(expectedTargetIndex, target, null)) {
              return;
            }
            Lizzie.runIfPrimaryEngine(
                target,
                expectedPrimaryGeneration,
                () -> targetAttempt.runIfCurrentRuntime(() -> exactRuntime.set(true)));
          }
          if (exactRuntime.get() && isCurrentStartFailure(failureNotification)) {
            showEngineSynchronizationFailure(target, failure);
          }
        });
  }

  private void dispatchUpdateEngineAcquisitionFailurePresentationIfCurrent(
      int expectedTargetIndex,
      Leelaz target,
      Object expectedIncarnation,
      long expectedPrimaryGeneration,
      EngineStartupStatus.PreparedNotification failureNotification,
      Throwable failure) {
    dispatchUpdateEngineFailurePresentation(
        () -> {
          if (!isCurrentStartFailure(failureNotification)) {
            return;
          }
          AtomicBoolean exactRuntime = new AtomicBoolean();
          synchronized (ENGINE_SELECTION_STATE_LOCK) {
            if (!isCurrentUpdateEngineReplacementSelection(expectedTargetIndex, target, null)) {
              return;
            }
            Lizzie.runIfPrimaryEngine(
                target,
                expectedPrimaryGeneration,
                () ->
                    target.runIfEngineIncarnationFenceUnchanged(
                        expectedIncarnation, () -> exactRuntime.set(true)));
          }
          if (exactRuntime.get() && isCurrentStartFailure(failureNotification)) {
            showEngineSynchronizationFailure(target, failure);
          }
        });
  }

  private static boolean isCurrentStartFailure(
      EngineStartupStatus.PreparedNotification failureNotification) {
    return failureNotification != null
        && failureNotification.isCurrent()
        && failureNotification.snapshot().state == EngineStartupStatus.State.START_FAILED;
  }

  protected void dispatchUpdateEngineFailurePresentation(Runnable presentation) {
    if (presentation == null) {
      return;
    }
    try {
      if (SwingUtilities.isEventDispatchThread()) {
        presentation.run();
      } else {
        SwingUtilities.invokeLater(presentation);
      }
    } catch (RuntimeException | Error dispatchFailure) {
      dispatchFailure.printStackTrace();
    }
  }

  protected void dispatchEngineStartupStatusNotification(Runnable notification) {
    if (notification == null) {
      return;
    }
    if (SwingUtilities.isEventDispatchThread()) {
      notification.run();
    } else {
      SwingUtilities.invokeLater(notification);
    }
  }

  void publishReplacementEngineMenuStateIfCurrent(
      int expectedIndex, Leelaz engine, Object expectedIncarnation, String title, int iconMode) {
    if (engine == null || expectedIncarnation == null) {
      return;
    }
    Runnable menuMutation =
        () -> {
          synchronized (ENGINE_SELECTION_STATE_LOCK) {
            if (Lizzie.engineManager != this
                || Lizzie.leelaz != engine
                || currentEngineNo != expectedIndex
                || isEmpty
                || !isExactCatalogSlot(this, expectedIndex, engine)) {
              return;
            }
            if (Menu.engineMenu != null) {
              Menu.engineMenu.setText(title);
            }
            Menu currentMenu = LizzieFrame.menu;
            if (currentMenu != null) {
              currentMenu.changeEngineIcon(expectedIndex, iconMode);
            }
          }
        };
    Runnable update =
        () -> {
          Leelaz.EngineRuntimeUiLease lease =
              engine.claimEngineRuntimeUiLeaseIfCurrent(expectedIncarnation);
          if (lease == null) {
            return;
          }
          try {
            menuMutation.run();
          } finally {
            lease.close();
          }
        };
    dispatchEnginePresentationUpdate(update);
  }

  protected void synchronizeEngineWhenReady(
      Leelaz engine, Runnable synchronization, Runnable afterSync) {
    synchronizeEngineWhenReady(engine, null, synchronization, afterSync);
  }

  void synchronizeEngineWhenReady(
      Leelaz engine,
      Leelaz.UpdateEngineStartAttempt startAttempt,
      Runnable synchronization,
      Runnable afterSync) {
    synchronizeEngineWhenReady(engine, startAttempt, synchronization, afterSync, Runnable::run);
  }

  void synchronizeEngineWhenReady(
      Leelaz engine,
      Leelaz.UpdateEngineStartAttempt startAttempt,
      Runnable synchronization,
      Runnable afterSync,
      java.util.function.Consumer<Runnable> afterLifecycleRelease) {
    AtomicBoolean dispatchClaimed = new AtomicBoolean(false);
    TransactionlessEngineSynchronizationFailureFence transactionlessFailureFence =
        captureTransactionlessEngineSynchronizationFailureFence(engine, startAttempt);
    Runnable restartScopedAfterSync = afterSync;
    Runnable restartBoardSynchronizationFailure = null;
    try {
      Runnable restartScopedSynchronization =
          engine.withCurrentRestartBootstrapReceipt(synchronization);
      restartScopedAfterSync =
          afterSync == null ? null : engine.withRestartCompletionBinding(afterSync);
      Runnable restartBootstrapFailure =
          engine.currentRestartBootstrapFailureAction(
              "restart engine did not complete startup and board synchronization");
      restartBoardSynchronizationFailure =
          engine.currentRestartBoardSynchronizationFailureAction(
              "restart engine board synchronization failed");
      Runnable frozenRestartScopedAfterSync = restartScopedAfterSync;
      Runnable frozenRestartBoardSynchronizationFailure =
          restartBoardSynchronizationFailure;
      Runnable synchronizationWork =
          () -> {
            Throwable synchronizationFailure = null;
            UpdateEngineStartFailureCleanups failureCleanups = null;
            Runnable failurePresentation = null;
            try {
              if (!waitForEngineSynchronizationReadiness(engine)) {
                synchronizationFailure =
                    new IllegalStateException("restart engine did not become ready");
                failureCleanups =
                    claimUpdateEngineStartFailureCleanups(
                        startAttempt, null, synchronizationFailure);
                if (startAttempt == null || failureCleanups.claimedTarget()) {
                  failurePresentation =
                      reportEngineSynchronizationFailureIfCurrent(
                          engine,
                          startAttempt,
                          transactionlessFailureFence,
                          restartBootstrapFailure,
                          synchronizationFailure);
                }
                return;
              }
              restartScopedSynchronization.run();
            } catch (RuntimeException | Error failure) {
              synchronizationFailure = failure;
              failureCleanups =
                  claimUpdateEngineStartFailureCleanups(startAttempt, null, failure);
              if (startAttempt == null || failureCleanups.claimedTarget()) {
                failurePresentation =
                    reportEngineSynchronizationFailureIfCurrent(
                        engine,
                        startAttempt,
                        transactionlessFailureFence,
                        frozenRestartBoardSynchronizationFailure,
                        failure);
              }
              failure.printStackTrace();
            } finally {
              if (frozenRestartScopedAfterSync != null) {
                try {
                  frozenRestartScopedAfterSync.run();
                } catch (RuntimeException | Error cleanupFailure) {
                  if (synchronizationFailure == null) {
                    synchronizationFailure = cleanupFailure;
                    failureCleanups =
                        claimUpdateEngineStartFailureCleanups(
                            startAttempt, null, cleanupFailure);
                    if (startAttempt == null || failureCleanups.claimedTarget()) {
                      failurePresentation =
                          reportEngineSynchronizationFailureIfCurrent(
                              engine,
                              startAttempt,
                              transactionlessFailureFence,
                              frozenRestartBoardSynchronizationFailure,
                              cleanupFailure);
                    }
                  } else {
                    suppressEngineStartCleanupFailure(
                        synchronizationFailure, cleanupFailure);
                  }
                  cleanupFailure.printStackTrace();
                }
              }
              if (failurePresentation != null) {
                try {
                  failurePresentation.run();
                } catch (RuntimeException | Error presentationFailure) {
                  suppressEngineStartCleanupFailure(
                      synchronizationFailure, presentationFailure);
                }
              }
              if (failureCleanups != null) {
                dispatchUpdateEngineStartFailureCleanupAfterRelease(
                    failureCleanups, afterLifecycleRelease);
              }
            }
          };
      Thread synchronizationThread =
          createEngineSynchronizationThread(
              () -> {
                if (dispatchClaimed.compareAndSet(false, true)) {
                  synchronizationWork.run();
                }
              });
      configureEngineSynchronizationThread(synchronizationThread);
      startEngineSynchronizationThread(synchronizationThread);
    } catch (RuntimeException | Error schedulingFailure) {
      if (!dispatchClaimed.compareAndSet(false, true)) {
        // A custom scheduler may start the worker and then throw. The worker owns the lifecycle;
        // treating the same throw as a second failure would race success with rollback.
        schedulingFailure.printStackTrace();
        return;
      }
      UpdateEngineStartFailureCleanups failureCleanups =
          claimUpdateEngineStartFailureCleanups(
              startAttempt, null, schedulingFailure);
      Runnable failurePresentation = null;
      if (startAttempt == null || failureCleanups.claimedTarget()) {
        failurePresentation =
            reportEngineSynchronizationFailureIfCurrent(
                engine,
                startAttempt,
                transactionlessFailureFence,
                restartBoardSynchronizationFailure,
                schedulingFailure);
      }
      try {
        if (restartScopedAfterSync != null) {
          restartScopedAfterSync.run();
        }
      } catch (RuntimeException | Error cleanupFailure) {
        suppressEngineStartCleanupFailure(schedulingFailure, cleanupFailure);
      } finally {
        if (failurePresentation != null) {
          try {
            failurePresentation.run();
          } catch (RuntimeException | Error presentationFailure) {
            suppressEngineStartCleanupFailure(schedulingFailure, presentationFailure);
          }
        }
        dispatchUpdateEngineStartFailureCleanupAfterRelease(
            failureCleanups, afterLifecycleRelease);
      }
      throw schedulingFailure;
    }
  }

  protected Thread createEngineSynchronizationThread(Runnable synchronization) {
    return new Thread(synchronization, "lizzie-engine-switch-synchronization");
  }

  protected void configureEngineSynchronizationThread(Thread worker) {
    worker.setDaemon(true);
  }

  protected void startEngineSynchronizationThread(Thread worker) {
    worker.start();
  }

  private TransactionlessEngineSynchronizationFailureFence
      captureTransactionlessEngineSynchronizationFailureFence(
          Leelaz engine, Leelaz.UpdateEngineStartAttempt startAttempt) {
    if (engine == null || startAttempt != null) {
      return null;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (Lizzie.engineManager != this || engineSwitchTransaction.get() != null) {
        return null;
      }
      boolean main;
      int engineIndex;
      if (engine == Lizzie.leelaz) {
        main = true;
        engineIndex = currentEngineNo;
      } else if (engine == Lizzie.leelaz2) {
        main = false;
        engineIndex = currentEngineNo2;
      } else {
        return null;
      }
      if (!isExactCatalogSlot(this, engineIndex, engine)) {
        return null;
      }
      Leelaz primaryEngine = Lizzie.leelaz;
      long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(primaryEngine);
      Object engineIncarnation = engine.captureEngineIncarnationFence();
      if (primaryGeneration < 0L || engineIncarnation == null) {
        return null;
      }
      return new TransactionlessEngineSynchronizationFailureFence(
          Lizzie.board,
          engineList,
          engine,
          engineIncarnation,
          main,
          engineIndex,
          primaryEngine,
          primaryGeneration,
          Lizzie.engineStartupStatus.snapshot());
    }
  }

  private Leelaz.EngineIncarnationLease claimTransactionlessEngineSynchronizationFailure(
      TransactionlessEngineSynchronizationFailureFence failureFence) {
    AtomicReference<Leelaz.EngineIncarnationLease> settlementLease = new AtomicReference<>();
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentTransactionlessEngineSynchronizationFailureAuthority(failureFence)) {
        return null;
      }
      Lizzie.runIfPrimaryEngine(
          failureFence.primaryEngine,
          failureFence.primaryGeneration,
          () ->
              settlementLease.set(
                  failureFence.engine.claimEngineIncarnationLease(
                      failureFence.engineIncarnation,
                      () -> failureFence.engine.isLoaded = false)));
    }
    return settlementLease.get();
  }

  private void enqueueTransactionlessEngineSynchronizationFailureIfCurrent(
      TransactionlessEngineSynchronizationFailureFence failureFence, Throwable failure) {
    Runnable presentation =
        () -> {
          EngineSynchronizationFailurePresentationLease presentationLease = null;
          try {
            presentationLease =
                claimTransactionlessEngineSynchronizationFailurePresentation(failureFence);
            if (presentationLease != null) {
              showEngineSynchronizationFailure(failureFence.engine, failure);
            }
          } finally {
            if (presentationLease != null) {
              presentationLease.close();
            }
          }
        };
    enqueueEngineSynchronizationFailurePresentation(presentation);
  }

  private EngineSynchronizationFailurePresentationLease
      claimTransactionlessEngineSynchronizationFailurePresentation(
          TransactionlessEngineSynchronizationFailureFence failureFence) {
    Lizzie.EngineAuthorityPresentationLease authorityLease = null;
    Leelaz.EngineIncarnationLease incarnationLease = null;
    boolean claimed = false;
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentTransactionlessEngineSynchronizationFailureAuthority(failureFence)) {
          return null;
        }
        authorityLease =
            Lizzie.claimEngineAuthorityPresentation(
                failureFence.board,
                this,
                failureFence.primaryEngine,
                failureFence.primaryGeneration);
        if (authorityLease == null
            || !isCurrentTransactionlessEngineSynchronizationFailureAuthority(failureFence)) {
          return null;
        }
        incarnationLease =
            failureFence.engine.claimEngineIncarnationLease(
                failureFence.engineIncarnation);
        if (incarnationLease == null) {
          return null;
        }
        claimed = true;
        return new EngineSynchronizationFailurePresentationLease(
            authorityLease, incarnationLease);
      }
    } finally {
      if (!claimed) {
        Throwable failure = null;
        Leelaz.EngineIncarnationLease incarnationToClose = incarnationLease;
        Lizzie.EngineAuthorityPresentationLease authorityToClose = authorityLease;
        if (incarnationToClose != null) {
          failure = runLifecycleCleanupStep(failure, incarnationToClose::close);
        }
        if (authorityToClose != null) {
          failure = runLifecycleCleanupStep(failure, authorityToClose::close);
        }
        rethrowLifecycleCleanupFailure(failure);
      }
    }
  }

  private boolean isCurrentTransactionlessEngineSynchronizationFailureAuthority(
      TransactionlessEngineSynchronizationFailureFence failureFence) {
    return failureFence != null
        && Lizzie.engineManager == this
        && Lizzie.board == failureFence.board
        && engineList == failureFence.engineCatalog
        && engineSwitchTransaction.get() == null
        && failureFence.engine
            == (failureFence.main ? Lizzie.leelaz : Lizzie.leelaz2)
        && failureFence.engineIndex
            == (failureFence.main ? currentEngineNo : currentEngineNo2)
        && isExactCatalogSlot(this, failureFence.engineIndex, failureFence.engine)
        && failureFence.startupStatus.isCurrent();
  }

  private Runnable reportEngineSynchronizationFailureIfCurrent(
      Leelaz engine,
      Leelaz.UpdateEngineStartAttempt startAttempt,
      TransactionlessEngineSynchronizationFailureFence transactionlessFailureFence,
      Runnable failureAction,
      Throwable primaryFailure) {
    Leelaz.EngineIncarnationLease settlementLease = null;
    boolean transactionlessSettlement = false;
    try {
      EngineSynchronizationFailureFence failureFence =
          captureEngineSynchronizationFailureFence(engine, startAttempt);
      if (startAttempt != null && !startAttempt.claimFailureReport()) {
        return null;
      }
      if (failureFence != null) {
        // Claim the failed incarnation before the receipt action mutates endpoint state. Besides
        // keeping the generic failure commit exact, the lease pins this decision across receipt
        // cleanup so a same-object rebind cannot cross between rollback and UI settlement.
        settlementLease = commitEngineSynchronizationFailureIfCurrent(failureFence);
      } else if (transactionlessFailureFence != null) {
        settlementLease =
            claimTransactionlessEngineSynchronizationFailure(transactionlessFailureFence);
        transactionlessSettlement = settlementLease != null;
      }
      // The frozen restart-receipt action is already exact to its lifecycle owner and reader
      // binding. Retire that failed bootstrap even when generic switch/UI authority was absent or
      // superseded; a stale receipt makes the action a no-op. Run it outside selection/endpoint
      // locks, while retaining any exact incarnation lease claimed above.
      if (failureAction != null) {
        failureAction.run();
      }
      if (settlementLease == null) {
        return null;
      }
      if (transactionlessSettlement) {
        Leelaz.EngineIncarnationLease transferredLease = settlementLease;
        settlementLease = null;
        return () -> {
          Throwable presentationFailure = null;
          try {
            enqueueTransactionlessEngineSynchronizationFailureIfCurrent(
                transactionlessFailureFence, primaryFailure);
          } catch (RuntimeException | Error failure) {
            presentationFailure = failure;
          }
          presentationFailure =
              runLifecycleCleanupStep(presentationFailure, transferredLease::close);
          rethrowLifecycleCleanupFailure(presentationFailure);
        };
      }
      if (!retainEngineSynchronizationFailureAuthority(failureFence)) {
        return null;
      }
      Leelaz.EngineIncarnationLease transferredLease = settlementLease;
      settlementLease = null;
      return () -> {
        Throwable presentationFailure = null;
        try {
          enqueueEngineSynchronizationFailureIfCurrent(failureFence, primaryFailure);
        } catch (RuntimeException | Error failure) {
          presentationFailure = failure;
        }
        presentationFailure =
            runLifecycleCleanupStep(presentationFailure, transferredLease::close);
        rethrowLifecycleCleanupFailure(presentationFailure);
      };
    } catch (RuntimeException | Error reportingFailure) {
      suppressEngineStartCleanupFailure(primaryFailure, reportingFailure);
      return null;
    } finally {
      if (settlementLease != null) {
        try {
          settlementLease.close();
        } catch (RuntimeException | Error leaseFailure) {
          suppressEngineStartCleanupFailure(primaryFailure, leaseFailure);
        }
      }
    }
  }

  private Leelaz.EngineIncarnationLease commitEngineSynchronizationFailureIfCurrent(
      EngineSynchronizationFailureFence failureFence) {
    AtomicReference<Leelaz.EngineIncarnationLease> settlementLease = new AtomicReference<>();
    AtomicReference<EngineSwitchUiSnapshot> abandonedSnapshot = new AtomicReference<>();
    boolean rejected = changeSelection(failureFence.switchingSnapshot.main, () -> {
      if (!isCurrentSynchronizationFailureSettlementAuthority(failureFence)
          || engineSwitchTransaction.get() != failureFence.transaction
          || engineSwitchUiTracker.current(failureFence.switchingSnapshot.main)
              != failureFence.switchingSnapshot) {
        boolean primaryCurrent = isCurrentSynchronizationFailurePrimary(failureFence);
        markSynchronizationFailureSupersededLocked(
            failureFence,
            shouldRollbackSupersededSynchronizationFailureLocked(
                failureFence, primaryCurrent),
            abandonedSnapshot);
        return true;
      } else {
        boolean primaryCurrent =
            Lizzie.runIfPrimaryEngine(
                failureFence.primaryEngine,
                failureFence.primaryGeneration,
                () -> {
                  Leelaz.EngineIncarnationLease exactLease =
                      failureFence.engine.claimEngineIncarnationLease(
                          failureFence.engineIncarnation,
                          () -> failureFence.engine.isLoaded = false);
                  if (exactLease != null) {
                    settlementLease.set(exactLease);
                  }
                });
        if (!primaryCurrent || settlementLease.get() == null) {
          markSynchronizationFailureSupersededLocked(
              failureFence,
              shouldRollbackSupersededSynchronizationFailureLocked(
                  failureFence, primaryCurrent),
              abandonedSnapshot);
          return true;
        }
      }
      return false;
    });
    if (abandonedSnapshot.get() != null) {
      publishEngineSwitchUiState(abandonedSnapshot.get());
    }
    return rejected ? null : settlementLease.get();
  }

  private boolean retainEngineSynchronizationFailureAuthority(
      EngineSynchronizationFailureFence failureFence) {
    AtomicReference<EngineSwitchUiSnapshot> abandonedSnapshot = new AtomicReference<>();
    boolean retained = changeSelection(failureFence.switchingSnapshot.main, () -> {
      boolean primaryCurrent = isCurrentSynchronizationFailurePrimary(failureFence);
      boolean current =
          isCurrentSynchronizationFailureSettlementAuthority(failureFence)
              && engineSwitchTransaction.get() == failureFence.transaction
              && engineSwitchUiTracker.current(failureFence.switchingSnapshot.main)
                  == failureFence.switchingSnapshot
              && primaryCurrent;
      if (!current) {
        markSynchronizationFailureSupersededLocked(
            failureFence,
            shouldRollbackSupersededSynchronizationFailureLocked(
                failureFence, primaryCurrent),
            abandonedSnapshot);
      }
      return current;
    });
    if (abandonedSnapshot.get() != null) {
      publishEngineSwitchUiState(abandonedSnapshot.get());
    }
    return retained;
  }

  private boolean isCurrentSynchronizationFailurePrimary(
      EngineSynchronizationFailureFence failureFence) {
    AtomicBoolean current = new AtomicBoolean(false);
    Lizzie.runIfPrimaryEngine(
        failureFence.primaryEngine,
        failureFence.primaryGeneration,
        () -> current.set(true));
    return current.get();
  }

  /** Caller holds selection state. */
  private boolean shouldRollbackSupersededSynchronizationFailureLocked(
      EngineSynchronizationFailureFence failureFence, boolean primaryCurrent) {
    return Lizzie.engineManager == this
        && engineSwitchUiTracker.current(failureFence.switchingSnapshot.main)
            == failureFence.switchingSnapshot
        && failureFence.engine
            == (failureFence.switchingSnapshot.main ? Lizzie.leelaz : Lizzie.leelaz2)
        && (!failureFence.switchingSnapshot.main || primaryCurrent);
  }

  /** Caller holds selection state; PRIMARY is also held when {@code rollbackSelection} is true. */
  private void markSynchronizationFailureSupersededLocked(
      EngineSynchronizationFailureFence failureFence,
      boolean rollbackSelection,
      AtomicReference<EngineSwitchUiSnapshot> abandonedSnapshot) {
    failureFence.transaction.synchronizationFailureSuperseded = true;
    if (rollbackSelection) {
      if (failureFence.switchingSnapshot.main) {
        rollbackPrimaryEngineSelection(failureFence.engine, null, -1);
      } else {
        rollbackSecondaryEngineSelection(failureFence.engine, null, -1);
      }
    }
    Optional<EngineSwitchUiSnapshot> abandoned =
        engineSwitchUiTracker.abandonPending(
            failureFence.switchingSnapshot.token,
            failureFence.switchingSnapshot.main);
    if (Lizzie.engineManager == this) {
      abandoned.ifPresent(abandonedSnapshot::set);
    }
  }

  private EngineSynchronizationFailureFence captureEngineSynchronizationFailureFence(
      Leelaz engine, Leelaz.UpdateEngineStartAttempt startAttempt) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      EngineSwitchTransaction transaction = engineSwitchTransaction.get();
      if (transaction == null
          || transaction.targetEngine != engine
          || !transaction.targetInstalled
          || transaction.uiToken <= 0L) {
        return null;
      }
      EngineSwitchUiSnapshot switchingSnapshot =
          engineSwitchUiTracker.current(transaction.main);
      if (switchingSnapshot.token != transaction.uiToken
          || switchingSnapshot.phase != EngineSwitchUiPhase.SWITCHING
          || switchingSnapshot.targetEngineIdentity != engine) {
        return null;
      }
      Object expectedIncarnation;
      if (startAttempt != null) {
        expectedIncarnation = startAttempt.publishedIncarnation();
      } else {
        if (!transaction.targetEngineIncarnationCaptured) {
          return null;
        }
        expectedIncarnation = transaction.targetEngineIncarnation;
      }
      Leelaz primaryEngine = transaction.decisionPrimaryEngine;
      long primaryGeneration = transaction.decisionPrimaryGeneration;
      if (primaryEngine == null || primaryGeneration < 0L) {
        return null;
      }
      return new EngineSynchronizationFailureFence(
          transaction.decisionBoard,
          transaction.decisionEngineCatalog,
          transaction,
          switchingSnapshot,
          engine,
          expectedIncarnation,
          primaryEngine,
          primaryGeneration);
    }
  }

  private void enqueueEngineSynchronizationFailureIfCurrent(
      EngineSynchronizationFailureFence failureFence, Throwable failure) {
    EngineSwitchUiSnapshot failedSnapshot;
    EngineSwitchUiSnapshot peerSnapshot;
    EngineStartupStatus.Snapshot startupStatus;
    EngineSynchronizationFailurePresentationAuthority presentationAuthority;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentSynchronizationFailureAuthority(failureFence)) {
        return;
      }
      failedSnapshot =
          engineSwitchUiTracker.current(failureFence.switchingSnapshot.main);
      if (failedSnapshot.token != failureFence.switchingSnapshot.token
          || failedSnapshot.phase != EngineSwitchUiPhase.FAILED
          || failedSnapshot.targetEngineIdentity != failureFence.engine) {
        return;
      }
      peerSnapshot = engineSwitchUiTracker.current(!failureFence.switchingSnapshot.main);
      startupStatus = Lizzie.engineStartupStatus.snapshot();
      EngineSwitchTransaction transaction = failureFence.transaction;
      if (transaction.failurePresentationUiToken != failedSnapshot.token
          || transaction.failurePresentationPrimaryGeneration < 0L) {
        return;
      }
      presentationAuthority =
          new EngineSynchronizationFailurePresentationAuthority(transaction);
    }
    Runnable presentation =
        () -> {
          if (!startupStatus.isCurrent()) {
            return;
          }
          EngineSynchronizationFailurePresentationLease claimedPresentation =
              claimEngineSynchronizationFailurePresentation(
                  failureFence,
                  presentationAuthority,
                  failedSnapshot,
                  peerSnapshot,
                  startupStatus);
          if (claimedPresentation == null) {
            return;
          }
          try {
            showEngineSynchronizationFailure(failureFence.engine, failure);
          } finally {
            claimedPresentation.close();
          }
        };
    enqueueEngineSynchronizationFailurePresentation(presentation);
  }

  private EngineSynchronizationFailurePresentationLease
      claimEngineSynchronizationFailurePresentation(
          EngineSynchronizationFailureFence failureFence,
          EngineSynchronizationFailurePresentationAuthority presentationAuthority,
          EngineSwitchUiSnapshot failedSnapshot,
          EngineSwitchUiSnapshot peerSnapshot,
          EngineStartupStatus.Snapshot startupStatus) {
    Lizzie.EngineAuthorityPresentationLease authorityLease = null;
    Leelaz.EngineIncarnationLease incarnationLease = null;
    boolean claimed = false;
    try {
      synchronized (ENGINE_SELECTION_STATE_LOCK) {
        if (!isCurrentSynchronizationFailureAuthority(failureFence)
            || engineSwitchUiTracker.current(failedSnapshot.main) != failedSnapshot
            || engineSwitchUiTracker.current(!failedSnapshot.main) != peerSnapshot
            || !startupStatus.isCurrent()) {
          return null;
        }
        EngineSwitchTransaction presentationTransaction = presentationAuthority.transaction;
        if (presentationTransaction != failureFence.transaction
            || presentationTransaction.failurePresentationUiToken != failedSnapshot.token
            || presentationTransaction.failurePresentationPrimaryGeneration < 0L) {
          return null;
        }
        authorityLease =
            Lizzie.claimEngineAuthorityPresentation(
                failureFence.board,
                this,
                presentationTransaction.failurePresentationPrimaryEngine,
                presentationTransaction.failurePresentationPrimaryGeneration);
        if (authorityLease == null
            || !isCurrentSynchronizationFailureAuthority(failureFence)
            || engineSwitchUiTracker.current(failedSnapshot.main) != failedSnapshot
            || engineSwitchUiTracker.current(!failedSnapshot.main) != peerSnapshot
            || !startupStatus.isCurrent()) {
          return null;
        }
        incarnationLease =
            failureFence.engine.claimEngineIncarnationLease(
                failureFence.engineIncarnation);
        // Finish validation before releasing selection: a retry can then hold selection while
        // waiting for our authority lease, so presentation must not reacquire selection afterward.
        if (incarnationLease == null
            || !isCurrentEngineSynchronizationFailurePresentation(
                failureFence,
                presentationAuthority,
                failedSnapshot,
                peerSnapshot,
                startupStatus)) {
          return null;
        }
        claimed = true;
        return new EngineSynchronizationFailurePresentationLease(
            authorityLease, incarnationLease);
      }
    } finally {
      if (!claimed) {
        Throwable failure = null;
        Leelaz.EngineIncarnationLease incarnationToClose = incarnationLease;
        Lizzie.EngineAuthorityPresentationLease authorityToClose = authorityLease;
        if (incarnationToClose != null) {
          failure =
              runLifecycleCleanupStep(failure, incarnationToClose::close);
        }
        if (authorityToClose != null) {
          failure = runLifecycleCleanupStep(failure, authorityToClose::close);
        }
        rethrowLifecycleCleanupFailure(failure);
      }
    }
  }

  private boolean isCurrentEngineSynchronizationFailurePresentation(
      EngineSynchronizationFailureFence failureFence,
      EngineSynchronizationFailurePresentationAuthority presentationAuthority,
      EngineSwitchUiSnapshot failedSnapshot,
      EngineSwitchUiSnapshot peerSnapshot,
      EngineStartupStatus.Snapshot startupStatus) {
    AtomicBoolean exactAuthority = new AtomicBoolean(false);
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentSynchronizationFailureAuthority(failureFence)
          || engineSwitchUiTracker.current(failedSnapshot.main) != failedSnapshot
          || engineSwitchUiTracker.current(!failedSnapshot.main) != peerSnapshot
          || !startupStatus.isCurrent()) {
        return false;
      }
      EngineSwitchTransaction presentationTransaction = presentationAuthority.transaction;
      if (presentationTransaction != failureFence.transaction
          || presentationTransaction.failurePresentationUiToken != failedSnapshot.token
          || presentationTransaction.failurePresentationPrimaryGeneration < 0L) {
        return false;
      }
      boolean primaryCurrent =
          Lizzie.runIfPrimaryEngine(
              presentationTransaction.failurePresentationPrimaryEngine,
              presentationTransaction.failurePresentationPrimaryGeneration,
              () ->
                  failureFence.engine.runIfEngineIncarnationFenceUnchanged(
                      failureFence.engineIncarnation,
                      () -> {
                        if (startupStatus.isCurrent()) {
                          exactAuthority.set(true);
                        }
                      }));
      return primaryCurrent && exactAuthority.get();
    }
  }

  private boolean isCurrentSynchronizationFailureAuthority(
      EngineSynchronizationFailureFence failureFence) {
    EngineSwitchTransaction currentTransaction = engineSwitchTransaction.get();
    return failureFence != null
        && Lizzie.engineManager == this
        && Lizzie.board == failureFence.board
        && engineList == failureFence.engineCatalog
        && (currentTransaction == null || currentTransaction == failureFence.transaction)
        && isExactCatalogSlot(
            this, failureFence.transaction.targetIndex, failureFence.engine);
  }

  private boolean isCurrentSynchronizationFailureSettlementAuthority(
      EngineSynchronizationFailureFence failureFence) {
    return isCurrentSynchronizationFailureAuthority(failureFence)
        && failureFence.engine
            == (failureFence.switchingSnapshot.main ? Lizzie.leelaz : Lizzie.leelaz2);
  }

  protected void enqueueEngineSynchronizationFailurePresentation(Runnable presentation) {
    if (SwingUtilities.isEventDispatchThread()) {
      presentation.run();
    } else {
      SwingUtilities.invokeLater(presentation);
    }
  }

  private void synchronizePkEngineWhenReady(
      Leelaz engine,
      Runnable synchronization,
      InitialEngineStartupSynchronization lifecycleSynchronization) {
    synchronizePkEngineWhenReady(
        null,
        engine,
        engine == null ? null : engine.currentEngineIncarnation(),
        synchronization,
        lifecycleSynchronization,
        new PkEngineSynchronization());
  }

  private void synchronizePkEngineWhenReady(
      EngineGameOwnerTransaction transaction,
      Leelaz engine,
      Object expectedIncarnation,
      Runnable synchronization,
      InitialEngineStartupSynchronization lifecycleSynchronization,
      PkEngineSynchronization completion) {
    synchronizePkEngineWhenReady(
        transaction,
        engine,
        expectedIncarnation,
        synchronization,
        lifecycleSynchronization::close,
        completion);
  }

  private void synchronizePkEngineWhenReady(
      EngineGameOwnerTransaction transaction,
      Leelaz engine,
      Object expectedIncarnation,
      Runnable synchronization,
      Runnable lifecycleClose,
      PkEngineSynchronization completion) {
    Runnable synchronizationWork =
        () -> {
          try {
            if (!waitForEngineSynchronizationReadiness(
                    engine, transaction, expectedIncarnation)
                || (transaction != null
                    && (!isCurrentEngineGameTransaction(transaction)
                        || !engine.isCurrentStartupEngineIncarnation(expectedIncarnation)))) {
              settleFailedPkEngineSynchronization(
                  engine,
                  transaction,
                  expectedIncarnation,
                  lifecycleClose,
                  completion,
                  null);
              return;
            }
            synchronization.run();
          } catch (RuntimeException | Error failure) {
            settleFailedPkEngineSynchronization(
                engine,
                transaction,
                expectedIncarnation,
                lifecycleClose,
                completion,
                failure);
          }
        };
    if (transaction == null) {
      Thread synchronizationThread =
          new Thread(synchronizationWork, "lizzie-pk-engine-synchronization");
      synchronizationThread.start();
      return;
    }
    try {
      if (!dispatchEngineGameWorker(
          transaction,
          "lizzie-pk-engine-synchronization-" + transaction.epoch,
          synchronizationWork,
          true)) {
        settleFailedPkEngineSynchronization(
            engine,
            transaction,
            expectedIncarnation,
            lifecycleClose,
            completion,
            null);
      }
    } catch (RuntimeException | Error schedulingFailure) {
      settleFailedPkEngineSynchronization(
          engine,
          transaction,
          expectedIncarnation,
          lifecycleClose,
          completion,
          schedulingFailure);
    }
  }

  private void failPkEngineSynchronization(Leelaz engine) {
    engine.isLoaded = false;
  }

  private void failPkEngineSynchronization(
      Leelaz engine,
      EngineGameOwnerTransaction transaction,
      Object expectedIncarnation) {
    if (engine == null) {
      return;
    }
    if (transaction == null) {
      if (expectedIncarnation == null) {
        failPkEngineSynchronization(engine);
      } else {
        engine.runIfCurrentEngineIncarnation(
            expectedIncarnation, () -> engine.isLoaded = false);
      }
      return;
    }
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)) {
        return;
      }
      engine.runIfCurrentEngineIncarnation(
          expectedIncarnation, () -> engine.isLoaded = false);
    }
  }

  private void settleFailedPkEngineSynchronization(
      Leelaz engine,
      EngineGameOwnerTransaction transaction,
      Object expectedIncarnation,
      Runnable lifecycleClose,
      PkEngineSynchronization completion,
      Throwable failure) {
    Throwable settlementFailure = failure;
    try {
      failPkEngineSynchronization(engine, transaction, expectedIncarnation);
    } catch (RuntimeException | Error stateFailure) {
      settlementFailure = appendEngineGameFailure(settlementFailure, stateFailure);
    }
    try {
      lifecycleClose.run();
    } catch (RuntimeException | Error closeFailure) {
      settlementFailure = appendEngineGameFailure(settlementFailure, closeFailure);
    } finally {
      completion.fail();
    }
    if (settlementFailure != null) {
      settlementFailure.printStackTrace();
    }
  }

  private boolean waitForEngineSynchronizationReadiness(Leelaz engine) {
    return waitForEngineSynchronizationReadiness(
        engine, null, engine == null ? null : engine.currentEngineIncarnation());
  }

  private boolean waitForEngineSynchronizationReadiness(
      Leelaz engine,
      EngineGameOwnerTransaction transaction,
      Object expectedIncarnation) {
    if (engine == null) {
      return false;
    }
    long now = System.nanoTime();
    long timeoutMillis = Math.max(1L, engineSynchronizationTimeoutMillis(engine));
    if (transaction != null) {
      timeoutMillis = Math.max(timeoutMillis, engineGameNameRecognitionTimeoutMillis());
      long nameNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      long nameDeadline =
          now > Long.MAX_VALUE - nameNanos ? Long.MAX_VALUE : now + nameNanos;
      extendEngineGameDeadline(transaction.deadlineNanos, nameDeadline);
    }
    // A retained, loaded process can be selected again long after its startup budget expired.
    // Give that name recheck its own bounded wait; initial-load waiters still share one budget.
    EngineStartupProgress progress =
        engine.isLoaded() ? null : engine.startupProgress(expectedIncarnation, timeoutMillis);
    long nameRecheckNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (true) {
      if (transaction != null
          && (!isCurrentEngineGameTransaction(transaction)
              || !engine.isCurrentStartupEngineIncarnation(expectedIncarnation))) {
        return false;
      }
      afterPkEngineReadinessProbeForTest(transaction, engine, expectedIncarnation);
      if (transaction != null
          && (!isCurrentEngineGameTransaction(transaction)
              || !engine.isCurrentStartupEngineIncarnation(expectedIncarnation))) {
        return false;
      }
      if (!engine.isCurrentEngineIncarnation(expectedIncarnation)
          || !engine.isStarted() || engine.isDownWithError || engine.isNormalEnd) {
        return false;
      }
      if (engine.isReadyForBoard(expectedIncarnation)) {
        return true;
      }
      long remaining =
          progress != null
              ? progress.remainingNanos(System.nanoTime())
              : Math.max(0L, nameRecheckNanos - (System.nanoTime() - now));
      if (remaining == 0L) {
        engine.recordStartupFailure(
            expectedIncarnation,
            "startup-timeout",
            "Engine name recognition did not complete before the startup deadline");
        if (transaction != null && isCurrentEngineGameTransaction(transaction)) {
          logEngineGameStartRefused("name-recognition-timeout");
          failEngineGameTransaction(
              transaction,
              new IllegalStateException(
                  "Engine-game participant name recognition timed out"));
        }
        return false;
      }
      long remainingMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
      try {
        Thread.sleep(Math.min(100L, remainingMillis));
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }

  void afterPkEngineReadinessProbeForTest(
      EngineGameOwnerTransaction transaction, Leelaz engine, Object expectedIncarnation) {}

  PkEngineSynchronization synchronizePkEngineWhenReadyForTest(
      EngineGameOwnerTransaction transaction,
      Leelaz engine,
      Object expectedIncarnation,
      Runnable synchronization,
      Runnable lifecycleClose) {
    PkEngineSynchronization completion = new PkEngineSynchronization();
    synchronizePkEngineWhenReady(
        transaction,
        engine,
        expectedIncarnation,
        synchronization,
        lifecycleClose,
        completion);
    return completion;
  }

  PkEngineSynchronization startEngineForPkSynchronizationForTest(
      EngineGameOwnerTransaction transaction, int index, Leelaz expectedEngine) {
    return startEngineForPkSynchronization(transaction, index, expectedEngine);
  }

  protected void showEngineSynchronizationFailure(Leelaz engine, Throwable failure) {
    if (!EngineFollowController.presentPositionRestoreFailure(failure)) {
      showEngineSynchronizationFailure(engine, engineSwitchFailureDetail(failure));
    }
  }

  protected long engineSynchronizationTimeoutMillis(Leelaz engine) {
    return engine.engineStartupSynchronizationTimeoutMillis();
  }

  protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {
    if (java.awt.GraphicsEnvironment.isHeadless()) {
      return;
    }
    String message = detail != null && !detail.isBlank() ? detail : engineFailedText();
    if (engine == null) {
      if (SwingUtilities.isEventDispatchThread()) {
        Utils.showMsg(message);
      } else {
        SwingUtilities.invokeLater(() -> Utils.showMsg(message));
      }
      return;
    }
    try {
      if (SwingUtilities.isEventDispatchThread()) {
        engine.showStartupFailureDiagnostic(message);
      } else {
        SwingUtilities.invokeLater(() -> engine.showStartupFailureDiagnostic(message));
      }
    } catch (RuntimeException | Error presentationFailure) {
      presentationFailure.printStackTrace();
    }
  }

  private EngineLifecycleReservations reservePreparedEngineSwitch(
      Leelaz current, Leelaz target, PreparedEngineSwitch preparedSwitch) {
    if (preparedSwitch == null) {
      return reserveEngineLifecycle(current, target, null);
    }
    return reserveEngineLifecycle(preparedSwitch.lifecycleRestore);
  }

  private EngineLifecycleReservations reserveEngineLifecycle(PreparedLifecycleRestore restore) {
    return reserveEngineLifecycle(restore.previousEngine, restore.targetEngine, restore.owner());
  }

  private EngineLifecycleReservations reserveEngineLifecycle(
      Leelaz current, Leelaz target, Object owner) {
    Leelaz.ExclusiveGtpLifecycleReservation targetReservation = null;
    if (target != null && target != current) {
      targetReservation =
          owner == null
              ? target.beginExclusiveGtpLifecycleReservation()
              : target.beginExclusiveGtpLifecycleReservation(owner);
      if (targetReservation == null) {
        return null;
      }
    }
    Leelaz.ExclusiveGtpLifecycleReservation currentReservation;
    try {
      currentReservation =
          current == null
              ? null
              : owner == null
                  ? current.beginExclusiveGtpLifecycleReservation()
                  : current.beginExclusiveGtpLifecycleReservation(owner);
    } catch (RuntimeException | Error failure) {
      if (targetReservation != null) {
        try {
          targetReservation.close();
        } catch (RuntimeException | Error cleanupFailure) {
          if (cleanupFailure != failure) {
            failure.addSuppressed(cleanupFailure);
          }
        }
      }
      throw failure;
    }
    if (current != null && currentReservation == null) {
      if (targetReservation != null) targetReservation.close();
      return null;
    }
    return new EngineLifecycleReservations(currentReservation, targetReservation);
  }


  private static final class PreparedLifecycleRestore {
    private final Leelaz previousEngine;
    private final Leelaz targetEngine;
    private final Leelaz mirrorEngine;
    private final Object owner;
    private final Leelaz.ExactSnapshotRestoreAdmission admission;
    private final Optional<ExactSnapshotEngineRestore.PreparedRestore> exactRestore;
    private final ArrayList<Movelist> rootMoves;
    private final Double rootKomi;
    private final boolean resumePonder;
    private final AtomicBoolean rootReplayExecuted = new AtomicBoolean(false);
    private volatile long engineSwitchUiToken;
    private volatile int engineSwitchUiIndex = -1;
    private volatile boolean engineSwitchUiMain;
    private volatile boolean engineSwitchUiCompletionAtLifecycleFence;
    private volatile EngineSwitchTransaction engineSwitchTransaction;
    private volatile boolean engineSynchronizationReady;
    private volatile boolean targetConfirmed;
    private volatile Object awaitedTarget;
    private volatile Object awaitedMirror;
    private List<Leelaz> switchCatalog;
    private InitialEngineStartupSynchronization initialStartupSynchronization;

    private PreparedLifecycleRestore(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        Object owner,
        Leelaz.ExactSnapshotRestoreAdmission admission,
        Optional<ExactSnapshotEngineRestore.PreparedRestore> exactRestore,
        ArrayList<Movelist> rootMoves,
        Double rootKomi,
        boolean resumePonder) {
      this.previousEngine = previousEngine;
      this.targetEngine = targetEngine;
      this.mirrorEngine = mirrorEngine;
      this.owner = owner;
      this.admission = admission;
      this.exactRestore = exactRestore;
      this.rootMoves = Movelist.copyList(rootMoves);
      this.rootKomi = rootKomi;
      this.resumePonder = resumePonder;
    }

    private static PreparedLifecycleRestore capture(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        BoardHistoryNode historyTarget,
        Double komi,
        ArrayList<Movelist> rootMoves,
        boolean resumePonder) {
      return capture(
          previousEngine,
          targetEngine,
          mirrorEngine,
          historyTarget,
          komi,
          rootMoves,
          resumePonder,
          null);
    }

    private static PreparedLifecycleRestore capture(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        Object owner,
        BoardHistoryNode historyTarget,
        Double komi,
        ArrayList<Movelist> rootMoves,
        boolean resumePonder) {
      if (owner == null) {
        throw new IllegalArgumentException("owner");
      }
      return capture(
          previousEngine,
          targetEngine,
          mirrorEngine,
          historyTarget,
          komi,
          rootMoves,
          resumePonder,
          owner);
    }

    private static PreparedLifecycleRestore capture(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        BoardHistoryNode historyTarget,
        Double komi,
        ArrayList<Movelist> rootMoves,
        boolean resumePonder,
        Object retainedLifecycleOwner) {
      if (targetEngine == null) {
        throw new IllegalArgumentException("targetEngine");
      }
      Object owner = retainedLifecycleOwner == null ? new Object() : retainedLifecycleOwner;
      Leelaz.ExactSnapshotRestoreAdmission admission =
          targetEngine.captureExactSnapshotRestoreAdmission(
              Leelaz.ExactSnapshotRestoreOwner.LIFECYCLE, owner, mirrorEngine);
      Optional<ExactSnapshotEngineRestore.PreparedRestore> exactRestore = Optional.empty();
      if (historyTarget != null) {
        exactRestore = ExactSnapshotEngineRestore.prepare(admission, historyTarget);
      }
      return new PreparedLifecycleRestore(
          previousEngine,
          targetEngine,
          mirrorEngine,
          owner,
          admission,
          exactRestore,
          rootMoves,
          komi,
          resumePonder);
    }

    private Object owner() {
      return owner;
    }

    private void executeRootReplay(Board board, boolean loadEngine, boolean isEngineGame) {
      if (!rootReplayExecuted.compareAndSet(false, true)) {
        throw new IllegalStateException("Lifecycle root replay has already been executed");
      }
      targetEngine.requireExactSnapshotRestoreAdmission(admission);
      if (mirrorEngine != null) {
        mirrorEngine.requireExactSnapshotRestoreAdmission(admission);
      }
      Runnable replay =
          () ->
              board.resendMoveToEngineFromRoot(
                  targetEngine, mirrorEngine, loadEngine, isEngineGame, rootMoves, rootKomi);
      targetEngine.withExactSnapshotRestoreAdmission(
          admission,
          () -> {
            if (mirrorEngine == null) {
              replay.run();
            } else {
              mirrorEngine.withExactSnapshotRestoreAdmission(admission, replay);
            }
          });
    }

    private void confirmBoardSynchronization(
        Runnable onSuccess, java.util.function.BiConsumer<Leelaz, String> onFailure) {
      if (initialStartupSynchronization != null) {
        initialStartupSynchronization.confirmSwitchBoardSynchronization(onSuccess, onFailure);
        return;
      }
      confirmCapturedBoardSynchronization(onSuccess, onFailure);
    }

    private void confirmCapturedBoardSynchronization(
        Runnable onSuccess, java.util.function.BiConsumer<Leelaz, String> onFailure) {
      targetConfirmed = false;
      confirmBoardSynchronizationOnce(
          targetEngine,
          () -> {
            if (mirrorEngine == null) {
              onSuccess.run();
              return;
            }
            targetConfirmed = true;
            confirmBoardSynchronizationOnce(
                mirrorEngine,
                onSuccess,
                onFailure,
                "board synchronization mirror fence failed to start");
          },
          onFailure,
          "board synchronization target fence failed to start");
    }

    /**
     * Before the board is sent, as an automatic restart can take an engine right after that, and
     * again for each new process that is asked. Only on the one that the change began with. A board
     * that changes meanwhile gets another.
     */
    private void awaitCurrentProcesses() {
      awaitedTarget = targetEngine.captureEngineIncarnationFence();
      awaitedMirror = mirrorEngine == null ? null : mirrorEngine.captureEngineIncarnationFence();
      // If this one fails, the engine before takes its place.
      EngineSwitchTransaction transaction = engineSwitchTransaction;
      if (transaction != null) transaction.targetEngineIncarnation = awaitedTarget;
    }

    /** The one with the board that the engines were asked for last. */
    private PreparedLifecycleRestore latest() {
      InitialEngineStartupSynchronization start = initialStartupSynchronization;
      return start == null ? this : start.pendingRoute;
    }

    private boolean hasAnotherProcess() {
      Leelaz mirror = latest().mirrorEngine;
      return (awaitedTarget != null
              && targetEngine.captureEngineIncarnationFence() != awaitedTarget)
          || (mirror != null
              && awaitedMirror != null
              && mirror.captureEngineIncarnationFence() != awaitedMirror);
    }

    private Leelaz engineInAutomaticRestart() {
      if (targetEngine.isBeingRestartedAutomatically()) return targetEngine;
      Leelaz mirror = latest().mirrorEngine;
      return mirror != null && mirror.isBeingRestartedAutomatically() ? mirror : null;
    }

    private static void confirmBoardSynchronizationOnce(
        Leelaz engine,
        Runnable onSuccess,
        java.util.function.BiConsumer<Leelaz, String> onFailure,
        String setupFailureFallback) {
      AtomicBoolean completionClaimed = new AtomicBoolean(false);
      try {
        confirmBoardSynchronization(
            engine,
            () -> {
              if (completionClaimed.compareAndSet(false, true)) {
                onSuccess.run();
              }
            },
            (failedEngine, detail) -> {
              if (completionClaimed.compareAndSet(false, true)) {
                onFailure.accept(failedEngine, detail);
              }
            });
      } catch (RuntimeException | Error failure) {
        if (!completionClaimed.compareAndSet(false, true)) {
          throw failure;
        }
        onFailure.accept(engine, Leelaz.safeFailureDetail(failure, setupFailureFallback));
      }
    }

    private static void confirmBoardSynchronization(
        Leelaz engine,
        Runnable onSuccess,
        java.util.function.BiConsumer<Leelaz, String> onFailure) {
      if (!engine.isStarted() || !engine.isLoaded()) {
        onFailure.accept(engine, "engine was unavailable before board synchronization");
        return;
      }
      engine.withCurrentRestartBootstrapReceipt(
          () ->
              engine.confirmBoardSynchronization(
                  onSuccess,
                  detail ->
                      onFailure.accept(
                          Leelaz.BOARD_NO_LONGER_AWAITED.equals(detail) ? null : engine, detail)))
          .run();
    }

    private Lizzie.PreparedEngineReadyPublication prepareAfterRestore(
        boolean isEngineGame, boolean deferPdaPresentation) {
      long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(targetEngine);
      return Lizzie.prepareInitializeAfterVersionCheck(
          isEngineGame,
          targetEngine,
          false,
          primaryGeneration,
          deferPdaPresentation);
    }

    private void initializeAfterExplicitRestart(boolean resumePonder) {
      targetEngine.withCurrentRestartBootstrapReceipt(
          () -> targetEngine.initializeAfterExplicitRestartBoardSynchronization(resumePonder)).run();
    }

    private void resumePonderAfterSuccessfulSynchronization(boolean primarySwitch) {
      if (!primarySwitch) {
        Leelaz primary = mirrorEngine;
        if (primary != null) {
          primary.ponderAfterComparisonRestartIfAnalysisControlAllows(targetEngine);
        }
        return;
      }
      if (resumePonder
          && targetEngine != null
          && targetEngine.isStarted()
          && targetEngine.isLoaded()
          && !targetEngine.isCheckingName) {
        targetEngine.withCurrentRestartBootstrapReceipt(() -> {
          targetEngine.ponder();
          targetEngine.setResponseUpToDate();
        }).run();
      }
    }
  }

  protected static final class PreparedEngineSwitch {
    private final Leelaz targetEngine;
    private final Leelaz previousEngine;
    private final Optional<ExactSnapshotEngineRestore.PreparedRestore> exactRestore;
    private final PreparedLifecycleRestore lifecycleRestore;
    private final boolean explicitRestart;
    private final boolean foregroundActivation;
    private final InitialEngineStartupSynchronization initialStartupSynchronization;
    private long engineSwitchUiToken;
    private EngineSwitchTransaction engineSwitchTransaction;

    private PreparedEngineSwitch(
        Leelaz targetEngine,
        Leelaz previousEngine,
        PreparedLifecycleRestore lifecycleRestore,
        InitialEngineStartupSynchronization initialStartupSynchronization,
        boolean explicitRestart,
        boolean foregroundActivation) {
      this.targetEngine = targetEngine;
      this.previousEngine = previousEngine;
      this.exactRestore = lifecycleRestore.exactRestore;
      this.lifecycleRestore = lifecycleRestore;
      this.initialStartupSynchronization = initialStartupSynchronization;
      lifecycleRestore.initialStartupSynchronization = initialStartupSynchronization;
      this.explicitRestart = explicitRestart;
      this.foregroundActivation = foregroundActivation;
    }
  }

  private static final class EngineLifecycleReservations implements AutoCloseable {
    private Leelaz.ExclusiveGtpLifecycleReservation current;
    private Leelaz.ExclusiveGtpLifecycleReservation target;

    private EngineLifecycleReservations(
        Leelaz.ExclusiveGtpLifecycleReservation current,
        Leelaz.ExclusiveGtpLifecycleReservation target) {
      this.current = current;
      this.target = target;
    }


    @Override
    public void close() {
      Leelaz.ExclusiveGtpLifecycleReservation targetToClose;
      Leelaz.ExclusiveGtpLifecycleReservation currentToClose;
      synchronized (this) {
        targetToClose = target;
        currentToClose = current;
        target = null;
        current = null;
      }
      Throwable failure = null;
      if (targetToClose != null) {
        failure = runLifecycleCleanupStep(failure, targetToClose::close);
      }
      if (currentToClose != null) {
        failure = runLifecycleCleanupStep(failure, currentToClose::close);
      }
      rethrowLifecycleCleanupFailure(failure);
    }
  }

  static final class PkEngineSynchronization {
    private final CountDownLatch completed = new CountDownLatch(1);
    private volatile boolean successful;
    private volatile Object successfulIncarnation;

    private void markSuccessful(Object incarnation) {
      successfulIncarnation = incarnation;
      successful = true;
    }

    private Object successfulIncarnation() {
      return successfulIncarnation;
    }

    private void complete() {
      completed.countDown();
    }

    private void fail() {
      complete();
    }

    boolean hasFailed() {
      return isComplete() && !successful;
    }

    boolean isComplete() {
      return completed.getCount() == 0;
    }

    boolean await() {
      boolean interrupted = false;
      while (true) {
        try {
          completed.await();
          break;
        } catch (InterruptedException ignored) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      return successful;
    }

    boolean awaitUntil(long deadlineNanos) {
      return awaitUntil(deadlineNanos, () -> true);
    }

    boolean awaitUntil(long deadlineNanos, BooleanSupplier keepWaiting) {
      return awaitUntil(() -> deadlineNanos, keepWaiting);
    }

    boolean awaitUntil(LongSupplier deadlineNanos, BooleanSupplier keepWaiting) {
      boolean interrupted = false;
      try {
        while (completed.getCount() != 0L) {
          if (keepWaiting == null || !keepWaiting.getAsBoolean()) {
            return false;
          }
          long remaining = deadlineNanos.getAsLong() - System.nanoTime();
          if (remaining <= 0L) {
            return false;
          }
          try {
            completed.await(
                Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25L)), TimeUnit.NANOSECONDS);
          } catch (InterruptedException waitInterrupted) {
            interrupted = true;
            return false;
          }
        }
        return successful;
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  private static final class InitialStartupReservationException extends IllegalStateException {
    private InitialStartupReservationException(String message) {
      super(message);
    }
  }

  /**
   * Owner-scoped 初始引擎同步准入. One instance is created at capture, shared by the captured target and
   * mirror, and stays active across the frozen route, catch-up routes and final handoff. It is not
   * {@link Leelaz.ExactSnapshotRestoreAdmission}.
   */
  static final class InitialEngineSyncAdmission {
    private final AtomicBoolean active = new AtomicBoolean(false);

    boolean isActive() {
      return active.get();
    }

    void activate() {
      active.set(true);
    }

    void deactivate() {
      active.set(false);
    }
  }

  /**
   * Ordinary live-board forwarding submitted by Board. The startup owner decides whether the action
   * runs; Leelaz still enforces enqueue races on the command queue.
   *
   * <p>History-overwrite plans capture occupancy at mutation time. If the startup owner already
   * occupied the engine then, the action stays suppressed even after handoff.
   */
  public static final class OrdinaryLiveBoardForwardingIntent {
    private final Supplier<Boolean> action;
    private final boolean occupiedAtMutation;

    private OrdinaryLiveBoardForwardingIntent(
        Supplier<Boolean> action, boolean occupiedAtMutation) {
      this.action = action;
      this.occupiedAtMutation = occupiedAtMutation;
    }

    public static OrdinaryLiveBoardForwardingIntent of(Supplier<Boolean> action) {
      return capturedAtMutation(false, action);
    }

    public static OrdinaryLiveBoardForwardingIntent capturedAtMutation(
        boolean occupiedAtMutation, Supplier<Boolean> action) {
      if (action == null) {
        throw new IllegalArgumentException("action");
      }
      return new OrdinaryLiveBoardForwardingIntent(action, occupiedAtMutation);
    }

    boolean occupiedAtMutation() {
      return occupiedAtMutation;
    }

    boolean execute() {
      return Boolean.TRUE.equals(action.get());
    }
  }

  /**
   * Engine lifecycle board restore barrier (Issue #223) and the sole owner of 初始引擎同步准入.
   *
   * <p>Owns one lifecycle owner identity, the shared startup admission, owner-local previous/target
   * reservations, captured target/mirror gates and immutable restore routes. Navigation remains
   * available while ordinary live-board updates are suppressed on the captured targets. Each
   * completed route releases its reservations before comparing a new Board frame and, when stale,
   * captures and reserves a new catch-up route under the same owner and admission.
   */
  static final class InitialEngineStartupSynchronization implements AutoCloseable {
    private final Leelaz previousEngine;
    private final Leelaz targetEngine;
    private volatile Leelaz mirrorEngine;

    /** A restart of the user, which goes without the other engine if that one is off. */
    private boolean goesOnWithoutEndedMirror;

    /** The user was asked in this round, and is not asked again. */
    private boolean wereRulesDeclined;

    private final Board board;
    private Leelaz rulesPrimaryEngine;
    private Leelaz rulesMirrorEngine;
    private long rulesPrimaryGeneration;
    private final boolean resumePonder;
    private final Object lifecycleOwner;
    private Leelaz.LifecycleCompletionClaim completionClaim;
    private EngineLifecycleReservations reservations;
    private PreparedLifecycleRestore pendingRoute;
    /** The board that the current route sends. Every round captures it anew. */
    private BoardFrame capturedFrame;

    /**
     * The board the running mirror was left with when these barriers began to hold back its moves.
     * No round changes it: a round that sends nothing brings the mirror no nearer to the board.
     */
    private BoardFrame mirrorFrame;

    /** The board that the previous secondary had when the target took its place. */
    private BoardFrame previousSecondaryFrame;

    private boolean previousSecondaryRestored;

    private boolean stable;

    /** A round, or a restore that an earlier start still owes, may have moved it from that frame. */
    private boolean mirrorMayDiffer;

    private boolean engineGameInitialization;
    private EngineGameOwnerTransaction engineGameTransaction;
    private final AtomicBoolean barriersEnded = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CountDownLatch closeSettled = new CountDownLatch(1);
    private volatile Thread closeOwner;
    private volatile Throwable closeFailure;
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final InitialEngineSyncAdmission admission = new InitialEngineSyncAdmission();

    /** Runs once, when this start has ended. Set before the start begins. */
    private Runnable afterClose;

    /** Test seam: runs outside the board lock before each restore route execution. */
    Runnable beforeRestore;

    /** Test seam: runs outside the board lock immediately before each reservation release. */
    Runnable beforeReservationRelease;

    /** Test seam: runs outside the board lock immediately after each reservation release. */
    Runnable afterReservationRelease;

    private InitialEngineStartupSynchronization(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        Board board,
        boolean resumePonder,
        Object retainedLifecycleOwner) {
      this.previousEngine = previousEngine;
      this.targetEngine = targetEngine;
      this.mirrorEngine = mirrorEngine == targetEngine ? null : mirrorEngine;
      chooseRulesEngines();
      this.board = board;
      this.resumePonder = resumePonder;
      this.lifecycleOwner = retainedLifecycleOwner == null ? new Object() : retainedLifecycleOwner;
    }

    private void chooseRulesEngines() {
      boolean secondaryLifecycle =
          this.mirrorEngine != null
              && this.mirrorEngine == Lizzie.leelaz
              && this.targetEngine != Lizzie.leelaz;
      this.rulesPrimaryEngine = secondaryLifecycle ? this.mirrorEngine : this.targetEngine;
      this.rulesMirrorEngine = secondaryLifecycle ? this.targetEngine : this.mirrorEngine;
      this.rulesPrimaryGeneration =
          Lizzie.capturePrimaryEngineGeneration(this.rulesPrimaryEngine);
    }

    static InitialEngineStartupSynchronization capture(
        Leelaz targetEngine, Board board, boolean emptyBoardTakesEngineSize) {
      return capture(null, targetEngine, null, board, emptyBoardTakesEngineSize, false);
    }

    /**
     * Captures target, mirror, immutable route, Board frame, lifecycle reservations and ordinary
     * update gates before the first external lifecycle side effect.
     *
     * @param emptyBoardTakesEngineSize whether the caller gives a board that takes one the
     *     size of the target engine, so that what is on it now will not have to be restored
     */
    static InitialEngineStartupSynchronization capture(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        Board board,
        boolean emptyBoardTakesEngineSize,
        boolean resumePonder) {
      if (targetEngine == null) {
        throw new IllegalArgumentException("targetEngine");
      }
      if (board == null) {
        throw new IllegalArgumentException("board");
      }
      InitialEngineStartupSynchronization coordination =
          new InitialEngineStartupSynchronization(
              previousEngine, targetEngine, mirrorEngine, board, resumePonder, null);
      try {
        coordination.beginSynchronizationBarriers();
        coordination.acquireReservation();
        synchronized (board) {
          boolean losesItsSize =
              emptyBoardTakesEngineSize
                  && board.takesEngineSize()
                  && (targetEngine.oriWidth != Board.boardWidth
                      || targetEngine.oriHeight != Board.boardHeight);
          coordination.pendingRoute = coordination.captureRoute(losesItsSize);
          coordination.capturedFrame = BoardFrame.capture(board);
        }
        return coordination;
      } catch (RuntimeException | Error failure) {
        try {
          coordination.close();
        } catch (RuntimeException | Error cleanupFailure) {
          failure.addSuppressed(cleanupFailure);
        }
        throw failure;
      }
    }

    static InitialEngineStartupSynchronization captureRollback(
        Leelaz targetEngine, Board board, boolean resumePonder, Object retainedLifecycleOwner) {
      if (targetEngine == null) {
        throw new IllegalArgumentException("targetEngine");
      }
      if (board == null) {
        throw new IllegalArgumentException("board");
      }
      InitialEngineStartupSynchronization coordination =
          new InitialEngineStartupSynchronization(
              null, targetEngine, null, board, resumePonder, retainedLifecycleOwner);
      try {
        coordination.beginSynchronizationBarriers();
        coordination.acquireReservation();
        synchronized (board) {
          coordination.pendingRoute = coordination.captureRoute(false);
          coordination.capturedFrame = BoardFrame.capture(board);
        }
        return coordination;
      } catch (RuntimeException | Error failure) {
        try {
          coordination.close();
        } catch (RuntimeException | Error cleanupFailure) {
          failure.addSuppressed(cleanupFailure);
        }
        throw failure;
      }
    }

    static InitialEngineStartupSynchronization capturePrepared(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        Board board,
        boolean forceRootReplay,
        boolean resumePonder) {
      return capturePrepared(
          previousEngine, targetEngine, mirrorEngine, board, forceRootReplay, resumePonder, null);
    }

    static InitialEngineStartupSynchronization capturePrepared(
        Leelaz previousEngine,
        Leelaz targetEngine,
        Leelaz mirrorEngine,
        Board board,
        boolean forceRootReplay,
        boolean resumePonder,
        Object retainedLifecycleOwner) {
      if (targetEngine == null) {
        throw new IllegalArgumentException("targetEngine");
      }
      if (board == null) {
        throw new IllegalArgumentException("board");
      }
      InitialEngineStartupSynchronization coordination =
          new InitialEngineStartupSynchronization(
              previousEngine,
              targetEngine,
              mirrorEngine,
              board,
              resumePonder,
              retainedLifecycleOwner);
      try {
        coordination.beginSynchronizationBarriers();
        synchronized (board) {
          coordination.pendingRoute = coordination.captureRoute(forceRootReplay);
          coordination.capturedFrame = BoardFrame.capture(board);
        }
        return coordination;
      } catch (RuntimeException | Error failure) {
        try {
          coordination.close();
        } catch (RuntimeException | Error cleanupFailure) {
          failure.addSuppressed(cleanupFailure);
        }
        throw failure;
      }
    }

    /** Executes the restore rounds and, on a stable restore point, marks the engine ready once. */
    void run() {
      runUntilStable();
      initializeAfterRestore();
    }

    /** Executes immutable restore and catch-up rounds without publishing engine readiness. */
    private void runUntilStable() {
      runUntilStable(false);
    }

    private void runUntilStable(boolean engineGameInitialization) {
      this.engineGameInitialization = engineGameInitialization;
      while (!stable) {
        if (beforeRestore != null) {
          beforeRestore.run();
        }
        boolean boardSent = false;
        wereRulesDeclined = false;
        if (!leaveOutEndedMirror(0L)) {
          try {
            boardSent = engineGameInitialization || synchronizeCapturedSessionRules();
            if (boardSent) {
              executePendingRoute(engineGameInitialization);
            }
          } catch (RuntimeException failure) {
            // A failed write can be the first sign that its process ends.
            if (wereRulesDeclined || !leaveOutEndedMirror(200L)) {
              throw failure;
            }
            boardSent = false;
          }
        }
        if (beforeReservationRelease != null) {
          beforeReservationRelease.run();
        }
        releaseReservation();
        if (afterReservationRelease != null) {
          afterReservationRelease.run();
        }
        synchronized (board) {
          BoardFrame currentFrame = BoardFrame.capture(board);
          if (boardSent && capturedFrame.matches(currentFrame)) {
            endSynchronizationBarriers();
            stable = true;
          } else {
            capturedFrame = currentFrame;
            pendingRoute = captureRoute(false);
          }
        }
        if (!stable) {
          acquireReservation();
        }
      }
    }

    /**
     * An engine that ends meanwhile is as good as one that was off before the restart: from here on
     * there is only the target. True if the board has to be captured anew for that.
     */
    private boolean leaveOutEndedMirror(long millisToEnd) {
      Leelaz mirror = mirrorEngine;
      if (!goesOnWithoutEndedMirror || mirror == null || !mirror.hasEndedWithin(millisToEnd)) {
        return false;
      }
      mirrorEngine = null;
      chooseRulesEngines();
      mirror.endInitialEngineSyncAdmission(admission);
      mirror.detachInitialEngineSyncAdmission(admission);
      return true;
    }

    private synchronized void bindEngineGameTransaction(EngineGameOwnerTransaction transaction) {
      if (transaction == null) {
        return;
      }
      if (engineGameTransaction != null && engineGameTransaction != transaction) {
        throw new IllegalStateException(
            "Engine lifecycle synchronization already belongs to another game transaction");
      }
      engineGameTransaction = transaction;
    }

    private boolean runUntilStableForBoundEngineGame() {
      EngineGameOwnerTransaction transaction = engineGameTransaction;
      if (transaction == null) {
        runUntilStable(true);
        return true;
      }
      return runEngineGameIoStep(transaction, () -> runUntilStable(true));
    }

    private void executePendingRoute(boolean engineGameInitialization) {
      mirrorMayDiffer = true;
      reconcileCapturedBoardSize();
      PreparedLifecycleRestore route = pendingRoute;
      if (route.exactRestore.isPresent()) {
        if (engineGameInitialization) {
          board.resendMoveToEngine(targetEngine, false, route.exactRestore.orElseThrow(), true);
        } else {
          board.resendMoveToEngine(targetEngine, false, route.exactRestore.orElseThrow());
        }
      } else {
        route.executeRootReplay(board, false, engineGameInitialization);
      }
    }

    private boolean synchronizeCapturedSessionRules() {
      if (rulesPrimaryGeneration < 0L) {
        rulesPrimaryGeneration = Lizzie.capturePrimaryEngineGeneration(rulesPrimaryEngine);
      }
      BoardHistoryList.SessionRulesTarget target = capturedFrame.sessionRulesTarget;
      BoardHistoryList history = board.getHistory();
      if (history != null
          && history.permitsAnalysisWithCurrentRules(
              target, rulesPrimaryEngine, rulesPrimaryGeneration, rulesMirrorEngine)) {
        return true;
      }
      if (target.kind() == BoardHistoryList.SessionRulesKind.VALID
          && (!awaitCapturedRulesCapability(targetEngine)
              || (mirrorEngine != null && !awaitCapturedRulesCapability(mirrorEngine)))) {
        return false;
      }
      PreparedLifecycleRestore route = pendingRoute;
      SessionRulesSynchronizer.Result targetResult =
          SessionRulesSynchronizer.synchronize(target, targetEngine, route.admission);
      if (!targetResult.satisfied()) {
        if (!capturedRulesFrameIsCurrent()) {
          return false;
        }
        if (acceptsCurrentRules(target, targetResult)) {
          return true;
        }
        return retireStaleRulesRoundOrThrow(
            "Engine lifecycle rules synchronization failed: " + targetResult.failure());
      }
      if (mirrorEngine != null) {
        SessionRulesSynchronizer.Result mirrorResult =
            SessionRulesSynchronizer.synchronize(target, mirrorEngine, route.admission);
        if (!mirrorResult.satisfied()) {
          if (!capturedRulesFrameIsCurrent()) {
            return false;
          }
          boolean hasEnded = goesOnWithoutEndedMirror && mirrorEngine.hasEndedWithin(200L);
          if (!hasEnded && acceptsCurrentRules(target, mirrorResult)) {
            return true;
          }
          return retireStaleRulesRoundOrThrow(
              "Engine lifecycle mirror rules synchronization failed: " + mirrorResult.failure());
        }
      }
      return true;
    }

    private boolean acceptsCurrentRules(
        BoardHistoryList.SessionRulesTarget target, SessionRulesSynchronizer.Result result) {
      if (Lizzie.frame == null) return false;
      boolean accepts =
          Lizzie.frame.requestLifecycleRulesOverride(
              target, rulesPrimaryEngine, rulesPrimaryGeneration, rulesMirrorEngine, result);
      wereRulesDeclined = !accepts;
      return accepts;
    }

    private boolean awaitCapturedRulesCapability(Leelaz engine) {
      long deadline =
          System.nanoTime()
              + TimeUnit.MILLISECONDS.toNanos(
                  Math.max(1L, engine.engineStartupSynchronizationTimeoutMillis()));
      while (!engine.isRulesCapabilityDiscoveryComplete()) {
        if (!capturedRulesFrameIsCurrent()) {
          return false;
        }
        if (!engine.isStarted() || engine.isDownWithError || engine.isNormalEnd) {
          return retireStaleRulesRoundOrThrow("Engine rules capability discovery failed");
        }
        if (System.nanoTime() >= deadline) {
          return retireStaleRulesRoundOrThrow("Engine rules capability discovery timed out");
        }
        try {
          Thread.sleep(50L);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return retireStaleRulesRoundOrThrow(
              "Engine rules capability discovery interrupted", interrupted);
        }
      }
      return true;
    }

    private boolean retireStaleRulesRoundOrThrow(String message) {
      synchronized (board) {
        if (!capturedFrame.matches(BoardFrame.capture(board))) {
          return false;
        }
        throw new IllegalStateException(message);
      }
    }

    private boolean retireStaleRulesRoundOrThrow(String message, Throwable cause) {
      synchronized (board) {
        if (!capturedFrame.matches(BoardFrame.capture(board))) {
          return false;
        }
        throw new IllegalStateException(message, cause);
      }
    }

    private boolean capturedRulesFrameIsCurrent() {
      synchronized (board) {
        return capturedFrame.matches(BoardFrame.capture(board));
      }
    }

    private void reconcileCapturedBoardSize() {
      reconcileCapturedBoardSize(targetEngine);
      if (mirrorEngine != null) {
        reconcileCapturedBoardSize(mirrorEngine);
      }
    }

    private void reconcileCapturedBoardSize(Leelaz engine) {
      int frameWidth = capturedFrame.boardWidth;
      int frameHeight = capturedFrame.boardHeight;
      if (engine.width == frameWidth && engine.height == frameHeight) {
        return;
      }
      String command =
          frameWidth != frameHeight
              ? "rectangular_boardsize " + frameWidth + " " + frameHeight
              : "boardsize " + frameWidth;
      PreparedLifecycleRestore route = pendingRoute;
      engine.withExactSnapshotRestoreAdmission(
          route.admission,
          () -> {
            engine.sendCapturedRestoreCommand(command);
            engine.width = frameWidth;
            engine.height = frameHeight;
          });
    }

    private PreparedLifecycleRestore captureRoute(boolean forceRootReplay) {
      BoardHistoryList history = board.getHistory();
      BoardHistoryNode historyTarget =
          forceRootReplay || history == null ? null : history.getCurrentHistoryNode();
      Double currentGameKomi =
          history == null || history.getGameInfo() == null ? null : history.getGameInfo().getKomi();
      return PreparedLifecycleRestore.capture(
          previousEngine,
          targetEngine,
          mirrorEngine,
          lifecycleOwner,
          historyTarget,
          currentGameKomi,
          Movelist.copyList(board.getMoveList()),
          resumePonder);
    }

    private void beginSynchronizationBarriers() {
      // A move changes the board and goes to the engine under this lock, so none falls between.
      synchronized (board) {
        admission.activate();
        if (!targetEngine.attachAndBeginInitialEngineSyncAdmission(admission)) {
          throw new InitialStartupReservationException(
              "Engine lifecycle target admission was rejected");
        }
        if (mirrorEngine != null) {
          if (!mirrorEngine.attachAndBeginInitialEngineSyncAdmission(admission)) {
            throw new InitialStartupReservationException(
                "Engine lifecycle mirror admission was rejected");
          }
          mirrorFrame = BoardFrame.capture(board);
          mirrorMayDiffer |= mirrorEngine.awaitsMissedMoves();
          if (previousSecondaryFrame == null) previousSecondaryFrame = mirrorFrame;
        }
      }
    }

    private void beginLifecycleCompletionClaim() {
      Leelaz.LifecycleCompletionClaim claim =
          targetEngine.tryBeginLifecycleCompletion(lifecycleOwner, mirrorEngine);
      if (claim == null) {
        throw new InitialStartupReservationException(
            "Engine lifecycle completion claim was rejected");
      }
      completionClaim = claim;
    }

    private void completePkSynchronizationAfterClaimRelease(PkEngineSynchronization completion) {
      Leelaz.LifecycleCompletionClaim claim = completionClaim;
      if (claim == null) {
        throw new IllegalStateException("Engine lifecycle completion claim is unavailable");
      }
      claim.runAfterEndpointRelease(completion::complete);
    }

    private void runAfterCompletionRelease(Runnable action) {
      Leelaz.LifecycleCompletionClaim claim = completionClaim;
      if (claim == null) {
        throw new IllegalStateException("Engine lifecycle completion claim is unavailable");
      }
      claim.runAfterEndpointRelease(action);
    }

    private void endSynchronizationBarriers() {
      if (barriersEnded.compareAndSet(false, true)) {
        Throwable failure = null;
        failure =
            runLifecycleCleanupStep(
                failure, () -> targetEngine.endInitialEngineSyncAdmission(admission));
        if (mirrorEngine != null) {
          failure =
              runLifecycleCleanupStep(
                  failure, () -> mirrorEngine.endInitialEngineSyncAdmission(admission));
        }
        failure = runLifecycleCleanupStep(failure, admission::deactivate);
        rethrowLifecycleCleanupFailure(failure);
      }
    }

    private void detachSynchronizationAdmission() {
      Throwable failure = null;
      failure =
          runLifecycleCleanupStep(
              failure, () -> targetEngine.detachInitialEngineSyncAdmission(admission));
      if (mirrorEngine != null) {
        failure =
            runLifecycleCleanupStep(
                failure, () -> mirrorEngine.detachInitialEngineSyncAdmission(admission));
      }
      rethrowLifecycleCleanupFailure(failure);
    }

    private void acquireReservation() {
      Leelaz.ExclusiveGtpLifecycleReservation targetReservation = null;
      if (targetEngine != previousEngine) {
        targetReservation = targetEngine.beginExclusiveGtpLifecycleReservation(lifecycleOwner);
        if (targetReservation == null) {
          throw new InitialStartupReservationException(
              "Engine lifecycle target reservation was rejected");
        }
      }
      Leelaz.ExclusiveGtpLifecycleReservation previousReservation;
      try {
        previousReservation =
            previousEngine == null
                ? null
                : previousEngine.beginExclusiveGtpLifecycleReservation(lifecycleOwner);
      } catch (RuntimeException | Error failure) {
        if (targetReservation != null) {
          try {
            targetReservation.close();
          } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
              failure.addSuppressed(cleanupFailure);
            }
          }
        }
        throw failure;
      }
      if (previousEngine != null && previousReservation == null) {
        if (targetReservation != null) {
          targetReservation.close();
        }
        throw new InitialStartupReservationException(
            "Engine lifecycle previous reservation was rejected");
      }
      installReservations(new EngineLifecycleReservations(previousReservation, targetReservation));
    }

    private void installReservations(EngineLifecycleReservations preparedReservations) {
      if (preparedReservations == null) {
        throw new InitialStartupReservationException("Engine lifecycle reservation was rejected");
      }
      boolean accepted = false;
      synchronized (this) {
        if (!closed.get() && reservations == null) {
          reservations = preparedReservations;
          accepted = true;
        }
      }
      if (!accepted) {
        preparedReservations.close();
        throw new InitialStartupReservationException(
            "Engine lifecycle reservation could not be installed");
      }
    }

    private void releaseReservation() {
      EngineLifecycleReservations activeReservations;
      synchronized (this) {
        activeReservations = reservations;
        reservations = null;
      }
      if (activeReservations != null) {
        activeReservations.close();
      }
    }


    private void initializeAfterRestore() {
      if (initialized.compareAndSet(false, true)) {
        targetEngine.withCurrentRestartBootstrapReceipt(
            () -> Lizzie.initializeAfterVersionCheck(false, targetEngine)).run();
      }
    }

    /**
     * Prepares every failure-prone update restore step without publishing READY, then resumes
     * ponder only when the captured update intent requested it. The caller commits READY with the
     * exact group settlement, before the lifecycle endpoint release, and tells of it only after
     * the release. Must be called after {@link #runUntilStable()} has converged.
     */
    private Lizzie.PreparedEngineReadyPublication prepareUpdateRestore() {
      if (!initialized.compareAndSet(false, true)) {
        throw new IllegalStateException("Update engine restore was already initialized");
      }
      long primaryGeneration = Lizzie.capturePrimaryEngineGeneration(targetEngine);
      Lizzie.PreparedEngineReadyPublication readyPublication =
          Lizzie.prepareInitializeAfterVersionCheck(false, targetEngine, false, primaryGeneration);
      if (readyPublication == null) {
        throw new IllegalStateException(
            "Update engine was no longer the current primary during initialization");
      }
      PreparedLifecycleRestore route = pendingRoute;
      if (route != null) {
        route.resumePonderAfterSuccessfulSynchronization(true);
      }
      return readyPublication;
    }

    private void confirmSwitchBoardSynchronization(
        Runnable onSuccess, java.util.function.BiConsumer<Leelaz, String> onFailure) {
      pendingRoute.confirmCapturedBoardSynchronization(
          () -> {
            boolean current;
            synchronized (board) {
              current = capturedFrame.matches(BoardFrame.capture(board));
            }
            if (current) {
              onSuccess.run();
              // The engines have confirmed the board, and the switch has let go of them.
              AwaitedEngineMove.confirmedTheBoard(targetEngine);
              AwaitedEngineMove.confirmedTheBoard(mirrorEngine);
              AwaitedEngineMove.primaryConfirmedTheBoard();
              return;
            }
            // A final-fence callback may run on the reader. Catch-up performs GTP off that thread.
            ForkJoinPool.commonPool()
                .execute(
                    () -> {
                      try {
                        synchronized (board) {
                          stable = false;
                          barriersEnded.set(false);
                          beginSynchronizationBarriers();
                          capturedFrame = BoardFrame.capture(board);
                          pendingRoute = captureRoute(false);
                        }
                        acquireReservation();
                        runUntilStable();
                        confirmSwitchBoardSynchronization(onSuccess, onFailure);
                      } catch (RuntimeException | Error failure) {
                        onFailure.accept(
                            targetEngine,
                            Leelaz.safeFailureDetail(failure, "switch completion catch-up failed"));
                      }
                    });
          },
          (failedEngine, detail) -> {
            onFailure.accept(failedEngine, detail);
            AwaitedEngineMove.primaryDidNotConfirmTheBoard();
          });
    }

    private void completeConfirmedEngineAlignment() {
      if (rulesPrimaryGeneration >= 0L
          && Lizzie.capturePrimaryEngineGeneration(rulesPrimaryEngine) == rulesPrimaryGeneration) {
        completeRestartedEngineAlignment();
      }
    }

    /** A restart selects the same engine anew, which changes its generation. */
    private void completeRestartedEngineAlignment() {
      if (!engineGameInitialization
          && Lizzie.leelaz == rulesPrimaryEngine
          && rulesPrimaryEngine.isStillBeside(rulesMirrorEngine)) {
        board.completeEngineAlignment(
            capturedFrame.root, capturedFrame.current, capturedFrame.contextRevision);
      }
    }

    private void confirmFinalBoardSynchronization(
        Runnable onSuccess, java.util.function.Consumer<String> onFailure) {
      Leelaz.LifecycleCompletionClaim claim = completionClaim;
      if (claim == null) {
        throw new IllegalStateException("Engine lifecycle completion claim is unavailable");
      }
      claim.startBoardSynchronizationAttempt(
          () -> completeFinalBoardSynchronizationAttempt(onSuccess, onFailure),
          detail -> claim.completeFailure(detail, onFailure));
    }

    private void completeFinalBoardSynchronizationAttempt(
        Runnable onSuccess, java.util.function.Consumer<String> onFailure) {
      Leelaz.LifecycleCompletionClaim claim = completionClaim;
      try {
        boolean catchUpRequired;
        synchronized (board) {
          BoardFrame currentFrame = BoardFrame.capture(board);
          catchUpRequired = !capturedFrame.matches(currentFrame);
          if (catchUpRequired) {
            stable = false;
            barriersEnded.set(false);
            beginSynchronizationBarriers();
            capturedFrame = currentFrame;
            pendingRoute = captureRoute(false);
          }
        }
        if (!catchUpRequired) {
          claim.completeSuccess(
              () -> {
                completeConfirmedEngineAlignment();
                onSuccess.run();
              },
              onFailure);
          return;
        }
        acquireReservation();
        EngineGameOwnerTransaction transaction = engineGameTransaction;
        if (transaction == null) {
          runUntilStable(engineGameInitialization);
        } else if (!runEngineGameIoStep(
            transaction, () -> runUntilStable(engineGameInitialization))) {
          claim.completeFailure(
              "engine-game lifecycle completion catch-up lost transaction ownership", onFailure);
          return;
        }
        claim.continueBoardSynchronizationAttempt(
            () -> completeFinalBoardSynchronizationAttempt(onSuccess, onFailure),
            detail -> claim.completeFailure(detail, onFailure));
      } catch (RuntimeException | Error failure) {
        claim.completeFailure(
            Leelaz.safeFailureDetail(failure, "lifecycle completion catch-up failed"), onFailure);
      }
    }

    /** Releases owner resources and ends all captured engine gates. */
    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        closeOwner = Thread.currentThread();
        boolean restorePrimary =
            !barriersEnded.get() && mirrorEngine != null && engineGameTransaction == null;
        // Begins before the barriers end, so the primary answers no request in between.
        if (restorePrimary) mirrorEngine.beginMissedMoveRestore();
        try {
          Throwable failure = null;
          failure = runLifecycleCloseStep(failure, this::releaseReservation);
          failure = runLifecycleCloseStep(failure, this::endSynchronizationBarriers);
          failure = runLifecycleCloseStep(failure, this::detachSynchronizationAdmission);
          Leelaz.LifecycleCompletionClaim claim = completionClaim;
          if (claim != null) {
            failure = runLifecycleCloseStep(failure, claim::abandonBeforeFence);
          }
          if (restorePrimary) runFailedSwitchCleanup(this::restorePairAfterFailedSecondary);
          if (!restorePrimary || owesBoard(false, previousEngine)) {
            runFailedSwitchCleanup(this::restorePreviousSecondary);
          }
          closeFailure = failure;
          if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
          }
          if (failure instanceof Error) {
            throw (Error) failure;
          }
        } finally {
          closeOwner = null;
          closeSettled.countDown();
          if (afterClose != null) afterClose.run();
        }
        return;
      }
      if (closeOwner == Thread.currentThread()) {
        // A cleanup callback may defensively close its owner again. Waiting here would
        // self-deadlock;
        // the outer owned close remains responsible for publishing its eventual outcome.
        return;
      }
      boolean interrupted = false;
      while (true) {
        try {
          closeSettled.await();
          break;
        } catch (InterruptedException interruption) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      Throwable failure = closeFailure;
      if (failure instanceof RuntimeException) {
        throw (RuntimeException) failure;
      }
      if (failure instanceof Error) {
        throw (Error) failure;
      }
    }

    /**
     * The start may also fail after it has brought the board to the pair: the primary has the moves
     * then, but the secondary that is back in use got none since its place was taken.
     */
    private void restorePreviousSecondary() {
      synchronized (board) {
        if (previousSecondaryRestored
            || engineGameTransaction != null
            || previousSecondaryFrame == null
            || (!owesBoard(false, previousEngine)
                && previousSecondaryFrame.matches(BoardFrame.capture(board)))
            || Lizzie.board != board
            || Lizzie.leelaz != mirrorEngine
            || !mirrorEngine.isLoaded()
            || previousEngine == null
            || previousEngine == targetEngine
            || secondaryInUse() != previousEngine) {
          return;
        }
        previousSecondaryRestored = true;
        OwedBoard owed = takeOwedBoard(false, previousEngine);
        mirrorEngine.beginMissedMoveRestore();
        board.resendMoveToSecondary(
            previousEngine,
            confirmed -> {
              if (owed != null && !confirmed) {
                OWED_BOARDS.putIfAbsent(false, owed);
                Lizzie.engineManager.failEnginesWithoutTheirBoard();
              }
              mirrorEngine.endMissedMoveRestoreOfTheOther();
              // The restore ends the search of the secondary, which copies that of the primary.
              mirrorEngine.ponderAfterComparisonRestartIfAnalysisControlAllows(previousEngine);
            });
      }
    }

    /**
     * While a secondary starts, no engine gets a move: the restore brings them to the pair. If the
     * start fails, there is no restore, and the primary would analyze and answer without them, and
     * so would the secondary that is back in use. The one that failed may still run and refuse a
     * position, so it gets none.
     */
    private void restorePairAfterFailedSecondary() {
      boolean handedOver = false;
      boolean missedNothing = false;
      try {
        synchronized (board) {
          missedNothing =
              mirrorFrame == null
                  || (!mirrorMayDiffer && mirrorFrame.matches(BoardFrame.capture(board)));
          if (missedNothing
              || Lizzie.board != board
              || Lizzie.leelaz != mirrorEngine
              || !mirrorEngine.isLoaded()) {
            return;
          }
          Leelaz secondary = secondaryInUse();
          handedOver = true;
          board.resendMoveToEachEngine(
              mirrorEngine,
              secondary == targetEngine || owesBoard(false, secondary) ? null : secondary,
              confirmed -> AwaitedEngineMove.missedMoveRestoreEnded(mirrorEngine, confirmed));
          previousSecondaryRestored = secondary == previousEngine && !owesBoard(false, secondary);
        }
      } finally {
        if (!handedOver) {
          if (missedNothing) mirrorEngine.endMissedMoveRestoreOfTheOther();
          else mirrorEngine.endMissedMoveRestore(false);
          AwaitedEngineMove.boardWasSent(mirrorEngine);
        }
      }
    }

    private static Throwable runLifecycleCloseStep(Throwable firstFailure, Runnable action) {
      try {
        action.run();
      } catch (RuntimeException | Error failure) {
        if (firstFailure == null) {
          return failure;
        }
        suppressEngineStartCleanupFailure(firstFailure, failure);
      }
      return firstFailure;
    }
  }

  /**
   * Immutable identity of the board position the startup restore route was captured for. Captured
   * and compared inside {@code synchronized (Board)} so it is consistent with history navigation.
   */
  static final class BoardFrame {
    private final BoardHistoryNode root;
    private final BoardHistoryNode current;
    private final long contextRevision;
    private final BoardHistoryList.SessionRulesTarget sessionRulesTarget;
    private final boolean blackToPlay;
    private final double komi;
    private final Zobrist zobrist;
    private final int boardWidth;
    private final int boardHeight;
    private final boolean boardEmpty;
    private final boolean changedKomi;

    private BoardFrame(
        BoardHistoryNode root,
        BoardHistoryNode current,
        long contextRevision,
        BoardHistoryList.SessionRulesTarget sessionRulesTarget,
        boolean blackToPlay,
        double komi,
        Zobrist zobrist,
        int boardWidth,
        int boardHeight,
        boolean boardEmpty,
        boolean changedKomi) {
      this.root = root;
      this.current = current;
      this.contextRevision = contextRevision;
      this.sessionRulesTarget = sessionRulesTarget;
      this.blackToPlay = blackToPlay;
      this.komi = komi;
      this.zobrist = zobrist;
      this.boardWidth = boardWidth;
      this.boardHeight = boardHeight;
      this.boardEmpty = boardEmpty;
      this.changedKomi = changedKomi;
    }

    static BoardFrame capture(Board board) {
      BoardHistoryList history = board == null ? null : board.getHistory();
      BoardData data = history == null ? null : history.getData();
      Zobrist zobrist = data == null ? null : data.zobrist;
      return new BoardFrame(
          history == null ? null : history.getStart(),
          history == null ? null : history.getCurrentHistoryNode(),
          board == null ? 0L : board.getContextRevision(),
          history == null ? null : history.captureSessionRules(),
          history != null && history.isBlacksTurn(),
          history == null || history.getGameInfo() == null
              ? Double.NaN
              : history.getGameInfo().getKomi(),
          zobrist == null ? null : zobrist.clone(),
          Board.boardWidth,
          Board.boardHeight,
          history != null && history.getStart() == history.getEnd(),
          history != null && history.getGameInfo() != null && history.getGameInfo().changedKomi);
    }

    int boardWidth() {
      return boardWidth;
    }

    int boardHeight() {
      return boardHeight;
    }

    BoardHistoryList.SessionRulesTarget sessionRulesTarget() {
      return sessionRulesTarget;
    }

    boolean matches(BoardFrame other) {
      return other != null
          && root == other.root
          && current == other.current
          && contextRevision == other.contextRevision
          && sessionRulesTarget == other.sessionRulesTarget
          && blackToPlay == other.blackToPlay
          && Double.compare(komi, other.komi) == 0
          && java.util.Objects.equals(zobrist, other.zobrist)
          && boardWidth == other.boardWidth
          && boardHeight == other.boardHeight
          && boardEmpty == other.boardEmpty
          && changedKomi == other.changedKomi;
    }
  }

  public void changeEngIcoForEndPk() {
    clearFirstSecondEngineCountDown();
    Menu.engineMenu.setEnabled(true);
    EngineGameOwnerTransaction transaction;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      transaction =
          activeEngineGameTransaction != null
              ? activeEngineGameTransaction
              : retiringEngineGameTransaction;
    }
    EngineGamePlan plan = transaction == null ? null : transaction.plan;
    List<Leelaz> catalog = engineList;
    if (plan != null && canUseCatalog(catalog)) {
      int primaryIndex =
          Lizzie.board.getData().blackToPlay ? plan.firstIndex() : plan.secondIndex();
      Leelaz primary = primaryIndex == transaction.blackIndex
          ? transaction.blackEngine : transaction.whiteEngine;
      boolean changed = changePrimarySelection(() -> {
        if (!canUseCatalog(catalog) || !isExactCatalogSlot(this, primaryIndex, primary)) return false;
        endSecondaryRole(primary);
        Lizzie.setPrimaryEngine(primary);
        return true;
      });
      if (!changed) return;
      primary.nameCmd();
    }
    Lizzie.config.notStartPondering = true;
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (canUseCatalog(catalog)) currentEngineNo = Lizzie.leelaz.currentEngineN();
    }
    Menu.engineMenu.setText(
        resourceBundle.getString("EngineManager.engine")
            + (Lizzie.leelaz.currentEngineN() + 1)
            + ": "
            + Lizzie.leelaz.oriEnginename);
    changeEngIco(1);
    LizzieFrame.menu.setBtnRankMark();
    if (plan != null && canUseCatalog(catalog)) {
      if (catalog.get(plan.whiteIndex()).isKatago || catalog.get(plan.whiteIndex()).isSayuri)
        Lizzie.board.isPkBoardKataW = true;
      else if (catalog.get(plan.blackIndex()).isKatago || catalog.get(plan.blackIndex()).isSayuri)
        Lizzie.board.isPkBoardKataB = true;
    }
    Lizzie.config.chkPkStartNum = false;
    Lizzie.frame.refresh();
  }

  public String getEngineName(int index) {
    return engineList.get(index).getEngineName(index);
  }

  private void changeEngIco(int index) {
    LizzieFrame.menu.changeicon(index);
  }

  public static boolean hasActiveEngineGameTransaction() {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return activeEngineGameTransaction != null;
    }
  }

  /** Until then its engines take no board, though the game may be decided already. */
  public static boolean isEngineGameWoundUp() {
    return engineGameNotWoundUp() == null;
  }

  /** Whether a game has ended whose engines take nothing yet, and no other one has begun. */
  public static boolean isEndedEngineGameWindingUp() {
    EngineGameOwnerTransaction game = engineGameNotWoundUp();
    return game != null && game != activeEngineGameTransaction;
  }

  /**
   * An engine that has ended during the game is still started again after it, or null. Takes no
   * lock, as the board asks this while it changes the record.
   */
  private static EngineGameOwnerTransaction engineGameNotWoundUp() {
    EngineGameOwnerTransaction game = activeEngineGameTransaction;
    if (game == null) game = retiringEngineGameTransaction;
    if (game != null) return game;
    EngineGameRecoveryBatch recovery = activeEngineGameRecoveryBatch;
    return recovery == null ? null : recovery.transaction;
  }

  /** Whether a game goes on that is not the one whose engines this session gives back. */
  static boolean isEngineGameOfOtherParametersOn(EngineGameParameterSession parameters) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return activeEngineGameTransaction != null
          && activeEngineGameTransaction.parameters != parameters;
    }
  }

  /** Runs {@code action} then; returns false, and does not run it, if that is so already. */
  public static boolean runOnceEngineGameIsWoundUp(Runnable action) {
    EngineGameOwnerTransaction game = engineGameNotWoundUp();
    if (game == null) return false;
    game.retirementCompleted.thenRun(action);
    return true;
  }

  public static boolean occupiesEngineGameAdmission() {
    return hasActiveEngineGameTransaction() || hasUnrestoredEngineGameParameters();
  }

  /** Captured batch parameters still belong to the game until restoration is confirmed. */
  public static boolean hasUnrestoredEngineGameParameters() {
    EngineManager manager = Lizzie.engineManager;
    EngineGameParameterSession parameters =
        manager == null ? null : manager.engineGameParameterSession;
    return parameters != null && parameters.hasUnrestoredParameters();
  }

  public static boolean hasPlayingEngineGameTransaction() {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return activeEngineGameTransaction != null
          && activeEngineGameTransaction.phase == EngineGamePhase.ACTIVE;
    }
  }

  public static boolean isActiveBlackParticipant(Leelaz engine) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      return engine != null
          && activeEngineGameTransaction != null
          && activeEngineGameTransaction.blackEngine == engine;
    }
  }

  //  public void setEngineCountDown(
  //      EngineCountDown engineCountDown,
  //      int leftMinutes,
  //      int countDownSeconds,
  //      int countDownMoves,
  //      Leelaz engine) {
  //    engineCountDown.leftSeconds = leftMinutes * 60;
  //    engineCountDown.countDownSeconds = countDownSeconds;
  //    engineCountDown.countDownMoves = countDownMoves;
  //    engineCountDown.engine = engine;
  //  }

  private void clearFirstSecondEngineCountDown() {
    firstEngineCountDown = null;
    secondEngineCountDown = null;
  }

  public void clearPlayingAgainstHumanEngineCountDown() {
    playingAgainstHumanEngineCountDown = null;
  }

  public void stopCountDown() {
    if (timeScheduled != null) {
      timeScheduled.shutdownNow();
      timeScheduled = null;
    }
  }

  public void StartCountDown() {
    startCountDown(null);
  }

  private void StartCountDown(EngineGameOwnerTransaction transaction) {
    startCountDown(transaction);
  }

  private void startCountDown(EngineGameOwnerTransaction transaction) {
    stopCountDown();
    timeScheduledTimes = 0;
    timeScheduled = new ScheduledThreadPoolExecutor(1);
    timeScheduled.scheduleAtFixedRate(
        new Runnable() {
          @Override
          public void run() {
            timeScheduledTimes++;
            if (timeScheduledTimes >= 10) {
              timeScheduledTimes = 0;
              EngineCountDown countDown = null;
              if (transaction != null) {
                countDown = exactEngineGameCountDownForTick(transaction);
              } else if (Lizzie.frame.isPlayingAgainstLeelaz
                  && playingAgainstHumanEngineCountDown != null
                  && Lizzie.board.getHistory().isBlacksTurn()
                      == playingAgainstHumanEngineCountDown.isPlayBlack)
                countDown = playingAgainstHumanEngineCountDown;
              if (countDown != null) {
                countDown.countDownCentiseconds();
              }
            }
          }
        },
        0,
        1,
        TimeUnit.MILLISECONDS);
  }

  private static EngineCountDown exactEngineGameCountDownForTick(
      EngineGameOwnerTransaction transaction) {
    synchronized (ENGINE_SELECTION_STATE_LOCK) {
      if (!isCurrentEngineGameTransactionLocked(transaction)
          || transaction.phase != EngineGamePhase.ACTIVE
          || (transaction.komiState != null && transaction.komiState.pending()
              && (!transaction.isGenmove() || transaction.genmovePauseSettled()))
          || Lizzie.board == null) {
        return null;
      }
      boolean blackToPlay = Lizzie.board.getHistory().isBlacksTurn();
      EngineCountDown clock =
          blackToPlay ? transaction.blackCountDown : transaction.whiteCountDown;
      Leelaz participant = blackToPlay ? transaction.blackEngine : transaction.whiteEngine;
      Object incarnation =
          blackToPlay ? transaction.blackIncarnation : transaction.whiteIncarnation;
      return clock != null
              && clock.belongsTo(participant, blackToPlay)
              && participant.isCurrentLiveEngineIncarnation(incarnation)
          ? clock
          : null;
    }
  }

  static void tickEngineGameCountDownForTest(EngineGameOwnerTransaction transaction) {
    EngineCountDown clock = exactEngineGameCountDownForTick(transaction);
    if (clock != null) {
      clock.countDownCentiseconds();
    }
  }
}
