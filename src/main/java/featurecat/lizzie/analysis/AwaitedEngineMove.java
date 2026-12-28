package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import javax.swing.SwingUtilities;

/**
 * The move that a game of the user against the engine waits for. Only this class decides whether a
 * reply is still wanted and whether the engine has to be asked again.
 *
 * <p>The request belongs to the position it was made for and to the engine in front, not to the
 * commands that follow it. An engine switch sends the same position to the engines again, which
 * leaves a reply as good as it was. A move that is placed during a switch reaches the other
 * engines in the next round of its restore.
 *
 * <p>An engine plays the move that it chooses, so a reply that is not used leaves a move in the
 * engine that the board does not have. The board is then sent again. Until that is confirmed, and
 * as long as the engine still thinks, no other move is asked of it.
 */
final class AwaitedEngineMove implements Runnable, Leelaz.CommandSendFailureHandler {
  private static volatile AwaitedEngineMove current;

  private final Leelaz engine;
  private final String color;
  private final boolean analyzeStream;
  private final Board board;
  private final BoardHistoryNode node;
  private final long revision;
  private final double komi;
  private final Object rules;

  /** The process that will reply; null while no engine is going to. */
  private volatile Object answering;

  /** This move has had its share of the engine's clock, which it gets only once. */
  private volatile boolean clockStarted;

  /** The game that has asked is over, and another one goes on from elsewhere in the record. */
  private volatile boolean leftByEarlierGame;

  /** The engine has answered with an error, and played nothing. */
  private volatile boolean refused;

  private AwaitedEngineMove(Leelaz engine, String color, boolean analyzeStream, Board board) {
    this.engine = engine;
    this.color = color;
    this.analyzeStream = analyzeStream;
    this.board = board;
    synchronized (board) {
      node = board.getHistory().getCurrentHistoryNode();
      revision = board.getContextRevision();
      komi = board.getHistory().getGameInfo().getKomi();
      rules = board.getHistory().captureSessionRules().parsedRules();
    }
  }

  /**
   * Whether the engine already thinks about this very move. It plays what it chooses, so a second
   * request would have it play twice, and even a refused one would replace the first.
   */
  static boolean isOnItsWay(Leelaz engine, String color) {
    AwaitedEngineMove move = current;
    return move != null
        && move.engine == engine
        && move.color.equalsIgnoreCase(color)
        && engine.isCurrentLiveEngineIncarnation(move.answering)
        && move.isForTheSameBoard()
        && move.wasChosenForThisScoring();
  }

  /** Remembers that the game now waits for a move of {@code engine}; null outside such a game. */
  static AwaitedEngineMove begin(Leelaz engine, String color, boolean analyzeStream) {
    Board board = Lizzie.board;
    if (board == null || engine != Lizzie.leelaz || !isGameRunning()) return null;
    AwaitedEngineMove next = new AwaitedEngineMove(engine, color, analyzeStream, board);
    AwaitedEngineMove previous = current;
    next.clockStarted =
        previous != null
            && previous.clockStarted
            && previous.board == board
            && previous.node == next.node
            && previous.color.equalsIgnoreCase(color);
    current = next;
    return next;
  }

  /**
   * To be called when a game begins. The user may have gone on from where an earlier one has ended,
   * and nobody waits for its move there. An engine that still thinks about the shown board goes on.
   * The user may also come to a position that still has no move, which is only known then. Nobody
   * comes to it in another record.
   */
  static void gameBegins() {
    AwaitedEngineMove move = current;
    if (move == null) return;
    synchronized (move.board) {
      BoardHistoryList record = move.board.getHistory();
      if (move.board != Lizzie.board || rootOf(move.node) != record.root()) {
        if (move == current) current = null;
      } else if (move.node != record.getCurrentHistoryNode()) {
        move.leftByEarlierGame = true;
      }
    }
  }

  private static BoardHistoryNode rootOf(BoardHistoryNode node) {
    BoardHistoryNode root = node;
    while (root.previous().isPresent()) root = root.previous().get();
    return root;
  }

  /**
   * To be called when the engine in front has confirmed the board after a restore. Asks it once, if
   * the position still waits for a move and no engine is going to reply: the request was refused,
   * its engine is no longer there, or its reply was of no use. A refusal leaves the request for the
   * end of the next restore, and asks for none itself. A game by analysis is analyzed again.
   */
  static void primaryConfirmedTheBoard() {
    Leelaz primary = Lizzie.leelaz;
    confirmedTheBoard(primary);
    // Not here, where the locks of the engines may be held.
    if (primary != null && isTheRecordMissing()) {
      Object process = primary.engineIncarnationSnapshot();
      SwingUtilities.invokeLater(
          () -> {
            if (Lizzie.board != null) Lizzie.board.engineHasTheBoardAgain(process);
          });
    }
    askAgainIfUnanswered();
  }

  /** An engine that is not in front has got rid of its unused move as well. */
  static void confirmedTheBoard(Leelaz engine) {
    if (engine != null) engine.holdsUnusedMove = false;
  }

  /** To be called instead of the above when the restore or the change of the engines has failed. */
  static void primaryDidNotConfirmTheBoard() {
    Leelaz primary = Lizzie.leelaz;
    if (primary != null) boardWasSent(primary);
  }

  /**
   * For the end of something that has brought the engine in front no board: such an engine may still
   * lack the record, as after its restore has failed. It would choose a move for another board. One
   * that has just confirmed the board is asked by the method below, whatever the mark says.
   */
  static void askAgainUnlessTheRecordIsMissing() {
    if (!isTheRecordMissing()) askAgainIfUnanswered();
  }

  /** Takes no lock, as this is asked on any thread, also at the end of a restore. */
  static boolean isTheRecordMissing() {
    Board board = Lizzie.board;
    return board != null && board.isEngineAlignmentPendingForHistory(board.getHistory());
  }

  static void askAgainIfUnanswered() {
    if (current == null && !isAnalysisGameRunning()) return;
    SwingUtilities.invokeLater(
        () -> {
          AwaitedEngineMove move = current;
          Leelaz front = Lizzie.leelaz;
          if (front != null && isAnalysisGameRunning()) {
            front.goOnWithAnalysisGame();
            return;
          }
          if (move == null || front == null || !front.isLoaded() || !move.isWanted()) return;
          if (move.engine == front && front.isCurrentLiveEngineIncarnation(move.answering)) return;
          // A failed switch restores the pair once more, and a restore of a process that is gone
          // ends only later.
          if (front.asksAfterMissedMoveRestore()) return;
          front.genmove(move.color);
        });
  }

  /**
   * Whether a request may go to {@code engine} now. One of a game is made again when the engine has
   * replied to the earlier one and, if that reply was of no use, has the board again.
   */
  static boolean mayAsk(Leelaz engine) {
    AwaitedEngineMove earlier = engine.unansweredMove;
    if (earlier != null && engine.isCurrentLiveEngineIncarnation(earlier.answering)) return false;
    if (!engine.holdsUnusedMove) return true;
    // Every restore for it has failed so far, or is still at work.
    sendTheBoardAgain(engine);
    return false;
  }

  /**
   * Whether {@code engine} has replied to the last request and has the board again. The stones of a
   * handicap game come from the engine: until it has named them, they are missing on the board, and
   * a restore would take them from the engine. So it is asked for them only after that restore.
   */
  static boolean isAtTheBoard(Leelaz engine) {
    if (engine.awaitsMissedMoves()) return false;
    // Its owner sends the board again at its end.
    if (engine.holdsUnusedMove && !engine.isLifecycleFree()) return false;
    return mayAsk(engine);
  }

  /** Whether the game would wait for ever if the engine in front does not get the board. */
  static boolean isMissing() {
    AwaitedEngineMove move = current;
    return move != null && move.isWanted();
  }

  static boolean wasRefused() {
    AwaitedEngineMove move = current;
    return move != null && move.refused;
  }

  void sendingTo(Object incarnation) {
    answering = incarnation;
    engine.unansweredMove = this;
  }

  void notAnswered() {
    answering = null;
    if (engine.unansweredMove == this) engine.unansweredMove = null;
  }

  /** Returns whether the clock already runs for this move, and has it run from now on. */
  boolean startClock() {
    boolean started = clockStarted;
    clockStarted = true;
    return started;
  }

  /**
   * Whether the reply that has arrived is to be used. Without it the move is still missing, and is
   * asked for under the komi and rules of that time. The board takes no move while a game is being
   * started from here, which asks for one of its own.
   */
  private boolean accepts() {
    return engine == Lizzie.leelaz
        && isForTheSameBoard()
        && wasChosenForThisScoring()
        && !Lizzie.frame.isHumanGameStartPending();
  }

  /** The reply is of no use: the engine has played a move that the board does not have. */
  void notUsed() {
    // In this order, so that no request falls between the two.
    engine.holdsUnusedMove = true;
    notAnswered();
  }

  /**
   * Which move the engine has too much, and what the user did in the meantime, does not matter: it
   * gets the board as it is. A change of the engines that is under way does not let this restore
   * begin, as it sends the board as well. This is then only needed if the change fails, and is
   * called again at its end. An engine that is not in front gets the board when it is chosen.
   */
  static void sendTheBoardAgain(Leelaz engine) {
    engine.runWhenLifecycleIsFree(
        () -> SwingUtilities.invokeLater(() -> sendTheBoardNow(engine)));
  }

  /** To be called when nobody waits for {@code engine} to confirm its board any longer. */
  static void boardWasSent(Leelaz engine) {
    if (engine.holdsUnusedMove) sendTheBoardAgain(engine);
  }

  private static void sendTheBoardNow(Leelaz engine) {
    if (!engine.holdsUnusedMove
        || engine.awaitsMissedMoves()
        || engine != Lizzie.leelaz
        || !engine.isLoaded()
        || Lizzie.board == null
        // An engine game brings its own board to its engines, and the next one after its end.
        || EngineManager.hasActiveEngineGameTransaction()) return;
    if (!engine.isLifecycleFree()) {
      sendTheBoardAgain(engine);
      return;
    }
    engine.beginMissedMoveRestore();
    // It was asked as well, and has played a move of its own.
    Leelaz secondary = EngineManager.secondaryInUse();
    Runnable restore =
        () -> {
          // Somebody else may have sent the board while the secondary was thinking.
          if (!engine.holdsUnusedMove) missedMoveRestoreEnded(engine, true);
          else if (engine != Lizzie.leelaz) missedMoveRestoreEnded(engine, false);
          else {
            Lizzie.board.resendMoveToEachEngine(
                engine,
                secondary == EngineManager.secondaryInUse() ? secondary : null,
                confirmed -> missedMoveRestoreEnded(engine, confirmed));
          }
        };
    if (secondary == null) restore.run();
    else {
      secondary.afterItsReplies(
          () ->
              engine.holdsUnusedMove
                  && engine == Lizzie.leelaz
                  && secondary == EngineManager.secondaryInUse(),
          restore);
    }
  }

  /** The other end of {@link Leelaz#beginMissedMoveRestore()} when the pair was restored. */
  static void missedMoveRestoreEnded(Leelaz primary, boolean confirmed) {
    if (confirmed) primary.holdsUnusedMove = false;
    primary.endMissedMoveRestore(confirmed);
  }

  /** Ends the wait if the game is over by this reply. No other engine has to answer then. */
  boolean resigned() {
    synchronized (board) {
      if (!accepts()) return false;
      current = null;
      notAnswered();
      engine.bringSecondaryTo(color, null);
      return true;
    }
  }

  /** Places the reply, unless the user changed the position in the meantime. */
  boolean place(String move) {
    synchronized (board) {
      if (!accepts()) return false;
      if (move.equalsIgnoreCase("pass") || Board.asCoordinates(move).isPresent()) {
        engine.bringSecondaryTo(color, move);
      }
      // Before the user can move again, which makes the next request.
      notAnswered();
      // A user who comes back to this position does not have the engine choose again.
      current = null;
      if (move.toLowerCase().startsWith("pass")) board.passOfTheEngine();
      else if (Board.asCoordinates(move).isPresent()) board.place(move);
      return true;
    }
  }

  /**
   * Whether the game waits for a move here. That the board was sent again, or that the user has
   * looked at another move, only makes an earlier reply useless. A move is placed for the side
   * whose turn it is, so nothing waits for one after the user has changed the turn.
   */
  private boolean isWanted() {
    if (this != current || board != Lizzie.board || !isGameRunning()) return false;
    // The user may have taken over this side in a new game from the same position.
    boolean isBlack = color.equalsIgnoreCase("b");
    if (Lizzie.frame.playerIsBlack == isBlack) return false;
    synchronized (board) {
      return node == board.getHistory().getCurrentHistoryNode()
          && isBlack == board.getHistory().isBlacksTurn()
          && !(leftByEarlierGame && node.numberOfChildren() > 0);
    }
  }

  /** Whether the engine that was asked then still has the board that is shown now. */
  private boolean isForTheSameBoard() {
    return revision == board.getContextRevision() && isWanted();
  }

  private boolean wasChosenForThisScoring() {
    synchronized (board) {
      return komi == board.getHistory().getGameInfo().getKomi()
          && rules.equals(board.getHistory().captureSessionRules().parsedRules());
    }
  }

  private static boolean isAnalysisGameRunning() {
    return Lizzie.frame != null && Lizzie.frame.isGameByAnalysis();
  }

  private static boolean isGameRunning() {
    return Lizzie.frame != null && Lizzie.frame.isPlayingAgainstLeelaz;
  }

  /** The reply has begun. The move itself follows in a line of its own from an analyzing engine. */
  @Override
  public void run() {
    if (engine.rawCommandResponseLine().startsWith("?")) {
      // The engine played nothing. Only a request that had to wait for this one is made now.
      refused = true;
      notAnswered();
      if (current != this) askAgainUnlessTheRecordIsMissing();
    } else if (analyzeStream) engine.beginAwaitedMoveReply(this);
  }

  @Override
  public void onSendFailure(RuntimeException failure) {
    notAnswered();
  }

  /** The end of the next restore asks again, so nobody waits for the failure. */
  @Override
  public boolean mayBeToldLater() {
    return true;
  }
}
