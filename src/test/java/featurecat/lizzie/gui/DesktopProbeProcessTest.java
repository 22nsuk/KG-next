package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertLinesMatch;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises lifecycle failures with real JVMs, not production navigation acceptance. */
class DesktopProbeProcessTest {
  @Test
  @Timeout(30)
  void coldStartupDoesNotSpendTheVerificationBudget() throws Exception {
    long started = System.nanoTime();
    Path result = DesktopProbeProcess.runWithStartupTimeout(
        Fixture.class, "cold-startup", List.of(), List.of("slow-stages"), 5, 5);
    assertEquals("PASS", Files.readString(result));
    assertTrue(System.nanoTime() - started > TimeUnit.SECONDS.toNanos(5),
        "The fixture must exceed the old shared budget to exercise the regression");
    String phases = Files.readString(result.resolveSibling("phases.log"));
    assertTrue(phases.contains("application-ready"), phases);
    assertTrue(phases.contains("passed"), phases);
  }

  @ParameterizedTest
  @Timeout(30)
  @ValueSource(strings = {"startup-hang", "verification-hang"})
  void bothStagesRemainBoundedAndRepeatedReadinessCannotExtendThem(String mode) throws Exception {
    AssertionError hung = assertThrows(AssertionError.class,
        () -> DesktopProbeProcess.runWithStartupTimeout(
            Fixture.class, mode, List.of(), List.of(mode), 2, 2));
    assertTrue(hung.getMessage().contains("timed out"), hung.getMessage());
    assertEquals(mode.equals("startup-hang"), hung.getMessage().contains("startup timed out"));
    Path directory = Path.of(hung.getMessage().split(": ", 2)[1]);
    String lifecycle = Files.readString(directory.resolve("lifecycle.txt"));
    assertTrue(lifecycle.contains("survivors=[]"), lifecycle);
    long descendant = Long.parseLong(Files.readString(directory.resolve("work/descendant.pid")));
    assertFalse(ProcessHandle.of(descendant).map(ProcessHandle::isAlive).orElse(false));
    assertTrue(Files.isRegularFile(directory.resolve("thread-stacks.log")));
  }

  @Test
  void successfulExitCannotBypassStartupReadiness() throws Exception {
    AssertionError failed = assertThrows(AssertionError.class,
        () -> DesktopProbeProcess.runWithStartupTimeout(
            Fixture.class, "missing-ready", List.of(), List.of("missing-ready"), 5, 5));
    assertTrue(failed.getMessage().contains("omitted readiness signal"), failed.getMessage());
  }

  @Test
  void failedAndHungChildrenRetainIsolatedEvidenceAndCannotOutliveDeadline() throws Exception {
    long started = System.nanoTime();
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(
                    Fixture.class, "explicit-failure", List.of(), List.of("fail"), 5));
    assertTrue(failed.getMessage().contains("exited 7"), failed.getMessage());
    List<String> message = failed.getMessage().lines().toList();
    assertEquals("last phase=launch; failure=see result.txt and stderr.log", message.get(1));
    Path failedDirectory = Path.of(message.get(0).split(": ", 2)[1]);
    AssertionError hung =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(Fixture.class, "hung-edt", List.of(), List.of("hang"), 2));
    assertTrue(hung.getMessage().contains("timed out"), hung.getMessage());
    Path hungDirectory = Path.of(hung.getMessage().split(": ", 2)[1]);
    assertNotEquals(failedDirectory, hungDirectory);
    assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 30);
    for (Path directory : List.of(failedDirectory, hungDirectory)) {
      assertTrue(Files.readString(directory.resolve("stdout.log")).contains("fixture stdout"));
      assertTrue(Files.readString(directory.resolve("stderr.log")).contains("fixture stderr"));
      assertEquals("fixture config", Files.readString(directory.resolve("work/config.txt")));
      assertEquals(
          "fixture application log", Files.readString(directory.resolve("work/logs/app.log")));
      String lifecycle = Files.readString(directory.resolve("lifecycle.txt"));
      long pid =
          Long.parseLong(
              lifecycle
                  .lines()
                  .filter(line -> line.startsWith("pid="))
                  .findFirst()
                  .orElseThrow()
                  .substring(4));
      assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
      assertTrue(lifecycle.contains("survivors=[]"), lifecycle);
    }
    long descendant =
        Long.parseLong(Files.readString(hungDirectory.resolve("work/descendant.pid")));
    assertFalse(ProcessHandle.of(descendant).map(ProcessHandle::isAlive).orElse(false));
    assertTrue(Files.readString(hungDirectory.resolve("phases.log")).contains("timeout"));
    assertTrue(Files.isRegularFile(hungDirectory.resolve("thread-stacks.log")));
    assertTrue(Files.isRegularFile(hungDirectory.resolve("screenshot.log")));
    if (java.awt.GraphicsEnvironment.isHeadless()) {
      assertFalse(Files.exists(hungDirectory.resolve("timeout.png")));
      assertTrue(Files.readString(hungDirectory.resolve("screenshot.log")).contains("headless"));
    }
  }

  @Test
  void failedChildReportsItsReasonWithoutPathsOrLongText() {
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(
                    Fixture.class, "recorded-failure", List.of(), List.of("recorded-failure")));

    List<String> message = failed.getMessage().lines().toList();
    assertEquals(2, message.size());
    String expected =
        "last phase=dialog; failure=java.lang.AssertionError: Timed out waiting for focus/input;"
            + " file=<path>; failure.message=<path>; error=";
    assertTrue(message.get(1).startsWith(expected + "xxx"), message.get(1));
    assertTrue(message.get(1).endsWith("x..."), message.get(1));
    assertEquals("last phase=dialog; ".length() + 303, message.get(1).length());
  }

  @Test
  void failedChildReportsAReasonInSeparateLines() {
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(
                    Fixture.class, "separate-failure", List.of(), List.of("separate-failure")));

    assertEquals(
        "last phase=startup; failure.class=java.io.IOException; failure.message=No reply",
        failed.getMessage().lines().toList().get(1));
  }

  @ParameterizedTest
  @CsvSource({
    "json-failure, 'error=org.json.JSONException: No number at <path>'",
    "plain-failure, 'failed: java.lang.AssertionError: No dialog'",
    "printed-failure, 'stderr=java.lang.IllegalStateException: No window for <path>;"
        + " cause=java.io.IOException: No reply'",
    "thread-failure, 'stderr=java.lang.IllegalStateException: No window'",
    "cut-json-failure, 'stderr=java.lang.IllegalStateException: No window'",
    "json-wrapped-failure, 'error=java.lang.reflect.InvocationTargetException;"
        + " stderr=java.lang.IllegalStateException: No window'",
    "plain-wrapped-failure, 'failure=java.lang.AssertionError:"
        + " java.lang.reflect.InvocationTargetException; stderr=java.lang.IllegalStateException:"
        + " No window'",
    "separate-wrapped-failure, 'failure.class=java.lang.reflect.InvocationTargetException;"
        + " failure.message=null; stderr=java.lang.IllegalStateException: No window'",
    "printed-wrapped-failure, 'stderr=java.lang.IllegalStateException: No window'"
  })
  void failedChildReportsAReasonInTheFormItWasRecorded(String mode, String reason) {
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () -> DesktopProbeProcess.run(Fixture.class, mode, List.of(), List.of(mode)));

    assertEquals(
        "last phase=launch; " + reason, failed.getMessage().lines().skip(1).findFirst().get());
  }

  @ParameterizedTest
  @CsvSource({
    "json text, 'error=%s: the copy must stay ==> <compared values hidden>'",
    "plain text, 'failure=%s: the copy must stay ==> <compared values hidden>'",
    "separate text, 'failure.class=%s; failure.message=the copy must stay ==>"
        + " <compared values hidden>'",
    "printed text, 'stderr=%s: the copy must stay ==> <compared values hidden>'",
    "json-wrapped text, 'error=java.lang.reflect.InvocationTargetException; stderr=%s:"
        + " the copy must stay ==> <compared values hidden>'",
    "json same-text, 'error=%s: <compared values hidden>'",
    "json absent-text, 'error=%s: <compared values hidden>'",
    "json array, 'error=%s: array contents differ at index [0], <compared values hidden>'",
    "json lines, 'error=%s: <compared values hidden>'",
    "json number-text, 'error=%s: <compared values hidden>'",
    "json flag, 'error=%s: the copy must stay ==> expected: <true> but was: <false>'",
    "json number, 'error=%s: expected: <1> but was: <-2.5>'",
    "json absent, 'error=%s: expected: not <null>'",
    "json exception, 'error=%s: Unexpected exception type thrown, expected: <java.io.IOException>"
        + " but was: <java.lang.IllegalStateException>'"
  })
  void failedChildReportsAComparisonWithoutTheComparedText(String comparison, String reason) {
    String[] formAndKind = comparison.split(" ");
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(
                    Fixture.class,
                    "compared",
                    List.of(),
                    List.of("compared", formAndKind[0], formAndKind[1])));

    assertEquals(
        "last phase=launch; " + reason.formatted("org.opentest4j.AssertionFailedError"),
        failed.getMessage().lines().skip(1).collect(Collectors.joining("\n")));
  }

  @ParameterizedTest
  @CsvSource({"json, error=", "printed, stderr="})
  void failedChildReportsTheStartOfAVeryLongLine(String form, String source) {
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(
                    Fixture.class, "compared", List.of(), List.of("compared", form, "long-line")));

    String reason = failed.getMessage().lines().skip(1).findFirst().get();
    String expected = "last phase=launch; " + source + "org.opentest4j.AssertionFailedError: a.a.";
    assertTrue(reason.startsWith(expected), reason);
    assertEquals("last phase=launch; ".length() + 303, reason.length());
  }

  @Test
  void textThatTheApplicationDidNotCopyIsNotReadOrNamed() throws Exception {
    Clipboard clipboard = new Clipboard("memory");
    clipboard.setContents(new StringSelection("{\"attemptId\": \"a-1\"}"), null);
    assertEquals("{\"attemptId\": \"a-1\"}", DesktopProbeProcess.copiedText(clipboard, "a-1"));

    clipboard.setContents(new StringSelection("{\"attemptId\": copied}"), null);
    AssertionError failed =
        assertThrows(
            AssertionError.class, () -> DesktopProbeProcess.copiedText(clipboard, "a-1"));
    assertEquals(
        "The clipboard does not hold what the application copied: a-1", failed.getMessage());
  }

  @Test
  void failedChildReportsItsPhaseWhenItsReasonIsUnreadable() {
    AssertionError failed =
        assertThrows(
            AssertionError.class,
            () ->
                DesktopProbeProcess.run(
                    Fixture.class, "unreadable-failure", List.of(), List.of("unreadable-failure")));

    assertEquals(
        "last phase=dialog; failure=see result.txt and stderr.log"
            + " (unreadable: MalformedInputException)",
        failed.getMessage().lines().toList().get(1));
  }

  @Test
  void childEnvironmentIsExplicitAndIsolated() throws Exception {
    String key = "LIZZIE_DESKTOP_PROBE_ENV";
    Path result =
        DesktopProbeProcess.run(
            Fixture.class,
            "environment",
            List.of(),
            List.of("environment", key),
            Map.of(key, "controlled-value"),
            5);

    assertEquals("controlled-value", Files.readString(result));
  }

  @Test
  void boundedCommandInterruptionCleansOwnedProcessTree(@TempDir Path temporary) throws Exception {
    Path parentPid = temporary.resolve("parent.pid");
    Path childPid = temporary.resolve("child.pid");
    List<String> command =
        List.of(
            ProcessHandle.current().info().command().orElseThrow(),
            "-cp",
            System.getProperty("java.class.path"),
            Fixture.class.getName(),
            "tree-parent",
            parentPid.toString(),
            childPid.toString());
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread runner =
        new Thread(
            () -> {
              try {
                TensorRtRepairAcceptanceTest.runBounded(
                    command, temporary, Duration.ofMinutes(1));
              } catch (Throwable thrown) {
                failure.set(thrown);
              }
            },
            "bounded-command-regression");
    runner.start();
    awaitFile(parentPid);
    awaitFile(childPid);

    long parent = Long.parseLong(Files.readString(parentPid));
    long child = Long.parseLong(Files.readString(childPid));
    runner.interrupt();
    runner.join(TimeUnit.SECONDS.toMillis(10));

    assertFalse(runner.isAlive(), "interrupted runner did not finish cleanup");
    assertTrue(failure.get() instanceof InterruptedException, String.valueOf(failure.get()));
    assertFalse(ProcessHandle.of(parent).map(ProcessHandle::isAlive).orElse(false));
    assertFalse(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false));
    try (var files = Files.list(temporary)) {
      for (Path file : files.toList()) Files.delete(file);
    }
  }

  @Test
  void enableDeltaRejectsUnrelatedAndRetainedEntryChanges() {
    JSONObject before = configBeforeEnable();
    JSONObject after = new JSONObject(before.toString());
    JSONObject ui = after.getJSONObject("ui");
    ui.put("default-engine", 1);
    ui.put("katago-auto-setup-engine-path", "managed/katago.exe");
    JSONArray engines = after.getJSONObject("leelaz").getJSONArray("engine-settings-list");
    engines.getJSONObject(0).put("isDefault", false);
    JSONObject tensor = engines.getJSONObject(1);
    tensor
        .put("name", "KataGo TensorRT")
        .put("command", "managed/windows-x64-nvidia-tensorrt/katago.exe")
        .put("isDefault", true)
        .put("useJavaSSH", false)
        .put("useKeyGen", false)
        .put("ip", "")
        .put("port", "")
        .put("userName", "")
        .put("password", "")
        .put("keyGenPath", "");
    TensorRtRepairAcceptanceTest.validateEnableDelta(before, after);

    JSONObject unrelated = new JSONObject(after.toString());
    unrelated.getJSONObject("logging").put("level", "debug");
    assertThrows(
        AssertionError.class,
        () -> TensorRtRepairAcceptanceTest.validateEnableDelta(before, unrelated));

    JSONObject retained = new JSONObject(after.toString());
    retained
        .getJSONObject("leelaz")
        .getJSONArray("engine-settings-list")
        .getJSONObject(1)
        .put("maxVisits", 999);
    assertThrows(
        AssertionError.class,
        () -> TensorRtRepairAcceptanceTest.validateEnableDelta(before, retained));
  }

  private static JSONObject configBeforeEnable() {
    JSONObject direct =
        new JSONObject()
            .put("index", 0)
            .put("name", "DirectML controlled")
            .put("command", "directml/katago.exe")
            .put("isDefault", true)
            .put("maxVisits", 50);
    JSONObject tensor =
        new JSONObject()
            .put("index", 1)
            .put("name", "TensorRT managed missing")
            .put("command", "missing/windows-x64-nvidia-tensorrt/katago.exe")
            .put("isDefault", false)
            .put("useJavaSSH", true)
            .put("useKeyGen", true)
            .put("ip", "example")
            .put("port", "22")
            .put("userName", "user")
            .put("password", "secret")
            .put("keyGenPath", "key")
            .put("maxVisits", 100);
    return new JSONObject()
        .put("ui", new JSONObject().put("default-engine", 0).put("stable", "same"))
        .put(
            "leelaz",
            new JSONObject()
                .put("engine-settings-list", new JSONArray().put(direct).put(tensor)))
        .put("logging", new JSONObject().put("level", "info"));
  }

  private static void awaitFile(Path path) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!Files.isRegularFile(path) && System.nanoTime() < deadline) Thread.sleep(25);
    assertTrue(Files.isRegularFile(path), "timed out waiting for " + path);
  }

  public static final class Fixture {
    public static void main(String[] args) throws Exception {
      System.setProperty("java.awt.headless", "true");
      if ("tree-child".equals(args[0])) {
        publishPid(Path.of(args[1]));
        while (true) java.util.concurrent.locks.LockSupport.park();
      }
      if ("tree-parent".equals(args[0])) {
        publishPid(Path.of(args[1]));
        new ProcessBuilder(
                ProcessHandle.current().info().command().orElseThrow(),
                "-cp",
                System.getProperty("java.class.path"),
                Fixture.class.getName(),
                "tree-child",
                args[2])
            .inheritIO()
            .start();
        while (true) java.util.concurrent.locks.LockSupport.park();
      }
      if ("descendant".equals(args[0])) {
        while (true) java.util.concurrent.locks.LockSupport.park();
      }
      if ("environment".equals(args[0])) {
        Files.writeString(Path.of(args[3]), System.getenv(args[1]));
        return;
      }
      if ("compared".equals(args[0])) {
        try {
          compare(args[2]);
        } catch (Throwable failure) {
          fail(args[1], failure, Path.of(args[4]));
        }
      }
      Path work = Path.of(args[1]);
      Path result = Path.of(args[2]);
      if (args[0].endsWith("-wrapped-failure")) {
        fail(args[0].replace("-failure", ""), new IllegalStateException("No window"), result);
      }
      if ("slow-stages".equals(args[0])) {
        // Controlled startup and verification work, each below 5s but together above it.
        Thread.sleep(3000);
        DesktopProbeProcess.applicationReady(result);
        Thread.sleep(3000);
        Files.writeString(result, "PASS");
        return;
      }
      if ("missing-ready".equals(args[0])) {
        Files.writeString(result, "PASS");
        return;
      }
      if ("separate-failure".equals(args[0])) {
        DesktopProbeProcess.phase(result, "startup");
        Files.writeString(
            result, "failure.class=java.io.IOException\nfailure.message=No reply\ncount=1\n");
        System.exit(1);
      }
      if ("recorded-failure".equals(args[0])) {
        DesktopProbeProcess.phase(result, "startup");
        DesktopProbeProcess.phase(result, "dialog");
        Files.writeString(result, "focus=button\nfailure=java.lang.AssertionError: Timed out waiting"
            + " for focus/input; file=/home/some one/my work/config.txt (missing)\n"
            + "failure.message=C:\\Users\\some one\\my work\\a.txt\n"
            + "error=" + "x".repeat(500) + "\nlater=value\n");
        System.exit(1);
      }
      if ("json-failure".equals(args[0])) {
        new IllegalStateException("The result states the reason").printStackTrace();
        Files.writeString(
            result,
            new JSONObject()
                .put("result", "failed")
                .put("error", "org.json.JSONException: No number at /home/some one/a.json\nmore")
                .toString(2));
        System.exit(1);
      }
      if ("plain-failure".equals(args[0])) {
        Files.writeString(result, "failed: java.lang.AssertionError: No dialog");
        System.exit(1);
      }
      if ("printed-failure".equals(args[0])) {
        new java.io.IOException("An earlier warning").printStackTrace();
        new IllegalStateException(
                "No window for /home/some one/a.sgf\nsecond line",
                new RuntimeException("Not sent", new IOException("No reply")))
            .printStackTrace();
        System.err.println("java.lang.Error: not a stack trace");
        System.exit(1);
      }
      if ("thread-failure".equals(args[0])) {
        throw new IllegalStateException("No window");
      }
      if ("cut-json-failure".equals(args[0])) {
        Files.writeString(result, "{\n  \"error\": \"java.lang.Ill");
        fail("printed", new IllegalStateException("No window"), result);
      }
      if ("unreadable-failure".equals(args[0])) {
        DesktopProbeProcess.phase(result, "dialog");
        Files.write(result, new byte[] {'f', (byte) 0xff});
        System.exit(1);
      }
      Files.writeString(work.resolve("config.txt"), "fixture config");
      Files.createDirectories(work.resolve("logs"));
      Files.writeString(work.resolve("logs/app.log"), "fixture application log");
      System.out.println("fixture stdout");
      System.err.println("fixture stderr");
      if ("fail".equals(args[0])) System.exit(7);
      Process descendant =
          new ProcessBuilder(
                  ProcessHandle.current().info().command().orElseThrow(),
                  "-cp",
                  System.getProperty("java.class.path"),
                  Fixture.class.getName(),
                  "descendant")
              .inheritIO()
              .start();
      Files.writeString(work.resolve("descendant.pid"), Long.toString(descendant.pid()));
      if ("verification-hang".equals(args[0])) {
        DesktopProbeProcess.applicationReady(result);
        Thread repeatedReady = new Thread(() -> {
          try {
            while (true) {
              Thread.sleep(25);
              DesktopProbeProcess.applicationReady(result);
            }
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
        repeatedReady.setDaemon(true);
        repeatedReady.start();
      }
      javax.swing.SwingUtilities.invokeAndWait(
          () -> {
            while (true) java.util.concurrent.locks.LockSupport.park();
          });
    }

    private static void compare(String kind) throws Exception {
      // Looks like the end of a value, another record, another trace and its cause.
      String copied =
          "a> b\nerror=copied\njava.lang.Error: copied\n\tat copied\nCaused by: java.lang.Error: copied";
      switch (kind) {
        case "text" -> assertEquals("unchanged", copied, "the copy must stay");
        case "same-text" -> assertNotEquals(copied, copied);
        case "absent-text" -> assertNull(copied);
        case "array" -> assertArrayEquals(new String[] {"unchanged"}, new String[] {copied});
        case "lines" -> assertLinesMatch(List.of("unchanged"), List.of(copied));
        case "number-text" -> assertEquals("unchanged", "123456");
        case "flag" -> assertTrue(false, "the copy must stay");
        case "long-line" -> assertTrue(false, "a.".repeat(50_000));
        case "number" -> assertEquals((Object) 1, (Object) (-2.5));
        case "absent" -> assertNotNull(null);
        case "exception" ->
            assertThrows(
                IOException.class,
                () -> {
                  throw new IllegalStateException(copied);
                });
        default -> throw new IllegalArgumentException(kind);
      }
    }

    /** Records and prints a failure in one of the forms the probes use, then exits. */
    private static void fail(String form, Throwable failure, Path result) throws Exception {
      if (form.endsWith("-wrapped")) failure = new InvocationTargetException(failure);
      if ("plain-wrapped".equals(form)) failure = new AssertionError(failure);
      switch (form.replace("-wrapped", "")) {
        case "json" ->
            Files.writeString(
                result, new JSONObject().put("error", failure.toString()).toString());
        case "plain" -> Files.writeString(result, "failure=" + failure + "\nlater=value\n");
        case "separate" ->
            Files.writeString(
                result,
                "failure.class="
                    + failure.getClass().getName()
                    + "\nfailure.message="
                    + failure.getMessage()
                    + "\n");
        case "printed" -> {}
        default -> throw new IllegalArgumentException(form);
      }
      failure.printStackTrace();
      System.exit(1);
    }

    private static void publishPid(Path path) throws Exception {
      Path staged = path.resolveSibling(path.getFileName() + ".tmp");
      Files.writeString(staged, Long.toString(ProcessHandle.current().pid()));
      Files.move(staged, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }
  }
}
