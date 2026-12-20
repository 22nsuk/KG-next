package featurecat.lizzie.util;

/** Ownership rules for short helper children whose result a caller waits for. */
public final class ChildProcesses {
  private ChildProcesses() {}

  /**
   * Forcibly ends a helper child that its caller has given up on, then waits for that exact process
   * to exit. Application exit waits for an engine startup, not for the children it ran, so a helper
   * on that path must not return while its child still runs. An interrupt does not shorten the wait
   * and is restored afterwards.
   */
  public static void terminateAndAwaitExit(Process process) {
    if (process == null) return;
    if (process.isAlive()) process.destroyForcibly();
    boolean interrupted = false;
    while (true) {
      try {
        process.waitFor();
        break;
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }
}
