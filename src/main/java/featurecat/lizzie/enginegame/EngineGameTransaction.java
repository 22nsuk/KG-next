package featurecat.lizzie.enginegame;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryList;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Authoritative product identity for one engine-game transaction. */
public final class EngineGameTransaction {
  public record CompletedPosition(Board board, BoardHistoryList history, long revision) {
    public CompletedPosition {
      board = Objects.requireNonNull(board, "board");
      history = Objects.requireNonNull(history, "history");
    }

    /** Without it another record is shown, and the next game of a match does not begin. */
    public boolean isShown() {
      return Lizzie.board == board
          && board.getHistory() == history
          && board.getContextRevision() == revision;
    }
  }

  private final EngineGamePlan plan;
  private final AtomicBoolean completed = new AtomicBoolean();
  private volatile CompletedPosition completedPosition;
  private volatile LifecycleBinding lifecycle;
  private volatile ParticipantBinding blackBinding;
  private volatile ParticipantBinding whiteBinding;
  private volatile boolean paused;
  private volatile boolean genmovePauseSettled;
  private volatile EngineGameSide pendingGenmoveSide;

  EngineGameTransaction(EngineGamePlan plan) {
    this.plan = Objects.requireNonNull(plan, "plan");
  }

  public EngineGamePlan plan() {
    return plan;
  }

  public CompletedPosition completedPosition() {
    return completedPosition;
  }

  /** Called only by the successful completion claimant while holding the module lock. */
  void captureCompletedPosition(Board board, BoardHistoryList history, long revision) {
    completedPosition = new CompletedPosition(board, history, revision);
  }

  public LifecycleBinding lifecycle() {
    return lifecycle;
  }

  public ParticipantBinding blackBinding() {
    return blackBinding;
  }

  public ParticipantBinding whiteBinding() {
    return whiteBinding;
  }

  public boolean paused() {
    return paused;
  }

  public boolean genmovePauseSettled() {
    return genmovePauseSettled;
  }

  public EngineGameSide pendingGenmoveSide() {
    return pendingGenmoveSide;
  }

  public void attach(
      LifecycleBinding lifecycle,
      ParticipantBinding blackBinding,
      ParticipantBinding whiteBinding) {
    this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    this.blackBinding = Objects.requireNonNull(blackBinding, "blackBinding");
    this.whiteBinding = Objects.requireNonNull(whiteBinding, "whiteBinding");
  }

  public void setPaused(boolean paused) {
    this.paused = paused;
    genmovePauseSettled = pendingGenmoveSide != null;
  }

  public void recordPendingGenmoveSide(EngineGameSide side) {
    this.pendingGenmoveSide = Objects.requireNonNull(side, "side");
    this.genmovePauseSettled = true;
  }

  public EngineGameSide takePendingGenmoveSide() {
    EngineGameSide side = pendingGenmoveSide;
    pendingGenmoveSide = null;
    genmovePauseSettled = false;
    return side;
  }

  public boolean claimComplete() {
    return completed.compareAndSet(false, true);
  }

  public boolean alreadyCompleted() {
    return completed.get();
  }
}
