package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.ConfigTestHelper;
import featurecat.lizzie.Lizzie;
import featurecat.lizzie.gui.GtpConsolePane;
import featurecat.lizzie.gui.LizzieFrame;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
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
  private Leelaz engine;

  @BeforeEach
  void startEngine(@TempDir Path root) throws Exception {
    Lizzie.config = ConfigTestHelper.createForTests(root);
    Lizzie.frame = allocate(LizzieFrame.class);
    Lizzie.gtpConsole = allocate(QuietConsole.class);
    engine = new Leelaz("");
    Lizzie.leelaz = engine;
    engine.installFreshCommandOutputForTest(new ByteArrayOutputStream());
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

  private void receive(String lines) throws Exception {
    for (String line : lines.split("/", -1)) engine.dispatchReaderLineForTest(line);
  }

  private static <T> T allocate(Class<T> type) throws Exception {
    java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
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
