package featurecat.lizzie.analysis;

import java.util.ArrayList;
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

  String analysisPlayer(boolean isBlack) {
    String name = (isBlack ? blackPlayer : whitePlayer).replace(" ", "");
    return name.length() > 21 ? name.substring(0, 20) : name;
  }
}
