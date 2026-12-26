package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.analysis.SyncDiagnosticsRecorder;
import featurecat.lizzie.analysis.YikeSessionDiagnosticsSnapshot;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.rules.Zobrist;
import featurecat.lizzie.analysis.EngineFollowController;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotRestoreProtocolFixture;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.LeelazEngineCommandSink;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.JTextField;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import sun.misc.Unsafe;

class OnlineDialogYikeSessionStateTest {
  private static final int BOARD_SIZE = 3;
  private static final int BOARD_AREA = BOARD_SIZE * BOARD_SIZE;
  private long uniteRequestId;

  @BeforeEach
  void resetDiagnosticsBeforeTest() {
    SyncDiagnosticsRecorder.clearDefaultForTests();
  }

  @AfterEach
  void resetDiagnosticsAfterTest() {
    SyncDiagnosticsRecorder.clearDefaultForTests();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void liveMoveAfterSuggestionOccupiesMainLine(boolean pass) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      String game = "(;SZ[5];B[aa]MN[20])";
      assertTrue(SGFParser.loadFromStringforedit(game));
      var incoming = SGFParser.parseSgf(game, true);
      incoming.setHead(incoming.getMainEnd());
      var dialog = dialogForYikeUrl("");
      setField(dialog, "history", incoming);
      var suggestion = new JSONObject().put("AAA20", 2).put("AAA283", "suggestion")
          .put("AAA106", new JSONArray().put(2048 + 33));
      processPacket(dialog, 8185, new JSONObject().put("AAA79", suggestion));
      var played = incoming.getStart().next().orElseThrow();
      assertEquals(played, incoming.getCurrentHistoryNode());
      processPacket(dialog, pass ? 7045 : 7005, new JSONObject().put("AAA106", 2048 + 33).put("AAA158", 1));
      var saved = SGFParser.saveToString(false);
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var history : List.of(incoming, Lizzie.board.getHistory(), SGFParser.parseSgf(saved, true))) {
        var fork = history.getStart().next().orElseThrow();
        assertEquals(2, fork.numberOfChildren());
        var main = fork.next().orElseThrow().getData();
        assertEquals(pass, main.isPassNode());
        assertEquals(Stone.WHITE, main.lastMoveColor);
        assertTrue(main.comment.isEmpty());
        assertEquals(21, main.moveMNNumber);
        assertEquals("suggestion", fork.getVariation(1).orElseThrow().getData().comment.trim());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,true"})
  void correctedTrialMoveRequiresNewConfirmation(boolean pending, boolean running) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(); var toolbar = fixture.installIdleToolbar()) {
      String game = "(;SZ[5];B[aa];W[bb])";
      var displayed = SGFParser.parseSgf(game, true);
      displayed.toStart();
      Lizzie.board.setHistory(displayed);
      var target = displayed.getEnd();
      var incoming = SGFParser.parseSgf(game, true);
      incoming.setHead(incoming.getEnd());
      var dialog = dialogForYikeUrl("");
      setField(dialog, "history", incoming);
      var engine = new Leelaz("") {
        @Override public boolean isStarted() { return true; }
      };
      engine.isKatago = true;
      engine.isLoaded = true;
      EngineManager.isEmpty = false;
      Lizzie.setPrimaryEngine(engine);
      var follow = new EngineFollowController(new LeelazEngineCommandSink());
      Lizzie.engineFollowController = follow;
      var fenceSent = new CountDownLatch(1);
      var correcting = new AtomicBoolean();
      var freshFence = new CountDownLatch(1);
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        assertFalse(Thread.holdsLock(Lizzie.board) || Thread.holdsLock(displayed),
            "online replay must release tree locks before GTP output");
        if (command.equals("name")) {
          if (correcting.get() && freshFence.getCount() != 0) {
            freshFence.countDown();
            return null;
          }
          if (pending && fenceSent.getCount() != 0) {
            fenceSent.countDown();
            return null;
          }
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      Lizzie.frame.setDisplayNodeOverride(target);
      follow.onTrialEnter(target);
      if (pending) {
        assertTrue(fenceSent.await(3, TimeUnit.SECONDS));
        follow.resumeDisplayedPosition(target);
      } else {
        follow.awaitIdle();
        if (running) follow.resumeDisplayedPosition(target);
        else engine.sendCommand("kata-analyze B 10");
        // C3 is empty both before and after the correction.
        transport.emitAnalysisInfo("info move C3 visits 100 winrate 0.7 prior 0.7 lcb 0.7 "
            + "scoreMean 1 scoreStdev 2 order 0 pv C3");
        assertEquals(100, target.getData().getPlayouts());
        processPacket(dialog, 8005, new JSONObject().put("AAA72", 2).put("AAA37", "comment"));
        processPacket(dialog, 7045, new JSONObject());
        assertTrue(follow.permitsDisplayedPosition(target), "comment and appended continuation keep the position");
      }
      correcting.set(true);
      try {
        processPacket(dialog, 7005, new JSONObject().put("AAA102", 2)
            .put("AAA158", 1).put("AAA106", 2048 + 3 * 32 + 3));
        assertTrue(target.getData().isSameCoord(new int[] {3, 3}));
      } finally {
        if (pending) transport.acknowledgeLastCommand();
      }
      if (running) assertTrue(freshFence.await(4, TimeUnit.SECONDS));
      try {
        transport.emitAnalysisInfo("info move C3 visits 200 winrate 0.7 prior 0.7 lcb 0.7 "
            + "scoreMean 1 scoreStdev 2 order 0 pv C3");
        assertEquals(0, target.getData().getPlayouts(), "late analysis from W[bb] reached W[dd]");
        assertFalse(follow.permitsDisplayedPosition(target), "the previous fence described W[bb]");
        if (!running) {
          follow.resumeDisplayedPosition(target);
          assertTrue(freshFence.await(3, TimeUnit.SECONDS));
        }
      } finally {
        if (freshFence.getCount() == 0) transport.acknowledgeLastCommand();
        follow.awaitIdle();
      }
      assertTrue(transport.commands().contains("play W D2"));
      assertTrue(follow.permitsDisplayedPosition(target));
      transport.emitAnalysisInfo("info move C3 visits 300 winrate 0.7 prior 0.7 lcb 0.7 "
          + "scoreMean 1 scoreStdev 2 order 0 pv C3");
      assertEquals(300, target.getData().getPlayouts());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void socketKomiCorrectionWaitsForBothEnginesBeforeAnalysis(boolean trial) throws Exception {
    var previousMirror = Lizzie.leelaz2;
    try (var fixture = RulesLayerTestHarness.open(); var toolbar = fixture.installIdleToolbar()) {
      var dialog = dialogForYikeUrl("");
      var info = new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[aa])")
          .put("komi", 7.5);
      var packet = new JSONObject().put("game_info", info);
      invoke(dialog, "initData", JSONObject.class, packet);
      var tree = Lizzie.board.getHistory();
      var target = tree.getMainEnd();
      tree.setHead(target);
      var primary = new Leelaz("");
      var mirror = new Leelaz("");
      for (var engine : List.of(primary, mirror)) {
        engine.started = true;
        engine.isKatago = true;
        engine.isLoaded = true;
        engine.isSSH = true; // Exercise the in-band GTP komi on both endpoints.
      }
      Lizzie.setPrimaryEngine(primary);
      Lizzie.leelaz2 = mirror;
      Lizzie.config.extraMode = featurecat.lizzie.ExtraMode.Double_Engine;
      EngineManager.isEmpty = false;
      var correcting = new AtomicBoolean();
      var resumed = new CountDownLatch(1);
      var mirrorFence = new CountDownLatch(1);
      var primaryOutput = ExactSnapshotRestoreProtocolFixture.install(primary, command -> {
        if (correcting.get() && command.startsWith("kata-analyze ")) resumed.countDown();
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var mirrorOutput = ExactSnapshotRestoreProtocolFixture.install(mirror, command -> {
        if (correcting.get() && command.equals("name") && mirrorFence.getCount() != 0) {
          mirrorFence.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var follow = new EngineFollowController(new LeelazEngineCommandSink());
      if (trial) {
        Lizzie.engineFollowController = follow;
        Lizzie.frame.setDisplayNodeOverride(target);
        follow.onTrialEnter(target);
        follow.awaitIdle();
        assertTrue(follow.permitsDisplayedPosition(target));
      }
      primary.ponder();
      assertTrue(primaryOutput.commands().stream().anyMatch(c -> c.startsWith("kata-analyze ")));

      correcting.set(true);
      info.put("komi", 5.5);
      invoke(dialog, "initData", JSONObject.class, packet);
      assertSame(target, tree.getCurrentHistoryNode());
      assertEquals(5.5, tree.getGameInfo().getKomi());
      String analysis = "info move C3 visits 100 winrate 0.7 prior 0.7 lcb 0.7 "
          + "scoreMean 1 scoreStdev 2 order 0 pv C3";
      try {
        assertTrue(mirrorFence.await(4, TimeUnit.SECONDS), () -> mirrorOutput.commands().toString());
        assertTrue(primaryOutput.commands().contains("komi 5.5"));
        assertTrue(mirrorOutput.commands().contains("komi 5.5"));
        assertEquals(1, resumed.getCount(), "analysis resumed before the mirror acknowledged");
        if (trial) assertFalse(follow.permitsDisplayedPosition(target));
        else assertTrue(Lizzie.board.isEngineAlignmentPending());
        primaryOutput.emitAnalysisInfo(analysis);
        assertEquals(0, target.getData().getPlayouts(), "late analysis used the previous komi");
      } finally {
        if (mirrorFence.getCount() == 0) mirrorOutput.acknowledgeLastCommand();
      }
      assertTrue(resumed.await(4, TimeUnit.SECONDS), () -> primaryOutput.commands().toString());
      if (trial) follow.awaitIdle();
      javax.swing.SwingUtilities.invokeAndWait(() -> {});
      primaryOutput.emitAnalysisInfo(analysis);
      assertEquals(100, target.getData().getPlayouts());
    } finally {
      Lizzie.leelaz2 = previousMirror;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void desktopCorrectionCannotBeConfirmedByThePreviousPosition(boolean fullRefresh) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var board = Lizzie.board;
      String game = "(;SZ[5];B[aa];W[bb])";
      var live = SGFParser.parseSgf(game, true);
      var incoming = SGFParser.parseSgf(game, true);
      live.setHead(live.getEnd());
      board.setHistory(live);
      incoming.setHead(incoming.getEnd());
      var target = live.getCurrentHistoryNode();
      var dialog = dialogForYikeUrl("");
      setField(dialog, "history", incoming);
      var confirmed = new CountDownLatch(1);
      var freshFence = new CountDownLatch(1);
      var engine = new Leelaz("") {
        @Override public boolean isStarted() { return true; }
        @Override public void notPondering() {
          super.notPondering();
          if (javax.swing.SwingUtilities.isEventDispatchThread() && !board.isEngineAlignmentPending()) {
            confirmed.countDown();
          }
        }
      };
      engine.isLoaded = true;
      engine.isKatago = true;
      EngineManager.isEmpty = false;
      Lizzie.setPrimaryEngine(engine);
      var transport = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        assertFalse(Thread.holdsLock(board) || Thread.holdsLock(live));
        if (command.equals("name") && freshFence.getCount() != 0) {
          freshFence.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      board.requireEngineAlignment();
      long pendingRevision = board.getContextRevision();
      processPacket(dialog, 8005, new JSONObject().put("AAA72", 2).put("AAA37", "comment"));
      assertEquals(pendingRevision, board.getContextRevision());
      if (fullRefresh) {
        setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
        publishYikeRecord(dialog, "(;SZ[5];B[aa];W[dd])");
      } else {
        processPacket(dialog, 7005, new JSONObject().put("AAA102", 2)
            .put("AAA158", 1).put("AAA106", 2048 + 3 * 32 + 3));
      }
      assertTrue(board.getData().isSameCoord(new int[] {3, 3}));
      board.completeEngineAlignment(live.getStart(), target, pendingRevision);
      assertTrue(board.isEngineAlignmentPending(), "the ACK for W[bb] must leave W[dd] gated");
      assertTrue(freshFence.await(4, TimeUnit.SECONDS), () -> transport.commands().toString());
      try {
        assertTrue(transport.commands().contains("play W D2"));
        assertTrue(board.isEngineAlignmentPending(), "W[dd] is still awaiting its own ACK");
      } finally {
        transport.acknowledgeLastCommand();
      }
      assertTrue(confirmed.await(4, TimeUnit.SECONDS));
      assertFalse(board.isEngineAlignmentPending());
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,false", "false,true", "true,true"})
  void socketAppendDuringSetupReplayReachesThePublishedTree(boolean packetFirst, boolean socketIo) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var board = Lizzie.board;
      var live = SGFParser.parseSgf("(;SZ[5]AB[aa])", true);
      var incoming = SGFParser.parseSgf("(;SZ[5]AB[aa])", true);
      var dialog = dialogForYikeUrl("");
      setField(dialog, "history", incoming);
      board.setHistory(live);
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5]AB[aa])")));
        incoming = (BoardHistoryList) getField(dialog, "history");
      }
      receiveMove(dialog, socketIo, 1, false, 1, 1);
      var packet = new FutureTask<>(() -> {
        receiveMove(dialog, socketIo, 2, true, 3, 3);
        return null;
      });
      Thread socket = new Thread(packet, "test-online-append");
      socket.setDaemon(true);
      var copying = new AtomicBoolean();
      live.setGameInfo(new GameInfo() {
        @Override public int getHandicap() {
          // editSetupStone copied the old children and is about to validate the copy.
          if (copying.compareAndSet(true, false)) {
            socket.start();
            var threads = ManagementFactory.getThreadMXBean();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!packet.isDone()) {
              var info = threads.getThreadInfo(socket.getId());
              if (info != null && info.getLockInfo() != null
                  && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(board)
                  && info.getThreadState() == Thread.State.BLOCKED) break;
              assertTrue(System.nanoTime() < deadline, "socket must commit or wait for the edit");
              Thread.yield();
            }
          }
          return super.getHandicap();
        }
      });
      if (packetFirst) {
        socket.start();
        packet.get(5, TimeUnit.SECONDS);
      } else copying.set(true);
      try {
        board.editMove(new int[] {0, 0}, false, true);
      } finally {
        packet.get(5, TimeUnit.SECONDS);
      }
      var tip = board.getHistory().getMainEnd().getData();
      assertTrue(tip.isSameCoord(new int[] {3, 3}));
      assertEquals(Stone.EMPTY, tip.stones[0]);
      assertEquals(Stone.BLACK, tip.stones[Board.getIndex(1, 1)]);
      // The following correction comes from the same feed and must also replay on the edited root.
      receiveMove(dialog, socketIo, 2, true, 2, 2);
      if (socketIo) receiveMove(dialog, true, 3, false, -1, -1);
      else processPacket(dialog, 7045, new JSONObject());
      for (var history : List.of(incoming, board.getHistory())) {
        var corrected = history.getMainEnd().previous().orElseThrow().getData();
        assertTrue(corrected.isSameCoord(new int[] {2, 2}));
        assertEquals(Stone.EMPTY, corrected.stones[0]);
        assertEquals(Stone.EMPTY, corrected.stones[Board.getIndex(3, 3)]);
        assertTrue(history.getMainEnd().getData().isPassNode());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void socketFinishPreservesResultCommentOnBothSetups(boolean finishAfterUndo) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "sio", io.socket.client.IO.socket("http://localhost"));
      var game = new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5]AB[aa];B[bb];W[dd]C[tip])");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info", game));
      var board = Lizzie.board;
      board.editMove(new int[] {0, 0}, false, true);
      if (finishAfterUndo) board.cleanedit();
      invoke(dialog, "updateGame", JSONObject.class, new JSONObject().put("status", 3).put("resultDesc", "W+R"));
      for (int step = 0; step < 3; step++) {
        boolean edited = (step % 2 == 0) != finishAfterUndo;
        var tree = board.getHistory();
        assertEquals(edited ? Stone.EMPTY : Stone.BLACK, tree.getStart().getData().stones[0]);
        assertEquals("W+R", tree.getGameInfo().getResult());
        assertEquals("W+R\ntip", tree.getMainEnd().getData().comment);
        var reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
        assertEquals("W+R", reopened.getGameInfo().getResult());
        assertEquals("W+R\ntip", reopened.getMainEnd().getData().comment);
        if (step < 2) {
          if (edited) board.cleanedit();
          else board.reedit();
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void setupUndoAndRedoKeepMovesReceivedAfterEachEdit(boolean socketIo) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      String sgf = "(;SZ[5]AB[aa];B[bb];W[dd])";
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      } else {
        var incoming = SGFParser.parseSgf(sgf, true);
        setField(dialog, "history", incoming);
        Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
        receiveMove(dialog, false, 2, true, 3, 3);
      }
      var board = Lizzie.board;
      board.editMove(new int[] {0, 0}, false, true);
      receiveMove(dialog, socketIo, 3, false, 2, 2);
      board.cleanedit();
      assertEquals(Stone.BLACK, board.getHistory().getData().stones[0]);
      assertTrue(board.getHistory().getMainEnd().getData().isSameCoord(new int[] {2, 2}));
      receiveMove(dialog, socketIo, 4, true, 4, 4);
      board.reedit();
      assertEquals(Stone.EMPTY, board.getHistory().getData().stones[0]);
      receiveMove(dialog, socketIo, 5, false, 1, 3);
      var tip = board.getHistory().getMainEnd().getData();
      assertEquals(5, tip.moveNumber);
      assertEquals(Stone.BLACK, tip.stones[Board.getIndex(2, 2)]);
      assertEquals(Stone.WHITE, tip.stones[Board.getIndex(4, 4)]);
      assertEquals(Stone.EMPTY, tip.stones[0]);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ";AB[ab]"})
  void socketFinishAnnotatesTheServerTipOnceWhenReviewExtendsTheGame(String setup) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "sio", io.socket.client.IO.socket("http://localhost"));
      var game = new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[bb];W[dd]" + setup + "C[played])");
      if (!setup.isEmpty()) game.put("status", 3).put("resultDesc", "W+R");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info", game));
      var history = Lizzie.board.getHistory();
      history.setHead(history.getMainEnd());
      history.place(2, 2, Stone.BLACK);
      history.getData().setAuthoredComment("continuation");
      var finish = new JSONObject().put("status", 3).put("resultDesc", "W+R");
      invoke(dialog, "updateGame", JSONObject.class, finish);
      invoke(dialog, "updateGame", JSONObject.class, finish);
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(history, Lizzie.board.getHistory())) {
        assertEquals("W+R", tree.getGameInfo().getResult());
        var end = tree.getMainEnd();
        assertEquals("continuation", end.getData().comment);
        assertEquals("W+R\nplayed", end.previous().orElseThrow().getData().comment);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void socketCorrectionsRetainReviewAuthoredBetweenPackets(boolean socketIo, boolean editSetup)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var board = Lizzie.board;
      var dialog = dialogForYikeUrl("");
      String sgf = "(;SZ[5]AB[aa];B[bb];W[dd])";
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      } else {
        board.setHistory(SGFParser.parseSgf(sgf, true));
        setField(dialog, "history", SGFParser.parseSgf(sgf, true));
        receiveMove(dialog, false, 2, true, 3, 3);
      }
      if (editSetup) board.editMove(new int[] {0, 0}, false, true);
      receiveMove(dialog, socketIo, 3, false, 2, 2);
      var local = board.getHistory();
      var first = local.getStart().next().orElseThrow();
      first.getData().setAuthoredComment("private review");
      first.getData().addProperty("TR", "ab");
      local.setHead(first.next().orElseThrow());
      SGFParser.parseBranch(local, ";B[ad]C[local reply]");

      receiveMove(dialog, socketIo, 4, true, 4, 4);
      for (var tree : List.of(local, SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var reviewed = tree.getStart().next().orElseThrow();
        assertEquals("private review", reviewed.getData().comment);
        assertEquals(List.of("ab"), reviewed.getData().getPropertyValues("TR"));
        assertEquals("local reply", reviewed.next().orElseThrow().getVariation(1)
            .orElseThrow().getData().comment);
        assertTrue(tree.getMainEnd().getData().isSameCoord(new int[] {4, 4}));
      }

      // Browse the review while the live feed rejects and then corrects move two.
      local.setHead(first.next().orElseThrow().getVariation(1).orElseThrow());
      receiveMove(dialog, socketIo, 2, true, 1, 1);
      assertTrue(local.getMainEnd().getData().isSameCoord(new int[] {4, 4}));
      receiveMove(dialog, socketIo, 2, true, 1, 3);
      receiveMove(dialog, socketIo, 3, false, 3, 2);
      assertEquals("local reply", local.getData().comment);
      assertTrue(local.getData().isSameCoord(new int[] {0, 3}));
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(local, board.getHistory())) {
        var reviewed = tree.getStart().next().orElseThrow();
        assertEquals("private review", reviewed.getData().comment);
        assertEquals(List.of("ab"), reviewed.getData().getPropertyValues("TR"));
        assertTrue(reviewed.next().orElseThrow().getData().isSameCoord(new int[] {1, 3}));
        var tip = tree.getMainEnd().getData();
        assertTrue(tip.isSameCoord(new int[] {3, 2}));
        assertEquals(editSetup ? Stone.EMPTY : Stone.BLACK, tip.stones[0]);
        assertEquals(Stone.EMPTY, tip.stones[Board.getIndex(3, 3)]);
        assertEquals(2, reviewed.numberOfChildren());
        var oldMove = reviewed.getVariation(1).orElseThrow();
        assertTrue(oldMove.getData().isSameCoord(new int[] {3, 3}));
        assertEquals("local reply", oldMove.getVariation(1).orElseThrow().getData().comment);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void serverMoveLegalOnlyBeforeSetupEditKeepsItsPlaceInTheRecord(boolean socketIo) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      var board = Lizzie.board;
      String sgf = "(;SZ[5]AB[ab]AW[ba];B[cc])";
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      } else {
        setField(dialog, "history", SGFParser.parseSgf(sgf, true));
        board.setHistory(SGFParser.parseSgf(sgf, true));
        receiveMove(dialog, false, 1, false, 2, 2);
      }
      board.editMove(new int[] {1, 0}, true, false);
      assertEquals(Stone.BLACK, board.getHistory().getStart().getData().stones[Board.getIndex(1, 0)]);
      receiveMove(dialog, socketIo, 2, true, 0, 0);
      receiveMove(dialog, socketIo, 3, false, 4, 4);
      assertFalse(board.canUndoEdit());
      for (var record : List.of(board.getHistory(), SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var tip = record.getMainEnd();
        assertEquals(3, tip.getData().moveNumber);
        assertTrue(tip.getData().isSameCoord(new int[] {4, 4}));
        assertEquals(Stone.WHITE, tip.getData().stones[Board.getIndex(1, 0)]);
        assertTrue(tip.previous().orElseThrow().getData().isSameCoord(new int[] {0, 0}));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void unnumberedBinaryMoveUsesTheFeedTipWhenReviewExtendsPastIt(boolean pass) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      var local = SGFParser.parseSgf("(;SZ[5];B[bb])", true);
      Lizzie.board.setHistory(local);
      setField(dialog, "history", SGFParser.parseSgf("(;SZ[5];B[bb])", true));
      receiveMove(dialog, false, 1, false, 1, 1);
      local.setHead(local.getMainEnd());
      local.place(2, 2, Stone.WHITE);
      local.getData().setAuthoredComment("tentative reply");

      if (pass) processPacket(dialog, 7045, new JSONObject());
      else processPacket(dialog, 7005, new JSONObject().put("AAA158", 1).put("AAA106", 2048 + 99));
      for (var tree : List.of(local, SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var fork = tree.getStart().next().orElseThrow();
        var main = tree.getMainEnd().getData();
        assertEquals(2, main.moveNumber);
        assertEquals(Stone.WHITE, main.lastMoveColor);
        assertEquals(pass, main.isPassNode());
        if (!pass) assertTrue(main.isSameCoord(new int[] {3, 3}));
        var review = fork.getVariation(1).orElseThrow();
        assertEquals("tentative reply", review.getData().comment);
        assertEquals(0, review.numberOfChildren());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void incompatibleSetupKeepsReviewOnTheCommonPrefix(boolean socketIo) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      var board = Lizzie.board;
      String sgf = "(;SZ[5];B[cc](;AB[ab]AW[ba];W[dd])(;W[ce]C[server branch]))";
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      } else {
        setField(dialog, "history", SGFParser.parseSgf(sgf, true));
        board.setHistory(SGFParser.parseSgf(sgf, true));
        receiveMove(dialog, false, 2, true, 3, 3);
      }
      board.getHistory().setHead(board.getHistory().getMainEnd());
      board.editMove(new int[] {1, 0}, true, false);
      assertEquals(Stone.BLACK, board.getHistory().getMainEnd().getData().stones[Board.getIndex(1, 0)]);
      receiveMove(dialog, socketIo, 3, false, 4, 3);
      var local = board.getHistory();
      var fork = local.getStart().next().orElseThrow();
      fork.getData().setAuthoredComment("before the setup");
      local.setHead(fork);
      SGFParser.parseBranch(local, ";W[ec]C[private alternative]");
      receiveMove(dialog, socketIo, 4, true, 0, 0);
      receiveMove(dialog, socketIo, 5, false, 4, 4);
      assertFalse(board.canUndoEdit());
      for (var record : List.of(board.getHistory(), SGFParser.parseSgf(SGFParser.saveToString(false), true))) {
        var first = record.getStart().next().orElseThrow();
        assertEquals("before the setup", first.getData().comment);
        assertEquals(3, first.numberOfChildren());
        assertEquals("server branch", first.getVariation(1).orElseThrow().getData().comment);
        assertEquals("private alternative", first.getVariation(2).orElseThrow().getData().comment);
        var tip = record.getMainEnd();
        assertEquals(5, tip.getData().moveNumber);
        assertTrue(tip.getData().isSameCoord(new int[] {4, 4}));
        assertEquals(Stone.WHITE, tip.getData().stones[Board.getIndex(1, 0)]);
        assertTrue(tip.previous().orElseThrow().getData().isSameCoord(new int[] {0, 0}));
      }
    }
  }

  @Test
  void setupUndoCannotDiscardAnIncomingVariationOrItsComment() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5]AB[ba][ab];B[cc];W[dd])")));
      Lizzie.board.editMove(new int[] {1, 0}, false, true);
      var branch = new JSONObject().put("type", 1).put("id", 7).put("handsCount", 1)
          .put("content", ";W[aa]C[live note];B[ee]");
      invoke(dialog, "listenBack", JSONArray.class, new JSONArray().put(branch));
      assertFalse(Lizzie.board.canUndoEdit());
      Lizzie.board.cleanedit();
      var saved = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      var side = saved.getStart().next().orElseThrow().getVariation(1).orElseThrow();
      assertTrue(side.getData().isSameCoord(new int[] {0, 0}));
      assertEquals("live note", side.getData().comment);
      assertTrue(side.next().orElseThrow().getData().isSameCoord(new int[] {4, 4}));
    }
  }

  @Test
  void liveMoveOnAnErasedStonePreventsRestoringAnIllegalSetup() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5]AB[aa][ed]AW[de];B[bb])")));
      Lizzie.board.editMove(new int[] {0, 0}, false, true);
      assertTrue(Lizzie.board.canUndoEdit());
      receiveMove(dialog, true, 2, true, 0, 0);
      assertFalse(Lizzie.board.canUndoEdit());
      Lizzie.board.cleanedit();
      var tip = Lizzie.board.getHistory().getMainEnd().getData();
      assertEquals(2, tip.moveNumber);
      assertEquals(Stone.WHITE, tip.stones[0]);

      // Only the edited setup could accept move 2; the next setup edit must fork from it.
      Lizzie.board.editMove(new int[] {3, 4}, true, false);
      receiveMove(dialog, true, 3, false, 2, 2);
      receiveMove(dialog, true, 4, true, 4, 4);
      assertFalse(Lizzie.board.canUndoEdit());
      tip = Lizzie.board.getHistory().getMainEnd().getData();
      assertEquals(4, tip.moveNumber);
      assertEquals(Stone.WHITE, tip.stones[0]);
      assertEquals(Stone.WHITE, tip.stones[Board.getIndex(4, 4)]);
    }
  }

  @Test
  void correctedOnlineMoveKeepsRepliesOnTheirOriginalPosition() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[aa];W[bb];B[cc])")));
      var sibling = new JSONObject().put("type", 1).put("id", 11).put("handsCount", 1)
          .put("content", ";W[ee]");
      var reply = new JSONObject().put("type", 1).put("id", 12).put("handsCount", 2)
          .put("content", ";B[dd]C[review]");
      invoke(dialog, "listenBack", JSONArray.class, new JSONArray().put(sibling).put(reply));
      receiveMove(dialog, true, 2, true, -1, -1);
      assertEquals(2, Lizzie.board.getHistory().getMainEnd().getData().moveNumber,
          "the superseded reply is not a confirmed move after the pass");
      receiveMove(dialog, true, 3, false, 2, 2);
      var displayed = Lizzie.board.getHistory();
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(displayed, Lizzie.board.getHistory())) {
        var parent = tree.getStart().next().orElseThrow();
        var pass = parent.next().orElseThrow();
        assertTrue(pass.getData().isPassNode());
        var tip = pass.next().orElseThrow().getData();
        assertTrue(tip.isSameCoord(new int[] {2, 2}));
        assertEquals(Stone.EMPTY, tip.stones[Board.getIndex(1, 1)]);
        assertTrue(parent.getVariation(1).orElseThrow().getData().isSameCoord(new int[] {4, 4}));
        var oldMove = parent.getVariation(2).orElseThrow();
        assertTrue(oldMove.getData().isSameCoord(new int[] {1, 1}));
        var review = oldMove.getVariation(1).orElseThrow().getData();
        assertEquals("review", review.comment.trim());
        assertEquals(Stone.WHITE, review.stones[Board.getIndex(1, 1)]);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlineTakebackRestoresTheRecordedTurnAndKeepsTheReview(boolean sameColorReply) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      String sgf = "(;SZ[5];B[aa]C[note];" + (sameColorReply ? "B" : "W") + "[bb]C[reply])";
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      var first = Lizzie.board.getHistory().getStart().next().orElseThrow().getData();
      assertEquals(sameColorReply, first.blackToPlay);
      first.setPlayoutsForce(100);
      receiveMove(dialog, true, 1, false, 0, 0);

      var tree = Lizzie.board.getHistory();
      assertFalse(tree.getMainEnd().getData().blackToPlay);
      assertEquals(sameColorReply ? 0 : 100, tree.getMainEnd().getData().getPlayouts());
      var reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      for (var history : List.of(tree, reopened)) {
        var tip = history.getMainEnd();
        assertTrue(tip.getData().isSameCoord(new int[] {0, 0}));
        assertFalse(tip.getData().blackToPlay);
        assertTrue(tip.getData().comment.contains("note"));
        assertEquals("reply", tip.getVariation(1).orElseThrow().getData().comment);
      }
    }
  }

  @Test
  void rejectedCorrectionKeepsFeedIntactAndAcceptedCorrectionDropsPlainTail() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[aa];W[bb];B[cc])")));
      receiveMove(dialog, true, 2, true, 0, 0); // Occupied by B[aa].
      assertTrue(Lizzie.board.getHistory().getMainEnd().getData().isSameCoord(new int[] {2, 2}));
      receiveMove(dialog, true, 2, true, 3, 3);
      var displayed = Lizzie.board.getHistory();
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(displayed, Lizzie.board.getHistory())) {
        var first = tree.getStart().next().orElseThrow();
        assertEquals(1, first.numberOfChildren());
        assertTrue(tree.getMainEnd().getData().isSameCoord(new int[] {3, 3}));
        assertEquals(Stone.EMPTY, tree.getMainEnd().getData().stones[Board.getIndex(1, 1)]);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void correctionKeepsRetractedMoveWhenItsLastDummyCarriesReview(boolean annotated) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      String sgf = "(;SZ[5];B[aa];W[bb];DD[true]" + (annotated ? "C[review]TR[bc]" : "") + ")";
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      receiveMove(dialog, true, 2, true, 3, 3);

      var displayed = Lizzie.board.getHistory();
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(displayed, Lizzie.board.getHistory())) {
        var fork = tree.getStart().next().orElseThrow();
        assertTrue(fork.next().orElseThrow().getData().isSameCoord(new int[] {3, 3}));
        assertEquals(annotated ? 2 : 1, fork.numberOfChildren());
        if (annotated) {
          var old = fork.getVariation(1).orElseThrow();
          assertTrue(old.getData().isSameCoord(new int[] {1, 1}));
          var dummy = old.next(true).orElseThrow();
          assertTrue(dummy.isEndDummay());
          assertEquals("review", dummy.getData().comment);
          assertEquals(List.of("bc"), dummy.getData().getPropertyValues("TR"));
        }
      }
    }
  }

  @Test
  void correctedPassReplacesMainMoveAndKeepsSiblingVariation() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5]AB[aa];B[bb](;W[dd])(;W[cc]))")));
      receiveMove(dialog, true, 2, true, -1, -1);
      receiveMove(dialog, true, 3, false, 4, 4);
      var fork = Lizzie.board.getHistory().getStart().next().orElseThrow();
      assertTrue(fork.next().orElseThrow().getData().isPassNode());
      assertEquals(2, fork.numberOfChildren());
      assertTrue(fork.getVariation(1).orElseThrow().getData().isSameCoord(new int[] {2, 2}));
      var tip = fork.next().orElseThrow().next().orElseThrow().getData();
      assertEquals(Stone.EMPTY, tip.stones[Board.getIndex(3, 3)]);
      assertTrue(tip.isSameCoord(new int[] {4, 4}));
    }
  }

  @Test
  void socketDeltasKeepTheFeedBaselineWhenTheDesktopShowsAnUnrelatedGame() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var incoming = SGFParser.parseSgf("(;SZ[5]AB[aa])", true);
      var dialog = dialogForYikeUrl("");
      setField(dialog, "history", incoming);
      for (int move = 1; move <= 2; move++) {
        Lizzie.board.setHistory(SGFParser.parseSgf("(;SZ[5]AB[ee])", true));
        receiveMove(dialog, false, move, move == 2, move, move);
        var tip = Lizzie.board.getHistory().getMainEnd().getData();
        assertEquals(Stone.BLACK, tip.stones[0]);
        assertEquals(Stone.EMPTY, tip.stones[Board.getIndex(4, 4)]);
        assertEquals(move, tip.moveNumber);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"0,2", "2,0", "2,2"})
  void binaryMoveNumbersBelongToTheFeed(int handicap, int otherHandicap) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(19)) {
      var dialog = dialogForYikeUrl("");
      Lizzie.board.getHistory().getGameInfo().setHandicap(otherHandicap);
      var settings = new JSONObject().put("AAA16", 19).put("AAA4", handicap);
      processPacket(dialog, 20032, new JSONObject().put("AAA307", settings));
      assertEquals(handicap, Lizzie.board.getHistory().getGameInfo().getHandicap());
      var unrelated = SGFParser.parseSgf("(;SZ[19]AB[ss])", true);
      unrelated.getGameInfo().setHandicap(otherHandicap);
      Lizzie.board.setHistory(unrelated);

      boolean whiteFirst = handicap > 0;
      receiveMove(dialog, false, 1, whiteFirst, 0, 0);
      var tree = Lizzie.board.getHistory();
      assertEquals(handicap, tree.getGameInfo().getHandicap());
      var first = tree.getMainEnd();
      assertEquals(handicap + 1, first.getData().moveNumber);
      assertTrue(first.getData().isSameCoord(new int[] {0, 0}));
      assertEquals(Stone.EMPTY, first.getData().stones[Board.getIndex(18, 18)]);

      // A missing wire number appends at the feed tip, even in a handicap game.
      processPacket(dialog, 7005, new JSONObject().put("AAA158", whiteFirst ? 0 : 1)
          .put("AAA106", (whiteFirst ? 1024 : 2048) + 33));
      var second = tree.getMainEnd();
      assertTrue(second.previous().orElseThrow().getData().isSameCoord(new int[] {0, 0}));
      assertTrue(second.getData().isSameCoord(new int[] {1, 1}));

      receiveMove(dialog, false, 2, !whiteFirst, 2, 2);
      var corrected = tree.getMainEnd().getData();
      assertEquals(handicap + 2, corrected.moveNumber);
      assertTrue(corrected.isSameCoord(new int[] {2, 2}));
      assertEquals(Stone.EMPTY, corrected.stones[Board.getIndex(1, 1)]);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void numberedSocketAnnotationsAttachToMovesAcrossTurnOnlyNodes(boolean socketIo) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      String sgf = "(;SZ[5];B[aa];W[bb];PL[B];B[cc])";
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", sgf)));
        var comment = new JSONObject().put("type", 2).put("id", 1).put("handsCount", 1)
            .put("extend", "{}").put("content", "move one");
        var branch = new JSONObject().put("type", 1).put("id", 2).put("handsCount", 2)
            .put("content", ";B[dd]C[alternative]");
        invoke(dialog, "listenBack", JSONArray.class, new JSONArray().put(comment).put(branch));
      } else {
        Lizzie.board.setHistory(SGFParser.parseSgf(sgf, true));
        setField(dialog, "history", SGFParser.parseSgf(sgf, true));
        processPacket(dialog, 8005, new JSONObject().put("AAA72", 1).put("AAA37", "move one"));
        var branch = new JSONObject().put("AAA20", 3).put("AAA283", "alternative")
            .put("AAA106", new JSONArray().put(1024 + 3 * 32 + 3));
        processPacket(dialog, 8185, new JSONObject().put("AAA79", branch));
      }
      var tree = Lizzie.board.getHistory();
      var reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      for (var record : List.of(tree, reopened)) {
        var first = record.getStart().next().orElseThrow();
        var second = first.next().orElseThrow();
        assertEquals("move one", first.getData().comment.trim());
        assertEquals("alternative", second.getVariation(1).orElseThrow().getData().comment.trim());
        assertEquals(3, record.getMainEnd().getData().moveNumber);
      }
    }
  }

  @Test
  void socketIoCommentsAndBranchesRebaseOnTheEditedSetup() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      var init = new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5]AB[aa];B[bb];W[dd])"));
      invoke(dialog, "initData", JSONObject.class, init);
      Lizzie.board.editMove(new int[] {0, 0}, false, true);
      var comment = new JSONObject().put("type", 2).put("id", 1).put("handsCount", 1)
          .put("extend", "{}").put("content", "live note");
      var branch = new JSONObject().put("type", 1).put("id", 2).put("handsCount", 1)
          .put("content", ";W[cc]");
      invoke(dialog, "listenBack", JSONArray.class, new JSONArray().put(comment).put(branch));
      var first = Lizzie.board.getHistory().getStart().next().orElseThrow();
      assertTrue(first.getData().comment.contains("live note"));
      var variation = first.getVariation(1).orElseThrow().getData();
      assertTrue(variation.isSameCoord(new int[] {2, 2}));
      assertEquals(Stone.EMPTY, variation.stones[0]);
      Lizzie.board.cleanedit();
      first = Lizzie.board.getHistory().getStart().next().orElseThrow();
      assertEquals("live note", first.getData().comment.trim());
      assertEquals(2, first.numberOfChildren());
      variation = first.getVariation(1).orElseThrow().getData();
      assertEquals(Stone.BLACK, variation.stones[0]);
      assertTrue(variation.isSameCoord(new int[] {2, 2}));
      // A subsequent complete source record still supplies its own initial position.
      assertTrue(Lizzie.board.canRedoEdit());
      invoke(dialog, "initData", JSONObject.class, init);
      assertEquals(Stone.BLACK, Lizzie.board.getHistory().getStart().getData().stones[0]);
      assertFalse(Lizzie.board.canRedoEdit());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"add", "update", "binary"})
  void socketCommentKeepsOnlyAuthoredTextAfterSetupEdit(String event) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      String sgf = "(;SZ[5]AB[ee];B[aa]C[original])";
      if (event.equals("binary")) {
        assertTrue(SGFParser.loadFromStringforedit(sgf));
        setField(dialog, "history", SGFParser.parseSgf(sgf, true));
        processPacket(dialog, 8005, new JSONObject().put("AAA72", 1).put("AAA37", "first"));
      } else {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 5).put("sgf", sgf)));
      }
      var board = Lizzie.board;
      var node = board.getHistory().getMainEnd();
      node.getData().setAuthoredComment("User note");
      node.getData().setPlayoutsForce(100);
      node.getData().setGeneratedComment(() -> SGFParser.formatComment(node));
      if (event.equals("binary")) {
        processPacket(dialog, 8005, new JSONObject().put("AAA72", 1).put("AAA37", "Live comment"));
      } else {
        var content = new JSONObject().put("type", 2).put("handsCount", 1)
            .put("extend", "{}").put("content", "Live comment");
        invoke(dialog, "procComments", JSONObject.class, new JSONObject().put("type", event).put("content", content));
      }
      assertEquals(100, board.getHistory().getMainEnd().getData().getPlayouts());
      board.editMove(new int[] {4, 4}, false, true);
      var reopened = SGFParser.parseSgf(SGFParser.saveToString(false), true);
      for (var tree : List.of(board.getHistory(), reopened)) {
        assertEquals(Stone.EMPTY, tree.getStart().getData().stones[Board.getIndex(4, 4)]);
        var data = tree.getMainEnd().getData();
        assertEquals(0, data.getPlayouts());
        assertEquals(event.equals("update") ? "Live comment" : "User note\nLive comment", data.comment.stripTrailing());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"6.5,0", "7.5,2"})
  void socketMoveKeepsAnalysisWithScoringFromGameInfo(double komi, int handicap) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      var info = new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[aa])")
          .put("komi", komi).put("handicap", handicap);
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info", info));
      var tree = Lizzie.board.getHistory();
      assertEquals(komi, tree.getGameInfo().getKomi());
      assertEquals(handicap, tree.getGameInfo().getHandicap());
      var first = tree.getMainEnd().getData();
      var candidate = new MoveData();
      candidate.coordinate = "B4";
      candidate.variation = List.of("B4", "C3");
      first.bestMoves.add(candidate);
      first.setPlayoutsForce(240);

      receiveMove(dialog, true, 2, true, 1, 1);

      var tip = tree.getMainEnd();
      assertTrue(tip.getData().isSameCoord(new int[] {1, 1}));
      var previous = tip.previous().orElseThrow().getData();
      assertEquals(240, previous.getPlayouts());
      assertEquals(List.of("B4", "C3"), previous.bestMoves.get(0).variation);
    }
  }

  @ParameterizedTest
  @CsvSource({"true,false,5.5,0", "true,true,6.5,240", "false,false,6.5,240"})
  void socketReinitializationRetainsAnalysisOnlyForTheEffectiveKomi(
      boolean readKomi, boolean manualKomi, double expectedKomi, int expectedVisits) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      var info = new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[aa]C[review])")
          .put("komi", 6.5);
      var packet = new JSONObject().put("game_info", info);
      invoke(dialog, "initData", JSONObject.class, packet);
      var tree = Lizzie.board.getHistory();
      tree.getMainEnd().getData().setPlayoutsForce(240);
      if (manualKomi) tree.getGameInfo().changeKomi();
      Lizzie.config.readKomi = readKomi;

      info.put("komi", 5.5);
      invoke(dialog, "initData", JSONObject.class, packet);
      assertEquals(expectedKomi, tree.getGameInfo().getKomi());
      assertEquals(expectedVisits, tree.getMainEnd().getData().getPlayouts());
      assertEquals("review", tree.getMainEnd().getData().comment);
      receiveMove(dialog, true, 2, true, 1, 1);
      var first = tree.getStart().next().orElseThrow();
      assertEquals(expectedVisits, first.getData().getPlayouts());
    }
  }

  /** The first packet tells the size of the room. Taking it must not end the game it belongs to. */
  @ParameterizedTest
  @CsvSource({"true, 9", "false, 9", "true, 5", "false, 5"})
  void anOnlineGameGoesOnAfterItGaveTheBoardItsSize(boolean socketIo, int size) throws Exception {
    var previousDialog = LizzieFrame.onlineDialog;
    boolean previousFollowing = LizzieFrame.urlSgf;
    var previousSubBoard = LizzieFrame.subBoardRenderer;
    try (var fixture = RulesLayerTestHarness.open(5)) {
      LizzieFrame.subBoardRenderer = RulesLayerTestHarness.allocate(SubBoardRenderer.class);
      var stops = RulesLayerTestHarness.allocate(StopCounter.class);
      LizzieFrame.onlineDialog = stops;
      LizzieFrame.urlSgf = true;
      Lizzie.board.place(1, 1, Stone.BLACK);
      var dialog = dialogForYikeUrl("");
      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", size).put("sgf", "(;SZ[" + size + "])")));
      } else {
        processPacket(dialog, 20032, new JSONObject()
            .put("AAA307", new JSONObject().put("AAA16", size)));
      }
      assertEquals(size, Board.boardWidth);
      assertEquals(0, stops.count);
      assertTrue(LizzieFrame.urlSgf);

      receiveMove(dialog, socketIo, 1, false, 2, 3);

      var main = Lizzie.board.getHistory().getMainEnd().getData();
      assertTrue(main.isSameCoord(new int[] {2, 3}));
      assertEquals(1, main.moveNumber);
      assertEquals(0, stops.count);
    } finally {
      LizzieFrame.onlineDialog = previousDialog;
      LizzieFrame.urlSgf = previousFollowing;
      LizzieFrame.subBoardRenderer = previousSubBoard;
    }
  }

  /** The first packet tells the size of the room, after the user already chose a komi for it. */
  @ParameterizedTest
  @CsvSource({"true, true, 4.5", "false, true, 4.5", "true, false, 6.5", "false, false, 6.5"})
  void theKomiChosenInARoomStaysWhenTheRoomGivesTheBoardItsSize(
      boolean socketIo, boolean chosen, double komi) throws Exception {
    boolean previousFollowing = LizzieFrame.urlSgf;
    var previousSubBoard = LizzieFrame.subBoardRenderer;
    try (var fixture = RulesLayerTestHarness.open(5)) {
      LizzieFrame.subBoardRenderer = RulesLayerTestHarness.allocate(SubBoardRenderer.class);
      LizzieFrame.urlSgf = true;
      Lizzie.config.readKomi = true;
      var dialog = dialogForYikeUrl("");
      var before = Lizzie.board.getHistory().getGameInfo();
      before.setKomi(4.5);
      if (chosen) before.changeKomi();

      if (socketIo) {
        invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
            new JSONObject().put("boardSize", 9).put("komi", 6.5).put("sgf", "(;SZ[9])")));
      } else {
        processPacket(dialog, 20032, new JSONObject()
            .put("AAA307", new JSONObject().put("AAA16", 9)));
      }

      assertEquals(9, Board.boardWidth);
      assertEquals(komi, Lizzie.board.getHistory().getGameInfo().getKomi());
      assertEquals(chosen, Lizzie.board.getHistory().getGameInfo().changedKomi);
    } finally {
      LizzieFrame.urlSgf = previousFollowing;
      LizzieFrame.subBoardRenderer = previousSubBoard;
    }
  }

  private static final class StopCounter extends OnlineDialog {
    private int count;

    private StopCounter() {
      super(null);
    }

    @Override
    public void stopSync() {
      count++;
    }
  }

  private static void receiveMove(
      OnlineDialog dialog, boolean socketIo, int move, boolean white, int x, int y) throws Exception {
    if (socketIo) {
      invoke(dialog, "move", JSONObject.class, new JSONObject().put("move",
          new JSONObject().put("mcnt", move).put("x", x).put("y", y).put("c", white ? -1 : 1)));
    } else {
      processPacket(dialog, 7005, new JSONObject().put("AAA102", move).put("AAA158", white ? 1 : 0)
          .put("AAA106", (white ? 2048 : 1024) + y * 32 + x));
    }
  }

  private static void processPacket(OnlineDialog dialog, long type, JSONObject message) throws Exception {
    Object fragment = unsafe().allocateInstance(Class.forName(OnlineDialog.class.getName() + "$Fragment"));
    setField(fragment, "type", type);
    setField(fragment, "line", message);
    invoke(dialog, "processFrag", List.class, List.of(fragment));
  }

  @Test
  void rejectedOnlineOverwriteLeavesNoRemovalPlaceholderOrContinuation() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var incoming = SGFParser.parseSgf("(;SZ[5]AB[aa][ab][ba];B[ee])", true);
      var parent = incoming.getEnd();
      parent.getData().blackToPlay = true;
      var branch = new JSONObject().put("AAA20", 2).put("AAA283", "rejected")
          .put("AAA106", new JSONArray().put(2048).put(1024 + 2 * 32 + 2));
      OnlineDialog.appendOnlineVariation(incoming, branch);
      assertEquals(0, parent.numberOfChildren());
      assertTrue(parent.getData().blackToPlay);
      assertEquals(Stone.BLACK, parent.getData().stones[0]);
      assertTrue(parent.getData().comment.isEmpty());
    }
  }

  @Test
  void onlineOverwriteSurvivesRecordSyncAndSave() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      String game = "(;SZ[5];B[aa](;W[bb])(;W[dd]))";
      assertTrue(SGFParser.loadFromStringforedit(game));
      var incoming = SGFParser.parseSgf(game, true);
      var branch = new JSONObject().put("AAA20", 2).put("AAA283", "online comment")
          .put("AAA106", new JSONArray().put(2048).put(1024 + 2 * 32 + 2));
      OnlineDialog.appendOnlineVariation(incoming, branch); // W[aa] on B[aa], then B[cc].
      var displayed = Lizzie.board.getHistory();
      displayed.sync(incoming);
      String saved = SGFParser.saveToString(false);
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var history : List.of(incoming, displayed, Lizzie.board.getHistory(), SGFParser.parseSgf(saved, true))) {
        var fork = history.getStart().next().orElseThrow();
        assertEquals(3, fork.numberOfChildren());
        assertEquals(Stone.WHITE, fork.getVariation(0).orElseThrow().getData().stones[Board.getIndex(1, 1)]);
        assertEquals(Stone.WHITE, fork.getVariation(1).orElseThrow().getData().stones[Board.getIndex(3, 3)]);
        assertEquals(Stone.BLACK, fork.getData().stones[0]);
        var removal = fork.getVariation(2).orElseThrow();
        assertTrue(removal.getData().isSnapshotNode());
        assertEquals(Stone.EMPTY, removal.getData().stones[0]);
        var move = removal.next().orElseThrow();
        assertEquals("online comment", move.getData().comment.trim());
        assertEquals(Stone.WHITE, move.getData().stones[0]);
        assertEquals(2, move.getData().moveNumber);
        assertEquals(0, move.getData().whiteCaptures);
        assertEquals(Stone.BLACK, move.next().orElseThrow().getData().stones[Board.getIndex(2, 2)]);
      }
      assertTrue(saved.contains("AE[aa]"), saved);
    }
  }

  @Test
  void pendingRoomDoesNotBecomeActiveUntilSyncAndGeometryAreBothReady() {
    OnlineDialog.YikeSessionState active =
        OnlineDialog.YikeSessionState.active("unite-board:66304678");
    OnlineDialog.YikeSessionState pending =
        OnlineDialog.YikeSessionState.pending("live-room:186538");

    pending = pending.withGeometryReady(true);
    assertFalse(OnlineDialog.shouldPromotePendingSession(active, pending));

    pending = pending.withSyncReady(true);
    assertTrue(OnlineDialog.shouldPromotePendingSession(active, pending));
  }

  @Test
  void waitingPageInvalidatesPlacementGeometryWithoutClearingDisplaySession() {
    assertTrue(
        OnlineDialog.shouldInvalidateYikePlacementGeometry("https://home.yikeweiqi.com/#/live"));
    assertTrue(
        OnlineDialog.shouldInvalidateYikePlacementGeometry("https://home.yikeweiqi.com/#/game"));
    assertFalse(
        OnlineDialog.shouldInvalidateYikePlacementGeometry(
            "https://home.yikeweiqi.com/#/unite/66304678"));
  }

  @Test
  void geometryFromDifferentSessionKeyIsRejected() {
    assertFalse(
        OnlineDialog.isGeometryForCurrentSession("live-room:186538", "unite-board:66304678"));
    assertTrue(OnlineDialog.isGeometryForCurrentSession("live-room:186538", "live-room:186538"));
  }

  @Test
  void waitingClearIsIgnoredWhenBrowserAlreadyOnBoardPage() {
    assertFalse(
        OnlineDialog.shouldApplyYikeClearEnvelope(
            "https://home.yikeweiqi.com/#/live",
            "https://home.yikeweiqi.com/#/live/new-room/186638/0/0",
            "https://home.yikeweiqi.com/#/live/new-room/186638/0/0",
            1000));
  }

  @Test
  void waitingClearIsIgnoredDuringRecentSyncBootstrapWindow() {
    assertFalse(
        OnlineDialog.shouldApplyYikeClearEnvelope(
            "https://home.yikeweiqi.com/#/live",
            "https://home.yikeweiqi.com/#/live",
            "https://home.yikeweiqi.com/#/live/new-room/186638/0/0",
            1200));
    assertTrue(
        OnlineDialog.shouldApplyYikeClearEnvelope(
            "https://home.yikeweiqi.com/#/live",
            "https://home.yikeweiqi.com/#/live",
            "https://home.yikeweiqi.com/#/live/new-room/186638/0/0",
            6000));
  }

  @Test
  void yikeRefreshUsesConfiguredSecondsWithoutFiveSecondFloor() {
    assertEquals(3, OnlineDialog.normalizeYikeRefreshSeconds(3));
    assertEquals(1, OnlineDialog.normalizeYikeRefreshSeconds(1));
    assertEquals(1, OnlineDialog.normalizeYikeRefreshSeconds(0));
  }

  @Test
  void newLiveRoomKeepsCurrentBoardUntilUsableSgfArrives() {
    assertFalse(
        OnlineDialog.shouldClearBoardBeforeSync(false, YikeUrlInfo.TYPE_NEW_LIVE_ROOM));
    assertFalse(
        OnlineDialog.shouldClearBoardBeforeSync(true, YikeUrlInfo.TYPE_NEW_LIVE_ROOM));
    assertTrue(OnlineDialog.shouldClearBoardBeforeSync(false, YikeUrlInfo.TYPE_OLD_LIVE_ROOM));
    assertFalse(OnlineDialog.shouldClearBoardBeforeSync(true, YikeUrlInfo.TYPE_OLD_LIVE_ROOM));
    assertFalse(OnlineDialog.shouldClearBoardBeforeSync(false, 99));
    assertFalse(OnlineDialog.shouldClearBoardBeforeSync(true, 99));
  }

  /** These rooms leave the board as it is until their first record arrives. */
  @ParameterizedTest
  @CsvSource({
    "true, true, false", "true, false, false", "false, true, false",
    "true, true, true", "true, false, true", "false, true, true"
  })
  void onlyAKomiChosenAfterTheRoomWasOpenedReplacesThatOfTheServer(
      boolean readKomi, boolean unite, boolean chosenForTheRoom) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      Lizzie.config.readKomi = readKomi;
      double server = readKomi ? 6.5 : GameInfo.DEFAULT_KOMI;
      int type = unite ? YikeUrlInfo.TYPE_UNITE_ROOM : YikeUrlInfo.TYPE_NEW_LIVE_ROOM;
      chooseKomi(0.5);
      var dialog = dialogForYikeUrl(ROOM.formatted(186538));
      setField(dialog, "type", type);
      showRoom(dialog, 186537);
      openRoom(dialog, 186538, type);
      if (chosenForTheRoom) chooseKomi(4.5);

      publishYikeRecord(dialog, "(;SZ[5]KM[6.5];B[aa])");

      var info = Lizzie.board.getHistory().getGameInfo();
      assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
      assertEquals(chosenForTheRoom ? 4.5 : server, info.getKomi());
      assertEquals(chosenForTheRoom, info.changedKomi);

      // One that is chosen for this game stays with its later records, and when it is opened again.
      chooseKomi(3.5);
      publishYikeRecord(dialog, "(;SZ[5]KM[6.5];B[aa];W[bb])");
      openRoom(dialog, 186538, type);
      publishYikeRecord(dialog, "(;SZ[5]KM[6.5];B[aa];W[bb];B[cc])");
      assertEquals(3, Lizzie.board.getHistory().getMoveNumber());
      assertEquals(3.5, Lizzie.board.getHistory().getGameInfo().getKomi());

      // Another room that never answers does not take the komi away from this one.
      openRoom(dialog, 186539, type);
      assertTrue(Lizzie.board.getHistory().getGameInfo().changedKomi);
      openRoom(dialog, 186538, type);
      publishYikeRecord(dialog, "(;SZ[5]KM[6.5];B[aa];W[bb];B[cc];W[dd])");
      assertEquals(4, Lizzie.board.getHistory().getMoveNumber());
      assertEquals(3.5, Lizzie.board.getHistory().getGameInfo().getKomi());

      openRoom(dialog, 186539, type);
      publishYikeRecord(dialog, "(;SZ[5]KM[6.5];B[ee])");
      assertEquals(server, Lizzie.board.getHistory().getGameInfo().getKomi());
      assertFalse(Lizzie.board.getHistory().getGameInfo().changedKomi);
    }
  }

  /** The record of these rooms is merged into the game on the board. */
  @ParameterizedTest
  @CsvSource({"186538, 186538, 0.5", "186538, 186539, 6.5", ", 186539, 6.5"})
  void aChosenKomiStaysOnlyInTheRoomItWasChosenIn(
      Integer shownRoom, int openedRoom, double komi) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      if (shownRoom != null) {
        openRoom(dialog, shownRoom, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
        showRoom(dialog, shownRoom);
      }
      chooseKomi(0.5);

      openRoom(dialog, openedRoom, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      receiveFirstData(dialog);

      assertEquals(komi, Lizzie.board.getHistory().getGameInfo().getKomi());
    }
  }

  /** Another room that never answers does not take the komi away from the game on the board. */
  @Test
  void aChosenKomiStaysInAMergedRoomAfterAnotherOneWasAskedFor() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      openRoom(dialog, 186538, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      receiveFirstData(dialog);
      showRoom(dialog, 186538);
      chooseKomi(4.5);

      openRoom(dialog, 186539, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      openRoom(dialog, 186538, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      receiveFirstData(dialog);
      assertEquals(4.5, Lizzie.board.getHistory().getGameInfo().getKomi());

      openRoom(dialog, 186539, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      receiveFirstData(dialog);
      assertEquals(6.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    }
  }

  /** The room that was shown before stays the active one until the place of the new board is known. */
  @Test
  void aKomiChosenInARoomStaysWhenItIsOpenedAgainBeforeItIsActive() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      openRoom(dialog, 186537, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      showRoom(dialog, 186537);
      openRoom(dialog, 186538, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      chooseKomi(4.5);

      openRoom(dialog, 186538, YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      receiveFirstData(dialog);

      assertEquals(4.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    }
  }

  /** The room gets its own game. Nothing of the stones before the first move of the last one stays. */
  @ParameterizedTest
  @CsvSource({"6, false", "1, true"})
  void aRoomAfterAHandicapGameHasOnlyItsOwnStones(int type, boolean active) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      setUpHandicapGame();
      var dialog = dialogForYikeUrl(ROOM.formatted(186538));
      setField(dialog, "type", type);
      if (active) showRoom(dialog, 186537);
      openRoom(dialog, 186538, type);
      if (type == 1) receiveFirstData(dialog);
      else publishYikeRecord(dialog, "(;SZ[5]KM[6.5];B[aa])");
      while (Lizzie.board.nextMove(false)) {}

      var node = Lizzie.board.getHistory().getCurrentHistoryNode();
      assertEquals(1, Lizzie.board.countHandicapStones(node));
      assertEquals(1, Lizzie.board.getMoveList().size());
      var request =
          featurecat.lizzie.analysis.AnalysisRequestBuilder.buildRequest(
              "room", node, 8, false, false, false);
      assertFalse(request.toString().contains("initialStones"), request::toString);
      Lizzie.board.SpinAndMirror(1);
      while (Lizzie.board.nextMove(false)) {}
      assertEquals(
          1, Arrays.stream(Lizzie.board.getData().stones).filter(stone -> !stone.isEmpty()).count());
    }
  }

  private static void setUpHandicapGame() {
    Stone[] stones = BoardData.empty(5, 5).stones;
    var zobrist = new Zobrist();
    var added = new java.util.ArrayList<featurecat.lizzie.rules.extraMoveForTsumego>();
    for (int point : new int[] {1, 3}) {
      var stone = new featurecat.lizzie.rules.extraMoveForTsumego();
      stone.x = stone.y = point;
      stone.color = Stone.BLACK;
      added.add(stone);
      stones[Board.getIndex(point, point)] = Stone.BLACK;
      zobrist.toggleStone(point, point, Stone.BLACK);
    }
    Lizzie.board.flattenWithCondition(stones, zobrist, false, added, 0.5);
    Lizzie.board.getHistory().getGameInfo().setHandicap(2);
  }

  private static final String ROOM = "https://home.yikeweiqi.com/#/live/new-room/%s/0/0";

  private static void openRoom(OnlineDialog dialog, int room, int type) throws Exception {
    ((JTextField) getField(dialog, "txtUrl")).setText(ROOM.formatted(room));
    setField(dialog, "roomId", (long) room);
    invoke(dialog, "prepareBoardForSync", int.class, type);
  }

  private static void showRoom(OnlineDialog dialog, int room) throws Exception {
    String key = OnlineDialog.yikeSessionKey(ROOM.formatted(room));
    assertFalse(key.isEmpty());
    setField(dialog, "activeYikeSession", OnlineDialog.YikeSessionState.pending(key));
  }

  private static void receiveFirstData(OnlineDialog dialog) throws Exception {
    var info = new JSONObject().put("boardSize", 5).put("sgf", "(;SZ[5];B[aa])").put("komi", 6.5);
    invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info", info));
  }

  private static void chooseKomi(double komi) {
    Lizzie.board.getHistory().getGameInfo().setKomi(komi);
    Lizzie.board.getHistory().getGameInfo().changeKomi();
  }

  @Test
  void yikeLiveKomiKeepsManualOverrideOnRefresh() throws Exception {
    GameInfo current = new GameInfo();
    current.setKomiNoMenu(7.0);
    current.changeKomi();

    OnlineDialog.LiveKomi liveKomi = dialogForYikeUrl("").resolveLiveKomi(current, 7.5);

    assertEquals(7.0, liveKomi.value, 0.001);
    assertTrue(liveKomi.manuallyChanged);
  }

  @Test
  void yikeLiveKomiUsesRemoteValueBeforeManualOverride() throws Exception {
    GameInfo current = new GameInfo();
    current.setKomiNoMenu(6.5);

    OnlineDialog.LiveKomi liveKomi = dialogForYikeUrl("").resolveLiveKomi(current, 7.5);

    assertEquals(7.5, liveKomi.value, 0.001);
    assertFalse(liveKomi.manuallyChanged);
  }

  @Test
  void staleLiveFetchResultIsRejectedAfterStopOrSessionChange() {
    assertFalse(OnlineDialog.shouldAcceptYikeLiveFetchResult(true, true, 6, 6, 2, 2));
    assertFalse(OnlineDialog.shouldAcceptYikeLiveFetchResult(false, false, 6, 6, 2, 2));
    assertFalse(OnlineDialog.shouldAcceptYikeLiveFetchResult(false, true, 7, 6, 2, 2));
    assertFalse(OnlineDialog.shouldAcceptYikeLiveFetchResult(false, true, 6, 6, 3, 2));
    assertTrue(OnlineDialog.shouldAcceptYikeLiveFetchResult(false, true, 6, 6, 2, 2));
  }

  private static void preserveYikeMainlineReview(BoardHistoryList existing, BoardHistoryList incoming) {
    OnlineDialog.preserveYikeReview(existing, incoming, false,
        existing.transferRulesToOnlineReplacement(incoming));
  }

  @Test
  void yikeMainlineReplacementPreservesExistingAnalysisPayload() {
    try (BoardSizeScope ignored = BoardSizeScope.open()) {
      BoardHistoryList existing = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardHistoryNode existingMove =
          append(existing.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 64.5, 240));
      existingMove.getData().scoreMean = 2.75;
      existingMove.getData().engineName = "cached-analysis";
      existingMove.getData().comment = "old analysis comment";
      existingMove.nodeInfo.analyzed = true;
      existingMove.nodeInfo.moveNum = 1;

      BoardHistoryList incoming = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardHistoryNode incomingMove =
          append(incoming.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 50.0, 0));
      incomingMove.getData().comment = "fresh yike comment";

      preserveYikeMainlineReview(existing, incoming);

      assertEquals(240, incomingMove.getData().getPlayouts());
      assertEquals(64.5, incomingMove.getData().winrate, 0.001);
      assertEquals(2.75, incomingMove.getData().scoreMean, 0.001);
      assertEquals("cached-analysis", incomingMove.getData().engineName);
      assertEquals(
          "fresh yike comment",
          incomingMove.getData().comment,
          "Yike SGF comments should not be overwritten by preserved AI comments.");
      assertTrue(incomingMove.nodeInfo.analyzed);
      assertEquals(1, incomingMove.nodeInfo.moveNum);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void fullYikeRecordReplacesAnEditedSetupWhileFollowingOrBrowsing(boolean browsing)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var board = Lizzie.board;
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      receiveUniteRecord(dialog, new JSONObject().put("sgf", "(;SZ[5]AB[aa];B[bb])"));
      board.editMove(new int[] {0, 0}, false, true);
      assertTrue(board.canUndoEdit());
      var edited = board.getHistory();
      edited.setHead(browsing ? edited.getStart() : edited.getMainEnd());
      receiveUniteRecord(dialog, new JSONObject().put("sgf", "(;SZ[5]AB[aa];B[bb];W[cc])"));

      assertEquals(browsing ? 0 : 2, board.getHistory().getMoveNumber());
      var published = board.getHistory();
      assertEquals(Stone.BLACK, published.getStart().next().orElseThrow().getData().stones[0]);
      var saved = SGFParser.saveToString(false);
      board.cleanedit();
      assertEquals(2, board.getHistory().getMainEnd().getData().moveNumber);
      assertFalse(board.canUndoEdit());
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var game : List.of(published, board.getHistory())) {
        var tip = game.getMainEnd().getData();
        assertTrue(tip.isSameCoord(new int[] {2, 2}));
        assertEquals(Stone.BLACK, tip.stones[0]);
        assertEquals(Stone.BLACK, tip.stones[Board.getIndex(1, 1)]);
        assertEquals(Stone.WHITE, tip.stones[Board.getIndex(2, 2)]);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void fullYikeRetractionKeepsTheSelectedVariationOnlyAtACompatibleFork(boolean correctedSetup)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      receiveUniteRecord(dialog, new JSONObject().put("sgf", "(;SZ[5]AB[aa];B[bb];W[cc];B[cd])"));
      var old = Lizzie.board.getHistory();
      var oldRoot = old.getStart();
      var fork = oldRoot.next().orElseThrow();
      old.setHead(fork);
      SGFParser.parseBranch(old, ";W[dd];B[ee]C[review]");
      fork.getData().setPlayoutsForce(120);
      var reviewed = fork.getVariation(1).orElseThrow().next().orElseThrow();
      old.setHead(reviewed);
      String setup = correctedSetup ? "ad" : "aa";
      receiveUniteRecord(dialog, new JSONObject().put("sgf", "(;SZ[5]AB[" + setup + "];B[bb])"));

      var published = Lizzie.board.getHistory();
      var tip = published.getMainEnd();
      assertTrue(tip.getData().isSameCoord(new int[] {1, 1}));
      assertEquals(correctedSetup ? 0 : 120, tip.getData().getPlayouts());
      assertEquals(correctedSetup ? 0 : 2, tip.numberOfChildren());
      if (correctedSetup) {
        assertEquals(tip, published.getCurrentHistoryNode());
      } else {
        assertTrue(published.getData().isSameCoord(new int[] {4, 4}));
        assertEquals("review", published.getData().comment);
        assertTrue(reviewed != published.getCurrentHistoryNode());
        assertEquals(oldRoot, reviewed.previous().orElseThrow().previous().orElseThrow()
            .previous().orElseThrow());
      }
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      tip = Lizzie.board.getHistory().getMainEnd();
      assertTrue(tip.getData().isSameCoord(new int[] {1, 1}));
      assertEquals(correctedSetup ? 0 : 2, tip.numberOfChildren());
      if (!correctedSetup) assertEquals("review", tip.getVariation(1).orElseThrow()
          .next().orElseThrow().getData().comment);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {YikeUrlInfo.TYPE_UNITE_ROOM, YikeUrlInfo.TYPE_NEW_LIVE_ROOM})
  void fullRefreshPreservesAuthoredMainlineReviewThroughSaveAndReopen(int type) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", type);
      String game = "(;SZ[5];B[aa]TR[ab]LB[dc:A];W[bb]C[old server note])";
      publishYikeRecord(dialog, game);
      var current = Lizzie.board.getHistory();
      var first = current.getStart().next().orElseThrow();
      current.setHead(first);
      var edited = first.getData();
      edited.setAuthoredComment("private review");
      edited.setGeneratedComment(() -> "engine evaluation");
      edited.removeMarkupAt("ab");
      edited.removeMarkupAt("dc");
      edited.addProperty("LB", "dc:local");
      edited.addProperty("TR", "dd");
      edited.addProperty("LB", "ee:local");
      first.next().orElseThrow().getData().setAuthoredComment("local replacement");
      // Returning from a desktop trial installs a detached copy of the same game.
      Lizzie.board.restoreGameState(Lizzie.board.beginTrial());

      String updated = "(;SZ[5];B[aa]TR[ab][bc]LB[dc:B];W[bb]C[new server note];B[cc]";
      publishYikeRecord(dialog, updated + ")");
      publishYikeRecord(dialog, updated + ";W[ad])");
      var published = Lizzie.board.getHistory();
      assertEquals(type == YikeUrlInfo.TYPE_UNITE_ROOM ? 1 : 4, published.getMoveNumber());
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(published, Lizzie.board.getHistory())) {
        var reviewed = tree.getStart().next().orElseThrow();
        assertEquals("private review", reviewed.getData().comment);
        assertEquals(List.of("bc", "dd"), reviewed.getData().getPropertyValues("TR"));
        assertEquals(List.of("dc:B", "ee:local"), reviewed.getData().getPropertyValues("LB"));
        assertEquals("new server note", reviewed.next().orElseThrow().getData().comment);
        assertEquals(4, tree.getMainEnd().getData().moveNumber);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {YikeUrlInfo.TYPE_UNITE_ROOM, YikeUrlInfo.TYPE_NEW_LIVE_ROOM})
  void firstPublicationDoesNotInheritReviewFromAnotherGame(int type) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", type);
      setField(dialog, "roomId", 12L);
      setField(dialog, "ajaxUrl", YikeApiClient.detailUrl("1001"));
      String sgf = "(;SZ[5];B[aa];W[bb])";
      publishYikeRecord(dialog, sgf);
      var old = Lizzie.board.getHistory();
      var fork = old.getStart().next().orElseThrow();
      old.setHead(fork);
      fork.getData().setAuthoredComment("room 12 note");
      SGFParser.parseBranch(old, ";W[dd]C[room 12 variation]");
      old.setHead(fork);
      if (type == YikeUrlInfo.TYPE_UNITE_ROOM) setField(dialog, "roomId", 13L);
      else setField(dialog, "ajaxUrl", YikeApiClient.detailUrl("1002"));
      setField(dialog, "yikeLiveSessionId", 2);
      publishYikeRecord(dialog, sgf);
      var published = Lizzie.board.getHistory();
      assertEquals(2, published.getMoveNumber());
      var move = published.getStart().next().orElseThrow();
      assertEquals("", move.getData().comment);
      assertEquals(1, move.numberOfChildren());
    }
  }

  @Test
  void uniteFinalResultPreservesLocalTipCommentAcrossReconnect() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      var record = new JSONObject().put("sgf", "(;SZ[5];B[aa])");
      receiveUniteRecord(dialog, record);
      Lizzie.board.getData().setAuthoredComment("private tip");
      record.put("status", 3).put("game_result", "W+R");
      receiveUniteRecord(dialog, record);
      assertEquals("W+R\nprivate tip", Lizzie.board.getData().comment);
      setField(dialog, "yikeLiveSessionId", 2);
      setField(dialog, "unitePollingComplete", false);
      receiveUniteRecord(dialog, record);
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      assertEquals("W+R\nprivate tip", Lizzie.board.getHistory().getMainEnd().getData().comment);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lateUniteResponseCannotUndoCorrectionOrDropReview(boolean pageReloaded) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      var initial = new JSONObject().put("sgf", "(;SZ[5];B[aa];W[bb])").put("hands_count", 2);
      receiveUniteRecord(dialog, initial, 1, 1);
      int page = pageReloaded ? 2 : 1;
      int request = pageReloaded ? 1 : 3;
      var correction = new JSONObject().put("sgf", "(;SZ[5];B[aa];W[cc])").put("hands_count", 2);
      receiveUniteRecord(dialog, correction, page, request);
      var corrected = Lizzie.board.getHistory();
      assertTrue(corrected.getMainEnd().getData().isSameCoord(new int[] {2, 2}));
      corrected.getMainEnd().getData().setAuthoredComment("review on corrected move");

      receiveUniteRecord(dialog, initial, 1, 2);
      assertSame(corrected, Lizzie.board.getHistory(), "the late response replaced the corrected board");
      assertEquals("review on corrected move", Lizzie.board.getHistory().getMainEnd().getData().comment);

      var takeback = new JSONObject().put("sgf", "(;SZ[5];B[aa])").put("hands_count", 1);
      receiveUniteRecord(dialog, takeback, page, request + 1);
      assertEquals(1, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"network", "http", "json"})
  void failedUnitePollCannotSuppressAnEarlierValidRecord(String failure) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      var browser = (UnitePollingBrowser) unsafe().allocateInstance(UnitePollingBrowser.class);
      Lizzie.frame.browserFrame = browser;
      var game = new JSONObject().put("sgf", "(;SZ[5];B[aa])").put("hands_count", 1);
      var error = new JSONObject(uniteResponse((long) getField(dialog, "roomId"),
          (int) getField(dialog, "yikeLiveSessionId"), 1, 3, game));
      switch (failure) {
        case "network" -> error.put("tag", "error").put("body", "offline");
        case "http" -> error.getJSONObject("body").put("status", 503);
        case "json" -> error.getJSONObject("body").put("body", "{");
      }
      javax.swing.SwingUtilities.invokeAndWait(() -> dialog.handleYikeUniteSgf(error.toString()));
      String latestError = browser.status;
      assertTrue(latestError != null && !latestError.isBlank());
      receiveUniteRecord(dialog, game, 1, 1);
      assertEquals(1, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
      assertEquals(latestError, browser.status);

      error.put("requestId", 2).put("tag", "error").put("body", "older error");
      javax.swing.SwingUtilities.invokeAndWait(() -> dialog.handleYikeUniteSgf(error.toString()));
      assertEquals(latestError, browser.status);
      receiveUniteRecord(dialog, game, 1, 5);
      String recovered = browser.status;
      assertTrue(recovered.contains("第 1 手"), recovered);
      error.put("requestId", 4);
      javax.swing.SwingUtilities.invokeAndWait(() -> dialog.handleYikeUniteSgf(error.toString()));
      assertEquals(recovered, browser.status);
      error.put("requestId", 5).put("body", "save fetch: cannot clone request");
      javax.swing.SwingUtilities.invokeAndWait(() -> dialog.handleYikeUniteSgf(error.toString()));
      assertTrue(browser.status.contains("cannot clone request"));
    }
  }

  private void receiveUniteRecord(OnlineDialog dialog, JSONObject game) throws Exception {
    receiveUniteRecord(dialog, game, 1, ++uniteRequestId);
  }

  private static void receiveUniteRecord(OnlineDialog dialog, JSONObject game, long page, long request)
      throws Exception {
    String response = uniteResponse((long) getField(dialog, "roomId"),
        (int) getField(dialog, "yikeLiveSessionId"), page, request, game);
    javax.swing.SwingUtilities.invokeAndWait(() -> dialog.handleYikeUniteSgf(response));
    // Board replacement queues a second EDT task for the restored position.
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  private static String uniteResponse(long room, int session, long page, long request, JSONObject game) {
    var body = new JSONObject().put("status", 200)
        .put("url", "https://game-server.yikeweiqi.com/game/info?id=" + room)
        .put("body", new JSONObject().put("data", game).toString());
    return new JSONObject().put("sessionId", session).put("roomId", room)
        .put("pageId", page).put("requestId", request)
        .put("tag", "resp").put("body", body).toString();
  }

  @ParameterizedTest
  @CsvSource({"41,false", "42,false", "41,true", "42,true"})
  void queuedUniteFinishCannotStopReplacementPoller(long nextRoom, boolean queuedOnEdt)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = activeReadyDialog();
      var browser = (UnitePollingBrowser) unsafe().allocateInstance(UnitePollingBrowser.class);
      var yike = BrowserFrame.class.getDeclaredField("isYike");
      yike.setAccessible(true);
      yike.setBoolean(browser, true);
      Lizzie.frame.browserFrame = browser;
      var previousDialog = LizzieFrame.onlineDialog;
      LizzieFrame.onlineDialog = dialog;
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      setField(dialog, "txtRefreshTime", new javax.swing.JFormattedTextField(5));
      setField(dialog, "roomId", 41L);
      var release = new CountDownLatch(1);
      try {
        invoke(dialog, "proc");
        var terminal = new JSONObject().put("sgf", "(;SZ[5];B[aa])")
            .put("status", 3).put("game_result", "B+R");
        String request = "yikeUnite:" + uniteResponse(browser.roomId, browser.sessionId, 1, 2, terminal);
        String error = "yikeUnite:" + new JSONObject().put("roomId", browser.roomId)
            .put("sessionId", browser.sessionId).put("pageId", 1).put("requestId", 3)
            .put("tag", "error").put("body", "stale error");
        var frame = BrowserFrameYikeQueryOriginTest.frame(true, "https://home.yikeweiqi.com/#/unite/41");
        if (!queuedOnEdt) YikeQueryWorker.submit(() -> {
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
        var switchRoom = new FutureTask<>(() -> {
          assertTrue(browser.createMessageRouterHandler().onQuery(null, frame, 1L, request, false, null));
          assertTrue(browser.createMessageRouterHandler().onQuery(null, frame, 2L, error, false, null));
          if (queuedOnEdt) BrowserFrameYikeQueryOriginTest.drainWorker();
          setField(dialog, "roomId", nextRoom);
          invoke(dialog, "proc");
          browser.status = "replacement started";
          return null;
        });
        javax.swing.SwingUtilities.invokeAndWait(switchRoom);
        switchRoom.get();
        int stopsAtStart = browser.stops;
        release.countDown();
        BrowserFrameYikeQueryOriginTest.drainWorker();
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        assertEquals(stopsAtStart, browser.stops, "old finish stopped the replacement poller");
        assertEquals("replacement started", browser.status);
        assertEquals(nextRoom, browser.roomId);
        var live = new JSONObject().put("sgf", "(;SZ[5];B[bb];W[cc])");
        var nextFrame = BrowserFrameYikeQueryOriginTest.frame(true,
            "https://home.yikeweiqi.com/#/unite/" + nextRoom);
        assertTrue(browser.createMessageRouterHandler().onQuery(null, nextFrame, 3L,
            "yikeUnite:" + uniteResponse(browser.roomId, browser.sessionId, 1, 1, live), false, null));
        BrowserFrameYikeQueryOriginTest.drainWorker();
        javax.swing.SwingUtilities.invokeAndWait(() -> {});
        var history = Lizzie.board.getHistory();
        assertTrue(history.getGameInfo().getResult().isEmpty());
        assertTrue(history.getMainEnd().getData().isSameCoord(new int[] {2, 2}));
      } finally {
        release.countDown();
        BrowserFrameYikeQueryOriginTest.drainWorker();
        LizzieFrame.onlineDialog = previousDialog;
        var executor = (java.util.concurrent.ExecutorService) getField(dialog, "online");
        if (executor != null) executor.shutdownNow();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"envelopeKomi", "sgfKomi", "moveColor"})
  void uniteCorrectionKeepsReviewWithoutOldAnalysis(String correction) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      String initial = "(;SZ[5]KM[6.5];B[aa];W[bb])";
      var game = new JSONObject().put("sgf", initial).put("hands_count", 2);
      receiveUniteRecord(dialog, game);
      var existing = Lizzie.board.getHistory();
      var fork = existing.getStart().next().orElseThrow();
      existing.setHead(fork);
      SGFParser.parseBranch(existing, ";W[cc]C[review];B[dd]C[continuation]");
      var review = fork.getVariation(1).orElseThrow();
      var selected = review.next().orElseThrow();
      for (var node : List.of(fork, review, selected)) {
        node.getData().setPlayoutsForce(300);
        node.getData().setPlayouts2(200);
        node.nodeInfo.analyzed = true;
        node.getData().setGeneratedComment(() -> "old evaluation");
      }
      existing.setHead(selected);

      if (correction.equals("moveColor")) game.put("sgf", initial.replace("W[bb]", "B[ee]"));
      else if (correction.equals("envelopeKomi")) game.put("komi", 5.5);
      else game.put("sgf", initial.replace("6.5", "5.5"));
      receiveUniteRecord(dialog, game);

      var published = Lizzie.board.getHistory();
      assertEquals(correction.equals("moveColor") ? 6.5 : 5.5, published.getGameInfo().getKomi());
      assertEquals(correction.equals("moveColor"), published.getStart().next().orElseThrow().getData().blackToPlay);
      assertTrue(published.getData().isSameCoord(new int[] {3, 3}));
      String saved = SGFParser.saveToString(false);
      assertTrue(SGFParser.loadFromStringforedit(saved));
      for (var history : List.of(published, Lizzie.board.getHistory())) {
        fork = history.getStart().next().orElseThrow();
        assertEquals(2, fork.numberOfChildren());
        review = fork.getVariation(1).orElseThrow();
        selected = review.next().orElseThrow();
        assertEquals("review", review.getData().comment);
        assertEquals("continuation", selected.getData().comment);
        for (var node : List.of(fork, review, selected)) {
          assertFalse(node.getData().hasAnyAnalysisPayload());
          assertFalse(node.nodeInfo.analyzed);
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"41,Japanese,false,true", "41,japanese,true,true", "41,Chinese,true,false",
      "42,Japanese,false,false"})
  void uniteRefreshKeepsConfirmedRulesForTheSameGameAndDeclaration(
      long room, String declaration, boolean browsing, boolean keepRules) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var board = Lizzie.board;
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      setField(dialog, "roomId", 41L);
      String root = "(;SZ[5]RU[%s]AB[aa]AW[ba][bb][ac];B[ee]";
      receiveUniteRecord(dialog, new JSONObject().put("sgf", root.formatted("Japanese") + ")"));
      var existing = board.getHistory();
      var manual = existing.publishManualRules(KataGoRules.parse("New Zealand").orElseThrow());
      existing.getMainEnd().getData().setPlayoutsForce(120);
      if (browsing) existing.setHead(existing.getStart());

      setField(dialog, "roomId", room);
      receiveUniteRecord(dialog, new JSONObject().put("sgf", root.formatted(declaration) + ";W[de])"));
      var published = board.getHistory();
      assertEquals(declaration, published.getStart().getData().getProperty("RU"));
      int before = published.getMoveNumber();
      board.place(0, 1, Stone.BLACK);
      assertEquals(before + (keepRules ? 1 : 0), published.getMoveNumber(),
          "desktop placement must use the refreshed game's multi-stone suicide rule");
      assertEquals(keepRules ? Stone.EMPTY : Stone.BLACK, published.getData().stones[Board.getIndex(0, 0)]);
      assertEquals(keepRules ? 120 : 0, published.getStart().next().orElseThrow().getData().getPlayouts());
      if (keepRules) assertSame(manual, published.captureSessionRules());
      else assertEquals(KataGoRules.parse(declaration), published.captureSessionRules().parsedRules());
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {YikeUrlInfo.TYPE_NEW_LIVE_ROOM, YikeUrlInfo.TYPE_UNITE_ROOM})
  void fullRefreshConfirmsDeclaredRulesBeforeRestoringPlay(int roomType) throws Exception {
    try (var fixture = RulesLayerTestHarness.open(); var toolbar = fixture.installIdleToolbar()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", roomType);
      var engine = new Leelaz("");
      engine.started = true;
      engine.isLoaded = true;
      engine.isKatago = true;
      var advertise = Leelaz.class.getDeclaredMethod("advertiseCommandsForTest", List.class);
      advertise.setAccessible(true);
      advertise.invoke(engine, List.of("kata-set-rules", "kata-get-rules", "kata-analyze"));
      Lizzie.setPrimaryEngine(engine);
      EngineManager.isEmpty = false;
      var observed = new java.util.concurrent.atomic.AtomicReference<>(KataGoRules.parse("Chinese").orElseThrow());
      try (var transport = ExactSnapshotRestoreProtocolFixture.installAsync(engine, command -> {
        if (command.startsWith("kata-set-rules ")) {
          observed.set(KataGoRules.parse(command.substring("kata-set-rules ".length())).orElseThrow());
        }
        if (command.equals("kata-get-rules")) {
          return ExactSnapshotRestoreProtocolFixture.Response.success(observed.get().toGtpArgument());
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      })) {
        for (String declaration : List.of("Japanese", "New Zealand")) {
          int before = transport.commands().size();
          publishYikeRecord(dialog, "(;SZ[5]RU[" + declaration + "];B[aa])");
          var target = Lizzie.board.getHistory().captureSessionRules();
          assertEquals(KataGoRules.parse(declaration), target.parsedRules());
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
          while (Lizzie.board.isEngineAlignmentPending() && System.nanoTime() < deadline) {
            Thread.sleep(10);
          }
          assertFalse(Lizzie.board.isEngineAlignmentPending(), () -> transport.commands().toString());
          assertEquals(target.parsedRules().orElseThrow(), observed.get());
          var commands = transport.commands();
          var refresh = commands.subList(before, commands.size());
          assertTrue(refresh.contains("kata-get-rules"), refresh::toString);
          assertTrue(refresh.indexOf("play B A5") > refresh.indexOf("kata-get-rules"), refresh::toString);
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"unite,Japanese,6.5,true", "unite,New Zealand,6.5,false", "unite,Japanese,9.5,false",
      "poll,Japanese,6.5,true", "poll,New Zealand,6.5,false", "poll,Japanese,9.5,false",
      "socket,Japanese,6.5,true", "socket,New Zealand,6.5,false", "socket,Japanese,9.5,false"})
  void onlineRefreshAcceptsServerAnalysisOnlyUnderMatchingScoring(
      String feed, String selected, double localKomi, boolean compatible) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      Lizzie.board.reopen(5, 5);
      setField(dialog, "type", feed.equals("unite") ? YikeUrlInfo.TYPE_UNITE_ROOM : YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      String sgf = "(;SZ[5]KM[6.5]RU[Japanese];B[aa]";
      receiveScoredRecord(dialog, feed, sgf + ")");
      var old = Lizzie.board.getHistory();
      old.publishManualRules(KataGoRules.parse(selected).orElseThrow());
      old.getGameInfo().setKomiNoMenu(localKomi);
      old.getGameInfo().changeKomi();
      var analyzed = old.getMainEnd().getData();
      analyzed.engineName = "Local";
      analyzed.winrate = 53;
      analyzed.setPlayoutsForce(120);
      analyzed.engineName2 = "Mirror";
      analyzed.winrate2 = 49;
      analyzed.setPlayouts2(900);
      String remote = "LZ[Server 55 800]LZ2[Second 45 700]";
      receiveScoredRecord(dialog, feed, sgf + remote + ")");
      var updated = Lizzie.board.getHistory().getMainEnd().getData();
      assertEquals(compatible ? 800 : 120, updated.getPlayouts(), "analysis-only refresh");
      assertEquals(900, updated.getPlayouts2(), "keep the deeper local secondary analysis");
      receiveScoredRecord(dialog, feed, sgf + remote + ";W[bb]C[note]TR[cc]" + remote + ")");

      var published = Lizzie.board.getHistory();
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var history : List.of(published, Lizzie.board.getHistory())) {
        assertEquals(localKomi, history.getGameInfo().getKomi());
        assertEquals("Japanese", history.getStart().getData().getProperty("RU"));
        var first = history.getStart().next().orElseThrow().getData();
        assertEquals(compatible ? 800 : 120, first.getPlayouts());
        assertEquals(900, first.getPlayouts2());
        var appended = history.getMainEnd().getData();
        assertEquals(compatible ? 800 : 0, appended.getPlayouts());
        assertEquals(compatible ? 700 : 0, appended.getPlayouts2());
        if (compatible && !feed.equals("unite")) assertTrue(appended.comment.contains("note"));
        else assertEquals("note", appended.comment);
        assertEquals("cc", appended.getProperty("TR"));
      }
    }
  }

  /** The old room merges its record, and the other two replace the one on the board. */
  @ParameterizedTest
  @ValueSource(ints = {YikeUrlInfo.TYPE_OLD_LIVE_ROOM, YikeUrlInfo.TYPE_NEW_LIVE_ROOM,
      YikeUrlInfo.TYPE_UNITE_ROOM})
  void serverAnalysisReachesTheMoveList(int type) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", type);
      publishYikeRecord(dialog, "(;SZ[5];B[aa]LZ[Server 55 80];W[bb]LZ[Server 65 90])");
      fixture.awaitMovelistRefresh();

      var first = Lizzie.board.getHistory().getStart().next().orElseThrow();
      assertEquals(80, first.getData().getPlayouts());
      for (var info : List.of(first.nodeInfo, first.nodeInfoMain)) {
        assertTrue(info.analyzed);
        assertEquals(90, info.playouts);
        assertEquals(Lizzie.board.lastWinrateDiff(first.next().orElseThrow()), info.diffWinrate);
        assertNotEquals(0, info.diffWinrate);
      }
    }
  }

  private void receiveScoredRecord(OnlineDialog dialog, String feed, String sgf) throws Exception {
    if (feed.equals("unite")) receiveUniteRecord(dialog, new JSONObject().put("sgf", sgf));
    else receiveMergedRecord(dialog, feed.equals("socket"), sgf);
  }

  @ParameterizedTest
  @CsvSource({"'',true", "KM[6.5]HA[2],true", "KM[7.5],false", "HA[0],false"})
  void serverAnalysisUsesEnvelopeScoringForOmittedSgfFields(String declared, boolean compatible)
      throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      String sgf = "(;SZ[5]" + declared + ";W[aa]LZ[Server 55 80]LZ2[Second 45 70]C[note])";
      receiveUniteRecord(dialog, new JSONObject().put("sgf", sgf).put("komi", 6.5).put("handicap", 2));
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      var tree = Lizzie.board.getHistory();
      assertEquals(6.5, tree.getGameInfo().getKomi());
      assertEquals(2, tree.getGameInfo().getHandicap());
      assertEquals(compatible ? 80 : 0, tree.getMainEnd().getData().getPlayouts());
      assertEquals(compatible ? 70 : 0, tree.getMainEnd().getData().getPlayouts2());
    }
  }

  @ParameterizedTest
  @CsvSource({"HA[2],,2,80", "'',2,2,80", "HA[2],0,0,0"})
  void oldRoomPublishesFeedHandicapWithCompatibleAnalysis(String declared, Integer envelope,
      int expectedHandicap, int visits) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      var game = new JSONObject().put("sgf", "(;SZ[5]" + declared + ";W[aa]LZ[Server 55 80])");
      if (envelope != null) game.put("handicap", envelope);
      String payload = new JSONObject().put("result", game).toString();
      javax.swing.SwingUtilities.invokeAndWait(() -> dialog.parseSgf(payload, "", 0, false, true));
      var published = Lizzie.board.getHistory();
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var history : List.of(published, Lizzie.board.getHistory())) {
        assertEquals(expectedHandicap, history.getGameInfo().getHandicap());
        assertEquals(visits, history.getMainEnd().getData().getPlayouts());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void uniteRefreshDropsEngineBoundRulesStateAndItsAnalysis(boolean pending) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      String sgf = "(;SZ[5]RU[Japanese];B[aa]";
      receiveUniteRecord(dialog, new JSONObject().put("sgf", sgf + ")"));
      var old = Lizzie.board.getHistory();
      var target = old.publishManualRules(KataGoRules.parse("New Zealand").orElseThrow());
      var engine = Lizzie.leelaz;
      if (pending) old.beginManualRulesIntent(() -> Lizzie.board.getHistory() == old);
      else old.authorizeAnalysisWithCurrentRules(target, engine, 1L, null);
      old.getData().setPlayoutsForce(120);
      old.getData().setPlayouts2(80);
      old.getData().setAuthoredComment("review");

      receiveUniteRecord(dialog, new JSONObject().put("sgf", sgf + ";W[bb])"));
      var published = Lizzie.board.getHistory();
      assertSame(target, published.captureSessionRules());
      assertFalse(published.hasPendingManualRulesIntent());
      assertFalse(published.permitsAnalysisWithCurrentRules(target, engine, 1L, null));
      var reviewed = published.getStart().next().orElseThrow().getData();
      assertFalse(reviewed.hasAnyAnalysisPayload());
      assertEquals("review", reviewed.comment);
    }
  }

  @ParameterizedTest
  @CsvSource({"japanese,0,true", "Chinese,0,false", "Japanese,1,false"})
  void uniteScoringCorrectionKeepsAuthoredReviewAcrossSaveAndReopen(
      String rules, int handicap, boolean sameScoring) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      String initial = "(;SZ[5]RU[Japanese];B[aa];W[bb])";
      var game = new JSONObject().put("sgf", initial);
      receiveUniteRecord(dialog, game);
      fixture.awaitMovelistRefresh();
      var existing = Lizzie.board.getHistory();
      var fork = existing.getStart().next().orElseThrow();
      fork.getData().setAuthoredComment("my review");
      fork.getData().addProperty("TR", "cd");
      existing.setHead(fork);
      SGFParser.parseBranch(existing, ";W[cc]C[alternative]");
      var side = fork.getVariation(1).orElseThrow();
      for (var node : List.of(fork, side)) {
        node.getData().setPlayoutsForce(300);
        node.getData().setPlayouts2(200);
        node.nodeInfo.analyzed = true;
      }
      existing.setHead(side);

      receiveUniteRecord(dialog, game.put("sgf", initial.replace("Japanese", rules))
          .put("handicap", handicap));
      fixture.awaitMovelistRefresh();
      var published = Lizzie.board.getHistory();
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var tree : List.of(published, Lizzie.board.getHistory())) {
        assertEquals(rules, tree.getStart().getData().getProperty("RU"));
        assertEquals(handicap, tree.getGameInfo().getHandicap());
        var reviewed = tree.getStart().next().orElseThrow();
        assertEquals("my review", reviewed.getData().comment);
        assertEquals(List.of("cd"), reviewed.getData().getPropertyValues("TR"));
        assertTrue(reviewed.next().orElseThrow().getData().isSameCoord(new int[] {1, 1}));
        var alternative = reviewed.getVariation(1).orElseThrow();
        assertEquals("alternative", alternative.getData().comment);
        assertEquals(Stone.BLACK, alternative.getData().stones[Board.getIndex(0, 0)]);
        assertEquals(Stone.EMPTY, alternative.getData().stones[Board.getIndex(1, 1)]);
        assertEquals(Stone.WHITE, alternative.getData().stones[Board.getIndex(2, 2)]);
        for (var node : List.of(reviewed, alternative)) {
          if (!sameScoring) {
            assertFalse(node.getData().hasAnyAnalysisPayload());
            assertFalse(node.nodeInfo.analyzed);
          } else if (tree == published) {
            assertEquals(300, node.getData().getPlayouts());
            assertEquals(200, node.getData().getPlayouts2());
            assertTrue(node.nodeInfo.analyzed);
          }
        }
      }
      assertTrue(published.getData().isSameCoord(new int[] {2, 2}));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "RE[?]"})
  void uniteBrowserResponsePublishesFinishWithUnchangedSgf(String rootResult) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      var browser = (UnitePollingBrowser) unsafe().allocateInstance(UnitePollingBrowser.class);
      Lizzie.frame.browserFrame = browser;
      var game = new JSONObject().put("sgf", "(;SZ[5]" + rootResult + ";B[bb];W[cc]C[tip])")
          .put("status", 1).put("hands_count", 2);
      receiveUniteRecord(dialog, game);
      Lizzie.board.getHistory().toStart();
      game.put("status", 3).put("GameResult", "?");
      receiveUniteRecord(dialog, game);
      assertEquals(0, browser.stops);
      game.put("game_result", "W+R");
      receiveUniteRecord(dialog, game);
      var published = Lizzie.board.getHistory();
      receiveUniteRecord(dialog, game);
      receiveUniteRecord(dialog, game.put("status", 1).put("game_result", ""));

      assertEquals(1, browser.stops);
      assertSame(published, Lizzie.board.getHistory());
      assertEquals(0, published.getMoveNumber());
      assertEquals("W+R", published.getGameInfo().getResult());
      assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
      for (var history : List.of(published, Lizzie.board.getHistory())) {
        assertEquals("W+R", history.getGameInfo().getResult());
        assertTrue(history.getStart().getData().comment.isEmpty());
        assertEquals("W+R\ntip", history.getMainEnd().getData().comment);
      }
    }
  }

  @Test
  void oldLiveBoardPublishesNewSizeAndPollsUntilTheResultCanBeSaved() throws Exception {
    try (var fixture = RulesLayerTestHarness.open(19)) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_OLD_LIVE_BOARD);
      var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
      try {
        var poll = scheduler.schedule(() -> {}, 1, TimeUnit.DAYS);
        setField(dialog, "schedule", poll);
        var game = new JSONObject().put("sgf", "(;SZ[9]RE[?];B[bb]C[tip])").put("status", 3);
        var response = new JSONObject().put("result", game);
        javax.swing.SwingUtilities.invokeAndWait(() -> dialog.parseSgf(response.toString(), "", 0, false, true));
        assertEquals(9, Board.boardWidth);
        assertEquals(81, Lizzie.board.getData().stones.length);
        assertFalse(poll.isCancelled());
        game.put("game_result", "W+R");
        javax.swing.SwingUtilities.invokeAndWait(() -> dialog.parseSgf(response.toString(), "", 0, false, false));
        assertTrue(poll.isCancelled());
        assertTrue(SGFParser.loadFromStringforedit(SGFParser.saveToString(false)));
        assertEquals(9, Board.boardWidth);
        assertEquals("W+R", Lizzie.board.getHistory().getGameInfo().getResult());
        assertEquals("W+R\ntip", Lizzie.board.getHistory().getMainEnd().getData().comment);
      } finally {
        scheduler.shutdownNow();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "Void", "B+R"})
  void uniteAcceptsFinalSgfResultWithoutAnEnvelopeResult(String result) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      var browser = (UnitePollingBrowser) unsafe().allocateInstance(UnitePollingBrowser.class);
      Lizzie.frame.browserFrame = browser;
      receiveUniteRecord(dialog, new JSONObject().put("sgf", "(;SZ[5]RE[" + result + "];B[bb])")
          .put("status", 3).put("game_result", "?"));
      assertEquals(1, browser.stops);
      assertEquals(result, Lizzie.board.getHistory().getGameInfo().getResult());
    }
  }

  private static class UnitePollingBrowser extends BrowserFrame {
    int stops;
    long roomId;
    int sessionId;
    String status;

    private UnitePollingBrowser() throws Exception {
      super("", "", true);
    }

    @Override
    void installYikeUnitePoller(long roomId, int sessionId, int intervalMs) {
      this.roomId = roomId;
      this.sessionId = sessionId;
    }

    @Override
    public void stopYikeUnitePoller() {
      stops++;
    }

    @Override
    public void setSyncStatus(String text) {
      status = text;
    }
  }

  @Test
  void uniteRefreshRespectsDisabledKomiImportForSetupGames() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      Lizzie.config.readKomi = false;
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      setField(dialog, "firstTime", true);
      var game = new JSONObject().put("sgf", "(;SZ[5]AB[aa]KM[6.5];W[cc])");
      receiveUniteRecord(dialog, game);
      assertEquals(6.5, Lizzie.board.getHistory().getGameInfo().getKomi());
      receiveUniteRecord(dialog, game.put("sgf", "(;SZ[5]AB[aa]KM[2.5];W[cc];B[dd])").put("komi", 4.5));
      assertEquals(2, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
      assertEquals(6.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    }
  }

  @Test
  void finishedUniteRecordUpdatesTheLiveTipAndInvalidatesRedoWhileBrowsing() throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var board = Lizzie.board;
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_UNITE_ROOM);
      receiveUniteRecord(dialog, new JSONObject().put("sgf", "(;SZ[5]AB[aa];B[bb])"));
      board.editMove(new int[] {0, 0}, false, true);
      board.cleanedit();
      assertTrue(board.canRedoEdit());
      board.getHistory().toStart();
      var live = new JSONObject().put("sgf", "(;SZ[5]AB[aa];B[bb];W[cc]C[tip])")
          .put("status", 3).put("game_result", "W+R").put("black_name", "Black")
          .put("white_name", "White").put("komi", 6.5);
      String response = new JSONObject().put("result", live).toString();
      javax.swing.SwingUtilities.invokeAndWait(() -> dialog.parseSgf(response, "", 0, false, false));
      assertFalse(board.canRedoEdit());
      board.reedit();
      var published = board.getHistory();
      assertEquals(0, published.getMoveNumber());
      assertTrue(published.getData().comment.isEmpty());
      assertEquals("Black", published.getGameInfo().getPlayerBlack());
      assertEquals("White", published.getGameInfo().getPlayerWhite());
      assertEquals(6.5, published.getGameInfo().getKomi());
      assertEquals("W+R\ntip", published.getMainEnd().getData().comment);
      assertTrue(published.getMainEnd().getData().isSameCoord(new int[] {2, 2}));
    }
  }

  private static void publishYikeRecord(OnlineDialog dialog, String sgf) throws Exception {
    String payload = new JSONObject().put("result", new JSONObject().put("sgf", sgf)).toString();
    javax.swing.SwingUtilities.invokeAndWait(() -> dialog.parseSgf(payload, "", 0, false, false));
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  @ParameterizedTest
  @CsvSource({"true,New Zealand,false", "false,New Zealand,false", "true,japanese,true",
      "false,japanese,true"})
  void mergedOnlineRecordUsesAnalysisForItsDeclaredRules(
      boolean socketIo, String correctedRules, boolean compatible) throws Exception {
    try (var fixture = RulesLayerTestHarness.open()) {
      var dialog = dialogForYikeUrl("");
      setField(dialog, "type", YikeUrlInfo.TYPE_OLD_LIVE_ROOM);
      Lizzie.board.reopen(5, 5);
      String sgf = "(;SZ[5]RU[%s];B[aa]C[review]TR[cc];W[bb]%s)";
      receiveMergedRecord(dialog, socketIo, sgf.formatted("Japanese", ""));
      fixture.awaitMovelistRefresh();
      var tree = Lizzie.board.getHistory();
      var originalRules = tree.captureSessionRules();
      var first = tree.getStart().next().orElseThrow();
      for (var node : List.of(first, tree.getMainEnd())) {
        node.getData().setPlayoutsForce(300);
        node.getData().setPlayouts2(200);
        node.nodeInfo.analyzed = true;
      }
      receiveMergedRecord(dialog, socketIo,
          sgf.formatted(correctedRules, "LZ[Server 55 80]LZ2[Second 45 70]"));

      if (compatible) assertSame(originalRules, tree.captureSessionRules());
      assertEquals(KataGoRules.parse(correctedRules), tree.captureSessionRules().parsedRules());
      assertEquals(correctedRules, tree.getStart().getData().getProperty("RU"));
      first = tree.getStart().next().orElseThrow();
      assertEquals(compatible ? 300 : 0, first.getData().getPlayouts());
      assertEquals(compatible ? 200 : 0, first.getData().getPlayouts2());
      assertEquals(compatible, first.nodeInfo.analyzed);
      assertEquals("review", first.getData().comment);
      assertEquals("cc", first.getData().getProperty("TR"));
      assertEquals(compatible ? 300 : 80, tree.getMainEnd().getData().getPlayouts());
      assertEquals(compatible ? 200 : 70, tree.getMainEnd().getData().getPlayouts2());
    }
  }

  private static void receiveMergedRecord(OnlineDialog dialog, boolean socketIo, String sgf) throws Exception {
    if (socketIo) {
      invoke(dialog, "initData", JSONObject.class, new JSONObject().put("game_info",
          new JSONObject().put("boardSize", 5).put("sgf", sgf)));
    } else {
      publishYikeRecord(dialog, sgf);
    }
  }

  @Test
  void differentOrUnrecognizedRuleChangesInvalidateAnalysis() {
    try (BoardSizeScope ignored = BoardSizeScope.open()) {
      var existing = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      var incoming = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      append(existing.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 65, 240));
      var received = append(incoming.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 50, 0));
      incoming.getStart().getData().setProperty("RU", "Chinese");
      existing.getStart().getData().setProperty("RU", "Japanese");
      preserveYikeMainlineReview(existing, incoming);
      assertEquals(0, received.getData().getPlayouts());
      incoming.getStart().getData().setProperty("RU", "unknown A");
      existing.getStart().getData().setProperty("RU", "unknown B");
      preserveYikeMainlineReview(existing, incoming);
      assertEquals(0, received.getData().getPlayouts());
    }
  }

  @Test
  void yikeMainlinePreserveStopsAtChangedPrisonerCounts() {
    try (BoardSizeScope ignored = BoardSizeScope.open()) {
      var existing = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      var analyzed = append(existing.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 65, 240));
      var incoming = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      var corrected = append(incoming.getStart(), analyzed.getData().clone());
      corrected.getData().blackCaptures++;
      corrected.getData().setPlayoutsForce(0);
      preserveYikeMainlineReview(existing, incoming);
      assertEquals(0, corrected.getData().getPlayouts());
    }
  }

  @Test
  void yikeMainlinePreserveLeavesNewMovesMissingForBackgroundCompletion() {
    try (BoardSizeScope ignored = BoardSizeScope.open()) {
      BoardHistoryList existing = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      append(existing.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 61.0, 180));

      BoardHistoryList incoming = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardHistoryNode first =
          append(incoming.getStart(), moveData(0, 0, Stone.BLACK, false, 1, 50.0, 0));
      BoardHistoryNode second = append(first, moveData(1, 0, Stone.WHITE, true, 2, 50.0, 0));

      preserveYikeMainlineReview(existing, incoming);

      assertEquals(180, first.getData().getPlayouts());
      assertEquals(0, second.getData().getPlayouts());
      assertEquals(1, OnlineDialog.countMissingYikeCurveNodes(incoming));
    }
  }

  @Test
  void yikeCurveCompletionCountsOnlyMissingMainlineActionNodes() {
    try (BoardSizeScope ignored = BoardSizeScope.open()) {
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardHistoryNode root = history.getStart();
      BoardHistoryNode analyzed = append(root, moveData(0, 0, Stone.BLACK, false, 1, 58.0, 100));
      BoardData dummyPass =
          BoardData.pass(
              stonesWith(0, 0, Stone.BLACK),
              Stone.WHITE,
              true,
              new Zobrist(),
              2,
              moveList(0, 0, 1),
              0,
              0,
              50,
              0);
      dummyPass.dummy = true;
      BoardHistoryNode dummy = append(analyzed, dummyPass);
      append(dummy, moveData(1, 1, Stone.BLACK, false, 3, 50.0, 0));

      BoardHistoryNode branch = new BoardHistoryNode(moveData(2, 2, Stone.WHITE, true, 1, 50.0, 0));
      root.getVariations().add(branch);
      root.setPreviousForChild(branch);

      assertEquals(1, OnlineDialog.countMissingYikeCurveNodes(history));
      analyzed.getData().setPrimaryAnalysisProvenance(new featurecat.lizzie.analysis.AnalysisProvenance(
          "KataGo", "", "", "", "", "", null, null, null, "",
          featurecat.lizzie.analysis.AnalysisMoveRestrictions.fromCommand("kata-analyze 10 allow b D4 1")));
      assertEquals(2, OnlineDialog.countMissingYikeCurveNodes(history));
      assertTrue(analyzed.getData().hasDisplayablePrimaryAnalysis());
    }
  }

  private static BoardData moveData(
      int x,
      int y,
      Stone color,
      boolean blackToPlay,
      int moveNumber,
      double winrate,
      int playouts) {
    Stone[] stones = stonesWith(x, y, color);
    BoardData data =
        BoardData.move(
        stones,
        new int[] {x, y},
        color,
        blackToPlay,
        new Zobrist(),
        moveNumber,
        moveList(x, y, moveNumber),
        0,
        0,
        winrate,
        playouts);
    if (playouts > 0) {
      data.engineName = "saved-analysis";
      data.analysisHeaderSlots = 3;
    }
    return data;
  }

  private static BoardHistoryNode append(BoardHistoryNode parent, BoardData data) {
    return parent.add(new BoardHistoryNode(data));
  }

  private static Stone[] stonesWith(int x, int y, Stone color) {
    Stone[] stones = new Stone[BOARD_AREA];
    Arrays.fill(stones, Stone.EMPTY);
    stones[Board.getIndex(x, y)] = color;
    return stones;
  }

  private static int[] moveList(int x, int y, int moveNumber) {
    int[] moves = new int[BOARD_AREA];
    moves[Board.getIndex(x, y)] = moveNumber;
    return moves;
  }

  private static final class BoardSizeScope implements AutoCloseable {
    private final int previousWidth;
    private final int previousHeight;

    private BoardSizeScope(int previousWidth, int previousHeight) {
      this.previousWidth = previousWidth;
      this.previousHeight = previousHeight;
    }

    private static BoardSizeScope open() {
      BoardSizeScope scope = new BoardSizeScope(Board.boardWidth, Board.boardHeight);
      Board.boardWidth = BOARD_SIZE;
      Board.boardHeight = BOARD_SIZE;
      Zobrist.init();
      return scope;
    }

    @Override
    public void close() {
      Board.boardWidth = previousWidth;
      Board.boardHeight = previousHeight;
      Zobrist.init();
    }
  }

  @Test
  void publishesPendingGeometryReadyBeforeSyncReady() throws Exception {
    OnlineDialog dialog = dialogForYikeUrl("https://home.yikeweiqi.com/#/live/new-room/186538/0/0");

    invoke(dialog, "beginPendingYikeSession", String.class, currentUrl(dialog));
    invoke(
        dialog,
        "markYikeGeometryReady",
        new Class<?>[] {String.class, geometryClass()},
        new Object[] {"live-room:186538", newGeometry()});

    YikeSessionDiagnosticsSnapshot snapshot = currentYikeSnapshot();
    assertEquals("live-room:186538", snapshot.getPendingSessionKey());
    assertEquals("live-room:186538", snapshot.getEventSessionKey());
    assertTrue(snapshot.getEventTimeMillis() > 0L);
    assertEquals(Boolean.FALSE, snapshot.getPendingSyncReady());
    assertEquals(Boolean.TRUE, snapshot.getPendingGeometryReady());
    assertEquals("none", snapshot.getActiveSessionKey());
    assertEquals(Boolean.FALSE, snapshot.getPlacementGeometryAllowed());
    assertEquals("none", snapshot.getLastGeometryClearReason());
    assertEquals("none", snapshot.getLastYikeDebugEventSummary());
  }

  @Test
  void publishesPromotedActiveSessionAfterSyncAndGeometryReady() throws Exception {
    OnlineDialog dialog = dialogForYikeUrl("https://home.yikeweiqi.com/#/live/new-room/186538/0/0");

    invoke(dialog, "beginPendingYikeSession", String.class, currentUrl(dialog));
    invoke(
        dialog,
        "markYikeGeometryReady",
        new Class<?>[] {String.class, geometryClass()},
        new Object[] {"live-room:186538", newGeometry()});
    invoke(
        dialog,
        "markYikeSyncReady",
        new Class<?>[] {String.class, int.class},
        new Object[] {"live-room:186538", 19});

    YikeSessionDiagnosticsSnapshot snapshot = currentYikeSnapshot();
    assertEquals("live-room:186538", snapshot.getActiveSessionKey());
    assertEquals("live-room:186538", snapshot.getEventSessionKey());
    assertEquals(Boolean.TRUE, snapshot.getActiveSyncReady());
    assertEquals(Boolean.TRUE, snapshot.getActiveGeometryReady());
    assertEquals(19, snapshot.getActiveBoardSize());
    assertEquals("none", snapshot.getPendingSessionKey());
    assertEquals(Boolean.TRUE, snapshot.getPlacementGeometryAllowed());
    assertEquals("pending-promoted", snapshot.getLastSessionSwitchReason());
    assertEquals("none", snapshot.getLastYikeDebugEventSummary());
  }

  @Test
  void publishesClearedSessionAfterReset() throws Exception {
    OnlineDialog dialog = dialogForYikeUrl("https://home.yikeweiqi.com/#/live/new-room/186538/0/0");

    invoke(dialog, "beginPendingYikeSession", String.class, currentUrl(dialog));
    invoke(
        dialog,
        "markYikeGeometryReady",
        new Class<?>[] {String.class, geometryClass()},
        new Object[] {"live-room:186538", newGeometry()});
    invoke(
        dialog,
        "markYikeSyncReady",
        new Class<?>[] {String.class, int.class},
        new Object[] {"live-room:186538", 19});
    invoke(dialog, "resetYikeSessions");

    YikeSessionDiagnosticsSnapshot snapshot = currentYikeSnapshot();
    assertEquals("none", snapshot.getActiveSessionKey());
    assertEquals("live-room:186538", snapshot.getEventSessionKey());
    assertEquals(Boolean.FALSE, snapshot.getActiveGeometryReady());
    assertEquals("none", snapshot.getPendingSessionKey());
    assertEquals(Boolean.FALSE, snapshot.getEffectiveGeometryReady());
    assertEquals(Boolean.FALSE, snapshot.getPlacementGeometryAllowed());
    assertEquals("sessions-reset", snapshot.getLastGeometryClearReason());
    assertEquals("sessions-reset", snapshot.getLastSessionSwitchReason());
    assertEquals("none", snapshot.getLastYikeDebugEventSummary());
  }

  @Test
  void publishesClearedGeometryAfterInvalidateWithoutClearingActiveSession() throws Exception {
    OnlineDialog dialog = activeReadyDialog();

    invoke(dialog, "invalidateYikePlacementGeometry");

    YikeSessionDiagnosticsSnapshot snapshot = currentYikeSnapshot();
    assertEquals("live-room:186538", snapshot.getActiveSessionKey());
    assertEquals("live-room:186538", snapshot.getEventSessionKey());
    assertEquals(Boolean.TRUE, snapshot.getActiveSyncReady());
    assertEquals(Boolean.FALSE, snapshot.getActiveGeometryReady());
    assertEquals(Boolean.FALSE, snapshot.getEffectiveGeometryReady());
    assertEquals(Boolean.FALSE, snapshot.getPlacementGeometryAllowed());
    assertEquals("placement-geometry-invalidated", snapshot.getLastGeometryClearReason());
    assertEquals("pending-promoted", snapshot.getLastSessionSwitchReason());
    assertEquals("none", snapshot.getLastYikeDebugEventSummary());
  }

  private static OnlineDialog dialogForYikeUrl(String url) throws Exception {
    OnlineDialog dialog = (OnlineDialog) unsafe().allocateInstance(OnlineDialog.class);
    setField(dialog, "branchIds", new java.util.HashMap<>());
    JTextField txtUrl = new JTextField();
    txtUrl.setText(url);
    setField(dialog, "txtUrl", txtUrl);
    setField(dialog, "activeYikeSession", OnlineDialog.YikeSessionState.empty());
    setField(dialog, "pendingYikeSession", OnlineDialog.YikeSessionState.empty());
    setField(dialog, "boardSize", 19);
    setField(dialog, "hasResolvedYikeBoardSize", false);
    setField(dialog, "lastYikeGeometry", null);
    return dialog;
  }

  private static OnlineDialog activeReadyDialog() throws Exception {
    OnlineDialog dialog = dialogForYikeUrl("https://home.yikeweiqi.com/#/live/new-room/186538/0/0");
    invoke(dialog, "beginPendingYikeSession", String.class, currentUrl(dialog));
    invoke(
        dialog,
        "markYikeGeometryReady",
        new Class<?>[] {String.class, geometryClass()},
        new Object[] {"live-room:186538", newGeometry()});
    invoke(
        dialog,
        "markYikeSyncReady",
        new Class<?>[] {String.class, int.class},
        new Object[] {"live-room:186538", 19});
    return dialog;
  }

  private static String currentUrl(OnlineDialog dialog) throws Exception {
    JTextField txtUrl = (JTextField) getField(dialog, "txtUrl");
    return txtUrl.getText();
  }

  private static YikeSessionDiagnosticsSnapshot currentYikeSnapshot() {
    return SyncDiagnosticsRecorder.getDefault().snapshot().getYikeSnapshot();
  }

  private static Object newGeometry() throws Exception {
    Constructor<?> constructor =
        geometryClass()
            .getDeclaredConstructor(
                int.class,
                int.class,
                int.class,
                int.class,
                Double.class,
                Double.class,
                Double.class,
                Double.class,
                int.class,
                String.class,
                String.class);
    constructor.setAccessible(true);
    return constructor.newInstance(10, 20, 380, 380, 10.0, 20.0, 20.0, 20.0, 100, "#board", "test");
  }

  private static Class<?> geometryClass() throws Exception {
    return Class.forName("featurecat.lizzie.gui.OnlineDialog$YikeGeometrySnapshot");
  }

  private static void invoke(Object target, String methodName) throws Exception {
    Method method = target.getClass().getDeclaredMethod(methodName);
    method.setAccessible(true);
    method.invoke(target);
  }

  private static void invoke(Object target, String methodName, Class<?> argType, Object arg)
      throws Exception {
    invoke(target, methodName, new Class<?>[] {argType}, new Object[] {arg});
  }

  private static void invoke(Object target, String methodName, Class<?>[] argTypes, Object[] args)
      throws Exception {
    Method method = target.getClass().getDeclaredMethod(methodName, argTypes);
    method.setAccessible(true);
    method.invoke(target, args);
  }

  private static Object getField(Object target, String fieldName) throws Exception {
    Field field = target.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void setField(Object target, String fieldName, Object value) throws Exception {
    Field field = target.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Unsafe unsafe() throws Exception {
    Field field = Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (Unsafe) field.get(null);
  }
}
