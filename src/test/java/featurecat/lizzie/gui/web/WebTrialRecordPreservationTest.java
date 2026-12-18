package featurecat.lizzie.gui.web;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineFollowController;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotRestoreProtocolFixture;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.LeelazEngineCommandSink;
import featurecat.lizzie.gui.BoardRenderer;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.gui.VariationTreeTrialCapture;
import featurecat.lizzie.util.AtomicSgfFileWriter;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WebTrialRecordPreservationTest {
  @TempDir Path directory;

  @ParameterizedTest
  @CsvSource({"true, edit", "false, edit", "true, exit", "false, idle", "true, settledExit",
      "true, userPause"})
  void setupEditRetiresWebTrialBeforeRestoringEditedCursor(boolean analyzing, String exit)
      throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false);
        var rules = RulesLayerTestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]AB[aa]PL[B];W[ee](;B[bb])(;B[cc]))", true);
      BoardHistoryNode anchor = history.getStart().next().orElseThrow();
      history.setHead(anchor);
      board.setHistory(history);
      CountDownLatch confirmed = new CountDownLatch(1);
      CountDownLatch navigating = new CountDownLatch(1);
      CountDownLatch finishNavigation = new CountDownLatch(1);
      AtomicBoolean entered = new AtomicBoolean();
      boolean userPauses = exit.equals("userPause");
      AtomicBoolean resumedAfterPause = new AtomicBoolean();
      Leelaz engine = new Leelaz("") {
        @Override public boolean isStarted() { return true; }
        @Override public void ponder() {
          if (Lizzie.frame.isUserAnalysisPaused()) resumedAfterPause.set(true);
          Pondering();
        }
        @Override public void togglePonder() { notPondering(); }
        @Override public void notPondering() {
          if (entered.get() && !SwingUtilities.isEventDispatchThread() && navigating.getCount() != 0) {
            if (!userPauses) super.notPondering();
            navigating.countDown();
            await(finishNavigation);
          }
          super.notPondering();
          if (SwingUtilities.isEventDispatchThread() && board.getHistory() != history
              && !board.isEngineAlignmentPending()) {
            confirmed.countDown();
          }
        }
      };
      engine.isLoaded = true;
      EngineManager.isEmpty = false;
      Lizzie.setPrimaryEngine(engine);
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      f.manager.setOverrideSinkForTest(Lizzie.frame::setDisplayNodeOverride);
      EngineFollowController controller = new EngineFollowController(new LeelazEngineCommandSink());
      f.manager.setEngineFollowController(controller);
      Lizzie.engineFollowController = controller;
      f.enter();
      controller.awaitIdle();
      entered.set(true);
      int entryCommands = transport.commands().size();
      if (analyzing) engine.ponder();
      BoardHistoryNode desktopNode = anchor.getVariation(1).orElseThrow();
      f.send(f.owner, "trial_navigate", "childIndex", 0);
      try {
        await(navigating);
        if (userPauses) {
          SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
          assertTrue(Lizzie.frame.isUserAnalysisPaused());
        }
        history.setHead(desktopNode);
        f.enqueue(f.owner, "trial_reset");
        if (!exit.equals("edit")) {
          // The edit has published the replacement, but its desktop sync has not yet run.
          LizzieFrame.boardRenderer = new BoardRenderer(false) {
            @Override public void clearAfterMove() {
              if (exit.equals("idle")) f.events.timers.get(f.events.timers.size() - 1).callback.run();
              else f.send(f.owner, "exit_trial");
              if (exit.equals("settledExit")) {
                finishNavigation.countDown();
                try {
                  controller.awaitIdle();
                } catch (Exception failure) {
                  throw new AssertionError(failure);
                }
              }
            }
          };
        }
        SwingUtilities.invokeAndWait(() -> board.editMove(new int[] {0, 0}, false, true));
        f.events.drain();
        f.manager.trialReset("owner");
        f.manager.trialNavigateForward("owner", 0);
        assertNull(f.manager.getTrialOwnerForTest());
        BoardHistoryNode edited = board.getHistory().getCurrentHistoryNode();
        assertNotSame(desktopNode, edited);
        assertArrayEquals(new int[] {2, 2}, edited.getData().lastMove.orElseThrow());
        assertEquals(Stone.EMPTY, edited.getData().stones[Board.getIndex(0, 0)]);
        assertSame(edited, Lizzie.frame.getDisplayNode());
        if (!exit.equals("settledExit")) {
          assertEquals(entryCommands, transport.commands().size(), "the trial still owns the engine");
        }
      } finally {
        finishNavigation.countDown();
        controller.awaitIdle();
      }
      await(confirmed);
      SwingUtilities.invokeAndWait(() -> assertEquals(analyzing && !userPauses, engine.isPondering()));
      assertFalse(resumedAfterPause.get());
      assertEquals(List.of("play W E1", "play B B4", "play W E1", "play B C3"), transport.commands().stream().skip(entryCommands)
          .filter(command -> command.startsWith("play ")).toList());
    }
  }

  @Test
  void navigationInheritsResumeWhileTheConfirmedDisplayIsStartingAnalysis() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open()) {
      var resumeStarted = new CountDownLatch(1);
      var releaseResume = new CountDownLatch(1);
      Leelaz engine = new Leelaz("") {
        @Override public void ponder() {
          resumeStarted.countDown();
          await(releaseResume);
          // Use the real admission check at the GTP boundary.
          sendCommand("kata-analyze " + (Lizzie.frame.getDisplayNode().getData().blackToPlay ? "B" : "W") + " 10");
        }
      };
      engine.Pondering();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      f.enter();
      try {
        await(resumeStarted);
        assertTrue(follow.permitsDisplayedPosition(anchor));
        f.manager.trialNavigateForward("owner", 0);
      } finally {
        releaseResume.countDown();
        follow.awaitIdle();
      }
      assertTrue(follow.permitsDisplayedPosition(anchor.next().orElseThrow()));
      assertEquals(List.of("kata-analyze B 10"),
          transport.commands().stream().filter(command -> command.startsWith("kata-analyze")).toList());
      assertEquals("kata-analyze B 10", transport.commands().get(transport.commands().size() - 1));
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @Test
  void queuedTrialPositionsNeverReplayOnAReplacementReader() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open()) {
      var fence = new CountDownLatch(1);
      Leelaz engine = new Leelaz("");
      engine.isKatago = true;
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if (command.equals("name") && fence.getCount() != 0) {
          fence.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      f.enter();
      await(fence);
      f.manager.trialNavigateForward("owner", 0);
      f.manager.trialReset("owner");
      var before = transport.commands();
      transport.replaceReader();
      follow.awaitIdle();
      assertEquals(before, transport.commands());
      assertFalse(follow.permitsDisplayedPosition(anchor));
      f.manager.trialNavigateForward("owner", 0);
      follow.awaitIdle();
      assertTrue(follow.permitsDisplayedPosition(anchor.next().orElseThrow()));
      assertTrue(transport.commands().subList(before.size(), transport.commands().size())
          .contains("play W B4"));
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void admittedTrialReplayStaysOnItsCapturedConnections(boolean replaceMirror) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open()) {
      var admitted = new CountDownLatch(1);
      var dispatch = new CountDownLatch(1);
      Leelaz engine = new Leelaz("") {
        @Override public void notPondering() {
          super.notPondering();
          admitted.countDown();
          await(dispatch);
        }
      };
      var success = ExactSnapshotRestoreProtocolFixture.Response.success();
      var primaryTransport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> success);
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      Leelaz oldSecond = Lizzie.leelaz2;
      try {
        var replacement = new Leelaz("");
        var replacementTransport = ExactSnapshotRestoreProtocolFixture.install(replacement, command -> success);
        if (replaceMirror) {
          Lizzie.config.extraMode = featurecat.lizzie.ExtraMode.Double_Engine;
          Lizzie.leelaz2 = new Leelaz("");
          ExactSnapshotRestoreProtocolFixture.install(Lizzie.leelaz2, command -> success);
        }
        f.enter();
        await(admitted);
        if (replaceMirror) Lizzie.leelaz2 = replacement;
        else primaryTransport.replaceReader();
        dispatch.countDown();
        follow.awaitIdle();
        assertFalse(follow.permitsDisplayedPosition(anchor));
        assertTrue((replaceMirror ? replacementTransport : primaryTransport).commands().isEmpty());
      } finally {
        dispatch.countDown();
        try {
          f.manager.exitTrial("owner");
          follow.awaitIdle();
        } finally {
          Lizzie.leelaz2 = oldSecond;
        }
      }
    }
  }

  @Test
  void trialExitResumesAtTheSelectedCommentNode() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      Leelaz engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      var history = SGFParser.parseSgf("(;SZ[5];B[aa];DD[true]C[note];W[bb])", true);
      var note = history.getStart().next().orElseThrow().next(true).orElseThrow();
      assertTrue(note.getData().dummy);
      assertEquals("note", note.getData().comment);
      history.setHead(note);
      Lizzie.board.setHistory(history);
      var follow = installEngineFollow(f, engine);
      f.enter();
      f.manager.trialNavigateForward("owner", 0);
      follow.awaitIdle();
      assertSame(note.next().orElseThrow(), Lizzie.frame.getDisplayNode());
      engine.Pondering();
      int beforeExit = transport.commands().size();
      f.send(f.owner, "exit_trial");
      follow.awaitIdle();
      assertSame(note, Lizzie.frame.getDisplayNode());
      assertFalse(Lizzie.board.isEngineAlignmentPending(), "the desktop cursor must be confirmed");
      List<String> replay = transport.commands().stream().skip(beforeExit).toList();
      assertEquals(List.of("play B A5"), replay.stream().filter(c -> c.startsWith("play ")).toList());
      String player = note.getData().blackToPlay ? "B" : "W";
      assertTrue(replay.get(replay.size() - 1).startsWith("kata-analyze " + player + " "), replay.toString());
      assertTrue(engine.isPondering());
      transport.emitAnalysisInfo("info move C3 visits 200 winrate 0.7 prior 0.7 lcb 0.7 "
          + "scoreMean 1 scoreStdev 2 order 0 pv C3");
      assertEquals(200, note.getData().getPlayouts());
      assertEquals(0, note.previous().orElseThrow().getData().getPlayouts());
      f.enter();
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "true, true"})
  void continueRestoresDisplayAfterExternalCommandInvalidatesPendingFence(
      boolean continueBeforeAck, boolean handingBack) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var fence = new CountDownLatch(1);
      var holdFence = new AtomicBoolean(!handingBack);
      String external = "set_position W E1";
      var externalSent = new CountDownLatch(1);
      Leelaz engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if (command.equals("name") && holdFence.compareAndSet(true, false)) {
          fence.countDown();
          return null;
        }
        if (command.equals(external)) {
          externalSent.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      f.enter();
      if (handingBack) {
        follow.awaitIdle();
        holdFence.set(true);
        f.manager.exitTrial("owner");
      }
      await(fence);
      List<String> raw = transport.rawCommands();
      String fenceId = raw.get(raw.size() - 1).split(" ")[0];
      engine.sendCommand(external);
      await(externalSent);
      if (!continueBeforeAck) {
        transport.respond("=" + fenceId);
        follow.awaitIdle();
      }
      assertFalse(follow.permitsDisplayedPosition(anchor));
      int beforeContinue = transport.commands().size();
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
      if (continueBeforeAck) transport.respond("=" + fenceId);
      // A real GTP reader returns the fence response before the external command's response.
      String externalLine = transport.rawCommands().stream()
          .filter(line -> line.endsWith(external)).findFirst().orElseThrow();
      transport.respond("=" + externalLine.split(" ")[0]);
      follow.awaitIdle();
      assertEquals(!handingBack, follow.isTrialActive());
      assertFalse(Lizzie.board.isEngineAlignmentPending());
      List<String> retry = transport.commands().stream().skip(beforeContinue).toList();
      assertTrue(follow.permitsDisplayedPosition(anchor), "expected a fresh restore, got " + retry);
      assertTrue(retry.indexOf("play B A5") >= 0 && retry.indexOf("play B A5") < retry.indexOf("name"));
      assertTrue(retry.get(retry.size() - 1).startsWith("kata-analyze W "), retry.toString());
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @Test
  void continueCanRestorePrisonerSnapshotAfterAreaRulesAreConfirmed() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var history = SGFParser.parseSgf(
          "(;SZ[5]AP[KG-next]AB[aa]PL[W]KGRP[KG-next/1 20 4 0 -])", true);
      var root = history.getStart();
      assertEquals(4, root.getData().blackCaptures);
      Lizzie.board.setHistory(history);
      var engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      engine.started = true;
      engine.enableAutoSettleMatchRulesForTest();
      engine.commandLists.add("loadsgf");
      var follow = installEngineFollow(f, engine);
      assertTrue(engine.applyEngineRules(KataGoRules.parse("japanese").orElseThrow()));
      f.enter();
      follow.awaitIdle();
      assertFalse(follow.permitsDisplayedPosition(root));
      assertTrue(transport.commands().stream().noneMatch(c -> c.startsWith("kata-analyze ")));

      assertTrue(engine.applyEngineRules(KataGoRules.parse("chinese").orElseThrow()));
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
      follow.awaitIdle();
      assertTrue(follow.permitsDisplayedPosition(root));
      assertTrue(transport.commands().stream().anyMatch(c -> c.startsWith("kata-analyze W ")));
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @Test
  void continueRetriesARejectedTrialMoveAndWaitsForFreshConfirmation() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var rejectOnce = new AtomicBoolean(true);
      var retryFence = new CountDownLatch(1);
      var holdFence = new AtomicBoolean(false);
      var engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if (command.equals("play B A5") && rejectOnce.getAndSet(false)) {
          return ExactSnapshotRestoreProtocolFixture.Response.error("move temporarily rejected");
        }
        if (command.equals("name") && holdFence.compareAndSet(true, false)) {
          retryFence.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      f.enter();
      follow.awaitIdle();
      assertFalse(follow.permitsDisplayedPosition(anchor));
      holdFence.set(true);
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
      try {
        await(retryFence);
        assertFalse(follow.permitsDisplayedPosition(anchor));
        assertFalse(engine.isPondering());
      } finally {
        transport.acknowledgeLastCommand();
        follow.awaitIdle();
      }
      assertTrue(follow.permitsDisplayedPosition(anchor));
      assertEquals(2, transport.commands().stream().filter("play B A5"::equals).count());
      assertTrue(transport.commands().stream().anyMatch(c -> c.startsWith("kata-analyze W ")));
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @Test
  void rejectedConsoleMoveLeavesAnalysisOnTheDisplayedVariation() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      Leelaz engine = trialAnalysisEngine();
      var analysisSent = new CountDownLatch(1);
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if (command.startsWith("kata-analyze ")) analysisSent.countDown();
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      f.enter();
      f.manager.trialNavigateForward("owner", 0);
      follow.awaitIdle();
      var displayed = anchor.next().orElseThrow();
      assertSame(displayed, Lizzie.frame.getDisplayNode());
      assertTrue(follow.permitsDisplayedPosition(displayed));
      var before = transport.commands();
      assertTrue(before.contains("play W B4"));
      assertFalse(engine.sendRawConsoleCommand("9 kata-genmove_analyze B 10"));
      assertFalse(engine.genmove("B", true));
      assertEquals(before, transport.commands());
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
      await(analysisSent);
      List<String> after = transport.commands();
      assertTrue(after.stream().skip(before.size())
          .anyMatch(command -> command.startsWith("kata-analyze B ")), () -> "commands=" + after
              + ", pondering=" + engine.isPondering() + ", paused=" + Lizzie.frame.isUserAnalysisPaused());
      // The latch opens inside the physical write. The writer starts the new analysis payload only
      // after that write returns, and drops an info line that entered before it did.
      awaitCommandSendFinished(engine);
      transport.emitAnalysisInfo("info move C3 visits 200 winrate 0.7 prior 0.7 lcb 0.7 "
          + "scoreMean 1 scoreStdev 2 order 0 pv C3");
      assertSame(anchor, Lizzie.board.getHistory().getCurrentHistoryNode());
      assertEquals(0, anchor.getData().getPlayouts());
      assertEquals(200, displayed.getData().getPlayouts());
      f.manager.exitTrial("owner");
      follow.awaitIdle();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"boardsize 19", "rectangular_boardsize 9 13", "komi 0.5", "loadsgf foreign.sgf"})
  void continueRestoresGameSettingsBeforeAnalyzingOrdinaryTrial(String foreign) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var history = SGFParser.parseSgf("(;SZ[5]KM[3.5];B[aa];W[bb])", true);
      var anchor = history.getStart().next().orElseThrow();
      history.setHead(anchor);
      Lizzie.board.setHistory(history);
      var engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      var follow = installEngineFollow(f, engine);
      f.enter();
      try {
        f.manager.trialNavigateForward("owner", 0);
        follow.awaitIdle();
        var displayed = anchor.next().orElseThrow();
        assertTrue(follow.permitsDisplayedPosition(displayed));
        assertTrue(engine.sendRawConsoleCommand("91 " + foreign));
        assertTrue(transport.rawCommands().contains("91 " + foreign));
        assertFalse(follow.permitsDisplayedPosition(displayed));
        int beforeContinue = transport.commands().size();
        SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
        follow.awaitIdle();
        List<String> retry = transport.commands().stream().skip(beforeContinue).toList();
        assertTrue(retry.get(retry.size() - 1).startsWith("kata-analyze B "), retry.toString());
        int firstMove = retry.indexOf("play B A5");
        assertTrue(firstMove >= 0 && retry.indexOf("play W B4") > firstMove, retry.toString());
        if (!foreign.startsWith("komi")) {
          assertTrue(retry.subList(0, firstMove).contains("boardsize 5"), retry.toString());
        }
        if (foreign.startsWith("komi") || foreign.startsWith("loadsgf")) {
          assertTrue(retry.subList(0, firstMove).contains("komi 3.5"), retry.toString());
        }
        assertTrue(follow.permitsDisplayedPosition(displayed));
      } finally {
        f.manager.exitTrial("owner");
        follow.awaitIdle();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"loadsgf foreign.sgf", "kata-set-rules japanese"})
  void continueRestoresDeclaredRulesAfterForeignWrite(String foreign) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var engine = trialAnalysisEngine();
      var analysisRules = new AtomicReference<KataGoRules>();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if (command.startsWith("kata-analyze ")) analysisRules.set(engine.currentConfirmedRules());
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var anchor = installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      var chinese = KataGoRules.parse("chinese").orElseThrow();
      Lizzie.board.getHistory().publishExternalRules("chinese");
      engine.started = true;
      engine.enableAutoSettleMatchRulesForTest();
      assertTrue(engine.applyEngineRules(chinese));
      f.enter();
      try {
        follow.awaitIdle();
        assertTrue(follow.permitsDisplayedPosition(anchor));
        assertTrue(engine.sendRawConsoleCommand("91 " + foreign));
        assertNull(engine.currentConfirmedRules());
        SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
        follow.awaitIdle();
        assertTrue(transport.commands().stream().anyMatch(c -> c.startsWith("kata-analyze W ")));
        assertNotNull(analysisRules.get(), "foreign rules must be reconciled before analysis");
        assertTrue(analysisRules.get().semanticallyEquals(chinese));
      } finally {
        f.manager.exitTrial("owner");
        follow.awaitIdle();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"boardsize 5", "komi 3.5"})
  void rejectedGameSettingBlocksTrialAnalysis(String rejected) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var reject = new AtomicBoolean();
      var engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command ->
          reject.get() && command.equals(rejected)
              ? ExactSnapshotRestoreProtocolFixture.Response.error("unsupported")
              : ExactSnapshotRestoreProtocolFixture.Response.success());
      var anchor = installTrial(f, engine);
      Lizzie.board.getHistory().getGameInfo().setKomiNoMenu(3.5);
      var follow = Lizzie.engineFollowController;
      f.enter();
      try {
        follow.awaitIdle();
        assertTrue(engine.sendRawConsoleCommand("91 boardsize 19"));
        reject.set(true);
        SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
        follow.awaitIdle();
        assertFalse(follow.permitsDisplayedPosition(anchor));
        assertTrue(transport.commands().stream().noneMatch(c -> c.startsWith("kata-analyze")));
      } finally {
        reject.set(false);
        f.manager.exitTrial("owner");
        follow.awaitIdle();
      }
    }
  }

  private static Leelaz trialAnalysisEngine() throws Exception {
    Leelaz engine = new Leelaz("") {
      @Override public boolean isStarted() { return true; }
    };
    engine.isKatago = true;
    return engine;
  }

  @Test
  void webTrialAndDesktopHandbackCanScoreAfterAReplayedButtonReset() throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open()) {
      var history = SGFParser.parseSgf(
          "(;AP[KG-next]SZ[5]RU[aga-button];B[aa];W[bb];B[];W[cc]PL[W];W[dd];W[ee])", true);
      var target = history.getEnd();
      history.setHead(target);
      Lizzie.board.setHistory(history);
      var engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      var follow = installEngineFollow(f, engine);
      engine.started = true;
      engine.canAddPlayer = true;
      engine.enableAutoSettleMatchRulesForTest();
      assertTrue(engine.applyEngineRules(KataGoRules.parse("aga-button").orElseThrow()));
      f.enter();
      try {
        follow.awaitIdle();
        assertTrue(follow.permitsDisplayedPosition(target));
        engine.sendCommand("final_score");
        assertEquals(List.of("play W D2", "play W E1", "final_score"), transport.commands().stream()
            .filter(command -> command.startsWith("play ") || command.equals("final_score")).toList());
      } finally {
        f.manager.exitTrial("owner");
        follow.awaitIdle();
      }
      assertFalse(Lizzie.board.isEngineAlignmentPending());
      engine.sendCommand("final_score");
      assertEquals(List.of("play W D2", "play W E1", "final_score", "play W D2", "play W E1",
              "final_score"), transport.commands().stream()
          .filter(command -> command.startsWith("play ") || command.equals("final_score")).toList());
    }
  }

  private static BoardHistoryNode installTrial(WebTrialTestFixture f, Leelaz engine) {
    var history = SGFParser.parseSgf("(;SZ[5];B[aa];W[bb])", true);
    var anchor = history.getStart().next().orElseThrow();
    history.setHead(anchor);
    Lizzie.board.setHistory(history);
    installEngineFollow(f, engine);
    return anchor;
  }

  private static EngineFollowController installEngineFollow(WebTrialTestFixture f, Leelaz engine) {
    engine.isLoaded = true;
    EngineManager.isEmpty = false;
    Lizzie.setPrimaryEngine(engine);
    var follow = new EngineFollowController(new LeelazEngineCommandSink());
    Lizzie.engineFollowController = follow;
    f.manager.setEngineFollowController(follow);
    f.manager.setOverrideSinkForTest(Lizzie.frame::setDisplayNodeOverride);
    return follow;
  }

  @Test
  void foregroundAnalysisFollowsOnlyTheConfirmedTrialDisplay() throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false);
        var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19];B[pd](;W[dd])(;AW[aa]AB[ab][ba]PL[W]))", true);
      BoardHistoryNode anchor = history.getStart().next().orElseThrow();
      history.setHead(anchor);
      Lizzie.board.setHistory(history);
      Leelaz engine = new Leelaz("") {
        @Override public boolean isStarted() { return true; }
        @Override public void ponder() {
          Pondering();
          sendCommand("kata-analyze W 10");
        }
      };
      engine.isKatago = true;
      engine.commandLists.add("loadsgf");
      var hold = new AtomicReference<CountDownLatch>();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        CountDownLatch held = command.equals("name") ? hold.getAndSet(null) : null;
        if (held != null) {
          held.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var follow = installEngineFollow(f, engine);
      f.enter();
      follow.awaitIdle();
      assertTrue(follow.permitsDisplayedPosition(anchor));

      var fence = new CountDownLatch(1);
      hold.set(fence);
      f.manager.trialNavigateForward("owner", 0);
      try {
        await(fence);
        SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
        engine.sendCommand("kata-analyze W 10");
        assertFalse(transport.commands().contains("kata-analyze W 10"));
        // The old fence will settle after the display has moved to an unplayable sibling.
        f.manager.trialReset("owner");
        f.manager.trialNavigateForward("owner", 1);
      } finally {
        transport.acknowledgeLastCommand();
      }
      follow.awaitIdle();
      var invalid = anchor.getVariation(1).orElseThrow();
      assertSame(invalid, Lizzie.frame.getDisplayNode());
      assertFalse(follow.permitsDisplayedPosition(invalid));
      List<String> rejected = transport.commands();
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
      engine.sendCommand("kata-analyze W 10");
      assertEquals(rejected, transport.commands(), "Continue must not replay the desktop anchor");
      String info = "info move C13 visits 200 winrate 0.7 prior 0.7 lcb 0.7 "
          + "scoreMean 1 scoreStdev 2 order 0 pv C13";
      transport.emitAnalysisInfo(info);
      assertEquals(0, invalid.getData().getPlayouts());

      f.manager.trialReset("owner");
      follow.awaitIdle();
      assertTrue(follow.permitsDisplayedPosition(anchor));
      assertTrue(transport.commands().contains("kata-analyze W 10"));
      transport.emitAnalysisInfo(info);
      assertEquals(200, anchor.getData().getPlayouts());
      engine.sendCommand("play W D4");
      assertFalse(follow.permitsDisplayedPosition(anchor));

      engine.notPondering();
      var retiredFence = new CountDownLatch(1);
      hold.set(retiredFence);
      f.manager.trialNavigateForward("owner", 0);
      await(retiredFence);
      transport.replaceReader();
      follow.awaitIdle();
      var supported = anchor.getVariation(0).orElseThrow();
      assertFalse(follow.permitsDisplayedPosition(supported));
      int beforeRetry = transport.commands().size();
      SwingUtilities.invokeAndWait(Lizzie.frame::togglePonderMannul);
      follow.awaitIdle();
      assertTrue(follow.permitsDisplayedPosition(supported));
      List<String> retry = transport.commands().subList(beforeRetry, transport.commands().size());
      assertTrue(retry.indexOf("play W D16") >= 0 && retry.indexOf("play W D16") < retry.indexOf("name"));
      assertTrue(retry.indexOf("name") < retry.indexOf("kata-analyze W 10"));
      f.manager.exitTrial("owner");
      follow.awaitIdle();
      assertFalse(follow.isTrialActive());
      assertFalse(Lizzie.board.isEngineAlignmentPending());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"reset", "back", "forward", "child"})
  void directNavigationCannotPublishAReplacedHistory(String operation) throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture()) {
      f.manager.applyTrialMove("owner", 1, 1);
      BoardHistoryNode child = f.display.get();
      if (operation.equals("forward") || operation.equals("child")) f.manager.trialReset("owner");
      BoardHistoryNode before = f.display.get();
      f.events.publications.clear();
      f.board.setHistory(new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
      switch (operation) {
        case "reset" -> f.manager.trialReset("owner");
        case "child" -> f.manager.trialNavigateForward("owner", f.anchor.variations.indexOf(child));
        default -> f.manager.trialNavigate("owner", operation);
      }
      assertSame(before, f.display.get());
      assertTrue(f.events.publications.isEmpty());
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void setupHistoryCopiesKeepOnlyGameOwnedPlaceholders(boolean authored, boolean mirror)
      throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false);
        var rules = RulesLayerTestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[5]AB[aa]" + (authored ? ";DD[true]C[author]" : "") + ")", true);
      history.toStart();
      board.setHistory(history);
      f.enter();
      assertEquals(1, history.getStart().numberOfChildren());
      assertTrue(history.getStart().getVariations().get(0).getData().dummy);
      if (mirror) board.SpinAndMirror(3);
      else board.editMove(new int[] {0, 0}, false, true);
      assertNull(f.manager.getTrialOwnerForTest());
      for (int step = 0; step < (mirror ? 1 : 3); step++) {
        if (step == 1) board.cleanedit();
        if (step == 2) board.reedit();
        BoardHistoryNode root = board.getHistory().getStart();
        assertEquals(authored ? 1 : 0, root.numberOfChildren());
        if (authored) assertEquals("author", root.getVariations().get(0).getData().comment);
        assertEquals(step == 1 ? Stone.BLACK : Stone.EMPTY,
            root.getData().stones[Board.getIndex(0, 0)]);
      }
    }
  }

  @Test
  void rejectedSetupEditLeavesTheLiveWebReservationUsable() throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false);
        var rules = RulesLayerTestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5]AB[ba]AW[ab]PL[B];B[aa])", true);
      BoardHistoryNode played = history.getEnd();
      history.setHead(played);
      board.setHistory(history);
      f.enter();
      BoardHistoryNode placeholder = played.getVariations().get(0);
      history.toStart();
      // Turning ba white would make the recorded first move a suicide.
      board.editMove(new int[] {1, 0}, true, false);
      assertSame(history, board.getHistory());
      assertSame(placeholder, played.getVariations().get(0));
      assertSame(played, f.display.get());
      f.send(f.owner, "trial_move", "x", 3, "y", 3);
      assertSame(played.getVariation(1).orElseThrow(), f.display.get());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void editRestoreKeepsAcceptedWebMovesAndRejectsRequestsForTheReplacedTree(boolean redo)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      Board board = Lizzie.board;
      board.saveListForEdit();
      if (redo) board.cleanedit();
      WebBoardManager manager = new WebBoardManager(new WebTrialTestFixture.Events());
      manager.setDesktopRefresherForTest(() -> {});
      FutureTask<Void> lateMove = new FutureTask<>(() -> manager.applyTrialMove("owner", 2, 2), null);
      Thread web = new Thread(lateMove, "test-trial-move-during-edit-restore");
      web.setDaemon(true);
      AtomicBoolean startLateMove = new AtomicBoolean();
      BoardHistoryList live = new BoardHistoryList(BoardData.empty(5, 5)) {
        @Override public featurecat.lizzie.analysis.GameInfo getGameInfo() {
          if (startLateMove.compareAndSet(true, false)) {
            // Undo/redo carries over the live game info after capturing its return snapshot.
            web.start();
            awaitBlockedOn(web, board, lateMove);
          }
          return super.getGameInfo();
        }
      };
      try {
        board.setHistory(live);
        assertTrue(manager.enterTrial("owner", live.getStart()));
        manager.applyTrialMove("owner", 1, 1);
        BoardHistoryNode accepted = live.getStart().getVariation(1).orElseThrow();
        startLateMove.set(true);
        if (redo) board.reedit();
        else board.cleanedit();
        lateMove.get(5, TimeUnit.SECONDS);
        assertTrue(accepted.getVariations().isEmpty());
        if (redo) board.cleanedit();
        else board.reedit();
        BoardHistoryNode restored = board.getHistory().getStart().getVariation(1).orElseThrow();
        assertArrayEquals(new int[] {1, 1}, restored.getData().lastMove.orElseThrow());
        assertTrue(restored.getVariations().isEmpty());
      } finally {
        web.join(5000);
        manager.stop();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void setupEditKeepsWebMoveCommittedWhileEditorWaitsForBoard(boolean mirror) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[5]AB[aa];W[ee])", true);
      board.setHistory(history);
      BoardHistoryNode anchor = history.getEnd();
      history.setHead(anchor);
      WebBoardManager manager = new WebBoardManager(new WebTrialTestFixture.Events());
      manager.setDesktopRefresherForTest(() -> {});
      assertTrue(manager.enterTrial("owner", anchor));

      FutureTask<Void> edit = new FutureTask<>(() -> {
        if (mirror) board.SpinAndMirror(3);
        else board.editMove(new int[] {0, 0}, false, true);
        return null;
      });
      Thread editor = new Thread(edit, "test-desktop-setup-edit");
      editor.setDaemon(true);
      try {
        synchronized (board) {
          editor.start();
          awaitBlockedOn(editor, board, edit);
          manager.applyTrialMove("owner", 1, 2);
          assertEquals(2, anchor.numberOfChildren());
        }
        edit.get(5, TimeUnit.SECONDS);
        manager.applyTrialMove("owner", 3, 3);
        assertEquals(0, anchor.getVariation(1).orElseThrow().numberOfChildren(),
            "a command from the replaced history cannot extend the old web variation");
        manager.exitTrial("owner");
        for (BoardHistoryList result : List.of(board.getHistory(),
            SGFParser.parseSgf(save(board, false, false), true))) {
          BoardHistoryNode edited = result.getStart().next().orElseThrow();
          assertEquals(Stone.EMPTY, edited.getData().stones[Board.getIndex(0, 0)]);
          assertEquals(mirror ? Stone.BLACK : Stone.EMPTY,
              edited.getData().stones[Board.getIndex(4, 0)]);
          assertEquals(2, edited.numberOfChildren(), "the accepted web variation survives the edit");
          assertArrayEquals(new int[] {mirror ? 3 : 1, 2},
              edited.getVariation(1).orElseThrow().getData().lastMove.orElseThrow());
        }
      } finally {
        editor.join(5000);
        manager.stop();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "(;SZ[19]C[anchor])",
      "(;SZ[19];B[dd]C[anchor])",
      "(;SZ[19];B[dd];W[]C[anchor])",
      "(;SZ[19];B[dd];AE[dd]AW[cc]PL[B]C[anchor])"
  })
  void trialPlaceholdersRemainSaveableWithoutChangingTheMainline(String initial) throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false)) {
      configure();
      BoardHistoryList history = SGFParser.parseSgf(initial, true);
      f.board.setHistory(history);
      BoardHistoryNode anchor = history.getEnd();
      history.setHead(anchor);
      f.manager.setMainlineTailSupplier(() -> anchor);
      BoardData original = anchor.getData().clone();
      String before = save(f.board, true, true);
      String beforeRaw = save(f.board, true, false);

      f.enter();
      BoardData dummy = anchor.variations.get(0).getData();
      assertTrue(dummy.dummy);
      assertTrue(dummy.isPassNode());
      assertTrue(dummy.lastMove.isEmpty());
      assertEquals(original.blackToPlay, dummy.blackToPlay);
      assertEquals(original.moveNumber, dummy.moveNumber);
      assertArrayEquals(original.stones, dummy.stones);
      assertEquals(original.zobrist, dummy.zobrist);
      assertEquals("", dummy.comment);
      assertEquals(0, dummy.getPlayouts());
      assertTrue(dummy.getProperties().isEmpty());
      assertTrue(save(f.board, false, false).contains("DD[true]"));
      f.send(f.owner, "exit_trial");
      assertTrue(anchor.variations.isEmpty(), "unused mainline reservation is removed");
      assertEquals(before, save(f.board, true, true));

      f.enter();
      f.send(f.owner, "trial_move", "x", 4, "y", 4);
      BoardHistoryNode firstTrial = f.display.get();
      f.send(f.owner, "trial_reset");
      f.send(f.owner, "trial_navigate", "childIndex", 0);
      assertSame(anchor, f.display.get(), "the dummy cannot become the trial cursor");
      f.send(f.owner, "trial_move", "x", 5, "y", 5);
      f.send(f.owner, "exit_trial");

      assertSame(anchor, history.getCurrentHistoryNode());
      assertSame(anchor, history.getMainEnd());
      assertEquals(original.blackToPlay, anchor.getData().blackToPlay);
      assertEquals(original.moveNumber, anchor.getData().moveNumber);
      assertArrayEquals(original.stones, anchor.getData().stones);
      assertEquals(3, anchor.variations.size());
      assertTrue(anchor.variations.get(0).getData().dummy);
      assertSame(firstTrial, anchor.variations.get(1));

      String normal = save(f.board, false, false);
      String raw = save(f.board, true, false);
      String comments = save(f.board, true, true);
      assertEquals(1, occurrences(normal, "C[anchor]"));
      // Raw export retains root metadata but omits ordinary move comments; keep that contract.
      assertEquals(occurrences(beforeRaw, "C[anchor]"), occurrences(raw, "C[anchor]"));
      assertEquals(1, occurrences(comments, "C[anchor]"));
      Path savedFile = directory.resolve("trial.sgf");
      AtomicSgfFileWriter.write(savedFile, raw);
      BoardHistoryList restored = SGFParser.parseSgf(Files.readString(savedFile), true);
      BoardHistoryNode restoredAnchor = restored.getMainEnd();
      assertArrayEquals(original.stones, restoredAnchor.getData().stones);
      assertEquals(original.blackToPlay, restoredAnchor.getData().blackToPlay);
      assertEquals(3, restoredAnchor.variations.size());
      assertTrue(restoredAnchor.variations.get(0).getData().dummy);
      Stone expectedColor = original.blackToPlay ? Stone.BLACK : Stone.WHITE;
      for (int index = 1; index <= 2; index++) {
        BoardData move = restoredAnchor.variations.get(index).getData();
        assertTrue(move.isMoveNode());
        assertEquals(expectedColor, move.lastMoveColor);
        assertArrayEquals(new int[] {index + 3, index + 3}, move.lastMove.orElseThrow());
        assertEquals(!original.blackToPlay, move.blackToPlay);
      }
    }
  }

  @Test
  void existingMainlineAndBranchesAreReusedAndRoundTripInTheirOriginalOrder() throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false)) {
      configure();
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19];B[dd](;W[ee]C[mainline])(;W[ff]C[branch]))", true);
      f.board.setHistory(history);
      BoardHistoryNode anchor = history.getStart().next().orElseThrow();
      history.setHead(anchor);
      var children = List.copyOf(anchor.variations);
      String before = save(f.board, true, true);
      f.enter();
      f.send(f.owner, "trial_move", "x", 5, "y", 5);
      assertSame(children.get(1), f.display.get());
      f.send(f.owner, "trial_reset");
      f.send(f.owner, "trial_move", "x", 4, "y", 4);
      assertSame(children.get(0), f.display.get());
      f.send(f.owner, "exit_trial");
      assertEquals(children, anchor.variations);
      assertEquals(before, save(f.board, true, true));
    }
  }

  @ParameterizedTest
  @CsvSource({
      "board, enter", "history, enter", "board, move", "history, move",
      "board, exit", "history, exit", "board, force", "history, force",
      "board, idle", "history, idle", "board, stop", "history, stop"
  })
  void everyStructuralTransitionWaitsForTheSnapshotOwner(String owner, String operation)
      throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false)) {
      if (!operation.equals("enter")) f.enter();
      Runnable command = switch (operation) {
        case "force" -> f.manager::forceExitTrial;
        case "idle" -> f.events.timers.get(0).callback;
        case "stop" -> f.manager::stop;
        default -> {
          f.enqueue(f.owner, operation.equals("move") ? "trial_move" : operation + "_trial",
              "x", 3, "y", 3);
          yield f.events.work.remove();
        }
      };
      FutureTask<Void> completion = new FutureTask<>(command, null);
      Thread worker = new Thread(completion, "test-trial-" + operation);
      worker.setDaemon(true);
      Object monitor = owner.equals("board") ? f.board : f.board.getHistory();
      try {
        synchronized (monitor) {
          var originalChildren = List.copyOf(f.anchor.variations);
          worker.start();
          awaitBlockedOn(worker, monitor, completion);
          assertEquals(originalChildren, f.anchor.variations);
          assertEquals(operation.equals("enter") ? "" : "owner",
              CompletableFuture.supplyAsync(f.manager::getCurrentTrialOwner)
                  .get(3, TimeUnit.SECONDS),
              "waiting for Board/history must not retain the manager monitor");
        }
        completion.get(5, TimeUnit.SECONDS);
        assertEquals(operation.equals("enter") ? 1 : operation.equals("move") ? 2 : 0,
            f.anchor.variations.size());
      } finally {
        worker.join(5000);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"history", "server"})
  void waitingCommandRevalidatesItsOriginalHistoryAndConnection(String replacement)
      throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture()) {
      WebBoardServer nextServer = new WebBoardServer(new InetSocketAddress("127.0.0.1", 0), 2);
      f.enqueue(f.owner, "trial_move", "x", 3, "y", 3);
      FutureTask<Void> completion = new FutureTask<>(f.events.work.remove(), null);
      Thread worker = new Thread(completion, "test-waiting-web-command");
      worker.setDaemon(true);
      try {
        synchronized (f.board) {
          worker.start();
          awaitBlockedOn(worker, f.board, completion);
          if (replacement.equals("history")) {
            f.board.setHistory(new BoardHistoryList(BoardData.empty(Board.boardWidth, Board.boardHeight)));
          } else {
            f.manager.attachWebSocketServer(nextServer);
          }
        }
        completion.get(5, TimeUnit.SECONDS);
        assertEquals(1, f.anchor.variations.size());
        assertSame(f.anchor, f.display.get());
        assertTrue(f.events.publications.isEmpty());
      } finally {
        worker.join(5000);
        nextServer.stop(1000);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"board", "history"})
  void directEntryOnALiveBranchStillUsesThatHistorysSnapshotOwners(String owner) throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false)) {
      configure();
      BoardHistoryList history = SGFParser.parseSgf(
          "(;SZ[19];B[dd](;W[ee])(;W[ff]))", true);
      f.board.setHistory(history);
      BoardHistoryNode trunk = history.getStart().next().orElseThrow();
      BoardHistoryNode current = trunk.variations.get(0);
      BoardHistoryNode branch = trunk.variations.get(1);
      history.setHead(current);
      assertTrue(f.manager.enterTrial("owner", branch));
      FutureTask<Void> completion = new FutureTask<>(() -> f.manager.applyTrialMove("owner", 6, 6), null);
      Thread worker = new Thread(completion, "test-direct-branch-trial");
      worker.setDaemon(true);
      Object monitor = owner.equals("board") ? f.board : history;
      try {
        synchronized (monitor) {
          worker.start();
          awaitBlockedOn(worker, monitor, completion);
          assertEquals(1, branch.variations.size());
        }
        completion.get(5, TimeUnit.SECONDS);
        assertEquals(2, branch.variations.size());
        assertSame(current, history.getCurrentHistoryNode());
      } finally {
        worker.join(5000);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlineTakebackEndsTrialAtRemovedAnchorOrDisplay(boolean enterAtTip) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open();
        var toolbar = rules.installIdleToolbar()) {
      var engine = trialAnalysisEngine();
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine,
          command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      BoardHistoryNode surviving = installTrial(f, engine);
      BoardHistoryList history = Lizzie.board.getHistory();
      BoardHistoryNode removed = history.getEnd();
      history.setHead(enterAtTip ? removed : surviving);
      var follow = Lizzie.engineFollowController;
      f.enter();
      try {
        if (!enterAtTip) f.send(f.owner, "trial_navigate", "direction", "forward");
        follow.awaitIdle();
        assertSame(removed, Lizzie.frame.getDisplayNode());
        int beforeTakeback = transport.commands().size();
        f.enqueue(f.owner, "trial_move", "x", 2, "y", 2);

        Lizzie.board.syncOnlineHistory(SGFParser.parseSgf("(;SZ[5];B[aa])", true), current -> null);
        f.events.drain();
        follow.awaitIdle();
        assertEquals("", f.manager.getCurrentTrialOwner());
        assertFalse(follow.isTrialActive());
        assertTrue(removed.variations.isEmpty());
        assertSame(surviving, Lizzie.frame.getDisplayNode());
        assertTrue(surviving.variations.isEmpty());
        assertEquals(List.of("play B A5"), transport.commands().stream().skip(beforeTakeback)
            .filter(command -> command.startsWith("play ")).toList());
        f.enter();
        f.send(f.owner, "trial_move", "x", 2, "y", 2);
        assertSame(surviving, Lizzie.frame.getDisplayNode().previous().orElseThrow());
      } finally {
        f.manager.exitTrial("owner");
        follow.awaitIdle();
      }
      var reopened = SGFParser.parseSgf(save(Lizzie.board, true, false), true);
      var continuation = reopened.getStart().next().orElseThrow().getVariation(1).orElseThrow();
      assertEquals(Stone.WHITE, continuation.getData().lastMoveColor);
      assertArrayEquals(new int[] {2, 2}, continuation.getData().lastMove.orElseThrow());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlineResizeHandsBackTrialBeforeRestoringLatestRecord(boolean keepContinuation) throws Exception {
    try (var f = new WebTrialTestFixture(false); var rules = RulesLayerTestHarness.open()) {
      Board board = Lizzie.board;
      var holdNextTrialRestore = new AtomicBoolean();
      var trialRestoreInFlight = new CountDownLatch(1);
      var finishTrialRestore = new CountDownLatch(1);
      var resumed = new CountDownLatch(1);
      var resizing = new AtomicBoolean();
      Leelaz engine = new Leelaz("") {
        @Override public void notPondering() {
          super.notPondering();
          if (!SwingUtilities.isEventDispatchThread() && holdNextTrialRestore.compareAndSet(true, false)) {
            trialRestoreInFlight.countDown();
            await(finishTrialRestore);
          }
        }
      };
      engine.started = true;
      engine.isSSH = true;
      engine.width = engine.height = 5;
      engine.isKatago = true;
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if (resizing.get() && command.startsWith("kata-analyze ")) resumed.countDown();
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      installTrial(f, engine);
      var follow = Lizzie.engineFollowController;
      f.enter();
      follow.awaitIdle();
      engine.ponder();
      assertTrue(transport.commands().stream().anyMatch(command -> command.startsWith("kata-analyze ")));
      int commandsBeforeResize = transport.commands().size();
      holdNextTrialRestore.set(true);
      f.manager.trialNavigateForward("owner", 0);
      try {
        await(trialRestoreInFlight);
        resizing.set(true);
        String tail = keepContinuation ? ";W[bb])" : ")";
        SwingUtilities.invokeAndWait(() -> {
          board.syncOnlineHistory(SGFParser.parseSgf("(;SZ[9];B[aa]" + tail, true), current -> null);
          // Both packets can arrive before the first deferred restore callback is delivered.
          board.syncOnlineHistory(SGFParser.parseSgf("(;SZ[9];B[ba]" + tail, true), current -> null);
          assertEquals("", f.manager.getCurrentTrialOwner());
          assertFalse(Lizzie.frame.isTrialActive());
          assertTrue(board.isEngineAlignmentPending());
        });
        SwingUtilities.invokeAndWait(() -> {});
        assertFalse(transport.commands().contains("boardsize 9"));
        assertEquals(1, resumed.getCount());
      } finally {
        finishTrialRestore.countDown();
        follow.awaitIdle();
      }
      await(resumed);
      assertFalse(follow.isTrialActive());
      assertSame(board.getHistory().getCurrentHistoryNode(), Lizzie.frame.getDisplayNode());
      assertFalse(board.isEngineAlignmentPending());
      assertEquals(9, engine.width);
      assertEquals(9, engine.height);
      assertEquals(List.of("boardsize 9", "play B B9", "kata-analyze"),
          transport.commands().stream().skip(commandsBeforeResize).filter(command -> command.equals("boardsize 9")
              || command.equals("play B A9") || command.equals("play B B9")
              || command.startsWith("kata-analyze "))
              .map(command -> command.startsWith("kata-analyze ") ? "kata-analyze" : command)
              .toList());
    }
  }

  @Test
  void anchorDisplacedDuringEngineAdmissionIsRejectedWithoutAPlaceholderOrLeakedReservation()
      throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false)) {
      configure();
      BoardHistoryList history = SGFParser.parseSgf("(;SZ[19];B[dd])", true);
      f.board.setHistory(history);
      BoardHistoryNode root = history.getStart();
      AtomicBoolean displaced = new AtomicBoolean();
      BoardHistoryNode anchor = new BoardHistoryNode(history.getEnd().getData()) {
        @Override public Optional<BoardHistoryNode> previous() {
          // This is the detached representation produced by addOrGoto(changeMove=true).
          return displaced.get() ? null : super.previous();
        }
      };
      root.variations.set(0, anchor);
      root.setPreviousForChild(anchor);
      history.setHead(anchor);
      Leelaz engine = new Leelaz("") {
        @Override public EngineModeReservation beginEngineModeReservation() {
          EngineModeReservation reservation = super.beginEngineModeReservation();
          if (reservation != null && !displaced.get()) {
            synchronized (f.board) {
              synchronized (history) {
                root.variations.clear();
                history.setHead(root);
                displaced.set(true);
              }
            }
          }
          return reservation;
        }
      };
      Lizzie.leelaz = engine;
      f.send(f.owner, "enter_trial");
      assertEquals("engine_busy", f.owner.messages.get(0).getString("reason"));
      assertEquals("", f.manager.getCurrentTrialOwner());
      assertNull(f.display.get());
      assertTrue(anchor.variations.isEmpty());
      Leelaz.EngineModeReservation next = engine.beginEngineModeReservation();
      assertNotNull(next);
      next.close();
    }
  }

  @Test
  void engineDisplayAndPublishEffectsRunAfterReleasingTheTreeAndManager() throws Exception {
    try (WebTrialTestFixture f = new WebTrialTestFixture(false)) {
      List<String> engineEvents = new ArrayList<>();
      f.manager.setOverrideSinkForTest(node -> {
        assertOutsideStateLocks(f);
        f.display.set(node);
      });
      f.manager.setDesktopRefresherForTest(() -> assertOutsideStateLocks(f));
      f.events.beforePublish = () -> assertOutsideStateLocks(f);
      // Every submitting method is overridden; no engine executor work is needed in this test.
      f.manager.setEngineFollowController(new EngineFollowController(null) {
        @Override public void onTrialEnter(BoardHistoryNode anchor) {
          assertOutsideStateLocks(f);
          engineEvents.add("enter");
        }
        @Override public void onTrialDisplayNodeChanged(BoardHistoryNode node) {
          assertOutsideStateLocks(f);
          engineEvents.add("display");
        }
        @Override public void onTrialExit(BoardHistoryNode tail) {
          assertOutsideStateLocks(f);
          engineEvents.add("exit");
        }
      });
      f.enter();
      f.send(f.owner, "trial_move", "x", 3, "y", 3);
      f.send(f.owner, "trial_reset");
      f.send(f.owner, "trial_navigate", "direction", "forward");
      f.send(f.owner, "exit_trial");
      assertEquals(List.of("enter", "display", "display", "display", "exit"), engineEvents);
      assertNull(f.display.get());
    }
  }

  @Test
  void actualRenderCaptureFinishesBeforeTheQueuedTrialMoveCanChangeItsChildren() throws Exception {
    try (LiveTrial live = new LiveTrial()) {
      AtomicReference<Future<?>> committed = new AtomicReference<>();
      VariationTreeTrialCapture.capture(live.f.board, live.f.anchor, () -> {
        live.f.enqueue(live.f.owner, "trial_move", "x", 3, "y", 3);
        committed.set(live.executor.submit(() -> {}));
        awaitBlockedOn(live.thread.get(), live.f.board, committed.get());
        assertEquals(1, live.f.anchor.variations.size());
      });
      committed.get().get(5, TimeUnit.SECONDS);
      assertEquals(2, live.f.anchor.variations.size());
    }
  }

  @Test
  void actualSgfFileCannotMixBranchesFromDifferentTrialTransitions() throws Exception {
    try (LiveTrial live = new LiveTrial()) {
      configure();
      WebTrialTestFixture f = live.f;
      f.enqueue(f.owner, "trial_move", "x", 3, "y", 3);
      live.drain();
      CountDownLatch readingChild = new CountDownLatch(1);
      CountDownLatch releaseCapture = new CountDownLatch(1);
      AtomicBoolean pause = new AtomicBoolean(true);
      BoardHistoryNode first = new BoardHistoryNode(f.display.get().getData()) {
        @Override public List<BoardHistoryNode> getVariations() {
          if (SwingUtilities.isEventDispatchThread() && pause.compareAndSet(true, false)) {
            readingChild.countDown();
            await(releaseCapture);
          }
          return super.getVariations();
        }
      };
      f.enqueue(f.owner, "trial_reset");
      live.drain();
      synchronized (f.board) {
        synchronized (f.board.getHistory()) {
          f.anchor.variations.set(1, first);
          f.anchor.setPreviousForChild(first);
        }
      }
      f.enqueue(f.owner, "trial_navigate", "childIndex", 1);
      live.drain();
      CompletableFuture<String> captured = captureAsync(f.board, true, false);
      try {
        assertTrue(readingChild.await(5, TimeUnit.SECONDS));
        // B then C must not become a save containing C under A but missing the earlier B sibling.
        f.enqueue(f.owner, "trial_reset");
        f.enqueue(f.owner, "trial_move", "x", 4, "y", 4);
        f.enqueue(f.owner, "trial_reset");
        f.enqueue(f.owner, "trial_navigate", "childIndex", 1);
        f.enqueue(f.owner, "trial_move", "x", 5, "y", 5);
        Future<?> committed = live.executor.submit(() -> {});
        awaitBlockedOn(live.thread.get(), f.board.getHistory(), committed);
        releaseCapture.countDown();
        String saved = captured.get(5, TimeUnit.SECONDS);
        committed.get(5, TimeUnit.SECONDS);
        assertEquals(3, f.anchor.variations.size());
        assertEquals(1, first.variations.size());
        Path file = directory.resolve("consistent-trial.sgf");
        AtomicSgfFileWriter.write(file, saved);
        String onDisk = Files.readString(file);
        assertTrue(onDisk.contains(";B[dd]"));
        assertFalse(onDisk.contains(";B[ee]"));
        assertFalse(onDisk.contains(";W[ff]"));
        BoardHistoryList restored = SGFParser.parseSgf(onDisk, true);
        assertEquals(2, restored.getStart().variations.size());
        assertTrue(restored.getStart().variations.get(0).getData().dummy);
        assertTrue(restored.getStart().variations.get(1).variations.isEmpty());
      } finally {
        releaseCapture.countDown();
        captured.handle((value, failure) -> null).get(5, TimeUnit.SECONDS);
      }
    }
  }

  private void configure() {
    Lizzie.config = ConfigTestHelper.createForTests(directory);
    Lizzie.config.appendWinrateToComment = false;
  }

  private static void assertOutsideStateLocks(WebTrialTestFixture f) {
    assertFalse(Thread.holdsLock(f.board), "callback retained Board");
    assertFalse(Thread.holdsLock(f.board.getHistory()), "callback retained history");
    assertFalse(Thread.holdsLock(f.manager), "callback retained manager");
  }

  private static int occurrences(String value, String token) {
    return (value.length() - value.replace(token, "").length()) / token.length();
  }

  private static String save(Board board, boolean raw, boolean comments) throws Exception {
    return captureAsync(board, raw, comments).get(5, TimeUnit.SECONDS);
  }

  private static CompletableFuture<String> captureAsync(Board board, boolean raw, boolean comments) {
    CompletableFuture<String> result = new CompletableFuture<>();
    SwingUtilities.invokeLater(() -> {
      try {
        result.complete(SGFParser.saveSnapshot(board, raw, comments, false));
      } catch (Throwable failure) {
        result.completeExceptionally(failure);
      }
    });
    return result;
  }

  private static void awaitBlockedOn(Thread thread, Object monitor, Future<?> completion) {
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline) {
        if (completion.isDone()) {
          completion.get();
          fail("trial changed the live tree while its snapshot owner was still reading");
        }
        var info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
        if (info != null && info.getThreadState() == Thread.State.BLOCKED
            && info.getLockInfo() != null
            && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)) return;
        Thread.sleep(1); // Observe the actual monitor wait; elapsed time is not the race oracle.
      }
      fail("trial never reached the expected snapshot monitor");
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    }
  }

  private static void awaitCommandSendFinished(Leelaz engine) throws Exception {
    var sending = Leelaz.class.getDeclaredField("normalCommandSendInProgress");
    sending.setAccessible(true);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (sending.getBoolean(engine)) {
      if (System.nanoTime() >= deadline) fail("engine command send did not finish");
      Thread.sleep(1);
    }
  }

  private static final class LiveTrial implements AutoCloseable {
    final WebTrialTestFixture f = new WebTrialTestFixture(false, true);
    final AtomicReference<Thread> thread = new AtomicReference<>();
    final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
      Thread worker = new Thread(task, "test-live-web-records");
      worker.setDaemon(true);
      thread.set(worker);
      return worker;
    });

    LiveTrial() throws Exception {
      WebBoardDataCollector collector = new WebBoardDataCollector(executor,
          () -> f.display.get() == null ? f.anchor : f.display.get(), () -> f.anchor);
      f.manager.setCollectorForTest(collector);
      f.enqueue(f.owner, "enter_trial");
      drain();
      f.sessionId = f.owner.messages.stream()
          .filter(message -> "trial_granted".equals(message.optString("type")))
          .findFirst().orElseThrow().getString("sessionId");
    }

    void drain() throws Exception {
      executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    @Override public void close() throws Exception {
      f.close();
    }
  }
}
