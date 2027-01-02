package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.TestTempFolders;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import javax.swing.JCheckBox;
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
    Lizzie.frame = AiTimesWindow.allocate(LizzieFrame.class);
    Lizzie.engineManager = AiTimesWindow.allocate(EngineManager.class);
    Lizzie.leelaz = engine = new RestingEngine();
    BottomToolbar toolbar = LizzieFrame.toolbar = AiTimesWindow.allocate(BottomToolbar.class);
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
    "toolbar, '', +500, '', /500/", "toolbar, '', '1 000', '', /1000/", "toolbar, 2.5, '', '', 2//",
    "toolbar, 120, '+1,000', +4294967297, 120//", "toolbar, '', '+1,000', '', refused",
    "toolbar, 7, 800, 50, 7/800/50", "game by the net alone, '', '', '', //", "none, '', '', '', //"
  })
  void anEngineThatPlaysByItselfKeepsALimit(
      String play, String time, String total, String first, String limits) throws Exception {
    LizzieFrame.toolbar.isAutoPlay = !play.equals("none");
    Lizzie.frame.isAnaPlayingAgainstLeelaz = play.startsWith("game");
    Lizzie.config.UsePureNetInGame = play.contains("net");
    engine.isheatmap = play.equals("game by the net alone");
    boolean refused = limits.equals("refused");

    assertEquals(!refused, AiTimesWindow.confirm(time, total, first));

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
