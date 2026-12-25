package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import java.time.LocalDate;
import java.util.List;

/** Replays published reports for the watched board or a save with frozen settings. */
final class ContributionReplay {
  private final ContributeGameInfo game;
  private final String date;
  private final String rootComment;
  private final BoardData.ContributionSaveSettings analysis;
  private final SGFParser.ContributionSaveFormat format;

  ContributionReplay(ContributeGameInfo source, String rules) {
    game = source.copyForReplay();
    date = LocalDate.now().toString();
    rootComment = contributionRootComment(source, rules);
    analysis = BoardData.ContributionSaveSettings.capture();
    format = new SGFParser.ContributionSaveFormat();
  }

  SGFParser.SaveSnapshot prepare() {
    var history = new BoardHistoryList(BoardData.empty(game.sizeX, game.sizeY));
    history.getGameInfo().setDate(date);
    populateGameHistory(history, game, rootComment, this);
    return format.takeHistory(history);
  }

  static void populateWatchedHistory(BoardHistoryList history, ContributeGameInfo game, String rules) {
    populateGameHistory(history, game, contributionRootComment(game, rules), null);
  }

  private static String contributionRootComment(ContributeGameInfo game, String rules) {
    return rules + "\r\n" + Lizzie.resourceBundle.getString("ContributeView.lblKomi") + game.komi;
  }

  private static void populateGameHistory(BoardHistoryList history, ContributeGameInfo game,
      String rootComment, ContributionReplay replay) {
    history.getStart().getData().addProperty("DZ", game.isRatingGame ? "KB" : "G");
    var info = history.getGameInfo();
    info.markLoaded();
    info.setPlayerBlack(game.blackPlayer.replace(" ", ""));
    info.setPlayerWhite(game.whitePlayer.replace(" ", ""));
    info.setKomiNoMenu(game.komi);
    if (game.complete) info.setResultNoUI(game.gameResult);
    history.getStart().getData().comment = rootComment;
    if (game.initMoveList != null && !game.initMoveList.isEmpty()) {
      for (var stone : game.initMoveList) {
        history.addExtraStone(stone.pos[0], stone.pos[1], stone.isBlack ? Stone.BLACK : Stone.WHITE);
      }
      if (!game.moveList.isEmpty()) history.getData().blackToPlay = game.moveList.get(0).isBlack;
    }
    appendMoves(history, game, game.moveList, replay);
  }

  static void appendMove(BoardHistoryList history, ContributeGameInfo game,
      ContributeMoveInfo move) {
    Stone color = move.isBlack ? Stone.BLACK : Stone.WHITE;
    if (move.isPass) {
      history.pass(color, false, false, false, true);
    } else {
      history.place(move.pos[0], move.pos[1], color, false, false, true,
          false, game.rules.optBoolean(KataGoRules.SUICIDE, false));
    }
  }

  static void appendMoves(BoardHistoryList history, ContributeGameInfo game,
      List<ContributeMoveInfo> moves) {
    appendMoves(history, game, moves, null);
  }

  private static void appendMoves(BoardHistoryList history, ContributeGameInfo game,
      List<ContributeMoveInfo> moves, ContributionReplay replay) {
    if (moves == null) return;
    for (int i = 0; i < moves.size(); i++) {
      ContributeMoveInfo move = moves.get(i);
      if (move.candidates != null) {
        applyMoveAnalysis(history, history.getMainEnd(), game, move, true, replay);
      }
      if (game.complete || i < moves.size() - 1) appendMove(history, game, move);
    }
  }

  static void applyMoveAnalysis(BoardHistoryList history, BoardHistoryNode node,
      ContributeGameInfo game, ContributeMoveInfo move, boolean generateComment) {
    applyMoveAnalysis(history, node, game, move, generateComment, null);
  }

  private static void applyMoveAnalysis(BoardHistoryList history, BoardHistoryNode node,
      ContributeGameInfo game, ContributeMoveInfo move, boolean generateComment,
      ContributionReplay replay) {
    var data = node.getData();
    data.tryToSetContributedBestMoves(
        move.candidates, game.analysisPlayer(move.isBlack), history,
        game.sshSource ? EngineCommandVisibility.HIDDEN : EngineCommandVisibility.VISIBLE,
        move.hasOwnership ? move.ownershipArray : null, replay == null ? null : replay.analysis);
    // The root comment describes the game rules; move summaries belong to played moves.
    if (generateComment && node.previous().isPresent() && data.getPlayouts() > 0) {
      data.setGeneratedComment(() -> replay == null ? SGFParser.formatCommentPk(node, history)
          : replay.format.moveComment(node, history));
    }
  }
}
