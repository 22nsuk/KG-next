package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.EngineManager;
import featurecat.lizzie.analysis.Leelaz;
import featurecat.lizzie.enginegame.EngineGameSnapshotFixtures;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.swing.JButton;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What tells the user that the engines rest once a game between them is over. */
class AnalysisStateAfterEngineGameTest {
  private final Config previousConfig = Lizzie.config;
  private final LizzieFrame previousFrame = Lizzie.frame;
  private final BottomToolbar previousToolbar = LizzieFrame.toolbar;
  private final Leelaz previousEngine = Lizzie.leelaz;
  private final boolean previousEmpty = EngineManager.isEmpty;
  private final JFontMenu previousMenu = Menu.engineMenu;

  @BeforeEach
  void usesAnEngine(@TempDir Path directory) throws Exception {
    Lizzie.config = ConfigTestHelper.createBootstrapped(directory);
    Lizzie.setPrimaryEngine(new Leelaz("katago gtp"));
    Lizzie.leelaz.oriEnginename = "A";
    EngineManager.isEmpty = false;
  }

  @AfterEach
  void restores() {
    EngineGameSnapshotFixtures.publishIdle();
    Lizzie.config = previousConfig;
    Lizzie.frame = previousFrame;
    LizzieFrame.toolbar = previousToolbar;
    Lizzie.setPrimaryEngine(previousEngine);
    EngineManager.isEmpty = previousEmpty;
    Menu.engineMenu = previousMenu;
  }

  /** The engine that has just moved may be in front, so the title of a game never asks for it. */
  @ParameterizedTest
  @CsvSource({
    "true, true, false, true", "true, true, true, true", "true, false, false, true",
    "false, true, true, false", "false, true, false, true", "false, false, false, false"
  })
  void theTitleKeepsTheResultButNotTheSpeedOfARestingEngine(
      boolean playing, boolean pondering, boolean rests, boolean speed) throws Exception {
    TitleFrame frame = allocate(TitleFrame.class);
    for (String name : List.of("playerTitle", "resultTitle", "webBoardSuffix"))
      set(LizzieFrame.class, frame, name, "");
    set(LizzieFrame.class, frame, "DEFAULT_TITLE", "KG-next");
    set(LizzieFrame.class, frame, "visitsString", "137 visits/s");
    frame.hasEnginePkTitile = true;
    frame.enginePkTitile = "A 1:0 C";
    Lizzie.config.showTitleWr = false;
    if (playing) EngineGameSnapshotFixtures.publishPlaying();
    engineIs(pondering, rests);

    frame.updateTitle();

    assertEquals("A 1:0 C", frame.title.substring(0, 7));
    assertEquals(speed, frame.title.contains("137 visits/s"), frame.title);
  }

  /** Both buttons say what a press of them does. */
  @Test
  void theButtonOfTheDetailedToolbarFollowsTheAnalysis() throws Exception {
    BottomToolbar toolbar = new BottomToolbar();
    LizzieFrame.toolbar = toolbar;
    Lizzie.frame = allocate(TitleFrame.class);
    Menu.engineMenu = new JFontMenu("A");
    Menu menu = allocate(Menu.class);
    String pause = Lizzie.resourceBundle.getString("BottomToolbar.detail.pause");
    String goOn = Lizzie.resourceBundle.getString("BottomToolbar.detail.continue");
    JButton detail =
        Arrays.stream(toolbar.anaPanel.getComponents())
            .filter(each -> each instanceof JButton button && button.getText().equals(pause))
            .map(JButton.class::cast)
            .findFirst()
            .orElse(null);
    assertNotNull(detail);
    for (boolean on : new boolean[] {false, true, false}) {
      menu.toggleEngineMenuStatus(on, false);
      SwingUtilities.invokeAndWait(() -> {});
      assertEquals(on ? pause : goOn, detail.getText());
      assertEquals(
          Lizzie.resourceBundle.getString(
              on ? "BottomToolbar.pauseAnalyse" : "BottomToolbar.analyse"),
          toolbar.analyse.getText());
    }
    // The toolbar may still be under construction.
    LizzieFrame.toolbar = allocate(BottomToolbar.class);
    List<Throwable> failures = new CopyOnWriteArrayList<>();
    var previousHandler = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> failures.add(failure));
    try {
      menu.toggleEngineMenuStatus(true, false);
      SwingUtilities.invokeAndWait(() -> {});
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previousHandler);
    }
    assertEquals(List.of(), failures);
  }

  private static void engineIs(boolean pondering, boolean rests) throws Exception {
    set(Leelaz.class, Lizzie.leelaz, "isPondering", pondering);
    set(Leelaz.class, Lizzie.leelaz, "stoppedByEndOfEngineGame", rests);
  }

  private static void set(Class<?> owner, Object target, String name, Object value)
      throws Exception {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  @SuppressWarnings("unchecked")
  private static <T> T allocate(Class<T> type) throws Exception {
    Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (T) ((sun.misc.Unsafe) field.get(null)).allocateInstance(type);
  }

  private static final class TitleFrame extends LizzieFrame {
    private String title;

    @Override
    public void setTitle(String title) {
      this.title = title;
    }
  }
}
