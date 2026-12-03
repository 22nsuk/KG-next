package featurecat.lizzie.analysis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.json.JSONObject;

public class ContributeGameInfo {
  public String gameId;
  public String blackPlayer;
  public String whitePlayer;
  public int sizeX;
  public int sizeY;
  public double komi;
  public JSONObject rules;
  public ArrayList<ContributeMoveInfo> initMoveList;
  public ArrayList<ContributeMoveInfo> moveList;
  public boolean isWatching;
  public boolean complete = false;
  public String gameResult = "";
  // A finished game and its saves can outlive the process that reported its SGF.
  CompletableFuture<String> pendingResult;
  public boolean isRatingGame = false;
  public boolean saved = false;
  /** Whether any metadata for this game came from an SSH connection. */
  public boolean sshSource;

  record MoveReport(
      ArrayList<ContributeMoveInfo> history, ArrayList<ContributeMoveInfo> setup,
      ContributeMoveInfo move) {}

  // A report carries analysis for its last move. Retain it until its predecessor is applied.
  private final Map<Integer, List<MoveReport>> pendingMoves = new HashMap<>();

  boolean hasPendingMoves() {
    return !pendingMoves.isEmpty();
  }

  boolean acceptMove(MoveReport report) {
    if (moveList == null) moveList = report.history(); // Joining a game already in progress.
    if (!startsWith(report.history(), moveList)) return false;
    saved = false;
    if (report.history().size() > moveList.size()) {
      pendingMoves.computeIfAbsent(report.history().size(), ignored -> new ArrayList<>()).add(report);
      return false;
    }
    append(report);
    List<MoveReport> waiting;
    while ((waiting = pendingMoves.remove(moveList.size())) != null) {
      for (var next : waiting) {
        if (startsWith(next.history(), moveList)) {
          append(next);
          break;
        }
      }
    }
    return true;
  }

  private void append(MoveReport report) {
    var setup = report.setup();
    // Save versions and the watched board use setup identity to detect a revised starting position.
    if (initMoveList == null || setup.size() != initMoveList.size()
        || !startsWith(setup, initMoveList)) {
      initMoveList = setup;
    }
    moveList.add(report.move());
  }

  private static boolean startsWith(
      List<ContributeMoveInfo> history, List<ContributeMoveInfo> prefix) {
    if (history.size() < prefix.size()) return false;
    for (int i = 0; i < prefix.size(); i++) {
      var a = history.get(i);
      var b = prefix.get(i);
      if (a.isBlack != b.isBlack || a.isPass != b.isPass
          || a.pos[0] != b.pos[0] || a.pos[1] != b.pos[1]) return false;
    }
    return true;
  }

  String analysisPlayer(boolean isBlack) {
    String name = (isBlack ? blackPlayer : whitePlayer).replace(" ", "");
    return name.length() > 21 ? name.substring(0, 20) : name;
  }
}
