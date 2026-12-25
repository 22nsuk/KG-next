package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import featurecat.lizzie.Config;
import featurecat.lizzie.gui.RemoteEngineData;
import featurecat.lizzie.util.Utils;
import featurecat.lizzie.util.katago.tuning.ReceivedArguments;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContributeAccountOverrideTest {
  /** Read from the file system, as some tests simulate another os.name. */
  private static final boolean WINDOWS = File.separatorChar == '\\';

  @Test
  void anOrdinaryValueIsWrittenAsBefore() {
    for (boolean windowsLine : List.of(true, false)) {
      assertEquals(
          "\"username=me\",\"password=it's a $ec\\ret\"",
          ContributeEngine.accountOverrides("me", "it's a $ec\\ret", windowsLine, false));
    }
  }

  @Test
  void kataGoReceivesTheTypedValue(@TempDir Path work) throws Exception {
    for (String typed :
        List.of(
            "plain", "two words", "it's", "a\"b", "a\" b", "a,b", "a, \"b\",x=1", "\"a", "\"a\"b\"",
            "a\\", "a\\\"b", "a,\\\"b\\")) {
      assertEquals(typed, received(typed, work));
    }
  }

  @Test
  void aValueBetweenDoubleQuotesOrSpacesIsStillSentWithoutThem(@TempDir Path work)
      throws Exception {
    assertEquals("a b", received("\"a b\"", work));
    assertEquals("a b", received(" a b ", work));
  }

  /**
   * KataGo 1.18 splits at every comma, keeps quotes as text, and stops at the first piece without
   * an equals sign, which it repeats in its message.
   */
  @Test
  void anOlderKataGoStopsBeforeItReadsAQuotedValue() {
    for (String typed : List.of("a,b", "a,b=c", "a,b=c,d=e", "\"a", "\"a\"b")) {
      for (String entries :
          List.of(
              ContributeEngine.accountOverrides("me", typed, false, false),
              ContributeEngine.accountOverrides(typed, "secret", false, false))) {
        String group = Utils.splitCommand(entries).get(0);
        assertEquals(
            "no\"",
            Arrays.stream(group.split(","))
                .filter(piece -> piece.indexOf('=') < 0)
                .findFirst()
                .orElse("none"),
            group);
        assertTrue(group.indexOf("no\"") < group.indexOf("username="), group);
      }
    }
  }

  @Test
  void onlyAWindowsProcessOfThisComputerGetsEscapedQuotes() {
    assertEquals(
        "\"username=me\",\"password=a\\\"'\"'\"b\"",
        ContributeEngine.accountOverrides("me", "a\"b", true, false));
    for (boolean windows : List.of(true, false)) {
      assertEquals(
          "\"username=me\",\"password=a\"'\"'\"b\"",
          ContributeEngine.accountOverrides("me", "a\"b", windows, true));
    }
  }

  @Test
  void theStartCommandWritesTheAccountForTheConnectionItUses() throws Exception {
    java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    Config config =
        (Config) ((sun.misc.Unsafe) field.get(null)).allocateInstance(Config.class);
    config.contributeCommand = "katago contribute";
    config.contributeEnginePath = "katago";
    config.contributeConfigPath = "";
    config.contributeUserName = "me";
    config.contributePassword = "a\"b";
    RemoteEngineData remote = new RemoteEngineData();
    for (boolean ownCommand : List.of(true, false)) {
      for (boolean ssh : List.of(true, false)) {
        config.contributeUseCommand = ownCommand;
        remote.useJavaSSH = ssh;
        // Without an own command the contribution always runs on this computer.
        String account = ContributeEngine.accountOverrides("me", "a\"b", true, ownCommand && ssh);
        String command = ContributeEngine.startCommand(config, remote, true);
        assertTrue(command.endsWith("\"logGamesAsJson=true\"," + account), command);
        // Records hide everything from the account on, so the other entries stand before it.
        String safe = new featurecat.lizzie.logging.PersistenceSanitizer().sanitize(command);
        assertTrue(safe.contains("maxSimultaneousGames="), safe);
        assertTrue(safe.endsWith("\"logGamesAsJson=true\",\"username=<redacted>"), safe);
      }
    }
  }

  private static String received(String typed, Path work) throws Exception {
    String command =
        "katago contribute -override-config "
            + "\"logGamesAsJson=true\","
            + ContributeEngine.accountOverrides("me", typed, WINDOWS, false);
    List<String> arguments = ReceivedArguments.of(Utils.splitCommand(command), work);
    assertTrue(ReceivedArguments.readsWhole(arguments), typed);
    Map<String, String> settings = ReceivedArguments.read(arguments);
    assertEquals("me", settings.get("username"));
    assertEquals("true", settings.get("logGamesAsJson"));
    return settings.get("password");
  }
}
