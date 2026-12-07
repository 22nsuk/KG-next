package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Locks the side a heat-map kata-raw-nn evaluates (issue #219). Without a color KataGo evaluates
 * its game turn, which can differ from the displayed turn (a white-to-play remote restore leaves
 * Black to play, and non-turn analysis no longer moves the turn). KataGo 1.17.0 added the color.
 */
class LeelazKataRawNnColorTest {
  /** Optional GTP ID, then the verb, an optional color and a random symmetry in [0, 7]. */
  private static final Pattern RAW_NN =
      Pattern.compile("(?:\\d+ )?(kata-raw-nn(?: [BW])?) [0-7]");

  @TempDir Path root;
  private Config previousConfig;
  private Leelaz previousPrimary;
  private Leelaz previousSecondary;
  private Board previousBoard;
  private LizzieFrame previousFrame;
  private GtpConsolePane previousConsole;
  private EngineFollowController previousFollow;
  private boolean previousEmpty;
  private final List<Leelaz> engines = new ArrayList<>();
  private final Map<Leelaz, ByteArrayOutputStream> outputs = new IdentityHashMap<>();

  @BeforeEach
  void setUp() throws Exception {
    previousConfig = Lizzie.config;
    previousPrimary = Lizzie.leelaz;
    previousSecondary = Lizzie.leelaz2;
    previousBoard = Lizzie.board;
    previousFrame = Lizzie.frame;
    previousConsole = Lizzie.gtpConsole;
    previousFollow = Lizzie.engineFollowController;
    previousEmpty = EngineManager.isEmpty;
    Lizzie.config = ConfigTestHelper.createForTests(root);
    Lizzie.gtpConsole = allocate(QuietConsole.class);
    Lizzie.board = new Board();
    Lizzie.frame = allocate(DisplayFrame.class);
    DisplayFrame.displayNode = null;
    Lizzie.engineFollowController = null;
    Lizzie.leelaz2 = null;
    EngineManager.isEmpty = false;
  }

  @AfterEach
  void tearDown() {
    for (Leelaz engine : engines) engine.shutdown();
    Lizzie.config = previousConfig;
    Lizzie.setPrimaryEngine(previousPrimary);
    Lizzie.leelaz2 = previousSecondary;
    Lizzie.board = previousBoard;
    Lizzie.frame = previousFrame;
    Lizzie.gtpConsole = previousConsole;
    Lizzie.engineFollowController = previousFollow;
    EngineManager.isEmpty = previousEmpty;
  }

  @Test
  void heatmapOnAWhiteToPlayPositionNamesWhite() throws Exception {
    Leelaz engine = primaryKataGo("1.18.2");
    Lizzie.board.getHistory().getData().blackToPlay = false;

    ponderHeatmap(engine, false, false);

    assertEquals("kata-raw-nn W", sentRawNn(engine));
  }

  @Test
  void heatmapOnABlackToPlayPositionNamesBlack() throws Exception {
    Leelaz engine = primaryKataGo("1.18.2");
    assertTrue(Lizzie.board.getHistory().isBlacksTurn());

    ponderHeatmap(engine, false, false);

    assertEquals("kata-raw-nn B", sentRawNn(engine));
  }

  @Test
  void heatmapKeepsTheSideAnEngineGameAsksFor() throws Exception {
    Leelaz engine = primaryKataGo("1.18.2");
    Lizzie.board.getHistory().getData().blackToPlay = false;

    // EngineManager ponders the engine to move with an explicit side, as ordinary analysis does.
    ponderHeatmap(engine, true, true);

    assertEquals("kata-raw-nn B", sentRawNn(engine));
  }

  @Test
  void trialHeatmapFollowsTheDisplayedNodeRatherThanTheMainLine() throws Exception {
    Leelaz engine = primaryKataGo("1.18.2");
    engine.isheatmap = false;
    BoardData shown = BoardData.empty(Board.boardWidth, Board.boardHeight);
    shown.blackToPlay = false;
    DisplayFrame.displayNode = new BoardHistoryNode(shown);
    Lizzie.engineFollowController =
        new EngineFollowController(null) {
          @Override
          public boolean isTrialActive() {
            return true;
          }
        };
    assertTrue(Lizzie.board.getHistory().isBlacksTurn(), "the main line stays at Black to play");

    engine.toggleHeatmap(false);

    assertTrue(engine.isheatmap);
    assertEquals("kata-raw-nn W", sentRawNn(engine));
  }

  @ParameterizedTest
  @CsvSource({
    "1.17.0, kata-raw-nn W",
    "1.18.2 CUDA, kata-raw-nn W",
    "1.18.2+g170-b6c96-s175M, kata-raw-nn W",
    "1.16.5, kata-raw-nn",
    "1.16.4, kata-raw-nn",
    "1.16.4+g170-b6c96-s175M, kata-raw-nn",
    "custom, kata-raw-nn",
    "'', kata-raw-nn"
  })
  void onlyAnEngineReportingOneSeventeenOrLaterIsGivenTheColor(String version, String expected)
      throws Exception {
    Leelaz engine = primaryKataGo(version);
    Lizzie.board.getHistory().getData().blackToPlay = false;

    ponderHeatmap(engine, false, false);

    assertEquals(expected, sentRawNn(engine));
  }

  @Test
  void colorSupportBelongsToTheLiveReaderBinding() throws Exception {
    Leelaz engine = primaryKataGo("1.18.2");
    Lizzie.board.getHistory().getData().blackToPlay = false;
    assertTrue(engine.supportsRawNnPlayerColor());

    // A restarted engine has not answered version yet: its capability starts unknown.
    ByteArrayOutputStream restarted = new ByteArrayOutputStream();
    engine.installFreshCommandOutputForTest(restarted);
    outputs.put(engine, restarted);
    assertFalse(engine.supportsRawNnPlayerColor());
    ponderHeatmap(engine, false, false);

    assertEquals("kata-raw-nn", sentRawNn(engine));
  }

  @Test
  void consoleRawNnReachesThePrimaryEngineLiterally() throws Exception {
    Leelaz engine = primaryKataGo("1.16.4");

    assertTrue(engine.sendRawConsoleCommand("kata-raw-nn w 0"));

    // The user's own command is not rewritten; an older engine answers it with its own error.
    assertTrue(written(engine).contains("kata-raw-nn w 0\n"), written(engine));
  }

  @Test
  void secondaryKataGoWithoutColorSupportReceivesTheBareSymmetry() throws Exception {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Leelaz primary = primaryKataGo("1.18.2");
    Leelaz secondary = kataGo("1.16.4");
    Lizzie.leelaz2 = secondary;

    assertEquals("kata-raw-nn 3", mirror(secondary, "kata-raw-nn W 3"));
    assertEquals("12 kata-raw-nn 3", mirror(secondary, "12 kata-raw-nn w 3"));
    assertEquals("kata-raw-nn all", mirror(secondary, "kata-raw-nn black all"));
    assertEquals("kata-raw-nn 3", mirror(secondary, "kata-raw-nn 3"));

    Leelaz current = kataGo("1.17.0");
    Lizzie.leelaz2 = current;
    assertEquals("kata-raw-nn W 3", mirror(current, "kata-raw-nn W 3"));
    assertTrue(primary.supportsRawNnPlayerColor());
  }

  @ParameterizedTest
  @CsvSource({"1.18.2, kata-raw-nn W", "1.16.4, kata-raw-nn"})
  void heatmapFromANonKataGoPrimaryNamesTheColorOnlyForASecondaryThatTakesIt(
      String version, String expected) throws Exception {
    Lizzie.config.extraMode = ExtraMode.Double_Engine;
    Leelaz primary = new Leelaz("");
    engines.add(primary);
    primary.isKatago = false;
    Lizzie.setPrimaryEngine(primary);
    Leelaz secondary = kataGo(version);
    Lizzie.leelaz2 = secondary;
    Lizzie.board.getHistory().getData().blackToPlay = false;

    Matcher command = RAW_NN.matcher(mirror(secondary, "heatmap"));

    assertTrue(command.matches(), command.toString());
    assertEquals(expected, command.group(1));
  }

  @ParameterizedTest
  @CsvSource({
    "1.17.0, true",
    "1.17, true",
    "1.18.2 CUDA, true",
    "1.18.2+g170-b6c96-s175M, true",
    "1.17.0+b18c384nbt-s9996604416+b18c384nbt-humanv0, true",
    "1.17.0-rc1, true",
    "1.16.5+kata1-b18c384nbt-s9996604416-d4316597426, false",
    "2.0.0, true",
    "1.16.5, false",
    "1.9.9, false",
    "0.99.0, false",
    "v1.18.2, false",
    "1.17.x, false",
    "KataGo, false",
    "'', false"
  })
  void versionReplyComparison(String reported, boolean atLeastOneSeventeen) {
    assertEquals(atLeastOneSeventeen, Leelaz.reportsVersionAtLeast(reported, 1, 17, 0));
  }

  private Leelaz primaryKataGo(String version) throws Exception {
    Leelaz engine = kataGo(version);
    Lizzie.setPrimaryEngine(engine);
    return engine;
  }

  /** A loaded KataGo whose current reader binding answered {@code version} with {@code version}. */
  private Leelaz kataGo(String version) throws Exception {
    Leelaz engine = new Leelaz("katago gtp");
    engines.add(engine);
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    engine.installFreshCommandOutputForTest(output);
    outputs.put(engine, output);
    engine.started = true;
    engine.isKatago = true;
    engine.canAddPlayer = true;
    engine.isCheckingName = false;
    engine.isCheckingVersion = true;
    String[] reply = ("= " + version).trim().split("\\s+");
    Method classify =
        Leelaz.class.getDeclaredMethod(
            "checkNameAndVersion",
            String[].class,
            long.class,
            Object.class,
            EngineManager.EngineGameOwnerTransaction.class);
    classify.setAccessible(true);
    classify.invoke(engine, reply, -1L, engine.currentEngineIncarnation(), null);
    engine.isCheckingVersion = false;
    engine.isLoaded = true;
    engine.isheatmap = true;
    return engine;
  }

  private static void ponderHeatmap(Leelaz engine, boolean addPlayer, boolean blackToPlay)
      throws Exception {
    Method ponder =
        Leelaz.class.getDeclaredMethod("ponderCurrentPosition", boolean.class, boolean.class);
    ponder.setAccessible(true);
    ponder.invoke(engine, addPlayer, blackToPlay);
  }

  private static String mirror(Leelaz receiver, String command) throws Exception {
    Method prepare = Leelaz.class.getDeclaredMethod("prepareDefaultMirroredCommand", String.class);
    prepare.setAccessible(true);
    return (String) prepare.invoke(receiver, command);
  }

  private String written(Leelaz engine) {
    return outputs.get(engine).toString(StandardCharsets.UTF_8);
  }

  /** The last kata-raw-nn written to the engine, without its random symmetry. */
  private String sentRawNn(Leelaz engine) {
    String[] lines = written(engine).split("\\R");
    for (int index = lines.length - 1; index >= 0; index--) {
      if (!lines[index].contains("kata-raw-nn")) continue;
      Matcher command = RAW_NN.matcher(lines[index].trim());
      assertTrue(command.matches(), "unexpected heat-map command: " + lines[index]);
      return command.group(1);
    }
    throw new AssertionError("No kata-raw-nn was written: " + written(engine));
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class DisplayFrame extends LizzieFrame {
    // Static because the frame is allocated without running field initializers.
    static volatile BoardHistoryNode displayNode;

    @Override
    public BoardHistoryNode getDisplayNode() {
      return displayNode;
    }

    @Override
    public void refresh() {}

    @Override
    public void clearKataEstimate() {}
  }

  private static final class QuietConsole extends GtpConsolePane {
    private QuietConsole() {
      super(null);
    }

    @Override
    public void addLine(String line) {}
  }
}
