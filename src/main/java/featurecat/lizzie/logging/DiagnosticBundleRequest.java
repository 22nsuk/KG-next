package featurecat.lizzie.logging;

import featurecat.lizzie.analysis.EngineStartupDiagnostic;
import featurecat.lizzie.analysis.ReadBoardLoggingSnapshot;
import featurecat.lizzie.analysis.SyncDiagnosticsExportSnapshot;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.json.JSONObject;

public final class DiagnosticBundleRequest {
  private final LoggingRuntime runtime;
  private final Path logsDirectory;
  private final Path workDirectory;
  private final String applicationLogSessionId;
  private final LoggingRuntime.TraceSessionSnapshot traceSession;
  private final Map<LogStream, Long> submittedMarks;
  private final Instant hostRecordsUpTo;
  private final LoggingSettings settings;
  private final Set<TraceScope> rawScopes;
  private final boolean includeReadBoardTrace;
  private final boolean includeCapture;
  private final JSONObject config;
  private final SyncDiagnosticsExportSnapshot snapshot;
  private final ReadBoardLoggingSnapshot readBoardLogging;
  private final String appVersion;
  private final String readBoardVersion;
  private final EngineStartupDiagnostic startupFailure;

  public DiagnosticBundleRequest(
      LoggingRuntime runtime,
      Set<TraceScope> rawScopes,
      JSONObject config,
      SyncDiagnosticsExportSnapshot snapshot,
      String appVersion) {
    this(
        runtime,
        rawScopes,
        false,
        true,
        config,
        snapshot,
        ReadBoardLoggingSnapshot.detached(),
        appVersion,
        "unknown");
  }

  public DiagnosticBundleRequest(
      LoggingRuntime runtime,
      Set<TraceScope> rawScopes,
      boolean includeReadBoardTrace,
      boolean includeCapture,
      JSONObject config,
      SyncDiagnosticsExportSnapshot snapshot,
      ReadBoardLoggingSnapshot readBoardLogging,
      String appVersion,
      String readBoardVersion) {
    this(
        runtime,
        rawScopes,
        includeReadBoardTrace,
        includeCapture,
        config,
        snapshot,
        readBoardLogging,
        appVersion,
        readBoardVersion,
        null);
  }

  public DiagnosticBundleRequest(
      LoggingRuntime runtime,
      Set<TraceScope> rawScopes,
      boolean includeReadBoardTrace,
      boolean includeCapture,
      JSONObject config,
      SyncDiagnosticsExportSnapshot snapshot,
      ReadBoardLoggingSnapshot readBoardLogging,
      String appVersion,
      String readBoardVersion,
      EngineStartupDiagnostic startupFailure) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    synchronized (runtime) {
      this.traceSession = runtime.traceSessionSnapshot();
      this.settings = runtime.settings();
      this.applicationLogSessionId = runtime.applicationLogSessionId();
      this.logsDirectory = runtime.logsDirectory();
      this.workDirectory = runtime.workDirectory();
    }
    // Taken after the capture time, so every record the bundle may include is counted.
    this.submittedMarks = runtime.submittedMarks();
    // Read after the marks, so every record they count is stamped no later than this. A record
    // stamped before the clock stepped back can carry a later time than the capture time.
    Instant latestAccepted = runtime.latestAcceptedRecordTime();
    Instant capturedAt = traceSession.capturedAt();
    this.hostRecordsUpTo =
        latestAccepted != null && latestAccepted.isAfter(capturedAt) ? latestAccepted : capturedAt;
    this.rawScopes =
        rawScopes == null || rawScopes.isEmpty()
            ? EnumSet.noneOf(TraceScope.class)
            : EnumSet.copyOf(rawScopes);
    this.includeReadBoardTrace = includeReadBoardTrace;
    this.includeCapture = includeCapture;
    this.config = config == null ? new JSONObject() : new JSONObject(config.toString());
    this.snapshot = snapshot;
    this.readBoardLogging =
        readBoardLogging == null ? ReadBoardLoggingSnapshot.detached() : readBoardLogging;
    this.appVersion = appVersion == null ? "unknown" : appVersion;
    this.readBoardVersion = readBoardVersion == null ? "unknown" : readBoardVersion;
    this.startupFailure = startupFailure;
  }

  /** The writers' queue positions when this request was made. */
  Map<LogStream, Long> submittedMarks() {
    return submittedMarks;
  }

  /** The latest record time the host's own logs contribute: never before the capture time. */
  Instant hostRecordsUpTo() {
    return hostRecordsUpTo;
  }

  LoggingRuntime runtime() {
    return runtime;
  }

  public Path logsDirectory() {
    return logsDirectory;
  }

  public Path workDirectory() {
    return workDirectory;
  }

  public String applicationLogSessionId() {
    return applicationLogSessionId;
  }

  public LoggingRuntime.TraceSessionSnapshot traceSession() {
    return traceSession;
  }

  public LoggingSettings settings() {
    return settings;
  }

  public Set<TraceScope> rawScopes() {
    return Collections.unmodifiableSet(rawScopes);
  }

  public boolean includeReadBoardTrace() {
    return includeReadBoardTrace;
  }

  public boolean includeCapture() {
    return includeCapture;
  }

  public JSONObject config() {
    return new JSONObject(config.toString());
  }

  public SyncDiagnosticsExportSnapshot snapshot() {
    return snapshot;
  }

  public ReadBoardLoggingSnapshot readBoardLogging() {
    return readBoardLogging;
  }

  public String appVersion() {
    return appVersion;
  }

  public String readBoardVersion() {
    return readBoardVersion;
  }

  public EngineStartupDiagnostic startupFailure() {
    return startupFailure;
  }
}
