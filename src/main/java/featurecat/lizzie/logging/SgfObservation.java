package featurecat.lizzie.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SgfObservation {
  private static final Logger SGF = LoggerFactory.getLogger(LogCategories.SGF);

  private SgfObservation() {}

  public static void record(String operation, String outcome, String path, Throwable error) {
    record(operation, outcome, path, error, false);
  }

  /** Captured sources can protect paths and exception text while preserving the operation result. */
  public static void record(
      String operation, String outcome, String path, Throwable error, boolean protectDiagnostics) {
    if (!initialized()) {
      return;
    }
    String safeOperation = operation == null || operation.isEmpty() ? "unknown" : operation;
    String safeOutcome = outcome == null || outcome.isEmpty() ? "unknown" : outcome;
    String safePath = path == null ? "" : path;
    if (error != null) {
      if (!SGF.isWarnEnabled()) {
        return;
      }
      if (protectDiagnostics) {
        SGF.warn("sgf operation={} outcome={} errorType={}",
            safeOperation, safeOutcome, error.getClass().getSimpleName());
      } else {
        SGF.warn("sgf operation={} outcome={} path={}", safeOperation, safeOutcome, safePath, error);
      }
      return;
    }
    if (!SGF.isInfoEnabled()) {
      return;
    }
    if (protectDiagnostics) {
      SGF.info("sgf operation={} outcome={}", safeOperation, safeOutcome);
    } else {
      SGF.info("sgf operation={} outcome={} path={}", safeOperation, safeOutcome, safePath);
    }
  }

  private static boolean initialized() {
    return LoggingRuntime.current().filter(runtime -> !runtime.isShutdown()).isPresent();
  }
}
