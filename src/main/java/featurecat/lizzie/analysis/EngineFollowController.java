package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.util.Utils;
import java.text.MessageFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EngineFollowController {

  private static final Logger LOGGER = LoggerFactory.getLogger(EngineFollowController.class);

  private final EngineCommandSink sink;
  private final ExecutorService executor;
  private volatile TrialPosition trial;
  private volatile TrialPosition resumeAfterHandback;

  private enum RestoreStatus { PENDING, CONFIRMED, RETRYABLE_FAILURE, UNSUPPORTED }

  private static final class TrialPosition {
    final BoardHistoryNode node;
    final BoardData position;
    final boolean handingBack;
    final Leelaz primary = Lizzie.leelaz;
    final Leelaz mirror = primary == null ? null : primary.activeComparisonEngine();
    final Object primaryReader = primary == null ? null : primary.engineIncarnationSnapshot();
    final Object mirrorReader = mirror == null ? null : mirror.engineIncarnationSnapshot();
    volatile boolean resume;
    volatile RestoreStatus status = RestoreStatus.PENDING;
    volatile boolean displaced;
    volatile Thread worker;

    TrialPosition(BoardHistoryNode node, TrialPosition previous, boolean handingBack) {
      this.node = node;
      this.position = node == null ? null : node.getData();
      this.handingBack = handingBack;
      boolean pendingResume = previous != null && previous.resume
          && previous.primary == primary && previous.primaryReader == primaryReader
          && previous.mirror == mirror && previous.mirrorReader == mirrorReader;
      resume = primary != null && (pendingResume || primary.isPondering());
    }

    boolean hasConfirmedPosition() {
      return status == RestoreStatus.CONFIRMED && !displaced && positionCurrent() && endpointsCurrent();
    }

    boolean positionCurrent() {
      return node == null || position == node.getData();
    }

    boolean endpointsCurrent() {
      return primary == Lizzie.leelaz && (primary == null
          || (primary.engineIncarnationSnapshot() == primaryReader
              && primary.activeComparisonEngine() == mirror
              && (mirror == null || mirror.engineIncarnationSnapshot() == mirrorReader)));
    }
  }

  public EngineFollowController(EngineCommandSink sink) {
    this.sink = sink;
    this.executor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "engine-follow-controller");
              t.setDaemon(true);
              return t;
            });
  }

  public boolean isTrialActive() {
    return trial != null;
  }

  /** All ordinary foreground analysis must describe the visible trial position. */
  public boolean permitsDisplayedPosition(BoardHistoryNode display) {
    TrialPosition requested = trial;
    if (requested == null) return Lizzie.frame == null || !Lizzie.frame.isTrialActive();
    return requested.node == display && requested.hasConfirmedPosition();
  }

  static boolean permitsForegroundAnalysis(Leelaz engine) {
    EngineFollowController follow = Lizzie.engineFollowController;
    if (follow == null || Lizzie.frame == null) return true;
    if (!follow.isTrialActive() && !Lizzie.frame.isTrialActive()) return true;
    Leelaz primary = Lizzie.leelaz;
    if (primary == null || (engine != primary && engine != primary.activeComparisonEngine())) return true;
    return follow.permitsDisplayedPosition(Lizzie.frame.getDisplayNode());
  }

  /** An explicit Continue during a trial belongs to that display, even while its fence is pending. */
  public void resumeDisplayedPosition(BoardHistoryNode display) {
    TrialPosition requested;
    synchronized (this) {
      requested = trial;
      if (requested == null || requested.node != display || Lizzie.leelaz == null) return;
      requested.resume = true;
      if (!requested.positionCurrent() || !requested.endpointsCurrent() || requested.status == RestoreStatus.RETRYABLE_FAILURE
          || (requested.displaced && requested.status != RestoreStatus.UNSUPPORTED)) {
        TrialPosition retry = new TrialPosition(display, requested, requested.handingBack);
        retry.resume = true;
        submitRestore(retry);
        return;
      }
    }
    resumeIfConfirmed(requested);
  }

  /** A corrected live move keeps its node on screen while replacing its replay position. */
  public synchronized void onOnlineHistoryChanged() {
    TrialPosition requested = trial;
    if (requested == null || requested.positionCurrent() || !requested.endpointsCurrent()) return;
    if (requested.handingBack || requested.resume
        || (requested.primary != null && requested.primary.isPondering())) {
      submitRestore(new TrialPosition(requested.node, requested, requested.handingBack));
    }
  }

  public boolean willResumePonderAfterConfirmation() {
    TrialPosition requested = trial;
    return requested != null && requested.resume
        && (requested.status == RestoreStatus.PENDING
            || (requested.status == RestoreStatus.CONFIRMED && requested.worker != null))
        && Lizzie.frame != null && !Lizzie.frame.isUserAnalysisPaused();
  }

  /** The desktop or ReadBoard may still forward a position while a trial is on screen. */
  void onPositionCommand(Leelaz engine) {
    TrialPosition requested = trial;
    if (requested != null && (engine == requested.primary || engine == requested.mirror)
        && (requested.status != RestoreStatus.PENDING || requested.worker != Thread.currentThread())) {
      requested.displaced = true;
    }
  }

  public boolean resumeAfterDesktopHandback(Leelaz engine) {
    TrialPosition handback = resumeAfterHandback;
    return handback != null && handback.primary == engine && handback.endpointsCurrent();
  }

  public synchronized void onTrialEnter(BoardHistoryNode anchor) {
    resumeAfterHandback = null;
    submitRestore(new TrialPosition(anchor, trial, false));
  }

  public synchronized void onTrialDisplayNodeChanged(BoardHistoryNode node) {
    submitRestore(new TrialPosition(node, trial, false));
  }

  /** A null target hands position restoration to the desktop after the pending trial commands. */
  public synchronized void onTrialExit(BoardHistoryNode desktopCursor) {
    TrialPosition requested = new TrialPosition(desktopCursor, trial, true);
    if (desktopCursor == null && requested.resume) resumeAfterHandback = requested;
    submitRestore(requested);
  }

  private void submitRestore(TrialPosition requested) {
    trial = requested;
    executor.submit(() -> restoreTrial(requested));
  }

  private void restoreTrial(TrialPosition requested) {
    try {
      if (requested.node != null) {
        requested.worker = Thread.currentThread();
        requested.displaced = false;
        boolean confirmed = sink.restoreTrialPosition(
            requested.node, requested.primary, requested.mirror,
            () -> trial == requested && requested.positionCurrent() && requested.endpointsCurrent());
        requested.status = confirmed ? RestoreStatus.CONFIRMED : RestoreStatus.RETRYABLE_FAILURE;
        resumeIfConfirmed(requested);
      }
    } catch (RuntimeException failure) {
      if (requested.status == RestoreStatus.PENDING) {
        requested.status = ExactSnapshotEngineRestore.canRetryPositionRestoreManually(failure)
            ? RestoreStatus.RETRYABLE_FAILURE : RestoreStatus.UNSUPPORTED;
      }
      if (trial == requested && requested.endpointsCurrent()) {
        LOGGER.error("Trial position restore failed", failure);
        presentPositionRestoreFailure(failure);
      }
    } finally {
      requested.worker = null;
      if (requested.handingBack) {
        Board board = Lizzie.board;
        if (board == null || requested.node == null) {
          finishHandback(requested, null);
        } else {
          // Take the board lock first, as desktop navigation can itself enter the controller.
          synchronized (board) {
            finishHandback(requested, board);
          }
        }
        Menu.requestBreadthAdmissionRefresh();
        Leelaz.webTrialEnded();
      }
    }
  }

  private synchronized void finishHandback(TrialPosition requested, Board board) {
    if (trial != requested) return;
    if (board != null && board == Lizzie.board
        && (!requested.hasConfirmedPosition() || board.getHistory().getCurrentHistoryNode() != requested.node)
        && !board.isEngineAlignmentPending()) {
      board.requireEngineAlignment();
    }
    trial = null;
  }

  private void resumeIfConfirmed(TrialPosition requested) {
    if (trial != requested || !requested.resume || !requested.hasConfirmedPosition()) return;
    if (!requested.primary.isPondering()) requested.primary.ponderIfAnalysisControlAllows();
    // Confirmation can precede analysis admission. Keep the intent until analysis actually starts.
    if (requested.primary.isPondering()) requested.resume = false;
  }

  public void afterPendingCommands(Runnable action) {
    executor.execute(action);
  }

  /** Queues a final root-position resync when starting-position setup mode exits. */
  public void onSetupModeExit(BoardHistoryNode rootSetup) {
    executor.submit(() -> forceResync(rootSetup));
  }

  /** 测试钩子：等所有已派发任务跑完。不 shutdown executor。 */
  public void awaitIdle() throws Exception {
    executor.submit(() -> {}).get(2, TimeUnit.SECONDS);
  }

  /** 兜底：让引擎按当前历史重新对齐。内部异常仅记日志，不重抛。 */
  public void forceResync(BoardHistoryNode target) {
    try {
      sink.resyncFromCurrentHistory(target);
      sink.clearBestMoves();
    } catch (RuntimeException ex) {
      LOGGER.error("forceResync failed", ex);
      presentPositionRestoreFailure(ex);
    }
  }

  public static boolean presentPositionRestoreFailure(Throwable failure) {
    return presentPositionRestoreFailureMessage(positionRestoreFailureMessage(failure));
  }

  static boolean presentSnapshotPreparationFailureDetail(String detail) {
    return presentPositionRestoreFailureMessage(snapshotPreparationFailureMessage(detail));
  }

  private static boolean presentPositionRestoreFailureMessage(String message) {
    if (message == null) {
      return false;
    }
    if (SwingUtilities.isEventDispatchThread()) {
      Utils.showMsg(message);
    } else {
      SwingUtilities.invokeLater(() -> Utils.showMsg(message));
    }
    return true;
  }

  static String positionRestoreFailureMessage(Throwable failure) {
    if (!(failure instanceof ExactSnapshotEngineRestore.Failure exactFailure)
        || Lizzie.resourceBundle == null) {
      return null;
    }
    return switch (exactFailure.category()) {
      case SNAPSHOT_PREPARATION, INCOMPATIBLE_SCORING -> snapshotPreparationFailureMessage(failure.getMessage());
      case UNSUPPORTED_REMOTE_POSITION ->
          MessageFormat.format(
              Lizzie.resourceBundle.getString("EngineFollow.positionRestoreUnsupported"),
              localizedPositionRestoreDetail(failure.getMessage()));
      default -> null;
    };
  }

  private static String snapshotPreparationFailureMessage(String detail) {
    if (Lizzie.resourceBundle == null) {
      return null;
    }
    if (ExactSnapshotEngineRestore.ZERO_LIBERTY_POSITION_DETAIL.equals(detail)) {
      return Lizzie.resourceBundle.getString("EngineFollow.positionRestore.zeroLiberties");
    }
    for (var conflict : SnapshotScoring.Conflict.values()) {
      if (conflict.detail.equals(detail)) return Lizzie.resourceBundle.getString(conflict.messageKey);
    }
    return MessageFormat.format(
        Lizzie.resourceBundle.getString("EngineFollow.snapshotPreparationFailed"),
        localizedPositionRestoreDetail(detail));
  }

  private static String localizedPositionRestoreDetail(String detail) {
    if (ExactSnapshotEngineRestore.NO_WRITABLE_SNAPSHOT_LOCATION_DETAIL.equals(detail)) {
      return Lizzie.resourceBundle.getString(
          "EngineFollow.snapshotPreparation.noWritableLocation");
    }
    if (ExactSnapshotEngineRestore.UNSUPPORTED_SNAPSHOT_TRANSPORT_DETAIL.equals(detail)) {
      return Lizzie.resourceBundle.getString(
          "EngineFollow.snapshotPreparation.unsupportedTransport");
    }
    if (ExactSnapshotEngineRestore.UNSUPPORTED_WHITE_TO_PLAY_DETAIL.equals(detail)) {
      return Lizzie.resourceBundle.getString("EngineFollow.positionRestore.whiteToPlay");
    }
    if (ExactSnapshotEngineRestore.UNSUPPORTED_HANDICAP_RESTORE_DETAIL.equals(detail)) {
      return Lizzie.resourceBundle.getString("EngineFollow.positionRestore.handicap");
    }
    return detail;
  }
}
