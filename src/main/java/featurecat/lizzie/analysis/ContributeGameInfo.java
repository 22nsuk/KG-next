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
    int turn = report.history().size();
    if (turn < moveList.size()) {
      // Earlier moves in the first snapshot have coordinates but no report of their own.
      var existing = moveList.get(turn);
      if (existing.candidates != null || !sameMove(existing, report.move())
          || !startsWith(moveList, report.history())
          || !sameSetup(report.setup())) return false;
      // Save versions distinguish a historical correction from an append by list identity.
      moveList = new ArrayList<>(moveList);
      moveList.set(turn, report.move());
      saved = false;
      return true;
    }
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
    if (!sameSetup(setup)) {
      initMoveList = setup;
    }
    moveList.add(report.move());
  }

  private boolean sameSetup(List<ContributeMoveInfo> setup) {
    return initMoveList != null && setup.size() == initMoveList.size() && startsWith(setup, initMoveList);
  }

  private static boolean sameMove(ContributeMoveInfo a, ContributeMoveInfo b) {
    return a.isBlack == b.isBlack && a.isPass == b.isPass
        && a.pos[0] == b.pos[0] && a.pos[1] == b.pos[1];
  }

  private static boolean startsWith(
      List<ContributeMoveInfo> history, List<ContributeMoveInfo> prefix) {
    if (history.size() < prefix.size()) return false;
    for (int i = 0; i < prefix.size(); i++) {
      if (!sameMove(history.get(i), prefix.get(i))) return false;
    }
    return true;
  }

  String analysisPlayer(boolean isBlack) {
    String name = (isBlack ? blackPlayer : whitePlayer).replace(" ", "");
    return name.length() > 21 ? name.substring(0, 20) : name;
  }

  /** Reports and setup stones are published once. Backfills replace a report and appends extend
   * the live list, so a save only needs its own prefix of references. */
  ContributeGameInfo copyForReplay() {
    var copy = new ContributeGameInfo();
    copy.blackPlayer = blackPlayer;
    copy.whitePlayer = whitePlayer;
    copy.sizeX = sizeX;
    copy.sizeY = sizeY;
    copy.komi = komi;
    copy.rules = new JSONObject().put(KataGoRules.SUICIDE, rules.optBoolean(KataGoRules.SUICIDE));
    copy.initMoveList = initMoveList == null ? null : new ArrayList<>(initMoveList);
    copy.moveList = moveList == null ? null : new ArrayList<>(moveList);
    copy.complete = complete;
    copy.gameResult = gameResult;
    copy.isRatingGame = isRatingGame;
    copy.sshSource = sshSource;
    return copy;
  }
}
