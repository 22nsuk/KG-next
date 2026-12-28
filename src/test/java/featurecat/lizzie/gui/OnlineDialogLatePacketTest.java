package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.SyncDiagnosticsRecorder;
import featurecat.lizzie.enginegame.Acceptance;
import featurecat.lizzie.enginegame.EngineGameBatchSpecFactory;
import featurecat.lizzie.enginegame.EngineGameParsedStart;
import featurecat.lizzie.enginegame.EngineGamePlan;
import featurecat.lizzie.enginegame.EngineParticipantIdentity;
import featurecat.lizzie.enginegame.StartFailure;
import featurecat.lizzie.enginegame.StartObserver;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import io.socket.client.Ack;
import io.socket.client.Socket;
import io.socket.emitter.Emitter;
import java.io.IOException;
import java.awt.SecondaryLoop;
import java.awt.Toolkit;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import org.java_websocket.WebSocket;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshake;
import org.java_websocket.server.WebSocketServer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a room sends and is handled after the user left it, or while a game takes its board. The room
 * is opened and left the real way, and each packet goes to the listener that the dialog put on its
 * connection. Only the server is missing: the addresses are a closed port of this computer.
 */
@Isolated("Uses shared Lizzie state")
class OnlineDialogLatePacketTest {
  private static final String ROOM = "https://home.yikeweiqi.com/#/live/room/%d/1/%d";
  private static final String NEW_ROOM = "https://home.yikeweiqi.com/#/live/new-room/%d/0/0";
  private static final String USER_GAME = "(;SZ[5]KM[6.5]PB[user];B[aa];W[bb])";

  private RulesLayerTestHarness rules;
  private QuietDialog dialog;
  private final List<Socket> sockets = new ArrayList<>();
  private SubBoardRenderer previousSubBoard;
  private OnlineDialog previousDialog;
  private ResourceBundle previousResources;
  private boolean previousStopped;
  private boolean previousFromBrowser;

  @BeforeEach
  void prepare() throws Exception {
    previousSubBoard = LizzieFrame.subBoardRenderer;
    previousDialog = LizzieFrame.onlineDialog;
    previousResources = Lizzie.resourceBundle;
    previousStopped = OnlineDialog.isStoped;
    previousFromBrowser = OnlineDialog.fromBrowser;
    rules = RulesLayerTestHarness.open(5);
    Lizzie.resourceBundle = ResourceBundle.getBundle("l10n.DisplayStrings", Locale.ENGLISH);
    Lizzie.frame = RulesLayerTestHarness.allocate(QuietFrame.class);
    LizzieFrame.subBoardRenderer = RulesLayerTestHarness.allocate(SubBoardRenderer.class);
    dialog = RulesLayerTestHarness.allocate(QuietDialog.class);
    LizzieFrame.onlineDialog = dialog;
    set("resourceBundle", Lizzie.resourceBundle);
    set("txtUrl", new JTextField());
    set("lblError", new JLabel());
    set("txtRefreshTime", new JFormattedTextField(30));
    set("branchIds", new HashMap<>());
    set("activeYikeSession", OnlineDialog.YikeSessionState.empty());
    set("pendingYikeSession", OnlineDialog.YikeSessionState.empty());
    set("openedYikeRoom", "");
    set("c1", "http://127.0.0.1:1".getBytes(StandardCharsets.US_ASCII));
    for (String feed : List.of("b", "b2")) set(feed, "ws://127.0.0.1:1".getBytes(StandardCharsets.US_ASCII));
    set("b4", "localhost".getBytes(StandardCharsets.US_ASCII));
    set("yikeApiClient", new HeldAnswer());
  }

  @AfterEach
  void restore() throws Exception {
    try {
      onEdt(() -> {
        dialog.stopSync();
        return null;
      });
      sockets.forEach(Socket::close);
      drain();
    } finally {
      rules.close();
      LizzieFrame.subBoardRenderer = previousSubBoard;
      LizzieFrame.onlineDialog = previousDialog;
      Lizzie.resourceBundle = previousResources;
      OnlineDialog.isStoped = previousStopped;
      OnlineDialog.fromBrowser = previousFromBrowser;
      SyncDiagnosticsRecorder.clearDefaultForTests();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"init", "move", "comments", "update_game", "move_delete", "userinfo"})
  void aPacketAfterTheSyncStoppedChangesNothing(String event) throws Exception {
    Socket socket = open(1);
    deliver(socket, "init");
    openUserGameAfterStop();
    var before = state();

    deliver(socket, event);

    assertEquals(before, state());
    assertFalse(LizzieFrame.urlSgf);
  }

  @ParameterizedTest
  @ValueSource(strings = {"init", "move", "comments", "update_game", "move_delete", "userinfo"})
  void aPacketOfTheRoomBeforeIsDroppedAndTheNewRoomGoesOn(String event) throws Exception {
    Socket old = open(1);
    deliver(old, "init");
    openUserGameAfterStop();
    Socket current = open(2);
    deliver(current, "init", init(5, "(;SZ[5]KM[6.5];B[dd])"));
    // The komi that is chosen in this room is not for the server, and not for the packet of another.
    onEdt(() -> {
      Lizzie.board.getHistory().getGameInfo().setKomi(4.5);
      Lizzie.board.getHistory().getGameInfo().changeKomi();
      return null;
    });
    var before = state();

    deliver(old, event);

    assertEquals(before, state());
    deliver(current, "move", move(2, 4, 4));
    assertEquals(2, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    deliver(current, "init", init(5, "(;SZ[5]KM[6.5];B[dd];W[ee];B[cc])"));
    assertEquals(3, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    assertEquals(4.5, Lizzie.board.getHistory().getGameInfo().getKomi());
  }

  /** The comments of a room are the reply to a request, not an event of the socket. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aReplyAfterTheRoomWasLeftChangesNothing(boolean openAnother) throws Exception {
    Socket socket = open(1);
    var replies = new ArrayList<Object>();
    onEdt(() -> {
      call("sendData", new Class<?>[] {String.class, JSONObject.class, Ack.class},
          "comment/listen", new JSONObject(), (Ack) args -> replies.add(args[0]));
      return null;
    });
    Ack request = lastRequest(socket);
    var answer = new JSONObject().put("code", 0).put("data", new JSONArray());
    request.call(answer);
    drain();
    assertEquals(1, replies.size(), "a reply in the room it was asked in is used");

    openUserGameAfterStop();
    if (openAnother) open(2);
    request.call(answer);
    drain();

    assertEquals(1, replies.size());
  }

  /** What the event thread does is one step: a room is left before a packet or after it. */
  @Test
  void aPacketWaitsForTheStepThatLeavesTheRoom() throws Exception {
    Socket socket = open(1);
    deliver(socket, "init");
    BoardHistoryList followed = Lizzie.board.getHistory();
    String record = sgf();

    var before = onEdt(() -> {
      var receiver = new Thread(() -> listeners(socket, "init", init(9, "(;SZ[9])")));
      receiver.start();
      receiver.join(TimeUnit.SECONDS.toMillis(10));
      assertFalse(receiver.isAlive(), "the socket does not wait for the event thread");
      assertSame(followed, Lizzie.board.getHistory());
      assertEquals(record, sgf());
      dialog.stopSync();
      Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
      return state();
    });
    drain();

    assertEquals(before, state());
  }

  @Test
  void everyPacketOfTheRoomThatIsFollowedIsUsed() throws Exception {
    Socket socket = open(1);

    deliver(socket, "init", init(9, "(;SZ[9];B[aa])"));
    assertEquals(9, Board.boardWidth);
    deliver(socket, "move", move(2, 3, 3));
    var tip = Lizzie.board.getHistory().getMainEnd().getData();
    assertTrue(tip.isSameCoord(new int[] {3, 3}));
    deliver(socket, "comments", comment(2, "good move"));
    assertTrue(sgf().contains("good move"));
    // Socket.IO connects the same socket again and the room sends its record again.
    deliver(socket, "init", init(9, "(;SZ[9];B[aa];W[dd];B[ee])"));
    assertEquals(3, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    deliver(socket, "update_game", finish());
    assertEquals("B+R", Lizzie.board.getHistory().getGameInfo().getResult());
  }

  /** A takeback opens the same room again, on another socket. */
  @Test
  void aTakebackFollowsTheRoomOnItsNewSocket() throws Exception {
    Socket old = open(1);
    deliver(old, "init", init(5, "(;SZ[5];B[aa];W[bb])"));
    deliver(old, "move_delete");
    Socket current = openedAfter(old);
    deliver(current, "init", init(5, "(;SZ[5];B[aa])"));
    assertEquals(1, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    var before = state();

    deliver(old, "move", move(3, 2, 2));
    assertEquals(before, state());

    deliver(current, "move", move(2, 4, 4));
    assertNotEquals(before, state());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aBinaryPacketAfterTheRoomWasLeftChangesNothing(boolean openAnother) throws Exception {
    WebSocketClient old = openBinary(1);
    receive(old, binarySize(9));
    assertEquals(9, Board.boardWidth);
    openUserGameAfterStop();
    if (openAnother) {
      deliver(open(2), "init", init(5, "(;SZ[5]KM[6.5];B[dd])"));
    }
    var before = state();

    receive(old, binarySize(9));

    assertEquals(before, state());
  }

  @Test
  void aBinaryPacketOfTheRoomBeforeIsDroppedAndTheNewBinaryRoomGoesOn() throws Exception {
    WebSocketClient old = openBinary(1);
    receive(old, binarySize(9));
    openUserGameAfterStop();
    WebSocketClient current = openBinary(2);
    receive(current, binarySize(5));
    receive(current, binaryMove(1, 3, 3));
    var before = state();

    receive(old, binarySize(9));
    receive(old, binaryMove(2, 1, 1));

    assertEquals(before, state());
    receive(current, binaryMove(2, 4, 4));
    var tip = Lizzie.board.getHistory().getMainEnd().getData();
    assertEquals(2, tip.moveNumber);
    assertTrue(tip.isSameCoord(new int[] {4, 4}));
  }

  @Test
  void aBinaryPacketWaitsForTheStepThatLeavesTheRoom() throws Exception {
    WebSocketClient feed = openBinary(1);
    receive(feed, binarySize(5));
    receive(feed, binaryMove(1, 3, 3));
    String record = sgf();

    var before = onEdt(() -> {
      var receiver = new Thread(() -> feed.onMessage(binarySize(9)));
      receiver.start();
      receiver.join(TimeUnit.SECONDS.toMillis(10));
      assertFalse(receiver.isAlive(), "the feed does not wait for the event thread");
      assertEquals(record, sgf());
      dialog.stopSync();
      Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
      return state();
    });
    drain();

    assertEquals(before, state());
  }

  /** The library that reads the feed keeps going after a packet that cannot be read. */
  @Test
  void theBinaryRoomGoesOnAfterAPacketThatEndsEarly() throws Exception {
    WebSocketClient feed = openBinary(1);
    receive(feed, binarySize(5));
    var failures = new ArrayList<Throwable>();
    var previous = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> failures.add(failure));
    try {
      try {
        receive(feed, ByteBuffer.wrap(new byte[] {0, 0, 0x5b, 0x76, 0}));
      } catch (java.nio.BufferUnderflowException caughtByTheLibrary) {
      }
      receive(feed, binaryMove(1, 3, 3));
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous);
    }

    assertEquals(List.of(), failures);
    assertEquals(1, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stoppingClosesTheBinaryFeed(boolean openBeforeStop) throws Exception {
    openBinary(1);
    var feed = new OpenFeed();
    field("client").set(null, feed);

    onEdt(() -> {
      dialog.stopSync();
      return null;
    });

    assertTrue(feed.closed);
    if (openBeforeStop) open(2);
    assertNull(field("client").get(null));
  }

  @Test
  void theBinaryFeedIsAskedAndUsedAndThenClosed() throws Exception {
    var server = FeedServer.started();
    try {
      set("b", ("ws://127.0.0.1:" + server.getPort()).getBytes(StandardCharsets.US_ASCII));
      openBinary(1);
      assertEquals(90, server.asked.poll(10, TimeUnit.SECONDS));

      server.broadcast(binarySize(5));
      server.broadcast(binaryMove(1, 3, 3));

      awaitMove(1);
      onEdt(() -> {
        dialog.stopSync();
        return null;
      });
      assertTrue(server.left.await(10, TimeUnit.SECONDS), "the feed stayed open");
    } finally {
      server.stop(1000);
    }
  }

  /** Closing does nothing to a feed that is still connecting, so it has to close when it opens. */
  @Test
  void aBinaryFeedThatOpensAfterTheRoomWasLeftIsClosed() throws Exception {
    var server = FeedServer.started();
    try {
      set("b", ("ws://127.0.0.1:" + server.getPort()).getBytes(StandardCharsets.US_ASCII));
      onEdt(() -> {
        dialog.applyChangeWeb("http://127.0.0.1:1/?gameid=1&createtime=1");
        assertTrue(server.entered.await(10, TimeUnit.SECONDS));
        // The feed is open here, but the dialog has not been told yet.
        var opened = field("client").get(null);
        field("client").set(null, null);
        dialog.stopSync();
        assertNotNull(opened);
        return null;
      });

      assertTrue(server.left.await(10, TimeUnit.SECONDS), "the feed stayed open");
      assertNull(server.asked.poll());
    } finally {
      server.stop(1000);
    }
  }

  @Test
  void aPeriodicRequestWaitsForTheStepThatLeavesTheRoom() throws Exception {
    WebSocketClient feed = openRefusedBinary();
    set("refreshTime", 1);
    receive(feed, binaryAnswer());
    assertNotNull(get("schedule"));

    var before = onEdt(() -> {
      awaitPeriodicRequests(1);
      assertSame(feed, field("client").get(null), "the board is cleared to open the feed again");
      dialog.stopSync();
      dialog.applyChangeWeb("http://127.0.0.1:1/?gameid=2&createtime=1");
      Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
      return List.of(state(), field("client").get(null));
    });
    drain();

    assertEquals(before, List.of(state(), field("client").get(null)));
  }

  @Test
  void aClosedFeedIsOpenedAgainOnceWhenTheEventThreadIsBehind() throws Exception {
    WebSocketClient feed = openRefusedBinary();
    set("refreshTime", 1);
    receive(feed, binaryAnswer());

    var feeds = new ArrayList<Object>();
    onEdt(() -> {
      for (int request = 0; request < 2; request++) {
        awaitPeriodicRequests(1);
        SwingUtilities.invokeLater(() -> {
          try {
            feeds.add(field("client").get(null));
          } catch (Exception failure) {
            feeds.add(failure);
          }
        });
      }
      return null;
    });
    drain();

    assertNotSame(feed, feeds.get(0));
    assertSame(feeds.get(0), feeds.get(1));
  }

  @Test
  void aBinaryRoomComesBackAfterTheServerWasGone() throws Exception {
    var server = FeedServer.started();
    int port = server.getPort();
    try {
      set("b", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
      WebSocketClient first = openBinary(1);
      assertEquals(90, server.asked.poll(10, TimeUnit.SECONDS));
      set("refreshTime", 1);
      server.broadcast(binaryAnswer());
      server.broadcast(binarySize(5));
      server.broadcast(binaryMove(1, 3, 3));
      awaitMove(1);
      String record = sgf();

      server.stop(1000);
      awaitRefused(first);
      String recordWithoutServer = sgf();
      server = FeedServer.started(port);

      assertEquals(90, server.asked.poll(20, TimeUnit.SECONDS), "the room was not opened again");
      assertEquals(record, recordWithoutServer);
      assertEquals(0, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
      server.broadcast(binaryAnswer());
      server.broadcast(binarySize(5));
      server.broadcast(binaryMove(1, 3, 3));
      server.broadcast(binaryMove(2, 1, 1));
      awaitMove(2);
      assertEquals(54, server.asked.poll(10, TimeUnit.SECONDS), "the room is not asked periodically");
    } finally {
      server.stop(1000);
    }
  }

  /** Nobody told the user that the room may come back, and opening it clears the board. */
  @ParameterizedTest
  @ValueSource(strings = {"move", "comment", "move before the next request",
      "move while the first connection is made"})
  void aBinaryRoomDoesNotComeBackOverWhatTheUserAddedMeanwhile(String added) throws Exception {
    boolean neverOpened = added.endsWith("made");
    var server = FeedServer.started();
    int port = server.getPort();
    try {
      set("b", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      if (neverOpened) {
        server.stop(1000);
        onEdt(() -> {
          dialog.applyChangeWeb("http://127.0.0.1:1/?gameid=1&createtime=1");
          addAsUser(added);
          return null;
        });
        awaitRefused(null);
      } else if (added.endsWith("request")) {
        set("txtRefreshTime", new JFormattedTextField(3));
        followOneMove(server);
        var feed = (WebSocketClient) field("client").get(null);
        server.stop(1000);
        awaitClosed(feed);
        drain();
        onEdt(() -> {
          addAsUser(added);
          return null;
        });
      } else {
        followOneMoveUntilTheServerIsGone(server);
        onEdt(() -> {
          addAsUser(added);
          return null;
        });
      }
      String record = sgf();
      server = FeedServer.started(port);

      assertTrue(server.left.await(20, TimeUnit.SECONDS), "the room is still open");
      await(() -> !LizzieFrame.urlSgf);
      assertEquals(record, sgf());
      assertNull(server.asked.poll());
      assertNull(field("client").get(null));
    } finally {
      server.stop(1000);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"look back", "analysis"})
  void aBinaryRoomComesBackWhenTheRecordIsTheSame(String meanwhile) throws Exception {
    var server = FeedServer.started();
    int port = server.getPort();
    try {
      set("b", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      followOneMoveUntilTheServerIsGone(server);
      onEdt(() -> {
        var record = Lizzie.board.getHistory();
        if (meanwhile.equals("analysis")) record.getMainEnd().getData().invalidatePrimaryAnalysis();
        else record.setHead(record.getCurrentHistoryNode() == record.getStart()
            ? record.getMainEnd() : record.getStart());
        return null;
      });
      server = FeedServer.started(port);

      assertEquals(90, server.asked.poll(20, TimeUnit.SECONDS), "the room was not opened again");
      assertTrue(LizzieFrame.urlSgf);
    } finally {
      server.stop(1000);
    }
  }

  /** The variation is older than the gap, so the room replaces it as it always did. */
  @Test
  void aSecondGapComparesWithTheRecordOfTheRoomAgain() throws Exception {
    var server = FeedServer.started();
    int port = server.getPort();
    try {
      set("b", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      followOneMoveUntilTheServerIsGone(server);
      for (int gap = 0; gap < 2; gap++) {
        server = FeedServer.started(port);
        assertEquals(90, server.asked.poll(20, TimeUnit.SECONDS), "the room was not opened again");
        if (gap == 1) break;
        server.broadcast(binaryAnswer());
        server.broadcast(binarySize(5));
        server.broadcast(binaryMove(1, 3, 3));
        awaitMove(1);
        onEdt(() -> {
          addAsUser("move");
          return null;
        });
        stopAndAwaitRefusal(server);
      }
    } finally {
      server.stop(1000);
    }
  }

  /** The event thread is behind, and the periodic request replaces the feed before its last move. */
  @Test
  void aLateMoveOfTheClosedFeedIsNotTakenForOneOfTheUser() throws Exception {
    var server = FeedServer.started();
    int port = server.getPort();
    try {
      set("b", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      followOneMove(server);
      var feed = (WebSocketClient) field("client").get(null);
      var gone = server;
      onEdt(() -> {
        awaitPeriodicRequests(1);
        feed.onMessage(binaryMove(2, 1, 1));
        gone.stop(1000);
        awaitClosed(feed);
        return null;
      });
      awaitRefused(feed);
      server = FeedServer.started(port);

      assertEquals(90, server.asked.poll(20, TimeUnit.SECONDS), "the room was not opened again");
      assertTrue(LizzieFrame.urlSgf);
    } finally {
      server.stop(1000);
    }
  }

  private void followOneMoveUntilTheServerIsGone(FeedServer server) throws Exception {
    followOneMove(server);
    stopAndAwaitRefusal(server);
  }

  private void followOneMove(FeedServer server) throws Exception {
    openBinary(1);
    assertEquals(90, server.asked.poll(10, TimeUnit.SECONDS));
    server.broadcast(binaryAnswer());
    server.broadcast(binarySize(5));
    server.broadcast(binaryMove(1, 3, 3));
    awaitMove(1);
  }

  private void stopAndAwaitRefusal(FeedServer server) throws Exception {
    var feed = (WebSocketClient) field("client").get(null);
    server.stop(1000);
    awaitRefused(feed);
  }

  private static void addAsUser(String added) {
    var record = Lizzie.board.getHistory();
    if (added.equals("comment")) record.getMainEnd().getData().comment = "written by the user";
    else {
      record.setHead(record.getMainEnd());
      record.place(4, 4, record.isBlacksTurn() ? Stone.BLACK : Stone.WHITE);
    }
  }

  @Test
  void aBinaryRoomIsOpenedWhenItsServerComesLater() throws Exception {
    var server = FeedServer.started();
    int port = server.getPort();
    server.stop(1000);
    set("b", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
    set("txtRefreshTime", new JFormattedTextField(1));
    openBinary(1);
    awaitRefused(null);
    var next = (java.util.concurrent.Delayed) get("schedule");
    long wait = next == null ? 0 : next.getDelay(TimeUnit.SECONDS);
    server = FeedServer.started(port);
    try {
      assertEquals(90, server.asked.poll(20, TimeUnit.SECONDS), "the room was not opened again");
      assertTrue(wait >= 3, "a server that is away is asked every second");
    } finally {
      server.stop(1000);
    }
  }

  @Test
  void aBinaryRoomIsOpenedAgainWhenItsFirstRequestIsLost() throws Exception {
    var server = FeedServer.started();
    try {
      set("b", ("ws://127.0.0.1:" + server.getPort()).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      onEdt(() -> {
        dialog.applyChangeWeb("http://127.0.0.1:1/?gameid=1&createtime=1");
        assertTrue(server.entered.await(10, TimeUnit.SECONDS));
        server.getConnections().forEach(WebSocket::close);
        awaitClosed((WebSocketClient) field("client").get(null));
        assertNull(server.asked.poll());
        return null;
      });

      assertEquals(90, server.asked.poll(20, TimeUnit.SECONDS), "the room was not opened again");
    } finally {
      server.stop(1000);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"left", "left for a room of another kind", "over", "opened again"})
  void aClosedFeedIsNotOpenedAgainWhenTheRoomIs(String state) throws Exception {
    WebSocketClient feed = openRefusedBinary();
    onEdt(() -> {
      feed.onClose(1006, "", true);
      switch (state) {
        case "left" -> dialog.stopSync();
        case "left for a room of another kind" -> dialog.applyChangeWeb(ROOM.formatted(2, 2));
        case "over" -> set("done", true);
        default -> field("client").set(null, new OpenFeed());
      }
      return null;
    });
    drain();

    assertNull(get("schedule"));
  }

  private static void awaitMove(int number) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (Lizzie.board.getHistory().getMainEnd().getData().moveNumber != number) {
      assertTrue(System.nanoTime() < deadline, "the move was not used");
      Thread.sleep(5);
    }
  }

  /** Waits until the feed that was opened after this one could not connect. */
  private static void awaitRefused(WebSocketClient before) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      var feed = (WebSocketClient) onEdt(() -> field("client").get(null));
      if (feed != before) {
        awaitClosed(feed);
        drain();
        return;
      }
      assertTrue(System.nanoTime() < deadline, "the feed was not opened again");
      Thread.sleep(5);
    }
  }

  /**
   * Waits until the clock of the room has run this many times more. Also works on the event thread,
   * where the requests then wait behind the step in progress.
   */
  private void awaitPeriodicRequests(int number) throws Exception {
    var clock = (ScheduledFuture<?>) get("schedule");
    long period = TimeUnit.SECONDS.toNanos((int) get("refreshTime"));
    long deadline = System.nanoTime() + number * period + TimeUnit.SECONDS.toNanos(10);
    // The clock moves on by one period after it ran, and half of one is enough to see that. The two
    // times are read in the order in which a pause between them only makes this wait longer.
    long last = clock.getDelay(TimeUnit.NANOSECONDS) + System.nanoTime() + number * period - period / 2;
    while (System.nanoTime() + clock.getDelay(TimeUnit.NANOSECONDS) - last < 0) {
      assertTrue(System.nanoTime() < deadline, "the room is not asked periodically");
      Thread.sleep(5);
    }
  }

  private static void awaitClosed(WebSocketClient feed) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!feed.isClosed()) {
      assertTrue(System.nanoTime() < deadline, "the feed did not close");
      Thread.sleep(5);
    }
  }

  /** The page is not asked by a sync, so its room, not the sync, decides where its board belongs. */
  @Test
  void thePageGeometryWaitsForTheStepInProgress() throws Exception {
    String page = "https://home.yikeweiqi.com/#/live/new-room/1/0/0";
    String probe = new JSONObject().put("tag", "probe").put("href", page)
        .put("viewport", new JSONObject().put("width", 1200).put("height", 900))
        .put("candidates", new JSONArray().put(new JSONObject().put("node", "canvas")
            .put("reason", "canvas").put("score", 100).put("rect", new JSONObject()
                .put("left", 100).put("top", 100).put("width", 700).put("height", 700))))
        .toString();
    Object before = get("pendingYikeSession");

    onEdt(() -> {
      var worker = new Thread(() -> dialog.handleYikeGeometryProbe(probe));
      worker.start();
      worker.join(TimeUnit.SECONDS.toMillis(10));
      assertSame(before, get("pendingYikeSession"));
      return null;
    });
    drain();

    assertNotSame(before, get("pendingYikeSession"));
  }

  /** The first answer of these rooms tells which feed to open, and opening it clears the board. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theFirstAnswerOfARoomIsUsedOnlyWhileTheRoomIsFollowed(boolean leave) throws Exception {
    var release = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    var answered = new CountDownLatch(1);
    server.createContext("/", exchange -> {
      try {
        release.await();
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      }
      byte[] body = "jQuery1({\"ShowType\":7,\"ShowID\":1,\"CreateTime\":1})".getBytes(StandardCharsets.US_ASCII);
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
      answered.countDown();
    });
    server.start();
    try {
      onEdt(() -> {
        dialog.applyChangeWeb("http://127.0.0.1:1/?gametag=1&uin=2");
        set("ajaxUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/");
        dialog.req0();
        return null;
      });
      assertEquals(4, get("type"));
      if (leave) {
        openUserGameAfterStop();
        onEdt(() -> {
          dialog.applyChangeWeb("http://127.0.0.1:1/?gametag=3&uin=4");
          return null;
        });
      }
      onEdt(() -> {
        Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
        return null;
      });
      Object feed = field("client").get(null);
      var before = state();
      Object rooms = get("queryMap").toString();

      release.countDown();
      assertTrue(answered.await(10, TimeUnit.SECONDS));
      awaitFirstRequest();

      if (leave) {
        assertEquals(before, state());
        assertEquals(rooms, get("queryMap").toString());
        assertSame(feed, field("client").get(null));
      } else {
        assertNotEquals(before, state());
        assertNotSame(feed, field("client").get(null));
      }
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  /** Without the first answer the dialog does not know which feed to open. */
  @ParameterizedTest
  @ValueSource(strings = {"no server", "server error", "answer that cannot be read"})
  void theFirstRequestOfARoomIsSentAgainAfterItFailed(String failure) throws Exception {
    var asked = new LinkedBlockingQueue<Integer>();
    var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    var server = firstAnswerServer(address, asked, failure);
    address = server.getAddress();
    if (failure.equals("no server")) server.stop(0);
    try {
      set("txtRefreshTime", new JFormattedTextField(1));
      openTagged(address.getPort());
      long failed = System.nanoTime();
      if (failure.equals("no server")) {
        await(() -> get("schedule") != null);
        server = firstAnswerServer(address, asked, failure);
      } else {
        assertEquals(1, asked.poll(10, TimeUnit.SECONDS));
      }
      onEdt(() -> {
        Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
        return null;
      });
      assertNull(field("client").get(null));

      assertNotNull(asked.poll(15, TimeUnit.SECONDS), "the room was not asked again");
      long wait = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - failed);
      await(() -> field("client").get(null) != null);
      assertTrue(wait >= 3, "a server that is away is asked every second");
      assertEquals("[7]", ((java.util.Map<?, ?>) get("queryMap")).get("showtype").toString());
    } finally {
      server.stop(0);
    }
  }

  /** The second request opens the room, and opening it clears the board. */
  @ParameterizedTest
  @ValueSource(strings = {"nothing", "move", "comment", "move before the first answer"})
  void aRoomIsNotOpenedLaterOverWhatTheUserAddedMeanwhile(String added) throws Exception {
    var asked = new LinkedBlockingQueue<Integer>();
    var server = firstAnswerServer(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), asked, "server error");
    var room = FeedServer.started();
    try {
      set("b2", ("ws://127.0.0.1:" + room.getPort()).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      set("b4", ("@127.0.0.1:" + server.getAddress().getPort()).getBytes(StandardCharsets.US_ASCII));
      onEdt(() -> {
        dialog.applyChangeWeb("http://127.0.0.1:1/?gametag=1&uin=2");
        if (added.endsWith("answer")) addAsUser(added);
        return null;
      });
      assertEquals(1, asked.poll(10, TimeUnit.SECONDS));
      await(() -> get("schedule") != null);
      onEdt(() -> {
        if (added.equals("move") || added.equals("comment")) addAsUser(added);
        return null;
      });
      String record = sgf();

      if (added.equals("nothing")) {
        assertEquals(90, room.asked.poll(20, TimeUnit.SECONDS), "the room was not opened");
        assertTrue(LizzieFrame.urlSgf);
        return;
      }
      assertTrue(room.left.await(20, TimeUnit.SECONDS), "the room is open");
      await(() -> !LizzieFrame.urlSgf);
      assertEquals(record, sgf());
      assertNull(room.asked.poll());
    } finally {
      server.stop(0);
      room.stop(1000);
    }
  }

  /** Another room can be opened without leaving the one before. Both clear the board themselves. */
  @Test
  void aRoomIsOpenedLaterWhateverTheRoomBeforeHadOnTheBoard() throws Exception {
    var asked = new LinkedBlockingQueue<Integer>();
    var server = firstAnswerServer(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), asked, "server error");
    var room = FeedServer.started();
    try {
      openBinary(1);
      awaitRefused(null);
      set("b2", ("ws://127.0.0.1:" + room.getPort()).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      openTagged(server.getAddress().getPort());

      assertEquals(90, room.asked.poll(20, TimeUnit.SECONDS), "the room was not opened");
      assertTrue(LizzieFrame.urlSgf);
    } finally {
      server.stop(0);
      room.stop(1000);
    }
  }

  /** The first answer clears the board, and the record from then on counts. */
  @Test
  void aRoomIsOpenedWhenItsFeedComesLaterThanItsFirstAnswer() throws Exception {
    var room = FeedServer.started();
    int port = room.getPort();
    room.stop(1000);
    var server = firstAnswerServer(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), new LinkedBlockingQueue<>(), "no server");
    try {
      set("b2", ("ws://127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
      set("txtRefreshTime", new JFormattedTextField(1));
      openTagged(server.getAddress().getPort());
      awaitRefused(null);
      room = FeedServer.started(port);

      assertEquals(90, room.asked.poll(20, TimeUnit.SECONDS), "the room was not opened");
      assertTrue(LizzieFrame.urlSgf);
    } finally {
      server.stop(0);
      room.stop(1000);
    }
  }

  @Test
  void theFirstRequestOfARoomIsNotSentAgainAfterTheRoomWasLeft() throws Exception {
    openTagged(1);
    await(() -> get("schedule") != null);
    var next = (ScheduledFuture<?>) get("schedule");

    onEdt(() -> {
      dialog.stopSync();
      return null;
    });

    assertTrue(next.isCancelled());
  }

  /** Another room is open, so the clock for its requests is running and must not be taken over. */
  @Test
  void aFirstRequestThatFailsAfterTheRoomWasLeftIsNotSentAgain() throws Exception {
    var release = new CountDownLatch(1);
    var asked = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      asked.countDown();
      try {
        release.await();
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(503, -1);
      exchange.close();
    });
    server.start();
    try {
      openTagged(server.getAddress().getPort());
      assertTrue(asked.await(10, TimeUnit.SECONDS));
      onEdt(() -> {
        dialog.stopSync();
        return null;
      });
      open(2);
      Object schedule = get("schedule");

      release.countDown();
      awaitFirstRequest();

      assertSame(schedule, get("schedule"));
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  /** The user is told about it. Asking again would only tell it again. */
  @Test
  void theFirstRequestOfARoomIsNotSentAgainWithAWrongProxySetting() throws Exception {
    var config = Lizzie.config.uiConfig;
    Lizzie.config.uiConfig = new JSONObject().put("network-proxy-mode", "wrong");
    try {
      openTagged(1);
      awaitFirstRequest();

      assertNull(get("schedule"));
    } finally {
      Lizzie.config.uiConfig = config;
      onEdt(() -> {
        for (var window : java.awt.Window.getWindows()) {
          if (window instanceof javax.swing.JDialog warning && "网络代理设置".equals(warning.getTitle())) {
            warning.dispose();
          }
        }
        return null;
      });
    }
  }

  /** In this character set the last byte of a name can be a backslash, which would hide the quote. */
  @Test
  void theFirstAnswerOfARoomIsReadInTheCharacterSetOfTheServer() throws Exception {
    byte[] body = "jQuery1({\"Name\":\"\u4e57\",\"ShowType\":7,\"ShowID\":1,\"CreateTime\":1})".getBytes("GBK");
    assertTrue(new String(body, StandardCharsets.ISO_8859_1).contains("\\\""));
    var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      exchange.getResponseHeaders().set("Content-Type", "text/javascript; charset=GBK");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    try {
      openTagged(server.getAddress().getPort());
      await(() -> field("client").get(null) != null);
    } finally {
      server.stop(0);
    }
  }

  /** Fails the first request, unless there was no server for it, and then tells which feed to open. */
  private static HttpServer firstAnswerServer(
      InetSocketAddress address, BlockingQueue<Integer> asked, String failure) throws Exception {
    var server = HttpServer.create(address, 0);
    var requests = new AtomicInteger();
    server.createContext("/", exchange -> {
      int request = requests.incrementAndGet();
      boolean fails = request == 1 && !failure.equals("no server");
      byte[] body = (fails ? "jQuery1({\"ShowType\")" : "jQuery1({\"ShowType\":7,\"ShowID\":1,\"CreateTime\":1})")
          .getBytes(StandardCharsets.US_ASCII);
      exchange.sendResponseHeaders(fails && failure.equals("server error") ? 503 : 200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
      asked.add(request);
    });
    server.start();
    return server;
  }

  private void openTagged(int port) throws Exception {
    // The address is "http://wshall." and this. What stands before the @ is not the host.
    set("b4", ("@127.0.0.1:" + port).getBytes(StandardCharsets.US_ASCII));
    onEdt(() -> {
      dialog.applyChangeWeb("http://127.0.0.1:1/?gametag=1&uin=2");
      assertEquals(4, get("type"));
      return null;
    });
  }

  /** A finished room stops asking. Its answer must not stop the room that was opened meanwhile. */
  @Test
  void theLastAnswerOfARoomDoesNotStopTheNextRoom() throws Exception {
    var answers = (HeldAnswer) get("yikeApiClient");
    onEdt(() -> {
      dialog.applyChangeWeb(NEW_ROOM.formatted(1));
      return null;
    });
    assertEquals(YikeUrlInfo.TYPE_NEW_LIVE_ROOM, get("type"));
    // Long enough to read that the next room is opened after the answer was checked first.
    answers.next.add(new JSONObject().put("status", 0).put("result", new JSONObject()
        .put("status", 4).put("sgf", "(;SZ[5];B[aa])").put("padding", "x".repeat(60_000_000))).toString());
    awaitFrame("featurecat.lizzie.gui.YikeApiClient", "parseLiveDetail");
    onEdt(() -> {
      dialog.applyChangeWeb(NEW_ROOM.formatted(2));
      return null;
    });
    awaitReader("featurecat.lizzie.gui.YikeApiClient", "parseLiveDetail");
    // The old answer is done once the thread that read it takes the next request.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (answers.asked.get() < 2) {
      assertTrue(System.nanoTime() < deadline, "the next room asked nothing");
      Thread.sleep(5);
    }
    drain();

    assertFalse(((ScheduledFuture<?>) get("schedule")).isCancelled());
  }

  @Test
  void theLastAnswerOfARoomStopsAskingForIt() throws Exception {
    var answers = (HeldAnswer) get("yikeApiClient");
    answers.next.add(new JSONObject().put("status", 0).put("result", new JSONObject()
        .put("status", 4).put("sgf", "(;SZ[5];B[aa];W[bb])")).toString());
    onEdt(() -> {
      dialog.applyChangeWeb(NEW_ROOM.formatted(1));
      return null;
    });
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (Lizzie.board.getHistory().getMainEnd().getData().moveNumber != 2) {
      assertTrue(System.nanoTime() < deadline, "the record was not used");
      Thread.sleep(5);
    }
    drain();
    assertTrue(((ScheduledFuture<?>) get("schedule")).isCancelled());
  }

  private WebSocketClient openBinary(int room) throws Exception {
    onEdt(() -> {
      dialog.applyChangeWeb("http://127.0.0.1:1/?gameid=" + room + "&createtime=1");
      return null;
    });
    assertEquals(3, get("type"));
    var feed = (WebSocketClient) field("client").get(null);
    assertNotNull(feed);
    return feed;
  }

  /** The next connection that follows from the refused one is cancelled. */
  private WebSocketClient openRefusedBinary() throws Exception {
    WebSocketClient feed = openBinary(1);
    awaitRefused(null);
    onEdt(() -> {
      var next = (java.util.concurrent.Future<?>) get("schedule");
      if (next != null) next.cancel(false);
      set("schedule", null);
      return null;
    });
    return feed;
  }

  private static void receive(WebSocketClient feed, ByteBuffer packet) throws Exception {
    feed.onMessage(packet);
    drain();
  }

  private static ByteBuffer binarySize(int size) {
    // Field 6 of the message holds the settings of the game, and field 16 of those the size.
    return binary(20032, 0x32, 3, 0x80, 0x01, size);
  }

  /** The answer to the first request, without fragments. After it the room is asked periodically. */
  private static ByteBuffer binaryAnswer() {
    return ByteBuffer.allocate(69).putShort((short) 0).putShort((short) 23406).rewind();
  }

  private static ByteBuffer binaryMove(int number, int x, int y) {
    boolean white = number % 2 == 0;
    int point = (white ? 2048 : 1024) + y * 32 + x;
    return binary(7005, 0x20, point & 127 | 128, point >> 7, 0x30, white ? 1 : 0, 0x40, number);
  }

  /** One message with one fragment, in the layout that the feed uses for what just happened. */
  private static ByteBuffer binary(int type, int... message) {
    int length = 5 + message.length + 4;
    var fragment = ByteBuffer.allocate(length);
    fragment.putShort((short) Math.max(7, length - 2)).putShort((short) type).put((byte) 0);
    for (int value : message) fragment.put((byte) value);
    var packet = ByteBuffer.allocate(4 + 14 + 20 + 2 + length);
    packet.putShort((short) 0).putShort((short) 23414).position(4 + 14 + 20);
    return packet.putShort((short) length).put(fragment.array()).rewind();
  }

  private static boolean isRunning(String type, String method) {
    return Thread.getAllStackTraces().values().stream().flatMap(java.util.Arrays::stream)
        .anyMatch(frame -> frame.getClassName().equals(type) && frame.getMethodName().equals(method));
  }

  private static void awaitFrame(String type, String method) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!isRunning(type, method)) {
      assertTrue(System.nanoTime() < deadline, method + " did not start");
    }
  }

  /** The thread is started on the event thread, but it may not have begun to run yet. */
  private static void awaitFirstRequest() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (Thread.getAllStackTraces().keySet().stream()
        .anyMatch(thread -> thread.getName().equals("online-room-feed"))) {
      assertTrue(System.nanoTime() < deadline, "the first request did not end");
      Thread.sleep(5);
    }
    drain();
  }

  /** Waits until the thread that reads an answer is done with it. */
  private static void awaitReader(String type, String method) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (isRunning(type, method)) {
      assertTrue(System.nanoTime() < deadline, method + " did not end");
      Thread.sleep(5);
    }
    drain();
  }

  /** A window that waits for the user handles other events, so the user can stop meanwhile. */
  @Test
  void aStopThatWaitsBehindATakebackIsTheLastWord() throws Exception {
    Socket socket = openByAddress(1);
    deliver(socket, "init", init(5, "(;SZ[5];B[aa];W[bb])"));
    dialog.modal = true;

    var leave = new FutureTask<>(() -> {
      dialog.stopSync();
      Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
      return state();
    });
    onEdt(() -> {
      for (var listener : socket.listeners("move_delete")) listener.call();
      SwingUtilities.invokeLater(leave);
      return null;
    });
    drain();

    assertEquals(leave.get(), state());
    assertFalse(LizzieFrame.urlSgf);
    assertEquals(0, dialog.shown);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theErrorWindowOpensAfterTheWorkInProgressAndOnlyWhileFollowed(boolean stop) throws Exception {
    openByAddress(1);
    dialog.modal = true;

    onEdt(() -> {
      dialog.parseSgf("{\"result\":{\"sgf\":\"no record\"}}", "", 0, false, true);
      assertEquals(0, dialog.shown);
      if (stop) dialog.stopSync();
      return null;
    });
    drain();

    assertEquals(stop ? 0 : 1, dialog.shown);
  }

  private Socket openByAddress(int room) throws Exception {
    Socket previous = (Socket) get("sio");
    onEdt(() -> {
      OnlineDialog.fromBrowser = false;
      ((JTextField) get("txtUrl")).setText(ROOM.formatted(room, room));
      var open = OnlineDialog.class.getDeclaredMethod("applyChange");
      open.setAccessible(true);
      open.invoke(dialog);
      return null;
    });
    return openedAfter(previous);
  }

  @Test
  void anEngineGameThatHasStartedTakesNoMoveOfTheRoom() throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    try (var game = new EngineGame(5, true)) {
      assertTrue(game.start());
      game.playing();
      onEdt(() -> {
        Lizzie.board.getHistory().place(2, 2, Stone.BLACK);
        return null;
      });
      String record = sgf();

      deliver(socket, "move", move(3, 3, 3));

      assertEquals(record, sgf());
      assertFalse(LizzieFrame.urlSgf);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aGameFromTheMoveOfARoomTakesNoMoveOfTheRoom(boolean genmove) throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    try (var game = new HumanGame()) {
      onEdt(() -> {
        Lizzie.board.getHistory().setHead(Lizzie.board.getHistory().getMainEnd());
        Lizzie.frame.continueAiPlaying(genmove, false, true, false);
        return null;
      });
      assertTrue(genmove ? Lizzie.frame.isPlayingAgainstLeelaz : Lizzie.frame.isAnaPlayingAgainstLeelaz);
      assertEquals(2, Lizzie.board.getHistory().getMoveNumber());
      String record = sgf();

      deliver(socket, "move", move(3, 3, 3));

      assertEquals(record, sgf());
      assertFalse(LizzieFrame.urlSgf);
    }
  }

  /** The engines start after the board was taken. They may fail, or the user may give up. */
  @ParameterizedTest
  @ValueSource(strings = {"failed", "stopped", "stopped and started again"})
  void whatTheRoomSendsWaitsWhileAnEngineGameStarts(String end) throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    // The engines play on another size, so the board is also opened again.
    try (var game = new EngineGame(9, true)) {
      assertTrue(game.start());
      assertEquals(9, Board.boardWidth);
      String prepared = sgf();
      deliver(socket, "move", move(3, 3, 3));
      deliver(socket, "comments", comment(3, "while the game starts"));
      assertEquals(prepared, sgf());

      onEdt(() -> {
        if (end.equals("failed")) Lizzie.engineGame.onOwnerStartFailed(new IOException("no engine"));
        else Lizzie.engineGame.stop();
        if (end.endsWith("again")) assertTrue(game.accept());
        return null;
      });
      drain();
      if (end.endsWith("again")) {
        assertEquals(prepared, sgf());
        assertTrue(LizzieFrame.urlSgf, "the game has not started yet");
        game.playing();
        assertEquals(9, Board.boardWidth);
        assertEquals(0, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
        assertFalse(LizzieFrame.urlSgf);
        return;
      }

      assertTrue(LizzieFrame.urlSgf);
      assertEquals(5, Board.boardWidth);
      assertEquals(3, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
      assertTrue(sgf().contains("while the game starts"));
      deliver(socket, "move", move(4, 4, 4));
      assertEquals(4, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  @Test
  void aRefusedEngineGameLeavesTheRoomFollowed() throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    try (var game = new EngineGame(5, false)) {
      assertFalse(game.start());
      drain();

      deliver(socket, "move", move(3, 3, 3));

      assertTrue(LizzieFrame.urlSgf);
      assertEquals(3, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  /** Records that come from a request or from the page of the room, and not from a socket. */
  @ParameterizedTest
  @ValueSource(strings = {"request", "page"})
  void aRecordWaitsWhileAnEngineGameStarts(String source) throws Exception {
    set("type", YikeUrlInfo.TYPE_UNITE_ROOM);
    set("roomId", 7L);
    OnlineDialog.isStoped = false;
    LizzieFrame.urlSgf = true;
    var game = new JSONObject().put("sgf", "(;SZ[5];B[aa];W[bb])").put("hands_count", 2);
    String page = new JSONObject().put("roomId", 7).put("sessionId", get("yikeLiveSessionId"))
        .put("pageId", 1).put("requestId", 1).put("tag", "resp").put("body", new JSONObject()
            .put("status", 200).put("body", new JSONObject().put("data", game).toString())).toString();
    try (var engines = new EngineGame(5, true)) {
      assertTrue(engines.start());

      if (source.equals("page")) {
        dialog.handleYikeUniteSgf(page);
      } else {
        call("parseSgf", new Class<?>[] {String.class, String.class, int.class, boolean.class, boolean.class},
            new JSONObject().put("result", game).toString(), "", 0, false, true);
      }
      drain();
      assertEquals(0, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);

      onEdt(() -> {
        Lizzie.engineGame.stop();
        return null;
      });
      drain();
      assertEquals(2, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  @Test
  void theRoomIsAskedOnceForTheTimeThatAnEngineGameWasStarting() throws Exception {
    WebSocketClient first = openRefusedBinary();
    set("refreshTime", 1);
    var feed = new OpenFeed();
    receive(first, binaryAnswer());
    field("client").set(null, feed);
    try (var game = new EngineGame(5, true)) {
      assertTrue(onEdt(() -> {
        // The room may have been asked before the game, as it should be.
        feed.asked = 0;
        return game.accept();
      }));
      awaitPeriodicRequests(2);
      drain();
      assertEquals(0, feed.asked);

      var asked = new AtomicInteger();
      onEdt(() -> {
        Lizzie.engineGame.stop();
        SwingUtilities.invokeLater(() -> asked.set(feed.asked));
        return null;
      });
      drain();
      assertEquals(1, asked.get());
    }
  }

  /** With two-way screen reading the moves of the game are played in the room that is followed. */
  @Test
  void aGameThatIsPlayedInTheRoomGoesOnFollowingIt() throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    try (var game = new HumanGame()) {
      Lizzie.frame.bothSync = true;
      onEdt(() -> {
        Lizzie.frame.continueAiPlaying(false, false, true, false);
        return null;
      });

      deliver(socket, "move", move(3, 3, 3));

      assertTrue(LizzieFrame.urlSgf);
      assertEquals(3, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  /** The engine is asked for its limits before the first move. The user can stop meanwhile. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void whatTheRoomSendsWaitsUntilTheGameAgainstTheUserStarts(boolean stopped) throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    try (var game = new HumanGame()) {
      Lizzie.config.genmoveGameNoTime = false;
      onEdt(() -> {
        Lizzie.frame.continueAiPlaying(true, false, true, false);
        return null;
      });
      assertTrue(Lizzie.frame.isHumanGameStartPending());
      deliver(socket, "move", move(3, 3, 3));
      assertTrue(LizzieFrame.urlSgf, "the game has not started yet");
      onEdt(() -> {
        if (stopped) Lizzie.frame.isPlayingAgainstLeelaz = false;
        // The clock is not of interest here.
        else Lizzie.config.genmoveGameNoTime = true;
        game.engine.limits.complete("1");
        return null;
      });
      drain();
      drain();

      assertFalse(Lizzie.frame.isHumanGameStartPending());
      assertEquals(stopped, LizzieFrame.urlSgf);
      deliver(socket, "move", move(4, 4, 4));
      assertEquals(stopped ? 4 : 2, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  /** The game starts a second after its window closed, unless it is stopped before. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aNewAnalysisGameFromTheMoveOfARoomTakesNoMoveOfTheRoom(boolean stopped) throws Exception {
    Socket socket = open(1);
    deliver(socket, "init", init(5, "(;SZ[5]KM[6.5];B[aa];W[bb])"));
    try (var game = new HumanGame()) {
      Lizzie.engineManager = new GameManager(List.of(game.engine), true);
      var window = analysisWindow();
      game.engine.isLoaded = false;
      try {
        onEdt(() -> {
          Lizzie.board.getHistory().setHead(Lizzie.board.getHistory().getMainEnd());
          window.startGame();
          assertTrue(Lizzie.frame.isAnaPlayingAgainstLeelaz);
          if (stopped) Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
          return null;
        });
        deliver(socket, "move", move(3, 3, 3));
        assertTrue(LizzieFrame.urlSgf, "the game has not started yet");
      } finally {
        // The thread that starts the game waits for this.
        game.engine.isLoaded = true;
      }

      await(() -> field(LizzieFrame.class, "pendingAnalysisGame").get(Lizzie.frame) == null);
      drain();
      deliver(socket, "move", move(4, 4, 4));

      assertEquals(stopped, LizzieFrame.urlSgf);
      assertEquals(stopped ? 4 : 2, Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
    }
  }

  /** The board stays as it is until the engine that was chosen for the game is ready. */
  @ParameterizedTest
  @ValueSource(strings = {"new game", "analysis game from the current move", "no engine"})
  void aGameWaitsForItsEngineBeforeItLeavesTheRoom(String result) throws Exception {
    set("type", YikeUrlInfo.TYPE_UNITE_ROOM);
    OnlineDialog.isStoped = false;
    LizzieFrame.urlSgf = true;
    receiveRecord("(;SZ[5];B[aa];W[bb])", 2);
    try (var game = new HumanGame()) {
      var switching = new SwitchingManager(game.engine);
      Lizzie.engineManager = switching;
      Runnable start = result.startsWith("analysis") ? analysisWindow()::startGame : newGame(game);
      onEdt(() -> {
        Lizzie.frame.startGameAfterSwitch(game.engine, switching.now, start);
        return null;
      });
      // This room sends its whole record each time, which makes another game on the board.
      receiveRecord("(;SZ[5];B[aa];W[bb];B[dd])", 3);
      Thread.sleep(300);
      drain();
      assertTrue(Lizzie.frame.isHumanGameStartPending(), "the room ended the start of the game");
      assertTrue(LizzieFrame.urlSgf);

      boolean fails = result.equals("no engine");
      switching.end(!fails);
      if (fails) await(() -> !Lizzie.frame.isHumanGameStartPending());
      else await(() -> !LizzieFrame.urlSgf);
      drain();

      assertEquals(fails, LizzieFrame.urlSgf);
      assertEquals(fails ? 3 : result.equals("new game") ? 0 : 2,
          Lizzie.board.getHistory().getMainEnd().getData().moveNumber);
      assertEquals(fails ? 1 : 0, ((QuietFrame) Lizzie.frame).notStarted);
    }
  }

  private static Runnable newGame(HumanGame game) throws Exception {
    var start = LizzieFrame.class.getDeclaredMethod(
        "startNewGameWith", Leelaz.class, boolean.class, GameInfo.class, int.class, boolean.class);
    start.setAccessible(true);
    return () -> {
      try {
        start.invoke(Lizzie.frame, game.engine, true, new GameInfo(), 0, true);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    };
  }

  private void receiveRecord(String sgf, int moves) throws Exception {
    var game = new JSONObject().put("sgf", sgf).put("hands_count", moves);
    var following = OnlineDialog.class.getDeclaredMethod("whileFollowing", int.class, int.class);
    following.setAccessible(true);
    call("parseSgf", new Class<?>[] {String.class, String.class, int.class, boolean.class,
        boolean.class, BooleanSupplier.class}, new JSONObject().put("result", game).toString(), "", 0,
        false, true, following.invoke(dialog, get("type"), get("yikeLiveSessionId")));
    drain();
  }

  private static void await(Callable<Boolean> done) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!onEdt(done)) {
      assertTrue(System.nanoTime() < deadline, "waited too long");
      Thread.sleep(5);
    }
  }

  /** The window after its button was pressed. The game goes on from the current move. */
  private static NewAnaGameDialog analysisWindow() throws Exception {
    Lizzie.config.leelazConfig = new JSONObject();
    Lizzie.config.uiConfig = new JSONObject();
    LizzieFrame.toolbar.txtAutoPlayPlayouts = new JTextField();
    LizzieFrame.toolbar.txtAutoPlayFirstPlayouts = new JTextField();
    var window = RulesLayerTestHarness.allocate(QuietAnalysisWindow.class);
    for (Field control : NewAnaGameDialog.class.getDeclaredFields()) {
      if (Modifier.isStatic(control.getModifiers())) continue;
      control.setAccessible(true);
      if (JComponent.class.isAssignableFrom(control.getType())) {
        control.set(window, control.getType().getConstructor().newInstance());
      }
      if (control.get(window) instanceof JComboBox<?> list) {
        @SuppressWarnings("unchecked")
        var items = (JComboBox<Object>) list;
        items.addItem("0");
      }
    }
    field(NewAnaGameDialog.class, "resourceBundle").set(window, Lizzie.resourceBundle);
    field(NewAnaGameDialog.class, "gameInfo").set(window, new GameInfo());
    ((JCheckBox) field(NewAnaGameDialog.class, "checkContinuePlay").get(window)).setSelected(true);
    return window;
  }

  private Socket open(int room) throws Exception {
    Socket previous = (Socket) get("sio");
    onEdt(() -> {
      dialog.applyChangeWeb(ROOM.formatted(room, room));
      return null;
    });
    assertEquals(YikeUrlInfo.TYPE_OLD_LIVE_ROOM, get("type"));
    assertNotNull(get("online"), "the dialog reports a failed start only on the screen");
    return openedAfter(previous);
  }

  /** The socket is made on another thread, which puts the listener for a notice on it last. */
  private Socket openedAfter(Socket previous) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      drain();
      Socket socket = (Socket) onEdt(() -> get("sio"));
      if (socket != null && socket != previous && !socket.listeners("notice").isEmpty()) {
        sockets.add(socket);
        return socket;
      }
      assertTrue(System.nanoTime() < deadline, "the room opened no socket");
      Thread.sleep(5);
    }
  }

  private void openUserGameAfterStop() throws Exception {
    onEdt(() -> {
      dialog.stopSync();
      Lizzie.board.reopen(5, 5);
      Lizzie.board.setHistory(SGFParser.parseSgf(USER_GAME, true));
      return null;
    });
  }

  private void deliver(Socket socket, String event) throws Exception {
    deliver(socket, event, switch (event) {
      case "init" -> init(9, "(;SZ[9];B[ee])");
      case "move" -> move(2, 2, 2);
      case "comments" -> comment(1, "late comment");
      case "update_game" -> finish();
      case "userinfo" -> new JSONObject().put("user_id", 77);
      default -> new JSONObject();
    });
  }

  private static void deliver(Socket socket, String event, JSONObject packet) throws Exception {
    listeners(socket, event, packet);
    drain();
  }

  private static void listeners(Socket socket, String event, JSONObject packet) {
    var listeners = socket.listeners(event);
    assertEquals(1, listeners.size());
    for (Emitter.Listener listener : listeners) listener.call(packet);
  }

  private static JSONObject init(int size, String sgf) {
    return new JSONObject().put("game_info",
        new JSONObject().put("boardSize", size).put("komi", 6.5).put("sgf", sgf));
  }

  private static JSONObject move(int number, int x, int y) {
    return new JSONObject().put("move", new JSONObject()
        .put("mcnt", number).put("x", x).put("y", y).put("c", number % 2 == 0 ? -1 : 1));
  }

  private static JSONObject comment(int move, String text) {
    return new JSONObject().put("type", "add").put("content", new JSONObject()
        .put("type", 2).put("handsCount", move).put("content", text).put("extend", "{}"));
  }

  private static JSONObject finish() {
    return new JSONObject().put("status", 3).put("resultDesc", "B+R");
  }

  /** Everything a packet can change: the game, its size and komi, and what is being followed. */
  private List<Object> state() throws Exception {
    var info = Lizzie.board.getHistory().getGameInfo();
    return List.of(System.identityHashCode(Lizzie.board.getHistory()), sgf(), Board.boardWidth,
        info.getKomi(), info.changedKomi, info.getResult(), LizzieFrame.urlSgf,
        OnlineDialog.isStoped, get("type"), get("roomId"), get("yikeLiveSessionId"), get("userId"));
  }

  private static String sgf() throws Exception {
    return SGFParser.saveToString(false);
  }

  /** The socket never connects, so it still waits for the reply to what it was asked to send. */
  private static Ack lastRequest(Socket socket) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    Field acks = Socket.class.getDeclaredField("acks");
    acks.setAccessible(true);
    while (true) {
      var waiting = new HashMap<Object, Object>((java.util.Map<?, ?>) acks.get(socket));
      if (!waiting.isEmpty()) {
        assertEquals(1, waiting.size());
        return (Ack) waiting.values().iterator().next();
      }
      assertTrue(System.nanoTime() < deadline, "the request was not sent");
      Thread.sleep(5);
    }
  }

  private static void drain() throws Exception {
    onEdt(() -> null);
  }

  private static <T> T onEdt(Callable<T> step) throws Exception {
    var task = new FutureTask<>(step);
    SwingUtilities.invokeAndWait(task);
    return task.get();
  }

  private void call(String name, Class<?>[] types, Object... arguments) throws Exception {
    Method method = OnlineDialog.class.getDeclaredMethod(name, types);
    method.setAccessible(true);
    try {
      method.invoke(dialog, arguments);
    } catch (InvocationTargetException failure) {
      throw new AssertionError(failure.getCause());
    }
  }

  private Object get(String name) throws Exception {
    return field(name).get(dialog);
  }

  private void set(String name, Object value) throws Exception {
    field(name).set(dialog, value);
  }

  private static Field field(String name) throws Exception {
    return field(OnlineDialog.class, name);
  }

  private static Field field(Class<?> type, String name) throws Exception {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  /** Answers with what the test gives it, and waits until then. */
  private static final class HeldAnswer extends YikeApiClient {
    private final BlockingQueue<String> next = new LinkedBlockingQueue<>();
    private final AtomicInteger asked = new AtomicInteger();

    @Override public String fetch(String url) throws IOException {
      asked.incrementAndGet();
      try {
        return next.take();
      } catch (InterruptedException stopped) {
        throw new IOException(stopped);
      }
    }
  }

  private static final class FeedServer extends WebSocketServer {
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch left = new CountDownLatch(1);
    private final BlockingQueue<Integer> asked = new LinkedBlockingQueue<>();

    private FeedServer(int port) {
      super(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
      setDaemon(true);
      setReuseAddr(true);
    }

    static FeedServer started() throws Exception {
      return started(0);
    }

    static FeedServer started(int port) throws Exception {
      var server = new FeedServer(port);
      server.start();
      assertTrue(server.started.await(10, TimeUnit.SECONDS));
      return server;
    }

    @Override public void onStart() { started.countDown(); }
    @Override public void onOpen(WebSocket feed, ClientHandshake handshake) { entered.countDown(); }
    @Override public void onMessage(WebSocket feed, String message) {}
    @Override public void onMessage(WebSocket feed, ByteBuffer request) { asked.add(request.remaining()); }
    @Override public void onClose(WebSocket feed, int code, String reason, boolean remote) { left.countDown(); }
    @Override public void onError(WebSocket feed, Exception failure) {}
  }

  private static final class OpenFeed extends WebSocketClient {
    private boolean closed;
    private int asked;

    private OpenFeed() {
      super(URI.create("ws://127.0.0.1:1"));
    }

    @Override public boolean isOpen() { return !closed; }
    @Override public void close() { closed = true; }
    @Override public void send(byte[] request) { asked++; }
    @Override public void onOpen(ServerHandshake handshake) {}
    @Override public void onMessage(String message) {}
    @Override public void onClose(int code, String reason, boolean remote) {}
    @Override public void onError(Exception failure) {}
  }

  static final class QuietDialog extends OnlineDialog {
    private QuietDialog() {
      super(null);
    }

    /** Whether showing this waits until it is hidden, as the window of the app does. */
    private boolean modal;
    private int shown;
    private SecondaryLoop window;

    @Override public boolean isVisible() { return window != null; }

    @Override public void setVisible(boolean visible) {
      if (!modal || visible == isVisible()) return;
      if (visible) {
        shown++;
        window = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
        window.enter();
      } else {
        window.exit();
        window = null;
      }
    }
  }

  /** An engine game whose engines are only names. The board is prepared the real way. */
  private static final class EngineGame implements AutoCloseable {
    private final EngineManager previous = Lizzie.engineManager;

    private EngineGame(int size, boolean accepted) throws Exception {
      Lizzie.engineGame.resetForTest();
      Lizzie.engineGame.replaceChromeForTest(transition -> {});
      Lizzie.engineManager = new GameManager(List.of(new NamedEngine("black", size),
          new NamedEngine("white", size)), accepted);
    }

    private boolean start() throws Exception {
      return onEdt(this::accept);
    }

    private boolean accept() {
      var spec = EngineGameBatchSpecFactory.from(EngineGameParsedStart.builder()
          .first(new EngineParticipantIdentity("black", ""))
          .second(new EngineParticipantIdentity("white", ""))
          .genmove(true).timeLimitEnabled(true).firstTimeSeconds(2).secondTimeSeconds(2).build());
      return Lizzie.engineGame.accept(spec, new StartObserver() {
        @Override public void playing() {}
        @Override public void startFailed(StartFailure failure) {}
      }) instanceof Acceptance.Accepted;
    }

    private void playing() throws Exception {
      onEdt(() -> {
        Lizzie.engineGame.onOwnerPlaying();
        return null;
      });
      drain();
    }

    @Override public void close() throws Exception {
      Lizzie.engineGame.resetForTest();
      drain();
      Lizzie.engineManager = previous;
    }
  }

  private static final class GameManager extends EngineManager {
    private final boolean accepted;

    private GameManager(List<Leelaz> engines, boolean accepted) {
      super(engines);
      this.accepted = accepted;
    }

    @Override public boolean startEngineGame(EngineGamePlan plan, boolean firstGame) {
      try {
        Method prepare = EngineManager.class.getDeclaredMethod(
            "prepareEngineGameBoard", boolean.class, boolean.class, EngineGamePlan.class);
        prepare.setAccessible(true);
        prepare.invoke(this, firstGame, false, plan);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
      return accepted;
    }
  }

  /** A switch to one engine that takes until the test ends it. */
  private static final class SwitchingManager extends EngineManager {
    private final Object tracker;
    private final Leelaz engine;
    private volatile EngineSwitchUiSnapshot now;

    private SwitchingManager(Leelaz engine) throws Exception {
      super(List.of(engine));
      this.engine = engine;
      tracker = field(EngineManager.class, "engineSwitchUiTracker").get(this);
      now = (EngineSwitchUiSnapshot) tracker("begin", boolean.class, int.class, String.class,
          int.class, String.class).invoke(tracker, true, 1, "before", 0, "engine");
    }

    private Method tracker(String name, Class<?>... types) throws Exception {
      Method method = tracker.getClass().getDeclaredMethod(name, types);
      method.setAccessible(true);
      return method;
    }

    private void end(boolean ready) throws Exception {
      if (ready) {
        tracker("succeed", long.class, boolean.class, int.class, String.class, Leelaz.class)
            .invoke(tracker, now.token(), true, 0, "engine", engine);
      } else {
        tracker("fail", long.class, boolean.class, String.class)
            .invoke(tracker, now.token(), true, "no engine");
      }
    }

    @Override public boolean isSnapshotActiveEngineAvailable(EngineSwitchUiSnapshot snapshot) { return true; }
  }

  private static final class QuietAnalysisWindow extends NewAnaGameDialog {
    private QuietAnalysisWindow() { super(null); }
  }

  private static class NamedEngine extends Leelaz {
    private NamedEngine(String command, int size) throws IOException {
      super("");
      oriEngineCommand = command;
      width = size;
      height = size;
    }
  }

  /** The engine and the controls that a game against the user needs. */
  private static final class HumanGame implements AutoCloseable {
    private final BottomToolbar previous = LizzieFrame.toolbar;
    private final EngineManager previousManager = Lizzie.engineManager;
    private final PlayingEngine engine = new PlayingEngine();

    private HumanGame() throws Exception {
      var toolbar = RulesLayerTestHarness.allocate(BottomToolbar.class);
      toolbar.chkAutoPlay = new JCheckBox();
      toolbar.chkAutoPlayBlack = new JCheckBox();
      toolbar.chkAutoPlayWhite = new JCheckBox();
      toolbar.chkAutoPlayTime = new JCheckBox();
      toolbar.chkAutoPlayPlayouts = new JCheckBox();
      toolbar.chkAutoPlayFirstPlayouts = new JCheckBox();
      toolbar.txtAutoPlayTime = new JTextField();
      LizzieFrame.toolbar = toolbar;
      Lizzie.config.genmoveGameNoTime = true;
      Lizzie.setPrimaryEngine(engine);
      EngineManager.isEmpty = false;
    }

    @Override public void close() throws Exception {
      Lizzie.frame.isPlayingAgainstLeelaz = false;
      // A start that still waits sees at its next look that there is no game any more. One of a
      // game by analysis comes to its end by itself, but only a game that is still on is stopped
      // there: without its mark the start would stay pending.
      await(() -> !Lizzie.frame.isHumanGameStartPending()
          && field(LizzieFrame.class, "pendingAnalysisGame").get(Lizzie.frame) == null);
      Lizzie.frame.isAnaPlayingAgainstLeelaz = false;
      drain();
      LizzieFrame.toolbar = previous;
      Lizzie.engineManager = previousManager;
    }
  }

  private static final class PlayingEngine extends NamedEngine {
    private final CompletableFuture<String> limits = new CompletableFuture<>();

    private PlayingEngine() throws IOException {
      super("engine", 5);
      isLoaded = true;
    }

    @Override public CompletableFuture<String> prepareHumanGameSearchLimits(boolean time) { return limits; }
    @Override public void genmove(String color) {}
    @Override public void ponder() {}
    @Override public void restoreSearchLimits() {}
    @Override public boolean hasPendingSearchLimitRestore() { return false; }
    @Override public void playMove(Stone color, String move) {}
    @Override public void playMove(Stone color, String move, boolean addPlayer, boolean blackToPlay) {}
    @Override public void clearBestMoves() {}
  }

  static final class QuietFrame extends LizzieFrame {
    private int notStarted;

    @Override protected void showGameNotStarted() { notStarted++; }
    @Override public void updateTitle() {}
    @Override public String getTitle() { return ""; }
    @Override public void setTitle(String title) {}
    @Override public void resetTitle() {}
    @Override public void setPlayers(String white, String black) {}
    @Override public void setResult(String result) {}
    @Override public void setCommentPaneOrArea(boolean area) {}
    @Override public void syncLiveBoardStat() {}
    @Override public void refresh() {}
    @Override public void refresh(int mode) {}
    @Override public void clearKataEstimate() {}
    @Override public void onMainEnginePonder() {}
    @Override public void requestAnalysisRefresh() {}
    @Override public void requestProblemListRefresh() {}
    @Override public void refreshProblemListSnapshot() {}
    @Override public void redrawBoardrendererBackground() {}
    @Override public void renderVarTree(int width, int height, boolean resize, boolean end) {}
  }
}
