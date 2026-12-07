package featurecat.lizzie.gui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * Unix FIFO result files for the contribution probe. This lives apart from {@link
 * ContributeStartupDesktopTest} because CI requires that whole class on every host, and a skipped
 * case inside a required class fails the run.
 */
@DisabledOnOs(OS.WINDOWS)
public class ContributeFifoResultDesktopTest {
  @Test
  void fifoResultsLeaveWorkersAvailableForFollowingGames() throws Exception {
    ContributeStartupDesktopTest.probe("fifo-results-ssh");
    ContributeStartupDesktopTest.probe("fifo-results-local");
  }
}
