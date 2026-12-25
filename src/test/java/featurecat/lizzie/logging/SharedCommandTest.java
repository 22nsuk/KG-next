package featurecat.lizzie.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class SharedCommandTest {
  @Test
  void aCommandWithoutAnAccountStaysAsTyped() {
    String typed = "'a b/katago'  gtp -model m.gz -override-config \"onnxProvider=x,rules=chinese\"";
    SharedCommand command = SharedCommand.of(typed);
    assertFalse(command.holdsAccount());
    assertEquals(typed, command.text());
    assertEquals("a b/katago", command.arguments().get(0));
  }

  @Test
  void theAccountOfAnOptionIsItsOneValue() {
    for (String option : List.of("--password", "-pw", "--username", "--user", "--token")) {
      assertEquals(
          List.of("run", option, "<redacted>", "-model", "m.gz"),
          SharedCommand.of(List.of("run", option, "-config=x", "-model", "m.gz")).arguments());
      assertEquals(
          List.of("run", option + "=<redacted>", "-model", "m.gz"),
          SharedCommand.of(List.of("run", option + "=-config=x", "-model", "m.gz")).arguments());
    }
  }

  @Test
  void anAccountAmongOverridesHidesAllThatFollows() {
    SharedCommand command =
        SharedCommand.of(
            List.of("run", "-override-config", "rules=chinese,username=a", "-config", "x"));
    assertTrue(command.holdsAccount());
    assertEquals(
        List.of(
            "run", "-override-config", "rules=chinese,username=<redacted>", "<redacted>",
            "<redacted>"),
        command.arguments());
  }

  @Test
  void anExportedArgumentListHidesTheAccountBesideOtherTypes() {
    org.json.JSONArray arguments =
        new org.json.JSONArray().put(7).put("--username").put("-config=x").put(true).put("gtp");
    assertEquals(
        "[7,\"--username\",\"<redacted>\",true,\"gtp\"]",
        new ExportSanitizer()
            .sanitizeJsonObject(new org.json.JSONObject().put("arguments", arguments))
            .getJSONArray("arguments")
            .toString());
  }

  @Test
  void aShellCommandInOneArgumentIsHiddenFromItsAccountOn() {
    assertEquals(
        List.of("bash", "-c", "run --password <redacted>", "<redacted>"),
        SharedCommand.of(List.of("bash", "-c", "run --password a -config b", "c")).arguments());
  }
}
