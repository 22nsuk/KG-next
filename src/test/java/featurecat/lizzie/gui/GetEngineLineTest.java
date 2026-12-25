package featurecat.lizzie.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import featurecat.lizzie.logging.PersistenceSanitizer;
import featurecat.lizzie.util.Utils;
import java.util.List;
import org.junit.jupiter.api.Test;

class GetEngineLineTest {
  @Test
  void ikatagoCommandKeepsTheTypedCredentialsWhole() {
    for (String typed : List.of("plain", "two words", "it's", "a\"b")) {
      assertEquals(
          List.of(
              "my tools/ikatago", "--platform", "all", "--username", typed, "--password", typed),
          Utils.splitCommand(
              GetEngineLine.ikatagoCommand("\"my tools/ikatago\"", "all", typed, typed)));
    }
    assertEquals(
        "ikatago --platform colab --username me --password secret",
        GetEngineLine.ikatagoCommand("ikatago", "colab", "me", "secret"));
  }

  @Test
  void theWholeIkatagoPasswordIsRedacted() {
    assertEquals(
        "ikatago --platform all --username me --password <redacted>",
        new PersistenceSanitizer()
            .sanitize(GetEngineLine.ikatagoCommand("ikatago", "all", "me", "Qx1\\\"Zy2' Kw3'")));
  }
}
