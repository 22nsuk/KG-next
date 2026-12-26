package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Stone;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * The stones that a handicap game waits for. The engine puts them on its own board and names them
 * in its reply. The request ends once, on the event thread: with the game that begins, or without
 * it if the engine refuses, names no stones, or is not going to reply any more, or if the user has
 * gone on with another engine or record.
 *
 * <p>The stones are on the board before the next reply is read. A change of the engines may have
 * sent the empty board behind the request, and sends another one if the board has changed by the
 * time that the engine confirms it.
 *
 * <p>The user may stop the game before that, and the engine sets up its stones all the same. The
 * board is then sent again, and until the reply has come no other stones or moves are asked of it.
 */
public final class HandicapRequest implements Runnable, Leelaz.CommandSendFailureHandler {
  /** The game that waits. Only {@link #waits()} is also called while a reply is read. */
  public interface Game {
    /** Whether the game still wants the stones. */
    boolean waits();

    /** The game was ended without this request, which is not needed any more. */
    void isOver();

    /** The stones are on the board, and in every engine in use. */
    void begins();

    /** There are no stones. {@code reason} is what the engine says, which may be nothing. */
    void ends(String reason);

    /** Another engine or record has come in the meantime, so the engine is not to blame. */
    void isOvertaken();
  }

  private final Leelaz engine;
  private final Game game;
  private final Object incarnation;
  private final long primaryGeneration;
  private final BoardHistoryNode node = Lizzie.board.getHistory().getCurrentHistoryNode();

  HandicapRequest(Leelaz engine, Game game, Object incarnation) {
    this.engine = engine;
    this.game = game;
    this.incarnation = incarnation;
    primaryGeneration = Lizzie.capturePrimaryEngineGeneration(engine);
  }

  /** Whether the engine still owes its reply, wanted or not. */
  boolean isUnanswered() {
    return engine.isCurrentLiveEngineIncarnation(incarnation);
  }

  /** Nobody is told when a process ends without a reply, so this looks for itself. */
  void watch() {
    Timer look = new Timer(100, null);
    look.addActionListener(
        event -> {
          if (!game.waits()) game.isOver();
          else if (canStillBeUsed()) return;
          else endWithoutStones("");
          look.stop();
        });
    look.start();
  }

  /** The stones belong to the empty board that they were asked for. */
  private boolean canStillBeUsed() {
    return isUnanswered() && isForThisEngineAndBoard();
  }

  private boolean isForThisEngineAndBoard() {
    return engine == Lizzie.leelaz
        && Lizzie.capturePrimaryEngineGeneration(engine) == primaryGeneration
        && Lizzie.board.getHistory().getCurrentHistoryNode() == node;
  }

  private void endWithoutStones(String reason) {
    // A switch may refuse the request or end the process before it brings the next one.
    boolean isBeingReplaced = reason.isEmpty() && isSwitching(true);
    if (isForThisEngineAndBoard() && !isBeingReplaced) game.ends(reason);
    else game.isOvertaken();
  }

  @Override
  public void run() {
    String reply = engine.rawCommandResponseLine();
    boolean accepted = reply.startsWith("=");
    boolean placed = accepted && placeIfWanted(stonesIn(Leelaz.gtpResponsePayload(reply)));
    // Before the request is over, so that no other one falls between the two.
    if (accepted && !placed) engine.holdsUnusedMove = true;
    SwingUtilities.invokeLater(() -> settle(reply, placed));
  }

  private boolean placeIfWanted(List<int[]> stones) {
    synchronized (Lizzie.board) {
      if (stones.isEmpty() || !game.waits() || !canStillBeUsed()) return false;
      // The record gets them only now, and as many as there are: the engine may name fewer.
      Lizzie.board.getHistory().getGameInfo().setHandicap(stones.size());
      place(stones);
      return true;
    }
  }

  @Override
  public void onSendFailure(RuntimeException failure) {
    SwingUtilities.invokeLater(() -> settle("", false));
  }

  private void settle(String reply, boolean placed) {
    if (engine.handicapRequest == this) engine.handicapRequest = null;
    if (placed) {
      sendTheStonesToTheSecondary(
          engine,
          () -> {
            if (game.waits() && canStillBeUsed()) game.begins();
          });
      return;
    }
    if (reply.startsWith("=")) AwaitedEngineMove.sendTheBoardAgain(engine);
    else AwaitedEngineMove.askAgainIfUnanswered();
    if (game.waits()) endWithoutStones(Leelaz.gtpResponsePayload(reply));
  }

  /** None unless each word is a point of the board, and no two are the same one. */
  private static List<int[]> stonesIn(String answer) {
    List<int[]> stones = new ArrayList<>();
    Set<Integer> points = new HashSet<>();
    for (String word : answer.trim().split("\\s+")) {
      int[] stone = Board.asCoordinates(word).orElse(null);
      if (stone == null
          || !Board.isValid(stone[0], stone[1])
          || !namesTheRowOf(stone, word)
          || !points.add(Board.getIndex(stone[0], stone[1]))) return List.of();
      stones.add(stone);
    }
    return stones;
  }

  /** The board reads a row that it does not have as a shorter number, such as D20 as D2. */
  private static boolean namesTheRowOf(int[] stone, String word) {
    return word.startsWith("(")
        || word.replaceFirst("^[A-Za-z]+0*", "").equals("" + (Board.boardHeight - stone[1]));
  }

  /** The answer to a request that was typed into the console, where no game waits for it. */
  static void takeFromConsole(Leelaz engine, String answer) {
    List<int[]> stones = stonesIn(answer);
    if (stones.isEmpty()) {
      engine.holdsUnusedMove = true;
      SwingUtilities.invokeLater(() -> AwaitedEngineMove.sendTheBoardAgain(engine));
      return;
    }
    place(stones);
    SwingUtilities.invokeLater(() -> sendTheStonesToTheSecondary(engine, () -> {}));
  }

  /** Puts the stones that the engine has named on the board. White plays next. */
  private static void place(List<int[]> stones) {
    Board board = Lizzie.board;
    board.hasStartStone = true;
    for (int[] stone : stones) {
      board.getHistory().setStone(stone, Stone.BLACK);
      board.setStartListStone(stone, true);
    }
    board.getHistory().getData().blackToPlay = false;
    Lizzie.frame.refresh();
  }

  /**
   * The secondary is not asked, as it may choose other stones. It gets those of {@code primary}, or
   * is turned off if it does not take them. A switch to it that is still at work could fail if
   * another restore came between, so this waits for its end. To be called on the event thread,
   * where {@code then} runs as well.
   */
  private static void sendTheStonesToTheSecondary(Leelaz primary, Runnable then) {
    Leelaz secondary = EngineManager.secondaryInUse();
    if (secondary == null) {
      then.run();
      return;
    }
    if (isSwitching(false)) {
      Timer later = new Timer(50, event -> sendTheStonesToTheSecondary(primary, then));
      later.setRepeats(false);
      later.start();
      return;
    }
    Object incarnation = secondary.engineIncarnationSnapshot();
    primary.beginMissedMoveRestore();
    Lizzie.board.resendMoveToSecondary(
        secondary,
        confirmed -> {
          // Seen at once as well, as the change may be over by the time of the event.
          boolean hasOrGetsIt = confirmed || isInAChange(secondary);
          SwingUtilities.invokeLater(
              () -> {
                try {
                  // First, as the secondary gets a copy of what the primary is asked next.
                  if (!hasOrGetsIt && !isInAChange(secondary)) {
                    EngineManager.turnOffSecondaryWithoutBoard(secondary, incarnation);
                  }
                } finally {
                  primary.endMissedMoveRestore(true);
                }
                then.run();
              });
        });
  }

  /** Not a refusal then: the change of either engine sends the board to it, or replaces it. */
  private static boolean isInAChange(Leelaz secondary) {
    return secondary.isHeldByAnEngineChange() || isSwitching(false);
  }

  private static boolean isSwitching(boolean main) {
    EngineManager manager = Lizzie.engineManager;
    return manager != null
        && manager.engineSwitchUiSnapshot(main).phase()
            == EngineManager.EngineSwitchUiPhase.SWITCHING;
  }
}
