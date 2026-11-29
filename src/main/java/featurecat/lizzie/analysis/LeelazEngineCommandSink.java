package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Stone;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** EngineCommandSink 的生产实现，薄包装 Lizzie.leelaz 的 GTP 接口。 */
public final class LeelazEngineCommandSink implements EngineCommandSink {

  @Override
  public void playMove(Stone color, String coord) {
    Lizzie.leelaz.playMove(color, coord);
  }

  @Override
  public void undo() {
    Lizzie.leelaz.undo();
  }

  @Override
  public void clear() {
    Lizzie.leelaz.clear();
  }

  @Override
  public void clearBestMoves() {
    Lizzie.leelaz.clearBestMoves();
  }

  /**
   * 兜底重 sync：清空引擎并把 target 对应的盘面恢复给引擎。
   *
   * <p>Stop analysis before replay. Send each move to the captured endpoints and resume only after
   * restoring the target position.
   *
   * <p>exact snapshot restore module 负责最近 SNAPSHOT、loadsgf 与真实 tail；没有 SNAPSHOT
   * 时才保留原 root replay。dummy 与 SNAPSHOT 节点本身跳过。
   */
  @Override
  public void resyncFromCurrentHistory(BoardHistoryNode target) {
    Leelaz engine = Lizzie.leelaz;
    resync(target, engine, engine.resolveLoadSgfMirrorEngine(), engine.isPondering());
  }

  @Override
  public boolean restoreTrialPosition(BoardHistoryNode target, Leelaz primary, Leelaz mirror,
      java.util.function.BooleanSupplier current) {
    if (primary == null) return false;
    var position = primary.capturePositionRestoreIfCurrent(mirror, current);
    if (position == null) return false;
    position.execute(() -> resync(target, primary, mirror, false));
    return position.confirmAndPublish(() -> {
      if (!current.getAsBoolean()) return false;
      primary.clearBestMoves();
      return true;
    });
  }

  private void resync(BoardHistoryNode target, Leelaz engine, Leelaz mirror, boolean resumePonder) {
    if (target == null) {
      engine.clear();
      return;
    }

    Leelaz.ExactSnapshotRestoreAdmission admission =
        engine.captureExactSnapshotRestoreAdmission(
            Leelaz.ExactSnapshotRestoreOwner.ORDINARY, null, mirror);
    java.util.Optional<ExactSnapshotEngineRestore.PreparedRestore> preparedRestore =
        ExactSnapshotEngineRestore.prepare(admission, target);
    // 先停 ponder，避免后续 sync 命令期间 KataGo 仍在跑旧 ponder 输出 info 行
    engine.notPondering();
    sendStopOrName(engine, admission);
    if (mirror != null) {
      sendStopOrName(mirror, admission);
    }

    if (preparedRestore.isPresent()) {
      preparedRestore.orElseThrow().execute();
      if (resumePonder) {
        engine.ponderIfAnalysisControlAllows();
      }
      if (TrialDiag.ENABLED) {
        System.out.printf(
            "[trial-resync] target moveNum=%d exact snapshot restore done wasPondering=%s%n",
            target.getData() == null ? -1 : target.getData().moveNumber, resumePonder);
      }
      return;
    }

    List<BoardHistoryNode> chain = buildRootReplayChain(target);
    // The root replay has the same fixed endpoints as an exact snapshot restore.
    sendReplayCommand(engine, mirror, admission, "clear_board");
    if (TrialDiag.ENABLED) {
      System.out.printf(
          "[trial-resync] target moveNum=%d snapshotAnchor=%s chainLen=%d%n",
          target.getData() == null ? -1 : target.getData().moveNumber,
          "(root)",
          chain.size());
    }

    int played = 0;
    for (BoardHistoryNode n : chain) {
      BoardData data = n.getData();
      String move = data.isPassNode() ? "pass"
          : data.lastMove.map(xy -> Board.convertCoordinatesToName(xy[0], xy[1])).orElse(null);
      if (move == null) continue;
      sendReplayCommand(engine, mirror, admission,
          "play " + (data.lastMoveColor == Stone.BLACK ? "B" : "W") + " " + move);
      played++;
    }

    // 序列发完，再启动 ponder。这时 KataGo 已稳定到 target 局面，info 行才会针对正确盘面
    if (resumePonder) {
      engine.ponderIfAnalysisControlAllows();
    }

    if (TrialDiag.ENABLED) {
      System.out.printf(
          "[trial-resync] target moveNum=%d done, %d nodes replayed (skipped %d) wasPondering=%s%n",
          target.getData() == null ? -1 : target.getData().moveNumber,
          played,
          chain.size() - played,
          resumePonder);
    }
  }

  private static void sendStopOrName(
      Leelaz target, Leelaz.ExactSnapshotRestoreAdmission admission) {
    sendToTarget(target, admission, target.isKatago ? "stop" : "name");
  }

  private static void sendReplayCommand(Leelaz engine, Leelaz mirror,
      Leelaz.ExactSnapshotRestoreAdmission admission, String command) {
    sendToTarget(engine, admission, command);
    if (mirror != null) sendToTarget(mirror, admission, command);
  }

  private static void sendToTarget(
      Leelaz target, Leelaz.ExactSnapshotRestoreAdmission admission, String command) {
    if (!target.sendCommandToCapturedRestoreTarget(command, admission)) {
      throw new IllegalStateException("Position restore command was rejected: " + command);
    }
  }

  /** 构造从 root 到 target 的真实回放序列；dummy 与 SNAPSHOT 节点都跳过。 */
  private static List<BoardHistoryNode> buildRootReplayChain(BoardHistoryNode target) {
    List<BoardHistoryNode> chain = new ArrayList<>();
    for (BoardHistoryNode n = target; n != null; n = n.previous().orElse(null)) {
      BoardData d = n.getData();
      if (d == null || d.dummy || d.isSnapshotNode()) continue;
      chain.add(n);
    }
    Collections.reverse(chain);
    return chain;
  }
}
