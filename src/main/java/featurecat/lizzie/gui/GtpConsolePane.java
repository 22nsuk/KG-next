package featurecat.lizzie.gui;

import featurecat.lizzie.Config;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.enginegame.EngineGamePresentation;
import featurecat.lizzie.enginegame.EngineGameSnapshot;
import featurecat.lizzie.logging.ObservationText;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.Stone;
import featurecat.lizzie.util.DocType;
import featurecat.lizzie.util.Utils;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.ResourceBundle;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.text.AttributeSet;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import org.json.JSONArray;

public class GtpConsolePane extends JDialog {
  private final ResourceBundle resourceBundle = Lizzie.resourceBundle;
  private static final Pattern CONSOLE_VERTEX =
      Pattern.compile("([A-HJ-Z]+)([0-9]+)", Pattern.CASE_INSENSITIVE);

  private static final Pattern CONSOLE_INTEGER = Pattern.compile("[+]?[0-9]+");
  private static final Pattern CONSOLE_NUMBER =
      Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");

  // private int scrollLength = 0;
  private JScrollPane scrollPane;
  public JIMSendTextPane console;
  public final JFontTextField txtCommand = new JFontTextField();
  public JButton send;
  private JFontLabel lblCommand = new JFontLabel();
  private JPanel pnlCommand = new JPanel();
  private GtpConsoleUpdatePump updatePump;
  // private int checkCount = 0;
  private Font gtpFont;
  private GtpConsoleBuffer consoleBuffer;
  private int max_length = 30000;
  // EDT-owned submissions wait for admission, never for engine output or acknowledgement.
  private ArrayDeque<ConsoleCommand> pendingCommands;
  private ConsoleCommand admittingCommand;
  private boolean disposed;

  private record ConsoleCommand(
      String text, Leelaz engine, long generation, Object incarnation, Board board,
      Leelaz.CustomPdaTarget pdaTarget) {
    private boolean isCurrent() {
      return engine != null
          && generation >= 0
          && Lizzie.leelaz == engine
          && Lizzie.capturePrimaryEngineGenerationSnapshot(engine) == generation
          && engine.engineIncarnationSnapshot() == incarnation
          && Lizzie.board == board;
    }
  }

  /** Creates a Gtp Console Window */
  public GtpConsolePane(Window owner) {
    super(owner);
    setTitle(resourceBundle.getString("GtpConsolePane.title"));
    try {
      gtpFont =
          Font.createFont(
              Font.TRUETYPE_FONT,
              Thread.currentThread()
                  .getContextClassLoader()
                  .getResourceAsStream("fonts/SourceCodePro-Regular.ttf"));

      gtpFont = gtpFont.deriveFont(Font.PLAIN, Config.frameFontSize);
    } catch (IOException | FontFormatException e) {
      e.printStackTrace();
      gtpFont = new Font(Font.MONOSPACED, Font.PLAIN, Config.frameFontSize);
    }
    consoleBuffer = new GtpConsoleBuffer();
    boolean persisted =
        Lizzie.config.persistedUi != null
            && Lizzie.config.persistedUi.optJSONArray("gtp-console-position") != null
            && Lizzie.config.persistedUi.optJSONArray("gtp-console-position").length() == 4;
    if (persisted) {
      JSONArray pos = Lizzie.config.persistedUi.getJSONArray("gtp-console-position");
      this.setBounds(pos.getInt(0), pos.getInt(1), pos.getInt(2), pos.getInt(3));
      Dimension screensize = Toolkit.getDefaultToolkit().getScreenSize();
      int width = (int) screensize.getWidth();
      int height = (int) screensize.getHeight();
      if (pos.getInt(0) >= width || pos.getInt(1) >= height) this.setLocation(0, 0);
    } else {
      Dimension screensize = Toolkit.getDefaultToolkit().getScreenSize();
      setBounds((int) screensize.getWidth() - 400, (int) screensize.getHeight() - 700, 400, 650);
    }
    console = new JIMSendTextPane(false);
    console.setBorder(BorderFactory.createEmptyBorder());
    console.setEditable(false);
    console.setBackground(Color.BLACK);
    console.setForeground(Color.LIGHT_GRAY);
    console.setFont(gtpFont);
    scrollPane = new JScrollPane();
    scrollPane.setBorder(BorderFactory.createEmptyBorder());
    txtCommand.setBackground(Color.DARK_GRAY);
    txtCommand.setForeground(Color.WHITE);
    lblCommand.setFont(new Font(Config.sysDefaultFontName, Font.BOLD, 11));
    lblCommand.setOpaque(true);
    lblCommand.setBackground(Color.DARK_GRAY);
    lblCommand.setForeground(Color.WHITE);
    lblCommand.setText("GTP>");
    AccessibilitySupport.labelFor(
        lblCommand,
        txtCommand,
        resourceBundle.getString("GtpConsolePane.title")
            + " - "
            + resourceBundle.getString("GtpConsolePane.send"));
    pnlCommand.setLayout(new BorderLayout(0, 0));
    pnlCommand.add(lblCommand, BorderLayout.WEST);

    pnlCommand.add(txtCommand);

    getContentPane()
        .addKeyListener(
            new KeyAdapter() {
              public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_E) {
                  Lizzie.frame.toggleGtpConsole();
                }
              }
            });
    console.addKeyListener(
        new KeyAdapter() {
          public void keyPressed(KeyEvent e) {
            if (e.getKeyCode() == KeyEvent.VK_E) {
              Lizzie.frame.toggleGtpConsole();
            }
          }
        });

    JPanel buttonPane = new JPanel();
    JButton clear = new JButton(resourceBundle.getString("GtpConsolePane.clear"));
    clear.setFocusable(false);
    clear.setFocusable(false);
    clear.setMargin(new Insets(0, 5, 0, 5));
    clear.addActionListener(
        new ActionListener() {
          @Override
          public void actionPerformed(ActionEvent e) {
            console.setText("");
          }
        });

    JButton commands = new JButton(resourceBundle.getString("GtpConsolePane.commands"));
    commands.setFocusable(false);
    commands.setFocusable(false);
    commands.setMargin(new Insets(0, 0, 0, 0));
    commands.addActionListener(
        new ActionListener() {
          @Override
          public void actionPerformed(ActionEvent e) {
            openCommands();
          }
        });
    send = new JButton(resourceBundle.getString("GtpConsolePane.send"));
    send.addActionListener(e -> postCommand(e));
    buttonPane.setLayout(new GridLayout(1, 3, 0, 0));
    send.setMargin(new Insets(0, 5, 0, 5));
    send.setFocusable(false);
    buttonPane.add(send);
    buttonPane.add(commands);
    buttonPane.add(clear);
    pnlCommand.add(buttonPane, BorderLayout.EAST);
    getContentPane().add(scrollPane, BorderLayout.CENTER);
    getContentPane().add(pnlCommand, BorderLayout.SOUTH);
    scrollPane.setViewportView(console);
    getRootPane().setBorder(BorderFactory.createEmptyBorder());
    txtCommand.addActionListener(e -> postCommand(e));
    AccessibilitySupport.applyToTree(this);
    AccessibilitySupport.installEscapeAction(
        getRootPane(), this, () -> Lizzie.frame.toggleGtpConsole());
    this.addWindowListener(
        new WindowAdapter() {
          public void windowClosing(WindowEvent e) {
            Lizzie.frame.toggleGtpConsole();
          }
        });
    updatePump =
        new GtpConsoleUpdatePump(
            consoleBuffer,
            doc -> {
              addDocs(doc);
              checkConsole();
            },
            this::refreshLoadingComment);
    updatePump.start();
  }

  @Override
  public void dispose() {
    disposed = true;
    if (pendingCommands != null) pendingCommands.clear();
    if (updatePump != null) updatePump.close();
    super.dispose();
  }

  public void openCommands() {
    // TODO Auto-generated method stub
    if (Lizzie.leelaz.commandLists.isEmpty()) {
      Utils.showMsg(resourceBundle.getString("GtpConsolePane.noCommands"));
      return;
    }
    FastCommands fastCommands = new FastCommands(this);
    fastCommands.setVisible(true);
  }

  private void addDocs(DocType doc) {
    SimpleAttributeSet attrSet = new SimpleAttributeSet();
    StyleConstants.setForeground(attrSet, doc.contentColor);
    if (doc.isCommand) {
      StyleConstants.setFontFamily(attrSet, Lizzie.config.uiFontName);
    }
    StyleConstants.setFontSize(attrSet, doc.fontSize);
    String insertContent =
        ObservationText.boundedUtf8(
            doc.content, max_length / 10, ObservationText.RAW_EVENT_MAX_LINES);
    insert(insertContent, attrSet);
    console.setCaretPosition(console.getDocument().getLength());
  }

  private void setDocs(String str, Color col, boolean isCommand, int fontSize) {
    DocType doc = new DocType();
    doc.content = str;
    doc.contentColor = col;
    doc.isCommand = isCommand;
    doc.fontSize = fontSize;
    consoleBuffer().offer(doc);
  }

  private void checkConsole() {
    Document doc = console.getDocument();
    int length = doc.getLength();
    try {
      if (length > max_length) {
        doc.remove(0, length - max_length / 2);
      }
    } catch (BadLocationException e) {
      // TODO Auto-generated catch block
      e.printStackTrace();
    }
  }

  private void insert(String str, AttributeSet attrSet) {
    Document doc = console.getDocument();
    try {
      doc.insertString(doc.getLength(), str, attrSet);
    } catch (BadLocationException e) {
      // TODO Auto-generated catch block
      e.printStackTrace();
    }
  }

  private void refreshLoadingComment() {
    EngineGameSnapshot snapshot = EngineGamePresentation.current();
    Leelaz blackEngine = EngineGamePresentation.blackEngine(snapshot);
    Leelaz whiteEngine = EngineGamePresentation.whiteEngine(snapshot);
    if (Lizzie.frame != null
        && ((Lizzie.leelaz != null && !Lizzie.leelaz.isLoaded())
            || (snapshot.starting()
                && (whiteEngine == null
                    || !whiteEngine.isLoaded()
                    || blackEngine == null
                    || !blackEngine.isLoaded())))) {
      Lizzie.frame.setCommentEditable(false);
      Lizzie.frame.appendComment();
    }
  }

  private GtpConsoleBuffer consoleBuffer() {
    GtpConsoleBuffer buffer = consoleBuffer;
    if (buffer == null) {
      buffer = new GtpConsoleBuffer();
      consoleBuffer = buffer;
    }
    return buffer;
  }

  //  public void checkConsole() {
  //    if (console.getText().length() > 5000) {
  //      console.setText(
  //          console
  //              .getText()
  //              .substring(console.getText().length()/2, console.getText().length()));
  //      //console.setCaretPosition(console.getDocument().getLength());
  //    }
  //  }

  public void addCommandForEngineGame(
      String command, int commandNumber, String engineName, boolean isBlack) {
    if (command == null || command.trim().length() == 0) {
      return;
    }
    setDocs(
        (isBlack ? "○" : "●") + engineName + "> " + command + "\n",
        Color.WHITE,
        true,
        Config.frameFontSize);
  }

  public void addCommand(String command, int commandNumber, String engineName) {
    if (command == null || command.trim().length() == 0) {
      return;
    }
    setDocs(engineName + "> " + command + "\n", Color.WHITE, true, Config.frameFontSize);
  }


  public void addLineReadBoard(String line) {
    if (line == null || line.trim().length() == 0) {
      return;
    }
    setDocs(" " + line, Color.ORANGE, false, Config.frameFontSize);
  }

  public void addLine(String line) {
    if (line == null || line.trim().length() == 0) {
      return;
    }
    setDocs(" " + line, Color.GREEN, false, Config.frameFontSize);
  }

  public void addLineEstimate(String line) {
    if (line == null || line.trim().length() == 0) {
      return;
    }
    setDocs(" " + line, Color.GRAY, false, Config.frameFontSize);
  }

  private void postCommand(ActionEvent e) {
    if (txtCommand.getText() == null || txtCommand.getText().trim().isEmpty()) {
      return;
    }
    if (Lizzie.leelaz != null && !Lizzie.leelaz.hasGtpCapability()) {
      addLine(resourceBundle.getString("Benchmark.gtpUnavailable") + "\n");
      return;
    }
    String command = txtCommand.getText().trim();
    txtCommand.setText("");

    Leelaz source = Lizzie.leelaz;
    if (source == null || disposed) return;
    long generation = Lizzie.capturePrimaryEngineGenerationSnapshot(source);
    Object incarnation = source.engineIncarnationSnapshot();
    String verb = command.split("\\s+", 2)[0];
    Leelaz.CustomPdaTarget pdaTarget =
        verb.equalsIgnoreCase("pda") || verb.equalsIgnoreCase("dympdacap")
            ? source.captureConsolePdaTarget(generation, incarnation) : null;
    if (pendingCommands == null) pendingCommands = new ArrayDeque<>();
    pendingCommands.addLast(new ConsoleCommand(
        command, source, generation, incarnation, Lizzie.board, pdaTarget));
    drainPendingCommands();
  }

  private void drainPendingCommands() {
    while (!disposed && admittingCommand == null && !pendingCommands.isEmpty()) {
      ConsoleCommand submission = pendingCommands.removeFirst();
      if (!submission.isCurrent()) {
        addErrorLine("GTP command cancelled because its engine or board changed: " + submission.text);
        continue;
      }
      admittingCommand = submission;
      boolean asynchronous = false;
      try {
        asynchronous = executeCommand(submission);
      } finally {
        if (!asynchronous) {
          admittingCommand = null;
          // A synchronous command failure must not strand subsequent submissions.
          if (!pendingCommands.isEmpty()) SwingUtilities.invokeLater(this::drainPendingCommands);
        }
      }
    }
  }

  /** Returns true only when the admission continuation owns advancement of the submission queue. */
  private boolean executeCommand(ConsoleCommand submission) {
    Leelaz source = submission.engine;
    String command = submission.text;
    String commandToLower = command.toLowerCase(Locale.ROOT);
    String[] moveParams = command.split("\\s+");
    String commandName = moveParams[0].toLowerCase(Locale.ROOT);

    if (EngineGamePresentation.current().startingOrPlaying()) {
      this.setDocs(
          resourceBundle.getString("GtpConsolePane.isEngineGame") + "\r\n",
          new Color(255, 255, 0),
          false,
          Config.frameFontSize);
      return false;
    }

    if (source != null) {
      if ("play".equals(commandName)) {
        if (!playConsoleMove(moveParams)) wrongParameters();
      } else if ("genmove".equals(commandName)) {
        Stone color = moveParams.length == 2 ? consoleColor(moveParams[1]) : Stone.EMPTY;
        if (color == Stone.EMPTY) {
          wrongParameters();
        } else if (!source.isThinking) {
          source.genmove(color == Stone.BLACK ? "b" : "w", true);
        }
      } else if ("showboard".equals(commandName)) {
        if (moveParams.length != 1) wrongParameters();
        else if (source.sendRawConsoleCommand(commandName) && source.isPondering()) {
          source.ponder();
        }
      } else if ("clear_board".equals(commandName)) {
        if (moveParams.length != 1) wrongParameters();
        else {
          Lizzie.board.clear(false);
          Lizzie.frame.refresh();
        }
      } else if ("heatmap".equals(commandName)) {
        if (moveParams.length != 1) wrongParameters();
        else source.toggleHeatmap(false);
      } else if (commandToLower.startsWith("kata-raw")) {
        if (source.sendRawConsoleCommand(command)) {
        source.setHeatmap();
        }
      } else if ("boardsize".equals(commandName)
          || "rectangular_boardsize".equals(commandName)) {
        if (!resizeFromConsole(moveParams)) wrongParameters();
      } else if ("komi".equals(commandName)) {
        OptionalDouble value = consoleNumber(moveParams);
        if (value.isEmpty() || !Float.isFinite((float) value.getAsDouble())) {
          wrongParameters();
        } else if (source.sendRawConsoleCommand("komi " + value.getAsDouble())) {
          Lizzie.board.getHistory().getGameInfo().setKomi(value.getAsDouble());
          Lizzie.board.getHistory().getGameInfo().changeKomi();
          if (LizzieFrame.toolbar != null && LizzieFrame.toolbar.setkomi != null)
            LizzieFrame.toolbar.setkomi.textFieldKomi.setText(String.valueOf(value.getAsDouble()));
          Lizzie.board.clearBestMovesAfter(Lizzie.board.getHistory().getStart());
          if (source.isPondering()) source.ponder();
        }
      } else if ("undo".equals(commandName)) {
        if (moveParams.length != 1) {
          wrongParameters();
        } else if (!Lizzie.board.previousMove(true)) {
          setDocs(
              resourceBundle.getString("GtpConsolePane.wrongPrevious") + "\r\n",
              new Color(255, 255, 0),
              false,
              Config.frameFontSize);
        }
      } else if ("pda".equals(commandName) || "dympdacap".equals(commandName)) {
        OptionalDouble value = consoleNumber(moveParams);
        if (value.isEmpty()) {
          wrongParameters();
        } else {
          boolean dynamic = "dympdacap".equals(commandName);
          double pda = value.getAsDouble();
          CompletableFuture<Boolean> admission;
          try {
            admission = submission.engine.sendConsolePdaAsync(
                pda, dynamic, submission.pdaTarget);
          } catch (RuntimeException failure) {
            admission = CompletableFuture.failedFuture(failure);
          }
          admission.whenComplete((accepted, failure) -> SwingUtilities.invokeLater(
              () -> finishPdaAdmission(submission, pda, dynamic, accepted, failure)));
          return true;
        }
      } else if ("getpda".equals(commandName) || "getdympdacap".equals(commandName)) {
        if (moveParams.length != 1) wrongParameters();
        else if (source.sendRawConsoleCommand(commandName) && source.isPondering())
          source.ponder();
      } else {
        source.sendRawConsoleCommand(command);
      }
    }
    return false;
  }

  private void finishPdaAdmission(
      ConsoleCommand submission, double pda, boolean dynamic, Boolean accepted, Throwable failure) {
    boolean resumingAnalysis = false;
    try {
      if (disposed) return;
      if (failure != null) {
        addErrorLine("Failed to admit GTP command '" + submission.text + "': "
            + String.valueOf(failure.getMessage()));
      } else if (!Boolean.TRUE.equals(accepted)) {
        addErrorLine("GTP command was not admitted: " + submission.text);
      } else if (submission.isCurrent()) {
        if (LizzieFrame.menu != null) {
          if (LizzieFrame.menu.txtPDA != null)
            LizzieFrame.menu.txtPDA.setText(dynamic ? "0.000" : String.valueOf(pda));
          if (LizzieFrame.menu.setPda != null) {
            LizzieFrame.menu.setPda.updateEngineValues(
                submission.engine, submission.incarnation,
                dynamic ? null : String.valueOf(pda), dynamic ? String.valueOf(pda) : null);
          }
        }
        if (submission.engine.isPondering()) {
          CompletableFuture<Void> resumption;
          try {
            resumption = submission.engine.resumeConsolePonderAsync(submission.pdaTarget);
          } catch (RuntimeException resumeFailure) {
            resumption = CompletableFuture.failedFuture(resumeFailure);
          }
          resumption.whenComplete((ignored, resumeFailure) -> SwingUtilities.invokeLater(() -> {
                try {
                  if (!disposed && resumeFailure != null) {
                    addErrorLine("Failed to resume analysis after GTP command '" + submission.text
                        + "': " + String.valueOf(resumeFailure.getMessage()));
                  }
                } finally {
                  finishConsoleCommand();
                }
              }));
          resumingAnalysis = true;
        }
      }
    } finally {
      if (!resumingAnalysis) finishConsoleCommand();
    }
  }

  private void finishConsoleCommand() {
    admittingCommand = null;
    drainPendingCommands();
  }

  private boolean resizeFromConsole(String[] params) {
    if (params.length != 2 && params.length != 3) return false;
    // Preserve square and rectangular boards, without guessing a particular engine's size limit.
    if (!CONSOLE_INTEGER.matcher(params[1]).matches()
        || (params.length == 3 && !CONSOLE_INTEGER.matcher(params[2]).matches())) return false;
    int width;
    int height;
    try {
      width = Integer.parseInt(params[1]);
      height = params.length == 3 ? Integer.parseInt(params[2]) : width;
    } catch (NumberFormatException invalidSize) {
      return false;
    }
    if (!Board.isValidBoardSize(width, height)) return false;
    Lizzie.board.reopen(width, height);
    return true;
  }

  private static OptionalDouble consoleNumber(String[] params) {
    if (params.length != 2 || !CONSOLE_NUMBER.matcher(params[1]).matches())
      return OptionalDouble.empty();
    try {
      double value = Double.parseDouble(params[1]);
      return Double.isFinite(value) ? OptionalDouble.of(value) : OptionalDouble.empty();
    } catch (NumberFormatException invalidNumber) {
      return OptionalDouble.empty();
    }
  }

  private static Stone consoleColor(String value) {
    switch (value.toLowerCase(Locale.ROOT)) {
      case "b":
      case "black":
        return Stone.BLACK;
      case "w":
      case "white":
        return Stone.WHITE;
      default:
        return Stone.EMPTY;
    }
  }

  private boolean playConsoleMove(String[] params) {
    if (params.length != 3) return false;
    Stone color = consoleColor(params[1]);
    if (color == Stone.EMPTY) return false;
    // Board.place uses the parent's turn to decide whether a human-game move reaches the
    // engine. Reject moves outside that contract instead of advancing only the GUI history.
    if (Lizzie.frame.isPlayingAgainstLeelaz
        && (Lizzie.frame.playerIsBlack != Lizzie.board.getData().blackToPlay
            || Lizzie.frame.playerIsBlack != (color == Stone.BLACK))) return false;
    if ("pass".equalsIgnoreCase(params[2])) {
      Lizzie.board.pass(color);
      return true;
    }
    Matcher vertex = CONSOLE_VERTEX.matcher(params[2]);
    if (!vertex.matches()) return false;
    // Board.asCoordinates intentionally repairs oversized rows for other callers. Console input
    // must be validated as written, not silently shortened into a different move (e.g. A50 -> A5).
    int row;
    try {
      row = Integer.parseInt(vertex.group(2));
    } catch (NumberFormatException invalidRow) {
      return false;
    }
    if (row < 1 || row > Board.boardHeight) return false;
    Optional<int[]> coordinates = Board.asCoordinates(params[2]);
    if (!coordinates.isPresent()) return false;
    int[] point = coordinates.get();
    if (!Board.isValid(point[0], point[1])) return false;
    if (!Board.coordsAsName(point[0]).equalsIgnoreCase(vertex.group(1))) return false;
    // Use the explicit-color API: a rejected move must not change the current node's turn.
    Lizzie.board.place(point[0], point[1], color);
    return true;
  }

  private void wrongParameters() {
    setDocs(
        resourceBundle.getString("GtpConsolePane.wrongParameters") + "\r\n",
        new Color(255, 255, 0),
        false,
        Config.frameFontSize);
  }

  public void addErrorLine(String line) {
    // TODO Auto-generated method stub
    setDocs(line, new Color(255, 0, 0), false, Config.frameFontSize);
  }

  public void setViewEnd() {
    // TODO Auto-generated method stub
    Color cl = console.getSelectionColor();
    console.setSelectionColor(new Color(0, 0, 0, 0));
    console.selectAll();
    console.setSelectionColor(cl);
    getContentPane().requestFocus();
  }
}
