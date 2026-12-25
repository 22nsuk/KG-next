package featurecat.lizzie.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
          "\"username=me\",\"password=it's a $ec\\ret\",",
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
        "\"username=me\",\"password=a\\\"'\"'\"b\",",
        ContributeEngine.accountOverrides("me", "a\"b", true, false));
    for (boolean windows : List.of(true, false)) {
      assertEquals(
          "\"username=me\",\"password=a\"'\"'\"b\",",
          ContributeEngine.accountOverrides("me", "a\"b", windows, true));
    }
  }

  private static String received(String typed, Path work) throws Exception {
    String command =
        "katago contribute -override-config "
            + ContributeEngine.accountOverrides("me", typed, WINDOWS, false)
            + "\"logGamesAsJson=true\"";
    List<String> arguments = ReceivedArguments.of(Utils.splitCommand(command), work);
    assertTrue(ReceivedArguments.readsWhole(arguments), typed);
    Map<String, String> settings = ReceivedArguments.read(arguments);
    assertEquals("me", settings.get("username"));
    assertEquals("true", settings.get("logGamesAsJson"));
    return settings.get("password");
  }
}
