package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.Robot;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.json.JSONObject;

/** Owned, bounded JVM execution shared by the two production-window probes. */
final class DesktopProbeProcess {
  private static final int MAX_FAILURE_LENGTH = 300;
  private static final int MAX_LINE_LENGTH = 1000;
  private static final String THROWN = "(?:[\\w$]+\\.)+[\\w$]*(?:Exception|Error)\\b";
  private static final Pattern THROWN_LINE =
      Pattern.compile("(?:Exception in thread \".*?\" |(Caused by: ))?(" + THROWN + ".*)");
  private static final Pattern FAILURE_LINE =
      Pattern.compile(
          "(?:failure(?:\\.class|\\.message)?|error)=|(?:failed: )?" + THROWN);
  // What can be left of a reason that names exceptions without saying what went wrong.
  private static final Pattern NAMES =
      Pattern.compile(
          "failure(?:\\.class|\\.message)?=|error=|failed: |\\bnull\\b|[:;\\s]|" + THROWN);
  private static final String PLAIN = "<(?:true|false|null|-?\\d+(?:\\.\\d+)?)>";
  // JUnit puts the compared values last. A value can be any text, such as what another program
  // left on the clipboard, so only values that cannot be such text are shown.
  private static final Pattern COMPARED_VALUES =
      Pattern.compile(
          "(?s)expected(?: line #|: (?!(?:(?:not )?" + PLAIN + "(?: but was: " + PLAIN + ")?"
              + "|(?<=exception type thrown, expected: )<[\\w.$]+> but was: <[\\w.$]+>)\\z)).*");
  // A path can hold spaces, so nothing after its start is known to be outside it.
  private static final Pattern PATH_AND_REST =
      Pattern.compile("(?<![\\w.])(?:[A-Za-z]:)?[\\\\/]\\S.*");

  private DesktopProbeProcess() {}

  static void requireDisplay() {
    boolean headless = GraphicsEnvironment.isHeadless();
    if (Boolean.getBoolean("lizzie.desktop.required") && headless) {
      throw new AssertionError(
          "Desktop lane requires java.awt.headless=false and an operational display");
    }
    assumeFalse(headless);
    if (GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices().length == 0) {
      throw new AssertionError("Desktop lane has no operational display");
    }
  }

  static Path run(Class<?> entry, String name, List<String> vmArgs, List<String> args)
      throws Exception {
    return run(entry, name, vmArgs, args, 90);
  }

  static Path run(
      Class<?> entry, String name, List<String> vmArgs, List<String> args, long timeoutSeconds)
      throws Exception {
    return run(entry, name, vmArgs, args, Map.of(), timeoutSeconds);
  }

  static Path runWithStartupTimeout(
      Class<?> entry,
      String name,
      List<String> vmArgs,
      List<String> args,
      long startupTimeoutSeconds,
      long timeoutSeconds)
      throws Exception {
    if (startupTimeoutSeconds <= 0 || timeoutSeconds <= 0) {
      throw new IllegalArgumentException("Startup and verification deadlines must be positive");
    }
    return run(
        entry, name, vmArgs, args, Map.of(), timeoutSeconds, null, null, startupTimeoutSeconds);
  }

  static Path run(
      Class<?> entry,
      String name,
      List<String> vmArgs,
      List<String> args,
      Map<String, String> environment,
      long timeoutSeconds)
      throws Exception {
    return run(entry, name, vmArgs, args, environment, timeoutSeconds, null, null);
  }
  static Path run(
      Class<?> entry,
      String name,
      List<String> vmArgs,
      List<String> args,
      Map<String, String> environment,
      long timeoutSeconds,
      Path workRoot,
      Path processDirectory)
      throws Exception {
    return run(
        entry, name, vmArgs, args, environment, timeoutSeconds, workRoot, processDirectory, 0);
  }

  private static Path run(
      Class<?> entry,
      String name,
      List<String> vmArgs,
      List<String> args,
      Map<String, String> environment,
      long timeoutSeconds,
      Path workRoot,
      Path processDirectory,
      long startupTimeoutSeconds)
      throws Exception {
    Path root =
        Path.of(System.getProperty("lizzie.desktop.evidence.dir", "target/desktop-smoke/probes"))
            .toAbsolutePath();
    Files.createDirectories(root);
    Path evidence = Files.createTempDirectory(root, name + "-");
    Path work =
        workRoot == null
            ? Files.createDirectory(evidence.resolve("work"))
            : Files.createTempDirectory(workRoot, name + "-work-");
    Path result = evidence.resolve("result.txt");
    Path lifecycle = evidence.resolve("lifecycle.txt");
    List<String> command = javaCommand(entry);
    command.addAll(1, vmArgs);
    command.addAll(args);
    command.add(work.toString());
    command.add(result.toString());
    phase(result, "launch");
    Files.writeString(
        lifecycle, "entry=" + entry.getName() + "\nwork=" + work + "\ncommand=" + command + "\n");
    Process child = null;
    Map<Long, ProcessHandle> owned = new LinkedHashMap<>();
    Set<Long> protectedPids = protectedProcessIds(ProcessHandle.current());
    Throwable failure = null;
    try {
      ProcessBuilder builder =
          new ProcessBuilder(command)
              .directory((processDirectory == null ? work : processDirectory).toFile())
              .redirectOutput(evidence.resolve("stdout.log").toFile())
              .redirectError(evidence.resolve("stderr.log").toFile());
      builder.environment().putAll(environment);
      child = builder.start();
      owned.put(child.pid(), child.toHandle());
      Files.writeString(
          lifecycle,
          "pid=" + child.pid() + "\nstarted=" + Instant.now() + "\n",
          StandardOpenOption.APPEND);
      boolean starting = startupTimeoutSeconds > 0;
      long deadline = System.nanoTime()
          + TimeUnit.SECONDS.toNanos(starting ? startupTimeoutSeconds : timeoutSeconds);
      while (child.isAlive() && System.nanoTime() < deadline) {
        // Only the first readiness signal changes the deadline; progress cannot extend it.
        if (starting && Files.isRegularFile(evidence.resolve("application-ready"))) {
          starting = false;
          deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        }
        rememberOwnedDescendants(child.toHandle(), owned, protectedPids);
        child.waitFor(100, TimeUnit.MILLISECONDS);
      }
      if (child.isAlive()) {
        phase(result, starting ? "startup-timeout" : "timeout");
        capture(child, evidence);
        throw new AssertionError("Desktop probe " + (starting ? "startup " : "") + "timed out: " + evidence);
      }
      Files.writeString(lifecycle, "exit=" + child.exitValue() + "\n", StandardOpenOption.APPEND);
      if (child.exitValue() != 0) {
        throw new AssertionError("Desktop probe exited " + child.exitValue() + ": " + evidence
            + "\n" + recordedFailure(result));
      }
      if (startupTimeoutSeconds > 0
          && !Files.isRegularFile(evidence.resolve("application-ready"))) {
        throw new AssertionError("Desktop probe omitted readiness signal: " + evidence);
      }
      if (!Files.isRegularFile(result)) {
        throw new AssertionError("Desktop probe omitted result: " + evidence);
      }
      phase(result, "passed");
      return result;
    } catch (Throwable error) {
      failure = error;
      throw error;
    } finally {
      // Redirecting both streams directly to files creates no parent output-reader threads.
      // Snapshot descendants while their parent is still alive, then terminate only owned handles.
      if (child != null) {
        rememberOwnedDescendants(child.toHandle(), owned, protectedPids);
      }
      List<ProcessHandle> handles = new ArrayList<>(owned.values());
      for (int index = handles.size() - 1; index >= 0; index--) {
        ProcessHandle handle = handles.get(index);
        if (handle.isAlive()) handle.destroyForcibly();
      }
      long cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      boolean interrupted = Thread.interrupted();
      while (handles.stream().anyMatch(ProcessHandle::isAlive)
          && System.nanoTime() < cleanupDeadline) {
        try {
          Thread.sleep(25);
        } catch (InterruptedException error) {
          interrupted = true;
        }
      }
      if (interrupted) Thread.currentThread().interrupt();
      List<Long> survivors =
          handles.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).toList();
      try {
        Files.writeString(
            lifecycle,
            "result="
                + (failure == null ? "success" : failure)
                + "\nowned="
                + owned.keySet()
                + "\nsurvivors="
                + survivors
                + "\nreaders=none\n",
            StandardOpenOption.APPEND);
        if (!survivors.isEmpty())
          throw new AssertionError("Owned probe processes survived cleanup: " + survivors);
      } catch (Throwable cleanupError) {
        if (failure != null) failure.addSuppressed(cleanupError);
        else throw cleanupError;
      }
    }
  }

  /**
   * What the child recorded about its failure and its last phase. Without this, the reason is only
   * in the evidence files, which a CI log does not show. A child that left no reason in its result,
   * or only the name of an exception, has still printed it.
   */
  private static String recordedFailure(Path result) {
    String failure = "";
    String missing = "failure=see result.txt and stderr.log";
    try {
      if (Files.isRegularFile(result)) failure = reasonIn(Files.readString(result));
    } catch (IOException | RuntimeException unreadable) {
      missing += " (unreadable: " + unreadable.getClass().getSimpleName() + ")";
    }
    if (namesOnly(failure)) {
      try {
        String printed = lastStackTraceIn(result.resolveSibling("stderr.log"));
        failure += (failure.isEmpty() || printed.isEmpty() ? "" : "; ") + printed;
      } catch (IOException unreadable) {
        missing += " (unreadable: " + unreadable.getClass().getSimpleName() + ")";
      }
    }
    if (failure.isEmpty()) failure = missing;
    String phase = "unknown";
    try {
      List<String> phases = Files.readAllLines(result.resolveSibling("phases.log"));
      if (!phases.isEmpty()) phase = phases.get(phases.size() - 1).split(" ", 2)[1];
    } catch (IOException | RuntimeException unreadable) {
      phase += " (unreadable: " + unreadable.getClass().getSimpleName() + ")";
    }
    if (failure.length() > MAX_FAILURE_LENGTH) {
      failure = failure.substring(0, MAX_FAILURE_LENGTH) + "...";
    }
    return "last phase=" + phase + "; " + failure;
  }

  /** The lines that state a failure. A JSON result states it in one of two fields. */
  private static String reasonIn(String recorded) {
    if (recorded.startsWith("{")) {
      JSONObject json = new JSONObject(recorded);
      recorded =
          Stream.of("error", "failure")
              .filter(json::has)
              .map(key -> key + "=" + json.get(key))
              .collect(Collectors.joining("\n"));
    }
    List<String> reasons = new ArrayList<>();
    for (String line : linesOf(recorded)) {
      if (!FAILURE_LINE.matcher(line).lookingAt()) continue;
      String shown = withoutValues(line);
      reasons.add(withoutPath(shown));
      if (!shown.equals(line)) break; // The next lines can belong to a hidden value.
    }
    return String.join("; ", reasons);
  }

  /**
   * The exception of the last stack trace and its innermost cause. A probe prints its failure just
   * before it exits.
   */
  private static String lastStackTraceIn(Path stderr) throws IOException {
    if (!Files.isRegularFile(stderr)) return "";
    String thrown = "";
    String last = "";
    String cause = "";
    // The application may write bytes that are not UTF-8, which must not hide the reason.
    for (String line : linesOf(new String(Files.readAllBytes(stderr), StandardCharsets.UTF_8))) {
      Matcher matcher = THROWN_LINE.matcher(line);
      if (matcher.lookingAt()) {
        String shown = withoutValues(matcher.group(2));
        boolean hidden = !shown.equals(matcher.group(2));
        if (matcher.group(1) != null) {
          if (thrown.isEmpty()) cause = shown;
        } else if (hidden) {
          last = shown;
          cause = "";
        } else {
          thrown = shown;
        }
        if (hidden) break; // The next lines can belong to the hidden value.
      } else if (line.startsWith("\tat ") && !thrown.isEmpty()) {
        last = thrown;
        thrown = "";
        cause = "";
      }
    }
    if (last.isEmpty()) return "";
    if (cause.isEmpty()) return "stderr=" + withoutPath(last);
    return "stderr=" + (namesOnly(last) ? "" : withoutPath(last) + "; cause=") + withoutPath(cause);
  }

  /** The patterns take too long, or too much of the stack, on a line of any length. */
  private static List<String> linesOf(String text) {
    return text.lines()
        .map(line -> line.substring(0, Math.min(line.length(), MAX_LINE_LENGTH)))
        .toList();
  }

  private static boolean namesOnly(String reason) {
    return NAMES.matcher(reason).replaceAll("").isEmpty();
  }

  private static String withoutValues(String line) {
    return COMPARED_VALUES.matcher(line).replaceFirst("<compared values hidden>");
  }

  private static String withoutPath(String line) {
    return PATH_AND_REST.matcher(line).replaceFirst("<path>");
  }

  /**
   * The text that the application copied, which {@code mark} tells apart. Another program can copy
   * something at any time. Reading that as JSON, or naming it in a message, would put it in the log.
   */
  static String copiedText(Clipboard clipboard, String mark) throws Exception {
    String copied = (String) clipboard.getData(DataFlavor.stringFlavor);
    if (!copied.contains(mark)) {
      throw new AssertionError("The clipboard does not hold what the application copied: " + mark);
    }
    return copied;
  }

  static Set<Long> protectedProcessIds(ProcessHandle current) {
    Set<Long> protectedPids = new HashSet<>();
    for (ProcessHandle ancestor = current;
        ancestor != null && protectedPids.add(ancestor.pid());
        ancestor = ancestor.parent().orElse(null)) {}
    return protectedPids;
  }

  static void rememberOwnedDescendants(
      ProcessHandle child, Map<Long, ProcessHandle> owned, Set<Long> protectedPids) {
    // On Windows, an exited parent's PID can still appear in other processes' ancestry.
    // Never discover ownership from that stale PID, or include this JVM and its ancestors.
    if (!child.isAlive()) return;
    Instant childStarted = child.info().startInstant().orElse(null);
    try (var descendants = child.descendants()) {
      descendants
          .filter(handle -> !protectedPids.contains(handle.pid()))
          .filter(
              handle -> {
                Instant started = handle.info().startInstant().orElse(null);
                return childStarted == null || started == null || !started.isBefore(childStarted);
              })
          // Keep the originally observed process identity if the OS recycles a descendant PID.
          .forEach(handle -> owned.putIfAbsent(handle.pid(), handle));
    }
  }

  static void phase(Path result, String phase) throws IOException {
    Files.writeString(
        result.resolveSibling("phases.log"),
        Instant.now() + " " + phase + "\n",
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND);
  }

  static void applicationReady(Path result) throws IOException {
    phase(result, "application-ready");
    Files.writeString(result.resolveSibling("application-ready"), "ready");
  }

  private static List<String> javaCommand(Class<?> entry) {
    String classPath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path", ""));
    String absoluteClassPath =
        String.join(
            File.pathSeparator,
            Pattern.compile(Pattern.quote(File.pathSeparator))
                .splitAsStream(classPath)
                .map(value -> Path.of(value).toAbsolutePath().toString())
                .toList());
    return new ArrayList<>(
        List.of(
            tool("java").toString(),
            "-Djava.awt.headless=false",
            "-cp",
            absoluteClassPath,
            entry.getName()));
  }

  private static Path tool(String name) {
    return Path.of(
        System.getProperty("java.home"),
        "bin",
        name + (System.getProperty("os.name", "").startsWith("Windows") ? ".exe" : ""));
  }

  private static void capture(Process child, Path evidence) {
    diagnostic(
        List.of(tool("jcmd").toString(), Long.toString(child.pid()), "Thread.print", "-l"),
        evidence.resolve("thread-stacks.log"));
    if (GraphicsEnvironment.isHeadless()) {
      // Headless lifecycle tests must not launch a desktop JVM or capture the user's screen.
      try {
        Files.writeString(evidence.resolve("screenshot.log"), "Not captured: headless parent JVM\n");
      } catch (IOException failure) {
        System.err.println("Unable to record headless diagnostic: " + failure);
      }
      return;
    }
    List<String> screenshot = javaCommand(DesktopProbeProcess.class);
    screenshot.add(evidence.resolve("timeout.png").toString());
    diagnostic(screenshot, evidence.resolve("screenshot.log"));
  }

  private static void diagnostic(List<String> command, Path output) {
    Process capture = null;
    try {
      capture =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(output.toFile())
              .start();
      if (!capture.waitFor(5, TimeUnit.SECONDS)) {
        Files.writeString(output, "\ndiagnostic timed out\n", StandardOpenOption.APPEND);
      } else {
        Files.writeString(
            output, "\ndiagnostic exit=" + capture.exitValue() + "\n", StandardOpenOption.APPEND);
      }
    } catch (Exception error) {
      try {
        Files.writeString(
            output,
            "\ndiagnostic unavailable/failed: " + error + "\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
      } catch (IOException ignored) {
        System.err.println("Unable to record diagnostic failure: " + error);
      }
    } finally {
      if (capture != null && capture.isAlive()) {
        capture.destroyForcibly();
        try {
          if (!capture.waitFor(2, TimeUnit.SECONDS))
            System.err.println("Diagnostic survived termination: " + capture.pid());
        } catch (InterruptedException error) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Rectangle screen =
        GraphicsEnvironment.getLocalGraphicsEnvironment()
            .getDefaultScreenDevice()
            .getDefaultConfiguration()
            .getBounds();
    if (!ImageIO.write(new Robot().createScreenCapture(screen), "png", Path.of(args[0]).toFile())) {
      throw new IOException("PNG writer unavailable");
    }
  }
}
