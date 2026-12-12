package featurecat.lizzie.gui;

import featurecat.lizzie.Config;
import featurecat.lizzie.analysis.GtpCommandText;
import featurecat.lizzie.analysis.Leelaz;
import java.util.List;

public final class DesktopTimeControl {
  public enum Mode {
    ENGINE_OWNED,
    FIXED,
    RAW_ADVANCED,
    KATAGO_ADVANCED
  }

  public enum SideMode {
    ENGINE_OWNED,
    FIXED,
    RAW_ADVANCED
  }

  private DesktopTimeControl() {}

  static Mode selectedMode(boolean rawAdvanced, boolean kataGoAdvanced) {
    return selectedMode(rawAdvanced, kataGoAdvanced, false);
  }

  static Mode selectedMode(boolean rawAdvanced, boolean kataGoAdvanced, boolean engineOwned) {
    if (engineOwned) return Mode.ENGINE_OWNED;
    if (rawAdvanced) return Mode.RAW_ADVANCED;
    if (kataGoAdvanced) return Mode.KATAGO_ADVANCED;
    return Mode.FIXED;
  }

  static boolean rejectsHumanGame(Leelaz engine, Mode mode, boolean noClock) {
    return !noClock
        && mode != Mode.ENGINE_OWNED
        && mode != Mode.FIXED
        && isWebSocket(engine);
  }

  public static boolean rejectsEngineGame(
      List<Leelaz> engines, int blackEngineIndex, int whiteEngineIndex, boolean advancedClock) {
    SideMode mode = advancedClock ? SideMode.RAW_ADVANCED : SideMode.FIXED;
    return rejectsEngineGame(engines, blackEngineIndex, whiteEngineIndex, mode, mode);
  }

  public static boolean rejectsEngineGame(
      List<Leelaz> engines,
      int blackEngineIndex,
      int whiteEngineIndex,
      SideMode black,
      SideMode white) {
    return (black == SideMode.RAW_ADVANCED && isWebSocket(engines.get(blackEngineIndex)))
        || (white == SideMode.RAW_ADVANCED && isWebSocket(engines.get(whiteEngineIndex)));
  }

  static boolean submitHumanSelection(
      Config config,
      Leelaz engine,
      Mode mode,
      int kataTimeType,
      boolean noClock,
      Runnable unsupportedWarning) {
    if (rejectsHumanGame(engine, mode, noClock)) {
      unsupportedWarning.run();
      return false;
    }
    commitHumanSelection(config, mode, kataTimeType);
    return true;
  }

  static void commitHumanSelection(Config config, Mode mode, int kataTimeType) {
    config.advanceTimeSettings = mode == Mode.RAW_ADVANCED;
    config.kataTimeSettings = mode == Mode.KATAGO_ADVANCED;
    config.genmoveGameNoTime = mode == Mode.ENGINE_OWNED;
    config.kataTimeType = kataTimeType;
    config.uiConfig.put("advance-time-settings", config.advanceTimeSettings);
    config.uiConfig.put("kata-time-settings", config.kataTimeSettings);
    config.uiConfig.put("genmove-game-notime", config.genmoveGameNoTime);
    config.uiConfig.put("kata-time-type", config.kataTimeType);
  }

  public static boolean shouldEmitClientTimeOverride(Mode mode) {
    return mode != Mode.ENGINE_OWNED;
  }

  static boolean usesFixedMoveSeconds(Mode mode) {
    return mode == Mode.FIXED;
  }

  /** Sent for a visits or playouts field left at 0 or blank, which the dialog calls unlimited. */
  static final String UNLIMITED_SEARCH_COUNT = "1125899906842624";

  /** KataGo's maxTime default and the value KG-next sends for an unlimited fixed move time. */
  private static final double UNLIMITED_MAX_TIME_SECONDS = 1e20;

  /** Only count limits the transport can actually apply. WebSocket rejects maxPlayouts. */
  record SearchLimits(
      Mode mode, int fixedSeconds, String advancedCommand, int visits, int playouts, boolean webSocket) {
    private boolean hasCountLimit() {
      return visits > 0 || (!webSocket && playouts > 0);
    }

    boolean needsEngineTime() {
      return !hasCountLimit() && mode == Mode.ENGINE_OWNED;
    }

    List<String> commands(String engineMaxTime) {
      if (!hasCountLimit() && !limitsMoveTime(engineMaxTime)) return List.of();
      String visitCommand = "kata-set-param maxVisits " + (visits > 0 ? visits : UNLIMITED_SEARCH_COUNT);
      if (webSocket) return List.of(visitCommand);
      return List.of(
          visitCommand,
          "kata-set-param maxPlayouts " + (playouts > 0 ? playouts : UNLIMITED_SEARCH_COUNT));
    }

    private boolean limitsMoveTime(String engineMaxTime) {
      return switch (mode) {
        case ENGINE_OWNED -> isFiniteMaxTime(engineMaxTime);
        case FIXED -> fixedSeconds > 0;
        case RAW_ADVANCED -> rawClockLimitsMove(advancedCommand);
        case KATAGO_ADVANCED -> true;
      };
    }
  }

  private static boolean rawClockLimitsMove(String command) {
    String[] words = GtpCommandText.parse(command).payload().split("\\s+");
    if (words.length < 2) return false;
    if (words[0].equals("time_settings")) return canadianClockLimitsMove(words, 1);
    if (!words[0].equals("kata-time_settings") && !words[0].equals("kgs-time_settings")) {
      return false;
    }
    return switch (words[1].toLowerCase(java.util.Locale.ROOT)) {
      case "canadian" -> canadianClockLimitsMove(words, 2);
      case "absolute", "byoyomi", "fischer", "fischer-capped" -> true;
      default -> false; // Includes "none".
    };
  }

  // GTP and KataGo treat positive overtime with zero stones as no clock.
  private static boolean canadianClockLimitsMove(String[] words, int start) {
    if (words.length < start + 3) return false;
    try {
      return Integer.parseInt(words[start + 2]) > 0 || Double.parseDouble(words[start + 1]) == 0;
    } catch (NumberFormatException invalid) {
      return false;
    }
  }

  /** Reads KataGo's {@code 1e+20} and the WebSocket adapter's {@code 1.0E20} alike. */
  static boolean isFiniteMaxTime(String value) {
    if (value == null) return false;
    try {
      return Double.parseDouble(value.trim()) < UNLIMITED_MAX_TIME_SECONDS;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  public static boolean shouldSendHumanTimeOnEngineReady(
      boolean genmovePlaying, boolean analysisPlaying) {
    return genmovePlaying && !analysisPlaying;
  }

  static void commitEngineGameSelection(Config config, boolean advancedClock) {
    config.pkAdvanceTimeSettings = advancedClock;
    config.uiConfig.put("pk-advance-time-settings", advancedClock);
  }

  public static void commitEngineGameSelection(Config config, SideMode black, SideMode white) {
    config.uiConfig.put("pk-black-time-mode", black.name());
    config.uiConfig.put("pk-white-time-mode", white.name());
    config.pkAdvanceTimeSettings =
        black == SideMode.RAW_ADVANCED && white == SideMode.RAW_ADVANCED;
    config.uiConfig.put("pk-advance-time-settings", config.pkAdvanceTimeSettings);
  }

  static SideMode selectedEngineGameSideMode(boolean advanced, boolean engineOwned) {
    if (engineOwned) return SideMode.ENGINE_OWNED;
    if (advanced) return SideMode.RAW_ADVANCED;
    return SideMode.FIXED;
  }

  public static SideMode loadEngineGameSideMode(Config config, boolean black) {
    String key = black ? "pk-black-time-mode" : "pk-white-time-mode";
    String savedMode = config.uiConfig.optString(key, "").trim();
    for (SideMode mode : SideMode.values()) {
      if (mode.name().equalsIgnoreCase(savedMode)) return mode;
    }
    return config.pkAdvanceTimeSettings ? SideMode.RAW_ADVANCED : SideMode.FIXED;
  }

  public static void applyEngineGameTime(
      Leelaz engine, SideMode mode, int fixedSeconds, String advancedCommand) {
    if (mode == SideMode.ENGINE_OWNED) return;
    if (mode == SideMode.FIXED) {
      sendEngineGameFixedTime(engine, fixedSeconds);
      return;
    }
    engine.sendSearchLimitCommand(advancedCommand);
  }

  public static int fixedSecondsForToolbar(
      SideMode mode, boolean toolbarTimeSelected, int parsedSeconds) {
    return mode == SideMode.FIXED && toolbarTimeSelected ? parsedSeconds : -1;
  }

  public static void sendEngineGameFixedTime(Leelaz engine, int seconds) {
    if (seconds <= 0) return;
    if (isWebSocket(engine)) {
      engine.sendSearchLimitCommand("kata-time_settings none");
      engine.sendSearchLimitCommand(LizzieFrame.buildKataGoFixedMoveTimeCommand(seconds));
    } else {
      engine.sendSearchLimitCommand(LizzieFrame.buildDefaultAiMoveTimeSettings(seconds));
    }
  }

  static boolean isWebSocket(Leelaz engine) {
    return engine != null && engine.usesKataGoWebSocket();
  }
}
