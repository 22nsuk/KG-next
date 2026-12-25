package featurecat.lizzie.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ExactSnapshotRestoreProtocolFixture;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import java.awt.Window;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BoardPrimaryEngineSyncTest {
  private static final int BOARD_SIZE = 3;
  private static final int BOARD_AREA = BOARD_SIZE * BOARD_SIZE;

  @ParameterizedTest
  @CsvSource({"100,false", "100,true", "0,false"})
  void liveGameRestoreUsesEditedKomiWithoutRewritingRetainedAnalysis(int visits, boolean invalid)
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = Lizzie.board;
      BoardData data = board.getHistory().getData();
      data.komi = 7.5;
      data.setPlayouts(visits);
      data.isChanged = invalid;
      MoveData move = new MoveData();
      move.coordinate = "B2";
      move.playouts = visits;
      data.bestMoves = List.of(move);
      board.getHistory().getGameInfo().setKomiNoMenu(7.0);
      Leelaz engine = new Leelaz("");
      engine.useRemoteCompute = true;
      engine.isLoaded = true;
      setStarted(engine, true);
      var transport = ExactSnapshotRestoreProtocolFixture.install(
          engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Lizzie.leelaz = engine;

      var frozen = board.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();
      assertTrue(frozen.execute());
      assertTrue(transport.commands().contains("komi 7.0"), transport.commands().toString());
      assertTrue(frozen.matchesCurrentBoardAndPrimary());
      assertEquals(7.5, data.komi, "Retained analysis keeps its original komi provenance");
      assertEquals(visits, data.getPlayouts());
      assertEquals("B2", data.bestMoves.get(0).coordinate);
      assertEquals(invalid, data.isChanged);
      board.getHistory().getGameInfo().setKomiNoMenu(6.5);
      assertFalse(frozen.matchesCurrentBoardAndPrimary(), "An acknowledged older komi is stale");
    }
  }

  @ParameterizedTest
  @CsvSource({"current", "replaced", "reselected", "reader", "navigation"})
  void handbackWaitsForAcknowledgmentOnTheCapturedPosition(String change) throws Exception {
    Leelaz previous = Lizzie.leelaz;
    try (TestHarness harness = TestHarness.open()) {
      Board board = Lizzie.board;
      Leelaz engine = new Leelaz("");
      Leelaz replacement = new Leelaz("");
      engine.isLoaded = replacement.isLoaded = true;
      setStarted(engine, true);
      setStarted(replacement, true);
      CountDownLatch barrierSent = new CountDownLatch(1);
      var output = ExactSnapshotRestoreProtocolFixture.install(engine, command -> {
        if ("name".equals(command)) {
          barrierSent.countDown();
          return null;
        }
        return ExactSnapshotRestoreProtocolFixture.Response.success();
      });
      var otherOutput = recordingTransport(replacement);
      Lizzie.setPrimaryEngine(engine);
      Board.PonderResume owner = Board.PonderResume.forPrimary(engine);
      AtomicInteger resumed = new AtomicInteger();
      if ("replaced".equals(change)) Lizzie.setPrimaryEngine(replacement);
      if ("reader".equals(change)) output.replaceReader();
      var restore = CompletableFuture.runAsync(
          () -> board.restorePositionForPonder(engine, owner, resumed::incrementAndGet));
      boolean expectedRestore = !"replaced".equals(change) && !"reader".equals(change);
      if (expectedRestore) {
        assertTrue(barrierSent.await(3, TimeUnit.SECONDS));
        assertFalse(restore.isDone());
        assertEquals(0, resumed.get());
        if ("reselected".equals(change)) Lizzie.setPrimaryEngine(engine);
        if ("navigation".equals(change)) board.getHistory().add(moveNode(0, 0, Stone.BLACK, false, 1));
        output.acknowledgeLastCommand();
      }
      restore.get(4, TimeUnit.SECONDS);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(expectedRestore, output.commands().contains("clear_board"));
      assertTrue(otherOutput.commands().isEmpty());
      assertEquals("current".equals(change) ? 1 : 0, resumed.get());
    } finally {
      Lizzie.setPrimaryEngine(previous);
    }
  }

  @Test
  void resendCurrentPositionToPrimaryEngineReplaysCurrentHistoryAfterReplacement()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      history.add(moveNode(1, 1, Stone.WHITE, true, 2));
      board.setHistory(history);
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertTrue(board.resendCurrentPositionToPrimaryEngine());

      assertEquals(
          List.of("boardsize 3", "komi 7.5", "clear_board", "play B A3", "play W B2"),
          positionCommands(output));
    }
  }

  @Test
  void trySyncCurrentPositionToPrimaryEngineIncrementallyPlaysSingleAppendedMoveWithoutReset()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardData previousPosition = history.getData().clone();
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      board.setHistory(history);
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertTrue(
          board.trySyncCurrentPositionToPrimaryEngineIncrementally(
              previousPosition, BOARD_SIZE, BOARD_SIZE));

      assertEquals(List.of("boardsize 3", "play B A3"), output.commands());
    }
  }

  @Test
  void trySyncCurrentPositionToPrimaryEngineIncrementallySkipsWhenDisplayedPositionDidNotChange()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      history.previous();
      BoardData previousPosition = history.getData().clone();
      board.setHistory(history);
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertTrue(
          board.trySyncCurrentPositionToPrimaryEngineIncrementally(
              previousPosition, BOARD_SIZE, BOARD_SIZE));

      assertTrue(output.commands().isEmpty());
    }
  }

  @Test
  void trySyncCurrentPositionToPrimaryEngineSynchronizesChangedGameKomiWithoutReset()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      history.getGameInfo().setKomiNoMenu(0.0);
      BoardData previousPosition = history.getData().clone();
      board.setHistory(history);
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      engine.komi = 7.5f;
      engine.orikomi = 7.5f;
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertTrue(
          board.trySyncCurrentPositionToPrimaryEngineIncrementally(
              previousPosition, BOARD_SIZE, BOARD_SIZE));

      assertEquals(List.of("komi 0"), output.commands());
      assertEquals(0.0, engine.komi, 0.0001);
      assertEquals(7.5, engine.orikomi, 0.0001);
    }
  }

  @Test
  void trySyncCurrentPositionToPrimaryEngineIncrementallyRejectsMultipleAppendedMoves()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      BoardData previousPosition = history.getData().clone();
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      history.add(moveNode(1, 1, Stone.WHITE, true, 2));
      board.setHistory(history);
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertFalse(
          board.trySyncCurrentPositionToPrimaryEngineIncrementally(
              previousPosition, BOARD_SIZE, BOARD_SIZE));

      assertTrue(output.commands().isEmpty());
    }
  }

  @Test
  void resendCurrentPositionToPrimaryEngineSkipsUnavailableEngine() throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Lizzie.leelaz = null;

      assertFalse(Lizzie.board.resendCurrentPositionToPrimaryEngine());
    }
  }

  @Test
  void resendCurrentPositionToPrimaryEngineSendsRectangularBoardSizeWhenEngineIsStale()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board.boardWidth = 5;
      Board.boardHeight = 7;
      Zobrist.init();
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      board.setHistory(new BoardHistoryList(BoardData.empty(5, 7)));
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      engine.width = BOARD_SIZE;
      engine.height = BOARD_SIZE;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertTrue(board.resendCurrentPositionToPrimaryEngine());

      assertEquals(5, engine.width);
      assertEquals(7, engine.height);
      assertEquals(
          List.of("rectangular_boardsize 5 7", "komi 7.5", "clear_board"),
          positionCommands(output));
    }
  }

  @Test
  void engineBoardSizeSyncDoesNotReopenDisplayedNon19Board() throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board.boardWidth = 13;
      Board.boardHeight = 13;
      Zobrist.init();
      Board board = allocate(Board.class);
      board.startStonelist = new ArrayList<>();
      board.hasStartStone = false;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(13, 13));
      history.add(moveNode(5, 5, Stone.BLACK, false, 1, 13, 13));
      board.setHistory(history);
      Lizzie.board = board;

      Leelaz engine = new Leelaz("");
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;

      engine.boardSizeForEngine(19, 19);

      assertEquals(13, Board.boardWidth);
      assertEquals(13, Board.boardHeight);
      assertEquals(1, Lizzie.board.getHistory().getData().moveNumber);
      assertEquals(
          Stone.BLACK, Lizzie.board.getHistory().getData().stones[Board.getIndex(5, 5)]);
      assertEquals(List.of("boardsize 19"), output.commands());
    }
  }

  @ParameterizedTest
  @CsvSource({"19, 19, 9, 9", "9, 13, 13, 9"})
  void mergedOnlineRecordPublishesGeometryBeforeEngineRestore(
      int oldWidth, int oldHeight, int width, int height) throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList displayed =
          SGFParser.parseSgf("(;SZ[%d:%d];B[ii])".formatted(oldWidth, oldHeight), true);
      displayed.setHead(displayed.getMainEnd());
      board.setHistory(displayed);
      BoardHistoryList incoming =
          SGFParser.parseOnlineSgf("(;SZ[%d:%d];B[ii])".formatted(width, height), true, null, null)
              .history();

      Leelaz engine = new Leelaz("");
      engine.useRemoteCompute = true;
      engine.isLoaded = true;
      engine.width = oldWidth;
      engine.height = oldHeight;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport transport = recordingTransport(engine);
      Lizzie.leelaz = engine;

      assertEquals(0, board.syncOnlineHistory(incoming, current -> null));
      SwingUtilities.invokeAndWait(() -> {});

      assertSame(displayed, board.getHistory());
      assertEquals(width, Board.boardWidth);
      assertEquals(height, Board.boardHeight);
      assertEquals(width, displayed.getStart().getData().zobrist.width());
      assertEquals(height, displayed.getStart().getData().zobrist.height());
      assertEquals(width * height, board.getData().stones.length);
      assertEquals(width * height, board.getData().moveNumberList.length);
      assertEquals(Stone.BLACK, board.getData().stones[Board.getIndex(8, 8)]);
      assertEquals(1, board.getData().moveNumberList[Board.getIndex(8, 8)]);
      Zobrist liveHash = new Zobrist();
      liveHash.toggleStone(8, 8, Stone.BLACK);
      assertEquals(board.getData().zobrist, liveHash);
      assertTrue(board.isForceRefresh());
      assertTrue(board.isForceRefresh2());
      assertTrue(LizzieFrame.forceRecreate);

      assertTrue(board.isEngineAlignmentPending());
      assertTrue(((SilentFrame) Lizzie.frame).restoreRequested);
      Board.FrozenPrimaryPosition frozen =
          board.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();
      assertTrue(frozen.execute());
      assertTrue(frozen.completeEngineAlignment());
      assertFalse(board.isEngineAlignmentPending());
      assertEquals(width, engine.width);
      assertEquals(height, engine.height);
      String resize = width == height
          ? "boardsize " + width : "rectangular_boardsize " + width + " " + height;
      assertEquals(
          List.of(resize, "play B J" + (height - 8)),
          transport.commands().stream()
              .filter(command -> command.contains("boardsize ") || command.startsWith("play "))
              .toList());
    }
  }

  @Test
  void updateIsBestToleratesCurveOnlyPreviousNodeWithoutBestMoves() throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = allocate(Board.class);
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      history.add(moveNode(1, 0, Stone.WHITE, true, 2));
      board.setHistory(history);

      BoardHistoryNode current = history.getCurrentHistoryNode();
      board.updateIsBest(current);

      assertFalse(current.isBest);
    }
  }

  @Test
  void frozenExactRestoreFenceDetectsRevisionAndCurrentNodeChangesAndRecaptures()
      throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      board.setHistory(history);

      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      setStarted(engine, true);
      recordingTransport(engine);
      Lizzie.leelaz = engine;

      Optional<Board.FrozenPrimaryPosition> initial =
          board.freezeCurrentPositionForPrimaryEngineExactRestore();
      assertTrue(initial.isPresent());
      assertTrue(initial.get().matchesCurrentBoardAndPrimary());

      Field revision = Board.class.getDeclaredField("contextRevision");
      revision.setAccessible(true);
      revision.setLong(board, board.getContextRevision() + 1L);
      assertFalse(initial.get().matchesCurrentBoardAndPrimary());

      Board.FrozenPrimaryPosition revised =
          initial.get().recaptureCurrentPositionForSamePrimary().orElseThrow();
      assertTrue(revised.matchesCurrentBoardAndPrimary());

      history.previous();
      assertFalse(revised.matchesCurrentBoardAndPrimary());
      assertTrue(
          revised
              .recaptureCurrentPositionForSamePrimary()
              .orElseThrow()
              .matchesCurrentBoardAndPrimary());
    }
  }

  @Test
  void frozenExactRestorePreservesRemoteWhiteToPlayWithRealHistoryTail() throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board board = Lizzie.board;
      BoardHistoryList history = new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE));
      history.add(moveNode(0, 0, Stone.BLACK, false, 1));
      board.setHistory(history);

      Leelaz engine = new Leelaz("");
      engine.useRemoteCompute = true;
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport transport =
          ExactSnapshotRestoreProtocolFixture.install(
              engine, command -> ExactSnapshotRestoreProtocolFixture.Response.success());
      Lizzie.leelaz = engine;

      Board.FrozenPrimaryPosition frozen =
          board.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();

      assertTrue(frozen.execute());
      assertEquals(
          List.of("play B A3"),
          transport.commands().stream().filter(command -> command.startsWith("play ")).toList());
      assertTrue(frozen.matchesCurrentBoardAndPrimary());
    }
  }

  @Test
  void frozenPrimaryRestoresInitialHandicapThroughExternalTransport() throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      for (String sgf : List.of(
          "(;SZ[3]HA[2]AB[aa][cc]PL[W];W[bb])",
          "(;SZ[3]HA[2]AB[aa][cc];W[bb])",
          "(;SZ[3]HA[5];AB[aa][ac][ca][cc][ab];W[bb])",
          "(;SZ[3]HA[7];AB[aa][ac][ca][cc][ab][ba][bc];W[bb])",
          "(;SZ[3]HA[7]AB[aa][ac][ca][cc][ab][ba][bc];W[bb])")) {
        BoardHistoryList history = SGFParser.parseSgf(sgf, true);
        while (history.next().isPresent()) {}
        Lizzie.board.setHistory(history);
        assertHandicapAndWhiteTailRestored();
      }
    }
  }

  @Test
  void editedHandicapRestoresThroughHandicapOnlyTransportBeforeSaving() throws Exception {
    BoardHistoryList edited;
    try (var fixture = RulesLayerTestHarness.open(3)) {
      assertTrue(SGFParser.loadFromStringforedit("(;SZ[3]HA[2]PL[W]AB[aa][cc]AW[ac];W[bb])"));
      Board board = fixture.board();
      board.moveToAnyPosition(board.getHistory().getEnd());
      board.editMove(new int[] {0, 2}, false, true);
      edited = board.getHistory();
      assertEquals(Stone.EMPTY, edited.getStart().getData().stones[Board.getIndex(0, 2)]);
    }
    try (TestHarness harness = TestHarness.open()) {
      Lizzie.board.setHistory(edited);
      assertHandicapAndWhiteTailRestored();
    }
  }

  private static void assertHandicapAndWhiteTailRestored() throws Exception {
    Leelaz engine = new Leelaz("");
    engine.useJavaSSH = true;
    engine.isLoaded = true;
    setStarted(engine, true);
    ExactSnapshotRestoreProtocolFixture.Transport transport =
        ExactSnapshotRestoreProtocolFixture.install(engine,
            command -> ExactSnapshotRestoreProtocolFixture.Response.success());
    java.lang.reflect.Method advertise = Leelaz.class.getDeclaredMethod(
        "advertiseCommandsForTest", List.class);
    advertise.setAccessible(true);
    advertise.invoke(engine, List.of("set_free_handicap"));
    Lizzie.leelaz = engine;
    Board.FrozenPrimaryPosition frozen =
        Lizzie.board.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();
    assertTrue(frozen.execute());
    assertTrue(frozen.matchesCurrentBoardAndPrimary());
    assertEquals(List.of("play W B2"), transport.commands().stream()
        .filter(command -> command.startsWith("play ")).toList());
    assertEquals(1, transport.commands().stream()
        .filter(command -> command.startsWith("set_free_handicap ")).count());
    assertFalse(transport.commands().stream().anyMatch(command -> command.startsWith("loadsgf ")));
  }

  @Test
  void frozenExactRestoreRejectsReplacedBoardBeforeSendingAdmissionCommands() throws Exception {
    try (TestHarness harness = TestHarness.open()) {
      Board original = Lizzie.board;
      Leelaz engine = new Leelaz("");
      engine.isLoaded = true;
      setStarted(engine, true);
      ExactSnapshotRestoreProtocolFixture.Transport output = recordingTransport(engine);
      Lizzie.leelaz = engine;
      Board.FrozenPrimaryPosition frozen =
          original.freezeCurrentPositionForPrimaryEngineExactRestore().orElseThrow();

      Board replacement = allocate(Board.class);
      replacement.startStonelist = new ArrayList<>();
      replacement.setHistory(new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE)));
      Lizzie.board = replacement;

      assertFalse(frozen.execute());
      assertTrue(output.commands().isEmpty());
    }
  }

  private static BoardData moveNode(
      int x, int y, Stone color, boolean blackToPlay, int moveNumber) {
    return moveNode(x, y, color, blackToPlay, moveNumber, BOARD_SIZE, BOARD_SIZE);
  }

  private static BoardData moveNode(
      int x, int y, Stone color, boolean blackToPlay, int moveNumber, int width, int height) {
    Stone[] stones = emptyStones(width, height);
    stones[Board.getIndex(x, y)] = color;
    int[] lastMove = new int[] {x, y};
    return BoardData.move(
        stones,
        lastMove,
        color,
        blackToPlay,
        new Zobrist(),
        moveNumber,
        moveList(x, y, moveNumber, width, height),
        0,
        0,
        50,
        1);
  }

  private static int[] moveList(int x, int y, int moveNumber) {
    return moveList(x, y, moveNumber, BOARD_SIZE, BOARD_SIZE);
  }

  private static int[] moveList(int x, int y, int moveNumber, int width, int height) {
    int[] moveNumberList = new int[width * height];
    moveNumberList[Board.getIndex(x, y)] = moveNumber;
    return moveNumberList;
  }

  private static Stone[] emptyStones() {
    return emptyStones(BOARD_SIZE, BOARD_SIZE);
  }

  private static Stone[] emptyStones(int width, int height) {
    Stone[] stones = new Stone[width * height];
    for (int index = 0; index < stones.length; index++) {
      stones[index] = Stone.EMPTY;
    }
    return stones;
  }

  private static ExactSnapshotRestoreProtocolFixture.Transport recordingTransport(Leelaz engine) {
    return ExactSnapshotRestoreProtocolFixture.install(
        engine, ignored -> ExactSnapshotRestoreProtocolFixture.Response.success());
  }

  private static List<String> positionCommands(
      ExactSnapshotRestoreProtocolFixture.Transport transport) {
    return transport.commands().stream().filter(command -> !"name".equals(command)).toList();
  }

  private static void setStarted(Leelaz engine, boolean started) throws Exception {
    Field startedField = Leelaz.class.getDeclaredField("started");
    startedField.setAccessible(true);
    startedField.setBoolean(engine, started);
  }

  private static Config minimalConfig() throws Exception {
    Config config = allocate(Config.class);
    config.extraMode = ExtraMode.Normal;
    config.alwaysGtp = false;
    return config;
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    return (T) UnsafeHolder.UNSAFE.allocateInstance(type);
  }


  private static final class SilentFrame extends LizzieFrame {
    private boolean restoreRequested;

    private SilentFrame() {
      super();
    }

    @Override
    public void refresh() {}

    @Override
    public void redrawBoardrendererBackground() {}

    @Override
    public void synchronizeRestoredGame(Board.PonderResume owner) {
      restoreRequested = true;
    }
  }

  private static final class SilentGtpConsole extends GtpConsolePane {
    private SilentGtpConsole() {
      super((Window) null);
    }

    @Override
    public boolean isVisible() {
      return false;
    }

    @Override
    public void addCommand(String command, int commandNumber, String engineName) {}

    @Override
    public void addCommandForEngineGame(
        String command, int commandNumber, String engineName, boolean isBlack) {}

    @Override
    public void addLine(String line) {}
  }

  private static final class TestHarness implements AutoCloseable {
    private final Config previousConfig;
    private final Board previousBoard;
    private final LizzieFrame previousFrame;
    private final GtpConsolePane previousGtpConsole;
    private final Leelaz previousLeelaz;
    private final boolean previousEngineEmpty;
    private final boolean previousForceRecreate;
    private final int previousBoardWidth;
    private final int previousBoardHeight;

    private TestHarness() {
      previousConfig = Lizzie.config;
      previousBoard = Lizzie.board;
      previousFrame = Lizzie.frame;
      previousGtpConsole = Lizzie.gtpConsole;
      previousLeelaz = Lizzie.leelaz;
      previousEngineEmpty = EngineManager.isEmpty;
      previousForceRecreate = LizzieFrame.forceRecreate;
      previousBoardWidth = Board.boardWidth;
      previousBoardHeight = Board.boardHeight;
    }

    private static TestHarness open() throws Exception {
      TestHarness harness = new TestHarness();
      Board.boardWidth = BOARD_SIZE;
      Board.boardHeight = BOARD_SIZE;
      Zobrist.init();
      Lizzie.config = minimalConfig();
      Lizzie.board = allocate(Board.class);
      Lizzie.board.startStonelist = new ArrayList<>();
      Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(BOARD_SIZE, BOARD_SIZE)));
      Lizzie.frame = allocate(SilentFrame.class);
      Lizzie.gtpConsole = allocate(SilentGtpConsole.class);
      Lizzie.leelaz = null;
      LizzieFrame.forceRecreate = false;
      EngineManager.isEmpty = false;
      return harness;
    }

    @Override
    public void close() {
      Board.boardWidth = previousBoardWidth;
      Board.boardHeight = previousBoardHeight;
      Zobrist.init();
      Lizzie.config = previousConfig;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.gtpConsole = previousGtpConsole;
      Lizzie.leelaz = previousLeelaz;
      EngineManager.isEmpty = previousEngineEmpty;
      LizzieFrame.forceRecreate = previousForceRecreate;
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
