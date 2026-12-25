package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.GameInfoDialog;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.NewGameDialog;
import featurecat.lizzie.gui.OnlineDialog;
import featurecat.lizzie.gui.SubBoardRenderer;
import featurecat.lizzie.gui.YikeUrlInfo;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import java.awt.Window;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JTextField;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Switching from an engine whose own komi is 7.5 to one whose own komi is 6.5. */
class EngineManagerKomiSwitchTest {
  private final EngineManager previousManager = Lizzie.engineManager;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private final int previousEngineNo = EngineManager.currentEngineNo;
  private final int previousEngineNo2 = EngineManager.currentEngineNo2;
  private final boolean previousEmpty = EngineManager.isEmpty;
  private final Leelaz previousSecondEngine = Lizzie.leelaz2;
  private final SubBoardRenderer previousSubBoardRenderer = LizzieFrame.subBoardRenderer;
  private final double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
  private RulesLayerTestHarness rules;
  private AutoCloseable toolbar;
  private SwitchedEngine current;
  private SwitchedEngine target;
  private DeferredSynchronizationManager manager;
  /** Runs once, after the switch looked at the board and before it changes anything. */
  private Runnable whileTheSwitchIsPrepared;
  /** Runs while the process of the chosen engine starts. */
  private Runnable whileTheEngineStarts;
  /** Runs once, while an engine that got the command to quit has not ended yet. */
  private Runnable whileAnEngineQuits;

  @BeforeEach
  void openBoard() throws Exception {
    GameInfo.DEFAULT_KOMI = 7.5;
    rules = RulesLayerTestHarness.open(19);
    toolbar = rules.installIdleToolbar();
    RulesLayerTestHarness.stopBackgroundEngineSync(Lizzie.frame);
    Lizzie.config.fastChange = true;
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.config.persisted = new JSONObject().put("ui-persist", new JSONObject());
    Lizzie.config.uiConfig = new JSONObject();
    Lizzie.config.leelazConfig = new JSONObject();
    LizzieFrame.subBoardRenderer = new SubBoardRenderer(false);
    Menu.engineMenu = new JFontMenu();
    current = new SwitchedEngine(7.5f);
    current.run();
    target = new SwitchedEngine(6.5f);
    manager = new DeferredSynchronizationManager(List.of(current, target));
    Lizzie.engineManager = manager;
    Lizzie.setPrimaryEngine(current);
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
  }

  @AfterEach
  void closeBoard() throws Exception {
    if (manager.afterSync != null) manager.afterSync.run();
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    toolbar.close();
    rules.close();
    LizzieFrame.subBoardRenderer = previousSubBoardRenderer;
    Lizzie.leelaz2 = previousSecondEngine;
    Lizzie.engineManager = previousManager;
    Menu.engineMenu = previousEngineMenu;
    EngineManager.isEmpty = previousEmpty;
    EngineManager.currentEngineNo = previousEngineNo;
    EngineManager.currentEngineNo2 = previousEngineNo2;
    GameInfo.DEFAULT_KOMI = previousDefaultKomi;
  }

  @ParameterizedTest
  @CsvSource({
    "(;SZ[19]KM[0.5];B[pd];W[dp]), 0.5, true, true",
    "(;SZ[19]KM[0.5];B[pd];W[dp]), 0.5, true, false",
    "(;SZ[19]KM[0.5];B[pd];W[dp]), 0.5, false, true",
    "(;SZ[19]KM[0.5];B[pd];W[dp]), 0.5, false, false",
    "(;SZ[19]KM[0.5]), 0.5, true, true",
    "(;SZ[19]KM[0.5]), 0.5, true, false",
    "(;SZ[19]HA[2]KM[0.5]AB[pd][dp]), 0.5, true, true",
    "(;SZ[19]HA[2]KM[0.5]AB[pd][dp]), 0.5, true, false",
    // The first node has no property that a game without a move could be told by.
    "(;PB[Black]PW[White]KM[0.5]C[Opening]), 0.5, true, true",
    "(;PB[Black]PW[White]KM[0.5]C[Opening]), 0.5, true, false",
    "(;PB[Black]PW[White]KM[0.5]C[Opening]), 0.5, false, true",
    "(;PB[Black]PW[White]KM[0.5]C[Opening]), 0.5, false, false",
    "(;PB[Black]PW[White]C[Opening]), 7.5, true, true",
    "(;PB[Black]PW[White]C[Opening]), 7.5, false, true",
    // No komi was recorded. The komi in use stays, whichever engine is chosen.
    "(;SZ[19];B[pd];W[dp]), 7.5, true, true",
    "(;SZ[19];B[pd];W[dp]), 7.5, false, true"
  })
  void theKomiOfAGameStays(String sgf, double komi, boolean running, boolean loadedBefore) {
    if (running) target.run();
    if (loadedBefore) load(sgf);
    else whileTheSwitchIsPrepared = () -> load(sgf);

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertEquals(komi, info().getKomi());
    manager.synchronization.run();
    assertBothUse(komi);
  }

  /** The second engine only follows the board, also when the board is empty. */
  @ParameterizedTest
  @CsvSource({
    "recorded, 0.5, true, true", "recorded, 0.5, true, false",
    "recorded, 0.5, false, true", "recorded, 0.5, false, false",
    "unrecorded, 7.5, true, true", "unrecorded, 7.5, false, true",
    "chosen, 4.5, true, true", "chosen, 4.5, true, false",
    "chosen, 4.5, false, true", "chosen, 4.5, false, false",
    "empty, 7.5, true, true", "empty, 7.5, false, true"
  })
  void theSecondEngineLeavesTheKomiOfTheBoard(
      String held, double komi, boolean running, boolean heldBefore) {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    if (running) target.run();
    if (heldBefore) hold(held);
    else whileTheSwitchIsPrepared = () -> hold(held);

    manager.switchEngine(1, false);

    assertSame(target, Lizzie.leelaz2);
    assertEquals(komi, info().getKomi());
    manager.synchronization.run();
    assertBothUse(komi);
  }

  @Test
  void theFirstEngineOfASessionLeavesTheKomiOfTheGame() {
    EngineManager.isEmpty = true;
    EngineManager.currentEngineNo = -1;
    target.run();
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(0.5);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anEmptyBoardTakesTheKomiOfTheNewEngine(boolean running) {
    if (running) target.run();

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(6.5);
  }

  /** The new engine may also give the empty board another size, which starts a new game record. */
  @ParameterizedTest
  @CsvSource({
    "19, true, true", "19, true, false", "19, false, true", "19, false, false",
    "13, true, true", "13, true, false", "13, false, true", "13, false, false"
  })
  void theKomiThatTheUserChoseStaysOnAnEmptyBoard(
      int engineSize, boolean running, boolean chosenBefore) {
    target.width = target.height = target.oriWidth = target.oriHeight = engineSize;
    if (running) target.run();
    if (chosenBefore) chooseKomi(4.5);
    else whileTheSwitchIsPrepared = () -> chooseKomi(4.5);

    manager.switchEngine(1, true);

    assertEquals(engineSize, Board.boardWidth);
    manager.synchronization.run();
    assertBothUse(4.5);
    assertTrue(info().changedKomi);
  }

  /** The server tells the komi before the first move. The empty board of a room is not a free one. */
  @ParameterizedTest
  @CsvSource({"true, true, 0.5", "true, false, 0.5", "false, true, 6.5", "false, false, 6.5"})
  void anOnlineGameWithoutAMoveKeepsTheKomiOfTheServer(
      boolean following, boolean running, double komi) {
    boolean previousFollowing = LizzieFrame.urlSgf;
    try {
      LizzieFrame.urlSgf = following;
      info().setKomi(0.5);
      if (running) target.run();

      manager.switchEngine(1, true);

      manager.synchronization.run();
      assertBothUse(komi);
    } finally {
      LizzieFrame.urlSgf = previousFollowing;
    }
  }

  /** ReadBoard gives an empty board the size of its game back after the engine changed it. */
  @ParameterizedTest
  @CsvSource({"chosen, true, 4.5", "chosen, false, 4.5", "empty, true, 6.5", "empty, false, 6.5"})
  void theChosenKomiStaysWhenTheBoardReturnsToTheSizeThatIsRead(
      String held, boolean running, double komi) {
    target.width = target.height = target.oriWidth = target.oriHeight = 13;
    if (running) target.run();
    hold(held);
    manager.switchEngine(1, true);
    assertEquals(13, Board.boardWidth);

    assertTrue(Lizzie.board.reopenIfEmpty(19, 19));

    assertEquals(19, Board.boardWidth);
    assertEquals(held.equals("chosen"), info().changedKomi);
    manager.synchronization.run();
    assertBothUse(komi);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theKomiOfAGibGameStaysWhenTheSwitchMeetsItsLoading(boolean running) {
    load("(;SZ[9]KM[7.5];B[cc];W[gg])");
    if (running) target.run();
    Board.beforeHistoryOverwriteEngineForward =
        () -> {
          Board.beforeHistoryOverwriteEngineForward = null;
          manager.switchEngine(1, true);
        };
    try {
      assertTrue(
          featurecat.lizzie.rules.GIBParser.loadPreparedGame(
              featurecat.lizzie.rules.GIBParser.prepareFileContent(
                  "\\[GAMEINFOMAIN=GONGJE:5,\\]\nINI 0 1 0\nSTO 0 2 1 2 2\n")));
    } finally {
      Board.beforeHistoryOverwriteEngineForward = null;
    }

    assertSame(target, Lizzie.leelaz);
    manager.synchronization.run();
    assertBothUse(0.5);
  }

  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void theKomiOfAGibGameWithoutAMoveStays(boolean running, boolean cleared) {
    if (running) target.run();
    assertTrue(
        featurecat.lizzie.rules.GIBParser.loadPreparedGame(
            featurecat.lizzie.rules.GIBParser.prepareFileContent(
                "\\[GAMEINFOMAIN=GONGJE:5,\\]\nINI 0 1 0\n")));
    assertTrue(Lizzie.board.getHistory().isEmptyBoard());
    if (cleared) Lizzie.board.clear(false);

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(cleared ? 6.5 : 0.5);
  }

  /** What is still the same game or the same empty board keeps its komi, or its lack of one. */
  @ParameterizedTest(name = "{0}, {1}, {3}")
  @MethodSource("changedBoards")
  void theKomiFollowsTheGameThroughAChangeOfTheBoard(
      String change, String held, double komi, boolean running) throws Exception {
    if (change.equals("size of the engine")) {
      target.width = target.height = target.oriWidth = target.oriHeight = 13;
    }
    if (running) target.run();
    hold(held);
    double before = info().getKomi();
    changeBoard(change);
    assertEquals(before, info().getKomi());

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(komi);
    assertEquals(held.equals("chosen"), info().changedKomi);
    if (change.equals("only a redo left")) {
      Lizzie.board.reedit();
      assertFalse(Lizzie.board.getHistory().isEmptyBoard());
      assertEquals(komi, info().getKomi());
    }
  }

  private static Stream<Arguments> changedBoards() {
    List<String> changes =
        List.of(
            "exchange", "exchange twice", "turn right", "turn left", "mirror", "flip", "undo",
            "edit setup", "edit a move", "same info", "read again", "size of the engine",
            "only a redo left", "a room that never answers");
    // The other program has another board, so its empty one is a new game.
    Stream<Arguments> newGame =
        Stream.of(true, false)
            .flatMap(
                running ->
                    Stream.of(
                            Arguments.of("recorded", 6.5),
                            Arguments.of("opening", 6.5),
                            Arguments.of("chosen", 4.5),
                            Arguments.of("empty", 6.5))
                        .map(
                            held ->
                                Arguments.of(
                                    "an empty screen of another size",
                                    held.get()[0],
                                    held.get()[1],
                                    running)));
    Stream<Arguments> sameGame = changes.stream()
        .flatMap(
            change ->
                Stream.of(true, false)
                    .flatMap(
                        running ->
                            Stream.of(
                                Arguments.of(change, "opening", 0.5, running),
                                Arguments.of(change, "opening without a komi", 7.5, running),
                                Arguments.of(change, "chosen", 4.5, running),
                                // A redo can bring a game back, which has the komi of its board.
                                Arguments.of(
                                    change,
                                    "empty",
                                    change.equals("only a redo left") ? 7.5 : 6.5,
                                    running))));
    return Stream.concat(sameGame, newGame);
  }

  private static void changeBoard(String change) throws Exception {
    Board board = Lizzie.board;
    switch (change) {
      case "exchange" -> board.exchangeBlackWhite();
      case "exchange twice" -> {
        board.exchangeBlackWhite();
        board.exchangeBlackWhite();
      }
      case "turn right" -> board.SpinAndMirror(1);
      case "turn left" -> board.SpinAndMirror(2);
      case "mirror" -> board.SpinAndMirror(3);
      case "flip" -> board.SpinAndMirror(4);
      case "undo" -> {
        Board.GameStateSnapshot before = board.captureGameState();
        board.clear(false);
        board.restoreGameState(before);
      }
      case "edit setup" -> board.flatten();
      case "edit a move" -> {
        // LizzieFrame.insertMove and the drag of a stone put the game info back in this way.
        GameInfo info = info();
        board.clearforedit();
        board.getHistory().setGameInfo(info);
      }
      case "same info" -> applyGameInfo(String.valueOf(info().getKomi()));
      case "read again" -> board.clearForReadBoard();
      case "size of the engine" -> {}
      case "only a redo left" -> undoOneMove();
      case "a room that never answers" -> openAndLeaveARoom();
      case "an empty screen of another size" -> {
        ReadBoard reader = runScreenReader();
        reader.parseLine("start 13 13");
        showEmptyScreen(reader, 13);
        assertEquals(13, Board.boardWidth);
        assertTrue(board.getHistory().isEmptyBoard());
      }
      default -> throw new IllegalArgumentException(change);
    }
  }

  /** The board shows the game before until the first record of such a room arrives. */
  private static void openAndLeaveARoom() throws Exception {
    boolean previousFollowing = LizzieFrame.urlSgf;
    Field stopped = OnlineDialog.class.getDeclaredField("isStoped");
    stopped.setAccessible(true);
    Object previousStopped = stopped.get(null);
    try {
      HeadlessOnlineDialog dialog = onlineDialog(YikeUrlInfo.TYPE_NEW_LIVE_ROOM);
      LizzieFrame.urlSgf = true;
      ((JTextField) read(dialog, "txtUrl"))
          .setText("https://home.yikeweiqi.com/#/live/new-room/186538/0/0");
      var open = OnlineDialog.class.getDeclaredMethod("prepareBoardForSync", int.class);
      open.setAccessible(true);
      open.invoke(dialog, YikeUrlInfo.TYPE_NEW_LIVE_ROOM);
      javax.swing.SwingUtilities.invokeAndWait(dialog::stopSync);
    } finally {
      stopped.set(null, previousStopped);
      LizzieFrame.urlSgf = previousFollowing;
    }
  }

  private static void undoOneMove() {
    Lizzie.board.saveListForEdit();
    Lizzie.board.place(3, 3);
    Lizzie.board.cleanedit();
    assertTrue(Lizzie.board.getHistory().isEmptyBoard());
    assertFalse(Lizzie.board.canUndoEdit());
    assertTrue(Lizzie.board.canRedoEdit());
  }

  /** The new record of another size would not have them. The engine takes the size of the board. */
  @ParameterizedTest
  @CsvSource({
    "comment, true, true", "comment, true, false", "comment, false, true", "comment, false, false",
    "name, true, true", "name, true, false", "name, false, true", "name, false, false"
  })
  void anEngineOfAnotherSizeLeavesWhatWasWrittenOnAnEmptyBoard(
      String written, boolean running, boolean writtenBefore) {
    target.width = target.height = target.oriWidth = target.oriHeight = 13;
    if (running) target.run();
    Runnable write =
        written.equals("name")
            ? () -> info().setPlayerBlack("somebody")
            : () -> Lizzie.board.getHistory().getStart().getData().comment = "my note";
    if (writtenBefore) write.run();
    else whileTheSwitchIsPrepared = write;

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertEquals(19, Board.boardWidth);
    assertEquals(19, target.width);
    assertEquals(
        written.equals("name") ? "somebody" : "my note",
        written.equals("name")
            ? info().getPlayerBlack()
            : Lizzie.board.getHistory().getStart().getData().comment);
    assertBothUse(6.5);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anEngineOfAnotherSizeLeavesTheMoveThatARedoBringsBack(boolean running) {
    target.width = target.height = target.oriWidth = target.oriHeight = 13;
    if (running) target.run();
    undoOneMove();

    manager.switchEngine(1, true);

    assertEquals(19, Board.boardWidth);
    Lizzie.board.reedit();
    assertEquals(1, Lizzie.board.getHistory().getMoveNumber());
    assertEquals(7.5, info().getKomi());
  }

  /**
   * The komi of a room is one of its game. Who leaves before the first move has an empty board, on
   * which only an own choice counts. A record that was open before the room is over as well.
   */
  @ParameterizedTest(name = "type {0}, {1}, {2}, {3}, {4}")
  @MethodSource("rooms")
  void theKomiOfARoomStaysOnlyWhileItIsFollowed(
      int type, String before, String inTheRoom, boolean readKomi, boolean running)
      throws Exception {
    boolean previousFollowing = LizzieFrame.urlSgf;
    boolean previousReadKomi = Lizzie.config.readKomi;
    HeadlessOnlineDialog dialog = onlineDialog(type);
    // Shared by all dialogs, also those of the tests that run after this one.
    Field stopped = OnlineDialog.class.getDeclaredField("isStoped");
    stopped.setAccessible(true);
    Object previousStopped = stopped.get(null);
    try {
      Lizzie.config.readKomi = readKomi;
      hold(before);
      if (running) target.run();
      LizzieFrame.urlSgf = true;
      String record =
          new JSONObject()
              .put("result", new JSONObject().put("sgf", "(;SZ[19]KM[0.5]PB[Black]PW[White])"))
              .toString();
      javax.swing.SwingUtilities.invokeAndWait(
          () -> dialog.parseSgf(record, "", 0, false, true));
      assertEquals("Black", info().getPlayerBlack());
      if (readKomi) assertEquals(0.5, info().getKomi());
      if (inTheRoom.equals("chosen")) chooseKomi(4.5);
      double komi = info().getKomi();
      if (!inTheRoom.equals("followed")) {
        javax.swing.SwingUtilities.invokeAndWait(dialog::stopSync);
        assertFalse(LizzieFrame.urlSgf);
      }
      assertTrue(Lizzie.board.getHistory().isEmptyBoard());

      manager.switchEngine(1, true);

      manager.synchronization.run();
      assertBothUse(inTheRoom.equals("left") ? 6.5 : komi);
    } finally {
      stopped.set(null, previousStopped);
      LizzieFrame.urlSgf = previousFollowing;
      Lizzie.config.readKomi = previousReadKomi;
    }
  }

  private static HeadlessOnlineDialog onlineDialog(int type) throws Exception {
    HeadlessOnlineDialog dialog = RulesLayerTestHarness.allocate(HeadlessOnlineDialog.class);
    set(OnlineDialog.class, dialog, "type", type);
    set(OnlineDialog.class, dialog, "txtUrl", new JTextField());
    var empty =
        Class.forName(OnlineDialog.class.getName() + "$YikeSessionState")
            .getDeclaredMethod("empty");
    empty.setAccessible(true);
    set(OnlineDialog.class, dialog, "activeYikeSession", empty.invoke(null));
    set(OnlineDialog.class, dialog, "pendingYikeSession", empty.invoke(null));
    set(LizzieFrame.class, Lizzie.frame, "commentScrollPane", new javax.swing.JScrollPane());
    return dialog;
  }

  private static Stream<Arguments> rooms() {
    return Stream.of(
            YikeUrlInfo.TYPE_OLD_LIVE_ROOM,
            YikeUrlInfo.TYPE_NEW_LIVE_ROOM,
            YikeUrlInfo.TYPE_UNITE_ROOM)
        .flatMap(
            type ->
                Stream.of("left", "chosen", "followed")
                    .flatMap(
                        inTheRoom ->
                            Stream.of(true, false)
                                .flatMap(
                                    running ->
                                        Stream.of(
                                            Arguments.of(type, "empty", inTheRoom, true, running),
                                            Arguments.of(type, "opening", inTheRoom, true, running),
                                            Arguments.of(
                                                type, "opening", inTheRoom, false, running)))));
  }

  /**
   * The user opens a record without a move while the other program is read, and an empty screen
   * comes. It leaves the board as it is, so only what comes with it tells another game.
   */
  @ParameterizedTest(name = "{0}, {1}, {3}")
  @MethodSource("emptyScreens")
  void anEmptyScreenEndsTheOpenedRecordOnlyInAnotherGame(
      String line, String held, double komi, boolean running) throws Exception {
    if (running) target.run();
    ReadBoard reader = runScreenReader();
    reader.parseLine("start 19 19");
    reader.parseLine("roomToken A");
    showEmptyScreen(reader, 19);
    hold(held);
    // The title of the window cannot be read for a while.
    showEmptyScreen(reader, 19);

    if (!line.isEmpty()) reader.parseLine(line);
    showEmptyScreen(reader, 19);

    assertTrue(Lizzie.board.hasNothingToKeep());
    manager.switchEngine(1, true);
    manager.synchronization.run();
    assertBothUse(komi);
  }

  private static Stream<Arguments> emptyScreens() {
    // The reader sends "clear" when the window gets another size.
    List<String> sameGame = List.of("", "roomToken A", "clear");
    List<String> otherGame =
        List.of("start 19 19", "forceRebuild", "roomToken B", "recordTitleFingerprint B");
    return Stream.of(true, false)
        .flatMap(
            running ->
                Stream.concat(sameGame.stream(), otherGame.stream())
                    .flatMap(
                        line ->
                            Stream.of(
                                Arguments.of(
                                    line, "opening", sameGame.contains(line) ? 0.5 : 6.5, running),
                                Arguments.of(line, "chosen", 4.5, running))));
  }

  private static void showEmptyScreen(ReadBoard reader, int size) {
    for (int row = 0; row < size; row++) {
      reader.parseLine("re=0" + ",0".repeat(size - 1));
    }
    reader.parseLine("end");
  }

  /** The other program has cleared its board for a new game. The record that was open is over. */
  @ParameterizedTest
  @CsvSource({
    "recorded, true, 6.5", "recorded, false, 6.5", "chosen, true, 4.5", "chosen, false, 4.5"
  })
  void aScreenWithoutAStoneEndsTheRecordThatWasOpen(String held, boolean running, double komi)
      throws Exception {
    if (running) target.run();
    ReadBoard reader = runScreenReader();
    hold(held);
    if (held.equals("chosen")) Lizzie.board.place(3, 3);
    Lizzie.board.cleanedittemp();
    reader.parseLine("start 19 19");
    reader.parseLine("forceRebuild");
    showEmptyScreen(reader, 19);
    assertTrue(Lizzie.board.hasNothingToKeep());

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(komi);
  }

  /** The score belongs to the game before, and has no points for a larger board. */
  @ParameterizedTest
  @CsvSource({
    "true, (;SZ[21]PB[Target];B[cc]), 21", "true, (;SZ[21]KM[0.5]PB[Target];B[cc]), 21",
    "true, (;SZ[19]PB[Target];B[cc]), 19", "false, (;SZ[21]PB[Target];B[cc]), 21",
    "false, (;SZ[21]KM[0.5]PB[Target];B[cc]), 21", "false, (;SZ[19]PB[Target];B[cc]), 19"
  })
  void aGameOfAnotherSizeReplacesTheOneWhoseScoreIsShown(boolean switching, String sgf, int size)
      throws Exception {
    load("(;SZ[19]PB[Shown];B[pd];W[dp])");
    ShownScore score = showScore();
    if (switching) {
      target.run();
      manager.switchEngine(1, true);
    }

    load(sgf);
    javax.swing.SwingUtilities.invokeAndWait(() -> {});

    assertEquals(size, Board.boardWidth);
    assertEquals("Target", info().getPlayerBlack());
    assertFalse(Lizzie.frame.isInScoreMode);
    assertFalse(score.shown);
  }

  /** The dialog asks for the engine first. The new game is on the board before that one is ready. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theKomiOfANewGameStaysWithTheEngineChosenForIt(boolean running) throws Exception {
    if (running) target.run();
    load("(;SZ[19]KM[7.5];B[pd];W[dp])");
    HeadlessNewGameDialog dialog = headless(HeadlessNewGameDialog.class);
    dialog.gameInfo = new GameInfo();
    text(dialog, "textFieldKomi").setText("0.5");
    ((JComboBox<?>) read(dialog, "engine")).setSelectedIndex(1);

    javax.swing.SwingUtilities.invokeAndWait(
        () -> {
          dialog.apply();
          // The rest of LizzieFrame.startNewGameReserved.
          Lizzie.board.clear(false);
          Lizzie.board.getHistory().setGameInfo(dialog.gameInfo);
          Lizzie.leelaz.komi(dialog.gameInfo.getKomi());
        });

    assertTrue(manager.requested.await(5, java.util.concurrent.TimeUnit.SECONDS));
    assertSame(target, Lizzie.leelaz);
    manager.synchronization.run();
    assertBothUse(0.5);
    assertTrue(SGFParser.saveToString(false).contains("KM[0.5]"));

    // The choice was for that game.
    Lizzie.board.clear(false);
    assertFalse(info().changedKomi);
    assertEquals(6.5, info().getKomi());
  }

  /** The dialog also changes the names of the players, which does not make its komi a choice. */
  @ParameterizedTest
  @CsvSource({"4.5, 4.5, true", "4.5, 4.5, false", "7.5, 6.5, true", "7.5, 6.5, false"})
  void theGameInfoDialogChoosesOnlyAKomiThatItChanges(
      String typed, double komi, boolean running) throws Exception {
    if (running) target.run();
    applyGameInfo(typed);

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(komi);
  }

  @Test
  void theChosenKomiStaysWhenTheProcessOfTheNewEngineDoesNotStart() throws Exception {
    applyGameInfo("4.5");
    whileTheEngineStarts =
        () -> {
          throw new IllegalStateException("no process");
        };

    try {
      manager.switchEngine(1, true);
    } catch (IllegalStateException failure) {
      assertEquals("no process", failure.getMessage());
    }
    if (manager.afterSync != null) manager.afterSync.run();
    manager.afterSync = null;
    javax.swing.SwingUtilities.invokeAndWait(() -> {});

    assertSame(current, Lizzie.leelaz);
    assertEquals(4.5, info().getKomi());
    assertEquals(4.5f, current.komi);
  }

  /** The engine was going to use the komi of the game, which is gone. */
  @Test
  void aBoardClearedWhileTheEngineStartsTakesTheKomiOfThatEngine() {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    whileTheEngineStarts = () -> Lizzie.board.clear(false);

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(6.5);
  }

  /** The running engine takes no commands from the board until the switch has set it up. */
  @Test
  void aBoardClearedWhileTheRunningEngineIsSetUpTakesTheKomiOfThatEngine() {
    target.run();
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    manager.switchEngine(1, true);

    Lizzie.board.clear(false);

    manager.synchronization.run();
    assertBothUse(6.5);
  }

  /** The mouse that leaves the komi field of the menu applies the number that is written there. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theMenuShowsTheKomiOfABoardClearedDuringTheSwitch(boolean running) {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    if (running) target.run();
    else whileTheEngineStarts = () -> Lizzie.board.clear(false);
    manager.switchEngine(1, true);
    if (running) Lizzie.board.clear(false);

    assertEquals("6.5", LizzieFrame.menu.txtKomi.getText());
    manager.synchronization.run();
    assertEquals("6.5", LizzieFrame.menu.txtKomi.getText());
  }

  /** A game without a komi gets the one of the engine, not the one of the game before it. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFileWithoutAKomiDoesNotTakeThatOfTheGameBeforeIt(
      boolean screenReaderRuns, @org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
    if (screenReaderRuns) runScreenReader();
    open(folder, "(;SZ[19]KM[0.5];B[pd];W[dp])");
    assertEquals("0.5", LizzieFrame.menu.txtKomi.getText());

    for (String next : List.of("(;SZ[19];B[pd];W[dp])", "(;SZ[9];B[cc])")) {
      open(folder, next);
      assertEquals(7.5, info().getKomi());
      assertEquals("7.5", LizzieFrame.menu.txtKomi.getText());
    }
    chooseKomi(4.5);
    Lizzie.board.clear(false);
    assertEquals(7.5, info().getKomi());
    assertFalse(info().changedKomi);
  }

  /** The screen reader clears the board to read the same game again. */
  @ParameterizedTest
  @CsvSource({"recorded, 0.5", "chosen, 4.5"})
  void theKomiStaysWhenTheScreenReaderClearsTheBoard(String held, double komi) throws Exception {
    ReadBoard reader = runScreenReader();
    hold(held);

    reader.parseLine("start 13 13");

    assertTrue(Lizzie.board.getHistory().isEmptyBoard());
    assertEquals(13, Board.boardWidth);
    assertEquals(komi, info().getKomi());
    assertEquals(held.equals("chosen"), info().changedKomi);
    assertEquals(String.valueOf(komi), LizzieFrame.menu.txtKomi.getText());
  }

  @ParameterizedTest
  @ValueSource(strings = {"recorded", "chosen"})
  void theButtonOfTheScreenReaderEmptiesTheBoardForTheUser(String held) throws Exception {
    ReadBoard reader = runScreenReader();
    hold(held);

    reader.parseLine("clearBoard");

    assertTrue(Lizzie.board.getHistory().isEmptyBoard());
    assertEquals(7.5, info().getKomi());
    assertFalse(info().changedKomi);
    assertEquals("7.5", LizzieFrame.menu.txtKomi.getText());
  }

  /** A deleted move can be brought back, and then the board has a game again. */
  @ParameterizedTest
  @CsvSource({"true, 7.5", "false, 6.5"})
  void anEmptiedBoardTakesTheKomiOfTheNewEngineOnceNothingCanComeBack(
      boolean canComeBack, double komi) {
    target.run();
    Lizzie.board.place(3, 3);
    Lizzie.board.deleteMove();
    assertTrue(Lizzie.board.getHistory().isEmptyBoard());
    if (!canComeBack) Lizzie.board.cleanedittemp();
    assertEquals(canComeBack, Lizzie.board.canUndoEdit());

    manager.switchEngine(1, true);

    manager.synchronization.run();
    assertBothUse(komi);
  }

  @Test
  void aKomiThatIsNotAFloatIsNotRounded() throws Exception {
    target.run();
    load("(;SZ[19]KM[6.3];B[pd];W[dp])");
    info().changeKomi();

    manager.switchEngine(1, true);

    assertEquals(6.3, info().getKomi());
    assertTrue(SGFParser.saveToString(false).contains("KM[6.3]"));
  }

  /** An empty board has the komi of the previous engine again, which is the primary one again. */
  @ParameterizedTest
  @CsvSource({
    "recorded, 0.5, true", "unrecorded, 7.5, true", "chosen, 4.5, true", "empty, 7.5, true",
    "recorded, 0.5, false", "unrecorded, 7.5, false", "chosen, 4.5, false", "empty, 7.5, false"
  })
  void aSwitchThatFailsLeavesTheKomiOfTheBoard(String held, double komi, boolean running)
      throws Exception {
    if (running) target.run();
    hold(held);
    manager.switchEngine(1, true);
    assertSame(target, Lizzie.leelaz);

    // The switch gives up before the engine has the position.
    manager.afterSync.run();
    manager.afterSync = null;
    javax.swing.SwingUtilities.invokeAndWait(() -> {});

    assertSame(current, Lizzie.leelaz);
    assertEquals(komi, info().getKomi());
    assertEquals((float) komi, current.komi);
  }

  /** What an engine does when its process starts for the first time. */
  @ParameterizedTest
  @CsvSource({"recorded, 0.5", "unrecorded, 7.5", "chosen, 4.5", "empty, 6.5"})
  void aStartingEngineGivesItsKomiOnlyToAnEmptyBoard(String held, double komi) {
    hold(held);
    target.run();
    target.firstLoad = true;

    target.boardSizeForEngine(19, 19);

    assertEquals(komi, info().getKomi());
  }

  @Test
  void theKomiOfAGameDoesNotBecomeTheKomiOfNewGames() {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    target.firstLoad = true;

    manager.switchEngine(1, true);
    target.boardSizeForEngine(19, 19);

    assertEquals(0.5f, target.komi);
    assertEquals(6.5, GameInfo.DEFAULT_KOMI);
  }

  /** The first engine has the komi of the game as its own. The one in use analyzed with another. */
  @ParameterizedTest
  @CsvSource({"7.5, 0", "7.5, 2", "0.5, 0", "0.5, 2"})
  void theAnalysisStartsWithTheKomiOfTheGame(double komi, int moves) {
    use(target);
    if (moves > 0) load("(;SZ[19]KM[6.5];B[pd];W[dp])");
    // What an online room does when the server tells the komi, and the AI coach for a new game.
    info().setKomi(komi);
    assertEquals(6.5, last(target.receivedKomi));

    // What the frame does to start the analysis.
    assertTrue(Lizzie.board.resendCurrentPositionToPrimaryEngine());
    target.ponder();

    assertBothUse(komi);
    assertEquals("ponder", last(target.commands));
    // The engine is known to have it, so a game with another komi sends a command.
    assertTrue(target.syncKomiForCurrentGame(6.5));
    assertEquals(6.5, last(target.receivedKomi));
  }

  /** The engine takes no commands yet. The switch gives it the board as it is in the end. */
  @ParameterizedTest
  @CsvSource({
    "empty, true, true", "empty, false, true", "recorded, true, true", "recorded, false, true",
    "empty, true, false", "empty, false, false", "recorded, true, false", "recorded, false, false"
  })
  void theKomiTypedInTheMenuDuringTheSwitchStays(String held, boolean running, boolean spinner)
      throws Exception {
    hold(held);
    if (running) target.run();
    else whileTheEngineStarts = () -> typeKomi(4.5, spinner);
    manager.switchEngine(1, true);
    if (running) typeKomi(4.5, spinner);

    assertEquals(4.5, info().getKomi());
    assertTrue(info().changedKomi);
    manager.synchronization.run();
    assertBothUse(4.5);
    assertTrue(SGFParser.saveToString(false).contains("KM[4.5]"));
  }

  /** The previous engine takes no more commands, and the chosen one is not in its place yet. */
  @ParameterizedTest
  @CsvSource({
    "menu, true, true", "spinner, true, true", "komi dialog, true, true", "game dialog, true, true",
    "menu, false, true", "komi dialog, false, true", "game dialog, false, true",
    "menu, true, false", "komi dialog, true, false", "game dialog, true, false"
  })
  void theKomiChosenWhileThePreviousEngineQuitsStays(String where, boolean running, boolean main)
      throws Exception {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    SwitchedEngine previous = current;
    if (!main) {
      previous = new SwitchedEngine(5.5f);
      previous.run();
      manager = new DeferredSynchronizationManager(List.of(current, target, previous));
      Lizzie.engineManager = manager;
      Lizzie.config.extraMode = ExtraMode.Double_Engine;
      Lizzie.leelaz2 = previous;
      EngineManager.currentEngineNo2 = 2;
    }
    if (running) target.run();
    Lizzie.config.fastChange = false;
    List<Leelaz> engineAtTheChange = new ArrayList<>();
    whileAnEngineQuits =
        () -> {
          engineAtTheChange.add(main ? Lizzie.leelaz : Lizzie.leelaz2);
          try {
            change(where, 4.5);
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        };
    manager.switchEngine(1, main);
    assertEquals(List.of(previous), engineAtTheChange);
    manager.synchronization.run();

    assertBothUse(4.5);
    assertEquals(4.5f, Lizzie.leelaz.komi);
    assertTrue(info().changedKomi);
    assertEquals(0, current.conflictMessages + target.conflictMessages + previous.conflictMessages);
  }

  /** A server set the komi of the game to 6.5, which the analysis tells the engine by itself. */
  @ParameterizedTest
  @ValueSource(strings = {"menu", "komi dialog", "game dialog"})
  void theKomiChosenDuringAnAnalysisReachesTheEngineThatSeemsToHaveIt(String where)
      throws Exception {
    load("(;SZ[19]KM[7.5];B[pd];W[dp])");
    info().setKomi(6.5);
    assertEquals(7.5f, current.komi);
    current.isKatago = true;
    current.commandLists.addAll(
        List.of(
            "stop", "boardsize", "rectangular_boardsize", "komi", "kata-set-rules",
            "kata-get-rules", "set_position", "play", "clear_board", "kata-analyze", "loadsgf",
            "undo", "name"));
    Field discovered = Leelaz.class.getDeclaredField("endGetCommandList");
    discovered.setAccessible(true);
    discovered.set(current, true);
    var ready = new java.util.concurrent.CountDownLatch(1);
    var done = new java.util.concurrent.CountDownLatch(1);
    var lease =
        current.acquireForegroundAnalysisLease(line -> {}, own -> ready.countDown(), own -> {});
    assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
    current.sendExclusiveGtpCommand("900001 komi 6.5");
    assertEquals(6.5, last(current.receivedKomi));

    change(where, 7.5);
    assertTrue(lease.lease().release(done::countDown, done::countDown));
    assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));

    assertEquals(7.5, info().getKomi());
    assertEquals(7.5, last(current.receivedKomi));
    assertEquals(0, current.conflictMessages);
  }

  /** The commands of a restore are ready, but it waits for its turn while the komi changes. */
  @ParameterizedTest
  @CsvSource({
    "(;SZ[19]KM[7.5];B[pd];W[dp]), menu", "(;SZ[19]KM[7.5];B[pd];W[dp]), game dialog",
    "(;SZ[19]KM[6.5];B[pd];W[dp]), menu", "(;SZ[19]HA[2]KM[0.5]AB[pd][dp];W[dd]), menu"
  })
  void theKomiChosenBeforeAWaitingRestoreIsTheLastOne(String sgf, String where) throws Exception {
    load(sgf);
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    Field field = Board.class.getDeclaredField("HISTORY_RESTORE_EXECUTOR");
    field.setAccessible(true);
    var restores = (java.util.concurrent.ExecutorService) field.get(null);
    var turn = new java.util.concurrent.CountDownLatch(1);
    restores.submit(() -> turn.await(10, java.util.concurrent.TimeUnit.SECONDS));
    int sent;
    try {
      javax.swing.SwingUtilities.invokeAndWait(
          () -> Lizzie.board.resendMoveToEngine(current, false));
      change(where, 4.5);
      assertEquals(4.5, last(current.receivedKomi));
      sent = current.commands.size();
    } finally {
      turn.countDown();
    }
    restores.submit(() -> {}).get(10, java.util.concurrent.TimeUnit.SECONDS);

    assertTrue(current.commands.size() > sent);
    assertEquals(4.5, info().getKomi());
    assertEquals(4.5, last(current.receivedKomi));
    assertEquals(4.5f, current.komi);
  }

  /** A server tells the komi just after the commands of the restore were made with the old one. */
  @ParameterizedTest
  @CsvSource({
    "(;SZ[19]KM[0.5];B[pd];W[dp]), false", "(;SZ[19]HA[2]KM[0.5]AB[pd][dp];W[dd]), false",
    "(;SZ[19]KM[0.5];B[pd];W[dp];AB[dd]), true", "(;SZ[19]KM[0.5]AB[pd];B[dp];W[dd];AE[pd]), true"
  })
  void theKomiThatChangesWhileARestoreIsPreparedIsTheLastOne(String sgf, boolean goesBack)
      throws Exception {
    load(sgf);
    while (Lizzie.board.nextMove(false)) {}
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    current.receivedKomi.clear();
    boolean[] changed = {false};
    current.whileARestoreIsPrepared =
        () -> {
          changed[0] = true;
          info().setKomi(4.5);
        };

    if (goesBack) Lizzie.board.previousMove(false);
    else Lizzie.board.resendMoveToEngine(current, false);

    assertTrue(changed[0]);
    assertEquals(List.of(0.5, 4.5), current.receivedKomi);
    assertEquals(4.5f, current.komi);
  }

  /** Nothing would give the new komi to an engine that is busy with something else. */
  @ParameterizedTest
  @CsvSource({
    "menu, false", "spinner, false", "komi dialog, false", "game dialog, false",
    "menu, true", "spinner, true", "komi dialog, true", "game dialog, true"
  })
  void theKomiStaysWhileAnEngineCannotFollow(String where, boolean secondary) throws Exception {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    if (secondary) usePair();
    SwitchedEngine busy = secondary ? target : current;
    current.receivedKomi.clear();
    target.receivedKomi.clear();
    var reservation = reserveElsewhere(busy);
    try {
      change(where, 4.5);

      assertEquals(0.5, info().getKomi());
      assertFalse(info().changedKomi);
      // An online room tells by the choice whether the komi is for its game.
      assertNull(info().komiChoice());
      assertEquals("0.5", LizzieFrame.menu.txtKomi.getText());
      assertEquals(List.of(), current.receivedKomi);
      assertEquals(List.of(), target.receivedKomi);
      assertEquals(1, busy.conflictMessages);
    } finally {
      reservation.close();
    }

    change(where, 4.5);

    assertEquals(4.5, info().getKomi());
    assertTrue(info().changedKomi);
    assertEquals(List.of(4.5), current.receivedKomi);
    assertEquals(secondary ? List.of(4.5) : List.of(), target.receivedKomi);
  }

  /** A benchmark engine takes no commands. The other one still has to follow the game. */
  @ParameterizedTest
  @CsvSource({
    "menu, true", "komi dialog, true", "game dialog, true",
    "menu, false", "komi dialog, false", "game dialog, false"
  })
  void theKomiReachesTheEngineBesideABenchmark(String where, boolean benchmarkIsPrimary)
      throws Exception {
    load("(;SZ[19]KM[7.5];B[pd];W[dp])");
    usePair();
    SwitchedEngine benchmark = benchmarkIsPrimary ? current : target;
    SwitchedEngine other = benchmarkIsPrimary ? target : current;
    benchmark.benchmark = true;
    current.receivedKomi.clear();
    target.receivedKomi.clear();
    var reservation = reserveElsewhere(other);
    try {
      change(where, 4.5);
      assertEquals(7.5, info().getKomi());
      assertEquals(List.of(), other.receivedKomi);
      assertEquals(1, other.conflictMessages + benchmark.conflictMessages);
    } finally {
      reservation.close();
    }

    change(where, 4.5);

    assertEquals(4.5, info().getKomi());
    assertTrue(SGFParser.saveToString(false).contains("KM[4.5]"));
    assertEquals(List.of(4.5), other.receivedKomi);
    assertEquals(4.5f, other.komi);
    assertEquals(List.of(), benchmark.receivedKomi);
  }

  /** The restore of the primary engine goes on just when the secondary refuses the komi. */
  @ParameterizedTest
  @ValueSource(strings = {"menu", "komi dialog", "game dialog"})
  void aRestoreNeverSendsAKomiThatIsRefused(String where) throws Exception {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    Field field = Board.class.getDeclaredField("HISTORY_RESTORE_EXECUTOR");
    field.setAccessible(true);
    var restores = (java.util.concurrent.ExecutorService) field.get(null);
    var turn = new java.util.concurrent.CountDownLatch(1);
    restores.submit(() -> turn.await(10, java.util.concurrent.TimeUnit.SECONDS));
    java.util.concurrent.Future<?> restored;
    try {
      javax.swing.SwingUtilities.invokeAndWait(
          () -> Lizzie.board.resendMoveToEngine(current, false));
      restored = restores.submit(() -> {});
      usePair();
      current.receivedKomi.clear();
      target.receivedKomi.clear();
      var reservation = reserveElsewhere(target);
      try {
        Lizzie.board.getHistory().setGameInfo(
            new GameInfo() {
              {
                super.setKomiNoMenu(0.5);
              }

              /** The komi would be put back here. The restore needs the lock of the board. */
              @Override
              public synchronized void setKomiNoMenu(double komi) {
                if (komi == 0.5 && !Thread.holdsLock(Lizzie.board)) {
                  turn.countDown();
                  try {
                    restored.get(10, java.util.concurrent.TimeUnit.SECONDS);
                  } catch (Exception failure) {
                    throw new AssertionError(failure);
                  }
                }
                super.setKomiNoMenu(komi);
              }
            });
        change(where, 4.5);
      } finally {
        reservation.close();
      }
    } finally {
      turn.countDown();
    }
    restored.get(10, java.util.concurrent.TimeUnit.SECONDS);

    assertEquals(0.5, info().getKomi());
    assertFalse(info().changedKomi);
    assertEquals(java.util.Set.of(0.5), java.util.Set.copyOf(current.receivedKomi));
    assertEquals(0.5f, current.komi);
    assertEquals(List.of(), target.receivedKomi);
  }

  /** Text that was pasted can be any number. An engine that starts would not refuse it at once. */
  @ParameterizedTest
  @CsvSource({
    "Infinity, true", "-Infinity, true", "NaN, true", "7.25, true", "400.5, true", "-400.5, true",
    "Infinity, false", "-Infinity, false", "NaN, false", "7.25, false", "400.5, false",
    "-400.5, false"
  })
  void aKomiThatNoEngineTakesChangesNothing(double komi, boolean switching) throws Exception {
    load("(;SZ[19]KM[0.5];B[pd];W[dp])");
    if (switching) {
      target.run();
      manager.switchEngine(1, true);
    }
    current.receivedKomi.clear();
    target.receivedKomi.clear();
    for (String where : List.of("menu", "spinner", "game dialog")) {
      change(where, komi);

      assertEquals(0.5, info().getKomi());
      assertFalse(info().changedKomi);
      assertEquals("0.5", LizzieFrame.menu.txtKomi.getText());
      assertTrue(SGFParser.saveToString(false).contains("KM[0.5]"));
    }
    if (switching) manager.synchronization.run();
    assertFalse(current.receivedKomi.contains(komi));
    assertFalse(target.receivedKomi.contains(komi));
  }

  /** Those of a record are not chosen by the user, and stay as they are. */
  @ParameterizedTest
  @ValueSource(doubles = {-400, -0.5, 0, 7, 400})
  void theUserMayChooseEveryKomiThatKataGoTakes(double komi) throws Exception {
    load("(;SZ[19]KM[6.3];B[pd];W[dp])");
    assertEquals(6.3, info().getKomi());

    change("menu", komi);

    assertEquals(komi, info().getKomi());
    assertEquals(komi, last(current.receivedKomi));
  }

  private static void typeKomi(double komi, boolean spinner) {
    try {
      var apply = Menu.class.getDeclaredMethod("applyOrdinaryKomi", double.class, boolean.class);
      apply.setAccessible(true);
      apply.invoke(null, komi, spinner);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private void change(String where, double komi) throws Exception {
    switch (where) {
      case "menu" -> typeKomi(komi, false);
      case "spinner" -> typeKomi(komi, true);
      case "komi dialog" -> {
        featurecat.lizzie.gui.SetKomi dialog = headless(HeadlessSetKomi.class);
        text(dialog, "textFieldKomi").setText(String.valueOf(komi));
        var apply = featurecat.lizzie.gui.SetKomi.class.getDeclaredMethod("applyChange");
        apply.setAccessible(true);
        apply.invoke(dialog);
      }
      case "game dialog" -> {
        HeadlessGameInfoDialog dialog = headless(HeadlessGameInfoDialog.class);
        dialog.setGameInfo(info());
        text(dialog, "textFieldKomi").setText(String.valueOf(komi));
        dialog.apply();
      }
      default -> throw new IllegalArgumentException(where);
    }
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  private static final class HeadlessSetKomi extends featurecat.lizzie.gui.SetKomi {
    @Override
    public void setVisible(boolean visible) {}
  }

  /** The reservation belongs to the thread that makes it, which is not the one of the menu. */
  private static Leelaz.EngineModeReservation reserveElsewhere(Leelaz engine) throws Exception {
    return java.util.concurrent.CompletableFuture.supplyAsync(engine::beginEngineModeReservation)
        .get(5, java.util.concurrent.TimeUnit.SECONDS);
  }

  /** An engine that was chosen earlier and analyzes with its own komi. */
  private void use(SwitchedEngine engine) {
    engine.run();
    Lizzie.setPrimaryEngine(engine);
    EngineManager.currentEngineNo = 1;
    info().setKomi(engine.orikomi);
    engine.sendCommand("komi " + engine.orikomi);
  }

  private void usePair() {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    target.run();
    Lizzie.leelaz2 = target;
    EngineManager.currentEngineNo2 = 1;
  }

  private static <T> T last(List<T> values) {
    return values.get(values.size() - 1);
  }

  private void assertBothUse(double komi) {
    assertEquals(komi, info().getKomi());
    assertEquals((float) komi, target.komi);
    // An engine that starts gets its komi at the start, which the fake process skips.
    if (!target.receivedKomi.isEmpty()) {
      assertEquals(komi, target.receivedKomi.get(target.receivedKomi.size() - 1));
    }
  }

  private static GameInfo info() {
    return Lizzie.board.getHistory().getGameInfo();
  }

  private static void hold(String held) {
    switch (held) {
      case "recorded" -> load("(;SZ[19]KM[0.5];B[pd];W[dp])");
      case "unrecorded" -> load("(;SZ[19];B[pd];W[dp])");
      case "opening" -> load("(;SZ[19]KM[0.5]TR[cc]C[Opening])");
      case "opening without a komi" -> load("(;SZ[19]PB[Black]C[Opening])");
      case "chosen" -> chooseKomi(4.5);
      case "empty" -> {}
      default -> throw new IllegalArgumentException(held);
    }
  }

  /** What starting the score does, without its window. */
  private static ShownScore showScore() throws Exception {
    var group = new featurecat.lizzie.rules.GroupInfo();
    Field stones = group.getClass().getDeclaredField("oriStones");
    stones.setAccessible(true);
    stones.set(group, Lizzie.board.getData().stones);
    group.groupStatus =
        new featurecat.lizzie.rules.GroupStatus[Board.boardWidth][Board.boardHeight];
    for (var column : group.groupStatus) {
      java.util.Arrays.setAll(column, y -> new featurecat.lizzie.rules.GroupStatus());
    }
    ShownScore score = RulesLayerTestHarness.allocate(ShownScore.class);
    group.scoreResult = score;
    Lizzie.board.boardGroupInfo = group;
    Lizzie.frame.isInScoreMode = true;
    Lizzie.board.showGroupResult();
    assertTrue(score.shown);
    return score;
  }

  private static final class ShownScore extends featurecat.lizzie.gui.ScoreResult {
    private boolean shown;

    private ShownScore() {
      super(null);
    }

    @Override
    public void setScore(int a, int b, int c, int d, int e, int f, double komi) {}

    @Override
    public boolean isVisible() {
      return shown;
    }

    @Override
    public void setVisible(boolean visible) {
      shown = visible;
    }
  }

  private static void load(String sgf) {
    assertTrue(SGFParser.loadFromString(sgf, false));
  }

  /** A connected screen reader. Its process lives on while the user opens other games. */
  private static ReadBoard runScreenReader() throws Exception {
    ReadBoard reader = RulesLayerTestHarness.allocate(ReadBoard.class);
    reader.process = new LivingProcess();
    setField(reader, "conflictTracker", new SyncConflictTracker());
    setField(reader, "historyJumpTracker", new SyncHistoryJumpTracker());
    setField(reader, "localNavigationTracker", new SyncLocalNavigationTracker());
    Lizzie.frame.readBoard = reader;
    return reader;
  }

  private static void setField(ReadBoard reader, String name, Object value) throws Exception {
    set(ReadBoard.class, reader, name, value);
  }

  private static void set(Class<?> type, Object owner, String name, Object value)
      throws Exception {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    field.set(owner, value);
  }

  /** The file menu opens a file without telling the engine, which gets the position afterwards. */
  private static void open(Path folder, String sgf) throws Exception {
    Path file = Files.writeString(folder.resolve("game.sgf"), sgf);
    assertTrue(SGFParser.load(file.toString(), false, false));
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
  }

  private static void applyGameInfo(String komi) throws Exception {
    HeadlessGameInfoDialog dialog = headless(HeadlessGameInfoDialog.class);
    dialog.setGameInfo(info());
    text(dialog, "textFieldKomi").setText(komi);
    dialog.apply();
    assertEquals(Double.parseDouble(komi), info().getKomi());
  }

  /** A dialog with its input controls, but without the window that needs a screen. */
  private static <T extends Window> T headless(Class<T> type) throws Exception {
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    T dialog = type.cast(((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(type));
    for (Field field : type.getSuperclass().getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers())) continue;
      field.setAccessible(true);
      Class<?> control = field.getType();
      if (JCheckBox.class.isAssignableFrom(control)) {
        field.set(dialog, control.getConstructor().newInstance());
      } else if (JTextField.class.isAssignableFrom(control)) {
        field.set(dialog, control.getConstructor().newInstance());
        ((JTextField) field.get(dialog)).setText("0");
      } else if (JComboBox.class.isAssignableFrom(control)) {
        JComboBox<Object> box = new featurecat.lizzie.gui.JFontComboBox<>();
        box.addItem("0");
        box.addItem("1");
        field.set(dialog, box);
      } else if (control == java.util.ResourceBundle.class) {
        field.set(dialog, Lizzie.resourceBundle);
      }
    }
    return dialog;
  }

  private static Object read(Window dialog, String name) throws Exception {
    Field field = dialog.getClass().getSuperclass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(dialog);
  }

  private static JTextField text(Window dialog, String name) throws Exception {
    return (JTextField) read(dialog, name);
  }

  private static final class HeadlessNewGameDialog extends NewGameDialog {
    private HeadlessNewGameDialog() {
      super(null);
    }

    @Override
    public void setVisible(boolean visible) {}
  }

  private static final class HeadlessOnlineDialog extends OnlineDialog {
    private HeadlessOnlineDialog() {
      super(null);
    }

    @Override
    public void setVisible(boolean visible) {}
  }

  private static final class HeadlessGameInfoDialog extends GameInfoDialog {
    @Override
    public void setVisible(boolean visible) {}
  }

  private static void chooseKomi(double komi) {
    info().setKomi(komi);
    info().changeKomi();
  }

  private static final class LivingProcess extends Process {
    @Override
    public java.io.OutputStream getOutputStream() {
      return java.io.OutputStream.nullOutputStream();
    }

    @Override
    public java.io.InputStream getInputStream() {
      return java.io.InputStream.nullInputStream();
    }

    @Override
    public java.io.InputStream getErrorStream() {
      return java.io.InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      return exitValue();
    }

    @Override
    public int exitValue() {
      throw new IllegalThreadStateException("still running");
    }

    @Override
    public void destroy() {}
  }

  private static final class DeferredSynchronizationManager extends EngineManager {
    private final java.util.concurrent.CountDownLatch requested =
        new java.util.concurrent.CountDownLatch(1);
    private volatile Runnable synchronization;
    private volatile Runnable afterSync;

    private DeferredSynchronizationManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void synchronizeEngineWhenReady(
        Leelaz engine, Runnable synchronization, Runnable afterSync) {
      assertNull(this.synchronization);
      this.synchronization = synchronization;
      this.afterSync = afterSync;
      requested.countDown();
    }
  }

  private final class SwitchedEngine extends Leelaz {
    private final List<Double> receivedKomi = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<String> commands = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile int conflictMessages;
    private volatile boolean benchmark;
    private volatile Runnable whileARestoreIsPrepared;
    private ExactSnapshotRestoreProtocolFixture.Transport transport;

    private SwitchedEngine(float ownKomi) throws IOException {
      super("");
      width = height = oriWidth = oriHeight = 19;
      komi = orikomi = ownKomi;
    }

    @Override
    ExclusiveGtpLifecycleReservation beginExclusiveGtpLifecycleReservation(Object owner) {
      Runnable action = whileTheSwitchIsPrepared;
      whileTheSwitchIsPrepared = null;
      if (action != null) action.run();
      return super.beginExclusiveGtpLifecycleReservation(owner);
    }

    @Override
    public PositionRestore capturePositionRestore(Leelaz mirror) {
      Runnable action = whileARestoreIsPrepared;
      whileARestoreIsPrepared = null;
      if (action != null) action.run();
      return super.capturePositionRestore(mirror);
    }

    @Override
    public boolean hasGtpCapability() {
      return !benchmark && super.hasGtpCapability();
    }

    @Override
    void showExclusiveGtpConflictMessage() {
      conflictMessages++;
    }

    /** An analysis that has the engine reads the answers itself. */
    private void answerTheAnalysis(String numberedCommand) {
      try {
        var dispatch = Leelaz.class.getDeclaredMethod("dispatchExclusiveGtpLine", String.class);
        dispatch.setAccessible(true);
        dispatch.invoke(this, "=" + numberedCommand.split(" ")[0]);
        dispatch.invoke(this, "");
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    }

    private void run() {
      transport = ExactSnapshotRestoreProtocolFixture.install(
          this,
          true,
          command -> {
            commands.add(command);
            if (command.equals("quit") && whileAnEngineQuits != null) {
              Runnable action = whileAnEngineQuits;
              whileAnEngineQuits = null;
              action.run();
            }
            if (command.startsWith("komi ")) {
              receivedKomi.add(Double.valueOf(command.substring("komi ".length())));
            } else if (command.startsWith("loadsgf ")) {
              // A game with setup stones reaches the engine as a file, with its komi.
              String sgf = Files.readString(Path.of(command.substring("loadsgf ".length())));
              Matcher komi = Pattern.compile("KM\\[([^\\]]*)\\]").matcher(sgf);
              assertTrue(komi.find(), sgf);
              receivedKomi.add(Double.valueOf(komi.group(1)));
            }
            if (hasExclusiveGtpLease()) {
              String numbered = last(transport.rawCommands());
              new Thread(() -> answerTheAnalysis(numbered)).start();
              return null;
            }
            return ExactSnapshotRestoreProtocolFixture.Response.success();
          });
      started = true;
      isLoaded = true;
    }

    @Override
    public void startEngine(int index) {
      if (whileTheEngineStarts != null) whileTheEngineStarts.run();
      run();
      // The fake process skips the rule of a real start, which the first board size also applies.
      if (this == Lizzie.leelaz) {
        firstLoad = true;
        boardSizeForEngine(width, height);
      }
    }

    @Override
    public void ponder() {
      commands.add("ponder");
    }
  }
}
