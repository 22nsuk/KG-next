package featurecat.lizzie.rules;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Leelaz;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Node structure for the board history / sgf tree */
public class BoardHistoryNode {
  private static final ThreadLocal<Boolean> DETACHED_BRANCH_NUMBERING = new ThreadLocal<>();

  private Optional<BoardHistoryNode> previous;
  public ArrayList<BoardHistoryNode> variations;
  public NodeInfo nodeInfo;
  public NodeInfo nodeInfoMain;
  public NodeInfo nodeInfo2;
  public NodeInfo nodeInfoMain2;
  public boolean analyzed = false;
  public boolean diffAnalyzed = false;
  public boolean isBest = false;
  public ArrayList<ExtraStones> extraStones;
  private boolean hasRemovedStone = false;

  private volatile BoardData data;

  // Save the children for restore to branch
  private int fromBackChildren;

  /** The last move of a game of the user that came through here, 0 if none did. Not saved. */
  int gameMove;

  static void runWithoutGlobalMoveSideEffects(boolean newMoveNumberInBranch, Runnable action) {
    Objects.requireNonNull(action, "action");
    Boolean previous = DETACHED_BRANCH_NUMBERING.get();
    DETACHED_BRANCH_NUMBERING.set(newMoveNumberInBranch);
    try {
      action.run();
    } finally {
      if (previous == null) {
        DETACHED_BRANCH_NUMBERING.remove();
      } else {
        DETACHED_BRANCH_NUMBERING.set(previous);
      }
    }
  }

  static boolean suppressGlobalMoveSideEffects() {
    return DETACHED_BRANCH_NUMBERING.get() != null;
  }

  static boolean startsBranchNumberingAtOne() {
    Boolean detachedBranchNumbering = DETACHED_BRANCH_NUMBERING.get();
    return detachedBranchNumbering != null
        ? detachedBranchNumbering : Lizzie.config != null && Lizzie.config.newMoveNumberInBranch;
  }

  /** Initializes a new list node */
  public BoardHistoryNode(BoardData data) {
    this(data, true);
  }

  private BoardHistoryNode(BoardData data, boolean initializeNodeInfo) {
    previous = Optional.empty();
    variations = new ArrayList<BoardHistoryNode>();
    if (initializeNodeInfo) {
      nodeInfo = new NodeInfo();
      nodeInfoMain = new NodeInfo();
      nodeInfo2 = new NodeInfo();
      nodeInfoMain2 = new NodeInfo();
    }
    this.data = data;
  }

  /** Recomputes the move marker using only this history's analysis and geometry. */
  void updateIsBest() {
    if (previous.isPresent()
        && previous.get().getData().getPlayouts() > 0
        && data.isMoveNode()
        && previous.get().getData().bestMoves != null
        && !previous.get().getData().bestMoves.isEmpty()) {
      int[] coords = data.lastMove.get();
      try {
        int[] bestCoords = Board.convertNameToCoordinates(
            previous.get().getData().bestMoves.get(0).coordinate, data.zobrist.height());
        isBest = bestCoords[0] == coords[0] && bestCoords[1] == coords[1];
      } catch (Exception e) {
        e.printStackTrace();
      }
    } else isBest = false;
  }

  /** Remove all subsequent nodes. */
  public void clear() {
    variations.clear();
  }

  public synchronized void addExtraStones(int x, int y, boolean isBlack) {
    if (extraStones == null) extraStones = new ArrayList<ExtraStones>();
    ExtraStones stone = new ExtraStones();
    stone.x = x;
    stone.y = y;
    stone.isBlack = isBlack;
    extraStones.add(stone);
  }

  void clearAnalysisAfterSetupEdit() {
    data.setAuthoredComment(data.authoredComment());
    data.clearAnalysisPayloadState();
    nodeInfo = new NodeInfo();
    nodeInfoMain = new NodeInfo();
    nodeInfo2 = new NodeInfo();
    nodeInfoMain2 = new NodeInfo();
    analyzed = false;
    diffAnalyzed = false;
    isBest = false;
  }

  /** Keep SGF declarations and legacy engine navigation metadata aligned with this snapshot. */
  void updateSetupMetadata(BoardData parent, BitSet points) {
    // A snapshot's last move is an observation about a stone, not an action to replay.
    data.lastMove = data.lastMoveOnBoard(data.zobrist.width(), data.zobrist.height());
    if (data.lastMove.isEmpty()) data.lastMoveColor = Stone.EMPTY;
    var props = data.getProperties();
    props.remove("AB");
    props.remove("AW");
    props.remove("AE");
    props.putAll(SnapshotSetup.properties(data, points, data.zobrist.width(), data.zobrist.height()));
    props.put("PL", List.of(data.blackToPlay ? "B" : "W"));

    extraStones = null;
    hasRemovedStone = false;
    int height = data.zobrist.height();
    for (int i = points.nextSetBit(0); i >= 0; i = points.nextSetBit(i + 1)) {
      Stone inherited = parent == null ? Stone.EMPTY : parent.stones[i];
      Stone stone = data.stones[i];
      if (stone == inherited) continue;
      if (!inherited.isEmpty()) hasRemovedStone = true;
      if (!stone.isEmpty()) addExtraStones(i / height, i % height, stone.isBlack());
    }
  }

  /**
   * Sets up for a new node. Overwrites future history.
   *
   * @param node the node following this one
   * @return the node that was just set
   */
  public BoardHistoryNode add(BoardHistoryNode node) {
    variations.clear();
    variations.add(node);
    node.previous = Optional.of(this);

    return node;
  }

  /**
   * If we already have a next node with the same BoardData, move to it, otherwise add it and move
   * to it.
   *
   * @param data the node following this one
   * @return the node that was just set
   */
  public BoardHistoryNode addOrGoto(BoardData data) {
    return addOrGoto(data, false);
  }

  public BoardHistoryNode getLast() {
    BoardHistoryNode node = this;
    while (!node.isMainTrunk()) node = node.previous.get();
    while (node.next().isPresent()) node = node.next().get();
    return node;
  }

  /** Web 试下专用：把 child 的 previous 设为 this。 */
  public void setPreviousForChild(BoardHistoryNode child) {
    child.previous = Optional.of(this);
  }

  private void initializeRootChildNumber(BoardData child, boolean restartNumbering) {
    if (previous.isPresent()) return;
    if (data.moveNumber == 0 && !child.isSnapshotNode()) {
      child.moveMNNumber = 1;
    } else if (!restartNumbering && child.moveMNNumber == -1) {
      // An observed midgame root has no preceding action nodes to supply a display number.
      child.moveMNNumber = child.moveNumber;
    }
  }

  /** Number a newly played move before captures remove labels. A reserved main line counts as a fork. */
  public void initializePlayedMoveNumber(BoardData move, boolean startsVariation) {
    boolean restart = startsVariation && startsBranchNumberingAtOne();
    move.moveMNNumber = restart ? 1 : data.nextMoveMNNumber(false);
    if (restart) move.clearInheritedMoveNumbers();
    else if (move.moveMNNumber == -1) initializeRootChildNumber(move, false);
    if (move.moveNumberList != null) {
      int[] point = move.lastMove.orElseThrow();
      move.moveNumberList[move.zobrist.index(point[0], point[1])] =
          move.moveMNNumber >= 0 ? move.moveMNNumber : move.moveNumber;
    }
  }

  public BoardHistoryNode addAtLast(BoardData data) {
    boolean restartNumbering = Lizzie.config.newMoveNumberInBranch && !variations.isEmpty();
    initializeRootChildNumber(data, restartNumbering);
    if (restartNumbering) {
      if (data.moveMNNumber == -1) {
        data.moveMNNumber = data.firstVariationNumber();
      }
      data.labelSurvivingMove();
    }
    BoardHistoryNode node = new BoardHistoryNode(data);
    // Add node
    if (variations.size() == 0) {
      alignParentTurnStateWithFirstActionChild(node.getData());
    }
    variations.add(node);
    node.previous = Optional.of(this);
    return node;
  }

  public BoardHistoryNode addOrGoto(BoardData data, boolean newBranch) {
    return addOrGoto(data, newBranch, false, false);
  }

  /**
   * If we already have a next node with the same BoardData, move to it, otherwise add it and move
   * to it.
   *
   * @param data the node following this one
   * @param newBranch add a new branch
   * @return the node that was just set *
   */
  public static double lastWinrateDiff(BoardHistoryNode node) {

    // Last winrate
    Optional<BoardData> lastNode = node.previous().flatMap(n -> Optional.of(n.getData()));
    boolean validLastWinrate = lastNode.map(d -> d.getPlayouts() > 0).orElse(false);
    double lastWR = validLastWinrate ? lastNode.get().winrate : 50;

    // Current winrate
    BoardData data = node.getData();
    boolean validWinrate = false;
    double curWR = 50;
    if (data == Lizzie.board.getHistory().getData()) {
      Leelaz.WinrateStats stats = Lizzie.leelaz.getWinrateStats();
      curWR = stats.maxWinrate;
      validWinrate = (stats.totalPlayouts > 0);
      if (Lizzie.frame.isPlayingAgainstLeelaz
          && Lizzie.frame.playerIsBlack == !Lizzie.board.getHistory().getData().blackToPlay) {
        validWinrate = false;
      }
    } else {
      validWinrate = (data.getPlayouts() > 0);
      curWR = validWinrate ? data.winrate : 100 - lastWR;
    }

    // Last move difference winrate
    if (validLastWinrate && validWinrate) {
      return 100 - lastWR - curWR;
    } else {
      return 0;
    }
  }

  public BoardHistoryNode addOrGoto(
      BoardData data, boolean newBranch, boolean changeMove, boolean tsumego) {
    return addOrGoto(data, newBranch, changeMove, tsumego, Board.MoveSource.ORDINARY);
  }

  BoardHistoryNode addOrGoto(
      BoardData data, boolean newBranch, boolean changeMove, boolean tsumego, Board.MoveSource source) {
    boolean suppressSideEffects = suppressGlobalMoveSideEffects();
    if (!suppressSideEffects
        && !Lizzie.board.isLoadingFile
        && Lizzie.leelaz != null
        && !Lizzie.engineGame.current().playing()) {
      Lizzie.leelaz.clearBestMoves();
    }
    if (!suppressSideEffects
        && source != Board.MoveSource.SUGGESTION
        && (Lizzie.frame.isPlayingAgainstLeelaz || Lizzie.frame.isAnaPlayingAgainstLeelaz)) {
      if (Lizzie.frame.playerIsBlack == Lizzie.board.getHistory().isBlacksTurn())
        Lizzie.frame.tryToResetByoTime();
    }
    Optional<BoardHistoryNode> next = next(true);
    boolean nextDummy = next.isPresent() && next.get().isEndDummay();
    if (!newBranch && nextDummy) {
      changeMove = true;
    }
    if (!newBranch && !tsumego) {
      for (int i = 0; i < variations.size(); i++) {
        if (matchesVariationIdentity(variations.get(i), data)) {
          // if (i != 0) {
          // // Swap selected next to foremost
          // BoardHistoryNode currentNext = variations.get(i);
          // variations.set(i, variations.get(0));
          // variations.set(0, currentNext);
          // }
          if (i != 0 && changeMove) {
            break;
          }
          // if (Lizzie.config.playSound) Utils.playVoiceFile();
          if (!suppressSideEffects) {
            Lizzie.board.clearAfterMove();
          }
          return variations.get(i);
        }
      }
    }

    boolean restartNumbering = startsBranchNumberingAtOne() && !variations.isEmpty() && !changeMove;
    if (!tsumego) initializeRootChildNumber(data, restartNumbering);
    if (restartNumbering) {
      if (!newBranch) {
        data.clearInheritedMoveNumbers();
        data.moveMNNumber = -1;
      }
      if (data.moveMNNumber == -1) {
        data.moveMNNumber = data.firstVariationNumber();
      }
      data.labelSurvivingMove();
    }
    BoardHistoryNode node = new BoardHistoryNode(data);
    if (changeMove && next.isPresent()) {
      BoardHistoryNode replaced = next.get();
      node.variations = replaced.variations;
      replaced.previous = Optional.empty();
      node.variations.forEach(child -> child.previous = Optional.of(node));
      variations.set(0, node);
      forgetMove(replaced, false);
    } else {
      // Add node
      if (variations.size() == 0 && !tsumego) {
        alignParentTurnStateWithFirstActionChild(node.getData());
      }
      variations.add(node);
    }
    node.previous = Optional.of(this);
    // if (Lizzie.config.playSound) Utils.playVoiceFile();
    if (!suppressSideEffects) {
      Lizzie.board.clearAfterMove();
      if (Lizzie.leelaz != null) {
        Lizzie.leelaz.maybeAjustPDA(node);
      }
    }
    return node;
  }

  /**
   * Engine-game history insertion with no UI, engine, timer, PDA, or global-board callback.
   *
   * <p>The owning transaction has already frozen and validated the turn. Consequently the legacy
   * root-child turn repair is neither needed nor safe here: changing the parent would make an exact
   * rollback incomplete. A mismatch is rejected instead of being silently repaired.
   */
  BoardHistoryNode addOrGotoForEngineGame(
      BoardData data, boolean frozenNewMoveNumberInBranch) {
    if (data == null || !data.isHistoryActionNode()) {
      throw new IllegalArgumentException("Engine-game history action is required");
    }
    for (BoardHistoryNode variation : variations) {
      if (matchesVariationIdentity(variation, data)) {
        return variation;
      }
    }
    boolean restartNumbering = frozenNewMoveNumberInBranch && !variations.isEmpty();
    initializeRootChildNumber(data, restartNumbering);
    if (restartNumbering) {
      data.clearInheritedMoveNumbers();
      data.moveMNNumber = data.firstVariationNumber();
      data.labelSurvivingMove();
    }
    if (this.data.blackToPlay != data.lastMoveColor.isBlack()) {
      throw new IllegalStateException("Engine-game parent turn changed before history commit");
    }
    BoardHistoryNode node = new BoardHistoryNode(data);
    variations.add(node);
    node.previous = Optional.of(this);
    return node;
  }

  BoardHistoryNode publishOnlineMove(BoardData action) {
    BoardHistoryNode main = next().orElse(null);
    if (main != null && main.replaysAction(action)) {
      // A correction can confirm the same move but retract subsequent moves.
      if (main.next().isPresent()) main.replaceOnlineContinuation(null);
      return main;
    }
    initializeRootChildNumber(action, false);
    BoardHistoryNode played = new BoardHistoryNode(action);
    replaceOnlineContinuation(played);
    return played;
  }

  private void replaceOnlineContinuation(BoardHistoryNode replacement) {
    BoardHistoryNode old = variations.isEmpty() ? null : variations.remove(0);
    // Keep review content attached to its original position. Unannotated, retracted
    // moves can be dropped without creating a new variation at every correction.
    boolean keep = old != null && old.hasReviewContent();
    if (old != null) {
      forgetMove(old, keep);
      if (keep) variations.add(old); // Existing side variations keep their indices.
      else old.previous = Optional.empty();
    }
    boolean previousTurn = data.blackToPlay;
    if (replacement != null) {
      alignParentTurnStateWithFirstActionChild(replacement.data);
      replacement.reparentAsFirstVariationOf(this);
    } else {
      data.blackToPlay = blackToPlayAfterHistory();
      if (!variations.isEmpty()) {
        new BoardHistoryNode(data.mainlinePlaceholder()).reparentAsFirstVariationOf(this);
      }
    }
    if (data.blackToPlay != previousTurn) clearAnalysisAfterSetupEdit();
    if (keep) old.rebuildBranchNumbers();
  }

  private boolean hasReviewContent() {
    for (BoardHistoryNode node = this; node != null; node = node.next(true).orElse(null)) {
      if (node.hasVariations() || node.hasSetupEdits() || !Objects.toString(node.data.comment, "").isEmpty()
          || !node.data.getProperties().isEmpty() || node.data.hasAnyAnalysisPayload()) return true;
    }
    return false;
  }

  /** Find a recorded action that produces this position and will replay with the same capture policy. */
  public Optional<BoardHistoryNode> findDirectChildByMoveIdentity(BoardData candidate) {
    if (candidate == null || !candidate.isHistoryActionNode()) {
      return Optional.empty();
    }
    for (BoardHistoryNode variation : variations) {
      if (variation.replaysAction(candidate)) {
        return Optional.of(variation);
      }
    }
    return Optional.empty();
  }

  /**
   * @return data stored on this node
   */
  public BoardData getData() {
    return data;
  }

  public void copyAnalysisPayloadFrom(BoardHistoryNode source) {
    if (source == null) return;
    data.copyAnalysisPayloadFrom(source.data);
    copyAnalysisMarkersFrom(source);
  }

  /** Overlay a desktop review onto an unpublished feed node at the same engine position. */
  public void preserveStrongerAnalysisFrom(BoardHistoryNode local) {
    synchronized (local.data) {
      boolean primary = data.shouldAdoptOnlineAnalysis(local.data, false, false);
      boolean secondary = data.shouldAdoptOnlineAnalysis(local.data, true, false);
      if (!primary && !secondary) return;
      setAnalysisProperty(data.getProperties(), data.mergedAnalysisProperty(local.data, primary, secondary));
      copySelectedAnalysisFrom(local, primary, secondary);
    }
  }

  private static void setAnalysisProperty(Map<String, List<String>> properties, List<String> values) {
    if (values == null) properties.remove("KGP");
    else properties.put("KGP", List.copyOf(values));
  }

  private void copySelectedAnalysisFrom(BoardHistoryNode source, boolean primary, boolean secondary) {
    if (primary) {
      data.copyPrimaryAnalysisFrom(source.data, false);
      copyPrimaryAnalysisMarkersFrom(source);
    }
    if (secondary) {
      data.copySecondaryAnalysisFrom(source.data, false);
      copySecondaryAnalysisMarkersFrom(source);
    }
  }

  private void copyAnalysisMarkersFrom(BoardHistoryNode source) {
    copyPrimaryAnalysisMarkersFrom(source);
    copySecondaryAnalysisMarkersFrom(source);
  }

  private void copyPrimaryAnalysisMarkersFrom(BoardHistoryNode source) {
    analyzed = source.analyzed;
    diffAnalyzed = source.diffAnalyzed;
    isBest = source.isBest;
    nodeInfo = copyNodeInfo(source.nodeInfo);
    nodeInfoMain = copyNodeInfo(source.nodeInfoMain);
  }

  private void copySecondaryAnalysisMarkersFrom(BoardHistoryNode source) {
    nodeInfo2 = copyNodeInfo(source.nodeInfo2);
    nodeInfoMain2 = copyNodeInfo(source.nodeInfoMain2);
  }

  /** Detached node for saving; callers reconnect only detached parents/children. */
  BoardHistoryNode copyForSave() {
    return copyMetadata(data.copyForSave(previous.isEmpty()), false);
  }

  BoardHistoryNode copyForRestore(BoardData copiedData) {
    return copyMetadata(copiedData, true);
  }

  private synchronized BoardHistoryNode copyMetadata(
      BoardData copiedData, boolean deferEmptyNodeInfo) {
    BoardHistoryNode copy = new BoardHistoryNode(copiedData, false);
    copy.analyzed = analyzed;
    copy.diffAnalyzed = diffAnalyzed;
    copy.isBest = isBest;
    copy.nodeInfo = copyNodeInfo(nodeInfo, deferEmptyNodeInfo);
    copy.nodeInfoMain = copyNodeInfo(nodeInfoMain, deferEmptyNodeInfo);
    copy.nodeInfo2 = copyNodeInfo(nodeInfo2, deferEmptyNodeInfo);
    copy.nodeInfoMain2 = copyNodeInfo(nodeInfoMain2, deferEmptyNodeInfo);
    copy.extraStones = cloneExtraStones(extraStones);
    copy.hasRemovedStone = hasRemovedStone;
    copy.fromBackChildren = fromBackChildren;
    copy.gameMove = gameMove;
    return copy;
  }

  /** Expand the private snapshot's default-value sentinels before any node is published. */
  void materializeRestoreNodeInfo() {
    if (nodeInfo == null) nodeInfo = new NodeInfo();
    if (nodeInfoMain == null) nodeInfoMain = new NodeInfo();
    if (nodeInfo2 == null) nodeInfo2 = new NodeInfo();
    if (nodeInfoMain2 == null) nodeInfoMain2 = new NodeInfo();
  }

  /** Keep copied move analysis aligned with a renumbered child while preserving branch selection. */
  void renumberCachedChildMove(BoardData move, int originalMoveNumber) {
    if (!move.isMoveNode() || move.moveNumber == originalMoveNumber) return;
    renumberMoveInfo(nodeInfo, move, originalMoveNumber);
    renumberMoveInfo(nodeInfoMain, move, originalMoveNumber);
    renumberMoveInfo(nodeInfo2, move, originalMoveNumber);
    renumberMoveInfo(nodeInfoMain2, move, originalMoveNumber);
  }

  private static void renumberMoveInfo(NodeInfo info, BoardData move, int originalMoveNumber) {
    if (info != null && info.describesMove(move, originalMoveNumber)) {
      info.moveNum = move.moveNumber;
    }
  }

  private static NodeInfo copyNodeInfo(NodeInfo source, boolean deferEmpty) {
    if (deferEmpty && (source == null || isDefaultNodeInfo(source))) return null;
    return copyNodeInfo(source);
  }

  private static boolean isDefaultNodeInfo(NodeInfo info) {
    return info.coords == null && info.moveNum == 0 && info.playouts == 0
        && info.previousPlayouts == 0 && !info.analyzed && !info.analyzedMatchValue
        && !info.isBlack && !info.isMatchAi && !info.isBest
        && (Double.doubleToRawLongBits(info.winrate)
            | Double.doubleToRawLongBits(info.diffWinrate)
            | Double.doubleToRawLongBits(info.scoreMeanDiff)
            | Double.doubleToRawLongBits(info.scoreLead)
            | Double.doubleToRawLongBits(info.percentsMatch)) == 0L;
  }

  /** Capture before a refresh can remove the selected node or replace some of its ancestors. */
  record OnlineCursor(BoardHistoryNode originalRoot, List<Integer> path, boolean includeDummy) {
    boolean inVariation() {
      return path.stream().anyMatch(index -> index != 0);
    }

    OnlineCursor correspondingTo(BoardHistoryNode updatedRoot) {
      int forkDepth = 0;
      while (forkDepth < path.size() && path.get(forkDepth) == 0) forkDepth++;
      if (forkDepth == path.size()) return this;
      var fork = new OnlineCursor(updatedRoot, path.subList(0, forkDepth), false);
      if (originalRoot.data.zobrist.width() != updatedRoot.data.zobrist.width()
          || originalRoot.data.zobrist.height() != updatedRoot.data.zobrist.height()
          || !originalRoot.sameRecordedPosition(updatedRoot)) return fork;
      BoardHistoryNode original = originalRoot;
      List<BoardHistoryNode> parents = List.of(updatedRoot);
      for (int depth = 0; depth < path.size(); depth++) {
        int index = path.get(depth);
        original = original.variations.get(index);
        var matches = new ArrayList<BoardHistoryNode>();
        for (var parent : parents) {
          if (index < parent.variations.size() && original.sameRecordedPosition(parent.variations.get(index))) {
            matches.add(parent.variations.get(index));
          }
          // A batch can replay the same action on a new main line. Keep following both
          // candidates until the selected review distinguishes them. Visit each node once.
          for (int i = parent.variations.size() - 1; i >= 0; i--) {
            if (i != index && original.sameRecordedPosition(parent.variations.get(i))) {
              matches.add(parent.variations.get(i));
            }
          }
        }
        if (matches.isEmpty()) return depth <= forkDepth ? fork : parents.get(0).onlineCursor();
        parents = matches;
      }
      if (parents.size() > 1) {
        for (var candidate : parents) {
          if (original.compare(candidate)) return candidate.onlineCursor();
        }
      }
      return parents.get(0).onlineCursor();
    }

    BoardHistoryNode resolve(BoardHistoryNode root) {
      for (int index : path) {
        var child = root.getVariation(index);
        if (child.isEmpty() || (!includeDummy && child.get().isEndDummay())) break;
        root = child.get();
      }
      return root;
    }
  }

  OnlineCursor onlineCursor() {
    var path = new ArrayDeque<Integer>();
    BoardHistoryNode node = this;
    while (node.previous.isPresent()) {
      var parent = node.previous.get();
      int index = parent.indexOfNode(node);
      if (index < 0) path.clear();
      else path.addFirst(index);
      node = parent;
    }
    return new OnlineCursor(node, List.copyOf(path), isEndDummay());
  }

  public BoardHistoryNode correspondingOnlineCursor(BoardHistoryNode root) {
    return onlineCursor().correspondingTo(root).resolve(root);
  }

  public List<BoardHistoryNode> getVariations() {
    return variations;
  }

  /** True while the path to this ancestor is still linked in both directions. */
  public boolean isAttachedTo(BoardHistoryNode ancestor) {
    BoardHistoryNode node = this;
    while (node != ancestor) {
      Optional<BoardHistoryNode> previous = node.previous();
      if (previous == null || previous.isEmpty()) return false;
      BoardHistoryNode parent = previous.get();
      if (!parent.variations.contains(node)) return false;
      node = parent;
    }
    return true;
  }

  public Optional<BoardHistoryNode> previous() {
    return previous;
  }

  /** 把已有节点重挂到新父节点末尾，维持父链一致。仅用于跨树搬运现成节点的特殊场景。 */
  public void reparentAsLastVariationOf(BoardHistoryNode newParent) {
    this.previous = Optional.of(newParent);
    newParent.variations.add(this);
  }

  /** 把已有节点重挂为新父节点的主线（variations[0]），其它分支顺延。 */
  public void reparentAsFirstVariationOf(BoardHistoryNode newParent) {
    this.previous = Optional.of(newParent);
    newParent.variations.add(0, this);
  }

  public Optional<BoardHistoryNode> next() {
    return next(false);
  }

  public Optional<BoardHistoryNode> next(boolean includeDummy) {
    return variations.isEmpty() || (!includeDummy && variations.get(0).isEndDummay())
        ? Optional.empty()
        : Optional.of(variations.get(0));
  }

  public boolean isEndDummay() {
    return this.data.dummy && variations.isEmpty();
  }

  public Optional<BoardHistoryNode> now() {
    return Optional.of(this);
  }

  public BoardHistoryNode topOfBranch() {
    BoardHistoryNode top = this;
    while (top.previous.isPresent() && top.previous.get().variations.size() == 1) {
      top = top.previous.get();
    }
    return top;
  }

  public BoardHistoryNode topOfFatherBranch() {
    BoardHistoryNode top = this;
    while (top.previous.isPresent() && !top.previous.get().isMainTrunk()) {
      top = top.previous.get();
    }
    return top;
  }

  public BoardHistoryNode topOfFatherBranch2() {
    BoardHistoryNode top = this;
    while (top.previous.isPresent() && !top.previous.get().isMainTrunk()) {
      top = top.previous.get();
    }
    top = top.previous.get();
    return top;
  }

  public int numberOfChildren() {
    if (variations == null) return 0;
    else return variations.size();
  }

  public boolean hasVariations() {
    return numberOfChildren() > 1;
  }

  public boolean isFirstChild() {
    return previous.flatMap(p -> p.next().map(n -> n == this)).orElse(false);
  }

  public Optional<BoardHistoryNode> getVariation(int idx) {
    if (variations.size() <= idx) {
      return Optional.empty();
    } else {
      return Optional.of(variations.get(idx));
    }
  }

  public void moveUp() {
    previous.ifPresent(p -> p.moveChildUp(this));
  }

  public void moveDown() {
    previous.ifPresent(p -> p.moveChildDown(this));
  }

  public void moveChildUp(BoardHistoryNode child) {
    int index = indexOfNode(child);
    if (index <= 0) {
      return;
    }
    swapVariations(index - 1, index);
  }

  public void moveChildDown(BoardHistoryNode child) {
    int index = indexOfNode(child);
    if (index >= 0 && index < variations.size() - 1) swapVariations(index, index + 1);
  }

  boolean promoteChild(BoardHistoryNode child) {
    int index = indexOfNode(child);
    if (index <= 0) return false;
    swapVariations(0, index);
    return true;
  }

  private void swapVariations(int first, int second) {
    Collections.swap(variations, first, second);
    if (first == 0) {
      forgetMove(variations.get(second), true);
      variations.get(first).rebuildBranchNumbers();
      variations.get(second).rebuildBranchNumbers();
    }
  }

  void applyMoveNumber(int moveNumber) {
    applyMoveNumber(moveNumber, false);
  }

  void reapplyAuthoredMoveNumber() {
    String authoredNumber = data.getProperty("MN");
    if (authoredNumber != null) applyMoveNumber(Integer.parseInt(authoredNumber), true);
  }

  private void applyMoveNumber(int moveNumber, boolean replaySgfOrder) {
    if (!data.isMoveNode()) return;
    BitSet laterPlacements = new BitSet(data.stones.length);
    for (BoardHistoryNode node = this; node != null; node = node.numberingPredecessor(replaySgfOrder)) {
      node.markSetupChanges(laterPlacements);
      BoardData played = node.data;
      if (!played.isMoveNode()) continue;
      boolean renumber = node == this || played.moveNumber >= moveNumber;
      if (node != this && renumber) moveNumber = moveNumber > 1 ? moveNumber - 1 : 0;
      int[] point = played.lastMove.orElseThrow();
      int index = data.zobrist.index(point[0], point[1]);
      if (renumber && !laterPlacements.get(index) && data.stones[index] == played.lastMoveColor) {
        data.moveNumberList[index] = moveNumber;
      }
      // An earlier stone cannot take the label of a more recent occupant of the same point.
      laterPlacements.set(index);
    }
  }

  private BoardHistoryNode numberingPredecessor(boolean replaySgfOrder) {
    BoardHistoryNode parent = previous.orElse(null);
    if (parent == null || !parent.hasVariations()) return parent;
    // At the first continuation, SGF has yet to read any later siblings.
    return replaySgfOrder && parent.variations.get(0) == this ? parent : null;
  }

  private void markSetupChanges(BitSet laterPlacements) {
    if (data.isSnapshotNode()) {
      BoardHistoryNode parent = previous.orElse(null);
      if (parent == null) return;
      for (int index = 0; index < data.stones.length; index++) {
        // A same-color redeclaration leaves the inherited stone in place.
        if (data.stones[index] != parent.data.stones[index]) laterPlacements.set(index);
      }
    } else if (extraStones != null) {
      for (ExtraStones stone : extraStones) laterPlacements.set(data.zobrist.index(stone.x, stone.y));
    }
  }

  public void resetMoveNumberList(int start) {
    BoardData data = this.getData();
    int[] moveNumberList = data.moveNumberList;
    data.moveMNNumber = start;
    data.hidesInheritedMoveNumbers = start <= 1;
    if (data.isMoveNode() && !data.dummy) {
      int[] move = data.lastMove.get();
      moveNumberList[data.zobrist.index(move[0], move[1])] = start;
    }
    Optional<BoardHistoryNode> node = this.previous();
    int moveNumber = start;
    while (node.isPresent()) {
      BoardData nodeData = node.get().getData();
      if (nodeData.isMoveNode()) {
        int[] move = nodeData.lastMove.get();
        moveNumber = (moveNumber > 1) ? moveNumber - 1 : 0;
        moveNumberList[data.zobrist.index(move[0], move[1])] = moveNumber;
      }
      node = node.get().previous();
    }
  }

  public void deleteChild(int idx) {
    if (idx < numberOfChildren()) {
      forgetMove(variations.remove(idx), false);
    }
  }

  /**
   * This position keeps the info of its next move, for the displayed line and for the main line.
   * Whatever removes or replaces a next move drops that info here. A move that only stops being the
   * first one can still be displayed.
   */
  private void forgetMove(BoardHistoryNode child, boolean staysAsVariation) {
    BoardData move = child.data;
    if (!move.isMoveNode()) return;
    // An update writes these under the same monitor.
    synchronized (data) {
      if (describes(nodeInfoMain, move)) nodeInfoMain = new NodeInfo();
      if (describes(nodeInfoMain2, move)) nodeInfoMain2 = new NodeInfo();
      if (staysAsVariation) return;
      if (describes(nodeInfo, move)) nodeInfo = new NodeInfo();
      if (describes(nodeInfo2, move)) nodeInfo2 = new NodeInfo();
    }
  }

  private static boolean describes(NodeInfo info, BoardData move) {
    return info != null && info.describesMove(move, move.moveNumber);
  }

  /**
   * @param fromBackChildren the fromBackChildren to set
   */
  public void setFromBackChildren(int fromBackChildren) {
    this.fromBackChildren = fromBackChildren;
  }

  /**
   * @return the fromBackChildren
   */
  public int getFromBackChildren() {
    return fromBackChildren;
  }

  /**
   * Returns the number of moves in a tree (only the left-most (trunk) variation)
   *
   * @return number of moves in a tree
   */
  public int getDepth() {
    BoardHistoryNode node = this;
    int c = 0;
    while (node.next().isPresent()) {
      c++;
      node = node.next().get();
    }
    return c;
  }

  /**
   * Given some depth, returns the child at the given depth in the main trunk. If the main variation
   * is too short, silently stops early.
   *
   * @return the child at the given depth
   */
  public BoardHistoryNode childAtDepth(int depth) {
    BoardHistoryNode node = this;
    for (int i = 0; i < depth; i++) {
      Optional<BoardHistoryNode> next = node.next();
      if (next.isPresent()) {
        node = next.get();
      } else {
        break;
      }
    }
    return node;
  }

  /**
   * Check if there is a branch that is at least depth deep (at least depth moves)
   *
   * @return true if it is deep enough, false otherwise
   */
  public boolean hasDepth(int depth) {
    BoardHistoryNode node = this;
    int c = 0;
    while (node.next().isPresent()) {
      if (node.hasVariations()) {
        int variationDepth = depth - c - 1;
        return node.getVariations().stream().anyMatch(v -> v.hasDepth(variationDepth));
      } else {
        node = node.next().get();
        c++;
        if (c >= depth) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Find top of variation (the first move that is on the main trunk)
   *
   * @return top of variation, if on main trunk, return start move
   */
  public BoardHistoryNode findTop() {
    BoardHistoryNode start = this;
    BoardHistoryNode top = start;
    while (start.previous().isPresent()) {
      BoardHistoryNode pre = start.previous().get();
      if (pre.next().isPresent() && pre.next().get() != start) {
        top = pre;
      }
      start = pre;
    }
    return top;
  }

  /**
   * Find first move with variations in tree above node.
   *
   * @return The child (in the current variation) of the first node with variations
   */
  public Optional<BoardHistoryNode> findChildOfPreviousWithVariation() {
    BoardHistoryNode node = this;
    while (node.previous().isPresent()) {
      BoardHistoryNode pre = node.previous().get();
      if (pre.hasVariations()) {
        return Optional.of(node);
      }
      node = pre;
    }
    return Optional.empty();
  }

  /**
   * Given a child node, find the index of that child node in its parent
   *
   * @return index of child node, -1 if child node not a child of parent
   */
  public int indexOfNode(BoardHistoryNode childNode) {
    for (int i = 0; i < variations.size(); i++) {
      if (variations.get(i) == childNode) return i;
    }
    return -1;
  }

  /**
   * Given a child node, find the index of that child node in its parent
   *
   * @return index of child node, -1 if child node not a child of parent
   */
  public int findIndexOfNode(BoardHistoryNode childNode) {
    if (!next().isPresent()) {
      return -1;
    }
    for (int i = 0; i < numberOfChildren(); i++) {
      Optional<BoardHistoryNode> node = getVariation(i);
      while (node.isPresent()) {
        if (node.map(n -> n == childNode).orElse(false)) {
          return i;
        }
        node = node.get().next();
      }
    }
    return -1;
  }

  /**
   * The move number of that node
   *
   * @return moves and passes played up to this node, in any branch
   */
  public int moveNumberOfNode() {
    return data.moveNumber;
  }

  /**
   * The node that "go to move N" means on this line: where move N was played, or the start for 0. A
   * setup node repeats the number of the move before it, so a line can hold more nodes than numbers.
   *
   * @return that node, or the nearest end of the line when N is out of range
   */
  public BoardHistoryNode nodeAtMoveNumber(int moveNumber) {
    BoardHistoryNode node = this;
    while (node.data.moveNumber < moveNumber && node.next().isPresent()) {
      node = node.next().get();
    }
    while (node.previous().isPresent()
        && node.previous().get().data.moveNumber >= moveNumber) {
      node = node.previous().get();
    }
    return node;
  }

  public boolean isCurTrunk() {
    BoardHistoryNode node = this;
    BoardHistoryNode curNode = Lizzie.board.getHistory().getEnd();
    if (node == curNode) return true;
    while (curNode.previous().isPresent()) {
      curNode = curNode.previous().get();
      if (node == curNode) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if node is part of the main trunk (rightmost branch)
   *
   * @return true if node is part of main trunk, false otherwise
   */
  public boolean isMainTrunk() {
    BoardHistoryNode node = this;
    while (node.previous().isPresent()) {
      BoardHistoryNode pre = node.previous().get();
      if (pre.next(true).isPresent() && pre.next(true).get() != node) {
        return false;
      }
      node = pre;
    }
    return true;
  }

  /**
   * Go to the next node with the comment.
   *
   * @return the move count to the next node with comment, 0 otherwise
   */
  public int goToNextNodeWithComment() {
    BoardHistoryNode node = this;
    int moves = 0;
    while (node.next().isPresent()) {
      moves++;
      BoardHistoryNode next = node.next().get();
      if (!next.getData().comment.isEmpty()) {
        break;
      }
      node = next;
    }
    return moves;
  }

  /**
   * Go to the previous node with the comment.
   *
   * @return the move count to the previous node with comment, 0 otherwise
   */
  public int goToPreviousNodeWithComment() {
    BoardHistoryNode node = this;
    int moves = 0;
    while (node.previous().isPresent()) {
      moves++;
      BoardHistoryNode previous = node.previous().get();
      if (!previous.getData().comment.isEmpty()) {
        break;
      }
      node = previous;
    }
    return moves;
  }

  private record SyncPair(BoardHistoryNode target, BoardHistoryNode source, boolean parentPositionChanged) {}

  public void sync(BoardHistoryNode source) {
    if (source != null) syncSubtree(source, false, false);
  }

  public boolean matchesOnlineRecord(BoardHistoryNode other) {
    record Pair(BoardHistoryNode left, BoardHistoryNode right) {}
    var pending = new ArrayDeque<Pair>();
    pending.add(new Pair(this, other));
    while (!pending.isEmpty()) {
      var pair = pending.removeFirst();
      if (!pair.left().compare(pair.right())) return false;
      for (int i = 0; i < pair.left().variations.size(); i++) {
        pending.addLast(new Pair(pair.left().variations.get(i), pair.right().variations.get(i)));
      }
    }
    return true;
  }

  /** Recover a feed action that was illegal on an edited setup. Positions shared by the
   * two records have already received the packet and can keep their desktop review. */
  public void recoverOnlineRecord(BoardHistoryNode server) {
    record Pair(BoardHistoryNode edited, BoardHistoryNode server, boolean mainLine) {}
    var pending = new ArrayDeque<Pair>();
    pending.add(new Pair(this, server, true));
    while (!pending.isEmpty()) {
      var pair = pending.removeFirst();
      var edited = pair.edited();
      var confirmed = pair.server();
      if (!edited.sameEnginePosition(confirmed)) {
        edited.syncSubtree(confirmed, false, false);
        continue;
      }
      if (confirmed.variations.isEmpty()) {
        if (pair.mainLine() && edited.next().isPresent()) edited.replaceOnlineContinuation(null);
        continue;
      }
      var main = confirmed.variations.get(0);
      if (edited.variations.isEmpty()) main.copyOnlineSubtree(true).reparentAsFirstVariationOf(edited);
      else pending.addLast(new Pair(edited.variations.get(0), main, pair.mainLine()));
      int next = 1;
      for (int i = 1; i < confirmed.variations.size(); i++) {
        var branch = confirmed.variations.get(i);
        int match = next;
        while (match < edited.variations.size() && !edited.variations.get(match).sameEnginePosition(branch)) {
          match++;
        }
        if (match < edited.variations.size()) {
          pending.addLast(new Pair(edited.variations.get(match), branch, false));
          next = match + 1;
        } else {
          var copy = branch.copyOnlineSubtree(true);
          copy.previous = Optional.of(edited);
          edited.variations.add(next++, copy);
        }
      }
    }
  }

  int syncSubtree(BoardHistoryNode source, boolean scoringChanged, boolean liveSource) {
    var pending = new ArrayDeque<SyncPair>();
    // A scoring correction changes the evaluation context of every descendant, even at equal stones.
    pending.add(new SyncPair(this, source, scoringChanged));
    return syncPending(pending, liveSource);
  }

  public void syncVariations(BoardHistoryNode source) {
    if (source == null) return;
    var pending = new ArrayDeque<SyncPair>();
    enqueueVariations(source, pending, false);
    syncPending(pending, false);
  }

  // Detect and apply each change on the same visit so callers can act on descendant changes.
  private static int syncPending(ArrayDeque<SyncPair> pending, boolean liveSource) {
    int firstChangedMove = -1;
    while (!pending.isEmpty()) {
      SyncPair pair = pending.removeFirst();
      BoardHistoryNode target = pair.target();
      BoardHistoryNode source = pair.source();
      // A corrected sequence can transpose to the same stones with different ko history.
      boolean positionChanged = pair.parentPositionChanged() || !target.sameEnginePosition(source);
      // A changed parent has just taken over the info of the other record.
      if (positionChanged && !pair.parentPositionChanged() && target.previous.isPresent()) {
        target.previous.get().forgetMove(target, false);
      }
      if (target.syncNode(source, positionChanged, liveSource)) {
        int move = source.data.moveNumber;
        if (firstChangedMove < 0 || move < firstChangedMove) firstChangedMove = move;
      }
      target.enqueueVariations(source, pending, positionChanged);
    }
    return firstChangedMove;
  }

  /** Position and replay semantics of this one node; callers compare the path from the root. */
  public boolean sameEnginePosition(BoardHistoryNode source) {
    return data.blackToPlay == source.data.blackToPlay && sameRecordedPosition(source);
  }

  /** A corrected continuation can change its parent's next player while retaining the reviewed path. */
  public boolean sameRecordedPosition(BoardHistoryNode source) {
    return data.moveNumber == source.data.moveNumber
        && sameBoardAndLastAction(data, source.data)
        && (data.playedWithoutCaptures == source.data.playedWithoutCaptures
            || data.retainsUncapturedStones() == source.data.retainsUncapturedStones())
        && Objects.equals(data.getProperty("PL"), source.data.getProperty("PL"))
        && hasDeclaredSetupPoints() == source.hasDeclaredSetupPoints()
        && hasSetupEdits() == source.hasSetupEdits();
  }

  private boolean syncNode(BoardHistoryNode source, boolean positionChanged, boolean liveSource) {
    if (positionChanged) {
      extraStones = cloneExtraStones(source.extraStones);
      hasRemovedStone = source.hasRemovedStone;
      // Waits for a running move-list update of this payload; a waiting one takes the new payload.
      synchronized (data) {
        copyAnalysisMarkersFrom(source);
        data = source.data.clone();
      }
    } else {
      // The other record is detached. Lock the live payload for both comparison and publication.
      synchronized (liveSource ? source.data : data) {
        boolean primary = data.shouldAdoptOnlineAnalysis(source.data, false, true);
        boolean secondary = data.shouldAdoptOnlineAnalysis(source.data, true, true);
        var props = source.data.getProperties();
        var analysisProperty = data.mergedAnalysisProperty(source.data, primary, secondary);
        if (!Objects.equals(analysisProperty, props.get("KGP"))) {
          props = new LinkedHashMap<>(props);
          setAnalysisProperty(props, analysisProperty);
        }
        boolean metadataChanged = !matchesMetadata(source, props);
        copySelectedAnalysisFrom(source, primary, secondary);
        if (metadataChanged) {
          extraStones = cloneExtraStones(source.extraStones);
          hasRemovedStone = source.hasRemovedStone;
          data.syncOnlineMetadataFrom(source.data, props);
        } else if (!data.hasSameReplayMetadata(source.data)) {
          data.copyReplayMetadataFrom(source.data);
          if (!primary && !secondary) return true;
        } else if (!primary && !secondary) return false;
      }
    }
    if (data.getPlayouts() > 0 && !data.isSnapshotNode()) {
      data.setGeneratedComment(() -> SGFParser.formatComment(this));
    }
    return true;
  }

  public boolean compare(BoardHistoryNode node) {
    return data.moveNumber == node.data.moveNumber && matchesNodePosition(data, node.data)
        && matchesMetadata(node, node.data.getProperties()) && data.hasSameReplayMetadata(node.data);
  }

  private boolean matchesMetadata(BoardHistoryNode node, Map<String, List<String>> properties) {
    return Objects.equals(data.authoredComment(), node.data.authoredComment())
        && hasSameSnapshotMetadataSignature(data, hasRemovedStone, extraStones,
            properties, node.hasRemovedStone, node.extraStones)
        && numberOfChildren() == node.numberOfChildren();
  }

  private void rebuildBranchNumbers() {
    ArrayDeque<BoardHistoryNode> pending = new ArrayDeque<>();
    pending.add(this);
    while (!pending.isEmpty()) {
      BoardHistoryNode node = pending.removeFirst();
      node.rebuildNumbersFromParent();
      pending.addAll(node.variations);
    }
  }

  private void rebuildNumbersFromParent() {
    BoardHistoryNode parent = previous.orElseThrow();
    BoardData inherited = parent.data;
    boolean side = parent.variations.get(0) != this;
    boolean restart = side && startsBranchNumberingAtOne();
    // Reordering siblings keeps absolute move counts, including setup nodes and web placeholders.
    boolean countedDummy = data.dummy && data.moveNumber != inherited.moveNumber;
    if (data.dummy && !countedDummy) {
      // A web trial reservation represents the anchor itself, even at an observed root.
      data.moveMNNumber = restart ? 0 : inherited.moveMNNumber;
    } else {
      // A recorded DD is appended as an explicit dummy pass, even on the main line.
      data.moveMNNumber = data.isSnapshotNode() && !restart
          ? inherited.moveMNNumber : inherited.nextMoveMNNumber(restart || countedDummy);
      parent.initializeRootChildNumber(data, restart);
      if (restart && data.moveMNNumber == -1) data.moveMNNumber = data.firstVariationNumber();
    }

    data.hidesInheritedMoveNumbers = restart || (side && countedDummy);
    for (int i = 0; i < data.stones.length; i++) {
      data.moveNumberList[i] = !data.hidesInheritedMoveNumbers && data.stones[i] != Stone.EMPTY
          && data.stones[i] == inherited.stones[i] ? inherited.moveNumberList[i] : 0;
    }
    data.labelSurvivingMove();
    if (!data.isSnapshotNode() && extraStones != null) {
      for (ExtraStones stone : extraStones) {
        data.moveNumberList[data.zobrist.index(stone.x, stone.y)] = 0;
      }
    }
    String authoredNumber = data.getProperty("MN");
    if (authoredNumber != null) {
      data.moveMNNumber = Integer.parseInt(authoredNumber);
      applyMoveNumber(data.moveMNNumber, true);
    }
  }

  public void setRemovedStone() {
    hasRemovedStone = true;
  }

  public boolean hasRemovedStone() {
    return hasRemovedStone;
  }

  /** A diagram defines an opening; a PL-only edit still derives its score from the game.
   * Older editable histories attach setup stones and removals directly to moves or passes. */
  public boolean startsIndependentSetup() {
    return previous.isEmpty() || hasSetupEdits()
        || (data.isSnapshotNode() && (data.getProperty("PL") == null || hasDeclaredSetupPoints()));
  }

  private boolean hasDeclaredSetupPoints() {
    var properties = data.getProperties();
    return properties.containsKey("AB") || properties.containsKey("AW") || properties.containsKey("AE");
  }

  /** SGF can retain a node for its comment or markup after its last setup point was erased. */
  boolean isRedundantPlayerSnapshot() {
    if (!data.isSnapshotNode() || previous.isEmpty() || hasSetupEdits()) return false;
    BoardHistoryNode parent = previous.get();
    // An externally observed snapshot may have an unknown intervening history, even when its
    // stones match. Only an explicit, unchanged PL with no setup declaration is transparent.
    return (data.blackToPlay ? "B" : "W").equalsIgnoreCase(data.getProperty("PL"))
        && data.blackToPlay == parent.blackToPlayAfterHistory()
        && data.blackCaptures == parent.data.blackCaptures
        && data.whiteCaptures == parent.data.whiteCaptures
        && !hasDeclaredSetupPoints()
        && data.stones != null && Arrays.equals(data.stones, parent.data.stones);
  }

  boolean isUnplayedPlaceholder() {
    return data.isPassNode() && data.dummy && previous.isPresent()
        && !hasSetupEdits() && !changesPlayerAfterAction();
  }

  /** An explicit PL can change the turn that replaying this move, pass or placeholder would leave. */
  private boolean changesPlayerAfterAction() {
    String player = data.getProperty("PL");
    if (!("B".equalsIgnoreCase(player) || "W".equalsIgnoreCase(player))) return false;
    boolean blackAfter = data.isPassNode() && data.dummy
        ? previous.orElseThrow().blackToPlayAfterHistory() : data.lastMoveColor == Stone.WHITE;
    return "B".equalsIgnoreCase(player) != blackAfter;
  }

  /** Side to play after this path, independent of the first child's preferred display turn. */
  public boolean blackToPlayAfterHistory() {
    BoardHistoryNode node = this;
    while (node.previous.isPresent() && node.data.isHistoryActionNode()) {
      String player = node.data.getProperty("PL");
      if ("B".equalsIgnoreCase(player)) return true;
      if ("W".equalsIgnoreCase(player)) return false;
      if (!node.data.isPassNode() || !node.data.dummy) {
        return node.data.lastMoveColor == Stone.WHITE;
      }
      // An annotation placeholder has no played action of its own.
      node = node.previous.get();
    }
    return node.data.blackToPlay;
  }

  /** A stored position that requires a new engine history instead of incremental navigation. */
  public boolean requiresEngineSnapshot() {
    return data != null
        && ((data.isSnapshotNode() && !isRedundantPlayerSnapshot())
            || (data.isHistoryActionNode() && previous.isPresent() && changesPlayerAfterAction())
            || hasSetupEdits() || data.retainsUncapturedStones());
  }

  public BoardHistoryNode findEngineSnapshotAnchor() {
    for (BoardHistoryNode node = this; node != null; node = node.previous().orElse(null)) {
      if (!node.requiresEngineSnapshot()) continue;
      BoardData position = node.getData();
      if (node.previous().isEmpty() && !node.hasRemovedStone() && position.moveNumber == 0
          && !position.hasUnequalCaptures()
          && position.lastMove.isEmpty() && position.blackToPlay
          && Arrays.stream(position.stones).allMatch(Stone::isEmpty)) {
        return null;
      }
      return node;
    }
    return null;
  }

  boolean hasSetupEdits() {
    return hasRemovedStone() || (extraStones != null && !extraStones.isEmpty());
  }

  public void clearAndSyncBoard(boolean stepIn) {
    if (stepIn) {
      Lizzie.board.restoreHistoryNodeExact(this);
    } else {
      Lizzie.board.resendMoveToEngine(Lizzie.leelaz, false);
    }
  }

  public boolean checkForRemovedStone() {
    BoardHistoryNode marker = findRemovedStoneMarker();
    if (marker == null) {
      return false;
    }
    Lizzie.board.restoreHistoryNodeExact(this);
    return true;
  }


  private static ArrayList<ExtraStones> cloneExtraStones(ArrayList<ExtraStones> stones) {
    if (stones == null) {
      return null;
    }
    ArrayList<ExtraStones> clone = new ArrayList<ExtraStones>(stones.size());
    for (ExtraStones stone : stones) {
      ExtraStones copy = new ExtraStones();
      copy.x = stone.x;
      copy.y = stone.y;
      copy.isBlack = stone.isBlack;
      clone.add(copy);
    }
    return clone;
  }

  private static NodeInfo copyNodeInfo(NodeInfo source) {
    NodeInfo copy = new NodeInfo();
    if (source == null) {
      return copy;
    }
    copy.analyzed = source.analyzed;
    copy.analyzedMatchValue = source.analyzedMatchValue;
    copy.coords = source.coords == null ? null : source.coords.clone();
    copy.moveNum = source.moveNum;
    copy.isBlack = source.isBlack;
    copy.winrate = source.winrate;
    copy.diffWinrate = source.diffWinrate;
    copy.playouts = source.playouts;
    copy.previousPlayouts = source.previousPlayouts;
    copy.scoreMeanDiff = source.scoreMeanDiff;
    copy.scoreLead = source.scoreLead;
    copy.isMatchAi = source.isMatchAi;
    copy.percentsMatch = source.percentsMatch;
    copy.isBest = source.isBest;
    return copy;
  }

  private static boolean sameLastMove(Optional<int[]> leftMove, Optional<int[]> rightMove) {
    if (leftMove.isPresent() != rightMove.isPresent()) {
      return false;
    }
    if (!leftMove.isPresent()) {
      return true;
    }
    return Arrays.equals(leftMove.get(), rightMove.get());
  }

  /** Match a played action using its resulting turn, even if a continuation changes the display turn. */
  boolean replaysAction(BoardData candidate) {
    return candidate.isHistoryActionNode() && !candidate.dummy
        && data.playedWithoutCaptures == candidate.playedWithoutCaptures
        && sameBoardAndLastAction(data, candidate)
        && blackToPlayAfterHistory() == candidate.blackToPlay;
  }

  private static boolean matchesNodePosition(BoardData existing, BoardData candidate) {
    return existing.blackToPlay == candidate.blackToPlay && sameBoardAndLastAction(existing, candidate);
  }

  private static boolean sameBoardAndLastAction(BoardData existing, BoardData candidate) {
    return existing.getNodeKind() == candidate.getNodeKind()
        && existing.dummy == candidate.dummy
        && sameLastMove(existing.lastMove, candidate.lastMove)
        && existing.lastMoveColor == candidate.lastMoveColor
        && existing.blackCaptures == candidate.blackCaptures
        && existing.whiteCaptures == candidate.whiteCaptures
        && Arrays.equals(existing.stones, candidate.stones);
  }

  private static boolean matchesVariationIdentity(BoardHistoryNode child, BoardData candidate) {
    BoardData existing = child.data;
    if (existing.moveNumber != candidate.moveNumber
        || !Objects.equals(existing.comment, candidate.comment)) return false;
    if (!matchesNodePosition(existing, candidate)) return false;
    if (!candidate.isSnapshotNode()) {
      return existing.playedWithoutCaptures == candidate.playedWithoutCaptures;
    }
    return hasSameSnapshotMetadataSignature(
        existing, child.hasRemovedStone, child.extraStones, candidate.getProperties(), false, null);
  }

  private void alignParentTurnStateWithFirstActionChild(BoardData childData) {
    if (this.data.isSnapshotNode()) {
      return;
    }
    if (this.data.getProperties().containsKey("PL")) {
      return;
    }
    if (!childData.isHistoryActionNode()) {
      return;
    }
    if (this.data.blackToPlay != childData.lastMoveColor.isBlack()) {
      this.data.blackToPlay = childData.lastMoveColor.isBlack();
    }
  }

  private BoardHistoryNode ensureVariation(int index, BoardHistoryNode sourceChild) {
    if (variations.size() > index) {
      return variations.get(index);
    }
    // This is an existing recorded position, already numbered and aligned to its next action.
    // Ordinary move insertion changes its parent turn and calls the live engine and GUI.
    var copy = sourceChild.copyMetadata(sourceChild.data.clone(), false);
    copy.reparentAsLastVariationOf(this);
    return copy;
  }

  /** Retain review branches of an equivalent position without sharing nodes with its old tree. */
  public void copySideVariationsFrom(BoardHistoryNode source, boolean keepAnalysis) {
    if (!source.hasVariations()) return;
    if (variations.isEmpty()) {
      new BoardHistoryNode(data.mainlinePlaceholder()).reparentAsLastVariationOf(this);
    }
    for (int i = 1; i < source.variations.size(); i++) {
      source.variations.get(i).copyOnlineSubtree(keepAnalysis).reparentAsLastVariationOf(this);
    }
  }

  /** Copy authored positions without running move or sync side effects. */
  BoardHistoryNode copyOnlineSubtree(boolean keepAnalysis) {
    record Pair(BoardHistoryNode original, BoardHistoryNode copy) {}
    var root = copyMetadata(data.clone(), false);
    var pending = new ArrayDeque<Pair>();
    pending.add(new Pair(this, root));
    while (!pending.isEmpty()) {
      var entry = pending.removeFirst();
      if (!keepAnalysis) entry.copy().clearAnalysisAfterSetupEdit();
      for (var original : entry.original().variations) {
        var copy = entry.copy().ensureVariation(entry.copy().variations.size(), original);
        pending.addLast(new Pair(original, copy));
      }
    }
    return root;
  }

  private void enqueueVariations(
      BoardHistoryNode source, ArrayDeque<SyncPair> pending, boolean positionChanged) {
    for (int i = 0; i < source.variations.size(); i++) {
      BoardHistoryNode child = source.variations.get(i);
      pending.addLast(new SyncPair(ensureVariation(i, child), child, positionChanged));
    }
    trimVariationsToSize(source.variations.size());
  }

  private void trimVariationsToSize(int expectedSize) {
    while (variations.size() > expectedSize) {
      forgetMove(variations.remove(variations.size() - 1), false);
    }
  }

  private static boolean hasSameSnapshotMetadataSignature(
      BoardData leftData,
      boolean leftHasRemovedStone,
      ArrayList<ExtraStones> leftExtraStones,
      Map<String, List<String>> rightProperties,
      boolean rightHasRemovedStone,
      ArrayList<ExtraStones> rightExtraStones) {
    return leftHasRemovedStone == rightHasRemovedStone
        && Objects.equals(leftData.getProperties(), rightProperties)
        && sameExtraStones(leftExtraStones, rightExtraStones);
  }

  private BoardHistoryNode findRemovedStoneMarker() {
    BoardHistoryNode node = this;
    while (true) {
      if (node.hasRemovedStone) {
        return node;
      }
      if (!node.previous.isPresent()) {
        return null;
      }
      node = node.previous.get();
    }
  }

  private static boolean sameExtraStones(
      ArrayList<ExtraStones> left, ArrayList<ExtraStones> right) {
    if (left == right) {
      return true;
    }
    if (left == null || right == null || left.size() != right.size()) {
      return false;
    }
    for (int i = 0; i < left.size(); i++) {
      ExtraStones leftStone = left.get(i);
      ExtraStones rightStone = right.get(i);
      if (leftStone.x != rightStone.x
          || leftStone.y != rightStone.y
          || leftStone.isBlack != rightStone.isBlack) {
        return false;
      }
    }
    return true;
  }
}
