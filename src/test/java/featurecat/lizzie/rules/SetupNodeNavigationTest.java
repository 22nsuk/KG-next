package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.ProblemMoveEntry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Setup nodes take a place in the tree but no move number. */
class SetupNodeNavigationTest {
  // Nodes: 0 root, 1 setup, 2 B1, 3 W2, 4-5 setup, 6 pass 3, 7 W4, 8 setup.
  private static final String SETUP_GAME =
      "(;SZ[5];AB[ee];B[aa];W[bb];AE[aa];AB[cc]PL[B];B[];W[dd];AW[ed])";
  // Nodes: 0 root, 1 B1, 2 W2, 3 pass 3, 4 W4.
  private static final String PLAIN_GAME = "(;SZ[5];B[aa];W[bb];B[];W[dd])";

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void moveNumberSelectsWhereThatMoveWasPlayed(boolean historyOnly) throws Exception {
    // Targets -1 to 4. Past the last move, navigation runs to the end of the line.
    assertDestinations(SETUP_GAME, historyOnly, 0, 0, 2, 3, 6, 7, 8);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void gameWithoutSetupMovesOneNodePerNumber(boolean historyOnly) throws Exception {
    assertDestinations(PLAIN_GAME, historyOnly, 0, 0, 1, 2, 3, 4, 4);
  }

  private static void assertDestinations(String sgf, boolean historyOnly, int... expected)
      throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      board.setHistory(SGFParser.parseSgf(sgf, true));
      List<BoardHistoryNode> line = line(board.getHistory().getStart());
      for (int from = 0; from < line.size(); from++) {
        for (int i = 0; i < expected.length; i++) {
          int number = i - 1;
          board.getHistory().setHead(line.get(from));
          boolean moved =
              historyOnly
                  ? board.getHistory().goToMoveNumber(number, false)
                  : board.goToMoveNumber(number);
          String context = "from node " + from + " to move " + number;
          assertEquals(expected[i], line.indexOf(env.current()), context);
          assertEquals(from != expected[i], moved, context);
        }
      }
      assertEquals(4, board.getHistory().mainTrunkLength());
      for (BoardHistoryNode node : line) {
        board.getHistory().setHead(node);
        assertEquals(4, board.getHistory().currentBranchLength());
      }
    }
  }

  @Test
  void positionBeforeAMoveIncludesTheSetupItWasPlayedOn() throws Exception {
    assertPositionsBefore(SETUP_GAME, 0, 1, 2, 5, 6, 8);
  }

  @Test
  void positionBeforeAMoveWithoutSetupIsThePreviousMove() throws Exception {
    assertPositionsBefore(PLAIN_GAME, 0, 0, 1, 2, 3, 4);
  }

  private static void assertPositionsBefore(String sgf, int... expected) throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      board.setHistory(SGFParser.parseSgf(sgf, true));
      List<BoardHistoryNode> line = line(board.getHistory().getStart());
      for (int from = 0; from < line.size(); from++) {
        for (int number = 0; number < expected.length; number++) {
          String context = "from node " + from + " to before move " + number;
          board.getHistory().setHead(line.get(from));
          board.goToPositionBeforeMove(number);
          assertEquals(expected[number], line.indexOf(env.current()), context);

          board.getHistory().setHead(line.get(from));
          Lizzie.frame.jumpToProblemMove(
              new ProblemMoveEntry(true, number, "A1", 20, 0, false, 100, false, 1));
          assertEquals(expected[number], line.indexOf(env.current()), context);
        }
      }
    }
  }

  @Test
  void branchWithoutSetupLeavesForTheTrunkOnlyWhenItIsTooShort() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      board.setHistory(
          SGFParser.parseSgf("(;SZ[5];B[aa](;W[bb];B[cc];W[dd])(;W[ab];B[ee]))", true));
      BoardHistoryNode first = board.getHistory().getStart().next().orElseThrow();
      List<BoardHistoryNode> trunk = line(first.getVariation(0).orElseThrow());
      List<BoardHistoryNode> branch = line(first.getVariation(1).orElseThrow());
      for (BoardHistoryNode from : branch) {
        BoardHistoryNode[] expected = {
          board.getHistory().getStart(), first, branch.get(0), branch.get(1), trunk.get(2),
          branch.get(1)
        };
        for (int number = 0; number < expected.length; number++) {
          board.getHistory().setHead(from);
          board.goToMoveNumberBeyondBranch(number);
          assertSame(expected[number], env.current(), "move " + number);

          board.getHistory().setHead(from);
          board.goToPositionBeforeMoveBeyondBranch(number + 1);
          assertSame(expected[number], env.current(), "before move " + (number + 1));
        }
      }
    }
  }

  @Test
  void trunkLongerThanTheBranchIsChosenByMovesNotNodes() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      // The branch has more nodes than the trunk has moves, but only two moves.
      board.setHistory(
          SGFParser.parseSgf(
              "(;SZ[5];B[aa](;W[bb];AB[ee];B[cc];W[dd])(;AW[ea];AE[ea];AW[ae];W[ab];AB[be]))",
              true));
      BoardHistoryNode first = board.getHistory().getStart().next().orElseThrow();
      List<BoardHistoryNode> trunk = line(first.getVariation(0).orElseThrow());
      List<BoardHistoryNode> branch = line(first.getVariation(1).orElseThrow());
      for (BoardHistoryNode from : branch) {
        board.getHistory().setHead(from);
        assertEquals(2, board.getHistory().currentBranchLength());
        assertEquals(4, board.getHistory().mainTrunkLength());

        assertTrue(board.goToMoveNumberBeyondBranch(3));
        assertSame(trunk.get(2), env.current());

        board.getHistory().setHead(from);
        board.goToMoveNumberBeyondBranch(2);
        assertSame(branch.get(3), env.current(), "a move the branch has stays in the branch");

        board.getHistory().setHead(from);
        board.goToMoveNumberBeyondBranch(5);
        assertSame(branch.get(4), env.current(), "neither line has move 5");

        board.getHistory().setHead(from);
        assertTrue(board.goToPositionBeforeMoveBeyondBranch(4));
        assertSame(trunk.get(2), env.current());

        board.getHistory().setHead(from);
        board.goToPositionBeforeMoveBeyondBranch(2);
        assertSame(branch.get(2), env.current());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"W[ab];B[ee];W[ea];B[ae]", "W[ab]", "AW[ea];AE[ea];W[ab]"})
  void trunkMistakeOpensOnTheTrunkFromAnyBranch(String branchMoves) throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      board.setHistory(
          SGFParser.parseSgf(
              "(;SZ[5];B[aa](;W[bb];AB[dd];B[cc];W[ed])(;" + branchMoves + "))", true));
      List<BoardHistoryNode> trunk = line(board.getHistory().getStart());
      BoardHistoryNode first = trunk.get(1);
      // Nodes: 0 root, 1 B1, 2 W2, 3 setup, 4 B3, 5 W4.
      int[] expected = {0, 0, 1, 3, 4};
      for (BoardHistoryNode from : line(first.getVariation(1).orElseThrow())) {
        for (int number = 1; number < expected.length; number++) {
          board.getHistory().setHead(from);
          Lizzie.frame.jumpToProblemMove(
              new ProblemMoveEntry(true, number, "A1", 20, 0, false, 100, false, 1));
          assertSame(trunk.get(expected[number]), env.current(), "before move " + number);
        }
      }
    }
  }

  @Test
  void observedRootCountsFromItsOwnNumber() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      BoardHistoryList history = env.board().getHistory();
      BoardHistoryNode root = history.getStart();
      root.getData().moveNumber = 42;
      history.place(1, 1, Stone.BLACK);
      history.place(2, 2, Stone.WHITE);
      BoardHistoryNode last = env.current();
      history.setHead(root);
      history.place(3, 3, Stone.BLACK);
      assertEquals(43, history.currentBranchLength());
      assertEquals(44, history.mainTrunkLength());
      assertTrue(env.board().goToMoveNumberBeyondBranch(44));
      assertSame(last, env.current());
      assertTrue(env.board().goToMoveNumber(42));
      assertSame(root, env.current());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void stoneKeepsTheNumberOfTheMoveThatPutItThere(boolean restart) throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Lizzie.config.newMoveNumberInBranch = restart;
      Board board = env.board();
      // MN relabels the stones, and setup turns the first black stone white.
      String numbered = "B[cc];AE[aa]AW[aa]MN[1];W[dd];B[ee]MN[2];AB[ea]";
      for (String sgf :
          List.of(
              "(;SZ[5]AB[ae];B[aa];W[bb](;" + numbered + ")(;B[ab]))",
              "(;SZ[5]AB[ae];B[aa];W[bb](;B[ab])(;" + numbered + "))")) {
        board.setHistory(SGFParser.parseSgf(sgf, true));
        BoardHistoryNode fork = board.getHistory().getStart().childAtDepth(2);
        int index = sgf.contains("(;B[ab])(") ? 1 : 0;
        List<BoardHistoryNode> line = line(fork.getVariation(index).orElseThrow());
        board.getHistory().setHead(line.get(line.size() - 1));
        assertStone(board, 0, 4, 0, "root setup stone");
        assertStone(board, 0, 0, 0, "played stone replaced by setup");
        assertStone(board, 4, 0, 0, "setup stone after the last move");
        assertStone(board, 1, 1, 2, "move before the fork and MN");
        assertStone(board, 2, 2, 3, "first move of the line");
        assertStone(board, 3, 3, 4, "move after setup");
        assertStone(board, 4, 4, 5, "move with its own MN");
        assertEquals(0, board.moveNumberByCoord(new int[] {2, 0}));
        assertEquals(-1, board.moveNumberByXY(2, 0));
        assertEquals(0, board.moveNumberByCoord(new int[] {5, 0}));
        assertEquals(-1, board.moveNumberByXY(5, 0));

        board.goToMoveNumberBeyondBranch(board.moveNumberByCoord(new int[] {3, 3}));
        assertSame(line.get(2), env.current(), "the stone's number leads back to its move");
      }
    }
  }

  @Test
  void replayedPointAfterACaptureBelongsToTheLaterMove() throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Board board = env.board();
      board.setHistory(
          SGFParser.parseSgf("(;SZ[5];B[aa];W[ab];B[ee];W[ba];AE[ab][ba];B[aa])", true));
      board.getHistory().setHead(board.getHistory().getMainEnd());
      assertStone(board, 0, 0, 5, "black played here twice");
      assertStone(board, 4, 4, 3, "stone played between them");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void branchMoveNumberDoesNotCountSetup(boolean restart) throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Lizzie.config.newMoveNumberInBranch = restart;
      BoardHistoryList history =
          SGFParser.parseSgf(
              "(;SZ[5];B[aa](;W[bb])(;AW[ee];W[cc](;B[dd])(;AE[ee];B[];W[ab])))", true);
      BoardHistoryNode setup =
          history.getStart().next().orElseThrow().getVariation(1).orElseThrow();
      BoardHistoryNode nested = setup.next().orElseThrow().getVariation(1).orElseThrow();
      assertEquals(1, setup.moveNumberOfNode());
      assertEquals(2, nested.moveNumberOfNode());
      assertEquals(3, nested.childAtDepth(1).moveNumberOfNode());
      assertEquals(4, nested.childAtDepth(2).moveNumberOfNode());
    }
  }

  @ParameterizedTest
  @CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void deletingABranchLeavesTheCursorAtTheForkUnlessCanceled(boolean setupFirst, boolean confirm)
      throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      DeletingBoard board = RulesLayerTestHarness.allocate(DeletingBoard.class);
      board.startStonelist = new ArrayList<>();
      board.movelistwr = new ArrayList<>();
      board.confirm = confirm;
      board.setHistory(
          SGFParser.parseSgf(
              "(;SZ[5];B[aa](;W[bb];B[cc])(;" + (setupFirst ? "AW[ee]" : "W[ee]") + ";B[dd];AW[ea]))",
              true));
      Lizzie.board = board;
      BoardHistoryNode fork = board.getHistory().getStart().next().orElseThrow();
      BoardHistoryNode end = fork.getVariation(1).orElseThrow().childAtDepth(2);
      board.getHistory().setHead(end);

      board.deleteBranch();

      assertSame(confirm ? fork : end, env.current());
      assertEquals(confirm ? 1 : 2, fork.numberOfChildren());
    }
  }

  /** Answers the confirmation that deleteMove asks in a window. */
  private static final class DeletingBoard extends Board {
    private boolean confirm;

    @Override
    public void deleteMove() {
      if (confirm) deleteMoveNoHint();
    }

    @Override
    public synchronized void setMovelistAll(Runnable onComplete) {}

    @Override
    public void clearAfterMove() {}
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void promotedBranchIsMeasuredAndNavigatedByMoves(boolean restart) throws Exception {
    try (RulesLayerTestHarness env = RulesLayerTestHarness.open()) {
      Lizzie.config.newMoveNumberInBranch = restart;
      Board board = env.board();
      board.setHistory(
          SGFParser.parseSgf(
              "(;SZ[5];B[aa];W[bb](;B[ab];AE[bb];W[ed])"
                  + "(;AE[aa]AB[cc]PL[B];AW[dd];B[];W[ee]))",
              true));
      BoardHistoryNode fork = board.getHistory().getStart().childAtDepth(2);
      BoardHistoryNode last = fork.getVariation(1).orElseThrow().childAtDepth(3);
      board.getHistory().setHead(last);
      assertTrue(board.setAsMainBranch());

      assertEquals(4, board.getHistory().mainTrunkLength());
      assertEquals(4, fork.getVariation(1).orElseThrow().childAtDepth(2).moveNumberOfNode());
      board.getHistory().setHead(fork);
      assertEquals(4, board.getHistory().currentBranchLength());
      assertTrue(board.goToMoveNumber(3));
      assertSame(last.previous().orElseThrow(), env.current());
      assertTrue(board.goToMoveNumber(1));
      assertSame(fork.previous().orElseThrow(), env.current());
      assertFalse(board.goToMoveNumber(1));
    }
  }

  private static void assertStone(Board board, int x, int y, int number, String message) {
    assertEquals(number, board.moveNumberByCoord(new int[] {x, y}), message);
    assertEquals(number, board.moveNumberByXY(x, y), message);
  }

  private static List<BoardHistoryNode> line(BoardHistoryNode first) {
    List<BoardHistoryNode> nodes = new ArrayList<>();
    for (BoardHistoryNode node = first; node != null; node = node.next().orElse(null)) {
      nodes.add(node);
    }
    return nodes;
  }
}
