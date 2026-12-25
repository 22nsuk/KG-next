package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The percentages of random moves: typed for an engine game, and read from saved settings. */
class RandomMoveSettingsTest {
  @TempDir private Path directory;
  private Config previousConfig;
  private BottomToolbar previousToolbar;

  @BeforeEach
  void useOwnSettings() throws Exception {
    previousConfig = Lizzie.config;
    previousToolbar = LizzieFrame.toolbar;
    Lizzie.config = ConfigTestHelper.createBootstrapped(directory);
    LizzieFrame.toolbar = new BottomToolbar();
  }

  @AfterEach
  void restoreSettings() {
    Lizzie.config = previousConfig;
    LizzieFrame.toolbar = previousToolbar;
  }

  @ParameterizedTest
  @ValueSource(strings = {"1e999", "21.600000000000001"})
  void oneNumberThatCannotBeUsedChangesNoEngineGameSetting(String number) throws Exception {
    for (int field = 0; field < 4; field++) {
      EnginePkConfig dialog = dialog();
      JFontTextField[] fields = decimals(dialog);
      for (JFontTextField each : fields) each.setText("7.5");
      fields[field].setText(number);
      assertEquals(number, fields[field].getText(), "the field takes it");
      dialog.txtRandomMove.setText("9");
      dialog.chkRandomMove.setSelected(true);
      dialog.chkRandomMoveVists.setSelected(true);
      String before = engineGameSettings();
      String saved = Lizzie.config.uiConfig.toString();
      assertFalse(dialog.applyChange());
      assertEquals(before, engineGameSettings(), "field " + field);
      assertEquals(saved, Lizzie.config.uiConfig.toString());
    }
  }

  @Test
  void usableNumbersChangeTheEngineGameAndAnEmptyFieldKeepsItsValue() throws Exception {
    EnginePkConfig dialog = dialog();
    JFontTextField[] fields = decimals(dialog);
    for (JFontTextField each : fields) each.setText("7.5");
    fields[0].setText("");
    double firstResign = Lizzie.config.firstEngineResignWinrate;
    dialog.txtRandomMove.setText("9");
    dialog.chkRandomMove.setSelected(true);
    dialog.chkRandomMoveVists.setSelected(true);
    assertTrue(dialog.applyChange());
    assertEquals(firstResign + " 7.5 true 9 7.5 true 7.5", engineGameSettings());
    assertEquals(7.5, Lizzie.config.uiConfig.getDouble("percents-random-visits"));
  }

  @Test
  void savedNumbersThatAreNotFiniteFallBackToTheDefaults() throws Exception {
    BigDecimal huge = new BigDecimal("1e999");
    JSONObject ui = new JSONObject();
    ui.put("anagame-random-winratediff", huge);
    ui.put("anagame-random-playoutdiff", huge);
    ui.put("percents-random-visits", "NaN");
    Files.writeString(
        directory.resolve("config.txt"), new JSONObject().put("ui", ui).toString());
    Lizzie.config = ConfigTestHelper.createBootstrapped(directory);
    assertEquals(0.5, Lizzie.config.anaGameRandomWinrateDiff);
    assertEquals(5, Lizzie.config.anaGameRandomPlayoutsDiff);
    assertEquals(10, Lizzie.config.percentsRandomVisits);

    double unsaved = LizzieFrame.toolbar.randomDiffWinrate;
    Lizzie.config.persistedUi = new JSONObject().put("toolbar-parameter", toolbar(huge));
    assertEquals(unsaved, new BottomToolbar().randomDiffWinrate);
    Lizzie.config.persistedUi = new JSONObject().put("toolbar-parameter", toolbar(1.25));
    assertEquals(1.25, new BottomToolbar().randomDiffWinrate);
  }

  private static JSONArray toolbar(Number randomDiffWinrate) {
    JSONArray values = new JSONArray();
    for (int index = 0; index < 51; index++) values.put(-1);
    for (int index : new int[] {30, 31, 35, 37, 44, 47, 48, 49, 50}) values.put(index, false);
    return values.put(46, randomDiffWinrate);
  }

  private static JFontTextField[] decimals(EnginePkConfig dialog) {
    return new JFontTextField[] {
      dialog.txtresignSettingBlack2,
      dialog.txtresignSettingWhite2,
      dialog.txtRandomDiffWinrate,
      dialog.txtRandomMoveVists
    };
  }

  private static String engineGameSettings() {
    return Lizzie.config.firstEngineResignWinrate
        + " "
        + Lizzie.config.secondEngineResignWinrate
        + " "
        + LizzieFrame.toolbar.isRandomMove
        + " "
        + LizzieFrame.toolbar.randomMove
        + " "
        + LizzieFrame.toolbar.randomDiffWinrate
        + " "
        + Lizzie.config.checkRandomVisits
        + " "
        + Lizzie.config.percentsRandomVisits;
  }

  /** The dialog with its fields but no window, which a headless run cannot open. */
  private static EnginePkConfig dialog() throws Exception {
    Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafe.setAccessible(true);
    EnginePkConfig dialog =
        (EnginePkConfig)
            ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(EnginePkConfig.class);
    Field bundle = EnginePkConfig.class.getDeclaredField("resourceBundle");
    bundle.setAccessible(true);
    bundle.set(dialog, Lizzie.resourceBundle);
    Method controls = EnginePkConfig.class.getDeclaredMethod("initControls", boolean.class);
    controls.setAccessible(true);
    controls.invoke(dialog, true);
    Method values = EnginePkConfig.class.getDeclaredMethod("initControlValues");
    values.setAccessible(true);
    values.invoke(dialog);
    return dialog;
  }
}
