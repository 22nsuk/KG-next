package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.TestTempFolders;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFormattedTextField;
import javax.swing.JTextField;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SetAiTimesTest {
  private final Config configBefore = Lizzie.config;
  private final LizzieFrame frameBefore = Lizzie.frame;
  private final Leelaz engineBefore = Lizzie.leelaz;
  private final EngineManager managerBefore = Lizzie.engineManager;
  private final BottomToolbar toolbarBefore = LizzieFrame.toolbar;
  private RestingEngine engine;

  @BeforeEach
  void openWindow() throws Exception {
    Lizzie.config = ConfigTestHelper.createForTests(TestTempFolders.create("lizzie-ai-times"));
    Lizzie.config.uiConfig = new JSONObject();
    Lizzie.config.leelazConfig = new JSONObject();
    Lizzie.config.maxGameThinkingTimeSeconds = 9;
    Lizzie.config.advanceTimeSettings = false;
    Lizzie.config.kataTimeSettings = false;
    Lizzie.config.genmoveGameNoTime = false;
    Lizzie.frame = allocate(LizzieFrame.class);
    Lizzie.engineManager = allocate(EngineManager.class);
    Lizzie.leelaz = engine = new RestingEngine();
    BottomToolbar toolbar = LizzieFrame.toolbar = allocate(BottomToolbar.class);
    toolbar.chkAutoPlayTime = new JCheckBox("", true);
    toolbar.txtAutoPlayTime = new JTextField("3");
    toolbar.chkAutoPlayPlayouts = new JCheckBox();
    toolbar.txtAutoPlayPlayouts = new JTextField();
    toolbar.chkAutoPlayFirstPlayouts = new JCheckBox();
    toolbar.txtAutoPlayFirstPlayouts = new JTextField();
  }

  @AfterEach
  void closeWindow() {
    Lizzie.config = configBefore;
    Lizzie.frame = frameBefore;
    Lizzie.leelaz = engineBefore;
    Lizzie.engineManager = managerBefore;
    LizzieFrame.toolbar = toolbarBefore;
  }

  /**
   * An engine that plays by itself needs a limit for its search. Without such a play the window
   * sets the clock of an ordinary game, and the limits may stay empty.
   */
  @ParameterizedTest
  @CsvSource({
    "game, '', '', '', refused", "game, 0, x, -3, refused", "toolbar, '', '', '', refused",
    "toolbar with the net of the last game, '', '', '', refused",
    "game by the net after its heat map was hidden, '', '', '', refused",
    "game, 5, '', '', 5//", "game, '', 800, '', /800/", "game, x, '', 50, //50",
    "toolbar, 7, 800, 50, 7/800/50", "game by the net alone, '', '', '', //", "none, '', '', '', //"
  })
  void anEngineThatPlaysByItselfKeepsALimit(
      String play, String time, String total, String first, String limits) throws Exception {
    LizzieFrame.toolbar.isAutoPlay = !play.equals("none");
    Lizzie.frame.isAnaPlayingAgainstLeelaz = play.startsWith("game");
    Lizzie.config.UsePureNetInGame = play.contains("net");
    engine.isheatmap = play.equals("game by the net alone");
    boolean refused = limits.equals("refused");

    assertEquals(!refused, confirm(time, total, first));

    assertEquals(refused ? "3//" : limits, limits());
    assertEquals(!refused, Lizzie.config.genmoveGameNoTime, "the clock that was chosen with them");
    assertEquals(refused ? 9 : 2, Lizzie.config.maxGameThinkingTimeSeconds);
    assertEquals(!refused, Lizzie.config.leelazConfig.has("play-ponder"), "not all was set");
    assertEquals(!refused && play.startsWith("game") ? 1 : 0, engine.searches);
  }

  private static String limits() {
    BottomToolbar toolbar = LizzieFrame.toolbar;
    return shown(toolbar.chkAutoPlayTime, toolbar.txtAutoPlayTime)
        + "/"
        + shown(toolbar.chkAutoPlayPlayouts, toolbar.txtAutoPlayPlayouts)
        + "/"
        + shown(toolbar.chkAutoPlayFirstPlayouts, toolbar.txtAutoPlayFirstPlayouts);
  }

  private static String shown(JCheckBox use, JTextField limit) {
    return use.isSelected() ? limit.getText() : "";
  }

  /** What the button of the window does, with the clock that the engine has of its own. */
  private static boolean confirm(String time, String total, String first) throws Exception {
    SetAiTimes window = allocate(SetAiTimes.class);
    window.chkUseNormal = new JCheckBox();
    window.chkUseAdvTime = new JCheckBox();
    window.chkUseKataTime = new JCheckBox();
    window.chkUseEngineOwned = new JCheckBox("", true);
    window.rdoPonder = new JFontRadioButton();
    window.rdoPonder.setSelected(true);
    window.kataTimeComboBox = new JComboBox<>();
    for (String clock :
        List.of(
            "txtKataTimeSaveMins",
            "txtKataTimeByoyomiSecs",
            "txtKataTimeByoyomiTimes",
            "txtKataTimeFisherIncrementSecs")) {
      field(clock).set(window, new JTextField("1"));
    }
    field("txtSetTime").set(window, new JFormattedTextField("2"));
    field("txtAnaGameTime").set(window, entered(time));
    field("txtAnaGmaePlayouts").set(window, entered(total));
    field("txtAnaGmaeFirstPlayouts").set(window, entered(first));
    Method apply = SetAiTimes.class.getDeclaredMethod("applyChange");
    apply.setAccessible(true);
    return (boolean) apply.invoke(window);
  }

  private static JFontTextField entered(String text) {
    JFontTextField field = new JFontTextField();
    field.setText(text);
    return field;
  }

  private static Field field(String name) throws Exception {
    Field field = SetAiTimes.class.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class RestingEngine extends Leelaz {
    private int searches;

    private RestingEngine() throws Exception {
      super("");
    }

    @Override
    public boolean restsOnTheUsersTurn() {
      return false;
    }

    @Override
    public void ponder() {
      searches++;
    }
  }
}
