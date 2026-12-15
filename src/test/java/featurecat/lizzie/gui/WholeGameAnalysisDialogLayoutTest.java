package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.AnalysisProvenance;
import featurecat.lizzie.analysis.AnalysisMoveRestrictions;
import featurecat.lizzie.analysis.AutomaticQuickAnalysisTask;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.ForegroundRestoreResult;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.analysis.WholeGameAnalysisOptions;
import featurecat.lizzie.analysis.WholeGameAnalysisSession;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.SGFParser;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Robot;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class WholeGameAnalysisDialogLayoutTest {
  @Test
  void runningMetadataFitsTheInitialDialogWithoutAnOrdinaryScrollbar() throws Exception {
    Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
    ResourceBundle previous = Lizzie.resourceBundle;
    AtomicReference<WholeGameAnalysisDialog> shown = new AtomicReference<>();
    try {
      Lizzie.resourceBundle =
          ResourceBundle.getBundle("l10n.DisplayStrings", Locale.SIMPLIFIED_CHINESE);
      SwingUtilities.invokeAndWait(
          () -> {
            shown.set(new WholeGameAnalysisDialog(null));
            shown.get().showOnScreen();
          });
      // On X11, pack() can use provisional decoration insets until the window is mapped.
      waitOnEdt(shown.get()::isFocused);
      new Robot().waitForIdle();

      AtomicReference<Throwable> failure = new AtomicReference<>();
      SwingUtilities.invokeAndWait(
          () -> {
            try {
              WholeGameAnalysisDialog dialog = shown.get();
              JLabel progress =
                  (JLabel) findByName(dialog.getContentPane(), "wholeGameProgressText");
              JLabel mode = (JLabel) findByName(dialog.getContentPane(), "wholeGameMode");
              JLabel remaining =
                  (JLabel) findByName(dialog.getContentPane(), "wholeGameRemaining");
              JScrollPane scrollPane =
                  (JScrollPane) findByName(dialog.getContentPane(), "wholeGameScrollPane");
              progress.setText("已完成 1234 / 2345 个局面 · 当前计算量 5000");
              mode.setText(Lizzie.resourceBundle.getString("WholeGameAnalysis.mode.local"));
              remaining.setText(
                  java.text.MessageFormat.format(
                      Lizzie.resourceBundle.getString("WholeGameAnalysis.remaining"), "12:34"));
              layoutTree(dialog.getContentPane());
              scrollPane.doLayout();

              assertFalse(scrollPane.getVerticalScrollBar().isVisible());
              assertTextFits(progress, Locale.SIMPLIFIED_CHINESE);
              assertTextFits(mode, Locale.SIMPLIFIED_CHINESE);
              assertTextFits(remaining, Locale.SIMPLIFIED_CHINESE);
            } catch (Throwable throwable) {
              failure.set(throwable);
            }
          });
      if (failure.get() != null) {
        throw new AssertionError("Running-state layout failed", failure.get());
      }
    } finally {
      try {
        if (shown.get() != null) SwingUtilities.invokeAndWait(shown.get()::dispose);
      } finally {
        Lizzie.resourceBundle = previous;
      }
    }
  }

  @Test
  void localizedProgressAndControlsRemainVisibleAtCommonDpiScales() throws Exception {
    Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
    ResourceBundle previous = Lizzie.resourceBundle;
    try {
      for (Locale locale :
          List.of(
              Locale.SIMPLIFIED_CHINESE,
              Locale.TRADITIONAL_CHINESE,
              Locale.US,
              Locale.JAPAN,
              Locale.KOREA,
              Locale.forLanguageTag("th-TH"))) {
        for (float scale : List.of(1.0f, 1.25f, 1.5f, 2.0f)) {
          AtomicReference<Throwable> failure = new AtomicReference<>();
          SwingUtilities.invokeAndWait(
              () -> {
                WholeGameAnalysisDialog dialog = null;
                try {
                  ResourceBundle resources = ResourceBundle.getBundle("l10n.DisplayStrings", locale);
                  Lizzie.resourceBundle = resources;
                  dialog = new WholeGameAnalysisDialog(null);
                  JLabel progress =
                      (JLabel) findByName(dialog.getContentPane(), "wholeGameProgressText");
                  JLabel mode = (JLabel) findByName(dialog.getContentPane(), "wholeGameMode");
                  JLabel remaining =
                      (JLabel) findByName(dialog.getContentPane(), "wholeGameRemaining");
                  JComboBox<?> visits =
                      (JComboBox<?>) findByName(dialog.getContentPane(), "wholeGameVisitsPreset");
                  JSpinner customVisits =
                      (JSpinner) findByName(dialog.getContentPane(), "wholeGameCustomVisits");
                  JComboBox<?> policy =
                      (JComboBox<?>) findByName(dialog.getContentPane(), "wholeGameAnalysisPolicy");
                  JTextArea provenance =
                      (JTextArea) findByName(dialog.getContentPane(), "wholeGameAnalysisProvenance");
                  assertNotNull(progress, locale.toString());
                  assertNotNull(mode, locale.toString());
                  assertNotNull(remaining, locale.toString());
                  assertNotNull(visits, locale.toString());
                  assertNotNull(customVisits, locale.toString());
                  assertNotNull(policy, locale.toString());
                  assertNotNull(provenance, locale.toString());
                  progress.setText(
                      java.text.MessageFormat.format(
                          resources.getString("WholeGameAnalysis.progress"), 1234, 2345, 5000));
                  mode.setText(resources.getString("WholeGameAnalysis.mode.local"));
                  remaining.setText(
                      java.text.MessageFormat.format(
                          resources.getString("WholeGameAnalysis.remaining"), "12:34"));
                  scaleFonts(dialog.getContentPane(), scale);
                  policy.setSelectedIndex(1);
                  provenance.setText(
                      AnalysisProvenanceDisplay.describe(longRecordedAnalysis(), resources));
                  dialog.pack();
                  layoutTree(dialog.getContentPane());

                  assertVisibleSize(progress, locale);
                  assertVisibleSize(mode, locale);
                  assertVisibleSize(remaining, locale);
                  assertVisibleSize(visits, locale);
                  assertVisibleSize(policy, locale);
                  assertVisibleSize(provenance, locale);
                  assertTrue(policy.getWidth() >= policy.getPreferredSize().width);
                  assertTrue(provenance.getLineWrap());
                  JScrollPane provenanceScroll =
                      (JScrollPane) findByName(dialog.getContentPane(), "wholeGameProvenanceScrollPane");
                  assertEquals(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER,
                      provenanceScroll.getHorizontalScrollBarPolicy());
                  assertEquals(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                      provenanceScroll.getVerticalScrollBarPolicy());
                  assertTrue(
                      visits.getWidth() >= visits.getPreferredSize().width,
                      locale + " visits preset width at " + scale);
                  assertFalse(customVisits.isVisible(), locale + " default custom field");
                  assertTextFits(progress, locale);
                  assertTextFits(mode, locale);
                  assertTextFits(remaining, locale);
                  assertButtonFits(
                      (JButton) findByName(dialog.getContentPane(), "wholeGameStart"), locale);
                  assertButtonFits(
                      (JButton) findByName(dialog.getContentPane(), "wholeGamePause"), locale);
                  assertButtonFits(
                      (JButton) findByName(dialog.getContentPane(), "wholeGameStop"), locale);
                } catch (Throwable throwable) {
                  failure.set(throwable);
                } finally {
                  if (dialog != null) {
                    dialog.dispose();
                  }
                }
              });
          if (failure.get() != null) {
            throw new AssertionError(
                "Layout failed for " + locale + " at " + scale, failure.get());
          }
        }
      }
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }

  @Test
  void customVisitSelectionShowsAnEditableBoundedValue() throws Exception {
    Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
    ResourceBundle previous = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle =
          ResourceBundle.getBundle("l10n.DisplayStrings", Locale.SIMPLIFIED_CHINESE);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      SwingUtilities.invokeAndWait(
          () -> {
            WholeGameAnalysisDialog dialog = null;
            try {
              dialog = new WholeGameAnalysisDialog(null);
              dialog.setSelectedVisits(12_345);
              dialog.pack();
              layoutTree(dialog.getContentPane());
              JSpinner customVisits =
                  (JSpinner) findByName(dialog.getContentPane(), "wholeGameCustomVisits");

              assertVisibleSize(customVisits, Locale.SIMPLIFIED_CHINESE);
              assertTrue(customVisits.isEnabled());
              assertTrue(dialog.selectedOptions().isValid());
              assertEquals(12_345, dialog.selectedOptions().deepVisits());
            } catch (Throwable throwable) {
              failure.set(throwable);
            } finally {
              if (dialog != null) {
                dialog.dispose();
              }
            }
          });
      if (failure.get() != null) {
        throw new AssertionError("Custom visits layout failed", failure.get());
      }
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }

  @Test
  void startCommitsTypedCustomVisitsAndRejectsAnUncommittedOutOfRangeValue() throws Exception {
    Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
    ResourceBundle previous = Lizzie.resourceBundle;
    try {
      Lizzie.resourceBundle =
          ResourceBundle.getBundle("l10n.DisplayStrings", Locale.SIMPLIFIED_CHINESE);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      SwingUtilities.invokeAndWait(
          () -> {
            WholeGameAnalysisDialog dialog = null;
            try {
              dialog = new WholeGameAnalysisDialog(null);
              dialog.setSelectedVisits(12_345);
              JSpinner customVisits =
                  (JSpinner) findByName(dialog.getContentPane(), "wholeGameCustomVisits");
              JFormattedTextField editor =
                  ((JSpinner.DefaultEditor) customVisits.getEditor()).getTextField();

              editor.setText("54321");
              WholeGameAnalysisOptions committed = dialog.commitSelectedOptions();
              assertNotNull(committed);
              assertEquals(54_321, committed.deepVisits());
              assertEquals(54_321, customVisits.getValue());

              editor.setText("12345500");
              assertNull(dialog.commitSelectedOptions());
              assertEquals(54_321, customVisits.getValue());
            } catch (Throwable throwable) {
              failure.set(throwable);
            } finally {
              if (dialog != null) {
                dialog.dispose();
              }
            }
          });
      if (failure.get() != null) {
        throw new AssertionError("Custom visits commit failed", failure.get());
      }
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }

  @Test
  void selectedReusePolicyReachesStartAndRejectsAnEstimateForTheOtherPolicy() throws Exception {
    Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
    ResourceBundle previous = Lizzie.resourceBundle;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      Lizzie.resourceBundle = ResourceBundle.getBundle("l10n.DisplayStrings", Locale.KOREA);
      SwingUtilities.invokeAndWait(
          () -> {
            WholeGameAnalysisDialog dialog = null;
            try {
              dialog = new WholeGameAnalysisDialog(null);
              RecordingFrame frame = allocate(RecordingFrame.class);
              field(WholeGameAnalysisDialog.class, "ownerFrame").set(dialog, frame);
              dialog.setSelectedVisits(3000);
              JComboBox<?> policy =
                  (JComboBox<?>) findByName(dialog.getContentPane(), "wholeGameAnalysisPolicy");
              JTextArea hint =
                  (JTextArea) findByName(dialog.getContentPane(), "wholeGameVisitsHint");
              assertEquals(WholeGameAnalysisOptions.ExistingAnalysisPolicy.REUSE_SAVED,
                  dialog.selectedOptions().existingAnalysisPolicy());
              WholeGameAnalysisOptions savedSelection = dialog.selectedOptions();

              policy.setSelectedIndex(1);
              assertTrue(dialog.selectedOptions().reevaluateCurrentEngine());
              String currentHint = hint.getText();
              dialog.showPreStartEstimate(savedSelection, 90_000);
              assertEquals(currentHint, hint.getText());
              dialog.showPreStartEstimate(dialog.selectedOptions(), 90_000);
              assertTrue(hint.getText().contains("01:30"));

              ((JButton) findByName(dialog.getContentPane(), "wholeGameStart")).doClick();

              assertNotNull(frame.startedOptions);
              assertEquals(3000, frame.startedOptions.deepVisits());
              assertTrue(frame.startedOptions.reevaluateCurrentEngine());
              assertFalse(policy.isEnabled());
            } catch (Throwable throwable) {
              failure.set(throwable);
            } finally {
              if (dialog != null) dialog.dispose();
            }
          });
      if (failure.get() != null) throw new AssertionError("Policy selection failed", failure.get());
    } finally {
      Lizzie.resourceBundle = previous;
    }
  }

  @Test
  void displayedPositionSourceRefreshesAndItsTimerStopsWhenHiddenOrDisposed() throws Exception {
    Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
    ResourceBundle previousResources = Lizzie.resourceBundle;
    Board previousBoard = Lizzie.board;
    AtomicReference<WholeGameAnalysisDialog> dialog = new AtomicReference<>();
    try {
      Lizzie.resourceBundle = ResourceBundle.getBundle("l10n.DisplayStrings", Locale.KOREA);
      BoardData legacy = BoardData.empty(19, 19);
      legacy.setPlayouts(700);
      legacy.engineName = "Saved legacy name";
      BoardHistoryList history = new BoardHistoryList(legacy);
      BoardData recorded = longRecordedAnalysis();
      recorded.moveNumber = 1;
      history.getStart().add(new BoardHistoryNode(recorded));
      Board board = allocate(Board.class);
      field(Board.class, "history").set(board, history);
      Lizzie.board = board;
      SwingUtilities.invokeAndWait(
          () -> {
            dialog.set(new WholeGameAnalysisDialog(null));
            dialog.get().showOnScreen();
          });
      waitOnEdt(
          () -> provenanceText(dialog.get()).contains("Saved legacy name")
              && provenanceText(dialog.get()).contains("분석 출처 미확인"));
      Timer timer = (Timer) field(WholeGameAnalysisDialog.class, "provenanceRefresh").get(dialog.get());
      waitOnEdt(timer::isRunning);

      SwingUtilities.invokeAndWait(() -> history.next(true));

      waitOnEdt(
          () -> provenanceText(dialog.get()).contains("현재 국면: 1수")
              && provenanceText(dialog.get()).contains("b18c384nbt-")
              && provenanceText(dialog.get()).contains("허용 · 흑 · 좌표: D4,Q16 · 깊이: 2수")
              && provenanceText(dialog.get()).contains("참고용 저장, 일반 분석에 재사용하지 않음"));
      Path screenshot = Path.of("target/provenance-ui/whole-game-source-ko.png");
      Files.createDirectories(screenshot.getParent());
      SwingUtilities.invokeAndWait(
          () -> {
            BufferedImage image =
                new BufferedImage(dialog.get().getWidth(), dialog.get().getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D graphics = image.createGraphics();
            try {
              dialog.get().paintAll(graphics);
              ImageIO.write(image, "png", screenshot.toFile());
            } catch (java.io.IOException exception) {
              throw new java.io.UncheckedIOException(exception);
            } finally {
              graphics.dispose();
            }
            dialog.get().setVisible(false);
          });
      waitOnEdt(() -> !timer.isRunning());
      SwingUtilities.invokeAndWait(() -> dialog.get().showOnScreen());
      waitOnEdt(timer::isRunning);
      SwingUtilities.invokeAndWait(() -> dialog.get().dispose());
      waitOnEdt(() -> !timer.isRunning());
    } finally {
      SwingUtilities.invokeAndWait(() -> { if (dialog.get() != null) dialog.get().dispose(); });
      Lizzie.board = previousBoard;
      Lizzie.resourceBundle = previousResources;
    }
  }

  @Test
  void savedCompletionPreservesForegroundOwnership() throws Exception {
    DesktopProbeProcess.requireDisplay();
    for (String scenario :
        List.of(
            "offline", "running", "resume", "paused", "replaced", "switch-during-check",
            "reselect-during-check", "restore-failed")) {
      Path result =
          DesktopProbeProcess.run(
              getClass(), "whole-game-saved-" + scenario, List.of(), List.of(scenario));
      assertEquals("PASS", Files.readString(result), scenario);
    }
  }

  public static void main(String[] args) {
    int exitCode = 1;
    try {
      Path result = Path.of(args[2]);
      runSavedCompletionProbe(args[0], Path.of(args[1]), result);
      Files.writeString(result, "PASS");
      exitCode = 0;
    } catch (Throwable failure) {
      failure.printStackTrace();
    } finally {
      System.exit(exitCode);
    }
  }

  private static void runSavedCompletionProbe(String scenario, Path work, Path result)
      throws Exception {
    Files.writeString(
        work.resolve("config.txt"),
        new JSONObject()
            .put("leelaz", new JSONObject().put("engine-settings-list", new JSONArray()))
            .put("logging", new JSONObject().put("diagnostics-enabled", false))
            .put(
                "ui",
                new JSONObject()
                    .put("autoload-empty", true)
                    .put("first-time-load", false)
                    .put("auto-check-engine-alive", false)
                    .put("auto-quick-analyze-on-load", false)
                    .put("analysis-engine-preload", false)
                    .put("analysis-reuse-current-engine", false)
                    .put("analysis-engine-command-customized", true)
                    .put("analysis-engine-command", "saved-probe-missing-engine analysis")
                    .put("play-sound", false)
                    .put("use-language", 3))
            .toString());
    System.setProperty("lizzie.work.dir", work.toString());
    Lizzie.main(new String[0]);
    waitOnEdt(() -> Lizzie.frame != null && Lizzie.frame.isShowing(), 30_000);
    DesktopProbeProcess.phase(result, "application-ready");

    SavedCompletionProbe probe =
        onEdt(
            () -> {
              for (Window window : Window.getWindows()) {
                if (window instanceof JDialog) window.dispose();
              }
              Lizzie.engineManager.autoCheckEngineAlive(false);
              Lizzie.config.showKataGoEstimate = false;
              Lizzie.setPrimaryEngine(new Leelaz(""));
              EngineManager.isEmpty = true;
              assertTrue(SGFParser.loadFromString("(;FF[4]GM[1]SZ[9]KM[7.5];B[cc];W[ee])", false));
              Lizzie.board.goToMoveNumber(1);
              LizzieFrame frame = Lizzie.frame;
              BoardHistoryNode root = Lizzie.board.getHistory().getStart();
              BoardHistoryNode browsing = Lizzie.board.getHistory().getCurrentHistoryNode();
              field(LizzieFrame.class, "userAnalysisPaused").setBoolean(frame, false);
              assertNull(frame.analysisEngine);

              SavedProbeForeground foreground = null;
              if (!"offline".equals(scenario)) {
                foreground = new SavedProbeForeground();
                Lizzie.setPrimaryEngine(foreground);
                EngineManager.isEmpty = false;
              }
              if ("running".equals(scenario)) foreground.Pondering();

              PendingQuickRelease quick = null;
              AutomaticQuickAnalysisTask task = null;
              if (!"offline".equals(scenario) && !"running".equals(scenario)) {
                quick = new PendingQuickRelease();
                task =
                    new AutomaticQuickAnalysisTask(
                        Lizzie.board,
                        quick,
                        new AutomaticQuickAnalysisTask.Listener() {
                          @Override
                          public void failedAttempt(AutomaticQuickAnalysisTask.Opportunity event) {
                            throw new AssertionError("Unexpected failed quick-analysis attempt");
                          }

                          @Override
                          public void completed(AutomaticQuickAnalysisTask.Settlement event) {
                            throw new AssertionError("Cancelled quick task notified completion");
                          }
                        },
                        true);
                field(LizzieFrame.class, "automaticQuickAnalysisTask").set(frame, task);
                field(LizzieFrame.class, "automaticQuickAnalysisRoot").set(frame, root);
                task.start();
                assertTrue(task.isActive());
                assertNotNull(quick.requestFinished);
              }

              for (BoardHistoryNode node = root; node != null; node = node.next().orElse(null)) {
                BoardData data = node.getData();
                MoveData move = new MoveData();
                move.coordinate = "B2";
                move.playouts = 700;
                move.winrate = 50.0;
                move.variation = List.of("B2");
                data.setPlayouts(700);
                data.bestMoves = List.of(move);
                assertTrue(data.hasReusablePrimaryAnalysis(500, false));
              }
              if (quick != null) {
                quick.requestFinished.accept(
                    new AutomaticQuickAnalysisTask.RequestResult(
                        false, ForegroundRestoreResult.NOT_REQUIRED));
                assertTrue(task.isActive(), "The prior task must still own its pending release");
                assertNotNull(quick.releaseFinished);
              }

              frame.openWholeGameDeepAnalysis();
              WholeGameAnalysisDialog dialog =
                  (WholeGameAnalysisDialog)
                      field(LizzieFrame.class, "wholeGameAnalysisDialog").get(frame);
              assertNotNull(dialog);
              dialog.setSelectedVisits(500);
              ((JButton) findByName(dialog.getContentPane(), "wholeGameStart")).doClick();
              WholeGameAnalysisSession session =
                  (WholeGameAnalysisSession)
                      field(LizzieFrame.class, "wholeGameAnalysisSession").get(frame);
              assertNotNull(session);
              return new SavedCompletionProbe(dialog, session, browsing, foreground, task, quick);
            });

    waitOnEdt(
        () ->
            !Lizzie.frame.isWholeGameAnalysisStartingOrRunning()
                && !probe.dialog().isDisplayable());
    onEdt(
        () -> {
          assertEquals(WholeGameAnalysisSession.State.COMPLETE, probe.session().state());
          assertNull(Lizzie.frame.analysisEngine);
          assertSame(probe.browsing(), Lizzie.board.getHistory().getCurrentHistoryNode());
          if (probe.foreground() != null) assertEquals(0, probe.foreground().resumeCount);
          if ("running".equals(scenario)) assertTrue(probe.foreground().isPondering());

          if (probe.quick() != null) {
            assertFalse(probe.task().isActive(), "Whole-game start must cancel the prior task");
            assertNotNull(probe.quick().releaseFinished);
            if ("paused".equals(scenario)) {
              field(LizzieFrame.class, "userAnalysisPaused").setBoolean(Lizzie.frame, true);
            } else if ("replaced".equals(scenario)) {
              Lizzie.setPrimaryEngine(new SavedProbeForeground());
            } else if (scenario.endsWith("-during-check")) {
              // The selection changes after the first generation check, before the reader returns.
              SavedProbeForeground next =
                  "switch-during-check".equals(scenario) ? new SavedProbeForeground() : probe.foreground();
              probe.foreground().afterReaderCheck = () -> Lizzie.setPrimaryEngine(next);
            }
            AtomicReference<AutomaticQuickAnalysisTask.Settlement> settled =
                new AtomicReference<>();
            probe.task().whenSettled(settled::set);
            assertNull(settled.get());
            probe.quick().releaseFinished.accept(
                "restore-failed".equals(scenario)
                    ? ForegroundRestoreResult.FAILED
                    : ForegroundRestoreResult.NOT_REQUIRED);
            assertNotNull(settled.get());
            if ("resume".equals(scenario)) {
              assertTrue(settled.get().positionAlreadyConfirmed(), "Fixture must preserve position");
            }
            assertEquals("resume".equals(scenario) ? 1 : 0, probe.foreground().resumeCount);
            if (scenario.endsWith("-during-check")) assertNull(probe.foreground().afterReaderCheck);
            if ("replaced".equals(scenario) || "switch-during-check".equals(scenario)) {
              assertEquals(0, ((SavedProbeForeground) Lizzie.leelaz).resumeCount);
            }
          }
          return null;
        });
    DesktopProbeProcess.phase(result, "saved-completion-and-handback-verified");
  }

  private record SavedCompletionProbe(
      WholeGameAnalysisDialog dialog,
      WholeGameAnalysisSession session,
      BoardHistoryNode browsing,
      SavedProbeForeground foreground,
      AutomaticQuickAnalysisTask task,
      PendingQuickRelease quick) {}

  private static final class SavedProbeForeground extends Leelaz {
    private Runnable afterReaderCheck;
    private int resumeCount;

    private SavedProbeForeground() throws IOException {
      super("");
      trackingStreamIncarnation(); // Establish a real reader identity without launching a process.
    }

    @Override
    public Object engineIncarnationToken() {
      Object reader = super.engineIncarnationToken();
      if (afterReaderCheck != null) {
        Runnable action = afterReaderCheck;
        afterReaderCheck = null;
        action.run();
      }
      return reader;
    }

    @Override
    public void ponder() {
      resumeCount++;
      Pondering();
    }
  }

  /** The real quick task controls cancellation and settlement; only physical I/O is deferred. */
  private static final class PendingQuickRelease
      implements AutomaticQuickAnalysisTask.Environment, AutomaticQuickAnalysisTask.Use {
    private Consumer<AutomaticQuickAnalysisTask.RequestResult> requestFinished;
    private Consumer<ForegroundRestoreResult> releaseFinished;

    @Override
    public AutomaticQuickAnalysisTask.Readiness readiness() {
      return AutomaticQuickAnalysisTask.Readiness.READY;
    }

    @Override
    public Object foregroundIdentity() {
      return Lizzie.leelaz;
    }

    @Override
    public AutomaticQuickAnalysisTask.Registration acquire(
        Consumer<AutomaticQuickAnalysisTask.Use> ready) {
      ready.accept(this);
      return new AutomaticQuickAnalysisTask.Registration() {
        @Override
        public boolean inProgress() {
          return false;
        }

        @Override
        public void cancel() {}
      };
    }

    @Override
    public AutomaticQuickAnalysisTask.Cancellable schedule(int delayMillis, Runnable action) {
      return () -> {};
    }

    @Override
    public long nowMillis() {
      return System.nanoTime() / 1_000_000L;
    }

    @Override
    public void onEdt(Runnable action) {
      assertTrue(SwingUtilities.isEventDispatchThread());
      action.run();
    }

    @Override
    public void requestMissing(Consumer<AutomaticQuickAnalysisTask.RequestResult> finished) {
      requestFinished = finished;
    }

    @Override
    public boolean inProgress() {
      return releaseFinished == null;
    }

    @Override
    public boolean requiresForegroundRestore() {
      return false;
    }

    @Override
    public void release(boolean transfer, Consumer<ForegroundRestoreResult> finished) {
      assertFalse(transfer);
      assertNull(releaseFinished);
      releaseFinished = finished;
    }
  }

  private static <T> T onEdt(Callable<T> action) throws Exception {
    FutureTask<T> task = new FutureTask<>(action);
    SwingUtilities.invokeAndWait(task);
    return task.get();
  }

  private static BoardData longRecordedAnalysis() {
    BoardData data = BoardData.empty(19, 19);
    data.setPlayouts(700);
    data.setPrimaryAnalysisProvenance(
        new AnalysisProvenance(
            "KataGo", "1.16.0", "b18c384nbt-" + "long-recorded-model-name-".repeat(5),
            "a".repeat(64), "b".repeat(64), "chinese", 7.5, 0.0, 0.25, "rank_5d",
            AnalysisMoveRestrictions.fromCommand("kata-analyze 10 allow b D4,Q16 2 allow w D4,Q16 2")));
    data.estimateArray = List.of(0.5);
    return data;
  }

  private static String provenanceText(WholeGameAnalysisDialog dialog) {
    return ((JTextArea) findByName(dialog.getContentPane(), "wholeGameAnalysisProvenance")).getText();
  }

  private static void waitOnEdt(BooleanSupplier condition) throws Exception {
    waitOnEdt(condition, 5_000);
  }

  private static void waitOnEdt(BooleanSupplier condition, long timeoutMillis) throws Exception {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (System.nanoTime() < deadline) {
      AtomicReference<Boolean> ready = new AtomicReference<>();
      SwingUtilities.invokeAndWait(() -> ready.set(condition.getAsBoolean()));
      if (Boolean.TRUE.equals(ready.get())) return;
      Thread.sleep(20);
    }
    throw new AssertionError("Timed out waiting for whole-game analysis dialog state");
  }

  private static Field field(Class<?> type, String name) throws NoSuchFieldException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
    return type.cast(unsafe.allocateInstance(type));
  }

  private static final class RecordingFrame extends LizzieFrame {
    private WholeGameAnalysisOptions startedOptions;

    @Override
    boolean startWholeGameDeepAnalysis(
        WholeGameAnalysisDialog dialog, WholeGameAnalysisOptions options) {
      startedOptions = options;
      return true;
    }

    @Override
    void requestWholeGameAnalysisEstimate(
        WholeGameAnalysisDialog dialog, WholeGameAnalysisOptions options) {}
  }

  private static void assertVisibleSize(Component component, Locale locale) {
    assertNotNull(component, locale.toString());
    assertTrue(component.isVisible(), locale.toString());
    assertTrue(component.getWidth() > 0, locale + " width");
    assertTrue(component.getHeight() > 0, locale + " height");
  }

  private static void assertTextFits(JLabel label, Locale locale) {
    assertTrue(
        label.getWidth() >= label.getPreferredSize().width,
        locale + " label width: " + label.getText());
    assertTrue(
        label.getHeight() >= label.getPreferredSize().height,
        locale + " label height: " + label.getText());
  }

  private static void assertButtonFits(JButton button, Locale locale) {
    assertVisibleSize(button, locale);
    Dimension preferred = button.getPreferredSize();
    Dimension natural = button.getUI().getPreferredSize(button);
    String dimensions =
        locale + " button: " + button.getText()
            + " actual=" + button.getSize() + " preferred=" + preferred + " natural=" + natural;
    assertTrue(
        button.getWidth() >= preferred.width,
        "Preferred width does not fit: " + dimensions);
    assertTrue(
        button.getHeight() >= preferred.height,
        "Preferred height does not fit: " + dimensions);
    assertTrue(
        button.getWidth() >= natural.width,
        "Current-font content width does not fit: " + dimensions);
    assertTrue(
        button.getHeight() >= natural.height,
        "Current-font content height does not fit: " + dimensions);
  }

  private static void scaleFonts(Component component, float scale) {
    Font font = component.getFont();
    if (font != null) {
      component.setFont(font.deriveFont(font.getSize2D() * scale));
    }
    if (component instanceof Container) {
      for (Component child : ((Container) component).getComponents()) {
        scaleFonts(child, scale);
      }
    }
  }

  private static void layoutTree(Container container) {
    container.doLayout();
    for (Component child : container.getComponents()) {
      if (child instanceof Container) {
        layoutTree((Container) child);
      }
    }
  }

  private static Component findByName(Container container, String name) {
    for (Component child : container.getComponents()) {
      if (name.equals(child.getName())) {
        return child;
      }
      if (child instanceof Container) {
        Component match = findByName((Container) child, name);
        if (match != null) {
          return match;
        }
      }
    }
    return null;
  }
}
