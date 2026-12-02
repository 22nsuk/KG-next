package featurecat.lizzie.gui;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineCommandVisibility;
import featurecat.lizzie.analysis.EngineStartupDiagnostic;
import featurecat.lizzie.analysis.EngineStartupDiagnostics;
import featurecat.lizzie.logging.ExportSanitizer;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.ObservationText;
import featurecat.lizzie.logging.PersistenceSanitizer;
import featurecat.lizzie.util.CommandLaunchHelper;
import featurecat.lizzie.util.EngineThreadPolicy;
import featurecat.lizzie.util.KataGoRuntimeHelper.TensorRtRepairContext;
import featurecat.lizzie.util.Utils;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.InputMap;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRootPane;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.json.JSONArray;
import org.json.JSONObject;

public class EngineFailedMessage extends JDialog {
  static final int MAX_DIALOG_WIDTH = 980;
  static final int SCREEN_MARGIN = 64;
  static final String REDACTED_VALUE = "<redacted>";
  private static final String SENSITIVE_KEY = "(?:password|passwd|token|api[-_]?key|secret)";
  private static final Pattern QUOTED_SENSITIVE_ASSIGNMENT_START =
      Pattern.compile("(?i)([\\\"'])(\\s*" + SENSITIVE_KEY + "\\b\\s*[:=]\\s*)");
  private static final Pattern SENSITIVE_ASSIGNMENT_START =
      Pattern.compile("(?i)\\b" + SENSITIVE_KEY + "\\b[\\\"']?\\s*[:=]\\s*");
  private static final Pattern SENSITIVE_FLAG_START =
      Pattern.compile("(?i)(?<!\\S)(?:-{1,2}|/)" + SENSITIVE_KEY + "\\b(?:\\s*[:=]\\s*|\\s+)");
  private static final int MAX_SUMMARY_FINDINGS = 16;
  private static final int MAX_SUMMARY_FIELD_BYTES = 1024;
  private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\p{Cc}\\p{Cf}]+");
  // CMD diagnostics support a direct native engine, not a second command interpreter. Reuse the
  // application's launcher classification, and reject these additional command forwarders without
  // interpreting their options. This does not inspect what an arbitrary native program does.
  private static final Set<String> CMD_DIAGNOSTIC_FORWARDERS =
      Set.of(
          "slogin", "autossh", "mosh", "dbclient", "sshpass", "rsh", "rlogin",
          "dash", "ash", "ksh", "mksh", "oksh", "yash", "csh", "tcsh",
          "wslg", "wt", "conhost", "runas", "psexec", "psexec64", "winpty", "mintty",
          "cygstart", "busybox", "nerdctl", "kubectl", "oc", "lxc", "firejail", "bwrap",
          "proot", "chroot", "nsenter", "unshare", "systemd-run", "toolbox", "distrobox",
          "gcloud", "az", "aws", "nix", "nix-shell", "conda", "mamba", "micromamba", "pixi",
          "poetry", "pipenv", "pipx", "uv", "uvx", "npx", "bunx", "pnpm", "yarn", "npm",
          "sudo", "doas", "su", "runuser", "pkexec", "sg", "gosu", "su-exec", "setpriv",
          "timeout", "nice", "ionice", "stdbuf", "setsid", "taskset", "chrt", "numactl",
          "cpulimit", "xargs", "watch", "script", "unbuffer", "expect", "rlwrap", "tmux",
          "screen", "dtach", "flock", "caffeinate", "faketime", "strace", "ltrace", "gdb",
          "valgrind", "torsocks", "proxychains", "proxychains4", "tsocks", "ssh-agent", "arch",
          "builtin", "eval", "exec", "command");
  private static final Set<String> CMD_INTERNAL_COMMANDS =
      Set.of(
          "assoc", "break", "call", "cd", "chdir", "cls", "color", "copy", "date", "del", "dir",
          "dpath", "echo", "endlocal", "erase", "exit", "for", "ftype", "goto", "if", "keys",
          "md", "mkdir", "mklink", "move", "path", "pause", "popd", "prompt", "pushd", "rd",
          "rem", "ren", "rename", "rmdir", "set", "setlocal", "shift", "start", "time", "title",
          "type", "ver", "verify", "vol");
  private static final Pattern WSL_DISTRIBUTION_LAUNCHER =
      Pattern.compile(
          "(?:ubuntu|debian|kali|opensuse|sles|suse|alpine|fedoraremix|oraclelinux|almalinux|rockylinux|archlinux).*",
          Pattern.CASE_INSENSITIVE);

  private final TensorRtRepairContext repairContext;
  private final JButton tensorRtRepairButton;
  private boolean tensorRtRepairInvoked;
  private final JDialog diagnosticWindow;
  private final JTextArea summaryArea;
  private final JTextArea messageArea;
  private Supplier<String> localFailureText;
  private final JScrollPane detailsPane;
  private final JTextArea detailsArea;
  private final JButton btnDetails;
  private final JButton btnCopy;
  private final JButton btnExport;
  private final JLabel copyStatusLabel;
  private final EngineStartupDiagnostic basicDiagnostic;
  private EngineStartupDiagnostics.Attempt boundAttempt;
  private EngineStartupDiagnostic displayedDiagnostic;
  private Timer refreshTimer;

  public static final class DiagnosticActionResult {
    public final boolean directedRepairOpened;

    public static DiagnosticActionResult none() {
      return new DiagnosticActionResult(false);
    }

    public static DiagnosticActionResult ofRepairChoice(boolean directedRepairOpened) {
      return new DiagnosticActionResult(directedRepairOpened);
    }

    public static DiagnosticActionResult of(EngineFailedMessage dialog) {
      return ofRepairChoice(dialog != null && dialog.tensorRtRepairInvoked());
    }

    DiagnosticActionResult(boolean directedRepairOpened) {
      this.directedRepairOpened = directedRepairOpened;
    }
  }

  public static boolean shouldOfferTensorRtRepair(TensorRtRepairContext context) {
    return context != null && context.repairable;
  }

  public static String tensorRtRepairActionLabel() {
    return Lizzie.resourceBundle.getString("EngineFailedMessage.openTensorRtRepair");
  }

  public static void runOnEventDispatchThreadAndWait(Runnable action) {
    if (action == null) {
      throw new IllegalArgumentException("The event-dispatch action must not be null.");
    }
    if (SwingUtilities.isEventDispatchThread()) {
      action.run();
      return;
    }
    try {
      SwingUtilities.invokeAndWait(action);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted while waiting for the Swing event-dispatch thread.", interrupted);
    } catch (InvocationTargetException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof RuntimeException) {
        throw (RuntimeException) cause;
      }
      if (cause instanceof Error) {
        throw (Error) cause;
      }
      throw new IllegalStateException("Swing event-dispatch action failed.", cause);
    }
  }

  /**
   * @param commandVisibility stated by the engine owner that decoded {@code command}; a hidden
   *     command is never shown, copied, exported or written to {@code dignostic.bat}
   * @param message failure text composed by that owner, which for a hidden command takes exception
   *     and engine text only through {@link EngineCommandVisibility}
   */
  public static void showDialog(
      List<String> commands,
      String command,
      EngineCommandVisibility commandVisibility,
      String message,
      boolean canUseCmdDignostic,
      boolean isGtpEngine,
      boolean restartContribute,
      boolean modal,
      TensorRtRepairContext repairContext,
      Consumer<EngineFailedMessage> onCreated) {
    showDialog(commands, command, commandVisibility, externalSshDiagnostic(command), message,
        canUseCmdDignostic, isGtpEngine, restartContribute, modal, repairContext, onCreated);
  }

  public static void showDialog(
      List<String> commands, String command, EngineCommandVisibility commandVisibility,
      boolean ssh, String message, boolean canUseCmdDignostic, boolean isGtpEngine,
      boolean restartContribute, boolean modal, TensorRtRepairContext repairContext,
      Consumer<EngineFailedMessage> onCreated) {
    showDialog(
        () -> new EngineFailedMessage(commands, command, commandVisibility, ssh, message,
            canUseCmdDignostic, isGtpEngine, restartContribute, repairContext),
        modal, onCreated);
  }

  private static boolean externalSshDiagnostic(String command) {
    return command != null && featurecat.lizzie.util.EngineThreadPolicy.isExternalSshCommand(command);
  }

  public static void showContributionFailure(
      List<String> commands, String configuredCommand, String message, ExportSanitizer sanitizer,
      boolean allowCmd, Consumer<EngineFailedMessage> onCreated) {
    showContributionFailure(commands, configuredCommand, message, sanitizer,
        externalSshDiagnostic(configuredCommand), allowCmd, onCreated);
  }

  public static void showContributionFailure(
      List<String> commands, String configuredCommand, String message, ExportSanitizer sanitizer,
      boolean ssh, boolean allowCmd, Consumer<EngineFailedMessage> onCreated) {
    // Contribution settings never decode a hidden command. Keep local presentation separate
    // from the metadata-only shared snapshot of an SSH connection.
    showDialog(
        () -> new EngineFailedMessage(
            commands, sanitizer.sanitize(configuredCommand), EngineCommandVisibility.VISIBLE,
            ssh, sanitizer.sanitize(message),
            cmdDiagnosticBatchLine(commands, configuredCommand, EngineCommandVisibility.VISIBLE, allowCmd && !ssh),
            false, true, null),
        true, onCreated);
  }

  private static void showDialog(
      Supplier<EngineFailedMessage> create, boolean modal, Consumer<EngineFailedMessage> onCreated) {
    runOnEventDispatchThreadAndWait(
        () -> {
          EngineFailedMessage dialog = create.get();
          if (onCreated != null) {
            onCreated.accept(dialog);
          }
          dialog.setModal(modal);
          dialog.setVisible(true);
        });
  }

  public EngineFailedMessage(
      List<String> commands,
      String command,
      String message,
      boolean canUseCmdDignostic,
      boolean isGtpEngine,
      boolean restartContribute) {
    this(commands, command, message, canUseCmdDignostic, isGtpEngine, restartContribute, null);
  }

  /** For a command that was never hidden by the user. */
  public EngineFailedMessage(
      List<String> commands,
      String command,
      String message,
      boolean canUseCmdDignostic,
      boolean isGtpEngine,
      boolean restartContribute,
      TensorRtRepairContext repairContext) {
    this(
        commands,
        command,
        EngineCommandVisibility.VISIBLE,
        message,
        canUseCmdDignostic,
        isGtpEngine,
        restartContribute,
        repairContext);
  }

  public EngineFailedMessage(
      List<String> commands,
      String command,
      EngineCommandVisibility commandVisibility,
      String message,
      boolean canUseCmdDignostic,
      boolean isGtpEngine,
      boolean restartContribute,
      TensorRtRepairContext repairContext) {
    this(commands, command, commandVisibility, externalSshDiagnostic(command), message,
        canUseCmdDignostic, isGtpEngine, restartContribute, repairContext);
  }

  public EngineFailedMessage(
      List<String> commands, String command, EngineCommandVisibility commandVisibility,
      boolean ssh, String message, boolean canUseCmdDignostic, boolean isGtpEngine,
      boolean restartContribute, TensorRtRepairContext repairContext) {
    this(commands, command, commandVisibility, ssh, message,
        cmdDiagnosticBatchLine(commands, command, commandVisibility, canUseCmdDignostic && !ssh),
        isGtpEngine, restartContribute, repairContext);
  }

  private EngineFailedMessage(
      List<String> commands, String command, EngineCommandVisibility commandVisibility,
      boolean ssh, String message, String cmdDiagnosticCommand, boolean isGtpEngine, boolean restartContribute,
      TensorRtRepairContext repairContext) {
    String displayedCommand = displayedCommand(command, commandVisibility);
    this.basicDiagnostic =
        EngineStartupDiagnostic.basic(commands, command, message, commandVisibility, ssh);
    setTitle(Lizzie.resourceBundle.getString("Leelaz.engineFailed")); // "消息提醒");
    setAlwaysOnTop(true);
    try {
      this.setIconImage(ImageIO.read(getClass().getResourceAsStream("/assets/logo.png")));
    } catch (IOException e) {
      e.printStackTrace();
    }
    JPanel root = new JPanel(new BorderLayout(0, 10));
    root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

    Font textFont = new Font(Config.sysDefaultFontName, Font.PLAIN, Config.frameFontSize);
    JScrollPane messagePane = createScrollableText(message, textFont);
    messageArea = (JTextArea) messagePane.getViewport().getView();
    messageArea.setName("EngineFailedMessage.localFailure");
    messagePane.setPreferredSize(new Dimension(1, 92));
    messagePane
        .getAccessibleContext()
        .setAccessibleName(Lizzie.resourceBundle.getString("Leelaz.engineFailed"));
    root.add(messagePane, BorderLayout.NORTH);

    JPanel commandPanel = new JPanel(new BorderLayout(8, 0));
    JLabel lblEngineCmd =
        new JFontLabel(Lizzie.resourceBundle.getString("EngineFailedMessage.engineCmd"));
    commandPanel.add(lblEngineCmd, BorderLayout.WEST);
    JScrollPane commandPane = createScrollableText(displayedCommand, textFont);
    commandPane.setName("EngineFailedMessage.commandPane");
    commandPane.setPreferredSize(new Dimension(1, 112));
    commandPane.getAccessibleContext().setAccessibleName(lblEngineCmd.getText());
    commandPanel.add(commandPane, BorderLayout.CENTER);

    JPanel diagnosticPanel = new JPanel(new BorderLayout(0, 8));
    diagnosticPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

    summaryArea = new JTextArea();
    summaryArea.setName("EngineFailedMessage.diagnosticSummary");
    summaryArea.setEditable(false);
    summaryArea.setLineWrap(true);
    summaryArea.setWrapStyleWord(true);
    summaryArea.setFont(textFont);
    summaryArea.setOpaque(false);
    summaryArea.setBorder(BorderFactory.createEmptyBorder(2, 2, 2, 2));
    summaryArea
        .getAccessibleContext()
        .setAccessibleName(
            Lizzie.resourceBundle.getString("EngineFailedMessage.diagnosticSummary"));
    JScrollPane summaryPane =
        new JScrollPane(
            summaryArea,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
    summaryPane.setName("EngineFailedMessage.summaryPane");
    summaryPane.setPreferredSize(new Dimension(1, 86));
    summaryPane
        .getAccessibleContext()
        .setAccessibleName(
            Lizzie.resourceBundle.getString("EngineFailedMessage.diagnosticSummary"));
    diagnosticPanel.add(summaryPane, BorderLayout.CENTER);

    detailsPane = createScrollableText("", textFont);
    detailsPane.setName("EngineFailedMessage.detailsPane");
    detailsPane.setPreferredSize(new Dimension(1, 140));
    detailsPane
        .getAccessibleContext()
        .setAccessibleName(Lizzie.resourceBundle.getString("EngineFailedMessage.details"));
    detailsArea = (JTextArea) detailsPane.getViewport().getView();
    detailsArea.setName("EngineFailedMessage.detailsArea");
    diagnosticPanel.add(detailsPane, BorderLayout.SOUTH);

    root.add(commandPanel, BorderLayout.CENTER);
    diagnosticWindow =
        new JDialog(this, Lizzie.resourceBundle.getString("EngineFailedMessage.details"));
    diagnosticWindow.setName("EngineFailedMessage.diagnosticWindow");
    diagnosticWindow.setDefaultCloseOperation(JDialog.HIDE_ON_CLOSE);
    JPanel diagnosticContent = new JPanel(new BorderLayout(0, 8));
    diagnosticContent.add(diagnosticPanel, BorderLayout.CENTER);
    diagnosticWindow.setContentPane(diagnosticContent);

    JPanel footer = new JPanel(new BorderLayout(8, 0));
    JPanel legacyRow = new JPanel(new BorderLayout(8, 0));

    if (restartContribute) {
      JButton btnRestart =
          new JFontButton(Lizzie.resourceBundle.getString("EngineFailedMessage.btnRestart"));
      btnRestart.addActionListener(
          new ActionListener() {
            public void actionPerformed(ActionEvent e) {
              Lizzie.frame.startContributeEngine();
              setVisible(false);
            }
          });
      legacyRow.add(btnRestart, BorderLayout.EAST);
    }

    if (cmdDiagnosticCommand != null) {
      JButton btnRunInCmd =
          new JFontButton(Lizzie.resourceBundle.getString("EngineFailedMessage.btnRunInCmd"));
      btnRunInCmd.setForeground(Color.RED);
      btnRunInCmd.addActionListener(
          new ActionListener() {
            public void actionPerformed(ActionEvent e) {
              try {
                writeCmdDiagnosticFiles(Path.of("."), cmdDiagnosticCommand, isGtpEngine);
                new ProcessBuilder("powershell", "/c", "start", "dignostic.bat").start();
              } catch (IOException s) {
                // TODO Auto-generated catch block
                s.printStackTrace();
              }
            }
          });
      btnRunInCmd.setFocusPainted(false);
      btnRunInCmd.setMargin(new Insets(0, 0, 0, 0));
      btnRunInCmd.setContentAreaFilled(false);

      JLabel lblClick =
          new JFontLabel(Lizzie.resourceBundle.getString("EngineFailedMessage.lblClick"));
      JLabel lblRunInCmd =
          new JFontLabel(Lizzie.resourceBundle.getString("EngineFailedMessage.lblRunInCmd"));
      JPanel diagnosticActions = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
      diagnosticActions.add(lblClick);
      diagnosticActions.add(btnRunInCmd);
      diagnosticActions.add(lblRunInCmd);
      legacyRow.add(diagnosticActions, BorderLayout.CENTER);
    }

    JButton repairButton = null;
    if (shouldOfferTensorRtRepair(repairContext)) {
      repairButton = new JFontButton(tensorRtRepairActionLabel());
      repairButton
          .getAccessibleContext()
          .setAccessibleName(
              Lizzie.resourceBundle.getString(
                  "EngineFailedMessage.openTensorRtRepairAccessibleName"));
      repairButton
          .getAccessibleContext()
          .setAccessibleDescription(
              Lizzie.resourceBundle.getString(
                  "EngineFailedMessage.openTensorRtRepairAccessibleDescription"));
      repairButton.addActionListener(
          new ActionListener() {
            public void actionPerformed(ActionEvent e) {
              invokeTensorRtRepairAction();
            }
          });
      legacyRow.add(repairButton, restartContribute ? BorderLayout.WEST : BorderLayout.EAST);
    }
    this.repairContext = repairContext;
    this.tensorRtRepairButton = repairButton;

    footer.add(legacyRow, BorderLayout.CENTER);

    JPanel actionRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
    copyStatusLabel = new JFontLabel("");
    copyStatusLabel.setName("EngineFailedMessage.copyStatus");

    btnDetails = new JFontButton(Lizzie.resourceBundle.getString("EngineFailedMessage.details"));
    btnDetails.setName("EngineFailedMessage.details");
    btnDetails
        .getAccessibleContext()
        .setAccessibleName(Lizzie.resourceBundle.getString("EngineFailedMessage.details"));
    btnDetails.addActionListener(e -> showDetails());

    btnCopy = new JFontButton(Lizzie.resourceBundle.getString("EngineFailedMessage.copyError"));
    btnCopy.setName("EngineFailedMessage.copyError");
    btnCopy
        .getAccessibleContext()
        .setAccessibleName(Lizzie.resourceBundle.getString("EngineFailedMessage.copyError"));
    btnCopy.addActionListener(e -> copyErrorAction());

    btnExport =
        new JFontButton(Lizzie.resourceBundle.getString("EngineFailedMessage.exportDiagnostics"));
    btnExport.setName("EngineFailedMessage.exportDiagnostics");
    btnExport
        .getAccessibleContext()
        .setAccessibleName(
            Lizzie.resourceBundle.getString("EngineFailedMessage.exportDiagnostics"));
    btnExport.addActionListener(e -> exportDiagnosticsAction());
    actionRow.add(copyStatusLabel);
    actionRow.add(btnCopy);
    actionRow.add(btnExport);

    diagnosticContent.add(actionRow, BorderLayout.SOUTH);
    footer.add(btnDetails, BorderLayout.EAST);
    root.add(footer, BorderLayout.SOUTH);
    setContentPane(root);
    int minimumWidth =
        (Lizzie.config != null && Lizzie.config.isFrameFontSmall())
            ? 580
            : ((Lizzie.config != null && Lizzie.config.isFrameFontMiddle()) ? 660 : 730);
    int preferredHeight = cmdDiagnosticCommand != null ? 360 : restartContribute ? 340 : 320;
    Rectangle usableScreenBounds = usableScreenBounds();
    Dimension dialogSize =
        calculateDialogSize(
            message,
            displayedCommand,
            Config.frameFontSize,
            minimumWidth,
            preferredHeight,
            usableScreenBounds.getSize());
    setSize(dialogSize);
    setMinimumSize(
        new Dimension(Math.min(dialogSize.width, 480), Math.min(dialogSize.height, 260)));
    diagnosticWindow.setSize(
        Math.min(dialogSize.width, usableScreenBounds.width - SCREEN_MARGIN),
        Math.min(540, usableScreenBounds.height - SCREEN_MARGIN));
    diagnosticWindow.setMinimumSize(
        new Dimension(
            Math.min(diagnosticWindow.getWidth(), 480),
            Math.min(diagnosticWindow.getHeight(), 320)));
    setDisplayedDiagnostic(null);

    addWindowListener(
        new WindowAdapter() {
          @Override
          public void windowClosed(WindowEvent e) {
            stopRefreshTimer();
          }

          @Override
          public void windowClosing(WindowEvent e) {
            stopRefreshTimer();
          }
        });

    JRootPane rp = this.getRootPane();
    KeyStroke stroke = KeyStroke.getKeyStroke(KeyEvent.VK_E, 0);
    InputMap inputMap = rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
    inputMap.put(stroke, KeyEvent.VK_E);
    rp.getActionMap()
        .put(
            KeyEvent.VK_E,
            new AbstractAction() {
              public void actionPerformed(ActionEvent e) {
                Lizzie.frame.toggleGtpConsole();
              }
            });

    setLocationRelativeTo(Lizzie.frame != null ? Lizzie.frame : null);
    setBounds(clampDialogBounds(getBounds(), usableScreenBounds));
  }

  public boolean offersTensorRtRepair() {
    return tensorRtRepairButton != null;
  }

  public TensorRtRepairContext repairContext() {
    return repairContext;
  }

  public JButton tensorRtRepairButton() {
    return tensorRtRepairButton;
  }

  public boolean tensorRtRepairInvoked() {
    return tensorRtRepairInvoked;
  }

  boolean recordTensorRtRepairInvoked() {
    if (tensorRtRepairButton == null) {
      return false;
    }
    tensorRtRepairInvoked = true;
    return true;
  }

  void invokeTensorRtRepairAction() {
    if (!recordTensorRtRepairInvoked()) {
      return;
    }
    setVisible(false);
    if (Lizzie.frame != null) {
      Lizzie.frame.openKataGoAutoSetup(repairContext);
    }
  }

  public void bindStartupDiagnostic(EngineStartupDiagnostics.Attempt attempt) {
    bindStartupDiagnostic(attempt, null);
  }

  /** Local text belongs to this exact connection; copy, log and export use only its snapshot. */
  public void bindStartupDiagnostic(
      EngineStartupDiagnostics.Attempt attempt, Supplier<String> localFailureText) {
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> bindStartupDiagnostic(attempt, localFailureText));
      return;
    }
    this.boundAttempt = attempt;
    this.localFailureText = localFailureText;
    stopRefreshTimer();
    // Read the completion flag first so a final snapshot cannot be missed while stopping the timer.
    boolean collecting = attempt != null && attempt.collectingOutput();
    setDisplayedDiagnostic(attempt == null ? null : attempt.snapshotOrFallback(basicDiagnostic));
    refreshLocalFailureText();
    if (collecting) {
      refreshTimer = new Timer(150, e -> refreshFromBoundAttempt());
      refreshTimer.start();
    }
  }

  private void refreshFromBoundAttempt() {
    if (boundAttempt == null || !isVisible()) {
      stopRefreshTimer();
      return;
    }
    boolean collecting = boundAttempt.collectingOutput();
    EngineStartupDiagnostic latest = boundAttempt.snapshotOrFallback(basicDiagnostic);
    if (latest != displayedDiagnostic) setDisplayedDiagnostic(latest);
    refreshLocalFailureText();
    if (!collecting) stopRefreshTimer();
  }

  private void refreshLocalFailureText() {
    if (localFailureText == null) return;
    String text = redactSensitiveText(localFailureText.get());
    if (text != null && !text.equals(messageArea.getText())) {
      messageArea.setText(text);
      messageArea.setCaretPosition(0);
    }
  }

  private void setDisplayedDiagnostic(EngineStartupDiagnostic diagnostic) {
    EngineStartupDiagnostic effective = diagnostic != null ? diagnostic : this.basicDiagnostic;
    this.displayedDiagnostic = effective;
    summaryArea.setText(formatSummaryText(effective));
    detailsArea.setText(effective.shareText());
    detailsArea.setCaretPosition(0);
    summaryArea.setCaretPosition(0);
    revalidate();
    repaint();
  }

  private void stopRefreshTimer() {
    if (refreshTimer != null) {
      refreshTimer.stop();
      refreshTimer = null;
    }
  }

  @Override
  public void dispose() {
    stopRefreshTimer();
    super.dispose();
  }

  private void showDetails() {
    if (!diagnosticWindow.isVisible()) {
      diagnosticWindow.setLocationRelativeTo(this);
      diagnosticWindow.setBounds(
          clampDialogBounds(diagnosticWindow.getBounds(), usableScreenBounds()));
      diagnosticWindow.setVisible(true);
    }
    diagnosticWindow.toFront();
  }

  private void copyErrorAction() {
    refreshFromBoundAttempt();
    String copyText = this.displayedDiagnostic.shareText();
    try {
      ClipboardCopy.setContents(new StringSelection(copyText));
      copyStatusLabel.setText(Lizzie.resourceBundle.getString("EngineFailedMessage.copied"));
    } catch (Exception ex) {
      copyStatusLabel.setText(Lizzie.resourceBundle.getString("EngineFailedMessage.copyFailed"));
    }
  }

  private void exportDiagnosticsAction() {
    refreshFromBoundAttempt();
    EngineStartupDiagnostic failure = this.displayedDiagnostic;
    LoggingRuntime.current()
        .ifPresent(
            runtime -> DiagnosticsDialog.open(diagnosticWindow, runtime, Lizzie.config, failure));
  }

  static String formatSummaryText(EngineStartupDiagnostic diagnostic) {
    if (diagnostic == null) {
      return "";
    }
    JSONObject json = diagnostic.toJson();
    String unavailable =
        Lizzie.resourceBundle.getString("EngineFailedMessage.diagnostic.unavailable");
    String decimal = json.isNull("exitCode") ? unavailable : String.valueOf(json.opt("exitCode"));
    String hex = json.isNull("exitHex") ? unavailable : json.optString("exitHex", unavailable);
    String status = localizeReason(json.optString("statusName", "unavailable"));
    String attemptId = diagnostic.attemptId();
    String engineId = diagnostic.engineId();
    String rawOutcome = json.optString("outcome", "");
    String outcome = localizeOutcome(rawOutcome);

    String summaryLine =
        MessageFormat.format(
            Lizzie.resourceBundle.getString("EngineFailedMessage.diagnosticSummary"),
            decimal,
            hex,
            status,
            attemptId,
            engineId,
            outcome);
    String sourcesLine = formatSourcesText(json.optJSONObject("sources"));
    String findingsText = formatFindingsText(json.optJSONArray("findings"));
    StringBuilder rendered = new StringBuilder(summaryLine);
    if (!findingsText.isEmpty()) {
      rendered.append("\n\n").append(findingsText);
    }
    if (!sourcesLine.isEmpty()) {
      rendered.append("\n\n").append(sourcesLine);
    }
    return rendered.toString();
  }

  static String formatSourcesText(JSONObject sources) {
    if (sources == null || sources.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    sb.append(Lizzie.resourceBundle.getString("EngineFailedMessage.sources")).append(": ");
    boolean first = true;
    for (String key : sources.keySet()) {
      if (!first) {
        sb.append("; ");
      }
      first = false;
      JSONObject src = sources.getJSONObject(key);
      String state = src.optString("collectionState", "");
      String localizedState = localizeState(state);
      String reason = src.optString("terminalReason", "");
      sb.append(key).append(": ").append(localizedState);
      if (reason != null && !reason.isEmpty() && !"null".equalsIgnoreCase(reason)) {
        sb.append(" (").append(localizeReason(reason)).append(")");
      }
    }
    return sb.toString();
  }

  static String formatFindingsText(JSONArray findings) {
    if (findings == null || findings.isEmpty()) {
      return "";
    }
    ExportSanitizer sanitizer = new ExportSanitizer();
    StringBuilder rendered =
        new StringBuilder(Lizzie.resourceBundle.getString("EngineFailedMessage.findings"));
    int displayed = Math.min(findings.length(), MAX_SUMMARY_FINDINGS);
    for (int index = 0; index < displayed; index++) {
      JSONObject finding = findings.optJSONObject(index);
      if (finding == null) {
        continue;
      }
      rendered.append("\n\n").append(index + 1).append(". ");
      appendFindingField(
          rendered,
          "EngineFailedMessage.finding.dll",
          safeDllName(finding.optString("dll"), sanitizer));
      appendFindingField(
          rendered,
          "EngineFailedMessage.finding.outcome",
          localizeFindingOutcome(safeFindingText(finding.optString("outcome"), sanitizer)));
      appendFindingField(
          rendered,
          "EngineFailedMessage.finding.source",
          localizeFindingEvidence(safeFindingText(finding.optString("evidence"), sanitizer)));
      appendFindingField(
          rendered,
          "EngineFailedMessage.finding.detail",
          safeFindingText(finding.optString("detail"), sanitizer));
    }
    if (findings.length() > displayed) {
      rendered
          .append('\n')
          .append(
              MessageFormat.format(
                  Lizzie.resourceBundle.getString("EngineFailedMessage.finding.more"),
                  findings.length() - displayed));
    }
    return rendered.toString();
  }

  private static void appendFindingField(StringBuilder rendered, String labelKey, String value) {
    if (value == null || value.isEmpty() || "null".equalsIgnoreCase(value)) {
      return;
    }
    if (rendered.charAt(rendered.length() - 1) != ' ') {
      rendered.append("\n   ");
    }
    rendered.append(Lizzie.resourceBundle.getString(labelKey)).append(": ").append(value);
  }

  private static String safeDllName(String dll, ExportSanitizer sanitizer) {
    if (dll == null || dll.isEmpty() || "null".equalsIgnoreCase(dll)) {
      return "";
    }
    int separator = Math.max(dll.lastIndexOf('/'), dll.lastIndexOf('\\'));
    String basename = separator < 0 ? dll : dll.substring(separator + 1);
    return safeFindingText(basename, sanitizer);
  }

  private static String safeFindingText(String value, ExportSanitizer sanitizer) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    return boundedSummaryField(
        CONTROL_CHARACTERS.matcher(sanitizer.sanitizeText(value)).replaceAll(" "));
  }

  private static String boundedSummaryField(String value) {
    return ObservationText.boundedUtf8(value, MAX_SUMMARY_FIELD_BYTES, 1).trim();
  }

  private static String localizeFindingEvidence(String evidence) {
    if (evidence == null || evidence.isEmpty()) {
      return "";
    }
    String key = "EngineFailedMessage.evidence." + evidence;
    return Lizzie.resourceBundle.containsKey(key) ? Lizzie.resourceBundle.getString(key) : evidence;
  }

  private static String localizeFindingOutcome(String outcome) {
    if (outcome == null || outcome.isEmpty()) {
      return "";
    }
    String key = "EngineFailedMessage.outcome." + outcome;
    return Lizzie.resourceBundle.containsKey(key) ? Lizzie.resourceBundle.getString(key) : outcome;
  }

  private static String localizeOutcome(String outcome) {
    if (outcome == null || outcome.isEmpty()) {
      return "";
    }
    switch (outcome) {
      case "collecting":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.collecting");
      case "partial":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.partial");
      case "not-applicable":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.notApplicable");
      case "no-specific-dll-identified":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.noSpecificDll");
      default:
        return localizeReason(outcome);
    }
  }

  private static String localizeState(String state) {
    if (state == null || state.isEmpty()) {
      return "";
    }
    switch (state) {
      case "collecting":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.collecting");
      case "partial":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.partial");
      case "not-applicable":
        return Lizzie.resourceBundle.getString("EngineFailedMessage.notApplicable");
      default:
        return localizeReason(state);
    }
  }

  private static String localizeReason(String reason) {
    if (reason == null || reason.isEmpty()) {
      return "";
    }
    if ("not-applicable".equals(reason)) {
      return Lizzie.resourceBundle.getString("EngineFailedMessage.notApplicable");
    }
    String key = "EngineFailedMessage.diagnostic." + reason;
    return Lizzie.resourceBundle.containsKey(key) ? Lizzie.resourceBundle.getString(key) : reason;
  }

  static Dimension calculateDialogSize(
      String message,
      String command,
      int fontSize,
      int minimumWidth,
      int preferredHeight,
      Dimension usableScreen) {
    int usableWidth = Math.max(1, usableScreen == null ? 1280 : usableScreen.width);
    int usableHeight = Math.max(1, usableScreen == null ? 800 : usableScreen.height);
    int widthMargin = Math.min(SCREEN_MARGIN, Math.max(0, usableWidth / 4));
    int heightMargin = Math.min(SCREEN_MARGIN, Math.max(0, usableHeight / 4));
    int widthLimit = Math.max(1, usableWidth - widthMargin);
    int heightLimit = Math.max(1, usableHeight - heightMargin);
    int boundedMinimum = Math.min(Math.max(320, minimumWidth), widthLimit);
    int preferredWidth =
        Math.max(
            boundedMinimum,
            estimateTextWidth(
                (message == null ? "" : message) + "\n" + (command == null ? "" : command),
                fontSize));
    int width = Math.min(widthLimit, Math.min(MAX_DIALOG_WIDTH, preferredWidth));
    int height = Math.min(heightLimit, Math.max(260, preferredHeight));
    return new Dimension(width, height);
  }

  static JScrollPane createScrollableText(String text, Font font) {
    JTextArea area = new JTextArea(redactSensitiveText(text));
    area.setEditable(false);
    area.setLineWrap(true);
    area.setWrapStyleWord(true);
    if (font != null) {
      area.setFont(font);
    }
    area.setCaretPosition(0);
    return new JScrollPane(
        area, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
  }

  static String redactSensitiveText(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    return redactSensitiveRemainder(new PersistenceSanitizer().sanitize(text));
  }

  private static String redactSensitiveRemainder(String text) {
    int firstStart = Integer.MAX_VALUE;
    int valueStart = -1;
    String closingQuote = "";

    Matcher quotedAssignment = QUOTED_SENSITIVE_ASSIGNMENT_START.matcher(text);
    if (quotedAssignment.find()) {
      firstStart = quotedAssignment.start();
      valueStart = quotedAssignment.end();
      closingQuote = quotedAssignment.group(1);
    }

    Matcher assignment = SENSITIVE_ASSIGNMENT_START.matcher(text);
    if (assignment.find() && assignment.start() < firstStart) {
      firstStart = assignment.start();
      valueStart = assignment.end();
      closingQuote = "";
    }

    Matcher flag = SENSITIVE_FLAG_START.matcher(text);
    if (flag.find() && flag.start() < firstStart) {
      valueStart = flag.end();
      closingQuote = "";
    }

    if (valueStart < 0) {
      return text;
    }
    // Sensitive values are user-controlled and may contain whitespace, separators, quotes, or
    // line breaks. Once a sensitive assignment starts, keeping any later text can retain a secret
    // fragment or quote-comma/newline injection. Preserve the useful command prefix and key, then
    // deliberately over-redact the entire remainder.
    return text.substring(0, valueStart) + REDACTED_VALUE + closingQuote;
  }

  /** The command pane shows the same placeholder as every other view of a hidden command. */
  static String displayedCommand(String command, EngineCommandVisibility visibility) {
    return visibility.isHidden() ? Lizzie.resourceBundle.getString("Leelaz.encryption") : command;
  }

  static void writeCmdDiagnosticFiles(Path directory, String approvedCommand, boolean isGtpEngine)
      throws IOException {
    List<String> lines = new ArrayList<>();
    // Files.write uses UTF-8. Select it before CMD reads any localized text or engine arguments.
    lines.add("CHCP 65001");
    if (isGtpEngine) {
      Files.write(directory.resolve("test_commands.txt"), List.of(
          "name", "version", "time_settings 0 2 1", "genmove b", "lz-genmove_analyze w 100", "showboard"));
      lines.add("@echo " + Lizzie.resourceBundle.getString("EngineFailedMessage.batTips"));
      lines.add(approvedCommand + " < test_commands.txt");
    } else {
      lines.add(approvedCommand);
    }
    lines.add("pause");
    Files.write(directory.resolve("dignostic.bat"), lines);
  }

  /**
   * The line written to {@code dignostic.bat}, or null when no diagnostic file may be written.
   * Both the configured command and the prepared argv supplied by the caller must use the
   * supported native launch form. This is not a snapshot of runtime-added engine options.
   * Known SSH and indirect launchers are not decoded recursively for this optional diagnostic.
   * The caller's refusal and the owner's hidden-command policy always take precedence.
   */
  static String cmdDiagnosticBatchLine(
      List<String> commands,
      String fallbackCommand,
      EngineCommandVisibility visibility,
      boolean allowedByCaller) {
    if (!allowedByCaller
        || visibility.isHidden()
        || (fallbackCommand != null && fallbackCommand.startsWith("encryption||"))) {
      return null;
    }
    List<String> configured = Utils.splitCommand(fallbackCommand);
    List<String> launched =
        commands == null || commands.isEmpty() ? configured : new ArrayList<>(commands);
    if (!isDirectCmdDiagnostic(launched)
        || (!configured.isEmpty() && !isDirectCmdDiagnostic(configured))) {
      return null;
    }
    return buildDiagnosticCommand(launched);
  }

  private static boolean isDirectCmdDiagnostic(List<String> arguments) {
    if (arguments == null || arguments.isEmpty() || arguments.get(0) == null) return false;
    String executable = arguments.get(0).replace('\\', '/');
    // A drive prefix without a root depends on CMD's per-drive working directory.
    if (executable.length() >= 2 && executable.charAt(1) == ':' && !executable.startsWith("/", 2)) {
      return false;
    }
    String name = executable.substring(executable.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    // A qualified path must include its extension: "C:\\Program Files\\ssh.exe" split at the
    // first space must not be mistaken for a local executable named "C:\\Program".
    if (name.endsWith(".exe")) name = name.substring(0, name.length() - 4);
    else if (!executable.matches("[\\p{L}\\p{N}_-]+")) return false;
    return !name.isEmpty()
        && !EngineThreadPolicy.isRemoteManaged(arguments)
        && !CommandLaunchHelper.isIndirectLauncher(arguments.get(0))
        && !CMD_DIAGNOSTIC_FORWARDERS.contains(name)
        && !CMD_INTERNAL_COMMANDS.contains(name)
        && !WSL_DISTRIBUTION_LAUNCHER.matcher(name).matches();
  }

  /** A redacted command would not reproduce the failure, so it is never executed in a batch. */
  private static String buildDiagnosticCommand(List<String> arguments) {
    StringBuilder line = new StringBuilder();
    for (int index = 0; index < arguments.size(); index++) {
      String argument = arguments.get(index);
      if (argument == null) return null;
      // Quotes require additional CMD parsing beyond this supported form. Delayed expansion and
      // control characters can change the program or start another command.
      for (int i = 0; i < argument.length(); i++) {
        char value = argument.charAt(i);
        if (value == '"' || value == '!' || (value != '\t' && Character.isISOControl(value))) {
          return null;
        }
      }
      if (index > 0) line.append(' ');
      // ProcessBuilder's native Windows launch appends .exe to a bare program name; CMD also
      // searches scripts. Spell the extension out so the diagnostic cannot select a .cmd/.bat.
      if (index == 0 && argument.matches("[\\p{L}\\p{N}_-]+")) argument += ".exe";
      String text = argument.replace("%", "%%");
      String triggers = index == 0 ? " \t&|<>^(),;=/@" : " \t&|<>^(),;=";
      boolean quote = text.isEmpty();
      for (int i = 0; i < text.length(); i++) quote |= triggers.indexOf(text.charAt(i)) >= 0;
      if (quote) {
        line.append('"').append(text);
        for (int i = text.length() - 1; i >= 0 && text.charAt(i) == '\\'; i--) line.append('\\');
        line.append('"');
      } else {
        line.append(text);
      }
    }
    String commandLine = line.toString();
    String original = String.join(" ", arguments);
    return isSafeCmdDiagnosticText(original) && isSafeCmdDiagnosticText(commandLine)
        ? commandLine
        : null;
  }

  private static boolean isSafeCmdDiagnosticText(String text) {
    String inspected = redactSensitiveText(text);
    // The sanitizer also canonicalizes harmless path backslashes and encoded syntax. Only an
    // actual redaction or an inconclusive inspection vetoes the original command. Never execute
    // the canonicalized/partly redacted view instead of the encoded original arguments.
    return !inspected.contains(REDACTED_VALUE)
        && !inspected.contains(PersistenceSanitizer.FAILURE_MARKER);
  }

  static Rectangle calculateUsableBounds(Rectangle screenBounds, Insets insets) {
    Rectangle bounds = screenBounds == null ? new Rectangle(0, 0, 1280, 800) : screenBounds;
    Insets safeInsets = insets == null ? new Insets(0, 0, 0, 0) : insets;
    return new Rectangle(
        bounds.x + safeInsets.left,
        bounds.y + safeInsets.top,
        Math.max(1, bounds.width - safeInsets.left - safeInsets.right),
        Math.max(1, bounds.height - safeInsets.top - safeInsets.bottom));
  }

  static Rectangle clampDialogBounds(Rectangle dialogBounds, Rectangle usableBounds) {
    Rectangle available = usableBounds == null ? new Rectangle(0, 0, 1280, 800) : usableBounds;
    Rectangle proposed =
        dialogBounds == null ? new Rectangle(available.x, available.y, 1, 1) : dialogBounds;
    int width = Math.min(Math.max(1, proposed.width), Math.max(1, available.width));
    int height = Math.min(Math.max(1, proposed.height), Math.max(1, available.height));
    int maximumX = available.x + available.width - width;
    int maximumY = available.y + available.height - height;
    int x = Math.max(available.x, Math.min(proposed.x, maximumX));
    int y = Math.max(available.y, Math.min(proposed.y, maximumY));
    return new Rectangle(x, y, width, height);
  }

  private static int estimateTextWidth(String text, int fontSize) {
    int longestLine = 0;
    for (String line : text.split("\\R", -1)) {
      longestLine = Math.max(longestLine, line.codePointCount(0, line.length()));
    }
    double averageGlyphWidth = Math.max(7.0, Math.max(1, fontSize) * 0.62);
    return 48 + (int) Math.ceil(Math.min(longestLine, 500) * averageGlyphWidth);
  }

  private Rectangle usableScreenBounds() {
    if (GraphicsEnvironment.isHeadless()) {
      return new Rectangle(0, 0, 1280, 800);
    }
    GraphicsConfiguration configuration =
        Lizzie.frame == null ? null : Lizzie.frame.getGraphicsConfiguration();
    if (configuration == null) {
      configuration = getGraphicsConfiguration();
    }
    if (configuration == null) {
      configuration =
          GraphicsEnvironment.getLocalGraphicsEnvironment()
              .getDefaultScreenDevice()
              .getDefaultConfiguration();
    }
    Rectangle bounds = configuration.getBounds();
    Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(configuration);
    return calculateUsableBounds(bounds, insets);
  }

}
