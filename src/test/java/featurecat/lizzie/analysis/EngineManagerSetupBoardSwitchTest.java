package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.ExtraMode;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.JFontMenu;
import featurecat.lizzie.gui.Menu;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardHistoryNode;
import featurecat.lizzie.rules.Movelist;
import featurecat.lizzie.rules.RulesLayerTestHarness;
import featurecat.lizzie.rules.SGFParser;
import featurecat.lizzie.rules.Stone;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Switching a 19x19 board to an engine whose own board size is 13x13. */
class EngineManagerSetupBoardSwitchTest {
  private final EngineManager previousManager = Lizzie.engineManager;
  private final JFontMenu previousEngineMenu = Menu.engineMenu;
  private final int previousEngineNo = EngineManager.currentEngineNo;
  private final int previousEngineNo2 = EngineManager.currentEngineNo2;
  private RulesLayerTestHarness rules;
  private AutoCloseable toolbar;
  private SwitchedEngine target;
  private DeferredSynchronizationManager manager;

  @BeforeEach
  void openBoard() throws Exception {
    rules = RulesLayerTestHarness.open(19);
    toolbar = rules.installIdleToolbar();
    Lizzie.config.fastChange = true;
    Lizzie.config.extraMode = ExtraMode.Normal;
    Menu.engineMenu = new JFontMenu();
    SwitchedEngine current = new SwitchedEngine(19);
    current.run();
    target = new SwitchedEngine(13);
    manager = new DeferredSynchronizationManager(List.of(current, target));
    Lizzie.engineManager = manager;
    Lizzie.setPrimaryEngine(current);
    EngineManager.isEmpty = false;
    EngineManager.currentEngineNo = 0;
    EngineManager.currentEngineNo2 = -1;
  }

  @AfterEach
  void closeBoard() throws Exception {
    if (manager.afterSync != null) manager.afterSync.run();
    javax.swing.SwingUtilities.invokeAndWait(() -> {});
    toolbar.close();
    rules.close();
    Lizzie.engineManager = previousManager;
    Menu.engineMenu = previousEngineMenu;
    EngineManager.currentEngineNo = previousEngineNo;
    EngineManager.currentEngineNo2 = previousEngineNo2;
  }

  @ParameterizedTest
  @CsvSource({
    "(;SZ[19]HA[2]AB[pd][dp]), true",
    "(;SZ[19]HA[2]AB[pd][dp]), false",
    "(;SZ[19]AB[pd]AW[dp]PL[W]), true",
    "(;SZ[19]AB[pd]AW[dp]PL[W]), false"
  })
  void stonesPlacedBeforeTheFirstMoveStay(String sgf, boolean running) throws Exception {
    assertTrue(SGFParser.loadFromString(sgf, false));
    BoardHistoryNode root = Lizzie.board.getHistory().getStart();
    Stone[] stones = root.getData().stones.clone();
    if (running) target.run();

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertSame(root, Lizzie.board.getHistory().getStart());
    assertEquals(List.of(stones), List.of(root.getData().stones));
    assertEquals(19, Board.boardWidth);
    assertEquals(19, Board.boardHeight);
    assertEquals(19, target.width);
    assertEquals(19, target.height);
    assertNotNull(manager.synchronization);
    manager.synchronization.run();
    String sent = target.snapshots.get(target.snapshots.size() - 1);
    assertTrue(sent.contains("SZ[19]") && sent.contains("[pd]") && sent.contains("[dp]"), sent);
  }

  /** Older paths keep the stones only in the start list, beside an empty first node. */
  @Test
  void stonesOfTheStartListStay() {
    Movelist stone = new Movelist();
    stone.x = 15;
    stone.y = 3;
    stone.isblack = true;
    stone.movenum = 1;
    Lizzie.board.startStonelist = new ArrayList<>(List.of(stone));
    Lizzie.board.hasStartStone = true;
    target.run();

    manager.switchEngine(1, true);

    assertEquals(19, Board.boardWidth);
    assertTrue(Lizzie.board.hasStartStone);
    assertEquals(1, Lizzie.board.startStonelist.size());
  }

  @ParameterizedTest
  @CsvSource({"true, false", "false, false", "true, true", "false, true"})
  void anEmptyBoardTakesTheSizeOfTheNewEngine(boolean running, boolean noHandicapStones) {
    // A game set up with a handicap of 0 sets this without placing a stone.
    Lizzie.board.hasStartStone = noHandicapStones;
    if (running) target.run();

    manager.switchEngine(1, true);

    assertSame(target, Lizzie.leelaz);
    assertEquals(13, Board.boardWidth);
    assertEquals(13, Board.boardHeight);
    assertEquals(13, target.width);
    assertEquals(13, target.height);
  }

  private static final class DeferredSynchronizationManager extends EngineManager {
    private Runnable synchronization;
    private Runnable afterSync;

    private DeferredSynchronizationManager(List<Leelaz> engines) {
      super(engines);
    }

    @Override
    protected void synchronizeEngineWhenReady(
        Leelaz engine, Runnable synchronization, Runnable afterSync) {
      this.synchronization = synchronization;
      this.afterSync = afterSync;
    }
  }

  private static final class SwitchedEngine extends Leelaz {
    private final List<String> snapshots = new ArrayList<>();

    private SwitchedEngine(int size) throws IOException {
      super("");
      width = height = oriWidth = oriHeight = size;
    }

    private void run() {
      ExactSnapshotRestoreProtocolFixture.install(
          this,
          true,
          command -> {
            if (command.startsWith("loadsgf ")) {
              snapshots.add(Files.readString(Path.of(command.substring("loadsgf ".length()))));
            }
            return ExactSnapshotRestoreProtocolFixture.Response.success();
          });
      started = true;
      isLoaded = true;
    }

    @Override
    public void startEngine(int index) {
      run();
    }

    @Override
    public void ponder() {}
  }
}
