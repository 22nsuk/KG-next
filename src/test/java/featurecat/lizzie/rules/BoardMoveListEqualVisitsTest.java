package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.gui.LizzieFrame;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
  @ValueSource(booleans = {false, true})
  void newResultForTheCurrentPositionUpdatesTheMoveShownNext(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, variation, secondary, 70);
      analyze(board, main, secondary, 60);
      board.getHistory().setHead(start);

      analyzeWith(start.getData(), secondary, 200, 30, "D4");
      refreshCurrentPosition();

      assertMainMove(start, secondary, 40, 10);
      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertArrayEquals(new int[] {1, 1}, info.coords);
      assertEquals(10, info.diffWinrate, 1e-9);
    }
  }

  @Test
  void newResultWithinAVariationUpdatesOnlyTheInfoOfThatVariation() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(false);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      BoardHistoryNode afterVariation = addMove(variation, 3);
      analyze(board, start, false, 50);
      analyze(board, main, false, 60);
      analyze(board, variation, false, 70);
      analyze(board, afterVariation, false, 60);
      board.getHistory().setHead(variation);
      assertEquals(10, variation.nodeInfo.diffWinrate, 1e-9);

      analyzeWith(variation.getData(), false, 200, 30, "D4");
      refreshCurrentPosition();

      // Both positions have the same side to move.
      assertEquals(-30, variation.nodeInfo.diffWinrate, 1e-9);
      assertTrue(variation.nodeInfoMain.isEmpty());
      assertMainMove(start, false, 40, -10);
    }
  }

  @Test
  void refreshingTheCurrentPositionOfAnEngineGameLeavesTheNextMove() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(false);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode current = addMove(start, 1);
      BoardHistoryNode next = addMove(current, 2);
      for (BoardHistoryNode node : List.of(start, current, next)) {
        analyzeWith(node.getData(), false, 200, 60, "D4");
      }
      board.getHistory().setHead(current);
      board.isPkBoard = true;

      refreshCurrentPosition();

      assertTrue(current.nodeInfo.isEmpty());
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
      board.updateMovelist(variation);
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

  @ParameterizedTest
  @CsvSource({
    "back, 200", "back, 300", "back within a variation, 200", "next variation, 200",
    "next, 200", "next, 300", "jump, 200", "jump, 300",
    "jump while loading, 200", "jump while loading, 300"
  })
  void movingPutsTheDisplayedLineInTheSharedInfo(String way, int variationVisits)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(true);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      BoardHistoryNode afterVariation = addMove(variation, 3);
      for (boolean secondary : List.of(false, true)) {
        analyze(board, start, secondary, 50);
        analyze(board, main, secondary, 60);
        analyze(board, variation, secondary, variationVisits, 70);
        analyze(board, afterVariation, secondary, 80);
      }
      boolean back = way.startsWith("back");
      board.getHistory().setHead(back ? variation : main);
      board.updateMovelist(back ? variation : main);
      BoardHistoryNode displayed = back ? main : variation;

      switch (way) {
        case "back" -> assertTrue(board.previousMove(false));
        case "back within a variation" -> {
          board.getHistory().setHead(afterVariation);
          board.updateMovelist(main);
          assertTrue(board.previousMove(false));
          displayed = variation;
        }
        case "next" -> {
          // The variation is updated while the first move is the one shown next.
          board.getHistory().setHead(start);
          board.updateMovelist(variation);
          displayed = main;
          assertTrue(board.nextMove(false));
        }
        case "next variation" -> {
          board.getHistory().setHead(start);
          assertTrue(board.nextVariation(1));
        }
        default -> {
          // Setup stones make the engine restore the position, so the move is a single step.
          variation.addExtraStones(4, 4, true);
          assertTrue(variation.requiresEngineSnapshot());
          board.isLoadingFile = way.endsWith("loading");
          board.moveToAnyPosition(afterVariation);
          board.isLoadingFile = false;
          assertSame(afterVariation, board.getHistory().getCurrentHistoryNode());
        }
      }

      for (NodeInfo info : List.of(start.nodeInfo, start.nodeInfo2)) {
        assertArrayEquals(displayed.getData().lastMove.orElseThrow(), info.coords);
        assertEquals(displayed == main ? 40 : 30, info.winrate, 1e-9);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void movingWithinAVariationUpdatesTheMainLineItLeaves(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode deleted = addMove(start, 1);
      BoardHistoryNode main = addMove(start, 2);
      addMove(start, 3);
      addMove(main, 4);
      BoardHistoryNode variation = addMove(main, 0);
      BoardHistoryNode afterVariation = addMove(variation, 3);
      analyze(board, start, secondary, 50);
      analyze(board, deleted, secondary, 60);
      analyze(board, main, secondary, 70);
      board.getHistory().setHead(afterVariation);
      start.deleteChild(0);

      assertTrue(board.previousMove(false));

      assertMainMove(start, secondary, 30, -20);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void movingBackToAForkUpdatesItsNewMainMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);
      analyze(board, variation, secondary, 70);
      board.getHistory().setHead(variation);
      assertMainMove(start, secondary, 40, -10);

      // As Board.moveBranchUp, without its whole-tree pass that would also update the main move.
      variation.moveUp();
      assertTrue(board.previousMove(false));

      assertSame(start, board.getHistory().getCurrentHistoryNode());
      assertMainMove(start, secondary, 30, -20);
    }
  }

  @Test
  void moveMadeWhileTheLineIsUpdatedLeavesItsOwnLine() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(true);
      BoardHistoryNode start = board.getHistory().getStart();
      AtomicReference<BoardHistoryNode> displayed = new AtomicReference<>();
      AtomicBoolean moved = new AtomicBoolean();
      // Asked for its variations just before the update writes the line it had found.
      BoardHistoryNode fork =
          new BoardHistoryNode(addMove(start, 0).getData()) {
            @Override
            public int numberOfChildren() {
              if (board.getHistory().getCurrentHistoryNode() == displayed.get()
                  && moved.compareAndSet(false, true)) {
                assertTrue(board.previousMove(false));
              }
              return super.numberOfChildren();
            }
          };
      start.variations.set(0, fork);
      start.setPreviousForChild(fork);
      BoardHistoryNode main = addMove(fork, 1);
      BoardHistoryNode variation = addMove(fork, 2);
      BoardHistoryNode afterVariation = addMove(variation, 3);
      for (boolean secondary : List.of(false, true)) {
        analyze(board, fork, secondary, 50);
        analyze(board, main, secondary, 60);
        analyze(board, variation, secondary, 70);
      }
      displayed.set(variation);
      board.getHistory().setHead(afterVariation);

      assertTrue(board.previousMove(false));

      assertTrue(moved.get());
      assertSame(fork, board.getHistory().getCurrentHistoryNode());
      for (NodeInfo info : List.of(fork.nodeInfo, fork.nodeInfo2)) {
        assertArrayEquals(new int[] {1, 1}, info.coords);
        assertEquals(40, info.winrate, 1e-9);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void movingDuringAWholeTreePassLeavesTheNewLineInTheSharedInfo(boolean back) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(true);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      for (boolean secondary : List.of(false, true)) {
        analyze(board, start, secondary, 50);
        analyze(board, main, secondary, 60);
        analyze(board, variation, secondary, 70);
      }
      board.getHistory().setHead(back ? variation : main);
      BoardHistoryNode displayed = back ? main : variation;
      // The pass reaches this last child after both moves.
      BoardHistoryNode last =
          new BoardHistoryNode(variation.getData().clone()) {
            @Override
            public int numberOfChildren() {
              board.getHistory().setHead(back ? start : variation);
              return super.numberOfChildren();
            }
          };
      start.variations.add(last);
      start.setPreviousForChild(last);

      CountDownLatch completed = new CountDownLatch(1);
      board.setMovelistAll(completed::countDown);
      assertTrue(completed.await(5, TimeUnit.SECONDS));

      for (NodeInfo info : List.of(start.nodeInfo, start.nodeInfo2)) {
        assertArrayEquals(displayed.getData().lastMove.orElseThrow(), info.coords);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anotherMoveWithTheSameValuesIsNotTakenForTheDisplayedOne(boolean secondary)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);
      board.getHistory().setHead(variation);
      analyze(board, variation, secondary, 60);

      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertArrayEquals(new int[] {2, 1}, info.coords);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void newScoreReplacesTheOldOneAtEqualVisitsAndWinrate(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);
      NodeInfo info = secondary ? start.nodeInfoMain2 : start.nodeInfoMain;
      setScore(board, main, secondary, 3);
      double lossBefore = info.scoreMeanDiff;
      assertEquals(3, info.scoreLead, 1e-9);

      // The parent's score changes only the difference.
      setScore(board, start, secondary, 2);
      board.updateMovelist(main);
      assertEquals(3, info.scoreLead, 1e-9);
      assertEquals(2, Math.abs(info.scoreMeanDiff - lossBefore), 1e-9);

      // Opposite changes for the two sides to move keep the difference.
      double difference = info.scoreMeanDiff;
      setScoreOnly(start, secondary, 1);
      setScore(board, main, secondary, 4);
      assertEquals(4, info.scoreLead, 1e-9);
      assertEquals(difference, info.scoreMeanDiff, 1e-9);
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void newCandidatesOfTheParentRejudgeAnUnanalyzedMoveAtEqualVisits(
      boolean secondary, boolean displayedFirst) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      board.getHistory().setHead(variation);
      String played = Board.convertCoordinatesToName(2, 1);
      analyzeWith(start.getData(), secondary, played);
      refresh(board);
      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      NodeInfo mainInfo = secondary ? start.nodeInfoMain2 : start.nodeInfoMain;
      assertTrue(info.isBest);
      assertEquals(1, info.percentsMatch);
      assertEquals(0, mainInfo.percentsMatch);

      analyzeWith(start.getData(), secondary, Board.convertCoordinatesToName(1, 1));
      if (displayedFirst) board.updateMovelist(variation);
      refresh(board);

      assertFalse(info.isBest);
      assertEquals(0, info.percentsMatch);
      assertTrue(mainInfo.isBest);
      assertEquals(1, mainInfo.percentsMatch);
    }
  }

  @ParameterizedTest
  @CsvSource({"200, false", "200, true", "300, false", "300, true"})
  void analyzedMainMoveJoinsTheListWhenItStopsBeingTheBestMove(
      int variationVisits, boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      board.getHistory().setHead(variation);
      analyzeWith(start.getData(), secondary, Board.convertCoordinatesToName(1, 1));
      analyze(board, main, secondary, 70);
      analyze(board, variation, secondary, variationVisits, 60);
      refresh(board);
      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      NodeInfo mainInfo = secondary ? start.nodeInfoMain2 : start.nodeInfoMain;
      // The list leaves out the best move, and its loss counts as 0.
      assertTrue(mainInfo.isBest);
      assertEquals(0, mainInfo.getWinrateDiff());

      // Only the first candidate of the parent changes, not its visits or winrate.
      analyzeWith(start.getData(), secondary, Board.convertCoordinatesToName(2, 1));
      board.updateMovelist(variation);
      refresh(board);

      assertFalse(mainInfo.isBest);
      assertFalse(mainInfo.isMatchAi);
      assertEquals(0, mainInfo.percentsMatch);
      assertArrayEquals(new int[] {1, 1}, mainInfo.coords);
      assertEquals(-20, mainInfo.getWinrateDiff(), 1e-9);
      assertTrue(info.isBest);
      assertArrayEquals(new int[] {2, 1}, info.coords);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "200, true, false", "200, true, true", "300, true, false", "300, true, true",
    "200, false, false", "200, false, true", "300, false, false", "300, false, true"
  })
  void resultForAHiddenMoveLeavesTheDisplayedVariation(
      int visits, boolean onMainLine, boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      BoardHistoryNode other = addMove(start, 3);
      BoardHistoryNode current = addMove(variation, 4);
      board.getHistory().setHead(current);
      analyzeWith(start.getData(), secondary, Board.convertCoordinatesToName(2, 1));
      analyze(board, variation, secondary, 70);
      analyze(board, main, secondary, 60);
      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertArrayEquals(new int[] {2, 1}, info.coords);

      analyze(board, onMainLine ? main : other, secondary, visits, 80);

      assertArrayEquals(new int[] {2, 1}, info.coords);
      assertEquals(30, info.winrate, 1e-9);
      assertTrue(info.isBest);
      assertEquals(1, info.percentsMatch);
      assertMainMove(start, secondary, onMainLine ? 20 : 40, onMainLine ? -30 : -10);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void resultForALaterVariationLeavesTheFirstOneShownAfterTheCurrentMove(boolean secondary)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      analyze(board, start, secondary, 50);
      analyze(board, main, secondary, 60);

      analyze(board, variation, secondary, 300, 80);

      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertArrayEquals(new int[] {1, 1}, info.coords);
      assertMainMove(start, secondary, 40, -10);
    }
  }

  @Test
  void hiddenMoveOfAnEngineGameKeepsItsLoss() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(true);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode displayed = addMove(first, 2);
      BoardHistoryNode hidden = addMove(first, 3);
      board.getHistory().setHead(displayed);
      analyze(board, start, true, 50);
      analyze(board, first, true, 60);
      analyze(board, displayed, true, 70);

      analyze(board, hidden, true, 80);

      assertEquals(-30, hidden.nodeInfo2.diffWinrate, 1e-9);
      assertArrayEquals(new int[] {2, 1}, first.nodeInfo2.coords);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void newResultTwoMovesBeforeChangesTheLossInAnEngineGame(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode move = addMove(first, 2);
      board.getHistory().setHead(move);
      analyze(board, start, secondary, 50);
      analyze(board, first, secondary, 60);
      analyze(board, move, secondary, 60);
      NodeInfo own = secondary ? move.nodeInfo2 : move.nodeInfo;
      assertEquals(-10, own.diffWinrate, 1e-9);

      // Every value that the parent's info holds is now also the one computed for this move.
      analyzeWith(start.getData(), secondary, 200, 60, "D4");
      board.updateMovelist(move);

      assertEquals(0, own.diffWinrate, 1e-9);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void moveOfAnEngineGameIsJudgedByTheCandidatesOfItsParent(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(secondary);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode move = addMove(first, 2);
      board.getHistory().setHead(move);
      NodeInfo info = secondary ? first.nodeInfo2 : first.nodeInfo;
      for (BoardHistoryNode node : List.of(start, first, move)) {
        analyzeWith(node.getData(), secondary, Board.convertCoordinatesToName(2, 1));
        board.updateMovelist(node);
      }
      assertTrue(info.isMatchAi);
      assertEquals(1, info.percentsMatch);

      analyzeWith(first.getData(), secondary, Board.convertCoordinatesToName(3, 1));
      refresh(board);

      assertArrayEquals(new int[] {2, 1}, info.coords);
      assertFalse(info.isMatchAi);
      assertEquals(0, info.percentsMatch);
    }
  }

  /** The loss is against the result two moves before, so the first choice can have one too. */
  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void firstChoiceOfAnEngineGameKeepsItsLoss(boolean secondary, boolean shownUnanalyzed)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(secondary);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode second = addMove(first, 2);
      BoardHistoryNode move = addMove(second, 3);
      board.getHistory().setHead(move);
      String played = Board.convertCoordinatesToName(3, 1);
      analyzeWith(start.getData(), secondary, 200, 60, "D4");
      analyzeWith(first.getData(), secondary, 200, 50, "D4");
      analyzeWith(second.getData(), secondary, 200, 20, played);
      for (BoardHistoryNode node : List.of(first, second)) board.updateMovelist(node);
      // A game under way shows the new move before its first result.
      if (shownUnanalyzed) board.updateMovelist(move);

      analyzeWith(move.getData(), secondary, 200, 50, "D4");
      board.updateMovelist(move);

      NodeInfo info = secondary ? second.nodeInfo2 : second.nodeInfo;
      assertTrue(info.analyzed);
      assertTrue(info.isMatchAi);
      assertEquals(40, info.getWinrateDiff(), 1e-9);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void wholeTreePassOfAnEngineGameKeepsTheDisplayedMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode displayed = addMove(first, 2);
      addMove(first, 3);
      board.getHistory().setHead(displayed);
      for (BoardHistoryNode node : List.of(start, first)) {
        analyze(board, node, secondary, 50);
      }

      refresh(board);

      NodeInfo info = secondary ? first.nodeInfo2 : first.nodeInfo;
      assertArrayEquals(new int[] {2, 1}, info.coords);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void mainMoveKeepsItsOwnInfoWhenAnalysisFollowsAnEngineGame(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode before = addMove(start, 1);
      BoardHistoryNode main = addMove(before, 2);
      board.getHistory().setHead(main);
      analyze(board, start, secondary, 50);
      analyze(board, before, secondary, 50);
      analyze(board, main, secondary, 70);
      board.isPkBoard = false;

      BoardHistoryNode variation = addMove(before, 3);
      analyzeWith(before.getData(), secondary, Board.convertCoordinatesToName(3, 1));
      board.getHistory().setHead(variation);
      analyze(board, variation, secondary, 50);
      refresh(board);

      NodeInfo info = secondary ? before.nodeInfo2 : before.nodeInfo;
      assertArrayEquals(new int[] {3, 1}, info.coords);
      assertMainMove(before, secondary, 30, -20);
      assertArrayEquals(
          new int[] {2, 1}, (secondary ? before.nodeInfoMain2 : before.nodeInfoMain).coords);

      analyze(board, main, secondary, 80);

      assertArrayEquals(new int[] {3, 1}, info.coords);
      assertMainMove(before, secondary, 20, -30);
    }
  }

  /** The engine game leaves the visits, winrate and candidates that ordinary analysis would. */
  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void analysisAfterAnEngineGameCompletesTheRecordOfAnUnchangedMove(
      boolean secondary, boolean analyzedBefore) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode before = addMove(start, 1);
      BoardHistoryNode move = addMove(before, 2);
      String played = Board.convertCoordinatesToName(2, 1);
      board.getHistory().setHead(move);
      List<BoardHistoryNode> nodes = List.of(start, before, move);
      if (analyzedBefore) {
        for (BoardHistoryNode node : nodes) analyzeWith(node.getData(), secondary, played);
        refresh(board);
        assertComplete(before, move, secondary, 1);
      }

      board.isPkBoard = true;
      for (BoardHistoryNode node : nodes) {
        if (analyzedBefore) analyzeWithSecond(node.getData(), secondary, played);
        else analyzeWith(node.getData(), secondary, played);
        board.updateMovelist(node);
      }
      board.isPkBoard = false;
      refresh(board);

      assertComplete(before, move, secondary, analyzedBefore ? 2 : 1);
    }
  }

  /** An engine game writes only the shared info of the second engine, so the main line hides this. */
  @Test
  void analysisAfterAnEngineGameCompletesTheRecordOfAnUnchangedVariation() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(true);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode before = addMove(start, 1);
      addMove(before, 2);
      BoardHistoryNode variation = addMove(before, 3);
      board.getHistory().setHead(variation);
      for (BoardHistoryNode node : List.of(start, before, variation)) {
        analyzeWith(node.getData(), true, Board.convertCoordinatesToName(3, 1));
        board.updateMovelist(node);
      }

      board.isPkBoard = false;
      refresh(board);

      assertArrayEquals(new int[] {3, 1}, before.nodeInfo2.coords);
      assertComplete(before.nodeInfo2, 1);
    }
  }

  @Test
  void replacedPayloadOfAnUnchangedMoveGetsItsCandidateNumberAgain() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.matchAiMoves = 1;
      Board board = board(false);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode move = addMove(start, 1);
      board.getHistory().setHead(move);
      for (BoardHistoryNode node : List.of(start, move)) {
        analyzeWith(node.getData(), false, Board.convertCoordinatesToName(1, 1));
      }
      BoardHistoryNode received = new BoardHistoryNode(move.getData().clone());
      refresh(board);
      assertComplete(start, move, false, 1);

      // As online synchronization does when only this move arrives again.
      move.copyAnalysisPayloadFrom(received);
      assertEquals(0, move.getData().lastMoveMatchCandidteNo);
      refresh(board);

      assertComplete(start, move, false, 1);
    }
  }

  @Test
  void mainInfoOfAnEngineGameFollowsTheSharedOne() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(false);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode move = addMove(first, 2);
      BoardHistoryNode last = addMove(move, 3);
      board.getHistory().setHead(last);
      analyze(board, start, false, 50);
      analyze(board, first, false, 60);
      analyze(board, move, false, 70);
      analyze(board, last, false, 60);
      assertEquals(-20, move.nodeInfoMain.diffWinrate, 1e-9);

      analyze(board, move, false, 80);

      assertEquals(-30, move.nodeInfo.diffWinrate, 1e-9);
      assertEquals(-30, move.nodeInfoMain.diffWinrate, 1e-9);
      assertArrayEquals(new int[] {3, 1}, move.nodeInfoMain.coords);
      assertEquals(move.nodeInfo.winrate, move.nodeInfoMain.winrate, 1e-9);
      assertTrue(move.nodeInfoMain.analyzed);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lineLeftWhileItWaitsIsNotPutBack(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      addMove(main, 3);
      for (BoardHistoryNode node : List.of(start, main, variation)) {
        analyzeWith(node.getData(), secondary, "D4");
      }
      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      Thread firstMove = new Thread(() -> board.getHistory().setHead(variation));
      synchronized (variation.getData()) {
        firstMove.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (firstMove.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
          Thread.sleep(1);
        }
        assertSame(Thread.State.BLOCKED, firstMove.getState());
        board.getHistory().setHead(main);
        assertArrayEquals(new int[] {1, 1}, info.coords);
        // From here on only the first move could write, and its line is not displayed any more.
        assertSame(Thread.State.BLOCKED, firstMove.getState());
      }
      firstMove.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(firstMove.isAlive());
      assertArrayEquals(new int[] {1, 1}, info.coords);
    }
  }

  @Test
  void hiddenMainMoveOfAnEngineGameLeavesTheDisplayedVariation() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(false);
      board.isPkBoard = true;
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode first = addMove(start, 1);
      BoardHistoryNode main = addMove(first, 2);
      BoardHistoryNode variation = addMove(first, 3);
      analyze(board, start, false, 50);
      analyze(board, first, false, 60);
      board.getHistory().setHead(variation);
      board.updateMovelist(variation);
      assertArrayEquals(new int[] {3, 1}, first.nodeInfo.coords);

      analyze(board, main, false, 80);

      assertArrayEquals(new int[] {3, 1}, first.nodeInfo.coords);
      assertArrayEquals(new int[] {2, 1}, first.nodeInfoMain.coords);
      assertEquals(-30, main.nodeInfo.diffWinrate, 1e-9);

      assertTrue(board.previousMove(false));
      assertArrayEquals(new int[] {2, 1}, first.nodeInfo.coords);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void moveMadeWhileAResultWaitsDecidesWhatIsDisplayed(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = board(secondary);
      BoardHistoryNode start = board.getHistory().getStart();
      BoardHistoryNode main = addMove(start, 1);
      BoardHistoryNode variation = addMove(start, 2);
      for (BoardHistoryNode node : List.of(start, main, variation)) {
        analyzeWith(node.getData(), secondary, "D4");
      }
      board.getHistory().setHead(variation);
      Thread result = new Thread(() -> board.updateMovelist(variation));
      synchronized (start.getData()) {
        result.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (result.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
          Thread.sleep(1);
        }
        assertSame(Thread.State.BLOCKED, result.getState());
        board.getHistory().setHead(main);
        // The waiting result holds the other payload, not this one.
        board.updateMovelist(main);
      }
      result.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(result.isAlive());

      NodeInfo info = secondary ? start.nodeInfo2 : start.nodeInfo;
      assertArrayEquals(new int[] {1, 1}, info.coords);
    }
  }

  /** What the timer of the main window does. */
  private static void refreshCurrentPosition() throws Exception {
    Method update = LizzieFrame.class.getDeclaredMethod("updateMoveList", boolean.class);
    update.setAccessible(true);
    update.invoke(RulesLayerTestHarness.allocate(LizzieFrame.class), false);
  }

  /** Everything that ordinary analysis records and an engine game does not. */
  private static void assertComplete(
      BoardHistoryNode before, BoardHistoryNode move, boolean secondary, int candidateNumber) {
    for (NodeInfo info :
        secondary
            ? List.of(before.nodeInfo2, before.nodeInfoMain2)
            : List.of(before.nodeInfo, before.nodeInfoMain)) {
      assertComplete(info, candidateNumber);
    }
    if (!secondary) assertEquals(candidateNumber, move.getData().lastMoveMatchCandidteNo);
  }

  private static void assertComplete(NodeInfo info, int candidateNumber) {
    assertTrue(info.analyzed);
    assertTrue(info.analyzedMatchValue);
    assertEquals(candidateNumber == 1, info.isBest);
    assertEquals(candidateNumber == 1 ? 1 : 0.5, info.percentsMatch, 1e-9);
  }

  static void refresh(Board board) throws Exception {
    CountDownLatch completed = new CountDownLatch(1);
    board.setMovelistAll(completed::countDown);
    assertTrue(completed.await(5, TimeUnit.SECONDS));
  }

  static Board board(boolean secondary) {
    Lizzie.config.extraMode = secondary ? ExtraMode.Double_Engine : ExtraMode.Normal;
    Board board = new Board();
    Lizzie.board = board;
    board.setHistory(
        new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
    return board;
  }

  static BoardHistoryNode addMove(BoardHistoryNode before, int x) {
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

  static void analyze(
      Board board, BoardHistoryNode node, boolean secondary, double winrate) {
    analyze(board, node, secondary, 200, winrate);
  }

  private static void analyze(
      Board board, BoardHistoryNode node, boolean secondary, int visits, double winrate) {
    analyzeWith(node.getData(), secondary, visits, winrate, "D4");
    board.updateMovelist(node);
  }

  private static void analyzeWith(BoardData data, boolean secondary, String best) {
    analyzeWith(data, secondary, 200, 50, best);
  }

  static void analyzeWith(
      BoardData data, boolean secondary, int visits, double winrate, String best) {
    publish(data, secondary, visits, List.of(candidate(best, visits, winrate)));
  }

  /** The same visits and winrate, with the move only second. */
  private static void analyzeWithSecond(BoardData data, boolean secondary, String second) {
    publish(data, secondary, 200, List.of(candidate("D4", 200, 50), candidate(second, 100, 50)));
  }

  private static MoveData candidate(String coordinate, int visits, double winrate) {
    MoveData candidate = new MoveData();
    candidate.coordinate = coordinate;
    candidate.playouts = visits;
    candidate.winrate = winrate;
    return candidate;
  }

  private static void publish(
      BoardData data, boolean secondary, int visits, List<MoveData> result) {
    // As when the user has cleared the cache before analyzing again.
    data.invalidatePrimaryAnalysis();
    data.invalidateSecondaryAnalysis();
    List<MoveData> candidates = new ArrayList<>(result);
    if (secondary) data.tryToSetBestMoves2(candidates, "test", false, visits, null);
    else data.tryToSetBestMoves(candidates, "test", false, visits, null);
  }

  private static void setScore(
      Board board, BoardHistoryNode node, boolean secondary, double score) {
    setScoreOnly(node, secondary, score);
    board.updateMovelist(node);
  }

  private static void setScoreOnly(BoardHistoryNode node, boolean secondary, double score) {
    BoardData data = node.getData();
    if (secondary) {
      data.isKataData2 = true;
      data.scoreMean2 = score;
    } else {
      data.isKataData = true;
      data.scoreMean = score;
    }
    node.getData().playoutsChanged = false;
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
