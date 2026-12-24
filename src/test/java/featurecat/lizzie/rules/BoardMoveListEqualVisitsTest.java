package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A new result can have the visits of the one before it, so equal visits do not mean no change. */
class BoardMoveListEqualVisitsTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void mainMoveJoinsTheListAfterAVariationWithEqualVisits(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, variation, secondary, 70);
      board.setMovelistAll2();

      analyze(board, main, secondary, 60);

      assertMainMove(start, secondary, 40, -10);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void newResultForTheMoveReplacesTheOldOneAtEqualVisits(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);
      assertMainMove(start, secondary, 40, -10);

      analyze(board, main, secondary, 80);

      assertMainMove(start, secondary, 20, -30);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void newResultForTheParentUpdatesTheDifferenceAtEqualVisits(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);

      analyze(board, start, secondary, 30);
      board.updateMovelist(main);

      assertMainMove(start, secondary, 40, 10);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 300})
  void wholeTreePassLeavesTheInfoOfTheDisplayedLine(int variationVisits) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(true);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      for (boolean secondary : List.of(false, true)) {
        analyze(board, start, secondary, 50);
        analyze(board, main, secondary, 60);
        analyze(board, variation, secondary, variationVisits, 70);
      }

      for (BoardHistoryNode displayed : List.of(main, variation)) {
        board.getHistory().setHead(displayed);
        CountDownLatch completed = new CountDownLatch(1);
        board.setMovelistAll(completed::countDown);
        assertTrue(completed.await(5, TimeUnit.SECONDS));

        for (NodeInfo info : List.of(start.nodeInfo, start.nodeInfo2)) {
          assertArrayEquals(displayed.getData().lastMove.orElseThrow(), info.coords);
          assertEquals(displayed == main ? 40 : 30, info.winrate, 1e-9);
        }
        for (NodeInfo info : List.of(start.nodeInfoMain, start.nodeInfoMain2)) {
          assertEquals(40, info.winrate, 1e-9);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 300})
  void wholeTreePassNeverPutsAHiddenVariationInTheSharedInfo(int variationVisits)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(true);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      for (boolean secondary : List.of(false, true)) {
        analyze(board, start, secondary, 50);
        analyze(board, main, secondary, 60);
        analyze(board, variation, secondary, variationVisits, 70);
      }
      board.getHistory().setHead(variation);
      NodeInfo shared = start.nodeInfo;
      NodeInfo shared2 = start.nodeInfo2;
      shared.percentsMatch = shared2.percentsMatch = -1;
      board.updateMovelist(variation);
      assertEquals(-1, shared.percentsMatch);

      CountDownLatch completed = new CountDownLatch(1);
      board.setMovelistAll(completed::countDown);
      assertTrue(completed.await(5, TimeUnit.SECONDS));
      board.setMovelistAll2();

      // Any move written there, the displayed one included, would have replaced the mark.
      assertEquals(-1, shared.percentsMatch);
      assertEquals(-1, shared2.percentsMatch);
      assertEquals(40, start.nodeInfoMain.winrate, 1e-9);
      assertEquals(40, start.nodeInfoMain2.winrate, 1e-9);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void displayedVariationJoinsTheListWhenItBecomesTheMainLine(boolean secondary)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);
      analyze(board, variation, secondary, 70);
      assertMainMove(start, secondary, 40, -10);

      start.deleteChild(0);
      board.updateMovelist(variation);

      assertMainMove(start, secondary, 30, -20);
    }
  }

  private static Board board(boolean secondary) {
    Lizzie.config.extraMode = secondary ? ExtraMode.Double_Engine : ExtraMode.Normal;
    Board board = new Board();
    Lizzie.board = board;
    board.setHistory(
        new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
    return board;
  }

  private static BoardHistoryNode addMove(BoardHistoryNode before, int x) {
    Stone[] stones = before.getData().stones.clone();
    stones[Board.getIndex(x, 1)] = Stone.BLACK;
    BoardHistoryNode move =
        new BoardHistoryNode(
            BoardData.move(
                stones, new int[] {x, 1}, Stone.BLACK, false, new Zobrist(), 1,
                new int[stones.length], 0, 0, 50, 0));
    before.variations.add(move);
    before.setPreviousForChild(move);
    return move;
  }

  private static void analyze(
      Board board, BoardHistoryNode node, boolean secondary, double winrate) {
    analyze(board, node, secondary, 200, winrate);
  }

  private static void analyze(
      Board board, BoardHistoryNode node, boolean secondary, int visits, double winrate) {
    MoveData candidate = new MoveData();
    candidate.coordinate = "D4";
    candidate.playouts = visits;
    candidate.winrate = winrate;
    BoardData data = node.getData();
    // As when the user has cleared the cache before analyzing again.
    data.invalidatePrimaryAnalysis();
    data.invalidateSecondaryAnalysis();
    List<MoveData> candidates = new ArrayList<>(List.of(candidate));
    if (secondary) data.tryToSetBestMoves2(candidates, "test", false, visits, null);
    else data.tryToSetBestMoves(candidates, "test", false, visits, null);
    board.updateMovelist(node);
  }

  private static void assertMainMove(
      BoardHistoryNode start, boolean secondary, double winrate, double diffWinrate) {
    // The problem list reads the main-line copy.
    NodeInfo info = secondary ? start.nodeInfoMain2 : start.nodeInfoMain;
    assertTrue(info.analyzed);
    assertEquals(winrate, info.winrate, 1e-9);
    assertEquals(diffWinrate, info.diffWinrate, 1e-9);
  }
}
