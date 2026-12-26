package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import featurecat.lizzie.rules.BoardHistoryList;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The list is the reply to {@code list_commands}, whatever it says and whatever else says so. */
class LeelazCommandListTest {
  private final Config previousConfig = Lizzie.config;
  private final LizzieFrame previousFrame = Lizzie.frame;
  private final GtpConsolePane previousConsole = Lizzie.gtpConsole;
  private final Leelaz previousEngine = Lizzie.leelaz;
  private final ByteArrayOutputStream sent = new ByteArrayOutputStream();
  private Leelaz engine;

  @BeforeEach
  void startEngine(@TempDir Path root) throws Exception {
    Lizzie.config = ConfigTestHelper.createForTests(root);
    Lizzie.frame = allocate(QuietFrame.class);
    Lizzie.gtpConsole = allocate(QuietConsole.class);
    engine = new Leelaz("");
    Lizzie.leelaz = engine;
    engine.installFreshCommandOutputForTest(sent);
    engine.started = true;
    engine.isLoaded = true;
  }

  @AfterEach
  void restoreGlobals() {
    Lizzie.config = previousConfig;
    Lizzie.frame = previousFrame;
    Lizzie.gtpConsole = previousConsole;
    Lizzie.leelaz = previousEngine;
  }

  /** {@code /} separates the lines. The last one is empty, as after every reply. */
  @ParameterizedTest
  @CsvSource({
    "list_commands, = protocol_version/play/undo/, protocol_version play undo",
    "list_commands, = play/protocol_version/undo/, play protocol_version undo",
    "list_commands, = undo/, undo",
    "list_commands, = play undo protocol_version/, play undo protocol_version",
    "list_commands, =/play/undo/, play undo",
    "list_commands, =/, ''",
    "7 list_commands, =7 play/undo/, play undo"
  })
  void everyReplyToTheRequestIsTheList(String request, String reply, String listed)
      throws Exception {
    engine.sendCommand(request);
    receive(reply);
    assertTrue(engine.isRulesCapabilityDiscoveryComplete());
    assertEquals(listed, String.join(" ", engine.commandLists));
  }

  @Test
  void theReplyToAnEarlierCommandIsNotTheList() throws Exception {
    engine.sendCommand("known_command");
    engine.sendCommand("list_commands");
    receive("= protocol_version/");
    assertFalse(engine.isRulesCapabilityDiscoveryComplete());
    receive("= play/undo/");
    assertTrue(engine.isRulesCapabilityDiscoveryComplete());
    assertEquals(List.of("play", "undo"), engine.commandLists);
  }

  /** Nothing is known about the commands then, neither that they exist nor that they do not. */
  @Test
  void aRefusalIsNotTheList() throws Exception {
    engine.sendCommand("list_commands");
    receive("? protocol_version/");
    assertFalse(engine.isRulesCapabilityDiscoveryComplete());
    assertEquals(List.of(), engine.commandLists);
  }

  /** As when the user asks in the console. */
  @Test
  void theListStaysWhenItIsAskedForAgain() throws Exception {
    engine.sendCommand("list_commands");
    receive("= play/undo/");
    engine.sendCommand("list_commands");
    receive("= undo");
    assertTrue(engine.isRulesCapabilityDiscoveryComplete());
    assertEquals(List.of("play", "undo"), engine.commandLists);
  }

  /** Only an engine that is not known to have the command can end a game by refusing it. */
  @ParameterizedTest
  @CsvSource({
    "KataGo, = play/clear_cache/, true",
    "KataGo, = play/, false",
    "KataGo, ? unknown/, true",
    "KataGo, , true",
    "other, = play/clear_cache/, true",
    "other, = play/, false",
    "other, ? unknown/, false",
    "other, , false"
  })
  void theCacheIsClearedByAnEngineThatHasTheCommand(String name, String reply, boolean cleared)
      throws Exception {
    engine.isKatago = name.equals("KataGo");
    engine.sendCommand("list_commands");
    if (reply != null) receive(reply);
    engine.clearCacheIfSupported();
    assertEquals(cleared, sent.toString().contains("clear_cache"));
  }

  /** An entry can start another program than before. */
  @Test
  void theListOfAnEarlierProcessSaysNothing() throws Exception {
    engine.sendCommand("list_commands");
    receive("= clear_cache/");
    engine.installFreshCommandOutputForTest(sent);
    engine.clearCacheIfSupported();
    assertFalse(sent.toString().contains("clear_cache"));
  }

  /** An engine that reads nothing for a while would stop the whole program. */
  @Test
  void theCacheIsNotClearedOnTheEventThread() throws Exception {
    BlockingQueue<Boolean> writtenOnEventThread = new LinkedBlockingQueue<>();
    engine.installFreshCommandOutputForTest(
        new ByteArrayOutputStream() {
          @Override
          public void flush() {
            writtenOnEventThread.add(SwingUtilities.isEventDispatchThread());
          }
        });
    engine.isKatago = true;
    SwingUtilities.invokeAndWait(engine::clearCacheIfSupported);
    assertEquals(false, writtenOnEventThread.poll(5, TimeUnit.SECONDS));
  }

  @ParameterizedTest
  @CsvSource({"= play/, false", "= clear_cache/, true"})
  void theBestMovesAreClearedWithOrWithoutTheCache(String reply, boolean cleared)
      throws Exception {
    Board previousBoard = Lizzie.board;
    try {
      Lizzie.board = allocate(QuietBoard.class);
      Lizzie.board.setHistory(new BoardHistoryList(BoardData.empty(19, 19)));
      engine.sendCommand("list_commands");
      receive(reply);
      Lizzie.frame.refreshCurrentMove();
      assertEquals(cleared, sent.toString().contains("clear_cache"));
    } finally {
      Lizzie.board = previousBoard;
    }
  }

  private void receive(String lines) throws Exception {
    for (String line : lines.split("/", -1)) engine.dispatchReaderLineForTest(line);
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
  }

  private static final class QuietFrame extends LizzieFrame {
    @Override
    public void refresh() {}
  }

  private static final class QuietBoard extends Board {
    @Override
    public void clearbestmoves() {}
  }

  private static final class QuietConsole extends GtpConsolePane {
    private QuietConsole() {
      super(null);
    }

    @Override
    public void addLine(String line) {}

    @Override
    public void addCommand(String command, int commandNumber, String engineName) {}
  }
}
