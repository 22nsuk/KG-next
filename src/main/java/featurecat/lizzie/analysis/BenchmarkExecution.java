package featurecat.lizzie.analysis;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.KataGoEngineLocation;
import featurecat.lizzie.util.KataGoRuntimeHelper;
import featurecat.lizzie.util.Utils;
import featurecat.lizzie.util.katago.CudaInt8Support;
import featurecat.lizzie.util.katago.CudaKernelOptions;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One slot-owned local KataGo benchmark. No GTP streams or readiness participate in this lifetime.
 */
public final class BenchmarkExecution {
  public enum State {
    STARTING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED
  }

  public record Snapshot(State state, Integer exitCode, String detail, String outputTail) {}

  private static final int TAIL_CHARS = 16_384;
  /** How much of one output line an INT8 run keeps to look for its failure line. */
  private static final int WATCHED_LINE_CHARS = 4_096;
  private static final AtomicLong SEQUENCE = new AtomicLong();
  private final Leelaz owner;
  private final long invocationId = SEQUENCE.incrementAndGet();
  private final boolean main;
  private final List<String> tokens;
  private final String engineCommand;
  private final EngineCommandVisibility visibility;
  private final CompletableFuture<Snapshot> completion = new CompletableFuture<>();
  private final CountDownLatch reaped = new CountDownLatch(1);
  private final StringBuilder tail = new StringBuilder();
  private final Object lock = new Object();
  private State state = State.STARTING;
  private Snapshot terminal;
  private Process process;
  private boolean cancelled;
  private String failureDetail;
  /** The kernel choice of a bundled run; INT8 failure lines are watched when it injected INT8. */
  private CudaKernelOptions.Choice kernelChoice;

  private Path engineExecutable;
  private String cudaInt8FailureLine;

  /**
   * @param visibility whether the user hid {@code engineCommand}, as the owner decided when it
   *     decoded the saved command; the failure detail is composed by it
   */
  BenchmarkExecution(
      Leelaz owner,
      boolean main,
      String engineCommand,
      EngineCommandVisibility visibility) {
    this.owner = owner;
    this.main = main;
    this.engineCommand = engineCommand;
    this.visibility = visibility;
    this.tokens = List.copyOf(Utils.splitCommand(engineCommand));
  }

  public Snapshot snapshot() {
    synchronized (lock) {
      return terminal != null
          ? terminal
          : new Snapshot(state, null, failureDetail, tail.toString());
    }
  }

  public CompletableFuture<Snapshot> completion() {
    return completion;
  }

  /** Cancellation claims an unfinished invocation before terminating its exact process. */
  public void cancel() {
    Process running;
    synchronized (lock) {
      if (terminal != null || (process != null && !process.isAlive())) return;
      cancelled = true;
      running = process;
    }
    if (running != null) running.destroyForcibly();
  }

  private boolean isCancelled() {
    synchronized (lock) {
      return cancelled;
    }
  }

  long invocationId() {
    return invocationId;
  }

  /** Names the owner's number of the moment, or none once its catalog entry was removed. */
  String consolePrefix() {
    int slot = owner.currentEngineN();
    return "benchmark["
        + (main ? "main" : "secondary")
        + (slot < 0 ? "" : ":" + (slot + 1))
        + "#"
        + invocationId
        + "] ";
  }

  boolean main() {
    return main;
  }

  void startAfterReaping(BenchmarkExecution previous) {
    Process created = null;
    Thread stdout = null;
    Thread stderr = null;
    Integer exitCode = null;
    try {
      if (previous != null) previous.reap();
      synchronized (lock) {
        if (owner.benchmarkExecution() != this) cancelled = true;
        if (cancelled) return;
      }
      if (CommandLaunchHelper.classifyCommand(tokens)
          != CommandLaunchHelper.EngineCommandPurpose.BENCHMARK) {
        recordFailureDetail("Command is not a local KataGo benchmark");
        return;
      }
      CommandLaunchHelper.LaunchSpec launch = CommandLaunchHelper.prepare(tokens);
      List<String> argv = launch.getCommandParts();
      // Use the same installation for runtime checks, kernel options and the ONNX provider,
      // including when a bare command names a bundled engine on PATH.
      Path executable = KataGoEngineLocation.bootstrapExecutable(argv, launch.getWorkingDirectory());
      boolean bundled = Config.isBundledKataGoExecutable(executable);
      if (bundled) {
        // The bundled working directory can change what a relative PATH entry points to.
        argv.set(0, executable.toString());
        // The CUDA kernel switches apply here as to every bundled launch. One choice serves the
        // command and its CUDA compatibility probe, so both use the same kernel; INT8 is decided
        // after the runtime check and before the command gets its keys.
        CudaKernelOptions.Choice kernelChoice = CudaKernelOptions.Choice.current();
        KataGoRuntimeHelper.ensureBundledRuntimeReady(
            executable, argv, engineCommand, null, null, kernelChoice);
        kernelChoice =
            KataGoRuntimeHelper.resolveCudaKernelChoice(
                executable,
                argv,
                kernelChoice,
                KataGoRuntimeHelper.LaunchPurpose.BENCHMARK,
                this::isCancelled,
                process -> {});
        argv =
            kernelChoice.withLaunchOverrides(
                argv, executable, KataGoRuntimeHelper.LaunchPurpose.BENCHMARK);
        synchronized (lock) {
          this.kernelChoice = kernelChoice;
          engineExecutable = executable;
        }
      }
      synchronized (lock) {
        if (cancelled) return;
      }
      ProcessBuilder builder = new ProcessBuilder(argv);
      CommandLaunchHelper.configureProcessBuilder(builder, launch);
      if (bundled) KataGoRuntimeHelper.configureBundledProcessBuilder(builder, executable);
      builder.command(
          KataGoRuntimeHelper.withMissingOnnxOptions(
              argv, executable, builder.directory(), this::isCancelled));
      created = builder.start();
      synchronized (lock) {
        process = created;
        if (cancelled) created.destroyForcibly();
        else state = State.RUNNING;
      }
      // A CLI owns no protocol input. Closing stdin is EOF, never a synthetic GTP quit.
      created.getOutputStream().close();
      stdout = startReader(created.getInputStream(), "stdout");
      stderr = startReader(created.getErrorStream(), "stderr");
      exitCode = awaitExit(created);
    } catch (Throwable failure) {
      recordFailure(failure);
    } finally {
      if (created != null) {
        if (created.isAlive()) created.destroyForcibly();
        exitCode = awaitExit(created);
        joinReader(stdout);
        joinReader(stderr);
        closeStream(created.getInputStream());
        closeStream(created.getErrorStream());
        try {
          created.getOutputStream().close();
        } catch (IOException failure) {
          recordFailure(failure);
        }
      }
      settle(exitCode);
    }
  }

  /** Replacement cannot skip cleanup when the caller was interrupted. */
  void reap() {
    cancel();
    boolean interrupted = false;
    for (; ; ) {
      try {
        reaped.await();
        break;
      } catch (InterruptedException ignored) {
        interrupted = true;
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }

  private Thread startReader(InputStream stream, String streamName) {
    Thread thread =
        new Thread(() -> readStream(stream), "lizzie-benchmark-" + streamName + "-" + invocationId);
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  private void readStream(InputStream stream) {
    StringBuilder line = watchesCudaInt8Failure() ? new StringBuilder() : null;
    try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
      // Console events have independent UTF-8 byte and line limits. Keep each event below
      // those bounds rather than allowing a burst of CLI output to be truncated downstream.
      char[] buffer = new char[513];
      int count;
      while ((count = reader.read(buffer, 0, 512)) != -1) {
        if (Character.isHighSurrogate(buffer[count - 1])) {
          int next = reader.read();
          if (next != -1) buffer[count++] = (char) next;
        }
        int start = 0;
        for (int i = 0; i < count; i++) {
          if (buffer[i] == '\n' || buffer[i] == '\r') {
            if (buffer[i] == '\r' && i + 1 < count && buffer[i + 1] == '\n') i++;
            String output = new String(buffer, start, i + 1 - start);
            publishOutput(output);
            watchCudaInt8Output(line, output, true);
            start = i + 1;
          }
        }
        if (start < count) {
          String output = new String(buffer, start, count - start);
          publishOutput(output);
          watchCudaInt8Output(line, output, false);
        }
      }
      // The failure line can be the last thing the engine wrote, without a line end.
      watchCudaInt8Output(line, "", true);
    } catch (Throwable failure) {
      recordFailure(failure);
    }
  }

  private boolean watchesCudaInt8Failure() {
    synchronized (lock) {
      return kernelChoice != null
          && kernelChoice.int8() == CudaKernelOptions.Int8Decision.ACTIVE;
    }
  }

  /**
   * Collects the output of an INT8 run into lines, a bounded part of each, and keeps the first
   * INT8 failure line. {@code line} is null for a run without INT8.
   */
  private void watchCudaInt8Output(StringBuilder line, String output, boolean lineEnds) {
    if (line == null) return;
    int room = WATCHED_LINE_CHARS - line.length();
    if (room > 0) line.append(output, 0, Math.min(room, output.length()));
    if (!lineEnds) return;
    String text = line.toString().stripTrailing();
    line.setLength(0);
    if (CudaInt8Support.classifyFailureLine(text).isEmpty()) return;
    synchronized (lock) {
      if (cudaInt8FailureLine == null) cudaInt8FailureLine = text;
    }
  }

  /**
   * An INT8 run that failed with an INT8 failure line turns INT8 off, as the KataGo Auto Setup
   * measurement does, and returns the text that says so; null otherwise.
   */
  private String recordCudaInt8Failure(Integer exitCode) {
    CudaKernelOptions.Choice choice;
    Path executable;
    String failureLine;
    synchronized (lock) {
      if (terminal != null || cancelled || exitCode == null || exitCode == 0) return null;
      choice = kernelChoice;
      executable = engineExecutable;
      failureLine = cudaInt8FailureLine;
    }
    if (failureLine == null) return null;
    return KataGoRuntimeHelper.recordCudaInt8BenchmarkFailure(executable, failureLine, choice)
        .orElse(null);
  }

  private void publishOutput(String output) {
    synchronized (lock) {
      int excess = tail.length() + output.length() - TAIL_CHARS;
      if (excess > 0) tail.delete(0, Math.min(excess, tail.length()));
      tail.append(output);
    }
    if (Lizzie.gtpConsole != null) Lizzie.gtpConsole.addLine(consolePrefix() + output);
  }

  private void recordFailure(Throwable failure) {
    recordFailureDetail(failureText(failure));
  }

  /** {@code detail} is text this class composed; the first failure of an invocation is kept. */
  private void recordFailureDetail(String detail) {
    Process running;
    synchronized (lock) {
      if (!cancelled && failureDetail == null) failureDetail = detail;
      running = process;
    }
    // A failed reader cannot leave a writer blocked on its full pipe.
    if (running != null && running.isAlive()) running.destroyForcibly();
  }

  /**
   * An exception raised while preparing, starting or reading the benchmark. Its message can be the
   * command itself (the JDK's process-start failure names the program and its directory), so for
   * a hidden command it is composed by {@link EngineCommandVisibility#errorMessage}.
   */
  private String failureText(Throwable failure) {
    String message = failure.getLocalizedMessage();
    if (message == null || message.isBlank()) return failure.getClass().getName();
    return visibility.isHidden() ? visibility.errorMessage(failure) : message;
  }

  private int awaitExit(Process running) {
    boolean interrupted = false;
    try {
      for (; ; ) {
        try {
          return running.waitFor();
        } catch (InterruptedException failure) {
          interrupted = true;
          recordFailure(failure);
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  private void joinReader(Thread reader) {
    if (reader == null) return;
    boolean interrupted = false;
    for (; ; ) {
      try {
        reader.join();
        break;
      } catch (InterruptedException failure) {
        interrupted = true;
        recordFailure(failure);
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }

  private void closeStream(InputStream stream) {
    try {
      stream.close();
    } catch (IOException failure) {
      recordFailure(failure);
    }
  }

  private void settle(Integer exitCode) {
    String cudaInt8Notice = recordCudaInt8Failure(exitCode);
    if (cudaInt8Notice != null && Lizzie.gtpConsole != null) {
      Lizzie.gtpConsole.addLine(consolePrefix() + cudaInt8Notice + "\n");
    }
    Snapshot result;
    synchronized (lock) {
      if (terminal != null) return;
      state =
          cancelled
              ? State.CANCELLED
              : failureDetail != null || exitCode == null || exitCode != 0
                  ? State.FAILED
                  : State.SUCCEEDED;
      if (state == State.FAILED && failureDetail == null) failureDetail = "exit code " + exitCode;
      if (state == State.FAILED && cudaInt8Notice != null) {
        failureDetail += (failureDetail.endsWith(".") ? " " : ". ") + cudaInt8Notice;
      }
      result = new Snapshot(state, exitCode, failureDetail, tail.toString());
      terminal = result;
    }
    owner.onBenchmarkTerminal(this);
    reaped.countDown();
    completion.complete(result);
  }
}
