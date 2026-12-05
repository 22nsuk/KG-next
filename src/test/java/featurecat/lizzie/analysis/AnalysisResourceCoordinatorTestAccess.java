package featurecat.lizzie.analysis;

/**
 * Test-only access to registry state that must be observed without triggering dead-process pruning.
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

  /** Names what is still registered, so a baseline that is not empty says which test left it. */
  public static java.util.List<String> rawLocalComputeProcessDescriptions() {
    try {
      java.lang.reflect.Field field =
          AnalysisResourceCoordinator.class.getDeclaredField("ACTIVE_LOCAL_COMPUTE_PROCESSES");
      field.setAccessible(true);
      @SuppressWarnings("unchecked")
      java.util.Set<Process> processes = (java.util.Set<Process>) field.get(null);
      java.util.List<String> descriptions = new java.util.ArrayList<>();
      synchronized (processes) {
        for (Process process : processes) {
          boolean alive;
          try {
            alive = process.isAlive();
          } catch (RuntimeException invalidProcess) {
            alive = false;
          }
          descriptions.add(process.getClass().getName() + (alive ? " (alive)" : " (exited)"));
        }
      }
      return descriptions;
    } catch (ReflectiveOperationException unavailable) {
      return java.util.List.of("registry unreadable: " + unavailable);
    }
  }
}
