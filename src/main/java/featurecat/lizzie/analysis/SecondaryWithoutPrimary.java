package featurecat.lizzie.analysis;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.rules.Board;
import javax.swing.SwingUtilities;

/**
 * The secondary of a pair gets the board through the primary. While that one has ended, is starting
 * again or is missing, the secondary gets the board that is shown from here instead, whatever
 * changed it, and analyzes it if the analysis of the pair is on. Event thread only.
 */
public final class SecondaryWithoutPrimary {
  /** What the secondary was sent last while it was alone, or null. */
  private static Sent sent;

  /** The process that has yet to answer to that, or null. A new one does not wait for it. */
  private static Object restoring;

  private record Sent(EngineManager.BoardFrame frame, Object reader, boolean analysis) {
    boolean matches(Sent other) {
      return other != null
          && reader == other.reader
          && analysis == other.analysis
          && frame.matches(other.frame);
    }
  }

  private SecondaryWithoutPrimary() {}

  /**
   * To be called when the screen has changed. Does nothing while the primary runs. The board may
   * still be in the middle of its change.
   */
  public static void follow() {
    if (secondaryAlone() == null) sent = null;
    else SwingUtilities.invokeLater(SecondaryWithoutPrimary::sendTheBoard);
  }

  private static void sendTheBoard() {
    Leelaz secondary = secondaryAlone();
    if (secondary == null) {
      sent = null;
      return;
    }
    if (secondary.isHeldByAnEngineChange()) {
      // It brings the board, or followAgain comes, and this one may be lost until then.
      sent = null;
      return;
    }
    Board board = Lizzie.board;
    // These end with a refresh.
    if (board == null
        || board.isLoadingFile
        || (Lizzie.frame != null && Lizzie.frame.isTrialActive())) return;
    Object reader = secondary.engineIncarnationSnapshot();
    if (restoring != null && restoring == reader) return;
    Sent now;
    synchronized (board) {
      now = new Sent(EngineManager.BoardFrame.capture(board), reader, isAnalysisOn());
    }
    if (now.matches(sent)) return;
    sent = now;
    restoring = reader;
    board.resendMoveToSecondary(
        secondary, confirmed -> SwingUtilities.invokeLater(() -> settled(secondary, now, confirmed)));
  }

  /** The primary has ended or could not start, and either may have cost the secondary its board. */
  static void followAgain() {
    SwingUtilities.invokeLater(
        () -> {
          sent = null;
          sendTheBoard();
        });
  }

  /** One that did not take the board stays silent, until something changes. */
  private static void settled(Leelaz secondary, Sent board, boolean confirmed) {
    if (restoring == board.reader) restoring = null;
    if (confirmed && board.analysis && board == sent && secondaryAlone() == secondary
        && isAnalysisOn()) {
      secondary.ponder();
      // As with the copies of the commands of the primary: the switch is that of the primary.
      secondary.notPondering();
    }
    sendTheBoard();
  }

  /** The switch stays with the primary after it has ended. A game waits for the primary. */
  private static boolean isAnalysisOn() {
    Leelaz primary = Lizzie.leelaz;
    return primary != null
        && primary.isPondering()
        && (Lizzie.frame == null
            || (!Lizzie.frame.isPlayingAgainstLeelaz && !Lizzie.frame.isGameByAnalysis()));
  }

  /** The secondary, if it runs and there is no primary that it could follow. */
  private static Leelaz secondaryAlone() {
    Leelaz primary = Lizzie.leelaz;
    Leelaz secondary = Lizzie.leelaz2;
    if (secondary == null
        || secondary == primary
        || Lizzie.config == null
        || !Lizzie.config.isDoubleEngineMode()
        || !secondary.hasGtpCapability()
        || !secondary.isStarted()
        || !secondary.isLoaded()) return null;
    boolean led =
        primary != null && !EngineManager.isEmpty && primary.isStarted() && primary.isLoaded();
    // An engine game takes both engines. Asked last, as this takes a lock and the screen changes often.
    return led || EngineManager.hasActiveEngineGameTransaction() ? null : secondary;
  }
}
