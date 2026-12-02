package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Stone;
import java.util.List;
import java.util.function.BooleanSupplier;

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
      BooleanSupplier current) {
    if (primary == null) return false;
    var position = primary.capturePositionRestoreIfCurrent(mirror, current);
    if (position == null) return false;
    position.execute(() -> {
      confirmTrialRules(primary, mirror, current);
      resync(target, primary, mirror, false);
    });
    return position.confirmAndPublish(() -> {
      if (!current.getAsBoolean()) return false;
      primary.clearBestMoves();
      return true;
    });
  }

  private static void confirmTrialRules(Leelaz primary, Leelaz mirror, BooleanSupplier current) {
    var board = Lizzie.board;
    if (board == null) return;
    var history = board.getHistory();
    var rules = history.captureSessionRules();
    if (rules.kind() != BoardHistoryList.SessionRulesKind.VALID
        || history.permitsAnalysisWithCurrentRules(
            rules, primary, Lizzie.capturePrimaryEngineGeneration(primary), mirror)) return;

    BooleanSupplier stillCurrent = () -> current.getAsBoolean() && board == Lizzie.board
        && history == board.getHistory() && rules == history.captureSessionRules()
        && !history.hasPendingManualRulesIntent();
    for (var engine : mirror == null ? List.of(primary) : List.of(primary, mirror)) {
      // The desktop owns initial import and consent. Reacquire only a previously confirmed
      // session rule whose reader observation may have been invalidated by a foreign write.
      var previous = engine.engineRulesResult();
      if (previous == null || !previous.isConfirmed() || previous.observed() == null
          || !previous.observed().semanticallyEquals(rules.parsedRules().orElseThrow())) continue;
      if (!stillCurrent.getAsBoolean()) throw new IllegalStateException("Trial rules target changed");
      var result = SessionRulesSynchronizer.synchronize(rules, engine);
      if (!result.satisfied()) {
        throw new IllegalStateException("Trial rules confirmation failed: " + result.failure());
      }
    }
    if (!stillCurrent.getAsBoolean()) throw new IllegalStateException("Trial rules target changed");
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
    List<String> rootReplay = preparedRestore.isEmpty()
        ? ExactSnapshotEngineRestore.captureRootReplayCommands(target, engine) : List.of();
    // 先停 ponder，避免后续 sync 命令期间 KataGo 仍在跑旧 ponder 输出 info 行
    engine.notPondering();
    sendStopOrName(engine, admission);
    if (mirror != null) {
      sendStopOrName(mirror, admission);
    }

    if (preparedRestore.isPresent()) {
      preparedRestore.orElseThrow().execute();
    } else {
      for (String command : rootReplay) {
        sendReplayCommand(engine, mirror, admission, command);
      }
    }

    // 序列发完，再启动 ponder。这时 KataGo 已稳定到 target 局面，info 行才会针对正确盘面
    if (resumePonder) {
      engine.ponderIfAnalysisControlAllows();
    }

    if (TrialDiag.ENABLED) {
      System.out.printf(
          "[trial-resync] target moveNum=%d snapshot=%s wasPondering=%s%n",
          target.getData() == null ? -1 : target.getData().moveNumber, preparedRestore.isPresent(), resumePonder);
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
}
