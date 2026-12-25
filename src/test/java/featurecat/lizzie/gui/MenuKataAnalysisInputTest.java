package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.*;

import featurecat.lizzie.Config;
import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.enginegame.EngineGamePlayMode;
import featurecat.lizzie.enginegame.EngineGameSnapshot;
import featurecat.lizzie.enginegame.EngineGameSnapshotFixtures;
import featurecat.lizzie.enginegame.GameActivity;
import featurecat.lizzie.enginegame.RunState;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import java.awt.event.KeyEvent;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.text.AbstractDocument;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class MenuKataAnalysisInputTest {
  private Config previousConfig;
  private Board previousBoard;
  private Leelaz previousEngine;
  private Leelaz previousSecondary;
  private EngineManager previousManager;
  private BottomToolbar previousToolbar;
  private BoardRenderer previousBoardRenderer;
  private LizzieFrame previousFrame;
  private Menu previousMenu;
  private EngineGameSnapshot previousSnapshot;
  private Menu menu;
  private RecordingEngine engine;
  private BoardData root;
  private BoardData current;

  @BeforeEach
  void setUp() throws Exception {
    onEdt(
        () -> {
          previousConfig = Lizzie.config;
          previousBoard = Lizzie.board;
          previousEngine = Lizzie.leelaz;
          previousSecondary = Lizzie.leelaz2;
          previousManager = Lizzie.engineManager;
          previousFrame = Lizzie.frame;
          previousMenu = LizzieFrame.menu;
          previousToolbar = LizzieFrame.toolbar;
          previousBoardRenderer = LizzieFrame.boardRenderer;
          previousSnapshot = Lizzie.engineGame.current();
          Lizzie.config = allocate(Config.class);
          Lizzie.config.uiConfig = new JSONObject();
          Lizzie.config.txtKataEngineWRN = "0.5";
          Lizzie.config.txtKataEnginePDA = "-0.5";
          Lizzie.config.chkKataEngineWRN = true;
          Lizzie.config.chkKataEnginePDA = true;
          Lizzie.config.uiConfig.put("txt-kata-engine-wrn", "0.5");
          Lizzie.config.uiConfig.put("txt-kata-engine-pda", "-0.5");
          Lizzie.config.uiConfig.put("chk-kata-engine-wrn", true);
          Lizzie.config.uiConfig.put("chk-kata-engine-pda", true);
          Lizzie.config.uiConfig.put("unrelated", "preserved");
          root = BoardData.empty(Board.boardWidth, Board.boardHeight);
          current = BoardData.empty(Board.boardWidth, Board.boardHeight);
          root.setPlayouts(500);
          current.setPlayouts(1000);
          BoardHistoryList history = new BoardHistoryList(root);
          history.add(current);
          Lizzie.board = allocate(Board.class);
          Lizzie.board.setHistory(history);
          engine = recordingEngine();
          Lizzie.leelaz = engine;
          Lizzie.leelaz2 = null;
          Lizzie.engineManager = null;
          Lizzie.frame = allocate(LizzieFrame.class);
          EngineGameSnapshotFixtures.publishIdle();
          menu = allocate(Menu.class);
          Field bundle = Menu.class.getDeclaredField("resourceBundle");
          bundle.setAccessible(true);
          bundle.set(menu, Lizzie.resourceBundle);
          var initialize = Menu.class.getDeclaredMethod("initializeKataAnalysisFields");
          initialize.setAccessible(true);
          initialize.invoke(menu);
          var initializePda = Menu.class.getDeclaredMethod("initializePdaField");
          initializePda.setAccessible(true);
          initializePda.invoke(menu);
          LizzieFrame.menu = menu;
          menu.setPdaAndWrn(-0.5, 0.5);
        });
  }

  @AfterEach
  void tearDown() throws Exception {
    onEdt(
        () -> {
          Lizzie.config = previousConfig;
          Lizzie.board = previousBoard;
          Lizzie.leelaz = previousEngine;
          Lizzie.leelaz2 = previousSecondary;
          Lizzie.engineManager = previousManager;
          Lizzie.frame = previousFrame;
          LizzieFrame.menu = previousMenu;
          LizzieFrame.toolbar = previousToolbar;
          LizzieFrame.boardRenderer = previousBoardRenderer;
          Lizzie.engineGame.publishSnapshotForTest(previousSnapshot);
        });
  }

  static Stream<Arguments> invalidDrafts() {
    return Stream.of(KataAnalysisParameter.values())
        .flatMap(
            parameter ->
                Stream.concat(
                        Stream.of(
                            "",
                            " ",
                            "-",
                            "+",
                            ".",
                            "-.",
                            "1.",
                            "1e",
                            "1e-",
                            "NaN",
                            "Infinity",
                            "-Infinity",
                            "1e999",
                            "not a number"),
                        parameter == KataAnalysisParameter.WRN
                            ? Stream.of("-0.1", "2.1")
                            : Stream.of("-3.1", "3.1"))
                    .map(draft -> Arguments.of(parameter, draft)));
  }

  @ParameterizedTest
  @MethodSource("invalidDrafts")
  void invalidDocumentEventsPreserveSettingsEngineAndAnalysis(
      KataAnalysisParameter parameter, String draft) throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          field(parameter).setText(draft); // Actual removeUpdate and insertUpdate wiring.
          notifyDocumentChanged(field(parameter));
          assertUnchanged(before);
          assertEquals(draft, field(parameter).getText());
          assertEquals(AppleStyleSupport.errorFieldBackground(), field(parameter).getBackground());
        });
  }

  @ParameterizedTest
  @CsvSource({"WRN,true", "WRN,false", "PDA,true", "PDA,false"})
  void invalidCheckboxActionsRollBackWithoutApplyingADefault(
      KataAnalysisParameter parameter, boolean wasEnabled) throws Exception {
    onEdt(
        () -> {
          configureEnabled(parameter, wasEnabled);
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          for (String draft : List.of("", "-", "NaN", "Infinity", "99")) {
            field(parameter).setText(draft);
            checkbox(parameter).doClick(0);
            assertEquals(wasEnabled, checkbox(parameter).isSelected());
            assertTrue(field(parameter).isEnabled(), "A rejected value must remain repairable");
            assertEquals(draft, field(parameter).getText());
            assertUnchanged(before);
          }
        });
  }

  @ParameterizedTest
  @CsvSource({"WRN,0", "WRN,2", "WRN,1.25", "PDA,-3", "PDA,0", "PDA,3", "PDA,-1.25"})
  void validReplacementAppliesOnlyTheFinalValueAndOnlyWrnInvalidatesAnalysis(
      KataAnalysisParameter parameter, String draft) throws Exception {
    onEdt(
        () -> {
          field(parameter).setText(draft);
          String canonical = String.valueOf(Double.parseDouble(draft));
          assertEquals(List.of(command(parameter, canonical)), engine.commands);
          assertEquals(canonical, appliedText(parameter));
          assertEquals(canonical, Lizzie.config.uiConfig.getString(parameter.configKey));
          assertEquals(1, engine.ponders);
          assertEquals(parameter == KataAnalysisParameter.WRN, root.isChanged);
          assertEquals(parameter == KataAnalysisParameter.WRN, current.isChanged);
          assertEquals(AppleStyleSupport.validFieldBackground(), field(parameter).getBackground());
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void validSelectionStillReachesEngineWhenSavedSettingMatches(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          // An engine status refresh can differ from the saved auto-load preference.
          if (parameter == KataAnalysisParameter.WRN) menu.setUseWrn(false, "0");
          else menu.setUseGfPda(false, "0");
          field(parameter).setText(appliedText(parameter));
          assertTrue(engine.commands.isEmpty());
          checkbox(parameter).doClick(0);
          assertEquals(List.of(command(parameter, appliedText(parameter))), engine.commands);
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void equivalentDocumentEventsPreserveSettingsEngineAndAnalysis(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          List<String> drafts = parameter == KataAnalysisParameter.WRN
              ? List.of("0.5", "0.50", " +5e-1 ")
              : List.of("-0.5", "-0.50", " -5e-1 ");
          for (String draft : drafts) {
            field(parameter).setText("-");
            field(parameter).setText(draft);
            notifyDocumentChanged(field(parameter));
            assertUnchanged(before);
            assertEquals(draft, field(parameter).getText());
            assertEquals(AppleStyleSupport.validFieldBackground(), field(parameter).getBackground());
          }
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void observedValueIsTheComparisonBaselineInsteadOfTheSavedPreference(
      KataAnalysisParameter parameter) throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          menu.setPdaAndWrn(1.25, 1.25);
          field(parameter).setText("1.250");
          assertUnchanged(before);

          field(parameter).setText(appliedText(parameter));
          assertEquals(List.of(command(parameter, appliedText(parameter))), engine.commands);
          assertEquals(1, engine.ponders);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anotherForegroundEngineShowsItsOwnValuesWithoutChangingThem(boolean autoLoad)
      throws Exception {
    onEdt(
        () -> {
          Lizzie.config.autoLoadKataEngineWRN = Lizzie.config.autoLoadKataEnginePDA = autoLoad;
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          RecordingEngine second = recordingEngine();
          second.confirm(0.3, 0.0);
          engine.confirm(0.5, -0.5);

          Lizzie.leelaz = second;
          menu.refreshBreadthAdmission();
          assertShown(true, "0.3", false, "0.0");
          assertEquals("0.3", Lizzie.config.txtKataEngineWRN);
          assertFalse(Lizzie.config.chkKataEnginePDA);

          second.confirm(0.0, 1.25);
          Lizzie.leelaz = engine;
          menu.refreshBreadthAdmission();
          assertShown(true, "0.5", true, "-0.5");
          Lizzie.leelaz = second;
          menu.refreshBreadthAdmission();
          assertShown(false, "0.0", true, "1.25");
          assertFalse(Lizzie.config.chkKataEngineWRN);

          assertTrue(engine.commands.isEmpty() && second.commands.isEmpty());
          assertEquals(0, engine.output.size() + second.output.size());
          assertTrue(before.similar(Lizzie.config.uiConfig), "showing a value saves nothing");
        });
  }

  @Test
  void refreshKeepsAnEditTheSameEngineHasNotConfirmedYet() throws Exception {
    onEdt(
        () -> {
          engine.confirm(0.5, -0.5);
          menu.txtWRN.setText("1.25");
          menu.refreshBreadthAdmission();
          assertShown(true, "1.25", true, "-0.5");
          assertEquals("1.25", Lizzie.config.txtKataEngineWRN);
        });
  }

  @Test
  void foregroundEngineThatWasNeverAskedIsAskedOnce() throws Exception {
    onEdt(
        () -> {
          RecordingEngine second = recordingEngine();
          Lizzie.leelaz = second;
          menu.refreshBreadthAdmission();
          menu.refreshBreadthAdmission();
          String sent = second.output.toString(java.nio.charset.StandardCharsets.UTF_8);
          assertEquals(2, sent.split("kata-get-param ", -1).length - 1, sent);
          assertShown(true, "0.5", true, "-0.5");
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void shownValueIsSentAgainWhenTheEngineNoLongerHasIt(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          String shown = appliedText(parameter);
          engine.confirm(0.5, -0.5);
          field(parameter).setText(shown);
          assertTrue(engine.commands.isEmpty(), engine.commands.toString());

          engine.confirm(1.5, 1.5); // As after a console command.
          field(parameter).setText(shown);
          assertEquals(List.of(command(parameter, shown)), engine.commands);
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void withoutAnEngineAnInputIsRefusedQuietly(KataAnalysisParameter parameter) throws Exception {
    onEdt(
        () -> {
          // The placeholder in front before any engine was started.
          Leelaz none = new Leelaz("");
          none.isKatago = none.isLoaded = true;
          Lizzie.leelaz = none;
          field(parameter).setText("1.25");
          checkbox(parameter).doClick(0);
          assertTrue(checkbox(parameter).isSelected());
          assertUnchanged(new JSONObject(Lizzie.config.uiConfig.toString()));
        });
  }

  @Test
  void valuesOfAnEngineLeavingTheForegroundAreNotShownAsThoseOfTheNext() throws Exception {
    RecordingEngine second = recordingEngine();
    RecordingEngine third = recordingEngine();
    second.confirm(0.3, 0.0);
    third.confirm(1.0, 1.0);
    Lizzie.setPrimaryEngine(second);
    Thread change = new Thread(() -> Lizzie.setPrimaryEngine(third), "foreground change");
    second.onRead =
        () -> {
          change.start();
          while (change.isAlive() && change.getState() != Thread.State.WAITING) Thread.onSpinWait();
        };
    onEdt(menu::refreshBreadthAdmission);
    change.join();
    assertSame(third, Lizzie.leelaz);
    onEdt(
        () -> {
          menu.refreshBreadthAdmission();
          assertShown(true, "1.0", true, "1.0");
        });
  }

  @Test
  void humanMoveGameLocksTheBreadthAndLeavesTheEngineItsOwn() throws Exception {
    onEdt(
        () -> {
          LizzieFrame frame = allocate(StoppableFrame.class);
          Lizzie.frame = frame;
          Lizzie.config.extraMode = ExtraMode.Normal;
          Lizzie.engineManager = allocate(EngineManager.class);
          LizzieFrame.toolbar = allocate(BottomToolbar.class);
          LizzieFrame.boardRenderer = allocate(BoardRenderer.class);
          menu.byoyomiTime = new JFontLabel();
          // The game dialog brought another engine to the front while the toolbar showed 0.5.
          RecordingEngine second = recordingEngine();
          second.confirm(0.3, 0.0);
          Lizzie.leelaz = second;
          Lizzie.config.genmoveGameNoTime = true;
          LizzieFrame.HumanGameStart start = frame.new HumanGameStart(second, false, () -> {});
          start.start();
        });
    onEdt(
        () -> {
          LizzieFrame frame = Lizzie.frame;
          RecordingEngine second = (RecordingEngine) Lizzie.leelaz;
          assertEquals("0.3", menu.txtWRN.getText());
          assertFalse(menu.chkWRN.isEnabled() || menu.txtWRN.isEnabled(), "locked by the start");

          frame.stopAiPlayingAndPolicy();
          assertFalse(frame.isPlayingAgainstLeelaz);
          assertTrue(second.commands.isEmpty(), second.commands.toString());
        });
    onEdt(
        () -> {
          assertTrue(menu.chkWRN.isEnabled(), "the end of the game unlocks the breadth");
          assertShown(true, "0.3", false, "0.0");
        });
  }

  private static final class StoppableFrame extends LizzieFrame {
    @Override
    public void setAsMain() {}
  }

  private void assertShown(boolean useWrn, String wrn, boolean usePda, String pda) {
    assertEquals(useWrn, menu.chkWRN.isSelected());
    assertEquals(wrn, menu.txtWRN.getText());
    assertEquals(useWrn, menu.txtWRN.isEnabled());
    assertEquals(usePda, menu.chkPDA.isSelected());
    assertEquals(pda, menu.txtGfPDA.getText());
    assertEquals(usePda, menu.txtGfPDA.isEnabled());
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void equivalentInputAfterARealEditDoesNotInvalidateAnalysisAgain(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          field(parameter).setText("1.25");
          assertEquals(List.of(command(parameter, "1.25")), engine.commands);
          engine.commands.clear();
          long rootRevision = root.primaryAnalysisRevision();
          long currentRevision = current.primaryAnalysisRevision();
          field(parameter).setText("1.250");
          assertTrue(engine.commands.isEmpty(), engine.commands.toString());
          assertEquals(1, engine.ponders);
          assertEquals(rootRevision, root.primaryAnalysisRevision());
          assertEquals(currentRevision, current.primaryAnalysisRevision());
          assertEquals("1.25", appliedText(parameter));
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void signedZeroIsAnEquivalentDisplayedValue(KataAnalysisParameter parameter) throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          if (parameter == KataAnalysisParameter.WRN) menu.setUseWrn(true, "0.0");
          else menu.setUseGfPda(true, "0.0");
          field(parameter).setText("-0.0");
          assertUnchanged(before);
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void unknownDisplayedValueDoesNotSuppressAValidInput(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          if (parameter == KataAnalysisParameter.WRN) menu.setUseWrn(true, "");
          else menu.setUseGfPda(true, "");
          field(parameter).setText(appliedText(parameter));
          assertEquals(List.of(command(parameter, appliedText(parameter))), engine.commands);
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void disabledDraftCanBeRepairedThenEnabledAndDisabled(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          configureEnabled(parameter, false);
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          field(parameter).setText("");
          checkbox(parameter).doClick(0);
          assertFalse(checkbox(parameter).isSelected());
          field(parameter).setText("1.25");
          assertUnchanged(before);
          checkbox(parameter).doClick(0);
          assertTrue(checkbox(parameter).isSelected());
          assertEquals(List.of(command(parameter, "1.25")), engine.commands);
          assertEquals("1.25", appliedText(parameter));
          checkbox(parameter).doClick(0);
          assertEquals(
              List.of(command(parameter, "1.25"), command(parameter, "0.0")), engine.commands);
          assertEquals("1.25", appliedText(parameter), "Disabling retains the last valid value");
          assertFalse(field(parameter).isEnabled());
        });
  }

  @Test
  void unavailableEngineRejectsAlreadyQueuedValidDraftAndCheckboxEvent() throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          engine.breadthBlocked = true;
          // Admission can change before the deferred enabled-state update reaches the EDT.
          menu.txtWRN.setText("1.25");
          menu.chkWRN.setSelected(false);
          for (var listener : menu.chkWRN.getActionListeners()) {
            listener.actionPerformed(new java.awt.event.ActionEvent(menu.chkWRN, 0, "queued"));
          }
          assertUnchanged(before);
          assertTrue(menu.chkWRN.isSelected());
          assertFalse(menu.chkWRN.isEnabled());
          assertFalse(menu.txtWRN.isEnabled());
          assertEquals("1.25", menu.txtWRN.getText());
          engine.breadthBlocked = false;
          menu.refreshBreadthAdmission();
          assertTrue(menu.chkWRN.isEnabled());
          assertTrue(menu.txtWRN.isEnabled());
          assertUnchanged(before);
          menu.txtWRN.setText("1.250");
          assertEquals(List.of(command(KataAnalysisParameter.WRN, "1.25")), engine.commands);
          assertEquals(1, engine.ponders);
        });
  }

  @Test
  void humanGameRejectsValidBreadthWithoutClearingAnalysis() throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          Lizzie.frame.isPlayingAgainstLeelaz = true;
          menu.txtWRN.setText("1.25");
          assertUnchanged(before);
          assertFalse(menu.chkWRN.isEnabled());
        });
  }

  @Test
  void engineDisplayRefreshDoesNotApplyAndClearsObsoleteInputErrors() throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          menu.txtWRN.setText("-");
          menu.txtGfPDA.setText("-");
          menu.setPdaAndWrn(-1, 1);
          assertUnchanged(before);
          assertEquals(AppleStyleSupport.validFieldBackground(), menu.txtWRN.getBackground());
          assertEquals(AppleStyleSupport.validFieldBackground(), menu.txtGfPDA.getBackground());
        });
  }

  @ParameterizedTest
  @CsvSource({"WRN,true", "WRN,false", "PDA,true", "PDA,false"})
  void analysisGamesRejectQueuedToolbarEditsUntilTheirOwnershipEnds(
      KataAnalysisParameter parameter, boolean starting) throws Exception {
    onEdt(
        () -> {
          RecordingEngine second = publishGame(EngineGamePlayMode.ANALYSIS, starting);
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());

          // The game can take ownership before the deferred toolbar refresh reaches the EDT.
          for (String draft : List.of("-", "1.25")) {
            field(parameter).setText(draft);
            queuedCheckboxAction(parameter, false);
            assertUnchanged(before);
            assertTrue(second.commands.isEmpty());
            assertEquals(0, second.ponders);
            assertTrue(checkbox(parameter).isSelected(), "a queued toggle must roll back");
            assertFalse(checkbox(parameter).isEnabled());
            assertFalse(field(parameter).isEnabled());
            assertEquals(draft, field(parameter).getText());
            assertEquals(
                Lizzie.resourceBundle.getString("EngineGameParameters.useGamePanel"),
                field(parameter).getToolTipText());
          }

          EngineGameSnapshotFixtures.publishIdle();
          menu.refreshBreadthAdmission();
          assertTrue(checkbox(parameter).isEnabled());
          assertTrue(field(parameter).isEnabled());
          assertUnchanged(before); // Releasing ownership does not replay the blocked draft.
          field(parameter).setText("1.5");
          assertEquals(List.of(command(parameter, "1.5")), engine.commands);
          assertTrue(second.commands.isEmpty(), "ordinary analysis only changes the primary");
          assertEquals("1.5", appliedText(parameter));
          assertEquals(1, engine.ponders);
          assertEquals(parameter == KataAnalysisParameter.WRN, root.isChanged);
          assertEquals(parameter == KataAnalysisParameter.WRN, current.isChanged);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void genmoveGamesKeepWrnLockedAndValidatePdaForBothParticipants(boolean starting)
      throws Exception {
    onEdt(
        () -> {
          RecordingEngine second = publishGame(EngineGamePlayMode.GENMOVE, starting);
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          menu.txtWRN.setText("1.25");
          queuedCheckboxAction(KataAnalysisParameter.WRN, false);
          assertUnchanged(before);
          assertTrue(second.commands.isEmpty());
          assertTrue(menu.chkWRN.isSelected());
          assertFalse(menu.chkWRN.isEnabled());
          assertFalse(menu.txtWRN.isEnabled());
          assertTrue(menu.chkPDA.isEnabled());
          assertTrue(menu.txtGfPDA.isEnabled());

          for (String draft : List.of("-", "NaN", "-3.1", "3.1")) {
            menu.txtGfPDA.setText(draft);
            menu.chkPDA.doClick(0);
            assertUnchanged(before);
            assertTrue(second.commands.isEmpty());
            assertTrue(menu.chkPDA.isSelected(), "invalid PDA must not apply a default");
            assertTrue(menu.txtGfPDA.isEnabled(), "invalid PDA remains repairable in genmove");
            assertEquals(draft, menu.txtGfPDA.getText());
            assertEquals(
                AppleStyleSupport.errorFieldBackground(), menu.txtGfPDA.getBackground());
          }

          menu.txtGfPDA.setText("1.25");
          assertEquals(List.of(command(KataAnalysisParameter.PDA, "1.25")), engine.commands);
          assertEquals(engine.commands, second.commands);
          assertEquals("1.25", Lizzie.config.txtKataEnginePDA);
          assertEquals("1.25", Lizzie.config.uiConfig.getString("txt-kata-engine-pda"));
          assertEquals(AppleStyleSupport.validFieldBackground(), menu.txtGfPDA.getBackground());
          menu.chkPDA.doClick(0);
          assertEquals(
              List.of(
                  command(KataAnalysisParameter.PDA, "1.25"),
                  command(KataAnalysisParameter.PDA, "0.0")),
              engine.commands);
          assertEquals(engine.commands, second.commands);
          assertEquals("1.25", Lizzie.config.txtKataEnginePDA, "disable retains the applied value");
          assertFalse(Lizzie.config.chkKataEnginePDA);
          assertFalse(menu.chkPDA.isSelected());
          assertFalse(menu.txtGfPDA.isEnabled());
          assertEquals(2, engine.ponders);
          assertEquals(0, second.ponders);
          assertFalse(root.isChanged);
          assertFalse(current.isChanged);
          assertEquals(500, root.getPlayouts());
          assertEquals(1000, current.getPlayouts());
        });
  }

  @Test
  void gameRestoreUsesAppliedWrnAndPreservesAnInvalidDraft() throws Exception {
    engine.confirm(0.5, -0.5);
    onEdt(
        () -> {
          menu.txtWRN.setText("99");
          Lizzie.config.disableWRNInGame = true;
          Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
          Lizzie.frame.clearWRNforGame();
          engine.answer();
          assertFalse(Lizzie.config.chkKataEngineWRN);
          Lizzie.frame.restoreWRN();
          engine.answer();
          assertEquals(0.5, engine.engineWrn);
        });
    onEdt(
        () -> {
          assertTrue(menu.chkWRN.isSelected());
          assertEquals("99", menu.txtWRN.getText());
          assertEquals("0.5", Lizzie.config.txtKataEngineWRN);
          assertTrue(Lizzie.config.chkKataEngineWRN);
          assertFalse(root.isChanged);
          assertFalse(current.isChanged);
        });
  }

  @Test
  void breadthThatWasOffStaysOffAfterAGameThoughItLoadsAtStartup() throws Exception {
    onEdt(
        () -> {
          Lizzie.config.autoLoadKataEngineWRN = true;
          menu.chkWRN.doClick(0);
          engine.confirm(0, -0.5);
          Lizzie.config.disableWRNInGame = true;
          Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
          Lizzie.frame.clearWRNforGame();
          engine.answer();
          Lizzie.frame.restoreWRN();
          engine.answer();
        });
    onEdt(
        () -> {
          assertFalse(menu.chkWRN.isSelected());
          assertFalse(Lizzie.config.chkKataEngineWRN);
          assertTrue(Lizzie.config.autoLoadKataEngineWRN);
          assertEquals(0, engine.engineWrn);
        });
  }

  @Test
  void restoredWrnRetainsTheDisplayedValueForEquivalentInput() throws Exception {
    engine.confirm(0.5, -0.5);
    onEdt(
        () -> {
          Lizzie.config.disableWRNInGame = true;
          Lizzie.frame.isAnaPlayingAgainstLeelaz = true;
          Lizzie.frame.clearWRNforGame();
          assertFalse(menu.chkWRN.isSelected());
          engine.answer();
          Lizzie.frame.restoreWRN();
          engine.answer();
        });
    onEdt(
        () -> {
          assertTrue(menu.chkWRN.isSelected());
          assertTrue(menu.txtWRN.isEnabled());
          assertEquals(0.5, engine.engineWrn);
          engine.commands.clear();
          long rootRevision = root.primaryAnalysisRevision();
          long currentRevision = current.primaryAnalysisRevision();
          int ponders = engine.ponders;

          menu.txtWRN.setText("0.50");
          assertTrue(engine.commands.isEmpty(), engine.commands.toString());
          assertEquals(ponders, engine.ponders);
          assertEquals(rootRevision, root.primaryAnalysisRevision());
          assertEquals(currentRevision, current.primaryAnalysisRevision());
        });
  }

  private RecordingEngine publishGame(EngineGamePlayMode mode, boolean starting) throws Exception {
    RecordingEngine second = recordingEngine();
    EngineGameSnapshot.BatchActive playing =
        (EngineGameSnapshot.BatchActive) EngineGameSnapshotFixtures.playing(mode, RunState.RUNNING);
    engine.oriEngineCommand = playing.batch().first().commands();
    engine.oriEnginename = playing.batch().first().name();
    second.oriEngineCommand = playing.batch().second().commands();
    second.oriEnginename = playing.batch().second().name();
    Lizzie.engineManager = new EngineManager(List.of(engine, second));
    Lizzie.engineGame.publishSnapshotForTest(
        starting
            ? new EngineGameSnapshot.BatchActive(
                playing.batch(), new GameActivity.Starting(playing.view()))
            : playing);
    return second;
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void rejectedCommandPreservesAppliedStateAndSameDraftCanBeRetried(KataAnalysisParameter parameter)
      throws Exception {
    onEdt(
        () -> {
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          try (var reservation = engine.beginExclusiveGtpLifecycleReservation()) {
            assertNotNull(reservation);
            field(parameter).setText("1.25");
            notifyDocumentChanged(field(parameter));
            assertUnchanged(before);
            assertEquals(-0.5, engine.pda);
            assertEquals(-0.5, rememberedPda(engine));
            assertEquals(0, engine.output.size());
            assertEquals("1.25", field(parameter).getText());
          }
          // A repeated value must not be mistaken for an already-applied no-op.
          field(parameter).setText("1.25");
          assertEquals(List.of(command(parameter, "1.25")), engine.commands);
          assertEquals("1.25", appliedText(parameter));
          assertEquals(1, engine.ponders);
          assertEquals(parameter == KataAnalysisParameter.WRN, root.isChanged);
          assertEquals(parameter == KataAnalysisParameter.WRN, current.isChanged);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void pdaKeyEditPreservesRejectedStateAndCommitsEveryAdmittedEngine(boolean mirrored)
      throws Exception {
    onEdt(() -> {
      RecordingEngine second = recordingEngine();
      if (mirrored) {
        Lizzie.config.extraMode = ExtraMode.Double_Engine;
        Lizzie.leelaz2 = second;
      }
      Leelaz occupied = mirrored ? second : engine;
      menu.txtPDA.setText("1.25");
      KeyEvent released = new KeyEvent(menu.txtPDA, KeyEvent.KEY_RELEASED, 0L, 0,
          KeyEvent.VK_5, '5');
      try (var reservation = occupied.beginExclusiveGtpLifecycleReservation()) {
        assertNotNull(reservation);
        for (var listener : menu.txtPDA.getKeyListeners()) listener.keyReleased(released);
        assertEquals(-0.5, engine.pda);
        assertEquals(-0.5, rememberedPda(engine));
        assertEquals(-0.5, second.pda);
        assertEquals(-0.5, rememberedPda(second));
        assertTrue(engine.commands.isEmpty());
        assertEquals(0, engine.output.size());
        assertEquals(0, second.output.size());
        assertEquals(0, engine.ponders);
        assertEquals("1.25", menu.txtPDA.getText());
      }

      for (var listener : menu.txtPDA.getKeyListeners()) listener.keyReleased(released);
      assertEquals(List.of(command(KataAnalysisParameter.PDA, "1.25")), engine.commands);
      assertEquals(1.25, engine.pda);
      assertEquals(1.25, rememberedPda(engine));
      assertEquals(mirrored ? 1.25 : -0.5, second.pda);
      assertEquals(mirrored ? 1.25 : -0.5, rememberedPda(second));
      assertEquals(1, engine.ponders);
    });
  }

  @ParameterizedTest
  @CsvSource({"WRN,true", "WRN,false", "PDA,true", "PDA,false"})
  void rejectedToggleRestoresObservedStateAndRemainsRetryable(
      KataAnalysisParameter parameter, boolean enabled) throws Exception {
    onEdt(
        () -> {
          configureEnabled(parameter, enabled);
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          try (var reservation = engine.beginExclusiveGtpLifecycleReservation()) {
            assertNotNull(reservation);
            checkbox(parameter).doClick(0);
            assertUnchanged(before);
            assertEquals(enabled, checkbox(parameter).isSelected());
            assertEquals(enabled, field(parameter).isEnabled());
            assertEquals(-0.5, engine.pda);
            assertEquals(-0.5, rememberedPda(engine));
            assertEquals(0, engine.output.size());
          }
          checkbox(parameter).doClick(0);
          assertEquals(!enabled, checkbox(parameter).isSelected());
          assertEquals(!enabled, field(parameter).isEnabled());
          assertEquals(1, engine.commands.size());
          assertEquals(1, engine.ponders);
        });
  }

  @ParameterizedTest
  @EnumSource(KataAnalysisParameter.class)
  void rejectedEnableRestoresEngineDisplayEvenWhenConfigRemembersEnabled(
      KataAnalysisParameter parameter) throws Exception {
    onEdt(
        () -> {
          engine.useActualBreadthAvailability = true;
          if (parameter == KataAnalysisParameter.WRN) menu.setUseWrn(false, "0");
          else menu.setUseGfPda(false, "0");
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          try (var reservation = engine.beginExclusiveGtpLifecycleReservation()) {
            assertNotNull(reservation);
            checkbox(parameter).doClick(0);
            assertUnchanged(before);
            assertFalse(checkbox(parameter).isSelected());
            assertFalse(field(parameter).isEnabled());
          }
          menu.refreshBreadthAdmission();
          checkbox(parameter).doClick(0);
          assertEquals(List.of(command(parameter, "0.0")), engine.commands);
          assertTrue(checkbox(parameter).isSelected());
          assertEquals(1, engine.ponders);
        });
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectedGenmoveParticipantPreservesBothEnginesAndSameDraftCanBeRetried(boolean starting)
      throws Exception {
    onEdt(
        () -> {
          RecordingEngine second = publishGame(EngineGamePlayMode.GENMOVE, starting);
          JSONObject before = new JSONObject(Lizzie.config.uiConfig.toString());
          try (var reservation = second.beginExclusiveGtpLifecycleReservation()) {
            assertNotNull(reservation);
            menu.txtGfPDA.setText("1.25");
            assertUnchanged(before);
            assertTrue(second.commands.isEmpty());
            assertEquals(0, engine.output.size());
            assertEquals(0, second.output.size());
            assertEquals(-0.5, engine.pda);
            assertEquals(-0.5, rememberedPda(engine));
            assertEquals(-0.5, second.pda);
            assertEquals(-0.5, rememberedPda(second));
          }
          menu.txtGfPDA.setText("1.25");
          assertEquals(List.of(command(KataAnalysisParameter.PDA, "1.25")), engine.commands);
          assertEquals(engine.commands, second.commands);
          assertEquals("1.25", Lizzie.config.txtKataEnginePDA);
          assertEquals(1.25, engine.pda);
          assertEquals(1.25, second.pda);
          assertEquals(1, engine.ponders);
          assertFalse(root.isChanged);
          assertFalse(current.isChanged);
        });
  }

  private void queuedCheckboxAction(KataAnalysisParameter parameter, boolean selected) {
    JFontCheckBox checkbox = checkbox(parameter);
    checkbox.setSelected(selected);
    for (var listener : checkbox.getActionListeners()) {
      listener.actionPerformed(new java.awt.event.ActionEvent(checkbox, 0, "queued"));
    }
  }

  private void configureEnabled(KataAnalysisParameter parameter, boolean enabled) {
    if (parameter == KataAnalysisParameter.WRN) {
      Lizzie.config.chkKataEngineWRN = enabled;
      Lizzie.config.uiConfig.put("chk-kata-engine-wrn", enabled);
      menu.setUseWrn(enabled, Lizzie.config.txtKataEngineWRN);
    } else {
      Lizzie.config.chkKataEnginePDA = enabled;
      Lizzie.config.uiConfig.put("chk-kata-engine-pda", enabled);
      menu.setUseGfPda(enabled, Lizzie.config.txtKataEnginePDA);
    }
  }

  private JFontTextField field(KataAnalysisParameter parameter) {
    return parameter == KataAnalysisParameter.WRN ? menu.txtWRN : menu.txtGfPDA;
  }

  private static void notifyDocumentChanged(JFontTextField field) {
    AbstractDocument document = (AbstractDocument) field.getDocument();
    var change = document.new DefaultDocumentEvent(
        0, document.getLength(), DocumentEvent.EventType.CHANGE);
    change.end();
    for (var listener : document.getDocumentListeners()) {
      listener.changedUpdate(change);
    }
  }

  private JFontCheckBox checkbox(KataAnalysisParameter parameter) {
    return parameter == KataAnalysisParameter.WRN ? menu.chkWRN : menu.chkPDA;
  }

  private String appliedText(KataAnalysisParameter parameter) {
    return parameter == KataAnalysisParameter.WRN
        ? Lizzie.config.txtKataEngineWRN
        : Lizzie.config.txtKataEnginePDA;
  }

  private static String command(KataAnalysisParameter parameter, String value) {
    return "kata-set-param "
        + (parameter == KataAnalysisParameter.WRN
            ? "analysisWideRootNoise "
            : "playoutDoublingAdvantage ")
        + value;
  }

  private void assertUnchanged(JSONObject before) {
    assertTrue(engine.commands.isEmpty(), engine.commands.toString());
    assertEquals(0, engine.ponders);
    assertTrue(before.similar(Lizzie.config.uiConfig));
    assertEquals("0.5", Lizzie.config.txtKataEngineWRN);
    assertEquals("-0.5", Lizzie.config.txtKataEnginePDA);
    assertEquals(before.getBoolean("chk-kata-engine-wrn"), Lizzie.config.chkKataEngineWRN);
    assertEquals(before.getBoolean("chk-kata-engine-pda"), Lizzie.config.chkKataEnginePDA);
    assertFalse(root.isChanged);
    assertFalse(current.isChanged);
    assertEquals(500, root.getPlayouts());
    assertEquals(1000, current.getPlayouts());
    assertEquals(0, root.primaryAnalysisRevision());
    assertEquals(0, current.primaryAnalysisRevision());
  }

  private static RecordingEngine recordingEngine() throws Exception {
    return new RecordingEngine();
  }

  private static double rememberedPda(Leelaz engine) throws Exception {
    Field field = Leelaz.class.getDeclaredField("pdaBeforeGame");
    field.setAccessible(true);
    return field.getDouble(engine);
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(type));
  }

  private static void onEdt(CheckedRunnable action) throws Exception {
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            action.run();
          } catch (Exception failure) {
            throw new RuntimeException(failure);
          }
        });
  }

  private interface CheckedRunnable {
    void run() throws Exception;
  }

  private static final class RecordingEngine extends Leelaz {
    final List<String> commands = new ArrayList<>();
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    int ponders;
    boolean breadthBlocked;
    boolean useActualBreadthAvailability;
    private Double confirmedWrn;
    private Double confirmedPda;
    private Runnable onRead = () -> {};
    private double engineWrn = 0.5;
    private int answered;

    /** Answers the breadth commands written so far, in order. */
    void answer() throws Exception {
      var respond = Leelaz.class.getDeclaredMethod("processCommandResponseLineForTest", String.class);
      respond.setAccessible(true);
      for (String[] lines = lines(); answered < lines.length; lines = lines()) {
        String line = lines[answered++].trim();
        String id = line.replaceFirst("^(\\d*).*$", "$1");
        String[] words = line.substring(id.length()).trim().split(" ");
        boolean set = words[0].equals("kata-set-param");
        if (set) engineWrn = Double.parseDouble(words[2]);
        respond.invoke(this, "=" + id + " " + (set ? "" : engineWrn));
      }
    }

    private String[] lines() {
      return output.size() == 0 ? new String[0] : output.toString().split("\\R");
    }

    void confirm(double wrn, double pda) {
      confirmedWrn = wrn;
      confirmedPda = pda;
    }

    @Override
    public Double confirmedAnalysisWideRootNoise() {
      Runnable once = onRead;
      onRead = () -> {};
      once.run();
      return confirmedWrn;
    }

    @Override
    public Double confirmedPda() {
      return confirmedPda;
    }

    @Override
    public boolean canSetAnalysisWideRootNoise() {
      // Other rejection tests deliberately pass preflight to exercise the later queue boundary.
      return !breadthBlocked && (!useActualBreadthAvailability || super.canSetAnalysisWideRootNoise());
    }

    private RecordingEngine() throws Exception {
      super("katago gtp");
      var install = Leelaz.class.getDeclaredMethod("installFreshCommandOutputForTest", OutputStream.class);
      install.setAccessible(true);
      install.invoke(this, output);
      started = isLoaded = isKatago = true;
      pda = -0.5;
      Field remembered = Leelaz.class.getDeclaredField("pdaBeforeGame");
      remembered.setAccessible(true);
      remembered.setDouble(this, -0.5);
    }

    @Override
    public void sendCommand(String command) {
      commands.add(command);
    }

    @Override
    public boolean trySetPda(String value) {
      boolean accepted = super.trySetPda(value);
      if (accepted) commands.add(command(KataAnalysisParameter.PDA, value));
      return accepted;
    }

    @Override
    public boolean trySetAnalysisWideRootNoise(String value) {
      boolean accepted = super.trySetAnalysisWideRootNoise(value);
      if (accepted) commands.add(command(KataAnalysisParameter.WRN, value));
      return accepted;
    }

    @Override
    public boolean trySetPdaForGame(String value, Leelaz second) {
      boolean accepted = super.trySetPdaForGame(value, second);
      if (accepted) {
        commands.add(command(KataAnalysisParameter.PDA, value));
        ((RecordingEngine) second).commands.add(command(KataAnalysisParameter.PDA, value));
      }
      return accepted;
    }

    @Override
    public boolean isPondering() {
      return true;
    }

    @Override
    public void ponder() {
      ponders++;
    }
  }
}
