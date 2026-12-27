package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.TestTempFolders;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.util.HiddenEngineCommand;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LizzieFrameAiTimeControlTest {
  private final Board boardBefore = Lizzie.board;

  @BeforeEach
  void openBoard() throws Exception {
    Lizzie.board = allocate(Board.class);
    Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
  }

  @AfterEach
  void closeBoard() {
    Lizzie.board = boardBefore;
  }

  @Test
  void defaultAiMoveTimeUsesOneStoneByoyomi() {
    assertEquals("time_settings 0 4 1", LizzieFrame.buildDefaultAiMoveTimeSettings(4));
  }

  @Test
  void defaultAiMoveTimeNeverWritesNegativeSeconds() {
    assertEquals("time_settings 0 0 1", LizzieFrame.buildDefaultAiMoveTimeSettings(-1));
  }

  @Test
  void kataGoFixedMoveTimeUsesMaxTime() {
    assertEquals("kata-set-param maxTime 4", LizzieFrame.buildKataGoFixedMoveTimeCommand(4));
  }

  @Test
  void kataGoUnlimitedMoveTimeClearsMaxTimeLimit() {
    assertEquals("kata-set-param maxTime 1e20", LizzieFrame.buildKataGoFixedMoveTimeCommand(0));
  }

  @Test
  void kataGoDefaultAiTimeUsesFixedMaxTimeInsteadOfGtpTimeManagement() throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-ai-time"));
      Lizzie.config.advanceTimeSettings = false;
      Lizzie.config.kataTimeSettings = false;
      Lizzie.config.maxGameThinkingTimeSeconds = 4;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = true;

      LizzieFrame.sendAiTime(false, engine, false);

      assertEquals(List.of("kata-time_settings none", "kata-set-param maxTime 4"), engine.commands);
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void nonKataGoDefaultAiTimeKeepsStandardGtpTimeSettings() throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-ai-time-non-katago"));
      Lizzie.config.advanceTimeSettings = false;
      Lizzie.config.kataTimeSettings = false;
      Lizzie.config.maxGameThinkingTimeSeconds = 4;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = false;

      LizzieFrame.sendAiTime(false, engine, false);

      assertEquals(List.of("time_settings 0 4 1"), engine.commands);
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void engineOwnedAiTimeSendsNoClientTimeOverrideForKataGo() throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-ai-time-owned-kata"));
      Lizzie.config.advanceTimeSettings = false;
      Lizzie.config.kataTimeSettings = false;
      Lizzie.config.genmoveGameNoTime = true;
      Lizzie.config.maxGameThinkingTimeSeconds = 4;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = true;

      LizzieFrame.sendAiTime(false, engine, false);

      assertEquals(List.of(), engine.commands);
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void engineOwnedAiTimeSendsNoClientTimeOverrideForOrdinaryGtp() throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-ai-time-owned-gtp"));
      Lizzie.config.advanceTimeSettings = false;
      Lizzie.config.kataTimeSettings = false;
      Lizzie.config.genmoveGameNoTime = true;
      Lizzie.config.maxGameThinkingTimeSeconds = 4;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = false;

      LizzieFrame.sendAiTime(false, engine, false);

      assertEquals(List.of(), engine.commands);
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  private static final String UNLIMITED_VISITS = "kata-set-param maxVisits 1125899906842624";
  private static final String UNLIMITED_PLAYOUTS = "kata-set-param maxPlayouts 1125899906842624";

  @Test
  void engineOwnedGameLeavesUnlimitedSearchToAnEngineWithoutTimeLimit() throws Exception {
    assertEquals(
        List.of("kata-get-param maxTime"), humanGameStartCommands(true, true, 2, -1, -1, "1e+20"));
  }

  @Test
  void engineOwnedGameSendsUnlimitedSearchUnderTheEnginesTimeLimit() throws Exception {
    assertEquals(
        List.of("kata-get-param maxTime", UNLIMITED_VISITS, UNLIMITED_PLAYOUTS),
        humanGameStartCommands(true, true, 2, 0, 0, "3.0"));
  }

  @Test
  void unlimitedFixedMoveTimeGameLeavesUnlimitedSearchOut() throws Exception {
    assertEquals(
        List.of("kata-time_settings none", "kata-set-param maxTime 1e20"),
        humanGameStartCommands(true, false, 0, 0, 0, "3.0"));
  }

  @Test
  void fixedMoveTimeGameKeepsUnlimitedSearch() throws Exception {
    assertEquals(
        List.of(
            "kata-time_settings none",
            "kata-set-param maxTime 2",
            UNLIMITED_VISITS,
            UNLIMITED_PLAYOUTS),
        humanGameStartCommands(true, false, 2, 0, 0, "1e+20"));
  }

  @Test
  void disabledSearchSettingsSendNothingAndAskNothing() throws Exception {
    assertEquals(List.of(), humanGameStartCommands(false, true, 2, 0, 0, "3.0"));
  }

  /** The time and search-limit commands a KataGo human game sends at its start, in order. */
  private static List<String> humanGameStartCommands(
      boolean searchSettings,
      boolean engineOwned,
      int fixedSeconds,
      int visits,
      int playouts,
      String engineMaxTime)
      throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-game-search"));
      Lizzie.config.advanceTimeSettings = false;
      Lizzie.config.kataTimeSettings = false;
      Lizzie.config.genmoveGameNoTime = engineOwned;
      Lizzie.config.maxGameThinkingTimeSeconds = fixedSeconds;
      Lizzie.config.kataVisitsPlayoutsSettings = searchSettings;
      Lizzie.config.kataVisits = visits;
      Lizzie.config.kataPlayouts = playouts;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = true;
      engine.maxTime = engineMaxTime;

      runGameStart(false, engine);
      assertEquals(RESTORE, engine.commands.get(0));
      return engine.commands.subList(1, engine.commands.size());
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void everyHumanGameClockAndLimitCommandIsRecordedForTheRestore() throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-game-recorded"));
      Lizzie.config.genmoveGameNoTime = false;
      Lizzie.config.kataVisitsPlayoutsSettings = true;
      Lizzie.config.kataVisits = 100;
      Lizzie.config.maxGameThinkingTimeSeconds = 4;
      Lizzie.config.advanceTimeTxt = "time_settings 10 2 1";
      for (int clock = 0; clock < 4; clock++) {
        Lizzie.config.advanceTimeSettings = clock == 0;
        Lizzie.config.kataTimeSettings = clock == 1;
        RecordingLeelaz engine = new RecordingLeelaz();
        engine.isKatago = clock != 3;
        runGameStart(false, engine);
        assertTrue(engine.recorded.size() >= 3, engine.commands.toString());
        assertEquals(engine.commands.subList(1, engine.commands.size()), engine.recorded);
      }
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void newGameRestoresTheEarlierGameBeforeSendingItsOwnSettings() throws Exception {
    assertEquals(
        List.of(
            RESTORE,
            "kata-time_settings none",
            "kata-set-param maxTime 4",
            "kata-set-param maxVisits 100",
            UNLIMITED_PLAYOUTS),
        gameSettingsCommands(true));
  }

  @Test
  void continuedGameSendsItsSearchLimitsAgainAfterTheStopRestoredThem() throws Exception {
    assertEquals(
        List.of(
            RESTORE,
            "kata-time_settings none",
            "kata-set-param maxTime 4",
            "kata-set-param maxVisits 100",
            UNLIMITED_PLAYOUTS),
        gameSettingsCommands(false));
  }

  private static final String RESTORE = "<restore search limits>";

  /** What a new game ({@code newGame}) or a continued game sends to the engine, in order. */
  private static List<String> gameSettingsCommands(boolean newGame) throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config =
          ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-game-settings"));
      Lizzie.config.advanceTimeSettings = false;
      Lizzie.config.kataTimeSettings = false;
      Lizzie.config.genmoveGameNoTime = false;
      Lizzie.config.maxGameThinkingTimeSeconds = 4;
      Lizzie.config.kataVisitsPlayoutsSettings = true;
      Lizzie.config.kataVisits = 100;
      Lizzie.config.kataPlayouts = 0;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = true;

      runGameStart(newGame, engine);
      return engine.commands;
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  private static void runGameStart(boolean newGame, RecordingLeelaz engine) throws Exception {
    Leelaz previous = Lizzie.leelaz;
    LizzieFrame previousFrame = Lizzie.frame;
    EngineManager previousManager = Lizzie.engineManager;
    boolean empty = EngineManager.isEmpty;
    try {
      EngineManager.isEmpty = false;
      Lizzie.engineManager = allocate(NoTimerManager.class);
      Lizzie.leelaz = engine;
      engine.isLoaded = true;
      LizzieFrame frame = allocate(LizzieFrame.class);
      Lizzie.frame = frame;
      CountDownLatch firstMove = new CountDownLatch(1);
      SwingUtilities.invokeAndWait(
          () -> frame.new HumanGameStart(engine, newGame, firstMove::countDown).start());
      assertTrue(firstMove.await(5, TimeUnit.SECONDS), () -> engine.commands.toString());
    } finally {
      Lizzie.frame = previousFrame;
      EngineManager.isEmpty = empty;
      Lizzie.engineManager = previousManager;
      Lizzie.leelaz = previous;
    }
  }

  @Test
  void continuedGameKeepsTheLastEffectiveLimitWithUnsupportedPlayoutsOrNoClock() throws Exception {
    Config previousConfig = Lizzie.config;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("game-last-limit"));
      Lizzie.config.kataVisitsPlayoutsSettings = true;
      Lizzie.config.kataVisits = 0;
      Lizzie.config.kataPlayouts = 300;
      Lizzie.config.genmoveGameNoTime = true;
      String ws = RemoteComputeConfig.COMMAND_CUSTOM_WS;
      for (String saved : List.of(ws, HiddenEngineCommand.encode(ws))) {
        RecordingLeelaz remote = new RecordingLeelaz();
        remote.setEngineCommand(saved);
        remote.maxTime = "1.0E20";
        runGameStart(false, remote);
        assertEquals(List.of(RESTORE, "kata-get-param maxTime"), remote.commands);
      }

      Lizzie.config.kataPlayouts = 0;
      Lizzie.config.genmoveGameNoTime = false;
      Lizzie.config.advanceTimeSettings = true;
      Lizzie.config.advanceTimeTxt = "kata-time_settings none";
      RecordingLeelaz local = new RecordingLeelaz();
      local.isKatago = true;
      runGameStart(false, local);
      assertEquals(List.of(RESTORE, "kata-time_settings none"), local.commands);
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  @Test
  void cancellingDuringNewGameDelayLeavesTheEngineUntouchedOnReady() throws Exception {
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    Leelaz previous = Lizzie.leelaz;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("game-ready"));
      Lizzie.config.genmoveGameNoTime = false;
      RecordingLeelaz engine = new RecordingLeelaz();
      engine.isKatago = true;
      Lizzie.leelaz = engine;
      LizzieFrame frame = allocate(LizzieFrame.class);
      Lizzie.frame = frame;
      SwingUtilities.invokeAndWait(
          () -> {
            frame.new HumanGameStart(engine, true, () -> engine.commands.add("move")).start();
            LizzieFrame.sendAiTime(false, engine, false);
            assertTrue(frame.cancelPendingHumanGame());
            assertTrue(frame.allowPlaceStone);
          });
      assertEquals(List.of(), engine.commands);
    } finally {
      Lizzie.config = previousConfig;
      Lizzie.frame = previousFrame;
      Lizzie.leelaz = previous;
    }
  }

  @Test
  void cancelledStartCannotApplyLimitsOrMoveAfterAnotherGameStarts() throws Exception {
    Config previousConfig = Lizzie.config;
    Leelaz previous = Lizzie.leelaz;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("game-cancel"));
      Lizzie.config.genmoveGameNoTime = true;
      Lizzie.config.kataVisitsPlayoutsSettings = true;
      Lizzie.config.kataVisits = 100;
      RecordingLeelaz engine = new RecordingLeelaz();
      Lizzie.leelaz = engine;
      LizzieFrame frame = allocate(LizzieFrame.class);
      var late = new CompletableFuture<String>();
      SwingUtilities.invokeAndWait(
          () -> {
            engine.pending = late;
            frame.new HumanGameStart(engine, false, () -> engine.commands.add("stale")).start();
            assertTrue(frame.cancelPendingHumanGame());
            assertTrue(frame.allowPlaceStone);
            engine.pending = CompletableFuture.completedFuture("10");
            Lizzie.config.kataVisits = 200;
            frame.new HumanGameStart(engine, false, () -> engine.commands.add("move")).start();
            late.complete("3");
          });
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(List.of(RESTORE, RESTORE, "kata-set-param maxVisits 200", UNLIMITED_PLAYOUTS, "move"),
          engine.commands);
    } finally {
      Lizzie.config = previousConfig;
      Lizzie.leelaz = previous;
    }
  }

  @Test
  void pendingContinuedGameRejectsBoardMovesAndGeneratedMovesUntilSettingsAreReady()
      throws Exception {
    Config previousConfig = Lizzie.config;
    LizzieFrame previousFrame = Lizzie.frame;
    Board previousBoard = Lizzie.board;
    Leelaz previousEngine = Lizzie.leelaz;
    try {
      Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("game-input-gate"));
      Lizzie.config.genmoveGameNoTime = true;
      Lizzie.config.kataVisitsPlayoutsSettings = true;
      Lizzie.config.kataVisits = 100;
      Lizzie.config.limitMyTime = false;
      Lizzie.frame = null;
      Lizzie.leelaz = null;
      Board board = new Board();
      Lizzie.board = board;
      RecordingLeelaz engine = new RecordingLeelaz();
      Lizzie.leelaz = engine;
      LizzieFrame frame = allocate(LizzieFrame.class);
      Lizzie.frame = frame;
      var startNode = board.getHistory().getCurrentHistoryNode();
      var ready = new CompletableFuture<String>();
      engine.pending = ready;
      SwingUtilities.invokeAndWait(() -> {
        frame.new HumanGameStart(engine, false, () -> engine.commands.add("first move")).start();
        assertTrue(frame.isHumanGameStartPending());
        // P key and explicit-color console play reach these same Board entry points.
        board.pass();
        board.place(0, 0);
        assertSame(startNode, board.getHistory().getCurrentHistoryNode());
        assertFalse(engine.genmove("B", true));
        assertFalse(engine.genmove("B", false));
        assertFalse(engine.sendRawConsoleCommand("17 kata-genmove_analyze B 10"));
        assertEquals(List.of(RESTORE), engine.commands);
        ready.complete("10");
      });
      SwingUtilities.invokeAndWait(() -> {
        assertFalse(frame.isHumanGameStartPending());
        assertTrue(frame.allowPlaceStone);
        assertEquals(
            List.of(RESTORE, "kata-set-param maxVisits 100", UNLIMITED_PLAYOUTS, "first move"),
            engine.commands);
      });
    } finally {
      Lizzie.frame = previousFrame;
      Lizzie.board = previousBoard;
      Lizzie.leelaz = previousEngine;
      Lizzie.config = previousConfig;
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class NoTimerManager extends EngineManager {
    NoTimerManager() {
      super(List.of());
    }

    @Override
    public void StartCountDown() {}
  }

  private static final class RecordingLeelaz extends Leelaz {
    private final List<String> commands = new ArrayList<>();
    /** Commands sent so that the engine records them for the restore after the game. */
    private final List<String> recorded = new ArrayList<>();
    private String maxTime;
    private CompletableFuture<String> pending;

    @Override
    public CompletableFuture<String> prepareHumanGameSearchLimits(boolean needsEngineTime) {
      if (pending != null) return pending;
      return super.prepareHumanGameSearchLimits(needsEngineTime);
    }

    private RecordingLeelaz() throws Exception {
      super("");
    }

    @Override
    public void sendCommand(String command) {
      commands.add(command);
    }

    @Override
    public void sendSearchLimitCommand(String command) {
      recorded.add(command);
      super.sendSearchLimitCommand(command);
    }

    @Override
    public void restoreSearchLimits() {
      commands.add(RESTORE);
    }

    @Override
    public String readKataGoMaxTimeForGame() {
      assertTrue(!SwingUtilities.isEventDispatchThread());
      commands.add("kata-get-param maxTime");
      return maxTime;
    }
  }
}
