package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.AppLocale;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Stone;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.ListResourceBundle;
import org.junit.jupiter.api.Test;

public class EngineFollowControllerTest {

  /** 构 moveNumber=1 的 move 节点。 */
  private BoardData mkMove(int x, int y, Stone color) {
    return BoardData.move(
        new Stone[0], new int[] {x, y}, color, color != Stone.BLACK, null, 1, null, 0, 0, 0, 0);
  }

  /** 测试用 sink：把所有调用记成字符串列表；可注入一次性异常。 */
  private static final class RecordingEngineCommandSink implements EngineCommandSink {
    final List<String> calls = new ArrayList<>();
    boolean failNextRestore;

    @Override
    public void playMove(Stone color, String coord) {
      calls.add("play " + (color == Stone.BLACK ? "B" : "W") + " " + coord);
    }

    @Override
    public void undo() {
      calls.add("undo");
    }

    @Override
    public void clear() {
      calls.add("clear");
    }

    @Override
    public void clearBestMoves() {
      calls.add("clearBestMoves");
    }

    @Override
    public void resyncFromCurrentHistory(BoardHistoryNode target) {
      calls.add("resync");
      if (failNextRestore) {
        failNextRestore = false;
        throw new IllegalStateException("injected restore failure");
      }
    }
  }

  @Test
  public void displayNodeChanged_oneForward_forceResyncs() throws Exception {
    BoardHistoryNode anchor = new BoardHistoryNode(mkMove(0, 0, Stone.BLACK));
    BoardHistoryNode child = new BoardHistoryNode(mkMove(3, 3, Stone.WHITE));
    anchor.variations.add(child);
    anchor.setPreviousForChild(child);

    RecordingEngineCommandSink sink = new RecordingEngineCommandSink();
    EngineFollowController c = new EngineFollowController(sink);
    c.onTrialEnter(anchor);
    c.awaitIdle();
    c.onTrialDisplayNodeChanged(child);
    c.awaitIdle();

    // 试下切 displayNode 一律 forceResync，避免 sync 旁路改写引擎位置后 applySwitch 用错位游标
    // 算出错误 path（重复 play / 漏 undo）导致吞子。
    assertEquals(Arrays.asList("resync", "clearBestMoves", "resync", "clearBestMoves"), sink.calls);
  }

  @Test
  public void displayNodeChanged_oneBack_forceResyncs() throws Exception {
    BoardHistoryNode anchor = new BoardHistoryNode(mkMove(0, 0, Stone.BLACK));
    BoardHistoryNode child = new BoardHistoryNode(mkMove(3, 3, Stone.WHITE));
    anchor.variations.add(child);
    anchor.setPreviousForChild(child);

    RecordingEngineCommandSink sink = new RecordingEngineCommandSink();
    EngineFollowController c = new EngineFollowController(sink);
    c.onTrialEnter(child);
    c.awaitIdle();
    c.onTrialDisplayNodeChanged(anchor);
    c.awaitIdle();

    assertEquals(Arrays.asList("resync", "clearBestMoves", "resync", "clearBestMoves"), sink.calls);
  }

  @Test
  public void displayNodeChanged_siblingJump_forceResyncs() throws Exception {
    BoardHistoryNode root = new BoardHistoryNode(mkMove(0, 0, Stone.BLACK));
    BoardHistoryNode left = new BoardHistoryNode(mkMove(3, 3, Stone.BLACK));
    BoardHistoryNode right = new BoardHistoryNode(mkMove(15, 15, Stone.BLACK));
    root.variations.add(left);
    root.setPreviousForChild(left);
    root.variations.add(right);
    root.setPreviousForChild(right);

    RecordingEngineCommandSink sink = new RecordingEngineCommandSink();
    EngineFollowController c = new EngineFollowController(sink);
    c.onTrialEnter(left);
    c.awaitIdle();
    c.onTrialDisplayNodeChanged(right);
    c.awaitIdle();

    assertEquals(Arrays.asList("resync", "clearBestMoves", "resync", "clearBestMoves"), sink.calls);
  }

  @Test
  public void failedRestoreBlocksAnalysisUntilTheNextPositionIsConfirmed() throws Exception {
    BoardHistoryNode anchor = new BoardHistoryNode(mkMove(0, 0, Stone.BLACK));
    BoardHistoryNode child = new BoardHistoryNode(mkMove(3, 3, Stone.WHITE));
    anchor.variations.add(child);
    anchor.setPreviousForChild(child);

    RecordingEngineCommandSink sink = new RecordingEngineCommandSink();
    sink.failNextRestore = true;
    EngineFollowController c = new EngineFollowController(sink);
    c.onTrialEnter(anchor);
    c.awaitIdle();
    assertFalse(c.permitsDisplayedPosition(anchor));
    assertEquals(List.of("resync"), sink.calls);

    c.onTrialDisplayNodeChanged(child);
    c.awaitIdle();
    assertTrue(c.permitsDisplayedPosition(child));
    assertEquals(List.of("resync", "resync", "clearBestMoves"), sink.calls);
  }

  @Test
  public void enterRestoresTheRequestedAnchor() throws Exception {
    BoardHistoryNode root = new BoardHistoryNode(mkMove(0, 0, Stone.BLACK));
    BoardHistoryNode child = new BoardHistoryNode(mkMove(3, 3, Stone.WHITE));
    root.variations.add(child);
    root.setPreviousForChild(child);

    RecordingEngineCommandSink sink = new RecordingEngineCommandSink();
    EngineFollowController c = new EngineFollowController(sink);
    c.onTrialEnter(child);
    c.awaitIdle();

    assertTrue(sink.calls.contains("resync"), "expected resync in " + sink.calls);
  }

  @Test
  void snapshotPreparationFailureMessageIncludesLocalizedDetail() {
    var previousResourceBundle = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle =
          new ListResourceBundle() {
            @Override
            protected Object[][] getContents() {
              return new Object[][] {
                {"EngineFollow.snapshotPreparationFailed", "snapshot preparation failed: {0}"}
              };
            }
          };
      ExactSnapshotEngineRestore.Failure failure =
          new ExactSnapshotEngineRestore.Failure(
              ExactSnapshotEngineRestore.FailureCategory.SNAPSHOT_PREPARATION,
              "no readable path");

      assertEquals(
          "snapshot preparation failed: no readable path",
          EngineFollowController.positionRestoreFailureMessage(failure));
      assertEquals(
          null,
          EngineFollowController.positionRestoreFailureMessage(
              new IllegalStateException("other failure")));
    } finally {
      Lizzie.resourceBundle = previousResourceBundle;
    }
  }

  @Test
  void authoredSnapshotPreparationDetailsFollowActiveLocale() {
    var previousResourceBundle = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle = AppLocale.SIMPLIFIED_CHINESE.loadBundle();

      assertEquals(
          "无法准备引擎可读取的局面快照文件：没有可写的快照位置。请检查临时目录、引擎工作目录和应用运行目录的权限。",
          EngineFollowController.positionRestoreFailureMessage(
              new ExactSnapshotEngineRestore.Failure(
                  ExactSnapshotEngineRestore.FailureCategory.SNAPSHOT_PREPARATION,
                  ExactSnapshotEngineRestore.NO_WRITABLE_SNAPSHOT_LOCATION_DETAIL)));
      assertEquals(
          "无法准备引擎可读取的局面快照文件：此引擎命令无法证明能访问本地快照文件。请使用相同的 GTP 参数直接运行本地引擎可执行文件。",
          EngineFollowController.positionRestoreFailureMessage(
              new ExactSnapshotEngineRestore.Failure(
                  ExactSnapshotEngineRestore.FailureCategory.SNAPSHOT_PREPARATION,
                  ExactSnapshotEngineRestore.UNSUPPORTED_SNAPSHOT_TRANSPORT_DETAIL)));
    } finally {
      Lizzie.resourceBundle = previousResourceBundle;
    }
  }

  @Test
  void unsupportedPositionFailureExplainsTheTurnAndRecovery() {
    var previousResourceBundle = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle = AppLocale.ENGLISH.loadBundle();

      assertEquals(
          "<html><div style=\"width: 460px\">The current engine cannot restore this position: "
              + "The position is White to play with "
              + "no subsequent moves. This engine cannot preserve that turn when restoring the "
              + "setup stones.<br><br>Choose an engine or launch method that supports this position, "
              + "then retry.</div></html>",
          EngineFollowController.positionRestoreFailureMessage(
              new ExactSnapshotEngineRestore.Failure(
                  ExactSnapshotEngineRestore.FailureCategory.UNSUPPORTED_REMOTE_POSITION,
                  "Remote exact snapshot restore cannot represent a white-to-play position with "
                      + "an empty real tail.")));
    } finally {
      Lizzie.resourceBundle = previousResourceBundle;
    }
  }

  @Test
  void unsupportedHandicapFailureUsesTheCurrentLocaleAndExplainsRecovery() {
    var previousResourceBundle = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle = AppLocale.KOREAN.loadBundle();

      assertEquals(
          "<html><div style=\"width: 460px\">현재 엔진으로 이 국면을 복원할 수 없습니다: "
              + "이 엔진은 현재 연결 방식에서 초기 접바둑 배치를 복원하는 기능을 지원하지 않습니다."
              + "<br><br>이 국면을 지원하는 엔진 또는 실행 방식으로 변경한 뒤 다시 시도하세요.</div></html>",
          EngineFollowController.positionRestoreFailureMessage(
              new ExactSnapshotEngineRestore.Failure(
                  ExactSnapshotEngineRestore.FailureCategory.UNSUPPORTED_REMOTE_POSITION,
                  ExactSnapshotEngineRestore.UNSUPPORTED_HANDICAP_RESTORE_DETAIL)));
    } finally {
      Lizzie.resourceBundle = previousResourceBundle;
    }
  }
}
