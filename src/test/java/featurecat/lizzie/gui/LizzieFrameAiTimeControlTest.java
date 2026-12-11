package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Leelaz;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LizzieFrameAiTimeControlTest {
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
      Lizzie.config = ConfigTestHelper.createForTests(Files.createTempDirectory("lizzie-ai-time"));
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
          ConfigTestHelper.createForTests(Files.createTempDirectory("lizzie-ai-time-non-katago"));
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
          ConfigTestHelper.createForTests(Files.createTempDirectory("lizzie-ai-time-owned-kata"));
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
          ConfigTestHelper.createForTests(Files.createTempDirectory("lizzie-ai-time-owned-gtp"));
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
          ConfigTestHelper.createForTests(Files.createTempDirectory("lizzie-game-search"));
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

      if (!Lizzie.config.genmoveGameNoTime) LizzieFrame.sendAiTime(false, engine, false);
      LizzieFrame.sendHumanGameSearchLimits(engine);

      return engine.commands;
    } finally {
      Lizzie.config = previousConfig;
    }
  }

  private static final class RecordingLeelaz extends Leelaz {
    private final List<String> commands = new ArrayList<>();
    private String maxTime;

    private RecordingLeelaz() throws Exception {
      super("");
    }

    @Override
    public void sendCommand(String command) {
      commands.add(command);
    }

    @Override
    public String readKataGoMaxTimeForGame() {
      commands.add("kata-get-param maxTime");
      return maxTime;
    }
  }
}
