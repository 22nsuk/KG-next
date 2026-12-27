package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.BoardRenderer;
import featurecat.lizzie.gui.BottomToolbar;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.RightClickMenu2;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PositionConfirmedRollbackTest {
  private static final int BOARD_SIZE = 19;
  private static final long OBSERVATION_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(2);

  @Test
  void acceptedRollbackDelayedResumeStartsOnceWithoutReplayingTheBoard() throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.config.autoQuickAnalyzeOnLoad = true;
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.acceptEmptySnapshot();
      assertNotNull(harness.frame.scheduledResume);
      harness.frame.scheduledResume.run();
      awaitRawCommand(transport, "kata-analyze", 1);
      java.util.concurrent.CountDownLatch drained = new java.util.concurrent.CountDownLatch(1);
      harness.engine.sendCommandWithResponseForTest("name", drained::countDown);
      assertTrue(drained.await(2, TimeUnit.SECONDS));
      assertEquals(2, payloadCount(transport, "kata-analyze"), transport.commands().toString());
      assertEquals(0, payloadCount(transport, "clear_board"), transport.commands().toString());
      assertEquals(0, payloadCount(transport, "loadsgf"));
      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertSame(harness.p1, harness.p0.next().orElseThrow());
    }
  }

  @org.junit.jupiter.api.RepeatedTest(10)
  void rejectedOrdinaryPredecessorCannotBeForgottenBySyncRollback() throws Exception {
    try (Harness harness = Harness.open();
        ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.installAsync(
              harness.engine,
              command ->
                  // Defer undo's ACK so flush() cannot reenter response routing concurrently
                  // with the predecessor rejection delivered by this test thread.
                  command.equals("play W D4") || command.equals("undo")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success())) {
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.engine.parseAnalysisLineForTest(info(12_000, 0.615));
      harness.board.getHistory().place(3, 15, Stone.WHITE, false);
      harness.engine.playMoveNoPonder(Stone.WHITE, "D4");
      String predecessor = awaitRawCommand(transport, "play W D4", 0);
      harness.acceptSnapshot(harness.p1);
      harness.frame.scheduledResume.run();
      transport.respond(
          "?" + predecessor.substring(0, predecessor.indexOf(' ')) + " rejected play");
      long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
      while (harness.engine.isLoaded
          && payloadCount(transport, "kata-analyze") == 1
          && System.nanoTime() < deadline) Thread.sleep(5L);
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(1, payloadCount(transport, "kata-analyze"), transport.commands().toString());
      assertFalse(harness.engine.isLoaded);
      assertSame(harness.p1, harness.board.getHistory().getCurrentHistoryNode());
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertAnalysis(harness.p1.getData(), 12_000, 61.5);
    }
  }

  @Test
  void multiStepRollbackAndForwardResumeOnlyFinalExistingNode() throws Exception {
    try (Harness harness = Harness.open()) {
      BoardHistoryList history = harness.board.getHistory();
      history.place(3, 15, Stone.WHITE, false);
      BoardHistoryNode p2 = history.getCurrentHistoryNode();
      history.place(2, 6, Stone.BLACK, false);
      BoardHistoryNode p3 = history.getCurrentHistoryNode();
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      harness.engine.playMoveNoPonder(Stone.WHITE, "D4");
      harness.engine.playMoveNoPonder(Stone.BLACK, "C13");
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.acceptEmptySnapshot();
      awaitRawCommand(transport, "name", 0);
      assertEquals(1, payloadCount(transport, "kata-analyze"));
      harness.frame.scheduledResume.run();
      awaitRawCommand(transport, "kata-analyze", 1);
      assertEquals(3, payloadCount(transport, "undo"));
      assertEquals(0, payloadCount(transport, "clear_board"));
      assertSame(harness.p0, history.getCurrentHistoryNode());
      harness.acceptSnapshot(p2);
      harness.frame.scheduledResume.run();
      awaitRawCommand(transport, "kata-analyze", 2);
      assertEquals(3, payloadCount(transport, "kata-analyze"), transport.commands().toString());
      assertEquals(0, payloadCount(transport, "clear_board"));
      assertSame(p2, history.getCurrentHistoryNode());
      assertSame(p3, history.getMainEnd());
      assertSame(harness.p1, harness.p0.next().orElseThrow());
      assertSame(p2, harness.p1.next().orElseThrow());
      assertSame(p3, p2.next().orElseThrow());
      List<String> beforeRepeatedFrame = transport.commands();
      harness.acceptSnapshot(p2);
      harness.frame.scheduledResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(beforeRepeatedFrame, transport.commands());
    }
  }

  @Test
  void acceptedRootRecoveryWaitsForFinalPassAndDoesNotRestoreTwice() throws Exception {
    assertAcceptedFullRestore(false);
  }

  @Test
  void acceptedStaticRecoveryWaitsForFinalPassAndDoesNotRestoreTwice() throws Exception {
    assertAcceptedFullRestore(true);
  }

  private void assertAcceptedFullRestore(boolean exact) throws Exception {
    try (Harness harness = Harness.open()) {
      RestoreHistory restored = exact ? exactRestoreHistory() : rootRestoreHistory(BOARD_SIZE);
      restored.history.place(10, 10, Stone.BLACK, false);
      BoardHistoryNode successor = restored.history.getCurrentHistoryNode();
      restored.history.setHead(restored.target);
      harness.board.setHistory(restored.history);
      setField(harness.readBoard, "awaitingFirstSyncFrame", true);
      harness.engine.commandLists.add("loadsgf");
      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      harness.acceptSnapshot(restored.target);
      String lastPass = awaitRawCommand(transport, "play W pass", 0);
      assertNotNull(harness.frame.scheduledResume);
      harness.frame.scheduledResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(0, payloadCount(transport, "kata-analyze"));
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertNoAnalysis(restored.target.getData());
      acknowledge(harness.engine, lastPass);
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
      assertAnalysis(restored.target.getData(), 4_875, 96.937);
      assertEquals(1, payloadCount(transport, "kata-analyze"));
      assertEquals(1, payloadCount(transport, "clear_board"));
      assertEquals(exact ? 1 : 0, payloadCount(transport, "loadsgf"));
      assertPosition(enginePosition, restored.target.getData(), BOARD_SIZE, BOARD_SIZE);
      assertSame(restored.target, restored.history.getCurrentHistoryNode());
      assertSame(successor, restored.history.getMainEnd());
      assertTrue(restored.target.getData().blackToPlay);
    }
  }

  @Test
  void pausedSyncKeepsAcceptedHistoryWithoutStartingAnalysis() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.userAnalysisPaused = true;
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.acceptEmptySnapshot();
      awaitRawCommand(transport, "name", 0);
      harness.frame.scheduledResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertEquals(0, payloadCount(transport, "kata-analyze"));
      assertTrue(harness.frame.isUserAnalysisPaused());
    }
  }

  @Test
  void syncWithoutEngineStillNavigatesToTheExistingNode() throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.setPrimaryEngine(null);
      EngineManager.isEmpty = true;
      harness.acceptEmptySnapshot();
      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertSame(harness.p1, harness.board.getHistory().getMainEnd());
      assertTrue(harness.transport.commands().isEmpty());
    }
  }

  @Test
  void supersedingPendingRollbackRestoresNewTargetAndRejectsOldCallbacks() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.board.getHistory().place(3, 15, Stone.WHITE, false);
      BoardHistoryNode p2 = harness.board.getHistory().getCurrentHistoryNode();
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("undo")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.acceptEmptySnapshot();
      String oldUndo = awaitRawCommand(transport, "undo", 0);
      Runnable oldResume = harness.frame.scheduledResume;
      harness.acceptSnapshot(harness.p1);
      Runnable currentResume = harness.frame.scheduledResume;
      oldResume.run();
      currentResume.run();
      acknowledge(harness.engine, oldUndo);
      String secondUndo = awaitRawCommand(transport, "undo", 1);
      acknowledge(harness.engine, secondUndo);
      awaitRawCommand(transport, "kata-analyze", 0);
      acknowledge(harness.engine, oldUndo);
      oldResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(1, payloadCount(transport, "kata-analyze"), transport.commands().toString());
      assertEquals(1, payloadCount(transport, "clear_board"));
      assertSame(harness.p1, harness.board.getHistory().getCurrentHistoryNode());
      assertSame(p2, harness.board.getHistory().getMainEnd());
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
      assertAnalysis(harness.p1.getData(), 4_875, 96.937);
      assertNoAnalysis(harness.p0.getData());
    }
  }

  @Test
  void forcedSnapshotRebuildLoadsAndAnalyzesOnlyOnce() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.engine.commandLists.add("loadsgf");
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.readBoard.parseLine("forceRebuild");
      harness.acceptSnapshot(harness.p1);
      harness.frame.scheduledResume.run();
      awaitRawCommand(transport, "kata-analyze", 1);
      assertEquals(2, payloadCount(transport, "kata-analyze"));
      assertEquals(1, payloadCount(transport, "clear_board"), transport.commands().toString());
      assertEquals(1, payloadCount(transport, "loadsgf"));
      BoardData target = harness.board.getHistory().getData();
      assertTrue(target.isSnapshotNode());
      assertArrayEquals(harness.p1.getData().stones, target.stones);
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
      assertAnalysis(target, 4_875, 96.937);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void acceptedCaptureResumesOnlyAfterItsFinalMove(boolean autoPlay) throws Exception {
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.boardRenderer = allocate(SilentBoardRenderer.class);
      harness.setAutoPlay(autoPlay);
      harness.engine.requireResponseBeforeSend = false;
      Stone[] before = emptyStones(BOARD_SIZE, BOARD_SIZE);
      before[Board.getIndex(0, 1)] = Stone.BLACK;
      before[Board.getIndex(1, 0)] = Stone.BLACK;
      before[Board.getIndex(2, 1)] = Stone.BLACK;
      before[Board.getIndex(1, 1)] = Stone.WHITE;
      BoardData setup =
          BoardData.snapshot(
              before,
              java.util.Optional.empty(),
              Stone.EMPTY,
              true,
              zobrist(before, BOARD_SIZE, BOARD_SIZE),
              0,
              new int[before.length],
              0,
              0,
              50,
              0);
      BoardHistoryList history = new BoardHistoryList(setup);
      harness.board.setHistory(history);
      Stone[] after = before.clone();
      after[Board.getIndex(1, 1)] = Stone.EMPTY;
      after[Board.getIndex(1, 2)] = Stone.BLACK;
      BoardData expected =
          BoardData.move(
              after,
              new int[] {1, 2},
              Stone.BLACK,
              false,
              zobrist(after, BOARD_SIZE, BOARD_SIZE),
              1,
              new int[after.length],
              1,
              0,
              50,
              0);
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command -> command.startsWith("play ")
                  ? null
                  : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.acceptSnapshot(new BoardHistoryNode(expected));
      String move = awaitRawCommand(transport, "play B B17", 0);
      harness.frame.scheduledResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(1, payloadCount(transport, "kata-analyze"));
      acknowledge(harness.engine, move);
      awaitRawCommand(transport, "kata-analyze", 1);
      assertEquals(List.of("play B B17"), commandsWithPrefix(transport, "play "));
      assertEquals(2, payloadCount(transport, "kata-analyze"));
      assertEquals(0, payloadCount(transport, "clear_board"));
      assertEquals(0, payloadCount(transport, "loadsgf"));
      BoardData actual = history.getData();
      assertTrue(actual.isMoveNode());
      assertArrayEquals(after, actual.stones);
      assertEquals(1, actual.blackCaptures);
      assertFalse(actual.blackToPlay);
      harness.engine.parseAnalysisLineForTest(info(1_234, 0.6));
      assertAnalysis(actual, 1_234, 60);
      List<String> beforeRepeatedFrame = transport.commands();
      harness.acceptSnapshot(history.getCurrentHistoryNode());
      harness.frame.scheduledResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(beforeRepeatedFrame, transport.commands());
    } finally {
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void rejectedUndoCannotResumeEvenAfterTheFinalFenceSucceeds() throws Exception {
    assertFailedSyncDoesNotResume("error");
  }

  @Test
  void failedUndoWriteCannotResumeAnalysis() throws Exception {
    assertFailedSyncDoesNotResume("write");
  }

  @org.junit.jupiter.api.RepeatedTest(10)
  void timedOutUndoCannotBeRevivedByLateAckOrDelayedResume() throws Exception {
    assertFailedSyncDoesNotResume("timeout");
  }

  private void assertFailedSyncDoesNotResume(String failure) throws Exception {
    try (Harness harness = Harness.open()) {
      harness.engine.requireResponseBeforeSend = false;
      ((PublicationControlledLeelaz) harness.engine).responseTimeoutMillis = 50;
      try (ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.installAsync(
              harness.engine,
              command -> {
                if (command.equals("undo")) {
                  if (failure.equals("write"))
                    throw new java.io.IOException("controlled undo write failure");
                  if (failure.equals("error"))
                    return ExactSnapshotRestoreProtocolFixture.Response.error("illegal undo");
                  return null;
                }
                return ExactSnapshotRestoreProtocolFixture.Response.success();
              })) {
        harness.acceptEmptySnapshot();
        String undo = awaitRawCommand(transport, "undo", 0);
        harness.frame.scheduledResume.run();
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (harness.engine.isLoaded && System.nanoTime() < deadline) Thread.sleep(5L);
        assertFalse(harness.engine.isLoaded, "failed sync must retire its unavailable engine target");
        transport.respond("=" + undo.substring(0, undo.indexOf(' ')));
        transport.awaitResponses();
        harness.frame.scheduledResume.run();
        transport.awaitResponses();
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        assertEquals(0, payloadCount(transport, "kata-analyze"));
        harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
        assertNoAnalysis(harness.p0.getData());
        assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
        assertSame(harness.p1, harness.board.getHistory().getMainEnd());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void replacingEngineWhileSyncIsPendingCannotResumeTheReplacement(boolean autoPlay)
      throws Exception {
    assertReplacedSyncDoesNotResume(true, autoPlay);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void overwritingHistoryWhileSyncIsPendingCannotResumeTheReplacementHistory(boolean autoPlay)
      throws Exception {
    assertReplacedSyncDoesNotResume(false, autoPlay);
  }

  private void assertReplacedSyncDoesNotResume(boolean replaceEngine, boolean autoPlay)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.setAutoPlay(autoPlay);
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("undo")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.acceptEmptySnapshot();
      String undo = awaitRawCommand(transport, "undo", 0);
      Runnable oldResume = harness.frame.scheduledResume;
      Leelaz replacement = new Leelaz("");
      replacement.started = true;
      replacement.isLoaded = true;
      replacement.isKatago = true;
      ExactSnapshotRestoreProtocolFixture.Transport replacementTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              replacement, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      try {
        if (replaceEngine) Lizzie.setPrimaryEngine(replacement);
        else
          harness.board.setHistory(new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE)));
        oldResume.run();
        acknowledge(harness.engine, undo);
        awaitRawCommand(transport, "name", 0);
        oldResume.run();
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        assertEquals(0, payloadCount(transport, "kata-analyze"));
        assertTrue(replacementTransport.commands().isEmpty());
        harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
        assertNoAnalysis(harness.board.getHistory().getData());
      } finally {
        replacement.started = false;
        replacement.isLoaded = false;
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void disablingReadBoardAnalysisBeforeConfirmationKeepsAcceptedPositionWithoutResume(boolean autoPlay)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.setAutoPlay(autoPlay);
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("undo")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.acceptEmptySnapshot();
      String undo = awaitRawCommand(transport, "undo", 0);
      Lizzie.config.readBoardPonder = false;
      harness.frame.scheduledResume.run();
      acknowledge(harness.engine, undo);
      awaitRawCommand(transport, "name", 0);
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertEquals(0, payloadCount(transport, "kata-analyze"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"stopAutoPlay", "noboth"})
  void stoppedAutoPlayCannotBeRevivedByOldConfirmationAfterReenable(String stop) throws Exception {
    try (Harness harness = Harness.open()) {
      harness.setAutoPlay(true);
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command -> command.equals("undo")
                  ? null
                  : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.acceptEmptySnapshot();
      String undo = awaitRawCommand(transport, "undo", 0);
      Runnable oldResume = harness.frame.scheduledResume;
      harness.readBoard.parseLine(stop);
      harness.setAutoPlay(true);
      oldResume.run();
      acknowledge(harness.engine, undo);
      awaitRawCommand(transport, "name", 0);
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      oldResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(0, payloadCount(transport, "kata-analyze"));
      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void userPauseRetiresOldSyncResumeEvenAfterExplicitContinue(boolean autoPlay) throws Exception {
    try (Harness harness = Harness.open()) {
      harness.setAutoPlay(autoPlay);
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("undo")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.acceptEmptySnapshot();
      String undo = awaitRawCommand(transport, "undo", 0);
      Runnable oldResume = harness.frame.scheduledResume;
      Method pause =
          LizzieFrame.class.getDeclaredMethod("recordUserAnalysisPause", BoardHistoryNode.class);
      pause.setAccessible(true);
      harness.engine.pauseForAnalysisControl(
          () -> {
            try {
              pause.invoke(harness.frame, harness.p0);
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError(failure);
            }
          });
      acknowledge(harness.engine, undo);
      awaitRawCommand(transport, "name", 0);
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      oldResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      java.util.concurrent.CountDownLatch drained = new java.util.concurrent.CountDownLatch(1);
      harness.engine.sendCommandWithResponseForTest("name", drained::countDown);
      assertTrue(drained.await(2, TimeUnit.SECONDS));
      assertEquals(1, payloadCount(transport, "kata-analyze"));
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
      assertAnalysis(harness.p0.getData(), 4_875, 96.937);
    }
  }

  @Test
  void localNavigationWhileSyncIsPendingKeepsOnlyTheManualResume() throws Exception {
    try (Harness harness = Harness.open()) {
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("undo")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.ponder();
      awaitRawCommand(transport, "kata-analyze", 0);
      harness.acceptEmptySnapshot();
      String undo = awaitRawCommand(transport, "undo", 0);
      Runnable oldResume = harness.frame.scheduledResume;
      harness.board.nextMove(false);
      oldResume.run();
      acknowledge(harness.engine, undo);
      awaitRawCommand(transport, "kata-analyze", 1);
      oldResume.run();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      assertEquals(2, payloadCount(transport, "kata-analyze"));
      assertSame(harness.p1, harness.board.getHistory().getCurrentHistoryNode());
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
      assertAnalysis(harness.p1.getData(), 4_875, 96.937);
      assertNoAnalysis(harness.p0.getData());
    }
  }

  @Test
  void exactSnapshotResendWaitsForMovePassTailAndPublishesOnlyConfirmedTarget() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory restoreHistory = exactRestoreHistory();
      harness.board.setHistory(restoreHistory.history);
      startPonder(harness);

      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport restoreTransport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction restore =
          AsyncAction.start(() -> harness.board.resendMoveToEngine(harness.engine, false));

      String finalTail = awaitRawCommand(restoreTransport, "play W pass", 0);
      boolean released = false;
      try {
        assertEquals(
            List.of("play B D16", "play W pass"),
            commandsWithPrefix(restoreTransport, "play "),
            "the exact route must replay both real actions after the static anchor");
        int loadSgfCommand = indexOfCommand(restoreTransport, "loadsgf ");
        assertTrue(loadSgfCommand >= 0);
        assertTrue(loadSgfCommand < indexOfCommand(restoreTransport, "play B D16"));
        assertEquals(
            0,
            payloadCount(restoreTransport, "kata-analyze"),
            "the unconfirmed final tail must keep physical analysis closed");

        harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
        assertNoAnalysis(restoreHistory.target.getData());
        assertPosition(enginePosition, restoreHistory.target.getData(), BOARD_SIZE, BOARD_SIZE);

        acknowledge(harness.engine, finalTail);
        released = true;
        awaitRawCommand(restoreTransport, "kata-analyze", 0);
        restore.awaitSuccess();
        harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));

        assertSame(restoreHistory.target, harness.board.getHistory().getCurrentHistoryNode());
        assertAnalysis(restoreHistory.target.getData(), 4_875, 96.937);
        assertEquals(1, payloadCount(restoreTransport, "kata-analyze"));
        assertPosition(enginePosition, restoreHistory.target.getData(), BOARD_SIZE, BOARD_SIZE);
      } finally {
        if (!released) {
          acknowledge(harness.engine, finalTail);
          restore.awaitCleanup();
        }
      }
    }
  }

  @Test
  void previousNavigationFromSnapshotChildWaitsForCompleteExactTarget() throws Exception {
    assertCompoundNavigation(false);
  }

  @Test
  void branchJumpWaitsForCompleteExactTarget() throws Exception {
    assertCompoundNavigation(true);
  }

  private void assertCompoundNavigation(boolean branchJump) throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory restoreHistory =
          branchJump ? exactBranchRestoreHistory() : exactRestoreHistoryWithSnapshotSuccessor();
      harness.board.setHistory(restoreHistory.history);
      startPonder(harness);

      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport restoreTransport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction navigation =
          AsyncAction.start(
              () -> {
                if (branchJump) harness.board.moveToAnyPosition(restoreHistory.target);
                else harness.board.previousMove(false);
              });
      String finalTail = awaitRawCommand(restoreTransport, "play W pass", 0);
      boolean released = false;
      try {
        assertSame(
            restoreHistory.target,
            harness.board.getHistory().getCurrentHistoryNode(),
            "real Board navigation must adopt the intended tail target before confirmation");
        assertEquals(0, payloadCount(restoreTransport, "kata-analyze"));
        harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
        assertNoAnalysis(restoreHistory.target.getData());
        assertPosition(enginePosition, restoreHistory.target.getData(), BOARD_SIZE, BOARD_SIZE);

        acknowledge(harness.engine, finalTail);
        released = true;
        awaitRawCommand(restoreTransport, "kata-analyze", 0);
        navigation.awaitSuccess();
        harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));

        assertSame(restoreHistory.target, harness.board.getHistory().getCurrentHistoryNode());
        assertAnalysis(restoreHistory.target.getData(), 4_875, 96.937);
        assertEquals(1, payloadCount(restoreTransport, "kata-analyze"));
      } finally {
        if (!released) {
          acknowledge(harness.engine, finalTail);
          navigation.awaitCleanup();
        }
      }
    }
  }

  @Test
  void rootReplayResendWaitsForFinalPassAndPreservesCompatibleAnalysisCache() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory restoreHistory = rootRestoreHistory(9);
      harness.board.setHistory(restoreHistory.history);
      harness.engine.width = BOARD_SIZE;
      harness.engine.height = BOARD_SIZE;
      startPonder(harness);
      harness.engine.parseAnalysisLineForTest(info(12_000, 0.615));
      assertAnalysis(restoreHistory.target.getData(), 12_000, 61.5);

      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport restoreTransport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction restore =
          AsyncAction.start(() -> harness.board.resendMoveToEngine(harness.engine, false));

      String finalReplay = awaitRawCommand(restoreTransport, "play W pass", 0);
      boolean released = false;
      try {
        int boardSizeCommand = indexOfCommand(restoreTransport, "boardsize 9");
        int clearCommand = indexOfCommand(restoreTransport, "clear_board");
        assertTrue(boardSizeCommand >= 0);
        assertTrue(clearCommand > boardSizeCommand);
        assertEquals(
            List.of("play B C7", "play W pass"), commandsWithPrefix(restoreTransport, "play "));
        assertEquals(0, payloadCount(restoreTransport, "loadsgf "));
        assertEquals(0, payloadCount(restoreTransport, "kata-analyze"));

        harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
        assertAnalysis(restoreHistory.target.getData(), 12_000, 61.5);
        assertPosition(enginePosition, restoreHistory.target.getData(), 9, 9);

        acknowledge(harness.engine, finalReplay);
        released = true;
        awaitRawCommand(restoreTransport, "kata-analyze", 0);
        restore.awaitSuccess();
        harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));

        assertAnalysis(restoreHistory.target.getData(), 12_000, 61.5);
        assertEquals(1, payloadCount(restoreTransport, "kata-analyze"));
        assertPosition(enginePosition, restoreHistory.target.getData(), 9, 9);
      } finally {
        if (!released) {
          acknowledge(harness.engine, finalReplay);
          restore.awaitCleanup();
        }
      }
    }
  }

  @Test
  void replacingHistoryDuringExactRestoreCannotResumeOrPublishIntoReplacement() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory restoreHistory = exactRestoreHistory();
      harness.board.setHistory(restoreHistory.history);
      startPonder(harness);

      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport restoreTransport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction restore =
          AsyncAction.start(() -> harness.board.resendMoveToEngine(harness.engine, false));
      String finalTail = awaitRawCommand(restoreTransport, "play W pass", 0);
      boolean released = false;
      try {
        assertEquals(0, payloadCount(restoreTransport, "kata-analyze"));
        harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
        assertNoAnalysis(restoreHistory.target.getData());
        assertPosition(enginePosition, restoreHistory.target.getData(), BOARD_SIZE, BOARD_SIZE);

        BoardHistoryList replacement =
            new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
        BoardHistoryNode replacementTarget = replacement.getCurrentHistoryNode();
        harness.board.setHistory(replacement);
        acknowledge(harness.engine, finalTail);
        released = true;
        restore.awaitFinished();

        assertSame(replacementTarget, harness.board.getHistory().getCurrentHistoryNode());
        assertEquals(
            0,
            payloadCount(restoreTransport, "kata-analyze"),
            "an obsolete restore completion must not resume analysis");
        harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
        assertNoAnalysis(replacementTarget.getData());
      } finally {
        if (!released) {
          acknowledge(harness.engine, finalTail);
          restore.awaitCleanup();
        }
      }
    }
  }

  @Test
  void replacingPrimaryDuringRootRestoreCannotResumeEitherEngine() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory restoreHistory = rootRestoreHistory(BOARD_SIZE);
      harness.board.setHistory(restoreHistory.history);
      startPonder(harness);

      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport restoreTransport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction restore =
          AsyncAction.start(() -> harness.board.resendMoveToEngine(harness.engine, false));
      String finalReplay = awaitRawCommand(restoreTransport, "play W pass", 0);

      Leelaz replacement = new PublicationControlledLeelaz();
      replacement.isKatago = true;
      replacement.started = true;
      replacement.isLoaded = true;
      replacement.commandLists.addAll(List.of("name", "play", "stop", "kata-analyze"));
      setField(replacement, "endGetCommandList", true);
      ExactSnapshotRestoreProtocolFixture.Transport replacementTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              replacement, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Lizzie.setPrimaryEngine(replacement);

      acknowledge(harness.engine, finalReplay);
      restore.awaitFinished();

      assertEquals(0, payloadCount(restoreTransport, "kata-analyze"));
      assertTrue(
          replacementTransport.commands().isEmpty(),
          "the old completion must not send restore or analysis commands to the replacement");
      assertNoAnalysis(restoreHistory.target.getData());
      replacement.started = false;
      replacement.isLoaded = false;
    }
  }


  @Test
  void rulesTargetCannotChangeDuringAnalysisQueueAdmission() throws Exception {
    try (Harness harness = Harness.open()) {
      Field queueField = Leelaz.class.getDeclaredField("cmdQueue");
      queueField.setAccessible(true);
      Object commandQueue = queueField.get(harness.engine);
      CountDownLatch publicationCompleted = new CountDownLatch(1);
      AtomicReference<Throwable> analysisFailure = new AtomicReference<>();
      AtomicReference<Throwable> publicationFailure = new AtomicReference<>();
      Thread analysis =
          new Thread(
              () -> {
                try {
                  harness.engine.ponder();
                } catch (Throwable thrown) {
                  analysisFailure.set(thrown);
                }
              },
              "rules-linearized-analysis-admission");
      Thread publisher =
          new Thread(
              () -> {
                try {
                  harness.board.getHistory().publishExternalRules("japanese");
                } catch (Throwable thrown) {
                  publicationFailure.set(thrown);
                } finally {
                  publicationCompleted.countDown();
                }
              },
              "rules-target-publication");

      boolean publishedWhileQueueHeld;
      synchronized (commandQueue) {
        analysis.start();
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (analysis.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
          Thread.sleep(1L);
        }
        assertEquals(Thread.State.BLOCKED, analysis.getState());
        publisher.start();
        publishedWhileQueueHeld = publicationCompleted.await(500, TimeUnit.MILLISECONDS);
      }
      analysis.join(TimeUnit.SECONDS.toMillis(2));
      publisher.join(TimeUnit.SECONDS.toMillis(2));

      assertFalse(
          publishedWhileQueueHeld,
          "a session rules target cannot change between permission and queue admission");
      assertFalse(analysis.isAlive());
      assertFalse(publisher.isAlive());
      assertEquals(null, analysisFailure.get());
      assertEquals(null, publicationFailure.get());
    }
  }

  @Test
  void comparisonModeCannotChangeDuringAnalysisQueueAdmission() throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config.uiConfig = new org.json.JSONObject();
      Leelaz mirror = new Leelaz("");
      Lizzie.leelaz2 = mirror;
      Field queueField = Leelaz.class.getDeclaredField("cmdQueue");
      queueField.setAccessible(true);
      Object commandQueue = queueField.get(harness.engine);
      CountDownLatch publicationCompleted = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread analysis =
          new Thread(
              () -> {
                try {
                  harness.engine.sendCommandNoLeelaz2("kata-analyze 10");
                } catch (Throwable thrown) {
                  failure.compareAndSet(null, thrown);
                }
              },
              "comparison-analysis-admission");
      Thread publisher =
          new Thread(
              () -> {
                try {
                  Lizzie.config.toggleExtraMode(0);
                } catch (Throwable thrown) {
                  failure.compareAndSet(null, thrown);
                } finally {
                  publicationCompleted.countDown();
                }
              },
              "comparison-mode-publication");
      analysis.setDaemon(true);
      publisher.setDaemon(true);
      boolean selectionChangedDuringAdmission;
      try {
        synchronized (commandQueue) {
          analysis.start();
          long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
          while (analysis.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(1L);
          }
          assertEquals(Thread.State.BLOCKED, analysis.getState());
          publisher.start();
          selectionChangedDuringAdmission = publicationCompleted.await(500, TimeUnit.MILLISECONDS);
        }
      } finally {
        analysis.join(TimeUnit.SECONDS.toMillis(2));
        publisher.join(TimeUnit.SECONDS.toMillis(2));
      }
      assertFalse(analysis.isAlive());
      assertFalse(publisher.isAlive());
      assertEquals(null, failure.get());
      assertFalse(
          selectionChangedDuringAdmission,
          "comparison selection must remain stable from rules permission through queue admission");
      assertFalse(Lizzie.config.isDoubleEngineMode());
    }
  }

  @Test
  void defaultAnalysisCannotUseSingleEndpointAfterComparisonPublication() throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.config.extraMode = ExtraMode.Normal;
      Leelaz mirror = new Leelaz("");
      mirror.started = true;
      mirror.isLoaded = true;
      mirror.isKatago = true;
      Lizzie.leelaz2 = mirror;
      ExactSnapshotRestoreProtocolFixture.Transport primaryTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      ExactSnapshotRestoreProtocolFixture.Transport mirrorTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              mirror, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Field operationContext = Leelaz.class.getDeclaredField("engineRulesOperationContext");
      operationContext.setAccessible(true);
      Object previousContext = operationContext.get(harness.engine);
      operationContext.set(
          harness.engine,
          new ThreadLocal<Object>() {
            @Override
            public Object get() {
              EngineManager.publishExtraMode(Lizzie.config, ExtraMode.Double_Engine);
              return null;
            }
          });
      try {
        harness.engine.sendCommand("kata-analyze 10");
        assertTrue(Lizzie.config.isDoubleEngineMode());
        assertEquals(
            payloadCount(mirrorTransport, "kata-analyze"),
            payloadCount(primaryTransport, "kata-analyze"),
            "a default analysis crossing comparison entry must be paired or rejected");
      } finally {
        operationContext.set(harness.engine, previousContext);
        mirror.started = false;
        mirror.isLoaded = false;
      }
    }
  }

  @Test
  void primaryOwnedPhysicalRestoreCannotDeadlockSelectionAdmission() throws Exception {
    Path output = Files.createTempFile("lizzie-primary-selection-", ".log");
    Process child = null;
    try {
      child =
          new ProcessBuilder(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-cp",
                  System.getProperty("java.class.path"),
                  SelectionPrimaryProbe.class.getName())
              .redirectErrorStream(true)
              .redirectOutput(output.toFile())
              .start();
      assertTrue(child.waitFor(12, TimeUnit.SECONDS), "isolated primary/selection probe hung");
      assertEquals(0, child.exitValue(), Files.readString(output));
    } finally {
      if (child != null && child.isAlive()) {
        child.destroyForcibly();
        child.waitFor(3, TimeUnit.SECONDS);
      }
      Files.deleteIfExists(output);
    }
  }

  public static final class SelectionPrimaryProbe {
    public static void main(String[] args) {
      try {
        Harness harness = Harness.open();
        ExactSnapshotRestoreProtocolFixture.Transport transport =
            ExactSnapshotRestoreProtocolFixture.install(
                harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        Field selectionField = EngineManager.class.getDeclaredField("ENGINE_SELECTION_STATE_LOCK");
        selectionField.setAccessible(true);
        Object selection = selectionField.get(null);
        long generation = Lizzie.capturePrimaryEngineGeneration(harness.engine);
        CountDownLatch primaryHeld = new CountDownLatch(1);
        CountDownLatch allowRestore = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread analysis =
            new Thread(
                () -> {
                  try {
                    harness.engine.sendCommandNoLeelaz2("kata-analyze 10");
                  } catch (Throwable thrown) {
                    failure.set(thrown);
                  }
                },
                "probe-analysis");
        Thread restore =
            new Thread(
                () -> {
                  try {
                    Lizzie.runIfPrimaryEngine(
                        harness.engine,
                        generation,
                        () -> {
                          primaryHeld.countDown();
                          try {
                            assertTrue(allowRestore.await(3, TimeUnit.SECONDS));
                          } catch (InterruptedException interrupted) {
                            throw new AssertionError(interrupted);
                          }
                          harness.engine.sendCommandNoLeelaz2("clear_board");
                        });
                  } catch (Throwable thrown) {
                    failure.set(thrown);
                  }
                },
                "probe-primary-restore");
        analysis.setDaemon(true);
        restore.setDaemon(true);
        synchronized (selection) {
          analysis.start();
          awaitFrame(analysis, "callIfCurrentAnalysisSelection");
          restore.start();
          assertTrue(primaryHeld.await(2, TimeUnit.SECONDS));
        }
        awaitFrame(analysis, "callIfPrimaryEngine", "capturePrimaryEngineGeneration");
        allowRestore.countDown();
        restore.join(2_000);
        analysis.join(2_000);
        long[] deadlocked =
            java.lang.management.ManagementFactory.getThreadMXBean().findDeadlockedThreads();
        if (deadlocked != null) {
          for (var thread :
              java.lang.management.ManagementFactory.getThreadMXBean()
                  .getThreadInfo(deadlocked, true, true)) System.out.println(thread);
        }
        assertFalse(restore.isAlive(), "primary-owned physical restore deadlocked");
        assertFalse(analysis.isAlive(), "analysis admission deadlocked");
        assertEquals(null, failure.get());
        assertEquals(1, payloadCount(transport, "clear_board"));
        assertEquals(
            1,
            payloadCount(transport, "kata-analyze"),
            "contention must not drop a still-current analysis request");
        harness.close();
        System.out.println("COMPLETED: physical restore=1, analysis=1");
        System.exit(0);
      } catch (Throwable failure) {
        failure.printStackTrace();
        System.exit(1);
      }
    }

    private static void awaitFrame(Thread thread, String... methods) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (System.nanoTime() < deadline) {
        if (thread.getState() == Thread.State.BLOCKED
            || thread.getState() == Thread.State.WAITING) {
          for (StackTraceElement frame : thread.getStackTrace()) {
            for (String method : methods) if (frame.getMethodName().equals(method)) return;
          }
        }
        Thread.sleep(1);
      }
      throw new AssertionError("Thread did not reach authority boundary: " + thread.getState());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"running", "paused", "pause-during-restore", "idle"})
  void startingPositionConversionPreservesRulesAndConfirmedAnalysisIntent(String state)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      BoardHistoryList history =
          SGFParser.parseSgf(
              "(;SZ[19]KM[6.5]RU[Japanese];B[pd];W[];AE[pd]AB[dd]AW[pp]PL[B];B[dp])", false);
      history.toStart();
      while (history.next().isPresent()) {}
      harness.board.setHistory(history);
      KataGoRules chinese = KataGoRules.parse("Chinese").orElseThrow();
      history.publishManualRules(chinese);
      BoardData expected = history.getData().clone();
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Leelaz mirror = new Leelaz("");
      mirror.started = true;
      mirror.isLoaded = true;
      mirror.isKatago = true;
      mirror.commandLists.addAll(List.of("name", "kata-analyze"));
      setField(mirror, "endGetCommandList", true);
      Lizzie.leelaz2 = mirror;
      try {
        List<ExactSnapshotRestoreProtocolFixture.Transport> outputs = new ArrayList<>();
        AtomicReference<Boolean> holdMirrorFence = new AtomicReference<>(true);
        for (Leelaz engine : List.of(harness.engine, mirror)) {
          engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
          ExactSnapshotRestoreProtocolFixture.Transport output =
              ExactSnapshotRestoreProtocolFixture.install(
                  engine,
                  command ->
                      command.equals("kata-get-rules")
                              || (engine == mirror
                                  && command.equals("name")
                                  && holdMirrorFence.compareAndSet(true, false))
                          ? null
                          : ExactSnapshotRestoreProtocolFixture.Response.success());
          outputs.add(output);
          engine.queryEngineRulesOperation();
          String query = awaitRawCommand(output, "kata-get-rules", 0);
          engine.dispatchReaderLineForTest(
              "=" + query.substring(0, query.indexOf(' ')) + " " + chinese.toGtpArgument());
        }
        boolean wasRunning = state.equals("running") || state.equals("pause-during-restore");
        Field paused = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
        paused.setAccessible(true);
        paused.setBoolean(harness.frame, state.equals("paused"));
        if (wasRunning) {
          harness.engine.ponder();
          for (var output : outputs) awaitRawCommand(output, "kata-analyze", 0);
        }
        javax.swing.SwingUtilities.invokeAndWait(
            () -> assertTrue(harness.frame.convertCurrentPositionToStartingPositionCommand()));
        assertEquals("Japanese", harness.board.getHistory().getStart().getData().getProperty("RU"));
        assertTrue(
            harness
                .board
                .getHistory()
                .captureSessionRules()
                .parsedRules()
                .orElseThrow()
                .semanticallyEquals(chinese));
        assertArrayEquals(expected.stones, harness.board.getData().stones);
        assertEquals(expected.blackToPlay, harness.board.getData().blackToPlay);
        assertEquals(0, harness.board.getHistory().getStart().numberOfChildren());
        String mirrorFence = awaitRawCommand(outputs.get(1), "name", 0);
        int initialAnalyses = wasRunning ? 1 : 0;
        for (var output : outputs) {
          assertEquals(initialAnalyses, payloadCount(output, "kata-analyze"));
          assertEquals(1, payloadCount(output, "clear_board"));
          assertEquals(1, payloadCount(output, "loadsgf"));
          assertEquals(0, payloadCount(output, "play"));
          assertEquals(0, payloadCount(output, "kata-set-rules"));
        }
        if (state.equals("pause-during-restore")) {
          harness.engine.pauseForAnalysisControl(
              () -> {
                try {
                  paused.setBoolean(harness.frame, true);
                } catch (IllegalAccessException failure) {
                  throw new AssertionError(failure);
                }
              });
        }
        acknowledge(mirror, mirrorFence);
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (harness.frame.scheduledResume == null && System.nanoTime() < deadline) {
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
          Thread.sleep(5L);
        }
        assertNotNull(harness.frame.scheduledResume);
        javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
        if (state.equals("running")) {
          for (var output : outputs) awaitRawCommand(output, "kata-analyze W", 1);
          harness.engine.parseAnalysisLineForTest(info(25, 0.7));
          assertAnalysis(harness.board.getData(), 25, 70);
        }
        for (int i = 0; i < outputs.size(); i++) {
          Leelaz engine = i == 0 ? harness.engine : mirror;
          engine.sendCommand("protocol_version");
          awaitRawCommand(outputs.get(i), "protocol_version", 0);
        }
        for (var output : outputs) {
          assertEquals(
              initialAnalyses + (state.equals("running") ? 1 : 0),
              payloadCount(output, "kata-analyze"));
        }
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        mirror.normalQuit();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void trialReturnRevalidatesSetupModeAfterEngineStart(boolean engineStarted) throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      setField(LizzieFrame.toolbar, "tryPlay", new javax.swing.JButton());
      harness.board.setHistory(
          featurecat.lizzie.rules.SGFParser.parseSgf("(;SZ[19]AB[aa]AW[bb])", true));
      Stone[] original = harness.board.getData().stones.clone();
      harness.engine.commandLists.add("loadsgf");
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        EngineManager.isEmpty = true;
        assertTrue(harness.frame.enterSetupMode());
        harness.frame.tryPlay(false);
        assertTrue(harness.board.setupPlaceStone(2, 2, Stone.BLACK));
        harness.frame.exitSetupMode();
        // Model the completed foreground engine start, retaining the trial snapshot.
        EngineManager.isEmpty = !engineStarted;
        harness.frame.tryPlay(false);
      });
      if (engineStarted) awaitHistoryRestoreCompletion(harness.board);

      assertFalse(harness.frame.isTrying);
      assertArrayEquals(original, harness.board.getData().stones);
      assertEquals(!engineStarted, harness.board.isSetupMode(),
          "trial return must not restore offline setup input routing over an active engine");
      assertEquals(engineStarted ? 1 : 0, payloadCount(output, "loadsgf"));
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void startingStoneEditDuringTrialRestoresOrdinaryMoveNumbers(boolean recolor) throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      harness.engine.started = false;
      harness.engine.isLoaded = false;
      EngineManager.isEmpty = true;
      setField(LizzieFrame.toolbar, "tryPlay", new javax.swing.JButton());
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19]PL[B]AB[aa]AW[ee];B[cc];W[dd])", true);
      while (history.next().isPresent()) {}
      harness.board.setHistory(history);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        harness.frame.tryPlay(false);
        assertEquals(0, harness.board.getData().moveNumber);
        harness.board.place(1, 2, Stone.BLACK);
      });
      assertEquals(-1, harness.board.getData().moveNumberList[Board.getIndex(1, 2)]);
      Stone[] before = harness.board.getData().stones.clone();
      Stone[] after = before.clone();
      after[Board.getIndex(0, 0)] = recolor ? Stone.WHITE : Stone.EMPTY;
      javax.swing.SwingUtilities.invokeAndWait(
          () -> harness.board.editMove(new int[] {0, 0}, recolor, !recolor));

      for (int operation = 0; operation < 3; operation++) {
        if (operation > 0) {
          javax.swing.SwingUtilities.invokeAndWait(
              operation == 1 ? harness.board::cleanedit : harness.board::reedit);
        }
        assertFalse(harness.frame.isTrying);
        assertNull(harness.frame.getTrialSnapshot());
        assertArrayEquals(operation == 1 ? before : after, harness.board.getData().stones);
        BoardHistoryNode node = harness.board.getHistory().getStart();
        for (int number = 0; number <= 3; number++) {
          assertEquals(number, node.getData().moveNumber);
          if (number < 3) node = node.next().orElseThrow();
        }
        assertSame(node, harness.board.getHistory().getCurrentHistoryNode());
        assertEquals(1, node.getData().moveNumberList[Board.getIndex(2, 2)]);
        assertEquals(2, node.getData().moveNumberList[Board.getIndex(3, 3)]);
        assertEquals(3, node.getData().moveNumberList[Board.getIndex(1, 2)]);
      }
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @CsvSource({"1,16,1", "2,2,17", "3,17,2", "4,1,16", "6,1,2"})
  void transformingSetupDuringTrialRestoresOrdinaryMoveNumbers(int transform, int x, int y)
      throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      setField(LizzieFrame.toolbar, "tryPlay", new javax.swing.JButton());
      harness.frame.readBoard = null;
      harness.engine.started = false;
      harness.engine.isLoaded = false;
      EngineManager.isEmpty = true;
      Lizzie.config.newMoveNumberInBranch = false;
      Board board = harness.board;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19]AB[aa]AW[ee];B[cc](;W[nn]MN[9])(;W[dd]))", true);
      history.setHead(history.getStart().next().orElseThrow().getVariation(1).orElseThrow());
      board.setHistory(history);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        harness.frame.tryPlay(false);
        board.place(1, 2, Stone.BLACK);
        assertEquals(-1, board.getData().moveNumberList[Board.getIndex(1, 2)]);
        BoardHistoryNode trialMove = history.getCurrentHistoryNode();
        board.pass(Stone.WHITE);
        history.setHead(trialMove);
        if (transform == 6) board.exchangeBlackWhite();
        else board.SpinAndMirror(transform);
      });

      assertFalse(harness.frame.isTrying);
      assertNull(harness.frame.getTrialSnapshot());
      BoardHistoryNode first = board.getHistory().getStart().next().orElseThrow();
      BoardData otherBranch = first.getVariation(0).orElseThrow().getData();
      assertEquals("9", otherBranch.getProperty("MN"));
      int[] otherMove = otherBranch.lastMove.orElseThrow();
      assertEquals(9, otherBranch.moveNumberList[Board.getIndex(otherMove[0], otherMove[1])]);
      BoardHistoryNode anchor = first.getVariation(1).orElseThrow();
      BoardHistoryNode selected = anchor.next().orElseThrow();
      assertEquals(2, anchor.getData().moveNumber);
      assertSame(selected, board.getHistory().getCurrentHistoryNode());
      assertArrayEquals(new int[] {x, y}, selected.getData().lastMove.orElseThrow());
      assertEquals(3, selected.getData().moveNumber);
      assertEquals(3, selected.getData().moveNumberList[Board.getIndex(x, y)]);
      BoardData pass = selected.next().orElseThrow().getData();
      assertTrue(pass.isPassNode());
      assertEquals(4, pass.moveNumber);
      assertEquals(3, pass.moveNumberList[Board.getIndex(x, y)]);
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void pausedTrialUndoRedoKeepsAnalyzedMoveInProblemList() throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      initializePausedTrialProblemList(harness);
      harness.engine.commandLists.add("loadsgf");
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        BoardHistoryNode root = harness.board.getHistory().getStart();
        root.getData().moveNumber = 30;
        root.next().orElseThrow().getData().moveNumber = 31;
        harness.board.getHistory().setHead(root);
        harness.frame.tryPlay(false);
        harness.engine.isInputCommand = true;
        try {
          harness.board.place(3, 3, Stone.BLACK);
        } finally {
          harness.engine.isInputCommand = false;
        }
        BoardHistoryNode trialMove = harness.board.getHistory().getCurrentHistoryNode();
        root.getData().setPlayouts(100);
        root.getData().setPlayouts2(200);
        root.getData().winrate = 50;
        root.getData().winrate2 = 50;
        trialMove.getData().setPlayouts(110);
        trialMove.getData().setPlayouts2(210);
        trialMove.getData().winrate = 60;
        trialMove.getData().winrate2 = 65;
        harness.board.updateMovelist(trialMove);
        harness.board.updateMovelist2(trialMove);
        assertEquals(1, root.nodeInfoMain.moveNum);
        assertTrue(root.nodeInfoMain.analyzed);
        assertFalse(root.getData().playoutsChanged);
        harness.board.cleanedit();
      });
      awaitHistoryRestoreCompletion(harness.board);
      javax.swing.SwingUtilities.invokeAndWait(harness.board::reedit);
      awaitHistoryRestoreCompletion(harness.board);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        BoardHistoryNode move = harness.board.getHistory().getCurrentHistoryNode();
        BoardHistoryNode parent = move.previous().orElseThrow();
        assertEquals(31, move.getData().moveNumber);
        // Exercise the unchanged-visits refresh that previously left the trial cache stale.
        harness.board.updateMovelist(move);
        harness.board.updateMovelist2(move);
        harness.frame.refreshProblemListSnapshot();
        var problems = harness.frame.getProblemListSnapshot();
        assertEquals(1, problems.analyzedMoves);
        assertEquals(1, problems.totalMoves);
        assertEquals(31, problems.blackEntries.get(0).moveNumber);
        for (var info : List.of(parent.nodeInfo, parent.nodeInfoMain,
            parent.nodeInfo2, parent.nodeInfoMain2)) {
          assertEquals(31, info.moveNum);
          assertTrue(info.analyzed);
        }
      });
      assertFalse(harness.frame.isTrying);
      assertFalse(harness.engine.isPondering());
      assertEquals(0, payloadCount(output, "kata-analyze"));
      assertEquals(2, payloadCount(output, "loadsgf"));
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void setupEditDuringTrialKeepsUnchangedVariationsInProblemList() throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      initializePausedTrialProblemList(harness);
      harness.frame.readBoard = null;
      harness.engine.started = false;
      harness.engine.isLoaded = false;
      EngineManager.isEmpty = true;
      Lizzie.config.matchAiMoves = 2;
      Lizzie.config.matchAiPercentsPlayouts = 50;

      Board board = harness.board;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19];B[cc](;W[dd])(;AW[aa]PL[B];B[ee]))", true);
      BoardHistoryNode fork = history.getStart().next().orElseThrow();
      BoardHistoryNode anchor = fork.next().orElseThrow();
      BoardHistoryNode editedVariation = fork.getVariation(1).orElseThrow().next().orElseThrow();
      history.setHead(anchor);
      board.setHistory(history);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        harness.frame.tryPlay(false);
        board.place(1, 2, Stone.BLACK);
        BoardHistoryNode main = history.getCurrentHistoryNode();
        history.setHead(anchor);
        board.place(2, 1, Stone.BLACK, true);
        BoardHistoryNode branch = history.getCurrentHistoryNode();
        for (BoardHistoryNode node : List.of(anchor, main, branch, editedVariation)) {
          BoardData data = node.getData();
          data.setPlayouts(200);
          data.setPlayouts2(200);
          data.winrate = node == anchor ? 50 : 60;
          data.winrate2 = node == anchor ? 50 : 65;
        }
        anchor.getData().bestMoves = List.of(
            trialAnalysisCandidate(2, 1, 100), trialAnalysisCandidate(1, 2, 60));
        anchor.getData().bestMoves2 = List.of(
            trialAnalysisCandidate(1, 2, 100), trialAnalysisCandidate(2, 1, 45));
        board.updateMovelist(main);
        board.updateMovelist2(main);
        // Publish the branch's evaluation even though the two moves have equal visits.
        anchor.getData().playoutsChanged = true;
        anchor.nodeInfo2.playouts = 0;
        board.updateMovelist(branch);
        board.updateMovelist2(branch);
        assertEquals(1, anchor.nodeInfoMain.moveNum);
        assertTrue(anchor.nodeInfoMain.analyzed);
        assertFalse(anchor.getData().playoutsChanged);

        history.setHead(editedVariation);
        board.editMove(new int[] {0, 0}, true, false);

        for (int operation = 0; operation < 3; operation++) {
          if (operation == 1) board.cleanedit();
          if (operation == 2) board.reedit();
          assertFalse(harness.frame.isTrying);
          assertEquals(operation == 1 ? Stone.WHITE : Stone.BLACK,
              board.getData().stones[Board.getIndex(0, 0)]);
          assertEquals(operation == 1 ? 200 : 0, board.getData().getPlayouts());
          assertEquals(operation == 1 ? 200 : 0, board.getData().getPlayouts2());

          BoardHistoryNode restoredAnchor =
              board.getHistory().getStart().next().orElseThrow().next().orElseThrow();
          BoardHistoryNode restoredMain = restoredAnchor.next().orElseThrow();
          BoardHistoryNode restoredBranch = restoredAnchor.getVariation(1).orElseThrow();
          for (BoardHistoryNode node : List.of(restoredMain, restoredBranch)) {
            assertEquals(3, node.getData().moveNumber);
            assertEquals(200, node.getData().getPlayouts());
            assertEquals(200, node.getData().getPlayouts2());
          }
          for (var info : List.of(restoredAnchor.nodeInfo, restoredAnchor.nodeInfoMain,
              restoredAnchor.nodeInfo2, restoredAnchor.nodeInfoMain2)) {
            assertEquals(3, info.moveNum);
            assertEquals(200, info.playouts);
            assertTrue(info.analyzed);
          }
          assertArrayEquals(new int[] {1, 2}, restoredAnchor.nodeInfoMain.coords);
          assertArrayEquals(new int[] {1, 2}, restoredAnchor.nodeInfoMain2.coords);
          assertArrayEquals(new int[] {2, 1}, restoredAnchor.nodeInfo.coords);
          assertArrayEquals(new int[] {2, 1}, restoredAnchor.nodeInfo2.coords);
          assertTrue(restoredAnchor.nodeInfo.isBest);
          assertTrue(restoredAnchor.nodeInfoMain.isMatchAi);
          assertTrue(restoredAnchor.nodeInfoMain2.isBest);
          assertFalse(restoredAnchor.nodeInfo2.isMatchAi);

          harness.frame.refreshProblemListSnapshot();
          assertEquals(10,
              harness.frame.getProblemListSnapshot().blackEntries.get(0).winrateLossAbs,
              "the restored value, before any update computes it again");
          // The first move is the one shown here now, so the branch info above follows it.
          board.updateMovelist(restoredMain);
          board.updateMovelist2(restoredMain);
          harness.frame.refreshProblemListSnapshot();
          var problems = harness.frame.getProblemListSnapshot();
          assertEquals(1, problems.analyzedMoves);
          assertEquals(2, problems.totalMoves);
          assertEquals(3, problems.blackEntries.get(0).moveNumber);
          assertEquals(10, problems.blackEntries.get(0).winrateLossAbs);
          // Show the branch again so that the next operation has its info to preserve.
          BoardHistoryNode edited = board.getHistory().getCurrentHistoryNode();
          board.getHistory().setHead(restoredBranch);
          board.updateMovelist(restoredBranch);
          board.updateMovelist2(restoredBranch);
          board.getHistory().setHead(edited);
        }
      });
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  private static void initializePausedTrialProblemList(Harness harness) throws Exception {
    LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
    LizzieFrame.boardRenderer = new SilentBoardRenderer();
    setField(LizzieFrame.toolbar, "tryPlay", new javax.swing.JButton());
    setField(harness.frame, "problemListListeners", new ArrayList<>());
    harness.frame.userAnalysisPaused = true;
  }

  private static MoveData trialAnalysisCandidate(int x, int y, int visits) {
    MoveData candidate = new MoveData();
    candidate.coordinate = Board.convertCoordinatesToName(x, y);
    candidate.playouts = visits;
    return candidate;
  }

  @ParameterizedTest
  @CsvSource({
      "undo, false, false", "redo, false, false", "trial, false, false",
      "undo, true, false", "redo, true, false", "trial, true, false",
      "undo, false, true", "redo, false, true", "trial, false, true",
      "undo, true, true", "redo, true, true", "trial, true, true"
  })
  void historyRestoreRearmsAnalysisLimits(
      String action, boolean emptyBoard, boolean resumedPastLimit) throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      setField(LizzieFrame.toolbar, "tryPlay", new javax.swing.JButton());
      harness.engine.commandLists.add("loadsgf");
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      if (emptyBoard) harness.board.getHistory().setHead(harness.p0);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        if (action.equals("trial")) {
          harness.frame.tryPlay(false);
        } else {
          harness.board.saveListForEdit();
          harness.board.getData().comment = "edited";
          if (action.equals("redo")) harness.board.cleanedit();
        }
      });
      if (action.equals("redo")) awaitHistoryRestoreCompletion(harness.board);

      Lizzie.config.limitPlayout = !emptyBoard;
      Lizzie.config.limitPlayouts = 10;
      Lizzie.config.stopAtEmptyBoard = emptyBoard;
      javax.swing.SwingUtilities.invokeAndWait(harness.engine::ponder);
      awaitRawCommand(output, "kata-analyze", 0);
      harness.engine.parseAnalysisLineForTest(info(11, 0.6));
      assertTrue(harness.engine.stopByPlayouts, "the original position must actually hit its limit");
      assertFalse(harness.engine.isPondering());
      int analysesBeforeRestore = 1;
      if (resumedPastLimit) {
        javax.swing.SwingUtilities.invokeAndWait(harness.engine::ponder);
        awaitRawCommand(output, "kata-analyze", 1);
        harness.engine.parseAnalysisLineForTest(info(12, 0.6));
        assertTrue(harness.engine.outOfPlayoutsLimit,
            "explicit resume on the same position must still bypass the limit");
        assertTrue(harness.engine.isPondering());
        analysesBeforeRestore++;
      }

      // Set both the production resume policy and the fixture's pause-query override.
      Field paused = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
      paused.setAccessible(true);
      paused.setBoolean(harness.frame, true);
      harness.frame.userAnalysisPaused = true;
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        switch (action) {
          case "undo" -> harness.board.cleanedit();
          case "redo" -> harness.board.reedit();
          case "trial" -> harness.frame.tryPlay(false);
          default -> throw new AssertionError(action);
        }
      });
      awaitHistoryRestoreCompletion(harness.board);
      assertFalse(harness.engine.isPondering());
      assertEquals(analysesBeforeRestore, payloadCount(output, "kata-analyze"));
      paused.setBoolean(harness.frame, false);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        harness.frame.userAnalysisPaused = false;
        harness.engine.ponder();
      });
      awaitRawCommand(output, "kata-analyze", analysesBeforeRestore);
      int stopsBeforeInfo = payloadCount(output, "stop");
      harness.engine.parseAnalysisLineForTest(info(20, 0.6));
      assertEquals(20, harness.board.getData().getPlayouts(), "new-position info must be accepted");
      assertFalse(harness.engine.isPondering(), "restored positions must obey their analysis limits");
      assertTrue(harness.engine.stopByPlayouts);
      assertFalse(harness.engine.outOfPlayoutsLimit);
      awaitRawCommand(output, "stop", stopsBeforeInfo);
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void trialReturnRestoresSavedBranchAndManualRulesBeforeOneEngineRestore(boolean undoTrial)
      throws Exception {
    featurecat.lizzie.gui.WinrateGraph previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      setField(LizzieFrame.toolbar, "tryPlay", new javax.swing.JButton());
      BoardHistoryList history =
          featurecat.lizzie.rules.SGFParser.parseSgf(
              "(;SZ[19]RU[Japanese];B[pd](;W[dd])(;W[];AE[pd]AB[aa]PL[B];B[qq];W[rr]))", true);
      BoardHistoryNode branch =
          history
              .getStart()
              .next()
              .orElseThrow()
              .getVariation(1)
              .orElseThrow()
              .next()
              .orElseThrow()
              .next()
              .orElseThrow();
      history.setHead(branch);
      harness.board.setHistory(history);
      KataGoRules chinese = KataGoRules.parse("Chinese").orElseThrow();
      BoardHistoryList.ManualRulesIntent intent = history.beginManualRulesIntent();
      history.publishManualRulesIfCurrent(intent, chinese).orElseThrow();
      BoardData expected = branch.getData().clone();
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("kata-get-rules")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.queryEngineRulesOperation();
      String query = awaitRawCommand(output, "kata-get-rules", 0);
      harness.engine.dispatchReaderLineForTest(
          "=" + query.substring(0, query.indexOf(' ')) + " " + chinese.toGtpArgument());
      if (undoTrial) {
        harness.engine.ponder();
        awaitRawCommand(output, "kata-analyze", 0);
      }
      javax.swing.SwingUtilities.invokeAndWait(() -> harness.frame.tryPlay(false));
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        harness.engine.isInputCommand = true;
        try {
          harness.board.place(3, 3, Stone.WHITE);
        } finally {
          harness.engine.isInputCommand = false;
        }
      });
      assertEquals(-1, harness.board.getData().moveNumberList[Board.getIndex(3, 3)]);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        if (undoTrial) harness.board.cleanedit();
        else harness.frame.tryPlay(false);
      });
      awaitHistoryRestoreCompletion(harness.board);
      assertFalse(harness.frame.isTrying);
      assertArrayEquals(expected.stones, harness.board.getData().stones);
      assertEquals(expected.blackToPlay, harness.board.getData().blackToPlay);
      assertEquals(expected.moveNumber, harness.board.getData().moveNumber);
      assertTrue(
          harness
              .board
              .getHistory()
              .getCurrentHistoryNode()
              .previous()
              .orElseThrow()
              .getData()
              .isSnapshotNode());
      assertEquals(1, payloadCount(output, "clear_board"));
      assertEquals(1, payloadCount(output, "loadsgf"));
      assertTrue(harness.engine.engineRulesResult().isConfirmed());
      assertEquals(0, harness.frame.rulesFailurePromptCount);
      awaitRawCommand(output, "kata-analyze", undoTrial ? 1 : 0);
      assertEquals(undoTrial ? 2 : 1, payloadCount(output, "kata-analyze"));
      assertNull(harness.frame.scheduledResume,
          "trial return resumes in the confirmed EDT turn without another callback");
      if (undoTrial) {
        javax.swing.SwingUtilities.invokeAndWait(harness.board::reedit);
        awaitHistoryRestoreCompletion(harness.board);
        assertFalse(harness.frame.isTrying);
        assertEquals(expected.moveNumber + 1, harness.board.getData().moveNumber);
        int displayNumber = expected.moveMNNumber < 0
            ? expected.moveNumber + 1 : expected.moveMNNumber + 1;
        assertEquals(displayNumber,
            harness.board.getData().moveNumberList[Board.getIndex(3, 3)]);
        assertEquals(Stone.WHITE, harness.board.getData().stones[Board.getIndex(3, 3)]);
        assertEquals(2, payloadCount(output, "clear_board"));
        assertEquals(2, payloadCount(output, "loadsgf"));
        awaitRawCommand(output, "kata-analyze", 2);
      }
      harness.frame.shutdownKifuEngineSyncCoordinator();
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void startingStoneMenuEditAndUndoRedoConfirmExactEnginePosition(
      boolean recolor, boolean paused) throws Exception {
    int[] previousCoords = RightClickMenu2.coords;
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19]PL[B]AB[aa][cc]AW[bb];B[dd])", true);
      history.next();
      harness.board.setHistory(history);
      assertTrue(harness.board.convertCurrentPositionToStartingPosition());
      Stone[] before = harness.board.getData().stones.clone();
      Stone[] after = before.clone();
      after[Board.getIndex(0, 0)] = recolor ? Stone.WHITE : Stone.EMPTY;
      harness.engine.commandLists.add("loadsgf");
      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport output =
          installPositionTransport(harness.engine, enginePosition, "name");
      Field pauseField = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
      pauseField.setAccessible(true);
      pauseField.setBoolean(harness.frame, paused);
      harness.frame.userAnalysisPaused = paused;
      if (!paused) {
        harness.engine.ponder();
        awaitRawCommand(output, "kata-analyze", 0);
      }

      for (int operation = 0; operation < 3; operation++) {
        if (operation == 0) {
          javax.swing.SwingUtilities.invokeAndWait(() -> {
            RightClickMenu2 menu = new RightClickMenu2();
            menu.setCoords(new int[] {0, 0});
            String label = Lizzie.resourceBundle.getString(
                recolor ? "RightClickMenu2.switchone" : "RightClickMenu2.deleteone");
            javax.swing.JMenuItem action = null;
            for (java.awt.Component component : menu.getComponents()) {
              if (component instanceof javax.swing.JMenuItem item
                  && item.getText().equals(label)) action = item;
            }
            assertNotNull(action, "the ordinary stone context menu must expose the edit");
            action.doClick(0);
          });
        } else {
          javax.swing.SwingUtilities.invokeAndWait(
              operation == 1 ? harness.board::cleanedit : harness.board::reedit);
        }
        String fence = awaitRawCommand(output, "name", operation);
        assertArrayEquals(operation == 1 ? before : after, harness.board.getData().stones);
        assertPosition(enginePosition, harness.board.getData(), BOARD_SIZE, BOARD_SIZE);
        assertEquals(operation + 1, payloadCount(output, "loadsgf"));
        assertTrue(harness.board.isEngineAlignmentPending());
        assertEquals(paused ? 0 : operation + 1, payloadCount(output, "kata-analyze"),
            "editing and undo/redo must not analyze before the engine confirms the new position");
        if (operation == 0) {
          harness.engine.parseAnalysisLineForTest(info(100, 0.7));
          assertNoAnalysis(harness.board.getData());
        }
        acknowledge(harness.engine, fence);
        awaitHistoryRestoreCompletion(harness.board);
        if (!paused) awaitRawCommand(output, "kata-analyze", operation + 1);
        assertEquals(paused ? 0 : operation + 2, payloadCount(output, "kata-analyze"));
        assertEquals(paused, pauseField.getBoolean(harness.frame));
        assertEquals(paused, harness.frame.isUserAnalysisPaused());
      }
    } finally {
      RightClickMenu2.coords = previousCoords;
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"running", "paused", "pause-during-restore", "idle"})
  void editUndoWaitsForExactPositionAndPreservesAnalysisIntent(String state) throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19]KM[6.5]RU[Japanese];B[pd];W[];AE[pd]AB[dd]AW[pp]PL[B];B[dp])", true);
      while (history.next().isPresent()) {}
      harness.board.setHistory(history);
      BoardData expected = history.getData().clone();
      harness.board.saveListForEdit();
      // A destructive edit changes both topology and cursor; undo must restore the exact setup.
      history.toStart();
      history.getStart().clear();
      var currentInfo = history.getGameInfo();
      currentInfo.setKomiNoMenu(8.5);
      KataGoRules chinese = KataGoRules.parse("Chinese").orElseThrow();
      var currentRules = history.publishManualRules(chinese);
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      AtomicReference<Boolean> holdFence = new AtomicReference<>(true);
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(harness.engine, command ->
              command.equals("kata-get-rules")
                      || (command.equals("name") && holdFence.compareAndSet(true, false))
                  ? null : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.queryEngineRulesOperation();
      String query = awaitRawCommand(output, "kata-get-rules", 0);
      harness.engine.dispatchReaderLineForTest(
          "=" + query.substring(0, query.indexOf(' ')) + " " + chinese.toGtpArgument());
      boolean running = state.equals("running") || state.equals("pause-during-restore");
      Field paused = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
      paused.setAccessible(true);
      paused.setBoolean(harness.frame, state.equals("paused"));
      Lizzie.config.autoQuickAnalyzeOnLoad = true;
      if (running) {
        harness.engine.ponder();
        awaitRawCommand(output, "kata-analyze", 0);
      }
      javax.swing.SwingUtilities.invokeAndWait(harness.board::cleanedit);
      String fence = awaitRawCommand(output, "name", 0);
      assertArrayEquals(expected.stones, harness.board.getData().stones);
      assertEquals(expected.blackToPlay, harness.board.getData().blackToPlay);
      assertSame(currentInfo, harness.board.getHistory().getGameInfo());
      assertSame(currentRules, harness.board.getHistory().captureSessionRules());
      assertEquals(1, payloadCount(output, "clear_board"));
      assertEquals(1, payloadCount(output, "loadsgf"));
      assertTrue(harness.board.isEngineAlignmentPending());
      int initialAnalyses = running ? 1 : 0;
      assertEquals(initialAnalyses, payloadCount(output, "kata-analyze"));
      harness.engine.parseAnalysisLineForTest(info(100, 0.7));
      assertNoAnalysis(harness.board.getData());
      if (state.equals("pause-during-restore")) {
        harness.engine.pauseForAnalysisControl(() -> {
          try {
            paused.setBoolean(harness.frame, true);
          } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
          }
        });
      }
      acknowledge(harness.engine, fence);
      awaitHistoryRestoreCompletion(harness.board);
      assertFalse(harness.board.isEngineAlignmentPending());
      if (harness.frame.scheduledResume != null) {
        javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      }
      if (state.equals("running")) awaitRawCommand(output, "kata-analyze", 1);
      harness.engine.sendCommand("protocol_version");
      awaitRawCommand(output, "protocol_version", 0);
      assertEquals(initialAnalyses + (state.equals("running") ? 1 : 0),
          payloadCount(output, "kata-analyze"));
      assertEquals(state.equals("paused") || state.equals("pause-during-restore"),
          paused.getBoolean(harness.frame));
      harness.frame.shutdownKifuEngineSyncCoordinator();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"running", "paused", "pause-before-redo", "pause-after-redo", "idle"})
  void consecutiveEditRestoresResumeWithoutAnIntermediateStoppedTurn(String state)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      BoardHistoryList history = harness.board.getHistory();
      BoardData expected = history.getData().clone();
      history.publishManualRules(KataGoRules.parse("Chinese").orElseThrow());
      harness.board.saveListForEdit();
      history.toStart();
      history.getStart().clear();
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command -> command.equals("name") || command.equals("kata-get-rules")
                  ? null : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.queryEngineRulesOperation();
      String query = awaitRawCommand(output, "kata-get-rules", 0);
      harness.engine.dispatchReaderLineForTest(
          "=" + query.substring(0, query.indexOf(' ')) + " "
              + KataGoRules.parse("Chinese").orElseThrow().toGtpArgument());
      Method recordPause =
          LizzieFrame.class.getDeclaredMethod("recordUserAnalysisPause", BoardHistoryNode.class);
      recordPause.setAccessible(true);
      Runnable pause = () -> harness.engine.pauseForAnalysisControl(() -> {
        try {
          recordPause.invoke(harness.frame, harness.board.getHistory().getStart());
          // Other protocol paths read RecordingFrame's public-query test seam.
          harness.frame.userAnalysisPaused = true;
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      });
      if (state.equals("paused")) javax.swing.SwingUtilities.invokeAndWait(pause);
      boolean running = state.equals("running") || state.startsWith("pause-");
      int initialAnalyses = running ? 1 : 0;
      if (running) {
        harness.engine.ponder();
        awaitRawCommand(output, "kata-analyze", 0);
      }
      Lizzie.config.autoQuickAnalyzeOnLoad = true;
      List<Runnable> retiredResumes = new ArrayList<>();
      int expectedAnalyses = initialAnalyses;
      boolean userPaused = state.equals("paused");
      for (int restore = 0; restore < 3; restore++) {
        if ((restore == 1 && state.equals("pause-before-redo"))
            || (restore == 2 && state.equals("pause-after-redo"))) {
          javax.swing.SwingUtilities.invokeAndWait(pause);
          userPaused = true;
        }
        harness.frame.scheduledResume = null;
        javax.swing.SwingUtilities.invokeAndWait(
            restore == 1 ? harness.board::reedit : harness.board::cleanedit);
        String fence = awaitRawCommand(output, "name", restore);
        for (Runnable staleResume : retiredResumes) {
          javax.swing.SwingUtilities.invokeAndWait(staleResume);
        }
        assertTrue(harness.board.isEngineAlignmentPending());
        harness.engine.parseAnalysisLineForTest(info(100, 0.7));
        assertNoAnalysis(harness.board.getData());
        assertEquals(expectedAnalyses, payloadCount(output, "kata-analyze"));
        acknowledge(harness.engine, fence);
        awaitHistoryRestoreCompletion(harness.board);
        assertFalse(harness.board.isEngineAlignmentPending());
        if (running && !userPaused) {
          assertTrue(harness.engine.isPondering(),
              "confirmed undo/redo must resume before accepting another EDT edit");
          awaitRawCommand(output, "kata-analyze", expectedAnalyses++);
          assertNull(harness.frame.scheduledResume,
              "internal restore must not leave a deferred resume for the next edit to discard");
        } else {
          assertFalse(harness.engine.isPondering());
        }
        if (harness.frame.scheduledResume != null) {
          retiredResumes.add(harness.frame.scheduledResume);
        }
      }
      assertArrayEquals(expected.stones, harness.board.getData().stones);
      assertEquals(expected.moveNumber, harness.board.getData().moveNumber);
      // Idle restores may schedule a no-op; stale callbacks must not start file-open analysis.
      for (Runnable resume : retiredResumes) javax.swing.SwingUtilities.invokeAndWait(resume);
      harness.engine.sendCommand("protocol_version");
      awaitRawCommand(output, "protocol_version", 0);
      assertEquals(expectedAnalyses, payloadCount(output, "kata-analyze"));
      assertEquals(3, payloadCount(output, "clear_board"));
      assertEquals(3, payloadCount(output, "loadsgf"));
      assertEquals(state.equals("paused") || state.startsWith("pause-"),
          harness.frame.isUserAnalysisPaused());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void editRestoreRetryKeepsAnalysisIntentUntilTheCurrentPositionIsConfirmed(boolean rulesOverride)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      BoardHistoryList history = harness.board.getHistory();
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command -> command.equals("name") || command.equals("kata-get-rules")
                  ? null : ExactSnapshotRestoreProtocolFixture.Response.success());
      KataGoRules chinese = KataGoRules.parse("Chinese").orElseThrow();
      history.publishManualRules(chinese);
      harness.engine.queryEngineRulesOperation();
      String query = awaitRawCommand(output, "kata-get-rules", 0);
      harness.engine.dispatchReaderLineForTest(
          "=" + query.substring(0, query.indexOf(' ')) + " " + chinese.toGtpArgument());
      harness.engine.ponder();
      awaitRawCommand(output, "kata-analyze", 0);
      if (rulesOverride) {
        history.publishExternalRules("Unsupported");
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
      }
      harness.board.saveListForEdit();
      history.toStart();
      history.getStart().clear();
      javax.swing.SwingUtilities.invokeAndWait(harness.board::cleanedit);
      String firstFence = awaitRawCommand(output, "name", 0);
      var executor = kifuExecutor(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        acknowledge(harness.engine, firstFence);
        try {
          // Keep the EDT occupied until the worker queues its success callback, then move
          // within the same history before completeEngineAlignment can publish that success.
          executor.submit(() -> {}).get(2, TimeUnit.SECONDS);
        } catch (Exception failure) {
          throw new AssertionError(failure);
        }
        assertTrue(harness.board.previousMove(false));
      });
      String retryFence = awaitRawCommand(output, "name", 1);
      assertTrue(harness.board.isEngineAlignmentPending());
      assertTrue(harness.engine.isPondering(),
          "a superseded position confirmation must not erase the running analysis intent");
      assertEquals(1, payloadCount(output, "kata-analyze"));
      harness.engine.parseAnalysisLineForTest(info(100, 0.7));
      assertNoAnalysis(harness.board.getData());
      // Redo supersedes the pending retry as well. Only its exact position may resume analysis.
      javax.swing.SwingUtilities.invokeAndWait(harness.board::reedit);
      acknowledge(harness.engine, retryFence);
      String currentFence = awaitRawCommand(output, "name", 2);
      assertEquals(1, payloadCount(output, "kata-analyze"));
      assertTrue(harness.board.isEngineAlignmentPending());
      acknowledge(harness.engine, currentFence);
      awaitHistoryRestoreCompletion(harness.board);
      awaitRawCommand(output, "kata-analyze", 1);
      assertEquals(2, payloadCount(output, "kata-analyze"));
      assertEquals(3, payloadCount(output, "loadsgf"));
      assertNull(harness.frame.scheduledResume);
      assertEquals(rulesOverride, harness.frame.rulesFailurePromptCount > 0);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"none", "kifu", "rules", "reader", "generation"})
  void localRestartReconfirmsPositionAndFencesDelayedAnalysis(String replacement) throws Exception {
    try (Harness harness = Harness.open()) {
      harness.enableAutomaticResumeAfterLoad();
      boolean previousCanGo = LizzieFrame.canGoAfterload;
      try {
        harness.engine.isLoaded = false;
        harness.engine.commandLists.add("loadsgf");
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        drainKifuWorker(harness.frame);
        EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
        setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
        long token = beginKifuRestart(harness, tracker);
        ExactSnapshotRestoreProtocolFixture.Transport output =
            ExactSnapshotRestoreProtocolFixture.install(
                harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        harness.engine.installFreshCommandOutputForTest(output);
        harness.engine.advertiseCommandsForTest(
            List.of("name", "play", "undo", "stop", "kata-analyze", "loadsgf"));
        Lizzie.setPrimaryEngine(harness.engine);
        harness.engine.isLoaded = true;
        tracker.succeed(token, true, 0, "restarted", harness.engine);
        awaitKifuResume(harness.frame);
        assertTrue(LizzieFrame.canGoAfterload);
        assertEquals(1, payloadCount(output, "loadsgf"));
        assertEquals(0, payloadCount(output, "kata-analyze"));
        Runnable oldResume = harness.frame.scheduledResume;
        switch (replacement) {
          case "kifu" -> {
            harness.engine.isLoaded = false;
            harness.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
            javax.swing.SwingUtilities.invokeAndWait(
                harness.frame::synchronizeImportedSgfAfterParserLoad);
          }
          case "rules" -> harness.board.getHistory().publishExternalRules("Japanese");
          case "reader" -> harness.engine.installFreshCommandOutputForTest(output);
          case "generation" -> Lizzie.setPrimaryEngine(harness.engine);
          case "none" -> {}
          default -> throw new AssertionError(replacement);
        }
        javax.swing.SwingUtilities.invokeAndWait(oldResume);
        if (replacement.equals("none")) {
          awaitRawCommand(output, "kata-analyze", 0);
          assertEquals(1, payloadCount(output, "kata-analyze"));
        } else {
          assertFalse(harness.engine.isPondering());
          assertEquals(0, payloadCount(output, "kata-analyze"));
          if (replacement.equals("kifu")) assertFalse(LizzieFrame.canGoAfterload);
        }
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        LizzieFrame.canGoAfterload = previousCanGo;
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"keep", "exit-before-notification", "exit-after-notification", "exit-after-wait"})
  void localRestartReconfirmsImportAfterComparisonModeChoice(String modeChoice)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.enableAutomaticResumeAfterLoad();
      boolean previousCanGo = LizzieFrame.canGoAfterload;
      Leelaz mirror = new Leelaz("");
      try {
        Lizzie.config.extraMode = ExtraMode.Double_Engine;
        Lizzie.config.uiConfig = new org.json.JSONObject();
        mirror.started = true;
        mirror.isLoaded = true;
        mirror.isKatago = true;
        mirror.advertiseCommandsForTest(
            List.of("name", "play", "undo", "stop", "kata-analyze", "loadsgf"));
        Lizzie.leelaz2 = mirror;
        ExactSnapshotRestoreProtocolFixture.Transport mirrorOutput =
            ExactSnapshotRestoreProtocolFixture.install(
                mirror, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        harness.engine.isLoaded = false;
        harness.engine.commandLists.add("loadsgf");
        assertSame(mirror, harness.engine.activeComparisonEngine());
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        drainKifuWorker(harness.frame);
        EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
        setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
        ExactSnapshotRestoreProtocolFixture.Transport output =
            ExactSnapshotRestoreProtocolFixture.install(
                harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        long[] token = new long[1];
        javax.swing.SwingUtilities.invokeAndWait(
            () -> {
              Runnable exitComparison = () -> Lizzie.config.toggleExtraMode(0);
              if (modeChoice.equals("exit-before-notification")) {
                javax.swing.SwingUtilities.invokeLater(exitComparison);
              }
              token[0] = beginKifuRestart(harness, tracker);
              if (modeChoice.equals("exit-after-notification")) {
                javax.swing.SwingUtilities.invokeLater(exitComparison);
              }
              harness.engine.installFreshCommandOutputForTest(output);
              harness.engine.advertiseCommandsForTest(
                  List.of("name", "play", "undo", "stop", "kata-analyze", "loadsgf"));
              // Production publishes the successor generation before the queued notification runs.
              Lizzie.setPrimaryEngine(harness.engine);
              harness.engine.isLoaded = true;
            });
        drainKifuWorker(harness.frame);
        assertEquals(
            EngineManager.EngineSwitchUiPhase.SWITCHING,
            Lizzie.engineManager.engineSwitchUiSnapshot(true).phase());
        assertFalse(LizzieFrame.canGoAfterload);
        assertEquals(0, payloadCount(output, "loadsgf"));
        if (modeChoice.equals("exit-after-wait")) {
          javax.swing.SwingUtilities.invokeAndWait(() -> Lizzie.config.toggleExtraMode(0));
        }
        tracker.succeed(token[0], true, 0, "restarted", harness.engine);
        awaitKifuResume(harness.frame);
        assertTrue(LizzieFrame.canGoAfterload);
        assertEquals(1, harness.frame.scheduledResumeCount);
        assertEquals(1, payloadCount(output, "loadsgf"));
        assertEquals(modeChoice.equals("keep") ? 1 : 0, payloadCount(mirrorOutput, "loadsgf"));
        assertEquals(0, payloadCount(output, "kata-analyze"));
        javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
        awaitRawCommand(output, "kata-analyze", 0);
        assertEquals(1, payloadCount(output, "kata-analyze"));
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        mirror.started = false;
        mirror.isLoaded = false;
        LizzieFrame.canGoAfterload = previousCanGo;
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"kifu", "rules", "engine", "restart", "shutdown"})
  void queuedLocalRestartCannotTakeOverSuccessorContext(String replacement) throws Exception {
    try (Harness harness = Harness.open()) {
      boolean previousCanGo = LizzieFrame.canGoAfterload;
      try {
        harness.engine.isLoaded = false;
        harness.engine.commandLists.add("loadsgf");
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
        setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
        ExactSnapshotRestoreProtocolFixture.Transport output =
            ExactSnapshotRestoreProtocolFixture.install(
                harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        javax.swing.SwingUtilities.invokeAndWait(
            () -> {
              long token = beginKifuRestart(harness, tracker);
              switch (replacement) {
                case "kifu" -> {
                  harness.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
                  harness.frame.synchronizeImportedSgfAfterParserLoad();
                }
                case "rules" -> harness.board.getHistory().publishExternalRules("Japanese");
                case "engine" -> Lizzie.setPrimaryEngine(null);
                case "restart" -> tracker.begin(true, 0, "old", harness.engine, 0, "new", harness.engine);
                case "shutdown" -> harness.frame.shutdownKifuEngineSyncCoordinator();
                default -> throw new AssertionError(replacement);
              }
              if (!replacement.equals("kifu")) {
                tracker.succeed(token, true, 0, "retired", harness.engine);
              }
            });
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        assertFalse(LizzieFrame.canGoAfterload);
        assertEquals(0, payloadCount(output, "clear_board"));
        assertEquals(0, payloadCount(output, "loadsgf"));
        assertEquals(0, payloadCount(output, "kata-analyze"));
        assertEquals(0, harness.frame.scheduledResumeCount);
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        LizzieFrame.canGoAfterload = previousCanGo;
      }
    }
  }

  @Test
  void failedLocalRestartKeepsImportAndAnalysisGated() throws Exception {
    try (Harness harness = Harness.open()) {
      boolean previousCanGo = LizzieFrame.canGoAfterload;
      try {
        harness.engine.isLoaded = false;
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
        setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
        long token = beginKifuRestart(harness, tracker);
        tracker.fail(token, true, "restart confirmation failed");
        drainKifuWorker(harness.frame);
        javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
        assertFalse(LizzieFrame.canGoAfterload);
        assertFalse(harness.engine.isPondering());
        assertEquals(0, harness.frame.scheduledResumeCount);
        assertEquals(0, payloadCount(harness.transport, "kata-analyze"));
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        LizzieFrame.canGoAfterload = previousCanGo;
      }
    }
  }

  @Test
  void localRestartDoesNotInheritPreviousReaderRulesConsent() throws Exception {
    try (Harness harness = Harness.open()) {
      boolean previousCanGo = LizzieFrame.canGoAfterload;
      try {
        harness.engine.commandLists.add("loadsgf");
        harness.engine.isLoaded = false;
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
        harness.board.getHistory().publishExternalRules("Unsupported");
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        drainKifuWorker(harness.frame);
        assertEquals(1, harness.frame.rulesFailurePromptCount);
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
        EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
        setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
        long token = beginKifuRestart(harness, tracker);
        ExactSnapshotRestoreProtocolFixture.Transport output =
            ExactSnapshotRestoreProtocolFixture.install(
                harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        harness.engine.installFreshCommandOutputForTest(output);
        harness.engine.advertiseCommandsForTest(
            List.of("name", "play", "undo", "stop", "kata-analyze", "loadsgf"));
        Lizzie.setPrimaryEngine(harness.engine);
        harness.engine.isLoaded = true;
        tracker.succeed(token, true, 0, "restarted", harness.engine);
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (harness.frame.rulesFailurePromptCount < 2 && System.nanoTime() < deadline) {
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
          Thread.sleep(5L);
        }
        assertEquals(2, harness.frame.rulesFailurePromptCount);
        assertEquals(0, payloadCount(output, "loadsgf"));
        assertEquals(0, payloadCount(output, "kata-analyze"));
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
        javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
        awaitKifuResume(harness.frame);
        javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
        awaitRawCommand(output, "kata-analyze", 0);
        assertEquals(3, harness.frame.rulesFailurePromptCount);
        assertEquals(1, payloadCount(output, "loadsgf"));
        assertEquals(1, payloadCount(output, "kata-analyze"));
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        LizzieFrame.canGoAfterload = previousCanGo;
      }
    }
  }

  /**
   * The tests above enter the frame directly. This one runs the restart owner's own UI completion
   * installation, so the pending import also depends on EngineManager handing it the admitted token.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"explicit-restart", "ordinary-switch", "other-engine", "remote", "secondary"})
  void onlyAnExplicitLocalPrimaryRestartOwnerCarriesThePendingImport(String owner)
      throws Exception {
    try (Harness harness = Harness.open()) {
      harness.enableAutomaticResumeAfterLoad();
      boolean previousCanGo = LizzieFrame.canGoAfterload;
      try {
        harness.engine.isLoaded = false;
        harness.engine.commandLists.add("loadsgf");
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        drainKifuWorker(harness.frame);
        EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
        setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
        boolean main = !owner.equals("secondary");
        long token =
            tracker.begin(main, 0, "old", harness.engine, 0, "restart", harness.engine).token();
        long generationBeforePublication = Lizzie.capturePrimaryEngineGeneration(harness.engine);
        Leelaz target = harness.engine;
        Leelaz previous = harness.engine;
        switch (owner) {
          case "other-engine" -> previous = new Leelaz("");
          case "remote" -> {
            target = new Leelaz("");
            target.useRemoteCompute = true;
            previous = target;
          }
          case "explicit-restart", "ordinary-switch", "secondary" -> {}
          default -> throw new AssertionError(owner);
        }

        installRestartUiCompletion(
            target, previous, main, !owner.equals("ordinary-switch"), token);

        if (!owner.equals("explicit-restart")) {
          assertEquals(0, harness.frame.localRestartNotificationCount, owner);
          return;
        }
        assertEquals(1, harness.frame.localRestartNotificationCount);
        assertSame(harness.engine, harness.frame.localRestartEngine);
        assertEquals(generationBeforePublication, harness.frame.localRestartGeneration);
        assertSame(Lizzie.engineManager, harness.frame.localRestartManager);
        assertEquals(token, harness.frame.localRestartToken);

        ExactSnapshotRestoreProtocolFixture.Transport output =
            ExactSnapshotRestoreProtocolFixture.install(
                harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
        harness.engine.installFreshCommandOutputForTest(output);
        harness.engine.advertiseCommandsForTest(
            List.of("name", "play", "undo", "stop", "kata-analyze", "loadsgf"));
        Lizzie.setPrimaryEngine(harness.engine);
        harness.engine.isLoaded = true;
        tracker.succeed(token, true, 0, "restarted", harness.engine);
        awaitKifuResume(harness.frame);
        assertTrue(LizzieFrame.canGoAfterload);
        assertEquals(1, payloadCount(output, "loadsgf"));
        assertEquals(0, payloadCount(output, "kata-analyze"));
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        LizzieFrame.canGoAfterload = previousCanGo;
      }
    }
  }

  private static long beginKifuRestart(
      Harness harness, EngineManager.EngineSwitchUiTracker tracker) {
    long token = tracker.begin(true, 0, "old", harness.engine, 0, "restart", harness.engine).token();
    harness.frame.continueKifuSyncAfterLocalRestart(
        harness.engine, Lizzie.capturePrimaryEngineGeneration(harness.engine), Lizzie.engineManager, token);
    return token;
  }

  /**
   * Runs EngineManager's UI completion installation for an already submitted switch token, as a
   * restart or switch does before publishing its new primary. The returned completion is not run.
   * The lifecycle restore is built without an admission so it cannot lease the imported engine.
   */
  private static void installRestartUiCompletion(
      Leelaz target, Leelaz previous, boolean main, boolean explicitRestart, long token)
      throws Exception {
    Class<?> restoreType =
        Class.forName("featurecat.lizzie.analysis.EngineManager$PreparedLifecycleRestore");
    java.lang.reflect.Constructor<?> restoreConstructor =
        java.util.Arrays.stream(restoreType.getDeclaredConstructors())
            .filter(constructor -> constructor.getParameterCount() == 10)
            .findFirst()
            .orElseThrow();
    restoreConstructor.setAccessible(true);
    Object lifecycleRestore =
        restoreConstructor.newInstance(
            previous,
            target,
            null,
            new Object(),
            null,
            java.util.Optional.empty(),
            new ArrayList<>(),
            null,
            false,
            null);
    java.lang.reflect.Constructor<?> switchConstructor =
        java.util.Arrays.stream(EngineManager.PreparedEngineSwitch.class.getDeclaredConstructors())
            .filter(constructor -> constructor.getParameterCount() == 6)
            .findFirst()
            .orElseThrow();
    switchConstructor.setAccessible(true);
    Object preparedSwitch =
        switchConstructor.newInstance(
            target,
            previous,
            lifecycleRestore,
            null,
            explicitRestart,
            false);
    Method track =
        java.util.Arrays.stream(EngineManager.class.getDeclaredMethods())
            .filter(
                method ->
                    method.getName().equals("trackEngineSwitchUiCompletion")
                        && method.getParameterCount() == 6)
            .findFirst()
            .orElseThrow();
    track.setAccessible(true);
    track.invoke(
        Lizzie.engineManager, 0, main, target, preparedSwitch, (Runnable) () -> {}, token);
  }

  private static void awaitKifuResume(RecordingFrame frame) throws Exception {
    long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
    while (frame.scheduledResume == null && System.nanoTime() < deadline) {
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      Thread.sleep(5L);
    }
    assertNotNull(frame.scheduledResume, "restart must obtain a fresh import confirmation");
  }

  private static void awaitHistoryRestoreCompletion(Board board) throws Exception {
    long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
    while (board.isEngineAlignmentPending() && System.nanoTime() < deadline) {
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      Thread.sleep(5L);
    }
    assertFalse(board.isEngineAlignmentPending(), "history restore must confirm the exact position");
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  static java.util.concurrent.ScheduledExecutorService kifuExecutor(LizzieFrame frame)
      throws Exception {
    return (java.util.concurrent.ScheduledExecutorService) kifuCoordinatorField(frame, "executor");
  }

  private static Object kifuCoordinatorField(LizzieFrame frame, String name) throws Exception {
    Field field = LizzieFrame.class.getDeclaredField("kifuEngineSyncCoordinator");
    field.setAccessible(true);
    Object coordinator = field.get(frame);
    Field wanted = coordinator.getClass().getDeclaredField(name);
    wanted.setAccessible(true);
    return wanted.get(coordinator);
  }

  private static void drainKifuWorker(LizzieFrame frame) throws Exception {
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    kifuExecutor(frame).submit(() -> {}).get(2, TimeUnit.SECONDS);
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  @Test
  void failedImportedRulesKeepNavigationLocalUntilExplicitRestore() throws Exception {
    try (Harness harness = Harness.open()) {
      ExactSnapshotRestoreProtocolFixture.Transport output =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.commandLists.add("loadsgf");
      harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
      harness.board.getHistory().publishExternalRules("Unsupported");
      javax.swing.SwingUtilities.invokeAndWait(
          harness.frame::synchronizeImportedSgfAfterParserLoad);
      long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
      while (harness.frame.rulesFailurePromptCount == 0 && System.nanoTime() < deadline) {
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        Thread.sleep(5L);
      }
      assertEquals(1, harness.frame.rulesFailurePromptCount);
      harness.frame.rulesFailureChoice = javax.swing.JOptionPane.CLOSED_OPTION;
      javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
      assertEquals(2, harness.frame.rulesFailurePromptCount);
      assertFalse(harness.engine.isPondering());
      harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
      assertTrue(harness.board.previousMove(false));
      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertTrue(harness.board.nextMove(false));
      assertSame(harness.p1, harness.board.getHistory().getCurrentHistoryNode());
      assertEquals(0, payloadCount(output, "play"));
      assertEquals(0, payloadCount(output, "undo"));
      assertEquals(0, payloadCount(output, "clear_board"));
      javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
      assertEquals(3, harness.frame.rulesFailurePromptCount);
      assertFalse(harness.engine.isPondering());
      assertEquals(0, payloadCount(output, "clear_board"));
      harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
      javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
      deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
      while (harness.frame.scheduledResume == null && System.nanoTime() < deadline) {
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        Thread.sleep(5L);
      }
      assertEquals(4, harness.frame.rulesFailurePromptCount);
      assertNotNull(harness.frame.scheduledResume);
      harness.frame.scheduledResume.run();
      awaitRawCommand(output, "kata-analyze", 0);
      assertEquals(1, payloadCount(output, "clear_board"));
      assertEquals(1, payloadCount(output, "kata-analyze"));
      assertEquals(
          BoardHistoryList.SessionRulesKind.INVALID,
          harness.board.getHistory().captureSessionRules().kind());
      assertFalse(harness.engine.engineRulesResult().isConfirmed());
      assertTrue(harness.board.previousMove(false));
      assertEquals(1, payloadCount(output, "undo"));
      harness.frame.shutdownKifuEngineSyncCoordinator();
    }
  }

  @Test
  void declinedRulesFailureRequiresFreshConsentAfterComparisonChanges() throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config.uiConfig = new org.json.JSONObject();
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      ExactSnapshotRestoreProtocolFixture.Transport primaryTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Leelaz mirror = new Leelaz("");
      mirror.started = true;
      mirror.isLoaded = true;
      mirror.isKatago = true;
      mirror.commandLists.addAll(List.of("name", "kata-set-rules", "kata-get-rules", "loadsgf"));
      setField(mirror, "endGetCommandList", true);
      Lizzie.leelaz2 = mirror;
      ExactSnapshotRestoreProtocolFixture.Transport mirrorTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              mirror, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Leelaz replacement = new Leelaz("");
      replacement.started = true;
      replacement.isLoaded = true;
      replacement.isKatago = true;
      replacement.commandLists.addAll(mirror.commandLists);
      setField(replacement, "endGetCommandList", true);
      ExactSnapshotRestoreProtocolFixture.Transport replacementTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              replacement, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      try {
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
        BoardHistoryList.SessionRulesTarget target =
            harness.board.getHistory().publishExternalRules("Unsupported");
        javax.swing.SwingUtilities.invokeAndWait(
            harness.frame::synchronizeImportedSgfAfterParserLoad);
        awaitPrompts(harness.frame, 1);
        assertEquals(1, harness.frame.rulesFailurePromptCount);
        Lizzie.leelaz2 = replacement;
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.CLOSED_OPTION;
        javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
        awaitPrompts(harness.frame, 2);
        assertEquals(2, harness.frame.rulesFailurePromptCount);
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
        javax.swing.SwingUtilities.invokeAndWait(() -> Lizzie.config.toggleExtraMode(0));
        javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
        awaitPrompts(harness.frame, 3);
        assertEquals(3, harness.frame.rulesFailurePromptCount);
        assertEquals(0, payloadCount(primaryTransport, "clear_board"));
        assertFalse(harness.engine.isPondering());
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
        javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (harness.frame.scheduledResume == null && System.nanoTime() < deadline) {
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
          Thread.sleep(5L);
        }
        assertEquals(4, harness.frame.rulesFailurePromptCount);
        assertNotNull(harness.frame.scheduledResume);
        harness.frame.scheduledResume.run();
        awaitRawCommand(primaryTransport, "kata-analyze", 0);
        assertEquals(1, payloadCount(primaryTransport, "clear_board"));
        assertEquals(1, payloadCount(primaryTransport, "kata-analyze"));
        assertEquals(0, payloadCount(mirrorTransport, "clear_board"));
        assertEquals(0, payloadCount(mirrorTransport, "kata-analyze"));
        assertEquals(0, payloadCount(primaryTransport, "kata-set-rules"));
        assertEquals(0, payloadCount(primaryTransport, "kata-get-rules"));
        assertEquals(0, payloadCount(mirrorTransport, "kata-set-rules"));
        assertEquals(0, payloadCount(mirrorTransport, "kata-get-rules"));
        assertEquals(0, payloadCount(replacementTransport, "clear_board"));
        assertEquals(0, payloadCount(replacementTransport, "kata-analyze"));
        assertEquals(0, payloadCount(replacementTransport, "kata-set-rules"));
        assertEquals(0, payloadCount(replacementTransport, "kata-get-rules"));
        assertSame(target, harness.board.getHistory().captureSessionRules());
        assertFalse(harness.engine.engineRulesResult().isConfirmed());
        assertTrue(harness.board.previousMove(false));
        assertEquals(1, payloadCount(primaryTransport, "undo"));
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        mirror.started = false;
        mirror.isLoaded = false;
        replacement.started = false;
        replacement.isLoaded = false;
      }
    }
  }

  @Test
  void comparisonExitDuringExplicitRulesOverrideRequiresFreshConsentAndRestoresPrimary()
      throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config.uiConfig = new org.json.JSONObject();
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      ExactSnapshotRestoreProtocolFixture.Transport primaryTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Leelaz mirror = new Leelaz("");
      mirror.started = true;
      mirror.isLoaded = true;
      mirror.isKatago = true;
      mirror.commandLists.addAll(List.of("name", "kata-set-rules", "kata-get-rules", "loadsgf"));
      setField(mirror, "endGetCommandList", true);
      Lizzie.leelaz2 = mirror;
      ExactSnapshotRestoreProtocolFixture.Transport mirrorTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              mirror,
              command ->
                  command.equals("clear_board")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      try {
        BoardHistoryList history = harness.board.getHistory();
        BoardHistoryList.SessionRulesTarget target = history.publishExternalRules("unknown-rules");
        setField(harness.frame, "pendingKifuEngineSyncRoot", harness.p0);
        // As whoever submits an import does.
        harness.board.requireEngineAlignment();
        Method submit =
            LizzieFrame.class.getDeclaredMethod(
                "submitKifuEngineSync",
                BoardHistoryNode.class,
                BoardHistoryList.SessionRulesTarget.class,
                Leelaz.class,
                long.class,
                Leelaz.class,
                int.class,
                Runnable.class);
        submit.setAccessible(true);
        submit.invoke(
            harness.frame,
            harness.p0,
            target,
            harness.engine,
            Lizzie.capturePrimaryEngineGeneration(harness.engine),
            mirror,
            0,
            (Runnable) harness.engine::ponder);
        String pendingClear = awaitRawCommand(mirrorTransport, "clear_board", 0);
        assertEquals(1, harness.frame.rulesFailurePromptCount);
        assertEquals(0, payloadCount(primaryTransport, "kata-analyze"));
        javax.swing.SwingUtilities.invokeAndWait(() -> Lizzie.config.toggleExtraMode(0));
        acknowledge(mirror, pendingClear);
        awaitRawCommand(primaryTransport, "clear_board", 1);
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (harness.frame.scheduledResume == null && System.nanoTime() < deadline) {
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
          Thread.sleep(5L);
        }
        assertNotNull(harness.frame.scheduledResume);
        assertEquals(2, harness.frame.rulesFailurePromptCount);
        assertEquals(1, harness.frame.scheduledResumeCount);
        harness.frame.scheduledResume.run();
        awaitRawCommand(primaryTransport, "kata-analyze", 0);
        assertEquals(1, payloadCount(primaryTransport, "kata-analyze"));
        assertEquals(0, payloadCount(mirrorTransport, "kata-analyze"));
        assertEquals(1, payloadCount(mirrorTransport, "clear_board"));
        assertEquals(0, payloadCount(primaryTransport, "kata-set-rules"));
        assertEquals(0, payloadCount(primaryTransport, "kata-get-rules"));
        assertEquals(0, payloadCount(mirrorTransport, "kata-set-rules"));
        assertEquals(0, payloadCount(mirrorTransport, "kata-get-rules"));
        assertSame(target, history.captureSessionRules());
        assertFalse(harness.engine.engineRulesResult().isConfirmed());
      } finally {
        harness.frame.shutdownKifuEngineSyncCoordinator();
        mirror.started = false;
        mirror.isLoaded = false;
      }
    }
  }

  @Test
  void leavingComparisonDuringManualRulesConvergenceRestoresRemainingPrimary() throws Exception {
    assertComparisonExitRestoresPrimary(false, () -> Lizzie.config.toggleExtraMode(0));
  }

  @Test
  void aSecondaryThatEndsDuringManualRulesConvergenceRestoresRemainingPrimary() throws Exception {
    assertComparisonExitRestoresPrimary(false, () -> Lizzie.leelaz2.normalQuit());
  }

  @Test
  void leavingComparisonBeforeQueuedCompletionResumesRemainingPrimary() throws Exception {
    assertComparisonExitRestoresPrimary(true, () -> Lizzie.config.toggleExtraMode(0));
  }

  @Test
  void aSecondaryThatEndsBeforeQueuedCompletionResumesRemainingPrimary() throws Exception {
    assertComparisonExitRestoresPrimary(true, () -> Lizzie.leelaz2.normalQuit());
  }

  private void assertComparisonExitRestoresPrimary(
      boolean exitBeforeEdtCompletion, Runnable exit) throws Exception {
    try (Harness harness = Harness.open()) {
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.config.uiConfig = new org.json.JSONObject();
      KataGoRules rules = KataGoRules.parse("Japanese").orElseThrow();
      harness.engine.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules", "loadsgf"));
      ExactSnapshotRestoreProtocolFixture.Transport primaryTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              harness.engine,
              command ->
                  command.equals("kata-get-rules")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.queryEngineRulesOperation();
      String primaryQuery = awaitRawCommand(primaryTransport, "kata-get-rules", 0);
      harness.engine.dispatchReaderLineForTest(
          "=" + primaryQuery.substring(0, primaryQuery.indexOf(' ')) + " " + rules.toGtpArgument());
      assertTrue(harness.engine.engineRulesResult().isConfirmed());

      Leelaz mirror = new Leelaz("");
      mirror.started = true;
      mirror.isLoaded = true;
      mirror.isKatago = true;
      mirror.commandLists.addAll(List.of("name", "kata-set-rules", "kata-get-rules", "loadsgf"));
      setField(mirror, "endGetCommandList", true);
      Lizzie.leelaz2 = mirror;
      ExactSnapshotRestoreProtocolFixture.Transport mirrorTransport =
          ExactSnapshotRestoreProtocolFixture.install(
              mirror,
              command ->
                  command.equals("kata-get-rules")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      CountDownLatch exitEventEntered = new CountDownLatch(1);
      CountDownLatch allowExit = new CountDownLatch(1);
      AtomicReference<Throwable> exitFailure = new AtomicReference<>();
      try {
        BoardHistoryList history = harness.board.getHistory();
        BoardHistoryList.ManualRulesIntent intent = history.beginManualRulesIntent();
        BoardHistoryList.SessionRulesTarget target =
            history.publishManualRulesIfCurrent(intent, rules).orElseThrow();
        harness.frame.synchronizeManualRulesAfterSelection(
            history,
            target,
            intent,
            harness.engine,
            Lizzie.capturePrimaryEngineGeneration(harness.engine));
        String mirrorQuery = awaitRawCommand(mirrorTransport, "kata-get-rules", 0);
        if (exitBeforeEdtCompletion) {
          javax.swing.SwingUtilities.invokeLater(
              () -> {
                exitEventEntered.countDown();
                try {
                  assertTrue(allowExit.await(3, TimeUnit.SECONDS));
                  exit.run();
                } catch (Throwable failure) {
                  exitFailure.set(failure);
                }
              });
          assertTrue(exitEventEntered.await(2, TimeUnit.SECONDS));
        } else {
          exit.run();
        }
        mirror.dispatchReaderLineForTest(
            "=" + mirrorQuery.substring(0, mirrorQuery.indexOf(' ')) + " " + rules.toGtpArgument());
        if (exitBeforeEdtCompletion) {
          Field coordinatorField = LizzieFrame.class.getDeclaredField("kifuEngineSyncCoordinator");
          coordinatorField.setAccessible(true);
          Object coordinator = coordinatorField.get(harness.frame);
          Field executorField = coordinator.getClass().getDeclaredField("executor");
          executorField.setAccessible(true);
          java.util.concurrent.ScheduledExecutorService executor =
              (java.util.concurrent.ScheduledExecutorService) executorField.get(coordinator);
          executor.submit(() -> {}).get(2, TimeUnit.SECONDS);
          allowExit.countDown();
        }

        awaitRawCommand(primaryTransport, "clear_board", 0);
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (harness.frame.scheduledResume == null && System.nanoTime() < deadline) {
          javax.swing.SwingUtilities.invokeAndWait(() -> {});
          Thread.sleep(5L);
        }
        assertNotNull(harness.frame.scheduledResume);
        assertEquals(1, harness.frame.scheduledResumeCount);
        assertSame(target, history.captureSessionRules());
        assertEquals(0, payloadCount(primaryTransport, "kata-set-rules"));
        assertEquals(1, payloadCount(mirrorTransport, "kata-set-rules"));
        assertEquals(exitBeforeEdtCompletion ? 1 : 0, payloadCount(mirrorTransport, "clear_board"));
        assertEquals(null, exitFailure.get());
      } finally {
        allowExit.countDown();
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        harness.frame.shutdownKifuEngineSyncCoordinator();
        mirror.started = false;
        mirror.isLoaded = false;
      }
    }
  }

  /**
   * What waits for a confirmed import runs once if both engines are as they were, or if only the
   * other one has ended. A new process or another engine knows nothing of the import.
   */
  @ParameterizedTest
  @CsvSource({
    "is unchanged, false, 1", "is turned off, false, 1", "has just died, false, 1",
    "runs again, false, 0", "is another one, false, 0", "has another record, false, 0",
    "has a new primary, false, 0",
    "is unchanged, true, 1", "is turned off, true, 1", "has just died, true, 1",
    "runs again, true, 0", "is another one, true, 0", "has another record, true, 0"
  })
  void aConfirmedImportGoesOnWithoutASecondaryThatHasEnded(
      String pair, boolean acceptedRules, int runs) throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      if (acceptedRules) harness.board.getHistory().publishExternalRules("Unsupported");
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      awaitKifuResume(harness.frame);
      switch (pair) {
        case "has another record" ->
            harness.board.setHistory(new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE)));
        case "has a new primary" -> run(harness.engine);
        default -> changeSecondary(pair);
      }
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      drainKifuWorker(harness.frame);
      assertEquals(runs, ran.get());
      assertEquals(1, harness.frame.scheduledResumeCount);
      assertEquals(acceptedRules ? 1 : 0, harness.frame.rulesFailurePromptCount);
    }
  }

  /** It has not confirmed the import, and what waits for that needs both. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aConfirmedImportIsConfirmedAgainWithASecondaryThatHasStarted(boolean acceptedRules)
      throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      changeSecondary("is turned off");
      if (acceptedRules) harness.board.getHistory().publishExternalRules("Unsupported");
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      awaitKifuResume(harness.frame);
      Runnable first = harness.frame.scheduledResume;
      harness.frame.scheduledResume = null;
      ExactSnapshotRestoreProtocolFixture.Transport secondary = changeSecondary("runs again");
      javax.swing.SwingUtilities.invokeAndWait(first);
      assertEquals(0, ran.get());
      awaitKifuResume(harness.frame);
      assertEquals(1, payloadCount(secondary, "loadsgf"));
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(1, ran.get());
      assertEquals(2, harness.frame.scheduledResumeCount);
      // The rules were accepted for the primary alone.
      assertEquals(acceptedRules ? 2 : 0, harness.frame.rulesFailurePromptCount);
    }
  }

  /** It would bring the engines to a position that nothing waits for any more. */
  @ParameterizedTest
  @CsvSource({
    "the move is taken back, true, false", "the primary runs again, true, false",
    "the move is taken back, true, true", "the primary runs again, true, true",
    "the move is taken back, false, false", "the primary runs again, false, false"
  })
  void anOutdatedImportIsNotConfirmedAgainWithASecondaryThatHasStarted(
      String change, boolean starts, boolean acceptedRules) throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      changeSecondary("is turned off");
      if (acceptedRules) harness.board.getHistory().publishExternalRules("Unsupported");
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      awaitKifuResume(harness.frame);
      if (change.equals("the primary runs again")) run(harness.engine);
      else assertTrue(harness.board.previousMove(false));
      if (starts) changeSecondary("runs again");
      long submitted = kifuSubmissions(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(submitted, kifuSubmissions(harness.frame));
      assertEquals(0, ran.get());
    }
  }

  /** Each change is followed once, and what waits for the import runs once in the end. */
  @ParameterizedTest
  @CsvSource({"false, 1", "false, 2", "true, 1", "true, 2"})
  void anImportFollowsASecondaryThatComesAndGoes(boolean acceptedRules, int changes)
      throws Exception {
    try (Harness harness = Harness.open()) {
      ExactSnapshotRestoreProtocolFixture.Transport primary = beginPair(harness);
      if (acceptedRules) harness.board.getHistory().publishExternalRules("Unsupported");
      harness.engine.isLoaded = false;
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      drainKifuWorker(harness.frame);
      ExactSnapshotRestoreProtocolFixture.Transport secondary = null;
      for (int change = 0; change < changes; change++) {
        for (String how : List.of("has just died", "runs again")) {
          long submitted = kifuSubmissions(harness.frame);
          ExactSnapshotRestoreProtocolFixture.Transport output = changeSecondary(how);
          if (output != null) secondary = output;
          awaitKifuSubmissionAfter(harness.frame, submitted);
          for (int i = 0; i < 5; i++) drainKifuWorker(harness.frame);
          assertEquals(submitted + 1, kifuSubmissions(harness.frame), how);
        }
      }
      assertNull(harness.frame.scheduledResume);
      harness.engine.isLoaded = true;
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      drainKifuWorker(harness.frame);
      assertEquals(1, ran.get());
      assertEquals(1, harness.frame.scheduledResumeCount);
      assertEquals(acceptedRules ? 1 : 0, harness.frame.rulesFailurePromptCount);
      assertEquals(1, payloadCount(primary, "loadsgf"));
      assertEquals(1, payloadCount(secondary, "loadsgf"));
    }
  }

  /** The user accepted them for this pair, and neither half of it is new. */
  @Test
  void acceptedRulesAreNotAskedAboutAgainWhenTheSecondaryComesAndGoes() throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      AtomicBoolean loads = new AtomicBoolean();
      ExactSnapshotRestoreProtocolFixture.Transport primary =
          run(
              harness.engine,
              command ->
                  command.startsWith("loadsgf") && !loads.get()
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      ExactSnapshotRestoreProtocolFixture.Transport secondary = run(Lizzie.leelaz2);
      harness.board.getHistory().publishExternalRules("Unsupported");
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      List<String> changes =
          List.of("has just died", "runs again", "has just died", "runs again");
      for (int i = 0; i < changes.size(); i++) {
        String load = awaitRawCommand(primary, "loadsgf", i);
        assertEquals(i + 1, payloadCount(primary, "loadsgf"));
        if (changes.get(i).equals("has just died")) {
          // The import waits longer than this test for a reply that the secondary still owes.
          awaitRawCommand(secondary, "loadsgf", 0);
          secondary.awaitResponses();
        }
        ExactSnapshotRestoreProtocolFixture.Transport output = changeSecondary(changes.get(i));
        if (output != null) secondary = output;
        loads.set(i == changes.size() - 1);
        acknowledge(harness.engine, load);
      }
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      drainKifuWorker(harness.frame);
      assertEquals(changes.size() + 1, payloadCount(primary, "loadsgf"));
      assertEquals(1, harness.frame.rulesFailurePromptCount);
      assertEquals(1, ran.get());
      assertEquals(1, harness.frame.scheduledResumeCount);
    }
  }

  /** It has no reader to tell its process by. The import waits for it at the usual intervals. */
  @Test
  void anImportWaitsForASecondaryThatHasNoProcessYet() throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      changeSecondary("is turned off");
      harness.engine.isLoaded = false;
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      drainKifuWorker(harness.frame);
      long submitted = kifuSubmissions(harness.frame);
      Lizzie.leelaz2 = new Leelaz("");
      assertSame(Lizzie.leelaz2, harness.engine.activeComparisonEngine());
      awaitKifuSubmissionAfter(harness.frame, submitted);
      for (int i = 0; i < 20; i++) drainKifuWorker(harness.frame);
      assertEquals(submitted + 1, kifuSubmissions(harness.frame));
      ExactSnapshotRestoreProtocolFixture.Transport secondary = run(Lizzie.leelaz2);
      harness.engine.isLoaded = true;
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(1, ran.get());
      assertEquals(1, payloadCount(secondary, "loadsgf"));
    }
  }

  /** The answer is about the primary. Only an engine that was not there yet is asked about again. */
  @ParameterizedTest
  @CsvSource({
    "yes, is unchanged, 1", "yes, is turned off, 1", "yes, has just died, 1",
    "yes, runs again, 2", "yes, starts, 2",
    "no, is unchanged, 1", "no, is turned off, 1", "no, has just died, 1",
    "no, runs again, 1", "no, starts, 1"
  })
  void theAnswerAboutTheRulesOutlivesTheSecondary(String answer, String pair, int prompts)
      throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      if (pair.equals("starts")) changeSecondary("is turned off");
      harness.board.getHistory().publishExternalRules("Unsupported");
      boolean yes = answer.equals("yes");
      harness.frame.rulesFailureChoice =
          yes ? javax.swing.JOptionPane.YES_OPTION : javax.swing.JOptionPane.NO_OPTION;
      harness.frame.duringRulesFailurePrompt =
          () -> changeSecondary(pair.equals("starts") ? "runs again" : pair);
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      if (yes) {
        awaitKifuResume(harness.frame);
        javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      } else {
        awaitPrompts(harness.frame, 1);
      }
      drainKifuWorker(harness.frame);
      assertEquals(prompts, harness.frame.rulesFailurePromptCount);
      assertEquals(yes ? 1 : 0, ran.get());
      Field paused = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
      paused.setAccessible(true);
      assertEquals(!yes, paused.getBoolean(harness.frame));
      if (yes) return;
      // The user can still change that answer.
      harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
      javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
      awaitKifuResume(harness.frame);
      assertEquals(2, harness.frame.rulesFailurePromptCount);
    }
  }

  /** The primary has the rules. What the former secondary did not take says nothing about it. */
  @ParameterizedTest
  @CsvSource({
    "before the import, is another one, 0", "during the question, is another one, 1",
    "after no, is another one, 1", "during the question, is turned off, 1",
    "after no, is turned off, 1"
  })
  void rulesThatOneSecondaryRefusedAreGivenToTheNext(String when, String pair, int prompts)
      throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      ExactSnapshotRestoreProtocolFixture.Transport primary = runWithRules(harness.engine, true);
      runWithRules(Lizzie.leelaz2, false);
      ExactSnapshotRestoreProtocolFixture.Transport[] next = {null};
      Runnable change =
          () -> {
            changeSecondary(pair);
            if (pair.equals("is another one")) next[0] = runWithRules(Lizzie.leelaz2, true);
          };
      harness.board.getHistory().publishExternalRules("Japanese");
      if (when.equals("before the import")) change.run();
      if (when.equals("during the question")) harness.frame.duringRulesFailurePrompt = change;
      if (when.equals("after no")) {
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
      }
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      if (when.equals("after no")) {
        awaitPrompts(harness.frame, 1);
        change.run();
        harness.frame.rulesFailureChoice = javax.swing.JOptionPane.YES_OPTION;
        javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
      }
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(prompts, harness.frame.rulesFailurePromptCount);
      // After "no" it is the analysis that waits, not the import.
      assertEquals(when.equals("after no") ? 0 : 1, ran.get());
      assertEquals(1, payloadCount(primary, "loadsgf"));
      if (next[0] == null) return;
      assertEquals(1, payloadCount(next[0], "kata-set-rules"));
      assertEquals(1, payloadCount(next[0], "loadsgf"));
      assertNotNull(Lizzie.leelaz2.confirmedSessionRulesResult());
    }
  }

  /** The start of an engine asks about the rules as well. */
  @Test
  void aSecondaryWhoseStartAskedAboutTheRulesIsNotAskedAboutAgain() throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      BoardHistoryList history = harness.board.getHistory();
      BoardHistoryList.SessionRulesTarget target = history.publishExternalRules("Unsupported");
      harness.frame.duringRulesFailurePrompt =
          () -> {
            changeSecondary("is another one");
            // This is what LizzieFrame.requestLifecycleRulesOverride does after "yes".
            history.authorizeAnalysisWithCurrentRules(
                target,
                harness.engine,
                Lizzie.capturePrimaryEngineGeneration(harness.engine),
                Lizzie.leelaz2);
          };
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(1, harness.frame.rulesFailurePromptCount);
      assertEquals(1, ran.get());
    }
  }

  /** Otherwise the primary could go on with rules that the user has refused in the end. */
  @Test
  void aLaterNoTakesBackWhatWasAcceptedForThePrimary() throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      BoardHistoryList history = harness.board.getHistory();
      BoardHistoryList.SessionRulesTarget target = history.publishExternalRules("Unsupported");
      harness.frame.duringRulesFailurePrompt =
          () -> {
            changeSecondary("is another one");
            harness.frame.duringRulesFailurePrompt =
                () -> harness.frame.rulesFailureChoice = javax.swing.JOptionPane.NO_OPTION;
          };
      importRecord(harness, () -> {});
      awaitPrompts(harness.frame, 2);
      assertEquals(2, harness.frame.rulesFailurePromptCount);
      assertFalse(
          history.permitsAnalysisWithCurrentRules(
              target, harness.engine, Lizzie.capturePrimaryEngineGeneration(harness.engine), null));
    }
  }

  /** Its failure says nothing about the primary, which takes the rules. */
  @Test
  void aSecondaryThatEndsWhileItTakesTheRulesLeavesNoQuestion() throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      KataGoRules rules = KataGoRules.parse("Japanese").orElseThrow();
      ExactSnapshotRestoreProtocolFixture.Transport primary =
          run(
              harness.engine,
              command ->
                  command.equals("kata-get-rules")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.engine.queryEngineRulesOperation();
      String query = awaitRawCommand(primary, "kata-get-rules", 0);
      harness.engine.dispatchReaderLineForTest(
          "=" + query.substring(0, query.indexOf(' ')) + " " + rules.toGtpArgument());
      ExactSnapshotRestoreProtocolFixture.Transport secondary =
          run(
              Lizzie.leelaz2,
              command ->
                  command.startsWith("kata-set-rules")
                      ? null
                      : ExactSnapshotRestoreProtocolFixture.Response.success());
      harness.board.getHistory().publishManualRules(rules);
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      String set = awaitRawCommand(secondary, "kata-set-rules", 0);
      changeSecondary("is turned off");
      Lizzie.leelaz2.dispatchReaderLineForTest("?" + set.substring(0, set.indexOf(' ')) + " ends");
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(0, harness.frame.rulesFailurePromptCount);
      assertEquals(1, ran.get());
    }
  }

  /** The import waits for a primary that restarts, and that is all it waits for. */
  @ParameterizedTest
  @CsvSource({
    "is turned off, 0", "has just died, 0", "runs again, 1", "starts, 1"
  })
  void anImportThatWaitsForARestartedPrimaryFollowsTheSecondary(String pair, int secondaryLoads)
      throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      if (pair.equals("starts")) changeSecondary("is turned off");
      harness.engine.isLoaded = false;
      AtomicInteger ran = new AtomicInteger();
      importRecord(harness, ran::incrementAndGet);
      drainKifuWorker(harness.frame);
      EngineManager.EngineSwitchUiTracker tracker = new EngineManager.EngineSwitchUiTracker();
      setField(Lizzie.engineManager, "engineSwitchUiTracker", tracker);
      long token = beginKifuRestart(harness, tracker);
      ExactSnapshotRestoreProtocolFixture.Transport primary = run(harness.engine);
      Lizzie.setPrimaryEngine(harness.engine);
      drainKifuWorker(harness.frame);
      ExactSnapshotRestoreProtocolFixture.Transport secondary =
          changeSecondary(pair.equals("starts") ? "runs again" : pair);
      drainKifuWorker(harness.frame);
      tracker.succeed(token, true, 0, "restarted", harness.engine);
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(1, ran.get());
      assertEquals(1, harness.frame.scheduledResumeCount);
      assertEquals(1, payloadCount(primary, "loadsgf"));
      assertEquals(secondaryLoads, secondary == null ? 0 : payloadCount(secondary, "loadsgf"));
    }
  }

  @Test
  void anImportThatWaitsForARemotePrimaryFollowsTheSecondary() throws Exception {
    try (Harness harness = Harness.open()) {
      beginPair(harness);
      changeSecondary("is turned off");
      harness.engine.useRemoteCompute = true;
      setField(harness.frame, "pendingKifuEngineSyncRoot", harness.p0);
      Method resume =
          LizzieFrame.class.getDeclaredMethod(
              "resumeKifuSyncAfterRemoteReconnect",
              BoardHistoryNode.class,
              BoardHistoryList.SessionRulesTarget.class,
              Leelaz.class,
              long.class,
              Leelaz.class,
              int.class,
              Runnable.class);
      resume.setAccessible(true);
      changeSecondary("runs again");
      AtomicInteger ran = new AtomicInteger();
      assertEquals(
          true,
          resume.invoke(
              harness.frame,
              harness.p0,
              harness.board.getHistory().captureSessionRules(),
              harness.engine,
              Lizzie.capturePrimaryEngineGeneration(harness.engine),
              null,
              0,
              (Runnable) ran::incrementAndGet));
      awaitKifuResume(harness.frame);
      javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      assertEquals(1, ran.get());
    }
  }

  /** The harness has a second engine then, and both answer every command. Returns the primary's. */
  private static ExactSnapshotRestoreProtocolFixture.Transport beginPair(Harness harness)
      throws Exception {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Lizzie.leelaz2 = new Leelaz("");
    run(Lizzie.leelaz2);
    ExactSnapshotRestoreProtocolFixture.Transport primary = run(harness.engine);
    assertSame(Lizzie.leelaz2, harness.engine.activeComparisonEngine());
    return primary;
  }

  /** In a new process. */
  private static ExactSnapshotRestoreProtocolFixture.Transport run(Leelaz engine) {
    return run(engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
  }

  private static ExactSnapshotRestoreProtocolFixture.Transport run(
      Leelaz engine, ExactSnapshotRestoreProtocolFixture.CommandBehavior behavior) {
    ExactSnapshotRestoreProtocolFixture.Transport output =
        ExactSnapshotRestoreProtocolFixture.install(engine, true, behavior);
    engine.advertiseCommandsForTest(
        List.of(
            "name", "play", "undo", "stop", "kata-analyze", "loadsgf", "kata-set-rules",
            "kata-get-rules"));
    engine.isKatago = true;
    engine.started = true;
    engine.isLoaded = true;
    return output;
  }

  /** It begins with Chinese rules, and takes or refuses others. */
  private static ExactSnapshotRestoreProtocolFixture.Transport runWithRules(
      Leelaz engine, boolean takes) {
    java.util.concurrent.atomic.AtomicReference<String> rules =
        new java.util.concurrent.atomic.AtomicReference<>("Chinese");
    return run(
        engine,
        command -> {
          if (command.equals("kata-get-rules")) {
            return ExactSnapshotRestoreProtocolFixture.Response.success(
                KataGoRules.parse(rules.get()).orElseThrow().toGtpArgument());
          }
          if (command.startsWith("kata-set-rules")) {
            if (!takes) return ExactSnapshotRestoreProtocolFixture.Response.error("refused");
            rules.set("Japanese");
          }
          return ExactSnapshotRestoreProtocolFixture.Response.success();
        });
  }

  private static ExactSnapshotRestoreProtocolFixture.Transport changeSecondary(String how) {
    Leelaz secondary = Lizzie.leelaz2;
    switch (how) {
      case "is unchanged" -> {}
      case "is turned off" -> secondary.normalQuit();
      case "has just died" -> {
        try {
          setField(secondary.engineIncarnationToken(), "terminated", true);
        } catch (Exception failure) {
          throw new AssertionError(failure);
        }
      }
      case "runs again" -> {
        return run(secondary);
      }
      case "is another one" -> {
        try {
          Lizzie.leelaz2 = new Leelaz("");
        } catch (java.io.IOException failure) {
          throw new AssertionError(failure);
        }
        return run(Lizzie.leelaz2);
      }
      default -> throw new AssertionError(how);
    }
    return null;
  }

  private static void importRecord(Harness harness, Runnable ready) throws Exception {
    Method submit =
        LizzieFrame.class.getDeclaredMethod(
            "scheduleEngineSyncAndResumeAfterKifuLoad", int.class, Runnable.class);
    submit.setAccessible(true);
    javax.swing.SwingUtilities.invokeAndWait(
        () -> {
          try {
            submit.invoke(harness.frame, 0, ready);
          } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
          }
        });
  }

  /** How often a request was made that brings the engines to an import. */
  private static long kifuSubmissions(LizzieFrame frame) throws Exception {
    return ((java.util.concurrent.atomic.AtomicLong) kifuCoordinatorField(frame, "generation"))
        .get();
  }

  private static void awaitKifuSubmissionAfter(LizzieFrame frame, long submitted)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (kifuSubmissions(frame) == submitted && System.nanoTime() < deadline) Thread.sleep(5L);
    assertTrue(kifuSubmissions(frame) > submitted, "the import does not follow the secondary");
  }

  private static void awaitPrompts(RecordingFrame frame, int count) throws Exception {
    long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
    while (frame.rulesFailurePromptCount < count && System.nanoTime() < deadline) Thread.sleep(5L);
    // It is counted before it is answered.
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  @Test
  void userPauseCancelsSelectedAnalysisBeforeWriteAndAllowsLaterResume() throws Exception {
    try (Harness harness = Harness.open()) {
      Field lockField =
          EngineManager.class.getDeclaredField("ENGINE_GAME_ANALYSIS_OUTPUT_MUTATION_LOCK");
      lockField.setAccessible(true);
      ReentrantLock writeAdmission = (ReentrantLock) lockField.get(null);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread writer =
          new Thread(
              () -> {
                try {
                  harness.engine.ponder();
                } catch (Throwable thrown) {
                  failure.set(thrown);
                }
              },
              "selected-analysis-pause-regression");
      writeAdmission.lock();
      try {
        writer.start();
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
        while (!writeAdmission.hasQueuedThread(writer) && System.nanoTime() < deadline) {
          Thread.sleep(1L);
        }
        assertTrue(writeAdmission.hasQueuedThread(writer), "writer must reach physical admission");
        assertTrue(harness.transport.commands().isEmpty());
        harness.engine.pauseForAnalysisControl(() -> harness.frame.userAnalysisPaused = true);
      } finally {
        writeAdmission.unlock();
        writer.join(TimeUnit.SECONDS.toMillis(2));
      }
      assertFalse(writer.isAlive());
      assertEquals(null, failure.get());
      assertEquals(0, payloadCount(harness.transport, "kata-analyze"));
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "stop", 0));
      harness.frame.userAnalysisPaused = false;
      harness.engine.ponder();
      awaitRawCommand(harness.transport, "kata-analyze", 0);
      assertEquals(1, payloadCount(harness.transport, "kata-analyze"));
    }
  }

  @Test
  void userPauseCancelsAnalysisRequestedDuringBranchRestore() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory target = exactBranchRestoreHistory();
      harness.board.setHistory(target.history);
      startPonder(harness);
      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction restore = AsyncAction.start(() -> harness.board.moveToAnyPosition(target.target));
      String tail = awaitRawCommand(transport, "play W pass", 0);
      try {
        harness.engine.ponder();
        harness.engine.pauseForAnalysisControl(() -> harness.frame.userAnalysisPaused = true);
      } finally {
        acknowledge(harness.engine, tail);
        restore.awaitSuccess();
      }
      assertEquals(0, payloadCount(transport, "kata-analyze"));
      assertNoAnalysis(target.target.getData());
    }
  }

  @Test
  void userPauseWhileExactRestoreIsPendingSuppressesCapturedPonderDisposition() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      RestoreHistory restoreHistory = exactRestoreHistory();
      harness.board.setHistory(restoreHistory.history);
      startPonder(harness);

      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      ExactSnapshotRestoreProtocolFixture.Transport restoreTransport =
          installPositionTransport(harness.engine, enginePosition, "play W pass");
      AsyncAction restore =
          AsyncAction.start(() -> harness.board.resendMoveToEngine(harness.engine, false));
      String finalTail = awaitRawCommand(restoreTransport, "play W pass", 0);

      harness.frame.userAnalysisPaused = true;
      acknowledge(harness.engine, finalTail);
      restore.awaitSuccess();

      assertEquals(
          0,
          payloadCount(restoreTransport, "kata-analyze"),
          "a pause chosen before confirmation must suppress the captured resume");
      assertNoAnalysis(restoreHistory.target.getData());
      assertPosition(enginePosition, restoreHistory.target.getData(), BOARD_SIZE, BOARD_SIZE);
    }
  }

  @Test
  void acceptedSnapshotRollbackRejectsOldAnalysisUntilUndoIsConfirmed() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      String play = awaitRawCommand(harness.transport, "play B Q16", 0);
      acknowledge(harness.engine, play);

      harness.engine.ponder();
      String initialAnalyze = awaitRawCommand(harness.transport, "kata-analyze", 0);
      acknowledge(harness.engine, initialAnalyze);
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));

      assertAnalysis(harness.p1.getData(), 16_768, 33.5525);
      assertNoAnalysis(harness.p0.getData());

      harness.engine.sendCommandWithResponseForTest("name", () -> {});
      String precedingQuery = awaitRawCommand(harness.transport, "name", 0);

      harness.acceptEmptySnapshot();

      assertSame(
          harness.p0,
          harness.board.getHistory().getCurrentHistoryNode(),
          "the accepted snapshot must navigate the real history back to P0");
      assertSame(
          harness.p1,
          harness.board.getHistory().getMainEnd(),
          "rollback must retain the legitimate P1 history node");
      assertEquals(
          0,
          payloadCount(harness.transport, "undo"),
          "the unanswered query must keep undo in the real command queue");
      assertEquals(
          1,
          payloadCount(harness.transport, "kata-analyze"),
          "queued rollback must not physically start analysis for P0");
      assertNotNull(
          harness.frame.scheduledResume,
          "ReadBoard should offer its delayed resume to the scheduler seam");
      assertEquals(1, harness.frame.scheduledResumeCount);
      harness.frame.scheduledResume.run();

      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertNoAnalysis(harness.p0.getData());
      assertAnalysis(harness.p1.getData(), 16_768, 33.5525);

      acknowledge(harness.engine, precedingQuery);
      String undo = awaitRawCommand(harness.transport, "undo", 0);

      assertEquals(
          1,
          payloadCount(harness.transport, "kata-analyze"),
          "a written but unconfirmed undo must not physically start successor analysis");
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertNoAnalysis(harness.p0.getData());
      assertAnalysis(harness.p1.getData(), 16_768, 33.5525);

      acknowledge(harness.engine, undo);
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "name", 1));
      String confirmedAnalyze = awaitRawCommand(harness.transport, "kata-analyze", 1);
      acknowledge(harness.engine, confirmedAnalyze);
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));

      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertAnalysis(harness.p0.getData(), 4_875, 96.937);
      assertAnalysis(harness.p1.getData(), 16_768, 33.5525);
      assertEquals(
          2,
          payloadCount(harness.transport, "kata-analyze"),
          "confirmation should produce one physical successor analysis start");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"PL[W]", "DD[true]PL[W]", "DD[true]"})
  void directNavigationRebindsAnalysisAcrossUnplayedNode(String properties) throws Exception {
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.boardRenderer = allocate(SilentBoardRenderer.class);
      harness.frame.readBoard = null;
      harness.engine.canAddPlayer = true;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;AP[KG-next]SZ[19];B[pd];" + properties + "C[note];W[dd])", true);
      BoardHistoryNode played = history.getStart().next().orElseThrow();
      BoardHistoryNode note = played.next().orElseThrow();
      assertEquals(properties.startsWith("DD"), note.getData().dummy);
      assertEquals("note", note.getData().comment);
      assertFalse(note.requiresEngineSnapshot());
      history.setHead(played);
      harness.board.setHistory(history);
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "play B Q16", 0));
      startPonder(harness);
      harness.engine.parseAnalysisLineForTest(info(100, 0.6));

      assertTrue(harness.board.nextMove(false));
      assertSame(note, history.getCurrentHistoryNode());
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze W", 1));
      harness.engine.parseAnalysisLineForTest(info(200, 0.7));
      assertAnalysis(note.getData(), 200, 70);
      assertAnalysis(played.getData(), 100, 60);

      assertTrue(harness.board.previousMove(false));
      assertSame(played, history.getCurrentHistoryNode());
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze W", 2));
      harness.engine.parseAnalysisLineForTest(info(300, 0.8));
      assertAnalysis(played.getData(), 300, 80);
      assertAnalysis(note.getData(), 200, 70);

      assertTrue(harness.board.nextVariation(0));
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze W", 3));
      harness.engine.parseAnalysisLineForTest(info(400, 0.9));
      assertAnalysis(note.getData(), 400, 90);
      assertAnalysis(played.getData(), 300, 80);
      assertEquals(4, payloadCount(harness.transport, "kata-analyze"));
      assertEquals(1, payloadCount(harness.transport, "play"));
      assertEquals(0, payloadCount(harness.transport, "undo"));
      assertEquals(0, payloadCount(harness.transport, "clear_board"));
      assertEquals(0, payloadCount(harness.transport, "loadsgf"));
    } finally {
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void dummyWithChangedPlayerRestoresTheTurnAndKeepsTerminalPlaceholderHidden() throws Exception {
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.boardRenderer = allocate(SilentBoardRenderer.class);
      harness.frame.readBoard = null;
      harness.engine.canAddPlayer = true;
      harness.engine.commandLists.add("loadsgf");
      var position = SnapshotTrackingLeelaz.create();
      var output = installPositionTransport(harness.engine, position, "");
      BoardHistoryList history = SGFParser.parseSgf(
          "(;AP[KG-next]SZ[19];B[pd];DD[true]PL[B]C[black to play];DD[true])", true);
      BoardHistoryNode played = history.getStart().next().orElseThrow();
      BoardHistoryNode changed = played.next().orElseThrow();
      assertTrue(changed.requiresEngineSnapshot());
      assertTrue(changed.getVariation(0).orElseThrow().isEndDummay());
      history.setHead(played);
      harness.board.setHistory(history);
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      harness.engine.ponder();
      awaitRawCommand(output, "kata-analyze W", 0);

      assertTrue(harness.board.nextMove(false));
      awaitRawCommand(output, "kata-analyze B", 0);
      assertPosition(position, changed.getData(), BOARD_SIZE, BOARD_SIZE);
      assertEquals(1, payloadCount(output, "loadsgf"));
      assertFalse(harness.board.nextMove(false));
      assertSame(changed, history.getCurrentHistoryNode());
      assertEquals(2, payloadCount(output, "kata-analyze"));

      assertTrue(harness.board.previousMove(false));
      awaitRawCommand(output, "kata-analyze W", 1);
      assertPosition(position, played.getData(), BOARD_SIZE, BOARD_SIZE);
    } finally {
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2})
  void supersedingDirectNavigationPreservesAnalysisIntent(int analysisControlToggles) throws Exception {
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = allocate(SilentBoardRenderer.class);
      harness.frame.readBoard = null;
      harness.engine.canAddPlayer = true;
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[19];B[pd];AB[cc]PL[W];W[dd])", true);
      history.setHead(history.getStart().next().orElseThrow());
      harness.board.setHistory(history);
      harness.engine.commandLists.add("loadsgf");
      var enginePosition = SnapshotTrackingLeelaz.create();
      var holdFirstFence = new AtomicBoolean(true);
      var output = installPositionTransport(harness.engine, enginePosition,
          command -> command.equals("name") && holdFirstFence.compareAndSet(true, false));
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      harness.engine.ponder();
      awaitRawCommand(output, "kata-analyze W", 0);

      Field pauseLatch = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
      pauseLatch.setAccessible(true);
      javax.swing.SwingUtilities.invokeAndWait(() -> assertTrue(harness.board.nextMove(false)));
      String fence = awaitRawCommand(output, "name", 0);
      try {
        assertFalse(harness.engine.isPondering());
        assertTrue(harness.board.isEngineAlignmentPending());
        javax.swing.SwingUtilities.invokeAndWait(() -> assertTrue(harness.board.nextMove(false)));
        for (int index = 0; index < analysisControlToggles; index++) {
          javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
          // The fixture overrides the pause query. Follow the actual Space control's decision.
          harness.frame.userAnalysisPaused = pauseLatch.getBoolean(harness.frame);
          assertEquals(index == 0, harness.frame.userAnalysisPaused);
        }
        assertEquals(1, payloadCount(output, "kata-analyze"));
      } finally {
        acknowledge(harness.engine, fence);
      }
      awaitHistoryRestoreCompletion(harness.board);
      assertSame(history.getEnd(), history.getCurrentHistoryNode());
      assertPosition(enginePosition, history.getData(), BOARD_SIZE, BOARD_SIZE);
      boolean pause = analysisControlToggles == 1;
      if (!pause) {
        awaitRawCommand(output, "kata-analyze B", 0);
        harness.engine.parseAnalysisLineForTest(info(300, 0.8));
        assertAnalysis(history.getData(), 300, 80);
      }
      assertEquals(pause ? 1 : 2, payloadCount(output, "kata-analyze"));
      assertEquals(!pause, harness.engine.isPondering());
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "remove", "recolor", "exchange", "rotate", "reflect", "undo", "convert",
      "pause", "resume", "new-primary", "new-reader"
  })
  void desktopEditDuringSnapshotNavigationResumesOnlyAfterEditedPositionConfirmation(String edit)
      throws Exception {
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      harness.engine.canAddPlayer = true;
      Board board = harness.board;
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[19];B[pd];AB[cc]PL[W];W[dd])", true);
      history.setHead(history.getStart().next().orElseThrow());
      board.setHistory(history);
      board.saveListForEdit();
      harness.engine.commandLists.add("loadsgf");
      var position = SnapshotTrackingLeelaz.create();
      var output = installPositionTransport(harness.engine, position, "name");
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      harness.engine.ponder();
      awaitRawCommand(output, "kata-analyze W", 0);

      javax.swing.SwingUtilities.invokeAndWait(() -> assertTrue(board.nextMove(false)));
      String navigationFence = awaitRawCommand(output, "name", 0);
      try {
        assertFalse(harness.engine.isPondering());
        javax.swing.SwingUtilities.invokeAndWait(() -> {
          if (edit.equals("new-primary")) Lizzie.setPrimaryEngine(harness.engine);
          if (edit.equals("new-reader")) output.replaceReader();
          switch (edit) {
            case "remove" -> board.editMove(new int[] {2, 2}, false, true);
            case "recolor", "pause", "resume", "new-primary", "new-reader" ->
                board.editMove(new int[] {2, 2}, true, false);
            case "exchange" -> board.exchangeBlackWhite();
            case "rotate" -> board.SpinAndMirror(1);
            case "reflect" -> board.SpinAndMirror(3);
            case "undo" -> board.cleanedit();
            case "convert" -> assertTrue(harness.frame.convertCurrentPositionToStartingPositionCommand());
            default -> throw new AssertionError(edit);
          }
        });
        assertNotSame(history, board.getHistory());
        assertEquals(1, payloadCount(output, "kata-analyze"));
      } finally {
        acknowledge(harness.engine, navigationFence);
      }
      String editFence = awaitRawCommand(output, "name", 1);
      try {
        assertPosition(position, board.getData(), BOARD_SIZE, BOARD_SIZE);
        assertTrue(board.isEngineAlignmentPending());
        assertEquals(1, payloadCount(output, "kata-analyze"));
        if (edit.equals("pause") || edit.equals("resume")) {
          javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
          Field pauseLatch = LizzieFrame.class.getDeclaredField("userAnalysisPaused");
          pauseLatch.setAccessible(true);
          assertTrue(pauseLatch.getBoolean(harness.frame));
          if (edit.equals("resume")) {
            harness.frame.userAnalysisPaused = true;
            javax.swing.SwingUtilities.invokeAndWait(harness.frame::togglePonderMannul);
            harness.frame.userAnalysisPaused = false;
          }
        }
      } finally {
        acknowledge(harness.engine, editFence);
      }
      awaitHistoryRestoreCompletion(board);
      if (edit.equals("convert")) {
        assertNotNull(harness.frame.scheduledResume);
        javax.swing.SwingUtilities.invokeAndWait(harness.frame.scheduledResume);
      }
      boolean resume = !List.of("pause", "new-primary", "new-reader").contains(edit);
      if (resume) awaitRawCommand(output, "kata-analyze", 1);
      assertEquals(resume ? 2 : 1, payloadCount(output, "kata-analyze"));
      assertEquals(resume, harness.engine.isPondering());
      if (resume) {
        harness.engine.parseAnalysisLineForTest(info(300, 0.8));
        assertAnalysis(board.getData(), 300, 80);
      }
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void manualNavigationPassAndPlacementBindTheirIntendedTargets() throws Exception {
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.boardRenderer = allocate(SilentBoardRenderer.class);
      harness.frame.readBoard = null;
      harness.engine.canAddPlayer = true;
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "play B Q16", 0));
      harness.engine.ponder();
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze", 0));
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));

      assertTrue(harness.board.previousMove(false));
      String undo = awaitRawCommand(harness.transport, "undo", 0);
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertNoAnalysis(harness.p0.getData());
      assertEquals(1, payloadCount(harness.transport, "kata-analyze"));
      acknowledge(harness.engine, undo);
      String backwardAnalysis = awaitRawCommand(harness.transport, "kata-analyze B", 0);
      acknowledge(harness.engine, backwardAnalysis);
      harness.engine.parseAnalysisLineForTest(info(4_875, 0.96937));
      assertAnalysis(harness.p0.getData(), 4_875, 96.937);

      assertTrue(harness.board.nextMove(false));
      String replay = awaitRawCommand(harness.transport, "play B Q16", 1);
      assertSame(harness.p1, harness.board.getHistory().getCurrentHistoryNode());
      assertEquals(2, payloadCount(harness.transport, "kata-analyze"));
      acknowledge(harness.engine, replay);
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze W", 1));
      harness.engine.parseAnalysisLineForTest(info(100, 0.6));
      assertAnalysis(harness.p1.getData(), 16_768, 33.5525);

      harness.board.pass();
      BoardHistoryNode pass = harness.board.getHistory().getCurrentHistoryNode();
      assertTrue(pass.getData().isPassNode());
      String passCommand = awaitRawCommand(harness.transport, "play W pass", 0);
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertNoAnalysis(pass.getData());
      assertEquals(3, payloadCount(harness.transport, "kata-analyze"));
      acknowledge(harness.engine, passCommand);
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze B", 1));
      harness.engine.parseAnalysisLineForTest(info(50, 0.8));
      assertAnalysis(pass.getData(), 50, 80);

      harness.board.place(3, 15, Stone.BLACK);
      BoardHistoryNode placed = harness.board.getHistory().getCurrentHistoryNode();
      String placement = awaitRawCommand(harness.transport, "play B D4", 0);
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      assertNoAnalysis(placed.getData());
      assertEquals(4, payloadCount(harness.transport, "kata-analyze"));
      acknowledge(harness.engine, placement);
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze W", 2));
      harness.engine.parseAnalysisLineForTest(info(25, 0.7));
      assertAnalysis(placed.getData(), 25, 70);
    } finally {
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void secondaryPacketsCannotEnterPrimarySlotAfterLeavingDoubleMode() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "play B Q16", 0));
      harness.engine.ponder();
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze", 0));
      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));
      Leelaz secondary = new Leelaz("");
      secondary.started = true;
      secondary.isLoaded = true;
      secondary.isKatago = true;
      Lizzie.leelaz2 = secondary;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      ExactSnapshotRestoreProtocolFixture.install(
          secondary, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      secondary.sendCommandNoLeelaz2("kata-analyze W 10");
      secondary.parseAnalysisLineForTest(info(40, 0.6));
      assertEquals(40, harness.p1.getData().getPlayouts2());

      Lizzie.config.extraMode = ExtraMode.Normal;
      secondary.parseAnalysisLineForTest(info(20_000, 0.8));

      assertAnalysis(harness.p1.getData(), 16_768, 33.5525);
    }
  }

  @Test
  void savedSgfAnalysisSurvivesConfirmedHistoryRevisit() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      harness.engine.bestMovesEnginename = "KataGo";
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "play B Q16", 0));
      harness.engine.ponder();
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze", 0));
      harness.engine.parseAnalysisLineForTest(info(12_000, 0.615));
      String saved = SGFParser.saveToString(false);
      BoardHistoryList imported = SGFParser.parseSgf(saved, false);
      BoardHistoryNode importedP1 = imported.getMainEnd();
      assertAnalysis(importedP1.getData(), 12_000, 61.5);
      harness.board.setHistory(imported);
      harness.engine.sendCommand("clear_board");
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "clear_board", 0));

      assertTrue(harness.board.nextMove(false));
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "play B Q16", 1));
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze", 1));
      harness.engine.parseAnalysisLineForTest(info(50, 0.8));

      assertSame(importedP1, harness.board.getHistory().getCurrentHistoryNode());
      assertAnalysis(importedP1.getData(), 12_000, 61.5);
    }
  }

  @Test
  void navigationBetweenInfoIngressAndPublicationCannotWriteSuccessor() throws Exception {
    try (Harness harness = Harness.open()) {
      harness.frame.readBoard = null;
      harness.engine.playMoveNoPonder(Stone.BLACK, "Q16");
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "play B Q16", 0));
      harness.engine.ponder();
      acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze", 0));
      ((PublicationControlledLeelaz) harness.engine).beforePublication =
          () -> assertTrue(harness.board.previousMove(false));

      harness.engine.parseAnalysisLineForTest(info(16_768, 0.335525));

      assertSame(harness.p0, harness.board.getHistory().getCurrentHistoryNode());
      assertNoAnalysis(harness.p0.getData());
      assertEquals(1, payloadCount(harness.transport, "kata-analyze"));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void recoloringSetupBlocksAnUnrepresentablePositionAndUndoRestoresAnalysisAlignment(boolean noCapture)
      throws Exception {
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      BoardHistoryList history = SGFParser.parseSgf(
          noCapture ? "(;SZ[5]AP[KG-next]KGCM[1]AW[aa][ba];B[ab]KGNC[1])"
              : "(;SZ[5]AB[ab]AW[aa][ba];W[cc])", true);
      history.setHead(history.getEnd());
      harness.board.setHistory(history);
      harness.engine.commandLists.add("loadsgf");
      var enginePosition = SnapshotTrackingLeelaz.create();
      var output = installPositionTransport(harness.engine, enginePosition, "");
      javax.swing.SwingUtilities.invokeAndWait(
          () -> harness.board.editMove(new int[] {1, 0}, true, false));
      drainKifuWorker(harness.frame);
      assertNotNull(harness.frame.positionSyncFailure);
      assertTrue(ExactSnapshotEngineRestore.isPermanentPositionRestoreFailure(
          harness.frame.positionSyncFailure));
      assertTrue(harness.board.isEngineAlignmentPending());
      assertEquals(Stone.WHITE, harness.board.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(Stone.BLACK, harness.board.getData().stones[Board.getIndex(1, 0)]);
      assertThrows(IllegalArgumentException.class, () -> AnalysisRequestBuilder.buildRequest(
          "edited", harness.board.getHistory().getCurrentHistoryNode(), 10, false, false, false));
      assertTrue(harness.board.previousMove(false));
      assertTrue(harness.board.nextMove(false));
      harness.engine.ponder();
      assertEquals(0, payloadCount(output, noCapture ? "play B A4" : "play W C3"));
      assertEquals(0, payloadCount(output, "kata-analyze"));
      javax.swing.SwingUtilities.invokeAndWait(harness.board::cleanedit);
      awaitHistoryRestoreCompletion(harness.board);
      assertEquals(Stone.WHITE, harness.board.getData().stones[Board.getIndex(1, 0)]);
      assertPosition(enginePosition, harness.board.getData(), 5, 5);
      assertEquals(1, payloadCount(output, noCapture ? "play B A4" : "play W C3"));
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void localVariationAtLiveEndOnlyFeedsAnAlignedEngine(boolean urlGame) throws Exception {
    boolean previousUrlSgf = LizzieFrame.urlSgf;
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      // The one-way board also re-enters a variation below a snapshot with a removal.
      String liveEndSetup = urlGame ? "" : ";AE[cc]PL[B]";
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]AB[ab]AW[aa][ba][ed][de];W[cc]" + liveEndSetup + ")", true);
      history.setHead(history.getEnd());
      harness.board.setHistory(history);
      harness.engine.commandLists.add("loadsgf");
      var output = installPositionTransport(harness.engine, SnapshotTrackingLeelaz.create(), "");
      LizzieFrame.urlSgf = urlGame;
      harness.frame.syncBoard = !urlGame;
      harness.frame.bothSync = false;
      javax.swing.SwingUtilities.invokeAndWait(
          () -> harness.board.editMove(new int[] {1, 0}, true, false));
      drainKifuWorker(harness.frame);
      assertTrue(harness.board.isEngineAlignmentPending());

      history = harness.board.getHistory();
      BoardHistoryNode liveEnd = history.getMainEnd();
      harness.board.place(3, 3, Stone.BLACK);
      BoardHistoryNode variation = history.getCurrentHistoryNode();
      assertSame(liveEnd, variation.previous().orElseThrow());
      assertSame(liveEnd, history.getMainEnd());
      assertEquals(Stone.BLACK, variation.getData().stones[Board.getIndex(3, 3)]);
      assertTrue(harness.board.isEngineAlignmentPending());
      // Re-entering the same variation must preserve its identity and stay local as well.
      assertTrue(harness.board.previousMove(false));
      harness.board.place(3, 3, Stone.BLACK);
      assertSame(variation, history.getCurrentHistoryNode());
      assertEquals(0, payloadCount(output, "play"));

      javax.swing.SwingUtilities.invokeAndWait(harness.board::cleanedit);
      awaitHistoryRestoreCompletion(harness.board);
      int previousPlays = payloadCount(output, "play");
      liveEnd = harness.board.getHistory().getMainEnd();
      harness.board.place(4, 4, Stone.BLACK); // Single-stone suicide.
      assertSame(liveEnd, harness.board.getHistory().getCurrentHistoryNode());
      assertEquals(0, liveEnd.numberOfChildren());
      assertEquals(previousPlays, payloadCount(output, "play"));
      harness.board.place(3, 3, Stone.BLACK);
      assertEquals(previousPlays + 1, payloadCount(output, "play"));
      assertEquals(1, payloadCount(output, "play B D2"));
    } finally {
      LizzieFrame.urlSgf = previousUrlSgf;
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"back", "jump", "readboard", "superseded"})
  void navigationRecoversOnlyAfterConfirmingAReplayableTarget(String route) throws Exception {
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]AP[KG-next]KGCM[1]AW[aa][ba](;B[ab]KGNC[1])(;B[ee]))", true);
      history.setHead(history.getStart());
      harness.board.setHistory(history);
      harness.engine.commandLists.add("loadsgf");
      var enginePosition = SnapshotTrackingLeelaz.create();
      var holdFence = new AtomicBoolean();
      var output = installPositionTransport(harness.engine, enginePosition,
          command -> command.equals("name") && holdFence.compareAndSet(true, false));
      javax.swing.SwingUtilities.invokeAndWait(
          () -> harness.board.editMove(new int[] {1, 0}, true, false));
      awaitHistoryRestoreCompletion(harness.board);
      assertEquals(1, payloadCount(output, "loadsgf"));
      var failure = assertThrows(ExactSnapshotEngineRestore.Failure.class,
          () -> harness.board.nextMove(false));
      assertTrue(ExactSnapshotEngineRestore.isPermanentPositionRestoreFailure(failure));
      assertTrue(harness.board.isEngineAlignmentPending());
      harness.engine.ponder();
      harness.board.pass(Stone.WHITE);
      harness.board.place(3, 3, Stone.BLACK);
      assertEquals(3, harness.board.getData().moveNumber);
      assertEquals(0, payloadCount(output, "play"));
      assertEquals(0, payloadCount(output, "kata-analyze"));
      BoardHistoryNode root = harness.board.getHistory().getStart();
      BoardHistoryNode sibling = root.getVariation(1).orElseThrow();
      int previousFences = payloadCount(output, "name");
      holdFence.set(true);
      AsyncAction recovery = AsyncAction.start(() -> {
        switch (route) {
          case "back", "superseded" -> {
            while (harness.board.getData().moveNumber > 0) {
              assertTrue(harness.board.previousMove(false));
            }
          }
          case "jump" -> harness.board.moveToAnyPosition(sibling);
          case "readboard" -> harness.board.applyReadBoardSync(
              () -> harness.board.moveToAnyPosition(sibling), () -> true).join();
          default -> throw new AssertionError(route);
        }
      });
      String fence = awaitRawCommand(output, "name", previousFences);
      try {
        assertTrue(harness.board.isEngineAlignmentPending());
        harness.engine.ponder();
        assertEquals(0, payloadCount(output, "kata-analyze"));
        if (route.equals("superseded")) harness.board.requireEngineAlignment();
      } finally {
        acknowledge(harness.engine, fence);
      }
      recovery.awaitSuccess();
      assertEquals(2, payloadCount(output, "loadsgf"));
      assertPosition(enginePosition, harness.board.getData(), 5, 5);
      assertEquals(route.equals("superseded"), harness.board.isEngineAlignmentPending());
      if (!route.equals("superseded")) {
        harness.engine.ponder();
        awaitRawCommand(output, "kata-analyze", 0);
      }
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void selectingSetupVariationWhilePonderingDoesNotPlaySetupStones(boolean supported)
      throws Exception {
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]PL[B]AW[aa][ba](;B[dd])(;AB[" + (supported ? "ee" : "ab") + "];W[dd]))", true);
      history.setHead(history.getStart());
      harness.board.setHistory(history);
      harness.engine.commandLists.add("loadsgf");
      var enginePosition = SnapshotTrackingLeelaz.create();
      var output = installPositionTransport(harness.engine, enginePosition, "");
      javax.swing.SwingUtilities.invokeAndWait(
          () -> harness.board.editMove(new int[] {1, 0}, true, false));
      awaitHistoryRestoreCompletion(harness.board);
      Lizzie.config.isAutoAna = true;
      harness.engine.ponder();
      awaitRawCommand(output, "kata-analyze", 0);
      javax.swing.SwingUtilities.invokeAndWait(() -> {
        synchronized (harness.board) {
          assertTrue(harness.board.nextVariation(1));
          assertTrue(harness.board.isEngineAlignmentPending());
          // A second user action arrives before the first restore can run.
          if (supported) assertTrue(harness.board.nextMove(false));
        }
      });
      assertEquals(Stone.WHITE, harness.board.getData().stones[Board.getIndex(0, 0)]);
      if (supported) {
        awaitHistoryRestoreCompletion(harness.board);
        assertPosition(enginePosition, harness.board.getData(), 5, 5);
        assertEquals(0, payloadCount(output, "play B E1"));
      } else {
        assertEquals(0, payloadCount(output, "play B A4"));
        assertEquals(1, payloadCount(output, "kata-analyze"));
      }
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  @Test
  void rotatingEditedSetupRestoresExactDiagramAndSelectedMoveToEngine() throws Exception {
    var previousGraph = LizzieFrame.winrateGraph;
    BoardRenderer previousRenderer = LizzieFrame.boardRenderer;
    try (Harness harness = Harness.open()) {
      LizzieFrame.winrateGraph = allocate(featurecat.lizzie.gui.WinrateGraph.class);
      LizzieFrame.boardRenderer = new SilentBoardRenderer();
      harness.frame.readBoard = null;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]PL[W]AB[ab][ba][cb][ee]AW[bb](;W[ad])(;W[dd]))", true);
      history.setHead(history.getStart().getVariation(1).orElseThrow());
      harness.board.setHistory(history);
      harness.engine.commandLists.add("loadsgf");
      SnapshotTrackingLeelaz enginePosition = SnapshotTrackingLeelaz.create();
      var output = installPositionTransport(harness.engine, enginePosition, "");
      javax.swing.SwingUtilities.invokeAndWait(
          () -> harness.board.editMove(new int[] {4, 4}, false, true));
      awaitHistoryRestoreCompletion(harness.board);
      javax.swing.SwingUtilities.invokeAndWait(() -> harness.board.SpinAndMirror(1));
      awaitHistoryRestoreCompletion(harness.board);

      BoardData expected = SGFParser.parseSgf(
          "(;SZ[5]PL[W]AB[da][eb][dc]AW[db];W[bd])", true).getEnd().getData();
      assertArrayEquals(expected.stones, harness.board.getData().stones);
      assertPosition(enginePosition, expected, 5, 5);
      assertEquals(2, payloadCount(output, "loadsgf"));
    } finally {
      LizzieFrame.winrateGraph = previousGraph;
      LizzieFrame.boardRenderer = previousRenderer;
    }
  }

  private static void startPonder(Harness harness) throws Exception {
    harness.engine.ponder();
    acknowledge(harness.engine, awaitRawCommand(harness.transport, "kata-analyze", 0));
  }

  private static ExactSnapshotRestoreProtocolFixture.Transport installPositionTransport(
      Leelaz engine, SnapshotTrackingLeelaz enginePosition, String heldCommand) {
    return installPositionTransport(engine, enginePosition, heldCommand::equals);
  }

  private static ExactSnapshotRestoreProtocolFixture.Transport installPositionTransport(
      Leelaz engine, SnapshotTrackingLeelaz enginePosition, Predicate<String> hold) {
    return ExactSnapshotRestoreProtocolFixture.install(
        engine,
        command -> {
          if (command.startsWith("loadsgf ")) {
            enginePosition.loadSgf(Path.of(command.substring("loadsgf ".length())));
          } else {
            enginePosition.sendCommand(command);
          }
          return hold.test(command)
              ? null
              : ExactSnapshotRestoreProtocolFixture.Response.success();
        });
  }

  private static RestoreHistory exactRestoreHistory() {
    Board.boardWidth = BOARD_SIZE;
    Board.boardHeight = BOARD_SIZE;
    Zobrist.init();
    Stone[] setupStones = emptyStones(BOARD_SIZE, BOARD_SIZE);
    setupStones[Board.getIndex(0, 0)] = Stone.BLACK;
    setupStones[Board.getIndex(1, 0)] = Stone.WHITE;
    BoardData setup =
        BoardData.snapshot(
            setupStones,
            java.util.Optional.of(new int[] {1, 0}),
            Stone.WHITE,
            true,
            zobrist(setupStones, BOARD_SIZE, BOARD_SIZE),
            3,
            new int[setupStones.length],
            0,
            0,
            50,
            0);
    setup.addProperty("SZ", String.valueOf(BOARD_SIZE));
    setup.addProperty("PL", "B");
    BoardHistoryList history = new BoardHistoryList(setup);

    Stone[] movedStones = setupStones.clone();
    movedStones[Board.getIndex(3, 3)] = Stone.BLACK;
    history.add(
        BoardData.move(
            movedStones,
            new int[] {3, 3},
            Stone.BLACK,
            false,
            zobrist(movedStones, BOARD_SIZE, BOARD_SIZE),
            4,
            new int[movedStones.length],
            0,
            0,
            50,
            0));
    history.add(
        BoardData.pass(
            movedStones.clone(),
            Stone.WHITE,
            true,
            zobrist(movedStones, BOARD_SIZE, BOARD_SIZE),
            5,
            new int[movedStones.length],
            0,
            0,
            50,
            0));
    BoardHistoryNode target = history.getCurrentHistoryNode();
    return new RestoreHistory(history, target);
  }

  private static RestoreHistory exactBranchRestoreHistory() {
    RestoreHistory source = exactRestoreHistory();
    BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
    history.add(source.history.getStart().getData().clone());
    history.add(source.target.previous().orElseThrow().getData().clone());
    history.add(source.target.getData().clone());
    BoardHistoryNode target = history.getCurrentHistoryNode();
    history.toStart();
    return new RestoreHistory(history, target);
  }

  private static RestoreHistory exactRestoreHistoryWithSnapshotSuccessor() {
    RestoreHistory restoreHistory = exactRestoreHistory();
    Stone[] successorStones = restoreHistory.target.getData().stones.clone();
    successorStones[Board.getIndex(9, 9)] = Stone.BLACK;
    BoardData successor =
        BoardData.snapshot(
            successorStones,
            java.util.Optional.of(new int[] {9, 9}),
            Stone.BLACK,
            false,
            zobrist(successorStones, BOARD_SIZE, BOARD_SIZE),
            6,
            new int[successorStones.length],
            0,
            0,
            50,
            0);
    successor.addProperty("SZ", String.valueOf(BOARD_SIZE));
    successor.addProperty("PL", "W");
    restoreHistory.history.add(successor);
    return restoreHistory;
  }

  private static RestoreHistory rootRestoreHistory(int size) {
    Board.boardWidth = size;
    Board.boardHeight = size;
    Zobrist.init();
    BoardHistoryList history = new BoardHistoryList(BoardData.empty(size, size));
    Stone[] movedStones = emptyStones(size, size);
    movedStones[Board.getIndex(2, 2)] = Stone.BLACK;
    history.add(
        BoardData.move(
            movedStones,
            new int[] {2, 2},
            Stone.BLACK,
            false,
            zobrist(movedStones, size, size),
            1,
            new int[movedStones.length],
            0,
            0,
            50,
            0));
    history.add(
        BoardData.pass(
            movedStones.clone(),
            Stone.WHITE,
            true,
            zobrist(movedStones, size, size),
            2,
            new int[movedStones.length],
            0,
            0,
            50,
            0));
    return new RestoreHistory(history, history.getCurrentHistoryNode());
  }

  private static Stone[] emptyStones(int width, int height) {
    Stone[] stones = new Stone[width * height];
    java.util.Arrays.fill(stones, Stone.EMPTY);
    return stones;
  }

  private static Zobrist zobrist(Stone[] stones, int width, int height) {
    Zobrist value = new Zobrist();
    for (int x = 0; x < width; x++) {
      for (int y = 0; y < height; y++) {
        Stone stone = stones[x * height + y];
        if (!stone.isEmpty()) {
          value.toggleStone(x, y, stone);
        }
      }
    }
    return value;
  }

  private static List<String> commandsWithPrefix(
      ExactSnapshotRestoreProtocolFixture.Transport transport, String prefix) {
    ArrayList<String> matches = new ArrayList<>();
    for (String command : transport.commands()) {
      if (command.startsWith(prefix)) {
        matches.add(command);
      }
    }
    return matches;
  }

  private static int indexOfCommand(
      ExactSnapshotRestoreProtocolFixture.Transport transport, String prefix) {
    List<String> commands = transport.commands();
    for (int index = 0; index < commands.size(); index++) {
      if (commands.get(index).startsWith(prefix)) {
        return index;
      }
    }
    return -1;
  }

  private static void assertPosition(
      SnapshotTrackingLeelaz enginePosition, BoardData expected, int width, int height) {
    assertEquals(width * height, enginePosition.copyStones().length);
    assertArrayEquals(expected.stones, enginePosition.copyStones());
    assertEquals(expected.blackToPlay, enginePosition.isBlackToPlay());
    assertEquals(width, Board.boardWidth);
    assertEquals(height, Board.boardHeight);
  }

  private static final class RestoreHistory {
    private final BoardHistoryList history;
    private final BoardHistoryNode target;

    private RestoreHistory(BoardHistoryList history, BoardHistoryNode target) {
      this.history = history;
      this.target = target;
    }
  }

  private static final class AsyncAction {
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Thread thread;

    private AsyncAction(Runnable action) {
      thread =
          new Thread(
              () -> {
                try {
                  action.run();
                } catch (Throwable thrown) {
                  failure.set(thrown);
                }
              },
              "position-confirmed-restore-test");
      thread.setDaemon(true);
      thread.start();
    }

    private static AsyncAction start(Runnable action) {
      return new AsyncAction(action);
    }

    private void awaitFinished() throws InterruptedException {
      thread.join(TimeUnit.NANOSECONDS.toMillis(OBSERVATION_TIMEOUT_NANOS));
      assertFalse(thread.isAlive(), "restore action did not finish after its final response");
    }

    private void awaitCleanup() throws InterruptedException {
      thread.join(TimeUnit.NANOSECONDS.toMillis(OBSERVATION_TIMEOUT_NANOS));
    }

    private void awaitSuccess() throws InterruptedException {
      awaitFinished();
      Throwable thrown = failure.get();
      if (thrown != null) {
        throw new AssertionError("restore action failed", thrown);
      }
    }
  }

  private static String info(int visits, double winrate) {
    return "info move C13 visits "
        + visits
        + " winrate "
        + winrate
        + " prior 0.7 lcb "
        + winrate
        + " scoreMean 1 scoreStdev 2 order 0 pv C13";
  }

  private static void assertNoAnalysis(BoardData data) {
    assertEquals(0, data.getPlayouts());
    assertTrue(data.bestMoves.isEmpty());
  }

  private static void assertAnalysis(BoardData data, int visits, double winrate) {
    assertEquals(visits, data.getPlayouts());
    assertEquals(winrate, data.winrate, 0.000_001);
    assertEquals(1, data.bestMoves.size());
    assertEquals("C13", data.bestMoves.get(0).coordinate);
    assertEquals(visits, data.bestMoves.get(0).playouts);
    assertEquals(winrate, data.bestMoves.get(0).winrate, 0.000_001);
  }

  private static String awaitRawCommand(
      ExactSnapshotRestoreProtocolFixture.Transport transport, String prefix, int occurrence)
      throws InterruptedException {
    long deadline = System.nanoTime() + OBSERVATION_TIMEOUT_NANOS;
    while (System.nanoTime() < deadline) {
      String raw = rawCommand(transport, prefix, occurrence);
      if (raw != null) {
        transport.awaitWriter();
        return raw;
      }
      Thread.sleep(5L);
    }
    throw new AssertionError(
        "Timed out waiting for physical command "
            + prefix
            + " occurrence "
            + occurrence
            + "; commands="
            + transport.rawCommands());
  }

  private static String rawCommand(
      ExactSnapshotRestoreProtocolFixture.Transport transport, String prefix, int occurrence) {
    List<String> commands = transport.commands();
    List<String> rawCommands = transport.rawCommands();
    int matched = 0;
    for (int index = 0; index < commands.size(); index++) {
      if (commands.get(index).startsWith(prefix)) {
        if (matched == occurrence) {
          return rawCommands.get(index);
        }
        matched++;
      }
    }
    return null;
  }

  private static int payloadCount(
      ExactSnapshotRestoreProtocolFixture.Transport transport, String prefix) {
    int count = 0;
    for (String command : transport.commands()) {
      if (command.startsWith(prefix)) {
        count++;
      }
    }
    return count;
  }

  private static void acknowledge(Leelaz engine, String rawCommand) {
    int split = rawCommand.indexOf(' ');
    String id =
        split > 0 && isDigits(rawCommand.substring(0, split)) ? rawCommand.substring(0, split) : "";
    engine.processCommandResponseLineForTest("=" + id);
  }

  private static boolean isDigits(String value) {
    if (value.isEmpty()) {
      return false;
    }
    for (int index = 0; index < value.length(); index++) {
      if (!Character.isDigit(value.charAt(index))) {
        return false;
      }
    }
    return true;
  }

  private static void setPendingSnapshot(ReadBoard readBoard, int[] snapshotCodes)
      throws Exception {
    ArrayList<Integer> counts = new ArrayList<>(snapshotCodes.length);
    for (int code : snapshotCodes) {
      counts.add(code);
    }
    setField(readBoard, "tempcount", counts);
  }

  private static void invokeSyncBoardStones(ReadBoard readBoard) throws Exception {
    Method method = ReadBoard.class.getDeclaredMethod("syncBoardStones", boolean.class);
    method.setAccessible(true);
    method.invoke(readBoard, false);
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field field = findField(target.getClass(), name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
    Class<?> current = type;
    while (current != null) {
      try {
        return current.getDeclaredField(name);
      } catch (NoSuchFieldException ignored) {
        current = current.getSuperclass();
      }
    }
    throw new NoSuchFieldException(name);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class Harness implements AutoCloseable {
    private final Config previousConfig;
    private final Board previousBoard;
    private final Leelaz previousPrimary;
    private final Leelaz previousSecondary;
    private final LizzieFrame previousFrame;
    private final EngineManager previousManager;
    private final Menu previousMenu;
    private final BottomToolbar previousToolbar;
    private final boolean previousEngineEmpty;
    private final int previousEngineNo;
    private final int previousBoardWidth;
    private final int previousBoardHeight;
    private final boolean previousKeepForcing;
    private final String previousAllowCoords;
    private final String previousAvoidCoords;

    private final HeadlessBoard board;
    private final RecordingFrame frame;
    private final Leelaz engine;
    private final ReadBoard readBoard;
    private final ExactSnapshotRestoreProtocolFixture.Transport transport;
    private final BoardHistoryNode p0;
    private final BoardHistoryNode p1;

    private void enableAutomaticResumeAfterLoad() {
      Lizzie.config.autoQuickAnalyzeOnLoad = true;
      // These tests exercise foreground resume after confirmation, with no missing quick analysis.
      p1.getData().setPlayouts(10);
      p1.getData().winrate = 50;
      p1.getData().engineName = "saved-analysis";
      p1.getData().analysisHeaderSlots = 3;
    }

    private Harness(
        Config previousConfig,
        Board previousBoard,
        Leelaz previousPrimary,
        Leelaz previousSecondary,
        LizzieFrame previousFrame,
        EngineManager previousManager,
        Menu previousMenu,
        BottomToolbar previousToolbar,
        boolean previousEngineEmpty,
        int previousEngineNo,
        int previousBoardWidth,
        int previousBoardHeight,
        boolean previousKeepForcing,
        String previousAllowCoords,
        String previousAvoidCoords,
        HeadlessBoard board,
        RecordingFrame frame,
        Leelaz engine,
        ReadBoard readBoard,
        ExactSnapshotRestoreProtocolFixture.Transport transport,
        BoardHistoryNode p0,
        BoardHistoryNode p1) {
      this.previousConfig = previousConfig;
      this.previousBoard = previousBoard;
      this.previousPrimary = previousPrimary;
      this.previousSecondary = previousSecondary;
      this.previousFrame = previousFrame;
      this.previousManager = previousManager;
      this.previousMenu = previousMenu;
      this.previousToolbar = previousToolbar;
      this.previousEngineEmpty = previousEngineEmpty;
      this.previousEngineNo = previousEngineNo;
      this.previousBoardWidth = previousBoardWidth;
      this.previousBoardHeight = previousBoardHeight;
      this.previousKeepForcing = previousKeepForcing;
      this.previousAllowCoords = previousAllowCoords;
      this.previousAvoidCoords = previousAvoidCoords;
      this.board = board;
      this.frame = frame;
      this.engine = engine;
      this.readBoard = readBoard;
      this.transport = transport;
      this.p0 = p0;
      this.p1 = p1;
    }

    private static Harness open() throws Exception {
      Config previousConfig = Lizzie.config;
      Board previousBoard = Lizzie.board;
      Leelaz previousPrimary = Lizzie.leelaz;
      Leelaz previousSecondary = Lizzie.leelaz2;
      LizzieFrame previousFrame = Lizzie.frame;
      EngineManager previousManager = Lizzie.engineManager;
      Menu previousMenu = LizzieFrame.menu;
      BottomToolbar previousToolbar = LizzieFrame.toolbar;
      boolean previousEngineEmpty = EngineManager.isEmpty;
      int previousEngineNo = EngineManager.currentEngineNo;
      int previousBoardWidth = Board.boardWidth;
      int previousBoardHeight = Board.boardHeight;
      boolean previousKeepForcing = LizzieFrame.isKeepForcing;
      String previousAllowCoords = LizzieFrame.allowcoords;
      String previousAvoidCoords = LizzieFrame.avoidcoords;

      EngineManager.resetEngineGameTransactionStateForTest();
      Board.boardWidth = BOARD_SIZE;
      Board.boardHeight = BOARD_SIZE;
      Zobrist.init();

      Config config = allocate(Config.class);
      config.enableLizzieCache = true;
      config.readBoardPonder = true;
      config.analyzeBlack = true;
      config.analyzeWhite = true;
      config.analyzeUpdateIntervalCentisec = 10;
      config.newMoveNumberInBranch = true;
      Lizzie.config = config;

      RecordingFrame frame = allocate(RecordingFrame.class);
      frame.priorityMoveCoords = new ArrayList<>();
      frame.isPlayingAgainstLeelaz = false;
      frame.isAnaPlayingAgainstLeelaz = false;
      frame.bothSync = false;
      frame.syncBoard = false;
      Lizzie.frame = frame;
      LizzieFrame.menu = allocate(SilentMenu.class);
      LizzieFrame.toolbar = allocate(BottomToolbar.class);
      LizzieFrame.isKeepForcing = false;
      LizzieFrame.allowcoords = "";
      LizzieFrame.avoidcoords = "";

      Leelaz engine = new PublicationControlledLeelaz();
      engine.isKatago = true;
      engine.started = true;
      engine.isLoaded = true;
      engine.requireResponseBeforeSend = true;
      engine.commandLists.addAll(List.of("name", "play", "undo", "stop", "kata-analyze"));
      setField(engine, "endGetCommandList", true);
      Lizzie.engineManager = new EngineManager(List.of(engine));
      EngineManager.isEmpty = false;
      EngineManager.currentEngineNo = 0;
      Lizzie.setPrimaryEngine(engine);
      Lizzie.leelaz2 = null;

      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(engine, command -> null);

      HeadlessBoard board = new HeadlessBoard();
      Lizzie.board = board;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardHistoryNode p0 = history.getCurrentHistoryNode();
      history.place(15, 3, Stone.BLACK, false);
      BoardHistoryNode p1 = history.getCurrentHistoryNode();
      board.setHistory(history);

      ReadBoard readBoard = allocate(ReadBoard.class);
      setField(readBoard, "conflictTracker", new SyncConflictTracker());
      setField(readBoard, "historyJumpTracker", new SyncHistoryJumpTracker());
      setField(readBoard, "localNavigationTracker", new SyncLocalNavigationTracker());
      setField(readBoard, "tempcount", new ArrayList<Integer>());
      readBoard.firstSync = false;
      frame.readBoard = readBoard;

      readBoard.parseLine("syncPlatform fox");
      readBoard.parseLine("roomToken rollback-regression");
      readBoard.parseLine("liveTitleMove 0");
      readBoard.parseLine("foxMoveNumber 0");

      return new Harness(
          previousConfig,
          previousBoard,
          previousPrimary,
          previousSecondary,
          previousFrame,
          previousManager,
          previousMenu,
          previousToolbar,
          previousEngineEmpty,
          previousEngineNo,
          previousBoardWidth,
          previousBoardHeight,
          previousKeepForcing,
          previousAllowCoords,
          previousAvoidCoords,
          board,
          frame,
          engine,
          readBoard,
          transport,
          p0,
          p1);
    }

    private void setAutoPlay(boolean enabled) {
      frame.isAnaPlayingAgainstLeelaz = enabled;
      frame.bothSync = enabled;
      LizzieFrame.toolbar.isAutoPlay = enabled;
      LizzieFrame.toolbar.chkAutoPlay = new javax.swing.JCheckBox();
      LizzieFrame.toolbar.chkAutoPlayBlack = new javax.swing.JCheckBox();
      LizzieFrame.toolbar.chkAutoPlayWhite = new javax.swing.JCheckBox();
    }

    private void acceptEmptySnapshot() throws Exception {
      setPendingSnapshot(readBoard, new int[BOARD_SIZE * BOARD_SIZE]);
      invokeSyncBoardStones(readBoard);
    }

    private void acceptSnapshot(BoardHistoryNode node) throws Exception {
      int[] snapshot = new int[Board.boardWidth * Board.boardHeight];
      BoardData data = node.getData();
      for (int y = 0; y < Board.boardHeight; y++) {
        for (int x = 0; x < Board.boardWidth; x++) {
          Stone stone = data.stones[Board.getIndex(x, y)];
          snapshot[y * Board.boardWidth + x] =
              stone == Stone.BLACK ? 1 : stone == Stone.WHITE ? 2 : 0;
        }
      }
      if (data.lastMove.isPresent()) {
        int[] point = data.lastMove.get();
        snapshot[point[1] * Board.boardWidth + point[0]] =
            data.lastMoveColor == Stone.BLACK ? 3 : 4;
      }
      readBoard.parseLine("foxMoveNumber " + data.moveNumber);
      readBoard.parseLine("liveTitleMove " + data.moveNumber);
      setPendingSnapshot(readBoard, snapshot);
      invokeSyncBoardStones(readBoard);
    }

    @Override
    public void close() {
      try {
        // Also retire a blocked restore when a regression assertion aborts the test.
        frame.shutdownKifuEngineSyncCoordinator();
        Field pending = Board.class.getDeclaredField("lastSyncNavigation");
        pending.setAccessible(true);
        java.util.concurrent.CompletableFuture<?> confirmation =
            (java.util.concurrent.CompletableFuture<?>) pending.get(board);
        if (confirmation != null)
          confirmation.handle((result, failure) -> null).get(3, TimeUnit.SECONDS);
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
      } catch (Exception failure) {
        throw new AssertionError("sync worker did not finish before fixture teardown", failure);
      } finally {
      engine.started = false;
      engine.isLoaded = false;
      EngineManager.resetEngineGameTransactionStateForTest();
      Lizzie.engineManager = previousManager;
      EngineManager.isEmpty = previousEngineEmpty;
      EngineManager.currentEngineNo = previousEngineNo;
      Lizzie.setPrimaryEngine(previousPrimary);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.config = previousConfig;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      LizzieFrame.menu = previousMenu;
      LizzieFrame.toolbar = previousToolbar;
      LizzieFrame.isKeepForcing = previousKeepForcing;
      LizzieFrame.allowcoords = previousAllowCoords;
      LizzieFrame.avoidcoords = previousAvoidCoords;
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
      Zobrist.init();
      }
    }
  }

  private static final class PublicationControlledLeelaz extends Leelaz {
    private Runnable beforePublication;
    private long responseTimeoutMillis = 2_000;

    @Override
    protected long readBoardGmaRestoreResponseTimeoutMillis() {
      return responseTimeoutMillis;
    }

    private PublicationControlledLeelaz() throws java.io.IOException {
      super("");
    }

    @Override
    void beforeAnalysisDisplayPublicationForTest() {
      Runnable action = beforePublication;
      beforePublication = null;
      if (action != null) action.run();
    }
  }

  private static final class HeadlessBoard extends Board {
    @Override
    public void setMovelistAll() {}

    @Override
    public void clearAfterMove() {
      Lizzie.leelaz.clearPonderLimit();
    }
  }

  private static final class RecordingFrame extends LizzieFrame {
    private int scheduledResumeCount;
    private volatile Runnable scheduledResume;
    private boolean scheduledResumeRan;
    private boolean userAnalysisPaused;
    private volatile int rulesFailurePromptCount;
    private int rulesFailureChoice;
    private Runnable duringRulesFailurePrompt;
    private volatile RuntimeException positionSyncFailure;
    private volatile int localRestartNotificationCount;
    private volatile Leelaz localRestartEngine;
    private volatile long localRestartGeneration;
    private volatile EngineManager localRestartManager;
    private volatile long localRestartToken;

    @Override
    protected void showPositionSyncFailure(RuntimeException failure) {
      positionSyncFailure = failure;
    }

    @Override
    public synchronized void continueKifuSyncAfterLocalRestart(
        Leelaz primary, long previousGeneration, EngineManager manager, long switchToken) {
      localRestartNotificationCount++;
      localRestartEngine = primary;
      localRestartGeneration = previousGeneration;
      localRestartManager = manager;
      localRestartToken = switchToken;
      super.continueKifuSyncAfterLocalRestart(primary, previousGeneration, manager, switchToken);
    }

    @Override
    protected boolean confirmStartingPositionConversion() {
      return true;
    }

    @Override
    public String getTitle() {
      return "Trial regression";
    }

    @Override
    public void setTitle(String title) {}

    @Override
    protected int showImportedRulesFailurePrompt(String message) {
      rulesFailurePromptCount++;
      Runnable meanwhile = duringRulesFailurePrompt;
      duringRulesFailurePrompt = null;
      if (meanwhile != null) meanwhile.run();
      return rulesFailureChoice;
    }

    @Override
    public void extraMode(ExtraMode currentMode, ExtraMode previousMode) {}

    @Override
    public BoardHistoryNode getDisplayNode() {
      return Lizzie.board.getHistory().getCurrentHistoryNode();
    }

    @Override
    public void scheduleResumeAnalysisAfterLoad(int delayMillis, Runnable action) {
      scheduledResumeCount++;
      scheduledResume =
          () -> {
            scheduledResumeRan = true;
            action.run();
          };
    }

    @Override
    public boolean isUserAnalysisPaused() {
      return userAnalysisPaused;
    }

    @Override
    public void onMainEnginePonder() {}

    @Override
    public void clearSelectImage() {}

    @Override
    public void clearKataEstimate() {}

    @Override
    public void requestAnalysisRefresh() {}

    @Override
    public void requestAnalysisTitleUpdate() {}

    @Override
    public void refresh() {}

    @Override
    public void refreshAfterMove() {}

    @Override
    public void updateTitle() {}

    @Override
    public void resetTitle() {}

    @Override
    public void renderVarTree(int vw, int vh, boolean changeSize, boolean needGetEnd) {}
  }

  private static final class SilentBoardRenderer extends BoardRenderer {
    private SilentBoardRenderer() {
      super(false);
    }

    @Override
    public void removedrawmovestone() {}
  }

  private static final class SilentMenu extends Menu {
    private SilentMenu() {}

    @Override
    public void toggleEngineMenuStatus(boolean isPondering, boolean isThinking) {}

    @Override
    public void toggleDoubleMenuGameStatus() {}
  }
}
