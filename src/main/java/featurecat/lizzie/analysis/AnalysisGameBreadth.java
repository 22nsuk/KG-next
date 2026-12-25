package featurecat.lizzie.analysis;

import java.util.List;
import java.util.stream.Stream;

/** One human analysis game that wants the breadth off in its engines for as long as it lasts. */
public final class AnalysisGameBreadth {
  private enum Stage {
    PLAYED,
    OVER,
    /** Over, and the engines keep what they have. */
    KEPT
  }

  private final List<Leelaz> engines;
  private volatile Stage stage = Stage.PLAYED;

  public AnalysisGameBreadth(Stream<Leelaz> engines) {
    this.engines = engines.filter(AnalysisGameBreadth::hasBreadth).distinct().toList();
  }

  private static boolean hasBreadth(Leelaz engine) {
    return engine != null && engine.isKatago;
  }

  boolean isPlayed() {
    return stage == Stage.PLAYED;
  }

  boolean isKept() {
    return stage == Stage.KEPT;
  }

  public void turnOff() {
    engines.forEach(engine -> engine.turnOffBreadth(this));
  }

  /**
   * Each engine gets its own value back, whichever one is in front by now. An engine that came to
   * the front during the game is only asked, to show the value it has.
   */
  public void end(Leelaz front) {
    stage = Stage.OVER; // First, so no engine is turned off behind the question below.
    Stream.concat(engines.stream(), Stream.of(front).filter(AnalysisGameBreadth::hasBreadth))
        .distinct()
        .forEach(Leelaz::settleBreadthAfterGame);
  }

  /** Ends the game without bringing anything back; no later game does it either. */
  public void keep() {
    stage = Stage.KEPT;
    engines.forEach(Leelaz::keepBreadthOfGame);
  }
}
