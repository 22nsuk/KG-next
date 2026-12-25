package featurecat.lizzie.analysis;

/**
 * Test-only access to the local-compute process registry. The two {@code raw} methods read it
 * without dropping exited entries; {@link #pruneExitedLocalComputeProcesses()} drops them.
 */
public final class AnalysisResourceCoordinatorTestAccess {
  private AnalysisResourceCoordinatorTestAccess() {}

  public static int rawLocalComputeProcessCount() {
    return AnalysisResourceCoordinator.rawLocalComputeProcessCountForTesting();
  }

  /**
   * Drops the entries whose process has already exited, as the production count does. A process
   * that ended without being reported stays listed until then, whichever test started it.
   */
  public static void pruneExitedLocalComputeProcesses() {
    AnalysisResourceCoordinator.activeLocalComputeProcessCount();
  }

  /**
   * One line per registered process: its class and whether it is still running. It does not say
   * which test started the process.
   */
  public static java.util.List<String> rawLocalComputeProcessDescriptions() {
    try {
      java.util.List<String> descriptions = new java.util.ArrayList<>();
      for (Process process : rawLocalComputeProcesses()) {
        descriptions.add(
            process.getClass().getName() + (isAlive(process) ? " (alive)" : " (exited)"));
      }
      return descriptions;
    } catch (ReflectiveOperationException unavailable) {
      return java.util.List.of("registry unreadable: " + unavailable);
    }
  }

  /** The registered processes that are still running. */
  static java.util.Set<Process> liveLocalComputeProcesses() {
    try {
      java.util.Set<Process> processes = rawLocalComputeProcesses();
      processes.removeIf(process -> !isAlive(process));
      return processes;
    } catch (ReflectiveOperationException unavailable) {
      throw new AssertionError(unavailable);
    }
  }

  private static java.util.Set<Process> rawLocalComputeProcesses()
      throws ReflectiveOperationException {
    java.lang.reflect.Field field =
        AnalysisResourceCoordinator.class.getDeclaredField("ACTIVE_LOCAL_COMPUTE_PROCESSES");
    field.setAccessible(true);
    @SuppressWarnings("unchecked")
    java.util.Set<Process> processes = (java.util.Set<Process>) field.get(null);
    synchronized (processes) {
      return new java.util.LinkedHashSet<>(processes);
    }
  }

  private static boolean isAlive(Process process) {
    try {
      return process.isAlive();
    } catch (RuntimeException invalidProcess) {
      return false;
    }
  }
}
