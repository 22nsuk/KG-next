package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.GameInfo;
import featurecat.lizzie.analysis.EngineRulesResult;
import featurecat.lizzie.analysis.KataGoRules;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.analysis.ManualRulesSelection;
import featurecat.lizzie.analysis.MoveData;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.KeyboardFocusManager;
import java.awt.GraphicsEnvironment;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SetKataRulesWindowTest {
  @BeforeEach
  void requireDesktopWhenRequested() {
    assertFalse(Boolean.getBoolean("lizzie.desktop.required") && GraphicsEnvironment.isHeadless());
  }

  private static final String CHINESE =
      "{\"ko\":\"SIMPLE\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"N\",\"friendlyPassOk\":true}";
  private static final String POSITIONAL_CHINESE =
      "{\"ko\":\"POSITIONAL\",\"scoring\":\"AREA\",\"tax\":\"NONE\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"N\",\"friendlyPassOk\":true,"
          + "\"experimentalKo\":\"X\"}";
  private static final String JAPANESE =
      "{\"ko\":\"SIMPLE\",\"scoring\":\"TERRITORY\",\"tax\":\"SEKI\",\"suicide\":false,"
          + "\"hasButton\":false,\"whiteHandicapBonus\":\"0\",\"friendlyPassOk\":true}";

  @Test
  void unchangedConfirmPreservesAnalysisHiddenFieldsAndConfigFile() throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      HeadlessRulesDialog dialog = headlessDialog(fixture, POSITIONAL_CHINESE);
      try {
        BoardData data = seedAnalysis();
        var target = Lizzie.board.getHistory().captureSessionRules();
        Lizzie.config.updateConfigSections((ui, leelaz) -> ui.put("auto-load-kata-rules", false));
        Path path = Path.of(Lizzie.config.getConfigFilePath());
        var stamp = java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(path, stamp);
        String configBefore = Files.readString(path);
        String commands = fixture.output.toString();

        SwingUtilities.invokeAndWait(dialog::applySelectedRules);

        assertTrue(data.hasReusablePrimaryAnalysis(100, false),
            "Unchanged rules must preserve cached analysis");
        assertEquals(0L, data.primaryAnalysisRevision());
        assertFalse(dialog.visible);
        assertEquals(commands, fixture.output.toString(), "No redundant rules command is sent");
        assertSame(target, Lizzie.board.getHistory().captureSessionRules());
        assertEquals(configBefore, Files.readString(path));
        assertEquals(stamp, Files.getLastModifiedTime(path));
      } finally {
        stopHeadlessDialog(dialog, fixture);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void startupPreferenceOnlyChangeSavesWithoutInvalidatingCurrentAnalysis(boolean privateSource) throws Exception {
    try (Fixture fixture = new Fixture(privateSource)) {
      HeadlessRulesDialog dialog = headlessDialog(fixture, POSITIONAL_CHINESE);
      try {
        BoardData data = seedAnalysis();
        var target = Lizzie.board.getHistory().captureSessionRules();
        SwingUtilities.invokeAndWait(() -> {
          dialog.chkbxAutoLoadRules.setSelected(true);
          dialog.applySelectedRules();
        });

        JSONObject saved = new JSONObject(Files.readString(Path.of(Lizzie.config.getConfigFilePath())))
            .getJSONObject("ui");
        assertTrue(saved.getBoolean("auto-load-kata-rules"));
        assertEquals(privateSource, Config.RulesReadback.fromPreference(
            saved, "kata-rules", saved.getString("kata-rules")).protectedOutput());
        assertTrue(KataGoRules.parse(saved.getString("kata-rules")).orElseThrow()
            .semanticallyEquals(KataGoRules.parse(POSITIONAL_CHINESE).orElseThrow()));
        assertFalse(fixture.output.toString().contains("kata-set-rules"));
        assertSame(target, Lizzie.board.getHistory().captureSessionRules());
        assertTrue(data.hasReusablePrimaryAnalysis(100, false));
      } finally {
        stopHeadlessDialog(dialog, fixture);
      }
    }
  }

  @Test
  void rejectionRecoveryDoesNotCloseEditorOrReportApplySuccessAndRetryKeepsHiddenFields()
      throws Exception {
    try (Fixture fixture = Fixture.ordinary()) {
      HeadlessRulesDialog dialog = headlessDialog(fixture, POSITIONAL_CHINESE);
      try {
        BoardData data = seedAnalysis();
        SwingUtilities.invokeAndWait(() -> {
          dialog.editor.rdoTerritory.setSelected(true);
          dialog.chkbxAutoLoadRules.setSelected(true);
          dialog.applySelectedRules();
        });
        // Startup defaults are a separate preference and retain their existing pre-ack save behavior.
        JSONObject saved = new JSONObject(Files.readString(Path.of(Lizzie.config.getConfigFilePath())))
            .getJSONObject("ui");
        assertEquals("TERRITORY", KataGoRules.parse(saved.getString("kata-rules"))
            .orElseThrow().string("scoring"));
        int openingQuery = commandIdFor(fixture.output.toString(), "kata-get-rules");
        dispatch(fixture.engine, "?" + commandIdFor(fixture.output.toString(), "kata-set-rules")
            + " rejected rules");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (commandIdFor(fixture.output.toString(), "kata-get-rules") == openingQuery
            && System.nanoTime() < deadline) Thread.sleep(5L);
        assertTrue(commandIdFor(fixture.output.toString(), "kata-get-rules") != openingQuery);
        dispatch(fixture.engine, "=" + commandIdFor(fixture.output.toString(), "kata-get-rules")
            + " " + POSITIONAL_CHINESE);
        awaitManualCompletion(dialog);
        awaitStatus(dialog, "Failed to set engine rules");
        SwingUtilities.invokeAndWait(() -> {
          assertTrue(dialog.hasRulesResponse());
          assertFalse(dialog.getRules());
          assertTrue(dialog.visible);
          assertTrue(dialog.editor.rdoTerritory.isSelected());
        });
        assertTrue(data.hasReusablePrimaryAnalysis(100, false));

        SwingUtilities.invokeAndWait(dialog::applySelectedRules);
        KataGoRules retried = fixture.engine.engineRulesOperation().snapshot().requested();
        assertEquals("X", retried.string("experimentalKo"));
        dispatch(fixture.engine, "=" + commandIdFor(fixture.output.toString(), "kata-set-rules"));
        dispatch(fixture.engine, "=" + commandIdFor(fixture.output.toString(), "kata-get-rules")
            + " " + retried.toGtpArgument());
        awaitManualCompletion(dialog);
        awaitHidden(dialog);
        assertFalse(data.hasReusablePrimaryAnalysis(100, false));
        assertEquals(100, data.getPlayouts());
      } finally {
        stopHeadlessDialog(dialog, fixture);
      }
    }
  }

  private static BoardData seedAnalysis() {
    BoardData data = Lizzie.board.getHistory().getData();
    MoveData move = new MoveData();
    move.coordinate = "D4";
    move.playouts = 100;
    move.winrate = 55;
    move.variation = List.of("D4");
    data.bestMoves = List.of(move);
    data.setPlayouts(100);
    data.isChanged = false;
    return data;
  }

  /** Exercises the real action/editor/status worker without requiring a native top-level window. */
  private static HeadlessRulesDialog headlessDialog(Fixture fixture, String initial) throws Exception {
    var opening = fixture.engine.queryEngineRulesOperation();
    dispatch(fixture.engine, "=" + commandIdFor(fixture.output.toString(), "kata-get-rules")
        + " " + initial);
    HeadlessRulesDialog dialog = allocate(HeadlessRulesDialog.class);
    SwingUtilities.invokeAndWait(() -> {
      try {
        setDialogField(dialog, "engine", fixture.engine);
        setDialogField(dialog, "resourceBundle", Lizzie.resourceBundle);
        setDialogField(dialog, "lblStatus", new JFontLabel(""));
        setDialogField(dialog, "lblKomiHint", new JFontLabel(""));
        dialog.chkbxAutoLoadRules = new JFontCheckBox("startup");
        KataRulesEditor editor = new KataRulesEditor(new JPanel(null), Lizzie.resourceBundle);
        editor.apply(new JSONObject(initial));
        setDialogField(dialog, "editor", editor);
        setDialogField(dialog, "rulesOperation", opening);
        dialog.visible = true;
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    });
    return dialog;
  }

  private static void setDialogField(SetKataRules dialog, String name, Object value)
      throws ReflectiveOperationException {
    Field field = SetKataRules.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(dialog, value);
  }

  private static void awaitManualCompletion(SetKataRules dialog) throws Exception {
    Field field = SetKataRules.class.getDeclaredField("manualSelection");
    field.setAccessible(true);
    ManualRulesSelection selection = (ManualRulesSelection) field.get(dialog);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (!selection.isDone() && System.nanoTime() < deadline) Thread.sleep(5L);
    assertTrue(selection.isDone());
  }

  private static void stopHeadlessDialog(SetKataRules dialog, Fixture fixture) throws Exception {
    SwingUtilities.invokeAndWait(() -> {
      try {
        var close = SetKataRules.class.getDeclaredMethod("closeDialog");
        close.setAccessible(true);
        close.invoke(dialog);
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError(failure);
      }
    });
    // Retire any unfinished operation before restoring global test state, including on assertion failure.
    fixture.engine.queryEngineRulesOperation();
    dispatch(fixture.engine, "=" + commandIdFor(fixture.output.toString(), "kata-get-rules")
        + " " + CHINESE);
    for (Thread worker : Thread.getAllStackTraces().keySet()) {
      if (worker.getName().startsWith("lizzie-set-kata-rules-")) {
        worker.join(3_000L);
        assertFalse(worker.isAlive(), "Rules workers must finish before fixture restoration");
      }
    }
  }

  private static final class HeadlessRulesDialog extends SetKataRules {
    volatile boolean visible;
    @Override public void setVisible(boolean value) { visible = value; }
    @Override public boolean isVisible() { return visible; }
  }

  @Test
  void navigationFocusesScoringControlsWithoutChangingRulesOrSaving() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      SetKataRules dialog = new SetKataRules(fixture.engine);
      JFontRadioButton area = dialog.editor.rdoArea;
      JFontRadioButton territory = dialog.editor.rdoTerritory;
      Border areaBorder = area.getBorder();
      Border territoryBorder = territory.getBorder();
      boolean areaBorderPainted = area.isBorderPainted();
      boolean territoryBorderPainted = territory.isBorderPainted();
      boolean areaSelected = area.isSelected();
      boolean territorySelected = territory.isSelected();
      String configBefore = Lizzie.config.uiConfig.toString();

      SwingUtilities.invokeAndWait(
          () -> {
            dialog.locateRulesEditor();
            dialog.setVisible(true);
          });
      boolean[] highlightVisible = new boolean[1];
      SwingUtilities.invokeAndWait(
          () -> {
            assertTrue(area.isBorderPainted());
            assertTrue(territory.isBorderPainted());
            highlightVisible[0] =
                rendersColor(area, new Color(185, 156, 93))
                    && rendersColor(territory, new Color(185, 156, 93));
          });
      assertTrue(highlightVisible[0], "scoring controls must paint the navigation highlight");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (System.nanoTime() < deadline
          && KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner()
              != (territorySelected ? territory : area)) {
        Thread.sleep(20L);
        SwingUtilities.invokeAndWait(() -> {});
      }

      assertSame(
          territorySelected ? territory : area,
          KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner());
      assertEquals(areaSelected, area.isSelected());
      assertEquals(territorySelected, territory.isSelected());
      assertEquals(configBefore, Lizzie.config.uiConfig.toString());
      SwingUtilities.invokeAndWait(() -> dialog.setVisible(false));
      assertSame(areaBorder, area.getBorder());
      assertSame(territoryBorder, territory.getBorder());
      assertEquals(areaBorderPainted, area.isBorderPainted());
      assertEquals(territoryBorderPainted, territory.isBorderPainted());
      dialog.dispose();
    }
  }

  @Test
  void mismatchedManualReadbackDoesNotChangeSessionTarget() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      SetKataRules dialog = new SetKataRules(fixture.engine);
      assertTrue(dialog.statusText().contains("Confirming engine rules"));
      assertTrue(
          dialog.chkbxAutoLoadRules.getText().contains("startup default"),
          dialog.chkbxAutoLoadRules.getText());

      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + POSITIONAL_CHINESE);
      awaitConfirmedReadback(dialog);
      assertTrue(dialog.hasRulesResponse());
      assertTrue(dialog.getRules());
      assertTrue(dialog.editor.rdoPositionKo.isSelected());
      assertEquals(KataGoRules.Summary.OTHER, fixture.engine.rulesSummary);
      BoardHistoryList.SessionRulesTarget originalTarget =
          Lizzie.board.getHistory().captureSessionRules();

      dialog.editor.rdoTerritory.setSelected(true);
      dialog.editor.rdoSeKiTax.setSelected(true);
      dialog.editor.rdoNoHandicapKomi.setSelected(true);
      dialog.editor.rdoSimpleKo.setSelected(true);
      dialog.editor.rdoNoSuicide.setSelected(true);
      SwingUtilities.invokeAndWait(() -> dialog.setVisible(true));
      dialog.applySelectedRules();

      assertTrue(dialog.statusText().contains("Confirming engine rules"));
      assertEquals(KataGoRules.Summary.OTHER, fixture.engine.rulesSummary);
      assertTrue(fixture.output.toString().contains("experimentalKo"));
      assertFalse(fixture.engine.engineRulesResult().isConfirmed());

      int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
      dispatch(fixture.engine, "=" + setId);
      int readbackId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + readbackId + " " + JAPANESE);
      awaitStatus(dialog, "Failed to set engine rules");
      assertFalse(dialog.getRules());

      assertTrue(dialog.statusText().contains("Failed to set engine rules"));
      assertTrue(dialog.editor.rdoTerritory.isSelected());
      assertFalse(dialog.editor.rdoArea.isSelected());
      assertEquals(KataGoRules.Summary.JAPANESE, fixture.engine.rulesSummary);
      assertTrue(fixture.engine.engineRulesResult().isConfirmed());
      assertEquals("TERRITORY", fixture.engine.engineRulesResult().observed().string("scoring"));
      assertSame(originalTarget, Lizzie.board.getHistory().captureSessionRules());
      assertTrue(dialog.isVisible(), "A mismatched readback must remain visible");
      assertTrue(KataGoRules.parse(POSITIONAL_CHINESE).orElseThrow().hasField("experimentalKo"));
      closeDialog(dialog);
    }
  }

  @Test
  void closingAfterApplyStillPublishesMatchingManualReadback() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      SetKataRules dialog = new SetKataRules(fixture.engine);
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + CHINESE);
      awaitConfirmedReadback(dialog);
      BoardHistoryList history = Lizzie.board.getHistory();
      BoardHistoryList.SessionRulesTarget original = history.captureSessionRules();

      dialog.editor.rdoTerritory.setSelected(true);
      dialog.editor.rdoSeKiTax.setSelected(true);
      dialog.editor.rdoNoHandicapKomi.setSelected(true);
      dialog.editor.rdoSimpleKo.setSelected(true);
      dialog.editor.rdoNoSuicide.setSelected(true);
      dialog.applySelectedRules();
      closeDialog(dialog);

      int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
      dispatch(fixture.engine, "=" + setId);
      int readbackId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + readbackId + " " + JAPANESE);

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (history.captureSessionRules() == original && System.nanoTime() < deadline) {
        Thread.sleep(20L);
      }
      BoardHistoryList.SessionRulesTarget published = history.captureSessionRules();
      assertFalse(published == original);
      assertTrue(
          published
              .parsedRules()
              .orElseThrow()
              .semanticallyEquals(KataGoRules.parse(JAPANESE).orElseThrow()));
    }
  }

  @Test
  void confirmSavesStartupRulesAndClosesAfterMatchingReadback() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      SetKataRules dialog = new SetKataRules(fixture.engine);
      SwingUtilities.invokeAndWait(() -> dialog.setVisible(true));
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + CHINESE);
      awaitConfirmedReadback(dialog);
      BoardHistoryList history = Lizzie.board.getHistory();
      BoardHistoryList.SessionRulesTarget original = history.captureSessionRules();
      assertTrue(dialog.isVisible(), "Opening readback must not close the editor");
      dialog.chkbxAutoLoadRules.setSelected(true);

      dialog.editor.rdoTerritory.setSelected(true);
      dialog.editor.rdoSeKiTax.setSelected(true);
      dialog.editor.rdoNoHandicapKomi.setSelected(true);
      dialog.editor.rdoSimpleKo.setSelected(true);
      dialog.editor.rdoNoSuicide.setSelected(true);
      clickApply(dialog);
      assertTrue(dialog.isVisible(), "Keep the editor open until the engine confirms");
      JSONObject saved =
          new JSONObject(Files.readString(Path.of(Lizzie.config.getConfigFilePath())))
              .getJSONObject("ui");
      assertTrue(saved.getBoolean("auto-load-kata-rules"));
      assertTrue(
          KataGoRules.parse(saved.getString("kata-rules"))
              .orElseThrow()
              .semanticallyEquals(KataGoRules.parse(JAPANESE).orElseThrow()));
      int setId = commandIdFor(fixture.output.toString(), "kata-set-rules");
      dispatch(fixture.engine, "=" + setId);
      int readbackId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + readbackId + " " + JAPANESE);
      awaitConfirmedReadback(dialog);
      awaitHidden(dialog);
      awaitSessionRulesRevision(history, original.revision() + 1L);

      BoardHistoryList.SessionRulesTarget published;
      synchronized (dialog) {
        // Publication and frame synchronization must both finish before fixture restoration.
        published = history.captureSessionRules();
      }
      assertEquals(original.revision() + 1L, published.revision());
      assertTrue(dialog.getRules());
      assertEquals(original.revision() + 1L, history.captureSessionRules().revision());
      assertFalse(dialog.isVisible(), "Successful confirmation must close the editor");
      closeDialog(dialog);
    }
  }

  @Test
  void confirmClosesWhenTheOperationCompletesAfterItsConfirmedSnapshot() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      PollObservingRulesDialog dialog = new PollObservingRulesDialog(fixture.engine);
      SwingUtilities.invokeAndWait(() -> dialog.setVisible(true));
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + CHINESE);
      awaitConfirmedReadback(dialog);
      SwingUtilities.invokeAndWait(
          () -> {
            dialog.editor.rdoTerritory.setSelected(true);
            dialog.editor.rdoSeKiTax.setSelected(true);
            dialog.editor.rdoNoHandicapKomi.setSelected(true);
            dialog.editor.rdoSimpleKo.setSelected(true);
            dialog.editor.rdoNoSuicide.setSelected(true);
          });
      clickApply(dialog);
      dispatch(fixture.engine, "=" + commandIdFor(fixture.output.toString(), "kata-set-rules"));
      int readbackId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      Leelaz.EngineRulesOperation operation = fixture.engine.engineRulesOperation();
      dialog.operationToObserve = operation;

      // Override refresh itself: gating its queued EDT body would no longer hold the reader
      // between publishing CONFIRMED and completing the operation after EDT refresh dispatch.
      GatedRefreshFrame frame = allocate(GatedRefreshFrame.class);
      frame.refreshEntered = new CountDownLatch(1);
      frame.releaseRefresh = new CountDownLatch(1);
      frame.manualRulesSynchronized = new CountDownLatch(1);
      Lizzie.frame = frame;
      FutureTask<Void> readback =
          new FutureTask<>(
              () -> {
                dispatch(fixture.engine, "=" + readbackId + " " + JAPANESE);
                return null;
              });
      Thread reader = new Thread(readback, "set-kata-rules-delayed-completion");
      reader.setDaemon(true);
      try {
        reader.start();
        assertTrue(frame.refreshEntered.await(5, TimeUnit.SECONDS));
        assertSame(reader, frame.refreshThread);
        assertFalse(frame.refreshOnEventThread, "The gate must hold the engine reader, not the EDT");
        assertTrue(operation.snapshot().isConfirmed());
        assertFalse(operation.isDone());
        assertNull(operation.result());
        assertTrue(
            dialog.incompleteConfirmationPolled.await(5, TimeUnit.SECONDS),
            "The status watcher must observe CONFIRMED before completion");
        // The observation is emitted after the watcher posts any status callback, so this
        // barrier also runs a premature getRules() before releasing the reader in the old code.
        SwingUtilities.invokeAndWait(
            () -> assertTrue(dialog.isVisible(), "Do not close before the operation completes"));
        assertFalse(operation.isDone());
        assertNull(operation.result());
      } finally {
        frame.releaseRefresh.countDown();
        reader.join(5_000L);
        if (reader.isAlive()) {
          reader.interrupt();
          reader.join(5_000L);
        }
        assertFalse(reader.isAlive(), "The rules readback worker must finish before fixture cleanup");
      }
      readback.get(5, TimeUnit.SECONDS);
      assertTrue(operation.isDone());
      assertTrue(operation.result().isConfirmed());
      assertTrue(
          frame.manualRulesSynchronized.await(5, TimeUnit.SECONDS),
          "Manual rules publication must finish before fixture cleanup");
      awaitHidden(dialog);
    }
  }


  @Test
  void delayedQueryStaysPendingUntilProtocolSettlesThenAppliesRadios() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      SetKataRules dialog = new SetKataRules(fixture.engine);
      Thread.sleep(250L);
      SwingUtilities.invokeAndWait(() -> {});
      assertTrue(dialog.statusText().contains("Confirming engine rules"));
      assertFalse(dialog.hasRulesResponse());
      assertFalse(dialog.editor.rdoPositionKo.isSelected());

      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + POSITIONAL_CHINESE);
      awaitConfirmedReadback(dialog);
      assertTrue(dialog.hasRulesResponse());
      assertTrue(dialog.editor.rdoPositionKo.isSelected());
      assertFalse(dialog.statusText().contains("Failed to read engine rules"));
      closeDialog(dialog);
    }
  }

  @Test
  void windowShowsQueryFailureWithoutTreatingLastKnownAsSuccess() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      SetKataRules dialog = new SetKataRules(fixture.engine);
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + CHINESE);
      awaitConfirmedReadback(dialog);
      assertTrue(dialog.getRules());
      String previous = fixture.engine.recentRulesLine;

      fixture.engine.queryEngineRules();
      int failedQueryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "?" + failedQueryId + " unknown command");
      awaitStatus(dialog, "Failed to read engine rules");

      EngineRulesResult result = fixture.engine.engineRulesResult();
      assertEquals(EngineRulesResult.Status.QUERY_FAILED, result.status());
      assertTrue(dialog.statusText().contains("Failed to read engine rules"));
      assertTrue(dialog.statusText().contains("Last known rules may be stale"));
      assertEquals(previous, fixture.engine.recentRulesLine);
      assertFalse(result.isConfirmed());
      assertTrue(result.lastKnownStale());
      closeDialog(dialog);
    }
  }

  @Test
  void composeConfirmPreservesChineseFriendlyPassOkAndExtrasWithoutEngineCommands()
      throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      JSONObject json = new JSONObject(CHINESE);
      json.put("experimentalKo", "X");
      KataGoRules initial = KataGoRules.fromJson(json);

      SetKataRules cancelled = new SetKataRules(fixture.engine, true, initial);
      closeDialog(cancelled);
      assertNull(composedRules(cancelled));

      SetKataRules dialog = new SetKataRules(fixture.engine, true, initial);
      assertTrue(dialog.editor.rdoSimpleKo.isSelected());
      assertTrue(dialog.editor.rdoArea.isSelected());
      dialog.applySelectedRules();
      KataGoRules confirmed = composedRules(dialog);
      assertTrue(confirmed.hasRequiredFields());
      assertTrue(confirmed.hasField("friendlyPassOk"));
      assertTrue(confirmed.bool("friendlyPassOk"));
      assertTrue(confirmed.hasField("experimentalKo"));
      assertTrue(initial.semanticallyEquals(confirmed));

      SetKataRules edited = new SetKataRules(fixture.engine, true, initial);
      edited.editor.rdoPositionKo.setSelected(true);
      edited.applySelectedRules();
      KataGoRules overlaid = composedRules(edited);
      assertEquals("POSITIONAL", overlaid.string("ko"));
      assertTrue(overlaid.hasRequiredFields());
      assertTrue(overlaid.bool("friendlyPassOk"));
      assertTrue(overlaid.hasField("experimentalKo"));
      assertFalse(initial.semanticallyEquals(overlaid));

      String commands = fixture.output.toString();
      assertFalse(commands.contains("kata-get-rules"));
      assertFalse(commands.contains("kata-set-rules"));
      closeDialog(dialog);
      closeDialog(edited);
    }
  }

  @Test
  void unchangedTerritoryRulesRoundTripWithoutRewritingHiddenFields() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      for (String preset : KataGoRules.officialPresetNames()) {
        KataGoRules initial = KataGoRules.parse(preset).orElseThrow();
        SetKataRules dialog = new SetKataRules(fixture.engine, true, initial);
        try {
          dialog.applySelectedRules();
          assertTrue(initial.semanticallyEquals(composedRules(dialog)), preset);
        } finally {
          closeDialog(dialog);
        }
      }
    }
  }

  @Test
  void presetButtonsComposeExactPresetsAndTerritoryLocksFriendlyPass() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      KataGoRules initial = KataGoRules.parse("tromp-taylor").orElseThrow();
      for (String preset : List.of("goe", "tromp-taylor", "stone-scoring", "chinese", "japanese")) {
        SetKataRules dialog = new SetKataRules(fixture.engine, true, initial);
        KataRulesEditor editor = dialog.editor;
        JFontButton button =
            switch (preset) {
              case "goe" -> editor.btnGoeRule;
              case "tromp-taylor" -> editor.btnTTRule;
              case "stone-scoring" -> editor.btnChnOldRule;
              case "chinese" -> editor.btnChnRule;
              default -> editor.btnJpnRule;
            };
        SwingUtilities.invokeAndWait(button::doClick);
        dialog.applySelectedRules();
        assertTrue(
            composedRules(dialog).semanticallyEquals(KataGoRules.parse(preset).orElseThrow()),
            preset + " -> " + composedRules(dialog));
        closeDialog(dialog);
      }

      SetKataRules dialog = new SetKataRules(fixture.engine, true, initial);
      KataRulesEditor editor = dialog.editor;
      assertTrue(editor.rdoNoFriendlyPass.isSelected());
      SwingUtilities.invokeAndWait(editor.rdoTerritory::doClick);
      assertTrue(editor.rdoNoFriendlyPass.isSelected());
      assertFalse(editor.rdoFriendlyPass.isEnabled());
      assertFalse(editor.rdoNoFriendlyPass.isEnabled());
      SwingUtilities.invokeAndWait(editor.rdoArea::doClick);
      assertTrue(editor.rdoNoFriendlyPass.isSelected());
      assertTrue(editor.rdoNoFriendlyPass.isEnabled());
      dialog.applySelectedRules();
      assertFalse(composedRules(dialog).bool(KataGoRules.FRIENDLY_PASS_OK));
      assertFalse(fixture.output.toString().contains("kata-set-rules"));
      closeDialog(dialog);
    }
  }

  @Test
  void komiHintComparesGameKomiWithEditedRulesAndLeavesKomiAlone() throws Exception {
    assumeFalse(GraphicsEnvironment.isHeadless());
    try (Fixture fixture = Fixture.ordinary()) {
      GameInfo game = Lizzie.board.getHistory().getGameInfo();
      game.setKomiNoMenu(7.5);
      SetKataRules dialog = new SetKataRules(fixture.engine);
      int queryId = commandIdFor(fixture.output.toString(), "kata-get-rules");
      dispatch(fixture.engine, "=" + queryId + " " + CHINESE);
      awaitConfirmedReadback(dialog);
      assertEquals("", dialog.komiHintText());

      SwingUtilities.invokeAndWait(dialog.editor.btnJpnRule::doClick);
      String hint = dialog.komiHintText();
      assertTrue(hint.contains("7.5") && hint.contains("6.5"), hint);
      assertEquals(7.5, game.getKomi());

      game.setKomiNoMenu(6.5);
      activate(dialog);
      assertEquals("", dialog.komiHintText(), "komi edited elsewhere refreshes on reactivation");

      game.setKomiNoMenu(0.5);
      game.setHandicap(2);
      activate(dialog);
      assertEquals("", dialog.komiHintText(), "handicap games use their own komi");
      game.setHandicap(0);
      game.setKomiNoMenu(7.5);

      SwingUtilities.invokeAndWait(dialog.editor.btnChnRule::doClick);
      assertEquals("", dialog.komiHintText());
      closeDialog(dialog);

      SetKataRules compose =
          new SetKataRules(fixture.engine, true, KataGoRules.parse("japanese").orElseThrow());
      activate(compose);
      assertEquals("", compose.komiHintText(), "match-rules composing has no game komi");
      closeDialog(compose);
    }
  }

  private static void activate(SetKataRules dialog) throws Exception {
    SwingUtilities.invokeAndWait(
        () ->
            dialog.dispatchEvent(
                new java.awt.event.WindowEvent(
                    dialog, java.awt.event.WindowEvent.WINDOW_ACTIVATED)));
  }

  private static KataGoRules composedRules(SetKataRules dialog) throws Exception {
    Field field = SetKataRules.class.getDeclaredField("composed");
    field.setAccessible(true);
    return (KataGoRules) field.get(dialog);
  }

  private static void clickApply(SetKataRules dialog) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          for (java.awt.Component component : dialog.getContentPane().getComponents()) {
            if (component instanceof JFontButton button
                && button
                    .getText()
                    .equals(Lizzie.resourceBundle.getString("SetKataRules.btnApply"))) {
              button.doClick();
              return;
            }
          }
          throw new AssertionError("Confirm button missing");
        });
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class PollObservingRulesDialog extends SetKataRules {
    final CountDownLatch incompleteConfirmationPolled = new CountDownLatch(1);
    volatile Leelaz.EngineRulesOperation operationToObserve;

    PollObservingRulesDialog(Leelaz engine) {
      super(engine);
    }

    @Override
    void afterEngineRulesStatusPolledForTest(
        Leelaz.EngineRulesOperation operation, EngineRulesResult snapshot) {
      if (operation == operationToObserve && snapshot.isConfirmed() && !operation.isDone()) {
        incompleteConfirmationPolled.countDown();
      }
    }
  }

  /** Holds the real rules completion boundary without executing any frame UI work. */
  private static final class GatedRefreshFrame extends LizzieFrame {
    // Explicitly installed after allocation because the frame constructor is not run.
    CountDownLatch refreshEntered;
    CountDownLatch releaseRefresh;
    CountDownLatch manualRulesSynchronized;
    volatile Thread refreshThread;
    volatile boolean refreshOnEventThread;

    @Override
    public void refresh() {
      refreshThread = Thread.currentThread();
      refreshOnEventThread = SwingUtilities.isEventDispatchThread();
      refreshEntered.countDown();
      try {
        if (!releaseRefresh.await(30, TimeUnit.SECONDS)) {
          throw new AssertionError("Rules readback refresh gate was not released");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Rules readback refresh gate was interrupted", interrupted);
      }
    }

    @Override
    public void retireImportedRulesForManualSelection(
        BoardHistoryList history, BoardHistoryList.SessionRulesTarget target) {}

    @Override
    public void synchronizeManualRulesAfterSelection(
        BoardHistoryList history,
        BoardHistoryList.SessionRulesTarget target,
        BoardHistoryList.ManualRulesIntent manualIntent,
        Leelaz primary,
        long primaryGeneration) {
      manualRulesSynchronized.countDown();
    }
  }

  private static void awaitHidden(SetKataRules dialog) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      boolean[] hidden = new boolean[1];
      SwingUtilities.invokeAndWait(() -> hidden[0] = !dialog.isVisible());
      if (hidden[0]) {
        return;
      }
      Thread.sleep(20L);
    }
    throw new AssertionError("Completion after the confirmed snapshot must close the editor");
  }

  private static void awaitSessionRulesRevision(BoardHistoryList history, long revision)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (history.captureSessionRules().revision() != revision && System.nanoTime() < deadline) {
      Thread.sleep(20L);
    }
    assertEquals(revision, history.captureSessionRules().revision());
  }

  private static void awaitConfirmedReadback(SetKataRules dialog) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      boolean[] settled = new boolean[1];
      SwingUtilities.invokeAndWait(
          () -> settled[0] = dialog.hasRulesResponse() && dialog.statusText().isEmpty());
      if (settled[0]) {
        return;
      }
      Thread.sleep(20L);
    }
    throw new AssertionError("Confirmed readback did not settle: " + dialog.statusText());
  }

  private static void awaitStatus(SetKataRules dialog, String fragment) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      SwingUtilities.invokeAndWait(() -> {});
      if (dialog.statusText().contains(fragment)) {
        return;
      }
      Thread.sleep(20L);
    }
    throw new AssertionError("status was: " + dialog.statusText());
  }

  private static void closeDialog(SetKataRules dialog) {
    dialog.dispatchEvent(
        new java.awt.event.WindowEvent(dialog, java.awt.event.WindowEvent.WINDOW_CLOSING));
  }

  private static int commandIdFor(String commands, String command) {
    String[] lines = commands.split("\\R");
    for (int index = lines.length - 1; index >= 0; index--) {
      String trimmed = lines[index].trim();
      int split = trimmed.indexOf(' ');
      if (split <= 0) {
        continue;
      }
      if (trimmed.substring(split + 1).startsWith(command)) {
        return Integer.parseInt(trimmed.substring(0, split));
      }
    }
    throw new AssertionError("missing " + command + " in " + commands);
  }

  private static void dispatch(Leelaz engine, String line) throws Exception {
    java.lang.reflect.Method method =
        Leelaz.class.getDeclaredMethod("dispatchReaderLineForTest", String.class);
    method.setAccessible(true);
    method.invoke(engine, line);
  }

  private static void installOutput(Leelaz engine, ByteArrayOutputStream stream) throws Exception {
    java.lang.reflect.Method method =
        Leelaz.class.getDeclaredMethod(
            "installFreshCommandOutputForTest", java.io.OutputStream.class);
    method.setAccessible(true);
    method.invoke(engine, stream);
  }

  private static void resetEngineGame() throws Exception {
    java.lang.reflect.Method method =
        EngineManager.class.getDeclaredMethod("resetEngineGameTransactionStateForTest");
    method.setAccessible(true);
    method.invoke(null);
  }

  private static boolean rendersColor(JComponent component, Color expected) {
    BufferedImage image =
        new BufferedImage(component.getWidth(), component.getHeight(), BufferedImage.TYPE_INT_ARGB);
    java.awt.Graphics2D graphics = image.createGraphics();
    try {
      component.paintAll(graphics);
    } finally {
      graphics.dispose();
    }
    int expectedRgb = expected.getRGB();
    for (int y = 0; y < image.getHeight(); y++) {
      for (int x = 0; x < image.getWidth(); x++) {
        if (image.getRGB(x, y) == expectedRgb) return true;
      }
    }
    return false;
  }

  private static final class Fixture implements AutoCloseable {
    private final java.util.Set<java.awt.Window> previousWindows =
        java.util.Set.copyOf(java.util.Arrays.asList(java.awt.Window.getWindows()));
    private final Config previousConfig;
    private final Leelaz previousLeelaz;
    private final Leelaz previousSecondary;
    private final GtpConsolePane previousConsole;
    private final Board previousBoard;
    private final LizzieFrame previousFrame;
    private final EngineManager previousManager;
    private final ResourceBundle previousBundle;
    final Leelaz engine;
    final ByteArrayOutputStream output;

    private Fixture(boolean javaSsh) throws Exception {
      previousConfig = Lizzie.config;
      previousLeelaz = Lizzie.leelaz;
      previousSecondary = Lizzie.leelaz2;
      previousConsole = Lizzie.gtpConsole;
      previousBoard = Lizzie.board;
      previousFrame = Lizzie.frame;
      previousManager = Lizzie.engineManager;
      previousBundle = Lizzie.resourceBundle;
      Lizzie.resourceBundle = ResourceBundle.getBundle("l10n.DisplayStrings", Locale.US);
      Lizzie.config = ConfigTestHelper.createForTests(Files.createTempDirectory("set-kata-rules"));
      Lizzie.config.uiConfig = new JSONObject();
      Lizzie.config.leelazConfig = new JSONObject();
      Lizzie.config.config =
          new JSONObject().put("ui", Lizzie.config.uiConfig).put("leelaz", Lizzie.config.leelazConfig);
      Lizzie.gtpConsole = null;
      Lizzie.frame = null;
      resetEngineGame();
      output = new ByteArrayOutputStream();
      engine = liveEngine(output, javaSsh);
      Lizzie.setPrimaryEngine(engine);
      Lizzie.board = new Board();
    }

    static Fixture ordinary() throws Exception {
      return new Fixture(false);
    }

    private static Leelaz liveEngine(ByteArrayOutputStream stream, boolean javaSsh) throws Exception {
      Leelaz created = new Leelaz("");
      created.useJavaSSH = javaSsh;
      installOutput(created, stream);
      created.started = true;
      created.isLoaded = true;
      created.isKatago = true;
      created.commandLists.addAll(List.of("kata-set-rules", "kata-get-rules"));
      Field ready = Leelaz.class.getDeclaredField("endGetCommandList");
      ready.setAccessible(true);
      ready.setBoolean(created, true);
      return created;
    }

    @Override
    public void close() {
      try {
        SwingUtilities.invokeAndWait(() -> {
          for (java.awt.Window window : java.awt.Window.getWindows()) {
            if (window instanceof SetKataRules dialog && !previousWindows.contains(window)) {
              closeDialog(dialog);
              window.dispose();
            }
          }
        });
      } catch (Exception failure) {
        throw new AssertionError("Could not dispose test rule windows", failure);
      } finally {
        restoreState();
      }
    }

    private void restoreState() {
      try {
        resetEngineGame();
      } catch (Exception ignored) {
        // Restore global Lizzie fields even if engine-game reset fails.
      }
      Lizzie.config = previousConfig;
      Lizzie.setPrimaryEngine(previousLeelaz);
      Lizzie.leelaz2 = previousSecondary;
      Lizzie.gtpConsole = previousConsole;
      Lizzie.board = previousBoard;
      Lizzie.frame = previousFrame;
      Lizzie.engineManager = previousManager;
      Lizzie.resourceBundle = previousBundle;
    }
  }
}
