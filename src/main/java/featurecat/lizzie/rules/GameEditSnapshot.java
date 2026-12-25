package featurecat.lizzie.rules;

import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.enginegame.EngineGameRecord;
import featurecat.lizzie.enginegame.EngineGameRecordContext;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.util.AutomaticRecords;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.swing.SwingUtilities;

/** Authored game state for continuations that must preserve edits while yielding the event thread. */
public final class GameEditSnapshot {
  private final Board board;
  private final BoardHistoryList history;
  private final BoardHistoryNode root;
  private final BoardHistoryNode cursor;
  private final long revision;
  private final int width;
  private final int height;
  private final GameMetadata metadata;
  private final BoardHistoryList.SessionRulesTarget rules;
  private final NodeState[] nodes;

  private GameEditSnapshot(Board board) {
    this.board = Objects.requireNonNull(board, "board");
    history = Objects.requireNonNull(board.getHistory(), "history");
    revision = board.getContextRevision();
    width = Board.boardWidth;
    height = Board.boardHeight;
    List<NodeStructure> structure = new ArrayList<>();
    // Preserve the save pipeline's lock order: no BoardData lock while holding history.
    synchronized (history) {
      root = history.getStart();
      cursor = history.getCurrentHistoryNode();
      metadata = GameMetadata.capture(history.getGameInfo());
      rules = history.captureSessionRules();
      ArrayDeque<BoardHistoryNode> pending = new ArrayDeque<>();
      pending.add(root);
      while (!pending.isEmpty()) {
        BoardHistoryNode node = pending.removeFirst();
        List<BoardHistoryNode> children = List.copyOf(node.getVariations());
        structure.add(new NodeStructure(node, children));
        pending.addAll(children);
      }
    }
    nodes = new NodeState[structure.size()];
    for (int i = 0; i < structure.size(); i++) {
      nodes[i] = NodeState.capture(structure.get(i), i == 0);
    }
  }

  public static GameEditSnapshot capture(Board board) {
    requireEventThread();
    return new GameEditSnapshot(board);
  }

  public boolean isCurrent(Board currentBoard) {
    return matches(currentBoard, true);
  }

  /** Authored game and cursor identity, even when engine alignment renews the context revision. */
  public boolean hasSameGame(Board currentBoard) {
    return matches(currentBoard, false);
  }

  /**
   * Whether the record still says what it said, wherever the board stands in it. The rules, the komi
   * and the analysis do not count, because an engine changes them too.
   */
  public boolean hasSameRecord(Board currentBoard) {
    requireEventThread();
    if (currentBoard != board || board.getHistory() != history) return false;
    GameEditSnapshot now = new GameEditSnapshot(board);
    if (now.width != width || now.height != height || now.nodes.length != nodes.length) return false;
    for (int i = 0; i < nodes.length; i++) {
      if (!nodes[i].hasSameRecord(now.nodes[i])) return false;
    }
    return metadata == null ? now.metadata == null : metadata.hasSameNotes(now.metadata);
  }

  /**
   * Whether an empty board only got its size or its komi from an engine that started. Another size
   * replaces the game, its komi and its date. Anything that was placed or written since counts as
   * an edit, and so does a chosen komi. The board itself remembers whether an engine put it there or
   * somebody cleared it, so the order of the two does not matter.
   */
  public boolean wasOnlyChangedByAnEngine(Board currentBoard) {
    requireEventThread();
    if (currentBoard != board || !hasNoStones()) return false;
    // An engine that is starting on another thread must not change the size halfway.
    synchronized (board) {
      if (!board.hasNothingToKeep()) return false;
      GameInfo info = board.getHistory().getGameInfo();
      if (info != null && info.changedKomi) return false;
      GameEditSnapshot now = new GameEditSnapshot(board);
      return (now.root == root || now.history.wasOnlyResizedFrom(history))
          && now.hasNoStones()
          && nodes[0].hasSameNotes(now.nodes[0])
          && (metadata == null ? now.metadata == null : metadata.hasSameNotes(now.metadata));
    }
  }

  /**
   * Whether a file of this game would hold nothing that somebody made: no move, stone, comment,
   * mark, name or result. This looks at every node that a file gets, wherever the board stands. An
   * engine fills in the size and the komi, so they do not count, not even when they were chosen by
   * hand. What only an undo or a redo can bring back is not in a file. An online room gives its board
   * the names of the players before the first move. {@link AutomaticRecords} asks the same of a game
   * that was read from a file.
   */
  public static boolean holdsNoGame(Board board) {
    requireEventThread();
    return holdsNoGame(board.getHistory(), LizzieFrame.urlSgf);
  }

  static boolean holdsNoGame(BoardHistoryList history, boolean namesFromServer) {
    int[] size = SGFParser.resolveHistoryBoardSize(history);
    return holdsNoGame(history, namesFromServer, size[0], size[1]);
  }

  static boolean holdsNoGame(
      BoardHistoryList history, boolean namesFromServer, int width, int height) {
    List<BoardHistoryNode> written = new ArrayList<>();
    GameMetadata metadata;
    synchronized (history) {
      written.add(history.getStart());
      for (int i = 0; i < written.size(); i++) {
        // Only a placeholder is no move, pass or setup. It can still have a comment and variations.
        if (i > 0 && !written.get(i).getData().dummy) return false;
        written.addAll(written.get(i).getVariations());
      }
      metadata = GameMetadata.capture(history.getGameInfo());
    }
    return (metadata == null || namesFromServer || metadata.holdsNothing())
        && written.stream().allMatch(node ->
            NodeState.capture(new NodeStructure(node, List.of()), node == written.get(0))
                .saysNothing(width, height));
  }

  private boolean hasNoStones() {
    return nodes.length == 1 && nodes[0].hasNoStones();
  }

  private boolean matches(Board currentBoard, boolean requireContextRevision) {
    requireEventThread();
    if (currentBoard != board || board.getHistory() != history
        || (requireContextRevision && board.getContextRevision() != revision)) return false;
    if (Board.boardWidth != width || Board.boardHeight != height) return false;
    synchronized (history) {
      if (history.getStart() != root || history.getCurrentHistoryNode() != cursor
          || (metadata == null ? history.getGameInfo() != null : !metadata.matches(history.getGameInfo()))
          || history.captureSessionRules() != rules) return false;
      // Equal root and ordered children for every captured node establish the same whole tree.
      // No payload monitor may be acquired while holding the history monitor.
      for (NodeState state : nodes) {
        List<BoardHistoryNode> children = state.node().getVariations();
        if (children.size() != state.children().size()) return false;
        for (int i = 0; i < children.size(); i++) {
          if (children.get(i) != state.children().get(i)) return false;
        }
      }
    }
    for (NodeState state : nodes) {
      if (!state.matchesPayload()) return false;
    }
    // A strict continuation must also notice context renewal while waiting for a payload.
    return !requireContextRevision || board.getContextRevision() == revision;
  }

  private static void requireEventThread() {
    if (!SwingUtilities.isEventDispatchThread()) {
      throw new IllegalStateException("Game edit snapshots belong to the event thread");
    }
  }

  private record GameMetadata(
      String black, String white, String date, double komi, boolean chosenKomi, int handicap,
      String result, EngineGameRecordContext engineContext, EngineGameRecord engineRecord) {
    static GameMetadata capture(GameInfo info) {
      if (info == null) return null;
      // engineGameSaveSnapshot is generated by saving, not an authored metadata change.
      return new GameMetadata(info.getPlayerBlack(), info.getPlayerWhite(), info.getDate(),
          info.getKomi(), info.changedKomi, info.getHandicap(), info.getResult(),
          info.engineGameRecordContext(), info.engineGameRecord());
    }

    boolean holdsNothing() {
      return AutomaticRecords.saysNothing("PB", black)
          && AutomaticRecords.saysNothing("PW", white)
          && AutomaticRecords.saysNothing("RE", result)
          && engineContext == null && engineRecord == null;
    }

    boolean hasSameNotes(GameMetadata other) {
      return other != null && Objects.equals(black, other.black)
          && Objects.equals(white, other.white) && Objects.equals(result, other.result);
    }

    boolean matches(GameInfo info) {
      return info != null && Objects.equals(black, info.getPlayerBlack())
          && Objects.equals(white, info.getPlayerWhite()) && Objects.equals(date, info.getDate())
          && Double.compare(komi, info.getKomi()) == 0 && chosenKomi == info.changedKomi
          && handicap == info.getHandicap()
          && Objects.equals(result, info.getResult())
          && Objects.equals(engineContext, info.engineGameRecordContext())
          && Objects.equals(engineRecord, info.engineGameRecord());
    }
  }

  private record NodeStructure(BoardHistoryNode node, List<BoardHistoryNode> children) {}

  private record ExtraStone(int x, int y, boolean black) {}

  /** The KGRP fields that are not covered by the ordinary node comparison. */
  private record RootPositionState(int blackCaptures, int whiteCaptures, int[] stoneNumbers) {
    static RootPositionState capture(BoardData data) {
      int[] numbers = SgfRootPosition.stoneNumbersForSave(data);
      return new RootPositionState(
          data.blackCaptures, data.whiteCaptures, numbers == null ? null : numbers.clone());
    }

    boolean matches(BoardData data) {
      if (blackCaptures != data.blackCaptures || whiteCaptures != data.whiteCaptures) return false;
      int[] numbers = SgfRootPosition.stoneNumbersForSave(data);
      if (data.stones == null || (stoneNumbers == null && numbers == null)) return true;
      for (int i = 0; i < data.stones.length; i++) {
        Stone stone = data.stones[i];
        if (SgfRootPosition.savedStoneNumber(stoneNumbers, i, stone)
            != SgfRootPosition.savedStoneNumber(numbers, i, stone)) return false;
      }
      return true;
    }
  }

  private record NodeState(
      BoardHistoryNode node, List<BoardHistoryNode> children,
      BoardNodeKind kind, Stone[] stones, int[] move,
      Stone color, boolean blackToPlay, boolean dummy, boolean playedWithoutCaptures, int moveNumber, int moveMNNumber,
      String comment, Map<String, List<String>> properties, long analysisEditRevision,
      boolean removedStone, List<ExtraStone> extraStones, RootPositionState rootPosition) {
    static NodeState capture(NodeStructure structure, boolean root) {
      BoardHistoryNode node = structure.node();
      BoardData data = node.getData();
      List<ExtraStone> extra = new ArrayList<>();
      synchronized (node) {
        if (node.extraStones != null) {
          for (ExtraStones stone : node.extraStones) {
            extra.add(new ExtraStone(stone.x, stone.y, stone.isBlack));
          }
        }
      }
      synchronized (data) {
        Map<String, List<String>> properties = captureProperties(data.getProperties());
        int[] currentMove = data.lastMove == null ? null : data.lastMove.orElse(null);
        int[] move = currentMove == null || currentMove.length == 0 ? null : currentMove.clone();
        Stone[] stones = data.stones == null ? null : data.stones.clone();
        return new NodeState(node, structure.children(), data.getNodeKind(), stones, move,
            data.lastMoveColor, data.blackToPlay, data.dummy, data.playedWithoutCaptures,
            data.moveNumber, data.moveMNNumber,
            data.authoredComment(), properties, data.analysisEditRevision(),
            node.hasRemovedStone(), List.copyOf(extra),
            root && data.isSnapshotNode() ? RootPositionState.capture(data) : null);
      }
    }

    boolean hasNoStones() {
      return extraStones.isEmpty()
          && (stones == null || Arrays.stream(stones).allMatch(Stone::isEmpty));
    }

    boolean saysNothing(int width, int height) {
      return hasNoStones()
          && !SgfRootPosition.isWritten(node.getData(), width, height)
          && AutomaticRecords.saysNothing("C", comment)
          && properties.entrySet().stream()
              .allMatch(property -> property.getValue().stream()
                  .allMatch(value -> AutomaticRecords.saysNothing(property.getKey(), value)));
    }

    boolean hasSameNotes(NodeState other) {
      return blackToPlay == other.blackToPlay && Objects.equals(comment, other.comment)
          && properties.equals(other.properties);
    }

    boolean hasSameRecord(NodeState other) {
      return node == other.node && children.equals(other.children) && kind == other.kind
          && Arrays.equals(stones, other.stones) && Arrays.equals(move, other.move)
          && color == other.color && dummy == other.dummy && removedStone == other.removedStone
          && extraStones.equals(other.extraStones) && hasSameNotes(other);
    }

    private static Map<String, List<String>> captureProperties(Map<String, List<String>> current) {
      Map<String, List<String>> captured = null;
      for (Map.Entry<String, List<String>> entry : current.entrySet()) {
        // Normal engine adoption removes imported KGP; these properties describe analysis.
        // Filter before copying their values, and share the empty map for unannotated nodes.
        if (SGFParser.isAnalysisTag(entry.getKey())) continue;
        if (captured == null) captured = new LinkedHashMap<>();
        List<String> values = entry.getValue();
        captured.put(entry.getKey(), values == null ? null : List.copyOf(values));
      }
      return captured == null ? Collections.emptyMap() : Collections.unmodifiableMap(captured);
    }

    boolean matchesPayload() {
      BoardData data = node.getData();
      synchronized (node) {
        int size = node.extraStones == null ? 0 : node.extraStones.size();
        if (extraStones.size() != size) return false;
        for (int i = 0; i < size; i++) {
          ExtraStone saved = extraStones.get(i);
          ExtraStones current = node.extraStones.get(i);
          if (saved.x() != current.x || saved.y() != current.y || saved.black() != current.isBlack) {
            return false;
          }
        }
      }
      // Match capture's separate node/data locking, without retaining any live arrays or maps.
      synchronized (data) {
        return kind == data.getNodeKind() && color == data.lastMoveColor
            && blackToPlay == data.blackToPlay && dummy == data.dummy
            && playedWithoutCaptures == data.playedWithoutCaptures
            && moveNumber == data.moveNumber && moveMNNumber == data.moveMNNumber
            && Objects.equals(comment, data.authoredComment())
            && analysisEditRevision == data.analysisEditRevision()
            && removedStone == node.hasRemovedStone()
            && Arrays.equals(stones, data.stones) && matchesMove(data)
            && (rootPosition == null || rootPosition.matches(data))
            && matchesProperties(data.getProperties());
      }
    }

    private boolean matchesMove(BoardData data) {
      int[] current = data.lastMove == null ? null : data.lastMove.orElse(null);
      return move == null ? current == null || current.length == 0 : Arrays.equals(move, current);
    }

    private boolean matchesProperties(Map<String, List<String>> current) {
      if (current.isEmpty()) return properties.isEmpty();
      int count = 0;
      for (Map.Entry<String, List<String>> entry : current.entrySet()) {
        if (SGFParser.isAnalysisTag(entry.getKey())) continue;
        if (!properties.containsKey(entry.getKey())
            || !Objects.equals(properties.get(entry.getKey()), entry.getValue())) return false;
        count++;
      }
      return count == properties.size();
    }
  }
}
