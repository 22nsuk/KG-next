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
          ContributeEngine.accountOverrides("me", "it's a $ec\\ret", windowsLine));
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

  /** KataGo 1.18 splits at every comma and stops at a piece without an equals sign. */
  @Test
  void anOlderKataGoStopsInsteadOfUsingACutValue() {
    for (String typed : List.of("a,b", "a,b=c", "a,b=c,d=e")) {
      String group =
          Utils.splitCommand(ContributeEngine.accountOverrides("me", typed, false)).get(0);
      assertTrue(
          Arrays.stream(group.split(",")).anyMatch(piece -> piece.indexOf('=') < 0), group);
    }
  }

  private static String received(String typed, Path work) throws Exception {
    String command =
        "katago contribute -override-config "
            + ContributeEngine.accountOverrides("me", typed, WINDOWS)
            + "\"logGamesAsJson=true\"";
    Map<String, String> settings =
        ReceivedArguments.settings(Utils.splitCommand(command), work);
    assertEquals("me", settings.get("username"));
    assertEquals("true", settings.get("logGamesAsJson"));
    return settings.get("password");
  }
}
