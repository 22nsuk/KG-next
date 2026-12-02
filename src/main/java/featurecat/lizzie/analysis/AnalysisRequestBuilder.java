package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryNode;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

public class AnalysisRequestBuilder {

  public static JSONObject buildRequest(
      String id,
      BoardHistoryNode analyzeNode,
      int maxVisits,
      boolean includePVVisits,
      boolean includeOwnership,
      boolean includeMovesOwnership) {
    BoardHistoryNode snapshotAnchor = AnalysisEngine.jsonAnalysisAnchor(analyzeNode);
    if (AnalysisEngine.isUnplayableAnchor(snapshotAnchor)) {
      throw new IllegalArgumentException(ExactSnapshotEngineRestore.ZERO_LIBERTY_POSITION_DETAIL);
    }
    JSONObject request = new JSONObject();
    request.put("id", id);
    request.put("maxVisits", maxVisits);
    request.put("includePVVisits", includePVVisits);
    request.put("includeOwnership", includeOwnership);
    request.put("includeMovesOwnership", includeMovesOwnership);
    addRules(request);
    var scoring = SnapshotScoring.at(snapshotAnchor, Lizzie.board.getHistory().getGameInfo().getHandicap());
    var conflict = scoring.afterReplay(snapshotAnchor, analyzeNode).requestConflict(request.get("rules"));
    if (conflict != null) throw new IllegalArgumentException(conflict.detail);
    request.put("komi", Lizzie.board.getHistory().getGameInfo().getKomi());
    request.put("boardXSize", Board.boardWidth);
    request.put("boardYSize", Board.boardHeight);
    addAnalysisPosition(request, analyzeNode, snapshotAnchor);
    return request;
  }

  static void addAnalysisPosition(
      JSONObject request, BoardHistoryNode analyzeNode, BoardHistoryNode snapshotAnchor) {
    BoardHistoryNode initialStateAnchor = AnalysisEngine.resolveInitialStateAnchor(snapshotAnchor);
    ArrayList<String[]> initialStoneList = AnalysisEngine.collectInitialStones(initialStateAnchor);
    if (!initialStoneList.isEmpty()) {
      request.put("initialStones", initialStoneList);
    }
    ArrayList<String[]> moveList =
        AnalysisEngine.collectHistoryActions(analyzeNode, snapshotAnchor);
    String initialPlayer = AnalysisEngine.collectInitialPlayer(initialStateAnchor);
    if (moveList.isEmpty() && (initialPlayer != null || !analyzeNode.getData().blackToPlay)) {
      initialPlayer = analyzeNode.getData().blackToPlay ? "B" : "W";
    }
    if (initialPlayer != null) {
      request.put("initialPlayer", initialPlayer);
    }
    request.put("moves", moveList);
    request.put("analyzeTurns", List.of(moveList.size()));
    request.put("overrideSettings", new JSONObject().put("reportAnalysisWinratesAs", "SIDETOMOVE"));
  }

  static void addRules(JSONObject request) {
    JSONObject ruleSettings;
    String currentRules = Lizzie.config.currentRulesReadback().line();
    if (!Lizzie.config.analysisUseCurrentRules) {
      if (!Lizzie.config.analysisSpecificRules.equals("")) {
        ruleSettings = new JSONObject(Lizzie.config.analysisSpecificRules);
        request.put("rules", ruleSettings);
      } else request.put("rules", "tromp-taylor");
    } else if (!currentRules.equals("")) {
      ruleSettings = new JSONObject(currentRules.substring(2));
      request.put("rules", ruleSettings);
    } else if (Lizzie.config.autoLoadKataRules && !Lizzie.config.kataRules.equals("")) {
      ruleSettings = new JSONObject(Lizzie.config.kataRules);
      request.put("rules", ruleSettings);
    } else request.put("rules", "tromp-taylor");
  }
}
