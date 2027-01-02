package featurecat.lizzie.rules;

import static java.lang.Math.min;
import static java.util.Collections.singletonList;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineFollowController;
import featurecat.lizzie.analysis.EngineGameParameterSession;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotEngineRestore;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.analysis.ReadBoard;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.ScoreResult;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.Utils;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.swing.*;

public class Board {
  /** Result of a pure engine-game history commit. */
  public static final class EngineGameMoveCommit {
    private final BoardHistoryNode node;
    private final boolean createdNode;

    private EngineGameMoveCommit(BoardHistoryNode node, boolean createdNode) {
      this.node = node;
      this.createdNode = createdNode;
    }

    public BoardHistoryNode node() {
      return node;
    }
  }

  private static boolean engineGamePlaying() {
    return Lizzie.engineGame.current().playing();
  }

  private static boolean engineGamePlayingGenmove() {
    return Lizzie.engineGame.current().playingGenmove();
  }
  public static int boardHeight = 19;
  public static int boardWidth = 19;
  public int insertoricurrentMoveNumber = 0;
  public ArrayList<Integer> insertorimove = new ArrayList<Integer>();
  public ArrayList<Boolean> insertoriisblack = new ArrayList<Boolean>();

  public ArrayList<Movelist> tempmovelistForGenMoveGame;
  public ArrayList<Movelist> tempmovelist;
  public ArrayList<Movelist> tempmovelist2;
  public ArrayList<Movelist> tempallmovelist;
  public ArrayList<Movelistwr> movelistwr = new ArrayList<Movelistwr>();

  private static final String alphabet = "ABCDEFGHJKLMNOPQRSTUVWXYZ";
  private static final String alphabetWithI = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
  private static final int MOVELIST_REFRESH_NAVIGATION_PAUSE_MS = 450;
  private static final int MOVELIST_REFRESH_IDLE_MS = 50;
  private volatile BoardHistoryList history;
  private static final ExecutorService HISTORY_RESTORE_EXECUTOR =
      Executors.newSingleThreadExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "lizzie-history-restore");
            thread.setDaemon(true);
            return thread;
          });
  private ArrayDeque<HistoryNavigationStep> pendingHistoryNavigationSteps = new ArrayDeque<>();
  private CompletableFuture<Void> lastSyncNavigation;
  private Thread readBoardSyncThread;
  private boolean historyRestoreInFlight;
  private BoardHistoryList historyNavigationHistory;
  private BoardHistoryList activeHistoryRestoreHistory;
  // private boolean scoreMode;
  private boolean analysisMode;
  private volatile boolean setupMode = false;
  private GameStateSnapshot stateBeforeEdit;
  private GameStateSnapshot stateAfterEdit;
  public boolean isLoadingFile = false;
  public boolean isPkBoard = false;
  public boolean isGameBoard = false;
  public boolean isPkBoardKataB = false;
  public boolean isPkBoardKataW = false;
  public boolean isKataBoard = false;

  private boolean forceRefresh;
  private boolean forceRefresh2;
  public boolean hasBestHeatMove = false;
  public int bestHeatMoveX;
  public int bestHeatMoveY;
  public volatile GroupInfo boardGroupInfo;
  private static final Object HEARING = new Object();

  /**
   * Stands for the game that a score counts. A newer record of the same game keeps it. Another game
   * gets a new one, and so does the same game when it loses the position that a score counted.
   */
  private volatile Object game = new Object();
  private boolean hasBigBranch = false;
  public boolean isExtremlySmallBoard = false;
  private boolean neverPassedInGame = true;

  /** The moves of all games of the user on this board, so that no two have the same number. */
  private int gameMoves;

  /** {@link #gameMoves} when the game began. No restored board brings an earlier game back. */
  private int gameMovesBefore;
  private volatile int movelistRefreshEpoch = 0;
  private MovelistRefresh movelistRefresh;
  private volatile long lastMoveNavigationAt = 0L;
  private volatile long contextRevision = 0L;

  // File load, rules and startup owners must confirm their own contracts. A history step may
  // supersede another navigation restore, but cannot take over one of those external restores.
  private record PendingAlignment(
      BoardHistoryList history,
      boolean navigationOwned,
      BoardHistoryNode rejectedAnchor,
      PonderResume resumePonder,
      PendingAlignment ofNavigation,
      EngineAt engineIsAt,
      boolean leavesAnalysisToTheUser) {
    PendingAlignment(
        BoardHistoryList history, boolean navigationOwned, BoardHistoryNode rejectedAnchor) {
      this(history, navigationOwned, rejectedAnchor, null);
    }

    PendingAlignment(
        BoardHistoryList history,
        boolean navigationOwned,
        BoardHistoryNode rejectedAnchor,
        PonderResume resumePonder) {
      this(history, navigationOwned, rejectedAnchor, resumePonder, null, null, false);
    }

    private PendingAlignment withEngineAt(EngineAt engineIsAt) {
      return new PendingAlignment(
          history, navigationOwned, rejectedAnchor, resumePonder, ofNavigation, engineIsAt,
          leavesAnalysisToTheUser);
    }

    /**
     * That of {@link #engineLacksTheBoard}. Whether the engine analyzes the board is up to the user
     * until it has it, so nothing is noted here before.
     */
    private PendingAlignment leavingAnalysisToTheUser() {
      return new PendingAlignment(
          history, navigationOwned, rejectedAnchor, resumePonder, ofNavigation, engineIsAt, true);
    }

    /** The engine in front lacks nothing, although it will not take the board under new rules. */
    private boolean isWithTheEngine() {
      return engineIsAt != null && engineIsAt.node() == null && engineIsAt.isRunning();
    }
  }

  /**
   * The process that has the board, at {@code node} or, if that is null, wherever the record goes.
   * One that is started again has to get it first.
   */
  private record EngineAt(BoardHistoryNode node, Object process) {
    private static EngineAt of(BoardHistoryNode node) {
      Leelaz engine = Lizzie.leelaz;
      return engine == null ? null : new EngineAt(node, engine.engineIncarnationSnapshot());
    }

    private boolean isRunning() {
      Leelaz engine = Lizzie.leelaz;
      return engine != null && process != null && process == engine.engineIncarnationSnapshot();
    }
  }

  /** The primary selection and reader whose running analysis an exact restore may resume. */
  public record PonderResume(long generation, Object reader) {
    public static PonderResume forPrimary(Leelaz engine) {
      long generation = Lizzie.capturePrimaryEngineGenerationSnapshot(engine);
      return engine == null || generation < 0 ? null
          : new PonderResume(generation, engine.engineIncarnationSnapshot());
    }

    public boolean isCurrent() {
      Leelaz engine = Lizzie.leelaz;
      return generation >= 0 && engine != null
          && generation == Lizzie.capturePrimaryEngineGenerationSnapshot(engine)
          && reader == engine.engineIncarnationSnapshot();
    }
  }

  private volatile PendingAlignment pendingAlignment;

  /** What a failed restore has left to the next one. No restore is at work for it. */
  private volatile PendingAlignment leftAlignment;

  /** GUI adoption leaves navigation local until an acknowledged restore reaches this history. */
  public void requireEngineAlignment() {
    requireEngineAlignment(null);
  }

  public synchronized void requireEngineAlignment(PonderResume resume) {
    PendingAlignment before = pendingAlignment;
    PendingAlignment ofNavigation =
        before == null || before.history() != history
            ? null
            : before.navigationOwned() ? before : before.ofNavigation();
    pendingAlignment =
        new PendingAlignment(history, false, null, resume, ofNavigation, null, false);
    advanceContextRevision();
  }

  /**
   * For a change of the rules, after which the board has to be confirmed again. An engine that had
   * it before still does until it is sent anything.
   */
  public synchronized void requireEngineAlignmentForRules() {
    EngineAt engineIsAt =
        isEngineAlignmentPending()
            ? pendingAlignment.engineIsAt()
            : EngineAt.of(history.getCurrentHistoryNode());
    requireEngineAlignment();
    pendingAlignment = pendingAlignment.withEngineAt(engineIsAt);
  }

  /** Returns what takes that back, if nothing has been sent after all. */
  private synchronized Runnable boardIsBeingSent() {
    PendingAlignment before = pendingAlignment;
    if (before == null || before.engineIsAt() == null) return () -> {};
    PendingAlignment sending = before.withEngineAt(null);
    pendingAlignment = sending;
    return () -> {
      synchronized (this) {
        if (pendingAlignment == sending) pendingAlignment = before;
      }
    };
  }

  /**
   * The engine in front was not told the move that ended an engine game, or drops the moves while
   * it gets its own parameters back. Until it has confirmed the board, each step through the game
   * sends all of it, instead of a play or an undo.
   */
  public synchronized void engineLacksTheBoard(BoardHistoryList ended) {
    if (history != ended || (isEngineAlignmentPending() && !navigationOwnsAlignment())) return;
    pendingAlignment = new PendingAlignment(history, true, null).leavingAnalysisToTheUser();
  }

  /**
   * To be called when the engines have their own parameters back. A record that has taken the place
   * of the ended game was not told to them either.
   */
  public synchronized void sendBoardAfterParameterRestore() {
    if (isEngineAlignmentPending()) {
      sendLackedBoard(history);
      return;
    }
    // A record that was on its way has arrived meanwhile, but the engine took no request then.
    Leelaz.askForAwaitedMove();
  }

  /** Sends it once the game is wound up. Does nothing if a step has sent the board. */
  public void sendEndedEngineGame(BoardHistoryList ended) {
    sendLackedBoard(ended);
  }

  private void sendLackedBoard(BoardHistoryList lacked) {
    HISTORY_RESTORE_EXECUTOR.execute(
        () -> {
          HistoryNavigationRestore restore = null;
          try {
            restore = prepareLackedBoard(lacked);
            if (restore != null && !restore.execute()) restore.applySuccessfulDisposition();
          } catch (RuntimeException failure) {
            // A step that came in between sends the board itself.
            if (restore != null && restore.positionRestore.wasReplaced()) return;
            // A switch has taken the engine just now.
            if (restore == null && waitsForReservedEngine(lacked)) return;
            SwingUtilities.invokeLater(() -> showHistoryRestoreFailure(failure));
          }
        });
  }

  /** An open window keeps the engine from every restore, and a switch brings the board itself. */
  private boolean waitsForReservedEngine(BoardHistoryList lacked) {
    Leelaz engine = Lizzie.leelaz;
    return engine != null && engine.runAfterReservation(() -> sendLackedBoard(lacked));
  }

  private synchronized HistoryNavigationRestore prepareLackedBoard(BoardHistoryList lacked) {
    if (Lizzie.board != this || history != lacked || !navigationOwnsAlignment()) return null;
    Runnable again = () -> sendLackedBoard(lacked);
    if (EngineManager.runOnceEngineGameIsWoundUp(again)) return null;
    // A restore that is at work would fail if this one replaced its board.
    if (Lizzie.leelaz != null && Lizzie.leelaz.runAfterRestores(again)) return null;
    if (waitsForReservedEngine(lacked)) return null;
    // Stones that a game without captures left without liberties cannot be sent.
    if (history.getData().retainsUncapturedStones() || !shouldRestoreAfterNavigation(false)) {
      leftAlignment = pendingAlignment;
      return null;
    }
    HistoryNavigationRestore restore = prepareHistoryNavigationRestore(false, false);
    if (restore != null) restore.leaveAnalysisToTheUser();
    return restore;
  }

  /**
   * To be called when an engine game is wound up. Its engines took no analysis until then, and one
   * that has been started again got only the board. As after a restore, the analysis goes on if the
   * user wants it by now. If the engine lacks the board, whoever sends that sees to it, and a game
   * does so by itself.
   */
  public void goOnWithAnalysisAfterEngineGame() {
    HISTORY_RESTORE_EXECUTOR.execute(this::goOnWithAnalysis);
  }

  private synchronized void goOnWithAnalysis() {
    Leelaz engine = Lizzie.leelaz;
    if (Lizzie.board != this
        || isEngineAlignmentPending()
        || !EngineManager.isEngineGameWoundUp()
        || !isCapturedPrimaryReady(engine)
        || Lizzie.frame.isPlayingAgainstLeelaz
        || Lizzie.frame.isGameByAnalysis()) return;
    Lizzie.runIfPrimaryEngine(
        engine, Lizzie.capturePrimaryEngineGeneration(engine), engine::goOnWithAnalysis);
  }

  /**
   * To be called when the user asks for the analysis. Returns whether the engine lacks the board
   * and is still to get it: it analyzes after that.
   */
  public synchronized boolean analyzesOnceTheEngineHasTheBoard() {
    // The engine may refuse the analysis until then.
    if (EngineManager.isEndedEngineGameWindingUp()) followsAnEarlierBoard();
    if (!isEngineAlignmentPending() || !pendingAlignment.leavesAnalysisToTheUser()
        || pendingAlignment == leftAlignment || Lizzie.leelaz == null) return false;
    Lizzie.leelaz.Pondering();
    return true;
  }

  public synchronized boolean isEngineAlignmentPending() {
    return isEngineAlignmentPendingForHistory(history);
  }

  /** Nonblocking snapshot for analysis admission, which may already hold history/endpoint locks. */
  public boolean isEngineAlignmentPendingForHistory(BoardHistoryList expected) {
    PendingAlignment pending = pendingAlignment;
    return expected != null
        && pending != null
        && pending.history() == expected
        && !pending.isWithTheEngine();
  }

  /** The engine in front was started again, and this process of it has confirmed the board. */
  public synchronized void engineHasTheBoardAgain(Object process) {
    PendingAlignment pending = pendingAlignment;
    if (pending == null || pending.engineIsAt() == null || pending.engineIsAt().node() != null) {
      return;
    }
    boolean isLeft = pending == leftAlignment;
    pendingAlignment = pending.withEngineAt(new EngineAt(null, process));
    if (isLeft) leftAlignment = pendingAlignment;
  }

  /** Called only by a restore owner after its captured engine set has confirmed the position. */
  public synchronized void completeEngineAlignment(
      BoardHistoryNode root, BoardHistoryNode node, long revision) {
    if (history != null
        && history.getStart() == root
        && history.getCurrentHistoryNode() == node
        && contextRevision == revision) {
      pendingAlignment = null;
    }
  }

  /**
   * Nobody brings this record any more, so nobody waits for it either. The steps through a record
   * whose rules the user has refused do not send it: the engine lacks it until another one is
   * opened or the user accepts the rules. If the steps sent it before, they do so again. An engine
   * that has it from before a change of the rules lacks nothing.
   */
  public synchronized void leaveEngineAlignment() {
    if (navigationOwnsAlignment()) return;
    PendingAlignment pending = pendingAlignment;
    boolean isPending = isEngineAlignmentPending();
    EngineAt engineIsAt = isPending ? pending.engineIsAt() : null;
    if (!isPending
        || (engineIsAt != null
            && engineIsAt.node() == history.getCurrentHistoryNode()
            && engineIsAt.isRunning())) {
      pendingAlignment =
          new PendingAlignment(history, false, null).withEngineAt(EngineAt.of(null));
      leftAlignment = pendingAlignment;
      return;
    }
    if (pending != null && pending.ofNavigation() != null) {
      pendingAlignment = pending.ofNavigation();
    }
    leftAlignment = pendingAlignment;
  }

  /** Somebody brings this record after all, as when the user has accepted its rules. */
  public synchronized void takeUpEngineAlignment() {
    if (navigationOwnsAlignment() && !isOnItsWay()) requireEngineAlignment();
    leftAlignment = null;
  }

  /** Whether this record is on its way, and not as the board of a step through it. */
  public synchronized boolean isRecordOnItsWay() {
    return isOnItsWay() && !navigationOwnsAlignment();
  }

  /** Whether the engine in front has not taken the board of a step, which could be sent. */
  public synchronized boolean hasStepFailed() {
    return navigationOwnsAlignment() && pendingAlignment == leftAlignment;
  }

  /** Whether the engine in front is still to get this board, which it is not if that has failed. */
  public boolean isOnItsWay() {
    PendingAlignment pending = pendingAlignment;
    return pending != null && pending.history() == history && !pending.isWithTheEngine()
        && pending != leftAlignment && pending.rejectedAnchor() == null;
  }

  /**
   * To be called when the board has changed, before the engine is told. What it is told while it
   * still gets an earlier board ends up in the middle of that one, so it gets the board afterwards.
   * The same goes for an engine that takes nothing yet, as an engine game is still wound up or a
   * start has not let go of it.
   */
  private synchronized boolean followsAnEarlierBoard() {
    BoardHistoryList now = history;
    if (Lizzie.board != this || Lizzie.leelaz == null) return false;
    Runnable send = () -> sendLackedBoard(now);
    boolean waits =
        (EngineManager.isEndedEngineGameWindingUp()
                && EngineManager.runOnceEngineGameIsWoundUp(send))
            || Lizzie.leelaz.runAfterConfirmation(send)
            || Lizzie.leelaz.runAfterRestores(send);
    if (!waits) return false;
    engineLacksTheBoard(now);
    return true;
  }

  /**
   * The same for a step, which only waits for an engine that takes nothing yet: the restore of a
   * step takes the place of an earlier one.
   */
  private boolean stepFollowsAnEarlierBoard() {
    boolean takesNothing =
        EngineManager.isEndedEngineGameWindingUp()
            || ((Lizzie.frame.isPlayingAgainstLeelaz || Lizzie.frame.isGameByAnalysis())
                && Lizzie.leelaz != null
                && Lizzie.leelaz.isHeldAfterConfirmation());
    return takesNothing ? followsAnEarlierBoard() : followsPositionReplay();
  }

  /**
   * Starting analysis can resend the current board without owning a navigation restore. Leave the
   * analysis queued behind that replay. Only if the user moves on must we send the new board in
   * full, instead of inserting a play or undo among the moves being replayed.
   */
  private boolean followsPositionReplay() {
    if (Lizzie.board != this || !shouldForwardHistoryNavigationToPrimaryEngine()
        || isEngineFollowTrialActive()) return false;
    BoardHistoryList record = history;
    if (!Lizzie.leelaz.runAfterRestores(() -> sendLackedBoard(record))) return false;
    engineLacksTheBoard(record);
    return true;
  }

  /** Test seam: after history-overwrite mutation, before engine forwarding. */
  public static volatile Runnable beforeHistoryOverwriteEngineForward;

  public boolean isMouseOnStone = false;
  private boolean preMouseOnStone = false;
  public BoardHistoryNode mouseOnNode;
  private long reviewStartTime = -1;
  public int[] mouseOnStoneCoords = LizzieFrame.outOfBoundCoordinate;

  /**
   * Exact board-owned state replaced by {@link #clear(boolean)}.
   *
   * <p>This token is intentionally opaque. Callers that prepare a mode switch can restore the same
   * history object (and therefore the same current node and variation tree) if a later UI or engine
   * handoff fails.
   */
  public static final class ClearStateSnapshot {
    private final Board owner;
    private final BoardHistoryList history;
    private final PendingAlignment pendingAlignment;
    private final PendingAlignment leftAlignment;
    private final int boardWidth;
    private final int boardHeight;
    private final Zobrist.TableSnapshot zobristTables;
    private final boolean analysisMode;
    private final boolean setupMode;
    private final boolean forceRefresh;
    private final boolean forceRefresh2;
    private final boolean hasBigBranch;
    private final boolean neverPassedInGame;
    private final boolean isPkBoard;
    private final boolean isGameBoard;
    private final boolean isPkBoardKataB;
    private final boolean isPkBoardKataW;
    private final boolean isKataBoard;
    private final boolean isExtremlySmallBoard;
    private final ArrayList<Movelistwr> moveListWr;
    private final GameStateSnapshot stateBeforeEdit;
    private final GameStateSnapshot stateAfterEdit;
    private final ArrayList<Movelist> tempMoveList;
    private final ArrayList<Movelist> tempMoveList2;
    private final boolean isTsumegoMode;
    private final BoardHistoryNode tsumegoNode;
    private final boolean isScored;
    private final Object game;

    private ClearStateSnapshot(Board board) {
      owner = board;
      history = board.history;
      pendingAlignment = board.pendingAlignment;
      leftAlignment = board.leftAlignment;
      boardWidth = Board.boardWidth;
      boardHeight = Board.boardHeight;
      zobristTables = Zobrist.captureTables();
      analysisMode = board.analysisMode;
      setupMode = board.setupMode;
      forceRefresh = board.forceRefresh;
      forceRefresh2 = board.forceRefresh2;
      hasBigBranch = board.hasBigBranch;
      neverPassedInGame = board.neverPassedInGame;
      isPkBoard = board.isPkBoard;
      isGameBoard = board.isGameBoard;
      isPkBoardKataB = board.isPkBoardKataB;
      isPkBoardKataW = board.isPkBoardKataW;
      isKataBoard = board.isKataBoard;
      isExtremlySmallBoard = board.isExtremlySmallBoard;
      moveListWr =
          board.movelistwr == null
              ? new ArrayList<Movelistwr>()
              : new ArrayList<Movelistwr>(board.movelistwr);
      stateBeforeEdit = board.stateBeforeEdit;
      stateAfterEdit = board.stateAfterEdit;
      tempMoveList = board.tempmovelist;
      tempMoveList2 = board.tempmovelist2;
      isTsumegoMode = board.isTusmegoMode;
      tsumegoNode = board.tsumegoNode;
      isScored = board.isScored();
      game = board.game;
    }
  }

  public Board() {
    initialize(false);
  }

  /** Initialize the board completely */
  private void initialize(boolean isEngineGame) {
    LizzieFrame.fileNameTitle = "";
    LizzieFrame.curFile = null;
    clearTsumegoStatus();
    // scoreMode = false;
    isGameBoard = false;
    neverPassedInGame = true;
    analysisMode = false;
    forceRefresh = false;
    forceRefresh2 = false;
    hasBigBranch = false;
    showNewHistory(new BoardHistoryList(BoardData.empty(boardWidth, boardHeight)), false);
    if (!isEngineAlignmentPending()) pendingAlignment = null;
    setSetupMode(false);
    if (isEngineGame) {
      Lizzie.board
          .getHistory()
          .getGameInfo()
          .setKomi(Lizzie.board.getHistory().getGameInfo().getKomi());
    } else {
      if (LizzieFrame.boardRenderer != null) LizzieFrame.boardRenderer.clearAfterMove();
      if (LizzieFrame.boardRenderer2 != null) LizzieFrame.boardRenderer2.clearAfterMove();
      LizzieFrame.forceRecreate = true;
    }
    if (Lizzie.frame != null) Lizzie.frame.clearTryPlay();
    if (boardWidth < 4) isExtremlySmallBoard = true;
    else isExtremlySmallBoard = false;
    if (Lizzie.leelaz != null) Lizzie.leelaz.clearPonderLimit();
  }

  /**
   * Calculates the array index of a stone stored at (x, y)
   *
   * @param x the x coordinate
   * @param y the y coordinate
   * @return the array index
   */
  public static int getIndex(int x, int y) {
    return x * Board.boardHeight + y;
  }

  private void feedEngineForMainlineMove(Stone color, String coord) {
    if (isEngineFollowTrialActive() || !isPrimaryEngineReady()) return;
    Lizzie.leelaz.playMove(color, coord);
  }

  private static boolean isEngineFollowTrialActive() {
    EngineFollowController c = Lizzie.engineFollowController;
    return c != null && c.isTrialActive();
  }

  public static int[] getCoord(int index) {
    //    int y = index / Board.boardWidth;
    //    int x = index % Board.boardWidth;
    //    return new int[] {x, y};
    int y = index % Board.boardHeight;
    int x = (index - y) / Board.boardHeight;
    return new int[] {x, y};
  }

  public int[] getCoordKataGo(int index) {
    int x = index % Board.boardWidth;
    int y = (index - x) / Board.boardWidth;
    return new int[] {x, y};
  }

  /**
   * Converts a named coordinate eg C16, T5, K10, etc to an x and y coordinate
   *
   * @param namedCoordinate a capitalized version of the named coordinate. Must be a valid 19x19 Go
   *     coordinate, without I
   * @return an optional array of coordinates, empty for pass and resign
   */
  public static Optional<int[]> asCoordinates(String namedCoordinate) {
    return asCoordinates(namedCoordinate, boardHeight);
  }

  public static Optional<int[]> asCoordinates(String namedCoordinate, int boardHeight) {
    if (namedCoordinate == null) {
      return Optional.empty();
    }
    int start = 0;
    int end = namedCoordinate.length();
    while (start < end && Character.isWhitespace(namedCoordinate.charAt(start))) {
      start++;
    }
    while (end > start && Character.isWhitespace(namedCoordinate.charAt(end - 1))) {
      end--;
    }
    if (regionEqualsIgnoreCase(namedCoordinate, start, end, "pass")
        || regionEqualsIgnoreCase(namedCoordinate, start, end, "resign")) {
      return Optional.empty();
    }

    if (end - start >= 5 && namedCoordinate.charAt(start) == '(' && namedCoordinate.charAt(end - 1) == ')') {
      int comma = namedCoordinate.indexOf(',', start + 1);
      if (comma > start + 1 && comma < end - 2) {
        try {
          int x = parsePositiveInt(namedCoordinate, start + 1, comma);
          int y = parsePositiveInt(namedCoordinate, comma + 1, end - 1);
          return Optional.of(new int[] {x, y});
        } catch (NumberFormatException ignored) {
          return Optional.empty();
        }
      }
      return Optional.empty();
    }

    int letterEnd = start;
    while (letterEnd < end && isGtpColumnLetter(namedCoordinate.charAt(letterEnd))) {
      letterEnd++;
    }
    if (letterEnd == start || letterEnd == end) {
      return Optional.empty();
    }
    for (int i = letterEnd; i < end; i++) {
      if (!Character.isDigit(namedCoordinate.charAt(i))) {
        return Optional.empty();
      }
    }

    int x;
    try {
      x = parseGtpColumn(namedCoordinate, start, letterEnd);
    } catch (NumberFormatException ignored) {
      return Optional.empty();
    }

    int rowEnd = end;
    int row;
    try {
      row = parsePositiveInt(namedCoordinate, letterEnd, rowEnd);
      while (row > boardHeight && rowEnd - letterEnd > 1) {
        rowEnd--;
        row = parsePositiveInt(namedCoordinate, letterEnd, rowEnd);
      }
    } catch (NumberFormatException ignored) {
      return Optional.empty();
    }
    return Optional.of(new int[] {x, boardHeight - row});
  }

  private static boolean regionEqualsIgnoreCase(
      String value, int start, int end, String expected) {
    return end - start == expected.length()
        && value.regionMatches(true, start, expected, 0, expected.length());
  }

  private static boolean isGtpColumnLetter(char value) {
    char upper = Character.toUpperCase(value);
    return upper >= 'A' && upper <= 'Z' && upper != 'I';
  }

  private static int gtpColumnDigit(char value) {
    return alphabet.indexOf(Character.toUpperCase(value));
  }

  private static int parseGtpColumn(String value, int start, int end) {
    int length = end - start;
    if (length == 2) {
      int first = gtpColumnDigit(value.charAt(start));
      int second = gtpColumnDigit(value.charAt(start + 1));
      return Math.addExact(Math.multiplyExact(first + 1, alphabet.length()), second);
    }
    int result = 0;
    for (int i = start; i < end; i++) {
      int digit = gtpColumnDigit(value.charAt(i));
      if (result > (Integer.MAX_VALUE - digit) / alphabet.length()) {
        throw new NumberFormatException("coordinate column overflow");
      }
      result = result * alphabet.length() + digit;
    }
    return result;
  }

  private static int parsePositiveInt(String value, int start, int end) {
    if (start >= end) {
      throw new NumberFormatException("empty integer");
    }
    int result = 0;
    for (int i = start; i < end; i++) {
      char digit = value.charAt(i);
      if (digit < '0' || digit > '9') {
        throw new NumberFormatException("invalid integer");
      }
      int numericDigit = digit - '0';
      if (result > (Integer.MAX_VALUE - numericDigit) / 10) {
        throw new NumberFormatException("integer overflow");
      }
      result = result * 10 + numericDigit;
    }
    return result;
  }

  public static int asDigit(String name) {
    // coordinates take the form C16 A19 Q5 K10 etc. I is not used.
    int base = alphabet.length();
    char names[] = name.toCharArray();
    int length = names.length;
    if (length > 0) {
      int x = 0;
      for (int i = length - 1; i >= 0; i--) {
        int index = alphabet.indexOf(names[i]);
        if (index == -1) {
          return index;
        }
        x += index * Math.pow(base, length - i - 1);
      }
      return x;
    } else {
      return -1;
    }
  }

  public static String asName(int c) {
    String alphabetString =
        Lizzie.config.useIinCoordsName || Lizzie.config.useFoxStyleCoords
            ? alphabetWithI
            : alphabet;
    if (boardWidth
        > (Lizzie.config.useIinCoordsName || Lizzie.config.useFoxStyleCoords ? 26 : 25)) {
      return String.valueOf(c + 1);
    }
    StringBuilder name = new StringBuilder();
    int base = alphabetString.length();
    int n = c;
    ArrayDeque<Integer> ad = new ArrayDeque<Integer>();
    if (n > 0) {
      while (n > 0) {
        ad.addFirst(n < 25 && c >= 25 ? n % base - 1 : n % base);
        n /= base;
      }
    } else {
      ad.addFirst(n);
    }
    ad.forEach(i -> name.append(alphabetString.charAt(i)));
    return name.toString();
  }

  public static String coordsAsName(int c) {
    StringBuilder name = new StringBuilder();
    int base = alphabet.length();
    int n = c;
    ArrayDeque<Integer> ad = new ArrayDeque<Integer>();
    if (n > 0) {
      while (n > 0) {
        ad.addFirst(n < 25 && c >= 25 ? n % base - 1 : n % base);
        n /= base;
      }
    } else {
      ad.addFirst(n);
    }
    ad.forEach(i -> name.append(alphabet.charAt(i)));
    return name.toString();
  }

  /**
   * Converts a x and y coordinate to a named coordinate eg C16, T5, K10, etc
   *
   * @param x x coordinate -- must be valid
   * @param y y coordinate -- must be valid
   * @return a string representing the coordinate
   */
  public static String convertCoordinatesToName(int x, int y) {
    // coordinates take the form C16 A19 Q5 K10 etc. I is not used.
    if (boardWidth > 25 || boardHeight > 25) {
      return String.format(Locale.ENGLISH, "(%d,%d)", x, y); // boardHeight - y - 1);
    } else {
      return coordsAsName(x) + (boardHeight - y);
    }
  }

  public static int[] convertNameToCoordinates(String name, int boardHeight) {
    // coordinates take the form C16 A19 Q5 K10 etc. I is not used.
    Optional<int[]> coords = asCoordinates(name, boardHeight);
    if (coords.isPresent()) return coords.get();
    else return LizzieFrame.outOfBoundCoordinate;
  }

  public static String maybeConvertOtherCoordsToNormal(String otherCoords) {
    if (Lizzie.config.useIinCoordsName || Lizzie.config.useFoxStyleCoords) {
      if (boardWidth > 25 || boardHeight > 25) return otherCoords;
      if (Lizzie.config.useIinCoordsName) {
        if (otherCoords.length() <= 3 && otherCoords.charAt(0) >= 'I') {
          return String.valueOf((char) (otherCoords.charAt(0) + 1)) + otherCoords.substring(1);
        }
      }
      if (Lizzie.config.useFoxStyleCoords) {
        if (otherCoords.length() <= 3 && otherCoords.charAt(0) >= 'I') {
          otherCoords =
              String.valueOf((char) (otherCoords.charAt(0) + 1)) + otherCoords.substring(1);
        }
        try {
          int y = Integer.parseInt(otherCoords.substring(1));
          y = Board.boardHeight + 1 - y;
          return otherCoords.substring(0, 1) + y;
        } catch (NumberFormatException e) {

        }
      }
    }
    return otherCoords;
  }

  public static String maybeConvertNormalCoordsToOther(String normalCoords) {
    if (Lizzie.config.useIinCoordsName || Lizzie.config.useFoxStyleCoords) {
      if (boardWidth > 25 || boardHeight > 25) return normalCoords;
      if (Lizzie.config.useIinCoordsName) {
        // H4->I4
        if (normalCoords.length() <= 3 && normalCoords.charAt(0) > 'I') {
          return String.valueOf((char) (normalCoords.charAt(0) - 1)) + normalCoords.substring(1);
        }
      }
      if (Lizzie.config.useFoxStyleCoords) {
        // H4->H16
        if (normalCoords.length() <= 3 && normalCoords.charAt(0) > 'I') {
          normalCoords =
              String.valueOf((char) (normalCoords.charAt(0) - 1)) + normalCoords.substring(1);
        }
        try {
          int y = Integer.parseInt(normalCoords.substring(1));
          y = Board.boardHeight + 1 - y;
          return normalCoords.substring(0, 1) + y;
        } catch (NumberFormatException e) {

        }
      }
    }
    return normalCoords;
  }

  public static int[] convertNameToCoordinates(String name) {
    // coordinates take the form C16 A19 Q5 K10 etc. I is not used.
    Optional<int[]> coords = asCoordinates(name);
    if (coords.isPresent()) return coords.get();
    else return LizzieFrame.outOfBoundCoordinate;
    //    if (boardWidth > 25 || boardHeight > 25) {
    //      int coords[] = new int[2];
    //
    //      int x = Integer.parseInt(name.replaceAll("\\(|\\)", "").split(",")[0]);
    //      int y = Integer.parseInt(name.replaceAll("\\(|\\)", "").split(",")[1]);
    //      coords[0] = x;
    //      coords[1] = y;
    //      return coords; // boardHeight - y - 1);
    //    } else {
    //      char i = name.charAt(0);
    //      int x;
    //      if (i > 73) x = i - 66;
    //      else x = i - 65;
    //      int y = boardHeight - Integer.parseInt(name.substring(1));
    //      int coords[] = new int[2];
    //      coords[0] = x;
    //      coords[1] = y;
    //      return coords;
    //    }
  }

  /**
   * Checks if a coordinate is valid
   *
   * @param x x coordinate
   * @param y y coordinate
   * @return whether or not this coordinate is part of the board
   */
  public static boolean isValid(int x, int y) {
    return x >= 0 && x < boardWidth && y >= 0 && y < boardHeight;
  }

  public static boolean isValid(int[] c) {
    return c != null && c.length == 2 && isValid(c[0], c[1]);
  }

  public void analyzeAllDiffNodes(ArrayList<BoardHistoryNode> nodeList) {
    for (BoardHistoryNode node : nodeList) {
      moveToAnyPosition(node);
      clearAfterMove();
      while (!node.diffAnalyzed) {
        try {
          if (Lizzie.config.isAutoAna) {
            Thread.sleep(50);
          } else {
            return;
          }
        } catch (InterruptedException e) {
          // TODO Auto-generated catch block
          // e.printStackTrace();
          return;
        }
      }
    }
    LizzieFrame.toolbar.stopAutoAna(false, false);
  }

  public void analyzeAllNodesAfter(BoardHistoryNode node) {
    // 待完成
    moveToAnyPosition(node);
    clearAfterMove();
    while (!node.analyzed) {
      try {
        if (Lizzie.config.isAutoAna) {
          Thread.sleep(50);
        } else {
          return;
        }
      } catch (InterruptedException e) {
        // TODO Auto-generated catch block
        // e.printStackTrace();
        return;
      }
    }
    if (Lizzie.board.getHistory().getCurrentHistoryNode().isMainTrunk()) {
      if (Lizzie.config.autoAnaEndMove != -1) {
        if (Lizzie.config.autoAnaEndMove < Lizzie.board.getHistory().getData().moveNumber) {
          LizzieFrame.toolbar.stopAutoAna(true, false);
          return;
        }
      }
      if (!node.next().isPresent()) {
        LizzieFrame.toolbar.stopAutoAna(true, false);
        return;
      }
    }
    if (node.numberOfChildren() > 1) {
      // Variation
      List<BoardHistoryNode> subNodes = node.getVariations();
      for (int i = subNodes.size() - 1; i >= 0; i--) {
        analyzeAllNodesAfter(subNodes.get(i));
      }
    } else if (node.numberOfChildren() == 1) {
      analyzeAllNodesAfter(node.next().orElse(null));
    }
  }

  public void clearAnalyzeStatusAfter(BoardHistoryNode node) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      cur.analyzed = false;
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  public void clearDiffAnalyzeStatusAfter(ArrayList<BoardHistoryNode> diffList) {
    for (BoardHistoryNode node : diffList) node.diffAnalyzed = false;
  }

  public void clearBestMovesAfterForFirstEngine(BoardHistoryNode node) {
    {
      Stack<BoardHistoryNode> stack = new Stack<>();
      stack.push(node);
      while (!stack.isEmpty()) {
        BoardHistoryNode cur = stack.pop();
        cur.getData().invalidatePrimaryAnalysis();
        if (cur.numberOfChildren() >= 1) {
          for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
            stack.push(cur.getVariations().get(i));
        }
      }
    }
  }

  public void clearBestMovesAfter(BoardHistoryNode node) {
    clearBestMovesAfterForFirstEngine(node);
    if (Lizzie.config.isDoubleEngineMode()) clearBestMovesAfterForSecondEngine(node);
  }

  public void clearBestMovesInfomationAfter(BoardHistoryNode node) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      if (cur.getData().getPlayouts() > 0) clearBestMovesInfomation(cur);
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  public void clearBestMovesInfomationAfter2(BoardHistoryNode node) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      if (cur.getData().getPlayouts2() > 0) clearbestmovesInfomation2(cur);
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  public void clearBestMovesInfomation(BoardHistoryNode node) {
    synchronized (node.getData()) {
      node.getData().clearPrimaryEvaluationState();
      node.nodeInfo = new NodeInfo();
    }
  }

  public void clearbestmovesInfomation2(BoardHistoryNode node) {
    synchronized (node.getData()) {
      node.getData().clearSecondaryEvaluationState();
      node.nodeInfo2 = new NodeInfo();
    }
  }

  public synchronized void clearNodeInfo(BoardHistoryNode node) {
    // Structural/settings edits invalidate the old traversal, including already-stacked branches.
    movelistRefreshEpoch++;
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      // An update between or during these would fill only some of them, and then be skipped.
      synchronized (cur.getData()) {
        cur.nodeInfo = new NodeInfo();
        cur.nodeInfoMain = new NodeInfo();
        if (Lizzie.config.isDoubleEngineMode()) {
          cur.nodeInfo2 = new NodeInfo();
          cur.nodeInfoMain2 = new NodeInfo();
        }
      }
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  public void resetbestmoves(BoardHistoryNode node) {
    // if (node.getData().moveNumber <= movenumber) {
    if (node.getData().getPlayouts() > 0) node.getData().tryToClearBestMoves();
    // }
    if (node.numberOfChildren() > 1) {
      // Variation
      for (BoardHistoryNode sub : node.getVariations()) {
        resetbestmoves(sub);
      }
    } else if (node.numberOfChildren() == 1) {
      resetbestmoves(node.next().orElse(null));
    }
  }

  public void clearBestMovesAfterForSecondEngine(BoardHistoryNode node) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      cur.getData().invalidateSecondaryAnalysis();
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  public void clearbestmoves() {
    history.getCurrentHistoryNode().getData().invalidatePrimaryAnalysis();
    if (Lizzie.config.isDoubleEngineMode()) clearbestmoves2();
  }

  public void clearbestmoves2() {
    history.getCurrentHistoryNode().getData().invalidateSecondaryAnalysis();
  }

  public void savelistforswitch() {
    tempmovelist = getMoveList();
  }

  public void savelist(int movenumber) {
    tempmovelist = getMoveList();
    int length = tempmovelist.size() - movenumber;
    for (int i = 0; i < length; i++) {
      tempmovelist.remove(0);
    }
  }

  public synchronized ArrayList<Movelist> saveListForEdit() {
    return saveListForEdit(captureEditState());
  }

  private synchronized ArrayList<Movelist> saveListForEdit(GameStateSnapshot snapshot) {
    stateBeforeEdit = snapshot;
    tempmovelist = getMoveList();
    tempallmovelist = getallmovelist();
    tempallmovelist.addAll(startStones());
    stateAfterEdit = null;
    tempmovelist2 = new ArrayList<Movelist>();
    return tempmovelist;
  }

  public synchronized void cleanedittemp() {
    stateBeforeEdit = null;
    stateAfterEdit = null;
    tempmovelist2 = new ArrayList<Movelist>();
    tempmovelist = new ArrayList<Movelist>();
  }

  public synchronized void clearEditStuff() {
    stateAfterEdit = null;
    stateBeforeEdit = null;
    tempmovelist.clear();
    tempmovelist2.clear();
  }

  public synchronized boolean canUndoEdit() {
    return stateBeforeEdit != null;
  }

  public synchronized boolean canRedoEdit() {
    return stateAfterEdit != null;
  }

  public void cleanedit() {
    restoreEditState(false);
  }

  public void reedit() {
    restoreEditState(true);
  }

  private void restoreEditState(boolean redo) {
    PonderResume resumeAnalysis;
    GameInfo info;
    synchronized (this) {
      GameStateSnapshot target = redo ? stateAfterEdit : stateBeforeEdit;
      if (target == null) return;
      // A web move accepted before this swap must be in the return snapshot. Once the
      // replacement is installed, requests carrying the previous history are rejected.
      resumeAnalysis = capturePonderForHistoryReplacement();
      GameStateSnapshot current = captureEditState();
      current.setupEditGame = target.setupEditGame;
      if (target.onlineHistory != null) {
        // Rebuild restore caches using the current matching policy, including newly received moves.
        target.history = target.onlineHistory.copyForRestore(null);
        target.onlineHistory = null;
      }
      target.history.keepCurrentGameInfoAndRules(history);
      info = installGameState(target, false);
      stateBeforeEdit = redo ? current : null;
      stateAfterEdit = redo ? null : current;
      if (redo) tempmovelist2 = new ArrayList<>();
      else tempmovelist = new ArrayList<>();
    }
    refreshRestoredGame(info);
    if (Lizzie.frame != null) {
      Lizzie.frame.clearTryPlay();
      Lizzie.frame.synchronizeRestoredGame(resumeAnalysis);
    }
  }

  public void resetlistforeditmode() {
    setMoveList(tempmovelist, false);
  }

  public void setlistforeditmode1() {
    tempmovelist = getMoveList();
  }

  public void setlistforeditmode2() {
    setMoveList(tempmovelist, false);
  }

  public void setlist(ArrayList<Movelist> list) {
    setMoveList(list, false);
  }

  public void setlist() {
    setMoveList(tempmovelist, false);
  }

  public void setlistforswitch() {
    setMoveList(tempmovelist, false);
    tempmovelist.clear();
  }

  /** Valid dimensions for the int-indexed board arrays; not an engine capability/heap budget. */
  public static boolean isValidBoardSize(int width, int height) {
    return width >= 2 && height >= 2 && (long) width * height <= Integer.MAX_VALUE - 8L;
  }

  /**
   * Open board again when the SZ property is setup by sgf
   *
   * @param size
   */
  public void reopen(int width, int height) {
    reopen(width, height, false, true, KeptKomi.NONE);
  }

  /** The same for the screen reader, which reads a game of another size from now on. */
  public void reopenForReadBoard(int width, int height) {
    reopen(width, height, false, true, KeptKomi.OTHER_GAME);
  }

  /**
   * Gives the board the size of the online game that is being followed, and goes on following.
   *
   * @param keepsKomi whether the user chose the komi for that game
   */
  public void reopenForOnline(int width, int height, boolean keepsKomi) {
    reopen(width, height, false, false, keepsKomi ? KeptKomi.OTHER_GAME : KeptKomi.NONE);
  }

  /**
   * Like {@link #reopen}, but only while the board has nothing to keep. The check and the change are
   * one step, so a game that another thread has just loaded stays. So does a komi that no engine
   * gave the board.
   *
   * @return whether the board was opened again
   */
  public boolean reopenIfEmpty(int width, int height) {
    return reopen(width, height, true, true, KeptKomi.OWN);
  }

  private boolean reopen(
      int width,
      int height,
      boolean onlyIfEmpty,
      boolean endsOnlineGame,
      KeptKomi keptKomi) {
    width = (width >= 2) ? width : 19;
    height = (height >= 2) ? height : 19;

    // Reject unrepresentable arrays before publishing dimensions or replacing Zobrist tables.
    if (!isValidBoardSize(width, height))
      throw new IllegalArgumentException("Board dimensions exceed the array index range");

    boolean resizeNeeded;
    boolean follows;
    EngineForwardingPlan forwarding;
    synchronized (this) {
      resizeNeeded = width != boardWidth || height != boardHeight;
      if (!resizeNeeded || (onlyIfEmpty && !hasNothingToKeep())) {
        return false;
      }
      boardWidth = width;
      boardHeight = height;
      Zobrist.init();
      forwarding = clearBoardState(false, endsOnlineGame, keptKomi);
      follows = followsAnEarlierBoard();
      forceRefresh = true;
      forceRefresh2 = true;
    }
    // Engine forwarding and render work run outside the board monitor (no board -> engine lock
    // nesting); resize stays on the mutation-captured occupancy plan.
    if (!follows) forwarding.withEngineResize(boardWidth, boardHeight);
    forwarding.forward();
    Lizzie.frame.redrawBoardrendererBackground();
    Lizzie.frame.refresh();
    return true;
  }

  /**
   * Empties the board at this size and puts a whole game on it in one step. Whoever takes the board
   * lock finds the game before or the game after, never the empty board between them.
   */
  void replaceGame(int width, int height, Consumer<BoardHistoryList> game) {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      forwarding =
          width == boardWidth && height == boardHeight
              ? clearBoardState(false)
              : resizeOnlyBoard(width, height, KeptKomi.NONE);
      game.accept(history);
    }
    forwarding.forward();
  }

  public void reopenOnlyBoard(int width, int height) {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      forwarding = resizeOnlyBoard(width, height, KeptKomi.NONE);
    }
    forwarding.forward();
  }

  /**
   * Gives the board the size of an engine, only while it {@linkplain #takesEngineSize takes one}. The
   * check and the change are one step, so a game that another thread has just loaded stays. So does a
   * komi that no engine gave the board.
   *
   * @return the width and height of the board after that step
   */
  public int[] reopenOnlyBoardIfEmpty(int width, int height) {
    EngineForwardingPlan forwarding = EngineForwardingPlan.none();
    int[] size;
    synchronized (this) {
      if (takesEngineSize()) {
        BoardHistoryList replaced = history;
        boolean follows = isOnItsWay();
        forwarding = resizeOnlyBoard(width, height, KeptKomi.OWN);
        if (history != replaced) {
          history.resizedByAnEngineFrom(replaced);
          if (follows) followsAnEarlierBoard();
        }
      }
      size = new int[] {boardWidth, boardHeight};
    }
    forwarding.forward();
    return size;
  }

  /**
   * Handicap and setup stones are in the first node, so a game may have no other. The only copy of
   * a game may also be behind a trial, an undo or a redo. Clearing the board drops them. The board
   * of an online game has the size of its room, also before the first move. Whether the board holds
   * something for a file is another question: {@link GameEditSnapshot#holdsNoGame}. So is whose komi
   * it has: {@link GameInfo#hasOwnKomi}.
   */
  public synchronized boolean hasNothingToKeep() {
    boolean behindTrial = Lizzie.frame != null && Lizzie.frame.getTrialSnapshot() != null;
    return history != null
        && history.isEmptyBoard()
        && !history.getStart().next(true).isPresent()
        && history.noStoneBoard()
        && !behindTrial
        && !canUndoEdit()
        && !canRedoEdit()
        && !LizzieFrame.urlSgf;
  }

  /**
   * Whether an engine may give this board its own size. That starts a new record, so a comment, a
   * mark or a name on the empty board stands against it like a move. The engine then takes the size
   * of the board.
   */
  public synchronized boolean takesEngineSize() {
    return hasNothingToKeep() && GameEditSnapshot.holdsNoGame(history, false);
  }

  /**
   * Whether the primary engine may give this board its own komi. The komi of a game stays, whether
   * or not the file recorded one, and so does a komi that the user chose on an empty board.
   */
  public synchronized boolean takesEngineKomi() {
    return hasNothingToKeep() && !history.getGameInfo().hasOwnKomi();
  }

  /**
   * Gives the board this komi only while it takes one from an engine. The check and the change are
   * one step, so the komi of a game that another thread has just loaded stays.
   *
   * @return the komi of the board after that step
   */
  public synchronized double takeEngineKomi(double komi) {
    GameInfo info = getHistory().getGameInfo();
    if (takesEngineKomi()) info.setKomi(komi);
    return info.getKomi();
  }

  /** Which komi stays when the board is cleared, in place of the one that the engine gives it. */
  private enum KeptKomi {
    /** The cleared board is for another game. */
    NONE,
    /** Only one that belongs to the game. */
    OWN,
    /** Always, but the game does not go on, so its record is over. */
    OTHER_GAME,
    /** Always, because the same game goes on. */
    ANY;

    private boolean keeps(GameInfo info) {
      return switch (this) {
        case NONE -> false;
        case OWN -> info.hasOwnKomi();
        case OTHER_GAME, ANY -> true;
      };
    }
  }

  /** Called under the Board monitor. The caller forwards the plan after releasing it. */
  private EngineForwardingPlan resizeOnlyBoard(int width, int height, KeptKomi keptKomi) {
    width = (width >= 2) ? width : 19;
    height = (height >= 2) ? height : 19;
    if (width == boardWidth && height == boardHeight) return EngineForwardingPlan.none();
    boardWidth = width;
    boardHeight = height;
    Zobrist.init();
    EngineForwardingPlan forwarding = clearBoardState(false, true, keptKomi);
    forceRefresh = true;
    forceRefresh2 = true;
    return forwarding;
  }

  public void open(int width, int height) {
    width = (width >= 2) ? width : 19;
    height = (height >= 2) ? height : 19;

    if (width != boardWidth || height != boardHeight) {
      boardWidth = width;
      boardHeight = height;
      Zobrist.init();
      // mvnumber = new int[boardHeight * boardWidth];
      clearHasDrawBackground();
      // Lizzie.leelaz.boardSize(boardWidth, boardHeight);
      forceRefresh = true;
      forceRefresh2 = true;
    }
  }

  public void clearHasDrawBackground() {
    LizzieFrame.boardRenderer.hasDrawBackground = new boolean[boardHeight * boardWidth];
    if (LizzieFrame.boardRenderer2 != null)
      LizzieFrame.boardRenderer2.hasDrawBackground = new boolean[boardHeight * boardWidth];
  }

  public boolean isForceRefresh() {
    return forceRefresh;
  }

  public boolean isForceRefresh2() {
    return forceRefresh2;
  }

  public void setForceRefresh(boolean forceRefresh) {
    this.forceRefresh = forceRefresh;
  }

  public void setForceRefresh2(boolean forceRefresh) {
    this.forceRefresh2 = forceRefresh;
  }

  /**
   * The comment. Thread safe
   *
   * @param comment the comment of stone
   */
  public void comment(String comment) {
    BoardData data;
    synchronized (this) {
      data = history.getData();
    }
    data.setAuthoredComment(comment);
  }

  /**
   * Update the move number. Thread safe
   *
   * @param moveNumber the move number of stone
   */
  public synchronized void moveNumber(int moveNumber) {
    history.moveNumber(moveNumber);
  }

  /**
   * Add a stone to the board representation. Thread safe
   *
   * @param x x coordinate
   * @param y y coordinate
   * @param color the type of stone to place
   */
  public void addStone(int x, int y, Stone color) {
    synchronized (this) {
      if (!isValid(x, y) || history.getStones()[getIndex(x, y)] != Stone.EMPTY) return;

      Stone[] stones = history.getData().stones;
      Zobrist zobrist = history.getData().zobrist;

      // set the stone at (x, y) to color
      stones[getIndex(x, y)] = color;
      zobrist.toggleStone(x, y, color);

      Lizzie.frame.refresh();
    }
  }

  /**
   * Remove a stone from the board representation. Thread safe
   *
   * @param x x coordinate
   * @param y y coordinate
   * @param color the type of stone to place
   */
  public synchronized void removeStone(int x, int y, Stone color) {
    if (history.removeSetupStone(x, y)) Lizzie.frame.refresh();
  }

  /** Returns whether starting-position setup mode is active. */
  public boolean isSetupMode() {
    return setupMode;
  }

  /** Updates the starting-position setup mode used by the UI input router. */
  public void setSetupMode(boolean setupMode) {
    boolean ended = this.setupMode && !setupMode;
    this.setupMode = setupMode;
    if (ended) EngineManager.setupModeEnded();
  }

  /**
   * Returns the root node when it can be edited safely as a starting position.
   *
   * <p>Setup editing mutates a root snapshot in place, so existing child moves or variations must
   * first go through the explicit conversion flow.
   */
  private BoardHistoryNode rootSetupNode() {
    if (history == null) {
      return null;
    }
    BoardHistoryNode root = history.getStart();
    if (root == null || !root.getData().isSnapshotNode() || root.numberOfChildren() > 0) {
      return null;
    }
    return root;
  }

  /** Places or replaces a setup stone without applying capture, ko, or suicide rules. */
  public boolean setupPlaceStone(int x, int y, Stone color) {
    synchronized (this) {
      if (!isValid(x, y) || color == null || !(color.isBlack() || color.isWhite())) {
        return false;
      }
      BoardHistoryNode root = rootSetupNode();
      if (root == null) {
        return false;
      }
      BoardData data = root.getData();
      int index = getIndex(x, y);
      Stone existing = data.stones[index];
      if (existing == color) {
        return true;
      }
      data.replaceSetupStone(index, color);
      finishRootSetupEdit(root);
      advanceContextRevision();
      Lizzie.frame.refresh();
      return true;
    }
  }

  /** Erases only the selected setup stone from the root starting position. */
  public boolean setupEraseStone(int x, int y) {
    synchronized (this) {
      if (!isValid(x, y)) {
        return false;
      }
      BoardHistoryNode root = rootSetupNode();
      if (root == null) {
        return false;
      }
      BoardData data = root.getData();
      int index = getIndex(x, y);
      Stone existing = data.stones[index];
      if (existing.isEmpty()) {
        return true;
      }
      data.replaceSetupStone(index, Stone.EMPTY);
      finishRootSetupEdit(root);
      advanceContextRevision();
      Lizzie.frame.refresh();
      return true;
    }
  }

  /** Clears all setup stones while preserving game metadata and the selected side to play. */
  public boolean setupClearAll() {
    synchronized (this) {
      BoardHistoryNode root = rootSetupNode();
      if (root == null) {
        return false;
      }
      BoardData data = root.getData();
      boolean changed = false;
      for (int index = 0; index < data.stones.length; index++) {
        Stone existing = data.stones[index];
        if (existing.isEmpty()) {
          continue;
        }
        data.replaceSetupStone(index, Stone.EMPTY);
        changed = true;
      }
      if (changed) {
        finishRootSetupEdit(root);
        advanceContextRevision();
        Lizzie.frame.refresh();
      }
      return true;
    }
  }

  /** Sets which color plays first from the edited starting position. */
  public boolean setupSetSideToPlay(boolean blackToPlay) {
    synchronized (this) {
      BoardHistoryNode root = rootSetupNode();
      if (root == null) {
        return false;
      }
      BoardData data = root.getData();
      if (data.blackToPlay == blackToPlay) {
        return true;
      }
      data.blackToPlay = blackToPlay;
      finishRootSetupEdit(root);
      advanceContextRevision();
      Lizzie.frame.refresh();
      return true;
    }
  }

  private void finishRootSetupEdit(BoardHistoryNode root) {
    BoardData data = root.getData();
    root.updateSetupMetadata(null, SnapshotSetup.points(data, null));
    root.clearAnalysisAfterSetupEdit();
    endScoreOfLostPosition();
  }

  /** Returns whether any variation in the current tree contains a real move or pass. */
  public boolean hasRealMoveOrPassHistory() {
    synchronized (this) {
      if (history == null || history.getStart() == null) {
        return false;
      }
      ArrayDeque<BoardHistoryNode> pending = new ArrayDeque<>();
      pending.push(history.getStart());
      while (!pending.isEmpty()) {
        BoardHistoryNode node = pending.pop();
        BoardData data = node.getData();
        if (data != null && data.isHistoryActionNode() && !data.dummy) {
          return true;
        }
        for (BoardHistoryNode variation : node.getVariations()) {
          pending.push(variation);
        }
      }
      return false;
    }
  }

  /**
   * Converts the displayed position to a root-only snapshot and discards its move tree.
   *
   * <p>The UI owns the destructive-operation confirmation. This method preserves game metadata and
   * non-setup root SGF properties while materializing the displayed stones and side to play.
   */
  public boolean convertCurrentPositionToStartingPosition() {
    synchronized (this) {
      if (history == null
          || history.getStart() == null
          || history.getCurrentHistoryNode() == null
          || history.getData() == null) {
        return false;
      }

      BoardHistoryNode oldRoot = history.getStart();
      BoardData current = history.getData();
      GameInfo gameInfo = history.getGameInfo();
      BoardData startingPosition =
          BoardData.snapshot(
              current.stones,
              Optional.empty(),
              Stone.EMPTY,
              current.blackToPlay,
              current.zobrist,
              0,
              new int[boardWidth * boardHeight],
              0,
              0,
              50,
              0);
      startingPosition.setProperties(oldRoot.getData().getProperties());
      startingPosition.setAuthoredComment(oldRoot.getData().authoredComment());

      BoardHistoryList converted = new BoardHistoryList(startingPosition);
      converted.getStart().updateSetupMetadata(null, SnapshotSetup.points(startingPosition, null));
      converted.setGameInfo(gameInfo);
      converted.restoreSessionRulesTarget(history.captureSessionRules());
      setHistory(converted);
      advanceContextRevision();
      Lizzie.frame.refresh();
      return true;
    }
  }

  /**
   * Add a key and value to node
   *
   * @param key
   * @param value
   */
  public synchronized void addNodeProperty(String key, String value) {
    history.addNodeProperty(key, value);
  }

  /**
   * Add a keys and values to node
   *
   * @param properties
   */
  public void addNodeProperties(Map<String, List<String>> properties) {
    synchronized (this) {
      history.getData().addProperties(properties);
    }
  }

  /**
   * The pass. Thread safe
   *
   * @param color the type of pass
   */
  public void pass(Stone color) {
    pass(color, false, false, false);
  }

  public void pass(Stone color, boolean newBranch) {
    pass(color, newBranch, false, false);
  }

  public void pass(Stone color, boolean newBranch, boolean dummy) {
    pass(color, newBranch, dummy, false);
  }

  /**
   * Commits one PK-engine pass without invoking the normal interactive-board side effects.
   *
   * <p>The engine-game transaction owns the surrounding cancellation/mutation fence. This method
   * only mutates the captured history node; it deliberately does not send engine commands, touch
   * countdowns/read-board state, refresh Swing components, or play sounds. Those fallible actions
   * are issued after the transaction publishes its post-move token.
   */
  public synchronized EngineGameMoveCommit commitEngineGamePass(
      BoardHistoryList expectedHistory,
      BoardHistoryNode expectedNode,
      boolean expectedBlackToPlay,
      Stone color) {
    return commitEngineGamePass(
        expectedHistory,
        expectedNode,
        expectedBlackToPlay,
        color,
        Lizzie.config != null && Lizzie.config.newMoveNumberInBranch);
  }

  public synchronized EngineGameMoveCommit commitEngineGamePass(
      BoardHistoryList expectedHistory,
      BoardHistoryNode expectedNode,
      boolean expectedBlackToPlay,
      Stone color,
      boolean newMoveNumberInBranch) {
    if (expectedHistory == null) {
      return null;
    }
    synchronized (expectedHistory) {
      if (setupMode
          || history != expectedHistory
          || expectedHistory.getCurrentHistoryNode() != expectedNode
          || expectedHistory.isBlacksTurn() != expectedBlackToPlay
          || (color != Stone.BLACK && color != Stone.WHITE)
          || (color == Stone.BLACK) != expectedBlackToPlay) {
        return null;
      }
      int expectedMoveNumber = expectedHistory.getMoveNumber();
      List<BoardHistoryNode> previousChildren = new ArrayList<>(expectedNode.variations);
      expectedHistory.passForEngineGame(color, newMoveNumberInBranch);
      BoardHistoryNode committed = expectedHistory.getCurrentHistoryNode();
      boolean valid =
          committed != expectedNode
              && expectedHistory.getMoveNumber() == expectedMoveNumber + 1
              && expectedHistory.isBlacksTurn() != expectedBlackToPlay
              && committed.getData().isPassNode();
      if (!valid) {
        rollbackRejectedEngineGameHistoryAdvance(
            expectedHistory, expectedNode, committed, previousChildren);
        return null;
      }
      return new EngineGameMoveCommit(committed, !previousChildren.contains(committed));
    }
  }

  /** See {@link #commitEngineGamePass(BoardHistoryList, BoardHistoryNode, boolean, Stone)}. */
  public synchronized EngineGameMoveCommit commitEngineGamePlace(
      BoardHistoryList expectedHistory,
      BoardHistoryNode expectedNode,
      boolean expectedBlackToPlay,
      int x,
      int y,
      Stone color,
      boolean noCapture,
      boolean canSuicidal) {
    return commitEngineGamePlace(
        expectedHistory,
        expectedNode,
        expectedBlackToPlay,
        x,
        y,
        color,
        noCapture,
        canSuicidal,
        Lizzie.config != null && Lizzie.config.newMoveNumberInBranch);
  }

  public synchronized EngineGameMoveCommit commitEngineGamePlace(
      BoardHistoryList expectedHistory,
      BoardHistoryNode expectedNode,
      boolean expectedBlackToPlay,
      int x,
      int y,
      Stone color,
      boolean noCapture,
      boolean canSuicidal,
      boolean newMoveNumberInBranch) {
    if (expectedHistory == null) {
      return null;
    }
    synchronized (expectedHistory) {
      if (setupMode
          || history != expectedHistory
          || expectedHistory.getCurrentHistoryNode() != expectedNode
          || expectedHistory.isBlacksTurn() != expectedBlackToPlay
          || (color != Stone.BLACK && color != Stone.WHITE)
          || (color == Stone.BLACK) != expectedBlackToPlay
          || !isValid(x, y)) {
        return null;
      }
      int expectedMoveNumber = expectedHistory.getMoveNumber();
      List<BoardHistoryNode> previousChildren = new ArrayList<>(expectedNode.variations);
      expectedHistory.placeForEngineGame(
          x, y, color, noCapture, canSuicidal, newMoveNumberInBranch);
      BoardHistoryNode committed = expectedHistory.getCurrentHistoryNode();
      Optional<int[]> lastMove = committed == null ? Optional.empty() : committed.getData().lastMove;
      boolean valid =
          committed != expectedNode
              && expectedHistory.getMoveNumber() == expectedMoveNumber + 1
              && expectedHistory.isBlacksTurn() != expectedBlackToPlay
              && lastMove.isPresent()
              && lastMove.get()[0] == x
              && lastMove.get()[1] == y;
      if (!valid) {
        rollbackRejectedEngineGameHistoryAdvance(
            expectedHistory, expectedNode, committed, previousChildren);
        return null;
      }
      return new EngineGameMoveCommit(committed, !previousChildren.contains(committed));
    }
  }

  private void rollbackRejectedEngineGameHistoryAdvance(
      BoardHistoryList history,
      BoardHistoryNode expectedNode,
      BoardHistoryNode rejectedNode,
      List<BoardHistoryNode> previousChildren) {
    history.setHead(expectedNode);
    if (rejectedNode == null
        || rejectedNode == expectedNode
        || previousChildren.contains(rejectedNode)) {
      return;
    }
    for (int index = 0; index < expectedNode.variations.size(); index++) {
      if (expectedNode.variations.get(index) == rejectedNode) {
        expectedNode.deleteChild(index);
        return;
      }
    }
  }

  /**
   * Rolls back a just-committed PK move when its paired PRIMARY publication loses ownership. The
   * rollback is intentionally exact: it never rewinds a board that another actor advanced.
   */
  public synchronized boolean rollbackEngineGameMove(
      BoardHistoryList expectedHistory,
      BoardHistoryNode expectedPreviousNode,
      EngineGameMoveCommit expectedCommit) {
    if (expectedHistory == null) {
      return false;
    }
    synchronized (expectedHistory) {
      BoardHistoryNode expectedCommittedNode = expectedCommit == null ? null : expectedCommit.node;
      if (history != expectedHistory
          || expectedCommit == null
          || expectedHistory.getCurrentHistoryNode() != expectedCommittedNode
          || expectedCommittedNode.previous().orElse(null) != expectedPreviousNode) {
        return false;
      }
      if (!expectedHistory.previous().isPresent()
          || expectedHistory.getCurrentHistoryNode() != expectedPreviousNode) {
        return false;
      }
      if (expectedCommit.createdNode) {
        for (int index = 0; index < expectedPreviousNode.variations.size(); index++) {
          if (expectedPreviousNode.variations.get(index) == expectedCommittedNode) {
            expectedPreviousNode.deleteChild(index);
            break;
          }
        }
      }
      return true;
    }
  }

  public void editmovelist(ArrayList<Movelist> movelist, int[] coords, int x, int y) {
    //   int lenth = movelist.size();
    for (Movelist move : movelist) {
      if (move.x == coords[0] && move.y == coords[1]) {
        move.x = x;
        move.y = y;
        break;
      }
    }
    // movelist.get(lenth - movenum).x = x;
    // movelist.get(lenth - movenum).y = y;
  }

  public void editmovelistswitch(ArrayList<Movelist> movelist, int[] coords) {
    for (Movelist move : movelist) {
      if (move.x == coords[0] && move.y == coords[1]) {
        move.isblack = !move.isblack;
        break;
      }
    }
    //  movelist.get(lenth - movenum).isblack = !movelist.get(lenth - movenum).isblack;
  }

  public void editmovelistdelete(ArrayList<Movelist> movelist, int[] coords) {
    for (Movelist move : movelist) {
      if (move.x == coords[0] && move.y == coords[1]) {
        movelist.remove(move);
        break;
      }
    }
    //  movelist.remove(lenth - movenum);
  }

  public synchronized void resetMoveList(ArrayList<Movelist> moveList) {
    setMoveList(moveList, false);
  }

  public synchronized void resetMoves() {
    ArrayList<Movelist> mv = Lizzie.board.getMoveList();
    setMoveList(mv, false);
  }

  public void setMoveList(ArrayList<Movelist> movelist, boolean noCommand) {
    boolean oriPlaySound = Lizzie.config.playSound;
    Lizzie.config.playSound = false;
    Lizzie.board.isLoadingFile = true;
    while (previousMove(false))
      ;
    Lizzie.board.isLoadingFile = false;
    int lenth = movelist.size();
    for (int i = 0; i < lenth; i++) {
      Movelist move = movelist.get(lenth - 1 - i);
      if (!move.ispass) {
        if (noCommand) {
          history.place(move.x, move.y, move.isblack ? Stone.BLACK : Stone.WHITE);
        } else {
          if (history.getStones()[getIndex(move.x, move.y)] != Stone.EMPTY)
            feedEngineForMainlineMove(
                move.isblack ? Stone.BLACK : Stone.WHITE, convertCoordinatesToName(move.x, move.y));
          else place(move.x, move.y, move.isblack ? Stone.BLACK : Stone.WHITE);
        }
      } else {
        if (noCommand) {
          history.pass(move.isblack ? Stone.BLACK : Stone.WHITE);
        } else {
          pass(move.isblack ? Stone.BLACK : Stone.WHITE);
        }
      }
    }
    Lizzie.config.playSound = oriPlaySound;
  }

  public void setMoveListWithFlatten(
      ArrayList<Movelist> movelist, int flattenNumber, boolean flattenBlackToPlay) {

    boolean oriPlaySound = Lizzie.config.playSound;
    Lizzie.config.playSound = false;
    while (previousMove(false))
      ;
    int lenth = movelist.size();
    for (int i = 0; i < lenth; i++) {
      Movelist move = movelist.get(lenth - 1 - i);
      if (!move.ispass) {
        place(move.x, move.y, move.isblack ? Stone.BLACK : Stone.WHITE);
      } else if (i + 1 > flattenNumber) {
        pass(move.isblack ? Stone.BLACK : Stone.WHITE);
      }
      if (i + 1 == flattenNumber) {
        Lizzie.board.flatten();
        Lizzie.board.getHistory().getData().blackToPlay = flattenBlackToPlay;
      }
    }
    Lizzie.config.playSound = oriPlaySound;
  }

  private boolean isKnownPass(BoardData data) {
    return data != null && data.isPassNode() && !data.dummy;
  }

  private boolean isHistoryAction(BoardData data) {
    return data != null && (data.isMoveNode() || isKnownPass(data));
  }

  private boolean shouldIncludeHistoryMove(BoardData data) {
    return isHistoryAction(data);
  }

  private boolean shouldExportNodeMove(BoardHistoryNode node) {
    return node.previous().isPresent() && shouldIncludeHistoryMove(node.getData());
  }

  private boolean matchesHistoryMoveCoord(BoardData data, int[] coords) {
    return data != null && data.isMoveNode() && data.isSameCoord(coords);
  }

  public ArrayList<Movelist> getallmovelist() {
    ArrayList<Movelist> movelist = new ArrayList<Movelist>();
    // while (nextMove()) ;
    Optional<BoardHistoryNode> node = history.getEnd().now();
    while (node.isPresent()) {
      BoardHistoryNode currentNode = node.get();
      BoardData data = currentNode.getData();
      Optional<int[]> lastMove = data.lastMove;
      if (shouldExportNodeMove(currentNode) && isKnownPass(data)) {
        Movelist move = new Movelist();
        move.ispass = true;
        move.isblack = data.lastMoveColor.isBlack();
        movelist.add(move);
      } else if (shouldExportNodeMove(currentNode) && lastMove.isPresent()) {
        int[] n = lastMove.get();
        Movelist move = new Movelist();
        move.x = n[0];
        move.y = n[1];
        move.ispass = false;
        move.isblack = data.lastMoveColor.isBlack();
        move.movenum = data.moveNumber;
        movelist.add(move);
      }
      node = node.get().previous();
    }
    return movelist;
  }

  /** The stones of the first position, as a list of moves that starts at its end. */
  public ArrayList<Movelist> startStones() {
    BoardHistoryNode start = history.getStart();
    return listStones(start.getData().stones, start, 0, false);
  }

  /**
   * Lists stones of this position that no move has played. The black ones of a handicap, which has
   * two at least, are played first, and then a white one, so that the others do not count. If Black
   * is to play, a white one is played last. A single white stone can only do that if no other black
   * one comes before it, or if White has played already.
   */
  private static ArrayList<Movelist> listStones(
      Stone[] stones, BoardHistoryNode position, int handicap, boolean afterWhite) {
    BoardData data = position.getData();
    List<Movelist> black = listStones(stones, Stone.BLACK, data.zobrist.height());
    List<Movelist> white = listStones(stones, Stone.WHITE, data.zobrist.height());
    int others = handicap < 2 ? black.size() : Math.max(0, black.size() - handicap);
    int blackOnBoard = Collections.frequency(Arrays.asList(data.stones), Stone.BLACK);
    ArrayList<Movelist> listed = new ArrayList<>();
    if (data.blackToPlay
        && !white.isEmpty()
        && (afterWhite || white.size() > 1 || blackOnBoard <= Math.max(1, handicap))) {
      listed.add(white.remove(white.size() - 1));
    }
    listed.addAll(black.subList(0, others));
    listed.addAll(white);
    listed.addAll(black.subList(others, black.size()));
    return listed;
  }

  private static List<Movelist> listStones(Stone[] stones, Stone color, int height) {
    List<Movelist> listed = new ArrayList<>();
    for (int index = 0; index < stones.length; index++) {
      if (stones[index] != color) continue;
      Movelist stone = new Movelist();
      stone.x = index / height;
      stone.y = index % height;
      stone.isblack = color.isBlack();
      listed.add(stone);
    }
    return listed;
  }

  /**
   * The game up to a position, as a list of moves that starts at its end. Played on an empty board,
   * they lead to the same stones and the side to play that the screen shows. Stones that were put
   * on the board in the middle of the game are played there. No move takes stones off it, so after
   * such an edit the list begins with the stones that were left.
   */
  public ArrayList<Movelist> movesOnEmptyBoard(BoardHistoryNode end) {
    ArrayList<Movelist> moves = new ArrayList<>();
    BoardHistoryNode node = end;
    for (; node.previous().isPresent(); node = node.previous().get()) {
      BoardData data = node.getData();
      if (data.isSnapshotNode() || node.hasSetupEdits()) {
        Stone[] before = node.previous().get().getData().stones;
        Stone[] added = stonesAddedTo(before, data.stones);
        if (added == null) break;
        moves.addAll(listStones(added, node, 0, Arrays.asList(before).contains(Stone.WHITE)));
      } else if (isHistoryAction(data)) {
        moves.add(listMove(data));
      }
    }
    moves.addAll(listStones(node.getData().stones, node, countHandicapStones(node), false));
    boolean blackIsNext = moves.isEmpty() || !moves.get(0).isblack;
    if (blackIsNext != end.getData().blackToPlay) {
      Movelist pass = new Movelist();
      pass.ispass = true;
      pass.isblack = blackIsNext;
      moves.add(0, pass);
    }
    return moves;
  }

  /** Null if a stone is gone or has changed its colour. */
  private static Stone[] stonesAddedTo(Stone[] before, Stone[] after) {
    Stone[] added = after.clone();
    for (int index = 0; index < before.length; index++) {
      if (before[index] == Stone.EMPTY) continue;
      if (before[index] != after[index]) return null;
      added[index] = Stone.EMPTY;
    }
    return added;
  }

  public void resendMoveToEngine(Leelaz leelaz, boolean loadEngine) {
    if (KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }
    restoreEnginePosition(leelaz, null, loadEngine, false, false);
  }

  /**
   * Restores the engines of a pair one after the other, so that neither depends on the answers of
   * the other. The secondary, if there is one to restore, goes first: the analysis that the restore
   * of the primary resumes is copied to it. {@code settled} runs once, when both are done: with true
   * if the primary has confirmed the board.
   */
  public void resendMoveToEachEngine(
      Leelaz primary, Leelaz secondary, Consumer<Boolean> settled) {
    long generation = Lizzie.capturePrimaryEngineGeneration(primary);
    Runnable restorePrimary =
        () -> {
          boolean current =
              isCapturedEngineReady(primary)
                  && Lizzie.capturePrimaryEngineGeneration(primary) == generation;
          if (current) resendMoveToEngineAlone(primary, settled);
          else settled.accept(false);
        };
    if (secondary == null) restorePrimary.run();
    else resendMoveToEngineAlone(secondary, confirmed -> restorePrimary.run());
  }

  /**
   * Restores the secondary of a pair whose primary has the board already. {@code settled} runs
   * once: with true if the secondary has confirmed the board.
   */
  public void resendMoveToSecondary(Leelaz secondary, Consumer<Boolean> settled) {
    resendMoveToEngineAlone(secondary, settled);
  }

  /**
   * Restores one engine without the other one of the pair, and reads only its answers. If the board
   * changes before the engine has confirmed it, the new one follows. It waits for another restore
   * that is at work, which would fail if this one replaced its board. {@code settled} runs once:
   * with true when the engine has confirmed the board, with false when no restore can bring it there
   * or a change of the engines sends it the board.
   */
  private void resendMoveToEngineAlone(Leelaz engine, Consumer<Boolean> settled) {
    boolean queued = false;
    try {
      // In the queue even off the event thread: what navigation has queued starts from the board
      // it found, so a restore of a later board must not overtake it.
      synchronized (this) {
        HistoryNavigationRestore restore =
            KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()
                ? null
                : prepareEnginePositionRestore(
                    engine, null, null, false, false, false, null, null, true);
        if (restore != null) {
          HISTORY_RESTORE_EXECUTOR.execute(() -> restoreEngineAlone(engine, restore, settled));
          queued = true;
        } else {
          queued =
              engine.runAfterRestores(
                  () ->
                      HISTORY_RESTORE_EXECUTOR.execute(
                          () -> resendMoveToEngineAlone(engine, settled)));
        }
      }
    } finally {
      if (!queued) settled.accept(false);
    }
  }

  private void restoreEngineAlone(
      Leelaz engine, HistoryNavigationRestore restore, Consumer<Boolean> settled) {
    boolean again = false;
    boolean confirmed = false;
    try {
      confirmed = !restore.execute() && !restore.skipSuccessfulDisposition;
      synchronized (this) {
        again = !restore.capturedPrimaryIsCurrent() && canBeRestoredAgain(engine, restore);
      }
      if (confirmed && !again) restore.applySuccessfulDisposition();
    } catch (RuntimeException failure) {
      again = restore.positionRestore.wasReplaced() && canBeRestoredAgain(engine, restore);
      if (!again) SwingUtilities.invokeLater(() -> showHistoryRestoreFailure(failure));
    } finally {
      if (!again) settled.accept(confirmed);
    }
    if (again) {
      try {
        resendMoveToEngineAlone(engine, settled);
      } catch (RuntimeException failure) {
        SwingUtilities.invokeLater(() -> showHistoryRestoreFailure(failure));
      }
    }
  }

  private synchronized boolean canBeRestoredAgain(Leelaz engine, HistoryNavigationRestore restore) {
    return isCapturedEngineReady(engine)
        && Lizzie.capturePrimaryEngineGeneration(engine) == restore.primaryEngineGeneration;
  }

  private boolean isCapturedEngineReady(Leelaz engine) {
    return Lizzie.board == this
        && (engine == Lizzie.leelaz2
            ? engine.isStarted() && engine.isLoaded()
            : isCapturedPrimaryReady(engine));
  }

  public void resendMoveToEngineFromCurrentRoot(Leelaz leelaz) {
    if (KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }
    restoreEnginePosition(leelaz, null, false, false, true);
  }

  public void resendMoveToEngine(
      Leelaz leelaz,
      boolean loadEngine,
      ExactSnapshotEngineRestore.PreparedRestore preparedRestore) {
    resendMoveToEngine(leelaz, loadEngine, preparedRestore, false);
  }

  public void resendMoveToEngine(
      Leelaz leelaz,
      boolean loadEngine,
      ExactSnapshotEngineRestore.PreparedRestore preparedRestore,
      boolean isEngineGame) {
    if (KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }
    preparedRestore.execute();
    if (loadEngine) {
      Lizzie.initializeAfterVersionCheck(isEngineGame, leelaz);
    }
  }

  public void resendMoveToEngineFromRoot(
      Leelaz engine,
      Leelaz mirrorEngine,
      boolean loadEngine,
      boolean isEngineGame,
      ArrayList<Movelist> moves,
      Double gameKomi) {
    if (KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return;
    }
    Optional<Double> currentGameKomi = Optional.ofNullable(gameKomi);
    currentGameKomi.ifPresent(
        value -> {
          syncRestoreKomi(engine, value);
          if (mirrorEngine != null) {
            syncRestoreKomi(mirrorEngine, value);
          }
        });
    engine.sendCapturedRestoreCommand("clear_board");
    if (mirrorEngine != null) {
      mirrorEngine.sendCapturedRestoreCommand("clear_board");
    }
    replayMovesToCapturedRestoreTarget(engine, moves);
    if (mirrorEngine != null) {
      replayMovesToCapturedRestoreTarget(mirrorEngine, moves);
    }
    if (loadEngine) {
      Lizzie.initializeAfterVersionCheck(isEngineGame, engine);
    }
  }

  /** Sent even if the engine seems to have it: a new process or an analysis can have another. */
  private void syncRestoreKomi(Leelaz engine, double komi) {
    synchronized (engine) {
      engine.sendCapturedRestoreCommand("komi " + (komi == 0.0 ? "0" : komi));
      engine.komi = (float) (komi == 0.0 ? 0.0 : komi);
    }
  }

  public boolean resendCurrentPositionToPrimaryEngine() {
    if (Lizzie.leelaz == null) {
      return false;
    }
    return Lizzie.leelaz.submitOrdinaryLiveBoardForwarding(
        EngineManager.OrdinaryLiveBoardForwardingIntent.of(
            this::forwardCurrentPositionToPrimaryEngine));
  }

  /** Resume on the EDT only after the original primary confirms this exact displayed position. */
  public void restorePositionForPonder(Leelaz primary, PonderResume resume, Runnable confirmed) {
    if (KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()
        || Lizzie.board != this || !isCapturedPrimaryReady(primary) || !resume.isCurrent()) return;
    restoreEnginePosition(primary, null, false, false, false, resume, confirmed);
  }

  /**
   * Restores one immutable snapshot of the current position and waits for strict GTP completion.
   *
   * <p>This is intended for resource handoffs where merely enqueueing ordinary clear/play commands
   * is insufficient. The admission is bound to the captured primary-engine generation; replacement,
   * GTP rejection, or timeout is reported as a failure instead of resuming analysis on a stale
   * position.
   */
  public boolean restoreCurrentPositionToPrimaryEngineExact() {
    Optional<FrozenPrimaryPosition> frozen = freezeCurrentPositionForPrimaryEngineExactRestore();
    if (frozen.isEmpty()) {
      return false;
    }
    return frozen.get().execute();
  }

  /**
   * Freezes immutable board data and primary identity without acquiring an engine admission.
   * Admission is deliberately delayed until {@link FrozenPrimaryPosition#execute()}, so a prior
   * companion-close failure cannot leak a never-executed board-sync lease.
   */
  public Optional<FrozenPrimaryPosition> freezeCurrentPositionForPrimaryEngineExactRestore() {
    Leelaz engine = Lizzie.leelaz;
    if (engine == null || !isCapturedPrimaryReadyForExactRestore(engine)) {
      return Optional.empty();
    }
    long generation = Lizzie.capturePrimaryEngineGeneration(engine);
    if (generation < 0) {
      return Optional.empty();
    }
    return freezeCurrentPositionForPrimaryEngineExactRestore(
        engine, generation, engine.activeComparisonEngine());
  }

  public Optional<FrozenPrimaryPosition> freezeCurrentPositionForPrimaryEngineExactRestore(
      Leelaz engine, long generation, Leelaz mirror) {
    if (engine == null
        || generation < 0
        || !isCapturedPrimaryReadyForExactRestore(engine)
        || Lizzie.capturePrimaryEngineGeneration(engine) != generation
        || engine.activeComparisonEngine() != mirror) {
      return Optional.empty();
    }
    BoardData position;
    ExactSnapshotEngineRestore.FrozenHistoryPosition restorePosition;
    BoardHistoryList capturedHistory;
    BoardHistoryNode capturedCurrentNode;
    long capturedContextRevision;
    int capturedBoardWidth;
    int capturedBoardHeight;
    synchronized (this) {
      if (history == null || history.getData() == null) {
        return Optional.empty();
      }
      capturedHistory = history;
      capturedCurrentNode = history.getCurrentHistoryNode();
      capturedContextRevision = contextRevision;
      capturedBoardWidth = boardWidth;
      capturedBoardHeight = boardHeight;
      position = history.getData().clone();
      position.komi = currentGameKomi(history, position, engine);
      position.setProperty(
          "SZ",
          capturedBoardWidth == capturedBoardHeight
              ? String.valueOf(capturedBoardWidth)
              : capturedBoardWidth + ":" + capturedBoardHeight);
      restorePosition = ExactSnapshotEngineRestore.freezeHistoryPosition(
          capturedCurrentNode,
          history.getGameInfo() == null ? 0 : history.getGameInfo().getHandicap(),
          position.komi);
    }
    if (Lizzie.capturePrimaryEngineGeneration(engine) != generation) {
      return Optional.empty();
    }
    if (engine.activeComparisonEngine() != mirror) {
      return Optional.empty();
    }
    return Optional.of(
        new FrozenPrimaryPosition(
            this,
            engine,
            generation,
            mirror,
            capturedHistory,
            capturedCurrentNode,
            capturedContextRevision,
            capturedBoardWidth,
            capturedBoardHeight,
            position, restorePosition));
  }

  public static final class FrozenPrimaryPosition {
    private final Board owner;
    private final Leelaz engine;
    private final long primaryGeneration;
    private final Leelaz mirror;
    private final BoardHistoryList capturedHistory;
    private final BoardHistoryNode capturedCurrentNode;
    private final long capturedContextRevision;
    private final int capturedBoardWidth;
    private final int capturedBoardHeight;
    private final BoardData position;
    private final ExactSnapshotEngineRestore.FrozenHistoryPosition restorePosition;

    private FrozenPrimaryPosition(
        Board owner,
        Leelaz engine,
        long primaryGeneration,
        Leelaz mirror,
        BoardHistoryList capturedHistory,
        BoardHistoryNode capturedCurrentNode,
        long capturedContextRevision,
        int capturedBoardWidth,
        int capturedBoardHeight,
        BoardData position, ExactSnapshotEngineRestore.FrozenHistoryPosition restorePosition) {
      this.owner = owner;
      this.engine = engine;
      this.primaryGeneration = primaryGeneration;
      this.mirror = mirror;
      this.capturedHistory = capturedHistory;
      this.capturedCurrentNode = capturedCurrentNode;
      this.capturedContextRevision = capturedContextRevision;
      this.capturedBoardWidth = capturedBoardWidth;
      this.capturedBoardHeight = capturedBoardHeight;
      this.position = position;
      this.restorePosition = restorePosition;
    }

    /** Captures admission after companion close, then executes a strict ACK-backed restore. */
    public boolean execute() {
      return execute(() -> true);
    }

    /** {@code isWanted} is asked once the engine counts as being restored; see clear. */
    public boolean execute(BooleanSupplier isWanted) {
      if (Lizzie.board != owner
          || Lizzie.capturePrimaryEngineGeneration(engine) != primaryGeneration
          || engine.activeComparisonEngine() != mirror) {
        return false;
      }
      Leelaz.ExactSnapshotRestoreAdmission admission =
          engine.captureHistoryNavigationExactSnapshotRestoreAdmission(mirror);
      ExactSnapshotEngineRestore.PreparedRestore prepared =
          restorePosition.prepare(admission);
      Leelaz.PositionRestore confirmation = engine.capturePositionRestore(mirror);
      if (Lizzie.board != owner
          || Lizzie.capturePrimaryEngineGeneration(engine) != primaryGeneration
          || engine.activeComparisonEngine() != mirror
          || !isWanted.getAsBoolean()) {
        prepared.discard();
        confirmation.cancel();
        return false;
      }
      Runnable notSent = owner.boardIsBeingSent();
      try {
        confirmation.execute(prepared::execute, prepared::discard);
      } catch (RuntimeException | Error failure) {
        if (!confirmation.hasSent()) notSent.run();
        throw failure;
      }
      CompletableFuture<Void> confirmed = new CompletableFuture<>();
      confirmation.confirm(
          () -> confirmed.complete(null),
          detail -> confirmed.completeExceptionally(new IllegalStateException(detail)));
      confirmed.join();
      return true;
    }

    /** The current import owner calls this only after execute and its context checks succeed. */
    public boolean completeEngineAlignment() {
      if (!matchesCurrentBoardAndPrimary()) return false;
      synchronized (owner) {
        if (owner.history != capturedHistory
            || owner.contextRevision != capturedContextRevision
            || capturedHistory.getCurrentHistoryNode() != capturedCurrentNode) return false;
        owner.completeEngineAlignment(
            capturedHistory.getStart(), capturedCurrentNode, capturedContextRevision);
        Leelaz.askForAwaitedMove();
        return true;
      }
    }

    /**
     * Returns whether the acknowledged snapshot is still the displayed position.
     *
     * <p>The board monitor makes the identity/revision/data comparison atomic with navigation.
     * Primary identity is checked on both sides without nesting the primary-engine lock under the
     * board lock.
     */
    public boolean matchesCurrentBoardAndPrimary() {
      return engine.isStillBeside(mirror)
          && matchesCurrentBoardWithAnyPartner()
          && engine.isStillBeside(mirror);
    }

    /** The same, whichever engine is beside the primary by now. */
    public boolean matchesCurrentBoardWithAnyPartner() {
      if (Lizzie.board != owner
          || Lizzie.capturePrimaryEngineGeneration(engine) != primaryGeneration) {
        return false;
      }
      boolean matches;
      synchronized (owner) {
        matches = owner.contextRevision == capturedContextRevision && isShown();
      }
      return matches
          && Lizzie.board == owner
          && Lizzie.capturePrimaryEngineGeneration(engine) == primaryGeneration;
    }

    /** Whether the board shows this position, also if the user has been elsewhere in between. */
    public boolean isShown() {
      synchronized (owner) {
        BoardHistoryList currentHistory = owner.history;
        BoardData current = currentHistory == null ? null : currentHistory.getData();
        return Lizzie.board == owner
            && currentHistory == capturedHistory
            && currentHistory != null
            && currentHistory.getCurrentHistoryNode() == capturedCurrentNode
            && current != null
            && current.blackToPlay == position.blackToPlay
            && Double.compare(currentGameKomi(currentHistory, current, engine), position.komi) == 0
            && java.util.Objects.equals(current.zobrist, position.zobrist)
            && Arrays.equals(current.stones, position.stones)
            && Board.boardWidth == capturedBoardWidth
            && Board.boardHeight == capturedBoardHeight;
      }
    }

    /** Whether both are the same position of the same record. */
    public boolean isSameAs(FrozenPrimaryPosition other) {
      return other != null
          && capturedHistory == other.capturedHistory
          && capturedCurrentNode == other.capturedCurrentNode
          && position.blackToPlay == other.position.blackToPlay
          && Double.compare(position.komi, other.position.komi) == 0
          && java.util.Objects.equals(position.zobrist, other.position.zobrist)
          && Arrays.equals(position.stones, other.position.stones)
          && capturedBoardWidth == other.capturedBoardWidth
          && capturedBoardHeight == other.capturedBoardHeight;
    }

    /** Captures the latest displayed position while retaining the original primary incarnation. */
    public Optional<FrozenPrimaryPosition> recaptureCurrentPositionForSamePrimary() {
      if (Lizzie.board != owner) {
        return Optional.empty();
      }
      return owner.freezeCurrentPositionForPrimaryEngineExactRestore(
          engine, primaryGeneration, engine.activeComparisonEngine());
    }

  }

  private static double currentGameKomi(
      BoardHistoryList history, BoardData current, Leelaz engine) {
    // BoardData.komi describes retained analysis, even after its evaluation was cleared.
    // A live-game restore must use the editable game's komi without rewriting that provenance.
    if (history.getGameInfo() != null) return history.getGameInfo().getKomi();
    if (current.komi != -999) return current.komi;
    return Float.isNaN(engine.komi) ? 0.0 : engine.komi;
  }

  private boolean isCapturedPrimaryReadyForExactRestore(Leelaz engine) {
    return engine == Lizzie.leelaz && isPrimaryEngineReady();
  }

  private boolean forwardCurrentPositionToPrimaryEngine() {
    if (!isPrimaryEngineReady()) {
      return false;
    }
    resendMoveToEngine(Lizzie.leelaz, false);
    return true;
  }

  private boolean submitOrdinaryEngineForwarding(Leelaz engine, Supplier<Boolean> action) {
    if (engine == null || isCollectingReadBoardSync()) {
      return false;
    }
    return engine.submitOrdinaryLiveBoardForwarding(
        EngineManager.OrdinaryLiveBoardForwardingIntent.of(action));
  }

  public boolean trySyncCurrentPositionToPrimaryEngineIncrementally(
      BoardData previousPosition, int previousBoardWidth, int previousBoardHeight) {
    return submitOrdinaryEngineForwarding(
        Lizzie.leelaz,
        () ->
            forwardCurrentPositionToPrimaryEngineIncrementally(
                previousPosition, previousBoardWidth, previousBoardHeight));
  }

  private boolean forwardCurrentPositionToPrimaryEngineIncrementally(
      BoardData previousPosition, int previousBoardWidth, int previousBoardHeight) {
    if (previousPosition == null || !isPrimaryEngineReady() || isEngineAlignmentPending()) {
      return false;
    }
    if (previousBoardWidth != boardWidth || previousBoardHeight != boardHeight) {
      return false;
    }
    BoardHistoryList currentHistory = getHistory();
    if (currentHistory == null) {
      return false;
    }
    BoardData currentPosition = currentHistory.getData();
    if (matchesEnginePosition(previousPosition, currentPosition)) {
      syncPrimaryEngineKomiToCurrentGame();
      return true;
    }
    BoardHistoryNode previousNode = currentHistory.getCurrentHistoryNode().previous().orElse(null);
    if (previousNode == null || !matchesEnginePosition(previousPosition, previousNode.getData())) {
      return false;
    }
    BoardHistoryNode current = currentHistory.getCurrentHistoryNode();
    if (current.requiresEngineSnapshot()) {
      return false;
    }
    syncPrimaryEngineKomiToCurrentGame();
    return playHistoryActionToPrimaryEngine(currentPosition);
  }

  private void syncPrimaryEngineKomiToCurrentGame() {
    BoardHistoryList currentHistory = getHistory();
    if (Lizzie.leelaz == null
        || currentHistory == null
        || currentHistory.getGameInfo() == null) {
      return;
    }
    Lizzie.leelaz.syncKomiForCurrentGame(currentHistory.getGameInfo().getKomi());
  }

  private Optional<Double> captureCurrentGameKomi() {
    BoardHistoryList currentHistory = getHistory();
    if (currentHistory == null || currentHistory.getGameInfo() == null) {
      return Optional.empty();
    }
    return Optional.of(currentHistory.getGameInfo().getKomi());
  }

  private boolean isPrimaryEngineReady() {
    return Lizzie.leelaz != null
        && !EngineManager.isEmpty
        && Lizzie.leelaz.isStarted()
        && Lizzie.leelaz.isLoaded();
  }

  private boolean matchesEnginePosition(BoardData left, BoardData right) {
    return left != null
        && right != null
        && left.getNodeKind() == right.getNodeKind()
        && left.moveNumber == right.moveNumber
        && left.lastMoveColor == right.lastMoveColor
        && left.blackToPlay == right.blackToPlay
        && left.blackCaptures == right.blackCaptures
        && left.whiteCaptures == right.whiteCaptures
        && matchesLastMove(left, right)
        && Arrays.equals(left.stones, right.stones);
  }

  private boolean matchesLastMove(BoardData left, BoardData right) {
    if (left.lastMove.isPresent() != right.lastMove.isPresent()) {
      return false;
    }
    if (!left.lastMove.isPresent()) {
      return true;
    }
    return Arrays.equals(left.lastMove.get(), right.lastMove.get());
  }

  private boolean playHistoryActionToPrimaryEngine(BoardData data) {
    if (data == null) {
      return false;
    }
    if (Lizzie.leelaz.width != boardWidth || Lizzie.leelaz.height != boardHeight) {
      Lizzie.leelaz.boardSizeForEngine(boardWidth, boardHeight);
    }
    if (data.isMoveNode() && data.lastMove.isPresent()) {
      int[] lastMove = data.lastMove.get();
      Lizzie.leelaz.playMove(
          data.lastMoveColor,
          convertCoordinatesToName(lastMove[0], lastMove[1]),
          true,
          data.blackToPlay);
      return true;
    }
    if (isKnownPass(data)) {
      Lizzie.leelaz.playMove(data.lastMoveColor, "pass", true, data.blackToPlay);
      return true;
    }
    return false;
  }

  private void sendEngineMove(Leelaz leelaz, boolean black, String move) {
    leelaz.sendCommand("play " + (black ? "B" : "W") + " " + move);
  }

  private void sendEngineMoveWithoutMirror(Leelaz leelaz, boolean black, String move) {
    leelaz.sendCommandNoLeelaz2("play " + (black ? "B" : "W") + " " + move);
  }

  private Leelaz resolveReplayMirrorEngine(Leelaz engine) {
    if (engine == null || Lizzie.config == null || !Lizzie.config.isDoubleEngineMode()) {
      return null;
    }
    if (Lizzie.leelaz == null || Lizzie.leelaz2 == null || Lizzie.leelaz == Lizzie.leelaz2) {
      return null;
    }
    if (engine == Lizzie.leelaz2) {
      return Lizzie.leelaz;
    }
    return null;
  }

  private Leelaz captureHistoryNavigationMirrorEngine(Leelaz engine) {
    return engine == null ? null : engine.activeComparisonEngine();
  }

  public ArrayList<Movelist> getMoveList() {
    ArrayList<Movelist> movelist = new ArrayList<Movelist>();
    BoardHistoryNode node = history.getCurrentHistoryNode();
    while (node.previous().isPresent()) {
      BoardData data = node.getData();
      if (isHistoryAction(data)) movelist.add(listMove(data));
      node = node.previous().get();
    }
    return movelist;
  }

  private static Movelist listMove(BoardData data) {
    Movelist move = new Movelist();
    move.isblack = data.lastMoveColor.isBlack();
    move.ispass = !data.isMoveNode();
    if (!move.ispass) {
      int[] at = data.lastMove.get();
      move.x = at[0];
      move.y = at[1];
      move.movenum = data.moveNumber;
    }
    return move;
  }

  public ArrayList<Movelist> getmovelistForSaveLoad() {
    ArrayList<Movelist> movelist = new ArrayList<Movelist>();
    Optional<BoardHistoryNode> node = history.getCurrentHistoryNode().now();
    try {
      if (node.get().topOfFatherBranch2().variations.get(0).getData().dummy)
        node = node.get().topOfFatherBranch2().previous();
    } catch (Exception e) {
    }
    while (node.isPresent()) {
      BoardHistoryNode currentNode = node.get();
      BoardData data = currentNode.getData();
      Optional<int[]> lastMove = data.lastMove;
      if (shouldExportNodeMove(currentNode) && isKnownPass(data)) {
        Movelist move = new Movelist();
        move.ispass = true;
        move.isblack = data.lastMoveColor.isBlack();
        movelist.add(move);
      } else if (shouldExportNodeMove(currentNode) && lastMove.isPresent()) {
        int[] n = lastMove.get();
        Movelist move = new Movelist();
        move.x = n[0];
        move.y = n[1];
        move.ispass = false;
        move.isblack = data.lastMoveColor.isBlack();
        move.movenum = data.moveNumber;
        movelist.add(move);
      }
      node = node.get().previous();
    }
    return movelist;
  }

  public Stone getstonestat(int coords[]) {
    Stone stones[] = history.getData().stones.clone();
    return stones[getIndex(coords[0], coords[1])];
  }

  public int getmovenumber(int coords[]) {
    Stone stones[] = history.getData().stones.clone();
    if (!stones[getIndex(coords[0], coords[1])].isBlack()
        && !stones[getIndex(coords[0], coords[1])].isWhite()) {
      return -1;
    }
    int mvnumbers = -1;
    //    try {
    //      mvnumbers = mvnumber[getIndex(coords[0], coords[1])];
    //    } catch (Exception ex) {
    //    }
    return mvnumbers;
  }

  public void pass(Stone color, boolean newBranch, boolean dummy, boolean changeMove) {
    pass(color, newBranch, dummy, changeMove, MoveSource.ORDINARY);
  }

  /** The pass that the engine has just chosen in a game against the user, so it is not told. */
  public void passOfTheEngine() {
    pass(history.isBlacksTurn() ? Stone.BLACK : Stone.WHITE, false, false, false, MoveSource.ENGINE_REPLY);
  }

  private void pass(
      Stone color, boolean newBranch, boolean dummy, boolean changeMove, MoveSource source) {
    if (this == Lizzie.board && Lizzie.frame != null && Lizzie.frame.isHumanGameStartPending()) return;
    synchronized (this) {
      if (setupMode) {
        return;
      }

      BoardData parent = history.getData();
      // The factory owns the position copies; a pass leaves the parent untouched.
      BoardData newState =
          BoardData.pass(
              parent.stones,
              color,
              color.equals(Stone.WHITE),
              parent.zobrist,
              parent.moveNumber + 1,
              parent.moveNumberList,
              parent.blackCaptures,
              parent.whiteCaptures,
              0,
              0);
      if (newBranch && history.getNext(true).isPresent()) {
        newState.clearInheritedMoveNumbers();
      }
      newState.dummy = dummy;
      newState.moveMNNumber = parent.nextMoveMNNumber(newBranch);
      if (!newBranch && history.mainlineReplays(newState)) {
        history.next();
        if (Lizzie.config.playSound) Utils.playVoiceFile();
        boolean forwardPass = canForwardRecordedMove(source) && !Lizzie.leelaz.isInputCommand;
        if (forwardPass && source != MoveSource.ENGINE_REPLY && !engineGamePlaying())
          feedEngineForMainlineMove(color, "pass");

        if (forwardPass && !source.suggested() && Lizzie.frame.isPlayingAgainstLeelaz
            && Lizzie.frame.playerIsBlack != getData().blackToPlay)
          Lizzie.leelaz.genmove((history.isBlacksTurn() ? "b" : "w"));
        clearAfterMove();
        return;
      }

      boolean previousBlackToPlay = history.isBlacksTurn();
      // Reuse later pass variations without replacing their comments or analysis.
      if (!newBranch && !dummy
          && history.nextByMoveIdentity(newState).isPresent()) {
        // Preserve addOrGoto's clock reset using the turn before history advanced.
        if (!source.suggested()
            && (Lizzie.frame.isPlayingAgainstLeelaz || Lizzie.frame.isAnaPlayingAgainstLeelaz)
            && Lizzie.frame.playerIsBlack == previousBlackToPlay)
          Lizzie.frame.tryToResetByoTime();
        clearAfterMove();
      } else history.addOrGoto(newState, newBranch, source);
      // update leelaz with pass
      boolean forwardPass = canForwardRecordedMove(source) && !Lizzie.leelaz.isInputCommand;
      if (forwardPass && source != MoveSource.ENGINE_REPLY && !engineGamePlaying())
        feedEngineForMainlineMove(color, "pass");

      if (forwardPass && !source.suggested() && Lizzie.frame.isPlayingAgainstLeelaz
          && Lizzie.frame.playerIsBlack != getData().blackToPlay)
        Lizzie.leelaz.genmove((history.isBlacksTurn() ? "b" : "w"));

      // update history with pass
      if (Lizzie.config.playSound) Utils.playVoiceFile();
      Lizzie.frame.refresh();
      if (Lizzie.frame.isPlayingAgainstLeelaz || Lizzie.frame.isAnaPlayingAgainstLeelaz) {
        if (Lizzie.frame.playerIsBlack != Lizzie.board.getHistory().isBlacksTurn()) {
          if (!source.suggested() && neverPassedInGame && !Lizzie.frame.syncBoard) {
            neverPassedInGame = false;
            Utils.showMsg(Lizzie.resourceBundle.getString("LizzieFrame.passInGameTip"));
          }
        }
      }
    }
  }

  /** overloaded method for pass(), chooses color in an alternating pattern */
  public void pass() {
    pass(history.isBlacksTurn() ? Stone.BLACK : Stone.WHITE);
  }

  /**
   * The pass that the user asks for. The engines of an engine game are not told of it, and the game
   * would wait for ever for a move that no longer fits the board, so it is not taken then. Nor is it
   * while such a game starts, which fails if the board changes.
   */
  public void passOfTheUser() {
    if (!Lizzie.engineGame.current().startingOrPlaying()) pass();
  }

  /**
   * Places a stone onto the board representation. Thread safe
   *
   * @param x x coordinate
   * @param y y coordinate
   * @param color the type of stone to place
   */
  public void place(int x, int y, Stone color) {
    place(x, y, color, false);
  }

  public void place(int x, int y, Stone color, boolean newBranch) {
    place(x, y, color, newBranch, false, false);
  }

  public void placeForSync(int x, int y, Stone color, boolean newBranch) {
    place(x, y, color, newBranch, true, false);
    Lizzie.frame.readBoard.lastMovePlayByLizzie = false;
  }

  public void placeForManual(int x, int y) {
    placeForManual(x, y, history.isBlacksTurn() ? Stone.BLACK : Stone.WHITE);
  }

  public void placeForManual(int x, int y, Stone color) {
    place(x, y, color, false, false, true);
  }

  enum MoveSource {
    ORDINARY, READ_BOARD_GMA, SUGGESTION, CONFIRMED_SUGGESTION, ENGINE_REPLY;

    boolean suggested() {
      return this == SUGGESTION || this == CONFIRMED_SUGGESTION;
    }
  }

  /** Append only the playable prefix. Neither color in a suggestion asks for an engine reply. */
  public boolean appendSuggestion(List<String> moves) {
    BoardHistoryNode start = history.getCurrentHistoryNode();
    int gameStart = gameMovesBefore;
    if (history.deferSuggestionForManualRules(() -> {
      if (Lizzie.board == this && history.getCurrentHistoryNode() == start && start.next().isEmpty()
          && gameMovesBefore == gameStart && Lizzie.frame.isPlayingAgainstLeelaz
          && !Lizzie.frame.isHumanGameStartPending() && appendSuggestion(moves)) {
        unmarkLineOfTheGame();
      }
    })) return false;
    for (int i = 0; i < moves.size(); i++) {
      String move = moves.get(i);
      BoardHistoryNode before = history.getCurrentHistoryNode();
      Stone color = history.isBlacksTurn() ? Stone.BLACK : Stone.WHITE;
      if (move != null && move.trim().equalsIgnoreCase("pass")) {
        var decision = history.suggestedPass();
        if (decision == BoardHistoryList.SuggestedPass.STOP) break;
        if (decision == BoardHistoryList.SuggestedPass.CONFIRM
            && confirmSuggestedPass(color, moves.subList(i, moves.size()))) break;
        pass(color, false, false, false, MoveSource.SUGGESTION);
      } else {
        Optional<int[]> point = asCoordinates(move);
        if (point.isEmpty()) break; // Resignation or malformed input ends the preview.
        int[] at = point.get();
        place(at[0], at[1], color, false, false, false, MoveSource.SUGGESTION);
      }
      if (history.getCurrentHistoryNode() == before) break;
    }
    return history.getCurrentHistoryNode() != start;
  }

  /** A refused pass has no matching undo. Keep the prefix until the live engine takes the pass. */
  private synchronized boolean confirmSuggestedPass(Stone color, List<String> tail) {
    Leelaz engine = Lizzie.leelaz;
    if (engine == null || engine.engineIncarnationSnapshot() == null) return false;
    BoardHistoryNode prefix = history.getCurrentHistoryNode();
    long revision = contextRevision;
    long generation = Lizzie.capturePrimaryEngineGeneration(engine);
    Object reader = engine.engineIncarnationSnapshot();
    int gameStart = gameMovesBefore;
    BooleanSupplier stillHere = () -> Lizzie.board == this && prefix == history.getCurrentHistoryNode()
        && revision == contextRevision && gameMovesBefore == gameStart
        && Lizzie.frame.isPlayingAgainstLeelaz && !Lizzie.frame.isHumanGameStartPending()
        && Lizzie.capturePrimaryEngineGeneration(engine) == generation
        && engine.isCurrentEngineIncarnationToken(reader);
    if (isEngineAlignmentPending()) {
      // The prefix itself is being restored. Queue behind its confirmation, never among its plays.
      Runnable resume = () -> HISTORY_RESTORE_EXECUTOR.execute(() -> SwingUtilities.invokeLater(() -> {
        if (stillHere.getAsBoolean() && !isEngineAlignmentPending() && appendSuggestion(tail)) {
          unmarkLineOfTheGame();
        }
      }));
      if (!engine.runAfterConfirmation(resume) && !engine.runAfterRestores(resume)) resume.run();
      return true;
    }
    if (!shouldForwardHistoryNavigationToPrimaryEngine() || engine.isInputCommand
        || isEngineFollowTrialActive()) return true;
    Leelaz mirror = captureHistoryNavigationMirrorEngine(engine);
    Object mirrorReader = mirror == null ? null : mirror.engineIncarnationSnapshot();
    PendingAlignment waiting = new PendingAlignment(history, true, null);
    pendingAlignment = waiting;
    CompletableFuture<Boolean> answer;
    try {
      answer = engine.trySuggestedPass(color);
      if (mirror != null) {
        answer = answer.thenCombine(mirror.trySuggestedPass(color), (first, second) -> first && second);
      }
    } catch (RuntimeException failure) {
      sendLackedBoard(history);
      throw failure;
    }
    answer.whenComplete((accepted, failure) -> SwingUtilities.invokeLater(() -> {
      synchronized (Board.this) {
        if (pendingAlignment != waiting || Lizzie.board != this || history != waiting.history()) return;
        if (failure != null || !accepted || !stillHere.getAsBoolean()
            || !engine.isStillBeside(mirror)
            || (mirror != null && !mirror.isCurrentEngineIncarnationToken(mirrorReader))) {
          sendLackedBoard(history);
          return;
        }
        pendingAlignment = null;
        pass(color, false, false, false, MoveSource.CONFIRMED_SUGGESTION);
        if (history.getCurrentHistoryNode() == prefix) {
          engineLacksTheBoard(history);
          sendLackedBoard(history);
          return;
        }
        appendSuggestion(tail.subList(1, tail.size()));
        unmarkLineOfTheGame();
      }
    }));
    return true;
  }

  public void placeFromReadBoardGma(int x, int y, Stone color) {
    place(x, y, color, false, false, false, MoveSource.READ_BOARD_GMA);
  }

  private void modifyStart() {
    if (Lizzie.leelaz != null) Lizzie.leelaz.modifyStart();
    if (Lizzie.config.isDoubleEngineMode() && Lizzie.leelaz2 != null) Lizzie.leelaz2.modifyStart();
  }

  private void modifyEnd() {
    if (Lizzie.leelaz != null) Lizzie.leelaz.setModifyEnd();
    if (Lizzie.config.isDoubleEngineMode() && Lizzie.leelaz2 != null) Lizzie.leelaz2.setModifyEnd();
  }

  public void place(
      int x, int y, Stone color, boolean newBranch, boolean forSync, boolean forManual) {
    place(x, y, color, newBranch, forSync, forManual, MoveSource.ORDINARY);
  }

  private void place(
      int x,
      int y,
      Stone color,
      boolean newBranch,
      boolean forSync,
      boolean forManual,
      MoveSource source) {
    if (this == Lizzie.board && Lizzie.frame != null && Lizzie.frame.isHumanGameStartPending()) return;
    boolean shouldLogLocalMovePlace = shouldLogLocalMovePlace(forSync);
    if (shouldLogLocalMovePlace) {
      logLocalMovePlace(
          "place enter x="
              + x
              + " y="
              + y
              + " color="
              + color
              + " newBranch="
              + newBranch
              + " forManual="
              + forManual
              + " "
              + localMovePlaceState(forSync));
    }
    LizzieFrame.boardRenderer.removedrawmovestone();
    Lizzie.frame.suggestionclick = LizzieFrame.outOfBoundCoordinate;
    synchronized (this) {
      if (shouldSuppressLocalPlaceAfterFailedReadBoardSync(x, y, color, forSync)) {
        if (shouldLogLocalMovePlace) {
          logLocalMovePlace(
              "place suppressed after failed readboard sync x="
                  + x
                  + " y="
                  + y
                  + " color="
                  + color
                  + " newBranch="
                  + newBranch
                  + " forManual="
                  + forManual
                  + " "
                  + localMovePlaceState(forSync));
        }
        return;
      }
      if (shouldSuppressLocalPlaceWhileReadBoardPending(x, y, color, forSync)) {
        if (shouldLogLocalMovePlace) {
          logLocalMovePlace(
              "place suppressed while readboard local move pending x="
                  + x
                  + " y="
                  + y
                  + " color="
                  + color
                  + " newBranch="
                  + newBranch
                  + " forManual="
                  + forManual
                  + " "
                  + localMovePlaceState(forSync));
        }
        return;
      }
      boolean valid = isValid(x, y);
      boolean occupied = valid && history.getStones()[getIndex(x, y)] != Stone.EMPTY;
      if (!valid || (occupied && !newBranch)) {
        if (shouldLogLocalMovePlace) {
          logLocalMovePlace(
              "place return invalid-or-occupied valid="
                  + valid
                  + " occupied="
                  + occupied
                  + " x="
                  + x
                  + " y="
                  + y
                  + " color="
                  + color
                  + " "
                  + localMovePlaceState(forSync));
        }
        return;
      }
      if (Lizzie.leelaz != null) updateWinrate();
      if (engineGamePlaying()) SGFParser.appendTime();
      boolean atLiveRecordEnd = !forSync
          && !Lizzie.frame.bothSync
          && (LizzieFrame.urlSgf || Lizzie.frame.syncBoard)
          && history.getCurrentHistoryNode() == history.getMainEnd();
      double nextWinrate = -100;
      if (history.getData().winrate >= 0) nextWinrate = 100 - history.getData().winrate;

      BoardData parent = history.getData();
      int moveNumber = parent.moveNumber + 1;
      // Detach the parent once, then mutate only this unpublished candidate. Rejected moves
      // discard it without changing the parent or any existing variation.
      BoardData newState =
          BoardData.move(
              parent.stones,
              new int[] {x, y},
              color,
              color.equals(Stone.WHITE),
              parent.zobrist,
              moveNumber,
              parent.moveNumberList,
              parent.blackCaptures,
              parent.whiteCaptures,
              nextWinrate,
              0);
      Stone[] stones = newState.stones;
      int[] moveNumberList = newState.moveNumberList;
      int index = getIndex(x, y);
      if (newBranch) {
        // Explicit branches discard the source sequence even when branch numbering is continuous.
        if (atLiveRecordEnd || history.getNext(true).isPresent()) {
          newState.clearInheritedMoveNumbers();
        }
        moveNumberList[index] = moveNumber;
      } else {
        history.getCurrentHistoryNode().initializePlayedMoveNumber(newState, atLiveRecordEnd);
      }
      if (Lizzie.frame.isTrying) moveNumberList[index] = -moveNumber;

      int selfCaptured = newState.applyMoveToPosition(Lizzie.config.noCapture);
      for (int i = 0; i < Board.boardWidth * Board.boardHeight; i++) {
        if (stones[i].equals(Stone.EMPTY)) {
          moveNumberList[i] = 0;
        }
      }

      newState.dummy = false;
      // don't make this coordinate if it is suicidal or violates superko
      if (history.violatesKoRule(newState)) {
        if (shouldLogLocalMovePlace) {
          logLocalMovePlace(
              "place return ko-rule x="
                  + x
                  + " y="
                  + y
                  + " color="
                  + color
                  + " "
                  + localMovePlaceState(forSync));
        }
        return;
      }
      if (history.violatesSuicideRule(selfCaptured)) {
        if (shouldLogLocalMovePlace) {
          logLocalMovePlace(
              "place return suicide x="
                  + x
                  + " y="
                  + y
                  + " color="
                  + color
                  + " "
                  + localMovePlaceState(forSync));
        }
        return;
      }
      if (!newBranch && Lizzie.frame.blackorwhite == 0
          && history.mainlineReplays(newState)) {
        if (isCollectingReadBoardSync()) history.nextVariation(0);
        else history.next();
        updateIsBest();
        if (Lizzie.config.playSound) Utils.playVoiceFile();
        boolean forwardMove = canForwardRecordedMove(source);
        if (forwardMove
            && Lizzie.frame.isPlayingAgainstLeelaz
            && (source.suggested()
                || Lizzie.frame.playerIsBlack != getData().blackToPlay)) {
          if (!Lizzie.leelaz.isInputCommand) {
            Lizzie.leelaz.playMove(color, convertCoordinatesToName(x, y));
            if (!source.suggested())
              Lizzie.leelaz.genmove((Lizzie.board.getData().blackToPlay ? "b" : "w"));
          }
        } else if (forwardMove
            && !isCollectingReadBoardSync()
            && !Lizzie.frame.isPlayingAgainstLeelaz
            && !Lizzie.leelaz.isInputCommand
            && !engineGamePlaying()) {
          Lizzie.leelaz.playMove(color, convertCoordinatesToName(x, y));
        }
        //  modifyEnd(false);
        clearAfterMove();
        if (source == MoveSource.READ_BOARD_GMA) {
          sendReadBoardPlaceIfAllowed(x, y, color, forSync, shouldLogLocalMovePlace);
        }
        if (shouldLogLocalMovePlace) {
          logLocalMovePlace(
              "place return history-next x="
                  + x
                  + " y="
                  + y
                  + " color="
                  + color
                  + " "
                  + localMovePlaceState(forSync));
        }
        Lizzie.frame.refreshAfterMove();
        return;
      }
      // update history with this coordinate
      // update leelaz with board position
      if (engineGamePlaying()) {
        if (color.isBlack()) {
          if (Lizzie.engineManager.firstEngineCountDown != null
              && !Lizzie.engineManager.firstEngineCountDown.isPlayBlack)
            Lizzie.engineManager.firstEngineCountDown.sendTimeLeft(false);
          else if (Lizzie.engineManager.secondEngineCountDown != null
              && !Lizzie.engineManager.secondEngineCountDown.isPlayBlack)
            Lizzie.engineManager.secondEngineCountDown.sendTimeLeft(false);
        } else {
          if (Lizzie.engineManager.firstEngineCountDown != null
              && Lizzie.engineManager.firstEngineCountDown.isPlayBlack)
            Lizzie.engineManager.firstEngineCountDown.sendTimeLeft(false);
          else if (Lizzie.engineManager.secondEngineCountDown != null
              && Lizzie.engineManager.secondEngineCountDown.isPlayBlack)
            Lizzie.engineManager.secondEngineCountDown.sendTimeLeft(false);
        }
      }
      boolean previousBlackToPlay = getData().blackToPlay;
      boolean usedExistingVariation =
          !newBranch && !forSync
              && history.nextByMoveIdentity(newState).isPresent();
      if (!usedExistingVariation) {
        if (atLiveRecordEnd && history.getCurrentHistoryNode().numberOfChildren() == 0) {
          // Reserve the main line for the next remote move without playing a pass on the engine.
          history.pass(color, false, true, false, true);
        }
        history.addOrGoto(newState, newBranch || atLiveRecordEnd, source);
      } else {
        clearAfterMove();
      }
      boolean needGenmove = false;
      boolean forwardMove = canForwardRecordedMove(source);
      if (forwardMove
          && forManual
          && !Lizzie.frame.isPlayingAgainstLeelaz
          && !Lizzie.leelaz.isInputCommand) {
        String move = convertCoordinatesToName(x, y);
        Lizzie.engineManager.playEngineGameManualMove(
            previousBlackToPlay, color, move, color.isWhite());
      } else if (forwardMove
          && Lizzie.frame.isPlayingAgainstLeelaz
          && !Lizzie.leelaz.isInputCommand
          && (source.suggested() || Lizzie.frame.playerIsBlack == previousBlackToPlay)
          && !isEngineFollowTrialActive()) {
        Lizzie.leelaz.playMove(color, convertCoordinatesToName(x, y), true, color.isWhite());
        needGenmove = !source.suggested();
      } else if (forwardMove
          && !isCollectingReadBoardSync()
          && !Lizzie.frame.isPlayingAgainstLeelaz
          && !Lizzie.leelaz.isInputCommand
          && !engineGamePlaying()
          && !isEngineFollowTrialActive()) {
        Lizzie.leelaz.playMove(color, convertCoordinatesToName(x, y), true, color.isWhite());
      }
      if (shouldLogLocalMovePlace) {
        logLocalMovePlace(
            (usedExistingVariation
                    ? "place history existing-variation done x="
                    : "place history addOrGoto done x=")
                + x
                + " y="
                + y
                + " color="
                + color
                + " "
                + localMovePlaceState(forSync));
      }
      sendReadBoardPlaceIfAllowed(x, y, color, forSync, shouldLogLocalMovePlace);
      updateIsBest();
      if (Lizzie.frame != null) Lizzie.frame.onMainEnginePonder();
      if (needGenmove) Lizzie.leelaz.genmove((color.isWhite() ? "B" : "W"));
      //   modifyEnd(false);
      if (Lizzie.config.playSound) Utils.playVoiceFile();
      if (!forSync) Lizzie.frame.refreshAfterMove();
    }
  }

  private boolean canForwardRecordedMove(MoveSource source) {
    markLineOfTheGame();
    if (Lizzie.leelaz == null) return false;
    Lizzie.frame.moveWasMade();
    if (source == MoveSource.CONFIRMED_SUGGESTION) return false;
    boolean follows =
        (Lizzie.frame.isPlayingAgainstLeelaz
                || Lizzie.frame.isGameByAnalysis()
                || EngineManager.isEndedEngineGameWindingUp())
            ? followsAnEarlierBoard()
            : followsPositionReplay();
    if (isEngineAlignmentPending()) {
      if (!follows && !engineGamePlaying() && !Lizzie.leelaz.isInputCommand
          && shouldRestoreAfterNavigation(false)) {
        runHistoryNavigationRestore(prepareHistoryNavigationRestore(false));
      }
      boolean blackToPlay = getData().blackToPlay;
      if (!source.suggested() && Lizzie.frame.isPlayingAgainstLeelaz
          && Lizzie.frame.playerIsBlack != blackToPlay
          && !Lizzie.leelaz.isInputCommand && !isEngineFollowTrialActive()) {
        Lizzie.leelaz.awaitMoveWithoutAsking(blackToPlay ? "b" : "w");
      }
      return false;
    }
    BoardHistoryNode node = history.getCurrentHistoryNode();
    if (engineGamePlaying() || !node.requiresEngineSnapshot()) return true;
    if (shouldForwardHistoryNavigationToPrimaryEngine() && !isEngineFollowTrialActive()
        && !Lizzie.leelaz.isInputCommand) {
      restoreHistoryNodeExact(node);
    }
    return false;
  }

  /**
   * For an action of the user after which the game goes on. An engine that lacks the record, such as
   * one whose rules the user has refused, would choose a move for another board.
   */
  public void askForTheAwaitedMove() {
    if (!isEngineAlignmentPending()) Leelaz.askForAwaitedMove();
  }

  /**
   * For the end of something that may have held the request back. The engine is not bothered again
   * with one that it has refused itself.
   */
  public void askForTheMoveNotRefused() {
    if (!Leelaz.wasAwaitedMoveRefused()) askForTheAwaitedMove();
  }

  private void sendReadBoardPlaceIfAllowed(
      int x, int y, Stone color, boolean forSync, boolean shouldLogLocalMovePlace) {
    ReadBoard readBoard = Lizzie.frame != null ? Lizzie.frame.readBoard : null;
    boolean pendingReadBoardLocalMove =
        readBoard != null && readBoard.isPendingLocalMoveAwaitingReadBoard();
    boolean canSendReadBoardPlace =
        !forSync
            && readBoard != null
            && readBoard.hasLocalMoveConfirmationAuthority()
            && !pendingReadBoardLocalMove;
    if (shouldLogLocalMovePlace) {
      logLocalMovePlace(
          "place readboard-gate canSend="
              + canSendReadBoardPlace
              + " pendingReadBoardLocalMove="
              + pendingReadBoardLocalMove
              + " x="
              + x
              + " y="
              + y
              + " color="
              + color
              + " "
              + localMovePlaceState(forSync));
    }
    if (canSendReadBoardPlace) {
      logLocalMovePlace("place send readboard command=place " + x + " " + y);
      readBoard.sendCommand("place " + x + " " + y);
    }
  }

  /** Commits an authorized connector failure without engine or UI work under the board lock. */
  public synchronized Optional<BoardHistoryNode> discardFailedReadBoardMove(
      BoardHistoryNode failedNode) {
    if (history.getMainEnd() != failedNode || failedNode == null) {
      return Optional.empty();
    }
    BoardHistoryNode rollback = failedNode.previous().orElse(null);
    if (rollback == null) {
      return Optional.empty();
    }
    int childIndex = rollback.indexOfNode(failedNode);
    if (childIndex < 0) {
      return Optional.empty();
    }
    history.setHead(rollback);
    rollback.deleteChild(childIndex);
    advanceContextRevision();
    markMoveNavigationForMovelistRefresh();
    setMovelistAll();
    return Optional.of(rollback);
  }

  private boolean shouldSuppressLocalPlaceAfterFailedReadBoardSync(
      int x, int y, Stone color, boolean forSync) {
    return !forSync
        && Lizzie.frame != null
        && Lizzie.frame.bothSync
        && Lizzie.frame.readBoard != null
        && Lizzie.frame.readBoard.hasLocalMoveConfirmationAuthority()
        && Lizzie.frame.readBoard.shouldSuppressLocalPlaceAfterFailedSync(x, y, color);
  }

  private boolean shouldSuppressLocalPlaceWhileReadBoardPending(
      int x, int y, Stone color, boolean forSync) {
    return !forSync
        && Lizzie.frame != null
        && Lizzie.frame.bothSync
        && Lizzie.frame.readBoard != null
        && Lizzie.frame.readBoard.hasLocalMoveConfirmationAuthority()
        && Lizzie.frame.readBoard.isPendingLocalMoveAwaitingReadBoard();
  }

  private boolean shouldLogLocalMovePlace(boolean forSync) {
    return !forSync && Lizzie.frame != null && Lizzie.frame.bothSync;
  }

  private void logLocalMovePlace(String message) {
    ReadBoard.localMoveSyncDebug("Board " + message);
  }

  private String localMovePlaceState(boolean forSync) {
    try {
      boolean readBoardAlive =
          Lizzie.frame != null
              && Lizzie.frame.readBoard != null
              && Lizzie.frame.readBoard.process != null
              && Lizzie.frame.readBoard.process.isAlive();
      BoardHistoryNode current = history.getCurrentHistoryNode();
      BoardHistoryNode mainEnd = history.getMainEnd();
      return "state{forSync="
          + forSync
          + ",bothSync="
          + (Lizzie.frame != null && Lizzie.frame.bothSync)
          + ",syncBoard="
          + (Lizzie.frame != null && Lizzie.frame.syncBoard)
          + ",readBoardAlive="
          + readBoardAlive
          + ",currentMove="
          + (current != null ? current.getData().moveNumber : -1)
          + ",mainEndMove="
          + (mainEnd != null ? mainEnd.getData().moveNumber : -1)
          + ",currentIsMainEnd="
          + (current != null && current == mainEnd)
          + "}";
    } catch (Exception ex) {
      return "state{unavailable=" + ex.getClass().getSimpleName() + "}";
    }
  }

  public int getCurrentMovenumber() {
    return history.getCurrentHistoryNode().getData().moveNumber;
  }

  public int getMovenumberInBranch(int index) {
    return history.getCurrentHistoryNode().getData().moveNumberList[index];
  }

  /**
   * overloaded method for place(), chooses color in an alternating pattern
   *
   * @param x x coordinate
   * @param y y coordinate
   */
  public void place(int x, int y) {
    place(x, y, history.isBlacksTurn() ? Stone.BLACK : Stone.WHITE);
  }

  /**
   * overloaded method for place. To be used by the LeelaZ engine. Color is then assumed to be
   * alternating
   *
   * @param namedCoordinate the coordinate to place a stone,
   */
  public void place(String namedCoordinate) {
    Optional<int[]> coords = asCoordinates(namedCoordinate);
    if (coords.isPresent()) {
      place(coords.get()[0], coords.get()[1]);
    } else {
      pass(history.isBlacksTurn() ? Stone.BLACK : Stone.WHITE);
    }
  }

  public boolean maybePlace(String namedCoordinate) {
    Optional<int[]> coords = asCoordinates(namedCoordinate);
    if (coords.isPresent()) {
      place(coords.get()[0], coords.get()[1]);
      return true;
    } else {
      return false;
    }
  }

  /** for handicap */
  public void flatten() {
    synchronized (this) {
      Stone[] stones = history.getStones();
      boolean blackToPlay = history.isBlacksTurn();
      Zobrist zobrist = history.getZobrist().clone();
      BoardHistoryList flattened =
          new BoardHistoryList(
              BoardData.snapshot(
                  stones,
                  Optional.empty(),
                  Stone.EMPTY,
                  blackToPlay,
                  zobrist,
                  0,
                  new int[boardWidth * boardHeight],
                  0,
                  0,
                  0.0,
                  0));
      flattened.setGameInfo(history.getGameInfo());
      showNewHistory(flattened, true);
      setSetupMode(false);
    }
  }

  /**
   * Replaces the current position with a standard 19x19 fixed-handicap root position.
   *
   * <p>Handicap stones are setup stones, not a sequence of Black moves. Keeping them on the root
   * preserves move number zero and guarantees that White is next for every handicap count.
   *
   * @return {@code true} when the requested fixed handicap was applied
   */
  public boolean setupFixedHandicap(int handicap) {
    synchronized (this) {
      int[][] points = fixedHandicapPoints(handicap);
      if (boardWidth != 19 || boardHeight != 19 || points.length == 0) {
        return false;
      }

      Stone[] stones = new Stone[boardWidth * boardHeight];
      Arrays.fill(stones, Stone.EMPTY);
      Zobrist zobrist = new Zobrist();
      for (int[] point : points) {
        stones[getIndex(point[0], point[1])] = Stone.BLACK;
        zobrist.toggleStone(point[0], point[1], Stone.BLACK);
      }

      GameInfo gameInfo = history == null ? new GameInfo() : history.getGameInfo();
      gameInfo.setHandicap(handicap);
      BoardHistoryList fixedHandicapHistory =
          new BoardHistoryList(
              BoardData.snapshot(
                  stones,
                  Optional.empty(),
                  Stone.EMPTY,
                  false,
                  zobrist,
                  0,
                  new int[boardWidth * boardHeight],
                  0,
                  0,
                  50,
                  0));
      fixedHandicapHistory.setGameInfo(gameInfo);
      showNewHistory(fixedHandicapHistory, false);
      setSetupMode(false);
      advanceContextRevision();
    }
    notifyReadBoardHistoryOverwritten();
    return true;
  }

  private static int[][] fixedHandicapPoints(int handicap) {
    switch (handicap) {
      case 2:
        return new int[][] {{3, 15}, {15, 3}};
      case 3:
        return new int[][] {{3, 3}, {15, 3}, {3, 15}};
      case 4:
        return new int[][] {{3, 3}, {3, 15}, {15, 3}, {15, 15}};
      case 5:
        return new int[][] {{3, 3}, {3, 15}, {15, 3}, {15, 15}, {9, 9}};
      case 6:
        return new int[][] {{3, 3}, {3, 15}, {15, 3}, {15, 15}, {3, 9}, {15, 9}};
      case 7:
        return new int[][] {
          {3, 3}, {3, 15}, {15, 3}, {15, 15}, {15, 9}, {3, 9}, {9, 9}
        };
      case 8:
        return new int[][] {
          {3, 3}, {3, 15}, {15, 3}, {15, 15}, {9, 3}, {9, 15}, {3, 9}, {15, 9}
        };
      case 9:
        return new int[][] {
          {3, 3}, {3, 15}, {15, 3}, {15, 15}, {9, 3}, {9, 15}, {3, 9}, {15, 9},
          {9, 9}
        };
      default:
        return new int[0][];
    }
  }

  public void flattenWithCondition(
      Stone[] stones,
      Zobrist zobrist,
      boolean blackToPlay,
      List<extraMoveForTsumego> extraStones,
      double komi) {
    List<extraMoveForTsumego> collectedExtraStones;
    EngineManager.OrdinaryLiveBoardForwardingIntent flattenIntent;
    synchronized (this) {
      BoardHistoryList flattened =
          new BoardHistoryList(
              BoardData.snapshot(
                  stones,
                  Optional.empty(),
                  Stone.EMPTY,
                  blackToPlay,
                  zobrist,
                  0,
                  new int[boardWidth * boardHeight],
                  0,
                  0,
                  0.0,
                  0));
      showNewHistory(flattened, false);
      setSetupMode(false);
      collectedExtraStones =
          extraStones == null ? List.of() : new ArrayList<>(extraStones);
      history.getGameInfo().setKomi(komi);
      history.getGameInfo().changeKomi();
      flattenIntent = captureFlattenEngineForwarding(collectedExtraStones, komi, true);
    }
    submitFlattenEngineForwarding(flattenIntent);
  }

  /**
   * Removes a chain if it has no liberties
   *
   * @param x x coordinate -- needn't be valid
   * @param y y coordinate -- needn't be valid
   * @param color the color of the chain to remove
   * @param stones the stones array to modify
   * @param zobrist the zobrist object to modify
   * @return number of removed stones
   */
  public static int removeDeadChain(int x, int y, Stone color, Stone[] stones, Zobrist zobrist) {
    Set<Integer> chain = deadChainAt(x, y, color, stones, zobrist);
    for (int index : chain) {
      stones[index] = Stone.EMPTY;
      zobrist.toggleStone(index / zobrist.height(), index % zobrist.height(), color);
    }
    return chain.size();
  }

  private static final int[][] CHAIN_NEIGHBORS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};

  /** Finds the stones a capture would remove, without changing the position or its hash. */
  static Set<Integer> deadChainAt(int x, int y, Stone color, Stone[] stones, Zobrist zobrist) {
    if (!zobrist.isValid(x, y) || stones[zobrist.index(x, y)] != color) return Set.of();

    int start = zobrist.index(x, y);
    Set<Integer> chain = new HashSet<>();
    ArrayDeque<Integer> pending = new ArrayDeque<>();
    chain.add(start);
    pending.add(start);
    while (!pending.isEmpty()) {
      int index = pending.removeFirst();
      int column = index / zobrist.height();
      int row = index % zobrist.height();
      for (int[] offset : CHAIN_NEIGHBORS) {
        int nx = column + offset[0];
        int ny = row + offset[1];
        if (!zobrist.isValid(nx, ny)) continue;
        int neighbor = zobrist.index(nx, ny);
        if (stones[neighbor] == Stone.EMPTY) return Set.of();
        if (stones[neighbor] == color && chain.add(neighbor)) {
          pending.addLast(neighbor);
        }
      }
    }
    return chain;
  }

  /**
   * Get current board state
   *
   * @return the stones array corresponding to the current board state
   */
  public Stone[] getStones() {
    return history.getStones();
  }

  /**
   * Shows where to mark the last coordinate
   *
   * @return the last played stone, if any, Optional.empty otherwise
   */
  public Optional<int[]> getLastMove() {
    return history.getLastMove();
  }

  /**
   * Gets the move played in this position
   *
   * @return the next move, if any, Optional.empty otherwise
   */
  public Optional<int[]> getNextMove() {
    return history.getNextMove();
  }

  /**
   * The move that put this stone on the board. Displayed labels restart at MN and in variations, so
   * they cannot be turned back into a move number.
   *
   * @return move number, 0 for setup stones and empty points
   */
  public int moveNumberByCoord(int[] coord) {
    return Board.isValid(coord) ? history.moveNumberOfStone(coord[0], coord[1]) : 0;
  }

  public int moveNumberByXY(int x, int y) {
    if (!Board.isValid(x, y) || iscoordsempty(x, y)) return -1;
    return history.moveNumberOfStone(x, y);
  }

  /**
   * Gets current board move number
   *
   * @return the int array corresponding to the current board move number
   */
  public int[] getMoveNumberList() {
    return history.getMoveNumberList();
  }

  private Thread ShowCandidateSchedule;

  public void clearAfterMove() {
    if (Lizzie.leelaz != null) Lizzie.leelaz.clearPonderLimit();
    if (Lizzie.leelaz == null || !Lizzie.leelaz.isPondering()) Lizzie.frame.clearKataEstimate();
    if (Lizzie.frame.priorityMoveCoords.size() > 0) Lizzie.frame.priorityMoveCoords.clear();
    if (isLoadingFile) return;
    Lizzie.frame.clickbadmove = LizzieFrame.outOfBoundCoordinate;
    if (Lizzie.config.showMouseOverWinrateGraph
        && Lizzie.config.showWinrateGraph
        && LizzieFrame.winrateGraph.mouseOverNode != null) {
      LizzieFrame.winrateGraph.clearMouseOverNode();
    }
    if (Lizzie.frame.clickOrder != -1) {
      Lizzie.frame.clickOrder = -1;
      // Lizzie.frame.boardRenderer.startNormalBoard();
      Lizzie.frame.suggestionclick = LizzieFrame.outOfBoundCoordinate;
      Lizzie.frame.mouseOverCoordinate = LizzieFrame.outOfBoundCoordinate;
      // Lizzie.frame.boardRenderer.clearBranch();

      Lizzie.frame.selectedorder = -1;
      Lizzie.frame.currentRow = -1;
    }
    if (LizzieFrame.toolbar.chkAutoSub.isSelected()) {
      LizzieFrame.toolbar.displayedSubBoardBranchLength = 1;
      LizzieFrame.subBoardRenderer.setDisplayedBranchLength(1);
      LizzieFrame.subBoardRenderer.wheeled = false;
    } else {
      LizzieFrame.subBoardRenderer.clearAfterMove();
    }

    //  Lizzie.frame.subBoardRenderer.bestmovesNum = 0;
    LizzieFrame.subBoardRenderer.clearAfterMove();
    if (Lizzie.config.isFourSubMode()) {
      Lizzie.frame.subBoardRenderer2.clearAfterMove();
      Lizzie.frame.subBoardRenderer3.clearAfterMove();
      Lizzie.frame.subBoardRenderer4.clearAfterMove();
    }
    LizzieFrame.boardRenderer.removedrawmovestone();
    if (Lizzie.config.isDoubleEngineMode()) {
      LizzieFrame.boardRenderer2.removedrawmovestone();
    }
    Lizzie.frame.suggestionclick = LizzieFrame.outOfBoundCoordinate;
    if (Lizzie.frame.analysisFrame != null && Lizzie.frame.analysisFrame.isVisible()) {
      Lizzie.frame.analysisFrame.selectedorder = -1;
      Lizzie.frame.analysisFrame.clickOrder = -1;
    }
    if (Lizzie.frame.analysisFrame2 != null && Lizzie.frame.analysisFrame2.isVisible()) {
      Lizzie.frame.analysisFrame2.selectedorder = -1;
      Lizzie.frame.analysisFrame2.clickOrder = -1;
    }
    // Lizzie.frame.isShowingHeatmap = false;
    if (Lizzie.frame.independentMainBoard != null) {
      Lizzie.frame.independentMainBoard.mouseOverCoordinate = LizzieFrame.outOfBoundCoordinate;
      // Lizzie.frame.independentMainBoard.boardRenderer.startNormalBoard();
      // Lizzie.frame.independentMainBoard.boardRenderer.clearBranch();
      Lizzie.frame.independentMainBoard.boardRenderer.clearAfterMove();
      Lizzie.frame.independentMainBoard.boardRenderer.removedrawmovestone();
    }
    if (Lizzie.frame.floatBoard != null) {
      Lizzie.frame.floatBoard.mouseOverCoordinate = LizzieFrame.outOfBoundCoordinate;
      // Lizzie.frame.floatBoard.boardRenderer.startNormalBoard();
      // Lizzie.frame.floatBoard.boardRenderer.clearBranch();
      Lizzie.frame.floatBoard.boardRenderer.clearSuggestionImage();
      Lizzie.frame.floatBoard.boardRenderer.removedrawmovestone();
    }
    if (Lizzie.frame.independentSubBoard != null) {
      Lizzie.frame.independentSubBoard.subBoardRenderer.clearAfterMove();

      if (LizzieFrame.toolbar.chkAutoSub.isSelected()) {
        Lizzie.frame.independentSubBoard.subBoardRenderer.setDisplayedBranchLength(1);
        Lizzie.frame.independentSubBoard.subBoardRenderer.wheeled = false;
      } else {
        Lizzie.frame.independentSubBoard.subBoardRenderer.clearAfterMove();
      }
    }

    LizzieFrame.boardRenderer.clearAfterMove();
    if (Lizzie.config.isDoubleEngineMode()) {
      LizzieFrame.boardRenderer2.clearAfterMove();
    }
    handleCandidatesDelay();
    Lizzie.frame.doCommentAfterMove();
  }

  public void handleCandidatesDelay() {
    // TODO Auto-generated method stub
    if (ShowCandidateSchedule != null) ShowCandidateSchedule.interrupt();
    if (Lizzie.config.delayShowCandidates) {
      Lizzie.frame.hideCandidates();
      if (Lizzie.config.delayCandidatesSeconds > 0) {
        Runnable runnable =
            new Runnable() {
              public void run() {
                BoardHistoryNode node = Lizzie.board.getHistory().getCurrentHistoryNode();
                try {
                  Thread.sleep((int) (Lizzie.config.delayCandidatesSeconds * 1000));
                  if (node == Lizzie.board.getHistory().getCurrentHistoryNode())
                    Lizzie.frame.showCandidates();
                } catch (InterruptedException e) {
                  return;
                }
              }
            };
        ShowCandidateSchedule = new Thread(runnable);
        ShowCandidateSchedule.start();
      }
    }
  }

  private enum HistoryNavigationStepKind {
    BACKWARD,
    FORWARD,
    CHILD
  }

  private static final class HistoryNavigationStep {
    private static final HistoryNavigationStep BACKWARD =
        new HistoryNavigationStep(HistoryNavigationStepKind.BACKWARD, null);
    private static final HistoryNavigationStep FORWARD =
        new HistoryNavigationStep(HistoryNavigationStepKind.FORWARD, null);

    private final HistoryNavigationStepKind kind;
    private final BoardHistoryNode child;

    private HistoryNavigationStep(HistoryNavigationStepKind kind, BoardHistoryNode child) {
      this.kind = kind;
      this.child = child;
    }

    private static HistoryNavigationStep child(BoardHistoryNode child) {
      return new HistoryNavigationStep(HistoryNavigationStepKind.CHILD, child);
    }
  }

  /**
   * Brings the captured engines to the position that was current when it was created. It is the one
   * place that decides whether what was captured still holds when its turn comes. Another selection
   * of PRIMARY, board or position ends it, because whoever changed that restores the engine anew.
   * Nobody does so for a changed komi, so the new one follows the commands. Each command checks the
   * selection once more before it is written, since the dispatcher may write it. The handicap changes
   * only with the board. Rules are not among the commands, so no choice of them is taken back.
   */
  private static final class HistoryNavigationRestore {
    private final Board owner;
    private final Leelaz primaryEngine;
    private final Leelaz capturedMirror;
    private final boolean rootRestore;
    private final long primaryEngineGeneration;
    private final BoardHistoryNode targetNode;
    private final long boardRevision;
    private final boolean secondarySlot;
    private final int boardWidth;
    private final int boardHeight;
    private final boolean blackToPlay;
    private final Optional<Double> restoredKomi;
    private final Leelaz.PositionRestore positionRestore;
    private final Runnable restore;
    private final Runnable discard;
    private Runnable successfulDisposition;
    private boolean skipSuccessfulDisposition;
    private PendingAlignment alignment;
    private PonderResume resumeIfUnconfirmed;

    private HistoryNavigationRestore(
        Board owner,
        Leelaz primaryEngine,
        Leelaz capturedMirror,
        Leelaz.PositionRestore positionRestore,
        boolean rootRestore,
        long primaryEngineGeneration,
        Optional<Double> restoredKomi,
        Runnable restore,
        Runnable discard,
        Runnable successfulDisposition) {
      this.owner = owner;
      this.primaryEngine = primaryEngine;
      this.capturedMirror = capturedMirror;
      this.rootRestore = rootRestore;
      this.primaryEngineGeneration = primaryEngineGeneration;
      this.targetNode = owner.history.getCurrentHistoryNode();
      this.boardRevision = owner.getContextRevision();
      this.secondarySlot = primaryEngine == Lizzie.leelaz2;
      this.boardWidth = Board.boardWidth;
      this.boardHeight = Board.boardHeight;
      this.blackToPlay = targetNode.getData().blackToPlay;
      this.restoredKomi = restoredKomi;
      this.positionRestore = positionRestore;
      this.restore = restore;
      this.discard = discard;
      this.successfulDisposition = successfulDisposition;
    }

    private HistoryNavigationRestore ownNavigationAlignment() {
      if (!owner.isEngineAlignmentPending() || owner.navigationOwnsAlignment()) {
        alignment = new PendingAlignment(
            owner.history, true, null,
            successfulDisposition == null ? null
                : new PonderResume(primaryEngineGeneration, primaryEngine.engineIncarnationSnapshot()));
        owner.pendingAlignment = alignment;
      }
      return this;
    }

    /** To be called with the lock of the board, for an engine that lacks it. */
    private void leaveAnalysisToTheUser() {
      successfulDisposition = primaryEngine::goOnWithAnalysis;
      if (alignment == null) return;
      alignment = alignment.leavingAnalysisToTheUser();
      owner.pendingAlignment = alignment;
    }

    /**
     * Takes the place of the restore of a navigation. Unless this one confirms the board either, the
     * analysis that the navigation was to resume is left to the next restore.
     */
    private HistoryNavigationRestore takeOverNavigationAlignment(boolean resumesPonder) {
      resumeIfUnconfirmed = owner.pendingRestorePonder();
      alignment = new PendingAlignment(
          owner.history, true, null, resumesPonder ? PonderResume.forPrimary(primaryEngine) : null);
      owner.pendingAlignment = alignment;
      return this;
    }

    private boolean selectionIsCurrent() {
      return primaryEngineGeneration < 0
          || Lizzie.capturePrimaryEngineGeneration(primaryEngine) == primaryEngineGeneration;
    }

    private boolean capturedPrimaryIsCurrent() {
      return selectionIsCurrent()
          && Lizzie.board == owner
          && owner.getContextRevision() == boardRevision
          && (!secondarySlot || primaryEngine == Lizzie.leelaz2)
          && owner.history.getCurrentHistoryNode() == targetNode
          && Board.boardWidth == boardWidth
          && Board.boardHeight == boardHeight
          && targetNode.getData().blackToPlay == blackToPlay;
    }

    private boolean execute() {
      if (alignment != null && positionRestore.giveWay()) {
        discard.run();
        return true;
      }
      boolean confirmed = false;
      try {
        owner.beforeHistoryNavigationRestoreExecution();
        if (!capturedPrimaryIsCurrent()) {
          discard.run();
          positionRestore.cancel();
          return true;
        }
        boolean submitted =
            owner.submitOrdinaryEngineForwarding(
                primaryEngine,
                () -> {
                  positionRestore.execute(
                      () -> {
                        restore.run();
                        sendKomiChangedMeanwhile();
                      },
                      discard);
                  return true;
                });
        if (!submitted) {
          discard.run();
          positionRestore.cancel();
          skipSuccessfulDisposition = true;
          return false;
        }
        confirmed = positionRestore.confirmAndPublish(this::publishConfirmedPosition);
        return !confirmed;
      } catch (RuntimeException failure) {
        // The commands that were not written yet are dropped with their selection. As for a restore
        // that starts too late, the new selection restores the board itself.
        if (selectionIsCurrent()) throw failure;
        return true;
      } finally {
        if (!confirmed) discardPendingPonder();
      }
    }

    /**
     * The restore brings the komi that the game had when its commands were made. Not every change of
     * the komi holds the lock of the board, so that is not read again but passed on from there.
     */
    private void sendKomiChangedMeanwhile() {
      synchronized (owner) {
        Optional<Double> komi = owner.captureCurrentGameKomi();
        if (komi.isEmpty() || komi.equals(restoredKomi)) return;
        String command = "komi " + komi.get();
        Runnable send = () -> {
          replayRootCommand(primaryEngine, command);
          if (capturedMirror != null) replayRootCommand(capturedMirror, command);
        };
        if (primaryEngineGeneration < 0) send.run();
        else Lizzie.runIfPrimaryEngine(primaryEngine, primaryEngineGeneration, send);
      }
    }

    private void discardPendingPonder() {
      if (alignment == null) return;
      synchronized (owner) {
        if (owner.pendingAlignment == alignment) {
          owner.leftAlignment =
              new PendingAlignment(alignment.history(), true, null, resumeIfUnconfirmed);
          owner.pendingAlignment = owner.leftAlignment;
        }
      }
    }

    private boolean publishConfirmedPosition() {
      if (rootRestore) {
        primaryEngine.width = boardWidth;
        primaryEngine.height = boardHeight;
        if (capturedMirror != null) {
          capturedMirror.width = boardWidth;
          capturedMirror.height = boardHeight;
        }
      }
      if (alignment != null) {
        synchronized (owner) {
          if (owner.pendingAlignment != alignment || !capturedPrimaryIsCurrent()
              || !primaryEngine.isStillBeside(capturedMirror)) {
            return false;
          }
          // Keep the resume intent available to a step arriving before the ponder handback.
          if (successfulDisposition == null) owner.pendingAlignment = null;
        }
      }
      return true;
    }

    private void applySuccessfulDisposition() {
      synchronized (owner) {
        if (skipSuccessfulDisposition || successfulDisposition == null) return;
        if (!capturedPrimaryIsCurrent()) {
          discardPendingPonder();
          return;
        }
        if (alignment != null) {
          if (owner.pendingAlignment != alignment
              || !primaryEngine.isStillBeside(capturedMirror)
              || (alignment.resumePonder() != null
                  && alignment.resumePonder().reader()
                      != primaryEngine.engineIncarnationSnapshot())) {
            discardPendingPonder();
            return;
          }
          owner.pendingAlignment = null;
          Leelaz.askForAwaitedMove();
        }
        if (Lizzie.frame != null && Lizzie.frame.isUserAnalysisPaused()) return;
        // The confirmation above has a game by analysis go on, if it is to be analyzed now.
        if (alignment != null && Lizzie.frame != null && Lizzie.frame.isGameByAnalysis()) return;
        if (primaryEngineGeneration >= 0) {
          Lizzie.runIfPrimaryEngine(primaryEngine, primaryEngineGeneration, successfulDisposition);
        } else {
          successfulDisposition.run();
        }
      }
    }
  }
  void beforeHistoryNavigationRestoreExecution() {}


  private static final class HistoryNavigationMutation {
    private static final HistoryNavigationMutation NOT_MOVED =
        new HistoryNavigationMutation(false, false, null, null);
    private static final HistoryNavigationMutation STALE =
        new HistoryNavigationMutation(false, true, null, null);

    private final boolean moved;
    private final boolean stale;
    private final HistoryNavigationRestore engineRestore;
    private final RuntimeException restorePreparationFailure;

    private HistoryNavigationMutation(
        boolean moved,
        boolean stale,
        HistoryNavigationRestore engineRestore,
        RuntimeException restorePreparationFailure) {
      this.moved = moved;
      this.stale = stale;
      this.engineRestore = engineRestore;
      this.restorePreparationFailure = restorePreparationFailure;
    }

    private static HistoryNavigationMutation moved(
        HistoryNavigationRestore engineRestore, RuntimeException restorePreparationFailure) {
      return new HistoryNavigationMutation(true, false, engineRestore, restorePreparationFailure);
    }

    private boolean needsEngineRestore() {
      return engineRestore != null;
    }

    private boolean restoreEngine() {
      if (restorePreparationFailure != null) {
        throw restorePreparationFailure;
      }
      return engineRestore != null && engineRestore.execute();
    }

    private void applySuccessfulRestoreDisposition() {
      if (engineRestore != null) {
        engineRestore.applySuccessfulDisposition();
      }
    }

  }

  public void navigateHistorySteps(int delta) {
    if (delta == 0) {
      return;
    }
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> navigateHistorySteps(delta));
      return;
    }
    synchronized (this) {
      ArrayDeque<HistoryNavigationStep> steps = pendingHistoryNavigationSteps();
      if (historyNavigationHistory != history) {
        steps.clear();
        historyNavigationHistory = history;
      }
      HistoryNavigationStep step = delta > 0 ? HistoryNavigationStep.FORWARD : HistoryNavigationStep.BACKWARD;
      long count = Math.abs((long) delta);
      int last = delta > 0 ? lastMoveOfTheGame() : 0;
      BoardHistoryNode node = last == 0 ? null : pendingHistoryNavigationEndpoint(steps);
      boolean inTheGame = node != null && node.gameMove == last;
      for (long index = 0; index < count; index++) {
        if (inTheGame) {
          node = nextInTheGame(node, last);
          if (node == null) break;
        }
        steps.addLast(inTheGame ? HistoryNavigationStep.child(node) : step);
      }
    }
    drainHistoryNavigationOnEdt();
  }

  public void navigateToNode(BoardHistoryNode targetNode) {
    if (targetNode == null || engineGamePlaying()) {
      return;
    }
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> navigateToNode(targetNode));
      return;
    }
    synchronized (this) {
      if (!belongsToCurrentHistory(targetNode)) {
        return;
      }
      ArrayDeque<HistoryNavigationStep> steps = pendingHistoryNavigationSteps();
      if (historyNavigationHistory != history) {
        steps.clear();
        historyNavigationHistory = history;
      }
      BoardHistoryNode source = pendingHistoryNavigationEndpoint(steps);
      if (source == null) {
        steps.clear();
        historyNavigationHistory = null;
        return;
      }
      enqueueNavigationPath(source, targetNode, steps);
    }
    drainHistoryNavigationOnEdt();
  }

  private boolean belongsToCurrentHistory(BoardHistoryNode targetNode) {
    if (history == null) {
      return false;
    }
    BoardHistoryNode root = targetNode;
    while (root.previous().isPresent()) {
      root = root.previous().get();
    }
    return root == history.root();
  }

  private static void enqueueNavigationPath(
      BoardHistoryNode source, BoardHistoryNode target, ArrayDeque<HistoryNavigationStep> steps) {
    LinkedList<BoardHistoryNode> sourcePath = historyPath(source);
    LinkedList<BoardHistoryNode> targetPath = historyPath(target);
    int commonDepth = 0;
    int maximumCommonDepth = min(sourcePath.size(), targetPath.size());
    while (commonDepth < maximumCommonDepth
        && sourcePath.get(commonDepth) == targetPath.get(commonDepth)) {
      commonDepth++;
    }
    for (int index = sourcePath.size() - 1; index >= commonDepth; index--) {
      steps.addLast(HistoryNavigationStep.BACKWARD);
    }
    for (int index = commonDepth; index < targetPath.size(); index++) {
      steps.addLast(HistoryNavigationStep.child(targetPath.get(index)));
    }
  }

  private static LinkedList<BoardHistoryNode> historyPath(BoardHistoryNode node) {
    LinkedList<BoardHistoryNode> path = new LinkedList<>();
    while (true) {
      path.addFirst(node);
      Optional<BoardHistoryNode> previous = node.previous();
      if (previous.isEmpty()) {
        return path;
      }
      node = previous.get();
    }
  }

  private ArrayDeque<HistoryNavigationStep> pendingHistoryNavigationSteps() {
    if (pendingHistoryNavigationSteps == null) {
      pendingHistoryNavigationSteps = new ArrayDeque<>();
    }
    return pendingHistoryNavigationSteps;
  }

  private BoardHistoryNode pendingHistoryNavigationEndpoint(
      ArrayDeque<HistoryNavigationStep> steps) {
    BoardHistoryNode endpoint = history.getCurrentHistoryNode();
    for (HistoryNavigationStep step : steps) {
      if (step.kind == HistoryNavigationStepKind.BACKWARD) {
        endpoint = endpoint.previous().orElse(endpoint);
      } else if (step.kind == HistoryNavigationStepKind.FORWARD) {
        endpoint = endpoint.next().orElse(endpoint);
      } else {
        if (endpoint.indexOfNode(step.child) < 0) {
          return null;
        }
        endpoint = step.child;
      }
    }
    return endpoint;
  }

  private void drainHistoryNavigationOnEdt() {
    while (true) {
      BoardHistoryList expectedHistory;
      HistoryNavigationStep step;
      synchronized (this) {
        ArrayDeque<HistoryNavigationStep> steps = pendingHistoryNavigationSteps();
        if (historyRestoreInFlight) {
          return;
        }
        if (historyNavigationHistory == null || historyNavigationHistory != history) {
          steps.clear();
          historyNavigationHistory = null;
          return;
        }
        expectedHistory = historyNavigationHistory;
        step = steps.pollFirst();
        if (step == null) {
          historyNavigationHistory = null;
          return;
        }
      }

      HistoryNavigationMutation mutation;
      if (step.kind == HistoryNavigationStepKind.BACKWARD) {
        mutation = moveHistoryBackward(expectedHistory);
      } else if (step.kind == HistoryNavigationStepKind.FORWARD) {
        mutation = moveHistoryForward(expectedHistory, null);
      } else {
        mutation = moveHistoryForward(expectedHistory, step.child);
      }
      if (mutation.stale) {
        discardPendingHistoryNavigation();
        return;
      }
      if (!mutation.moved) {
        continue;
      }

      clearAfterMove();
      if (Lizzie.frame != null) {
        Lizzie.frame.refresh();
      }
      if (mutation.restorePreparationFailure != null) {
        failHistoryNavigation(expectedHistory);
        return;
      }
      if (!mutation.needsEngineRestore()) {
        continue;
      }

      synchronized (this) {
        if (Lizzie.board != this || history != expectedHistory) {
          pendingHistoryNavigationSteps().clear();
          historyNavigationHistory = null;
          return;
        }
        historyRestoreInFlight = true;
        activeHistoryRestoreHistory = expectedHistory;
      }
      HISTORY_RESTORE_EXECUTOR.execute(
          () -> {
            RuntimeException failure = null;
            boolean skippedStaleOwner = false;
            try {
              skippedStaleOwner = mutation.restoreEngine();
            } catch (RuntimeException restoreFailure) {
              failure = restoreFailure;
            }
            RuntimeException completionFailure = failure;
            boolean staleOwner = skippedStaleOwner;
            SwingUtilities.invokeLater(
                () ->
                    completeHistoryRestore(
                        expectedHistory, mutation, completionFailure, staleOwner));
          });
      return;
    }
  }

  private void completeHistoryRestore(
      BoardHistoryList expectedHistory,
      HistoryNavigationMutation mutation,
      RuntimeException failure,
      boolean skippedStaleOwner) {
    RuntimeException dispositionFailure = null;
    boolean continueNavigation = false;
    boolean staleOwner = skippedStaleOwner;
    synchronized (this) {
      if (activeHistoryRestoreHistory != expectedHistory) {
        return;
      }
      historyRestoreInFlight = false;
      activeHistoryRestoreHistory = null;
      if (Lizzie.board != this) {
        pendingHistoryNavigationSteps().clear();
        historyNavigationHistory = null;
      } else if (historyNavigationHistory == expectedHistory && failure != null) {
        if (mutation.engineRestore != null
            && !isCapturedPrimaryReady(mutation.engineRestore.primaryEngine)) {
          staleOwner = true;
        }
        if (!staleOwner) {
          pendingHistoryNavigationSteps().clear();
          historyNavigationHistory = null;
        }
      } else {
        if (historyNavigationHistory != null && historyNavigationHistory != history) {
          pendingHistoryNavigationSteps().clear();
          historyNavigationHistory = null;
        }
        if (failure == null && !staleOwner && history == expectedHistory) {
          try {
            mutation.applySuccessfulRestoreDisposition();
          } catch (RuntimeException restoreDispositionFailure) {
            dispositionFailure = restoreDispositionFailure;
            pendingHistoryNavigationSteps().clear();
            historyNavigationHistory = null;
          }
        }
        continueNavigation = dispositionFailure == null && historyNavigationHistory == history;
      }
    }
    if (failure != null && !staleOwner || dispositionFailure != null) {
      showHistoryRestoreFailure(failure != null ? failure : dispositionFailure);
    }
    if (dispositionFailure != null) {
      return;
    }
    if (continueNavigation || staleOwner) {
      drainHistoryNavigationOnEdt();
    }
  }

  private void failHistoryNavigation(BoardHistoryList expectedHistory) {
    synchronized (this) {
      if (historyNavigationHistory == expectedHistory) {
        pendingHistoryNavigationSteps().clear();
        historyNavigationHistory = null;
      }
    }
    showHistoryRestoreFailure(null);
  }

  private static void showHistoryRestoreFailure(Throwable failure) {
    if (Lizzie.frame != null) Lizzie.frame.endGameThatHasLostItsBoard();
    if (EngineFollowController.presentPositionRestoreFailure(failure)) {
      return;
    }
    if (Lizzie.resourceBundle != null
        && Lizzie.frame != null
        && Lizzie.frame.isDisplayable()) {
      Utils.showMsg(Lizzie.resourceBundle.getString("Leelaz.engineFailed"));
    }
  }

  private synchronized void discardPendingHistoryNavigation() {
    pendingHistoryNavigationSteps().clear();
    historyNavigationHistory = null;
  }

  private boolean isCapturedPrimaryReady(Leelaz engine) {
    return engine != null && Lizzie.leelaz == engine && isPrimaryEngineReady();
  }

  private boolean shouldForwardHistoryNavigationToPrimaryEngine() {
    return !isCollectingReadBoardSync()
        && !isLoadingFile
        && !isEngineAlignmentPending()
        && isPrimaryEngineReady();
  }

  private boolean navigationOwnsAlignment() {
    PendingAlignment pending = pendingAlignment;
    return pending != null && pending.history() == history && pending.navigationOwned();
  }

  private boolean shouldRestoreAfterNavigation(boolean crossedSnapshot) {
    if (!navigationOwnsAlignment()) {
      return crossedSnapshot && shouldForwardHistoryNavigationToPrimaryEngine();
    }
    return !isCollectingReadBoardSync() && !isLoadingFile && isPrimaryEngineReady()
        && !isEngineFollowTrialActive()
        && EngineManager.isEngineGameWoundUp()
        && (pendingAlignment.rejectedAnchor() == null
            || pendingAlignment.rejectedAnchor()
                != history.getCurrentHistoryNode().findEngineSnapshotAnchor());
  }

  private Optional<ExactSnapshotEngineRestore.PreparedRestore> prepareEngineHistoryRestore(
      Leelaz.ExactSnapshotRestoreAdmission admission, BoardHistoryNode target) {
    var prepared = ExactSnapshotEngineRestore.prepare(admission, target);
    if (target == history.getCurrentHistoryNode()
        && prepared.isPresent() && prepared.get().hasUnsupportedSetup()
        && (!isEngineAlignmentPending() || navigationOwnsAlignment())) {
      pendingAlignment = new PendingAlignment(history, true, target.findEngineSnapshotAnchor());
      advanceContextRevision();
    }
    return prepared;
  }

  private HistoryNavigationRestore prepareHistoryNavigationRestore(boolean stepIn) {
    return prepareHistoryNavigationRestore(stepIn, true);
  }

  private PonderResume pendingRestorePonder() {
    PendingAlignment pending = pendingAlignment;
    if (pending == null || pending.history() != history || pending.resumePonder() == null
        || !pending.resumePonder().isCurrent()) return null;
    // A failed or cancelled coordinator can leave the board gated until explicit recovery.
    return pending.navigationOwned() || (Lizzie.frame != null
        && Lizzie.frame.isAwaitingRestoredGamePosition(pending.history().getStart()))
        ? pending.resumePonder() : null;
  }

  /** Whether a restore is at work that lets the analysis go on by itself. */
  public boolean hasPendingRestorePonder() {
    return pendingAlignment != leftAlignment && pendingRestorePonder() != null;
  }

  public synchronized PonderResume capturePonderForHistoryReplacement() {
    Leelaz engine = Lizzie.leelaz;
    if (engine != null && engine.isPondering()) return PonderResume.forPrimary(engine);
    return pendingRestorePonder();
  }

  private Runnable navigationPonderDisposition(Leelaz engine, long generation) {
    PonderResume pending = pendingRestorePonder();
    return engine.isPondering() || (pending != null && pending.generation() == generation)
        ? engine::ponderIfAnalysisControlAllows : null;
  }

  private HistoryNavigationRestore prepareHistoryNavigationRestore(
      boolean stepIn, boolean preservePonder) {
    Leelaz engine = Lizzie.leelaz;
    long primaryEngineGeneration = Lizzie.capturePrimaryEngineGeneration(engine);
    if (primaryEngineGeneration < 0
        || !isCapturedPrimaryReady(engine)
        || !submitOrdinaryEngineForwarding(engine, () -> true)) {
      return null;
    }
    if (!stepIn && KataGoRuntimeHelper.isBenchmarkEngineSyncSuppressed()) {
      return null;
    }
    BoardHistoryNode targetNode = history.getCurrentHistoryNode();
    Runnable successfulDisposition =
        preservePonder ? navigationPonderDisposition(engine, primaryEngineGeneration) : null;
    Leelaz mirrorEngine = captureHistoryNavigationMirrorEngine(engine);
    Leelaz.ExactSnapshotRestoreAdmission admission =
        engine.captureHistoryNavigationExactSnapshotRestoreAdmission(mirrorEngine);
    Optional<ExactSnapshotEngineRestore.PreparedRestore> preparedRestore =
        prepareEngineHistoryRestore(admission, targetNode);
    if (preparedRestore.isPresent()) {
      ExactSnapshotEngineRestore.PreparedRestore exact = preparedRestore.get();
      HistoryNavigationRestore restore = new HistoryNavigationRestore(
          this, engine, mirrorEngine, engine.capturePositionRestore(mirrorEngine), false,
          primaryEngineGeneration,
          exact.komi(),
          () -> {
            if (stepIn && !Lizzie.runIfPrimaryEngine(engine, primaryEngineGeneration, engine::notPondering)) {
              exact.discard();
              return;
            }
            exact.execute();
          },
          exact::discard, successfulDisposition);
      return exact.hasUnsupportedSetup() ? restore : restore.ownNavigationAlignment();
    }
    Optional<Double> komi = captureCurrentGameKomi();
    List<String> fallbackCommands =
        captureRootRestoreCommands(engine, mirrorEngine, komi, getMoveList());
    return new HistoryNavigationRestore(
        this,
        engine,
        mirrorEngine,
        engine.capturePositionRestore(mirrorEngine),
        true,
        primaryEngineGeneration,
        komi,
        () ->
            restoreEnginePositionFromRoot(
                engine, mirrorEngine, fallbackCommands, primaryEngineGeneration),
        () -> {},
        successfulDisposition).ownNavigationAlignment();
  }

  private static boolean isUserInAGame() {
    LizzieFrame frame = Lizzie.frame;
    return frame != null
        && (frame.isPlayingAgainstLeelaz || frame.isGameByAnalysis() || frame.hasActiveHumanSlGame());
  }

  /** Every move that is played comes here, also one that the record has already. */
  private void markLineOfTheGame() {
    if (!isUserInAGame()) return;
    gameMoves++;
    for (BoardHistoryNode node = history.getCurrentHistoryNode();
        node != null;
        node = node.previous().orElse(null)) node.gameMove = gameMoves;
  }

  /** The moves that are marked until now are those of earlier games. */
  public void beginLineOfTheGame() {
    gameMovesBefore = gameMoves;
  }

  /**
   * After moves that were added to the record or put there again, which were marked like those of
   * the game. The next move marks the line, or the undo of an edit restores it.
   */
  public void unmarkLineOfTheGame() {
    history.getStart().gameMove = 0;
  }

  /** The number of the last move of the game, 0 before it and without a game. */
  private int lastMoveOfTheGame() {
    if (!isUserInAGame()) return 0;
    int last = history.getStart().gameMove;
    return last > gameMovesBefore ? last : 0;
  }

  /** Where the game goes on after {@code node}, null at its end. The engine can add its move there. */
  private synchronized BoardHistoryNode nextInTheGame(BoardHistoryNode node, int lastMove) {
    for (BoardHistoryNode child : node.getVariations()) {
      if (child.gameMove == lastMove) return child;
    }
    return null;
  }

  /**
   * The user goes forward. From a position of the game only along it, so not past its end, and from
   * any other as {@link #nextMove(boolean)}.
   */
  public boolean nextMovesOfTheUser(int steps, boolean needRefresh) {
    int last;
    boolean inTheGame;
    BoardHistoryNode next;
    synchronized (this) {
      BoardHistoryNode node = history.getCurrentHistoryNode();
      last = lastMoveOfTheGame();
      inTheGame = last != 0 && node.gameMove == last;
      next = inTheGame ? nextInTheGame(node, last) : null;
    }
    boolean moved = false;
    for (int i = 0; i < steps && (next != null || !inTheGame) && nextMove(false, next); i++) {
      moved = true;
      if (inTheGame) next = nextInTheGame(history.getCurrentHistoryNode(), last);
    }
    if (moved && needRefresh) {
      clearAfterMove();
      Lizzie.frame.refresh();
    }
    return moved;
  }

  /** Goes to the next coordinate, thread safe */
  public boolean nextMove(boolean needRefresh) {
    return nextMove(needRefresh, null);
  }

  private boolean nextMove(boolean needRefresh, BoardHistoryNode child) {
    HistoryNavigationMutation mutation = moveHistoryForward(null, child);
    if (!mutation.moved) {
      return false;
    }
    finishDirectHistoryNavigation(mutation);
    if (needRefresh) {
      clearAfterMove();
      Lizzie.frame.refresh();
    }
    return true;
  }

  private HistoryNavigationMutation moveHistoryForward(
      BoardHistoryList expectedHistory, BoardHistoryNode expectedChild) {
    markMoveNavigationForMovelistRefresh();
    synchronized (this) {
      if (expectedHistory != null && history != expectedHistory) {
        return HistoryNavigationMutation.STALE;
      }
      BoardHistoryNode currentNode = history.getCurrentHistoryNode();
      int childIndex = -1;
      Optional<BoardData> data;
      if (expectedChild == null) {
        data = history.getNext();
      } else {
        childIndex = currentNode.indexOfNode(expectedChild);
        if (childIndex < 0) {
          return HistoryNavigationMutation.STALE;
        }
        data = Optional.of(expectedChild.getData());
      }
      modifyStart();
      updateWinrate();
      if (data.isEmpty()) {
        modifyEnd();
        return HistoryNavigationMutation.NOT_MOVED;
      }
      if (expectedChild == null) {
        if (!shouldForwardHistoryNavigationToPrimaryEngine())
          history.nextVariation(0);
        else history.next();
      } else {
        history.nextVariation(childIndex);
      }
      if (Lizzie.config.playSound) Utils.playVoiceFile(history.getCurrentHistoryNode());
      advanceContextRevision();
      HistoryNavigationMutation mutation = forwardSelectedHistoryNode(true);
      updateIsBest();
      finishLocalHistoryNavigation();
      clearPressStoneInfo(null);
      return mutation;
    }
  }

  /**
   * Goes to the next coordinate, thread safe
   *
   * @param fromBackChildren by back children branch
   * @return true when has next variation
   */
  public boolean nextMove(int fromBackChildren) {
    markMoveNavigationForMovelistRefresh();
    synchronized (this) {
      return nextVariation(fromBackChildren);
    }
  }

  /** Save the move number for restore If in the branch, save the back routing from children */
  public void saveMoveNumber() {
    BoardHistoryNode currentNode = history.getCurrentHistoryNode();
    int curMoveNum = currentNode.getData().moveNumber;
    if (curMoveNum > 0) {
      if (!currentNode.isMainTrunk()) {
        // If in branch, save the back routing from children
        saveBackRouting(currentNode);
      }
      goToMoveNumber(0);
    }
    Optional.of(currentNode);
  }

  /** Save the back routing from children */
  public void saveBackRouting(BoardHistoryNode node) {
    Optional<BoardHistoryNode> prev = node.previous();
    prev.ifPresent(
        n -> {
          n.setFromBackChildren(n.getVariations().indexOf(node));
          saveBackRouting(n);
        });
  }

  public void restoreMoveNumber(
      ArrayList<Movelist> mv, boolean isEngineGame, Leelaz engine, boolean loadEngine) {
    if (loadEngine) {
      restoreEnginePosition(engine, mv, true, isEngineGame, false);
      return;
    }
    replayMovesToEngine(engine, mv);
  }

  private void finishDirectHistoryNavigation(HistoryNavigationMutation mutation) {
    if (!mutation.needsEngineRestore() && mutation.restorePreparationFailure == null) return;
    runPositionRestore(
        () -> {
          if (!mutation.restoreEngine()) mutation.applySuccessfulRestoreDisposition();
        },
        mutation.engineRestore);
  }

  private void runHistoryNavigationRestore(HistoryNavigationRestore restore) {
    if (restore != null) {
      runPositionRestore(() -> {
        if (!restore.execute()) restore.applySuccessfulDisposition();
      }, restore);
    }
  }

  private void runPositionRestore(Runnable restore, HistoryNavigationRestore engineRestore) {
    if (SwingUtilities.isEventDispatchThread() || Thread.holdsLock(this)) {
      HISTORY_RESTORE_EXECUTOR.execute(
          () -> {
            try {
              restore.run();
            } catch (RuntimeException failure) {
              // The next step has sent its own board, and tells if that fails.
              if (engineRestore != null && engineRestore.positionRestore.wasReplaced()) return;
              SwingUtilities.invokeLater(() -> showHistoryRestoreFailure(failure));
            }
          });
    } else {
      restore.run();
    }
  }

  void restoreHistoryNodeExact(BoardHistoryNode node) {
    Leelaz engine = Lizzie.leelaz;
    if (engine == null) return;
    Leelaz mirror = captureHistoryNavigationMirrorEngine(engine);
    HistoryNavigationRestore restore;
    synchronized (this) {
      if (!submitOrdinaryEngineForwarding(engine, () -> true)) return;
      long generation = Lizzie.capturePrimaryEngineGeneration(engine);
      Runnable disposition = navigationPonderDisposition(engine, generation);
      ExactSnapshotEngineRestore.PreparedRestore exact =
          prepareEngineHistoryRestore(
                  engine.captureHistoryNavigationExactSnapshotRestoreAdmission(mirror), node)
              .orElseThrow();
      restore =
          new HistoryNavigationRestore(
              this,
              engine,
              mirror,
              engine.capturePositionRestore(mirror),
              false,
              generation,
              exact.komi(),
              () -> {
                engine.notPondering();
                exact.execute();
              },
              exact::discard,
              disposition);
      if (node == history.getCurrentHistoryNode() && !exact.hasUnsupportedSetup()) {
        restore.ownNavigationAlignment();
      }
    }
    runHistoryNavigationRestore(restore);
  }

  private void restoreEnginePosition(
      Leelaz engine,
      ArrayList<Movelist> fallbackMoves,
      boolean loadEngine,
      boolean isEngineGame,
      boolean fromRoot) {
    restoreEnginePosition(engine, fallbackMoves, loadEngine, isEngineGame, fromRoot, null, null);
  }

  private void restoreEnginePosition(
      Leelaz engine,
      ArrayList<Movelist> fallbackMoves,
      boolean loadEngine,
      boolean isEngineGame,
      boolean fromRoot,
      PonderResume handback,
      Runnable confirmed) {
    if (engine == null) return;
    runHistoryNavigationRestore(
        prepareEnginePositionRestore(
            engine,
            captureHistoryNavigationMirrorEngine(engine),
            fallbackMoves,
            loadEngine,
            isEngineGame,
            fromRoot,
            handback,
            confirmed,
            false));
  }

  /** Captures the board now, for {@code engine} and {@code mirror}; null if they cannot take it. */
  private HistoryNavigationRestore prepareEnginePositionRestore(
      Leelaz engine,
      Leelaz mirror,
      ArrayList<Movelist> fallbackMoves,
      boolean loadEngine,
      boolean isEngineGame,
      boolean fromRoot,
      PonderResume handback,
      Runnable confirmed,
      boolean yieldsToEngineChange) {
    synchronized (this) {
      if (!submitOrdinaryEngineForwarding(engine, () -> true)) return null;
      if (handback != null && (!handback.isCurrent() || engine != Lizzie.leelaz)) return null;
      // The restore of a navigation that this one replaces can no longer let the analysis go on.
      boolean replacesNavigation =
          navigationOwnsAlignment()
              && engine == Lizzie.leelaz
              && !loadEngine
              && engine.isStillBeside(mirror);
      boolean resumePonder =
          engine.isPondering() || (replacesNavigation && pendingRestorePonder() != null);
      Optional<ExactSnapshotEngineRestore.PreparedRestore> exact =
          fromRoot
              ? Optional.empty()
              : prepareEngineHistoryRestore(
                  engine.captureBoardSyncExactSnapshotRestoreAdmission(mirror),
                  history.getCurrentHistoryNode());
      Optional<Double> komi = exact.isPresent() ? exact.get().komi() : captureCurrentGameKomi();
      Runnable commands;
      Runnable discard;
      if (exact.isPresent()) {
        commands = exact.get()::execute;
        discard = exact.get()::discard;
      } else {
        List<String> frozenCommands =
            captureRootRestoreCommands(
                engine, mirror, komi, fallbackMoves == null ? getMoveList() : fallbackMoves);
        commands = () -> replayCommandsToFrozenRestoreTargets(engine, mirror, frozenCommands);
        discard = () -> {};
      }
      Leelaz.PositionRestore position =
          yieldsToEngineChange
              ? engine.capturePositionRestoreUnlessBoardIsAwaited(mirror)
              : handback == null
                  ? engine.capturePositionRestore(mirror)
                  : engine.capturePositionRestoreForPonder(mirror, handback);
      if (position == null) {
        discard.run();
        return null;
      }
      Runnable disposition =
          loadEngine
              ? () -> Lizzie.initializeAfterVersionCheck(isEngineGame, engine)
              : resumePonder ? engine::ponder : null;
      Runnable handBack = null;
      if (handback != null) {
        BoardHistoryNode node = history.getCurrentHistoryNode();
        long revision = getContextRevision();
        handBack = () -> SwingUtilities.invokeLater(() -> {
          if (Lizzie.board == this && getContextRevision() == revision
              && history.getCurrentHistoryNode() == node
              && engine.isStillBeside(mirror) && handback.isCurrent())
            confirmed.run();
        });
        disposition = handBack;
      }
      if (replacesNavigation) {
        Runnable next = handBack;
        disposition = () -> {
          // An analysis that was asked for in the meantime has not reached the engine.
          if (resumePonder || engine.isPondering()) engine.ponderIfAnalysisControlAllows();
          if (next != null) next.run();
        };
      }
      HistoryNavigationRestore restore = new HistoryNavigationRestore(
          this,
          engine,
          mirror,
          position,
          exact.isEmpty(),
          handback == null ? Lizzie.capturePrimaryEngineGeneration(engine) : handback.generation(),
          komi,
          commands,
          discard,
          disposition);
      return replacesNavigation && (exact.isEmpty() || !exact.get().hasUnsupportedSetup())
          ? restore.takeOverNavigationAlignment(resumePonder)
          : restore;
    }
  }

  private void replayMovesToEngine(Leelaz engine, ArrayList<Movelist> moves) {
    replayMovesToEngine(engine, resolveReplayMirrorEngine(engine), moves);
  }

  private void replayMovesToEngine(
      Leelaz engine, Leelaz mirrorEngine, ArrayList<Movelist> moves) {
    int length = moves.size();
    for (int i = 0; i < length; i++) {
      Movelist move = moves.get(length - 1 - i);
      String moveName = move.ispass ? "pass" : convertCoordinatesToName(move.x, move.y);
      sendEngineMove(engine, move.isblack, moveName);
      if (mirrorEngine != null) {
        sendEngineMoveWithoutMirror(mirrorEngine, move.isblack, moveName);
      }
    }
  }

  private List<String> captureRootRestoreCommands(
      Leelaz engine, Leelaz mirror, Optional<Double> gameKomi, ArrayList<Movelist> moves) {
    List<String> commands = new ArrayList<>();
    int width = boardWidth;
    int height = boardHeight;
    if (engine.width != width
        || engine.height != height
        || (mirror != null && (mirror.width != width || mirror.height != height))) {
      commands.add(
          width == height ? "boardsize " + width : "rectangular_boardsize " + width + " " + height);
    }
    gameKomi.ifPresent(komi -> commands.add("komi " + komi));
    commands.add("clear_board");
    commands.addAll(captureHistoryNavigationRootReplayCommands(moves));
    return List.copyOf(commands);
  }

  private List<String> captureHistoryNavigationRootReplayCommands(ArrayList<Movelist> moves) {
    ArrayList<String> commands = new ArrayList<>(moves.size());
    for (int index = moves.size() - 1; index >= 0; index--) {
      Movelist move = moves.get(index);
      String moveName = move.ispass ? "pass" : convertCoordinatesToName(move.x, move.y);
      commands.add("play " + (move.isblack ? "B" : "W") + " " + moveName);
    }
    return List.copyOf(commands);
  }

  private void restoreEnginePositionFromRoot(
      Leelaz engine,
      Leelaz mirrorEngine,
      List<String> commands,
      long primaryEngineGeneration) {
    for (String command : commands) {
      beforeHistoryNavigationRootReplayCommand(command);
      if (!Lizzie.runIfPrimaryEngine(
          engine,
          primaryEngineGeneration,
          () -> {
            replayRootCommand(engine, command);
            if (mirrorEngine != null) {
              replayRootCommand(mirrorEngine, command);
            }
          })) {
        return;
      }
    }
  }
  void beforeHistoryNavigationRootReplayCommand(String command) {}


  private void replayCommandsToFrozenRestoreTargets(
      Leelaz engine, Leelaz mirrorEngine, List<String> commands) {
    for (String command : commands) {
      replayRootCommand(engine, command);
      if (mirrorEngine != null) {
        replayRootCommand(mirrorEngine, command);
      }
    }
  }

  private static void replayRootCommand(Leelaz engine, String command) {
    engine.sendCommandNoLeelaz2(command);
    if (command.startsWith("komi ")) {
      engine.komi = Float.parseFloat(command.substring("komi ".length()));
    }
  }

  private void replayMovesToCapturedRestoreTarget(Leelaz engine, ArrayList<Movelist> moves) {
    int length = moves.size();
    for (int i = 0; i < length; i++) {
      Movelist move = moves.get(length - 1 - i);
      String moveName = move.ispass ? "pass" : convertCoordinatesToName(move.x, move.y);
      engine.sendCapturedRestoreCommand("play " + (move.isblack ? "B" : "W") + " " + moveName);
    }
  }

  /** Go to where this move was played. Setup made after it is not applied yet; 0 is the start. */
  public boolean goToMoveNumber(int moveNumber) {
    return goToMoveNumberHelper(moveNumber, false);
  }

  public boolean goToMoveNumberWithinBranch(int moveNumber) {
    return goToMoveNumberHelper(moveNumber, true);
  }

  public boolean goToMoveNumberBeyondBranch(int moveNumber) {
    leaveBranchShorterThan(moveNumber);
    return goToMoveNumber(moveNumber);
  }

  /** Go to the position this move was played from, with any setup made since the move before it. */
  public boolean goToPositionBeforeMove(int moveNumber) {
    BoardHistoryNode current = history.getCurrentHistoryNode();
    BoardHistoryNode node = current.nodeAtMoveNumber(moveNumber);
    if (node.getData().moveNumber >= moveNumber) node = node.previous().orElse(node);
    return stepToNode(node, current.getData().moveNumber < moveNumber, false);
  }

  public boolean goToPositionBeforeMoveBeyondBranch(int moveNumber) {
    leaveBranchShorterThan(moveNumber - 1);
    return goToPositionBeforeMove(moveNumber);
  }

  /** Same, for a move listed from the main trunk while the cursor may be in a branch. */
  public boolean goToPositionBeforeMoveOnMainTrunk(int moveNumber) {
    boolean leftBranch = leaveBranch();
    return goToPositionBeforeMove(moveNumber) || leftBranch;
  }

  public boolean goToMoveNumberOnMainTrunk(int moveNumber) {
    boolean leftBranch = leaveBranch();
    return goToMoveNumber(moveNumber) || leftBranch;
  }

  private boolean leaveBranch() {
    BoardHistoryNode fork = history.getCurrentHistoryNode();
    while (!fork.isMainTrunk()) fork = fork.previous().orElseThrow();
    return stepToNode(fork, false, false);
  }

  private void leaveBranchShorterThan(int moveNumber) {
    // Go to main trunk if current branch is shorter than moveNumber.
    if (moveNumber > history.currentBranchLength() && moveNumber <= history.mainTrunkLength()) {
      goToMoveNumber(0);
    }
  }

  private boolean goToMoveNumberHelper(int moveNumber, boolean withinBranch) {
    BoardHistoryNode current = history.getCurrentHistoryNode();
    return stepToNode(
        current.nodeAtMoveNumber(moveNumber),
        current.getData().moveNumber < moveNumber,
        withinBranch);
  }

  /** Walk node by node, so the engine follows, to a node ahead of or behind the current one. */
  private boolean stepToNode(BoardHistoryNode target, boolean forward, boolean withinBranch) {
    if (engineGamePlaying()) return false;
    if (Lizzie.config.noRefreshOnMouseMove) {
      LizzieFrame.boardRenderer.clearBranch();
      if (Lizzie.config.isDoubleEngineMode()) LizzieFrame.boardRenderer2.clearBranch();
    }
    boolean moved = false;
    while (history.getCurrentHistoryNode() != target) {
      if (withinBranch && !forward && !history.getCurrentHistoryNode().isFirstChild()) {
        break;
      }
      if (!(forward ? nextMove(false) : previousMove(false))) {
        break;
      }
      moved = true;
    }
    if (moved) {
      clearAfterMove();
      Lizzie.frame.refresh();
    }
    return moved;
  }

  /** The cursor is local. Only the selected node determines what can be sent to the engine. */
  private HistoryNavigationMutation forwardSelectedHistoryNode(boolean specifyNextPlayer) {
    BoardHistoryNode node = history.getCurrentHistoryNode();
    boolean crossedSnapshot = node.requiresEngineSnapshot();
    if (stepFollowsAnEarlierBoard()) return HistoryNavigationMutation.moved(null, null);
    if (crossedSnapshot || isEngineAlignmentPending()) {
      return restoreAfterHistoryStep(crossedSnapshot, true);
    }
    BoardData data = node.getData();
    if (!isHistoryAction(data)) {
      rebindAnalysisAfterUnplayedStep();
    } else if (shouldForwardHistoryNavigationToPrimaryEngine()) {
      String coordinate;
      if (data.isMoveNode()) {
        int[] point = data.lastMove.orElseThrow();
        coordinate = convertCoordinatesToName(point[0], point[1]);
      } else {
        coordinate = "pass";
      }
      submitOrdinaryEngineForwarding(Lizzie.leelaz, () -> {
        if (specifyNextPlayer) {
          Lizzie.leelaz.playMove(data.lastMoveColor, coordinate, true, data.blackToPlay);
        } else {
          feedEngineForMainlineMove(data.lastMoveColor, coordinate);
        }
        return true;
      });
    }
    return HistoryNavigationMutation.moved(null, null);
  }

  // A redundant PL or dummy placeholder changes the analysis target without a play or undo.
  private void rebindAnalysisAfterUnplayedStep() {
    modifyEnd();
    if (!shouldForwardHistoryNavigationToPrimaryEngine() || isEngineFollowTrialActive()) return;
    Leelaz engine = Lizzie.leelaz;
    if (engine.isPondering()) {
      submitOrdinaryEngineForwarding(engine, engine::ponderIfAnalysisControlAllows);
    }
  }

  private HistoryNavigationMutation restoreAfterHistoryStep(boolean crossedSnapshot, boolean stepIn) {
    try {
      HistoryNavigationRestore restore = shouldRestoreAfterNavigation(crossedSnapshot)
          ? prepareHistoryNavigationRestore(stepIn) : null;
      return HistoryNavigationMutation.moved(restore, null);
    } catch (RuntimeException failure) {
      return HistoryNavigationMutation.moved(null, failure);
    }
  }

  /** Goes to the next variation, thread safe */
  public boolean nextVariation(int idx) {
    synchronized (this) {
      modifyStart();
      updateWinrate();
      if (history.nextVariation(idx).isPresent()) {
        advanceContextRevision();
        updateIsBest();
        HistoryNavigationMutation mutation = forwardSelectedHistoryNode(false);
        finishLocalHistoryNavigation();
        finishDirectHistoryNavigation(mutation);
        modifyEnd();
        Lizzie.frame.refresh();
        return true;
      }
      modifyEnd();
      return false;
    }
  }

  /**
   * Returns all the nodes at the given depth in the history tree, always including a node from the
   * main variation (possibly less deep that the given depth).
   *
   * @return the list of candidate nodes
   */
  private List<BoardHistoryNode> branchCandidates(BoardHistoryNode node) {
    BoardHistoryNode calcDepthNode = node;
    int targetDepth = 0;
    while (calcDepthNode.previous().isPresent()) {
      targetDepth++;
      calcDepthNode = calcDepthNode.previous().get();
    }
    Stream<BoardHistoryNode> nodes = singletonList(history.root()).stream();
    for (int i = 0; i < targetDepth; i++) {
      nodes = nodes.flatMap(n -> n.getVariations().stream());
    }
    LinkedList<BoardHistoryNode> result = nodes.collect(Collectors.toCollection(LinkedList::new));

    if (result.isEmpty() || !result.get(0).isMainTrunk()) {
      BoardHistoryNode endOfMainTrunk = history.root();
      while (endOfMainTrunk.next().isPresent()) {
        endOfMainTrunk = endOfMainTrunk.next().get();
      }
      result.addFirst(endOfMainTrunk);
      return result;
    } else {
      return result;
    }
  }

  /**
   * Moves to next variation (variation to the right) if possible. The variation must have a move
   * with the same move number as the current move in it.
   *
   * @return true if there exist a target variation
   */
  public boolean nextBranch() {
    BoardHistoryNode targetNode = null;
    synchronized (this) {
      BoardHistoryNode currentNode = history.getCurrentHistoryNode();
      boolean foundCurrent = false;
      for (BoardHistoryNode candidate : branchCandidates(currentNode)) {
        if (foundCurrent) {
          targetNode = candidate;
          break;
        }
        foundCurrent = candidate == currentNode;
      }
    }
    if (targetNode != null) {
      navigateToNode(targetNode);
      return true;
    }
    return false;
  }

  /**
   * Moves to previous variation (variation to the left) if possible, or back to main trunk To move
   * to another variation, the variation must have the same number of moves in it.
   *
   * <p>Note: This method will always move back to main trunk, even if variation has more moves than
   * main trunk (if this case it will move to the last move in the trunk).
   *
   * @return true if there exist a target variation
   */
  public boolean previousBranch() {
    BoardHistoryNode targetNode = null;
    synchronized (this) {
      BoardHistoryNode currentNode = history.getCurrentHistoryNode();
      for (BoardHistoryNode candidate : branchCandidates(currentNode)) {
        if (candidate == currentNode) {
          break;
        }
        targetNode = candidate;
      }
    }
    if (targetNode != null) {
      navigateToNode(targetNode);
      return true;
    }
    return false;
  }

  /**
   * Jump anywhere in the board history tree.
   *
   * @param targetNode history node to be located
   * @return void
   */
  public void moveToAnyPosition(BoardHistoryNode targetNode) {
    if (isCollectingReadBoardSync() || isLoadingFile
        || (isEngineAlignmentPending() && !navigationOwnsAlignment())) {
      synchronized (this) {
        if (history.getCurrentHistoryNode() == targetNode) return;
        if (Lizzie.leelaz != null) updateWinrate();
        history.setHead(targetNode);
        advanceContextRevision();
        updateIsBest();
        finishLocalHistoryNavigation();
        clearPressStoneInfo(null);
      }
      return;
    }
    moveToAnyPosition(targetNode, null, history.getCurrentHistoryNode(), false);
  }

  /** Updates the authoritative ReadBoard position without forwarding commands to its engine owner. */
  public synchronized void applyReadBoardSyncLocally(Runnable localChanges) {
    readBoardSyncThread = Thread.currentThread();
    try {
      localChanges.run();
    } finally {
      readBoardSyncThread = null;
    }
  }

  /** Applies one ordinary ReadBoard sync locally, then confirms only its final engine target. */
  public synchronized CompletableFuture<Void> applyReadBoardSync(
      Runnable localChanges, java.util.function.BooleanSupplier requiresConfirmation) {
    BoardHistoryList sourceHistory = history;
    BoardHistoryNode source = history.getCurrentHistoryNode();
    applyReadBoardSyncLocally(localChanges);
    BoardHistoryNode target = history.getCurrentHistoryNode();
    if (!requiresConfirmation.getAsBoolean() && sourceHistory == history && source == target) {
      return CompletableFuture.completedFuture(null);
    }
    CompletableFuture<Void> confirmed = new CompletableFuture<>();
    try {
      moveToAnyPosition(target, confirmed, source, sourceHistory != history);
    } catch (RuntimeException failure) {
      confirmed.completeExceptionally(failure);
    }
    return confirmed;
  }

  private boolean isCollectingReadBoardSync() {
    return readBoardSyncThread == Thread.currentThread();
  }

  private void moveToAnyPosition(
      BoardHistoryNode targetNode,
      CompletableFuture<Void> syncConfirmation,
      BoardHistoryNode sourceNode,
      boolean fullRestore) {
    if (engineGamePlaying()) {
      if (syncConfirmation != null)
        syncConfirmation.completeExceptionally(
            new IllegalStateException("Engine game owns board synchronization"));
      return;
    }
    BoardHistoryNode expectedCurrent = history.getCurrentHistoryNode();
    List<Integer> targetParents = new ArrayList<Integer>();
    List<Integer> sourceParents = new ArrayList<Integer>();

    BiConsumer<BoardHistoryNode, List<Integer>> populateParent =
        (node, parentList) -> {
          Optional<BoardHistoryNode> prevNode = node.previous();
          while (prevNode.isPresent()) {
            BoardHistoryNode p = prevNode.get();
            for (int m = 0; m < p.numberOfChildren(); m++) {
              if (p.getVariation(m).get() == node) {
                parentList.add(m);
              }
            }
            node = p;
            prevNode = p.previous();
          }
        };

    // Compute the path from the current node to the root
    populateParent.accept(sourceNode, sourceParents);

    // Compute the path from the target node to the root
    populateParent.accept(targetNode, targetParents);

    // Compute the distance from source to the deepest common answer
    int targetDepth = targetParents.size();
    int sourceDepth = sourceParents.size();
    int maxDepth = min(targetParents.size(), sourceParents.size());
    int depth;
    for (depth = 0; depth < maxDepth; depth++) {
      int sourceParent = sourceParents.get(sourceDepth - depth - 1);
      int targetParent = targetParents.get(targetDepth - depth - 1);
      if (sourceParent != targetParent) {
        break;
      }
    }

    if (syncConfirmation != null) {
      HistoryNavigationRestore restore;
      synchronized (this) {
        if (history.getCurrentHistoryNode() != expectedCurrent) {
          syncConfirmation.completeExceptionally(
              new IllegalStateException("Sync target superseded"));
          return;
        }
        markMoveNavigationForMovelistRefresh();
        if (Lizzie.leelaz != null) {
          modifyStart();
          updateWinrate();
        }
        history.setHead(targetNode);
        advanceContextRevision();
        boolean predecessorUnconfirmed =
            lastSyncNavigation != null
                && (!lastSyncNavigation.isDone() || lastSyncNavigation.isCompletedExceptionally());
        lastSyncNavigation = syncConfirmation;
        if (!shouldForwardHistoryNavigationToPrimaryEngine() && !shouldRestoreAfterNavigation(false)) {
          restore = null;
        } else if (fullRestore || navigationOwnsAlignment()
            || predecessorUnconfirmed
            || sourceNode == targetNode
            || crossesSnapshotBoundary(sourceNode, sourceDepth - depth)
            || crossesSnapshotBoundary(targetNode, targetDepth - depth)) {
          restore = prepareHistoryNavigationRestore(false, false);
        } else {
          Leelaz engine = Lizzie.leelaz;
          Leelaz mirror = captureHistoryNavigationMirrorEngine(engine);
          // These commands bring no komi, so the engine still has the present one.
          Optional<Double> komi = captureCurrentGameKomi();
          List<String> commands = new ArrayList<>();
          BoardHistoryNode node = sourceNode;
          for (int index = 0; index < sourceDepth - depth; index++) {
            if (node.getData().isMoveNode() || isKnownPass(node.getData())) commands.add("undo");
            node = node.previous().orElseThrow();
          }
          for (int index = targetDepth - depth; index > 0; index--) {
            node = node.getVariation(targetParents.get(index - 1)).orElseThrow();
            BoardData data = node.getData();
            if (data.isMoveNode() || isKnownPass(data)) {
              String coordinate =
                  data.isMoveNode()
                      ? convertCoordinatesToName(
                          data.lastMove.orElseThrow()[0], data.lastMove.orElseThrow()[1])
                      : "pass";
              commands.add(
                  "play " + (data.lastMoveColor == Stone.BLACK ? "B" : "W") + " " + coordinate);
            }
          }
          List<String> capturedCommands = List.copyOf(commands);
          restore =
              new HistoryNavigationRestore(
                  this,
                  engine,
                  mirror,
                  engine.capturePositionTransition(mirror),
                  false,
                  Lizzie.capturePrimaryEngineGeneration(engine),
                  komi,
                  () -> replayCommandsToFrozenRestoreTargets(engine, mirror, capturedCommands),
                  () -> {},
                  null);
        }
        updateIsBest();
        finishLocalHistoryNavigation();
        clearPressStoneInfo(null);
      }
      if (Lizzie.leelaz != null) modifyEnd();
      if (Lizzie.frame != null) Lizzie.frame.refresh();
      if (restore == null) {
        syncConfirmation.completeExceptionally(
            new IllegalStateException("Sync engine unavailable"));
      } else {
        HISTORY_RESTORE_EXECUTOR.execute(
            () -> {
              try {
                if (!restore.execute()
                    && !restore.skipSuccessfulDisposition
                    && restore.capturedPrimaryIsCurrent()) {
                  syncConfirmation.complete(null);
                } else {
                  syncConfirmation.completeExceptionally(
                      new IllegalStateException("Sync target superseded"));
                }
              } catch (RuntimeException failure) {
                syncConfirmation.completeExceptionally(failure);
              }
            });
      }
      return;
    }

    if (navigationOwnsAlignment() || crossesSnapshotBoundary(sourceNode, sourceDepth - depth)
        || crossesSnapshotBoundary(targetNode, targetDepth - depth)) {
      HistoryNavigationRestore restore;
      synchronized (this) {
        if (history.getCurrentHistoryNode() != sourceNode) return;
        markMoveNavigationForMovelistRefresh();
        modifyStart();
        updateWinrate();
        history.setHead(targetNode);
        advanceContextRevision();
        restore =
            !stepFollowsAnEarlierBoard() && shouldRestoreAfterNavigation(true)
                ? prepareHistoryNavigationRestore(false)
                : null;
        updateIsBest();
        finishLocalHistoryNavigation();
        clearPressStoneInfo(null);
      }
      runHistoryNavigationRestore(restore);
      modifyEnd();
      if (Lizzie.frame != null) Lizzie.frame.refresh();
      return;
    }

    // Move all the way up to the deepest common ansestor
    for (int m = 0; m < sourceDepth - depth; m++) {
      previousMove(false);
    }

    // Then all the way down to the target
    for (int m = targetDepth - depth; m > 0; m--) {
      nextVariation(targetParents.get(m - 1));
    }
  }

  private static boolean crossesSnapshotBoundary(BoardHistoryNode node, int steps) {
    for (int index = 0; index < steps; index++) {
      if (node.requiresEngineSnapshot()) return true;
      node = node.previous().orElseThrow();
    }
    return false;
  }

  public void moveBranchUp() {
    synchronized (this) {
      history.getCurrentHistoryNode().topOfBranch().moveUp();
      setMovelistAll();
    }
  }

  public void moveBranchDown() {
    synchronized (this) {
      history.getCurrentHistoryNode().topOfBranch().moveDown();
      setMovelistAll();
    }
  }

  public void deleteMove() {
    EngineForwardingPlan forwarding = EngineForwardingPlan.none();
    synchronized (this) {
      BoardHistoryNode currentNode = history.getCurrentHistoryNode();
      if (currentNode.next(true).isPresent()) {
        // Will delete more than one move, ask for confirmation
        int ret =
            JOptionPane.showConfirmDialog(
                Lizzie.frame,
                Lizzie.resourceBundle.getString("LizzieFrame.deleteMoves"),
                Lizzie.resourceBundle.getString("LizzieFrame.delete"),
                JOptionPane.OK_CANCEL_OPTION);
        if (ret != JOptionPane.OK_OPTION) {
          return;
        }
      }
      saveListForEdit();
      if (currentNode.previous().isPresent()) {
        BoardHistoryNode pre = currentNode.previous().get();
        previousMove(true);
        int idx = pre.indexOfNode(currentNode);
        pre.deleteChild(idx);
        if (currentNode.isMainTrunk()) {
          for (int i = 0; i < this.movelistwr.size(); i++) {
            if (movelistwr.get(i).movenum == currentNode.getData().moveNumber) {
              for (int j = i; j < this.movelistwr.size(); j++) {
                movelistwr.get(j).isdelete = true;
              }
              break;
            }
          }
        }
        Lizzie.board.clearNodeInfo(Lizzie.board.getHistory().getStart());
        Lizzie.board.setMovelistAll();
      } else {
        forwarding = clearBoardState(false); // Clear the board if we're at the top
      }
    }
    forwarding.forward();
    Lizzie.frame.redrawTree = true;
    // LizzieFrame.forceRecreate = true;
  }

  public void deleteMoveNoHintAfter() {
    deleteMoveNoHintAfter(true);
  }

  /** An enclosing edit can reuse its already captured single undo state. */
  public void deleteMoveNoHintAfter(boolean captureUndo) {
    if (!history.getCurrentHistoryNode().next().isPresent()) return;
    if (captureUndo) saveListForEdit();
    EngineForwardingPlan forwarding = EngineForwardingPlan.none();
    synchronized (this) {
      BoardHistoryNode currentNode = history.getCurrentHistoryNode().next().get();
      if (currentNode.previous().isPresent()) {
        BoardHistoryNode pre = currentNode.previous().get();
        // previousMove();
        int idx = pre.indexOfNode(currentNode);
        pre.deleteChild(idx);
        if (currentNode.isMainTrunk()) {
          for (int i = 0; i < this.movelistwr.size(); i++) {
            if (movelistwr.get(i).movenum == currentNode.getData().moveNumber) {
              for (int j = i; j < this.movelistwr.size(); j++) {
                movelistwr.get(j).isdelete = true;
              }
              break;
            }
          }
        }
        // Lizzie.board.clearNodeInfo(Lizzie.board.getHistory().getStart());
        // Lizzie.board.setMovelistAll();
      } else {
        forwarding = clearBoardState(false); // Clear the board if we're at the top
      }
    }
    forwarding.forward();
    Lizzie.frame.redrawTree = true;
    // LizzieFrame.forceRecreate = true;
  }

  public void deleteMoveNoHint() {
    deleteMoveNoHint(true);
  }

  /** An enclosing edit can reuse its already captured single undo state. */
  public void deleteMoveNoHint(boolean captureUndo) {
    EngineForwardingPlan forwarding = EngineForwardingPlan.none();
    synchronized (this) {
      BoardHistoryNode currentNode = history.getCurrentHistoryNode();
      if (captureUndo) saveListForEdit();
      if (currentNode.previous().isPresent()) {
        BoardHistoryNode pre = currentNode.previous().get();
        previousMove(true);
        int idx = pre.indexOfNode(currentNode);
        pre.deleteChild(idx);
        if (currentNode.isMainTrunk()) {
          for (int i = 0; i < this.movelistwr.size(); i++) {
            if (movelistwr.get(i).movenum == currentNode.getData().moveNumber) {
              for (int j = i; j < this.movelistwr.size(); j++) {
                movelistwr.get(j).isdelete = true;
              }
              break;
            }
          }
        }
        Lizzie.board.clearNodeInfo(Lizzie.board.getHistory().getStart());
        Lizzie.board.setMovelistAll();
      } else {
        forwarding = clearBoardState(false); // Clear the board if we're at the top
      }
    }
    forwarding.forward();
    Lizzie.frame.redrawTree = true;
    // LizzieFrame.forceRecreate = true;
  }

  public void deleteBranch() {
    BoardHistoryNode original = history.getCurrentHistoryNode();
    undoToChildOfPreviousWithVariation();
    BoardHistoryNode branch = history.getCurrentHistoryNode();
    deleteMove();
    boolean canceled = history.getCurrentHistoryNode() == branch;
    if (canceled) {
      stepToNode(original, true, false);
    }
    Lizzie.board.clearNodeInfo(Lizzie.board.getHistory().getStart());
    Lizzie.board.setMovelistAll();
  }

  public BoardData getData() {
    return history.getData();
  }

  /** Merge a live record under the edit locks. Preparation returns the same-game delta
   * that also belongs on the alternate setup, or null for a complete replacement record. */
  public int syncOnlineHistory(
      BoardHistoryList source, Function<BoardHistoryList, Consumer<BoardHistoryList>> prepareSource) {
    PendingAlignment restore;
    int diff;
    boolean geometryChanged;
    synchronized (this) {
      synchronized (history) {
        BoardData previous = history.getData();
        BoardHistoryNode displayedRoot = history.getStart();
        BoardHistoryNode incomingRoot = source.getStart();
        long scoringRevision = history.getGameInfo().rulesMetadataRevision();
        BoardHistoryNode.runWithoutGlobalMoveSideEffects(
            BoardHistoryNode.startsBranchNumberingAtOne(), () -> {
              var update = prepareSource.apply(history);
              if (update == null || matchesOnlineGeometry(incomingRoot.getData().zobrist,
                  displayedRoot.getData().zobrist)) {
                updateOnlineSetupUndo(source, update);
              }
            });
        Zobrist geometry = incomingRoot.getData().zobrist;
        geometryChanged = !matchesOnlineGeometry(geometry, displayedRoot.getData().zobrist);
        // Equal-area rectangles can have identical stone arrays and different replay coordinates.
        diff = history.sync(source,
            geometryChanged || history.getGameInfo().rulesMetadataRevision() != scoringRevision);
        endScoreOfLostPosition();
        if (geometryChanged) {
          syncBoardDimensions(geometry.width(), geometry.height());
          cleanedittemp();
          setSetupMode(false);
          isExtremlySmallBoard = boardWidth < 4;
          forceRefresh = true;
          forceRefresh2 = true;
          clearTsumegoStatus();
        }
        if (geometryChanged || (previous != history.getData()
            && (!isEngineFollowTrialActive() || isEngineAlignmentPending()))) {
          requireEngineAlignment(capturePonderForHistoryReplacement());
          restore = pendingAlignment;
        } else {
          restore = null;
        }
      }
    }
    // The record can bring analysis for the moves it changed.
    if (diff >= 0) setMovelistAll();
    if (diff >= 0 && Lizzie.webBoardManager != null) {
      Lizzie.webBoardManager.retireInvalidTrial(this);
    }
    if (geometryChanged) {
      notifyReadBoardHistoryOverwritten();
      LizzieFrame.forceRecreate = true;
      if (Lizzie.frame != null) Lizzie.frame.refresh();
    } else if (diff >= 0) {
      EngineFollowController follow = Lizzie.engineFollowController;
      if (follow != null) follow.onOnlineHistoryChanged();
    }
    scheduleOnlineRestore(restore, geometryChanged);
    recountShownScore();
    return diff;
  }

  private static boolean matchesOnlineGeometry(Zobrist incoming, Zobrist displayed) {
    return matchesBoardSize(incoming) && matchesBoardSize(displayed);
  }

  private void scheduleOnlineRestore(PendingAlignment restore, boolean historyReplaced) {
    if (restore == null || Lizzie.frame == null
        || (EngineManager.isEmpty && !(historyReplaced && Lizzie.webBoardManager != null))) return;
    SwingUtilities.invokeLater(() -> {
      // An active display owns incremental corrections. After it closes, the frame can still
      // queue the newest desktop restore behind its pending trial commands.
      LizzieFrame frame = Lizzie.frame;
      if (Lizzie.board == this && frame != null && pendingAlignment == restore
          && (historyReplaced || !frame.isTrialActive())) {
        frame.synchronizeRestoredGame(restore.resumePonder());
      }
    });
  }

  public BoardHistoryList getHistory() {
    return history;
  }

  /** Keep the undoable setup and the displayed setup on the same live game sequence. */
  private void updateOnlineSetupUndo(
      BoardHistoryList source, Consumer<BoardHistoryList> update) {
    GameStateSnapshot target = stateBeforeEdit != null ? stateBeforeEdit : stateAfterEdit;
    if (target == null || target.setupEditGame == null) return;
    if (update == null || target.setupEditGame != history.getGameInfo()) {
      cleanedittemp();
      return;
    }
    if (target.onlineHistory == null) {
      target.onlineHistory = target.history.restore(
          target.isPkBoard, Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts);
      target.history = null;
    }
    target.onlineHistory.applyOnlineUpdate(update);
    // The alternate setup must retain the received variations as well as the live main line.
    if (target.onlineHistory.getMainEnd().getData().moveNumber != source.getMainEnd().getData().moveNumber
        || !target.onlineHistory.includesOnlineActions(source)) cleanedittemp();
  }

  /** Complete private restore data, transferred once after every playable array is materialized. */
  public static final class GameStateSnapshot {
    private final Board owner;
    private BoardHistorySnapshot history;
    private final Object game;
    private GameInfo setupEditGame;
    private BoardHistoryList onlineHistory;
    private final BoardHistoryList.TrialNumbering trialNumbering;
    private final Zobrist.TableSnapshot zobristTables;
    private final boolean analysisMode;
    private final boolean setupMode;
    private final boolean hasBigBranch;
    private final boolean neverPassedInGame;
    private final boolean isPkBoard;
    private final boolean isGameBoard;
    private final boolean isPkBoardKataB;
    private final boolean isPkBoardKataW;
    private final boolean isKataBoard;

    private GameStateSnapshot(
        Board board, BoardHistoryList.TrialNumbering trialNumbering, boolean captureTrialNumbering) {
      owner = board;
      history = board.history.copyForRestore(trialNumbering);
      game = board.game;
      this.trialNumbering = captureTrialNumbering
          ? new BoardHistoryList.TrialNumbering(board.history) : null;
      zobristTables = Zobrist.captureTables();
      analysisMode = board.analysisMode;
      setupMode = board.setupMode;
      hasBigBranch = board.hasBigBranch;
      neverPassedInGame = board.neverPassedInGame;
      isPkBoard = board.isPkBoard;
      isGameBoard = board.isGameBoard;
      isPkBoardKataB = board.isPkBoardKataB;
      isPkBoardKataW = board.isPkBoardKataW;
      isKataBoard = board.isKataBoard;
    }
  }

  public synchronized GameStateSnapshot captureGameState() {
    return new GameStateSnapshot(this, null, true);
  }

  public GameStateSnapshot beginTrial() {
    GameStateSnapshot before = captureGameState();
    if (history.getCurrentHistoryNode().next().isPresent()) {
      // Trial return discards undo; undo exits trial. Only one of these owners can consume this
      // same pre-trial state, so the initial truncation does not need a second full capture.
      saveListForEdit(before);
      deleteMoveNoHintAfter(false);
    }
    history.getData().moveNumber = 0;
    return before;
  }

  private GameStateSnapshot captureEditState() {
    // Undo/redo exits trial mode; its saved positions must use ordinary move numbering.
    return new GameStateSnapshot(this, editTrialNumbering(), false);
  }

  private BoardHistoryList.TrialNumbering editTrialNumbering() {
    GameStateSnapshot trial = Lizzie.frame == null ? null : Lizzie.frame.getTrialSnapshot();
    return trial == null || !Lizzie.frame.isTrying ? null : trial.trialNumbering;
  }

  /** Adopts the saved cursor and tree locally; the caller owns confirmed engine synchronization. */
  public void restoreGameState(GameStateSnapshot snapshot) {
    GameInfo info;
    synchronized (this) {
      // Leaving a trial returns to the game it was played on, unless another game came meanwhile.
      boolean sameGame =
          snapshot != null
              && Lizzie.frame != null
              && Lizzie.frame.getTrialSnapshot() == snapshot
              && snapshot.game == game;
      info = installGameState(snapshot, sameGame);
    }
    refreshRestoredGame(info);
  }

  /** Consumes the snapshot under the Board monitor, before notifying any observers. */
  private GameInfo installGameState(GameStateSnapshot snapshot, boolean keepScore) {
    if (snapshot == null || snapshot.owner != this || snapshot.history == null) {
      throw new IllegalArgumentException("Game snapshot is consumed or belongs to another board");
    }
    BoardHistoryList restored = snapshot.history.restore(
        snapshot.isPkBoard, Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts);
    boardWidth = restored.getData().zobrist.width();
    boardHeight = restored.getData().zobrist.height();
    Zobrist.restoreTables(snapshot.zobristTables);
    isPkBoard = snapshot.isPkBoard;
    installHistory(restored, keepScore);
    analysisMode = snapshot.analysisMode;
    // A foreground engine may have started since this offline edit/trial was captured.
    setSetupMode(snapshot.setupMode && EngineManager.isEmpty);
    hasBigBranch = snapshot.hasBigBranch;
    neverPassedInGame = snapshot.neverPassedInGame;
    isGameBoard = snapshot.isGameBoard;
    isPkBoardKataB = snapshot.isPkBoardKataB;
    isPkBoardKataW = snapshot.isPkBoardKataW;
    isKataBoard = snapshot.isKataBoard;
    isExtremlySmallBoard = boardWidth < 4;
    forceRefresh = true;
    forceRefresh2 = true;
    clearTsumegoStatus();
    requireEngineAlignment();
    // Limit-stop and explicit-resume exceptions belong to the previous position, not the
    // saved game. Reset them before notifying observers or resuming confirmed analysis.
    if (Lizzie.leelaz != null) Lizzie.leelaz.clearPonderLimit();
    snapshot.history = null;
    return restored.getGameInfo();
  }

  private void refreshRestoredGame(GameInfo info) {
    notifyReadBoardHistoryOverwritten();
    if (LizzieFrame.boardRenderer != null) LizzieFrame.boardRenderer.clearAfterMove();
    if (LizzieFrame.boardRenderer2 != null) LizzieFrame.boardRenderer2.clearAfterMove();
    LizzieFrame.forceRecreate = true;
    info.refreshKomiDisplay();
    if (Lizzie.frame != null) {
      Lizzie.frame.redrawTree = true;
      Lizzie.frame.clearKataEstimate();
      Lizzie.frame.setPlayers(info.getPlayerWhite(), info.getPlayerBlack());
      Lizzie.frame.setResult(info.getResult());
    }
    setMovelistAll();
  }

  /** Captures every board-owned value that {@link #clear(boolean)} replaces or resets. */
  public synchronized ClearStateSnapshot captureClearState() {
    if (history == null) {
      throw new IllegalStateException("Cannot snapshot a board without history.");
    }
    return new ClearStateSnapshot(this);
  }

  /** Restores board state and its editable komi display after a failed clear/load or mode handoff. */
  public void restoreClearState(ClearStateSnapshot snapshot) {
    if (snapshot == null || snapshot.owner != this) {
      throw new IllegalArgumentException("Clear-state snapshot belongs to a different board.");
    }
    synchronized (this) {
      boardWidth = snapshot.boardWidth;
      boardHeight = snapshot.boardHeight;
      Zobrist.restoreTables(snapshot.zobristTables);
      isPkBoard = snapshot.isPkBoard;
      pendingAlignment = snapshot.pendingAlignment;
      leftAlignment = snapshot.leftAlignment;
      showHistory(snapshot.history, false);
      analysisMode = snapshot.analysisMode;
      setSetupMode(snapshot.setupMode);
      forceRefresh = snapshot.forceRefresh;
      forceRefresh2 = snapshot.forceRefresh2;
      hasBigBranch = snapshot.hasBigBranch;
      neverPassedInGame = snapshot.neverPassedInGame;
      isGameBoard = snapshot.isGameBoard;
      isPkBoardKataB = snapshot.isPkBoardKataB;
      isPkBoardKataW = snapshot.isPkBoardKataW;
      isKataBoard = snapshot.isKataBoard;
      isExtremlySmallBoard = snapshot.isExtremlySmallBoard;
      if (movelistwr == null) {
        movelistwr = new ArrayList<Movelistwr>();
      }
      movelistwr.clear();
      movelistwr.addAll(snapshot.moveListWr);
      stateBeforeEdit = snapshot.stateBeforeEdit;
      stateAfterEdit = snapshot.stateAfterEdit;
      tempmovelist = snapshot.tempMoveList;
      tempmovelist2 = snapshot.tempMoveList2;
      isTusmegoMode = snapshot.isTsumegoMode;
      tsumegoNode = snapshot.tsumegoNode;
      movelistRefreshEpoch++;
      game = snapshot.game;
      // A game is opened and rolled back in one event, so the window of this score is still open.
      if (snapshot.isScored && isOnBoard(boardGroupInfo)) Lizzie.frame.isInScoreMode = true;
    }
    // The restored history owns the value; stale import text can otherwise reapply on mouse exit.
    // Update only the display, without changing game metadata, analysis, or engine state.
    if (Lizzie.board == this && LizzieFrame.menu != null && LizzieFrame.menu.txtKomi != null) {
      LizzieFrame.menu.txtKomi.setText(String.valueOf(snapshot.history.getGameInfo().getKomi()));
    }
    notifyReadBoardHistoryOverwritten();
  }

  public void setHistory(BoardHistoryList newList) {
    synchronized (this) {
      syncBoardDimensionsWithHistory(newList);
      syncBoardKataFlagsWithHistory(newList);
      installHistory(newList, false);
    }
    notifyReadBoardHistoryOverwritten();
  }

  /**
   * Publish one authoritative full record, its review cursor and engine confirmation together.
   * Preparation returns whether this is a newer record of the game on the board.
   */
  public void replaceOnlineHistory(BoardHistoryList newList, Predicate<BoardHistoryList> prepare) {
    PonderResume resume;
    PendingAlignment restore;
    synchronized (this) {
      synchronized (history) {
        boolean sameGame = prepare.test(history);
        resume = capturePonderForHistoryReplacement();
        cleanedittemp();
        syncBoardDimensionsWithHistory(newList);
        syncBoardKataFlagsWithHistory(newList);
        installHistory(newList, sameGame);
        requireEngineAlignment(resume);
        restore = pendingAlignment;
      }
    }
    // The record can bring analysis, and an update of the replaced one stops here.
    setMovelistAll();
    notifyReadBoardHistoryOverwritten();
    scheduleOnlineRestore(restore, true);
    recountShownScore();
  }

  /** File preparation already resolved its flags; do not rescan or reinterpret its private tree. */
  void setFileHistory(
      BoardHistoryList newList, boolean pkBoard, boolean kataBoard,
      boolean pkBoardKataB, boolean pkBoardKataW) {
    synchronized (this) {
      syncBoardDimensions(newList.getData().zobrist.width(), newList.getData().zobrist.height());
      isPkBoard = pkBoard;
      isKataBoard = kataBoard;
      isPkBoardKataB = pkBoardKataB;
      isPkBoardKataW = pkBoardKataW;
      installHistory(newList, false);
    }
    notifyReadBoardHistoryOverwritten();
  }

  /**
   * Called under the Board monitor, before notifying readers of the completed replacement. The
   * flags of an engine game must be set already: they decide how its moves are compared.
   *
   * @param keepScore whether this is the scored game again, not an edit that changed its stones
   */
  private void installHistory(BoardHistoryList newList, boolean keepScore) {
    movelistRefreshEpoch++;
    showHistory(newList, keepScore);
    setSetupMode(false);
  }

  /**
   * Shows a record that is made here. The engine is told how it differs from an empty board or from
   * the last record, which means nothing to an engine that has not got that one yet.
   */
  private void showNewHistory(BoardHistoryList newList, boolean keepScore) {
    boolean follows = isOnItsWay() && !EngineManager.hasActiveEngineGameTransaction();
    showHistory(newList, keepScore);
    if (follows) sendInsteadOfTheLastOne(newList);
  }

  /** Whoever opens a record and sends it himself takes this over. */
  private void sendInsteadOfTheLastOne(BoardHistoryList newList) {
    engineLacksTheBoard(newList);
    sendLackedBoard(newList);
  }

  /**
   * The only place that changes the displayed record. {@link #followHead} does the rest for its
   * moves. The score of another game always ends here, and that of the same game when the record no
   * longer has what it counted.
   */
  private void showHistory(BoardHistoryList newList, boolean keepScore) {
    if (history != null) history.setHeadListener(null);
    synchronized (HEARING) {
      if (keepScore) newList.heardRules().set(history.heardRules().get());
      history = newList;
    }
    // Whatever tells the engine of this record is dropped, unless it is a restore of its own.
    if (EngineGameParameterSession.keepsTheBoardFromAnEngine()) {
      engineLacksTheBoard(newList);
    } else if (EngineManager.isEndedEngineGameWindingUp()) {
      sendInsteadOfTheLastOne(newList);
    }
    if (keepScore) endScoreOfLostPosition();
    else leaveScoredGame();
    hearRules();
    newList.setHeadListener(this::followHead);
    followHead(newList.getCurrentHistoryNode(), false);
  }

  private static boolean matchesBoardSize(Zobrist geometry) {
    return geometry.width() == boardWidth && geometry.height() == boardHeight;
  }

  /** Whether what this score counted is still in the game on this board. */
  private synchronized boolean isOnBoard(GroupInfo score) {
    return score != null && score.game == game && !score.ended;
  }

  /** Whether the score mode is on and its score belongs to the game on this board. */
  public synchronized boolean isScored() {
    return Lizzie.board == this && Lizzie.frame != null && Lizzie.frame.isInScoreMode
        && isOnBoard(boardGroupInfo);
  }

  /** Called under the Board monitor after the same game got a new, edited or corrected record. */
  private void endScoreOfLostPosition() {
    if (!isScored() || hasScoredPosition(boardGroupInfo)) return;
    boardGroupInfo.ended = true;
    Lizzie.frame.endScoreOfReplacedGame();
  }

  /** The same stones can be worth another result, so everything that was counted must be there. */
  private boolean hasScoredPosition(GroupInfo score) {
    Zobrist geometry = history.getData().zobrist;
    return geometry.width() == score.width
        && geometry.height() == score.height
        && history.hasPosition(
            node ->
                Arrays.equals(node.getData().stones, score.oriStones)
                    && node.getData().blackCaptures == score.blackCaptures
                    && node.getData().whiteCaptures == score.whiteCaptures
                    && countHandicapStones(node) == score.handicapStones);
  }

  /**
   * The black stones before the first white one. Some rules give White points for them. A screen can
   * miss stones of a handicap game that was started here, so there are at least as many as it has.
   */
  public int countHandicapStones(BoardHistoryNode position) {
    int stones = 0;
    BoardHistoryNode node = position;
    for (; node.previous().isPresent(); node = node.previous().get()) {
      BoardData data = node.getData();
      if (!data.isMoveNode() && (!data.isPassNode() || data.dummy)) continue;
      if (data.lastMoveColor == Stone.WHITE) stones = 0;
      else if (data.isMoveNode() && data.lastMoveColor == Stone.BLACK) stones++;
    }
    for (Stone stone : node.getData().stones) {
      if (stone == Stone.BLACK) stones++;
      if (stone == Stone.WHITE) {
        stones = 0;
        break;
      }
    }
    return Math.max(stones, history.getGameInfo().getHandicapStartedHere());
  }

  /** Called under the Board monitor when another game takes the board. */
  private void leaveScoredGame() {
    boolean wasScored = isScored();
    game = new Object();
    if (wasScored) Lizzie.frame.endScoreOfReplacedGame();
  }

  /**
   * Whether this window has the score on display. A click may have waited while another game took
   * the board. The window then has nothing to do with the game any more.
   */
  public synchronized boolean isScoredIn(ScoreResult window) {
    return isScored() && boardGroupInfo.scoreResult == window;
  }

  /**
   * Takes the score of this window off the board.
   *
   * @return whether it was there
   */
  public synchronized boolean endScore(ScoreResult window) {
    if (!isScoredIn(window)) return false;
    Lizzie.frame.isInScoreMode = false;
    return true;
  }

  /**
   * Counts the current position of the game whose score is in this window.
   *
   * @return whether the score was there. The new one has no window yet
   */
  public synchronized boolean countAgain(ScoreResult window) {
    if (!isScoredIn(window)) return false;
    count(boardGroupInfo.rules);
    return true;
  }

  /**
   * Writes what this window shows into its game, unless the score comes out differently by now. Then
   * nobody has seen what would be written.
   *
   * @return whether the result was written
   */
  public synchronized boolean recordScore(ScoreResult window) {
    if (!isScoredIn(window)) return false;
    ScoreTally seen = window.shown();
    if (!seen.equals(tally(boardGroupInfo))) return false;
    return history.getGameInfo().setResultOfKomi(seen.komi(), seen.result());
  }

  private static void syncBoardDimensionsWithHistory(BoardHistoryList historyList) {
    if (historyList == null) {
      return;
    }
    int[] boardSize = SGFParser.resolveHistoryBoardSize(historyList);
    syncBoardDimensions(boardSize[0], boardSize[1]);
  }

  private static void syncBoardDimensions(int targetBoardWidth, int targetBoardHeight) {
    if (targetBoardWidth <= 0 || targetBoardHeight <= 0) {
      return;
    }
    if (Board.boardWidth == targetBoardWidth && Board.boardHeight == targetBoardHeight) {
      return;
    }
    Board.boardWidth = targetBoardWidth;
    Board.boardHeight = targetBoardHeight;
    Zobrist.init();
  }

  private void syncBoardKataFlagsWithHistory(BoardHistoryList historyList) {
    boolean pkBoard = false;
    boolean pkBoardKataB = false;
    boolean pkBoardKataW = false;
    boolean kataBoard = false;
    if (historyList != null) {
      BoardHistoryNode rootNode = historyList.getStart();
      String dzTag = rootNode == null ? null : rootNode.getData().getProperty("DZ");
      if ("Y".equalsIgnoreCase(dzTag)) {
        pkBoard = true;
      } else if ("KB".equalsIgnoreCase(dzTag)) {
        pkBoard = true;
        pkBoardKataB = true;
        kataBoard = true;
      } else if ("KW".equalsIgnoreCase(dzTag)) {
        pkBoard = true;
        pkBoardKataW = true;
        kataBoard = true;
      } else if ("G".equalsIgnoreCase(dzTag)) {
        kataBoard = true;
      }
      if (historyContainsKataPayload(rootNode)) {
        kataBoard = true;
      }
    }
    isPkBoard = pkBoard;
    isPkBoardKataB = pkBoardKataB;
    isPkBoardKataW = pkBoardKataW;
    isKataBoard = kataBoard;
  }

  private static boolean historyContainsKataPayload(BoardHistoryNode rootNode) {
    if (rootNode == null) {
      return false;
    }
    ArrayDeque<BoardHistoryNode> toVisit = new ArrayDeque<BoardHistoryNode>();
    toVisit.push(rootNode);
    while (!toVisit.isEmpty()) {
      BoardHistoryNode node = toVisit.pop();
      if (nodeContainsKataPayload(node.getData())) {
        return true;
      }
      List<BoardHistoryNode> variations = node.getVariations();
      for (int i = variations.size() - 1; i >= 0; i--) {
        toVisit.push(variations.get(i));
      }
    }
    return false;
  }

  private static boolean nodeContainsKataPayload(BoardData data) {
    if (data == null) {
      return false;
    }
    if (data.isKataData || data.isKataData2) {
      return true;
    }
    return bestMovesContainKataPayload(data.bestMoves)
        || bestMovesContainKataPayload(data.bestMoves2);
  }

  private static boolean bestMovesContainKataPayload(List<MoveData> bestMoves) {
    if (bestMoves == null || bestMoves.isEmpty()) {
      return false;
    }
    for (MoveData move : bestMoves) {
      if (move != null && move.isKataData) {
        return true;
      }
    }
    return false;
  }

  public boolean setAsMainBranch() {
    if (history.getCurrentHistoryNode().isMainTrunk()) {
      Lizzie.board.clearNodeInfo(Lizzie.board.getHistory().getStart());
      setMovelistAll();
      return false;
    }
    BoardHistoryNode topNode = history.getCurrentHistoryNode().topOfFatherBranch();
    BoardHistoryNode mainNode = history.getCurrentHistoryNode().topOfFatherBranch2();
    return mainNode.promoteChild(topNode);
  }

  public void copyNodeInfoToMain(BoardHistoryNode node) {
    node.nodeInfoMain.analyzed = node.nodeInfo.analyzed;
    node.nodeInfoMain.coords = node.nodeInfo.coords;
    node.nodeInfoMain.moveNum = node.nodeInfo.moveNum;
    node.nodeInfoMain.isBlack = node.nodeInfo.isBlack;
    node.nodeInfoMain.winrate = node.nodeInfo.winrate;
    node.nodeInfoMain.diffWinrate = node.nodeInfo.diffWinrate;
    node.nodeInfoMain.playouts = node.nodeInfo.playouts;
    node.nodeInfoMain.previousPlayouts = node.nodeInfo.previousPlayouts;
    node.nodeInfoMain.scoreMeanDiff = node.nodeInfo.scoreMeanDiff;
    node.nodeInfoMain.scoreLead = node.nodeInfo.scoreLead;
    node.nodeInfoMain.isMatchAi = node.nodeInfo.isMatchAi;
  }

  public void clearBoardStat() {
    isPkBoard = false;
    isPkBoardKataB = false;
    isPkBoardKataW = false;
    isKataBoard = false;
    clearBestMovesAfter(history.getStart());
  }

  public void clearPkBoardStat() {
    isPkBoard = false;
    isPkBoardKataB = false;
    isPkBoardKataW = false;
    isKataBoard = false;
  }

  /** Clears all history and starts over from empty board. */

  //  public void clearforpk() {
  //	    Lizzie.frame.winrateGraph.maxcoreMean = 15;
  //	    Lizzie.frame.resetTitle();
  //	    isKataBoard = false;
  //	    movelistwr.clear();
  //	    Lizzie.frame.boardRenderer.removecountblock();
  //	    initializeForPk();
  //	  }
  public void clear(boolean isEngineGame) {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      forwarding = clearBoardState(isEngineGame);
      if (!isEngineGame) followsAnEarlierBoard();
    }
    // Engine forwarding runs outside the board monitor (no board -> engine lock nesting).
    forwarding.forward();
  }

  /** Clears the board for the screen reader, which reads the same game again. Its komi stays. */
  public void clearForReadBoard() {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      forwarding = clearBoardState(false, true, KeptKomi.ANY);
      followsAnEarlierBoard();
    }
    forwarding.forward();
  }

  /**
   * Clears board-owned state and runs deferred notifications without forwarding to the primary
   * engine. SGF loaders defer synchronization until their final snapshot is ready; contribution
   * startup uses this after stopping the foreground engine under its mode reservation.
   */
  public void clearWithoutPrimaryEngineForwarding() {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      forwarding = clearBoardState(false);
    }
    forwarding.runDeferredActions();
  }

  /**
   * Mutates board/history/UI state only and returns the engine-forwarding plan. Callers must
   * execute {@link EngineForwardingPlan#forward()} after releasing the board monitor.
   */
  private EngineForwardingPlan clearBoardState(boolean isEngineGame) {
    return clearBoardState(isEngineGame, true, KeptKomi.NONE);
  }

  private EngineForwardingPlan clearBoardState(
      boolean isEngineGame, boolean endsOnlineGame, KeptKomi keptKomi) {
    LizzieFrame.winrateGraph.resetMaxScoreLead();
    if (Lizzie.frame.readBoard != null) {
      Lizzie.frame.readBoard.firstSync = true;
    }
    GameInfo before = history.getGameInfo();
    double komi = before.getKomi();
    isPkBoardKataB = false;
    isPkBoardKataW = false;
    Lizzie.frame.resetTitle();
    movelistwr.clear();
    initialize(isEngineGame);
    isKataBoard = false;
    if (!isEngineGame) {
      cleanedittemp();
      isPkBoard = false;
      GameInfo info = history.getGameInfo();
      info.resetAllNoKomi();
      if (keptKomi.keeps(before)) {
        info.copyKomiOriginFrom(before);
        if (keptKomi == KeptKomi.OTHER_GAME) info.startOtherGame(true);
      } else if (Lizzie.leelaz != null) {
        komi = Lizzie.leelaz.orikomi;
      }
      // An engine that is still being set up takes no command, so the board gets its komi here.
      info.setKomi(komi);
      return EngineForwardingPlan.clearEngine(komi)
          .defer(this::notifyReadBoardHistoryOverwritten)
          .defer(() -> Lizzie.frame.clearKataEstimate())
          .defer(endsOnlineGame ? urlSgfStopSyncAction() : null);
    }
    Lizzie.board.getHistory().getGameInfo().setKomi(komi);
    return EngineForwardingPlan.none()
        .defer(this::notifyReadBoardHistoryOverwritten)
        .defer(() -> Lizzie.frame.clearKataEstimate());
  }

  private Runnable urlSgfStopSyncAction() {
    if (!LizzieFrame.urlSgf) {
      return null;
    }
    return () -> {
      if (LizzieFrame.onlineDialog != null) {
        LizzieFrame.onlineDialog.stopSync();
      }
    };
  }

  /**
   * Engine/external forwarding work deferred until after the board monitor is released, so no board
   * -> engine (Leelaz monitor) / ReadBoard lock nesting is introduced by history-overwrite entries.
   * The plan records startup occupancy at mutation time: if the owner already occupied the engine
   * then, this forwarding stays suppressed even after handoff.
   */
  private static final class EngineForwardingPlan {
    private final List<Runnable> deferredActions = new ArrayList<>();
    private String komiCommand;
    private double komi;
    private boolean applyKomiSideEffects;
    private int resizeWidth;
    private int resizeHeight;

    private EngineManager.OrdinaryLiveBoardForwardingIntent capturedIntent;
    private EngineManager.OrdinaryLiveBoardForwardingIntent resizeIntent;

    private EngineForwardingPlan() {}

    private void captureForwardingIntent() {
      if (Lizzie.leelaz == null) {
        return;
      }
      capturedIntent =
          Lizzie.leelaz.captureOrdinaryLiveBoardForwarding(this::forwardClearOnly);
    }

    private static EngineForwardingPlan clearEngine(double komi) {
      EngineForwardingPlan plan = new EngineForwardingPlan();
      plan.komiCommand = "komi " + (komi == 0.0 ? "0" : komi);
      plan.komi = komi;
      plan.applyKomiSideEffects = true;
      plan.captureForwardingIntent();
      return plan;
    }

    /** Clear variant for online resync preserving the original float komi serialization. */
    private static EngineForwardingPlan clearEngineWithPlainKomi(float komi) {
      EngineForwardingPlan plan = clearEngine(komi);
      plan.komiCommand = "komi " + komi;
      plan.applyKomiSideEffects = false;
      return plan;
    }

    /** Clear-only variant (SGF editor path): clear_board with no komi forwarding. */
    private static EngineForwardingPlan clearEngineOnly() {
      EngineForwardingPlan plan = new EngineForwardingPlan();
      plan.komiCommand = null;
      plan.captureForwardingIntent();
      return plan;
    }

    private static EngineForwardingPlan none() {
      return new EngineForwardingPlan();
    }

    private EngineForwardingPlan defer(Runnable action) {
      if (action != null) {
        deferredActions.add(action);
      }
      return this;
    }

    private EngineForwardingPlan withEngineResize(int width, int height) {
      resizeWidth = width;
      resizeHeight = height;
      if (Lizzie.leelaz != null) {
        resizeIntent =
            Lizzie.leelaz.captureOrdinaryLiveBoardForwarding(
                capturedIntent, this::forwardEngineResize);
      }
      return this;
    }

    private void forward() {
      runBeforeHistoryOverwriteEngineForward();
      // Engine reset runs first (outside the board monitor) so a failing callback can never
      // skip the required engine clear; board-overwrite notifications follow.
      if (Lizzie.leelaz != null
          && !EngineManager.isEndedEngineGameWindingUp()
          && (Lizzie.board == null || !Lizzie.board.isCollectingReadBoardSync())) {
        if (capturedIntent != null) {
          Lizzie.leelaz.submitOrdinaryLiveBoardForwarding(capturedIntent);
        }
        if (resizeIntent != null) {
          Lizzie.leelaz.submitOrdinaryLiveBoardForwarding(resizeIntent);
        }
      }
      runDeferredActions();
    }

    private void runDeferredActions() {
      for (Runnable action : deferredActions) {
        action.run();
      }
    }

    private boolean forwardClearOnly() {
      return Lizzie.leelaz.forwardBoardClearWithKomi(komiCommand, komi, applyKomiSideEffects);
    }

    private boolean forwardEngineResize() {
      Lizzie.leelaz.boardSizeForEngine(resizeWidth, resizeHeight);
      Lizzie.leelaz.ponder();
      return true;
    }
  }

  private static void runBeforeHistoryOverwriteEngineForward() {
    Runnable hook = beforeHistoryOverwriteEngineForward;
    if (hook != null) {
      hook.run();
    }
  }

  private EngineManager.OrdinaryLiveBoardForwardingIntent captureFlattenEngineForwarding(
      List<extraMoveForTsumego> collectedExtraStones, double komi, boolean forwardKomi) {
    if (Lizzie.leelaz == null) {
      return null;
    }
    return Lizzie.leelaz.captureOrdinaryLiveBoardForwarding(
        () -> {
          for (extraMoveForTsumego stone : collectedExtraStones) {
            feedEngineForMainlineMove(stone.color, convertCoordinatesToName(stone.x, stone.y));
          }
          if (forwardKomi) {
            Lizzie.leelaz.sendCommand("komi " + komi);
          }
          Lizzie.leelaz.ponder();
          return true;
        });
  }

  private void submitFlattenEngineForwarding(
      EngineManager.OrdinaryLiveBoardForwardingIntent intent) {
    runBeforeHistoryOverwriteEngineForward();
    if (intent == null || Lizzie.leelaz == null || EngineManager.isEndedEngineGameWindingUp()) {
      return;
    }
    Lizzie.leelaz.submitOrdinaryLiveBoardForwarding(intent);
  }

  public void clearForOnline() {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      double komi = Lizzie.leelaz == null ? history.getGameInfo().getKomi() : Lizzie.leelaz.orikomi;
      if (Lizzie.frame.readBoard != null && Lizzie.frame.syncBoard) {
        Lizzie.frame.readBoard.firstSync = true;
      }
      Lizzie.frame.resetTitle();
      LizzieFrame.winrateGraph.resetMaxScoreLead();
      movelistwr.clear();
      cleanedittemp();
      initialize(false);
      isPkBoard = false;
      isPkBoardKataB = false;
      isPkBoardKataW = false;
      isKataBoard = false;
      LizzieFrame.menu.txtKomi.setText(String.valueOf(komi));
      Lizzie.board.getHistory().getGameInfo().resetAllNoKomi();
      Lizzie.board.getHistory().getGameInfo().setKomi(komi);
      forwarding =
          EngineForwardingPlan.clearEngineWithPlainKomi((float) komi)
              .defer(() -> Lizzie.frame.clearKataEstimate())
              .defer(this::notifyReadBoardHistoryOverwritten);
    }
    // Engine forwarding runs outside the board monitor (no board -> engine lock nesting).
    forwarding.forward();
  }

  public void clearforedit() {
    EngineForwardingPlan forwarding;
    synchronized (this) {
      initialize(false);
      forwarding =
          EngineForwardingPlan.clearEngineOnly()
              .defer(this::notifyReadBoardHistoryOverwritten);
    }
    forwarding.forward();
  }

  /** Goes to the previous coordinate, thread safe */
  public boolean previousMove(boolean needRefresh) {
    HistoryNavigationMutation mutation = moveHistoryBackward(null);
    if (!mutation.moved) {
      return false;
    }
    finishDirectHistoryNavigation(mutation);
    if (needRefresh) {
      clearAfterMove();
      Lizzie.frame.refresh();
    }
    return true;
  }

  private HistoryNavigationMutation moveHistoryBackward(BoardHistoryList expectedHistory) {
    markMoveNavigationForMovelistRefresh();
    synchronized (this) {
      if (expectedHistory != null && history != expectedHistory) {
        return HistoryNavigationMutation.STALE;
      }
      modifyStart();
      BoardData currentData = history.getData();
      boolean needSync = history.getCurrentHistoryNode().requiresEngineSnapshot();
      if (history.getCurrentHistoryNode().next().isPresent())
        updateIsBest(history.getCurrentHistoryNode().next().get());
      if (history.getPrevious().isEmpty()) {
        modifyEnd();
        return HistoryNavigationMutation.NOT_MOVED;
      }
      history.previous();
      advanceContextRevision();
      boolean follows = stepFollowsAnEarlierBoard();
      if (!needSync && !isHistoryAction(currentData)) {
        rebindAnalysisAfterUnplayedStep();
      } else if (!needSync
          && currentData.lastMoveColor != Stone.EMPTY
          && shouldForwardHistoryNavigationToPrimaryEngine()) {
        submitOrdinaryEngineForwarding(
            Lizzie.leelaz,
            () -> {
              Lizzie.leelaz.undo(true, history.getData().blackToPlay);
              return true;
            });
      }
      HistoryNavigationMutation mutation =
          follows
              ? HistoryNavigationMutation.moved(null, null)
              : restoreAfterHistoryStep(needSync, false);
      finishLocalHistoryNavigation();
      updateMovelistNext(Lizzie.board.getHistory().getCurrentHistoryNode());
      clearPressStoneInfo(null);
      return mutation;
    }
  }

  /**
   * Call this after moving to another node, once the engine is told or its restore is prepared;
   * playing a move has its own steps.
   */
  private void finishLocalHistoryNavigation() {
    if (Lizzie.frame == null) return;
    if (Lizzie.frame.readBoard != null) Lizzie.frame.readBoard.onLocalHistoryNavigation();
    // The user may be back where the engine has yet to move. A game by analysis follows each step.
    if (Lizzie.frame.isPlayingAgainstLeelaz) askForTheAwaitedMove();
  }

  protected final void notifyReadBoardHistoryOverwritten() {
    if (Lizzie.frame != null && Lizzie.frame.readBoard != null) {
      Lizzie.frame.readBoard.onHistoryOverwritten();
    }
  }

  public boolean undoToChildOfPreviousWithVariation() {
    BoardHistoryNode start = history.getCurrentHistoryNode();
    Optional<BoardHistoryNode> goal = start.findChildOfPreviousWithVariation();
    if (!goal.isPresent() || start == goal.get()) return false;
    boolean moved = false;
    while (history.getCurrentHistoryNode() != goal.get() && previousMove(false)) {
      if (!moved) moved = true;
    }
    if (moved) {
      Lizzie.board.clearAfterMove();
      Lizzie.frame.refresh();
    }
    return true;
  }

  public boolean inAnalysisMode() {
    return analysisMode;
  }

  //
  //  public boolean inScoreMode() {
  //    return scoreMode;
  //  }

  public void autosave() {
    if (autosaveToMemory()) {
      try {
        Lizzie.config.persist();
      } catch (IOException err) {
      }
    }
  }

  public boolean autosaveToMemory() {
    try {
      String sgf = SGFParser.saveToString(false);
      if (sgf.equals(Lizzie.config.persisted.getString("autosave"))) {
        return false;
      }
      Lizzie.config.persisted.put("autosave", sgf);
    } catch (Exception err) { // IOException or JSONException
      return false;
    }
    return true;
  }

  //  public void resumePreviousGame() {
  //    try {
  //
  //      SGFParser.loadFromString(Lizzie.config.persisted.getString("autosave"));
  //      while (nextMove()) ;
  //      Lizzie.board.setMovelistAll();
  //      Lizzie.frame.resetMovelistFrameandAnalysisFrame();
  //      Lizzie.frame.setVisible(true);
  //    } catch (JSONException err) {
  //    }
  //  }

  public boolean isContainsKataData() {
    BoardHistoryNode node = getHistory().getStart();
    while (node.next().isPresent()) {
      if (node.getData().isKataData) return true;
      else node = node.next().get();
    }
    return false;
  }

  public boolean isContainsKataData2() {
    BoardHistoryNode node = getHistory().getStart();
    while (node.next().isPresent()) {
      if (node.getData().isKataData2) return true;
      else node = node.next().get();
    }
    return false;
  }

  //  public double lastWinrateDiff2(BoardHistoryNode node) {
  //    if (Lizzie.board.isPkBoard) {
  //      if (node.previous().isPresent()
  //          && node.previous().get().previous().isPresent()
  //          && !node.previous().get().previous().get().getData().bestMoves.isEmpty()) {
  //        return (node.previous().get().previous().get().getData().bestMoves.get(0).winrate
  //            - Lizzie.board.getData().bestMoves.get(0).winrate);
  //      }
  //    } else {
  //      // Last winrate
  //      Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
  //      boolean validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
  //      while (!validLastWinrate && node.previous().isPresent()) {
  //        node = node.previous().get();
  //        lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
  //        validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
  //      }
  //      if (!node.previous().isPresent()) {
  //        return 0;
  //      }
  //      double lastWR = lastNode.get().bestMoves.get(0).winrate;
  //      if (lastNode.get().blackToPlay == node.getData().blackToPlay) {
  //        return lastWR - Lizzie.board.getData().bestMoves.get(0).winrate;
  //      } else {
  //        return (100 - lastWR) - Lizzie.board.getData().bestMoves.get(0).winrate;
  //      }
  //    }
  //    return 0;
  //  }

  //  public double lastScoreMeanDiff2(BoardHistoryNode node) {
  //    if (Lizzie.board.isPkBoard) {
  //      if (node.previous().isPresent()
  //          && node.previous().get().previous().isPresent()
  //          && !node.previous().get().previous().get().getData().bestMoves.isEmpty()) {
  //        return (node.previous().get().previous().get().getData().bestMoves.get(0).scoreMean
  //            - Lizzie.board.getData().bestMoves.get(0).scoreMean);
  //      }
  //    } else {
  //      // Last winrate
  //      Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
  //      boolean validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
  //      while (!validLastWinrate && node.previous().isPresent()) {
  //        node = node.previous().get();
  //        lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
  //        validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
  //      }
  //      if (!node.previous().isPresent()) {
  //        return 0;
  //      }
  //      double lastWR = lastNode.get().bestMoves.get(0).scoreMean;
  //      if (lastNode.get().blackToPlay == node.getData().blackToPlay) {
  //        return lastWR - Lizzie.board.getData().bestMoves.get(0).scoreMean;
  //      } else {
  //        return (-lastWR) - Lizzie.board.getData().bestMoves.get(0).scoreMean;
  //      }
  //    }
  //    return 0;
  //  }

  public double lastWinrateDiff(BoardHistoryNode node) {
    if (isPkBoard) {
      if (node.previous().isPresent()
          && node.previous().get().previous().isPresent()
          && hasPrimaryAnalysisPayload(node.previous().get().previous().get().getData())) {
        return (node.previous().get().previous().get().getData().winrate - node.getData().winrate);
      }
    } else {
      Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
      boolean validLastWinrate = lastNode.map(Board::hasPrimaryAnalysisPayload).orElse(false);
      while (!validLastWinrate && node.previous().isPresent()) {
        node = node.previous().get();
        lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
        validLastWinrate = lastNode.map(Board::hasPrimaryAnalysisPayload).orElse(false);
      }
      if (!node.previous().isPresent()) {
        return 0;
      }
      double lastWR = lastNode.get().winrate;
      if (lastNode.get().blackToPlay == node.getData().blackToPlay) {
        return lastWR - node.getData().winrate;
      } else {
        return (100 - lastWR) - node.getData().winrate;
      }
    }
    return 0;
  }

  public double lastWinrateDiff2(BoardHistoryNode node) {
    if (isPkBoard) {
      if (node.previous().isPresent()
          && node.previous().get().previous().isPresent()
          && hasSecondaryAnalysisPayload(node.previous().get().previous().get().getData())) {
        return (node.previous().get().previous().get().getData().winrate2
            - node.getData().winrate2);
      }
    } else {
      Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
      boolean validLastWinrate = lastNode.map(Board::hasSecondaryAnalysisPayload).orElse(false);
      while (!validLastWinrate && node.previous().isPresent()) {
        node = node.previous().get();
        lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
        validLastWinrate = lastNode.map(Board::hasSecondaryAnalysisPayload).orElse(false);
      }
      if (!node.previous().isPresent()) {
        return 0;
      }
      double lastWR = lastNode.get().winrate2;
      if (lastNode.get().blackToPlay == node.getData().blackToPlay) {
        return lastWR - node.getData().winrate2;
      } else {
        return (100 - lastWR) - node.getData().winrate2;
      }
    }
    return 0;
  }

  private static boolean hasPrimaryAnalysisPayload(BoardData data) {
    return data != null
        && (data.getPlayouts() > 0
            || data.analysisHeaderSlots > 0
            || !Utils.isBlank(data.engineName)
            || (data.bestMoves != null && !data.bestMoves.isEmpty())
            || data.isKataData
            || (data.estimateArray != null && !data.estimateArray.isEmpty()));
  }

  private static boolean hasSecondaryAnalysisPayload(BoardData data) {
    return data != null
        && (data.getPlayouts2() > 0
            || data.analysisHeaderSlots2 > 0
            || !Utils.isBlank(data.engineName2)
            || (data.bestMoves2 != null && !data.bestMoves2.isEmpty())
            || data.isKataData2
            || (data.estimateArray2 != null && !data.estimateArray2.isEmpty()));
  }

  public double lastScoreMeanDiff(BoardHistoryNode node) {
    if (isPkBoard) {
      if (node.previous().isPresent()
          && node.previous().get().previous().isPresent()
          && node.previous().get().previous().get().getData().getPlayouts() > 0) {
        return (node.previous().get().previous().get().getData().scoreMean
            - node.getData().scoreMean);
      }
    } else {
      Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
      boolean validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
      while (!validLastWinrate && node.previous().isPresent()) {
        node = node.previous().get();
        lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
        validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
      }
      if (!node.previous().isPresent()) {
        return 0;
      }

      {
        double lastWR = lastNode.get().scoreMean;
        if (lastNode.get().blackToPlay == node.getData().blackToPlay) {
          return lastWR - node.getData().scoreMean;
        } else {
          return (-lastWR) - node.getData().scoreMean;
        }
      }
    }
    return 0;
  }

  public double lastScoreMeanDiff2(BoardHistoryNode node) {
    if (isPkBoard) {
      if (node.previous().isPresent()
          && node.previous().get().previous().isPresent()
          && node.previous().get().previous().get().getData().getPlayouts2() > 0) {
        return (node.previous().get().previous().get().getData().scoreMean2
            - node.getData().scoreMean2);
      }
    } else {
      Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
      boolean validLastWinrate = lastNode.map(d -> d.getPlayouts2() > 0).orElse(false);
      while (!validLastWinrate && node.previous().isPresent()) {
        node = node.previous().get();
        lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
        validLastWinrate = lastNode.map(d -> d.getPlayouts2() > 0).orElse(false);
      }
      if (!node.previous().isPresent()) {
        return 0;
      }

      {
        double lastWR = lastNode.get().scoreMean2;
        if (lastNode.get().blackToPlay == node.getData().blackToPlay) {
          return lastWR - node.getData().scoreMean2;
        } else {
          return (-lastWR) - node.getData().scoreMean2;
        }
      }
    }
    return 0;
  }

  public void setMovelistAll() {
    setMovelistAll(null);
  }

  /**
   * Rebuilds move-list metadata asynchronously, merging requests into one waiting pass. Completion
   * runs after a full pass covering this request, unless its history or metadata has been reset.
   */
  public synchronized void setMovelistAll(Runnable onComplete) {
    if (history == null) {
      return;
    }
    if (movelistRefresh == null) movelistRefresh = new MovelistRefresh();
    movelistRefresh.request(onComplete);
  }

  /** Queue ownership never extends to node updates or client callbacks. */
  private final class MovelistRefresh {
    private MovelistRefreshRequest active;
    private MovelistRefreshRequest pending;
    private Thread worker;

    synchronized void request(Runnable onComplete) {
      if (pending == null || !pending.isCurrent()) {
        pending = new MovelistRefreshRequest(history, movelistRefreshEpoch);
      }
      if (onComplete != null) pending.completions.add(onComplete);
      if (active != null) active.superseded = true;
      notifyAll();
      startWorker();
    }

    private void startWorker() {
      if (worker != null || pending == null) return;
      Thread thread = new Thread(this::run, "lizzie-movelist-refresh");
      thread.setDaemon(true);
      thread.setPriority(Thread.MIN_PRIORITY);
      worker = thread;
      try {
        worker.start();
      } catch (RuntimeException | Error failure) {
        worker = null;
        throw failure;
      }
    }

    private synchronized boolean awaitRequest() throws InterruptedException {
      // Nearby results reuse this worker; available work wakes it immediately.
      long remaining = TimeUnit.MILLISECONDS.toNanos(MOVELIST_REFRESH_IDLE_MS);
      long deadline = System.nanoTime() + remaining;
      while (pending == null && remaining > 0) {
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
        remaining = deadline - System.nanoTime();
      }
      return pending != null;
    }

    private void run() {
      try {
        while (awaitRequest()) {
          // Navigation already delays this work. Keep merging while no nodes have been visited.
          if (!pauseMovelistRefreshForRecentNavigation()) return;
          MovelistRefreshRequest request;
          synchronized (this) {
            request = pending;
            pending = null;
            active = request;
          }
          boolean complete = refreshMovelist(request);
          synchronized (this) {
            active = null;
            if (!complete
                && request.superseded
                && request.isCurrent()
                && !Thread.currentThread().isInterrupted()
                && pending != null
                && pending.isCurrent()) {
              // Same-history requests share the newest complete pass, including earlier waiters.
              pending.completions.addAll(0, request.completions);
            }
          }
          if (complete) request.complete();
          if (Thread.currentThread().isInterrupted()) return;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        synchronized (this) {
          active = null;
          worker = null;
          // A request can arrive as the worker exits, including after a failed update/callback.
          startWorker();
        }
      }
    }
  }

  private final class MovelistRefreshRequest {
    private final BoardHistoryList refreshHistory;
    private final int refreshEpoch;
    private final List<Runnable> completions = new ArrayList<>();
    private volatile boolean superseded;

    private MovelistRefreshRequest(BoardHistoryList refreshHistory, int refreshEpoch) {
      this.refreshHistory = refreshHistory;
      this.refreshEpoch = refreshEpoch;
    }

    private boolean isCurrent() {
      return history == refreshHistory && movelistRefreshEpoch == refreshEpoch;
    }

    private boolean isActive() {
      return isCurrent() && !superseded && !Thread.currentThread().isInterrupted();
    }

    private void complete() {
      Throwable failure = null;
      for (Runnable completion : completions) {
        if (!isCurrent()) break;
        try {
          completion.run();
        } catch (RuntimeException | Error caught) {
          // Report failures without dropping other completions merged into the same pass.
          if (failure == null) failure = caught;
          else if (failure != caught) failure.addSuppressed(caught);
        }
      }
      if (failure instanceof RuntimeException) throw (RuntimeException) failure;
      if (failure instanceof Error) throw (Error) failure;
    }
  }

  private boolean refreshMovelist(MovelistRefreshRequest request) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(request.refreshHistory.getStart());
    int processed = 0;
    while (!stack.isEmpty()) {
      if (!request.isActive() || !pauseMovelistRefreshForRecentNavigation()) return false;
      if (!request.isActive()) return false;
      BoardHistoryNode cur = stack.pop();
      updateMovelist(cur);
      processed++;
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
      if (processed % 32 == 0) Thread.yield();
      if (processed % 128 == 0 && !sleepMovelistRefresh(1)) return false;
    }
    return request.isActive();
  }

  public long getContextRevision() {
    return contextRevision;
  }

  private void markMoveNavigationForMovelistRefresh() {
    if (!isLoadingFile) {
      lastMoveNavigationAt = System.currentTimeMillis();
    }
  }

  private synchronized void advanceContextRevision() {
    contextRevision++;
  }

  private boolean pauseMovelistRefreshForRecentNavigation() {
    long idleMillis = System.currentTimeMillis() - lastMoveNavigationAt;
    if (idleMillis >= 0 && idleMillis < MOVELIST_REFRESH_NAVIGATION_PAUSE_MS) {
      return sleepMovelistRefresh(MOVELIST_REFRESH_NAVIGATION_PAUSE_MS - idleMillis);
    }
    return true;
  }

  private boolean sleepMovelistRefresh(long millis) {
    if (millis <= 0) {
      return true;
    }
    try {
      Thread.sleep(millis);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  public void setMovelistAll2() {
    BoardHistoryNode node = history.getStart();
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      updateMovelist2(cur);
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  /**
   * Every change of the current position comes here: from {@link BoardHistoryList}, which reports
   * each of its own, and from {@link #showHistory}. So callers never update the line themselves.
   */
  private void followHead(BoardHistoryNode current, boolean played) {
    if (Lizzie.board == this && Lizzie.leelaz != null) Lizzie.leelaz.userHasMovedOn();
    if (!played) {
      updateDisplayedLine(history);
    } else if (current.previous().orElseThrow().numberOfChildren() > 1) {
      // The line changed only here. An ordinary new move has no sibling and needs nothing.
      updateMovelist(current, new LineWalk(current, true, false));
    }
  }

  /**
   * Puts the displayed line back in the info its moves share with other variations. This runs for
   * every step of a longer move, so it skips positions with a single next move. Those can still
   * hold an old difference when the parent got a result just before it was left, until that move or
   * the whole tree is updated.
   */
  private void updateDisplayedLine(BoardHistoryList displayedHistory) {
    BoardHistoryNode current;
    do {
      current = displayedHistory.getCurrentHistoryNode();
      BoardHistoryNode firstVariation = firstVariationOnTheWayTo(current);
      LineWalk onMainLine = new LineWalk(current, true, false);
      LineWalk walk = new LineWalk(current, true, firstVariation != null);
      BoardHistoryNode node = current;
      while (node.previous().isPresent()) {
        BoardHistoryNode previousNode = node.previous().get();
        if (previousNode.numberOfChildren() > 1) updateMovelist(node, walk);
        if (node == firstVariation) walk = onMainLine;
        node = previousNode;
      }
      walk = new LineWalk(current, false, firstVariation != null);
      node = current;
      while (node.next(true).isPresent()) {
        BoardHistoryNode nextNode = node.next(true).get();
        if (node.numberOfChildren() > 1) updateMovelist(nextNode, walk);
        node = nextNode;
      }
      // The position changed meanwhile, so the rest of this line was not written.
    } while (displayedHistory.getCurrentHistoryNode() != current);
  }

  /** The move that leaves the main line, or null when the node is on it. */
  private static BoardHistoryNode firstVariationOnTheWayTo(BoardHistoryNode node) {
    BoardHistoryNode first = null;
    while (node.previous().isPresent()) {
      BoardHistoryNode previousNode = node.previous().get();
      if (previousNode.next(true).orElse(node) != node) first = node;
      node = previousNode;
    }
    return first;
  }

  /**
   * How an update reached its node: from a position, back towards the start or on along its line.
   * It saves the walk that finds the displayed line, and holds only while that position is current.
   */
  private record LineWalk(BoardHistoryNode from, boolean back, boolean offMainLine) {}

  /**
   * Variations share their parent's move info, which the board and the branch statistics read for
   * the displayed line. No other variation may be put there, even briefly. Only a fork takes a walk
   * from the current position.
   */
  private boolean isDisplayed(BoardHistoryNode node, LineWalk walk) {
    BoardHistoryNode previousNode = node.previous().orElseThrow();
    if (previousNode.numberOfChildren() > 1) {
      BoardHistoryNode shown = history.getCurrentHistoryNode();
      if (walk != null && walk.from() == shown) {
        return walk.back() || previousNode.next(true).orElse(node) == node;
      }
      while (shown != null && shown.previous().isPresent()) {
        if (shown.previous().get() == previousNode) return shown == node;
        shown = shown.previous().get();
      }
    }
    return previousNode.next(true).orElse(node) == node;
  }

  /**
   * The only way to the info that variations share, for writing. Ask under both payload monitors:
   * a move made later updates its own line after this. A caller cannot vouch for an earlier answer.
   */
  private NodeInfo sharedInfoToWrite(BoardHistoryNode node, LineWalk walk, boolean secondary) {
    if (!isDisplayed(node, walk)) return null;
    BoardHistoryNode previousNode = node.previous().orElseThrow();
    return secondary ? previousNode.nodeInfo2 : previousNode.nodeInfo;
  }

  /**
   * Updates the current move and the move shown after it, whose loss also depends on the result of
   * the current position. Do not hold a payload monitor here: the next move must be locked first.
   */
  public void updateCurrentMovelist() {
    BoardHistoryNode current = history.getCurrentHistoryNode();
    updateMovelist(current);
    if (!isPkBoard) current.next(true).ifPresent(this::updateMovelist);
  }

  public void updateMovelist(BoardHistoryNode node) {
    updateMovelist(node, null);
  }

  /** A hidden move on the main line still has its own info there. */
  private void updateMovelist(BoardHistoryNode node, LineWalk walk) {
    if (!node.previous().isPresent()) {
      return;
    }
    if (Lizzie.config.isDoubleEngineMode()) {
      updateMovelist2(node, walk);
    }
    BoardHistoryNode previousNode = node.previous().get();
    updateMoveInfo(node, previousNode, () -> updatePrimaryMoveInfo(node, previousNode, walk));
  }

  /**
   * Results change both payloads under these monitors, while other threads update the same move.
   * Always lock the child first; an engine reader already holds it here.
   */
  private static void updateMoveInfo(
      BoardHistoryNode node, BoardHistoryNode previousNode, Runnable update) {
    while (true) {
      BoardData move = node.getData();
      BoardData before = previousNode.getData();
      synchronized (move) {
        synchronized (before) {
          // Online synchronization may have replaced a payload while this thread waited for it.
          if (move == node.getData() && before == previousNode.getData()) {
            // The move may have been removed, and its info with it.
            if (previousNode.indexOfNode(node) >= 0) update.run();
            return;
          }
        }
      }
    }
  }

  /** The main line's own info can be old while the shared one is current, and the reverse. */
  private boolean isMoveInfoCurrent(
      BoardHistoryNode node, NodeInfo shared, NodeInfo mainInfo, boolean secondary,
      LineWalk walk) {
    if (shared == null) return isMoveInfoCurrent(node, mainInfo, secondary);
    return isMoveInfoCurrent(node, shared, secondary)
        && (walk != null && walk.offMainLine()
            || isMoveInfoCurrent(node, mainInfo, secondary)
            || !node.isMainTrunk());
  }

  /** Equal visits are not enough: another variation or a newer result can have the same visits. */
  private boolean isMoveInfoCurrent(
      BoardHistoryNode node, NodeInfo info, boolean secondary) {
    BoardData move = node.getData();
    // A pass or an empty place has no info, so another move must not stay there.
    if (!move.isMoveNode()) return info.isEmpty();
    BoardData before = node.previous().orElseThrow().getData();
    int playouts = secondary ? move.getPlayouts2() : move.getPlayouts();
    int previousPlayouts = secondary ? before.getPlayouts2() : before.getPlayouts();
    if (playouts != info.playouts || previousPlayouts != info.previousPlayouts) return false;
    if (playouts == 0 && previousPlayouts == 0) return true;
    // An engine game also compares a move with the one two before it, so compute it again.
    if (isPkBoard) return false;
    if (!info.describesMove(move, move.moveNumber)) return false;
    // The parent's candidates judge the move whether it was analyzed itself or not. A judgment also
    // means that ordinary analysis wrote the whole record.
    if (info.match == null
        || !info.match.isJudgedBy(
            secondary ? before.bestMoves2 : before.bestMoves,
            Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts)) {
      return false;
    }
    // This one is kept in the move itself, which online synchronization can replace alone.
    if (!secondary && move.lastMoveMatchCandidteNo != info.match.candidateNumber()) return false;
    if (playouts == 0 || previousPlayouts == 0) return true;
    if (!info.analyzed) return false;
    if (secondary) {
      return info.winrate == 100 - move.winrate2
          && info.diffWinrate == lastWinrateDiff2(node)
          && (!move.isKataData2
              || (info.scoreLead == move.scoreMean2
                  && info.scoreMeanDiff == lastScoreMeanDiff2(node)));
    }
    return info.winrate == 100 - move.winrate
        && info.diffWinrate == lastWinrateDiff(node)
        && (!move.isKataData
            || (info.scoreLead == move.scoreMean
                && info.scoreMeanDiff == lastScoreMeanDiff(node)));
  }

  /** The infos of a move to write: the shared one while it is displayed, and the main line's. */
  private static List<NodeInfo> infosToWrite(NodeInfo shared, NodeInfo mainInfo) {
    List<NodeInfo> infos = new ArrayList<>(2);
    if (shared != null) infos.add(shared);
    if (mainInfo != null) infos.add(mainInfo);
    return infos;
  }

  private static void describeMove(
      NodeInfo info, BoardData move, int playouts, int previousPlayouts) {
    info.coords = move.lastMove.get();
    info.isBlack = !move.blackToPlay;
    info.playouts = playouts;
    info.moveNum = move.moveNumber;
    info.previousPlayouts = previousPlayouts;
  }

  private void updatePrimaryMoveInfo(
      BoardHistoryNode node, BoardHistoryNode previousNode, LineWalk walk) {
    NodeInfo shared = sharedInfoToWrite(node, walk, false);
    if (shared == null && !node.isMainTrunk()) return;
    BoardData move = node.getData();
    BoardData before = previousNode.getData();
    int playouts = move.getPlayouts();
    if ((!isMoveInfoCurrent(node, shared, previousNode.nodeInfoMain, false, walk)
            && before.winrate >= 0)
        || before.playoutsChanged) {
      double winrateDiff = lastWinrateDiff(node);
      NodeInfo mainInfo = node.isMainTrunk() ? previousNode.nodeInfoMain : null;
      if (isPkBoard && playouts > 0) {
        if (mainInfo != null
            && move.isMoveNode()
            && previousNode.previous().isPresent()
            && before.isMoveNode()) {
          int previousPlayouts = previousNode.previous().get().getData().getPlayouts();
          MoveMatch match = MoveMatch.evaluate(move, before.bestMoves,
              Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts);
          // The loss of the move itself, whichever move is displayed after it.
          for (NodeInfo own : List.of(node.nodeInfo, node.nodeInfoMain)) {
            own.diffWinrate = winrateDiff;
            if (move.isKataData) own.scoreMeanDiff = lastScoreMeanDiff(node);
          }
          for (NodeInfo info : infosToWrite(shared, mainInfo)) {
            info.analyzed = previousPlayouts > 0;
            info.winrate = 100 - before.winrate;
            describeMove(info, move, playouts, previousPlayouts);
            match.applyToEngineGame(info);
            if (move.isKataData) info.scoreLead = move.scoreMean;
          }
        }
      } else if (move.isMoveNode()) {
        MoveMatch match = MoveMatch.evaluate(move, before.bestMoves,
            Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts);
        move.lastMoveMatchCandidteNo = match.candidateNumber();
        int previousPlayouts = before.getPlayouts();
        for (NodeInfo info : infosToWrite(shared, mainInfo)) {
          info.analyzed = previousPlayouts > 0 && playouts > 0;
          info.analyzedMatchValue = previousPlayouts > 0;
          if (info.analyzed) {
            info.diffWinrate = winrateDiff;
            if (move.isKataData) {
              info.scoreMeanDiff = lastScoreMeanDiff(node);
              info.scoreLead = move.scoreMean;
            }
            info.winrate = 100 - move.winrate;
          }
          describeMove(info, move, playouts, previousPlayouts);
          match.complete(info);
        }
      } else if (!isPkBoard) {
        if (shared != null) previousNode.nodeInfo = new NodeInfo();
        if (mainInfo != null) previousNode.nodeInfoMain = new NodeInfo();
      }
      before.playoutsChanged = false;
    }
  }

  public void updateMovelist2(BoardHistoryNode node) {
    updateMovelist2(node, null);
  }

  private void updateMovelist2(BoardHistoryNode node, LineWalk walk) {
    if (!node.previous().isPresent()) {
      return;
    }
    BoardHistoryNode previousNode = node.previous().get();
    updateMoveInfo(node, previousNode, () -> updateSecondaryMoveInfo(node, previousNode, walk));
  }

  private void updateSecondaryMoveInfo(
      BoardHistoryNode node, BoardHistoryNode previousNode, LineWalk walk) {
    NodeInfo shared = sharedInfoToWrite(node, walk, true);
    BoardData move = node.getData();
    BoardData before = previousNode.getData();
    int playouts = move.getPlayouts2();
    // In an engine game every analyzed move keeps its own loss, even a hidden variation.
    if (shared == null && !(isPkBoard && playouts > 0) && !node.isMainTrunk()) return;
    if (!isMoveInfoCurrent(node, shared, previousNode.nodeInfoMain2, true, walk)
        && before.winrate2 >= 0) {
      double winrateDiff = lastWinrateDiff2(node);
      NodeInfo mainInfo = node.isMainTrunk() ? previousNode.nodeInfoMain2 : null;
      if (isPkBoard) {
        if (move.isMoveNode()
            && previousNode.previous().isPresent()
            && before.isMoveNode()) {
          node.nodeInfo2.diffWinrate = winrateDiff;
          if (shared == null) return;
          int previousPlayouts = previousNode.previous().get().getData().getPlayouts2();
          shared.analyzed = previousPlayouts > 0;
          shared.winrate = 100 - before.winrate2;
          describeMove(shared, move, playouts, previousPlayouts);
          MoveMatch.evaluate(move, before.bestMoves2,
              Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts)
              .applyToEngineGame(shared);
          if (move.isKataData2) {
            shared.scoreMeanDiff = lastScoreMeanDiff2(node);
            shared.scoreLead = move.scoreMean2;
          }
        }
      } else if (move.isMoveNode()) {
        MoveMatch match = MoveMatch.evaluate(move, before.bestMoves2,
            Lizzie.config.matchAiMoves, Lizzie.config.matchAiPercentsPlayouts);
        int previousPlayouts = before.getPlayouts2();
        for (NodeInfo info : infosToWrite(shared, mainInfo)) {
          info.analyzed = previousPlayouts > 0 && playouts > 0;
          info.analyzedMatchValue = previousPlayouts > 0;
          if (info.analyzed) {
            info.diffWinrate = winrateDiff;
            if (move.isKataData2) {
              info.scoreMeanDiff = lastScoreMeanDiff2(node);
              info.scoreLead = move.scoreMean2;
            }
            info.winrate = 100 - move.winrate2;
          }
          describeMove(info, move, playouts, previousPlayouts);
          match.complete(info);
        }
      } else {
        if (shared != null) previousNode.nodeInfo2 = new NodeInfo();
        if (mainInfo != null) previousNode.nodeInfoMain2 = new NodeInfo();
      }
    }
  }

  /** Restores the metadata formerly computed by the file parser's live rewind. */
  void restoreFileMoveMetadata(BoardHistoryNode rewindStart) {
    while (rewindStart.previous().isPresent()) {
      rewindStart = rewindStart.previous().get();
      updateMovelistNext(rewindStart);
    }
  }

  private void updateMovelistNext(BoardHistoryNode node) {
    if (!(node.next().isPresent() && node.next().get().next().isPresent())) {
      updateMovelist(node);
      return;
    }
    BoardHistoryNode nextnextNode = node.next().get().next().get();
    updateMovelist(nextnextNode);
  }

  public void updateIsBest(BoardHistoryNode node) {
    node.updateIsBest();
  }

  public void updateIsBest() {
    BoardHistoryNode node = history.getCurrentHistoryNode();
    updateIsBest(node);
  }

  public void updateWinrate() {
    updateMovelist(history.getCurrentHistoryNode());
    if ((Lizzie.leelaz != null && Lizzie.leelaz.isPondering() && !isLoadingFile)
        || engineGamePlaying()) {
      updateComment();
    }
  }

  public void updateComment() {
    if ((Lizzie.config.appendWinrateToComment && !LizzieFrame.urlSgf) || engineGamePlaying())
      // Append the winrate to the comment
      SGFParser.appendComment();
  }

  public void setKomi(double komi) {
    getHistory().getGameInfo().setKomi(komi);
    if (Lizzie.leelaz != null) Lizzie.leelaz.komi(komi);
  }

  /**
   * The user chooses the komi of the game. Returns false, and changes nothing, if it is none that an
   * engine takes or if an engine would go on with the old one. The user is told about either.
   */
  public boolean chooseKomi(double komi) {
    if (!chooseKomiNoMenu(komi)) return false;
    getHistory().getGameInfo().refreshKomiDisplay();
    return true;
  }

  /** The same for a control that shows the new number already. */
  public boolean chooseKomiNoMenu(double komi) {
    return chooseKomi(komi, true);
  }

  /** The same without discarding the analysis of the game. */
  public boolean chooseKomiKeepingAnalysis(double komi) {
    if (!chooseKomi(komi, false)) return false;
    getHistory().getGameInfo().refreshKomiDisplay();
    return true;
  }

  private boolean chooseKomi(double komi, boolean analyzeAnew) {
    Leelaz engine = Lizzie.leelaz;
    if (!GameInfo.canChooseKomi(komi)) {
      Utils.showMsgNoModal(Lizzie.resourceBundle.getString("Leelaz.unacceptableKomi"));
    } else if (engine == null) {
      synchronized (this) {
        getHistory().getGameInfo().changeKomi();
        getHistory().getGameInfo().setKomiNoMenu(komi);
      }
      if (analyzeAnew) clearBestMovesAfter(getHistory().getStart());
      return true;
    } else if (engine.chooseGameKomi(komi)) {
      if (analyzeAnew) engine.analyzeGameAnew();
      return true;
    }
    getHistory().getGameInfo().refreshKomiDisplay();
    return false;
  }

  public boolean iscoordsempty(int x, int y) {
    if (history.getStones()[getIndex(x, y)] != Stone.EMPTY) {
      return false;
    }
    return true;
  }

  public int getMaxMoveNumber() {
    // TODO Auto-generated method stub
    return history.mainTrunkLength();
  }

  public void playBestHeatMove() {
    if (hasBestHeatMove) {
      place(bestHeatMoveX, bestHeatMoveY);
      clearBestHeatMove();
    }
  }

  public void clearBestHeatMove() {
    hasBestHeatMove = false;
    bestHeatMoveX = -1;
    bestHeatMoveY = -1;
  }

  //  public int getAllExtraStones(BoardHistoryNode node) {
  //    int extraStones = node.extraStones == null ? 0 : node.extraStones.size();
  //    while (node.previous().isPresent()) {
  //      node = node.previous().get();
  //      extraStones += node.extraStones == null ? 0 : node.extraStones.size();
  //    }
  //    return extraStones;
  //  }

  public void exchangeBlackWhite() {
    transformBoard(6);
  }

  public void SpinAndMirror(int type) {
    if (Board.boardWidth != Board.boardHeight && type != 3 && type != 4) {
      Utils.showMsg(
          Lizzie.resourceBundle.getString("SpinAndMirror.noneSquareError")); // "非正方形棋盘不能旋转");
      return;
    }
    if (Lizzie.frame.isPlayingAgainstLeelaz || engineGamePlayingGenmove()) {
      Utils.showMsg(Lizzie.resourceBundle.getString("SpinAndMirror.inGameError"));
      return;
    }
    transformBoard(type);
  }

  private void transformBoard(int type) {
    File file = LizzieFrame.curFile;
    String playerTitle = Lizzie.frame.playerTitle;
    transformRecordedBoard(type);
    if (file != null) {
      LizzieFrame.curFile = file;
      LizzieFrame.fileNameTitle = file.getName();
    }
    Lizzie.frame.playerTitle = playerTitle;
    Lizzie.frame.refresh();
  }

  private void transformRecordedBoard(int type) {
    EngineForwardingPlan cleared;
    BoardHistoryList transformed;
    PonderResume resume;
    synchronized (this) {
      synchronized (history) {
        SgfBoardTransform transform = new SgfBoardTransform(type, boardWidth, boardHeight);
        transformed = transformRecordedHistory(history.getStart(), transform);
        resume = capturePonderForHistoryReplacement();
        cleared = clearBoardState(false);
        installHistory(transformed, false);
        requireEngineAlignment();
      }
    }
    // The clear plan notifies ReadBoard once, with the final history already installed.
    cleared.runDeferredActions();
    transformed.getGameInfo().refreshKomiDisplay();
    Lizzie.frame.synchronizeRestoredGame(resume);
  }

  /** Move the recorded positions as a tree. Setup points and legal self-captures cannot be
   * reconstructed by replaying ordinary placements under the currently running engine's rules. */
  private BoardHistoryList transformRecordedHistory(BoardHistoryNode root, SgfBoardTransform transform) {
    BoardHistoryList result = new BoardHistoryList(null);
    boolean exchange = transform.exchangesColors();
    GameInfo info = history.getGameInfo().copyForSave();
    // A color-swapped diagram no longer represents the original players, result or handicap.
    if (exchange) info.resetAllNoKomiNoUI();
    else info.clearEngineGameHistory();
    result.setGameInfo(info);
    result.restoreSessionRulesTarget(history.captureSessionRules());
    BoardHistoryList.TrialNumbering trial = editTrialNumbering();
    boolean normalizeTrial = trial != null && trial.appliesTo(root);
    int[] sourceIndices = new int[root.getData().stones.length];
    for (int index = 0; index < sourceIndices.length; index++) {
      int[] point = transform.point(index / boardHeight, index % boardHeight);
      sourceIndices[getIndex(point[0], point[1])] = index;
    }
    record Pending(BoardHistoryNode source, BoardHistoryNode parent) {}
    ArrayDeque<Pending> pending = new ArrayDeque<>();
    pending.add(new Pending(root, null));
    var children = history.childrenForRestore();
    while (!pending.isEmpty()) {
      Pending next = pending.removeFirst();
      BoardHistoryNode source = next.source();
      BoardData original = source.getData();
      BoardData data = original.clone();
      BoardData parent = source.previous().map(BoardHistoryNode::getData).orElse(null);
      BoardData transformedParent = next.parent() == null ? null : next.parent().getData();
      BitSet declared = data.isSnapshotNode() ? SnapshotSetup.points(original, parent) : null;
      BitSet transformedPoints = new BitSet();
      data.zobrist = new Zobrist(boardWidth, boardHeight);
      for (int dest = 0; dest < sourceIndices.length; dest++) {
        int index = sourceIndices[dest];
        Stone stone = exchange ? original.stones[index].opposite() : original.stones[index];
        data.stones[dest] = stone;
        data.moveNumberList[dest] = original.moveNumberList[index];
        if (!stone.isEmpty()) data.zobrist.toggleStone(dest / boardHeight, dest % boardHeight, stone);
        if (declared != null && declared.get(index)) transformedPoints.set(dest);
      }
      data.lastMove = original.lastMove.map(p -> transform.point(p[0], p[1]));
      if (exchange) {
        data.lastMoveColor = data.lastMoveColor.opposite();
        data.blackToPlay = !data.blackToPlay;
        data.blackCaptures = original.whiteCaptures;
        data.whiteCaptures = original.blackCaptures;
      }
      if (normalizeTrial) {
        trial.normalizeMoveNumber(
            source, data, transformedParent, parent == null ? 0 : parent.moveNumber);
        if (transformedParent != null) {
          BoardHistoryList.TrialNumbering.normalizeMoveNumberGrid(
              data, transformedParent, original.moveNumber,
              dest -> parent.moveNumberList[sourceIndices[dest]]);
        }
      }
      transform.updateProperties(data);
      BoardHistoryNode copied = source.copyForRestore(data);
      copied.clearAnalysisAfterSetupEdit();
      if (declared != null) {
        copied.updateSetupMetadata(transformedParent, transformedPoints);
      } else if (copied.extraStones != null) {
        for (ExtraStones extra : copied.extraStones) {
          int[] p = transform.point(extra.x, extra.y);
          extra.x = p[0];
          extra.y = p[1];
          if (exchange) extra.isBlack = !extra.isBlack;
        }
      }
      if (next.parent() != null) copied.reparentAsLastVariationOf(next.parent());
      if (source == history.getCurrentHistoryNode()) result.setHead(copied);
      for (BoardHistoryNode child : children.apply(source)) pending.addLast(new Pending(child, copied));
    }
    return result;
  }

  public void gotoAnyMoveByCoords(int[] coords) {
    BoardHistoryNode node = history.getCurrentHistoryNode();
    if (matchesHistoryMoveCoord(node.getData(), coords)) return;
    while (node.previous().isPresent()) {
      node = node.previous().get();
      if (matchesHistoryMoveCoord(node.getData(), coords)) {
        moveToAnyPosition(node);
        return;
      }
    }
    node = history.getCurrentHistoryNode();
    while (node.next().isPresent()) {
      node = node.next().get();
      if (matchesHistoryMoveCoord(node.getData(), coords)) {
        moveToAnyPosition(node);
        return;
      }
    }
    if (matchesHistoryMoveCoord(node.getData(), coords)) {
      moveToAnyPosition(node);
      return;
    }
  }

  public MoveLinkedList getMoveLinkedListAfter(BoardHistoryNode node) {
    // TODO Auto-generated method stub
    MoveLinkedList head = new MoveLinkedList();
    ArrayList<MoveLinkedList> tempHead = new ArrayList<MoveLinkedList>();
    getMoveLinkedListAfterHelper(node, head, tempHead);
    if (head.variations.size() > 0) return head.variations.get(0);
    else return null;
  }

  public void getMoveLinkedListAfterHelper(
      BoardHistoryNode node, MoveLinkedList head, ArrayList<MoveLinkedList> tempHead) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    tempHead.add(head);

    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      // Each pending node keeps its own parent; a leaf must not consume a sibling's parent.
      head = tempHead.remove(tempHead.size() - 1);
      BoardData data = cur.getData();
      Optional<int[]> lastMove = data.lastMove;
      if (shouldIncludeHistoryMove(data))
        head =
            addMoveToLinedList(
                head,
                lastMove,
                isKnownPass(data),
                data.lastMoveColor.isBlack(),
                !cur.previous().isPresent());

      for (int i = cur.numberOfChildren() - 1; i >= 0; i--) {
        stack.push(cur.getVariations().get(i));
        tempHead.add(head);
      }
    }
  }

  public void placeLinkedList(
      MoveLinkedList move, BoardHistoryNode node, boolean isFirst, int index) {
    // TODO Auto-generated method stub
    if (node != null) {
      while (getHistory().getCurrentHistoryNode() != node) Lizzie.board.previousMove(false);
    }
    if (!move.needSkip) {
      if (!move.isPass) {
        place(move.x, move.y, move.isBlack ? Stone.BLACK : Stone.WHITE);
      } else {
        pass(move.isBlack ? Stone.BLACK : Stone.WHITE);
      }
    }
    if (isFirst && index >= 0 && !move.needSkip) {
      BoardHistoryNode thisNode = getHistory().getCurrentHistoryNode();
      BoardHistoryNode preivousNode = thisNode.previous().get();
      for (int i = 0; i < preivousNode.numberOfChildren(); i++) {
        if (preivousNode.variations.get(i) == thisNode) {
          preivousNode.variations.remove(i);
          preivousNode.variations.add(index, thisNode);
          break;
        }
      }
    }
    int variationsSize = move.variations.size();
    if (variationsSize > 1) {
      // Variation
      BoardHistoryNode curNode = getHistory().getCurrentHistoryNode();
      for (int i = 0; i < variationsSize; i++) {
        MoveLinkedList sub = move.variations.get(i);
        if (i == 0) placeLinkedList(sub, null, false, 0);
        else placeLinkedList(sub, curNode, false, 0);
      }
    } else if (variationsSize == 1) {
      placeLinkedList(move.variations.get(0), null, false, 0);
    }
  }

  public BoardHistoryNode getBoardHistoryNodeByCoords(int[] coords) {
    // TODO Auto-generated method stub
    BoardHistoryNode node = history.getCurrentHistoryNode();
    if (matchesHistoryMoveCoord(node.getData(), coords)) return node;
    while (node.previous().isPresent()) {
      node = node.previous().get();
      if (matchesHistoryMoveCoord(node.getData(), coords)) {
        return node;
      }
    }
    node = history.getCurrentHistoryNode();
    while (node.next().isPresent()) {
      node = node.next().get();
      if (matchesHistoryMoveCoord(node.getData(), coords)) {
        return node;
      }
    }
    if (matchesHistoryMoveCoord(node.getData(), coords)) {
      return node;
    }
    return node;
  }

  private MoveLinkedList addMoveToLinedList(
      MoveLinkedList head,
      Optional<int[]> lastMove,
      boolean isPass,
      boolean isBlack,
      boolean needSkip) {
    MoveLinkedList move = new MoveLinkedList();
    if (!isPass) {
      int[] n = lastMove.get();
      move.x = n[0];
      move.y = n[1];
      move.isPass = false;
      move.isBlack = isBlack;
      move.moveNum = head.moveNum + 1;
    } else {
      move.needSkip = needSkip;
      move.isPass = true;
      move.moveNum = head.moveNum + 1;
      move.isBlack = isBlack;
    }
    head.variations.add(move);
    move.previous = Optional.of(head);
    return move;
  }

  public MoveLinkedList getMainMoveLinkedListBetween(
      BoardHistoryNode startNode, BoardHistoryNode endNode) {
    // TODO Auto-generated method stub
    MoveLinkedList head = new MoveLinkedList();
    MoveLinkedList returnHead = head;
    boolean needAddFirstNode = true;
    do {
      BoardData data = endNode.getData();
      Optional<int[]> lastMove = data.lastMove;
      if (shouldExportNodeMove(endNode))
        head =
            addMoveToLinedList(
                head, lastMove, isKnownPass(data), data.lastMoveColor.isBlack(), false);
      if (startNode == endNode) {
        needAddFirstNode = false;
        break;
      }
      if (endNode.previous().isPresent()) endNode = endNode.previous().get();
    } while (endNode.previous().isPresent());
    if (needAddFirstNode) {
      BoardData data = endNode.getData();
      Optional<int[]> lastMove = data.lastMove;
      if (shouldExportNodeMove(endNode))
        head =
            addMoveToLinedList(
                head, lastMove, isKnownPass(data), data.lastMoveColor.isBlack(), false);
    }
    if (returnHead.variations.size() > 0) return returnHead.variations.get(0);
    else return null;
  }

  public void placeLinkedListReverse(MoveLinkedList move) {
    // TODO Auto-generated method stub
    while (move.previous.isPresent()) {
      if (!move.needSkip) {
        if (!move.isPass) {
          place(move.x, move.y, move.isBlack ? Stone.BLACK : Stone.WHITE);
        } else {
          pass(move.isBlack ? Stone.BLACK : Stone.WHITE);
        }
      }
      move = move.previous.get();
    }
  }

  public void setMoveListWithFlattenExit(
      ArrayList<Movelist> movelist, int flattenNumber, boolean flattenBlackToPlay) {
    while (previousMove(false))
      ;
    int lenth = movelist.size();
    for (int i = 0; i < lenth; i++) {
      Movelist move = movelist.get(lenth - 1 - i);
      if (!move.ispass) {
        place(move.x, move.y, move.isblack ? Stone.BLACK : Stone.WHITE);
      }
      if (i + 1 == flattenNumber) {
        flatten();
        getHistory().getData().blackToPlay = flattenBlackToPlay;
        return;
      }
    }
  }

  public void editMove(int[] coords, boolean isSwitch, boolean isDelete) {
    if ((isSwitch || isDelete) && tryEditSetupStone(coords, isSwitch)) return;
    GameInfo gameInfo = Lizzie.board.getHistory().getGameInfo();
    boolean oriPlaySound = Lizzie.config.playSound;
    Lizzie.config.playSound = false;
    Lizzie.board.saveListForEdit();
    int moveNumber = Lizzie.board.moveNumberByCoord(coords);
    if (moveNumber > 0) {
      MoveLinkedList reStoreMainListHead =
          Lizzie.board.getMainMoveLinkedListBetween(
              Lizzie.board.getBoardHistoryNodeByCoords(coords),
              Lizzie.board.getHistory().getCurrentHistoryNode());
      if (reStoreMainListHead != null) {
        while (reStoreMainListHead.variations.size() > 0)
          reStoreMainListHead = reStoreMainListHead.variations.get(0);
        if (isSwitch) {
          reStoreMainListHead.isBlack = !reStoreMainListHead.isBlack;
        } else if (isDelete) {
          reStoreMainListHead.needSkip = true;
        }
      }
      Lizzie.board.gotoAnyMoveByCoords(coords);
      int index =
          Lizzie.board.getHistory().getCurrentHistoryNode().previous().isPresent()
              ? Lizzie.board
                  .getHistory()
                  .getCurrentHistoryNode()
                  .previous()
                  .get()
                  .findIndexOfNode(Lizzie.board.getHistory().getCurrentHistoryNode())
              : -1;
      MoveLinkedList listHead =
          Lizzie.board.getMoveLinkedListAfter(Lizzie.board.getHistory().getCurrentHistoryNode());
      if (listHead == null) {
        Lizzie.board.deleteMove();
        if (isSwitch) {
          Lizzie.board.place(
              coords[0],
              coords[1],
              Lizzie.board.getHistory().isBlacksTurn() ? Stone.WHITE : Stone.BLACK);
        }
      } else {
        Lizzie.board.deleteMoveNoHint();
        if (isSwitch) {
          listHead.isBlack = !listHead.isBlack;
        } else if (isDelete) {
          listHead.needSkip = true;
        }
        Lizzie.board.placeLinkedList(listHead, null, true, index);
        // 返回原点
        Lizzie.board.gotoAnyMoveByCoords(coords);
        if (reStoreMainListHead != null) Lizzie.board.placeLinkedListReverse(reStoreMainListHead);
      }
    } else {
      MoveLinkedList reStoreMainListHead =
          Lizzie.board.getMainMoveLinkedListBetween(
              Lizzie.board.getHistory().getStart(),
              Lizzie.board.getHistory().getCurrentHistoryNode());
      if (reStoreMainListHead != null) {
        while (reStoreMainListHead.variations.size() > 0)
          reStoreMainListHead = reStoreMainListHead.variations.get(0);
        if (reStoreMainListHead.isPass && reStoreMainListHead.previous.isPresent())
          reStoreMainListHead = reStoreMainListHead.previous.get();
      }
      while (Lizzie.board.previousMove(false))
        ;
      MoveLinkedList listHead =
          Lizzie.board.getMoveLinkedListAfter(Lizzie.board.getHistory().getCurrentHistoryNode());
      if (listHead == null) {
        int startMoveNumber = Lizzie.board.startStones().size();
        boolean blackToPlay = Lizzie.board.getHistory().getStart().getData().blackToPlay;
        if (isSwitch) Lizzie.board.editmovelistswitch(Lizzie.board.tempallmovelist, coords);
        else if (isDelete) Lizzie.board.editmovelistdelete(Lizzie.board.tempallmovelist, coords);
        Lizzie.board.clearforedit();
        Lizzie.board.setMoveListWithFlattenExit(
            Lizzie.board.tempallmovelist, startMoveNumber - (isDelete ? 1 : 0), blackToPlay);
      } else {
        int startMoveNumber = Lizzie.board.startStones().size();
        boolean blackToPlay = Lizzie.board.getHistory().getStart().getData().blackToPlay;
        if (isSwitch) Lizzie.board.editmovelistswitch(Lizzie.board.tempallmovelist, coords);
        else if (isDelete) Lizzie.board.editmovelistdelete(Lizzie.board.tempallmovelist, coords);
        Lizzie.board.clearforedit();
        Lizzie.board.setMoveListWithFlattenExit(
            Lizzie.board.tempallmovelist, startMoveNumber - (isDelete ? 1 : 0), blackToPlay);
        listHead.needSkip = true;
        Lizzie.board.placeLinkedList(listHead, null, false, -1);
        // 返回原点
        while (Lizzie.board.previousMove(false))
          ;
        if (reStoreMainListHead != null) Lizzie.board.placeLinkedListReverse(reStoreMainListHead);
      }
    }
    unmarkLineOfTheGame();
    Lizzie.config.playSound = oriPlaySound;
    Lizzie.board.getHistory().setGameInfo(gameInfo);
  }

  private boolean tryEditSetupStone(int[] coords, boolean recolor) {
    PonderResume resumeAnalysis;
    BoardHistoryList edited;
    // Web trial moves and SGF snapshots share these monitors. Copy, undo capture and publication
    // must see the same tree, including variations added without moving the desktop cursor.
    synchronized (this) {
      if (history == null || !isValid(coords)) return false;
      synchronized (history) {
        int x = coords[0];
        int y = coords[1];
        BoardHistoryNode owner = history.setupStoneOwner(x, y);
        if (owner == null) return false;
        Stone replacement = recolor ? history.getData().stones[getIndex(x, y)].opposite() : Stone.EMPTY;
        edited = history.editSetupStone(owner, x, y, replacement, editTrialNumbering());
        resumeAnalysis = capturePonderForHistoryReplacement();
        if (edited != null) {
          saveListForEdit();
          stateBeforeEdit.setupEditGame = history.getGameInfo();
          boolean keepSetupMode = setupMode && EngineManager.isEmpty;
          installHistory(edited, false);
          setSetupMode(keepSetupMode);
          forceRefresh = true;
          forceRefresh2 = true;
          clearTsumegoStatus();
          requireEngineAlignment();
          if (Lizzie.leelaz != null) Lizzie.leelaz.clearPonderLimit();
        }
      }
    }
    if (edited == null) {
      Utils.showMsg(Lizzie.resourceBundle.getString("Board.startingPositionEditInvalidContinuation"));
      return true;
    }
    notifyReadBoardHistoryOverwritten();
    if (LizzieFrame.boardRenderer != null) LizzieFrame.boardRenderer.clearAfterMove();
    if (LizzieFrame.boardRenderer2 != null) LizzieFrame.boardRenderer2.clearAfterMove();
    LizzieFrame.forceRecreate = true;
    setMovelistAll();
    if (Lizzie.frame != null) {
      Lizzie.frame.clearTryPlay();
      Lizzie.frame.redrawTree = true;
      Lizzie.frame.clearKataEstimate();
      // The existing coordinator confirms the edited position before resuming analysis.
      // Engine I/O must remain outside the board monitor.
      Lizzie.frame.synchronizeRestoredGame(resumeAnalysis);
      Lizzie.frame.refresh();
    }
    return true;
  }

  public String moveListToString(ArrayList<Movelist> moveList) {
    if (moveList == null || moveList.isEmpty()) {
      return "";
    } else {
      String returnString = "";
      for (Movelist move : moveList) {
        returnString += savedMove(move.ispass, move.x, move.y, move.isblack) + "_";
      }
      return returnString.substring(0, returnString.length() - 1);
    }
  }

  private static String savedMove(boolean pass, int x, int y, boolean black) {
    return (pass ? "-1,-1," : x + "," + y + ",") + (black ? "b" : "w");
  }

  /**
   * Go to the position saved beside the game that was just read. The saved list has only the moves
   * and passes, newest first. Setup is in the game but not in the list, so find the node there;
   * playing the list again would leave that setup out.
   */
  public void goToSavedPosition(String moveList, int moveNumber) {
    if (moveList.isEmpty()) {
      goToMoveNumber(moveNumber);
      return;
    }
    Optional<BoardHistoryNode> saved = findSavedPosition(moveList.split("_"));
    if (saved.isPresent()) {
      moveToAnyPosition(saved.get());
      clearAfterMove();
      return;
    }
    // Saved paths start at the root, even when "load last move" is enabled.
    goToMoveNumber(0);
    playList(moveList);
  }

  private Optional<BoardHistoryNode> findSavedPosition(String[] newestFirst) {
    Optional<BoardHistoryNode> saved = findAfterMoves(newestFirst, newestFirst.length);
    if (saved.isPresent()) return saved;
    // Earlier versions ended the list with start stones, which the root already holds. It does not
    // say where they begin, and neither does the saved move number: a trial counts again from 0. So
    // leave out as few entries as possible, but at least one stone of the root.
    Set<String> rootStones = new HashSet<>();
    BoardData root = history.getStart().getData();
    int height = root.zobrist.height();
    for (int i = 0; i < root.stones.length; i++) {
      if (!root.stones[i].isEmpty()) {
        rootStones.add(savedMove(false, i / height, i % height, root.stones[i].isBlack()));
      }
    }
    int played = newestFirst.length - 1;
    while (played >= 0 && !rootStones.contains(newestFirst[played])) played--;
    for (; played >= 0 && saved.isEmpty(); played--) saved = findAfterMoves(newestFirst, played);
    return saved;
  }

  /** The node where the first {@code played} entries lead, passing over setup and placeholders. */
  private Optional<BoardHistoryNode> findAfterMoves(String[] newestFirst, int played) {
    record Step(BoardHistoryNode node, int remaining) {}
    Stack<Step> steps = new Stack<>();
    steps.push(new Step(history.getStart(), played));
    while (!steps.isEmpty()) {
      Step step = steps.pop();
      if (step.remaining() == 0) return Optional.of(step.node());
      List<BoardHistoryNode> children = step.node().getVariations();
      // A move played directly from here comes before the same move played after setup.
      for (int i = children.size() - 1; i >= 0; i--) {
        if (!isHistoryAction(children.get(i).getData())) {
          steps.push(new Step(children.get(i), step.remaining()));
        }
      }
      String next = newestFirst[step.remaining() - 1];
      for (int i = children.size() - 1; i >= 0; i--) {
        if (isSavedMove(children.get(i).getData(), next)) {
          steps.push(new Step(children.get(i), step.remaining() - 1));
        }
      }
    }
    return Optional.empty();
  }

  private boolean isSavedMove(BoardData data, String saved) {
    if (!isHistoryAction(data)) return false;
    int[] point = data.isPassNode() ? new int[] {-1, -1} : data.lastMove.orElseThrow();
    return saved.equals(
        savedMove(data.isPassNode(), point[0], point[1], data.lastMoveColor.isBlack()));
  }

  private void playList(String moveList) {
    boolean oriPlaySound = Lizzie.config.playSound;
    Lizzie.config.playSound = false;
    String[] moves = moveList.split("_");
    for (int i = moves.length - 1; i >= 0; i--) {
      String[] move = moves[i].split(",");
      int x = Integer.parseInt(move[0]);
      int y = Integer.parseInt(move[1]);
      if (x >= 0) {
        place(x, y, move[2].equals("b") ? Stone.BLACK : Stone.WHITE);
      } else {
        pass(move[2].equals("b") ? Stone.BLACK : Stone.WHITE);
      }
    }
    Lizzie.config.playSound = oriPlaySound;
  }

  public void findMove(int[] coords) {
    // TODO Auto-generated method stub
    BoardHistoryNode node = history.getCurrentHistoryNode();
    if (matchesHistoryMoveCoord(node.getData(), coords)) return;
    while (node.previous().isPresent()) {
      node = node.previous().get();
      if (matchesHistoryMoveCoord(node.getData(), coords)) {
        moveToAnyPosition(node);
        return;
      }
    }
    node = history.getCurrentHistoryNode();
    while (node.next().isPresent()) {
      node = node.next().get();
      if (matchesHistoryMoveCoord(node.getData(), coords)) {
        moveToAnyPosition(node);
        return;
      }
    }
    if (matchesHistoryMoveCoord(node.getData(), coords)) {
      moveToAnyPosition(node);
      return;
    }
    node = history.getStart();
    findMoveInAnyBranch(coords, node);
  }

  public void findMoveInAnyBranch(int[] coords, BoardHistoryNode node) {
    Stack<BoardHistoryNode> stack = new Stack<>();
    stack.push(node);
    while (!stack.isEmpty()) {
      BoardHistoryNode cur = stack.pop();
      if (matchesHistoryMoveCoord(cur.getData(), coords)) {
        moveToAnyPosition(cur);
        return;
      }
      if (cur.numberOfChildren() >= 1) {
        for (int i = cur.numberOfChildren() - 1; i >= 0; i--)
          stack.push(cur.getVariations().get(i));
      }
    }
  }

  /**
   * Counts the points and shows them, now or, when another thread asks, as soon as the event thread
   * is free. Counting and showing are one event. So no older count can come after a newer one, and
   * whatever changed before that event is in the result.
   */
  public void showGroupResult() {
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(this::showGroupResult);
      return;
    }
    GroupInfo score;
    synchronized (this) {
      if (!isScored()) return;
      score = boardGroupInfo;
    }
    Lizzie.frame.drawScore(score);
    ScoreTally tally = tally(score);
    if (tally == null) return;
    if (score.scoreResult == null) score.scoreResult = new ScoreResult(Lizzie.frame);
    score.scoreResult.display(tally);
    score.scoreResult.setVisible(true);
  }

  /** The result on display follows new rules, of the engine or the game. A closed one stays closed. */
  public void recountShownScore() {
    SwingUtilities.invokeLater(
        () -> {
          GroupInfo score = boardGroupInfo;
          if (score != null && score.scoreResult != null && score.scoreResult.isVisible()
              && !score.scoreResult.shown().equals(tally(score))) {
            showGroupResult();
          }
        });
  }

  /** Writes down what the primary engine has confirmed, if it has, for when it is gone. */
  public void hearRules() {
    synchronized (HEARING) {
      Leelaz engine = Lizzie.leelaz;
      if (engine != null) hearRules(engine, engine.currentConfirmedRules());
    }
  }

  /**
   * The rules belong to the game and the score that are on the board now. An engine calls this while
   * it reads its answers, so it must not wait for the board. Lock order: Board, history, HEARING,
   * and then only the lock for the confirmed rules of an engine.
   */
  public void hearRules(Leelaz engine, KataGoRules told) {
    synchronized (HEARING) {
      // Rules that do not tell the bonus replace none that do.
      if (engine != Lizzie.leelaz || ScoreTally.handicapBonus(told, 2).isEmpty()) return;
      history.heardRules().set(told);
      GroupInfo score = boardGroupInfo;
      if (score != null && score.game == game) score.rules.set(told);
    }
  }

  /**
   * Counts with the rules that the running engine has confirmed, else with those that an engine
   * told earlier during this score, else with those of the game. Only when the game names none, it
   * counts with those that an engine told earlier during this game.
   *
   * @return null when the game has left the board. The new one has another komi
   */
  private synchronized ScoreTally tally(GroupInfo score) {
    if (!isScored() || boardGroupInfo != score) return null;
    hearRules();
    OptionalInt bonus = OptionalInt.empty();
    for (KataGoRules rules :
        new KataGoRules[] {
          score.rules.get(), history.ownRules().orElse(null),
          history.namesRules() ? null : history.heardRules().get()
        }) {
      if (bonus.isEmpty()) bonus = ScoreTally.handicapBonus(rules, score.handicapStones);
    }
    return ScoreTally.count(
        score, history.getGameInfo().getKomi(), Lizzie.config.useTerritoryInScore, bonus);
  }

  public void toggleDeadStoneOrEmptyPoint(int coordX, int coordY) {
    GroupInfo groupInfo = boardGroupInfo;
    if (!isOnBoard(groupInfo)) return;
    for (int j = 0; j < groupInfo.height; j++) {
      for (int i = 0; i < groupInfo.width; i++) {
        groupInfo.groupStatus[i][j].hasCalculated = false;
      }
    }
    if (groupInfo.oriStones[groupInfo.index(coordX, coordY)] == Stone.EMPTY) {
      groupInfo.groupStatus[coordX][coordY].isMarkedEmpty =
          !groupInfo.groupStatus[coordX][coordY].isMarkedEmpty;
    } else {

      toggleDeadStone(
          coordX, coordY, groupInfo, groupInfo.oriStones[groupInfo.index(coordX, coordY)]);
      //    , groupInfo.groupStatus[coordX][coordY].isMarkedDead);
      for (int j = 0; j < groupInfo.height; j++) {
        for (int i = 0; i < groupInfo.width; i++) {
          groupInfo.groupStatus[i][j].hasCalculated = false;
        }
      }
      reCalculateGroupInfo(groupInfo);
    }
    showGroupResult();
  }

  private void toggleDeadStone(
      int i, int j, GroupInfo groupInfo, Stone oriStone) { // , boolean hasMarkedDead) {
    if (groupInfo.groupStatus[i][j].hasCalculated) return;
    if (groupInfo.oriStones[groupInfo.index(i, j)] == oriStone)
      groupInfo.groupStatus[i][j].isMarkedDead = !groupInfo.groupStatus[i][j].isMarkedDead;
    //  else if (hasMarkedDead) return;
    else if (groupInfo.oriStones[groupInfo.index(i, j)] != Stone.EMPTY) return;
    groupInfo.groupStatus[i][j].hasCalculated = true;
    if (i > 0) toggleDeadStone(i - 1, j, groupInfo, oriStone);
    if (j > 0) toggleDeadStone(i, j - 1, groupInfo, oriStone);
    if (i < groupInfo.width - 1) toggleDeadStone(i + 1, j, groupInfo, oriStone);
    if (j < groupInfo.height - 1) toggleDeadStone(i, j + 1, groupInfo, oriStone);
  }

  private void reCalculateGroupInfo(GroupInfo groupInfo) {
    Stone[] stones = groupInfo.oriStones;
    for (int j = 0; j < groupInfo.height; j++) {
      for (int i = 0; i < groupInfo.width; i++) {
        Stone stoneHere = stones[groupInfo.index(i, j)];
        if (stoneHere == Stone.BLACK) {
          if (groupInfo.groupStatus[i][j].isMarkedDead) groupInfo.groupStatus[i][j].value = 2;
          else groupInfo.groupStatus[i][j].value = 1;
        } else if (stoneHere == Stone.WHITE) {
          if (groupInfo.groupStatus[i][j].isMarkedDead) groupInfo.groupStatus[i][j].value = 1;
          else groupInfo.groupStatus[i][j].value = 2;
        }
      }
    }
    for (int j = 0; j < groupInfo.height; j++) {
      for (int i = 0; i < groupInfo.width; i++) {
        Stone stoneHere = stones[groupInfo.index(i, j)];
        if (stoneHere == Stone.EMPTY) {
          if (!groupInfo.groupStatus[i][j].hasCalculated) {
            calculateBlankGroupStart(i, j, groupInfo);
          }
        }
      }
    }
  }

  /**
   * Counts the current position and turns the score mode on.
   *
   * @return whether it did, which needs an engine, even an empty one
   */
  public synchronized boolean countPoints() {
    if (Lizzie.leelaz == null) return false;
    count(new AtomicReference<>());
    return true;
  }

  /** The position, its count and the score mode belong together, whatever other threads do. */
  private synchronized void count(AtomicReference<KataGoRules> rules) {
    GroupInfo groupInfo =
        new GroupInfo(
            game, boardWidth, boardHeight, history.getData(),
            countHandicapStones(history.getCurrentHistoryNode()), rules);
    Stone[] stones = groupInfo.oriStones;
    // groupInfo.markedStatus = new GroupStatus[groupInfo.width][groupInfo.height];
    for (int j = 0; j < groupInfo.height; j++) {
      for (int i = 0; i < groupInfo.width; i++) {
        groupInfo.groupStatus[i][j] = new GroupStatus();
        //  groupInfo.markedStatus[i][j] = new GroupStatus();
        Stone stoneHere = stones[groupInfo.index(i, j)];
        if (stoneHere == Stone.BLACK) {
          groupInfo.groupStatus[i][j].value = 1;
        } else if (stoneHere == Stone.WHITE) {
          groupInfo.groupStatus[i][j].value = 2;
        }
      }
    }
    for (int j = 0; j < groupInfo.height; j++) {
      for (int i = 0; i < groupInfo.width; i++) {
        Stone stoneHere = stones[groupInfo.index(i, j)];
        if (stoneHere == Stone.EMPTY) {
          if (!groupInfo.groupStatus[i][j].hasCalculated) {
            calculateBlankGroupStart(i, j, groupInfo);
          }
        }
      }
    }
    boardGroupInfo = groupInfo;
    hearRules();
    Lizzie.frame.isInScoreMode = true;
  }

  private void calculateBlankGroupStart(int i, int j, GroupInfo groupInfo) {
    groupInfo.maxGoupIndex++;
    // System.out.println(groupInfo.maxGoupIndex);
    groupInfo.groupHasNextB = false;
    groupInfo.groupHasNextW = false;
    calculateBlankGroup(i, j, groupInfo);
    boolean shouldSetB = false;
    boolean shouldSetW = false;
    if (groupInfo.groupHasNextB && !groupInfo.groupHasNextW) shouldSetB = true;
    if (groupInfo.groupHasNextW && !groupInfo.groupHasNextB) shouldSetW = true;
    if (shouldSetB) {
      for (int m = 0; m < groupInfo.height; m++) {
        for (int n = 0; n < groupInfo.width; n++) {
          if (groupInfo.groupStatus[n][m].gourpIndex == groupInfo.maxGoupIndex)
            groupInfo.groupStatus[n][m].value = 1;
        }
      }
    } else if (shouldSetW) {
      for (int m = 0; m < groupInfo.height; m++) {
        for (int n = 0; n < groupInfo.width; n++) {
          if (groupInfo.groupStatus[n][m].gourpIndex == groupInfo.maxGoupIndex)
            groupInfo.groupStatus[n][m].value = 2;
        }
      }
    } else {
      for (int m = 0; m < groupInfo.height; m++) {
        for (int n = 0; n < groupInfo.width; n++) {
          if (groupInfo.groupStatus[n][m].gourpIndex == groupInfo.maxGoupIndex)
            groupInfo.groupStatus[n][m].value = 0;
        }
      }
    }
  }

  private void calculateBlankGroup(int i, int j, GroupInfo groupInfo) {
    if (groupInfo.groupStatus[i][j].hasCalculated
        || groupInfo.oriStones[groupInfo.index(i, j)] != Stone.EMPTY) return;
    groupInfo.groupStatus[i][j].hasCalculated = true;
    groupInfo.groupStatus[i][j].gourpIndex = groupInfo.maxGoupIndex;
    boolean hasNextB = false;
    boolean hasNextW = false;
    if (i > 0) {
      Stone here = groupInfo.oriStones[groupInfo.index(i - 1, j)];
      if (here == Stone.BLACK) {
        if (groupInfo.groupStatus[i - 1][j].isMarkedDead) hasNextW = true;
        else hasNextB = true;
      } else if (here == Stone.WHITE) {
        if (groupInfo.groupStatus[i - 1][j].isMarkedDead) hasNextB = true;
        else hasNextW = true;
      }
    }
    if (j > 0) {
      Stone here = groupInfo.oriStones[groupInfo.index(i, j - 1)];
      if (here == Stone.BLACK) {
        if (groupInfo.groupStatus[i][j - 1].isMarkedDead) hasNextW = true;
        else hasNextB = true;
      } else if (here == Stone.WHITE) {
        if (groupInfo.groupStatus[i][j - 1].isMarkedDead) hasNextB = true;
        else hasNextW = true;
      }
    }
    if (i < groupInfo.width - 1) {
      Stone here = groupInfo.oriStones[groupInfo.index(i + 1, j)];
      if (here == Stone.BLACK) {
        if (groupInfo.groupStatus[i + 1][j].isMarkedDead) hasNextW = true;
        else hasNextB = true;
      } else if (here == Stone.WHITE) {
        if (groupInfo.groupStatus[i + 1][j].isMarkedDead) hasNextB = true;
        else hasNextW = true;
      }
    }
    if (j < groupInfo.height - 1) {
      Stone here = groupInfo.oriStones[groupInfo.index(i, j + 1)];
      if (here == Stone.BLACK) {
        if (groupInfo.groupStatus[i][j + 1].isMarkedDead) hasNextW = true;
        else hasNextB = true;
      } else if (here == Stone.WHITE) {
        if (groupInfo.groupStatus[i][j + 1].isMarkedDead) hasNextB = true;
        else hasNextW = true;
      }
    }
    if (hasNextB) groupInfo.groupHasNextB = true;
    if (hasNextW) groupInfo.groupHasNextW = true;
    if (i > 0) calculateBlankGroup(i - 1, j, groupInfo);
    if (j > 0) calculateBlankGroup(i, j - 1, groupInfo);
    if (i < groupInfo.width - 1) calculateBlankGroup(i + 1, j, groupInfo);
    if (j < groupInfo.height - 1) calculateBlankGroup(i, j + 1, groupInfo);
  }

  public void setBigBranch() {
    hasBigBranch = true;
  }

  public boolean hasBigBranch() {
    return hasBigBranch;
  }

  public void clearBigBranch() {
    hasBigBranch = false;
  }

  public void changeNextTurn() {
    if (Lizzie.leelaz != null && Lizzie.leelaz.canAddPlayer) {
      synchronized (this) {
        BoardData data = getHistory().getCurrentHistoryNode().getData();
        data.togglePlayerToMove();
      }
      if (Lizzie.leelaz.isPondering()) Lizzie.leelaz.ponder();
    } else {
      this.pass();
    }
  }

  /** In an engine game the engines alone decide whose turn it is, as in {@link #passOfTheUser}. */
  public void changeNextTurnForTheUser() {
    if (!Lizzie.engineGame.current().startingOrPlaying()) changeNextTurn();
  }

  public final int MINIMUM_LADDER_LENGTH_FOR_AUTO_CONTINUATION = 5;

  public int continueLadder() {
    int k;
    // Repeating continueLadderByOne() is inefficient. So what? :p
    for (k = 0; continueLadderByOne(); k++)
      ;
    Lizzie.frame.refresh();
    return k;
  }

  private boolean continueLadderByOne() {
    final int PERIOD = 4, CHECK_LENGTH = MINIMUM_LADDER_LENGTH_FOR_AUTO_CONTINUATION;
    BoardHistoryList copiedHistory = history.shallowCopy();
    int[][] pastMove = new int[CHECK_LENGTH][];
    int dx = 0, dy = 0;
    for (int k = 0; k < CHECK_LENGTH; k++) {
      Optional<int[]> lastMoveOpt = copiedHistory.getLastMove();
      if (!lastMoveOpt.isPresent()) return false;
      int[] move = pastMove[k] = lastMoveOpt.get();
      copiedHistory.previous();
      if (k < PERIOD) continue;
      // check repeated pattern
      int[] periodMove = pastMove[k - PERIOD];
      int deltaX = periodMove[0] - move[0], deltaY = periodMove[1] - move[1];
      if (k == PERIOD) { // first periodical move
        dx = deltaX;
        dy = deltaY;
      }
      boolean isRepeated = (deltaX == dx && deltaY == dy);
      boolean isDiagonal = (Math.abs(deltaX) == 1 && Math.abs(deltaY) == 1);
      if (!isRepeated || !isDiagonal) return false;
    }
    int[] myPeriodMove = pastMove[PERIOD - 1];
    int x = myPeriodMove[0] + dx, y = myPeriodMove[1] + dy;
    boolean continued = isValidEmpty(x, y) && isValidEmpty(x + dx, y) && isValidEmpty(x, y + dy);
    if (!continued) return false;
    place(x, y);
    return true;
  }

  public boolean isCoordsEmpty(int x, int y) {
    if (history.getStones()[getIndex(x, y)] != Stone.EMPTY) {
      return false;
    }
    return true;
  }

  private boolean isValidEmpty(int x, int y) {
    return isValid(x, y) && isCoordsEmpty(x, y);
  }

  public boolean isFirstWhiteNodeWithHandicap(BoardHistoryNode node) {
    if (!node.getData().isHistoryActionNode() || node.getData().lastMoveColor != Stone.WHITE) {
      return false;
    }
    int blackActions = 0;
    BoardHistoryNode current = node;
    while (current.previous().isPresent()) {
      current = current.previous().get();
      if (!current.getData().isHistoryActionNode()) {
        continue;
      }
      if (current.getData().lastMoveColor == Stone.WHITE) {
        return false;
      }
      if (current.getData().lastMoveColor == Stone.BLACK) {
        blackActions++;
      }
    }
    return blackActions > 1;
  }

  public boolean hasStoneAt(int[] coords) {
    if (history.getStones()[getIndex(coords[0], coords[1])] != Stone.EMPTY) return true;
    return false;
  }

  public void clearPressStoneInfo(int[] coords) {
    if (preMouseOnStone) {
      if (coords == null
          || coords[0] != mouseOnStoneCoords[0]
          || coords[1] != mouseOnStoneCoords[1]) {
        if (System.currentTimeMillis() - reviewStartTime < 300) return;
        isMouseOnStone = false;
        preMouseOnStone = false;
        mouseOnStoneCoords = LizzieFrame.outOfBoundCoordinate;
        if (reviewThread != null) reviewThread.interrupt();
        Lizzie.frame.refresh();
      }
    }
  }

  public void setPressStoneInfo(int[] coords, boolean fromRightClick) {
    if (!Lizzie.config.enableClickReview && !fromRightClick) {
      return;
    }
    isMouseOnStone = false;
    preMouseOnStone = true;
    mouseOnStoneCoords = coords;
    mouseOnNode = null;
    Runnable runnable =
        new Runnable() {
          public void run() {
            try {
              Thread.sleep(50);
            } catch (InterruptedException e) {
              // TODO Auto-generated catch block
              e.printStackTrace();
            }
            if (preMouseOnStone) {
              isMouseOnStone = true;
              BoardHistoryNode node = getHistory().getCurrentHistoryNode();
              while (node.previous().isPresent()) {
                if (matchesHistoryMoveCoord(node.getData(), mouseOnStoneCoords)) {
                  mouseOnNode = node.previous().get();
                  break;
                }
                node = node.previous().get();
              }
              if (mouseOnNode != null) {
                isMouseOnStone = true;
                startReviewThread();
              } else {
                isMouseOnStone = false;
                mouseOnStoneCoords = LizzieFrame.outOfBoundCoordinate;
              }
            }
          }
        };
    Thread thread = new Thread(runnable);
    thread.start();
    reviewStartTime = System.currentTimeMillis();
  }

  private Thread reviewThread;
  public int reviewLength;

  private void startReviewThread() {
    int secs = (int) (Lizzie.config.replayBranchIntervalSeconds * 1000);
    if (reviewThread != null) reviewThread.interrupt();
    Runnable runnable =
        new Runnable() {
          public void run() {
            reviewLength = 1;
            Lizzie.frame.refresh();
            while (isMouseOnStone) {
              try {
                Thread.sleep(secs);
              } catch (InterruptedException e) {
                return;
              }
              reviewLength++;
              Lizzie.frame.refresh();
            }
          }
        };
    reviewThread = new Thread(runnable);
    reviewThread.start();
  }

  public BoardHistoryNode tsumegoNode;
  public boolean isTusmegoMode = false;

  public void saveTsumegoStatus() {
    isTusmegoMode = true;
    tsumegoNode = Lizzie.board.getHistory().getCurrentHistoryNode();
  }

  public void clearTsumegoStatus() {
    isTusmegoMode = false;
    tsumegoNode = null;
  }
}
