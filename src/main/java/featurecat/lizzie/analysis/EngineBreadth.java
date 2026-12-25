package featurecat.lizzie.analysis;

/**
 * Whose breadth one engine process has. The engine answers in the order of its commands, so only
 * accepted answers change this record and the last one decides. A game turns off only a breadth
 * that is known here: while {@link #offForGame} is set, {@link #own} is the value to bring back.
 */
final class EngineBreadth {
  /** The last accepted value from outside a game; null if only the engine can tell. */
  private Double own;

  /** The last accepted change was the 0 of a game. */
  private boolean offForGame;

  /** The latest game that asked to turn the breadth off. */
  private AnalysisGameBreadth game;

  /** The screen still has to show what the engine has after a game. */
  private boolean endUnshown;

  /** Returns false for a game that is already over; it must not replace the next one. */
  synchronized boolean startGame(AnalysisGameBreadth started) {
    if (!started.isPlayed()) return false;
    game = started;
    endUnshown = false;
    return true;
  }

  synchronized void endGame() {
    endUnshown = true;
  }

  synchronized boolean isEndUnshown() {
    return endUnshown;
  }

  /** The breadth to show, once after a game; null if there is none or only the engine can tell. */
  synchronized Double takeEndToShow() {
    if (!endUnshown || isInGame()) return null;
    endUnshown = false;
    return ownInEffect();
  }

  private boolean isInGame() {
    return game != null && game.isPlayed();
  }

  synchronized boolean mayTurnOffFor(AnalysisGameBreadth asking) {
    return asking.isPlayed() && own != null && own != 0;
  }

  /** The engine accepted a change; {@code writer} is null unless a game turned the breadth off. */
  synchronized void accept(Double value, AnalysisGameBreadth writer) {
    offForGame = writer != null && !writer.isKept();
    if (!offForGame) own = value;
  }

  /** The engine told its breadth. */
  synchronized void observe(double value) {
    if (!offForGame) own = value;
  }

  synchronized void keepAsLeftByGame() {
    if (offForGame) accept(0.0, null);
  }

  /** The value a finished game still has to bring back; null if there is none. */
  synchronized Double toBringBack() {
    return offForGame && !isInGame() ? own : null;
  }

  /** The breadth the engine has outside games; null while it is off for one or unknown. */
  private Double ownInEffect() {
    return offForGame ? null : own;
  }
}
