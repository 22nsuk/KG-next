package featurecat.lizzie.analysis;

import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Stone;
import java.util.Optional;

final class SyncSnapshotClassifier {
  private final int boardWidth;
  private final int boardHeight;
  private final int boardArea;

  SyncSnapshotClassifier(int boardWidth, int boardHeight) {
    this.boardWidth = boardWidth;
    this.boardHeight = boardHeight;
    this.boardArea = boardWidth * boardHeight;
  }

  SnapshotDelta summarizeDelta(Stone[] currentStones, int[] snapshot) {
    SnapshotDelta delta = new SnapshotDelta();
    if (currentStones.length != boardArea || snapshot.length != boardArea) {
      delta.invalidate();
      return delta;
    }
    for (int snapshotIndex = 0; snapshotIndex < boardArea; snapshotIndex++) {
      int x = snapshotIndex % boardWidth;
      int y = snapshotIndex / boardWidth;
      delta.recordMarker(x, y, markerColor(snapshot[snapshotIndex]));
      int currentValue = normalize(currentStones[stoneIndex(x, y)]);
      int snapshotValue = normalize(snapshot[snapshotIndex]);
      if (currentValue == snapshotValue) {
        continue;
      }
      if (currentValue == 0 && snapshotValue > 0) {
        delta.recordAddition(x, y, snapshotValue == 1 ? Stone.BLACK : Stone.WHITE);
        continue;
      }
      if (snapshotValue == 0 && currentValue > 0) {
        delta.recordRemoval(currentValue == 1 ? Stone.BLACK : Stone.WHITE);
        continue;
      }
      delta.invalidate();
      return delta;
    }
    return delta;
  }

  private boolean matchesSnapshot(Stone[] stones, int[] snapshot) {
    for (int snapshotIndex = 0; snapshotIndex < boardArea; snapshotIndex++) {
      int x = snapshotIndex % boardWidth;
      int y = snapshotIndex / boardWidth;
      if (normalize(stones[stoneIndex(x, y)]) != normalize(snapshot[snapshotIndex])) {
        return false;
      }
    }
    return true;
  }

  private int stoneIndex(int x, int y) {
    return x * boardHeight + y;
  }

  private int normalize(Stone stone) {
    if (stone == Stone.BLACK || stone == Stone.BLACK_RECURSED) {
      return 1;
    }
    if (stone == Stone.WHITE || stone == Stone.WHITE_RECURSED) {
      return 2;
    }
    return 0;
  }

  private int normalize(int value) {
    if (value == 1 || value == 3) {
      return 1;
    }
    if (value == 2 || value == 4) {
      return 2;
    }
    return 0;
  }

  private int markerColor(int value) {
    if (value == 3) {
      return 1;
    }
    if (value == 4) {
      return 2;
    }
    return 0;
  }

  static final class SingleMove {
    final int x;
    final int y;
    final Stone color;

    SingleMove(int x, int y, Stone color) {
      this.x = x;
      this.y = y;
      this.color = color;
    }
  }

  final class SnapshotDelta {
    private int moveX = -1;
    private int moveY = -1;
    private Stone moveColor = Stone.EMPTY;
    private int additions = 0;
    private int removedBlack = 0;
    private int removedWhite = 0;
    private boolean valid = true;
    private boolean markerValid = true;
    private boolean markerPresent = false;
    private int markerX = -1;
    private int markerY = -1;
    private Stone markerColor = Stone.EMPTY;

    Optional<SingleMove> findSingleMoveCapture(
        BoardHistoryList history, BoardHistoryNode start, int[] snapshot, boolean noCapture) {
      BoardData parent = start.getData();
      if (!isSingleMoveCapture() || !parent.stones[stoneIndex(moveX, moveY)].isEmpty()) {
        return Optional.empty();
      }
      BoardData move = BoardData.move(
          parent.stones, new int[] {moveX, moveY}, moveColor, moveColor == Stone.WHITE,
          parent.zobrist, parent.moveNumber + 1, null, parent.blackCaptures, parent.whiteCaptures,
          0, 0);
      int selfCaptured = move.applyMoveToPosition(noCapture);
      if (history.violatesSuicideRule(selfCaptured) || BoardHistoryList.violatesKoRule(start, move)
          || !matchesSnapshot(move.stones, snapshot)) {
        return Optional.empty();
      }
      return Optional.of(new SingleMove(moveX, moveY, moveColor));
    }

    private void recordAddition(int x, int y, Stone color) {
      additions++;
      if (moveColor != Stone.EMPTY) {
        return;
      }
      moveX = x;
      moveY = y;
      moveColor = color;
    }

    private void recordRemoval(Stone color) {
      if (color == Stone.BLACK) {
        removedBlack++;
      } else if (color == Stone.WHITE) {
        removedWhite++;
      }
    }

    private void invalidate() {
      valid = false;
    }

    boolean allowsIncrementalSync() {
      if (!valid || !markerValid || removedBlack + removedWhite > 0) {
        return false;
      }
      if (additions == 0) {
        return !markerPresent;
      }
      if (additions != 1 || !markerPresent) {
        return false;
      }
      return markerMatchesSingleAddition();
    }

    boolean hasMarker() {
      return markerValid && markerPresent;
    }

    int markerX() {
      return markerX;
    }

    int markerY() {
      return markerY;
    }

    Stone markerColor() {
      return markerColor;
    }

    int additions() {
      return additions;
    }

    Stone singleAdditionColor() {
      return additions == 1 ? moveColor : Stone.EMPTY;
    }

    int removals() {
      return removedBlack + removedWhite;
    }

    int changedStones() {
      return additions + removals();
    }

    boolean hasOnlyAdditions() {
      return valid && removedBlack == 0 && removedWhite == 0;
    }

    boolean hasOnlyRemovals() {
      return valid && additions == 0 && removals() > 0;
    }

    private boolean isSingleMoveCapture() {
      if (!valid || !markerValid || moveColor == Stone.EMPTY || additions != 1) {
        return false;
      }
      if (markerPresent && !markerMatchesSingleAddition()) {
        return false;
      }
      if (moveColor == Stone.BLACK) {
        return removedBlack == 0;
      }
      return removedWhite == 0;
    }

    private void recordMarker(int x, int y, int color) {
      if (color == 0) {
        return;
      }
      if (markerPresent) {
        markerValid = false;
        return;
      }
      markerPresent = true;
      markerX = x;
      markerY = y;
      markerColor = color == 1 ? Stone.BLACK : Stone.WHITE;
    }

    private boolean markerMatchesSingleAddition() {
      return markerX == moveX && markerY == moveY && markerColor == moveColor;
    }
  }
}
