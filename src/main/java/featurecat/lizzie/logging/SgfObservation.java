package featurecat.lizzie.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SgfObservation {
  private static final Logger SGF = LoggerFactory.getLogger(LogCategories.SGF);

  private SgfObservation() {}

  /** A save reports one outcome. Its original exception stays with the caller for local use. */
  public static void recordSave(Throwable failure) {
    record("save", failure == null ? "ok" : "failed", null, failure);
  }

  public static void record(String operation, String outcome, String path, Throwable error) {
    if (!initialized()) {
      return;
    }
    String safeOperation = operation == null || operation.isEmpty() ? "unknown" : operation;
    String safeOutcome = outcome == null || outcome.isEmpty() ? "unknown" : outcome;
    // A filename can retain remote player/model names long after its engine or board is gone.
    // Filesystem exceptions (including their causes and suppressed errors) can repeat that path.
    boolean fileOperation = "open".equals(operation) || "save".equals(operation)
        || (path != null && !("export".equals(operation) && "clipboard".equals(path)));
    String safePath = path == null ? "" : path;
    if (error != null) {
      if (!SGF.isWarnEnabled()) {
        return;
      }
      if (fileOperation) {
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
    if (fileOperation) {
      SGF.info("sgf operation={} outcome={}", safeOperation, safeOutcome);
    } else {
      SGF.info("sgf operation={} outcome={} path={}", safeOperation, safeOutcome, safePath);
    }
  }

  private static boolean initialized() {
    return LoggingRuntime.current().filter(runtime -> !runtime.isShutdown()).isPresent();
  }
}
