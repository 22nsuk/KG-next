package featurecat.lizzie.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import ch.qos.logback.core.status.Status;
import ch.qos.logback.core.util.FileSize;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;

public final class LoggingRuntime {
  private static final long AWAIT_IDLE_SECONDS = 10;
  public static final String STDERR_PREFIX = "LizzieYzy logging: ";
  private static final Object LOCK = new Object();
  private static LoggingRuntime instance;

  private final Path workDirectory;
  private final Path logsDirectory;
  private final LoggingLimits limits;
  private final String applicationLogSessionId;
  private final LoggerContext context;
  private final PersistenceSanitizer sanitizer;
  private final Map<LogStream, LogRecordAuthenticator> recordAuthenticators =
      new EnumMap<>(LogStream.class);
  private final Map<LogStream, StreamState> streams = new EnumMap<>(LogStream.class);
  private final Map<LogStream, BoundedAsyncAppender> appenders = new EnumMap<>(LogStream.class);
  private final List<SanitizingEncoder> encoders = new ArrayList<>();
  private final Set<String> issuedEngineIds = ConcurrentHashMap.newKeySet();
  private final AtomicLong engineSequence = new AtomicLong();
  private final AtomicLong commandSequence = new AtomicLong();
  private final AtomicLong requestSequence = new AtomicLong();
  private final AtomicBoolean persistenceEnabled = new AtomicBoolean();
  private final Set<String> stderrNotices = ConcurrentHashMap.newKeySet();
  private final PrintStream stderr;
  private StandardErrorCapture standardErrorCapture;
  private volatile LoggingSettings settings = LoggingSettings.defaults();
  private volatile String traceSessionId;
  private volatile Instant fullTraceStartedAt;
  private LogArchiveBoundary traceArchiveBoundary = LogArchiveBoundary.empty();
  private volatile Set<TraceScope> activeTraceScopes = EnumSet.noneOf(TraceScope.class);
  private volatile boolean shutdown;

  private LoggingRuntime(
      Path workDirectory, LoggingLimits limits, LoggerContext context, PrintStream stderr) {
    this.workDirectory = workDirectory;
    this.logsDirectory = workDirectory.resolve("logs");
    this.limits = limits;
    this.context = context;
    this.stderr = stderr;
    this.applicationLogSessionId = UUID.randomUUID().toString();
    this.sanitizer = new PersistenceSanitizer();
    for (LogStream stream : LogStream.values()) {
      streams.put(stream, new StreamState(stream));
    }
  }

  public static LoggingRuntime initialize(WorkDirectoryResolution resolution) {
    return initialize(resolution, LoggingLimits.production());
  }

  public static LoggingRuntime initialize(
      WorkDirectoryResolution resolution, LoggingLimits limits) {
    ILoggerFactory factory;
    try {
      factory = LoggerFactory.getILoggerFactory();
    } catch (RuntimeException e) {
      return degrade(resolution, limits, e.getClass().getSimpleName() + ": " + e.getMessage());
    }
    return initialize(resolution, limits, factory);
  }

  static LoggingRuntime initialize(
      WorkDirectoryResolution resolution, LoggingLimits limits, ILoggerFactory factory) {
    Objects.requireNonNull(resolution, "resolution");
    Objects.requireNonNull(limits, "limits");
    synchronized (LOCK) {
      if (instance != null && !instance.shutdown) {
        return instance;
      }
      try {
        if (!(factory instanceof LoggerContext)) {
          String name = factory == null ? "null" : factory.getClass().getName();
          return degrade(resolution, limits, "provider unavailable: " + name);
        }
        LoggingRuntime runtime =
            new LoggingRuntime(resolution.directory(), limits, (LoggerContext) factory, System.err);
        runtime.bootstrap(resolution);
        instance = runtime;
        return runtime;
      } catch (RuntimeException e) {
        return degrade(resolution, limits, e.getClass().getSimpleName() + ": " + e.getMessage());
      }
    }
  }

  private static LoggingRuntime degrade(
      WorkDirectoryResolution resolution, LoggingLimits limits, String reason) {
    synchronized (LOCK) {
      if (instance != null && !instance.shutdown) {
        return instance;
      }
      LoggingRuntime runtime = new LoggingRuntime(resolution.directory(), limits, null, System.err);
      runtime.persistenceEnabled.set(false);
      runtime.notice("bootstrap", reason);
      instance = runtime;
      return runtime;
    }
  }

  public static Optional<LoggingRuntime> current() {
    synchronized (LOCK) {
      return Optional.ofNullable(instance);
    }
  }

  public static void resetForTests() {
    synchronized (LOCK) {
      if (instance != null) {
        instance.shutdown();
        instance = null;
      }
      LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
      context.reset();
      if (!context.isStarted()) {
        context.start();
      }
    }
  }

  public synchronized void captureStandardError() {
    if (shutdown || standardErrorCapture != null || context == null) {
      return;
    }
    BoundedAsyncAppender appender = appenders.get(LogStream.APP);
    if (appender != null) {
      standardErrorCapture =
          StandardErrorCapture.install(
              context.getLogger(StandardErrorCapture.LOGGER_NAME), appender);
    }
  }

  public String applicationLogSessionId() {
    return applicationLogSessionId;
  }

  LogRecordAuthenticator recordAuthenticator(LogStream stream) {
    return recordAuthenticators.get(stream);
  }

  public Path logsDirectory() {
    return logsDirectory;
  }

  public Path workDirectory() {
    return workDirectory;
  }

  public LoggingSettings settings() {
    return settings;
  }

  public String currentTraceSessionId() {
    return traceSessionId;
  }

  public boolean fullTraceActive() {
    return traceSessionId != null;
  }

  public Instant fullTraceStartedAt() {
    return fullTraceStartedAt;
  }

  public Set<TraceScope> activeTraceScopes() {
    return activeTraceScopes.isEmpty()
        ? EnumSet.noneOf(TraceScope.class)
        : EnumSet.copyOf(activeTraceScopes);
  }

  public synchronized TraceSessionSnapshot traceSessionSnapshot() {
    return new TraceSessionSnapshot(
        traceSessionId, activeTraceScopes, fullTraceStartedAt, Instant.now(), traceArchiveBoundary);
  }

  public record TraceSessionSnapshot(
      String sessionId,
      Set<TraceScope> scopes,
      Instant startedAt,
      Instant capturedAt,
      LogArchiveBoundary archiveBoundary) {
    public TraceSessionSnapshot {
      scopes =
          scopes == null || scopes.isEmpty()
              ? Set.of()
              : Collections.unmodifiableSet(EnumSet.copyOf(scopes));
      capturedAt = capturedAt == null ? Instant.now() : capturedAt;
    }

    public boolean active() {
      return sessionId != null;
    }
  }

  boolean isShutdown() {
    return shutdown;
  }

  public String newEngineIdentity() {
    String identity;
    do {
      identity =
          "eng-"
              + Long.toUnsignedString(engineSequence.incrementAndGet(), 16)
              + "-"
              + Long.toUnsignedString(ThreadLocalRandom.current().nextLong(), 16);
    } while (!issuedEngineIds.add(identity));
    return identity;
  }

  public String newCommandIdentity() {
    return "cmd-" + Long.toUnsignedString(commandSequence.incrementAndGet(), 16);
  }

  public String newRequestIdentity() {
    return "req-" + Long.toUnsignedString(requestSequence.incrementAndGet(), 16);
  }

  public void applySettings(LoggingSettings newSettings) {
    applySettings(newSettings, null);
  }

  public void applySettings(LoggingSettings newSettings, LoggingSettingsPersister persister) {
    Objects.requireNonNull(newSettings, "newSettings");
    LoggingSettings previous = settings;
    synchronized (this) {
      try {
        applyPlan(newSettings);
        if (persister != null) {
          persister.save(newSettings);
        }
      } catch (RuntimeException | IOException e) {
        applyPlan(previous);
        if (e instanceof RuntimeException) {
          throw (RuntimeException) e;
        }
        throw new IllegalStateException("Failed to persist logging settings", e);
      }
    }
  }

  public void startFullTrace() {
    startFullTrace(settings.preferredTraceScopes());
  }

  public synchronized void startFullTrace(Set<TraceScope> scopes) {
    if (shutdown || context == null) {
      return;
    }
    Set<TraceScope> selected =
        scopes == null || scopes.isEmpty()
            ? EnumSet.noneOf(TraceScope.class)
            : EnumSet.copyOf(scopes);
    if (traceSessionId != null) {
      stopFullTrace();
    }
    traceArchiveBoundary = LogArchiveBoundary.capture(logsDirectory);
    traceSessionId = "trace-" + UUID.randomUUID();
    fullTraceStartedAt = Instant.now();
    activeTraceScopes = selected;
    CorrelationContext.installTraceSession(traceSessionId);
    for (TraceScope scope : selected) {
      startTraceStream(scope);
      org.slf4j.LoggerFactory.getLogger(scope.loggerName())
          .info("Full Trace session started session={} scope={}", traceSessionId, scope.wireName());
    }
  }

  public synchronized void stopFullTrace() {
    String session = traceSessionId;
    if (session == null) {
      return;
    }
    for (TraceScope scope : activeTraceScopes) {
      org.slf4j.LoggerFactory.getLogger(scope.loggerName())
          .info("Full Trace session stopped session={} scope={}", session, scope.wireName());
    }
    awaitIdle(50);
    for (TraceScope scope : activeTraceScopes) {
      stopTraceStream(scope);
    }
    activeTraceScopes = EnumSet.noneOf(TraceScope.class);
    traceSessionId = null;
    fullTraceStartedAt = null;
    CorrelationContext.clearTraceSession();
  }

  public LoggingStatus status() {
    List<LoggingStatus.StreamStatus> snapshot = new ArrayList<>();
    for (StreamState state : streams.values()) {
      snapshot.add(state.snapshot());
    }
    return new LoggingStatus(persistenceEnabled.get(), snapshot);
  }

  public ShutdownReport shutdown() {
    synchronized (this) {
      if (shutdown) {
        return new ShutdownReport(Map.of());
      }
      if (standardErrorCapture != null) {
        standardErrorCapture.retire();
      }
      shutdown = true;
      if (context == null) {
        return new ShutdownReport(Map.of());
      }
      long deadline = System.nanoTime() + LoggingLimits.SHUTDOWN_BUDGET_NANOS;
      List<BoundedAsyncAppender> activeAppenders = new ArrayList<>(appenders.values());
      for (BoundedAsyncAppender appender : activeAppenders) {
        appender.stopAccepting();
      }

      long drainDeadline = deadline - TimeUnit.MILLISECONDS.toNanos(600);
      for (BoundedAsyncAppender appender : activeAppenders) {
        appender.awaitWorkerUntil(drainDeadline);
      }
      for (BoundedAsyncAppender appender : activeAppenders) {
        appender.interruptWorker();
      }
      long workerDeadline = deadline - TimeUnit.MILLISECONDS.toNanos(500);
      for (BoundedAsyncAppender appender : activeAppenders) {
        appender.awaitWorkerUntil(workerDeadline);
      }

      List<Runnable> nestedStops = new ArrayList<>();
      for (BoundedAsyncAppender appender : activeAppenders) {
        nestedStops.add(appender::stopNested);
      }
      Deadline.runAll(deadline - TimeUnit.MILLISECONDS.toNanos(100), nestedStops);
      for (BoundedAsyncAppender appender : activeAppenders) {
        appender.finishShutdown();
      }

      Map<LogStream, Long> unwritten = new EnumMap<>(LogStream.class);
      for (BoundedAsyncAppender appender : activeAppenders) {
        unwritten.put(appender.stream(), appender.unwrittenCount());
      }
      long remaining = 0;
      for (Long count : unwritten.values()) {
        remaining += count;
      }
      List<Runnable> finalActions = new ArrayList<>();
      finalActions.add(context::stop);
      if (remaining > 0) {
        String message = "unwritten events=" + remaining;
        finalActions.add(() -> notice("shutdown", message));
      }
      Deadline.runAll(deadline, finalActions);
      CorrelationContext.clearAsync();
      return new ShutdownReport(unwritten);
    }
  }

  void recordDrop(LogStream stream) {
    StreamState state = streams.get(stream);
    if (state != null) {
      state.recordDrop();
    }
    notice(stream.name() + ":queue", "queue saturation");
  }

  void recordFailure(LogStream stream, String reason) {
    StreamState state = streams.get(stream);
    if (state != null) {
      synchronized (state) {
        state.recordFailure(reason);
        if (stream == LogStream.APP) {
          persistenceEnabled.set(false);
        }
      }
    }
    notice(stream.name() + ":failure", reason);
  }

  void recordSuccess(LogStream stream, long incidentGeneration) {
    StreamState state = streams.get(stream);
    if (state != null) {
      synchronized (state) {
        boolean recovered = state.recordSuccess(incidentGeneration);
        if (stream == LogStream.APP && recovered) {
          persistenceEnabled.set(true);
        }
      }
    }
  }

  long incidentGeneration(LogStream stream) {
    StreamState state = streams.get(stream);
    return state == null ? 0L : state.incidentGeneration();
  }

  long failureGeneration(LogStream stream) {
    StreamState state = streams.get(stream);
    return state == null ? 0L : state.failureGeneration();
  }

  void failWritesForTests(LogStream stream, boolean fail) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setFailWrites(fail);
    }
  }

  void pauseNestedStopForTests(LogStream stream, long millis) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setNestedStopPauseMillis(millis);
    }
  }

  boolean isNestedStartedForTests(LogStream stream) {
    BoundedAsyncAppender appender = appenders.get(stream);
    return appender != null && appender.isNestedStartedForTests();
  }

  boolean isWorkerAliveForTests(LogStream stream) {
    BoundedAsyncAppender appender = appenders.get(stream);
    return appender != null && appender.isWorkerAliveForTests();
  }

  void replaceSanitizerForTests(PersistenceSanitizer sanitizer) {
    for (SanitizingEncoder encoder : encoders) {
      encoder.setSanitizer(sanitizer);
    }
  }

  void blockPersistenceForTests(LogStream stream, CountDownLatch gate) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setGate(gate);
    }
  }

  void delayNestedAppendForTests(LogStream stream, long millis) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setNestedAppendDelayMillis(millis);
    }
  }

  void pauseHandoffForTests(LogStream stream, CountDownLatch entered, CountDownLatch hold) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setHandoffForTests(entered, hold);
    }
  }

  void pauseBeforeAcceptForTests(LogStream stream, CountDownLatch entered, CountDownLatch hold) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setBeforeAcceptHoldForTests(entered, hold);
    }
  }

  void pauseAfterAcceptForTests(LogStream stream, CountDownLatch entered, CountDownLatch hold) {
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender != null) {
      appender.setAfterAcceptHoldForTests(entered, hold);
    }
  }

  int completionBookkeepingSizeForTests(LogStream stream) {
    BoundedAsyncAppender appender = appenders.get(stream);
    return appender == null ? 0 : appender.completionBookkeepingSize();
  }

  int queuedCountForTests(LogStream stream) {
    BoundedAsyncAppender appender = appenders.get(stream);
    return appender == null ? 0 : appender.queuedCount();
  }

  long inFlightCountForTests(LogStream stream) {
    BoundedAsyncAppender appender = appenders.get(stream);
    return appender == null ? 0L : appender.inFlightCount();
  }

  long droppedCountForTests(LogStream stream) {
    BoundedAsyncAppender appender = appenders.get(stream);
    return appender == null ? 0L : appender.droppedCount();
  }

  @FunctionalInterface
  interface LogFileCapture<T> {
    T capture() throws IOException;
  }

  <T> T captureLogFiles(
      Path activeFile,
      LogFileCapture<T> capture,
      java.util.function.BooleanSupplier cancelled,
      long archiveWaitNanos)
      throws IOException {
    BoundedAsyncAppender owner;
    synchronized (this) {
      owner = appenders.values().stream()
          .filter(appender -> activeFile.equals(appender.activeFile())).findFirst().orElse(null);
    }
    // Helpers own their own writers; only host log files can share this runtime's rollover gate.
    return owner == null
        ? capture.capture()
        : owner.captureLogFiles(capture, cancelled, archiveWaitNanos);
  }

  void awaitAppAndCrashPersistence() {
    long deadline = System.nanoTime() + LoggingLimits.SHUTDOWN_BUDGET_NANOS;
    BoundedAsyncAppender app = appenders.get(LogStream.APP);
    BoundedAsyncAppender crash = appenders.get(LogStream.CRASH);
    long appMark = app == null ? 0L : app.submittedCount();
    long crashMark = crash == null ? 0L : crash.submittedCount();
    boolean appDone = app == null || app.awaitSubmitted(appMark, deadline);
    boolean crashDone = crash == null || crash.awaitSubmitted(crashMark, deadline);
    if (appDone && crashDone) {
      return;
    }
    long unwritten = 0L;
    if (app != null) {
      unwritten += Math.max(0L, app.submittedCount() - app.completedCount());
    }
    if (crash != null) {
      unwritten += Math.max(0L, crash.submittedCount() - crash.completedCount());
    }
    notice("crash", "unwritten events=" + unwritten);
  }

  /**
   * Waits up to {@value #AWAIT_IDLE_SECONDS} seconds for previously submitted events to complete,
   * then checks for a quiet queue. A fixed spin alone can return before a slow writer finishes.
   */
  void awaitIdle() {
    if (awaitIdle(AWAIT_IDLE_SECONDS, TimeUnit.SECONDS)) {
      awaitIdle(40);
    }
  }

  void awaitIdle(int spins) {
    for (int i = 0; i < spins; i++) {
      boolean idle = true;
      for (BoundedAsyncAppender appender : appenders.values()) {
        if (appender != null && appender.outstandingCount() > 0) {
          idle = false;
          break;
        }
      }
      if (idle) {
        try {
          Thread.sleep(20);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** Waits for previously submitted events in one stream without waiting on other streams. */
  boolean awaitWritten(LogStream stream, long timeout, TimeUnit unit) {
    Objects.requireNonNull(unit, "unit");
    BoundedAsyncAppender appender = appenders.get(stream);
    if (appender == null) {
      return true;
    }
    long deadline = System.nanoTime() + unit.toNanos(Math.max(0L, timeout));
    return appender.awaitSubmitted(appender.submittedCount(), deadline);
  }

  boolean awaitIdle(long timeout, TimeUnit unit) {
    Objects.requireNonNull(unit, "unit");
    long deadline = System.nanoTime() + unit.toNanos(Math.max(0L, timeout));
    List<BoundedAsyncAppender> activeAppenders = new ArrayList<>(appenders.values());
    long[] submitted = new long[activeAppenders.size()];
    for (int i = 0; i < activeAppenders.size(); i++) {
      submitted[i] = activeAppenders.get(i).submittedCount();
    }
    for (int i = 0; i < activeAppenders.size(); i++) {
      if (!activeAppenders.get(i).awaitSubmitted(submitted[i], deadline)) {
        return false;
      }
    }
    return true;
  }

  /** How far each stream's queue had been filled; see {@link #awaitWritten(Map, long, BooleanSupplier)}. */
  Map<LogStream, Long> submittedMarks() {
    Map<LogStream, Long> marks = new EnumMap<>(LogStream.class);
    for (BoundedAsyncAppender appender : new ArrayList<>(appenders.values())) {
      marks.put(appender.stream(), appender.submittedCount());
    }
    return marks;
  }

  /**
   * The latest time stamped on a record the writers have accepted, or null before the first.
   * Read after {@link #submittedMarks()}, it is no earlier than any record those marks count.
   */
  Instant latestAcceptedRecordTime() {
    long latest = Long.MIN_VALUE;
    for (BoundedAsyncAppender appender : new ArrayList<>(appenders.values())) {
      latest = Math.max(latest, appender.latestAcceptedTimeStamp());
    }
    return latest == Long.MIN_VALUE ? null : Instant.ofEpochMilli(latest);
  }

  /**
   * Waits until the writers have reached {@code marks}, the deadline passes or the caller cancels.
   * Returns, by stream, how many of those records were still unwritten.
   */
  Map<LogStream, Long> awaitWritten(
      Map<LogStream, Long> marks, long deadlineNanos, BooleanSupplier cancelled) {
    Map<LogStream, Long> unwritten = new EnumMap<>(LogStream.class);
    for (Map.Entry<LogStream, Long> entry : marks.entrySet()) {
      BoundedAsyncAppender appender = appenders.get(entry.getKey());
      if (appender == null) {
        continue;
      }
      long mark = entry.getValue();
      // Short slices keep a cancelled export from sitting out the whole budget. The caller is
      // asked only while there is something to wait for.
      while (true) {
        long remaining = deadlineNanos - System.nanoTime();
        long slice = Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50));
        if (appender.awaitSubmitted(mark, System.nanoTime() + slice)
            || remaining <= 0
            || cancelled.getAsBoolean()) {
          break;
        }
      }
      long pending = mark - appender.completedCount();
      if (pending > 0) {
        unwritten.put(entry.getKey(), pending);
      }
    }
    return unwritten;
  }

  private void bootstrap(WorkDirectoryResolution resolution) {
    try {
      context.reset();
      context
          .getStatusManager()
          .add(
              status -> {
                if (status.getLevel() >= Status.ERROR) {
                  recordFailure(streamOf(status), safeStatusMessage(status));
                }
              });
      Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
      root.setLevel(Level.WARN);
      root.setAdditive(true);
      // SSHD formats session identities and remote messages even at WARN. The SSH adapter
      // reports shareable outcomes through lizzie.remote; library warnings and errors reach the
      // shared log only as their level, logger and exception class names.
      Logger sshd = context.getLogger(SshLibraryEventAppender.LIBRARY_LOGGER);
      sshd.setAdditive(false);
      SshLibraryEventAppender sshdEvents =
          new SshLibraryEventAppender(context.getLogger(LogCategories.REMOTE));
      sshdEvents.setContext(context);
      sshdEvents.setName("SSH-LIBRARY");
      sshdEvents.start();
      sshd.addAppender(sshdEvents);
      configureProjectLoggers();
      CorrelationContext.installAppSession(applicationLogSessionId);
      Files.createDirectories(logsDirectory.resolve("archive"));
      recordAuthenticators.put(LogStream.APP, new LogRecordAuthenticator());
      recordAuthenticators.put(LogStream.CRASH, new LogRecordAuthenticator());
      startFileStream(LogStream.APP, "app.log", true);
      startFileStream(LogStream.CRASH, "crash.log", true);
      attachCrashLogger();
      applyPlan(LoggingSettings.defaults());
      org.slf4j.Logger app = LoggerFactory.getLogger(LogCategories.APP);
      app.info(
          "application log session started id={} workDir={}",
          applicationLogSessionId,
          workDirectory);
      for (WorkDirectoryDiagnostic diagnostic : resolution.diagnostics()) {
        app.info("work-directory {}: {}", diagnostic.code(), diagnostic.message());
      }
    } catch (RuntimeException | IOException e) {
      persistenceEnabled.set(false);
      notice("bootstrap", e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  private void configureProjectLoggers() {
    for (String name :
        List.of(
            LogCategories.APP,
            LogCategories.CONFIG,
            LogCategories.ENGINE,
            LogCategories.GTP,
            LogCategories.READBOARD,
            LogCategories.NETWORK,
            LogCategories.REMOTE,
            LogCategories.SGF,
            LogCategories.UI,
            LogCategories.CRASH,
            LogCategories.DIAGNOSTICS)) {
      Logger logger = context.getLogger(name);
      logger.setLevel(Level.INFO);
      logger.setAdditive(true);
    }
    for (TraceScope scope : TraceScope.values()) {
      Logger logger = context.getLogger(scope.loggerName());
      logger.setLevel(Level.OFF);
      logger.setAdditive(false);
    }
  }

  private void applyPlan(LoggingSettings newSettings) {
    this.settings = newSettings;
    if (context == null) {
      return;
    }
    for (DiagnosticModule module : DiagnosticModule.values()) {
      Level level =
          newSettings.diagnosticsEnabled() && newSettings.diagnosticModules().contains(module)
              ? Level.DEBUG
              : Level.INFO;
      context.getLogger(module.loggerName()).setLevel(level);
      if (module == DiagnosticModule.NETWORK_REMOTE) {
        context.getLogger(LogCategories.REMOTE).setLevel(level);
      }
    }
  }

  private void attachCrashLogger() {
    Logger crash = context.getLogger(LogCategories.CRASH);
    BoundedAsyncAppender crashAppender = appenders.get(LogStream.CRASH);
    if (crashAppender != null) {
      crash.addAppender(crashAppender);
      crash.setAdditive(true);
    }
  }

  private void startFileStream(LogStream stream, String fileName, boolean dropInfoFirst) {
    try {
      ArchiveJobContext archiveJobs = new ArchiveJobContext(context);
      RollingFileAppender<ILoggingEvent> file = rollingAppender(stream, fileName, archiveJobs);
      boolean fileStarted = file.isStarted();
      BoundedAsyncAppender async =
          new BoundedAsyncAppender(stream, limits.queueCapacity(stream), dropInfoFirst);
      async.setName(stream.name());
      async.setContext(context);
      async.setNested(file);
      async.setArchiveJobs(archiveJobs);
      async.setRuntime(this);
      async.setActiveFile(logsDirectory.resolve(fileName));
      async.start();
      appenders.put(stream, async);
      if (stream == LogStream.APP) {
        context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(async);
        persistenceEnabled.set(fileStarted);
      }
      if (!fileStarted) {
        recordFailure(stream, "file appender failed to start");
      }
    } catch (RuntimeException e) {
      if (stream == LogStream.APP) {
        persistenceEnabled.set(false);
      }
      recordFailure(stream, e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  private void startTraceStream(TraceScope scope) {
    if (!appenders.containsKey(scope.stream())) {
      startFileStream(scope.stream(), scope.fileName(), false);
    }
    Logger logger = context.getLogger(scope.loggerName());
    BoundedAsyncAppender appender = appenders.get(scope.stream());
    if (appender != null) {
      if (!logger.isAttached(appender)) {
        logger.addAppender(appender);
      }
      logger.setLevel(Level.INFO);
      logger.setAdditive(false);
    }
  }

  private void stopTraceStream(TraceScope scope) {
    Logger logger = context.getLogger(scope.loggerName());
    logger.setLevel(Level.OFF);
    BoundedAsyncAppender appender = appenders.get(scope.stream());
    if (appender != null) {
      logger.detachAppender(appender);
    }
  }

  private RollingFileAppender<ILoggingEvent> rollingAppender(
      LogStream stream, String fileName, ArchiveJobContext archiveJobs) {
    Path active = logsDirectory.resolve(fileName);
    Path archive = logsDirectory.resolve("archive");
    RollingFileAppender<ILoggingEvent> file = new RollingFileAppender<>();
    file.setName(stream.name() + "-file");
    file.setContext(context);
    file.setFile(active.toString());
    file.setAppend(true);
    file.setImmediateFlush(true);
    SanitizingEncoder encoder = new SanitizingEncoder();
    encoder.setContext(context);
    encoder.setSanitizer(sanitizer);
    encoder.setLogStream(stream);
    encoder.setWriterSession(applicationLogSessionId);
    encoder.setRecordAuthenticator(recordAuthenticator(stream));
    encoder.start();
    encoders.add(encoder);
    file.setEncoder(encoder);
    SizeAndTimeBasedRollingPolicy<ILoggingEvent> policy = new SizeAndTimeBasedRollingPolicy<>();
    policy.setContext(archiveJobs);
    policy.setParent(file);
    String stem =
        fileName.endsWith(".log") ? fileName.substring(0, fileName.length() - 4) : fileName;
    policy.setFileNamePattern(archive.resolve(stem + ".%d{yyyy-MM-dd}.%i.log.gz").toString());
    policy.setMaxHistory(limits.retentionDays());
    policy.setTotalSizeCap(new FileSize(limits.totalSizeCapBytes()));
    policy.setMaxFileSize(new FileSize(limits.activeFileSizeBytes()));
    policy.start();
    file.setRollingPolicy(policy);
    file.start();
    return file;
  }

  private void notice(String key, String message) {
    if (!stderrNotices.add(key)) {
      return;
    }
    stderr.println(STDERR_PREFIX + key + " " + message);
  }

  private LogStream streamOf(Status status) {
    Object origin = status.getOrigin();
    if (origin instanceof SanitizingEncoder encoder && encoder.logStream() != null) {
      return encoder.logStream();
    }
    String name = "";
    if (origin instanceof ch.qos.logback.core.Appender<?> appender) {
      name = appender.getName() == null ? "" : appender.getName();
    }
    LogStream fromName = streamFromToken(name);
    if (fromName != LogStream.APP) {
      return fromName;
    }
    String text =
        (status.getMessage() == null ? "" : status.getMessage()) + " " + String.valueOf(origin);
    return streamFromToken(text);
  }

  private static LogStream streamFromToken(String text) {
    if (text == null) {
      return LogStream.APP;
    }
    if (text.contains("engine-trace.log") || text.startsWith(LogStream.ENGINE_TRACE.name())) {
      return LogStream.ENGINE_TRACE;
    }
    if (text.contains("readboard-trace.log") || text.startsWith(LogStream.READBOARD_TRACE.name())) {
      return LogStream.READBOARD_TRACE;
    }
    if (text.contains("network-trace.log") || text.startsWith(LogStream.NETWORK_TRACE.name())) {
      return LogStream.NETWORK_TRACE;
    }
    if (text.contains("crash.log") || text.startsWith(LogStream.CRASH.name())) {
      return LogStream.CRASH;
    }
    return LogStream.APP;
  }

  private static String safeStatusMessage(Status status) {
    String message = status.getMessage();
    return message == null || message.isEmpty() ? "file failure" : message;
  }

  private static final class StreamState {
    private final LogStream stream;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong incidents = new AtomicLong();
    private volatile String reason;
    private volatile Instant firstOccurrence;
    private volatile Instant lastOccurrence;
    private volatile boolean recovered;

    private StreamState(LogStream stream) {
      this.stream = stream;
    }

    private synchronized void recordDrop() {
      dropped.incrementAndGet();
      incidents.incrementAndGet();
      Instant now = Instant.now();
      if (firstOccurrence == null) {
        firstOccurrence = now;
      }
      if (reason == null) {
        reason = "queue saturation";
      }
      lastOccurrence = now;
      recovered = false;
    }

    private synchronized void recordFailure(String failureReason) {
      failures.incrementAndGet();
      incidents.incrementAndGet();
      Instant now = Instant.now();
      if (firstOccurrence == null) {
        firstOccurrence = now;
      }
      lastOccurrence = now;
      reason = failureReason;
      recovered = false;
    }

    private long failureGeneration() {
      return failures.get();
    }

    private long incidentGeneration() {
      return incidents.get();
    }

    private synchronized boolean recordSuccess(long incidentGeneration) {
      // A write admitted before the latest drop/failure does not prove that the stream recovered.
      if (incidentGeneration == incidents.get() && (reason != null || dropped.get() > 0)) {
        recovered = true;
      }
      return recovered;
    }

    private synchronized LoggingStatus.StreamStatus snapshot() {
      return new LoggingStatus.StreamStatus(
          stream, reason, firstOccurrence, lastOccurrence, dropped.get(), recovered);
    }
  }
}
