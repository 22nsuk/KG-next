package featurecat.lizzie.analysis;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryNode;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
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
    request.put("rules", RequestRules.fromConfig(Lizzie.config, false).value());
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

  /** Keep a selected rules value paired with the disclosure policy of its source. */
  record RequestRules(Object value, boolean protectedOutput) {
    static RequestRules fromConfig(Config config, boolean remoteGtp) {
      if (config == null) return new RequestRules("tromp-taylor", false);
      if (config.analysisUseCurrentRules) {
        var observed = config.currentRulesReadback();
        String line = observed.line() == null ? "" : observed.line().trim();
        if (line.startsWith("=")) line = KataGoRules.stripGtpPrefix(line);
        if (!line.isEmpty()) return encode(line, observed.protectedOutput(), remoteGtp);
        if (!config.autoLoadKataRules) return new RequestRules("tromp-taylor", false);
        var stored = config.startupRulesPreference();
        return encode(stored.line(), stored.protectedOutput(), remoteGtp);
      }
      return encode(config.analysisSpecificRules, false, remoteGtp);
    }

    private static RequestRules encode(String rules, boolean protectedOutput, boolean remoteGtp) {
      if (rules == null || rules.isBlank()) return new RequestRules("tromp-taylor", false);
      rules = rules.trim();
      if (remoteGtp) return new RequestRules(rules, protectedOutput);
      if (rules.startsWith("{")) {
        try {
          return new RequestRules(new JSONObject(rules), protectedOutput);
        } catch (JSONException invalidJson) {
          // The parser can quote a private key from a malformed legacy preference.
          if (protectedOutput) throw new JSONException("Invalid KataGo rules JSON");
          throw invalidJson;
        }
      }
      String preset = KataGoRules.presetName(rules)
          .orElseThrow(() -> new JSONException("Unrecognized KataGo rules preset"));
      return new RequestRules(preset, protectedOutput);
    }
  }
}
