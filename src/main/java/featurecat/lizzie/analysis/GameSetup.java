package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.BoardHistoryNode;

/**
 * The engine, as it runs, and the position that a game is set up with. The user may go on with
 * others before the game begins, so it is compared with them in the event that does.
 */
public record GameSetup(
    Leelaz engine, Object incarnation, long primaryGeneration, BoardHistoryNode node) {

  /** To be called on the event thread. */
  public static GameSetup of(Leelaz engine) {
    return new GameSetup(
        engine,
        engine.engineIncarnationSnapshot(),
        Lizzie.capturePrimaryEngineGeneration(engine),
        Lizzie.board.getHistory().getCurrentHistoryNode());
  }

  public boolean hasTheEngine() {
    return engine == Lizzie.leelaz
        && Lizzie.capturePrimaryEngineGeneration(engine) == primaryGeneration;
  }

  public boolean hasTheEngineAndBoard() {
    return hasTheEngine() && Lizzie.board.getHistory().getCurrentHistoryNode() == node;
  }

  /** Also whether the engine still has what the game has told it, which a restart would end. */
  public boolean isUnchanged() {
    return hasTheEngineAndBoard() && engine.engineIncarnationSnapshot() == incarnation;
  }
}
