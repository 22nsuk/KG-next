package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineGameParticipantCommands.Leg;
import featurecat.lizzie.analysis.EngineManager.EngineGameOwnerTransaction;
import featurecat.lizzie.enginegame.EngineGameOpeningParameters;
import featurecat.lizzie.enginegame.EngineGameParameterRequest;
import featurecat.lizzie.enginegame.EngineGameParameterRevision;
import featurecat.lizzie.enginegame.EngineGameParameterState;
import featurecat.lizzie.enginegame.EngineGameSnapshot;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.SetKataEngines;
import featurecat.lizzie.logging.LogCategories;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import java.math.BigDecimal;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.SwingUtilities;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Breadth ({@code analysisWideRootNoise}) and aggressiveness ({@code playoutDoublingAdvantage}) of
 * one analysis-mode engine-game batch.
 *
 * <p>Keeps apart the batch's frozen opening settings, the current game's requested targets, the
 * values each participant process confirmed by readback, and the parameter states each participant process
 * had before the batch first changed them. Each game applies the opening settings before analysis
 * starts; in-game changes stay with that game and write only the edited parameters. When the batch
 * ends, only the exact captured processes are restored; a replacement process is never written with
 * another process's record. {@link Leelaz} keeps command queuing, numbered responses, timeouts and
 * output arbitration.
 */
public final class EngineGameParameterSession {
  private static final Logger LOG = LoggerFactory.getLogger(LogCategories.ENGINE);
  private static final String MINIMUM_KATAGO_VERSION = "1.18.2";
  private static final Pattern KATAGO_VERSION =
      Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)(?:[-+][^\\s]+)?");

  /** The parameters a game sets, in the order they are written. */
  private enum Parameter {
    WRN("analysisWideRootNoise"),
    PDA("playoutDoublingAdvantage");

    private final String gtpName;

    Parameter(String gtpName) {
      this.gtpName = gtpName;
    }
  }

  /**
   * Effective value and the configuration key we borrow. An absent PDA key differs from an
   * explicit zero: KataGo uses its presence to choose automatic or static PDA for genmove.
   * Other configuration keys, including dynamic PDA settings, remain with the engine throughout.
   */
  private record ParameterSnapshot(double value, String configuredValue) {
    private static ParameterSnapshot parse(String payload) {
      try {
        JSONObject state = new JSONObject(payload);
        Object value = state.get("value");
        Object configured = state.get("configuredValue");
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) return null;
        if (configured != JSONObject.NULL
            && (!(configured instanceof String text) || parseNumber(text) == null)) return null;
        return new ParameterSnapshot(number.doubleValue(),
            configured == JSONObject.NULL ? null : (String) configured);
      } catch (JSONException | NullPointerException invalid) {
        return null;
      }
    }

    private boolean matches(ParameterSnapshot actual) {
      return actual != null && value == actual.value
          && Objects.equals(configuredValue, actual.configuredValue);
    }
  }

  /** The value in a {@code kata-get-param-state} reply. */
  static double stateValue(String payload) {
    ParameterSnapshot state = ParameterSnapshot.parse(payload);
    if (state == null) throw new NumberFormatException("no parameter value in the reply");
    return state.value();
  }

  private static final Parameter[] PARAMETERS = Parameter.values();

  private final EngineGameOpeningParameters opening;

  /** The game board whose analysis cache a confirmed change invalidates; may be null in tests. */
  private final Board board;

  private final AtomicBoolean restoreClaimed = new AtomicBoolean();
  private final CompletableFuture<Void> restored = new CompletableFuture<>();

  /** Those that this session has not taken yet to restore them. Guarded by this. */
  private final List<Original> untaken = new ArrayList<>();

  /** Those that are not restored yet. The last one completes {@link #restored}. */
  private final AtomicInteger unfinished = new AtomicInteger();

  /** Replaced under this monitor; admission reads the immutable snapshot without taking it. */
  private volatile List<Original> originals = List.of();

  /** Retained until restoration finishes, including when a newer batch fails admission. */
  private volatile EngineGameParameterSession predecessor;

  /** Guarded by this; reads of {@link Game#blocked} are lock-free. */
  private volatile Game game;

  /** A process's complete parameter snapshots; null for a parameter the process does not take. */
  private record Original(String label, Leelaz engine, Object incarnation,
      ParameterSnapshot wrn, ParameterSnapshot pda) {
    private ParameterSnapshot snapshot(Parameter parameter) {
      return parameter == Parameter.WRN ? wrn : pda;
    }
  }

  /**
   * One game's parameter state. Arrays are indexed by [parameter ordinal][position], position 0 =
   * Engine 1, 1 = Engine 2.
   */
  private static final class Game {
    private final EngineGameOwnerTransaction owner;
    private final boolean[][] supported = new boolean[2][2];
    private final Double[][] confirmed = new Double[2][2];
    private final Double[][] target = new Double[2][2];
    private boolean pending;
    private String failure;
    private volatile boolean blocked;

    private Game(EngineGameOwnerTransaction owner) {
      this.owner = owner;
    }

    private void refreshBlocked() {
      blocked = pending || failure != null;
    }
  }

  private EngineGameParameterSession(
      EngineGameOpeningParameters opening, Board board, EngineGameParameterSession predecessor) {
    this.opening = Objects.requireNonNull(opening, "opening");
    this.board = board;
    this.predecessor = predecessor;
  }

  /**
   * Session for a new analysis batch. A genmove batch retains only the predecessor so startup can
   * wait for its restoration before sending time or search commands; it never installs that session
   * on the genmove owner. The start of an analysis game waits for its predecessor in the same
   * place, see {@link #awaitEarlierGames}.
   */
  static EngineGameParameterSession forBatch(
      featurecat.lizzie.enginegame.EngineGamePlan plan,
      Board board,
      EngineGameParameterSession predecessor) {
    if (plan.genmove()) {
      if (predecessor != null) predecessor.restoreAsync();
      return predecessor;
    }
    return new EngineGameParameterSession(plan.openingParameters(), board, predecessor);
  }

  /**
   * Restores the batch's processes once a retired game has ended the batch. The stop path calls
   * this before releasing the participants; retirement completion and the successor continuation
   * are fallbacks for failed, cancelled or between-games endings and must not block their caller.
   * While a successor or a newer batch is active, the newer game's opening restores this batch
   * first.
   *
   * <p>No game follows one that has ended without a result. That one ends the batch even while the
   * user still sees it as going on, as after the end of an engine: nobody calls this again when the
   * user stops it.
   */
  static void restoreIfBatchEnded(EngineGameOwnerTransaction transaction, boolean async) {
    EngineGameParameterSession session = transaction.parameters;
    if (session == null
        || (transaction.product != null
            && transaction.product.alreadyCompleted()
            && Lizzie.engineGame != null
            && !(Lizzie.engineGame.current() instanceof EngineGameSnapshot.Idle))) {
      return;
    }
    if (async) {
      session.restoreAsync();
    } else {
      session.restoreOnce();
    }
  }

  // ---- Product-facing reads and requests -------------------------------------------------

  public static EngineGameParameterState state(Object ownerToken) {
    if (!(ownerToken instanceof EngineGameOwnerTransaction owner) || owner.parameters == null) {
      return null;
    }
    return owner.parameters.stateFor(owner);
  }

  /** Records one apply request as the game's latest target; only the update worker writes. */
  public static EngineGameParameterRevision revise(
      Object ownerToken, EngineGameParameterRequest request, Runnable onChange) {
    if (!(ownerToken instanceof EngineGameOwnerTransaction owner)
        || owner.parameters == null
        || request == null) {
      return EngineGameParameterRevision.NOT_PLAYING;
    }
    return owner.parameters.reviseFor(owner, request, onChange);
  }

  static boolean blocksSearch(EngineGameOwnerTransaction owner) {
    EngineGameParameterSession session = owner.parameters;
    Game current = session == null ? null : session.game;
    return current != null && current.owner == owner && current.blocked;
  }

  /** Parameter ownership outlives the last game's save and retirement until readback finishes. */
  boolean hasUnrestoredParameters() {
    EngineGameParameterSession previous = predecessor;
    return (!originals.isEmpty() && !restored.isDone())
        || (previous != null && previous.hasUnrestoredParameters());
  }

  private synchronized EngineGameParameterState stateFor(EngineGameOwnerTransaction owner) {
    Game current = game;
    if (current == null || current.owner != owner) {
      return null;
    }
    return new EngineGameParameterState(
        position(current, 0), position(current, 1), current.pending, current.failure);
  }

  private static EngineGameParameterState.Position position(Game current, int p) {
    return new EngineGameParameterState.Position(
        value(current, Parameter.WRN, p), value(current, Parameter.PDA, p));
  }

  private static EngineGameParameterState.Value value(Game current, Parameter parameter, int p) {
    int k = parameter.ordinal();
    Double target = current.target[k][p];
    Double confirmed = current.confirmed[k][p];
    boolean unmet = target != null && !sameValue(target, confirmed);
    return new EngineGameParameterState.Value(
        current.supported[k][p], confirmed, unmet ? target : null);
  }

  private EngineGameParameterRevision reviseFor(
      EngineGameOwnerTransaction owner, EngineGameParameterRequest request, Runnable onChange) {
    for (Parameter parameter : PARAMETERS) {
      for (int p = 0; p < 2; p++) {
        Double value = requested(request, parameter, p);
        if (value != null && !valid(parameter, value)) {
          return EngineGameParameterRevision.INVALID;
        }
      }
    }
    Game current;
    boolean start;
    synchronized (this) {
      current = game;
      if (current == null
          || current.owner != owner
          || owner.phase() != EngineManager.EngineGamePhase.ACTIVE
          || owner.isGenmove()
          || !EngineManager.isCurrentEngineGameTransaction(owner)) {
        return EngineGameParameterRevision.NOT_PLAYING;
      }
      // Every requested participant and parameter is checked before anything is recorded.
      Double[][] next = {current.target[0].clone(), current.target[1].clone()};
      for (Parameter parameter : PARAMETERS) {
        int k = parameter.ordinal();
        for (int p = 0; p < 2; p++) {
          Double value = requested(request, parameter, p);
          if (value == null) continue;
          if (!current.supported[k][p]) return EngineGameParameterRevision.UNSUPPORTED;
          next[k][p] = value;
        }
      }
      if (!current.pending && current.failure == null && !unmet(next, current.confirmed)) {
        return EngineGameParameterRevision.UNCHANGED;
      }
      for (int k = 0; k < 2; k++) {
        System.arraycopy(next[k], 0, current.target[k], 0, 2);
      }
      start = !current.pending;
      current.pending = true;
      current.refreshBlocked();
    }
    onChange.run();
    if (start
        && !owner.searchUpdates.submit(
            "engine-game-parameters-" + owner.epoch(), () -> runUpdate(current, onChange))) {
      fail(current, text("EngineGameParameters.scheduleFailed"), onChange);
    }
    return EngineGameParameterRevision.ACCEPTED;
  }

  // ---- Opening -------------------------------------------------------------------------

  /**
   * Applies the batch's opening settings to both participants before the game's first analysis. The
   * first time a participant process appears in this batch, its actual values (after normal startup
   * and auto-load) are captured as the values to restore when the batch ends. A participant that
   * cannot take a parameter (not KataGo, or a dedicated-PDA engine for aggressiveness) is left
   * alone only when the opening value is zero. Throws when a participant cannot be captured, set or
   * confirmed; the game must not start then. The engines are free of earlier batches by now, see
   * {@link #awaitEarlierGames}.
   */
  void applyOpening(EngineGameOwnerTransaction owner) throws InterruptedException {
    owner.parameters = this;
    Game next = new Game(owner);
    boolean[] capturing = new boolean[2];
    for (int p = 0; p < 2; p++) {
      Leelaz engine = engine(owner, p);
      for (Parameter parameter : PARAMETERS) {
        boolean supported = supports(engine, parameter);
        next.supported[parameter.ordinal()][p] = supported;
        if (!supported && openingValue(parameter, p) != 0) {
          throw new IllegalStateException(label(p) + " does not support " + parameter.gtpName);
        }
        capturing[p] |= supported;
      }
      capturing[p] &= original(engine, incarnation(owner, p)) == null;
    }
    // Every participant is checked and captured before the first write.
    List<Leg> versions = new ArrayList<>();
    for (int p = 0; p < 2; p++) {
      if (!engine(owner, p).isKatago) continue;
      versions.add(
          new Leg(
              label(p), engine(owner, p), incarnation(owner, p), "version",
              payload -> supportedVersion(payload) ? null
                  : text("EngineGameParameters.unsupportedVersion", MINIMUM_KATAGO_VERSION, payload)));
    }
    EngineGameParticipantCommands.confirmAll(owner, versions);
    ParameterSnapshot[][] captured = new ParameterSnapshot[2][2];
    for (Parameter parameter : PARAMETERS) {
      int k = parameter.ordinal();
      List<Leg> captures = new ArrayList<>();
      for (int p = 0; p < 2; p++) {
        if (!capturing[p] || !next.supported[k][p]) continue;
        int position = p;
        captures.add(
            new Leg(
                label(p),
                engine(owner, p),
                incarnation(owner, p),
                "kata-get-param-state " + parameter.gtpName,
                payload -> {
                  ParameterSnapshot value = ParameterSnapshot.parse(payload);
                  if (value == null) {
                    return text("EngineGameParameters.snapshotRequired", parameter.gtpName, payload);
                  }
                  captured[k][position] = value;
                  return null;
                }));
      }
      EngineGameParticipantCommands.confirmAll(owner, captures);
    }
    synchronized (this) {
      List<Original> updated = new ArrayList<>(originals);
      for (int p = 0; p < 2; p++) {
        if (capturing[p]) {
          updated.add(
              new Original(
                  label(p),
                  engine(owner, p),
                  incarnation(owner, p),
                  captured[Parameter.WRN.ordinal()][p],
                  captured[Parameter.PDA.ordinal()][p]));
        }
      }
      originals = List.copyOf(updated);
    }
    Double[][] values = new Double[2][2];
    for (Parameter parameter : PARAMETERS) {
      for (int p = 0; p < 2; p++) {
        if (next.supported[parameter.ordinal()][p]) {
          values[parameter.ordinal()][p] = openingValue(parameter, p);
        }
      }
    }
    applyValues(owner, values, null);
    synchronized (this) {
      for (int k = 0; k < 2; k++) {
        System.arraycopy(values[k], 0, next.confirmed[k], 0, 2);
        System.arraycopy(values[k], 0, next.target[k], 0, 2);
      }
      next.refreshBlocked();
      game = next;
    }
  }

  // ---- In-game update ------------------------------------------------------------------

  private void runUpdate(Game current, Runnable onChange) {
    EngineGameOwnerTransaction owner = current.owner;
    try {
      // Stop both searches and settle earlier position commands. A move that already passed its
      // commit gate may finish; uncommitted results lost their right to play when pending was set.
      EngineGameParticipantCommands.confirmAll(
          owner,
          List.of(
              new Leg(label(0), engine(owner, 0), incarnation(owner, 0), null, null),
              new Leg(label(1), engine(owner, 1), incarnation(owner, 1), null, null)));
      long deadline =
          System.nanoTime()
              + TimeUnit.MILLISECONDS.toNanos(owner.manager.engineGameStartupTimeoutMillis());
      while (EngineManager.isCurrentEngineGameTransaction(owner)
          && owner.operationsInFlight.get() > 1) {
        if (System.nanoTime() >= deadline) {
          throw new IllegalStateException(text("EngineGameParameters.turnTimeout"));
        }
        Thread.sleep(10L);
      }
      if (!EngineManager.isCurrentEngineGameTransaction(owner)) return;
      owner.mutationLock.lock();
      try {
        owner.searchRevision++;
      } finally {
        owner.mutationLock.unlock();
      }
      // The update consumes the current move's budget instead of starting a new one.
      long[] ponderStarts = {owner.blackEngine.startPonderTime, owner.whiteEngine.startPonderTime};
      long[] moveStarts = {owner.blackEngine.pkMoveStartTime, owner.whiteEngine.pkMoveStartTime};
      while (true) {
        Double[][] write = new Double[2][2];
        synchronized (this) {
          for (int k = 0; k < 2; k++) {
            for (int p = 0; p < 2; p++) {
              Double target = current.target[k][p];
              if (target != null && !sameValue(target, current.confirmed[k][p])) {
                // Only edited parameters are written. A timed-out setter may still apply later,
                // so the value is unknown until confirmed.
                write[k][p] = target;
                current.confirmed[k][p] = null;
              }
            }
          }
        }
        try {
          applyValues(owner, write, current);
        } finally {
          // Any write may have changed a value, even when another one failed: analysis from
          // before it must not be shown or played, also while a failed update keeps the game
          // paused.
          invalidateAnalysis();
        }
        boolean again;
        owner.mutationLock.lock();
        try {
          if (!EngineManager.isCurrentEngineGameTransaction(owner)) return;
          synchronized (this) {
            again = unmet(current.target, current.confirmed);
            if (!again) {
              current.pending = false;
              current.failure = null;
              current.refreshBlocked();
            }
          }
          if (!again) {
            if (!owner.paused && (owner.product == null || !owner.product.paused())) {
              // A fast reply may commit the next move as soon as analysis resumes. Keep the
              // commit fence until ponder's clock reset has been undone for this same move.
              EngineManager.continueEngineGame(owner);
              owner.blackEngine.startPonderTime = ponderStarts[0];
              owner.whiteEngine.startPonderTime = ponderStarts[1];
              owner.blackEngine.pkMoveStartTime = moveStarts[0];
              owner.whiteEngine.pkMoveStartTime = moveStarts[1];
            }
          }
        } finally {
          owner.mutationLock.unlock();
        }
        onChange.run();
        if (!again) {
          return;
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      fail(current, text("EngineGameParameters.updateInterrupted"), onChange);
    } catch (RuntimeException failure) {
      fail(current, failure.getMessage(), onChange);
    }
  }

  private void invalidateAnalysis() {
    Board board = this.board;
    if (board != null) {
      synchronized (board) {
        board.clearBestMovesAfter(board.getHistory().getStart());
      }
    }
  }

  /**
   * Sets and reads back each non-null value, one parameter at a time. With a game, every confirmed
   * value is published as it is verified so a partial failure still reports which participant holds
   * which value; the call fails unless every value was confirmed.
   */
  private void applyValues(EngineGameOwnerTransaction owner, Double[][] values, Game current)
      throws InterruptedException {
    StringBuilder failure = new StringBuilder();
    for (Parameter parameter : PARAMETERS) {
      Double[] parameterValues = values[parameter.ordinal()];
      List<Leg> sets = new ArrayList<>();
      List<Integer> positions = new ArrayList<>();
      for (int p = 0; p < 2; p++) {
        if (parameterValues[p] == null) continue;
        positions.add(p);
        sets.add(
            setLeg(
                label(p), engine(owner, p), incarnation(owner, p), parameter, parameterValues[p]));
      }
      if (sets.isEmpty()) continue;
      String[] setFailures = EngineGameParticipantCommands.confirm(owner, sets, false);
      List<Leg> reads = new ArrayList<>();
      List<Integer> readPositions = new ArrayList<>();
      for (int i = 0; i < sets.size(); i++) {
        if (setFailures[i] != null) continue;
        int p = positions.get(i);
        readPositions.add(p);
        reads.add(
            verifyLeg(
                label(p), engine(owner, p), incarnation(owner, p), parameter, parameterValues[p]));
      }
      String[] readFailures = EngineGameParticipantCommands.confirm(owner, reads, false);
      for (String detail : setFailures) append(failure, detail);
      for (int i = 0; i < reads.size(); i++) {
        int p = readPositions.get(i);
        if (readFailures[i] != null) {
          append(failure, readFailures[i]);
          continue;
        }
        // Readback can finish just before Stop retires this owner and restores the batch.
        // Publish under the terminal transition's fence, or leave the restored state alone.
        owner.mutationLock.lock();
        try {
          if (!EngineManager.isCurrentEngineGameTransaction(owner)) {
            throw new IllegalStateException(text("EngineGameParameters.transactionLost"));
          }
          if (!publish(engine(owner, p), incarnation(owner, p), parameter, parameterValues[p])) {
            append(failure, label(p) + ": " + text("EngineGameParameters.processChanged"));
            continue;
          }
          if (current != null) {
            synchronized (this) {
              current.confirmed[parameter.ordinal()][p] = parameterValues[p];
            }
          }
        } finally {
          owner.mutationLock.unlock();
        }
      }
    }
    if (failure.length() > 0) {
      throw new IllegalStateException(failure.toString());
    }
  }

  /** A failed update keeps the game paused; only a later successful apply resolves it. */
  private void fail(Game current, String detail, Runnable onChange) {
    EngineGameOwnerTransaction owner = current.owner;
    synchronized (this) {
      current.pending = false;
      current.failure = detail == null ? text("EngineGameParameters.updateFailedDetail") : detail;
      current.refreshBlocked();
    }
    LOG.warn("Engine-game parameter update failed: {}", current.failure);
    if (EngineManager.isCurrentEngineGameTransaction(owner)) {
      EngineManager.pauseEngineGame(owner);
    }
    onChange.run();
  }

  // ---- Batch restore -------------------------------------------------------------------

  /**
   * Restores the batch's captured processes once. Safe to call from every batch-ending path. A
   * process that somebody else has, such as the next game, is restored when that one lets go of it,
   * which this does not wait for.
   */
  void restoreOnce() {
    if (!restoreClaimed.compareAndSet(false, true)) {
      return;
    }
    EngineGameParameterSession previous = predecessor;
    if (previous != null) previous.restoreAsync();
    List<Original> records;
    synchronized (this) {
      records = originals;
      game = null;
      untaken.addAll(records);
      unfinished.set(records.size());
    }
    // Hold every live participant that is free until all of them are restored. The game may already
    // be saved and Idle, but ordinary commands must not interleave with these writes.
    Map<Original, Leelaz.LifecycleCompletionClaim> taken = new LinkedHashMap<>();
    for (Original original : records) take(original, taken);
    restoreTaken(taken);
  }

  void restoreAsync() {
    if (restoreClaimed.get()) {
      return;
    }
    startRestoreWorker(this::restoreOnce);
  }

  private static void startRestoreWorker(Runnable restore) {
    Thread worker = new Thread(restore, "engine-game-parameter-restore");
    worker.setDaemon(true);
    worker.start();
  }

  /**
   * Adds the process to {@code taken}, with null if it cannot be restored. One that somebody else
   * has is not added. This then goes on by itself when that one lets go of it, even if the process
   * has ended meanwhile.
   */
  private void take(
      Original original, Map<Original, Leelaz.LifecycleCompletionClaim> taken) {
    Leelaz engine = original.engine();
    Leelaz.LifecycleCompletionClaim claim = null;
    if (engine.isCurrentLiveEngineIncarnation(original.incarnation())) {
      claim = engine.beginParameterRestore(this, () -> takeReleased(original));
      if (claim == null && !engine.hasUnrestoredReadBoardGmaState()) return;
    }
    boolean isFirst;
    synchronized (this) {
      isFirst = untaken.remove(original);
    }
    if (isFirst) taken.put(original, claim);
    else if (claim != null) claim.abandonBeforeFence();
  }

  /** Takes it at once, before anybody searches with it. The caller may hold engine locks. */
  private void takeReleased(Original original) {
    synchronized (this) {
      if (!untaken.contains(original)) return;
    }
    Map<Original, Leelaz.LifecycleCompletionClaim> taken = new LinkedHashMap<>();
    take(original, taken);
    if (!taken.isEmpty()) startRestoreWorker(() -> restoreTaken(taken));
  }

  private void restoreTaken(Map<Original, Leelaz.LifecycleCompletionClaim> taken) {
    try {
      restoreOriginals(taken);
    } finally {
      if (unfinished.addAndGet(-taken.size()) == 0) {
        restored.complete(null);
        Menu.requestBreadthAdmissionRefresh();
        SwingUtilities.invokeLater(SetKataEngines::refreshOpenDialogs);
      }
    }
  }

  /**
   * Waits for the restoration of earlier batches, before a game sends more than its board. For a
   * genmove game this session is the earlier one itself, see {@link #forBatch}.
   */
  void awaitEarlierGames(boolean genmove, long timeoutMillis) throws InterruptedException {
    if (genmove) {
      restoreAndWait(timeoutMillis);
    } else {
      finishPredecessor(timeoutMillis);
    }
  }

  /** Waits for restoration before a later batch uses the same participant processes. */
  void restoreAndWait(long timeoutMillis) throws InterruptedException {
    finishPredecessor(timeoutMillis);
    restoreOnce();
    try {
      restored.get(timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (ExecutionException | TimeoutException unfinished) {
      throw new IllegalStateException("The previous engine-game batch is still restoring");
    }
  }

  /** Whether an engine in use gets its own parameters back, and drops the board of the user. */
  public static boolean keepsTheBoardFromAnEngine() {
    return keepsTheBoardFrom(Lizzie.leelaz) || keepsTheBoardFrom(Lizzie.leelaz2);
  }

  /** Not if the next game has begun meanwhile, which brings its engines its own board. */
  private static boolean keepsTheBoardFrom(Leelaz engine) {
    EngineGameParameterSession restoring = engine == null ? null : engine.parametersBeingRestored();
    return restoring != null && !EngineManager.isEngineGameOfOtherParametersOn(restoring);
  }

  private void restoreOriginals(Map<Original, Leelaz.LifecycleCompletionClaim> taken) {
    List<String> failures = new ArrayList<>();
    Map<Original, Leelaz.LifecycleCompletionClaim> claims = new LinkedHashMap<>(taken);
    claims.values().removeIf(Objects::isNull);
    Runnable sendBoard = () -> {};
    try {
      for (Original original : taken.keySet()) {
        if (claims.containsKey(original)) continue;
        if (!original.engine().isCurrentLiveEngineIncarnation(original.incarnation())) {
          // A process that has ended took them with it: the engine starts with its own parameters.
          // The user only has to know of an engine that the app has stopped and does not start.
          boolean isStartedAgain =
              original.engine().isStarted()
                  && !original.engine().isCurrentEngineIncarnation(original.incarnation());
          if (Leelaz.wasStoppedByTheApp(original.incarnation()) && !isStartedAgain) {
            String gone = original.label() + ": " + text("EngineGameParameters.processChanged");
            failures.add(gone);
            LOG.warn("Engine-game parameter restore failed: {}", gone);
          }
          continue;
        }
        // It takes no commands until it is started again.
        failRestore(
            original,
            original.label() + ": " + text("EngineGameParameters.updateFailedDetail"),
            failures);
      }
      // From here on these engines drop the moves they are sent, and may have dropped some already.
      // A game that begins after this check replaces the history.
      Board shown = Lizzie.board;
      if (shown != null && keepsTheBoardFromAnEngine()) {
        shown.engineLacksTheBoard(shown.getHistory());
        sendBoard = shown::sendBoardAfterParameterRestore;
      }
      for (Map.Entry<Original, Leelaz.LifecycleCompletionClaim> entry : claims.entrySet()) {
        entry.getValue().runAsCompletionFenceOwner(() -> restoreOriginal(entry.getKey(), failures));
      }
    } finally {
      for (Leelaz.LifecycleCompletionClaim claim : claims.values()) {
        claim.abandonBeforeFence();
      }
      sendBoard.run();
    }
    if (!failures.isEmpty() && Lizzie.engineGame != null) {
      Lizzie.engineGame.reportParameterRestoreFailure(String.join("; ", failures));
    }
  }

  private void restoreOriginal(Original original, List<String> failures) {
    String detail = null;
    try {
      for (Parameter parameter : PARAMETERS) {
        ParameterSnapshot snapshot = original.snapshot(parameter);
        if (snapshot == null) continue;
        Leelaz engine = original.engine();
        Object incarnation = original.incarnation();
        detail =
            first(
                EngineGameParticipantCommands.confirm(
                    null,
                    List.of(new Leg(original.label(), engine, incarnation,
                        "kata-set-params " + new JSONObject().put(parameter.gtpName,
                            snapshot.configuredValue() == null ? "" : snapshot.configuredValue()),
                        null)),
                    true));
        if (detail == null) {
          detail =
              first(
                  EngineGameParticipantCommands.confirm(
                      null,
                      List.of(new Leg(original.label(), engine, incarnation,
                          "kata-get-param-state " + parameter.gtpName,
                          payload -> snapshot.matches(ParameterSnapshot.parse(payload)) ? null
                              : text("EngineGameParameters.restoreStateMismatch", parameter.gtpName))),
                      true));
        }
        if (detail != null) break;
        if (!publish(engine, incarnation, parameter, snapshot.value())) {
          detail = original.label() + ": " + text("EngineGameParameters.processChanged");
          break;
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      detail = original.label() + ": " + text("EngineGameParameters.restoreInterrupted");
    }
    if (detail != null) {
      failRestore(original, detail, failures);
    }
  }

  private void failRestore(Original original, String detail, List<String> failures) {
    // An unconfirmed process cannot be handed back with game parameters. Never stop a replacement.
    failures.add(detail);
    LOG.warn("Engine-game parameter restore failed: {}", detail);
    original.engine().forceQuitIfCurrentIncarnation(original.incarnation());
  }

  private void finishPredecessor(long timeoutMillis) throws InterruptedException {
    EngineGameParameterSession previous = predecessor;
    if (previous == null) {
      return;
    }
    previous.restoreAndWait(timeoutMillis);
    predecessor = null;
  }

  // ---- Helpers -------------------------------------------------------------------------

  /** Version is read from each captured process, never inferred from its name or Java cache. */
  private static boolean supportedVersion(String payload) {
    Matcher version = KATAGO_VERSION.matcher(payload == null ? "" : payload.trim());
    if (!version.matches()) return false;
    try {
      int major = Integer.parseInt(version.group(1));
      int minor = Integer.parseInt(version.group(2));
      int patch = Integer.parseInt(version.group(3));
      return major > 1 || (major == 1 && (minor > 18 || (minor == 18 && patch >= 2)));
    } catch (NumberFormatException invalid) {
      return false;
    }
  }

  private synchronized Original original(Leelaz engine, Object incarnation) {
    for (Original original : originals) {
      if (original.engine() == engine && original.incarnation() == incarnation) return original;
    }
    return null;
  }

  private static Leg setLeg(
      String label, Leelaz engine, Object incarnation, Parameter parameter, double value) {
    return new Leg(
        label,
        engine,
        incarnation,
        "kata-set-param " + parameter.gtpName + " " + plain(value),
        null);
  }

  private static Leg verifyLeg(
      String label, Leelaz engine, Object incarnation, Parameter parameter, double expected) {
    return new Leg(
        label,
        engine,
        incarnation,
        "kata-get-param-state " + parameter.gtpName,
        payload -> {
          ParameterSnapshot actual = ParameterSnapshot.parse(payload);
          return actual != null && expected == actual.value()
              ? null
              : text("EngineGameParameters.readbackMismatch", payload, plain(expected));
        });
  }

  /** A readback may complete just before the process is replaced; publish only to that process. */
  private static boolean publish(
      Leelaz engine, Object incarnation, Parameter parameter, double value) {
    return engine.runIfCurrentLiveEngineIncarnation(
        incarnation,
        () -> {
          if (parameter == Parameter.WRN) {
            engine.wrn = value;
          } else {
            engine.pda = value;
          }
        });
  }

  /**
   * KataGo takes breadth through {@code kata-set-param}; aggressiveness too, except on
   * dedicated-PDA engines, whose own PDA strategy is never overridden through that interface.
   */
  private static boolean supports(Leelaz engine, Parameter parameter) {
    return engine.isKatago
        && (parameter == Parameter.WRN || !(engine.isKataGoPda || engine.isDymPda));
  }

  private double openingValue(Parameter parameter, int position) {
    return parameter == Parameter.WRN ? opening.wrn(position == 0) : opening.pda(position == 0);
  }

  private static Double requested(
      EngineGameParameterRequest request, Parameter parameter, int position) {
    return parameter == Parameter.WRN ? request.wrn(position == 0) : request.pda(position == 0);
  }

  private static boolean valid(Parameter parameter, double value) {
    return parameter == Parameter.WRN
        ? EngineGameOpeningParameters.validWrn(value)
        : EngineGameOpeningParameters.validPda(value);
  }

  private static Leelaz engine(EngineGameOwnerTransaction owner, int position) {
    return black(owner, position) ? owner.blackEngine : owner.whiteEngine;
  }

  private static Object incarnation(EngineGameOwnerTransaction owner, int position) {
    return black(owner, position) ? owner.blackIncarnation : owner.whiteIncarnation;
  }

  private static boolean black(EngineGameOwnerTransaction owner, int position) {
    return (position == 0) == owner.plan.firstIsBlack();
  }

  /** The participant position as the user sees it, also in failure details shown to them. */
  private static String label(int position) {
    return text(
        position == 0 ? "EngineGameParameters.position1" : "EngineGameParameters.position2");
  }

  /** User-visible failure text; engine responses are only ever its arguments. */
  static String text(String key, Object... arguments) {
    return MessageFormat.format(Lizzie.resourceBundle.getString(key), arguments);
  }

  private static boolean unmet(Double[][] target, Double[][] confirmed) {
    for (int k = 0; k < 2; k++) {
      for (int p = 0; p < 2; p++) {
        if (target[k][p] != null && !sameValue(target[k][p], confirmed[k][p])) return true;
      }
    }
    return false;
  }

  /** Confirmed values and snapshot readbacks retain the full request precision. */
  private static boolean sameValue(Double expected, Double actual) {
    return actual != null && expected.doubleValue() == actual.doubleValue();
  }

  private static Double parseNumber(String payload) {
    try {
      double value = Double.parseDouble(payload.trim());
      return Double.isFinite(value) ? value : null;
    } catch (NumberFormatException | NullPointerException invalid) {
      return null;
    }
  }

  private static String plain(double value) {
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
  }

  private static String first(String[] failures) {
    for (String failure : failures) {
      if (failure != null) return failure;
    }
    return null;
  }

  private static void append(StringBuilder failure, String detail) {
    if (detail == null) return;
    if (failure.length() > 0) failure.append("; ");
    failure.append(detail);
  }
}
