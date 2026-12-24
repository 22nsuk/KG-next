package featurecat.lizzie.rules;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.AnalysisProvenance;
import featurecat.lizzie.analysis.EngineCommandVisibility;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.logging.EngineObservation;
import java.util.*;
import java.util.function.Supplier;

/**
 * One position and its analysis. This object's monitor guards the analysis and the {@link NodeInfo}s
 * of its {@link BoardHistoryNode}, which describe the move played from here.
 *
 * <p>Lock order: {@link Board}, history, a move's payload, its parent's payload. Never lock a Board,
 * a history or a child's payload while holding a payload. See
 * docs/ANALYSIS_REFRESH_PERFORMANCE.md.
 */
public class BoardData implements Cloneable {
  public int moveNumber;
  public int moveMNNumber;
  public Optional<int[]> lastMove;
  public int[] moveNumberList;
  // Some explicit turn overrides do not advance Board.contextRevision; captures recheck this value.
  public volatile boolean blackToPlay;
  // Null is the legacy/current-position convention. Retained payloads keep their original turn.
  private Boolean primaryAnalysisBlackToPlay;
  private Boolean secondaryAnalysisBlackToPlay;

  public synchronized boolean analysisBlackToPlay(boolean secondary) {
    return storedAnalysisTurn(secondary);
  }

  private boolean storedAnalysisTurn(boolean secondary) {
    Boolean turn = secondary ? secondaryAnalysisBlackToPlay : primaryAnalysisBlackToPlay;
    return turn == null ? blackToPlay : turn;
  }

  synchronized void setAnalysisBlackToPlay(boolean secondary, Boolean turn) {
    if (secondary) secondaryAnalysisBlackToPlay = turn;
    else primaryAnalysisBlackToPlay = turn;
  }

  /** A turn edit invalidates live work, but does not reinterpret either saved evaluation. */
  public synchronized void togglePlayerToMove() {
    if (getPlayouts() > 0) primaryAnalysisBlackToPlay = analysisBlackToPlay(false);
    if (getPlayouts2() > 0) secondaryAnalysisBlackToPlay = analysisBlackToPlay(true);
    blackToPlay = !blackToPlay;
    setProperty("PL", blackToPlay ? "B" : "W");
    invalidatePrimaryAnalysis();
    invalidateSecondaryAnalysis();
  }
  public boolean dummy;
  // added for change bestmoves when playouts is not increased

  public Stone lastMoveColor;
  public Stone[] stones;
  public Zobrist zobrist;
  public boolean verify;

  public double winrate;
  public double winrate2;
  private int playouts;
  private int playouts2;
  public double scoreMean;
  public double scoreMean2;
  public double scoreStdev;
  public double scoreStdev2;
  // public double scoreMeanBoard;
  // public double scoreMeanBoard2;
  public List<MoveData> bestMoves;
  public List<MoveData> bestMovesOutOfRange;
  public List<MoveData> bestMoves2;
  public List<MoveData> bestMoves2OutOfRange;
  /** Exact root counts; -1 denotes legacy/unknown totals in the corresponding slot. */
  public int rootVisits = -1;
  public int rootVisits2 = -1;
  private Object analysisSource;
  private Object analysisSource2;
  private AnalysisProvenance primaryAnalysisProvenance;
  private AnalysisProvenance primaryOwnershipProvenance;
  private AnalysisProvenance secondaryAnalysisProvenance;
  private AnalysisProvenance secondaryOwnershipProvenance;
  // A run token grants reuse only within one explicit reassessment. Copies and SGFs never carry it.
  private Object primaryAnalysisRun;
  // Keep the original header fallback with its digest, before KGP or candidate limits are applied.
  // A later KGP-only import must not mistake the preceding KGP's WRN for the header's value.
  private record ImportedAnalysis(String digest, Double wrn) {}
  private ImportedAnalysis importedPrimaryAnalysis;
  private ImportedAnalysis importedSecondaryAnalysis;

  public synchronized AnalysisProvenance primaryAnalysisProvenance() {
    return primaryAnalysisProvenance;
  }

  public synchronized AnalysisProvenance primaryOwnershipProvenance() {
    return primaryOwnershipProvenance;
  }

  public synchronized AnalysisProvenance secondaryAnalysisProvenance() {
    return secondaryAnalysisProvenance;
  }

  public synchronized AnalysisProvenance secondaryOwnershipProvenance() {
    return secondaryOwnershipProvenance;
  }

  public synchronized void setPrimaryAnalysisProvenance(AnalysisProvenance provenance) {
    primaryAnalysisProvenance = provenance;
  }

  public synchronized void setPrimaryOwnershipProvenance(AnalysisProvenance provenance) {
    primaryOwnershipProvenance = provenance;
  }

  public synchronized void setSecondaryAnalysisProvenance(AnalysisProvenance provenance) {
    secondaryAnalysisProvenance = provenance;
  }

  public synchronized void setSecondaryOwnershipProvenance(AnalysisProvenance provenance) {
    secondaryOwnershipProvenance = provenance;
  }

  public synchronized boolean hasRestrictedPrimaryAnalysis() {
    return hasMoveRestrictions(primaryAnalysisProvenance);
  }

  public synchronized boolean hasRestrictedPrimaryOwnership() {
    return hasMoveRestrictions(primaryOwnershipProvenance);
  }

  private static boolean hasMoveRestrictions(AnalysisProvenance provenance) {
    return provenance != null && provenance.moveRestrictions() != null;
  }

  private static boolean differentMoveRestrictions(
      AnalysisProvenance cached, AnalysisProvenance incoming) {
    return !Objects.equals(cached == null ? null : cached.moveRestrictions(),
        incoming == null ? null : incoming.moveRestrictions());
  }

  String importedAnalysisDigest(boolean secondary) {
    ImportedAnalysis imported = importedAnalysis(secondary);
    return imported == null ? null : imported.digest();
  }

  Double importedAnalysisWrn(boolean secondary) {
    ImportedAnalysis imported = importedAnalysis(secondary);
    return imported == null ? null : imported.wrn();
  }

  private ImportedAnalysis importedAnalysis(boolean secondary) {
    return secondary ? importedSecondaryAnalysis : importedPrimaryAnalysis;
  }

  void setImportedAnalysis(boolean secondary, String digest, Double wrn) {
    ImportedAnalysis imported = digest == null ? null : new ImportedAnalysis(digest, wrn);
    if (secondary) importedSecondaryAnalysis = imported;
    else importedPrimaryAnalysis = imported;
  }

  void copyImportedAnalysisFrom(BoardData source, boolean secondary) {
    if (secondary) importedSecondaryAnalysis = source.importedSecondaryAnalysis;
    else importedPrimaryAnalysis = source.importedPrimaryAnalysis;
  }

  private void discardImportedAnalysisMetadata(boolean secondary) {
    setImportedAnalysis(secondary, null, null);
    // An opaque future schema cannot safely be retained after replacing the payload it described.
    properties.remove("KGP");
  }

  public enum AnalysisAdoption { REJECTED, OWNERSHIP_ONLY, FULL }

  /** Called only after the engine has revalidated the exact ordinary output owner. */
  public synchronized AnalysisAdoption adoptOrdinaryAnalysis(
      List<MoveData> moves, String engineName, Leelaz engine, int totalVisits,
      int exactRootVisits, List<Double> ownership, Object source, boolean secondary,
      boolean forceFull) {
    if (moves == null || moves.isEmpty()) return AnalysisAdoption.REJECTED;
    int cached = secondary ? playouts2 : playouts;
    int cachedRoot = secondary ? rootVisits2 : rootVisits;
    Object cachedSource = secondary ? analysisSource2 : analysisSource;
    boolean invalidated = secondary ? isChanged2 : isChanged;
    double cachedPda = secondary ? pda2 : pda;
    boolean sameSource = source != null && source == cachedSource;
    int incomingEdgeVisits = exactRootVisits < 0 ? knownRootEdgeVisits(moves) : -1;
    boolean comparable = cachedRoot < 0 || exactRootVisits >= 0 || incomingEdgeVisits >= 0;
    int comparisonVisits = cachedRoot < 0 && exactRootVisits >= 0
        ? MoveData.getPlayouts(moves)
        : cachedRoot >= 0 && exactRootVisits < 0 ? incomingEdgeVisits : totalVisits;
    boolean protectedCache = Lizzie.config.enableLizzieCache && !Lizzie.config.isAutoAna
        && (secondary || !Lizzie.engineGame.current().playing());
    AnalysisProvenance incomingProvenance = engine.captureAnalysisProvenance();
    boolean changedRestrictions = differentMoveRestrictions(
        secondary ? secondaryAnalysisProvenance : primaryAnalysisProvenance, incomingProvenance);
    boolean full = forceFull || !protectedCache || invalidated || cachedPda != engine.pda
        || changedRestrictions
        || (comparable && comparisonVisits > cached)
        || (sameSource && cachedRoot >= 0 && exactRootVisits >= 0 && totalVisits == cached);
    if (!full) {
      List<Double> oldOwnership = secondary ? estimateArray2 : estimateArray;
      if (ownership != null && !ownership.isEmpty()
          && (!comparable || comparisonVisits < cached || oldOwnership == null)) {
        if (secondary) {
          estimateArray2 = compactEstimateArray(ownership);
          secondaryOwnershipProvenance = incomingProvenance;
        } else {
          estimateArray = compactEstimateArray(ownership);
          primaryOwnershipProvenance = incomingProvenance;
        }
        discardImportedAnalysisMetadata(secondary);
        return AnalysisAdoption.OWNERSHIP_ONLY;
      }
      return AnalysisAdoption.REJECTED;
    }
    List<Double> retainedOwnership = ownership;
    AnalysisProvenance retainedOwnershipProvenance =
        secondary ? secondaryOwnershipProvenance : primaryOwnershipProvenance;
    boolean retainsOwnership = sameSource && !invalidated && !changedRestrictions
        && !differentMoveRestrictions(retainedOwnershipProvenance, incomingProvenance)
        && (ownership == null || ownership.isEmpty());
    if (retainsOwnership) {
      retainedOwnership = secondary ? estimateArray2 : estimateArray;
    }
    moves.sort(Comparator.comparingInt(move -> move.order));
    if (secondary) {
      tryToSetBestMoves2FromEngine(
          moves, engineName, true, engine, totalVisits, retainedOwnership, true);
      rootVisits2 = exactRootVisits;
      analysisSource2 = source;
      isChanged2 = false;
      if (retainsOwnership) secondaryOwnershipProvenance = retainedOwnershipProvenance;
    } else {
      tryToSetBestMovesFromEngine(
          moves, engineName, engine, totalVisits, retainedOwnership, true);
      rootVisits = exactRootVisits;
      analysisSource = source;
      isChanged = false;
      if (retainsOwnership) primaryOwnershipProvenance = retainedOwnershipProvenance;
    }
    return AnalysisAdoption.FULL;
  }

  private static int knownRootEdgeVisits(List<MoveData> moves) {
    // Some remote GTP streams omit rootInfo after a quick-curve handback. Root-edge counts
    // are a conservative lower bound, unlike DAG child visits, which may share cached work.
    long total = 0;
    for (MoveData move : moves) {
      if (move.edgeVisits < 0) return -1;
      if (!move.isSymmetry) total += move.edgeVisits;
    }
    return (int) Math.min(Integer.MAX_VALUE, total);
  }
  public int blackCaptures;
  public int whiteCaptures;
  public boolean isChanged = false;
  public boolean isChanged2 = false;
  // Invalidation belongs to this position's live work, not to copied or saved analysis payloads.
  private volatile long primaryAnalysisRevision;
  // Explicit analysis edits survive a later normal result clearing isChanged/isChanged2.
  private long analysisEditRevision;
  public String comment = "";
  private OnlineReviewAnnotations onlineReviewBase;
  private boolean hasGeneratedComment;
  private String lastGeneratedComment;
  private String commentBeforeGeneration;
  // public String comment2 = "";
  public String engineName = "";
  public String engineName2 = "";
  public boolean isSaiData;
  public boolean isSaiData2;
  public boolean scoreMeanIsBlackPerspective;
  public boolean scoreMeanIsBlackPerspective2;
  public boolean isKataData;
  public boolean isKataData2;
  public int analysisHeaderSlots;
  public int analysisHeaderSlots2;
  //  public boolean isPDA;
  //  public boolean isPDA2;
  public double pda = 0;
  public double pda2 = 0;
  public double komi = -999;
  public List<Double> estimateArray;
  public List<Double> estimateArray2;
  public boolean playoutsChanged;
  public int lastMoveMatchCandidteNo;
  //	public boolean commented=true;
  //	public boolean commented2=true;

  private BoardNodeKind nodeKind;
  // A move keeps the capture policy used when it was played, even if the UI option changes.
  boolean playedWithoutCaptures;
  // A branch numbering reset also applies to inherited stones exposed by an edit.
  boolean hidesInheritedMoveNumbers;

  void inheritMoveNumber(BoardData parent, int index) {
    moveNumberList[index] = hidesInheritedMoveNumbers ? 0 : parent.moveNumberList[index];
  }

  void clearInheritedMoveNumbers() {
    if (moveNumberList == null) moveNumberList = new int[stones.length];
    else Arrays.fill(moveNumberList, 0);
    hidesInheritedMoveNumbers = true;
  }

  // Ordered raw SGF values. Replace lists on updates so captured values stay stable.
  private Map<String, List<String>> properties = new LinkedHashMap<String, List<String>>();

  private BoardData(
      BoardNodeKind nodeKind,
      Stone[] stones,
      Optional<int[]> lastMove,
      Stone lastMoveColor,
      boolean blackToPlay,
      Zobrist zobrist,
      int moveNumber,
      int[] moveNumberList,
      int blackCaptures,
      int whiteCaptures,
      double winrate,
      int playouts) {
    this.nodeKind = Objects.requireNonNull(nodeKind, "nodeKind");
    this.moveMNNumber = -1;
    this.moveNumber = moveNumber;
    this.lastMove = copyLastMove(Objects.requireNonNull(lastMove, "lastMove"));
    validateNodeKind(this.nodeKind, this.lastMove);
    this.moveNumberList = copyIntArray(moveNumberList);
    this.blackToPlay = blackToPlay;
    this.dummy = false;
    this.lastMoveColor = lastMoveColor;
    this.stones = copyStones(stones);
    this.zobrist = zobrist == null ? null : zobrist.clone();
    this.verify = false;

    this.winrate = winrate;
    this.playouts = playouts;
    this.blackCaptures = blackCaptures;
    this.whiteCaptures = whiteCaptures;
    this.bestMoves = new ArrayList<>();
    this.bestMoves2 = new ArrayList<>();
  }

  public double getKomi() {
    if (komi != -999) return komi;
    else return Lizzie.board.getHistory().getGameInfo().getKomi();
  }

  public static BoardData empty(int width, int height) {
    Stone[] stones = new Stone[width * height];
    for (int i = 0; i < stones.length; i++) {
      stones[i] = Stone.EMPTY;
    }

    int[] boardArray = new int[width * height];
    return snapshot(
        stones, Optional.empty(), Stone.EMPTY, true, new Zobrist(width, height), 0, boardArray, 0, 0, 50, 0);
  }

  /** Creates an explicit history move node, detaching all mutable position inputs. */
  public static BoardData move(
      Stone[] stones,
      int[] lastMove,
      Stone lastMoveColor,
      boolean blackToPlay,
      Zobrist zobrist,
      int moveNumber,
      int[] moveNumberList,
      int blackCaptures,
      int whiteCaptures,
      double winrate,
      int playouts) {
    return new BoardData(
        BoardNodeKind.MOVE,
        stones,
        Optional.of(Objects.requireNonNull(lastMove, "lastMove")),
        lastMoveColor,
        blackToPlay,
        zobrist,
        moveNumber,
        moveNumberList,
        blackCaptures,
        whiteCaptures,
        winrate,
        playouts);
  }

  /** Creates an explicit history pass node. */
  public static BoardData pass(
      Stone[] stones,
      Stone lastMoveColor,
      boolean blackToPlay,
      Zobrist zobrist,
      int moveNumber,
      int[] moveNumberList,
      int blackCaptures,
      int whiteCaptures,
      double winrate,
      int playouts) {
    return new BoardData(
        BoardNodeKind.PASS,
        stones,
        Optional.empty(),
        lastMoveColor,
        blackToPlay,
        zobrist,
        moveNumber,
        moveNumberList,
        blackCaptures,
        whiteCaptures,
        winrate,
        playouts);
  }

  /** Terminal mainline slot for side variations when the recorded game ends at this position. */
  public BoardData mainlinePlaceholder() {
    BoardData placeholder = pass(stones, blackToPlay ? Stone.WHITE : Stone.BLACK, blackToPlay,
        zobrist, moveNumber, moveNumberList, blackCaptures, whiteCaptures, 0, 0);
    placeholder.moveMNNumber = moveMNNumber;
    placeholder.dummy = true;
    return placeholder;
  }

  /**
   * Creates an explicit snapshot node.
   *
   * <p>Sync input never carries a real pass signal. Markerless sync callers must pass {@link
   * Optional#empty()} and keep the node canonical as {@link BoardNodeKind#SNAPSHOT}.
   */
  public static BoardData snapshot(
      Stone[] stones,
      Optional<int[]> lastMove,
      Stone lastMoveColor,
      boolean blackToPlay,
      Zobrist zobrist,
      int moveNumber,
      int[] moveNumberList,
      int blackCaptures,
      int whiteCaptures,
      double winrate,
      int playouts) {
    return new BoardData(
        BoardNodeKind.SNAPSHOT,
        stones,
        Objects.requireNonNull(lastMove, "lastMove"),
        lastMoveColor,
        blackToPlay,
        zobrist,
        moveNumber,
        moveNumberList,
        blackCaptures,
        whiteCaptures,
        winrate,
        playouts);
  }

  /** Returns the canonical node kind for this board state. */
  public BoardNodeKind getNodeKind() {
    return nodeKind;
  }

  public boolean isMoveNode() {
    return getNodeKind() == BoardNodeKind.MOVE;
  }

  public boolean isPassNode() {
    return getNodeKind() == BoardNodeKind.PASS;
  }

  /** Coordinate that can be marked on this position, including an observed snapshot marker. */
  public Optional<int[]> lastMoveOnBoard(int width, int height) {
    return lastMove.filter(p -> p.length == 2 && p[0] >= 0 && p[0] < width && p[1] >= 0 && p[1] < height
        && (lastMoveColor == Stone.BLACK || lastMoveColor == Stone.WHITE)
        && stones[p[0] * height + p[1]] == lastMoveColor);
  }

  /** Apply the display counter after captures, when the played stone may already be gone. */
  void labelSurvivingMove() {
    if (!isMoveNode() || moveNumberList == null) return;
    int[] move = lastMove.orElseThrow();
    int index = zobrist.index(move[0], move[1]);
    if (stones[index] == lastMoveColor) {
      moveNumberList[index] = moveMNNumber >= 0 ? moveMNNumber : moveNumber;
    }
  }

  int firstVariationNumber() {
    return isHistoryActionNode() && !dummy ? 1 : 0;
  }

  /** The next move or pass inherits this variation's number unless it starts a new branch. */
  int nextMoveMNNumber(boolean newBranch) {
    return moveMNNumber > -1 && !newBranch ? moveMNNumber + 1 : -1;
  }

  public boolean isSnapshotNode() {
    return getNodeKind() == BoardNodeKind.SNAPSHOT;
  }

  public boolean hasUnequalCaptures() {
    return blackCaptures != whiteCaptures;
  }

  public boolean isHistoryActionNode() {
    return getNodeKind().isHistoryAction();
  }

  /**
   * Add a key and value
   *
   * @param key
   * @param value
   */
  public void addProperty(String key, String value) {
    SGFParser.addProperty(properties, key, value);
    applyPropertyValue(key, value);
  }

  /** Replace a programmatically updated property, rather than append an imported SGF value. */
  public void setProperty(String key, String value) {
    properties.put(key, List.of(value));
    applyPropertyValue(key, value);
  }

  private void applyPropertyValue(String key, String value) {
    if ("N".equals(key) && comment.isEmpty()) {
      comment = value;
    } else if ("MN".equals(key)) {
      moveMNNumber = Integer.parseInt(getOrDefault("MN", "-1"));
    }
  }

  /**
   * Get a value with key
   *
   * @param key
   * @return
   */
  public String getProperty(String key) {
    return getOrDefault(key, null);
  }

  /** The separate raw values of a property; scalar consumers use getProperty for the last value. */
  public List<String> getPropertyValues(String key) {
    return properties.getOrDefault(key, List.of());
  }

  /** Remove only supported board marks at this point, preserving all other SGF values. */
  public void removeMarkupAt(String point) {
    int[] coords = SGFParser.convertSgfPosToCoord(point);
    if (coords == null) return;
    properties
        .entrySet()
        .removeIf(
            entry -> {
              if (!SGFParser.isMarkupProperty(entry.getKey())) return false;
              List<String> remaining =
                  entry.getValue().stream()
                      // Match the renderer and click detection without rewriting surviving raw
                      // values.
                      .filter(
                          value ->
                              !Arrays.equals(
                                  coords, SGFParser.convertSgfPosToCoord(value.split(":", 2)[0])))
                      .toList();
              if (remaining.isEmpty()) return true;
              entry.setValue(remaining);
              return false;
            });
  }

  public void clearMarkup() {
    properties.keySet().removeIf(SGFParser::isMarkupProperty);
  }

  /**
   * Get a value with key, or the default if there is no such key
   *
   * @param key
   * @param defaultValue
   * @return
   */
  public String getOrDefault(String key, String defaultValue) {
    return SGFParser.getOrDefault(properties, key, defaultValue);
  }

  /**
   * Get the properties
   *
   * @return
   */
  public Map<String, List<String>> getProperties() {
    return properties;
  }

  public void setProperties(Map<String, List<String>> properties) {
    this.properties = copyProperties(properties);
  }

  /**
   * Add the properties
   *
   * @return
   */
  public void addProperties(Map<String, List<String>> addProps) {
    SGFParser.addProperties(this.properties, addProps);
  }

  /**
   * Add the properties from string
   *
   * @return
   */
  public void addProperties(String propsStr) {
    SGFParser.addProperties(properties, propsStr);
  }

  /**
   * Get properties string
   *
   * @return
   */
  public String propertiesString() {
    return SGFParser.propertiesString(properties);
  }

  /** Authored writes share the same owner as analysis comment generation and publication. */
  public synchronized void setAuthoredComment(String text) {
    // Reapplying the current display text must retain the generated comment's origin.
    if (Objects.equals(comment, text)) return;
    comment = text;
    hasGeneratedComment = false;
    lastGeneratedComment = null;
    commentBeforeGeneration = null;
  }

  /** Append a feed comment to the note that will survive a change of position. */
  public synchronized void appendOnlineComment(String text) {
    String note = Objects.toString(authoredComment(), "");
    String separator = note.isEmpty() || note.endsWith("\n") ? "" : "\n";
    setAuthoredComment(note + separator + text + "\n");
  }

  /** Repeated game-over packets must not duplicate the result or commit generated analysis as a note. */
  public synchronized void prependOnlineResult(String result) {
    String note = Objects.toString(authoredComment(), "");
    if (!result.equals(note) && !note.startsWith(result + "\n")) {
      setAuthoredComment(result + "\n" + note);
    }
  }

  public synchronized void rememberOnlineAnnotations(String result) {
    onlineReviewBase = OnlineReviewAnnotations.capture(this, result);
  }

  /** Desktop trial and edit restores copy the node, retaining its original online publication. */
  public boolean sharesOnlinePublicationWith(BoardData published) {
    return onlineReviewBase != null && onlineReviewBase == published.onlineReviewBase;
  }

  /** Called on an unpublished incoming node at the same position in the same online game. */
  public void preserveOnlineAnnotationsFrom(BoardData previous) {
    if (onlineReviewBase == null) return;
    synchronized (previous) {
      if (previous.onlineReviewBase != null) {
        previous.onlineReviewBase.mergeLocalEdits(previous, onlineReviewBase, this);
      }
    }
  }

  /** Captures the authored origin, formats and publishes under one payload monitor. */
  public synchronized void setGeneratedComment(Supplier<String> formatter) {
    String authored = authoredComment();
    String generated = formatter.get();
    commentBeforeGeneration = authored;
    lastGeneratedComment = generated;
    hasGeneratedComment = true;
    comment = generated;
  }

  /** Also recognizes legacy/import assignments; live authored writers use setAuthoredComment. */
  synchronized String authoredComment() {
    return hasGeneratedComment && Objects.equals(comment, lastGeneratedComment)
        ? commentBeforeGeneration : comment;
  }

  synchronized long analysisEditRevision() {
    return analysisEditRevision;
  }

  public double getWinrate() {
    if (!analysisBlackToPlay(false) || !Lizzie.config.winrateAlwaysBlack) {
      return winrate;
    } else {
      return 100 - winrate;
    }
  }

  public double getWinrate2() {
    if (!analysisBlackToPlay(true) || !Lizzie.config.winrateAlwaysBlack) {
      return winrate2;
    } else {
      return 100 - winrate2;
    }
  }

  public void tryToSetBestMoves(
      List<MoveData> moves, String engName, boolean isFromLeelaz, int totalplayouts) {
    tryToSetBestMoves(moves, engName, isFromLeelaz, totalplayouts, null);
  }

  public void tryToSetBestMoves2(
      List<MoveData> moves, String engName, boolean isFromLeelaz, int totalplayouts) {
    tryToSetBestMoves2(moves, engName, isFromLeelaz, totalplayouts, null);
  }

  public void tryToSetBestMoves(
      List<MoveData> moves,
      String engName,
      boolean isFromLeelaz,
      int totalplayouts,
      List<Double> estimateArray) {
    tryToSetBestMoves(moves, engName, isFromLeelaz, totalplayouts, estimateArray, false);
  }

  public void tryToSetBestMoves(
      List<MoveData> moves,
      String engName,
      boolean isFromLeelaz,
      int totalplayouts,
      List<Double> estimateArray,
      boolean forceOverride) {
    tryToSetBestMovesWithStatus(
        moves, engName, isFromLeelaz, totalplayouts, estimateArray, forceOverride);
  }

  public boolean tryToSetBestMovesWithStatus(
      List<MoveData> moves,
      String engName,
      boolean isFromLeelaz,
      int totalplayouts,
      List<Double> estimateArray,
      boolean forceOverride) {
    return tryToSetBestMovesFromEngine(
        moves,
        engName,
        isFromLeelaz ? Lizzie.leelaz : null,
        totalplayouts,
        estimateArray,
        forceOverride);
  }

  /**
   * Publishes main-analysis metadata from an explicit engine owner. This avoids routing delayed
   * exact-engine output through whichever engine happens to be globally primary at publication
   * time.
   */
  public boolean tryToSetBestMovesFromEngine(
      List<MoveData> moves,
      String engName,
      Leelaz sourceEngine,
      int totalplayouts,
      List<Double> estimateArray,
      boolean forceOverride) {
    return tryToSetBestMovesWithStatusFromEngine(
        moves, engName, sourceEngine, totalplayouts, estimateArray, forceOverride, null, null, null);
  }

  /** Inputs to analysis acceptance and candidate filtering for a privately replayed game. */
  public record ContributionSaveSettings(
      boolean cacheEnabled, boolean autoAnalysis, boolean engineGame, Double foregroundPda,
      int suggestionLimit, List<String> priorityMoves) {
    public static ContributionSaveSettings capture() {
      var config = Lizzie.config;
      return new ContributionSaveSettings(
          config.enableLizzieCache, config.isAutoAna, Lizzie.engineGame.current().playing(),
          Lizzie.leelaz == null ? null : Lizzie.leelaz.pda,
          config.showNoSuggCircle ? 0 : config.limitMaxSuggestion,
          Lizzie.frame == null || Lizzie.frame.priorityMoveCoords == null ? List.of()
              : List.copyOf(Lizzie.frame.priorityMoveCoords));
    }
  }

  public void tryToSetContributedBestMoves(
      List<MoveData> moves,
      String playerName,
      BoardHistoryList history,
      EngineCommandVisibility gameVisibility,
      List<Double> ownership,
      ContributionSaveSettings saveSettings) {
    // The game replays these candidates for every save. Sorting, display limits and renderer
    // annotations belong to the board history that receives them.
    List<MoveData> historyMoves = new ArrayList<>(moves.size());
    for (MoveData move : moves) historyMoves.add(move.copyForHistory());
    tryToSetBestMovesWithStatusFromEngine(
        historyMoves, playerName, null, MoveData.getPlayouts(moves), ownership,
        false, gameVisibility, history, saveSettings);
  }

  private synchronized boolean tryToSetBestMovesWithStatusFromEngine(
      List<MoveData> moves,
      String engName,
      Leelaz sourceEngine,
      int totalplayouts,
      List<Double> estimateArray,
      boolean forceOverride,
      EngineCommandVisibility contributionVisibility, BoardHistoryList contributionHistory,
      ContributionSaveSettings saveSettings) {
    Leelaz metadataEngine = sourceEngine != null ? sourceEngine : Lizzie.leelaz;
    Leelaz traceOwner = contributionVisibility == null ? metadataEngine : null;
    String traceName = contributionVisibility == null ? engName : contributionVisibility.engineOutput(engName);
    if (moves == null || moves.isEmpty()) {
      return false;
    }
    AnalysisProvenance provenance =
        sourceEngine == null ? null : sourceEngine.captureAnalysisProvenance();
    boolean cacheEnabled =
        saveSettings == null ? Lizzie.config.enableLizzieCache : saveSettings.cacheEnabled();
    boolean autoAnalysis =
        saveSettings == null ? Lizzie.config.isAutoAna : saveSettings.autoAnalysis();
    boolean engineGame = !forceOverride && cacheEnabled && !autoAnalysis
        && (saveSettings == null ? Lizzie.engineGame.current().playing() : saveSettings.engineGame());
    boolean pdaChanged = saveSettings == null ? metadataEngine != null && pda != metadataEngine.pda
        : saveSettings.foregroundPda() != null && pda != saveSettings.foregroundPda();
    if (!forceOverride && cacheEnabled && !autoAnalysis && !engineGame) {
      if (!(totalplayouts > playouts
          || isChanged
          || differentMoveRestrictions(primaryAnalysisProvenance, provenance)
          || pdaChanged)) {
        if (totalplayouts < playouts) {
          // Requesting ownership restarts KataGo's stream at low visits. Backfill only the map.
          if (estimateArray == null || estimateArray.isEmpty()) {
            traceAnalysisCacheDecision(
                traceOwner,
                traceName,
                totalplayouts,
                moves,
                playouts,
                winrate,
                scoreMean,
                "REJECT",
                "LOWER_VISITS");
            return false;
          }
          traceAnalysisCacheDecision(
              traceOwner,
              traceName,
              totalplayouts,
              moves,
              playouts,
              winrate,
              scoreMean,
              "ACCEPT",
              "OWNERSHIP_BACKFILL");
          this.estimateArray = compactEstimateArray(estimateArray);
          primaryOwnershipProvenance = provenance;
          discardImportedAnalysisMetadata(false);
          return true;
        }
        if (estimateArray == null || estimateArray.isEmpty() || this.estimateArray != null) {
          traceAnalysisCacheDecision(
              traceOwner,
              traceName,
              totalplayouts,
              moves,
              playouts,
              winrate,
              scoreMean,
              "REJECT",
              "EQUAL_VISITS");
          return false;
        }
      }
    }
    traceAnalysisCacheDecision(
        traceOwner,
        traceName,
        totalplayouts,
        moves,
        playouts,
        winrate,
        scoreMean,
        "ACCEPT",
        primaryFullAcceptReason(
            forceOverride, totalplayouts, cacheEnabled, autoAnalysis, engineGame, pdaChanged));
    setPlayouts(totalplayouts);
    playoutsChanged = true;
    this.estimateArray = compactEstimateArray(estimateArray);
    winrate = moves.get(0).winrate;
    primaryAnalysisBlackToPlay = blackToPlay;
    if (moves.get(0).isKataData) {
      scoreMean = moves.get(0).scoreMean;
      scoreStdev = moves.get(0).scoreStdev;
      isKataData = true;
    } else isKataData = false;
    isSaiData = moves.get(0).isSaiData;
    scoreMeanIsBlackPerspective = moves.get(0).scoreMeanIsBlackPerspective;
    engineName = engName;
    komi = (contributionHistory != null ? contributionHistory : Lizzie.board.getHistory())
        .getGameInfo().getKomi();
    if (sourceEngine != null) {
      if (sourceEngine.isDymPda || sourceEngine.pda != 0) {
        pda = sourceEngine.pda;
      } else pda = 0;
    }
    analysisHeaderSlots = 0;
    // 排序
    Collections.sort(
        moves,
        new Comparator<MoveData>() {

          @Override
          public int compare(MoveData s1, MoveData s2) {
            // 降序
            if (s1.order < s2.order) return -1;
            if (s1.order > s2.order) return 1;
            return 0;
          }
        });

    if (saveSettings == null) tryToLimitMoves(moves, bestMoves, true);
    else tryToLimitMoves(moves, bestMoves, true, saveSettings.suggestionLimit(), Set.of(),
        saveSettings.priorityMoves());
    bestMoves = moves;
    isChanged = false;
    primaryAnalysisProvenance = provenance;
    primaryOwnershipProvenance =
        this.estimateArray == null || this.estimateArray.isEmpty() ? null : primaryAnalysisProvenance;
    primaryAnalysisRun = null;
    discardImportedAnalysisMetadata(false);
    return true;
  }

  /** Reapplies only candidate visibility after attention changes; analysis values stay intact. */
  public synchronized void refreshFocusCandidateVisibility() {
    List<MoveData> previouslyVisible = bestMoves;
    if (bestMovesOutOfRange != null && !bestMovesOutOfRange.isEmpty()) {
      List<MoveData> complete = new ArrayList<>(bestMoves.size() + bestMovesOutOfRange.size());
      complete.addAll(bestMoves);
      complete.addAll(bestMovesOutOfRange);
      complete.sort(Comparator.comparingInt(move -> move.order));
      bestMoves = complete;
    } else {
      bestMoves = new ArrayList<>(bestMoves);
    }
    bestMovesOutOfRange = new ArrayList<>();
    // Visibility-only refreshes must preserve the existing near-limit candidate grace period.
    tryToLimitMoves(bestMoves, previouslyVisible, true);
  }

  private void tryToLimitMoves(List<MoveData> moves, List<MoveData> lastMoves, boolean isMain) {
    featurecat.lizzie.analysis.TrackingAnalysisController.DisplaySnapshot focus =
        isMain && Lizzie.frame != null ? Lizzie.frame.trackingDisplaySnapshot() : null;
    Set<String> attended = focus != null && Lizzie.frame.isTrackingDisplayCurrent(focus)
        && Lizzie.frame.getDisplayNode().getData() == this ? focus.selectedPoints() : Set.of();
    tryToLimitMoves(moves, lastMoves, isMain,
        Lizzie.config.showNoSuggCircle ? 0 : Lizzie.config.limitMaxSuggestion, attended,
        Lizzie.frame == null || Lizzie.frame.priorityMoveCoords == null
            ? List.of() : Lizzie.frame.priorityMoveCoords);
  }

  private void tryToLimitMoves(List<MoveData> moves, List<MoveData> lastMoves, boolean isMain,
      int limit, Set<String> attended, List<String> priorityMoves) {
    List<MoveData> outOfRangeMoves = new ArrayList<>();
    if (limit > 0 && moves.size() > limit) {
      for (int n = limit; n < moves.size(); n++) {
        MoveData move = moves.get(n);
        boolean needSkip = attended.contains(move.coordinate);
        int absoluteMaxSuggestionOrder = limit + 1;
        if (move.order < absoluteMaxSuggestionOrder) {
          for (int s = 0; s < absoluteMaxSuggestionOrder && s < lastMoves.size(); s++) {
            MoveData lastBestMove = lastMoves.get(s);
            if (s >= limit) {
              if (!lastBestMove.lastTimeUnlimited) continue;
            }
            if (move.coordinate.equals(lastBestMove.coordinate)) {
              move.lastTimeUnlimited = true;
              if (move.playouts > lastBestMove.playouts || !lastBestMove.lastTimeUnlimited) {
                move.lastTimeUnlimitedTime = System.currentTimeMillis();
                needSkip = true;
              } else if (System.currentTimeMillis() - lastBestMove.lastTimeUnlimitedTime < 3000) {
                move.lastTimeUnlimitedTime = lastBestMove.lastTimeUnlimitedTime;
                needSkip = true;
              }
              continue;
            }
          }
        }
        if (!needSkip && !priorityMoves.isEmpty()) needSkip = priorityMoves.contains(move.coordinate);
        if (!needSkip) {
          outOfRangeMoves.add(move);
          moves.remove(move);
          n--;
        }
      }
    }
    if (isMain) bestMovesOutOfRange = outOfRangeMoves;
    else bestMoves2OutOfRange = outOfRangeMoves;
  }

  public void tryToSetBestMoves2(
      List<MoveData> moves,
      String engName,
      boolean isFromLeelaz,
      int totalplayouts,
      List<Double> estimateArray) {
    tryToSetBestMoves2FromEngine(
        moves,
        engName,
        isFromLeelaz,
        isFromLeelaz ? Lizzie.leelaz2 : null,
        totalplayouts,
        estimateArray);
  }

  /** Secondary-display counterpart of {@link #tryToSetBestMovesFromEngine}. */
  public void tryToSetBestMoves2FromEngine(
      List<MoveData> moves,
      String engName,
      Leelaz sourceEngine,
      int totalplayouts,
      List<Double> estimateArray) {
    tryToSetBestMoves2FromEngine(
        moves, engName, sourceEngine, totalplayouts, estimateArray, false);
  }

  public void tryToSetBestMoves2FromEngine(
      List<MoveData> moves, String engName, Leelaz sourceEngine,
      int totalplayouts, List<Double> estimateArray, boolean forceOverride) {
    tryToSetBestMoves2FromEngine(
        moves, engName, true, sourceEngine, totalplayouts, estimateArray, forceOverride);
  }

  private void tryToSetBestMoves2FromEngine(
      List<MoveData> moves,
      String engName,
      boolean isFromLeelaz,
      Leelaz metadataEngine,
      int totalplayouts,
      List<Double> estimateArray) {
    tryToSetBestMoves2FromEngine(
        moves, engName, isFromLeelaz, metadataEngine, totalplayouts, estimateArray, false);
  }

  private synchronized void tryToSetBestMoves2FromEngine(
      List<MoveData> moves, String engName, boolean isFromLeelaz,
      Leelaz metadataEngine, int totalplayouts, List<Double> estimateArray, boolean forceOverride) {
    AnalysisProvenance provenance =
        metadataEngine == null ? null : metadataEngine.captureAnalysisProvenance();
    if (!forceOverride && Lizzie.config.enableLizzieCache && !Lizzie.config.isAutoAna) {
      if (!(totalplayouts > playouts2
          || isChanged2
          || differentMoveRestrictions(secondaryAnalysisProvenance, provenance)
          || (metadataEngine != null && pda2 != metadataEngine.pda))) { // ||Lizzie.frame.urlSgf
        if (totalplayouts < playouts2) {
          // Keep the stronger secondary analysis while accepting its restarted ownership stream.
          if (estimateArray == null || estimateArray.isEmpty()) {
            traceAnalysisCacheDecision(
                metadataEngine,
                engName,
                totalplayouts,
                moves,
                playouts2,
                winrate2,
                scoreMean2,
                "REJECT",
                "LOWER_VISITS");
            return;
          }
          traceAnalysisCacheDecision(
              metadataEngine,
              engName,
              totalplayouts,
              moves,
              playouts2,
              winrate2,
              scoreMean2,
              "ACCEPT",
              "OWNERSHIP_BACKFILL");
          this.estimateArray2 = compactEstimateArray(estimateArray);
          secondaryOwnershipProvenance = provenance;
          discardImportedAnalysisMetadata(true);
          return;
        }
        if (estimateArray == null || estimateArray.isEmpty() || this.estimateArray2 != null) {
          traceAnalysisCacheDecision(
              metadataEngine,
              engName,
              totalplayouts,
              moves,
              playouts2,
              winrate2,
              scoreMean2,
              "REJECT",
              "EQUAL_VISITS");
          return;
        }
      }
    }
    traceAnalysisCacheDecision(
        metadataEngine,
        engName,
        totalplayouts,
        moves,
        playouts2,
        winrate2,
        scoreMean2,
        "ACCEPT",
        secondaryFullAcceptReason(totalplayouts, metadataEngine));
    setPlayouts2(totalplayouts);
    this.estimateArray2 = compactEstimateArray(estimateArray);
    winrate2 = moves.get(0).winrate;
    secondaryAnalysisBlackToPlay = blackToPlay;
    if (moves.get(0).isKataData) {
      scoreMean2 = moves.get(0).scoreMean;
      scoreStdev2 = moves.get(0).scoreStdev;
      isKataData2 = true;
    } else isKataData2 = false;
    isSaiData2 = moves.get(0).isSaiData;
    scoreMeanIsBlackPerspective2 = moves.get(0).scoreMeanIsBlackPerspective;
    engineName2 = engName;
    if (isFromLeelaz) {
      if (metadataEngine != null && (metadataEngine.isDymPda || metadataEngine.pda != 0)) {
        pda2 = metadataEngine.pda;
      } else pda2 = 0;
    }
    analysisHeaderSlots2 = 0;
    Collections.sort(
        moves,
        new Comparator<MoveData>() {

          @Override
          public int compare(MoveData s1, MoveData s2) {
            // 降序
            if (s1.order < s2.order) return -1;
            if (s1.order > s2.order) return 1;
            return 0;
          }
        });
    tryToLimitMoves(moves, bestMoves2, false);
    bestMoves2 = moves;
    isChanged2 = false;
    secondaryAnalysisProvenance = provenance;
    secondaryOwnershipProvenance =
        this.estimateArray2 == null || this.estimateArray2.isEmpty() ? null : secondaryAnalysisProvenance;
    discardImportedAnalysisMetadata(true);
  }

  private void traceAnalysisCacheDecision(
      Leelaz engineOwner,
      String engName,
      int incomingVisits,
      List<MoveData> moves,
      int cachedVisits,
      double cachedWinrate,
      double cachedScoreLead,
      String decision,
      String reason) {
    try {
      if (!EngineObservation.traceEnabled()) {
        return;
      }
      MoveData incoming = moves == null || moves.isEmpty() ? null : moves.get(0);
      EngineObservation.traceAnalysisCacheDecision(
          engineOwner,
          moveNumber,
          currentBoardRevision(),
          blackToPlay,
          engineOwner == null ? engName : engineOwner.sharedDiagnosticOutput(engName),
          incomingVisits,
          incoming == null ? 0.0 : incoming.winrate,
          incoming == null ? 0.0 : incoming.scoreMean,
          cachedVisits,
          cachedWinrate,
          cachedScoreLead,
          decision,
          reason);
    } catch (RuntimeException ignored) {
    }
  }

  private static long currentBoardRevision() {
    Board board = Lizzie.board;
    return board == null ? -1L : board.getContextRevision();
  }

  private String primaryFullAcceptReason(
      boolean forceOverride, int totalplayouts, boolean cacheEnabled, boolean autoAnalysis,
      boolean engineGame, boolean pdaChanged) {
    if (forceOverride) {
      return "FORCE_OVERRIDE";
    }
    if (!cacheEnabled) {
      return "CACHE_DISABLED";
    }
    if (autoAnalysis) {
      return "AUTO_ANA";
    }
    if (engineGame) {
      return "ENGINE_GAME";
    }
    if (totalplayouts > playouts) {
      return "HIGHER_VISITS";
    }
    if (isChanged) {
      return "IS_CHANGED";
    }
    if (pdaChanged) {
      return "PDA_CHANGED";
    }
    return "OWNERSHIP_FILL";
  }

  private String secondaryFullAcceptReason(int totalplayouts, Leelaz metadataEngine) {
    if (!Lizzie.config.enableLizzieCache) {
      return "CACHE_DISABLED";
    }
    if (Lizzie.config.isAutoAna) {
      return "AUTO_ANA";
    }
    if (totalplayouts > playouts2) {
      return "HIGHER_VISITS";
    }
    if (isChanged2) {
      return "IS_CHANGED";
    }
    if (metadataEngine != null && pda2 != metadataEngine.pda) {
      return "PDA_CHANGED";
    }
    return "OWNERSHIP_FILL";
  }

  public static double getWinrateFromBestMoves(List<MoveData> bestMoves) {
    // return the weighted average winrate of bestMoves
    double winrate = 0;
    try {
      winrate = bestMoves.get(0).winrate;
    } catch (Exception e) {
    }
    return winrate;
    //    return bestMoves
    //        .stream()
    //        .mapToDouble(move -> move.winrate * move.playouts / MoveData.getPlayouts(bestMoves))
    //        .sum();
  }

  public static double getScoreLeadFromBestMoves(List<MoveData> bestMoves) {
    // return the weighted average winrate of bestMoves
    double scoreLead = 0;
    try {
      scoreLead = bestMoves.get(0).scoreMean;
    } catch (Exception e) {
    }
    return scoreLead;
  }

  public String bestMovesToString() {
    StringBuilder sb = new StringBuilder();
    appendBestMoves(sb);
    return sb.toString();
  }

  void appendBestMoves(StringBuilder sb) {
    Formatter scoreFormatter = null;
    int i = 0;
    for (MoveData move : bestMoves) {
      i++;
      // eg: info move R5 visits 38 winrate 5404 pv R5 Q5 R6 S4 Q10 C3 D3 C4 C6 C5 D5
      sb.append("move ").append(move.coordinate);
      sb.append(" visits ").append(move.playouts);
      sb.append(" winrate ").append((int) (move.winrate * 100));
      sb.append(" prior ").append((int) (move.policy * 100));
      if (isKataData) {
        sb.append(" scoreMean ");
        if (scoreFormatter == null) scoreFormatter = new Formatter(sb, Locale.ENGLISH);
        scoreFormatter.format("%.2f", move.scoreMean);
      }
      sb.append(" order ").append(move.order);
      if (move.edgeVisits >= 0) sb.append(" edgeVisits ").append(move.edgeVisits);
      sb.append(" pv ");
      if (move.variation != null) appendTokens(sb, move.variation);
      if (isKataData && move.pvVisits != null) {
        sb.append(" pvVisits ");
        appendTokens(sb, move.pvVisits);
      }
      if (i < bestMoves.size())
        sb.append(" info "); // this order is just because of how the MoveData info parser works
    }
  }

  public String bestMovesToString2() {
    StringBuilder sb = new StringBuilder();
    appendBestMoves2(sb);
    return sb.toString();
  }

  void appendBestMoves2(StringBuilder sb) {
    for (MoveData move : bestMoves2) {
      // eg: info move R5 visits 38 winrate 5404 pv R5 Q5 R6 S4 Q10 C3 D3 C4 C6 C5 D5
      sb.append("move ").append(move.coordinate);
      sb.append(" visits ").append(move.playouts);
      sb.append(" winrate ").append((int) (move.winrate * 100));
      sb.append(" prior ").append((int) (move.policy * 100));
      if (isKataData2) sb.append(" scoreMean ").append(move.scoreMean);
      sb.append(" order ").append(move.order);
      if (move.edgeVisits >= 0) sb.append(" edgeVisits ").append(move.edgeVisits);
      sb.append(" pv ");
      appendTokens(sb, move.variation);
      sb.append(" info "); // this order is just because of how the MoveData info parser works
    }
  }

  private static void appendTokens(StringBuilder target, List<String> tokens) {
    boolean first = true;
    for (String token : tokens) {
      if (!first) target.append(' ');
      target.append(token);
      first = false;
    }
  }

  public void setPlayouts(int playouts) {
    // if (playouts > this.playouts || isChanged) {
    this.playouts = playouts;
    rootVisits = -1;
    analysisSource = null;
    // }
  }

  public void setPlayouts2(int playouts) {
    // if (playouts > this.playouts || isChanged) {
    this.playouts2 = playouts;
    rootVisits2 = -1;
    analysisSource2 = null;
    // }
  }

  public void setScoreMean(double scoreMean) {
    // if (playouts > this.playouts || isChanged) {
    this.scoreMean = scoreMean;
    // }
  }

  public void setScoreMean2(double scoreMean) {
    // if (playouts > this.playouts || isChanged) {
    this.scoreMean2 = scoreMean;
    // }
  }

  public void setPlayoutsForce(int playouts) {
    setPlayouts(playouts);
  }

  public int getPlayouts() {
    return playouts;
  }

  public int getPlayouts2() {
    return playouts2;
  }

  public void sync(BoardData data) {
    syncOnlineMetadataFrom(data, data.properties);
    copyAnalysisStateFrom(data, false);
  }

  void syncOnlineMetadataFrom(BoardData data, Map<String, List<String>> incomingProperties) {
    copyCoreStateFrom(data);
    copyCommentFrom(data);
    onlineReviewBase = data.onlineReviewBase;
    this.properties = copyProperties(incomingProperties);
  }

  List<String> mergedAnalysisProperty(BoardData from, boolean primary, boolean secondary) {
    if (!properties.containsKey("KGP") && !from.properties.containsKey("KGP")) return null;
    boolean keepPrimary = !primary && hasPrimaryAnalysisPayload() && !sameImportedPayload(from, false);
    boolean keepSecondary = !secondary && hasSecondaryAnalysisPayload() && !sameImportedPayload(from, true);
    if (!keepPrimary && !keepSecondary) return from.properties.get("KGP");
    // Opaque metadata can follow one complete payload set. Known per-slot provenance is saved
    // from the selected slots themselves, including when the two sources are mixed.
    return primary || secondary ? null : properties.get("KGP");
  }

  private boolean sameImportedPayload(BoardData other, boolean secondary) {
    String digest = importedAnalysisDigest(secondary);
    return digest != null && digest.equals(other.importedAnalysisDigest(secondary));
  }

  boolean shouldAdoptOnlineAnalysis(BoardData from, boolean secondary, boolean incomingRecord) {
    if (!(secondary ? from.hasSecondaryAnalysisPayload() : from.hasPrimaryAnalysisPayload())) return false;
    if (!(secondary ? hasSecondaryAnalysisPayload() : hasPrimaryAnalysisPayload())) return true;
    int visits = secondary ? playouts2 : playouts;
    int incomingVisits = secondary ? from.playouts2 : from.playouts;
    if (visits != incomingVisits) return incomingVisits > visits;
    // A feed may correct an LZ without changing its visit count. A matching digest also lets
    // reparsed, identical polls leave live work and its run token alone.
    String digest = importedAnalysisDigest(secondary);
    String incomingDigest = from.importedAnalysisDigest(secondary);
    if (!incomingRecord || digest == null || incomingDigest == null) return false;
    if (!digest.equals(incomingDigest)) return true;
    return !Objects.equals(getProperty("KGP"), from.getProperty("KGP"))
        && (secondary
            ? isChanged2 != from.isChanged2
                || !Objects.equals(secondaryAnalysisProvenance, from.secondaryAnalysisProvenance)
                || !Objects.equals(secondaryOwnershipProvenance, from.secondaryOwnershipProvenance)
            : isChanged != from.isChanged
                || !Objects.equals(primaryAnalysisProvenance, from.primaryAnalysisProvenance)
                || !Objects.equals(primaryOwnershipProvenance, from.primaryOwnershipProvenance));
  }

  public void copyAnalysisPayloadFrom(BoardData data) {
    copyAnalysisStateFrom(data, false);
  }

  /** Shares the short payload-commit lock so a save cannot mix visits and candidates from updates. */
  public synchronized BoardData clone() {
    return copy(false);
  }

  private BoardData copy(boolean forSave) {
    // The constructor already detaches the mutable core arrays. Do not pre-copy them or
    // overwrite them through copyCoreStateFrom: a large save visits every node in the tree.
    BoardData data = new BoardData(
        nodeKind, stones, lastMove, lastMoveColor, blackToPlay, forSave ? null : zobrist, moveNumber,
        forSave ? null : moveNumberList, blackCaptures, whiteCaptures, winrate, playouts);
    data.moveMNNumber = moveMNNumber;
    data.playedWithoutCaptures = playedWithoutCaptures;
    data.hidesInheritedMoveNumbers = hidesInheritedMoveNumbers;
    data.dummy = dummy;
    data.verify = verify;
    data.copyAnalysisStateFrom(this, true, forSave);
    if (!forSave) data.onlineReviewBase = onlineReviewBase;
    data.properties = copyProperties(this.properties);
    return data;
  }

  /**
   * Private serialization input. Only an observed root needs its stone numbers persisted;
   * other nodes rebuild theirs during replay. Keep stones for setup deltas and omit the hash.
   */
  synchronized BoardData copyForSave(boolean root) {
    BoardData copy = copy(true);
    if (root) {
      copy.moveNumberList = copyIntArray(SgfRootPosition.stoneNumbersForSave(this));
    }
    detachSaveMoves(copy.bestMoves);
    detachSaveMoves(copy.bestMoves2);
    return copy;
  }

  /** Undo-only metadata clone; mutable fields are detached and live permissions are retired. */
  synchronized BoardData copyRestoreMetadata(AnalysisStrings analysisStrings) {
    BoardData copy;
    try {
      copy = (BoardData) super.clone();
    } catch (CloneNotSupportedException impossible) {
      throw new AssertionError(impossible);
    }
    copy.stones = null;
    copy.moveNumberList = null;
    copy.lastMove = copyLastMove(lastMove);
    validateNodeKind(copy.nodeKind, copy.lastMove);
    copy.zobrist = zobrist == null ? null : zobrist.clone();
    copy.bestMoves = copyHistoryMoves(bestMoves, analysisStrings);
    copy.bestMoves2 = copyHistoryMoves(bestMoves2, analysisStrings);
    copy.bestMovesOutOfRange = copyHistoryMoves(bestMovesOutOfRange, analysisStrings);
    copy.bestMoves2OutOfRange = copyHistoryMoves(bestMoves2OutOfRange, analysisStrings);
    copy.estimateArray = compactEstimateArray(estimateArray);
    copy.estimateArray2 = compactEstimateArray(estimateArray2);
    copy.properties = properties.isEmpty() ? Map.of() : copyProperties(properties);
    // These revisions and permissions belong to the retired live node, not its saved results.
    copy.analysisSource = null;
    copy.analysisSource2 = null;
    copy.primaryAnalysisRun = null;
    copy.primaryAnalysisRevision = 0L;
    copy.analysisEditRevision = 0L;
    copy.primaryAnalysisBlackToPlay = analysisBlackToPlay(false);
    copy.secondaryAnalysisBlackToPlay = analysisBlackToPlay(true);
    return copy;
  }

  private static List<MoveData> copyHistoryMoves(
      List<MoveData> moves, AnalysisStrings analysisStrings) {
    if (moves == null) return null;
    if (moves.isEmpty()) return List.of();
    List<MoveData> copied = new ArrayList<>(moves.size());
    for (MoveData move : moves) {
      MoveData copy = move == null ? null : move.copyForHistory();
      if (copy != null) {
        copy.coordinate = analysisStrings.reuse(copy.coordinate);
        reuseAnalysisStrings(copy.variation, analysisStrings);
        reuseAnalysisStrings(copy.pvVisits, analysisStrings);
        reuseAnalysisStrings(copy.pvEdgeVisits, analysisStrings);
      }
      copied.add(copy);
    }
    return copied;
  }

  private static void reuseAnalysisStrings(List<String> values, AnalysisStrings strings) {
    if (values == null) return;
    for (int i = 0; i < values.size(); i++) {
      values.set(i, strings.reuse(values.get(i)));
    }
  }

  /** Best-effort token reuse owned by one import or capture, never retained by a history. */
  static final class AnalysisStrings {
    private static final int INDEX_BITS = 12;
    private static final int CAPACITY = 1 << INDEX_BITS;
    private static final int MAX_LENGTH = 64;
    private String[] values;

    String reuse(String value) {
      if (value == null || value.length() > MAX_LENGTH) return value;
      if (values == null) values = new String[CAPACITY];
      int index = (value.hashCode() * 0x9e3779b9) >>> (Integer.SIZE - INDEX_BITS);
      // A fixed number of probes bounds collision work. Missing a reusable value only retains
      // an extra immutable String; it must never change text, evict entries or share a list.
      for (int probe = 0; probe < 4; probe++) {
        String existing = values[index];
        if (existing == null) {
          values[index] = value;
          return value;
        }
        if (existing.equals(value)) return existing;
        index = (index + 1) & (CAPACITY - 1);
      }
      return value;
    }

    /** Read a retained token directly from its source region, allocating only on a cache miss. */
    String substring(String text, int start, int end) {
      int length = end - start;
      if (length > MAX_LENGTH) return text.substring(start, end);
      if (values == null) values = new String[CAPACITY];
      int hash = 0;
      for (int i = start; i < end; i++) hash = 31 * hash + text.charAt(i);
      int index = (hash * 0x9e3779b9) >>> (Integer.SIZE - INDEX_BITS);
      for (int probe = 0; probe < 4; probe++) {
        String existing = values[index];
        if (existing == null) {
          String value = text.substring(start, end);
          values[index] = value;
          return value;
        }
        if (existing.length() == length && text.regionMatches(start, existing, 0, length)) {
          return existing;
        }
        index = (index + 1) & (CAPACITY - 1);
      }
      return text.substring(start, end);
    }
  }

  /** Restore writable empty containers before publishing the private snapshot metadata. */
  void materializeRestoreCollections() {
    if (properties.isEmpty()) properties = new LinkedHashMap<>();
    bestMoves = materializeEmptyMoves(bestMoves);
    bestMoves2 = materializeEmptyMoves(bestMoves2);
    bestMovesOutOfRange = materializeEmptyMoves(bestMovesOutOfRange);
    bestMoves2OutOfRange = materializeEmptyMoves(bestMoves2OutOfRange);
  }

  private static List<MoveData> materializeEmptyMoves(List<MoveData> moves) {
    return moves != null && moves.isEmpty() ? new ArrayList<>() : moves;
  }

  private static void detachSaveMoves(List<MoveData> moves) {
    if (moves == null) return;
    for (int i = 0; i < moves.size(); i++) {
      MoveData source = moves.get(i);
      if (source == null) continue;
      MoveData copy = new MoveData();
      copy.coordinate = source.coordinate;
      copy.playouts = source.playouts;
      copy.edgeVisits = source.edgeVisits;
      copy.winrate = source.winrate;
      copy.policy = source.policy;
      copy.scoreMean = source.scoreMean;
      copy.order = source.order;
      copy.variation = source.variation == null ? null : new ArrayList<>(source.variation);
      copy.pvVisits = source.pvVisits == null ? null : new ArrayList<>(source.pvVisits);
      moves.set(i, copy);
    }
  }

  public boolean hasPrimaryAnalysisPayload() {
    return getPlayouts() > 0
        || analysisHeaderSlots > 0
        || (engineName != null && !engineName.isEmpty())
        || (bestMoves != null && !bestMoves.isEmpty())
        || isKataData
        || (estimateArray != null && !estimateArray.isEmpty());
  }

  /** True when the primary payload contains a winrate point that can actually be graphed. */
  public boolean hasDisplayablePrimaryAnalysis() {
    return hasDisplayableAnalysis(getPlayouts(), winrate, analysisHeaderSlots, bestMoves);
  }

  public boolean hasDisplayableSecondaryAnalysis() {
    return hasDisplayableAnalysis(getPlayouts2(), winrate2, analysisHeaderSlots2, bestMoves2);
  }

  private static boolean hasDisplayableAnalysis(
      int visits, double winrate, int headerSlots, List<MoveData> candidates) {
    if (visits <= 0 || !Double.isFinite(winrate) || winrate < 0 || winrate > 100) {
      return false;
    }
    // Imported SGFs may legitimately contain only the serialized analysis header. Live engine
    // results, on the other hand, carry at least one candidate. Requiring either signal prevents
    // download/sync placeholders with a default 50% winrate and a visit counter from suppressing
    // automatic curve completion.
    return headerSlots >= 3 || (candidates != null && !candidates.isEmpty());
  }

  public boolean hasSecondaryAnalysisPayload() {
    return getPlayouts2() > 0
        || analysisHeaderSlots2 > 0
        || (engineName2 != null && !engineName2.isEmpty())
        || (bestMoves2 != null && !bestMoves2.isEmpty())
        || isKataData2
        || (estimateArray2 != null && !estimateArray2.isEmpty());
  }

  public boolean hasAnyAnalysisPayload() {
    return hasPrimaryAnalysisPayload() || hasSecondaryAnalysisPayload();
  }

  public boolean isSameCoord(int[] coord) {
    if (coord == null || coord.length < 2 || !this.lastMove.isPresent()) {
      return false;
    }
    return this.lastMove.map(m -> (m[0] == coord[0] && m[1] == coord[1])).orElse(false);
  }

  /** Apply this move to its private copy of the parent position. Returns the self-capture count. */
  public int applyMoveToPosition(boolean noCapture) {
    int[] move = lastMove.orElseThrow();
    int x = move[0];
    int y = move[1];
    stones[zobrist.index(x, y)] = lastMoveColor;
    zobrist.toggleStone(x, y, lastMoveColor);
    playedWithoutCaptures = noCapture;
    if (noCapture) return 0;
    int captured = removeAdjacentDeadChains(x, y, lastMoveColor.opposite(), stones, zobrist);
    int selfCaptured = Board.removeDeadChain(x, y, lastMoveColor, stones, zobrist);
    blackCaptures += lastMoveColor.isBlack() ? captured : selfCaptured;
    whiteCaptures += lastMoveColor.isBlack() ? selfCaptured : captured;
    return selfCaptured;
  }

  /** Would a Go play at this coordinate remove stones that the recorded move retained? */
  public boolean retainsUncapturedStones() {
    if (!playedWithoutCaptures || !isMoveNode()) return false;
    int[] move = lastMove.orElseThrow();
    int x = move[0];
    int y = move[1];
    Stone opponent = lastMoveColor.opposite();
    return hasDeadChainAt(x + 1, y, opponent) || hasDeadChainAt(x, y + 1, opponent)
        || hasDeadChainAt(x - 1, y, opponent) || hasDeadChainAt(x, y - 1, opponent)
        || hasDeadChainAt(x, y, lastMoveColor);
  }

  private boolean hasDeadChainAt(int x, int y, Stone color) {
    return !Board.deadChainAt(x, y, color, stones, zobrist).isEmpty();
  }

  private static int removeAdjacentDeadChains(
      int x, int y, Stone opponent, Stone[] stones, Zobrist zobrist) {
    return Board.removeDeadChain(x + 1, y, opponent, stones, zobrist)
        + Board.removeDeadChain(x, y + 1, opponent, stones, zobrist)
        + Board.removeDeadChain(x - 1, y, opponent, stones, zobrist)
        + Board.removeDeadChain(x, y - 1, opponent, stones, zobrist);
  }

  boolean capturedSingleOpponentSince(BoardData parent) {
    int captures = lastMoveColor.isBlack()
        ? blackCaptures - parent.blackCaptures : whiteCaptures - parent.whiteCaptures;
    return captures == 1;
  }

  void replaceSetupStone(int index, Stone replacement) {
    Stone previous = stones[index];
    if (previous == replacement) return;
    int x = index / zobrist.height();
    int y = index % zobrist.height();
    if (previous != Stone.EMPTY) zobrist.toggleStone(x, y, previous);
    if (replacement != Stone.EMPTY) zobrist.toggleStone(x, y, replacement);
    stones[index] = replacement;
    moveNumberList[index] = 0;
  }

  public void tryToClearBestMoves() {
    clearAnalysisPayloadState();
  }

  /**
   * Returns whether the primary payload is complete enough to be displayed as a whole-game result.
   *
   * <p>Supported Go positions always have pass available, so an empty candidate list is treated as
   * an incomplete engine response rather than as an implicitly terminal position. The analysis JSON
   * and GTP adapters do not expose a reliable terminal-position marker that would justify accepting
   * an empty list.
   */
  public boolean hasCompletePrimaryAnalysis(int targetVisits, boolean ownershipRequested) {
    MoveData firstMove = bestMoves == null || bestMoves.isEmpty() ? null : bestMoves.get(0);
    return getPlayouts() >= Math.max(1, targetVisits)
        && firstMove != null
        && firstMove.coordinate != null
        && !firstMove.coordinate.trim().isEmpty()
        && firstMove.playouts > 0
        && Double.isFinite(firstMove.winrate)
        && firstMove.variation != null
        && !firstMove.variation.isEmpty()
        && firstMove.variation.get(0) != null
        && !firstMove.variation.get(0).trim().isEmpty()
        && (!ownershipRequested || (estimateArray != null && !estimateArray.isEmpty()));
  }

  /** Cached display payloads only satisfy current work while their analysis remains valid. */
  public synchronized boolean hasReusablePrimaryAnalysis(
      int targetVisits, boolean ownershipRequested) {
    return hasReusablePrimaryAnalysis(targetVisits, ownershipRequested, null);
  }

  public synchronized boolean hasReusablePrimaryAnalysis(
      int targetVisits, boolean ownershipRequested, Object requiredRunToken) {
    return !isChanged
        && !hasRestrictedPrimaryAnalysis()
        && (!ownershipRequested || !hasRestrictedPrimaryOwnership())
        && (requiredRunToken == null || primaryAnalysisRun == requiredRunToken)
        && hasCompletePrimaryAnalysis(targetVisits, ownershipRequested);
  }

  public synchronized void markPrimaryAnalysisRun(Object runToken) {
    primaryAnalysisRun = runToken;
  }

  /** The information-clear action keeps ownership available while removing the evaluation. */
  synchronized void clearPrimaryEvaluationState() {
    primaryAnalysisBlackToPlay = null;
    analysisEditRevision++;
    if (getPlayouts() > 0) bestMoves = new ArrayList<>();
    winrate = 50;
    setPlayouts(0);
    scoreMean = 0;
    primaryAnalysisProvenance = null;
    primaryAnalysisRun = null;
    discardImportedAnalysisMetadata(false);
  }

  synchronized void clearSecondaryEvaluationState() {
    secondaryAnalysisBlackToPlay = null;
    analysisEditRevision++;
    if (getPlayouts2() > 0) bestMoves2 = new ArrayList<>();
    winrate2 = 50;
    setPlayouts2(0);
    scoreMean2 = 0;
    secondaryAnalysisProvenance = null;
    discardImportedAnalysisMetadata(true);
  }

  /** Keeps the last result visible while invalidating both reuse and already dispatched work. */
  public synchronized void invalidatePrimaryAnalysis() {
    if (getPlayouts() > 0) {
      isChanged = true;
    }
    // Advance even before the first result, and on repeated invalidation of an unchanged payload.
    primaryAnalysisRevision++;
    analysisEditRevision++;
  }

  public synchronized void invalidateSecondaryAnalysis() {
    if (getPlayouts2() > 0) isChanged2 = true;
    analysisEditRevision++;
  }

  public long primaryAnalysisRevision() {
    return primaryAnalysisRevision;
  }

  public void clearAnalysisPayloadState() {
    clearPrimaryAnalysisPayloadState();
    clearSecondaryAnalysisPayloadState();
    properties.remove("KGP");
  }

  private void clearPrimaryAnalysisPayloadState() {
    primaryAnalysisBlackToPlay = null;
    engineName = "";
    winrate = 50;
    setPlayouts(0);
    bestMoves = new ArrayList<MoveData>();
    bestMovesOutOfRange = new ArrayList<MoveData>();
    estimateArray = null;
    isSaiData = false;
    scoreMeanIsBlackPerspective = false;
    isKataData = false;
    isChanged = false;
    playoutsChanged = false;
    analysisHeaderSlots = 0;
    scoreMean = 0;
    scoreStdev = 0;
    pda = 0;
    primaryAnalysisProvenance = null;
    primaryOwnershipProvenance = null;
    primaryAnalysisRun = null;
    importedPrimaryAnalysis = null;
  }

  private void clearSecondaryAnalysisPayloadState() {
    secondaryAnalysisBlackToPlay = null;
    engineName2 = "";
    winrate2 = 50;
    setPlayouts2(0);
    bestMoves2 = new ArrayList<MoveData>();
    bestMoves2OutOfRange = new ArrayList<MoveData>();
    estimateArray2 = null;
    isSaiData2 = false;
    scoreMeanIsBlackPerspective2 = false;
    isKataData2 = false;
    isChanged2 = false;
    analysisHeaderSlots2 = 0;
    scoreMean2 = 0;
    scoreStdev2 = 0;
    pda2 = 0;
    secondaryAnalysisProvenance = null;
    secondaryOwnershipProvenance = null;
    importedSecondaryAnalysis = null;
  }

  private static void validateNodeKind(BoardNodeKind nodeKind, Optional<int[]> lastMove) {
    if (nodeKind == BoardNodeKind.MOVE && !lastMove.isPresent()) {
      throw new IllegalArgumentException("MOVE nodes require coordinates.");
    }
    if (nodeKind == BoardNodeKind.PASS && lastMove.isPresent()) {
      throw new IllegalArgumentException("PASS nodes cannot carry coordinates.");
    }
  }

  boolean hasSameReplayMetadata(BoardData other) {
    return playedWithoutCaptures == other.playedWithoutCaptures
        && hidesInheritedMoveNumbers == other.hidesInheritedMoveNumbers
        && moveMNNumber == other.moveMNNumber
        && Arrays.equals(moveNumberList, other.moveNumberList);
  }

  void copyReplayMetadataFrom(BoardData other) {
    playedWithoutCaptures = other.playedWithoutCaptures;
    hidesInheritedMoveNumbers = other.hidesInheritedMoveNumbers;
    moveMNNumber = other.moveMNNumber;
    moveNumberList = copyIntArray(other.moveNumberList);
  }

  private void copyCoreStateFrom(BoardData data) {
    this.nodeKind = data.getNodeKind();
    copyReplayMetadataFrom(data);
    this.moveNumber = data.moveNumber;
    this.lastMove = copyLastMove(data.lastMove);
    this.blackToPlay = data.blackToPlay;
    this.dummy = data.dummy;
    this.lastMoveColor = data.lastMoveColor;
    this.stones = copyStones(data.stones);
    this.zobrist = data.zobrist == null ? null : data.zobrist.clone();
    this.verify = data.verify;
    this.blackCaptures = data.blackCaptures;
    this.whiteCaptures = data.whiteCaptures;
  }

  private void copyAnalysisStateFrom(BoardData data, boolean includeComment) {
    copyAnalysisStateFrom(data, includeComment, false);
  }

  private void copyAnalysisStateFrom(BoardData data, boolean includeComment, boolean forSave) {
    copyPrimaryAnalysisFrom(data, forSave);
    copySecondaryAnalysisFrom(data, forSave);
    if (data.properties.containsKey("KGP")) {
      List<String> provenance = data.properties.get("KGP");
      properties.put("KGP", provenance == null ? null : List.copyOf(provenance));
    } else properties.remove("KGP");
    if (includeComment) copyCommentFrom(data);
  }

  private void copyCommentFrom(BoardData data) {
    this.comment = data.comment;
    this.hasGeneratedComment = data.hasGeneratedComment;
    this.lastGeneratedComment = data.lastGeneratedComment;
    this.commentBeforeGeneration = data.commentBeforeGeneration;
  }

  void copyPrimaryAnalysisFrom(BoardData data, boolean forSave) {
    this.primaryAnalysisBlackToPlay = data.storedAnalysisTurn(false);
    this.winrate = data.winrate;
    this.playouts = data.playouts;
    this.rootVisits = data.rootVisits;
    this.analysisSource = null;
    this.primaryAnalysisRun = null;
    this.primaryAnalysisProvenance = data.primaryAnalysisProvenance;
    this.primaryOwnershipProvenance = data.primaryOwnershipProvenance;
    this.importedPrimaryAnalysis = data.importedPrimaryAnalysis;
    this.scoreMean = data.scoreMean;
    this.scoreStdev = data.scoreStdev;
    this.bestMoves = copyMoveDataList(data.bestMoves);
    this.bestMovesOutOfRange = forSave ? List.of() : copyMoveDataList(data.bestMovesOutOfRange);
    this.isChanged = data.isChanged;
    this.engineName = data.engineName;
    this.isSaiData = data.isSaiData;
    this.scoreMeanIsBlackPerspective = data.scoreMeanIsBlackPerspective;
    this.isKataData = data.isKataData;
    this.analysisHeaderSlots = data.analysisHeaderSlots;
    this.pda = data.pda;
    this.komi = data.komi;
    this.estimateArray = copyOwnership(data.estimateArray, forSave);
    this.playoutsChanged = data.playoutsChanged;
    this.lastMoveMatchCandidteNo = data.lastMoveMatchCandidteNo;
  }

  void copySecondaryAnalysisFrom(BoardData data, boolean forSave) {
    this.secondaryAnalysisBlackToPlay = data.storedAnalysisTurn(true);
    this.winrate2 = data.winrate2;
    this.playouts2 = data.playouts2;
    this.rootVisits2 = data.rootVisits2;
    this.analysisSource2 = null;
    this.secondaryAnalysisProvenance = data.secondaryAnalysisProvenance;
    this.secondaryOwnershipProvenance = data.secondaryOwnershipProvenance;
    this.importedSecondaryAnalysis = data.importedSecondaryAnalysis;
    this.scoreMean2 = data.scoreMean2;
    this.scoreStdev2 = data.scoreStdev2;
    this.bestMoves2 = copyMoveDataList(data.bestMoves2);
    this.bestMoves2OutOfRange = forSave ? List.of() : copyMoveDataList(data.bestMoves2OutOfRange);
    this.isChanged2 = data.isChanged2;
    this.engineName2 = data.engineName2;
    this.isSaiData2 = data.isSaiData2;
    this.scoreMeanIsBlackPerspective2 = data.scoreMeanIsBlackPerspective2;
    this.isKataData2 = data.isKataData2;
    this.analysisHeaderSlots2 = data.analysisHeaderSlots2;
    this.pda2 = data.pda2;
    this.estimateArray2 = copyOwnership(data.estimateArray2, forSave);
  }

  private static Optional<int[]> copyLastMove(Optional<int[]> move) {
    return move.isPresent() ? Optional.of(move.get().clone()) : Optional.empty();
  }

  private static Stone[] copyStones(Stone[] stones) {
    return stones == null ? null : stones.clone();
  }

  private static int[] copyIntArray(int[] values) {
    return values == null ? null : values.clone();
  }

  public static List<Double> compactEstimateArray(List<Double> values) {
    return CompactDoubleList.copyOf(values);
  }

  public static List<Double> compactEstimateArray(double[] values, int size) {
    return CompactDoubleList.copyOf(values, size);
  }

  private static List<Double> copyOwnership(List<Double> values, boolean forSave) {
    // CompactDoubleList owns its private primitive array and exposes no mutation. Reuse only this
    // known immutable representation; imported/test/plugin lists may still be mutable.
    return forSave && values instanceof CompactDoubleList ? values : compactEstimateArray(values);
  }

  private static List<MoveData> copyMoveDataList(List<MoveData> moves) {
    return moves == null ? null : new ArrayList<MoveData>(moves);
  }

  static Map<String, List<String>> copyProperties(Map<String, List<String>> properties) {
    Map<String, List<String>> copy = new LinkedHashMap<>();
    if (properties != null) {
      properties.forEach((key, values) -> copy.put(key, values == null ? null : List.copyOf(values)));
    }
    return copy;
  }
}
