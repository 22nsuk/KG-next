package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.gui.NewAnaGameDialog;
import featurecat.lizzie.gui.NewGameDialog;
import featurecat.lizzie.gui.SubBoardRenderer;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import java.awt.Window;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The dialogs of a new game choose another engine. Only the windows and processes are fake. */
class NewGameOtherEngineTest {
  private final EngineManager previousManager = Lizzie.engineManager;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private final int previousEngineNo = EngineManager.currentEngineNo;
  private final int previousEngineNo2 = EngineManager.currentEngineNo2;
  private final boolean previousEmpty = EngineManager.isEmpty;
  private final SubBoardRenderer previousSubBoardRenderer = LizzieFrame.subBoardRenderer;
  private final GtpConsolePane previousConsole = Lizzie.gtpConsole;
  private final double previousDefaultKomi = GameInfo.DEFAULT_KOMI;
  private RulesLayerTestHarness rules;
  private AutoCloseable toolbar;
  private PlayingEngine current;
  private PlayingEngine chosen;
  private GameFrame frame;

  @BeforeEach
  void openGame() throws Exception {
    rules = RulesLayerTestHarness.open(19);
    toolbar = rules.installIdleToolbar();
    fillControls(LizzieFrame.toolbar, LizzieFrame.toolbar.getClass());
    fill(LizzieFrame.menu, Menu.class, "chkWRN", "txtWRN", "byoyomiTime");
    Lizzie.config.fastChange = true;
    Lizzie.config.extraMode = ExtraMode.Normal;
    Lizzie.config.persisted = new JSONObject().put("ui-persist", new JSONObject());
    Lizzie.config.uiConfig = new JSONObject();
    Lizzie.config.leelazConfig = new JSONObject();
    Lizzie.config.txtKataEngineWRN = "0";
    LizzieFrame.subBoardRenderer = new SubBoardRenderer(false);
    Lizzie.gtpConsole = RulesLayerTestHarness.allocate(GtpConsolePane.class);
    Menu.engineMenu = new JFontMenu();
    frame = RulesLayerTestHarness.allocate(GameFrame.class);
    frame.allowPlaceStone = true;
    Lizzie.frame = frame;
    RulesLayerTestHarness.stopBackgroundEngineSync(frame);
    current = new PlayingEngine();
    chosen = new PlayingEngine();
    Lizzie.engineManager = new QuietEngineManager(List.of(current, chosen));
    current.comeUp();
    Lizzie.setPrimaryEngine(current);
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
    Lizzie.board.place(15, 3);
    Lizzie.board.place(3, 15);
    Lizzie.board.place(15, 15);
    SwingUtilities.invokeAndWait(() -> {});
    current.commands.clear();
  }

  @AfterEach
  void closeGame() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          frame.isPlayingAgainstLeelaz = false;
          frame.isAnaPlayingAgainstLeelaz = false;
        });
    // A start that is still waiting sees at its next look that there is no game any more.
    await("the pending start to end", () -> !frame.isHumanGameStartPending());
    toolbar.close();
    rules.close();
    LizzieFrame.subBoardRenderer = previousSubBoardRenderer;
    Lizzie.engineManager = previousManager;
    Lizzie.gtpConsole = previousConsole;
    Menu.engineMenu = previousEngineMenu;
    EngineManager.isEmpty = previousEmpty;
    EngineManager.currentEngineNo = previousEngineNo;
    EngineManager.currentEngineNo2 = previousEngineNo2;
    GameInfo.DEFAULT_KOMI = previousDefaultKomi;
  }

  /** The engine plays black, or white after three stones or in the game that goes on. */
  @ParameterizedTest(name = "{0}, {1}, {2}")
  @CsvSource({
    "genmove, running, new", "genmove, starting, new",
    "genmove, running, handicap", "genmove, starting, handicap",
    "genmove, running, go on", "genmove, starting, go on",
    "analysis, running, new", "analysis, starting, new",
    "analysis, running, handicap", "analysis, starting, handicap",
    "analysis, running, go on", "analysis, starting, go on",
    "genmove, current, new", "genmove, current, handicap", "genmove, current, go on",
    "analysis, current, new", "analysis, current, handicap", "analysis, current, go on"
  })
  void theGameStartsWithTheChosenEngine(String mode, String state, String kind) throws Exception {
    PlayingEngine player = state.equals("current") ? current : chosen;
    if (state.equals("running")) chosen.comeUp();

    pressOk(mode, player, kind);
    if (state.equals("starting")) {
      Thread.sleep(300);
      assertTheGameWaits();
      chosen.comeUp();
    }

    String firstMove =
        kind.equals("handicap")
            ? "fixed_handicap 3"
            : mode.equals("analysis") ? "ponder" : kind.equals("new") ? "genmove b" : "genmove w";
    await(firstMove, () -> player.commands.contains(firstMove));
    SwingUtilities.invokeAndWait(() -> {});
    assertSame(player, Lizzie.leelaz);
    assertEquals(0, frame.notices);
    assertEquals(mode.equals("genmove"), frame.isPlayingAgainstLeelaz);
    assertEquals(mode.equals("analysis"), frame.isAnaPlayingAgainstLeelaz);
    assertEquals(kind.equals("go on") ? 3 : 0, movesOnTheBoard());
    assertEquals(0.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    assertTrue(Lizzie.board.getHistory().getGameInfo().changedKomi);
    List<String> komi = player.commands.stream().filter(c -> c.startsWith("komi ")).toList();
    assertEquals("komi 0.5", komi.get(komi.size() - 1));
    if (mode.equals("genmove")) {
      int clock = lastIndexOf(player, "time_settings");
      assertTrue(clock >= 0 && clock < player.commands.indexOf(firstMove), player.commands::toString);
    }
    if (player == chosen) {
      for (String gameCommand : List.of("time_settings", "genmove", "fixed_handicap", "ponder")) {
        assertEquals(-1, lastIndexOf(current, gameCommand), current.commands::toString);
      }
    }
  }

  /** Its first request already belongs to the game. Handicap stones arrive after the request. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "running, new", "starting, new", "current, new",
    "running, handicap", "starting, handicap", "current, handicap",
    "running, go on", "starting, go on", "current, go on"
  })
  void theFirstMoveOfTheChosenEngineIsPlaced(String state, String kind) throws Exception {
    PlayingEngine player = state.equals("current") ? current : chosen;
    if (state.equals("running")) chosen.comeUp();
    pressOk("genmove", player, kind);
    if (state.equals("starting")) chosen.comeUp();
    String request = kind.equals("new") ? "genmove b" : "genmove w";
    await(request, () -> player.commands.contains(request));
    SwingUtilities.invokeAndWait(() -> {});
    int before = movesOnTheBoard();

    if (kind.equals("handicap")) player.replies("fixed_handicap 3", "D4 Q16 D16");
    player.replies(request, "K10");

    await("the move of the engine", () -> movesOnTheBoard() == before + 1);
    assertEquals(
        kind.equals("new") ? Stone.BLACK : Stone.WHITE,
        Lizzie.board.getHistory().getStones()[Board.getIndex(9, 9)]);
    long stones =
        java.util.Arrays.stream(Lizzie.board.getHistory().getStones())
            .filter(stone -> stone != Stone.EMPTY)
            .count();
    assertEquals(kind.equals("new") ? 1 : 4, stones);
    assertEquals(1, player.commands.stream().filter(c -> c.startsWith("genmove")).count());
  }

  /** The restore that undoes the last move would take the stones that the engine has just set up. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "genmove, goes on", "analysis, goes on", "genmove, is stopped", "analysis, is stopped"
  })
  void aHandicapGameWaitsForTheMoveOfTheLastGame(String mode, String next) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          frame.isPlayingAgainstLeelaz = true;
          frame.playerIsBlack = true;
          current.genmove("W");
          frame.isPlayingAgainstLeelaz = false;
        });
    await("the last request", () -> current.commands.contains("genmove W"));
    pressOk(mode, current, "handicap");
    Thread.sleep(1500);
    assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
    boolean stopped = next.equals("is stopped");
    if (stopped) SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);

    current.replies("genmove W", "K10");
    if (stopped) {
      Thread.sleep(2500);
      assertEquals(-1, lastIndexOf(current, "fixed_handicap"), current.commands::toString);
      assertTrue(frame.allowPlaceStone);
      return;
    }
    await("the stones", () -> current.commands.contains("fixed_handicap 3"));
    assertFalse(current.holdsUnusedMove);
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    await("the stones on the board", () -> Lizzie.board.hasStartStone);
    assertEquals(
        3,
        java.util.Arrays.stream(Lizzie.board.getHistory().getStones())
            .filter(stone -> stone == Stone.BLACK)
            .count());
  }

  @Test
  void onlyTheReplyToItsOwnRequestNamesTheHandicapStones() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          Lizzie.board.clear(false);
          assertTrue(current.genmove("b", true));
          current.sendCommand("fixed_handicap 3");
        });
    Lizzie.board.hasStartStone = false;
    current.replies("genmove b", "K10");
    assertFalse(Lizzie.board.hasStartStone);
    current.replies("fixed_handicap 3", "D4 Q16 D16");
    assertTrue(Lizzie.board.hasStartStone);
  }

  /** A game that goes on keeps its size. Any other ends, so what was on its board does not count. */
  @ParameterizedTest(name = "{0}, {1}, {2}")
  @CsvSource({
    "genmove, running, moves", "genmove, starting, moves",
    "genmove, running, names", "genmove, starting, names",
    "genmove, running, comment", "genmove, starting, comment",
    "genmove, running, nothing", "genmove, starting, nothing",
    "genmove, running, go on", "genmove, starting, go on",
    "analysis, running, moves", "analysis, starting, moves",
    "analysis, running, names", "analysis, starting, names",
    "analysis, running, comment", "analysis, starting, comment",
    "analysis, running, nothing", "analysis, starting, nothing",
    "analysis, running, go on", "analysis, starting, go on"
  })
  void theGameHasTheSizeOfTheEngineThatWasChosenForIt(String mode, String state, String before)
      throws Exception {
    boolean goesOn = before.equals("go on");
    chosen.width = chosen.height = chosen.oriWidth = chosen.oriHeight = 13;
    SwingUtilities.invokeAndWait(
        () -> {
          if (!goesOn && !before.equals("moves")) Lizzie.board.clear(false);
          // The app leaves its names when a game is stopped before the first move.
          if (before.equals("names")) {
            Lizzie.board.getHistory().getGameInfo().setPlayerBlack("me");
          }
          if (before.equals("comment")) {
            Lizzie.board.getHistory().getStart().getData().comment = "my note";
          }
        });
    if (state.equals("running")) chosen.comeUp();

    pressOk(mode, chosen, goesOn ? "go on" : "new");
    if (state.equals("starting")) {
      Thread.sleep(300);
      // Only an empty board takes the size at once. A game may still be given up.
      assertEquals(before.equals("nothing") ? 13 : 19, Board.boardWidth);
      chosen.comeUp();
    }

    String firstMove =
        mode.equals("analysis") ? "ponder" : goesOn ? "genmove w" : "genmove b";
    await(firstMove, () -> chosen.commands.contains(firstMove));
    SwingUtilities.invokeAndWait(() -> {});
    // An analysis game gets its names when it begins. The resize may not start a search before that.
    assertEquals(
        "engine",
        goesOn
            ? Lizzie.board.getHistory().getGameInfo().getPlayerWhite()
            : Lizzie.board.getHistory().getGameInfo().getPlayerBlack());
    int size = goesOn ? 19 : 13;
    assertEquals(size, Board.boardWidth);
    assertEquals(size, Board.boardHeight);
    assertEquals(size, chosen.width);
    assertEquals(size, chosen.height);
    List<String> sizes =
        chosen.commands.stream().filter(c -> c.startsWith("boardsize ")).toList();
    // An engine that starts has its own size already.
    if (!sizes.isEmpty()) assertEquals("boardsize " + size, sizes.get(sizes.size() - 1));
    assertEquals(goesOn ? 3 : 0, movesOnTheBoard());
    assertEquals("", Lizzie.board.getHistory().getStart().getData().comment);
    assertEquals(0.5, Lizzie.board.getHistory().getGameInfo().getKomi());
    List<String> komi = chosen.commands.stream().filter(c -> c.startsWith("komi ")).toList();
    assertEquals("komi 0.5", komi.get(komi.size() - 1));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "genmove, the switch fails", "analysis, the switch fails",
    "genmove, another switch", "analysis, another switch",
    "genmove, another game", "analysis, another game",
    "genmove, stopped", "analysis, stopped"
  })
  void aGameWhoseSwitchDidNotLeadToItIsNotStarted(String mode, String event) throws Exception {
    pressOk(mode, chosen, "new");
    Thread.sleep(300);
    assertTheGameWaits();

    switch (event) {
      case "the switch fails" -> chosen.fail();
      case "another switch" ->
          // On the event thread, so that the game cannot start in between.
          SwingUtilities.invokeAndWait(
              () -> {
                chosen.comeUp();
                await("the first switch", () -> phase() == EngineManager.EngineSwitchUiPhase.ACTIVE);
                await(
                    "the switch back",
                    () ->
                        Lizzie.engineManager.switchEngineTrackedIfAvailable(0, true).isPresent());
              });
      case "another game" ->
          SwingUtilities.invokeAndWait(
              () -> assertTrue(SGFParser.loadFromString("(;SZ[19]KM[7.5];B[aa];W[bb];B[cc])", false)));
      case "stopped" ->
          SwingUtilities.invokeAndWait(() -> assertTrue(frame.stopAiPlayingAndPolicy()));
      default -> throw new IllegalArgumentException(event);
    }

    await("the start to be given up", () -> !frame.isHumanGameStartPending());
    if (event.equals("stopped") || event.equals("another game")) chosen.comeUp();
    Thread.sleep(1500);
    SwingUtilities.invokeAndWait(() -> {});
    assertNoGame(event.equals("stopped") ? 0 : 1);
    assertEquals(3, movesOnTheBoard());
  }

  /** The switch has led to the game, which waits a second before its first move. */
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({"genmove, another switch", "genmove, stopped", "analysis, stopped"})
  void aGameThatIsEndedBeforeItsFirstMoveMakesNone(String mode, String event) throws Exception {
    boolean stopped = event.equals("stopped");
    chosen.comeUp();
    pressOk(mode, chosen, "new");
    await("the empty board", () -> movesOnTheBoard() == 0);
    // What the switch still asks of the event thread would otherwise unlock the breadth again.
    Thread.sleep(200);
    SwingUtilities.invokeAndWait(() -> {});

    SwingUtilities.invokeAndWait(
        () -> {
          assertFalse(frame.allowPlaceStone);
          // An engine event can ask for this at any time.
          LizzieFrame.menu.refreshBreadthAdmission();
          assertEquals(mode.equals("analysis"), breadth().isEnabled());
          if (stopped) {
            frame.stopAiPlayingAndPolicy();
            assertTrue(frame.allowPlaceStone);
          } else Lizzie.engineManager.switchEngine(0, true);
        });

    await("the start to be given up", () -> !frame.isHumanGameStartPending());
    Thread.sleep(1500);
    SwingUtilities.invokeAndWait(() -> {});
    assertNoGame(stopped ? 0 : 1);
  }

  @ParameterizedTest
  @CsvSource({"current", "running", "starting"})
  void anAnalysisGameTurnsOffTheBreadthOfItsEngineOnly(String state) throws Exception {
    Lizzie.config.disableWRNInGame = true;
    current.isKatago = chosen.isKatago = true;
    current.breadth = 0.5;
    chosen.breadth = 0.3;
    PlayingEngine player = state.equals("current") ? current : chosen;
    if (state.equals("running")) chosen.comeUp();
    pressOk("analysis", player, "new");
    if (state.equals("starting")) {
      Thread.sleep(300);
      assertTheGameWaits();
      chosen.comeUp();
    }
    await("the game", () -> player.commands.contains("ponder"));
    int off = player.commands.indexOf("kata-set-param analysisWideRootNoise 0");
    assertTrue(off >= 0 && off < player.commands.indexOf("ponder"), player.commands::toString);
    assertEquals(player == current ? 0 : 0.5, current.breadth);
    assertEquals(player == chosen ? 0 : 0.3, chosen.breadth);

    SwingUtilities.invokeAndWait(frame::stopAiPlayingAndPolicy);
    await("the breadth", () -> player.breadth != 0);
    SwingUtilities.invokeAndWait(() -> {});
    SwingUtilities.invokeAndWait(() -> {});
    assertEquals(0.5, current.breadth);
    assertEquals(0.3, chosen.breadth);
    assertTrue(breadth().isEnabled());
    assertTrue(Lizzie.config.chkKataEngineWRN);
    assertEquals(String.valueOf(player.breadth), Lizzie.config.txtKataEngineWRN);
  }

  private void pressOk(String mode, PlayingEngine engine, String kind) throws Exception {
    boolean genmove = mode.equals("genmove");
    Window dialog =
        genmove
            ? RulesLayerTestHarness.allocate(HeadlessNewGameDialog.class)
            : RulesLayerTestHarness.allocate(HeadlessAnalysisGameDialog.class);
    Class<?> type = genmove ? NewGameDialog.class : NewAnaGameDialog.class;
    fillControls(dialog, type);
    field(type, "resourceBundle").set(dialog, Lizzie.resourceBundle);
    field(type, "cancelled").set(dialog, true);
    field(type, "gameInfo").set(dialog, new GameInfo());
    ((JComboBox<?>) field(type, "engine").get(dialog)).setSelectedIndex(engine == current ? 0 : 1);
    ((JComboBox<?>) field(type, "checkBoxPlayerIsBlack").get(dialog))
        .setSelectedIndex(kind.equals("handicap") || kind.equals("go on") ? 0 : 1);
    ((JComboBox<?>) field(type, "textFieldHandicap").get(dialog))
        .setSelectedIndex(kind.equals("handicap") ? 3 : 0);
    ((JCheckBox) field(type, "checkContinuePlay").get(dialog)).setSelected(kind.equals("go on"));
    ((JTextField) field(type, "textFieldKomi").get(dialog)).setText("0.5");
    ((JTextField) field(type, "textTime").get(dialog)).setText("2");
    if (genmove) frame.newGame = (NewGameDialog) dialog;
    else {
      ((JCheckBox) field(type, "chkUseTime").get(dialog)).setSelected(true);
      frame.analysisGame = (NewAnaGameDialog) dialog;
    }
    SwingUtilities.invokeAndWait(genmove ? frame::startNewGame : frame::startAnalyzeGameDialog);
  }

  private void assertTheGameWaits() throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          assertTrue(frame.isHumanGameStartPending());
          assertEquals(3, movesOnTheBoard());
          Lizzie.board.place(9, 9);
          assertEquals(3, movesOnTheBoard(), "no move may be played meanwhile");
        });
  }

  private void assertNoGame(int notices) {
    assertEquals(notices, frame.notices);
    assertFalse(frame.isPlayingAgainstLeelaz);
    assertFalse(frame.isAnaPlayingAgainstLeelaz);
    assertTrue(frame.allowPlaceStone);
    assertTrue(breadth().isEnabled());
    for (PlayingEngine engine : List.of(current, chosen)) {
      for (String gameCommand : List.of("time_settings", "genmove", "ponder")) {
        assertEquals(
            -1,
            lastIndexOf(engine, gameCommand),
            () -> (engine == current ? "current " : "chosen ") + engine.commands);
      }
    }
  }

  private static JCheckBox breadth() {
    try {
      return (JCheckBox) field(Menu.class, "chkWRN").get(LizzieFrame.menu);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  private static EngineManager.EngineSwitchUiPhase phase() {
    return Lizzie.engineManager.engineSwitchUiSnapshot(true).phase();
  }

  private static int movesOnTheBoard() {
    int moves = 0;
    var node = Lizzie.board.getHistory().getStart();
    for (; node.next().isPresent(); node = node.next().get()) moves++;
    return moves;
  }

  private static int lastIndexOf(PlayingEngine engine, String command) {
    for (int i = engine.commands.size() - 1; i >= 0; i--) {
      if (engine.commands.get(i).contains(command)) return i;
    }
    return -1;
  }

  private static String state() {
    return phase()
        + (Lizzie.frame.isHumanGameStartPending() ? " pending " : " ")
        + ((GameFrame) Lizzie.frame).notices
        + " notices, engine " + EngineManager.currentEngineNo + " "
        + (Lizzie.leelaz instanceof PlayingEngine engine ? engine.commands : "none");
  }

  private static void await(String what, BooleanSupplier done) {
    long deadline = System.nanoTime() + 15_000_000_000L;
    while (!done.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, () -> "waited for " + what + ", " + state());
      try {
        Thread.sleep(20);
      } catch (InterruptedException stopped) {
        throw new AssertionError(stopped);
      }
    }
  }

  private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static void fillControls(Object owner, Class<?> type) throws Exception {
    for (Field field : type.getDeclaredFields()) {
      Class<?> control = field.getType();
      if (Modifier.isStatic(field.getModifiers())) continue;
      if (JCheckBox.class.isAssignableFrom(control)
          || JTextField.class.isAssignableFrom(control)
          || JComboBox.class.isAssignableFrom(control)) fill(owner, type, field.getName());
    }
  }

  private static void fill(Object owner, Class<?> type, String... names) throws Exception {
    for (String name : names) {
      Field field = field(type, name);
      Object control = field.getType().getConstructor().newInstance();
      if (control instanceof JTextField text) text.setText("0");
      if (control instanceof JComboBox<?> box) {
        @SuppressWarnings("unchecked")
        JComboBox<Object> items = (JComboBox<Object>) box;
        for (int i = 0; i < 4; i++) items.addItem(String.valueOf(i));
      }
      field.set(owner, control);
    }
  }

  private static final class GameFrame extends LizzieFrame {
    private NewGameDialog newGame;
    private NewAnaGameDialog analysisGame;
    private volatile int notices;

    @Override
    protected NewGameDialog createNewGameDialog() {
      return newGame;
    }

    @Override
    protected NewAnaGameDialog createAnalyzeGameDialog() {
      return analysisGame;
    }

    @Override
    protected void showGameNotStarted() {
      notices++;
    }

    @Override
    public String getTitle() {
      return "";
    }

    @Override
    public void setTitle(String title) {}

    @Override
    public void updateTitle() {}

    @Override
    public void refresh() {}

    @Override
    public void refresh(int mode) {}

    @Override
    public void requestAnalysisRefresh() {}

    @Override
    public void onMainEnginePonder() {}

    @Override
    public void setPlayers(String whitePlayer, String blackPlayer) {}

    @Override
    public void resetTitle() {}

    @Override
    public void requestProblemListRefresh() {}

    @Override
    public void refreshProblemListSnapshot() {}

    @Override
    public void clearKataEstimate() {}
  }

  private static final class HeadlessNewGameDialog extends NewGameDialog {
    private HeadlessNewGameDialog() {
      super(null);
    }

    @Override
    public void setVisible(boolean visible) {
      if (visible) apply();
    }

    @Override
    public void dispose() {}
  }

  private static final class HeadlessAnalysisGameDialog extends NewAnaGameDialog {
    private HeadlessAnalysisGameDialog() {
      super(null);
    }

    @Override
    public void setVisible(boolean visible) {
      if (visible) apply();
    }

    @Override
    public void dispose() {}
  }

  private static final class QuietEngineManager extends EngineManager {
    private QuietEngineManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void showForegroundEngineLeaseInUse() {}

    @Override
    protected void showEngineSynchronizationFailure(Leelaz engine, String detail) {}
  }

  /** Its process is ready for commands when {@link #comeUp} was called. */
  private static final class PlayingEngine extends Leelaz {
    private static final String BREADTH = "analysisWideRootNoise";
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final List<String> unanswered = new CopyOnWriteArrayList<>();
    private ExactSnapshotRestoreProtocolFixture.Transport transport;
    private volatile double breadth;

    private PlayingEngine() throws IOException {
      super("");
      width = height = oriWidth = oriHeight = 19;
      komi = orikomi = 7.5f;
      oriEnginename = "engine";
    }

    /**
     * Without a switch the engine starts here. A switch starts it itself, but first marks it as not
     * ready, which would undo what an earlier call says.
     */
    private void comeUp() {
      if (phase() == EngineManager.EngineSwitchUiPhase.SWITCHING) {
        await("the switch to start the engine", () -> started);
      } else if (!started) {
        startEngine(0);
      }
      isCheckingName = false;
      isLoaded = true;
    }

    /** The reply to {@code request}, and then those to the commands that waited behind it. */
    private void replies(String request, String move) {
      assertEquals(request, unanswered.get(0));
      answersNext(" " + move);
      while (!unanswered.isEmpty() && !thinksAbout(unanswered.get(0))) answersNext("");
    }

    private void answersNext(String reply) {
      String command = unanswered.remove(0);
      String sent =
          transport.rawCommands().stream().filter(c -> c.endsWith(command)).findFirst().orElseThrow();
      String number = sent.substring(0, sent.length() - command.length()).trim();
      String line = "=" + number + reply;
      parseAnalysisLineForTest(line);
      transport.respond(line);
    }

    private static boolean thinksAbout(String command) {
      return command.startsWith("genmove") || command.startsWith("fixed_handicap");
    }

    @Override
    public void startEngine(int index) {
      transport = ExactSnapshotRestoreProtocolFixture.install(
          this,
          true,
          command -> {
            commands.add(command);
            // A switch asks an engine that runs for its name again.
            if (command.equals("name") && isLoaded) isCheckingName = false;
            if (command.equals("kata-get-param " + BREADTH)) {
              return ExactSnapshotRestoreProtocolFixture.Response.success(String.valueOf(breadth));
            }
            if (command.startsWith("kata-set-param " + BREADTH + " ")) {
              breadth = Double.parseDouble(command.substring(command.lastIndexOf(' ') + 1));
            }
            // The engine thinks about some until the test tells it the reply.
            if (unanswered.isEmpty() && !thinksAbout(command)) {
              return ExactSnapshotRestoreProtocolFixture.Response.success();
            }
            unanswered.add(command);
            return null;
          });
      started = true;
    }

    private void fail() {
      isDownWithError = true;
    }

    @Override
    public boolean canSetAnalysisWideRootNoise() {
      return true;
    }

    @Override
    public void ponder() {
      commands.add("ponder");
    }
  }
}
