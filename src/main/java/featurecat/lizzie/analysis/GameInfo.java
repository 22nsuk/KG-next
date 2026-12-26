package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.enginegame.EngineGameRecord;
import featurecat.lizzie.enginegame.EngineGameRecordContext;
import featurecat.lizzie.enginegame.EngineGameSaveSnapshot;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.util.Utils;
import java.time.LocalDate;
import java.util.Objects;

public class GameInfo {
  public static final String DEFAULT_NAME_CPU_PLAYER = "Computer";
  public static double DEFAULT_KOMI = 7.5;
  /** Whether the user chose the komi. Only the methods below change it. */
  public boolean changedKomi = false;

  /** Tells one choice of the user from another, also after the game went on to another board. */
  private Object komiChoice;

  /** The online room that the game came from. */
  private String onlineRoom = "";
  private boolean loaded;

  // Plain text; SGFParser owns decoding on import and escaping on serialization.
  private String playerBlack = "";
  private String playerWhite = "";
  // SGF DT expression, including partial dates and lists; null means no imported DT.
  private String date = LocalDate.now().toString();
  private volatile double komi = DEFAULT_KOMI;
  private volatile int handicap = 0;
  private volatile long rulesMetadataRevision;
  private String result = "";
  private EngineGameRecordContext engineGameRecordContext;
  private EngineGameRecord engineGameRecord;
  private EngineGameSaveSnapshot engineGameSaveSnapshot;


  public String getResult() {
    return result;
  }

  public void setResult(String result) {
    this.result = result;
    Lizzie.frame.setResult(result);
  }

  /**
   * Writes a result that was counted with this komi. An engine that starts may change the komi at
   * any moment, so the two are compared and written in one step.
   *
   * @return whether it was written
   */
  public boolean setResultOfKomi(double countedKomi, String result) {
    synchronized (this) {
      if (Double.compare(komi, countedKomi) != 0) return false;
      this.result = result;
    }
    Lizzie.frame.setResult(result);
    return true;
  }

  public void setResultNoUI(String result) {
    this.result = result;
  }

  public String getPlayerBlack() {
    return playerBlack;
  }

  public String getDate() {
    return date;
  }

  public void setDate(String date) {
    this.date = date;
  }

  public void setPlayerBlack(String playerBlack) {
    this.playerBlack = playerBlack;
  }

  public String getPlayerWhite() {
    return playerWhite;
  }

  public String getSaveFileName() {
    if (playerBlack.equals("") && playerWhite.equals(""))
      return Lizzie.resourceBundle.getString("GameInfo.untitled");
    else return playerBlack + "_Vs_" + playerWhite;
  }

  public void setPlayerWhite(String playerWhite) {
    this.playerWhite = playerWhite;
  }

  public double getKomi() {
    return komi;
  }

  public void setKomi(double komi) {
    setKomiNoMenu(komi);
    refreshKomiDisplay();
  }

  /** Refreshes presentation without replaying an asynchronously captured value into game state. */
  public void refreshKomiDisplay() {
    if (LizzieFrame.menu != null && LizzieFrame.menu.txtKomi != null) {
      LizzieFrame.menu.txtKomi.setText(String.valueOf(komi));
    }
    if (Lizzie.frame != null && Lizzie.frame.isInScoreMode && Lizzie.board != null) {
      Lizzie.board.showGroupResult();
    }
  }

  public synchronized void setKomiNoMenu(double komi) {
    if (Double.compare(this.komi, komi) != 0) {
      this.komi = komi;
      rulesMetadataRevision++;
    }
  }

  /** State-only commit: a delayed preset must not overwrite a newer komi or handicap edit. */
  synchronized long applyPresetKomi(
      long expectedRevision, double expectedKomi, int expectedHandicap, double komi) {
    if (rulesMetadataRevision != expectedRevision || Double.compare(this.komi, expectedKomi) != 0
        || handicap != expectedHandicap) return -1L;
    this.komi = komi;
    changeKomi();
    return ++rulesMetadataRevision;
  }

  public long rulesMetadataRevision() {
    return rulesMetadataRevision;
  }

  /** Whether the user may choose this komi: a whole or half number in the range that KataGo takes. */
  public static boolean canChooseKomi(double komi) {
    return Math.abs(komi) <= 400 && Math.rint(komi * 2) == komi * 2;
  }

  public void changeKomi() {
    changedKomi = true;
    komiChoice = new Object();
  }

  /** The last choice of the user, or null when the komi is not chosen. */
  public Object komiChoice() {
    return komiChoice;
  }

  /** The game was read from a record. One without a move or a stone looks like an empty board. */
  public void markLoaded() {
    loaded = true;
  }

  public boolean isLoaded() {
    return loaded;
  }

  /**
   * Another game, which is not from a record, has taken the board: one of an online room or of the
   * screen reader. Only this ends where the komi came from. Asking for a game does not, because the
   * one on the board stays when the other never arrives.
   *
   * @param keepsChoice whether the komi that the user chose is for the new game as well
   */
  public void startOtherGame(boolean keepsChoice) {
    loaded = false;
    onlineRoom = "";
    if (keepsChoice) return;
    changedKomi = false;
    komiChoice = null;
  }

  /**
   * Whether the komi belongs to this game: the user chose it, or a record holds the game. One that
   * an engine or an online room gave does not. This is the only place that decides it.
   */
  public boolean hasOwnKomi() {
    return changedKomi || loaded;
  }

  public void setOnlineRoom(String room) {
    onlineRoom = room;
  }

  public boolean isOfOnlineRoom(String room) {
    return !room.isEmpty() && room.equals(onlineRoom);
  }

  /** For a komi that goes on to another board: whether it is one of a record, a room or the user. */
  public void copyKomiOriginFrom(GameInfo original) {
    changedKomi = original.changedKomi;
    komiChoice = original.komiChoice;
    onlineRoom = original.onlineRoom;
    loaded = original.loaded;
  }

  public int getHandicap() {
    return handicap;
  }

  /**
   * The handicap of a game that was started here. A record or an online room shows its handicap with
   * stones, and another game that the screen reader shows after it has none of that.
   */
  public int getHandicapStartedHere() {
    return loaded || !Utils.isBlank(onlineRoom) ? 0 : handicap;
  }

  public boolean hasSameKomiAndHandicap(GameInfo other) {
    return Double.compare(getKomi(), other.getKomi()) == 0 && getHandicap() == other.getHandicap();
  }

  public synchronized void setHandicap(int handicap) {
    if (this.handicap != handicap) {
      this.handicap = handicap;
      rulesMetadataRevision++;
    }
  }

  public boolean hasEngineGameHistory() {
    return engineGameRecord != null
        || engineGameRecordContext != null
        || engineGameSaveSnapshot != null;
  }

  public EngineGameRecordContext engineGameRecordContext() {
    return engineGameRecordContext;
  }

  public EngineGameRecord engineGameRecord() {
    return engineGameRecord;
  }

  public EngineGameSaveSnapshot engineGameSaveSnapshot() {
    return engineGameSaveSnapshot;
  }

  public void attachEngineGameRecordContext(EngineGameRecordContext context) {
    if (engineGameRecord != null) {
      return;
    }
    this.engineGameRecordContext = Objects.requireNonNull(context, "context");
  }

  public void freezeEngineGameRecord(EngineGameRecord record) {
    if (engineGameRecord != null) {
      return;
    }
    this.engineGameRecord = Objects.requireNonNull(record, "record");
    if (engineGameRecordContext == null) {
      engineGameRecordContext = record.context();
    }
  }

  public void setEngineGameSaveSnapshot(EngineGameSaveSnapshot snapshot) {
    this.engineGameSaveSnapshot = snapshot;
  }

  public void copyEngineGameHistoryFrom(GameInfo original) {
    if (original == null) {
      return;
    }
    engineGameRecordContext = original.engineGameRecordContext;
    engineGameRecord = original.engineGameRecord;
    engineGameSaveSnapshot = original.engineGameSaveSnapshot;
  }

  /** Detached save metadata; unlike setters, this must not call the UI while history is locked. */
  public GameInfo copyForSave() {
    GameInfo copy = new GameInfo();
    copy.playerBlack = playerBlack;
    copy.playerWhite = playerWhite;
    copy.date = date;
    copy.komi = komi;
    copy.copyKomiOriginFrom(this);
    copy.handicap = handicap;
    copy.result = result;
    copy.copyEngineGameHistoryFrom(this);
    return copy;
  }

  public void clearEngineGameHistory() {
    engineGameRecordContext = null;
    engineGameRecord = null;
    engineGameSaveSnapshot = null;
  }

  public void resetAllNoKomi() {
    resetAllNoKomiNoUI();
    Lizzie.frame.setResult("");
  }

  public void resetAllNoKomiNoUI() {
    setHandicap(0);
    this.playerBlack = "";
    this.playerWhite = "";
    this.date = LocalDate.now().toString();
    this.result = "";
    clearEngineGameHistory();
  }
}
