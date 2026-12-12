package featurecat.lizzie.gui;

import featurecat.lizzie.Config;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import java.util.List;
import java.util.function.Supplier;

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

  /**
   * Commands for the new-game visits and playouts fields.
   *
   * <p>When both fields are unlimited and the move time is unlimited too, these commands would
   * leave a move with no limit at all, so {@code genmove} would never answer. They are left out
   * then, and the engine keeps its own visits, playouts and time fallback. With engine-owned time,
   * {@code engineMaxTime} is asked for the engine's current maxTime, and only in that case; null
   * means unknown and counts as unlimited.
   */
  static List<String> searchLimitCommands(
      Mode mode, int fixedSeconds, int visits, int playouts, Supplier<String> engineMaxTime) {
    if (visits <= 0 && playouts <= 0 && !limitsMoveTime(mode, fixedSeconds, engineMaxTime)) {
      return List.of();
    }
    return List.of(
        "kata-set-param maxVisits " + (visits > 0 ? visits : UNLIMITED_SEARCH_COUNT),
        "kata-set-param maxPlayouts " + (playouts > 0 ? playouts : UNLIMITED_SEARCH_COUNT));
  }

  private static boolean limitsMoveTime(
      Mode mode, int fixedSeconds, Supplier<String> engineMaxTime) {
    return switch (mode) {
      case ENGINE_OWNED -> isFiniteMaxTime(engineMaxTime.get());
      case FIXED -> fixedSeconds > 0;
      case RAW_ADVANCED, KATAGO_ADVANCED -> true;
    };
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
    return engine != null
        && RemoteComputeConfig.isCustomWebSocketEngineCommand(engine.getEngineCommand());
  }
}
