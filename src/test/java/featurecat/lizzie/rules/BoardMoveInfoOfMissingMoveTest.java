package featurecat.lizzie.rules;

import static featurecat.lizzie.rules.BoardMoveListEqualVisitsTest.addMove;
import static featurecat.lizzie.rules.BoardMoveListEqualVisitsTest.analyze;
import static featurecat.lizzie.rules.BoardMoveListEqualVisitsTest.analyzeWith;
import static featurecat.lizzie.rules.BoardMoveListEqualVisitsTest.board;
import static featurecat.lizzie.rules.BoardMoveListEqualVisitsTest.refresh;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A position keeps the info of its next move, which must go when that move does. Tests that start
 * an update of the whole tree end with {@code refresh}: it reads globals that closing the harness
 * removes.
 */
class BoardMoveInfoOfMissingMoveTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlineCorrectionDropsTheInfoOfTheReplacedMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode kept = addMove(start, 1);
      BoardHistoryNode replaced = addMove(kept, 2);
      analyzeLine(board, secondary, start, kept, replaced);
      BoardHistoryList corrected = record();
      addMove(addMove(corrected.getStart(), 1), 3);

      assertTrue(board.syncOnlineHistory(corrected, current -> null) >= 0);

      for (NodeInfo info : infos(kept, secondary)) {
        assertFalse(info.analyzed);
        assertTrue(info.isEmpty() || info.coords[0] == 3, "the replaced move must be gone");
      }
      // The move before the correction keeps its result.
      assertMove(start, secondary, 1, 40);
      refresh(board);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlineCorrectionDropsTheInfoOfARetractedMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode kept = addMove(start, 1);
      BoardHistoryNode retracted = addMove(kept, 2);
      analyzeLine(board, secondary, start, kept, retracted);
      board.getHistory().setHead(retracted);
      BoardHistoryList corrected = record();
      addMove(corrected.getStart(), 1);

      assertTrue(board.syncOnlineHistory(corrected, current -> null) >= 0);

      assertEmpty(kept, secondary);
      assertMove(start, secondary, 1, 40);
      refresh(board);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlineCorrectionListsTheAnalysisItBrings(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode kept = addMove(start, 1);
      analyzeLine(board, secondary, start, kept, addMove(kept, 2));
      BoardHistoryList corrected = record();
      BoardHistoryNode replacement = addMove(addMove(corrected.getStart(), 1), 3);
      analyzeWith(replacement.getData(), secondary, 200, 90, "D4");

      assertTrue(board.syncOnlineHistory(corrected, current -> null) >= 0);

      awaitMove(kept, secondary, 3, 10);
      refresh(board);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "trial, false", "trial, true", "failed move, false", "failed move, true"
  })
  void removingTheNextMoveDropsItsInfo(String way, boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode kept = addMove(start, 1);
      BoardHistoryNode removed = addMove(kept, 2);
      analyzeLine(board, secondary, start, kept, removed);
      board.getHistory().setHead(way.equals("trial") ? kept : removed);

      if (way.equals("trial")) board.beginTrial();
      else assertTrue(board.discardFailedReadBoardMove(removed).isPresent());

      assertEmpty(kept, secondary);
      assertMove(start, secondary, 1, 40);
      refresh(board);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void variationTakesThePlaceOfAFailedMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode failed = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, variation, secondary, 70);
      analyze(board, failed, secondary, 60);
      board.getHistory().setHead(failed);

      assertTrue(board.discardFailedReadBoardMove(failed).isPresent());

      awaitMove(start, secondary, 2, 30);
      refresh(board);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void replacingTheNextMoveDropsItsInfo(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      analyzeLine(board, secondary, start, addMove(start, 1));

      BoardData replacement = moveData(2);
      BoardHistoryNode.runWithoutGlobalMoveSideEffects(
          false, () -> start.addOrGoto(replacement, false, true, false));

      assertEquals(1, start.numberOfChildren());
      assertEmpty(start, secondary);
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void newLiveMoveDropsTheInfoOfTheOldOne(boolean keepsOldMove, boolean secondary)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode old = addMove(start, 1);
      analyzeLine(board, secondary, start, old);
      // A retracted move is kept as a variation only when it has something to review.
      if (!keepsOldMove) old.getData().clearAnalysisPayloadState();

      start.publishOnlineMove(moveData(2));

      assertEquals(keepsOldMove ? 2 : 1, start.numberOfChildren());
      assertTrue((secondary ? start.nodeInfoMain2 : start.nodeInfoMain).isEmpty());
      NodeInfo displayed = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertEquals(!keepsOldMove, displayed.isEmpty(), "the old move can still be on screen");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void correctionKeepsTheInfoTakenOverWithTheChangedParent(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board other = board(secondary);
      BoardHistoryNode source = other.getHistory().getStart();
      BoardHistoryNode changed = addMove(source, 3);
      analyzeLine(other, secondary, source, changed, addMove(changed, 2));
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode before = addMove(start, 1);
      addMove(before, 2);

      start.syncSubtree(source, false, false);

      assertMove(before, secondary, 2, 30);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void removingAVariationKeepsTheInfoOfTheMainMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      addMove(start, 2);
      analyzeLine(board, secondary, start, main);

      start.deleteChild(1);

      assertMove(start, secondary, 1, 40);
    }
  }

  @ParameterizedTest
  @CsvSource({"true, false", "true, true", "false, false", "false, true"})
  void reorderedVariationReplacesTheMainMoveInTheList(boolean up, boolean secondary)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode second = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, second, secondary, 70);
      analyze(board, first, secondary, 60);
      board.getHistory().setHead(up ? second : first);

      if (up) board.moveBranchUp();
      else board.moveBranchDown();

      NodeInfo info = secondary ? start.nodeInfoMain2 : start.nodeInfoMain;
      assertTrue(info.isEmpty() || info.coords[0] == 2, "the old main move must be gone");
      awaitMove(start, secondary, 2, 30);
      refresh(board);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lateUpdateOfARemovedMoveDoesNotBringItBack(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode removed = addMove(start, 1);
      analyzeLine(board, secondary, start, removed);

      start.deleteChild(0);
      // A pass over the whole tree can still hold the move.
      board.updateMovelist(removed);

      assertEmpty(start, secondary);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "pass, false", "pass, true", "placeholder, false", "placeholder, true"
  })
  void nextPassDoesNotShowTheInfoOfAVariation(String next, boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode shown = new BoardHistoryNode(next.equals("pass")
          ? BoardData.pass(start.getData().stones, Stone.BLACK, false, new Zobrist(), 1,
              new int[start.getData().stones.length], 0, 0, 50, 0)
          : start.getData().mainlinePlaceholder());
      shown.reparentAsFirstVariationOf(start);
      BoardHistoryNode variation = addMove(start, 1);
      analyze(board, start, secondary, 50);
      board.getHistory().setHead(variation);
      analyze(board, variation, secondary, 60);
      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertArrayEquals(new int[] {1, 1}, info.coords);

      // It is hidden, so a new result there leaves the displayed variation.
      analyzeWith(start.getData(), secondary, 200, 50, "D4");
      board.updateMovelist(shown);
      assertArrayEquals(new int[] {1, 1}, (secondary ? start.nodeInfo2 : start.nodeInfo).coords);

      assertTrue(board.previousMove(false));
      assertEmpty(start, secondary);

      // The variation is hidden now, so a result for it does not write there.
      board.updateMovelist(variation);
      assertEmpty(start, secondary);
      refresh(board);
      assertEmpty(start, secondary);
    }
  }

  /** In an engine game, a move keeps its own loss where other records keep the next move's info. */
  @Test
  void passInAnEngineGameKeepsTheLossOfTheLastMove() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(false);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode last = addMove(first, 2);
      board.isPkBoard = true;
      // Each engine is compared with its own result two moves earlier.
      analyze(board, start, false, 50);
      analyze(board, first, false, 60);
      analyze(board, last, false, 70);
      assertEquals(-20, last.nodeInfo.diffWinrate);
      BoardHistoryNode pass =
          new BoardHistoryNode(BoardData.pass(last.getData().stones, Stone.WHITE, true,
              new Zobrist(), 3, new int[last.getData().stones.length], 0, 0, 50, 0));
      last.variations.add(pass);
      last.setPreviousForChild(pass);

      board.updateMovelist(pass);

      assertEquals(-20, last.nodeInfo.diffWinrate);
    }
  }

  private static BoardHistoryList record() {
    return new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight));
  }

  private static BoardData moveData(int x) {
    return addMove(record().getStart(), x).getData();
  }

  private static void analyzeLine(Board board, boolean secondary, BoardHistoryNode... moves) {
    for (int i = 0; i < moves.length; i++) {
      analyze(board, moves[i], secondary, 50 + 10 * i);
    }
    for (int i = 1; i < moves.length; i++) {
      int x = moves[i].getData().lastMove.orElseThrow()[0];
      assertMove(moves[i - 1], secondary, x, 50 - 10 * i);
    }
  }

  private static List<NodeInfo> infos(BoardHistoryNode before, boolean secondary) {
    return secondary
        ? List.of(before.nodeInfo2, before.nodeInfoMain2)
        : List.of(before.nodeInfo, before.nodeInfoMain);
  }

  private static void assertEmpty(BoardHistoryNode before, boolean secondary) {
    for (NodeInfo info : infos(before, secondary)) {
      assertNull(info.coords);
      assertFalse(info.analyzed);
      assertFalse(info.analyzedMatchValue);
      assertEquals(0, info.playouts);
    }
  }

  private static void assertMove(
      BoardHistoryNode before, boolean secondary, int x, double winrate) {
    for (NodeInfo info : infos(before, secondary)) {
      assertTrue(info.analyzed);
      assertArrayEquals(new int[] {x, 1}, info.coords);
      assertEquals(winrate, info.winrate, 1e-9);
    }
  }

  /** The list is rebuilt on another thread without telling the caller. */
  private static void awaitMove(BoardHistoryNode before, boolean secondary, int x, double winrate)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    NodeInfo info;
    do {
      info = secondary ? before.nodeInfoMain2 : before.nodeInfoMain;
      if (info.analyzed && info.coords[0] == x && info.winrate == winrate) return;
      Thread.sleep(10);
    } while (System.nanoTime() < deadline);
    assertMove(before, secondary, x, winrate);
  }
}
