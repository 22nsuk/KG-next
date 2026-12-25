package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineCommandVisibility;
import featurecat.lizzie.analysis.EngineStartupDiagnostic;
import featurecat.lizzie.analysis.EngineStartupDiagnostics;
import featurecat.lizzie.analysis.HiddenCommandFixture;
import featurecat.lizzie.gui.EngineFailedMessage.DiagnosticActionResult;
import featurecat.lizzie.logging.ExportSanitizer;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtFailureKind;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtInstallStatus;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtRepairContext;
import featurecat.lizzie.util.Utils;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Robot;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.PropertyResourceBundle;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

class EngineFailedMessageLayoutTest {
  private record CommandCase(
      List<String> arguments, String command, boolean requested, String expected) {
    static CommandCase configured(String command, String expected) {
      return new CommandCase(
          CommandLaunchHelper.prepare(Utils.splitCommand(command)).getCommandParts(),
          command, true, expected);
    }
  }

  private static List<CommandCase> cmdDiagnosticCases() {
    String splitPlink = "C:\\Program Files\\PuTTY\\PLINK.EXE host.invalid OPAQUE_ARGUMENT";
    String wslSsh = "wsl.exe --exec ssh host.invalid OPAQUE_ARGUMENT";
    return List.of(
        // Opaque SSH positional arguments are not recognizable by credential-name redaction.
        CommandCase.configured("ssh host.invalid OPAQUE_SSH_ARGUMENT", null),
        CommandCase.configured("plink host.invalid OPAQUE_PLINK_ARGUMENT", null),
        CommandCase.configured(splitPlink, null),
        CommandCase.configured(wslSsh, null),
        new CommandCase(null, wslSsh, true, null),
        new CommandCase(Utils.splitCommand(splitPlink), "katago gtp", true, null),
        new CommandCase(List.of("katago", "gtp"), splitPlink, true, null),
        new CommandCase(List.of("ssh", "host.invalid", "OPAQUE_ARGUMENT"), "katago gtp", true, null),
        new CommandCase(List.of("katago", "gtp"), "ssh host.invalid OPAQUE_ARGUMENT", true, null),
        new CommandCase(null, "\"C:\\Program Files\\OpenSSH\\SSH.EXE\" host.invalid OPAQUE", true, null),
        new CommandCase(List.of(), "/usr/bin/plink host.invalid OPAQUE_ARGUMENT", true, null),
        new CommandCase(null, "ssh\thost.invalid OPAQUE_ARGUMENT", true, null),
        // Indirect launchers are unsupported even when their inner command appears local.
        CommandCase.configured("wsl.exe --exec sh -c \"ssh\thost.invalid OPAQUE_ARGUMENT\"", null),
        CommandCase.configured("wsl.exe --cd /home/ssh --exec katago gtp", null),
        CommandCase.configured("cmd.exe /c ssh host.invalid OPAQUE_ARGUMENT", null),
        CommandCase.configured("powershell.exe -Command ssh host.invalid OPAQUE_ARGUMENT", null),
        CommandCase.configured("python.exe engine.py", null),
        CommandCase.configured("java.exe -jar engine.jar", null),
        CommandCase.configured("run-engine.cmd", null),
        CommandCase.configured("timeout.exe 30 ssh host.invalid OPAQUE_ARGUMENT", null),
        CommandCase.configured("runas.exe /user:account ssh.exe", null),
        CommandCase.configured("ubuntu2204.exe run ssh host.invalid OPAQUE_ARGUMENT", null),
        new CommandCase(List.of("start", "katago", "gtp"), "katago gtp", true, null),
        new CommandCase(null, "remote-compute://custom-websocket", true, null),
        new CommandCase(List.of("katago", "gtp"), "encryption||" + Utils.doEncrypt2(wslSsh), true, null),
        // Names in data positions do not make a native engine an SSH launcher.
        CommandCase.configured("katago gtp -model models/ssh", "katago.exe gtp -model models/ssh"),
        new CommandCase(null, "leelaz --gtp -w ssh-model.gz", true, "leelaz.exe --gtp -w ssh-model.gz"),
        new CommandCase(List.of("C:\\ssh\\katago.exe", "gtp"), "C:\\ssh\\katago.exe gtp", true,
            "C:\\ssh\\katago.exe gtp"),
        new CommandCase(List.of("C:\\Program Files\\Engine\\engine.exe", "gtp"),
            "\"C:\\Program Files\\Engine\\engine.exe\" gtp", true,
            "\"C:\\Program Files\\Engine\\engine.exe\" gtp"),
        new CommandCase(null, "katago gtp & echo OPAQUE_ARGUMENT", true,
            "katago.exe gtp \"&\" echo OPAQUE_ARGUMENT"),
        new CommandCase(List.of("katago", "gtp"), "katago gtp", false, null),
        new CommandCase(null, "", true, null));
  }

  @Test
  void cmdDiagnosticCommandsExcludeSshTransports() {
    assertAll(cmdDiagnosticCases().stream().map(example -> () -> assertEquals(
        example.expected(),
        EngineFailedMessage.cmdDiagnosticBatchLine(example.arguments(), example.command(),
            EngineCommandVisibility.VISIBLE, example.requested()), example.toString())));
  }

  @Test
  void cmdDiagnosticRejectsArgumentsThatCannotBeReproducedByCmd() {
    for (String argument : List.of(
        "a\"b", "a!b", "a\nb", "a\rb", "a\u0000b", "<redacted>", "[redaction-failed]")) {
      assertNull(EngineFailedMessage.cmdDiagnosticBatchLine(
          List.of("katago.exe", argument), "katago.exe", EngineCommandVisibility.VISIBLE, true));
    }
    assertEquals("katago.exe \"\" \" leading and trailing \" \"C:\\model path\\\\\"",
        EngineFailedMessage.cmdDiagnosticBatchLine(
            List.of("katago.exe", "", " leading and trailing ", "C:\\model path\\"),
            "katago.exe", EngineCommandVisibility.VISIBLE, true));
    String windowsPath = "C:\\runner\\new\\test\\katago.exe";
    assertEquals(windowsPath + " gtp",
        EngineFailedMessage.cmdDiagnosticBatchLine(
            List.of(windowsPath, "gtp"), windowsPath + " gtp", EngineCommandVisibility.VISIBLE, true));
    // A drive-relative name depends on the drive's current directory, even with an .exe suffix.
    for (String relative : List.of("C:engine.exe", "d:engines\\engine.exe")) {
      assertNull(EngineFailedMessage.cmdDiagnosticBatchLine(
          List.of(relative, "gtp"), "engine.exe gtp", EngineCommandVisibility.VISIBLE, true));
      assertNull(EngineFailedMessage.cmdDiagnosticBatchLine(
          List.of("engine.exe", "gtp"), relative + " gtp", EngineCommandVisibility.VISIBLE, true));
    }
  }

  @Test
  void cmdDiagnosticChecksCredentialsBeforePercentEscaping() {
    String url = "--url=https://example.invalid/?to%6Ben=CANARY_VALUE";
    assertFalse(EngineFailedMessage.redactSensitiveText(url).contains("CANARY_VALUE"));
    assertNull(
        EngineFailedMessage.cmdDiagnosticBatchLine(
            List.of("katago.exe", url), "katago.exe", EngineCommandVisibility.VISIBLE, true));
    assertNull(
        EngineFailedMessage.cmdDiagnosticBatchLine(
            null, "katago.exe " + url, EngineCommandVisibility.VISIBLE, true));
  }

  @Test
  void cmdDiagnosticButtonRejectsSshCommandsAtDialogBoundary() throws Exception {
    DesktopProbeProcess.requireDisplay();
    Path screenshots = Path.of("target", "desktop-smoke", "probes", "ssh-cmd-diagnostic");
    Files.createDirectories(screenshots);
    int index = 0;
    for (CommandCase example : cmdDiagnosticCases()) {
      AtomicReference<EngineFailedMessage> created = new AtomicReference<>();
      try {
        // The caller does not classify these launches as SSH: the dialog itself must reject them.
        EngineFailedMessage.showDialog(
            example.arguments(), example.command(), EngineCommandVisibility.VISIBLE, false,
            "Controlled startup failure", example.requested(), true, false, false, null,
            dialog -> {
              created.set(dialog);
              JButton button = findButtonByText(dialog,
                  Lizzie.resourceBundle.getString("EngineFailedMessage.btnRunInCmd"));
              assertEquals(example.expected() != null, button != null, example.toString());
            });
        Robot robot = new Robot();
        robot.waitForIdle();
        ImageIO.write(robot.createScreenCapture(created.get().getBounds()), "png",
            screenshots.resolve("case-" + index++ + ".png").toFile());
      } finally {
        SwingUtilities.invokeAndWait(() -> {
          if (created.get() != null) created.get().dispose();
        });
      }
    }
  }

  private static JButton findButtonByText(Container parent, String text) {
    for (Component component : parent.getComponents()) {
      if (component instanceof JButton button && text.equals(button.getText())) return button;
      if (component instanceof Container child) {
        JButton button = findButtonByText(child, text);
        if (button != null) return button;
      }
    }
    return null;
  }

  @Test
  void contributionDialogKeepsLocalCmdWithoutDisplayingTheExecutablePath() {
    DesktopProbeProcess.requireDisplay();
    String executable = "C:\\Private Engines\\engine.exe";
    String configured = "\"" + executable + "\" contribute";
    EngineFailedMessage.showContributionFailure(
        List.of(executable, "contribute"), configured, "Missing file: C:\\PrivateModels\\model.bin",
        new ExportSanitizer(),
        false, true, dialog -> {
          try {
            String displayed = textOf(findComponentByName(
                dialog, "EngineFailedMessage.commandPane", JScrollPane.class));
            assertTrue(displayed.contains("<redacted-path>"), displayed);
            assertFalse(displayed.contains("Private Engines"), displayed);
            StringBuilder rendered = new StringBuilder();
            collectText(dialog, rendered);
            assertTrue(rendered.toString().contains("Missing file: <redacted-path>"));
            assertFalse(rendered.toString().contains("PrivateModels"));
            assertNotNull(findButtonByText(dialog,
                Lizzie.resourceBundle.getString("EngineFailedMessage.btnRunInCmd")));
          } finally {
            SwingUtilities.invokeLater(dialog::dispose);
          }
        });
  }

  @Test
  void pathErrorActionIsRenderedFromEveryMaintainedBundleWithoutLosingEvidence() throws Exception {
    String key = "EngineFailedMessage.outcome.path-too-long";
    String detail = "Could not load library cudnn_engines_precompiled64_9.dll. Error code 206";
    JSONArray findings =
        new JSONArray()
            .put(
                new JSONObject()
                    .put("outcome", "path-too-long")
                    .put("dll", "cudnn_engines_precompiled64_9.dll")
                    .put("evidence", "engine-stderr")
                    .put("detail", detail));
    for (String suffix :
        List.of("", "_en_US", "_zh_CN", "_zh_TW", "_zh_HK", "_ja_JP", "_ko", "_th_TH")) {
      String resource = "/l10n/DisplayStrings" + suffix + ".properties";
      try (var stream = getClass().getResourceAsStream(resource)) {
        assertNotNull(stream, resource);
        var bundle =
            new PropertyResourceBundle(new InputStreamReader(stream, StandardCharsets.UTF_8));
        assertTrue(bundle.containsKey(key), resource + " defines its own translated action");
        String action = bundle.getString(key);
        assertTrue(action.contains("206"), resource);
        assertTrue(action.contains("KG-next"), resource);
        assertTrue(action.contains("DLL"), resource);
        SwingUtilities.invokeAndWait(
            () -> {
              var previous = Lizzie.resourceBundle;
              try {
                Lizzie.resourceBundle = bundle;
                String rendered = EngineFailedMessage.formatFindingsText(findings);
                assertTrue(rendered.contains(action), resource);
                assertTrue(rendered.contains(detail), resource);
                assertFalse(rendered.contains("path-too-long"), resource);
              } finally {
                Lizzie.resourceBundle = previous;
              }
            });
      }
    }
  }

  @Test
  void longFailureDetailsStayBoundedOnFourKAtOneHundredFiftyPercent() {
    String longMessage = "Exit code: -1 Recent stderr: " + "failure details ".repeat(2_000);
    String longCommand = "C:\\very long engine path\\" + "nested directory\\".repeat(2_000);

    Dimension size =
        EngineFailedMessage.calculateDialogSize(
            longMessage, longCommand, 18, 730, 360, new Dimension(2560, 1440));

    assertEquals(EngineFailedMessage.MAX_DIALOG_WIDTH, size.width);
    assertEquals(360, size.height);
    assertTrue(size.width <= 2560 - EngineFailedMessage.SCREEN_MARGIN);
    assertTrue(size.height <= 1440 - EngineFailedMessage.SCREEN_MARGIN);
  }

  @Test
  void dialogSizeAlsoFitsASmallUsableScreen() {
    Dimension size =
        EngineFailedMessage.calculateDialogSize(
            "short failure", "katago.exe gtp", 16, 730, 360, new Dimension(640, 480));

    assertEquals(576, size.width);
    assertEquals(360, size.height);
    assertTrue(size.height <= 480 - EngineFailedMessage.SCREEN_MARGIN);
  }

  @Test
  void longTextUsesReadOnlyWrappedVerticalScrolling() {
    Font font = new Font(Font.MONOSPACED, Font.PLAIN, 18);
    JScrollPane pane = EngineFailedMessage.createScrollableText("command ".repeat(5_000), font);

    assertEquals(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, pane.getVerticalScrollBarPolicy());
    assertEquals(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER, pane.getHorizontalScrollBarPolicy());
    assertTrue(pane.getViewport().getView() instanceof JTextArea);
    JTextArea area = (JTextArea) pane.getViewport().getView();
    assertFalse(area.isEditable());
    assertTrue(area.getLineWrap());
    assertTrue(area.getWrapStyleWord());
    assertEquals(0, area.getCaretPosition());
    assertSame(font, area.getFont());
  }

  @Test
  void findingSummaryShowsDistinctEvidenceAndSafeBoundedDetails() {
    JSONArray findings =
        new JSONArray()
            .put(
                new JSONObject()
                    .put("outcome", "dll-not-found")
                    .put("dll", "C:\\Users\\alice\\engine\\cudnn64_9.dll")
                    .put("evidence", "engine-stderr")
                    .put(
                        "detail",
                        "Load failed under C:\\Users\\alice\\engine token=do-not-display "
                            + "raw failure ".repeat(1_000)))
            .put(
                new JSONObject()
                    .put("outcome", "runtime-requirements-satisfied")
                    .put("dll", JSONObject.NULL)
                    .put("evidence", "runtime-preflight")
                    .put("detail", "Runtime files were present"));

    String summary = EngineFailedMessage.formatFindingsText(findings);

    assertTrue(
        summary.contains(
            Lizzie.resourceBundle.getString("EngineFailedMessage.evidence.engine-stderr")));
    assertTrue(
        summary.contains(
            Lizzie.resourceBundle.getString("EngineFailedMessage.evidence.runtime-preflight")));
    assertTrue(
        summary.contains(
            Lizzie.resourceBundle.getString("EngineFailedMessage.outcome.dll-not-found")));
    assertTrue(
        summary.contains(
            Lizzie.resourceBundle.getString(
                "EngineFailedMessage.outcome.runtime-requirements-satisfied")));
    assertTrue(summary.contains("cudnn64_9.dll"));
    assertFalse(summary.contains("do-not-display"));
    assertFalse(summary.contains("C:\\Users\\alice"));
    assertTrue(summary.length() < 5_000);
  }

  @Test
  void plinkPasswordsNeverReachFailureTextOrDiagnosticCommands() {
    for (String value : List.of("CANARY_PLINK", "CANARY_PLINK suffix",
        "CANARY_PLINK&suffix;end,rest}final", "CANARY_PLINK\tsuffix")) {
      String command = "plink -pw \"" + value + "\" -P 22";
      JScrollPane pane = EngineFailedMessage.createScrollableText(
          command, new Font(Font.MONOSPACED, Font.PLAIN, 14));
      List<String> arguments = List.of("plink", "-pw", value, "-P", "22");
      for (String safe : List.of(
          ((JTextArea) pane.getViewport().getView()).getText(),
          EngineFailedMessage.redactSensitiveText(command))) {
        assertFalse(safe.contains("CANARY_PLINK"));
        assertFalse(safe.contains("suffix"));
        assertTrue(safe.contains("<redacted>"));
      }
      assertNull(EngineFailedMessage.cmdDiagnosticBatchLine(
          arguments, command, EngineCommandVisibility.VISIBLE, true));
      assertNull(EngineFailedMessage.cmdDiagnosticBatchLine(
          List.of(), command, EngineCommandVisibility.VISIBLE, true));
      assertEquals(value, arguments.get(2));
    }
  }

  @Test
  void sensitiveValuesNeverReachVisibleOrPersistedDiagnosticText() {
    String password = "qa-password-do-not-leak";
    String passwd = "qa-passwd-do-not-leak";
    String token = "qa-token-do-not-leak";
    String apiKey = "qa-api-key-do-not-leak";
    String secret = "qa-secret-do-not-leak";
    String message =
        "Recent stderr: password=" + password + " token:" + token + " --secret \"" + secret + "\"";
    String command =
        "engine.exe --password " + password + " --token=\"" + token + "\" api_key=" + apiKey;
    String contributeCommand =
        "engine.exe -override-config \"username=qa\",\"password="
            + password
            + "\",\"maxSimultaneousGames=1\"";

    JScrollPane messagePane =
        EngineFailedMessage.createScrollableText(
            message, new Font(Font.MONOSPACED, Font.PLAIN, 14));
    String visibleMessage = ((JTextArea) messagePane.getViewport().getView()).getText();
    String visibleCommand =
        EngineFailedMessage.redactSensitiveText(command + "\n" + contributeCommand);
    String diagnosticCommand =
        EngineFailedMessage.cmdDiagnosticBatchLine(
            List.of(
                "engine.exe",
                "--password",
                password,
                "--passwd",
                passwd,
                "--token=" + token,
                "api-key=" + apiKey,
                "secret=" + secret),
            command, EngineCommandVisibility.VISIBLE, true);

    for (String sensitiveValue : List.of(password, passwd, token, apiKey, secret)) {
      assertFalse(visibleMessage.contains(sensitiveValue));
      assertFalse(visibleCommand.contains(sensitiveValue));
    }
    assertTrue(visibleMessage.contains(EngineFailedMessage.REDACTED_VALUE));
    assertTrue(visibleCommand.contains(EngineFailedMessage.REDACTED_VALUE));
    assertNull(diagnosticCommand, "a masked credential must never become an executable batch");
  }

  @Test
  void contributionSecretsWithSeparatorsAndQuoteInjectionAreFailSafeRedacted() {
    List<SensitiveCase> cases =
        List.of(
            contributionCase(
                '"', "QaSpaceLeft42 QaSpaceRight42", "QaSpaceLeft42", "QaSpaceRight42"),
            contributionCase(
                '"', "QaCommaLeft42,QaCommaRight42", "QaCommaLeft42", "QaCommaRight42"),
            contributionCase('"', "QaSemiLeft42;QaSemiRight42", "QaSemiLeft42", "QaSemiRight42"),
            contributionCase(
                '"', "QaDoubleLeft42\"QaDoubleRight42", "QaDoubleLeft42", "QaDoubleRight42"),
            contributionCase(
                '\'', "QaSingleLeft42'QaSingleRight42", "QaSingleLeft42", "QaSingleRight42"),
            contributionCase(
                '"',
                "QaInjectLead42\",\"token=QaInjectedToken42\",\"QaInjectTail42",
                "QaInjectLead42",
                "QaInjectedToken42",
                "QaInjectTail42"),
            contributionCase(
                '\'',
                "QaSingleInjectLead42','secret=QaInjectedSecret42','QaSingleInjectTail42",
                "QaSingleInjectLead42",
                "QaInjectedSecret42",
                "QaSingleInjectTail42"),
            contributionCase('"', "QaCrLeft42\rQaCrRight42", "QaCrLeft42", "QaCrRight42"),
            contributionCase('\'', "QaLfLeft42\nQaLfRight42", "QaLfLeft42", "QaLfRight42"),
            contributionCase(
                '"',
                "QaMultilineLead42\r\n\",\"token=QaMultilineInjected42\",\"QaMultilineTail42",
                "QaMultilineLead42",
                "QaMultilineInjected42",
                "QaMultilineTail42"),
            new SensitiveCase(
                "Recent stderr: password=QaMessageLeft42 QaMessageRight42; status=failed",
                List.of(
                    "engine.exe",
                    "--password",
                    "QaMessageLeft42 QaMessageRight42",
                    "--mode",
                    "gtp"),
                List.of("QaMessageLeft42 QaMessageRight42", "QaMessageLeft42", "QaMessageRight42")),
            new SensitiveCase(
                "Recent stderr: token=QaMessageCrLeft42\r\nQaMessageCrRight42\nstatus=failed",
                List.of(
                    "engine.exe",
                    "--token",
                    "QaMessageCrLeft42\r\nQaMessageCrRight42",
                    "--mode",
                    "gtp"),
                List.of(
                    "QaMessageCrLeft42\r\nQaMessageCrRight42",
                    "QaMessageCrLeft42",
                    "QaMessageCrRight42")),
            new SensitiveCase(
                "engine.exe --api-key QaFlagLeft42 QaFlagRight42 --mode gtp",
                List.of("engine.exe", "--api-key", "QaFlagLeft42 QaFlagRight42", "--mode", "gtp"),
                List.of("QaFlagLeft42 QaFlagRight42", "QaFlagLeft42", "QaFlagRight42")));

    for (SensitiveCase sensitiveCase : cases) {
      JScrollPane pane =
          EngineFailedMessage.createScrollableText(
              sensitiveCase.text, new Font(Font.MONOSPACED, Font.PLAIN, 14));
      String visibleText = ((JTextArea) pane.getViewport().getView()).getText();
      String fallbackDiagnostic =
          EngineFailedMessage.cmdDiagnosticBatchLine(
              null, sensitiveCase.text, EngineCommandVisibility.VISIBLE, true);
      String tokenizedDiagnostic =
          EngineFailedMessage.cmdDiagnosticBatchLine(
              sensitiveCase.commandTokens, sensitiveCase.text, EngineCommandVisibility.VISIBLE, true);

      assertNull(fallbackDiagnostic);
      assertNull(tokenizedDiagnostic);
      assertTrue(visibleText.contains(EngineFailedMessage.REDACTED_VALUE), visibleText);
      for (String secretOrFragment : sensitiveCase.secretAndFragments) {
        assertFalse(visibleText.contains(secretOrFragment), visibleText);
      }
    }
  }

  private static SensitiveCase contributionCase(
      char quote, String secret, String... secretFragments) {
    String delimiter = String.valueOf(quote);
    String override =
        delimiter
            + "username=qa-dummy-user"
            + delimiter
            + ","
            + delimiter
            + "password="
            + secret
            + delimiter
            + ","
            + delimiter
            + "maxSimultaneousGames=1"
            + delimiter;
    List<String> secretAndFragments = new java.util.ArrayList<>();
    secretAndFragments.add(secret);
    secretAndFragments.addAll(List.of(secretFragments));
    return new SensitiveCase(
        "engine.exe contribute -override-config " + override,
        List.of("engine.exe", "contribute", "-override-config", override),
        secretAndFragments);
  }

  private static final class SensitiveCase {
    private final String text;
    private final List<String> commandTokens;
    private final List<String> secretAndFragments;

    private SensitiveCase(
        String text, List<String> commandTokens, List<String> secretAndFragments) {
      this.text = text;
      this.commandTokens = commandTokens;
      this.secretAndFragments = secretAndFragments;
    }
  }

  @Test
  void secondaryMonitorBoundsKeepInsetsAndClampTheDialog() {
    Rectangle usable =
        EngineFailedMessage.calculateUsableBounds(
            new Rectangle(-2560, -120, 2560, 1440), new Insets(40, 0, 80, 12));

    assertEquals(new Rectangle(-2560, -80, 2548, 1320), usable);
    assertEquals(
        new Rectangle(-2560, -80, 980, 360),
        EngineFailedMessage.clampDialogBounds(new Rectangle(-2700, -200, 980, 360), usable));
    assertEquals(
        new Rectangle(-992, 880, 980, 360),
        EngineFailedMessage.clampDialogBounds(new Rectangle(-600, 1300, 980, 360), usable));
  }

  @Test
  void backgroundCallerRunsSynchronouslyOnTheEventDispatchThread() throws Exception {
    AtomicBoolean actionRanOnEventThread = new AtomicBoolean();
    AtomicBoolean actionCompletedBeforeReturn = new AtomicBoolean();
    AtomicInteger executionCount = new AtomicInteger();
    Thread worker =
        new Thread(
            () -> {
              EngineFailedMessage.runOnEventDispatchThreadAndWait(
                  () -> {
                    executionCount.incrementAndGet();
                    actionRanOnEventThread.set(SwingUtilities.isEventDispatchThread());
                  });
              actionCompletedBeforeReturn.set(actionRanOnEventThread.get());
            },
            "engine-failure-dialog-test");

    worker.start();
    worker.join(TimeUnit.SECONDS.toMillis(5));

    assertFalse(worker.isAlive());
    assertEquals(1, executionCount.get());
    assertTrue(actionRanOnEventThread.get());
    assertTrue(actionCompletedBeforeReturn.get());
  }

  @Test
  void eventDispatchCallerRunsInline() throws Exception {
    AtomicReference<Thread> actionThread = new AtomicReference<>();

    SwingUtilities.invokeAndWait(
        () -> {
          Thread eventThread = Thread.currentThread();
          EngineFailedMessage.runOnEventDispatchThreadAndWait(
              () -> actionThread.set(Thread.currentThread()));
          assertSame(eventThread, actionThread.get());
        });
  }

  @Test
  void eventDispatchFailureIsPropagatedToTheCaller() {
    IllegalArgumentException expected = new IllegalArgumentException("diagnostic failed");

    IllegalArgumentException actual =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                EngineFailedMessage.runOnEventDispatchThreadAndWait(
                    () -> {
                      throw expected;
                    }));

    assertSame(expected, actual);
  }

  @Test
  void eventDispatchErrorIsPropagatedToTheCaller() {
    AssertionError expected = new AssertionError("diagnostic error");

    AssertionError actual =
        assertThrows(
            AssertionError.class,
            () ->
                EngineFailedMessage.runOnEventDispatchThreadAndWait(
                    () -> {
                      throw expected;
                    }));

    assertSame(expected, actual);
  }

  @Test
  void interruptedWaitRestoresTheCallerInterruptFlag() throws Exception {
    CountDownLatch eventThreadBlocked = new CountDownLatch(1);
    CountDownLatch releaseEventThread = new CountDownLatch(1);
    SwingUtilities.invokeLater(
        () -> {
          eventThreadBlocked.countDown();
          try {
            releaseEventThread.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });
    assertTrue(eventThreadBlocked.await(5, TimeUnit.SECONDS));

    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean interruptRestored = new AtomicBoolean();
    Thread worker =
        new Thread(
            () -> {
              try {
                EngineFailedMessage.runOnEventDispatchThreadAndWait(() -> {});
              } catch (Throwable thrown) {
                failure.set(thrown);
                interruptRestored.set(Thread.currentThread().isInterrupted());
              }
            },
            "engine-failure-dialog-interrupt-test");

    try {
      worker.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (worker.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
        Thread.yield();
      }
      assertEquals(Thread.State.WAITING, worker.getState());
      worker.interrupt();
      worker.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(worker.isAlive());
      assertTrue(failure.get() instanceof IllegalStateException);
      assertTrue(failure.get().getCause() instanceof InterruptedException);
      assertTrue(interruptRestored.get());
    } finally {
      releaseEventThread.countDown();
      worker.join(TimeUnit.SECONDS.toMillis(5));
      SwingUtilities.invokeAndWait(() -> {});
    }
  }

  @Test
  void ordinaryFailureDoesNotRecordARepairClick() {
    assumeTrue(Lizzie.config != null);
    assumeTrue(!GraphicsEnvironment.isHeadless());
    EngineFailedMessage dialog =
        new EngineFailedMessage(
            List.of("engine.exe"),
            "engine.exe gtp",
            EngineCommandVisibility.VISIBLE,
            false,
            "ordinary process failure",
            true,
            true,
            false,
            null);
    assertFalse(dialog.offersTensorRtRepair());
    assertFalse(dialog.recordTensorRtRepairInvoked());
    assertFalse(dialog.tensorRtRepairInvoked());
    assertFalse(DiagnosticActionResult.of(dialog).directedRepairOpened);
  }

  @Test
  void repairClickIsRecordedWithoutOpeningSetup() {
    assumeTrue(Lizzie.config != null);
    assumeTrue(!GraphicsEnvironment.isHeadless());
    TensorRtRepairContext context =
        TensorRtRepairContext.of(
            Path.of("engines", "katago", "windows-x64-nvidia-tensorrt", "katago.exe"),
            "katago.exe gtp",
            TensorRtFailureKind.MISSING_RUNTIME,
            List.of(TensorRtInstallStatus.MISSING_RUNTIME),
            true,
            "display");
    EngineFailedMessage dialog =
        new EngineFailedMessage(
            List.of("katago.exe", "gtp"),
            context.originalCommand,
            EngineCommandVisibility.VISIBLE,
            false,
            context.displayMessage,
            true,
            true,
            false,
            context);
    assertTrue(dialog.offersTensorRtRepair());
    assertFalse(dialog.tensorRtRepairInvoked());
    assertFalse(DiagnosticActionResult.of(dialog).directedRepairOpened);
    assertTrue(dialog.recordTensorRtRepairInvoked());
    assertTrue(dialog.tensorRtRepairInvoked());
    assertTrue(DiagnosticActionResult.of(dialog).directedRepairOpened);
  }

  @Test
  void boundAttemptDisplaysSummaryAndDetailsWithIsolation() throws Exception {
    assumeTrue(Lizzie.config != null);
    assumeTrue(!GraphicsEnvironment.isHeadless());
    SwingUtilities.invokeAndWait(
        () -> {
          try (EngineStartupDiagnostics diagnostics =
              new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
            EngineStartupDiagnostics.Attempt attempt1 =
                diagnostics.begin("engine-test-1", "play", List.of("katago.exe", "gtp"), true,
                    EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.OTHER);
            attempt1.fail("startup", "process failed to start");

            EngineFailedMessage dialog =
                new EngineFailedMessage(
                    List.of("katago.exe"),
                    "katago.exe gtp",
                    EngineCommandVisibility.VISIBLE,
                    false,
                    "failure",
                    true,
                    true,
                    false,
                    null);
            try {
              dialog.bindStartupDiagnostic(attempt1);

              JTextArea summaryArea =
                  findComponentByName(
                      dialog, "EngineFailedMessage.diagnosticSummary", JTextArea.class);
              JTextArea detailsArea =
                  findComponentByName(dialog, "EngineFailedMessage.detailsArea", JTextArea.class);

              assertNotNull(summaryArea);
              assertNotNull(detailsArea);
              assertTrue(summaryArea.getText().contains("engine-test-1"));
              assertTrue(summaryArea.getText().contains(attempt1.id()));
              assertTrue(detailsArea.getText().contains("engine-test-1"));
              assertTrue(detailsArea.getText().contains(attempt1.id()));

              // Attempt 2 fails independently
              EngineStartupDiagnostics.Attempt attempt2 =
                  diagnostics.begin("engine-test-2", "play", List.of("leelaz.exe"), true,
                      EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.OTHER);
              attempt2.fail("startup", "different failure");

              // Dialog remains isolated to attempt 1
              assertTrue(summaryArea.getText().contains("engine-test-1"));
              assertFalse(summaryArea.getText().contains("engine-test-2"));
              assertTrue(detailsArea.getText().contains("engine-test-1"));
              assertFalse(detailsArea.getText().contains("engine-test-2"));
            } finally {
              dialog.dispose();
            }
          }
        });
  }

  @Test
  void detailsWindowReopensWithoutResizingFailureWindow() {
    assumeTrue(Lizzie.config != null);
    assumeTrue(!GraphicsEnvironment.isHeadless());
    try (EngineStartupDiagnostics diagnostics =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      EngineStartupDiagnostics.Attempt attempt =
          diagnostics.begin("toggle-engine", "play", List.of("engine.exe"), true,
              EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.OTHER);
      attempt.fail("startup", "test toggle");

      EngineFailedMessage dialog =
          new EngineFailedMessage(
              List.of("engine.exe"),
              "engine.exe",
              EngineCommandVisibility.VISIBLE,
              false,
              "error msg",
              false,
              false,
              false,
              null);
      dialog.bindStartupDiagnostic(attempt);

      JButton detailsButton =
          findComponentByName(dialog, "EngineFailedMessage.details", JButton.class);
      java.awt.Window detailsWindow = dialog.getOwnedWindows()[0];
      Rectangle bounds = dialog.getBounds();
      assertNotNull(detailsButton);
      assertFalse(detailsWindow.isVisible());

      detailsButton.doClick();
      assertTrue(detailsWindow.isVisible());
      assertEquals(bounds, dialog.getBounds());
      detailsWindow.setVisible(false);
      detailsButton.doClick();
      assertTrue(detailsWindow.isVisible());
      assertEquals(bounds, dialog.getBounds());
      dialog.dispose();
    }
  }

  @Test
  void lastSummaryLineAndActionsAreAccessibleInDetailsWindow() throws Exception {
    assumeTrue(Lizzie.config != null);
    assumeTrue(!GraphicsEnvironment.isHeadless());
    try (EngineStartupDiagnostics diagnostics =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      EngineStartupDiagnostics.Attempt attempt =
          diagnostics.begin("eng-1-a893feda428170a", "MAIN_BOARD", List.of("engine.exe"), true,
              EngineCommandVisibility.VISIBLE, EngineStartupDiagnostics.Transport.OTHER);
      attempt.fail("runtime-preflight", "Runtime unavailable");

      AtomicReference<Throwable> failure = new AtomicReference<>();
      SwingUtilities.invokeAndWait(
          () -> {
            EngineFailedMessage dialog = null;
            try {
              dialog =
                  new EngineFailedMessage(
                      List.of("engine.exe"),
                      "engine.exe",
                      EngineCommandVisibility.VISIBLE,
                      false,
                      "Runtime unavailable",
                      true,
                      true,
                      false,
                      null);
              dialog.bindStartupDiagnostic(attempt);
              dialog.setVisible(true);
              dialog.validate();

              findComponentByName(dialog, "EngineFailedMessage.details", JButton.class).doClick();
              assertTrue(dialog.getOwnedWindows()[0].isShowing());

              JTextArea summaryArea =
                  findComponentByName(
                      dialog, "EngineFailedMessage.diagnosticSummary", JTextArea.class);
              assertNotNull(summaryArea);

              Rectangle end =
                  summaryArea.modelToView2D(summaryArea.getDocument().getLength()).getBounds();
              summaryArea.scrollRectToVisible(end);
              assertTrue(
                  summaryArea.getVisibleRect().contains(end),
                  () ->
                      "Expected visibleRect "
                          + summaryArea.getVisibleRect()
                          + " to contain "
                          + end);

              JButton detailsButton =
                  findComponentByName(dialog, "EngineFailedMessage.details", JButton.class);
              assertNotNull(detailsButton);
              assertTrue(detailsButton.isVisible());
              assertTrue(detailsButton.isEnabled());

              JButton copyButton =
                  findComponentByName(dialog, "EngineFailedMessage.copyError", JButton.class);
              assertNotNull(copyButton);
              assertTrue(copyButton.isVisible());
              assertTrue(copyButton.isEnabled());

              JButton exportButton =
                  findComponentByName(
                      dialog, "EngineFailedMessage.exportDiagnostics", JButton.class);
              assertNotNull(exportButton);
              assertTrue(exportButton.isVisible());
              assertTrue(exportButton.isEnabled());

            } catch (Throwable t) {
              failure.set(t);
            } finally {
              if (dialog != null) dialog.dispose();
            }
          });
      if (failure.get() != null) {
        if (failure.get() instanceof AssertionError ae) {
          throw ae;
        }
        throw new RuntimeException(failure.get());
      }
    }
  }

  @Test
  void basicDiagnosticConstructionSeamPreservesCommandDetailAndRedactsSecrets() {
    String secretPassword = "super-secret-password-12345";
    String secretToken = "super-secret-token-67890";
    String command = "controlled-engine.exe --password " + secretPassword + " --mode gtp";
    String detail = "Engine startup timeout; token=" + secretToken + " while connecting";

    EngineStartupDiagnostic diagnostic =
        EngineStartupDiagnostic.basic(
            List.of("controlled-engine.exe", "--password", secretPassword, "--mode", "gtp"),
            command,
            detail, EngineCommandVisibility.VISIBLE, false);
    assertNotNull(diagnostic);
    assertNotNull(diagnostic.attemptId());
    assertTrue(diagnostic.attemptId().startsWith("failure-"));
    assertEquals("unknown", diagnostic.engineId());

    JSONObject json = diagnostic.toJson();
    assertTrue(json.isNull("exitCode"));
    assertTrue(json.isNull("exitHex"));
    assertEquals("unavailable", json.getString("statusName"));
    assertEquals("unavailable", json.getString("outcome"));
    assertEquals(detail, json.getString("originalError"));
    assertEquals(
        command.replace(secretPassword, "<redacted>"),
        json.getJSONObject("launch").getString("configuredCommand"));
    assertEquals("unavailable", json.getJSONObject("launch").getString("environmentState"));
    assertEquals("unavailable", json.getJSONObject("launch").getString("startedAt"));
    assertEquals("unavailable", json.getString("failedAt"));
    assertEquals("", json.getString("stdout"));
    assertEquals("", json.getString("stderr"));
    assertEquals(0, json.getJSONArray("findings").length());

    JSONObject basicSource = json.getJSONObject("sources").getJSONObject("basic");
    assertEquals("unavailable", basicSource.getString("collectionState"));
    assertEquals("evidence-unavailable", basicSource.getString("checkedScope"));

    String shareText = diagnostic.shareText();
    assertNotNull(shareText);
    assertFalse(shareText.contains(secretPassword));
    assertFalse(shareText.contains(secretToken));
    assertTrue(shareText.contains("<redacted>"));

    JSONObject parsedShare = new JSONObject(shareText);
    assertTrue(parsedShare.isNull("exitCode"));
    assertTrue(parsedShare.getString("attemptId").startsWith("failure-"));
  }

  @Test
  void hiddenCommandNeverReachesVisibleTextSummaryExportOrBatchLine() {
    List<String> argv = HiddenCommandFixture.ARGV;
    String command = HiddenCommandFixture.COMMAND;
    EngineCommandVisibility hidden = EngineCommandVisibility.HIDDEN;
    java.io.IOException launchFailure = HiddenCommandFixture.processCreateFailure();
    // Composed the way the engine owner composes it for the dialog.
    String failure = engineFailedText(hidden.errorMessage(launchFailure));

    String commandPane =
        textOf(
            EngineFailedMessage.createScrollableText(
                EngineFailedMessage.displayedCommand(command, hidden), null));
    String messagePane = textOf(EngineFailedMessage.createScrollableText(failure, null));
    assertEquals(Lizzie.resourceBundle.getString("Leelaz.encryption"), commandPane);
    // The OS reason stays: "error=2, ..." or "Exec failed, error: 2 (...)" depending on the JDK.
    assertTrue(messagePane.matches("(?s).*error(?:=|: )\\d+.*"), messagePane);

    try (EngineStartupDiagnostics diagnostics =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      EngineStartupDiagnostics.Attempt attempt =
          diagnostics.begin("eng-hidden", "MAIN_BOARD", argv, true, hidden,
              EngineStartupDiagnostics.Transport.OTHER);
      attempt.capture(
          new ProcessBuilder(argv)
              .directory(new java.io.File(HiddenCommandFixture.WORKING_DIRECTORY)));
      attempt.output("stderr", HiddenCommandFixture.DLL_FAILURE_LINE);
      attempt.fail("process-create", launchFailure);
      EngineStartupDiagnostic bound = attempt.snapshot();
      EngineStartupDiagnostic basic = EngineStartupDiagnostic.basic(argv, command, failure, hidden,
          false);

      String boundSummary = EngineFailedMessage.formatSummaryText(bound);
      assertTrue(boundSummary.contains("cudnn64_9.dll"), boundSummary);
      for (String text :
          List.of(
              commandPane,
              messagePane,
              boundSummary,
              EngineFailedMessage.formatSummaryText(basic),
              // Details pane, copy button and diagnostics export all render these records.
              bound.shareText(),
              basic.shareText(),
              bound.toJson().toString(),
              basic.toJson().toString())) {
        HiddenCommandFixture.assertNoCanary(text);
      }
    }

    assertNull(EngineFailedMessage.cmdDiagnosticBatchLine(argv, command, hidden, true));
    String visibleBatchLine =
        EngineFailedMessage.cmdDiagnosticBatchLine(
            argv, command, EngineCommandVisibility.VISIBLE, true);
    assertNotNull(visibleBatchLine);
    assertTrue(visibleBatchLine.contains("katago.exe"), visibleBatchLine);
    assertNull(
        EngineFailedMessage.cmdDiagnosticBatchLine(
            argv, command, EngineCommandVisibility.VISIBLE, false));
    assertEquals(
        command, EngineFailedMessage.displayedCommand(command, EngineCommandVisibility.VISIBLE));
  }

  private static String engineFailedText(String error) {
    return Lizzie.resourceBundle.getString("Leelaz.engineFailed") + ": " + error;
  }

  @Test
  void hiddenCommandDialogRendersNoFragmentAndOffersNoCmdDiagnostic() throws Exception {
    // The dialog reads Lizzie.config only behind null checks, so a display is enough here.
    assumeTrue(!GraphicsEnvironment.isHeadless());
    List<String> argv = HiddenCommandFixture.ARGV;
    try (EngineStartupDiagnostics diagnostics =
        new EngineStartupDiagnostics(EngineStartupDiagnostics.Policy.production(), null)) {
      EngineStartupDiagnostics.Attempt attempt =
          diagnostics.begin("eng-hidden", "MAIN_BOARD", argv, true, EngineCommandVisibility.HIDDEN,
              EngineStartupDiagnostics.Transport.OTHER);
      attempt.output("stderr", HiddenCommandFixture.DLL_FAILURE_LINE);
      for (String line : HiddenCommandFixture.UNCONFIRMED_LIBRARY_LINES)
        attempt.output("stderr", line);
      java.io.IOException launchFailure = HiddenCommandFixture.processCreateFailure();
      attempt.fail("process-create", launchFailure);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      SwingUtilities.invokeAndWait(
          () -> {
            EngineFailedMessage hidden = null;
            EngineFailedMessage visible = null;
            try {
              hidden =
                  new EngineFailedMessage(
                      argv,
                      HiddenCommandFixture.COMMAND,
                      EngineCommandVisibility.HIDDEN,
                      false,
                      engineFailedText(EngineCommandVisibility.HIDDEN.errorMessage(launchFailure)),
                      true,
                      true,
                      false,
                      null);
              StringBuilder unbound = new StringBuilder();
              collectText(hidden, unbound);
              HiddenCommandFixture.assertNoCanary(unbound.toString());
              hidden.bindStartupDiagnostic(attempt);
              StringBuilder rendered = new StringBuilder();
              collectText(hidden, rendered);
              HiddenCommandFixture.assertNoCanary(rendered.toString());
              HiddenCommandFixture.assertNoFragment(
                  rendered.toString(), HiddenCommandFixture.UNCONFIRMED_LIBRARY_FRAGMENTS);
              assertTrue(rendered.toString().contains("cudnn64_9.dll"));
              String runInCmd = Lizzie.resourceBundle.getString("EngineFailedMessage.btnRunInCmd");
              assertFalse(rendered.toString().contains(runInCmd));

              visible =
                  new EngineFailedMessage(
                      argv,
                      HiddenCommandFixture.COMMAND,
                      EngineCommandVisibility.VISIBLE,
                      false,
                      engineFailedText(launchFailure.getLocalizedMessage()),
                      true,
                      true,
                      false,
                      null);
              StringBuilder control = new StringBuilder();
              collectText(visible, control);
              assertTrue(control.toString().contains(runInCmd));
              assertTrue(control.toString().contains("HiddenVault7"));
            } catch (Throwable t) {
              failure.set(t);
            } finally {
              if (hidden != null) hidden.dispose();
              if (visible != null) visible.dispose();
            }
          });
      if (failure.get() instanceof AssertionError assertion) throw assertion;
      if (failure.get() != null) throw new RuntimeException(failure.get());
    }
  }

  private static String textOf(JScrollPane pane) {
    return ((JTextArea) pane.getViewport().getView()).getText();
  }

  private static void collectText(Container root, StringBuilder text) {
    for (Component child : root.getComponents()) {
      if (child instanceof javax.swing.text.JTextComponent field) {
        text.append(field.getText()).append('\n');
      } else if (child instanceof javax.swing.AbstractButton button) {
        text.append(button.getText()).append('\n');
      } else if (child instanceof javax.swing.JLabel label) {
        text.append(label.getText()).append('\n');
      }
      if (child instanceof Container container) collectText(container, text);
    }
    if (root instanceof java.awt.Window window) {
      for (java.awt.Window owned : window.getOwnedWindows()) collectText(owned, text);
    }
  }

  @SuppressWarnings("unchecked")
  private static <T extends Component> T findComponentByName(
      Container root, String name, Class<T> type) {
    if (root == null || name == null) {
      return null;
    }
    for (Component c : root.getComponents()) {
      if (name.equals(c.getName()) && type.isInstance(c)) {
        return (T) c;
      }
      if (c instanceof Container) {
        T found = findComponentByName((Container) c, name, type);
        if (found != null) {
          return found;
        }
      }
    }
    if (root instanceof java.awt.Window window) {
      for (java.awt.Window owned : window.getOwnedWindows()) {
        T found = findComponentByName(owned, name, type);
        if (found != null) return found;
      }
    }
    return null;
  }
}
