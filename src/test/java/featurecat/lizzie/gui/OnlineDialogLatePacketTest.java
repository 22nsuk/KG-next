package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.SyncDiagnosticsRecorder;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import io.socket.client.Ack;
import io.socket.client.Socket;
import io.socket.emitter.Emitter;
import java.awt.SecondaryLoop;
import java.awt.Toolkit;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Packets of a Socket.IO room that are handled after the user left it. The room is opened and left
 * the real way, and each packet goes to the listener that the dialog put on its socket. Only the
 * server is missing: the address is a closed port of this computer.
 */
@Isolated("Uses shared Lizzie state")
class OnlineDialogLatePacketTest {
  private static final String ROOM = "https://home.yikeweiqi.com/#/live/room/%d/1/%d";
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
    Field field = OnlineDialog.class.getDeclaredField(name);
    field.setAccessible(true);
    return field;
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

  static final class QuietFrame extends LizzieFrame {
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
