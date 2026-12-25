package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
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
        && move.isWanted()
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
            && previous.revision == next.revision;
    current = next;
    return next;
  }

  /**
   * To be called when the engine in front has confirmed the board after a restore. Asks it once, if
   * the position still waits for a move and no engine is going to reply: the request was refused,
   * its engine is no longer there, or its reply was of no use. A refusal leaves the request for the
   * end of the next restore, and asks for none itself.
   */
  static void askAgainIfUnanswered() {
    if (current == null) return;
    SwingUtilities.invokeLater(
        () -> {
          AwaitedEngineMove move = current;
          Leelaz front = Lizzie.leelaz;
          if (move == null || front == null || !front.isLoaded() || !move.isWanted()) return;
          if (move.engine == front && front.isCurrentLiveEngineIncarnation(move.answering)) return;
          // The engines of a failed switch get the board once more before they take a request.
          if (front.asksAfterMissedMoveRestore()) return;
          front.genmove(move.color);
        });
  }

  void sendingTo(Object incarnation) {
    answering = incarnation;
  }

  void notAnswered() {
    answering = null;
  }

  /** Returns whether the clock already runs for this move, and has it run from now on. */
  boolean startClock() {
    boolean started = clockStarted;
    clockStarted = true;
    return started;
  }

  /**
   * Whether the reply that has arrived is to be used. Without it the move is still missing, and is
   * asked for under the komi and rules of that time.
   */
  boolean accepts() {
    boolean accepted = engine == Lizzie.leelaz && isWanted() && wasChosenForThisScoring();
    if (!accepted) notAnswered();
    return accepted;
  }

  /** Whether the same engine still owes a reply to a later request. */
  boolean isFollowedByAnotherRequest() {
    AwaitedEngineMove latest = current;
    return latest != this
        && latest != null
        && latest.engine == engine
        && latest.answering != null;
  }

  /** The game is over, so no other engine has to answer. */
  void resigned() {
    if (current == this) current = null;
  }

  /** Places the reply, unless the user changed the position in the meantime. */
  void place(String move) {
    synchronized (board) {
      if (!accepts()) return;
      if (move.toLowerCase().startsWith("pass")) board.pass();
      else if (Board.asCoordinates(move).isPresent()) board.place(move);
    }
  }

  private boolean isWanted() {
    if (this != current || board != Lizzie.board || !isGameRunning()) return false;
    // The user may have taken over this side in a new game from the same position.
    if (Lizzie.frame.playerIsBlack == color.equalsIgnoreCase("b")) return false;
    synchronized (board) {
      return revision == board.getContextRevision()
          && node == board.getHistory().getCurrentHistoryNode();
    }
  }

  private boolean wasChosenForThisScoring() {
    synchronized (board) {
      return komi == board.getHistory().getGameInfo().getKomi()
          && rules.equals(board.getHistory().captureSessionRules().parsedRules());
    }
  }

  private static boolean isGameRunning() {
    return Lizzie.frame != null && Lizzie.frame.isPlayingAgainstLeelaz;
  }

  /** The reply has begun. The move itself follows in a line of its own from an analyzing engine. */
  @Override
  public void run() {
    if (engine.rawCommandResponseLine().startsWith("?")) notAnswered();
    else if (analyzeStream) engine.beginAwaitedMoveReply(this);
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
