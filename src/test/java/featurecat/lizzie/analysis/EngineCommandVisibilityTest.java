package featurecat.lizzie.analysis;

import static featurecat.lizzie.analysis.EngineCommandVisibility.HIDDEN;
import static featurecat.lizzie.analysis.EngineCommandVisibility.HIDDEN_VALUE;
import static featurecat.lizzie.analysis.EngineCommandVisibility.VISIBLE;
import static featurecat.lizzie.analysis.HiddenCommandFixture.COMMAND;
import static featurecat.lizzie.analysis.HiddenCommandFixture.assertNoCanary;
import static featurecat.lizzie.analysis.HiddenCommandFixture.assertNoFragment;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.util.Utils;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class EngineCommandVisibilityTest {
  /** The OS reason in each JDK wording: Windows, older POSIX JDKs, current POSIX JDKs. */
  private static final String SYSTEM_REASON =
      "(?:CreateProcess )?error=\\d+, .+|[A-Za-z ]+ failed, error: \\d+ \\(.+\\)\\s*";

  static boolean namesSystemError(String text, int code) {
    return java.util.regex.Pattern.compile("error(?:=|: )" + code + "\\b").matcher(text).find();
  }

  @Test
  void savedEncryptedCommandIsDecodedForLaunchButReachesPresentationAsHidden() throws Exception {
    Leelaz hidden = new Leelaz("encryption||" + Utils.doEncrypt2(COMMAND));
    assertEquals(HIDDEN, hidden.engineCommandVisibility());
    assertEquals(COMMAND, hidden.engineCommand);
    assertEquals(
        Lizzie.resourceBundle.getString("Leelaz.encryption"), hidden.getEngineCommand());

    Leelaz plain = new Leelaz(COMMAND);
    assertEquals(VISIBLE, plain.engineCommandVisibility());
    assertEquals(COMMAND, plain.getEngineCommand());

    hidden.setEngineCommand(COMMAND);
    assertEquals(VISIBLE, hidden.engineCommandVisibility());
  }

  @Test
  void processStartFailureKeepsTheTypeAndTheSystemReasonOnly() {
    IOException failure = HiddenCommandFixture.processCreateFailure();
    assertTrue(failure.getMessage().contains("HiddenVault7"), failure.getMessage());

    String text = HIDDEN.errorText(failure);
    String message = HIDDEN.errorMessage(failure);

    assertNoCanary(text);
    String prefix = "Cannot run program " + HIDDEN_VALUE + " (in directory " + HIDDEN_VALUE + "): ";
    assertTrue(message.startsWith(prefix), message);
    assertTrue(message.substring(prefix.length()).matches(SYSTEM_REASON), message);
    assertEquals("java.io.IOException: " + message, text);
    assertEquals(failure.toString(), VISIBLE.errorText(failure));
    assertEquals(failure.getLocalizedMessage(), VISIBLE.errorMessage(failure));
  }

  @Test
  void anExecutableNameIsHiddenWhateverItsLength() {
    for (String program : List.of("u7x", "z9", "PrivateEngineCanary")) {
      IOException failure = HiddenCommandFixture.launchFailure(List.of(program), null);
      assertTrue(failure.getMessage().contains("\"" + program + "\""), failure.getMessage());

      String message = HIDDEN.errorMessage(failure);

      assertTrue(message.startsWith("Cannot run program " + HIDDEN_VALUE + ": "), message);
      assertTrue(namesSystemError(message, 2), message);
      assertNoFragment(message.replace(HIDDEN_VALUE, ""), List.of("\"", program));
    }
  }

  @Test
  void otherErrorsAndUnrecognisedReasonsShareOnlyTheirType() {
    IOException remote = new IOException("ssh PrivateHost-77: connection refused by u7x");
    assertEquals("java.io.IOException: " + HIDDEN_VALUE, HIDDEN.errorText(remote));
    assertEquals(HIDDEN_VALUE, HIDDEN.errorMessage(remote));

    String unknownReason = "Cannot run program " + HIDDEN_VALUE + ": " + HIDDEN_VALUE;
    IOException notTheJdkShape =
        new IOException("Cannot run program \"u7x\": see u7x", new IOException("error=2, u7x"));
    assertEquals(unknownReason, HIDDEN.errorMessage(notTheJdkShape));
    IOException noSystemError =
        new IOException(
            "Cannot run program \"u7x\": PrivateHost-77 refused",
            new IOException("PrivateHost-77 refused"));
    assertEquals(unknownReason, HIDDEN.errorMessage(noSystemError));
    IOException uncaused = new IOException("Cannot run program \"u7x\" (in directory \"/srv/q\")");
    assertEquals(
        "Cannot run program "
            + HIDDEN_VALUE
            + " (in directory "
            + HIDDEN_VALUE
            + "): "
            + HIDDEN_VALUE,
        HIDDEN.errorMessage(uncaused));
    String reason = "error=2, No such file or directory\nPrivateHost-77";
    IOException multiLine =
        new IOException("Cannot run program \"u7x\": " + reason, new IOException(reason));
    assertEquals(
        "Cannot run program " + HIDDEN_VALUE + ": error=2, No such file or directory",
        HIDDEN.errorMessage(multiLine));
    assertNull(HIDDEN.errorMessage(null));
  }

  @Test
  void engineOutputIsSharedOnlyAsTheFactThatThereWasSome() {
    String shellEcho = "sh: 1: exec: PrivateEngineCanary: not found";
    assertEquals(HIDDEN_VALUE, HIDDEN.engineOutput(shellEcho));
    assertEquals("", HIDDEN.engineOutput(""));
    assertNull(HIDDEN.engineOutput(null));
    assertEquals(shellEcho, VISIBLE.engineOutput(shellEcho));
  }

  @Test
  void onlyLibrariesKgNextRequiresKeepTheirNameForAHiddenCommand() {
    for (String required :
        List.of(
            "cudnn64_9.dll",
            "cudnn_ops64_9.dll",
            "cublasLt64_12.dll",
            "nvrtc-builtins64_128.dll",
            "nvJitLink_130_0.dll",
            "nvinfer_plugin_10.dll",
            "nvonnxparser_10.dll",
            "zlibwapi.dll",
            "z.dll")) {
      assertEquals(required, HIDDEN.libraryName(required));
    }
    // The shared value is the application's spelling, not the engine's.
    assertEquals("cublasLt64_12.dll", HIDDEN.libraryName("CUBLASLT64_12.DLL"));
    assertEquals("nvJitLink_130_0.dll", HIDDEN.libraryName("nvjitlink_130_0.dll"));
    for (String unconfirmed :
        List.of(
            // Spelled like a runtime family, but no rule decides which suffixes are public.
            "api-ms-win-crt-runtime-l1-1-0.dll",
            "api-ms-win-PrivateRun57-l1-1-0.dll",
            "cudart64_93179.dll",
            "nvrtc64_93179_0.dll",
            "cudnn_cnn_infer64_8.dll",
            "VCRUNTIME140_1.dll",
            "msvcp140_atomic_wait.dll",
            "OpenCL.dll",
            // The engine's own libraries.
            "PrivateEngineCore.dll",
            "zPrivate.dll",
            "cudnn_private.dll",
            "u7x.dll",
            // A required name inside a longer token is not that name.
            "cudnn64_9.dll.PrivateRun57.dll",
            " cudnn64_9.dll")) {
      assertEquals(HIDDEN_VALUE, HIDDEN.libraryName(unconfirmed), unconfirmed);
      assertEquals(unconfirmed, VISIBLE.libraryName(unconfirmed));
    }
    assertNull(HIDDEN.libraryName(null));
  }

  @Test
  void dialogTextForAHiddenEngineNeverUsesTheSwitchFailureDetail() {
    String detail = "Cannot run program \"u7x\": error=2";
    assertEquals("fallback", Leelaz.startupFailureMessage(HIDDEN, null, detail, "fallback"));
    assertEquals(detail, Leelaz.startupFailureMessage(VISIBLE, null, detail, "fallback"));
    EngineStartupDiagnostic recorded =
        EngineStartupDiagnostic.basic(List.of("u7x"), "u7x", "recorded", HIDDEN, false);
    assertEquals("recorded", Leelaz.startupFailureMessage(HIDDEN, recorded, detail, "fallback"));
  }

  @Test
  void exitTextWithoutARecordKeepsNoEngineLineOfAHiddenCommand() throws Exception {
    List<String> lines = List.of("sh: 1: exec: PrivateEngineCanary: not found");
    String shellCommand = "sh -c 'exec PrivateEngineCanary'";
    Leelaz hidden = new Leelaz("encryption||" + Utils.doEncrypt2(shellCommand));
    String text = hidden.engineExitDiagnosticForTest("Engine ended", lines);
    assertNoFragment(text, List.of("PrivateEngineCanary", "exec"));
    assertTrue(text.startsWith("Engine ended"), text);
    assertTrue(text.contains(HIDDEN_VALUE), text);

    Leelaz visible = new Leelaz(shellCommand);
    assertTrue(
        visible.engineExitDiagnosticForTest("Engine ended", lines).contains("PrivateEngineCanary"));
  }

  @Test
  void failureWindowTailOfAHiddenLaunchSaysOnlyThatThereWasOutput() {
    var tail = new LocalEngineFailureOutput(HIDDEN);
    tail.output("stderr", "PrivateEngineCanary: first");
    tail.output("stderr", "PrivateEngineCanary: second");
    tail.output("stdout", "= PrivateEngineCanary");
    assertEquals(
        "Engine ended\nRecent stderr:\n" + HIDDEN_VALUE + "\n\nRecent stdout:\n" + HIDDEN_VALUE + "\n",
        tail.appendTo("Engine ended"));

    var visible = new LocalEngineFailureOutput(EngineCommandVisibility.VISIBLE);
    visible.output("stderr", "same line");
    visible.output("stderr", "same line");
    assertEquals("\nRecent stderr:\nsame line\nsame line\n", visible.appendTo(""));
  }

  @Test
  void hiddenFailureLogKeepsOnlyTheDescriptionAndTheExceptionType() {
    List<ILoggingEvent> events =
        failureLog(
            logger -> {
              HIDDEN.logFailure(
                  logger, "Could not save", COMMAND, new IllegalStateException(COMMAND));
              HIDDEN.logFailure(logger, "Invalid rules", new IOException(COMMAND));
            });

    assertEquals(2, events.size());
    assertEquals(
        "Could not save: error=IllegalStateException", events.get(0).getFormattedMessage());
    assertEquals("Invalid rules: error=IOException", events.get(1).getFormattedMessage());
    for (ILoggingEvent event : events) {
      assertEquals(Level.WARN, event.getLevel());
      assertNull(event.getThrowableProxy(), "a hidden failure keeps no message or stack");
    }
  }

  @Test
  void visibleFailureLogKeepsTheDetailAndTheWholeFailure() {
    IllegalStateException failure = new IllegalStateException("visible reason");
    List<ILoggingEvent> events =
        failureLog(
            logger -> {
              VISIBLE.logFailure(logger, "Could not save", "games/1.sgf", failure);
              VISIBLE.logFailure(logger, "Invalid {} rules", failure);
            });

    assertEquals(2, events.size());
    assertEquals("Could not save: games/1.sgf", events.get(0).getFormattedMessage());
    assertEquals("Invalid {} rules", events.get(1).getFormattedMessage());
    for (ILoggingEvent event : events) {
      assertEquals(Level.WARN, event.getLevel());
      assertEquals(IllegalStateException.class.getName(), event.getThrowableProxy().getClassName());
      assertEquals("visible reason", event.getThrowableProxy().getMessage());
    }
  }

  @Test
  void transportFailurePrintsTheStackOnlyForAVisibleCommand() {
    PrintStream previous = System.err;
    var capture = new ByteArrayOutputStream();
    try (var stderr = new PrintStream(capture, true, StandardCharsets.UTF_8)) {
      System.setErr(stderr);
      HIDDEN.reportTransportFailure("engine-1", "stdout", "reader-error", new IOException(COMMAND));
      String hidden = capture.toString(StandardCharsets.UTF_8);
      assertNoCanary(hidden);
      assertFalse(hidden.contains("java.io.IOException"), hidden);

      VISIBLE.reportTransportFailure(
          "engine-1", "stdout", "reader-error", new IOException("visible reason"));
      String visible = capture.toString(StandardCharsets.UTF_8);
      assertTrue(visible.contains("java.io.IOException: visible reason"), visible);
      assertTrue(visible.contains("\tat "), "a visible failure keeps its stack");
    } finally {
      System.setErr(previous);
    }
  }

  private static List<ILoggingEvent> failureLog(Consumer<org.slf4j.Logger> body) {
    Logger logger = (Logger) LoggerFactory.getLogger("test.engine-command-visibility.failure");
    Level previousLevel = logger.getLevel();
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    logger.setLevel(Level.WARN);
    try {
      body.accept(logger);
      return List.copyOf(events.list);
    } finally {
      logger.detachAppender(events);
      logger.setLevel(previousLevel);
    }
  }
}
