package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.MoveData;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BoardMovelistRefreshLifecycleTest {
  @Test
  void refreshUsesItsBoardInstanceWhenTheGlobalBoardIsUnavailable() throws Exception {
    Board previousBoard = Lizzie.board;
    TrackingBoard board = trackingBoard(singleNodeHistory());
    try {
      Lizzie.board = null;

      board.setMovelistAll();

      assertTrue(board.firstUpdate.await(2, TimeUnit.SECONDS), "instance refresh should run.");
      board.awaitWorkers();
      assertNull(board.failure.get(), "refresh must not dereference the global board.");
    } finally {
      try {
        board.close();
      } finally {
        Lizzie.board = previousBoard;
      }
    }
  }

  @Test
  void replacingHistoryCancelsAnInFlightRefreshBeforeItVisitsMoreNodes() throws Exception {
    Board previousBoard = Lizzie.board;
    TrackingBoard board = trackingBoard(twoNodeHistory());
    try {
      Lizzie.board = board;
      board.blockFirstUpdate = true;
      board.setMovelistAll();
      assertTrue(
          board.firstUpdate.await(2, TimeUnit.SECONDS), "refresh should reach its first node.");

      board.setHistory(singleNodeHistory());
      board.releaseFirstUpdate.countDown();

      assertFalse(
          board.secondUpdate.await(500, TimeUnit.MILLISECONDS),
          "the stale refresh must stop after its history is replaced.");
      assertEquals(1, board.updates.get(), "only the already-running update may finish.");
    } finally {
      try {
        board.close();
      } finally {
        Lizzie.board = previousBoard;
      }
    }
  }

  @Test
  void completionRunsOnlyAfterEveryMoveListNodeIsUpdated() throws Exception {
    Board previousBoard = Lizzie.board;
    TrackingBoard board = trackingBoard(twoNodeHistory());
    CountDownLatch completed = new CountDownLatch(1);
    try {
      Lizzie.board = board;

      board.setMovelistAll(completed::countDown);

      assertTrue(completed.await(2, TimeUnit.SECONDS), "refresh completion should be delivered.");
      assertEquals(2, board.updates.get(), "completion must observe a fully rebuilt move list.");
    } finally {
      try {
        board.close();
      } finally {
        Lizzie.board = previousBoard;
      }
    }
  }

  @Test
  void staleRefreshDoesNotDeliverItsCompletionAfterHistoryReplacement() throws Exception {
    Board previousBoard = Lizzie.board;
    TrackingBoard board = trackingBoard(twoNodeHistory());
    CountDownLatch completed = new CountDownLatch(1);
    try {
      Lizzie.board = board;
      board.blockFirstUpdate = true;
      board.setMovelistAll(completed::countDown);
      assertTrue(
          board.firstUpdate.await(2, TimeUnit.SECONDS), "refresh should reach its first node.");

      board.setHistory(singleNodeHistory());
      board.releaseFirstUpdate.countDown();

      assertFalse(
          completed.await(500, TimeUnit.MILLISECONDS),
          "a refresh for replaced history must not publish a stale completion.");
    } finally {
      try {
        board.close();
      } finally {
        Lizzie.board = previousBoard;
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void burstRequestsShareOneWorkerAndOneFollowUpWithoutDroppingCompletions(boolean concurrent)
      throws Exception {
    try (TrackingBoard board = trackingBoard(twoNodeHistory())) {
      board.blockFirstUpdate = true;
      List<Integer> completedAt = new CopyOnWriteArrayList<>();
      CountDownLatch completed = new CountDownLatch(3);
      Runnable completion =
          () -> {
            completedAt.add(board.updates.get());
            completed.countDown();
          };
      board.setMovelistAll(completion);
      assertTrue(board.firstUpdate.await(5, TimeUnit.SECONDS));
      board.setMovelistAll(completion);
      if (concurrent) {
        ExecutorService producers = Executors.newFixedThreadPool(4);
        try {
          List<Future<?>> requests = new ArrayList<>();
          for (int producer = 0; producer < 4; producer++) {
            requests.add(
                producers.submit(
                    () -> {
                      for (int request = 0; request < 250; request++) board.setMovelistAll();
                    }));
          }
          for (Future<?> request : requests) request.get(5, TimeUnit.SECONDS);
        } finally {
          producers.shutdownNow();
          assertTrue(producers.awaitTermination(5, TimeUnit.SECONDS));
        }
      } else {
        for (int request = 0; request < 1000; request++) board.setMovelistAll();
      }
      board.setMovelistAll(completion);
      board.setMovelistAll(); // A plain progress request must not erase pending completions.
      board.releaseFirstUpdate.countDown();

      assertTrue(completed.await(5, TimeUnit.SECONDS));
      board.awaitWorkers();
      assertEquals(
          List.of(3, 3, 3),
          completedAt,
          "each completion must follow the complete pass covering its request");
      assertEquals(3, board.updates.get(), "stop the superseded pass at its next node boundary");
      assertEquals(1, board.workers.size(), "a burst must not spawn one worker per request");
      assertNull(board.failure.get());
    }
  }

  @Test
  void onlineReplacementUpdatesItsOwnMovesAfterStoppingTheOldUpdate() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open();
        TrackingBoard board = trackingBoard(twoNodeHistory())) {
      Lizzie.board = board;
      board.blockFirstUpdate = true;
      board.setMovelistAll();
      assertTrue(board.firstUpdate.await(5, TimeUnit.SECONDS));

      board.replaceOnlineHistory(twoNodeHistory(), current -> true);
      board.releaseFirstUpdate.countDown();

      board.awaitWorkers();
      assertEquals(3, board.updates.get(), "one move of the old record and both of the new one");
      assertNull(board.failure.get());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void historyReplacementRetiresActiveAndWaitingCompletionsButKeepsTheNewRequest(
      boolean restoreOriginal) throws Exception {
    BoardHistoryList original = twoNodeHistory();
    try (TrackingBoard board = trackingBoard(original)) {
      Board.ClearStateSnapshot snapshot = board.captureClearState();
      board.blockFirstUpdate = true;
      AtomicInteger staleCompletions = new AtomicInteger();
      board.setMovelistAll(staleCompletions::incrementAndGet);
      assertTrue(board.firstUpdate.await(5, TimeUnit.SECONDS));
      board.setMovelistAll(staleCompletions::incrementAndGet);

      board.setHistory(singleNodeHistory());
      if (restoreOriginal) board.restoreClearState(snapshot);
      CountDownLatch completed = new CountDownLatch(1);
      board.setMovelistAll(completed::countDown);
      board.releaseFirstUpdate.countDown();

      assertTrue(completed.await(5, TimeUnit.SECONDS));
      board.awaitWorkers();
      assertEquals(0, staleCompletions.get(), "restoring the same object must not revive old work");
      assertEquals(restoreOriginal ? 3 : 2, board.updates.get());
      assertEquals(1, board.workers.size());
      assertNull(board.failure.get());
    }
  }

  @Test
  void completionCanRequestAnotherPassFromAnotherThreadWithoutHoldingQueueOrBoardLocks()
      throws Exception {
    try (TrackingBoard board = trackingBoard(twoNodeHistory())) {
      ExecutorService requester = Executors.newSingleThreadExecutor();
      CountDownLatch completed = new CountDownLatch(1);
      try {
        board.setMovelistAll(
            () -> {
              assertFalse(Thread.holdsLock(board));
              try {
                requester
                    .submit(() -> board.setMovelistAll(completed::countDown))
                    .get(5, TimeUnit.SECONDS);
              } catch (Exception failure) {
                throw new AssertionError(
                    "a completion must not hold refresh ownership locks", failure);
              }
            });
        assertTrue(completed.await(5, TimeUnit.SECONDS));
        board.awaitWorkers();
        assertEquals(4, board.updates.get());
        assertEquals(1, board.workers.size());
        assertNull(board.failure.get());
      } finally {
        requester.shutdownNow();
        assertTrue(requester.awaitTermination(5, TimeUnit.SECONDS));
      }
    }
  }

  @Test
  void failedUpdateDoesNotPublishSuccessOrLoseAnAlreadyQueuedNewHistory() throws Exception {
    try (TrackingBoard board = trackingBoard(twoNodeHistory())) {
      board.blockFirstUpdate = true;
      IllegalStateException failure = new IllegalStateException("failed metadata update");
      board.firstUpdateFailure = failure;
      AtomicInteger staleCompletions = new AtomicInteger();
      board.setMovelistAll(staleCompletions::incrementAndGet);
      assertTrue(board.firstUpdate.await(5, TimeUnit.SECONDS));
      board.setHistory(singleNodeHistory());
      CountDownLatch completed = new CountDownLatch(1);
      board.setMovelistAll(completed::countDown);
      board.releaseFirstUpdate.countDown();

      assertTrue(completed.await(5, TimeUnit.SECONDS));
      board.awaitWorkers();
      assertEquals(0, staleCompletions.get());
      assertEquals(2, board.updates.get());
      assertSame(failure, board.failure.get());
    }
  }

  @Test
  void interruptedPassDropsItsCompletionButRetainsTheWaitingRequest() throws Exception {
    try (TrackingBoard board = trackingBoard(twoNodeHistory())) {
      board.blockFirstUpdate = true;
      AtomicInteger interruptedCompletion = new AtomicInteger();
      CountDownLatch completed = new CountDownLatch(1);
      board.setMovelistAll(interruptedCompletion::incrementAndGet);
      assertTrue(board.firstUpdate.await(5, TimeUnit.SECONDS));
      board.setMovelistAll(completed::countDown);
      board.workers.get(0).interrupt();
      board.releaseFirstUpdate.countDown();

      assertTrue(completed.await(5, TimeUnit.SECONDS));
      board.awaitWorkers();
      assertEquals(0, interruptedCompletion.get());
      assertEquals(3, board.updates.get());
      assertNull(board.failure.get());
    }
  }

  @Test
  void failedCompletionDoesNotDropItsMergedPeerOrReentrantRequest() throws Exception {
    try (TrackingBoard board = trackingBoard(twoNodeHistory())) {
      board.blockFirstUpdate = true;
      board.setMovelistAll();
      assertTrue(board.firstUpdate.await(5, TimeUnit.SECONDS));
      IllegalStateException failure = new IllegalStateException("failed completion");
      CountDownLatch completed = new CountDownLatch(2);
      board.setMovelistAll(
          () -> {
            board.setMovelistAll(completed::countDown);
            throw failure;
          });
      board.setMovelistAll(completed::countDown);
      board.releaseFirstUpdate.countDown();

      assertTrue(completed.await(5, TimeUnit.SECONDS));
      board.awaitWorkers();
      assertEquals(5, board.updates.get());
      assertSame(failure, board.failure.get());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void resultArrivingDuringAnUpdateOfItsMoveStaysInTheMoveList(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = boardWithOneMove(secondary);
      HeldNode move = (HeldNode) board.getHistory().getStart().next().orElseThrow();

      board.setMovelistAll();
      assertTrue(move.gate.held.await(5, TimeUnit.SECONDS), "the worker must be updating the move");
      Thread result =
          new Thread(
              () -> {
                analyze(move.getData(), secondary, null);
                board.updateMovelist(move);
              });
      finishOrBlockThenRelease(result, move.gate);

      assertSettledMoveInfo(board, secondary);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void updateDuringAResultDoesNotKeepItsOldWinrate(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = boardWithOneMove(secondary);
      HeldNode move = (HeldNode) board.getHistory().getStart().next().orElseThrow();
      move.gate.release.countDown();
      Gate gate = new Gate();
      Thread result =
          new Thread(
              () -> {
                analyze(move.getData(), secondary, heldOwnership(gate));
                board.updateMovelist(move);
              });
      result.start();
      assertTrue(gate.held.await(5, TimeUnit.SECONDS), "the result must be half written");
      assertEquals(
          200, secondary ? move.getData().getPlayouts2() : move.getData().getPlayouts());
      assertNotEquals(60, secondary ? move.getData().winrate2 : move.getData().winrate);
      finishOrBlockThenRelease(new Thread(() -> board.updateMovelist(move)), gate);
      result.join(5000);
      assertFalse(result.isAlive());

      assertSettledMoveInfo(board, secondary);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void updateDuringAParentResultDoesNotKeepItsOldWinrate(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = boardWithOneMove(secondary);
      BoardHistoryNode before = board.getHistory().getStart();
      HeldNode move = (HeldNode) before.next().orElseThrow();
      move.gate.release.countDown();
      analyze(move.getData(), secondary, null);
      Gate gate = new Gate();
      Thread result =
          new Thread(() -> analyze(before.getData(), secondary, 400, 50, heldOwnership(gate)));
      result.start();
      assertTrue(gate.held.await(5, TimeUnit.SECONDS), "the result must be half written");
      finishOrBlockThenRelease(new Thread(() -> board.updateMovelist(move)), gate);
      result.join(5000);
      assertFalse(result.isAlive());

      assertSettledMoveInfo(board, secondary, -10);
    }
  }

  @Test
  void updateWaitingForItsMoveDoesNotHoldTheParent() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = boardWithOneMove(false);
      BoardHistoryNode before = board.getHistory().getStart();
      HeldNode move = (HeldNode) before.next().orElseThrow();
      Thread update = new Thread(() -> board.updateMovelist(move));
      Thread parentUser =
          new Thread(
              () -> {
                synchronized (before.getData()) {
                  before.getData().getPlayouts();
                }
              });

      // An engine reader holds its move here and then locks the parent.
      synchronized (move.getData()) {
        update.start();
        awaitWaitingFor(update, move.getData());
        parentUser.start();
        parentUser.join(5000);
        assertFalse(parentUser.isAlive(), "the reader could never lock the parent");
      }
      update.join(5000);
      assertFalse(update.isAlive());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void clearingTheMoveListDuringAnUpdateDoesNotLoseTheMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Board board = boardWithOneMove(secondary);

      duringAnUpdate(board, secondary, () -> board.clearNodeInfo(board.getHistory().getStart()));

      assertSettledMoveInfo(board, secondary);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlineCorrectionDuringAnUpdateDoesNotLoseTheMove(boolean secondary) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      BoardHistoryNode corrected = analyzedRecord(secondary);
      Board board = boardWithOneMove(secondary);

      duringAnUpdate(
          board,
          secondary,
          () -> board.getHistory().getStart().syncSubtree(corrected, true, false));

      assertSettledMoveInfo(board, secondary);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void updateInTheMiddleOfAnOnlineCorrectionDoesNotKeepTheOldWinrate(boolean secondary)
      throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      BoardHistoryNode corrected = analyzedRecord(secondary);
      Board board = boardWithOneMove(secondary);
      BoardHistoryNode before = board.getHistory().getStart();
      HeldNode move = (HeldNode) before.next().orElseThrow();
      move.gate.release.countDown();
      analyze(move.getData(), secondary, 200, 70, null);

      afterReplacingTheParent(corrected, () -> board.updateMovelist(move));
      before.syncSubtree(corrected, true, false);

      NodeInfo info = secondary ? before.nodeInfo2 : before.nodeInfo;
      assertEquals(30, info.winrate, 1e-9, "the update must have seen the old move");
      assertSettledMoveInfo(board, secondary);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void updateWaitsForThePayloadThatReplacedItsOwn(boolean onlyTheMove) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      BoardHistoryNode corrected = analyzedRecord(false);
      Board board = boardWithOneMove(false);
      BoardHistoryNode before = board.getHistory().getStart();
      HeldNode move = (HeldNode) before.next().orElseThrow();
      move.gate.release.countDown();
      Gate gate = new Gate();
      Thread update = new Thread(() -> board.updateMovelist(move));
      Thread result =
          new Thread(
              () -> {
                synchronized (move.getData()) {
                  gate.hold();
                }
              });
      try {
        // Hold both before the update starts, so that a wrong lock order fails instead of hanging.
        synchronized (before.getData()) {
          synchronized (move.getData()) {
            update.start();
            awaitWaitingFor(update, move.getData());
            if (onlyTheMove) {
              move.syncSubtree(corrected.next().orElseThrow(), true, false);
            } else {
              before.syncSubtree(corrected, true, false);
            }
            result.start();
            assertTrue(gate.held.await(5, TimeUnit.SECONDS));
          }
        }
        awaitWaitingFor(update, move.getData());
      } finally {
        gate.release.countDown();
      }
      update.join(5000);
      assertFalse(update.isAlive());

      assertSettledMoveInfo(board, false);
    }
  }

  @Test
  void updateWaitsForThePayloadThatReplacedOnlyTheParent() throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      BoardHistoryNode corrected = analyzedRecord(false);
      Board board = boardWithOneMove(false);
      BoardHistoryNode before = board.getHistory().getStart();
      HeldNode move = (HeldNode) before.next().orElseThrow();
      move.gate.release.countDown();
      Gate middle = new Gate();
      afterReplacingTheParent(corrected, middle::hold);
      Gate gate = new Gate();
      Thread update = new Thread(() -> board.updateMovelist(move));
      Thread correction = new Thread(() -> before.syncSubtree(corrected, true, false));
      Thread result =
          new Thread(
              () -> {
                synchronized (before.getData()) {
                  gate.hold();
                }
              });
      try {
        synchronized (move.getData()) {
          update.start();
          awaitWaitingFor(update, move.getData());
          correction.start();
          assertTrue(middle.held.await(5, TimeUnit.SECONDS), "the parent must be replaced");
          result.start();
          assertTrue(gate.held.await(5, TimeUnit.SECONDS));
        }
        awaitWaitingFor(update, before.getData());
      } finally {
        gate.release.countDown();
        middle.release.countDown();
      }
      for (Thread thread : List.of(update, correction)) {
        thread.join(5000);
        assertFalse(thread.isAlive());
      }

      assertSettledMoveInfo(board, false);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"node", "following nodes"})
  void clearingAnalysisLocksThePayloadWhoseMoveInfoItReplaces(String scope) throws Exception {
    try (RulesLayerTestHarness harness = RulesLayerTestHarness.open()) {
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Board board = new Board();
      Lizzie.board = board;
      BoardData data = BoardData.empty(Board.boardWidth, Board.boardHeight);
      LockCheckingNode node = new LockCheckingNode(data);
      for (boolean secondary : List.of(false, true)) {
        analyze(data, secondary, null);
        NodeInfo old = secondary ? node.nodeInfo2 : node.nodeInfo;

        if (scope.equals("node")) {
          if (secondary) board.clearbestmovesInfomation2(node);
          else board.clearBestMovesInfomation(node);
        } else {
          if (secondary) board.clearBestMovesInfomationAfter2(node);
          else board.clearBestMovesInfomationAfter(node);
        }

        assertNotSame(old, secondary ? node.nodeInfo2 : node.nodeInfo);
        assertTrue(node.lockedAtLastRead, "an update could run between the two steps");
      }
    }
  }

  /** Runs the change while an update has marked the move analyzed but not stored its visits. */
  private static void duringAnUpdate(Board board, boolean secondary, Runnable change)
      throws Exception {
    HeldNode move = (HeldNode) board.getHistory().getStart().next().orElseThrow();
    analyze(move.getData(), secondary, null);
    // The score loss is read from the node after the analyzed mark and before the visits.
    if (secondary) move.getData().isKataData2 = true;
    else move.getData().isKataData = true;
    move.holdsHalfWrittenInfo = true;
    Thread update = new Thread(() -> board.updateMovelist(move));
    update.start();
    assertTrue(move.gate.held.await(5, TimeUnit.SECONDS), "the update must be half done");
    finishOrBlockThenRelease(new Thread(change), move.gate);
    update.join(5000);
    assertFalse(update.isAlive());
  }

  /** Runs the change when a correction has replaced the parent's payload, but not the move's. */
  private static void afterReplacingTheParent(BoardHistoryNode corrected, Runnable change) {
    corrected.variations =
        new ArrayList<>(corrected.variations) {
          @Override
          public BoardHistoryNode get(int index) {
            change.run();
            return super.get(index);
          }
        };
  }

  private static BoardHistoryNode analyzedRecord(boolean secondary) {
    BoardHistoryNode start = boardWithOneMove(secondary).getHistory().getStart();
    analyze(start.next().orElseThrow().getData(), secondary, null);
    // As after a load; otherwise the pending mark alone would repair the list.
    start.getData().playoutsChanged = false;
    return start;
  }

  private static void awaitWaitingFor(Thread thread, Object monitor) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
      assertTrue(info != null, "the thread must wait instead of finishing");
      LockInfo lock = info.getLockInfo();
      if (info.getThreadState() == Thread.State.BLOCKED
          && lock != null
          && lock.getIdentityHashCode() == System.identityHashCode(monitor)) return;
      assertTrue(System.nanoTime() < deadline, "the thread must wait for the held payload");
      Thread.sleep(1);
    }
  }

  /** Read after the visits are stored and before the winrate is. */
  private static List<Double> heldOwnership(Gate gate) {
    return new AbstractList<>() {
      @Override
      public Double get(int index) {
        return 0.0;
      }

      @Override
      public int size() {
        gate.hold();
        return 1;
      }
    };
  }

  private static Board boardWithOneMove(boolean secondary) {
    Lizzie.config.extraMode = secondary ? ExtraMode.Double_Engine : ExtraMode.Normal;
    Board board = new Board();
    Lizzie.board = board;
    board.setHistory(singleNodeHistory());
    BoardHistoryNode before = board.getHistory().getStart();
    Stone[] stones = before.getData().stones.clone();
    stones[Board.getIndex(1, 1)] = Stone.BLACK;
    HeldNode move =
        new HeldNode(
            BoardData.move(
                stones, new int[] {1, 1}, Stone.BLACK, false, new Zobrist(), 1,
                new int[stones.length], 0, 0, 50, 0));
    before.variations.add(move);
    before.setPreviousForChild(move);
    analyze(before.getData(), secondary, null);
    return board;
  }

  private static void analyze(BoardData data, boolean secondary, List<Double> ownership) {
    analyze(data, secondary, 200, 60, ownership);
  }

  private static void analyze(
      BoardData data, boolean secondary, int visits, double winrate, List<Double> ownership) {
    MoveData candidate = new MoveData();
    candidate.coordinate = "B2";
    candidate.playouts = visits;
    candidate.winrate = winrate;
    List<MoveData> candidates = new ArrayList<>(List.of(candidate));
    if (secondary) data.tryToSetBestMoves2(candidates, "test", false, visits, ownership);
    else data.tryToSetBestMoves(candidates, "test", false, visits, ownership);
  }

  /** Without a shared monitor the thread finishes against the held one; with it, it waits. */
  private static void finishOrBlockThenRelease(Thread thread, Gate gate) throws Exception {
    try {
      thread.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED) {
        assertTrue(System.nanoTime() < deadline, "the thread must finish or wait for the held one");
        Thread.sleep(1);
      }
    } finally {
      gate.release.countDown();
    }
    thread.join(5000);
    assertFalse(thread.isAlive());
  }

  private static void assertSettledMoveInfo(Board board, boolean secondary) throws Exception {
    assertSettledMoveInfo(board, secondary, -20);
  }

  private static void assertSettledMoveInfo(Board board, boolean secondary, double diffWinrate)
      throws Exception {
    CountDownLatch completed = new CountDownLatch(1);
    board.setMovelistAll(completed::countDown);
    assertTrue(completed.await(5, TimeUnit.SECONDS));
    BoardHistoryNode before = board.getHistory().getStart();
    // The problem list reads the main-line copy.
    for (NodeInfo info :
        secondary
            ? List.of(before.nodeInfo2, before.nodeInfoMain2)
            : List.of(before.nodeInfo, before.nodeInfoMain)) {
      assertTrue(info.analyzed);
      assertEquals(200, info.playouts);
      assertEquals(40, info.winrate, 1e-9);
      assertEquals(diffWinrate, info.diffWinrate, 1e-9);
    }
  }

  private static final class Gate {
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    private void hold() {
      held.countDown();
      try {
        assertTrue(release.await(10, TimeUnit.SECONDS), "test must release the held thread");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Stops the refresh worker between its writes to nodeInfo and to the main-line copy, or any update
   * within its writes to nodeInfo.
   */
  private static final class HeldNode extends BoardHistoryNode {
    private final Gate gate = new Gate();
    private volatile boolean holdsHalfWrittenInfo;

    private HeldNode(BoardData data) {
      super(data);
    }

    @Override
    public boolean isMainTrunk() {
      if (Thread.currentThread().getName().equals("lizzie-movelist-refresh")) gate.hold();
      return super.isMainTrunk();
    }

    @Override
    public BoardData getData() {
      if (holdsHalfWrittenInfo) {
        BoardHistoryNode before = previous().orElseThrow();
        if (isHalfWritten(before.nodeInfo) || isHalfWritten(before.nodeInfo2)) gate.hold();
      }
      return super.getData();
    }

    private static boolean isHalfWritten(NodeInfo info) {
      return info.analyzed && info.playouts == 0;
    }
  }

  /** Clearing last reads the payload to clear it, just before it replaces the move info. */
  private static final class LockCheckingNode extends BoardHistoryNode {
    private boolean lockedAtLastRead;

    private LockCheckingNode(BoardData data) {
      super(data);
    }

    @Override
    public BoardData getData() {
      BoardData data = super.getData();
      lockedAtLastRead = Thread.holdsLock(data);
      return data;
    }
  }

  private static TrackingBoard trackingBoard(BoardHistoryList history) throws Exception {
    TrackingBoard board = allocate(TrackingBoard.class);
    board.updates = new AtomicInteger();
    board.firstUpdate = new CountDownLatch(1);
    board.secondUpdate = new CountDownLatch(1);
    board.releaseFirstUpdate = new CountDownLatch(1);
    board.workers = new CopyOnWriteArrayList<>();
    board.failure = new AtomicReference<>();
    board.setHistory(history);
    return board;
  }

  private static BoardHistoryList singleNodeHistory() {
    return new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight));
  }

  private static BoardHistoryList twoNodeHistory() {
    BoardHistoryList history = singleNodeHistory();
    history.add(BoardData.empty(Board.boardWidth, Board.boardHeight));
    return history;
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    return (T) UnsafeHolder.UNSAFE.allocateInstance(type);
  }

  private static final class TrackingBoard extends Board implements AutoCloseable {
    private AtomicInteger updates;
    private CountDownLatch firstUpdate;
    private CountDownLatch secondUpdate;
    private CountDownLatch releaseFirstUpdate;
    private volatile boolean blockFirstUpdate;
    private RuntimeException firstUpdateFailure;
    private List<Thread> workers;
    private AtomicReference<Throwable> failure;

    private TrackingBoard() {
      super();
    }

    @Override
    public void updateMovelist(BoardHistoryNode node) {
      Thread worker = Thread.currentThread();
      if (!workers.contains(worker)) {
        worker.setUncaughtExceptionHandler((thread, error) -> failure.compareAndSet(null, error));
        workers.add(worker);
      }
      int update = updates.incrementAndGet();
      if (update == 1) {
        firstUpdate.countDown();
        if (blockFirstUpdate) {
          try {
            assertTrue(
                releaseFirstUpdate.await(5, TimeUnit.SECONDS), "test must release the worker");
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
          }
        }
        if (firstUpdateFailure != null) throw firstUpdateFailure;
      } else {
        secondUpdate.countDown();
      }
    }

    private void awaitWorkers() throws InterruptedException {
      for (int index = 0; index < workers.size(); index++) {
        Thread worker = workers.get(index);
        worker.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(worker.isAlive(), "owned refresh worker must settle before fixture teardown");
      }
    }

    @Override
    public void close() throws InterruptedException {
      releaseFirstUpdate.countDown();
      awaitWorkers();
    }
  }

  private static final class UnsafeHolder {
    private static final sun.misc.Unsafe UNSAFE = loadUnsafe();

    private static sun.misc.Unsafe loadUnsafe() {
      try {
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (sun.misc.Unsafe) field.get(null);
      } catch (ReflectiveOperationException ex) {
        throw new IllegalStateException("Failed to access Unsafe", ex);
      }
    }
  }
}
