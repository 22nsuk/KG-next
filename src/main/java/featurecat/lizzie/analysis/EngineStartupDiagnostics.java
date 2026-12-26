package featurecat.lizzie.analysis;

import featurecat.lizzie.analysis.remote.RemoteComputeConfig;
import featurecat.lizzie.logging.EngineObservation;
import featurecat.lizzie.logging.SharedCommand;
import featurecat.lizzie.util.EngineThreadPolicy;
import featurecat.lizzie.util.KataGoRuntimeHelper.NvidiaRuntimeStatus;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Captures one user-facing startup failure without taking ownership of the engine process. */
public final class EngineStartupDiagnostics implements AutoCloseable {
  /**
   * The one rule for which launches keep remote text out of shared diagnostics. Launch owners
   * pass the command and only what the command cannot show, so a new launch path cannot forget
   * the external SSH or WebSocket case.
   */
  public enum Transport {
    OTHER, SSH, CUSTOM_WEBSOCKET;

    /**
     * @param command the decoded saved command
     * @param ownerSsh SSH the command does not show, such as the owner's Java SSH session
     */
    public static Transport forLaunch(String command, boolean ownerSsh) {
      if (ownerSsh || EngineThreadPolicy.isExternalSshCommand(command)) return SSH;
      return RemoteComputeConfig.isCustomWebSocketEngineCommand(command) ? CUSTOM_WEBSOCKET : OTHER;
    }

    /** For a prepared argv, whose executable path may contain spaces the display command lost. */
    public static Transport forArgv(List<String> argv) {
      return EngineThreadPolicy.isExternalSshCommand(argv) ? SSH : OTHER;
    }

    public boolean isSsh() {
      return this == SSH;
    }

    public EngineCommandVisibility sharedVisibility(EngineCommandVisibility launchVisibility) {
      // A custom WebSocket can carry current rules read from a different, protected engine.
      return this == OTHER ? launchVisibility : EngineCommandVisibility.HIDDEN;
    }
  }

  public record Policy(
      int pendingFailures, long deadlineMillis, int tailLines, int tailBytes, int diagnosticBytes) {
    public Policy {
      if (pendingFailures < 1
          || deadlineMillis < 1
          || tailLines < 1
          || tailBytes < 32
          || diagnosticBytes < 4096) {
        throw new IllegalArgumentException("Invalid failure capture policy");
      }
    }

    public static Policy production() {
      return new Policy(32, 2000, 40, 16 * 1024, 256 * 1024);
    }
  }

  public record Finding(
      String outcome, String dll, String evidence, String detail, Instant checkedAt) {
    JSONObject json() {
      return new JSONObject()
          .put("outcome", outcome)
          .put("dll", nullable(dll))
          .put("evidence", evidence)
          .put("detail", detail)
          .put("checkedAt", checkedAt.toString());
    }
  }

  private static final EngineStartupDiagnostics DEFAULT =
      new EngineStartupDiagnostics(Policy.production(), EngineObservation::recordStartupDiagnostic);

  public static EngineStartupDiagnostics getDefault() {
    return DEFAULT;
  }

  private final Policy policy;
  private final Consumer<EngineStartupDiagnostic> publisher;
  private final LongSupplier nanoTime;
  private final ScheduledThreadPoolExecutor tails;
  private final Semaphore slots;
  private final Set<Attempt> pending = ConcurrentHashMap.newKeySet();

  public EngineStartupDiagnostics(Policy policy, Consumer<EngineStartupDiagnostic> publisher) {
    this(policy, publisher, System::nanoTime);
  }

  EngineStartupDiagnostics(
      Policy policy, Consumer<EngineStartupDiagnostic> publisher, LongSupplier nanoTime) {
    this.policy = policy;
    this.publisher = publisher;
    this.nanoTime = nanoTime;
    slots = new Semaphore(policy.pendingFailures());
    tails =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread thread = new Thread(r, "engine-failure-tail");
              thread.setDaemon(true);
              return thread;
            });
    tails.setRemoveOnCancelPolicy(true);
  }

  /**
   * The owner that decoded the command states whether its launch may appear in the record, and
   * its transport, independently of local process ownership. Neither has a default, because a
   * launch path that left one out would publish the command and its output. An argv that runs ssh
   * or plink is recorded as SSH whatever the owner stated.
   */
  public Attempt begin(
      String engineId,
      String purpose,
      List<String> command,
      boolean local,
      EngineCommandVisibility visibility,
      Transport transport) {
    Objects.requireNonNull(visibility, "visibility");
    Objects.requireNonNull(transport, "transport");
    Transport recorded = Transport.forArgv(command).isSsh() ? Transport.SSH : transport;
    return new Attempt(engineId, purpose, command, local, visibility, recorded);
  }

  public final class Attempt {
    private final String id = UUID.randomUUID().toString();
    private final boolean windows = System.getProperty("os.name", "").startsWith("Windows");

    /**
     * For a hidden command the record is composed field by field: the application's own values are
     * kept as they are, and nothing that came from the command or the engine's output is copied.
     */
    private final EngineCommandVisibility visibility;

    private final boolean ssh;
    private final Transport transport;
    private volatile boolean receivedProtectedInput;
    private final JSONObject launch = new JSONObject();
    private final JSONObject sources = new JSONObject();
    private final List<Finding> preflight = new ArrayList<>();
    private final Tail stdout = new Tail();
    private final Tail stderr = new Tail();
    private Process process;
    private boolean remoteStreamsAttached;
    private boolean ready;
    private boolean terminatedByOwner;
    private boolean stdoutEnded;
    private boolean stderrEnded;
    private boolean stdoutMerged;
    private boolean launchTruncated;
    private boolean finished;
    private boolean outputReadFailed;
    private Integer naturalExit;
    private String phase;
    private String originalError;
    private Instant failedAt;
    private boolean drainingOutput;
    private boolean closeReleased;
    private long deadlineNanos;
    private ScheduledFuture<?> tailTask;
    private EngineStartupDiagnostic published;

    private Attempt(
        String engineId,
        String purpose,
        List<String> command,
        boolean local,
        EngineCommandVisibility visibility,
        Transport transport) {
      this.visibility = visibility;
      this.transport = transport;
      this.ssh = transport == Transport.SSH;
      launch
          .put("engineId", limited(engineId, 128))
          .put("launchPurpose", limited(purpose, 128))
          .put("startedAt", Instant.now().toString())
          .put("environmentState", "not-formed")
          .put("local", local)
          .put("platform", windows ? "windows" : "non-windows");
      if (ssh) {
        launch.put("transport", "ssh");
      } else if (visibility.isHidden()) {
        launch
            .put("configuredCommand", EngineCommandVisibility.HIDDEN_VALUE)
            .put("commandHidden", true);
      } else {
        launch.put(
            "configuredCommand",
            launchText(
                EngineStartupDiagnostic.renderCommand(SharedCommand.of(command).arguments()),
                16384));
      }
    }

    public String id() {
      return id;
    }

    public synchronized String engineId() {
      return launch.getString("engineId");
    }

    public boolean isSsh() {
      return ssh;
    }

    /** Unnumbered errors and either pipe can echo a prior request until this process exits. */
    void protectSubsequentOutput() {
      receivedProtectedInput = true;
    }

    boolean protectsProtocolOutput() {
      return transport != Transport.OTHER || receivedProtectedInput;
    }

    /** How this attempt's protocol output and failures may be shared. */
    EngineCommandVisibility sharedVisibility() {
      return protectsProtocolOutput()
          ? EngineCommandVisibility.HIDDEN
          : EngineCommandVisibility.VISIBLE;
    }

    public synchronized EngineStartupDiagnostic snapshot() {
      return published;
    }

    /** A window with no failure snapshot still belongs to this exact startup attempt. */
    public synchronized EngineStartupDiagnostic snapshotOrFallback(
        EngineStartupDiagnostic fallback) {
      return published != null
          ? published
          : fallback.forAttempt(id, launch, policy.diagnosticBytes(), transport, protectsProtocolOutput());
    }

    /**
     * Capture the owner's final command; never reconstruct a failed launch from current settings.
     */
    public synchronized void capture(ProcessBuilder builder) {
      if (process != null || !"not-formed".equals(launch.getString("environmentState")))
        throw new IllegalStateException("Launch context already frozen");
      if (ssh) {
        launch.put("environmentState", "final");
        return;
      }
      Path cwd =
          builder.directory() == null
              ? Path.of("").toAbsolutePath()
              : builder.directory().toPath().toAbsolutePath();
      SharedCommand shared = SharedCommand.of(builder.command());
      List<String> command = shared.arguments();
      if (visibility.isHidden()) {
        // The final argv and its working directory are the hidden command after launch policy.
        launch
            .put("environmentState", "final")
            .put("executable", EngineCommandVisibility.HIDDEN_VALUE)
            .put("arguments", new JSONArray())
            .put("cwd", EngineCommandVisibility.HIDDEN_VALUE)
            .put("cwdSource", builder.directory() == null ? "inherited" : "explicit");
        return;
      }
      JSONArray arguments = new JSONArray();
      int remaining = 32768;
      for (String argument : command.subList(1, command.size())) {
        if (remaining <= 0) {
          launchTruncated = true;
          break;
        }
        String captured = launchText(argument, remaining);
        arguments.put(captured);
        remaining -= EngineStartupDiagnostic.bytes(captured) + 1;
      }
      launch
          .put("environmentState", "final")
          .put("executable", launchText(command.get(0), 16384))
          .put("arguments", arguments)
          .put("cwd", launchText(sharedDirectory(builder, cwd.normalize(), shared), 16384))
          .put("cwdSource", builder.directory() == null ? "inherited" : "explicit");
    }

    /** The launch can take its directory from any argument, so one only the account names is hidden. */
    private static String sharedDirectory(
        ProcessBuilder builder, Path directory, SharedCommand command) {
      String text = directory.toString();
      return builder.directory() == null
              || !command.holdsAccount()
              || command.arguments().stream().anyMatch(argument -> argument.contains(text))
          ? text
          : "<redacted>";
    }

    private String launchText(String value, int bytes) {
      String result = limited(value, bytes);
      launchTruncated |= value != null && !result.equals(value);
      return result;
    }

    /** Reuse the runtime check already performed by the startup owner. */
    public synchronized void runtimePreflight(NvidiaRuntimeStatus status) {
      if (failedAt != null || !"not-formed".equals(launch.getString("environmentState")))
        throw new IllegalStateException("Preflight observation must precede final environment");
      if (ssh) return;
      preflight.clear();
      // The checked scope and the ready detail name the directories searched next to the engine.
      sources.put(
          "runtime-preflight",
          state(
              status.readError ? "partial" : "completed",
              status.readError ? "read-error" : "",
              visibility.isHidden() ? EngineCommandVisibility.HIDDEN_VALUE : status.checkedScope));
      if (!status.applicable || status.ready) {
        preflight.add(
            new Finding(
                status.applicable ? "runtime-requirements-satisfied" : "runtime-not-applicable",
                null,
                "runtime-preflight",
                visibility.isHidden() ? EngineCommandVisibility.HIDDEN_VALUE : status.detailText,
                status.checkedAt));
      } else {
        // Each missing entry describes one of KG-next's own runtime requirement groups.
        for (String missing : status.missingDlls) {
          boolean manifest = missing.contains("manifest");
          String dll = !manifest && missing.matches("(?i)[a-z0-9_.-]+\\.dll") ? missing : null;
          preflight.add(
              new Finding(
                  manifest ? "runtime-manifest-mismatch" : "not-found-in-checked-search-scope",
                  dll,
                  "runtime-preflight",
                  missing,
                  status.checkedAt));
        }
      }
    }

    public synchronized void attachProcess(Process original) {
      if (remoteStreamsAttached && original != null)
        throw new IllegalStateException("Attempt already owns remote streams");
      if (process != null && process != original)
        throw new IllegalStateException("Attempt process replaced");
      process = original;
      if (original != null) {
        try {
          launch.put("pid", original.pid());
        } catch (UnsupportedOperationException ignored) {
        }
      }
    }

    public synchronized void attach(Process original, long readerIncarnation) {
      attachProcess(original);
      launch.put("readerIncarnation", readerIncarnation);
    }

    /** Marks live remote readers; a failure before connection has no output tail to await. */
    public synchronized void attachRemoteStreams(long readerIncarnation) {
      attachRemoteStreams();
      launch.put("readerIncarnation", readerIncarnation);
    }

    /** Owners without a numbered reader incarnation retain the existing attempt identity. */
    public synchronized void attachRemoteStreams() {
      if (process != null) throw new IllegalStateException("Attempt already owns a process");
      remoteStreamsAttached = true;
    }

    public synchronized void ready() {
      if (failedAt == null) ready = true;
      notifyAll();
    }

    public synchronized boolean collectingOutput() {
      // A ready SSH engine can still have local stderr in flight after its stdout closes.
      return !finished
          && (!ready || (ssh && drainingOutput && !stderrEnded))
          && !expireOutputIfDue();
    }

    /** Starts this launch's single output deadline, independently of startup failure publication. */
    synchronized void beginOutputDrain() {
      if (!drainingOutput) {
        deadlineNanos =
            nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(policy.deadlineMillis());
        drainingOutput = true;
      }
      if (!outputDeadlineReached()) observeExit();
    }

    synchronized boolean outputDeadlineReached() {
      return drainingOutput && nanoTime.getAsLong() - deadlineNanos >= 0;
    }

    /** Cleanup uses the owner's existing deadline for both startup and local runtime output. */
    synchronized void awaitOutputCompletion() throws InterruptedException {
      while (!closeReleased && drainingOutput && collectingOutput()) {
        long remaining = deadlineNanos - nanoTime.getAsLong();
        if (remaining > 0) TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
    }

    /**
     * The owner needs this launch closed now, so its close no longer waits, whether it has begun or
     * not. Unlike {@link #cancel()}, how the launch ended is still recorded.
     */
    synchronized void releaseClose() {
      closeReleased = true;
      notifyAll();
    }

    public void output(String stream, String line) {
      output(stream, line, null);
    }

    /** Returns whether this line arrived within the attempt's output window, even after readiness. */
    synchronized boolean output(String stream, String line, LocalEngineFailureOutput localOutput) {
      if (finished || expireOutputIfDue()) return false;
      if (localOutput != null) localOutput.output(stream, line);
      if (ready) return true;
      if ("merged".equals(stream)) stdoutMerged = true;
      Tail target = "stderr".equals(stream) ? stderr : stdout;
      if (transport != Transport.OTHER) {
        // Shared evidence records activity even when the remote stream may echo private input.
        if (line != null && target.lines.isEmpty()) target.add("observed");
      } else {
        target.add(receivedProtectedInput ? EngineCommandVisibility.HIDDEN.engineOutput(line) : line);
      }
      return true;
    }

    public synchronized void streamEnded(String stream, String error) {
      if (finished || expireOutputIfDue()) return;
      if ("stderr".equals(stream)) stderrEnded = true;
      else stdoutEnded = true;
      if (error != null) outputReadFailed = true;
      if (drainingOutput) observeExit();
      if (failedAt != null && tailComplete()) finishTail();
      notifyAll();
    }

    /** Observe before destroy: an owner-induced exit is not evidence of a Loader failure. */
    public synchronized void beforeTermination() {
      if (!outputDeadlineReached()) observeExit();
      if (naturalExit == null) terminatedByOwner = true;
      if (ready) finished = true;
    }

    /**
     * An exception that ended the startup. For a hidden command its text is reduced before it is
     * bounded, so a limit can never leave the beginning of a hidden value behind.
     */
    public EngineStartupDiagnostic fail(String stage, Throwable error) {
      return fail(stage, protectsProtocolOutput() ? "" : visibility.errorText(error));
    }

    /**
     * @param error text this application wrote; an exception goes through {@link #fail(String,
     *     Throwable)} and engine output through {@link #output(String, String)}
     */
    public synchronized EngineStartupDiagnostic fail(String stage, String error) {
      if (ready || finished || failedAt != null) return published;
      phase = ssh ? EngineStartupDiagnostic.sshPhase(stage) : limited(stage, 128);
      originalError = protectsProtocolOutput() ? "" : limited(error, 16384);
      failedAt = Instant.now();
      beginOutputDrain();
      if ((process == null && !remoteStreamsAttached) || tailComplete()) {
        finishTail();
      } else if (outputDeadlineReached()) {
        finish("timeout");
      } else if (!slots.tryAcquire()) {
        finish("queue-full");
      } else {
        pending.add(this);
        sources.put("process-tail", state("collecting", "", "Original process exit and output"));
        publish("collecting");
        try {
          tailTask = tails.scheduleAtFixedRate(this::checkTail, 0, 20, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closed) {
          finish("cancelled");
        }
      }
      return published;
    }

    private boolean tailComplete() {
      return (remoteStreamsAttached || naturalExit != null || terminatedByOwner)
          && stdoutEnded
          && stderrEnded;
    }

    private synchronized void checkTail() {
      if (finished || expireOutputIfDue()) return;
      observeExit();
      if (tailComplete()) finishTail();
    }

    private void finishTail() {
      finish(
          outputReadFailed
              ? "read-error"
              : terminatedByOwner && !remoteStreamsAttached && naturalExit == null
                  ? "exit-unavailable"
                  : "");
    }

    private boolean expireOutputIfDue() {
      if (!outputDeadlineReached()) return false;
      if (failedAt != null && !finished) finish("timeout");
      return true;
    }

    private void observeExit() {
      if (naturalExit != null || process == null || terminatedByOwner) return;
      try {
        naturalExit = process.exitValue();
      } catch (IllegalThreadStateException ignored) {
      }
    }

    public synchronized void cancel() {
      beforeTermination();
      if (failedAt != null && !finished) finish("cancelled");
      else if (failedAt == null) finished = true;
      notifyAll();
    }

    private void finish(String reason) {
      if (finished) return;
      finished = true;
      if (tailTask != null) tailTask.cancel(false);
      if (pending.remove(this)) slots.release();
      String collection = reason.isEmpty() ? "completed" : "partial";
      sources.put("process-tail", state(collection, reason, "Original process exit and output"));
      publish(collection);
      notifyAll();
    }

    private void publish(String collection) {
      Instant checked = Instant.now();
      List<Finding> evidence = new ArrayList<>(preflight);
      evidence.addAll(
          outputFindings(
              EngineOutputDiagnostic.parse(
                  stdoutMerged ? "merged" : "stdout", stdout.text(), checked)));
      evidence.addAll(
          outputFindings(EngineOutputDiagnostic.parse("stderr", stderr.text(), checked)));
      JSONArray findings = new JSONArray();
      int bytes = 2;
      boolean truncated = launchTruncated || stdout.truncated || stderr.truncated;
      boolean identified = false;
      for (Finding finding : evidence) {
        JSONObject value = finding.json();
        bytes += EngineStartupDiagnostic.bytes(value.toString()) + 1;
        if (bytes > policy.diagnosticBytes() / 2) {
          truncated = true;
          break;
        }
        findings.put(value);
        identified |= finding.dll() != null && !finding.dll().isBlank();
      }
      JSONObject value =
          new JSONObject()
              .put("attemptId", id)
              .put("engineId", launch.getString("engineId"))
              .put("launchPurpose", launch.getString("launchPurpose"))
              .put("phase", phase)
              .put("originalError", originalError)
              .put("failedAt", failedAt.toString())
              .put("checkedAt", checked.toString())
              .put("launch", launch)
              .put("exitCode", nullable(naturalExit))
              .put(
                  "exitHex",
                  naturalExit == null
                      ? JSONObject.NULL
                      : String.format(Locale.ROOT, "0x%08X", naturalExit))
              .put(
                  "statusName",
                  naturalExit == null
                      ? "unavailable"
                      : windows
                          ? EngineStartupDiagnostic.windowsStatus(naturalExit)
                          : "not-applicable")
              .put(
                  "errorDomain",
                  naturalExit == null ? "unavailable" : windows ? "NTSTATUS" : "process-exit")
              .put("exitObservation", naturalExit == null ? "unavailable" : "natural")
              .put("stdout", visibility.engineOutput(stdout.text()))
              .put("stdoutOrigin", stdoutMerged ? "merged" : "stdout")
              .put("stderr", visibility.engineOutput(stderr.text()))
              .put("stdoutTruncated", stdout.truncated)
              .put("stderrTruncated", stderr.truncated)
              .put("sources", sources)
              .put("findings", findings)
              .put("collectionState", collection)
              .put(
                  "outcome",
                  !finished
                      ? "collecting"
                      : identified ? "evidence-available" : "no-specific-dll-identified")
              .put("truncated", truncated);
      published = new EngineStartupDiagnostic(value, policy.diagnosticBytes(), ssh);
      if (publisher != null) {
        try {
          publisher.accept(published);
        } catch (RuntimeException ignored) {
        }
      }
    }

    /**
     * A finding's outcome and evidence are the parser's vocabulary. Its detail is an engine line,
     * and its library name is kept for a hidden command only as a runtime library KG-next requires.
     */
    private List<Finding> outputFindings(List<Finding> findings) {
      if (!visibility.isHidden()) return findings;
      List<Finding> shared = new ArrayList<>(findings.size());
      for (Finding finding : findings) {
        shared.add(
            new Finding(
                finding.outcome(),
                visibility.libraryName(finding.dll()),
                finding.evidence(),
                EngineCommandVisibility.HIDDEN_VALUE,
                finding.checkedAt()));
      }
      return shared;
    }
  }

  private final class Tail {
    final ArrayDeque<String> lines = new ArrayDeque<>();
    int bytes;
    boolean truncated;

    void add(String line) {
      if (line == null) return;
      String bounded = limited(line, policy.tailBytes() - 1);
      truncated |= !bounded.equals(line);
      int size = EngineStartupDiagnostic.bytes(bounded) + 1;
      while (!lines.isEmpty()
          && (lines.size() >= policy.tailLines() || bytes + size > policy.tailBytes())) {
        bytes -= EngineStartupDiagnostic.bytes(lines.removeFirst()) + 1;
        truncated = true;
      }
      lines.addLast(bounded);
      bytes += size;
    }

    String text() {
      return String.join("\n", lines);
    }
  }

  private static JSONObject state(String collection, String reason, String scope) {
    return new JSONObject()
        .put("collectionState", collection)
        .put("terminalReason", reason)
        .put("checkedScope", limited(scope, 2048));
  }

  private static Object nullable(Object value) {
    return value == null ? JSONObject.NULL : value;
  }

  private static String limited(String value, int bytes) {
    return EngineStartupDiagnostic.bounded(value, bytes);
  }

  @Override
  public void close() {
    tails.shutdownNow();
    for (Attempt attempt : pending) attempt.cancel();
  }
}
